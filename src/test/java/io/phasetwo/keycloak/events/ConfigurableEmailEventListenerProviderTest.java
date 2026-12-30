package io.phasetwo.keycloak.events;

import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;

import com.google.common.collect.ImmutableMap;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.models.credential.OTPCredentialModel;
import org.keycloak.models.credential.PasswordCredentialModel;
import org.keycloak.models.credential.RecoveryAuthnCodesCredentialModel;

public class ConfigurableEmailEventListenerProviderTest {

  private static Event event(EventType type, Map<String, String> details) {
    Event event = new Event();
    event.setType(type);
    event.setRealmId("realm-uuid");
    event.setUserId("user-uuid");
    event.setIpAddress("10.0.0.1");
    event.setTime(1700000000000L);
    event.setDetails(details);
    return event;
  }

  private static Event recoveryCodeLogin() {
    return event(
        EventType.LOGIN,
        ImmutableMap.of(Details.CREDENTIAL_TYPE, RecoveryAuthnCodesCredentialModel.TYPE));
  }

  /** Details of the account recovery summary event, matching p2-inc/keycloak-account-recovery. */
  private static Map<String, String> recoveryDetails(String reason) {
    Map<String, String> details = new HashMap<>();
    details.put(Details.CREDENTIAL_TYPE, RecoveryAuthnCodesCredentialModel.TYPE);
    details.put("account_recovery", "true");
    details.put("recovery_id", "8a7c2f4e-0000-4000-8000-000000000001");
    if (reason != null) details.put("reason", reason);
    return details;
  }

  private static Event accountRecoverySummary() {
    Map<String, String> details = recoveryDetails("account_recovery");
    details.put("recovery_codes_remaining", "9");
    details.put("revoked_credential_types", "webauthn-passwordless");
    details.put("revoked_credentials", "2");
    details.put("ended_sessions", "3");
    details.put("ended_offline_sessions", "1");
    return event(EventType.UPDATE_CREDENTIAL, details);
  }

  /** The other events of one recovery, none of which may send the recovery email. */
  private static List<Event> otherRecoveryEvents() {
    Map<String, String> removed = recoveryDetails("account_recovery");
    removed.put(Details.CREDENTIAL_TYPE, "webauthn-passwordless");
    removed.put("credential_id", "cred-uuid");
    Map<String, String> logout = recoveryDetails("account_recovery");
    logout.remove(Details.CREDENTIAL_TYPE);
    Map<String, String> offlineLogout = new HashMap<>(logout);
    offlineLogout.put("offline", "true");
    Map<String, String> freshSignIn = recoveryDetails("account_recovery_fresh_sign_in");
    freshSignIn.remove(Details.CREDENTIAL_TYPE);
    freshSignIn.put("custom_required_action", "ext-account-recovery-fresh-sign-in");
    Map<String, String> rollback = recoveryDetails(null);
    rollback.remove(Details.CREDENTIAL_TYPE);
    Event error = event(EventType.UPDATE_CREDENTIAL_ERROR, rollback);
    error.setError("account_recovery_revocation_failed");
    return List.of(
        event(EventType.REMOVE_CREDENTIAL, removed),
        event(EventType.LOGOUT, logout),
        event(EventType.LOGOUT, offlineLogout),
        event(EventType.CUSTOM_REQUIRED_ACTION, freshSignIn),
        error);
  }

  /** Stock credential updates after a recovery: new passkey, new recovery codes. */
  private static List<Event> stockCredentialUpdates() {
    return List.of(
        event(
            EventType.UPDATE_CREDENTIAL,
            ImmutableMap.of(Details.CREDENTIAL_TYPE, "webauthn-passwordless")),
        event(
            EventType.UPDATE_CREDENTIAL,
            ImmutableMap.of(Details.CREDENTIAL_TYPE, RecoveryAuthnCodesCredentialModel.TYPE)),
        event(EventType.UPDATE_CREDENTIAL, null));
  }

