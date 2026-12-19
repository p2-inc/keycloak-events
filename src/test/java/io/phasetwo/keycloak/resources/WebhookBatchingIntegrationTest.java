package io.phasetwo.keycloak.resources;

import static io.phasetwo.keycloak.Helpers.addEventListener;
import static io.phasetwo.keycloak.Helpers.createUser;
import static io.phasetwo.keycloak.Helpers.removeEventListener;
import static io.phasetwo.keycloak.Helpers.urlencode;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

import com.fasterxml.jackson.core.type.TypeReference;
import io.phasetwo.keycloak.RecordingServer;
import io.phasetwo.keycloak.RecordingServer.Captured;
import io.phasetwo.keycloak.RecordingServer.Reply;
import io.phasetwo.keycloak.representation.PayloadFormatRepresentation;
import io.phasetwo.keycloak.representation.WebhookRepresentation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.jbosslog.JBossLog;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.junit.jupiter.api.Test;
import org.keycloak.broker.provider.util.LegacySimpleHttp;
import org.keycloak.util.JsonSerialization;

/** Webhooks with batching on send several events per request, and bad batch config is refused. */
@JBossLog
public class WebhookBatchingIntegrationTest extends AbstractResourceTest {

  static final Duration WAIT = Duration.ofSeconds(20);
  static final String PATH = "/batch";

  CloseableHttpClient httpClient = HttpClients.createDefault();

  String webhooksUrl() {
    return getAuthUrl() + "/realms/master/webhooks";
  }

  String token() {
    return keycloak.tokenManager().getAccessTokenString();
  }

  WebhookRepresentation webhook(String format, Map<String, String> config) {
    WebhookRepresentation rep = new WebhookRepresentation();
    rep.setEnabled(true);
    rep.setUrl("http://host.testcontainers.internal:" + WEBHOOK_SERVER_PORT + PATH);
    rep.setEventTypes(Set.of("admin.USER-CREATE"));
    rep.setPayloadFormat(format);
    rep.setAuthType("none");
    rep.setConfig(config);
    return rep;
  }

  LegacySimpleHttp.Response create(WebhookRepresentation rep) throws Exception {
    return LegacySimpleHttp.doPost(webhooksUrl(), httpClient).auth(token()).json(rep).asResponse();
  }

  String id(LegacySimpleHttp.Response created) throws Exception {
    assertThat(created.getStatus(), is(201));
    String loc = created.getFirstHeader("Location");
    return loc.substring(loc.lastIndexOf('/') + 1);
  }

  void delete(String id) throws Exception {
    if (id == null) return;
    LegacySimpleHttp.doDelete(webhooksUrl() + "/" + urlencode(id), httpClient)
        .auth(token())
        .asResponse();
  }

  // unique per run, as the container is reused between runs
  final String run = Long.toString(System.currentTimeMillis(), 36);

  void deleteUsers(String prefix) {
    keycloak
        .realm("master")
        .users()
        .search(prefix, 0, 100)
        .forEach(u -> keycloak.realm("master").users().delete(u.getId()));
  }

  /** Scrape Keycloak's metrics until they contain {@code line}. */
  String awaitMetrics(String line) throws Exception {
    long deadline = System.nanoTime() + WAIT.toNanos();
    String metrics = "";
    while (System.nanoTime() < deadline) {
      metrics =
          LegacySimpleHttp.doGet(container.getMgmtServerUrl() + "/metrics", httpClient).asString();
      if (metrics.contains(line)) return metrics;
      Thread.sleep(200);
    }
    log.infof("metrics without %s: %s", line, metrics);
    throw new AssertionError("metrics never contained " + line);
  }

  static List<Map<String, Object>> entries(Captured c) throws Exception {
    return JsonSerialization.readValue(c.body(), new TypeReference<List<Map<String, Object>>>() {});
  }

  static String createdUsername(Map<String, Object> datadogEntry) {
    Map<?, ?> kc = (Map<?, ?>) datadogEntry.get("keycloak");
    return (String) ((Map<?, ?>) kc.get("details")).get("username");
  }

