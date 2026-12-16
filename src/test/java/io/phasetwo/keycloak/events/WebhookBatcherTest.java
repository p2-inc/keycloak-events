package io.phasetwo.keycloak.events;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

import com.fasterxml.jackson.core.type.TypeReference;
import io.phasetwo.keycloak.Helpers;
import io.phasetwo.keycloak.RecordingServer;
import io.phasetwo.keycloak.RecordingServer.Captured;
import io.phasetwo.keycloak.RecordingServer.Reply;
import io.phasetwo.keycloak.events.WebhookBatchConfig.Limits;
import io.phasetwo.keycloak.events.WebhookBatchConfig.Settings;
import io.phasetwo.keycloak.events.auth.OAuth2TokenCache;
import io.phasetwo.keycloak.events.format.DefaultPayloadFormatter;
import io.phasetwo.keycloak.events.format.WebhookPayloadFormatter;
import io.phasetwo.keycloak.events.http.OutboundHttpPolicy;
import io.phasetwo.keycloak.representation.ExtendedAdminEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.util.JsonSerialization;

/** Batches are sized, timed, ordered, retried, split and drained as configured. */
public class WebhookBatcherTest {

  static final Duration WAIT = Duration.ofSeconds(5);
  static final Map<String, String> BATCH_CONFIG = Map.of(WebhookBatchConfig.ENABLED, "true");

  /** The receiver is on this host. */
  static final OutboundHttpPolicy LOOPBACK =
      OutboundHttpPolicy.builder().allowLoopback(true).build();

  RecordingServer server;
  int port;
  WebhookBatcher batcher;
  volatile Function<Captured, Reply> responder = c -> Reply.status(202);
  final WebhookPayloadFormatter formatter = new DefaultPayloadFormatter();

  @BeforeEach
  void setUp() throws Exception {
    port = Helpers.nextFreePort(18200, 18300);
    server = new RecordingServer(port).post("/hook", c -> responder.apply(c)).start();
  }

  @AfterEach
  void tearDown() {
    if (batcher != null) batcher.shutdown(Duration.ZERO);
    server.close();
  }

  WebhookBatcher batcher() {
    return batcher(LOOPBACK);
  }

  WebhookBatcher batcher(OutboundHttpPolicy policy) {
    WebhookSenderEventListenerProvider sender =
        new WebhookSenderEventListenerProvider(
            null, new WebhookSenderConfig(false, false), new OAuth2TokenCache(WAIT));
    // fast retries
    Map<String, Object> retry = new HashMap<>();
    retry.put("backoffInitialInterval", 50);
    retry.put("backoffMultiplier", 1.5);
    retry.put("backoffRandomizationFactor", 0.0);
    retry.put("backoffMaxElapsedTime", 1000);
    sender.setConfig(retry);
    sender.setOutboundPolicy(policy);
    batcher = new WebhookBatcher(sender, Limits.DEFAULT, 2, 2000);
    return batcher;
  }

  WebhookBatcher.Destination destination(Map<String, String> config) {
    Map<String, String> c = new HashMap<>(BATCH_CONFIG);
    c.putAll(config);
    return new WebhookBatcher.Destination(
        null, "realm-id", "http://localhost:" + port + "/hook", null, null, "none", null, null, c);
  }

  static ExtendedAdminEvent event(int n) {
    ExtendedAdminEvent e = new ExtendedAdminEvent();
    e.setId("e" + n);
    e.setUid("u" + n);
    e.setType("access.LOGIN");
    e.setRealmId("realm-id");
    e.setRealmName("realm");
    e.setTime(1700000000000L + n);
    return e;
  }

  void enqueue(WebhookBatcher.Destination d, Settings s, int from, int to) throws Exception {
    for (int i = from; i < to; i++) batcher.enqueue(d, event(i), formatter, s, null);
  }

  static List<String> ids(Captured c) throws Exception {
    List<Map<String, Object>> events =
        JsonSerialization.readValue(c.body(), new TypeReference<List<Map<String, Object>>>() {});
    List<String> ids = new ArrayList<>();
    for (Map<String, Object> e : events) ids.add((String) e.get("id"));
    return ids;
  }

