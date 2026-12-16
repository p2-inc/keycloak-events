package io.phasetwo.keycloak.events.format;

import io.phasetwo.keycloak.events.WebhookBatchConfig;
import io.phasetwo.keycloak.representation.ExtendedAdminEvent;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.keycloak.util.JsonSerialization;

/**
 * The historical keycloak-events payload: the event serialized as JSON, exactly as it was before
 * payload formats existed. A webhook with batching on gets a JSON array of events instead, even
 * when a request carries only one.
 */
public class DefaultPayloadFormatter implements WebhookPayloadFormatter {

  /** Events per request when batching. */
  static final int MAX_BATCH = 1000;

  @Override
  public FormattedPayload format(List<ExtendedAdminEvent> events, Map<String, String> config)
      throws IOException {
    if (events.isEmpty()) {
      throw new IllegalArgumentException("no events to format");
    }
    if (events.size() == 1 && !WebhookBatchConfig.isEnabled(config)) {
      return formatEvent(events.get(0));
    }
    return FormattedPayload.json(JsonSerialization.writeValueAsString(events));
  }

  @Override
  public int maxBatchSize() {
    return MAX_BATCH;
  }

  /**
   * Serialize any event object the way webhooks always have. Used for ext-event-http, which sends
   * Keycloak's own event representations when no format is configured.
   *
   * @param event the event object
   * @return the JSON payload
   * @throws IOException if the event can't be serialized
   */
  public FormattedPayload formatEvent(Object event) throws IOException {
    return FormattedPayload.json(JsonSerialization.writeValueAsString(event));
  }
}
