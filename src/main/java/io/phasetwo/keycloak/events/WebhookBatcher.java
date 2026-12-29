package io.phasetwo.keycloak.events;

import com.github.xgp.util.BackOff;
import io.phasetwo.keycloak.events.SenderEventListenerProvider.SenderException;
import io.phasetwo.keycloak.events.SenderEventListenerProvider.SenderTask;
import io.phasetwo.keycloak.events.WebhookBatchConfig.Limits;
import io.phasetwo.keycloak.events.WebhookBatchConfig.Settings;
import io.phasetwo.keycloak.events.format.FormattedPayload;
import io.phasetwo.keycloak.events.format.WebhookPayloadFormatter;
import io.phasetwo.keycloak.events.http.DisallowedDestinationException;
import io.phasetwo.keycloak.representation.ExtendedAdminEvent;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.jbosslog.JBossLog;
import org.keycloak.models.utils.KeycloakModelUtils;

/**
 * Collects the events of webhooks that have batching on and sends them in batches. One per node,
 * owned by {@link WebhookSenderEventListenerProviderFactory}.
 *
 * <p>Each webhook has its own queue, and at most one request in flight. A batch is sent when it
 * reaches the webhook's {@link Settings#maxEvents()} or {@link Settings#maxBytes()}, or when its
 * oldest event has waited {@link Settings#maxWaitMillis()}. A batch is retried as a whole with the
 * webhook's usual backoff, and later events wait behind it, so a webhook's events arrive in order.
 * When a queue holds {@link Settings#maxQueued()} events, new events for it are dropped.
 *
 * <p>Batches run on their own threads, so slow batching receivers don't hold up other webhooks.
 *
 * <p>{@link #shutdown(Duration)} sends what is queued, gives batches waiting to be retried one more
 * try, and gives up at a deadline, logging what wasn't delivered.
 */
@JBossLog
public class WebhookBatcher {

  /** Why events were dropped instead of delivered. */
  enum DropReason {
    /** The queue was full. */
    OVERFLOW,
    /** The receiver rejected the request with a status that isn't retried. */
    REJECTED,
    /** Retries ran out. */
    RETRIES_EXHAUSTED,
    /** The batch couldn't be formatted. */
    FORMAT_ERROR,
    /** Keycloak was shutting down. */
    SHUTDOWN,
    /** Anything else. */
    ERROR
  }

  /**
   * Where a batch goes and how it's formatted and authenticated. Only events with equal
   * destinations are sent together, so a webhook changed while events are queued sends them with
   * the settings they were queued with.
   */
  record Destination(
      String webhookId,
      String realmId,
      String url,
      String secret,
      String algorithm,
      String authType,
      String audience,
      String payloadFormat,
      Map<String, String> config) {

    Destination {
      config = config == null ? Map.of() : Map.copyOf(config);
    }

    /** Never includes the secret or config values, which may be credentials. */
    @Override
    public String toString() {
      return String.format("Destination[webhook=%s, realm=%s, url=%s]", webhookId, realmId, url);
    }
  }

  record Entry(
      ExtendedAdminEvent event,
      int bytes,
      Destination destination,
      WebhookPayloadFormatter formatter,
      Settings settings,
      String baseUri,
      long enqueuedNanos) {}

  /**
   * A snapshot of a queue, or of all of them.
   *
   * @param pending events waiting for a batch
   * @param inFlight events in a batch being sent or waiting to be retried
   * @param oldestAgeMillis how long the oldest of those has waited; 0 if there are none
   */
  record Stats(int pending, int inFlight, long oldestAgeMillis) {}