  @Test
  public void testInvalidBatchConfigIsRefused() throws Exception {
    Map<String, Map<String, String>> invalid = new HashMap<>();
    invalid.put("google-secops", Map.of("batch.enabled", "true"));
    invalid.put("datadog", Map.of("batch.enabled", "true", "batch.maxEvents", "1001"));
    invalid.put("azure-sentinel", Map.of("batch.size", "10"));
    for (Map.Entry<String, Map<String, String>> e : invalid.entrySet()) {
      LegacySimpleHttp.Response r = create(webhook(e.getKey(), e.getValue()));
      assertThat(e.getKey(), r.getStatus(), is(400));
    }
  }

  @Test
  public void testFormatsListBatchLimits() throws Exception {
    List<PayloadFormatRepresentation> formats =
        LegacySimpleHttp.doGet(webhooksUrl() + "/formats", httpClient)
            .auth(token())
            .asJson(new TypeReference<List<PayloadFormatRepresentation>>() {});
    Map<String, PayloadFormatRepresentation> byId = new HashMap<>();
    formats.forEach(f -> byId.put(f.getId(), f));
    assertThat(byId.get("datadog").getMaxBatchSize(), is(1000));
    assertThat(byId.get("datadog").getMaxBatchBytes(), is(5_000_000));
    assertThat(byId.get("azure-sentinel").getMaxBatchBytes(), is(1024 * 1024));
    assertThat(byId.get("default").getMaxBatchSize(), is(1000));
    assertThat(byId.get("default").getMaxBatchBytes(), nullValue());
    assertThat(byId.get("google-secops").getMaxBatchSize(), nullValue());
  }

  @Test
  public void testEventsAreSentInBatches() throws Exception {
    addEventListener(keycloak, "master", "ext-event-webhook");
    String id = null;
    try (RecordingServer receiver =
        new RecordingServer(WEBHOOK_SERVER_PORT).post(PATH, c -> Reply.json(202, "{}")).start()) {
      // full at three events; the wait is long enough that only size can trigger the send
      id =
          id(
              create(
                  webhook(
                      "datadog",
                      Map.of(
                          "batch.enabled", "true",
                          "batch.maxEvents", "3",
                          "batch.maxWaitMs", "120000"))));

      String prefix = "batch-user-" + run + "-";
      for (int i = 0; i < 3; i++) createUser(keycloak, "master", prefix + i);
      Captured c = receiver.await(WAIT, r -> true);
      log.infof("batched request body: %s", c.bodyAsString());
      List<String> usernames = new ArrayList<>();
      for (Map<String, Object> entry : entries(c)) usernames.add(createdUsername(entry));
      assertThat(usernames, containsInAnyOrder(prefix + 0, prefix + 1, prefix + 2));

      // the batch shows up in Keycloak's metrics
      String delivered =
          "phasetwo_webhook_batch_delivered_events_total{realm=\"master\",webhook=\""
              + id
              + "\"} 3.0";
      String metrics = awaitMetrics(delivered);
      assertThat(
          metrics.contains(
              "phasetwo_webhook_batch_request_size_events_max{realm=\"master\",webhook=\""
                  + id
                  + "\"} 3.0"),
          is(true));
      assertThat(
          metrics.contains(
              "phasetwo_webhook_batch_pending_events{realm=\"master\",webhook=\"" + id + "\"} 0.0"),
          is(true));
    } finally {
      delete(id);
      deleteUsers("batch-user-" + run);
      removeEventListener(keycloak, "master", "ext-event-webhook");
    }
  }

  @Test
  public void testPartialBatchIsSentAfterMaxWait() throws Exception {
    addEventListener(keycloak, "master", "ext-event-webhook");
    String id = null;
    try (RecordingServer receiver =
        new RecordingServer(WEBHOOK_SERVER_PORT).post(PATH, c -> Reply.status(200)).start()) {
      id =
          id(
              create(
                  webhook(
                      null,
                      Map.of(
                          "batch.enabled", "true",
                          "batch.maxEvents", "50",
                          "batch.maxWaitMs", "1000"))));

      createUser(keycloak, "master", "batch-wait-user-" + run);
      Captured c = receiver.await(WAIT, r -> true);
      // the default format sends an array when batching
      List<Map<String, Object>> events = entries(c);
      assertThat(events.size(), is(1));
      assertThat(events.get(0).get("type"), is("admin.USER-CREATE"));
    } finally {
      delete(id);
      deleteUsers("batch-wait-user-" + run);
      removeEventListener(keycloak, "master", "ext-event-webhook");
    }
  }
}
