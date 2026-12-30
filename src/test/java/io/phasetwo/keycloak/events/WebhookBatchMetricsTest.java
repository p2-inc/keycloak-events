package io.phasetwo.keycloak.events;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.search.Search;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.phasetwo.keycloak.Helpers;
import io.phasetwo.keycloak.RecordingServer;
import io.phasetwo.keycloak.RecordingServer.Captured;
import io.phasetwo.keycloak.RecordingServer.Reply;
import io.phasetwo.keycloak.events.WebhookBatchConfig.Limits;
import io.phasetwo.keycloak.events.WebhookBatchConfig.Settings;
import io.phasetwo.keycloak.events.WebhookBatcher.BatchQueue;
import io.phasetwo.keycloak.events.WebhookBatcher.DropReason;
import io.phasetwo.keycloak.events.auth.OAuth2TokenCache;
import io.phasetwo.keycloak.events.format.DefaultPayloadFormatter;
import io.phasetwo.keycloak.events.format.FormattedPayload;
import io.phasetwo.keycloak.events.http.OutboundHttpPolicy;
import io.phasetwo.keycloak.representation.ExtendedAdminEvent;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The batcher reports queue sizes, deliveries, drops and requests, per webhook or in total. */
public class WebhookBatchMetricsTest {

  static final Duration WAIT = Duration.ofSeconds(5);
  static final String P = MicrometerWebhookBatchMetrics.PREFIX;

  RecordingServer server;
  int port;
  MeterRegistry registry;
  WebhookBatcher batcher;
  volatile Function<Captured, Reply> responder = c -> Reply.status(202);
  final DefaultPayloadFormatter formatter = new DefaultPayloadFormatter();

  @BeforeEach
  void setUp() throws Exception {
    port = Helpers.nextFreePort(18300, 18400);
    server = new RecordingServer(port).post("/hook", c -> responder.apply(c)).start();
    registry = new SimpleMeterRegistry();
  }

  @AfterEach
  void tearDown() {
    if (batcher != null) batcher.shutdown(Duration.ZERO);
    server.close();
  }

  void batcher(boolean perWebhook) {
    batcher(new MicrometerWebhookBatchMetrics(registry, perWebhook));
  }

  void batcher(WebhookBatchMetrics metrics) {
    WebhookSenderEventListenerProvider sender =
        new WebhookSenderEventListenerProvider(
            null, new WebhookSenderConfig(false, false), new OAuth2TokenCache(WAIT));
    sender.setConfig(Map.of("retry", false));
    // the test receiver is on localhost, which the default outbound policy blocks
    sender.setOutboundPolicy(OutboundHttpPolicy.builder().allowLoopback(true).build());
    batcher = new WebhookBatcher(sender, Limits.DEFAULT, 2, 2000, metrics);
  }

  WebhookBatcher.Destination destination(String webhookId) {
    Map<String, String> config = new HashMap<>(Map.of(WebhookBatchConfig.ENABLED, "true"));
    return new WebhookBatcher.Destination(
        webhookId,
        "realm-id",
        "http://localhost:" + port + "/hook",
        null,
        null,
        "none",
        null,
        null,
        config);
  }

  static ExtendedAdminEvent event(int n) {
    ExtendedAdminEvent e = new ExtendedAdminEvent();
    e.setId("e" + n);
    e.setType("access.LOGIN");
    e.setRealmId("realm-id");
    e.setRealmName("realm");
    return e;
  }

  Search search(String name, String webhook) {
    Search s = registry.find(P + name);
    return webhook == null ? s : s.tag("webhook", webhook).tag("realm", "realm");
  }

  double gauge(String name, String webhook) {
    return search(name, webhook).gauge().value();
  }

  double counter(String name, String webhook) {
    return search(name, webhook).counter().count();
  }