  /** A webhook's queue. Guarded by its own monitor. */
  static final class BatchQueue {
    final String key;
    final String webhookId;
    final String realmName;
    final ArrayDeque<Entry> pending = new ArrayDeque<>();
    long pendingBytes;
    // the batch being sent or waiting to be retried
    List<Entry> inFlight;
    SenderTask retryTask;
    // the wait timer, or the retry timer when retryTask is set
    ScheduledFuture<?> timer;
    // lowered after a 413, until the queue empties
    int eventCap = Integer.MAX_VALUE;
    long lastActivityNanos;
    // whether queueCreated was reported
    boolean metered;
    boolean retired;
    // shutdown gave up on what was left and counted it as dropped
    boolean abandoned;
    long overflowDropped;
    long lastOverflowLogNanos;
    // copies of the state above for metrics, which read them without the lock
    private volatile int pendingCount;
    private volatile int inFlightCount;
    private volatile long oldestNanos;

    BatchQueue(String key, String webhookId, String realmName) {
      this.key = key;
      this.webhookId = webhookId;
      this.realmName = realmName;
    }

    String label() {
      return webhookId != null ? webhookId : "catch-all (realm " + realmName + ")";
    }

    int outstanding() {
      return pending.size() + (inFlight == null ? 0 : inFlight.size());
    }

    /** Refresh the copies {@link #stats()} reads. Holds this. */
    void updateStats() {
      pendingCount = pending.size();
      inFlightCount = inFlight == null ? 0 : inFlight.size();
      long oldest = 0;
      if (inFlight != null && !inFlight.isEmpty()) oldest = inFlight.get(0).enqueuedNanos();
      Entry head = pending.peekFirst();
      if (head != null && (oldest == 0 || head.enqueuedNanos() - oldest < 0)) {
        oldest = head.enqueuedNanos();
      }
      oldestNanos = oldest;
    }

