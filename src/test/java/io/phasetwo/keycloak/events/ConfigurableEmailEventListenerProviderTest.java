package io.phasetwo.keycloak.events;

import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;

import com.google.common.collect.ImmutableMap;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
    String template = ConfigurableEmailEventListenerProvider.RECOVERY_CODE_LOGIN_TEMPLATE;
    for (String type : List.of("html", "text")) {
      String body = resource("theme-resources/templates/" + type + "/" + template);
      assertThat(body.contains("eventRecoveryCodeLoginBody"), is(true));
      assertThat(body.contains("event.date"), is(true));
      assertThat(body.contains("event.ipAddress"), is(true));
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
