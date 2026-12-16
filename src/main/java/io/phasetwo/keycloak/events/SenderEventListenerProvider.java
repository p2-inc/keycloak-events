package io.phasetwo.keycloak.events;

import com.github.xgp.util.BackOff;
import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Maps;
import io.phasetwo.keycloak.config.Configurable;
import io.phasetwo.keycloak.events.format.FormattedPayload;
import io.phasetwo.keycloak.events.format.WebhookPayloadFormatter;
import io.phasetwo.keycloak.representation.ExtendedAdminEvent;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import lombok.extern.jbosslog.JBossLog;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.utils.ModelToRepresentation;

@JBossLog
public abstract class SenderEventListenerProvider implements EventListenerProvider, Configurable {

  protected final KeycloakSession session;
  protected final ScheduledExecutorService exec;

  public SenderEventListenerProvider(KeycloakSession session, ScheduledExecutorService exec) {
    this.session = session;
    this.exec = exec;
  }

  protected Map<String, Object> config;

  @Override
  public void setConfig(Map<String, Object> config) {
    this.config = config;
  }

  @Override
  public void onEvent(Event event) {
    schedule(
        new SenderTask(ModelToRepresentation.toRepresentation(event), getBackOff()),
        0l,
        TimeUnit.MILLISECONDS);
  }

  @Override
  public void onEvent(AdminEvent event, boolean b) {
    schedule(
        new SenderTask(ModelToRepresentation.toRepresentation(event), getBackOff()),
        0l,
        TimeUnit.MILLISECONDS);
  }

  @Override
  public void close() {
    log.tracef("called close() on SenderEventListenerProvider");
  }

  class SenderTask {
    private final Object event;
    private final BackOff backOff;
    private int attempt = 0;
    private Map<String, String> properties = Maps.newHashMap();
    // formatter output, computed once and reused for every attempt. never logged.
    private FormattedPayload payload;
    private WebhookPayloadFormatter formatter;
    // per-webhook format/auth configuration (may contain credentials). never logged.
    private Map<String, String> config = Map.of();
    // the events of a batched send, in order; null for a single-event send
    private List<ExtendedAdminEvent> batch;
    private String batchId;
    // connect/read timeout for the request; 0 means none
    private int timeoutMillis;
    // set for the final attempts during shutdown, when the database may already be gone
    private boolean draining;

    public SenderTask(Object event, BackOff backOff) {
      this.event = event;
      this.backOff = backOff;
    }

    public Object getEvent() {
      return this.event;
    }

    public BackOff getBackOff() {
      return this.backOff;
    }

    public Map<String, String> getProperties() {
      return this.properties;
    }

    public FormattedPayload getPayload() {
      return this.payload;
    }

    public void setPayload(FormattedPayload payload) {
      this.payload = payload;
    }

    public WebhookPayloadFormatter getFormatter() {
      return this.formatter;
    }

    public void setFormatter(WebhookPayloadFormatter formatter) {
      this.formatter = formatter;
    }

    public Map<String, String> getConfig() {
      return this.config;
    }

    public void setConfig(Map<String, String> config) {
      this.config = config == null ? Map.of() : config;
    }

    public List<ExtendedAdminEvent> getBatch() {
      return this.batch;
    }

    public String getBatchId() {
      return this.batchId;
    }

    public void setBatch(String batchId, List<ExtendedAdminEvent> batch) {
      this.batchId = batchId;
      this.batch = batch == null ? null : List.copyOf(batch);
    }

    public int getTimeoutMillis() {
      return this.timeoutMillis;
    }

    public void setTimeoutMillis(int timeoutMillis) {
      this.timeoutMillis = timeoutMillis;
    }

    public boolean isDraining() {
      return this.draining;
    }

    public void setDraining(boolean draining) {
      this.draining = draining;
    }

    public int getAttempt() {
      return this.attempt;
    }

    public int incrementAndGetAttempt() {
      return ++attempt;
    }

    @Override
    public String toString() {
      return String.format(
          "[%s] %s",
          event != null ? event.getClass().getName() : "null", formatMap(properties, IGNORE_KEYS));
    }
  }

  class SenderException extends Exception {
    /** {@link #getStatus()} when the receiver gave no HTTP response. */
    static final int NO_STATUS = -1;

    private final boolean retryable;
    private final int status;

    public SenderException(boolean retryable) {
      this(retryable, NO_STATUS);
    }

    public SenderException(boolean retryable, int status) {
      super();
      this.retryable = retryable;
      this.status = status;
    }

    public SenderException(boolean retryable, Throwable cause) {
      super(cause);
      this.retryable = retryable;
      this.status = NO_STATUS;
    }

    public boolean isRetryable() {
      return this.retryable;
    }

    /** The receiver's non-2xx HTTP status, or {@link #NO_STATUS}. */
    public int getStatus() {
      return this.status;
    }
  }

  BackOff getBackOff() {
    return BackOff.STOP_BACKOFF;
  }

  protected void schedule(SenderTask task, long delay, TimeUnit unit) {
    if (exec.isShutdown()) {
      log.warn("Task scheduled after shutdown initiated");
      return;
    }
    try {
      exec.schedule(
          () -> {
            try {
              send(task);
            } catch (SenderException | IOException e) {
              log.trace("sending exception", e);
              if (e instanceof SenderException && !((SenderException) e).isRetryable()) return;
              log.tracef(
                  "BackOff policy is %s",
                  BackOff.STOP_BACKOFF == task.getBackOff() ? "STOP" : "BACKOFF");
              long backOffTime = task.getBackOff().nextBackOffMillis();
              if (backOffTime == BackOff.STOP) return;
              log.tracef("retrying in %d due to %s", backOffTime, e.getCause());
              schedule(task, backOffTime, TimeUnit.MILLISECONDS);
            } catch (Throwable t) {
              log.warn("Uncaught Sender error", t);
            }
          },
          delay,
          unit);
    } catch (Exception e) {
      log.warn("Error scheduling task", e);
    }
  }

  abstract void send(SenderTask task) throws SenderException, IOException;

  static final Set<String> IGNORE_KEYS = ImmutableSet.of("secret");

  static String formatMap(Map<String, String> map, final Set<String> ignoreKeys) {
    if (map == null || map.isEmpty()) {
      return "";
    }
    Map<String, String> filtered =
        map.entrySet().stream()
            .filter(e -> e.getKey() != null && e.getValue() != null)
            .filter(e -> !ignoreKeys.contains(e.getKey()))
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    return Joiner.on(", ").withKeyValueSeparator("=>").join(filtered);
  }
}
