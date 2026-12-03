package io.phasetwo.keycloak.events;

import io.phasetwo.keycloak.events.format.WebhookPayloadFormatter;
import java.util.Map;
import java.util.Set;

/**
 * The {@code batch.*} entries of a webhook's {@code config}, which turn on batching and size it.
 *
 * <ul>
 *   <li>{@value #ENABLED}: {@code true} to batch. Off by default.
 *   <li>{@value #MAX_EVENTS}: events per request. Default {@value #DEFAULT_MAX_EVENTS}, at most the
 *       payload format's {@link WebhookPayloadFormatter#maxBatchSize()}.
 *   <li>{@value #MAX_BYTES}: request body size. Default 90% of the payload format's {@link
 *       WebhookPayloadFormatter#maxBatchBytes()}, at most all of it.
 *   <li>{@value #MAX_WAIT_MS}: how long an event waits for a batch to fill. Default {@value
 *       #DEFAULT_MAX_WAIT_MS}, at most {@value #MAX_MAX_WAIT_MS}.
 *   <li>{@value #MAX_QUEUED}: events held in memory for the webhook on each node, beyond which new
 *       events are dropped. Default {@value #DEFAULT_MAX_QUEUED}.
 * </ul>
 *
 * The server's {@link Limits} cap every value.
 */
public final class WebhookBatchConfig {

  public static final String PREFIX = "batch.";
  public static final String ENABLED = "batch.enabled";
  public static final String MAX_EVENTS = "batch.maxEvents";
  public static final String MAX_BYTES = "batch.maxBytes";
  public static final String MAX_WAIT_MS = "batch.maxWaitMs";
  public static final String MAX_QUEUED = "batch.maxQueued";

  static final Set<String> KEYS = Set.of(ENABLED, MAX_EVENTS, MAX_BYTES, MAX_WAIT_MS, MAX_QUEUED);

  public static final int DEFAULT_MAX_EVENTS = 100;
  public static final int DEFAULT_MAX_WAIT_MS = 5000;
  public static final int MAX_MAX_WAIT_MS = 300_000;
  public static final int DEFAULT_MAX_QUEUED = 10_000;

  /** The share of a format's byte limit used when {@value #MAX_BYTES} isn't set. */
  static final double DEFAULT_BYTES_FRACTION = 0.9;

  private WebhookBatchConfig() {}

  /**
   * Server-wide ceilings on the per-webhook values.
   *
   * @param maxEvents the most events per request
   * @param maxBytes the largest request body
   * @param maxQueued the most events queued per webhook on a node
   */
  public record Limits(int maxEvents, int maxBytes, int maxQueued) {
    public static final Limits DEFAULT = new Limits(1000, 5 * 1024 * 1024, 100_000);

    public Limits {
      if (maxEvents < 1 || maxBytes < 1 || maxQueued < 1) {
        throw new IllegalArgumentException("batch limits must be positive");
      }
    }
  }

  /**
   * The effective batching settings of a webhook.
   *
   * @param maxEvents events per request
   * @param maxBytes request body size
   * @param maxWaitMillis how long an event waits for a batch to fill
   * @param maxQueued events held in memory before new ones are dropped
   */
  public record Settings(int maxEvents, int maxBytes, long maxWaitMillis, int maxQueued) {}

  /**
   * Whether a webhook config turns batching on.
   *
   * @param config a webhook config, or null
   * @return true if {@value #ENABLED} is {@code true}
   */
  public static boolean isEnabled(Map<String, String> config) {
    return config != null && "true".equalsIgnoreCase(config.get(ENABLED));
  }