  void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
    assertThat(condition.getAsBoolean(), is(true));
  }

  @Test
  public void testPerWebhookMeters() throws Exception {
    batcher(true);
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
    Settings s = new Settings(2, 1_000_000, 200, 3);
    WebhookBatcher.Destination d = destination("wh-1");
    // e0, e1 go out together and block; e2-e4 queue; e5 overflows
    for (int i = 0; i < 6; i++) batcher.enqueue(d, event(i), formatter, s, null);
    server.await(WAIT, r -> true);

    assertThat(gauge("in.flight", "wh-1"), is(2.0));
    assertThat(gauge("pending", "wh-1"), is(3.0));
    assertThat(search("oldest.age", "wh-1").timeGauge(), notNullValue());
    assertThat(counter("enqueued", "wh-1"), is(5.0));
    assertThat(search("dropped", "wh-1").tag("reason", "overflow").counter().count(), is(1.0));

    release.countDown();
    await(() -> counter("delivered", "wh-1") == 5.0);
    await(() -> gauge("pending", "wh-1") == 0.0 && gauge("in.flight", "wh-1") == 0.0);
    assertThat(search("request.size", "wh-1").summary().count(), is(3L));
    assertThat(search("request.size", "wh-1").summary().max(), is(2.0));
    assertThat(search("request.bytes", "wh-1").summary().totalAmount(), greaterThan(0.0));
    assertThat(search("request", "wh-1").tag("outcome", "success").timer().count(), is(3L));

    // an idle queue's meters are removed
    batcher.retireIdleQueues(0);
    assertThat(registry.find(P + "pending").tag("webhook", "wh-1").gauge(), nullValue());
    assertThat(registry.find(P + "enqueued").tag("webhook", "wh-1").counter(), nullValue());
  }

  @Test
  public void testFailuresAreCounted() throws Exception {
    batcher(true);
    responder = c -> Reply.status(500);
    Settings s = new Settings(10, 1_000_000, 10, 100);
    batcher.enqueue(destination(null), event(0), formatter, s, null);
    // retry is off, so the first failure exhausts the retries
    await(
        () -> {
          var c =
              registry
                  .find(P + "dropped")
                  .tag("webhook", MicrometerWebhookBatchMetrics.CATCH_ALL)
                  .tag("reason", "retries_exhausted")
                  .counter();
          return c != null && c.count() == 1.0;
        });
    assertThat(
        registry
            .find(P + "request")
            .tag("webhook", MicrometerWebhookBatchMetrics.CATCH_ALL)
            .tag("outcome", "failure")
            .timer()
            .count(),
        is(1L));
  }

  @Test
  public void testPrometheusNames() throws Exception {
    PrometheusMeterRegistry prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    registry = prometheus;
    batcher(true);
    batcher.enqueue(
        destination("wh-1"), event(0), formatter, new Settings(1, 1_000_000, 10, 100), null);
    await(() -> counter("delivered", "wh-1") == 1.0);
    String scrape = prometheus.scrape();
    for (String name :
        List.of(
            "phasetwo_webhook_batch_pending_events{realm=\"realm\",webhook=\"wh-1\"}",
            "phasetwo_webhook_batch_in_flight_events{",
            "phasetwo_webhook_batch_oldest_age_seconds{",
            "phasetwo_webhook_batch_enqueued_events_total{",
            "phasetwo_webhook_batch_delivered_events_total{",
            "phasetwo_webhook_batch_dropped_events_total{realm=\"realm\",reason=\"overflow\",",
            "phasetwo_webhook_batch_request_size_events_count{",
            "phasetwo_webhook_batch_request_bytes_sum{",
            "phasetwo_webhook_batch_request_seconds_count{outcome=\"success\",realm=\"realm\",")) {
      assertThat(name, scrape.contains(name), is(true));
    }
  }

  @Test
  public void testAggregateMeters() throws Exception {
    batcher(false);
    Settings s = new Settings(10, 1_000_000, 60_000, 100);
    batcher.enqueue(destination("wh-a"), event(0), formatter, s, null);
    batcher.enqueue(destination("wh-b"), event(1), formatter, s, null);
    batcher.enqueue(destination("wh-b"), event(2), formatter, s, null);

    assertThat(gauge("pending", null), is(3.0));
    assertThat(counter("enqueued", null), is(3.0));
    // no per-webhook tags
    assertThat(registry.find(P + "pending").tagKeys("webhook").gauge(), nullValue());
  }

  @Test
  public void testShutdownCountsLossAndRemovesMeters() throws Exception {
    batcher(true);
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
    Settings s = new Settings(1, 1_000_000, 60_000, 100);
    WebhookBatcher.Destination d = destination("wh-1");
    for (int i = 0; i < 3; i++) batcher.enqueue(d, event(i), formatter, s, null);
    var dropped = search("dropped", "wh-1").tag("reason", "shutdown").counter();
    batcher.shutdown(Duration.ofMillis(200));
    release.countDown();
    assertThat(dropped.count(), is(3.0));
    assertThat(registry.getMeters(), empty());
    batcher = null;
  }

  /** A request that ends after shutdown has written off its events doesn't count them again. */
  @ParameterizedTest
  @ValueSource(ints = {202, 400, 500})
  public void testLateResultIsNotCountedAfterShutdown(int status) throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch requestDone = new CountDownLatch(1);
    AtomicInteger delivered = new AtomicInteger();
    AtomicInteger dropped = new AtomicInteger();
    batcher(
        new Delegating(new MicrometerWebhookBatchMetrics(registry, true)) {
          @Override
          public void request(BatchQueue q, int events, int bytes, long nanos, boolean success) {
            super.request(q, events, bytes, nanos, success);
            requestDone.countDown();
          }

          @Override
          public void delivered(BatchQueue q, int events) {
            delivered.addAndGet(events);
            super.delivered(q, events);
          }

          @Override
          public void dropped(BatchQueue q, DropReason reason, int events) {
            dropped.addAndGet(events);
            super.dropped(q, reason, events);
          }

          @Override
          public void close() {
            // shutdown has counted what was left; now let the request finish
            release.countDown();
            try {
              requestDone.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
              // its outcome would be counted right after the request
              Thread.sleep(100);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            super.close();
          }
        });
    responder =
        c -> {
          try {
            release.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return Reply.status(status);
        };
    Settings s = new Settings(1, 1_000_000, 60_000, 100);
    WebhookBatcher.Destination d = destination("wh-1");
    for (int i = 0; i < 3; i++) batcher.enqueue(d, event(i), formatter, s, null);
    // sent before shutdown, so its timeout is not cut to the drain deadline
    server.await(WAIT, r -> true);
    batcher.shutdown(Duration.ofMillis(50));
    batcher = null;

    assertThat(requestDone.getCount(), is(0L));
    assertThat(dropped.get(), is(3));
    assertThat(delivered.get(), is(0));
  }

  @Test
  public void testRetirementKeepsReplacementQueueMeters() throws Exception {
    CountDownLatch retiring = new CountDownLatch(1);
    CountDownLatch resume = new CountDownLatch(1);
    WebhookBatchMetrics micrometer = new MicrometerWebhookBatchMetrics(registry, true);
    // pauses the retirement of the first queue between its removal steps
    batcher(
        new Delegating(micrometer) {
          @Override
          public void queueRetired(BatchQueue q) {
            retiring.countDown();
            try {
              resume.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            super.queueRetired(q);
          }
        });
    Settings s = new Settings(10, 1_000_000, 60_000, 100);
    WebhookBatcher.Destination d = destination("wh-1");
    // create the queue, then let it go idle
    batcher.enqueue(d, event(0), formatter, new Settings(1, 1_000_000, 60_000, 100), null);
    await(() -> counter("delivered", "wh-1") == 1.0);
    await(() -> gauge("pending", "wh-1") == 0.0 && gauge("in.flight", "wh-1") == 0.0);

    CompletableFuture<Void> retire = CompletableFuture.runAsync(() -> batcher.retireIdleQueues(0));
    assertThat(retiring.await(WAIT.toMillis(), TimeUnit.MILLISECONDS), is(true));
    CompletableFuture<Void> enqueue =
        CompletableFuture.runAsync(
            () -> {
              try {
                batcher.enqueue(d, event(1), formatter, s, null);
              } catch (IOException e) {
                throw new RuntimeException(e);
              }
            });
    // give the enqueue a chance to slip in while the old queue is retiring
    Thread.sleep(200);
    resume.countDown();
    retire.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
    enqueue.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);

    assertThat(search("pending", "wh-1").gauge(), notNullValue());
    assertThat(gauge("pending", "wh-1"), is(1.0));
    assertThat(counter("enqueued", "wh-1"), is(1.0));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  public void testFormatFailureIsCounted(boolean perWebhook) throws Exception {
    batcher(perWebhook);
    String webhook = perWebhook ? "wh-1" : null;
    Settings s = new Settings(10, 1_000_000, 60_000, 100);
    WebhookBatcher.Destination d = destination("wh-1");
    DefaultPayloadFormatter failing =
        new DefaultPayloadFormatter() {
          @Override
          public FormattedPayload format(List<ExtendedAdminEvent> events, Map<String, String> c)
              throws IOException {
            throw new IOException("bad event");
          }
        };
    // the webhook's first event, before it has a queue
    try {
      batcher.enqueue(d, event(0), failing, s, null);
      throw new AssertionError("expected IOException");
    } catch (IOException expected) {
    }
    var dropped = search("dropped", webhook).tag("reason", "format_error").counter();
    assertThat(dropped, notNullValue());
    assertThat(dropped.count(), is(1.0));

    // and once it has one
    batcher.enqueue(d, event(1), formatter, s, null);
    try {
      batcher.enqueue(d, event(2), failing, s, null);
      throw new AssertionError("expected IOException");
    } catch (IOException expected) {
    }
    assertThat(dropped.count(), is(2.0));
    assertThat(counter("enqueued", webhook), is(1.0));
    assertThat(gauge("pending", webhook), is(1.0));
  }

  @Test
  public void testFailedMeterRemovalStillRetiresQueue() throws Exception {
    batcher(true);
    registry
        .config()
        .onMeterRemoved(
            m -> {
              throw new IllegalStateException("listener");
            });
    WebhookBatcher.Destination d = destination("wh-1");
    batcher.enqueue(d, event(0), formatter, new Settings(1, 1_000_000, 60_000, 100), null);
    await(() -> counter("delivered", "wh-1") == 1.0);
    await(() -> gauge("pending", "wh-1") == 0.0 && gauge("in.flight", "wh-1") == 0.0);

    batcher.retireIdleQueues(0);
    assertThat(registry.getMeters(), empty());

    // a queue left mapped but retired would make this spin forever
    Settings s = new Settings(10, 1_000_000, 60_000, 100);
    assertTimeoutPreemptively(WAIT, () -> batcher.enqueue(d, event(1), formatter, s, null));
    assertThat(gauge("pending", "wh-1"), is(1.0));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  public void testFailedMeterRegistrationStillDelivers(boolean perWebhook) throws Exception {
    registry
        .config()
        .meterFilter(
            new MeterFilter() {
              @Override
              public Meter.Id map(Meter.Id id) {
                // partway through, after some meters have been registered
                if (id.getName().equals(P + "in.flight")) throw new IllegalStateException("filter");
                return id;
              }
            });
    batcher(perWebhook);
    Settings s = new Settings(1, 1_000_000, 60_000, 100);
    batcher.enqueue(destination("wh-1"), event(0), formatter, s, null);
    server.await(WAIT, r -> true);
    await(() -> batcher.outstanding() == 0);
    // nothing is left behind that would never be updated or removed
    assertThat(registry.getMeters(), empty());
  }

  @Test
  public void testFailingMetricsDontAffectDelivery() throws Exception {
    // every call throws, including those made around a send
    WebhookBatchMetrics failing =
        (WebhookBatchMetrics)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {WebhookBatchMetrics.class},
                (proxy, method, args) -> {
                  throw new IllegalStateException(method.getName());
                });
    batcher(failing);
    Settings s = new Settings(1, 1_000_000, 60_000, 100);
    WebhookBatcher.Destination d = destination("wh-1");
    AtomicInteger requests = new AtomicInteger();
    responder = c -> Reply.status(requests.incrementAndGet() == 1 ? 500 : 202);
    // the first batch fails and is dropped, and the queue moves on to the second
    batcher.enqueue(d, event(0), formatter, s, null);
    batcher.enqueue(d, event(1), formatter, s, null);
    await(() -> requests.get() == 2 && batcher.outstanding() == 0);

    // the original format failure is what the caller sees
    DefaultPayloadFormatter bad =
        new DefaultPayloadFormatter() {
          @Override
          public FormattedPayload format(List<ExtendedAdminEvent> events, Map<String, String> c)
              throws IOException {
            throw new IOException("bad event");
          }
        };
    assertThrows(IOException.class, () -> batcher.enqueue(d, event(2), bad, s, null));
  }

  /** Passes every call on, for tests that intercept one. */
  static class Delegating implements WebhookBatchMetrics {
    final WebhookBatchMetrics d;

    Delegating(WebhookBatchMetrics d) {
      this.d = d;
    }

    @Override
    public void bind(WebhookBatcher batcher) {
      d.bind(batcher);
    }

    @Override
    public void queueCreated(BatchQueue q) {
      d.queueCreated(q);
    }

    @Override
    public void queueRetired(BatchQueue q) {
      d.queueRetired(q);
    }

    @Override
    public void enqueued(BatchQueue q) {
      d.enqueued(q);
    }

    @Override
    public void request(BatchQueue q, int events, int bytes, long nanos, boolean success) {
      d.request(q, events, bytes, nanos, success);
    }

    @Override
    public void delivered(BatchQueue q, int events) {
      d.delivered(q, events);
    }

    @Override
    public void dropped(BatchQueue q, DropReason reason, int events) {
      d.dropped(q, reason, events);
    }

    @Override
    public void close() {
      d.close();
    }
  }
}
