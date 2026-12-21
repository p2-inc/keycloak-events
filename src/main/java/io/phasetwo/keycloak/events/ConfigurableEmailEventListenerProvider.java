package io.phasetwo.keycloak.events;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import lombok.extern.jbosslog.JBossLog;
import org.keycloak.email.EmailException;
import org.keycloak.email.EmailTemplateProvider;
import org.keycloak.email.freemarker.beans.EventBean;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerTransaction;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.email.EmailEventListenerProvider;
import org.keycloak.http.HttpRequest;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.credential.RecoveryAuthnCodesCredentialModel;
import org.keycloak.models.utils.KeycloakModelUtils;

/**
 * Emails the user about security-relevant events. Event types with a Keycloak email template are
 * handled by {@link EmailEventListenerProvider}. In addition, a successful sign-in that used a
 * recovery code ({@link EventType#LOGIN} with {@code credential_type} set to {@link
 * RecoveryAuthnCodesCredentialModel#TYPE}) sends a dedicated notification. Every other {@link
 * EventType#LOGIN} is ignored by this notification.
 *
 * <p>Emails are sent after the transaction commits, and only to users with a verified email
 * address.
 */
@JBossLog
public class ConfigurableEmailEventListenerProvider implements EventListenerProvider {

  static final String RECOVERY_CODE_LOGIN_SUBJECT = "eventRecoveryCodeLoginSubject";
  static final String RECOVERY_CODE_LOGIN_TEMPLATE = "event-recovery_code_login.ftl";

  private final EventListenerProvider delegate;
  private final boolean notifyRecoveryCodeLogin;
  private final Consumer<Event> recoveryCodeLoginQueue;

  /**
   * @param session the current session
   * @param includedEvents event types handled by the Keycloak email templates
   * @param notifyRecoveryCodeLogin whether to email the user after a sign-in with a recovery code
   */
  public ConfigurableEmailEventListenerProvider(
      KeycloakSession session, Set<EventType> includedEvents, boolean notifyRecoveryCodeLogin) {
    this.delegate = new EmailEventListenerProvider(session, includedEvents);
    this.notifyRecoveryCodeLogin = notifyRecoveryCodeLogin;
    if (notifyRecoveryCodeLogin) {
      KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
      EventListenerTransaction tx =
          new EventListenerTransaction(
              null, event -> sendRecoveryCodeLoginEmail(session, factory, event));
      session.getTransactionManager().enlistAfterCompletion(tx);
      this.recoveryCodeLoginQueue = tx::addEvent;
    } else {
      this.recoveryCodeLoginQueue = event -> {};
    }
  }

  ConfigurableEmailEventListenerProvider(
      EventListenerProvider delegate,
      boolean notifyRecoveryCodeLogin,
      Consumer<Event> recoveryCodeLoginQueue) {
    this.delegate = delegate;
    this.notifyRecoveryCodeLogin = notifyRecoveryCodeLogin;
    this.recoveryCodeLoginQueue = recoveryCodeLoginQueue;
  }

  /**
   * True only for a successful sign-in where the recovery code authenticator supplied the
   * credential.
   */
  static boolean isRecoveryCodeLogin(Event event) {
    if (event == null || event.getType() != EventType.LOGIN || event.getDetails() == null) {
      return false;
    }
    return RecoveryAuthnCodesCredentialModel.TYPE.equals(
        event.getDetails().get(Details.CREDENTIAL_TYPE));
  }

  @Override
  public void onEvent(Event event) {
    delegate.onEvent(event);
    if (notifyRecoveryCodeLogin
        && isRecoveryCodeLogin(event)
        && event.getRealmId() != null
        && event.getUserId() != null) {
      recoveryCodeLoginQueue.accept(event);
    }
  }

  @Override
  public void onEvent(AdminEvent event, boolean includeRepresentation) {
    delegate.onEvent(event, includeRepresentation);
  }

  private static void sendRecoveryCodeLoginEmail(
      KeycloakSession session, KeycloakSessionFactory factory, Event event) {
    HttpRequest request = session.getContext().getHttpRequest();
    KeycloakModelUtils.runJobInTransaction(
        factory,
        s -> {
          RealmModel realm = s.realms().getRealm(event.getRealmId());
          if (realm == null) return;
          KeycloakContext context = s.getContext();
          context.setRealm(realm);
          if (event.getClientId() != null) {
            context.setClient(realm.getClientByClientId(event.getClientId()));
          }
          context.setHttpRequest(request);

          UserModel user = s.users().getUserById(realm, event.getUserId());
          if (user == null || user.getEmail() == null || !user.isEmailVerified()) return;

          Map<String, Object> attributes = new HashMap<>();
          attributes.put("event", new EventBean(event));
          try {
            s.getProvider(EmailTemplateProvider.class)
                .setRealm(realm)
                .setUser(user)
                .send(RECOVERY_CODE_LOGIN_SUBJECT, RECOVERY_CODE_LOGIN_TEMPLATE, attributes);
          } catch (EmailException e) {
            log.warnf(
                e,
                "Failed to send recovery code sign-in email for user %s in realm %s",
                user.getId(),
                realm.getName());
          }
        });
  }

  @Override
  public void close() {
    delegate.close();
  }
}
