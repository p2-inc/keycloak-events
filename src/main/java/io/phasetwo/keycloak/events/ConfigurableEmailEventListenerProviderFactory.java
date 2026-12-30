package io.phasetwo.keycloak.events;

import com.google.auto.service.AutoService;
import io.phasetwo.keycloak.config.ConfigurationAware;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import lombok.extern.jbosslog.JBossLog;
import org.keycloak.Config;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.events.EventType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;

/**
 * Sends emails to the user for the event types listed in the realm attribute
 * `_providerConfig.ext-event-email.includedEvents` (separated by `##`). If the attribute is missing
 * or empty, the default set of supported events is used, plus the recovery code sign-in
 * notification. Emails are only sent to users with an email address that has been verified.
 *
 * <p>The value {@value #RECOVERY_CODE_LOGIN} is not a Keycloak event type: it selects a
 * notification for each use of a recovery code: a successful sign-in with one, or a completed
 * account recovery (the summary {@code UPDATE_CREDENTIAL} event of the
 * p2-inc/keycloak-account-recovery extension). Other sign-ins do not send email. For the account
 * recovery summary, this notification replaces the generic {@code UPDATE_CREDENTIAL} email, and the
 * generic {@code REMOVE_CREDENTIAL} emails for the credentials the recovery removed are not sent.
 */
@JBossLog
@AutoService(EventListenerProviderFactory.class)
public class ConfigurableEmailEventListenerProviderFactory implements EventListenerProviderFactory {

  private static final Set<EventType> SUPPORTED_EVENTS = new HashSet<>();

  public static final String PROVIDER_ID = "ext-event-email";

  /*
    removed per https://www.keycloak.org/docs/latest/upgrading/index.html#new-generalized-event-types-for-credentials
    EventType.UPDATE_PASSWORD,
    EventType.REMOVE_TOTP,
    EventType.UPDATE_TOTP,
  */
  static {
    Collections.addAll(
        SUPPORTED_EVENTS,
        EventType.LOGIN_ERROR,
        EventType.UPDATE_CREDENTIAL,
        EventType.REMOVE_CREDENTIAL);
  }

  /** includedEvents value that enables the recovery code sign-in and account recovery emails. */
  public static final String RECOVERY_CODE_LOGIN = "RECOVERY_CODE_LOGIN";

  private static final String INCLUDED_EVENTS_KEY =
      "_providerConfig.ext-event-email.includedEvents";

  @Override
  public EventListenerProvider create(KeycloakSession session) {
    Set<EventType> includedEvents = new HashSet<>();
    boolean recoveryCodeLogin = false;
    RealmModel realm = ConfigurationAware.getRealm(session);
    if (realm != null) {
      String inc = realm.getAttribute(INCLUDED_EVENTS_KEY);
      includedEvents = parseIncludedEvents(inc);
      recoveryCodeLogin = isRecoveryCodeLoginIncluded(inc);
    }
    return new ConfigurableEmailEventListenerProvider(session, includedEvents, recoveryCodeLogin);
  }

  static boolean isRecoveryCodeLoginIncluded(String inc) {
    if (inc == null || inc.isBlank()) return true;
    for (String i : inc.split("##")) {
      if (RECOVERY_CODE_LOGIN.equalsIgnoreCase(i.trim())) return true;
    }
    return false;
  }

  static Set<EventType> parseIncludedEvents(String inc) {
    Set<EventType> includedEvents = new HashSet<>();
    if (inc == null || inc.isBlank()) {
      includedEvents.addAll(SUPPORTED_EVENTS);
      return includedEvents;
    }
    for (String i : inc.split("##")) {
      String type = i.trim();
      if (type.isEmpty() || RECOVERY_CODE_LOGIN.equalsIgnoreCase(type)) continue;
      try {
        includedEvents.add(EventType.valueOf(type.toUpperCase()));
      } catch (IllegalArgumentException e) {
        log.warnf("Skipping unknown event type %s in %s", type, INCLUDED_EVENTS_KEY);
      }
    }
    return includedEvents;
  }

  @Override
  public void init(Config.Scope config) {}

  @Override
  public void postInit(KeycloakSessionFactory factory) {}

  @Override
  public void close() {}

  @Override
  public String getId() {
    return PROVIDER_ID;
  }
}
