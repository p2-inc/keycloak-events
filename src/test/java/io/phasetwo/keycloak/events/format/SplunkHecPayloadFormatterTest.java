package io.phasetwo.keycloak.events.format;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.phasetwo.keycloak.representation.ExtendedAdminEvent;
import io.phasetwo.keycloak.representation.ExtendedAuthDetails;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.keycloak.events.admin.OperationType;
import org.keycloak.util.JsonSerialization;

public class SplunkHecPayloadFormatterTest {

  final SplunkHecPayloadFormatter formatter = new SplunkHecPayloadFormatter();
  final SplunkHecPayloadFormatterFactory factory = new SplunkHecPayloadFormatterFactory();

  static ExtendedAdminEvent userEvent(String type, String error, Map<String, String> details) {
    ExtendedAdminEvent e = new ExtendedAdminEvent();
    e.setId("ev-1");
    e.setUid("uid-1");
    e.setType("access." + type);
    e.setTime(1700000000123L);
    e.setRealmId("realm-id");
    e.setRealmName("example");
    e.setError(error);
    ExtendedAuthDetails auth = new ExtendedAuthDetails(null);
    auth.setRealmId("example");
    auth.setClientId("account-console");
    auth.setUserId("u-1");
    auth.setSessionId("s-1");
    auth.setIpAddress("192.0.2.10");
    e.setAuthDetails(auth);
    e.setDetails(details);
    return e;
  }

  static ExtendedAdminEvent adminEvent() {
    ExtendedAdminEvent e = new ExtendedAdminEvent();
    e.setId("ev-2");
    e.setType("admin.USER-CREATE");
    e.setOperationType(OperationType.CREATE);
    e.setTime(1700000000005L);
    e.setRealmId("realm-id");
    e.setRealmName("example");
    e.setResourceTypeAsString("USER");
    e.setResourcePath("users/target-id");
    ExtendedAuthDetails auth = new ExtendedAuthDetails(null);
    auth.setRealmId("master");
    auth.setClientId("admin-cli");
    auth.setUserId("admin-id");
    auth.setIpAddress("192.0.2.20");
    e.setAuthDetails(auth);
    e.setDetails(Map.of("userId", "target-id", "username", "target"));
    return e;
  }

  /** Parses stacked JSON objects the way an HEC receiver reads a batch. */
  static List<JsonNode> readStacked(byte[] body) throws Exception {
    ObjectMapper mapper =
        new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    List<JsonNode> out = new ArrayList<>();
    try (MappingIterator<JsonNode> it = mapper.readerFor(JsonNode.class).readValues(body)) {
      while (it.hasNext()) out.add(it.next());
    }
    return out;
  }

  @Test
  public void testUserEventEnvelope() throws Exception {
    ExtendedAdminEvent e =
        userEvent(
            "LOGIN_ERROR",
            "invalid_user_credentials",
            Map.of("username", "jdoe", "auth_method", "openid-connect"));
    FormattedPayload p =
        formatter.format(
            List.of(e),
            Map.of("index", "keycloak", "host", "kc-1.example.com", "header.Authorization", "x"));
    assertThat(p.contentType(), is("application/json"));
    assertThat(p.headers().isEmpty(), is(true));

    // a single event is a single JSON object
    List<JsonNode> envelopes = readStacked(p.body());
    assertThat(envelopes.size(), is(1));
    JsonNode env = envelopes.get(0);
    assertThat(p.bodyAsString().startsWith("{\"time\":1700000000.123,"), is(true));
    assertThat(env.get("time").decimalValue().toPlainString(), is("1700000000.123"));
    assertThat(env.get("host").asText(), is("kc-1.example.com"));
    assertThat(env.get("source").asText(), is("keycloak"));
    assertThat(env.get("sourcetype").asText(), is("keycloak:event"));
    assertThat(env.get("index").asText(), is("keycloak"));

    Map<String, Object> event =
        JsonSerialization.readValue(
            env.get("event").toString(), new TypeReference<Map<String, Object>>() {});
    assertThat(event.get("id"), is("ev-1"));
    assertThat(event.get("uid"), is("uid-1"));
    assertThat(event.get("type"), is("access.LOGIN_ERROR"));
    assertThat(event.get("eventName"), is("LOGIN_ERROR"));
    assertThat(event.get("category"), is("user"));
    assertThat(event.get("outcome"), is("failure"));
    assertThat(event.get("realmId"), is("realm-id"));
    assertThat(event.get("realmName"), is("example"));
    assertThat(event.get("clientId"), is("account-console"));
    assertThat(event.get("userId"), is("u-1"));
    assertThat(event.get("username"), is("jdoe"));
    assertThat(event.get("sessionId"), is("s-1"));
    assertThat(event.get("ipAddress"), is("192.0.2.10"));
    assertThat(event.get("error"), is("invalid_user_credentials"));
    assertThat(
        event.get("details"), is(Map.of("username", "jdoe", "auth_method", "openid-connect")));
    assertThat(event, not(hasKey("operationType")));
  }

