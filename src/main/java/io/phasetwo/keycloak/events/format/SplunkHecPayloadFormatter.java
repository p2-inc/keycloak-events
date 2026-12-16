package io.phasetwo.keycloak.events.format;

import com.google.common.base.Strings;
import io.phasetwo.keycloak.representation.ExtendedAdminEvent;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.keycloak.util.JsonSerialization;

/**
 * Formats events for a Splunk HTTP Event Collector (HEC) {@code /services/collector/event}
 * endpoint, authenticated with an {@code Authorization: Splunk <token>} header. HEC-compatible
 * receivers that implement the same protocol accept the same payload.
 *
 * <p>Each event becomes an HEC event envelope: {@code time} (epoch seconds with a millisecond
 * fraction), the configured {@code host}, {@code source}, {@code sourcetype} and {@code index}, and
 * the Keycloak event as a flat JSON object under {@code event}. Several events in one request are
 * either stacked one after the other ({@code stacked}, HEC's batch protocol) or wrapped in a JSON
 * array ({@code array}), which Splunk also accepts and some HEC-compatible receivers require.
 */
public class SplunkHecPayloadFormatter implements WebhookPayloadFormatter {

  static final String CONFIG_SOURCETYPE = "sourcetype";
  static final String CONFIG_SOURCE = "source";
  static final String CONFIG_INDEX = "index";
  static final String CONFIG_HOST = "host";
  static final String CONFIG_BODY_FORMAT = "bodyFormat";

  static final String DEFAULT_SOURCETYPE = "keycloak:event";
  static final String DEFAULT_SOURCE = "keycloak";

  static final String BODY_FORMAT_STACKED = "stacked";
  static final String BODY_FORMAT_ARRAY = "array";
  static final String DEFAULT_BODY_FORMAT = BODY_FORMAT_STACKED;

  /**
   * Splunk's default HEC {@code max_content_length} is 1 MB, and an envelope is a few KB at most.
   */
  static final int MAX_BATCH = 100;

  /**
   * Status codes HEC returns for requests that won't succeed as-is: bad payload or index, missing or
   * invalid/disabled token, payload too large.
   */
  static final Set<Integer> NON_RETRYABLE = Set.of(400, 401, 403, 413);

  @Override
  public FormattedPayload format(List<ExtendedAdminEvent> events, Map<String, String> config)
      throws IOException {
    List<Map<String, Object>> envelopes = new ArrayList<>(events.size());
    for (ExtendedAdminEvent e : events) envelopes.add(envelope(new EventView(e), config));
    if (BODY_FORMAT_ARRAY.equals(bodyFormat(config))) {
      return FormattedPayload.json(JsonSerialization.writeValueAsString(envelopes));
    }
    StringBuilder sb = new StringBuilder();
    for (Map<String, Object> envelope : envelopes) {
      if (sb.length() > 0) sb.append('\n');
      sb.append(JsonSerialization.writeValueAsString(envelope));
    }
    return FormattedPayload.json(sb.toString());
  }

  @Override
  public int maxBatchSize() {
    return MAX_BATCH;
  }

  @Override
  public boolean isRetryable(int httpStatus) {
    return !NON_RETRYABLE.contains(httpStatus);
  }

  Map<String, Object> envelope(EventView v, Map<String, String> config) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("time", epochSeconds(v.timeMillis()));
    putIfNotEmpty(m, "host", config.get(CONFIG_HOST));
    m.put("source", configOr(config, CONFIG_SOURCE, DEFAULT_SOURCE));
    m.put("sourcetype", configOr(config, CONFIG_SOURCETYPE, DEFAULT_SOURCETYPE));
    putIfNotEmpty(m, "index", config.get(CONFIG_INDEX));
    m.put("event", event(v));
    return m;
  }

  /** The Keycloak event as a flat object, using the field names of the default payload. */
  Map<String, Object> event(EventView v) {
    Map<String, Object> m = new LinkedHashMap<>();
    putIfNotNull(m, "id", v.id());
    putIfNotNull(m, "uid", v.uid());
    m.put("type", v.type());
    m.put("eventName", v.nativeType());
    m.put("category", v.category());
    m.put("outcome", v.isError() ? "failure" : "success");
    putIfNotNull(m, "realmId", v.realmId());
    putIfNotNull(m, "realmName", v.realmName());
    putIfNotNull(m, "clientId", v.clientId());
    putIfNotNull(m, "userId", v.userId());
    putIfNotNull(m, "username", v.username());
    putIfNotNull(m, "sessionId", v.sessionId());
    putIfNotNull(m, "ipAddress", v.ipAddress());
    if (v.isError()) m.put("error", v.error());
    if (v.isAdminEvent()) {
      putIfNotNull(m, "operationType", v.nativeType());
      putIfNotNull(m, "resourceType", v.resourceType());
      putIfNotNull(m, "resourcePath", v.resourcePath());
      putIfNotNull(m, "authRealm", v.authRealm());
    }
    if (!v.details().isEmpty()) m.put("details", v.details());
    return m;
  }

  /** HEC's default time format: epoch seconds with a millisecond fraction, e.g. 1700000000.123. */
  static BigDecimal epochSeconds(long millis) {
    return BigDecimal.valueOf(millis, 3);
  }

  static String bodyFormat(Map<String, String> config) {
    String f = config.get(CONFIG_BODY_FORMAT);
    return Strings.isNullOrEmpty(f) ? DEFAULT_BODY_FORMAT : f;
  }

  private void putIfNotNull(Map<String, Object> m, String k, Object v) {
    if (v != null) m.put(k, v);
  }

  private void putIfNotEmpty(Map<String, Object> m, String k, String v) {
    if (!Strings.isNullOrEmpty(v)) m.put(k, v);
  }

  private String configOr(Map<String, String> config, String key, String def) {
    String v = config.get(key);
    return Strings.isNullOrEmpty(v) ? def : v;
  }
}