  /**
   * Check the {@code batch.*} entries of a webhook config. Values are checked whether or not
   * batching is on; that the format can batch is checked only when it is.
   *
   * @param config the webhook config
   * @param formatId the webhook's payload format id, for messages; null for the default
   * @param formatter the webhook's payload formatter
   * @throws IllegalArgumentException with a user-facing message if the entries are invalid
   */
  public static void validate(
      Map<String, String> config, String formatId, WebhookPayloadFormatter formatter) {
    if (config == null) return;
    for (String key : config.keySet()) {
      if (key.startsWith(PREFIX) && !KEYS.contains(key)) {
        throw new IllegalArgumentException("unknown batch option " + key);
      }
    }
    String enabled = config.get(ENABLED);
    if (enabled != null
        && !"true".equalsIgnoreCase(enabled)
        && !"false".equalsIgnoreCase(enabled)) {
      throw new IllegalArgumentException(ENABLED + " must be true or false");
    }
    Integer maxEvents = positiveInt(config, MAX_EVENTS);
    Integer maxBytes = positiveInt(config, MAX_BYTES);
    Integer maxWait = positiveInt(config, MAX_WAIT_MS);
    positiveInt(config, MAX_QUEUED);
    if (maxWait != null && maxWait > MAX_MAX_WAIT_MS) {
      throw new IllegalArgumentException(MAX_WAIT_MS + " can be at most " + MAX_MAX_WAIT_MS);
    }
    if (!isEnabled(config)) return;
    String name = formatId == null || formatId.isEmpty() ? "default" : formatId;
    if (formatter == null || formatter.maxBatchSize() <= 1) {
      throw new IllegalArgumentException("payload format " + name + " doesn't support batching");
    }
    if (maxEvents != null && maxEvents > formatter.maxBatchSize()) {
      throw new IllegalArgumentException(
          String.format(
              "%s can be at most %d for payload format %s",
              MAX_EVENTS, formatter.maxBatchSize(), name));
    }
    if (maxBytes != null && maxBytes > formatter.maxBatchBytes()) {
      throw new IllegalArgumentException(
          String.format(
              "%s can be at most %d for payload format %s",
              MAX_BYTES, formatter.maxBatchBytes(), name));
    }
  }

  /**
   * The effective settings: the configured values, or the defaults, capped by the format's and the
   * server's limits.
   *
   * @param config the webhook config
   * @param formatter the webhook's payload formatter
   * @param limits the server's limits
   * @return the settings
   * @throws IllegalArgumentException if the config is invalid or the format can't batch
   */
  public static Settings settings(
      Map<String, String> config, WebhookPayloadFormatter formatter, Limits limits) {
    validate(config, null, formatter);
    if (!isEnabled(config)) {
      throw new IllegalArgumentException("batching is not enabled");
    }
    int eventCap = Math.min(formatter.maxBatchSize(), limits.maxEvents());
    int byteCap = Math.min(formatter.maxBatchBytes(), limits.maxBytes());
    int defaultBytes =
        formatter.maxBatchBytes() == Integer.MAX_VALUE
            ? byteCap
            : Math.min(byteCap, (int) (formatter.maxBatchBytes() * DEFAULT_BYTES_FRACTION));
    int maxEvents = Math.min(eventCap, orDefault(config, MAX_EVENTS, DEFAULT_MAX_EVENTS));
    int maxBytes = Math.min(byteCap, orDefault(config, MAX_BYTES, defaultBytes));
    int maxWait = orDefault(config, MAX_WAIT_MS, DEFAULT_MAX_WAIT_MS);
    int maxQueued = Math.min(limits.maxQueued(), orDefault(config, MAX_QUEUED, DEFAULT_MAX_QUEUED));
    return new Settings(maxEvents, maxBytes, maxWait, maxQueued);
  }

  private static int orDefault(Map<String, String> config, String key, int defaultValue) {
    Integer v = positiveInt(config, key);
    return v == null ? defaultValue : v;
  }

  private static Integer positiveInt(Map<String, String> config, String key) {
    String v = config.get(key);
    if (v == null || v.isBlank()) return null;
    try {
      int i = Integer.parseInt(v.trim());
      if (i > 0) return i;
    } catch (NumberFormatException e) {
      // fall through
    }
    throw new IllegalArgumentException(key + " must be a positive integer");
  }
}