    /** The queue's size and age, without taking the lock. */
    Stats stats() {
      long oldest = oldestNanos;
      long age = oldest == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - oldest);
      return new Stats(pendingCount, inFlightCount, Math.max(0, age));
    }
  }

  static final int PAYLOAD_TOO_LARGE = 413;
  static final long IDLE_RETIRE_NANOS = TimeUnit.MINUTES.toNanos(5);
  static final long SWEEP_MILLIS = TimeUnit.MINUTES.toMillis(1);
  static final long OVERFLOW_LOG_NANOS = TimeUnit.MINUTES.toNanos(1);

  private final WebhookSenderEventListenerProvider sender;
  private final Limits limits;
  private final int httpTimeoutMillis;
  private final ScheduledThreadPoolExecutor exec;
  private final ConcurrentHashMap<String, BatchQueue> queues = new ConcurrentHashMap<>();
  private final ScheduledFuture<?> sweeper;
  private final WebhookBatchMetrics metrics;

  private volatile boolean closing;
  private volatile long drainDeadlineNanos;

  /**
   * @param sender sends batches; a session-less {@link WebhookSenderEventListenerProvider}
   * @param limits the server's ceilings on the per-webhook settings
   * @param threads how many batches can be sent at once, across all webhooks
   * @param httpTimeoutMillis the connect and read timeout of each request
   */
  public WebhookBatcher(
      WebhookSenderEventListenerProvider sender,
      Limits limits,
      int threads,
      int httpTimeoutMillis) {
    this(sender, limits, threads, httpTimeoutMillis, WebhookBatchMetrics.NOOP);
  }

  WebhookBatcher(
      WebhookSenderEventListenerProvider sender,
      Limits limits,
      int threads,
      int httpTimeoutMillis,
      WebhookBatchMetrics metrics) {
    this.sender = sender;
    // a metrics failure must not lose events or leave a queue half updated
    this.metrics = new GuardedWebhookBatchMetrics(metrics);
    this.limits = limits;
    this.httpTimeoutMillis = httpTimeoutMillis;
    this.exec = new ScheduledThreadPoolExecutor(Math.max(1, threads), daemonThreads());
    this.exec.setRemoveOnCancelPolicy(true);
    this.sweeper =
        exec.scheduleWithFixedDelay(
            this::retireIdleQueues, SWEEP_MILLIS, SWEEP_MILLIS, TimeUnit.MILLISECONDS);
    this.metrics.bind(this);
  }

  private static ThreadFactory daemonThreads() {
    AtomicInteger n = new AtomicInteger();
    return r -> {
      Thread t = new Thread(r, "webhook-batch-" + n.incrementAndGet());
      t.setDaemon(true);
      return t;
    };
  }

  public Limits limits() {
    return limits;
  }

  /**
   * Queue an event for a webhook that has batching on.
   *
   * @param destination the webhook
   * @param event the event, already cloned for this webhook
   * @param formatter the webhook's payload formatter
   * @param settings the webhook's batch settings
   * @param baseUri the request base URI, for bearer token issuers; may be null
   * @throws IOException if the event can't be formatted, in which case it isn't queued
   */
  public void enqueue(
      Destination destination,
      ExtendedAdminEvent event,
      WebhookPayloadFormatter formatter,
      Settings settings,
      String baseUri)
      throws IOException {
    String key = key(destination);
    // format alone first: it sizes the event, and a bad event fails here instead of in a batch
    int bytes;
    try {
      bytes = formatter.format(List.of(event), destination.config()).body().length;
    } catch (IOException | RuntimeException e) {
      formatFailed(key, destination, event);
      throw e;
    }
    Entry entry =
        new Entry(event, bytes, destination, formatter, settings, baseUri, System.nanoTime());
    while (true) {
      BatchQueue q = queue(key, destination, event);
      synchronized (q) {
        if (q.retired) continue;
        meter(q);
        q.lastActivityNanos = entry.enqueuedNanos();
        if (closing) {
          dropped(q, List.of(entry), DropReason.SHUTDOWN, null);
        } else if (q.pending.size() >= settings.maxQueued()) {
          overflow(q, entry);
        } else {
          q.pending.addLast(entry);
          q.pendingBytes += bytes;
          metrics.enqueued(q);
          maybeFlush(q);
        }
        return;
      }
    }
  }

  /** A webhook's queue, created if it has none. Check {@code retired} once its lock is held. */
  private BatchQueue queue(String key, Destination destination, ExtendedAdminEvent event) {
    return queues.computeIfAbsent(
        key, k -> new BatchQueue(k, destination.webhookId(), event.getRealmName()));
  }

  /**
   * Report a new queue on its first use, rather than in {@link #queue}, where the map would be
   * locked meanwhile. Holds q.
   */
  private void meter(BatchQueue q) {
    if (q.metered) return;
    q.metered = true;
    metrics.queueCreated(q);
  }

  /**
   * Count an event that couldn't be formatted for queueing. The caller logs it. This creates the
   * webhook's queue if needed, so even its first event is counted; an unused queue is retired.
   */
  private void formatFailed(String key, Destination destination, ExtendedAdminEvent event) {
    while (true) {
      BatchQueue q = queue(key, destination, event);
      synchronized (q) {
        if (q.retired) continue;
        meter(q);
        q.lastActivityNanos = System.nanoTime();
        metrics.dropped(q, DropReason.FORMAT_ERROR, 1);
        return;
      }
    }
  }

  static String key(Destination d) {
    // a webhook belongs to one realm; the catch-all gets a queue per realm
    return d.webhookId() != null ? d.webhookId() : "catch-all/" + d.realmId();
  }

  /** Send a batch if one is due, otherwise make sure the wait timer is running. Holds q. */
  private void maybeFlush(BatchQueue q) {
    flushIfDue(q);
    q.updateStats();
  }

  private void flushIfDue(BatchQueue q) {
    if (q.inFlight != null || q.pending.isEmpty() || q.retired) return;
    Entry head = q.pending.peekFirst();
    Settings s = head.settings();
    int maxEvents = Math.min(s.maxEvents(), q.eventCap);
    long maxWaitNanos = TimeUnit.MILLISECONDS.toNanos(s.maxWaitMillis());
    long waited = System.nanoTime() - head.enqueuedNanos();
    boolean due =
        closing
            || q.pending.size() >= maxEvents
            || q.pendingBytes >= s.maxBytes()
            || waited >= maxWaitNanos;
    if (due) {
      cancelTimer(q);
      List<Entry> batch = take(q, maxEvents, s.maxBytes());
      q.inFlight = batch;
      submit(q, () -> sendBatch(q, batch, null));
    } else if (q.timer == null) {
      q.timer = exec.schedule(() -> onTimer(q), maxWaitNanos - waited, TimeUnit.NANOSECONDS);
    }
  }

  /** Remove the next batch from the head of the queue. Holds q. */
  private static List<Entry> take(BatchQueue q, int maxEvents, int maxBytes) {
    List<Entry> batch = new ArrayList<>();
    Destination destination = q.pending.peekFirst().destination();
    long bytes = 0;
    while (!q.pending.isEmpty() && batch.size() < maxEvents) {
      Entry e = q.pending.peekFirst();
      if (!e.destination().equals(destination)) break;
      if (!batch.isEmpty() && bytes + e.bytes() > maxBytes) break;
      q.pending.pollFirst();
      q.pendingBytes -= e.bytes();
      bytes += e.bytes();
      batch.add(e);
    }
    return batch;
  }

  /** Put events back at the head of the queue, in order. Holds q. */
  private static void returnToFront(BatchQueue q, List<Entry> entries) {
    for (int i = entries.size() - 1; i >= 0; i--) {
      Entry e = entries.get(i);
      q.pending.addFirst(e);
      q.pendingBytes += e.bytes();
    }
  }

  private void submit(BatchQueue q, Runnable r) {
    try {
      exec.execute(r);
    } catch (RejectedExecutionException e) {
      // only after shutdown has given up
      log.debugf("Webhook %s: batch not sent, the batcher has stopped", q.label());
    }
  }

  private void onTimer(BatchQueue q) {
    synchronized (q) {
      q.timer = null;
      maybeFlush(q);
    }
  }

  private static void cancelTimer(BatchQueue q) {
    if (q.timer != null) {
      q.timer.cancel(false);
      q.timer = null;
    }
  }

  /**
   * Send a batch. A new batch ({@code retry} null) is formatted, and halved while its body is over
   * the webhook's byte limit, the rest going back to the head of the queue.
   */
  private void sendBatch(BatchQueue q, List<Entry> batch, SenderTask retry) {
    if (closing && System.nanoTime() > drainDeadlineNanos) return; // shutdown has given up
    List<Entry> sending = batch;
    SenderTask task = retry;
    if (task == null) {
      Entry head = batch.get(0);
      FormattedPayload payload;
      try {
        while (true) {
          payload = head.formatter().format(events(sending), head.destination().config());
          if (payload.body().length <= head.settings().maxBytes() || sending.size() == 1) break;
          int half = sending.size() / 2;
          List<Entry> rest = sending.subList(half, sending.size());
          sending = new ArrayList<>(sending.subList(0, half));
          synchronized (q) {
            returnToFront(q, rest);
            q.inFlight = sending;
            q.updateStats();
          }
        }
      } catch (Exception e) {
        log.warnf(
            e, "Webhook %s: unable to format a batch of %d events", q.label(), sending.size());
        completeDropped(q, sending, DropReason.FORMAT_ERROR, null);
        return;
      }
      task =
          sender.batchTask(
              head.destination(),
              head.formatter(),
              events(sending),
              payload,
              KeycloakModelUtils.generateId(),
              head.baseUri());
    }
    int bytes = task.getPayload().body().length;
    long start = System.nanoTime();
    try {
      task.setDraining(closing);
      task.setTimeoutMillis(timeoutMillis());
      sender.send(task);
      metrics.request(q, sending.size(), bytes, System.nanoTime() - start, true);
      log.debugf("Webhook %s: delivered a batch of %d events", q.label(), sending.size());
      completeDelivered(q, sending);
    } catch (SenderException e) {
      metrics.request(q, sending.size(), bytes, System.nanoTime() - start, false);
      onFailure(q, sending, task, e);
    } catch (Throwable t) {
      metrics.request(q, sending.size(), bytes, System.nanoTime() - start, false);
      log.warnf(t, "Webhook %s: error sending a batch of %d events", q.label(), sending.size());
      completeDropped(q, sending, DropReason.ERROR, null);
    }
  }

  private void onFailure(BatchQueue q, List<Entry> sending, SenderTask task, SenderException e) {
    int status = e.getStatus();
    if (status == PAYLOAD_TOO_LARGE && sending.size() > 1) {
      // send it again as smaller batches, and keep them smaller until the queue empties
      synchronized (q) {
        if (q.abandoned) return;
        q.eventCap = Math.max(1, sending.size() / 2);
        returnToFront(q, sending);
        q.inFlight = null;
        maybeFlush(q);
      }
      return;
    }
    // unlike single-event sends, a batch is retried when the receiver gave no response at all,
    // but not when the outbound policy refused the destination: retrying would be refused again
    boolean refused = e.getCause() instanceof DisallowedDestinationException;
    boolean retryable = !refused && (e.isRetryable() || status == SenderException.NO_STATUS);
    if (!retryable) {
      completeDropped(q, sending, DropReason.REJECTED, statusOrNull(e));
      return;
    }
    synchronized (q) {
      if (!closing) {
        long backOff = task.getBackOff().nextBackOffMillis();
        if (backOff != BackOff.STOP) {
          log.debugf("Webhook %s: retrying a batch in %d ms", q.label(), backOff);
          q.retryTask = task;
          q.timer = exec.schedule(() -> retry(q), backOff, TimeUnit.MILLISECONDS);
          return;
        }
      }
    }
    completeDropped(
        q, sending, closing ? DropReason.SHUTDOWN : DropReason.RETRIES_EXHAUSTED, statusOrNull(e));
  }

  private void retry(BatchQueue q) {
    SenderTask task;
    List<Entry> batch;
    synchronized (q) {
      q.timer = null;
      task = q.retryTask;
      batch = q.inFlight;
      q.retryTask = null;
    }
    if (task != null) sendBatch(q, batch, task);
  }

  // A batch is counted and taken out of flight under one lock, so that shutdown, which counts
  // whatever is still in flight as dropped, can't count it as well.

  private void completeDelivered(BatchQueue q, List<Entry> batch) {
    synchronized (q) {
      if (q.abandoned) return;
      metrics.delivered(q, batch.size());
      complete(q);
    }
  }

  private void completeDropped(BatchQueue q, List<Entry> batch, DropReason reason, Integer status) {
    synchronized (q) {
      if (q.abandoned) return;
      dropped(q, batch, reason, status);
      complete(q);
    }
  }

  /** Move on to the next batch. Holds q. */
  private void complete(BatchQueue q) {
    q.inFlight = null;
    q.lastActivityNanos = System.nanoTime();
    if (q.pending.isEmpty()) q.eventCap = Integer.MAX_VALUE;
    maybeFlush(q);
  }

  private int timeoutMillis() {
    if (!closing) return httpTimeoutMillis;
    long remaining = TimeUnit.NANOSECONDS.toMillis(drainDeadlineNanos - System.nanoTime());
    return (int) Math.max(1, Math.min(httpTimeoutMillis, remaining));
  }

  private static Integer statusOrNull(SenderException e) {
    return e.getStatus() == SenderException.NO_STATUS ? null : e.getStatus();
  }

  private void overflow(BatchQueue q, Entry entry) {
    metrics.dropped(q, DropReason.OVERFLOW, 1);
    q.overflowDropped++;
    long now = System.nanoTime();
    if (q.lastOverflowLogNanos == 0 || now - q.lastOverflowLogNanos > OVERFLOW_LOG_NANOS) {
      log.warnf(
          "Webhook %s: queue is full (%d events). Dropped %d new event(s) since the last warning.",
          q.label(), q.pending.size(), q.overflowDropped);
      q.overflowDropped = 0;
      q.lastOverflowLogNanos = now;
    }
  }

  private void dropped(BatchQueue q, List<Entry> entries, DropReason reason, Integer status) {
    metrics.dropped(q, reason, entries.size());
    if (status != null) {
      log.warnf(
          "Webhook %s: dropped %d event(s) (%s, status %d)",
          q.label(), entries.size(), reason, status);
    } else {
      log.warnf("Webhook %s: dropped %d event(s) (%s)", q.label(), entries.size(), reason);
    }
  }

  private static List<ExtendedAdminEvent> events(List<Entry> entries) {
    List<ExtendedAdminEvent> events = new ArrayList<>(entries.size());
    for (Entry e : entries) events.add(e.event());
    return events;
  }

  /** Forget queues that have been empty for a while. */
  private void retireIdleQueues() {
    retireIdleQueues(IDLE_RETIRE_NANOS);
  }

  void retireIdleQueues(long idleNanos) {
    long now = System.nanoTime();
    for (BatchQueue q : queues.values()) {
      synchronized (q) {
        if (q.pending.isEmpty()
            && q.inFlight == null
            && q.timer == null
            && now - q.lastActivityNanos >= idleNanos) {
          q.retired = true;
          // remove the meters while the queue is still mapped: a replacement for the same webhook
          // can't be created until it's gone, and would otherwise share these meters
          metrics.queueRetired(q);
          queues.remove(q.key, q);
        }
      }
    }
  }

  /** The size and age of all queues, without taking their locks. */
  Stats stats() {
    int pending = 0;
    int inFlight = 0;
    long oldest = 0;
    for (BatchQueue q : queues.values()) {
      Stats s = q.stats();
      pending += s.pending();
      inFlight += s.inFlight();
      oldest = Math.max(oldest, s.oldestAgeMillis());
    }
    return new Stats(pending, inFlight, oldest);
  }

  /** Events queued or being sent, across all webhooks. */
  public int outstanding() {
    int n = 0;
    for (BatchQueue q : queues.values()) {
      synchronized (q) {
        n += q.outstanding();
      }
    }
    return n;
  }

  /**
   * Stop taking events, send what is queued, and wait for it until {@code timeout}. Batches waiting
   * to be retried get one more try. Whatever isn't delivered by then is logged and dropped.
   *
   * @param timeout how long to wait
   */
  public void shutdown(Duration timeout) {
    drainDeadlineNanos = System.nanoTime() + timeout.toNanos();
    closing = true;
    sweeper.cancel(false);
    int queued = 0;
    for (BatchQueue q : queues.values()) {
      synchronized (q) {
        queued += q.outstanding();
        cancelTimer(q);
        if (q.retryTask != null) {
          SenderTask task = q.retryTask;
          List<Entry> batch = q.inFlight;
          q.retryTask = null;
          submit(q, () -> sendBatch(q, batch, task));
        } else {
          maybeFlush(q);
        }
      }
    }
    if (queued > 0) {
      log.infof("Sending %d batched webhook event(s) before shutdown", queued);
    }
    try {
      while (outstanding() > 0 && System.nanoTime() < drainDeadlineNanos) {
        Thread.sleep(20);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    for (BatchQueue q : queues.values()) {
      synchronized (q) {
        int left = q.outstanding();
        if (left > 0 && !q.abandoned) {
          q.abandoned = true;
          metrics.dropped(q, DropReason.SHUTDOWN, left);
          log.warnf(
              "Webhook %s: %d event(s) not delivered before shutdown (timeout %d ms)",
              q.label(), left, timeout.toMillis());
        }
      }
    }
    exec.shutdownNow();
    metrics.close();
  }
}