  @Test
  public void detectsOnlyAccountRecoverySummary() {
    assertThat(
        ConfigurableEmailEventListenerProvider.isAccountRecovery(accountRecoverySummary()),
        is(true));
    for (Event e : otherRecoveryEvents()) {
      assertThat(
          e.getType().toString(),
          ConfigurableEmailEventListenerProvider.isAccountRecovery(e),
          is(false));
    }
    for (Event e : stockCredentialUpdates()) {
      assertThat(ConfigurableEmailEventListenerProvider.isAccountRecovery(e), is(false));
    }
    // Both details are required.
    Map<String, String> noReason = recoveryDetails(null);
    assertThat(
        ConfigurableEmailEventListenerProvider.isAccountRecovery(
            event(EventType.UPDATE_CREDENTIAL, noReason)),
        is(false));
    Map<String, String> notRecovery = recoveryDetails("account_recovery");
    notRecovery.put("account_recovery", "false");
    assertThat(
        ConfigurableEmailEventListenerProvider.isAccountRecovery(
            event(EventType.UPDATE_CREDENTIAL, notRecovery)),
        is(false));
    // The recovery summary is not a recovery code sign-in, and vice versa.
    assertThat(
        ConfigurableEmailEventListenerProvider.isRecoveryCodeLogin(accountRecoverySummary()),
        is(false));
    assertThat(
        ConfigurableEmailEventListenerProvider.isAccountRecovery(recoveryCodeLogin()), is(false));
    assertThat(ConfigurableEmailEventListenerProvider.isAccountRecovery(null), is(false));
  }

  @Test
  public void queuesOneEmailPerRecovery() {
    RecordingDelegate delegate = new RecordingDelegate();
    List<Event> queued = new ArrayList<>();
    ConfigurableEmailEventListenerProvider provider =
        new ConfigurableEmailEventListenerProvider(delegate, true, queued::add);

    Event summary = accountRecoverySummary();
    List<Event> others = otherRecoveryEvents();
    List<Event> stock = stockCredentialUpdates();
    others.forEach(provider::onEvent);
    provider.onEvent(summary);
    stock.forEach(provider::onEvent);

    assertThat(queued, equalTo(List.of(summary)));
    // Everything except the summary and the recovery's credential removals still reaches the
    // generic email listener.
    List<Event> forwarded = new ArrayList<>();
    for (Event e : others) {
      if (e.getType() != EventType.REMOVE_CREDENTIAL) forwarded.add(e);
    }
    forwarded.addAll(stock);
    assertThat(delegate.events, equalTo(forwarded));
  }

  private static Event recoveryRemoval() {
    Map<String, String> details = recoveryDetails("account_recovery");
    details.put(Details.CREDENTIAL_TYPE, "webauthn-passwordless");
    details.put("credential_id", "cred-uuid");
    return event(EventType.REMOVE_CREDENTIAL, details);
  }

  @Test
  public void detectsOnlyAccountRecoveryRemoval() {
    assertThat(
        ConfigurableEmailEventListenerProvider.isAccountRecoveryRemoval(recoveryRemoval()),
        is(true));
    assertThat(
        ConfigurableEmailEventListenerProvider.isAccountRecoveryRemoval(
            event(
                EventType.REMOVE_CREDENTIAL,
                ImmutableMap.of(Details.CREDENTIAL_TYPE, "webauthn-passwordless"))),
        is(false));
    assertThat(
        ConfigurableEmailEventListenerProvider.isAccountRecoveryRemoval(
            event(EventType.REMOVE_CREDENTIAL, null)),
        is(false));
    Map<String, String> noReason = recoveryDetails(null);
    assertThat(
        ConfigurableEmailEventListenerProvider.isAccountRecoveryRemoval(
            event(EventType.REMOVE_CREDENTIAL, noReason)),
        is(false));
    assertThat(
        ConfigurableEmailEventListenerProvider.isAccountRecoveryRemoval(accountRecoverySummary()),
        is(false));
    assertThat(ConfigurableEmailEventListenerProvider.isAccountRecoveryRemoval(null), is(false));
  }

  @Test
  public void accountRecoveryRemovalSuppressesGenericEmailWhenEnabled() {
    RecordingDelegate delegate = new RecordingDelegate();
    List<Event> queued = new ArrayList<>();
    ConfigurableEmailEventListenerProvider provider =
        new ConfigurableEmailEventListenerProvider(delegate, true, queued::add);

    provider.onEvent(recoveryRemoval());
    provider.onEvent(recoveryRemoval());

    assertThat(delegate.events.isEmpty(), is(true));
    assertThat(queued.isEmpty(), is(true));
  }

