package io.phasetwo.keycloak.events;

import com.google.auto.service.AutoService;
import com.google.common.util.concurrent.MoreExecutors;
import io.phasetwo.keycloak.events.auth.OAuth2TokenCache;
import io.phasetwo.keycloak.events.http.OutboundHttpPolicy;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import lombok.extern.jbosslog.JBossLog;
import org.keycloak.Config;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;

@JBossLog
@AutoService(EventListenerProviderFactory.class)
public class WebhookSenderEventListenerProviderFactory
    extends AbstractEventListenerProviderFactory {

  public static final String PROVIDER_ID = "ext-event-webhook";

  static final int DEFAULT_BATCH_HTTP_TIMEOUT_MILLIS = 30_000;
  static final int DEFAULT_SHUTDOWN_DRAIN_TIMEOUT_MILLIS = 10_000;

  private ScheduledExecutorService exec;
  private WebhookSenderConfig config = new WebhookSenderConfig(false, false);

  // batching options, from init
  private WebhookBatchConfig.Limits batchLimits = WebhookBatchConfig.Limits.DEFAULT;
  private int batchThreads = Runtime.getRuntime().availableProcessors();
  private int batchHttpTimeoutMillis = DEFAULT_BATCH_HTTP_TIMEOUT_MILLIS;
  private Duration shutdownDrainTimeout = Duration.ofMillis(DEFAULT_SHUTDOWN_DRAIN_TIMEOUT_MILLIS);
  private String batchMetrics = METRICS_WEBHOOK;

  /** batchMetrics: meters per webhook (the default), for all webhooks together, or none. */
  static final String METRICS_WEBHOOK = "webhook";

  static final String METRICS_AGGREGATE = "aggregate";
  static final String METRICS_NONE = "none";

  // created on the first batched event, so servers that don't batch start no threads for it
  private volatile WebhookBatcher batcher;
  private volatile KeycloakSessionFactory sessionFactory;
  private volatile boolean closed;

  /** Timeout for each phase (connect, pool, read) of an OAuth2 token request. */
  static final Duration OAUTH2_TOKEN_TIMEOUT = Duration.ofSeconds(10);

  private OutboundHttpPolicy outboundPolicy = OutboundHttpPolicy.defaults();

  // tokens for oauth2-client-credentials webhooks, shared by every session on this node
  private OAuth2TokenCache oauth2Tokens =
      new OAuth2TokenCache(OAUTH2_TOKEN_TIMEOUT, OutboundHttpPolicy.defaults());

  @Override
  public String getId() {
    return PROVIDER_ID;
  }

  @Override
  public WebhookSenderEventListenerProvider create(KeycloakSession session) {
    WebhookSenderEventListenerProvider provider =
        new WebhookSenderEventListenerProvider(session, exec, config, oauth2Tokens, this::batcher);
    provider.setOutboundPolicy(outboundPolicy);
    return provider;
  }

  /**
   * @return the timeouts and allowed destinations for webhook delivery, also used to validate
   *     webhook URLs when they are saved
   */
  public OutboundHttpPolicy getOutboundPolicy() {
    return outboundPolicy;
  }

  @Override
  public void init(Config.Scope scope) {
    boolean storeWebhookEvents = scope.getBoolean("storeWebhookEvents", false);
    boolean logWebhookEvents = scope.getBoolean("logWebhookEvents", false);
    config = new WebhookSenderConfig(storeWebhookEvents, logWebhookEvents);
    log.infof("storeWebhookEvents %b, logWebhookEvents %b", storeWebhookEvents, logWebhookEvents);
    outboundPolicy = OutboundHttpPolicy.fromScope(scope);
    oauth2Tokens = new OAuth2TokenCache(OAUTH2_TOKEN_TIMEOUT, outboundPolicy);
    log.infof("%s outbound HTTP: %s", PROVIDER_ID, outboundPolicy);

    WebhookBatchConfig.Limits defaults = WebhookBatchConfig.Limits.DEFAULT;
    batchLimits =
        new WebhookBatchConfig.Limits(
            positive(scope, "batchMaxEvents", defaults.maxEvents()),
            positive(scope, "batchMaxBytes", defaults.maxBytes()),
            positive(scope, "batchMaxQueued", defaults.maxQueued()));
    batchThreads = positive(scope, "batchThreads", Runtime.getRuntime().availableProcessors());
    batchHttpTimeoutMillis = positive(scope, "batchHttpTimeout", DEFAULT_BATCH_HTTP_TIMEOUT_MILLIS);
    shutdownDrainTimeout =
        Duration.ofMillis(
            positive(scope, "shutdownDrainTimeout", DEFAULT_SHUTDOWN_DRAIN_TIMEOUT_MILLIS));
    batchMetrics = scope.get("batchMetrics", METRICS_WEBHOOK).trim().toLowerCase(Locale.ROOT);
    if (!Set.of(METRICS_WEBHOOK, METRICS_AGGREGATE, METRICS_NONE).contains(batchMetrics)) {
      throw new IllegalArgumentException(
          String.format(
              "batchMetrics for %s must be %s, %s or %s",
              PROVIDER_ID, METRICS_WEBHOOK, METRICS_AGGREGATE, METRICS_NONE));
    }
    log.debugf(
        "batch limits %s, batchThreads %d, batchHttpTimeout %d ms, shutdownDrainTimeout %d ms,"
            + " batchMetrics %s",
        batchLimits,
        batchThreads,
        batchHttpTimeoutMillis,
        shutdownDrainTimeout.toMillis(),
        batchMetrics);

    exec =
        MoreExecutors.getExitingScheduledExecutorService(
            new ScheduledThreadPoolExecutor(Runtime.getRuntime().availableProcessors()));
  }

  private static int positive(Config.Scope scope, String key, int defaultValue) {
    Integer v = scope.getInt(key, defaultValue);
    if (v == null || v < 1) {
      throw new IllegalArgumentException(
          String.format("%s for %s must be a positive integer", key, PROVIDER_ID));
    }
    return v;
  }

  @Override
  public void postInit(KeycloakSessionFactory factory) {
    this.sessionFactory = factory;
  }

  /** The batcher, created on first use. Null once the factory is closed. */
  WebhookBatcher batcher() {
    WebhookBatcher b = batcher;
    if (b != null || closed) return b;
    synchronized (this) {
      if (batcher == null && !closed && sessionFactory != null) {
        log.debug("Starting the webhook batcher");
        WebhookSenderEventListenerProvider sender =
            new WebhookSenderEventListenerProvider(sessionFactory, config, oauth2Tokens);
        sender.setOutboundPolicy(outboundPolicy);
        batcher =
            new WebhookBatcher(
                sender, batchLimits, batchThreads, batchHttpTimeoutMillis, batchMetrics());
      }
      return batcher;
    }
  }

  /** Micrometer metrics on Keycloak's registry, unless turned off or Micrometer is missing. */
  private WebhookBatchMetrics batchMetrics() {
    if (METRICS_NONE.equals(batchMetrics)) return WebhookBatchMetrics.NOOP;
    try {
      Class.forName(
          "io.micrometer.core.instrument.Metrics",
          false,
          WebhookSenderEventListenerProviderFactory.class.getClassLoader());
    } catch (Throwable t) {
      log.infof("Micrometer not available; webhook batch metrics are off");
      return WebhookBatchMetrics.NOOP;
    }
    return MicrometerWebhookBatchMetrics.global(METRICS_WEBHOOK.equals(batchMetrics));
  }

  @Override
  public void close() {
    try {
      WebhookBatcher b;
      synchronized (this) {
        closed = true;
        b = batcher;
      }
      if (b != null) {
        log.debug("Draining webhook batches");
        b.shutdown(shutdownDrainTimeout);
      }
    } catch (Exception e) {
      log.warn("Error draining webhook batches", e);
    }
    try {
      log.debug("Shutting down scheduler");
      exec.shutdown();
      oauth2Tokens.clear();
    } catch (Exception e) {
      log.warn("Error in shutdown of scheduler", e);
    }
  }
}
