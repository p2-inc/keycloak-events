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
 * handled by {@link EmailEventListenerProvider}. In addition, use of a recovery code sends a
 * dedicated notification in two cases:
 *
 * <ul>
 *   <li>a successful sign-in that used a recovery code ({@link EventType#LOGIN} with {@code
 *       credential_type} set to {@link RecoveryAuthnCodesCredentialModel#TYPE}). Every other
 *       {@link EventType#LOGIN} is ignored by this notification.
 *   <li>a completed account recovery: the single summary {@link EventType#UPDATE_CREDENTIAL} event
 *       with the details {@code account_recovery=true} and {@code reason=account_recovery}, as
 *       emitted by the p2-inc/keycloak-account-recovery extension. Other events of a recovery
 *       (removed credentials, ended sessions, errors) and ordinary credential updates are ignored
 *       by this notification. While the notification is on, the summary event is not passed to
 *       {@link EmailEventListenerProvider}, so the user gets the recovery email instead of a
 *       generic "credential updated" email, not both. For the same reason, the {@link
 *       EventType#REMOVE_CREDENTIAL} events of a recovery (one per removed credential) are not
 *       passed on either: the recovery email already tells the user about them.
 * </ul>
 *
 * <p>Emails are sent after the transaction commits, and only to users with a verified email
 * address.
 */
@JBossLog
public class ConfigurableEmailEventListenerProvider implements EventListenerProvider {

  static final String RECOVERY_CODE_LOGIN_SUBJECT = "eventRecoveryCodeLoginSubject";
  static final String RECOVERY_CODE_LOGIN_TEMPLATE = "event-recovery_code_login.ftl";
  static final String ACCOUNT_RECOVERY_SUBJECT = "eventAccountRecoverySubject";
  static final String ACCOUNT_RECOVERY_TEMPLATE = "event-account_recovery.ftl";

  /** Event detail set to {@code true} on every event of an account recovery. */
  static final String DETAIL_ACCOUNT_RECOVERY = "account_recovery";

  /** Event detail that, with {@link #REASON_ACCOUNT_RECOVERY}, marks the recovery summary. */
  static final String DETAIL_REASON = "reason";

  static final String REASON_ACCOUNT_RECOVERY = "account_recovery";

  private final EventListenerProvider delegate;
  private final boolean notifyRecoveryCodeLogin;
  private final Consumer<Event> recoveryCodeLoginQueue;

  /**
   * @param session the current session
   * @param includedEvents event types handled by the Keycloak email templates
   * @param notifyRecoveryCodeLogin whether to email the user after a sign-in or an account
   *     recovery with a recovery code
   */
  public ConfigurableEmailEventListenerProvider(
      KeycloakSession session, Set<EventType> includedEvents, boolean notifyRecoveryCodeLogin) {
    this.delegate = new EmailEventListenerProvider(session, includedEvents);
    this.notifyRecoveryCodeLogin = notifyRecoveryCodeLogin;
    if (notifyRecoveryCodeLogin) {
      KeycloakSessionFactory factory = session.getKeycloakSessionFactory();
      EventListenerTransaction tx =
          new EventListenerTransaction(
              null, event -> sendRecoveryCodeEmail(session, factory, event));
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

  /**
   * True only for the single successful summary event of an account recovery: {@link
   * EventType#UPDATE_CREDENTIAL} with {@code account_recovery=true} and {@code
   * reason=account_recovery}.
   */
  static boolean isAccountRecovery(Event event) {
    return event != null
        && event.getType() == EventType.UPDATE_CREDENTIAL
        && isRecoveryEvent(event);
  }

  /**
   * True only for a successful {@link EventType#REMOVE_CREDENTIAL} that is part of an account
   * recovery: {@code account_recovery=true} and {@code reason=account_recovery}.
   */
  static boolean isAccountRecoveryRemoval(Event event) {
    return event != null
        && event.getType() == EventType.REMOVE_CREDENTIAL
        && isRecoveryEvent(event);
  }

  private static boolean isRecoveryEvent(Event event) {
    Map<String, String> details = event.getDetails();
    return details != null
        && "true".equalsIgnoreCase(details.get(DETAIL_ACCOUNT_RECOVERY))
        && REASON_ACCOUNT_RECOVERY.equals(details.get(DETAIL_REASON));
  }

  @Override
  public void onEvent(Event event) {
    boolean accountRecovery = notifyRecoveryCodeLogin && isAccountRecovery(event);
    // The recovery email replaces the generic "credential updated" email for the summary event
    // and the generic "credential removed" emails for the credentials the recovery removed.
    if (!accountRecovery && !(notifyRecoveryCodeLogin && isAccountRecoveryRemoval(event))) {
      delegate.onEvent(event);
    }
    if (notifyRecoveryCodeLogin
        && (accountRecovery || isRecoveryCodeLogin(event))
        && event.getRealmId() != null
        && event.getUserId() != null) {
      recoveryCodeLoginQueue.accept(event);
    }
  }

  @Override
  public void onEvent(AdminEvent event, boolean includeRepresentation) {
    delegate.onEvent(event, includeRepresentation);
  }

  private static void sendRecoveryCodeEmail(
      KeycloakSession session, KeycloakSessionFactory factory, Event event) {
    // Same pattern as Keycloak's EmailEventListenerProvider.sendEmail. This runs after the
    // original transaction completed, so the realm and user are read in a new session
    // (keycloak#15656). That session is not attached to the web request, so the request is
    // passed across: without it the email locale ignores the browser's Accept-Language and
    // locale cookie, and email templates get no `url` attribute. The request is still active
    // here because after-completion runs before the response is sent.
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

          boolean recovery = isAccountRecovery(event);
          Map<String, Object> attributes = new HashMap<>();
          attributes.put("event", new EventBean(event));
          try {
            s.getProvider(EmailTemplateProvider.class)
                .setRealm(realm)
                .setUser(user)
                .send(
                    recovery ? ACCOUNT_RECOVERY_SUBJECT : RECOVERY_CODE_LOGIN_SUBJECT,
                    recovery ? ACCOUNT_RECOVERY_TEMPLATE : RECOVERY_CODE_LOGIN_TEMPLATE,
                    attributes);
          } catch (EmailException e) {
            log.warnf(
                e,
                "Failed to send recovery code %s email for user %s in realm %s",
                recovery ? "account recovery" : "sign-in",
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