  @Test
  public void accountRecoveryRemovalGoesToGenericEmailWhenDisabled() {
    RecordingDelegate delegate = new RecordingDelegate();
    List<Event> queued = new ArrayList<>();
    ConfigurableEmailEventListenerProvider provider =
        new ConfigurableEmailEventListenerProvider(delegate, false, queued::add);

    Event removal = recoveryRemoval();
    provider.onEvent(removal);

    assertThat(delegate.events, equalTo(List.of(removal)));
    assertThat(queued.isEmpty(), is(true));
  }

  @Test
  public void ordinaryRemovalStillSendsGenericEmail() {
    RecordingDelegate delegate = new RecordingDelegate();
    List<Event> queued = new ArrayList<>();
    ConfigurableEmailEventListenerProvider provider =
        new ConfigurableEmailEventListenerProvider(delegate, true, queued::add);

    Event removal =
        event(
            EventType.REMOVE_CREDENTIAL,
            ImmutableMap.of(Details.CREDENTIAL_TYPE, "webauthn-passwordless"));
    provider.onEvent(removal);

    assertThat(delegate.events, equalTo(List.of(removal)));
    assertThat(queued.isEmpty(), is(true));
  }

  @Test
  public void accountRecoverySummaryReplacesGenericUpdateCredentialEmail() {
    // A delegate configured like the default set, which includes UPDATE_CREDENTIAL.
    RecordingDelegate delegate = new RecordingDelegate();
    List<Event> queued = new ArrayList<>();
    ConfigurableEmailEventListenerProvider provider =
        new ConfigurableEmailEventListenerProvider(delegate, true, queued::add);

    Event summary = accountRecoverySummary();
    provider.onEvent(summary);

    assertThat(queued, equalTo(List.of(summary)));
    assertThat(delegate.events.isEmpty(), is(true));
  }

  @Test
  public void accountRecoverySummaryGoesToGenericEmailWhenDisabled() {
    RecordingDelegate delegate = new RecordingDelegate();
    List<Event> queued = new ArrayList<>();
    ConfigurableEmailEventListenerProvider provider =
        new ConfigurableEmailEventListenerProvider(delegate, false, queued::add);

    Event summary = accountRecoverySummary();
    provider.onEvent(summary);
    otherRecoveryEvents().forEach(provider::onEvent);

    assertThat(queued.isEmpty(), is(true));
    assertThat(delegate.events.get(0), equalTo(summary));
    assertThat(delegate.events.size(), is(1 + otherRecoveryEvents().size()));
  }

  @Test
  public void detectsOnlySuccessfulRecoveryCodeLogin() {
    assertThat(
        ConfigurableEmailEventListenerProvider.isRecoveryCodeLogin(recoveryCodeLogin()), is(true));

    assertThat(
        ConfigurableEmailEventListenerProvider.isRecoveryCodeLogin(
            event(EventType.LOGIN, ImmutableMap.of())),
        is(false));
    assertThat(
        ConfigurableEmailEventListenerProvider.isRecoveryCodeLogin(event(EventType.LOGIN, null)),
        is(false));
    assertThat(
        ConfigurableEmailEventListenerProvider.isRecoveryCodeLogin(
            event(
                EventType.LOGIN,
                ImmutableMap.of(Details.CREDENTIAL_TYPE, PasswordCredentialModel.TYPE))),
        is(false));
    assertThat(
        ConfigurableEmailEventListenerProvider.isRecoveryCodeLogin(
            event(
                EventType.LOGIN,
                ImmutableMap.of(Details.CREDENTIAL_TYPE, OTPCredentialModel.TYPE))),
        is(false));
    assertThat(
        ConfigurableEmailEventListenerProvider.isRecoveryCodeLogin(
            event(
                EventType.LOGIN_ERROR,
                ImmutableMap.of(Details.CREDENTIAL_TYPE, RecoveryAuthnCodesCredentialModel.TYPE))),
        is(false));
    assertThat(
        ConfigurableEmailEventListenerProvider.isRecoveryCodeLogin(
            event(
                EventType.UPDATE_CREDENTIAL,
                ImmutableMap.of(Details.CREDENTIAL_TYPE, RecoveryAuthnCodesCredentialModel.TYPE))),
        is(false));
  }

