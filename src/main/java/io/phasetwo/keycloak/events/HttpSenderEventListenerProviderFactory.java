package io.phasetwo.keycloak.events;

import com.google.auto.service.AutoService;
import com.google.common.util.concurrent.MoreExecutors;
import io.phasetwo.keycloak.events.http.OutboundHttpPolicy;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import lombok.extern.jbosslog.JBossLog;
import org.keycloak.Config;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.models.KeycloakSession;

@JBossLog
@AutoService(EventListenerProviderFactory.class)
public class HttpSenderEventListenerProviderFactory extends MultiEventListenerProviderFactory {

  public static final String PROVIDER_ID = "ext-event-http";

  private ScheduledExecutorService exec;
  private OutboundHttpPolicy outboundPolicy = OutboundHttpPolicy.defaults();

  @Override
  public String getId() {
    return PROVIDER_ID;
  }

  @Override
  protected EventListenerProvider configure(KeycloakSession session, Map<String, Object> config) {
    HttpSenderEventListenerProvider provider = new HttpSenderEventListenerProvider(session, exec);
    log.debugf("Configuring %s with %s", provider.getClass().getName(), configToString(config));
    provider.setConfig(config);
    provider.setOutboundPolicy(outboundPolicy);
    return provider;
  }

  @Override
  public void init(Config.Scope scope) {
    outboundPolicy = OutboundHttpPolicy.fromScope(scope);
    log.infof("%s outbound HTTP: %s", PROVIDER_ID, outboundPolicy);
    exec =
        MoreExecutors.getExitingScheduledExecutorService(
            new ScheduledThreadPoolExecutor(Runtime.getRuntime().availableProcessors()));
  }

  @Override
  public void close() {
    try {
      log.debug("Shutting down scheduler");
      exec.shutdown();
    } catch (Exception e) {
      log.warn("Error in shutdown of scheduler", e);
    }
  }

  protected boolean isAsync() {
    return true;
  }
}
