package io.phasetwo.keycloak.events;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;
import io.phasetwo.keycloak.events.WebhookBatcher.BatchQueue;
import io.phasetwo.keycloak.events.WebhookBatcher.DropReason;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/**
 * Batching metrics on a Micrometer registry, by default the global registry that Keycloak exports
 * on its management interface when {@code --metrics-enabled=true}.
 *
 * <p>With {@code perWebhook}, every meter is tagged with {@code webhook} (the webhook id, or {@code
 * catch-all}) and {@code realm}, and a webhook's meters are removed when its queue has been idle
 * for a while. Otherwise the meters have no webhook tags and cover all webhooks on the node.
 */
final class MicrometerWebhookBatchMetrics implements WebhookBatchMetrics {

  static final String PREFIX = "phasetwo.webhook.batch.";
  static final String CATCH_ALL = "catch-all";

  /** The meters counting one webhook's events, or all of them. */
  private final class Meters {
    final List<Meter> all;
    final Counter enqueued;
    final Counter delivered;
    final Map<DropReason, Counter> dropped = new EnumMap<>(DropReason.class);
    final DistributionSummary requestEvents;
    final DistributionSummary requestBytes;
    final Timer success;
    final Timer failure;

    /** Adds each meter to {@code all} as it's registered. */
    Meters(Tags tags, List<Meter> all) {
      this.all = all;
      enqueued =
          add(
              Counter.builder(PREFIX + "enqueued")
                  .description("Events queued for batched webhooks")
                  .baseUnit("events")
                  .tags(tags)
                  .register(registry));
      delivered =
          add(
              Counter.builder(PREFIX + "delivered")
                  .description("Events in batches the receiver accepted")
                  .baseUnit("events")
                  .tags(tags)
                  .register(registry));
      for (DropReason reason : DropReason.values()) {
        dropped.put(
            reason,
            add(
                Counter.builder(PREFIX + "dropped")
                    .description("Events of batched webhooks dropped instead of delivered")
                    .baseUnit("events")
                    .tags(tags)
                    .tag("reason", reason.name().toLowerCase(Locale.ROOT))
                    .register(registry)));
      }
      requestEvents =
          add(
              DistributionSummary.builder(PREFIX + "request.size")
                  .description("Events per batched webhook request")
                  .baseUnit("events")
                  .tags(tags)
                  .register(registry));
      requestBytes =
          add(
              DistributionSummary.builder(PREFIX + "request.bytes")
                  .description("Body size of batched webhook requests")
                  .baseUnit("bytes")
                  .tags(tags)
                  .register(registry));
      success = add(timer(tags, "success"));
      failure = add(timer(tags, "failure"));
    }

    private Timer timer(Tags tags, String outcome) {
      return Timer.builder(PREFIX + "request")
          .description("Batched webhook requests, including retries")
          .tags(tags)
          .tag("outcome", outcome)
          .register(registry);
    }

    <M extends Meter> M add(M meter) {
      all.add(meter);
      return meter;
    }
  }

  private final MeterRegistry registry;
  private final boolean perWebhook;
  private final Map<BatchQueue, Meters> queues = new ConcurrentHashMap<>();
  private Meters aggregate;

  MicrometerWebhookBatchMetrics(MeterRegistry registry, boolean perWebhook) {
    this.registry = registry;
    this.perWebhook = perWebhook;
  }

  /** Metrics on Micrometer's global registry. */
  static MicrometerWebhookBatchMetrics global(boolean perWebhook) {
    return new MicrometerWebhookBatchMetrics(Metrics.globalRegistry, perWebhook);
  }

  @Override
  public synchronized void bind(WebhookBatcher batcher) {
    if (perWebhook) return;
    aggregate = register(batcher, Tags.empty(), WebhookBatcher::stats);
  }

  /** Register the meters and gauges of one queue or of all of them; none if any of them fails. */
  private <T> Meters register(T obj, Tags tags, Function<T, WebhookBatcher.Stats> stats) {
    List<Meter> all = new ArrayList<>();
    try {
      Meters m = new Meters(tags, all);
      gauges(all, obj, tags, stats);
      return m;
    } catch (Throwable t) {
      try {
        removeAll(all);
      } catch (RuntimeException e) {
        t.addSuppressed(e);
      }
      throw t;
    }
  }

  /** Add the pending, in-flight and oldest-age gauges of one queue or of all of them. */
  private <T> void gauges(
      List<Meter> all, T obj, Tags tags, Function<T, WebhookBatcher.Stats> stats) {
    ToDoubleFunction<T> pending = o -> stats.apply(o).pending();
    ToDoubleFunction<T> inFlight = o -> stats.apply(o).inFlight();
    ToDoubleFunction<T> oldest = o -> stats.apply(o).oldestAgeMillis();
    all.add(
        Gauge.builder(PREFIX + "pending", obj, pending)
            .description("Events waiting for a batch")
            .baseUnit("events")
            .tags(tags)
            .strongReference(true)
            .register(registry));
    all.add(
        Gauge.builder(PREFIX + "in.flight", obj, inFlight)
            .description("Events in a batch being sent or waiting to be retried")
            .baseUnit("events")
            .tags(tags)
            .strongReference(true)
            .register(registry));
    all.add(
        TimeGauge.builder(PREFIX + "oldest.age", obj, TimeUnit.MILLISECONDS, oldest)
            .description("How long the oldest undelivered event has waited")
            .tags(tags)
            .strongReference(true)
            .register(registry));
  }

  static Tags tags(BatchQueue q) {
    return Tags.of(
        "webhook",
        q.webhookId != null ? q.webhookId : CATCH_ALL,
        "realm",
        q.realmName != null ? q.realmName : "unknown");
  }

  private Meters meters(BatchQueue q) {
    return perWebhook ? queues.get(q) : aggregate;
  }

  @Override
  public void queueCreated(BatchQueue q) {
    if (!perWebhook) return;
    queues.put(q, register(q, tags(q), BatchQueue::stats));
  }

  @Override
  public void queueRetired(BatchQueue q) {
    Meters m = perWebhook ? queues.remove(q) : null;
    if (m != null) removeAll(m.all);
  }

  @Override
  public void enqueued(BatchQueue q) {
    Meters m = meters(q);
    if (m != null) m.enqueued.increment();
  }

  @Override
  public void request(BatchQueue q, int events, int bytes, long nanos, boolean success) {
    Meters m = meters(q);
    if (m == null) return;
    m.requestEvents.record(events);
    m.requestBytes.record(bytes);
    (success ? m.success : m.failure).record(nanos, TimeUnit.NANOSECONDS);
  }

  @Override
  public void delivered(BatchQueue q, int events) {
    Meters m = meters(q);
    if (m != null) m.delivered.increment(events);
  }

  @Override
  public void dropped(BatchQueue q, DropReason reason, int events) {
    Meters m = meters(q);
    if (m != null) m.dropped.get(reason).increment(events);
  }

  @Override
  public synchronized void close() {
    List<Meter> all = new ArrayList<>();
    queues.values().forEach(m -> all.addAll(m.all));
    if (aggregate != null) all.addAll(aggregate.all);
    queues.clear();
    aggregate = null;
    removeAll(all);
  }

  /** Remove every meter, even if removing one fails; the first failure is thrown at the end. */
  private void removeAll(List<Meter> meters) {
    RuntimeException failure = null;
    for (Meter meter : meters) {
      try {
        registry.remove(meter);
      } catch (RuntimeException e) {
        if (failure == null) failure = e;
      }
    }
    if (failure != null) throw failure;
  }
}
