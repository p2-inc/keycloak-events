package io.phasetwo.keycloak.events.format;

import com.google.auto.service.AutoService;
import com.google.common.base.Strings;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.keycloak.models.KeycloakSession;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;

/** Registers {@link SplunkHecPayloadFormatter} as the {@code splunk-hec} payload format. */
@AutoService(WebhookPayloadFormatterFactory.class)
public class SplunkHecPayloadFormatterFactory implements WebhookPayloadFormatterFactory {

  public static final String PROVIDER_ID = "splunk-hec";

  /** Splunk index names: lowercase letters, digits, underscores and hyphens, not leading _ or -. */
  static final Pattern INDEX_NAME = Pattern.compile("[a-z0-9][a-z0-9_-]*");

  // stateless and thread-safe, so one instance serves every session
  private final SplunkHecPayloadFormatter formatter = new SplunkHecPayloadFormatter();

  @Override
  public WebhookPayloadFormatter create(KeycloakSession session) {
    return formatter;
  }

  @Override
  public String getId() {
    return PROVIDER_ID;
  }

  @Override
  public String getHelpText() {
    return "Splunk HTTP Event Collector (POST https://<host>:8088/services/collector/event) and"
        + " HEC-compatible receivers. Use authType 'headers' with config header.Authorization set"
        + " to 'Splunk <token>'. Each event is an HEC event envelope with the Keycloak event as a"
        + " flat JSON object under 'event'.";
  }

  @Override
  public List<ProviderConfigProperty> getConfigProperties() {
    return ProviderConfigurationBuilder.create()
        .property()
        .name(SplunkHecPayloadFormatter.CONFIG_SOURCETYPE)
        .label("Sourcetype")
        .helpText("The HEC sourcetype metadata.")
        .type(ProviderConfigProperty.STRING_TYPE)
        .defaultValue(SplunkHecPayloadFormatter.DEFAULT_SOURCETYPE)
        .add()
        .property()
        .name(SplunkHecPayloadFormatter.CONFIG_SOURCE)
        .label("Source")
        .helpText("The HEC source metadata.")
        .type(ProviderConfigProperty.STRING_TYPE)
        .defaultValue(SplunkHecPayloadFormatter.DEFAULT_SOURCE)
        .add()
        .property()
        .name(SplunkHecPayloadFormatter.CONFIG_INDEX)
        .label("Index")
        .helpText(
            "The Splunk index. Omitted when empty, so the token's default index is used. Must be"
                + " one the token is allowed to write to.")
        .type(ProviderConfigProperty.STRING_TYPE)
        .add()
        .property()
        .name(SplunkHecPayloadFormatter.CONFIG_HOST)
        .label("Host")
        .helpText("The HEC host metadata. Omitted when empty, so the receiver sets it.")
        .type(ProviderConfigProperty.STRING_TYPE)
        .add()
        .property()
        .name(SplunkHecPayloadFormatter.CONFIG_BODY_FORMAT)
        .label("Body format")
        .helpText(
            "How event envelopes are written: 'stacked' (JSON objects one after the other, HEC's"
                + " batch protocol) or 'array' (a JSON array of envelopes, for receivers that"
                + " require one).")
        .type(ProviderConfigProperty.LIST_TYPE)
        .options(
            SplunkHecPayloadFormatter.BODY_FORMAT_STACKED,
            SplunkHecPayloadFormatter.BODY_FORMAT_ARRAY)
        .defaultValue(SplunkHecPayloadFormatter.DEFAULT_BODY_FORMAT)
        .add()
        .build();
  }

  @Override
  public void validateConfig(Map<String, String> config) {
    String index = config.get(SplunkHecPayloadFormatter.CONFIG_INDEX);
    if (!Strings.isNullOrEmpty(index) && !INDEX_NAME.matcher(index).matches()) {
      throw new IllegalArgumentException(
          "index must contain only lowercase letters, digits, underscores and hyphens, and start"
              + " with a letter or digit");
    }
    String bodyFormat = config.get(SplunkHecPayloadFormatter.CONFIG_BODY_FORMAT);
    if (!Strings.isNullOrEmpty(bodyFormat)
        && !SplunkHecPayloadFormatter.BODY_FORMAT_STACKED.equals(bodyFormat)
        && !SplunkHecPayloadFormatter.BODY_FORMAT_ARRAY.equals(bodyFormat)) {
      throw new IllegalArgumentException("bodyFormat must be 'stacked' or 'array'");
    }
    for (String key :
        List.of(
            SplunkHecPayloadFormatter.CONFIG_SOURCETYPE,
            SplunkHecPayloadFormatter.CONFIG_SOURCE,
            SplunkHecPayloadFormatter.CONFIG_HOST)) {
      String v = config.get(key);
      if (v != null && !v.isEmpty() && v.isBlank()) {
        throw new IllegalArgumentException(key + " cannot be blank");
      }
    }
  }
}