  /** The receiver records a request before the batcher hears back, so poll. */
  void awaitOutstanding(int n) throws InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (batcher.outstanding() != n && System.nanoTime() < deadline) Thread.sleep(10);
    assertThat(batcher.outstanding(), is(n));
  }

  static Settings settings(int maxEvents, int maxBytes, long maxWaitMillis, int maxQueued) {
    return new Settings(maxEvents, maxBytes, maxWaitMillis, maxQueued);
  }

  @Test
  public void testFlushesWhenFull() throws Exception {
    batcher();
    Settings s = settings(3, 1_000_000, 60_000, 100);
    enqueue(destination(Map.of()), s, 0, 6);
    assertThat(ids(server.await(WAIT, c -> true)), contains("e0", "e1", "e2"));
    assertThat(ids(server.await(WAIT, c -> true)), contains("e3", "e4", "e5"));
    awaitOutstanding(0);
  }

  @Test
  public void testFlushesAfterMaxWait() throws Exception {
    batcher();
    Settings s = settings(100, 1_000_000, 300, 100);
    long start = System.nanoTime();
    enqueue(destination(Map.of()), s, 0, 2);
    Captured c = server.await(WAIT, r -> true);
    long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    assertThat(ids(c), contains("e0", "e1"));
    assertThat(waited, greaterThanOrEqualTo(250L));
  }

  @Test
  public void testBatchedBodyIsAnArrayEvenForOneEvent() throws Exception {
    batcher();
    enqueue(destination(Map.of()), settings(10, 1_000_000, 50, 100), 0, 1);
    Captured c = server.await(WAIT, r -> true);
    assertThat(c.bodyAsString().startsWith("["), is(true));
    assertThat(ids(c), contains("e0"));
  }

  @Test
  public void testSplitsByBytes() throws Exception {
    batcher();
    int one = formatter.format(List.of(event(0)), BATCH_CONFIG).body().length;
    // room for two events per request
    Settings s = settings(100, one * 2 + 10, 50, 100);
    enqueue(destination(Map.of()), s, 0, 5);
    List<String> all = new ArrayList<>();
    while (all.size() < 5) {
      Captured c = server.await(WAIT, r -> true);
      assertThat(c.body().length, lessThanOrEqualTo(s.maxBytes()));
      all.addAll(ids(c));
    }
    assertThat(all, contains("e0", "e1", "e2", "e3", "e4"));
  }

  @Test
  public void testRetriesTheSameBatchAndKeepsOrder() throws Exception {
    batcher();
    AtomicInteger calls = new AtomicInteger();
    responder = c -> Reply.status(calls.incrementAndGet() <= 2 ? 503 : 202);
    Settings s = settings(2, 1_000_000, 50, 100);
    enqueue(destination(Map.of()), s, 0, 4);
    Captured first = server.await(WAIT, r -> true);
    Captured second = server.await(WAIT, r -> true);
    Captured third = server.await(WAIT, r -> true);
    assertThat(second.bodyAsString(), is(first.bodyAsString()));
    assertThat(third.bodyAsString(), is(first.bodyAsString()));
    assertThat(ids(third), contains("e0", "e1"));
    assertThat(ids(server.await(WAIT, r -> true)), contains("e2", "e3"));
  }

  @Test
  public void testRejectedBatchIsDroppedAndTheNextOneSent() throws Exception {
    batcher();
    AtomicInteger calls = new AtomicInteger();
    responder = c -> Reply.status(calls.incrementAndGet() == 1 ? 400 : 202);
    // the default format retries every status; use one that doesn't retry 400
    WebhookPayloadFormatter strict =
        new DefaultPayloadFormatter() {
          @Override
          public boolean isRetryable(int httpStatus) {
            return httpStatus >= 500;
          }
        };
    Settings s = settings(2, 1_000_000, 50, 100);
    WebhookBatcher.Destination d = destination(Map.of());
    for (int i = 0; i < 4; i++) batcher.enqueue(d, event(i), strict, s, null);
    assertThat(ids(server.await(WAIT, r -> true)), contains("e0", "e1"));
    assertThat(ids(server.await(WAIT, r -> true)), contains("e2", "e3"));
    Thread.sleep(200);
    assertThat(server.drain(), empty());
  }

  @Test
  public void testRedirectIsDroppedAndNotRetried() throws Exception {
    batcher();
    AtomicInteger calls = new AtomicInteger();
    responder = c -> Reply.status(calls.incrementAndGet() == 1 ? 302 : 202);
    Settings s = settings(2, 1_000_000, 50, 100);
    enqueue(destination(Map.of()), s, 0, 4);
    assertThat(ids(server.await(WAIT, r -> true)), contains("e0", "e1"));
    assertThat(ids(server.await(WAIT, r -> true)), contains("e2", "e3"));
    Thread.sleep(200);
    assertThat(server.drain(), empty());
  }

  @Test
  public void testRefusedDestinationIsDroppedAndNotRetried() throws Exception {
    // the default policy refuses loopback, so nothing reaches the receiver
    batcher(OutboundHttpPolicy.defaults());
    enqueue(destination(Map.of()), settings(2, 1_000_000, 50, 100), 0, 4);
    // retries would keep a batch outstanding for backoffMaxElapsedTime (1s)
    long start = System.nanoTime();
    awaitOutstanding(0);
    assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), lessThan(1000L));
    assertThat(server.drain(), empty());
  }

  @Test
  public void testPayloadTooLargeIsSplit() throws Exception {
    batcher();
    responder =
        c -> {
          try {
            return Reply.status(ids(c).size() > 2 ? 413 : 202);
          } catch (Exception e) {
            return Reply.status(500);
          }
        };
    Settings s = settings(8, 1_000_000, 50, 100);
    enqueue(destination(Map.of()), s, 0, 8);
    List<String> delivered = new ArrayList<>();
    while (delivered.size() < 8) {
      Captured c = server.await(WAIT, r -> true);
      if (ids(c).size() <= 2) delivered.addAll(ids(c));
    }
    assertThat(delivered, contains("e0", "e1", "e2", "e3", "e4", "e5", "e6", "e7"));
  }

  @Test
  public void testFullQueueDropsNewEvents() throws Exception {
    batcher();
    CountDownLatch release = new CountDownLatch(1);
    responder =
        c -> {
          try {
            release.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return Reply.status(202);
        };
    Settings s = settings(1, 1_000_000, 50, 3);
    // e0 goes out and blocks; e1-e3 fill the queue; e4-e5 are dropped
    WebhookBatcher.Destination d = destination(Map.of());
    batcher.enqueue(d, event(0), formatter, s, null);
    server.await(WAIT, r -> true);
    enqueue(d, s, 1, 6);
    assertThat(batcher.outstanding(), is(4));
    release.countDown();
    List<String> delivered = new ArrayList<>();
    for (int i = 0; i < 3; i++) delivered.addAll(ids(server.await(WAIT, r -> true)));
    assertThat(delivered, contains("e1", "e2", "e3"));
    Thread.sleep(200);
    assertThat(server.drain(), empty());
  }

  @Test
  public void testDifferentDestinationsAreNotMixed() throws Exception {
    batcher();
    Settings s = settings(10, 1_000_000, 100, 100);
    WebhookBatcher.Destination a = destination(Map.of("tags", "a"));
    WebhookBatcher.Destination b = destination(Map.of("tags", "b"));
    batcher.enqueue(a, event(0), formatter, s, null);
    batcher.enqueue(a, event(1), formatter, s, null);
    batcher.enqueue(b, event(2), formatter, s, null);
    batcher.enqueue(a, event(3), formatter, s, null);
    // same catch-all queue: sent in order, split where the destination changes
    assertThat(ids(server.await(WAIT, r -> true)), contains("e0", "e1"));
    assertThat(ids(server.await(WAIT, r -> true)), contains("e2"));
    assertThat(ids(server.await(WAIT, r -> true)), contains("e3"));
  }

  @Test
  public void testShutdownSendsWhatIsQueued() throws Exception {
    batcher();
    Settings s = settings(100, 1_000_000, 60_000, 100);
    enqueue(destination(Map.of()), s, 0, 5);
    Thread.sleep(100);
    assertThat(server.drain(), empty());
    batcher.shutdown(WAIT);
    assertThat(batcher.outstanding(), is(0));
    assertThat(ids(server.await(WAIT, r -> true)), contains("e0", "e1", "e2", "e3", "e4"));
    batcher = null;
  }

  @Test
  public void testShutdownRetriesAWaitingBatchOnce() throws Exception {
    WebhookBatcher b = batcher();
    WebhookSenderEventListenerProvider slow =
        new WebhookSenderEventListenerProvider(
            null, new WebhookSenderConfig(false, false), new OAuth2TokenCache(WAIT));
    // a retry far in the future
    slow.setConfig(Map.of("backoffInitialInterval", 60_000, "backoffRandomizationFactor", 0.0));
    slow.setOutboundPolicy(LOOPBACK);
    b.shutdown(Duration.ZERO);
    batcher = new WebhookBatcher(slow, Limits.DEFAULT, 2, 2000);
    AtomicInteger calls = new AtomicInteger();
    responder = c -> Reply.status(calls.incrementAndGet() == 1 ? 503 : 202);
    enqueue(destination(Map.of()), settings(10, 1_000_000, 10, 100), 0, 2);
    server.await(WAIT, r -> true);
    Thread.sleep(100);
    long start = System.nanoTime();
    batcher.shutdown(WAIT);
    assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), lessThan(2000L));
    assertThat(ids(server.await(WAIT, r -> true)), contains("e0", "e1"));
    assertThat(batcher.outstanding(), is(0));
    batcher = null;
  }

  @Test
  public void testShutdownGivesUpAtTheTimeout() throws Exception {
    batcher();
    CountDownLatch release = new CountDownLatch(1);
    responder =
        c -> {
          try {
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return Reply.status(202);
        };
    enqueue(destination(Map.of()), settings(10, 1_000_000, 60_000, 100), 0, 3);
    long start = System.nanoTime();
    batcher.shutdown(Duration.ofMillis(500));
    long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    release.countDown();
    assertThat(took, greaterThanOrEqualTo(450L));
    assertThat(took, lessThan(2000L));
    batcher = null;
  }

  @Test
  public void testEventsAfterShutdownAreDropped() throws Exception {
    batcher();
    batcher.shutdown(Duration.ZERO);
    enqueue(destination(Map.of()), settings(1, 1_000_000, 10, 100), 0, 1);
    assertThat(batcher.outstanding(), is(0));
    Thread.sleep(200);
    assertThat(server.drain(), empty());
    batcher = null;
  }
}
