package io.phasetwo.keycloak.events;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.phasetwo.keycloak.events.WebhookBatchConfig.Limits;
import io.phasetwo.keycloak.events.WebhookBatchConfig.Settings;
import io.phasetwo.keycloak.events.format.AzureSentinelPayloadFormatter;
import io.phasetwo.keycloak.events.format.DatadogPayloadFormatter;
import io.phasetwo.keycloak.events.format.DefaultPayloadFormatter;
import io.phasetwo.keycloak.events.format.GoogleSecOpsPayloadFormatter;
import io.phasetwo.keycloak.events.format.WebhookPayloadFormatter;
import java.util.Map;
import org.junit.jupiter.api.Test;

public class WebhookBatchConfigTest {

  static final WebhookPayloadFormatter DATADOG = new DatadogPayloadFormatter();

  static String invalid(Map<String, String> config, WebhookPayloadFormatter formatter) {
    return assertThrows(
            IllegalArgumentException.class,
            () -> WebhookBatchConfig.validate(config, "f", formatter))
        .getMessage();
  }

  @Test
  public void testEnabled() {
    assertThat(WebhookBatchConfig.isEnabled(null), is(false));
    assertThat(WebhookBatchConfig.isEnabled(Map.of()), is(false));
    assertThat(WebhookBatchConfig.isEnabled(Map.of("batch.enabled", "TRUE")), is(true));
    assertThat(WebhookBatchConfig.isEnabled(Map.of("batch.enabled", "false")), is(false));
  }

  @Test
  public void testValidation() {
    assertDoesNotThrow(() -> WebhookBatchConfig.validate(Map.of(), null, DATADOG));
    assertDoesNotThrow(
        () ->
            WebhookBatchConfig.validate(
                Map.of("batch.enabled", "true", "batch.maxEvents", "1000"), "datadog", DATADOG));
    assertThat(invalid(Map.of("batch.size", "10"), DATADOG), containsString("unknown"));
    assertThat(invalid(Map.of("batch.enabled", "yes"), DATADOG), containsString("true or false"));
    assertThat(invalid(Map.of("batch.maxEvents", "0"), DATADOG), containsString("positive"));
    assertThat(invalid(Map.of("batch.maxBytes", "lots"), DATADOG), containsString("positive"));
    assertThat(invalid(Map.of("batch.maxWaitMs", "300001"), DATADOG), containsString("at most"));
    assertThat(
        invalid(Map.of("batch.enabled", "true", "batch.maxEvents", "1001"), DATADOG),
        containsString("at most 1000"));
    assertThat(
        invalid(Map.of("batch.enabled", "true", "batch.maxBytes", "5000001"), DATADOG),
        containsString("at most 5000000"));
    // values are checked even when batching is off, the format only when it's on
    assertDoesNotThrow(
        () ->
            WebhookBatchConfig.validate(
                Map.of("batch.maxEvents", "5"),
                "google-secops",
                new GoogleSecOpsPayloadFormatter()));
    assertThat(
        invalid(Map.of("batch.enabled", "true"), new GoogleSecOpsPayloadFormatter()),
        containsString("doesn't support batching"));
  }

  @Test
  public void testDefaultSettings() {
    Settings s =
        WebhookBatchConfig.settings(
            Map.of("batch.enabled", "true"), new AzureSentinelPayloadFormatter(), Limits.DEFAULT);
    assertThat(s.maxEvents(), is(100));
    assertThat(s.maxBytes(), is((int) (1024 * 1024 * 0.9)));
    assertThat(s.maxWaitMillis(), is(5000L));
    assertThat(s.maxQueued(), is(10_000));

    // no format limit: the server's
    s =
        WebhookBatchConfig.settings(
            Map.of("batch.enabled", "true"), new DefaultPayloadFormatter(), Limits.DEFAULT);
    assertThat(s.maxBytes(), is(Limits.DEFAULT.maxBytes()));
  }

  @Test
  public void testServerLimitsCapSettings() {
    Map<String, String> config =
        Map.of(
            "batch.enabled", "true",
            "batch.maxEvents", "900",
            "batch.maxBytes", "4000000",
            "batch.maxWaitMs", "1000",
            "batch.maxQueued", "50000");
    Settings s = WebhookBatchConfig.settings(config, DATADOG, new Limits(500, 1_000_000, 2000));
    assertThat(s.maxEvents(), is(500));
    assertThat(s.maxBytes(), is(1_000_000));
    assertThat(s.maxWaitMillis(), is(1000L));
    assertThat(s.maxQueued(), is(2000));
  }

  @Test
  public void testSettingsRequireEnabled() {
    assertThrows(
        IllegalArgumentException.class,
        () -> WebhookBatchConfig.settings(Map.of(), DATADOG, Limits.DEFAULT));
  }
}