  @Test
  public void queuesRecoveryCodeLoginAndForwardsEverythingToDelegate() {
    RecordingDelegate delegate = new RecordingDelegate();
    List<Event> queued = new ArrayList<>();
    ConfigurableEmailEventListenerProvider provider =
        new ConfigurableEmailEventListenerProvider(delegate, true, queued::add);

    Event recovery = recoveryCodeLogin();
    Event password =
        event(
            EventType.LOGIN,
            ImmutableMap.of(Details.CREDENTIAL_TYPE, PasswordCredentialModel.TYPE));
    Event plain = event(EventType.LOGIN, ImmutableMap.of());
    Event error = event(EventType.LOGIN_ERROR, ImmutableMap.of());

    provider.onEvent(recovery);
    provider.onEvent(password);
    provider.onEvent(plain);
    provider.onEvent(error);

    assertThat(queued, equalTo(List.of(recovery)));
    assertThat(delegate.events, equalTo(List.of(recovery, password, plain, error)));
  }

  @Test
  public void doesNotQueueWhenDisabled() {
    RecordingDelegate delegate = new RecordingDelegate();
    List<Event> queued = new ArrayList<>();
    ConfigurableEmailEventListenerProvider provider =
        new ConfigurableEmailEventListenerProvider(delegate, false, queued::add);

    provider.onEvent(recoveryCodeLogin());

    assertThat(queued.isEmpty(), is(true));
    assertThat(delegate.events.size(), is(1));
  }

  @Test
  public void doesNotQueueWithoutRealmOrUser() {
    List<Event> queued = new ArrayList<>();
    ConfigurableEmailEventListenerProvider provider =
        new ConfigurableEmailEventListenerProvider(new RecordingDelegate(), true, queued::add);

    Event noUser = recoveryCodeLogin();
    noUser.setUserId(null);
    Event noRealm = recoveryCodeLogin();
    noRealm.setRealmId(null);
    provider.onEvent(noUser);
    provider.onEvent(noRealm);

    assertThat(queued.isEmpty(), is(true));
  }

  @Test
  public void shipsTemplatesAndMessages() throws Exception {
    Map<String, String> templates =
        ImmutableMap.of(
            ConfigurableEmailEventListenerProvider.RECOVERY_CODE_LOGIN_TEMPLATE,
            "eventRecoveryCodeLoginBody",
            ConfigurableEmailEventListenerProvider.ACCOUNT_RECOVERY_TEMPLATE,
            "eventAccountRecoveryBody");
    for (Map.Entry<String, String> template : templates.entrySet()) {
      for (String type : List.of("html", "text")) {
        String body = resource("theme-resources/templates/" + type + "/" + template.getKey());
        assertThat(body.contains(template.getValue()), is(true));
        assertThat(body.contains("event.date"), is(true));
        assertThat(body.contains("event.ipAddress"), is(true));
      }
    }

    Properties messages = new Properties();
    try (InputStream in = stream("theme-resources/messages/messages_en.properties")) {
      messages.load(in);
    }
    assertThat(
        messages.getProperty(ConfigurableEmailEventListenerProvider.RECOVERY_CODE_LOGIN_SUBJECT),
        notNullValue());
    assertThat(messages.getProperty("eventRecoveryCodeLoginBody"), notNullValue());
    assertThat(messages.getProperty("eventRecoveryCodeLoginBodyHtml"), notNullValue());
    assertThat(
        messages.getProperty(ConfigurableEmailEventListenerProvider.ACCOUNT_RECOVERY_SUBJECT),
        notNullValue());
    assertThat(messages.getProperty("eventAccountRecoveryBody"), notNullValue());
    assertThat(messages.getProperty("eventAccountRecoveryBodyHtml"), notNullValue());
  }

  private static InputStream stream(String path) {
    InputStream in =
        ConfigurableEmailEventListenerProviderTest.class.getClassLoader().getResourceAsStream(path);
    assertThat(path, in, notNullValue());
    return in;
  }

  private static String resource(String path) throws Exception {
    try (InputStream in = stream(path)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static class RecordingDelegate implements EventListenerProvider {
    final List<Event> events = new ArrayList<>();

    @Override
    public void onEvent(Event event) {
      events.add(event);
    }

    @Override
    public void onEvent(AdminEvent event, boolean includeRepresentation) {}

    @Override
    public void close() {}
  }
}