  @Test
  public void testDefaultsOmitIndexAndHost() throws Exception {
    Map<String, Object> env =
        formatter.envelope(new EventView(userEvent("LOGIN", null, Map.of())), Map.of());
    assertThat(env, not(hasKey("index")));
    assertThat(env, not(hasKey("host")));
    assertThat(env.get("source"), is("keycloak"));
    assertThat(env.get("sourcetype"), is("keycloak:event"));
    Map<?, ?> event = (Map<?, ?>) env.get("event");
    assertThat(event.get("outcome"), is("success"));
    assertThat(event, not(hasKey("error")));
    assertThat(event, not(hasKey("details")));
  }

  @Test
  public void testCustomSourceAndSourcetype() throws Exception {
    Map<String, Object> env =
        formatter.envelope(
            new EventView(userEvent("LOGIN", null, Map.of())),
            Map.of("source", "idp", "sourcetype", "_json", "index", ""));
    assertThat(env.get("source"), is("idp"));
    assertThat(env.get("sourcetype"), is("_json"));
    assertThat(env, not(hasKey("index")));
  }

  @Test
  public void testAdminEvent() throws Exception {
    Map<?, ?> event =
        (Map<?, ?>) formatter.envelope(new EventView(adminEvent()), Map.of()).get("event");
    assertThat(event.get("type"), is("admin.USER-CREATE"));
    assertThat(event.get("eventName"), is("CREATE"));
    assertThat(event.get("category"), is("admin"));
    assertThat(event.get("operationType"), is("CREATE"));
    assertThat(event.get("resourceType"), is("USER"));
    assertThat(event.get("resourcePath"), is("users/target-id"));
    assertThat(event.get("authRealm"), is("master"));
    assertThat(event.get("userId"), is("admin-id"));
    assertThat(event.get("details"), is(Map.of("userId", "target-id", "username", "target")));
  }

  @Test
  public void testStackedBatch() throws Exception {
    FormattedPayload p =
        formatter.format(List.of(userEvent("LOGIN", null, Map.of()), adminEvent()), Map.of());
    String body = p.bodyAsString();
    assertThat(body.startsWith("{"), is(true));
    List<JsonNode> envelopes = readStacked(p.body());
    assertThat(envelopes.size(), is(2));
    assertThat(envelopes.get(0).get("event").get("id").asText(), is("ev-1"));
    assertThat(envelopes.get(1).get("event").get("id").asText(), is("ev-2"));
    assertThat(envelopes.get(1).get("time").decimalValue().toPlainString(), is("1700000000.005"));
  }

  @Test
  public void testArrayBodyFormat() throws Exception {
    FormattedPayload one =
        formatter.format(
            List.of(userEvent("LOGIN", null, Map.of())), Map.of("bodyFormat", "array"));
    List<Map<String, Object>> parsed =
        JsonSerialization.readValue(one.body(), new TypeReference<List<Map<String, Object>>>() {});
    assertThat(parsed.size(), is(1));
    assertThat(parsed.get(0), hasKey("event"));

    FormattedPayload two =
        formatter.format(
            List.of(userEvent("LOGIN", null, Map.of()), adminEvent()),
            Map.of("bodyFormat", "array"));
    parsed =
        JsonSerialization.readValue(two.body(), new TypeReference<List<Map<String, Object>>>() {});
    assertThat(parsed.size(), is(2));
  }

  @Test
  public void testRetryPolicy() {
    for (int s : new int[] {400, 401, 403, 413}) assertThat(formatter.isRetryable(s), is(false));
    for (int s : new int[] {408, 429, 500, 503}) assertThat(formatter.isRetryable(s), is(true));
  }

  @Test
  public void testValidateConfig() {
    factory.validateConfig(Map.of());
    factory.validateConfig(
        Map.of(
            "index", "main",
            "sourcetype", "keycloak:event",
            "source", "keycloak",
            "host", "kc.example.com",
            "bodyFormat", "array"));
    factory.validateConfig(Map.of("index", "", "bodyFormat", ""));
    factory.validateConfig(Map.of("index", "sec-events_2"));
    assertThrows(
        IllegalArgumentException.class, () -> factory.validateConfig(Map.of("index", "Main")));
    assertThrows(
        IllegalArgumentException.class, () -> factory.validateConfig(Map.of("index", "_internal")));
    assertThrows(
        IllegalArgumentException.class, () -> factory.validateConfig(Map.of("index", "a b")));
    assertThrows(
        IllegalArgumentException.class,
        () -> factory.validateConfig(Map.of("bodyFormat", "ndjson")));
    assertThrows(
        IllegalArgumentException.class, () -> factory.validateConfig(Map.of("sourcetype", "  ")));
  }

  @Test
  public void testFactory() {
    assertThat(factory.getId(), is("splunk-hec"));
    assertThat(factory.create(null) instanceof SplunkHecPayloadFormatter, is(true));
    assertThat(factory.getConfigProperties().size(), is(5));
    assertThat(factory.isSecretConfig("index"), is(false));
  }
}
