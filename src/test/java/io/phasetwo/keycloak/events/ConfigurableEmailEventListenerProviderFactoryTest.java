package io.phasetwo.keycloak.events;

import static io.phasetwo.keycloak.events.ConfigurableEmailEventListenerProviderFactory.isRecoveryCodeLoginIncluded;
import static io.phasetwo.keycloak.events.ConfigurableEmailEventListenerProviderFactory.parseIncludedEvents;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import com.google.common.collect.ImmutableSet;
import org.junit.jupiter.api.Test;
import org.keycloak.events.EventType;

public class ConfigurableEmailEventListenerProviderFactoryTest {

  private static final ImmutableSet<EventType> DEFAULTS =
      ImmutableSet.of(
          EventType.LOGIN_ERROR, EventType.UPDATE_CREDENTIAL, EventType.REMOVE_CREDENTIAL);

  @Test
  public void missingOrBlankUsesDefaults() {
    assertThat(parseIncludedEvents(null), equalTo(DEFAULTS));
    assertThat(parseIncludedEvents(""), equalTo(DEFAULTS));
    assertThat(parseIncludedEvents("   "), equalTo(DEFAULTS));
  }

  @Test
  public void parsesConfiguredEvents() {
    assertThat(
        parseIncludedEvents("LOGIN_ERROR##user_disabled_by_permanent_lockout"),
        equalTo(
            ImmutableSet.of(EventType.LOGIN_ERROR, EventType.USER_DISABLED_BY_PERMANENT_LOCKOUT)));
  }

  @Test
  public void skipsMalformedEntries() {
    assertThat(
        parseIncludedEvents(" LOGIN_ERROR ## ##NOT_AN_EVENT##UPDATE_CREDENTIAL##"),
        equalTo(ImmutableSet.of(EventType.LOGIN_ERROR, EventType.UPDATE_CREDENTIAL)));
  }

  @Test
  public void recoveryCodeLoginIsOnByDefault() {
    assertThat(isRecoveryCodeLoginIncluded(null), is(true));
    assertThat(isRecoveryCodeLoginIncluded(""), is(true));
    assertThat(isRecoveryCodeLoginIncluded("   "), is(true));
  }

  @Test
  public void recoveryCodeLoginOnlyWhenSelectedInExplicitConfig() {
    assertThat(isRecoveryCodeLoginIncluded("LOGIN_ERROR##UPDATE_CREDENTIAL"), is(false));
    assertThat(isRecoveryCodeLoginIncluded("LOGIN_ERROR## recovery_code_login ##"), is(true));
  }

  @Test
  public void recoveryCodeLoginIsNotParsedAsEventType() {
    assertThat(
        parseIncludedEvents("RECOVERY_CODE_LOGIN##LOGIN_ERROR"),
        equalTo(ImmutableSet.of(EventType.LOGIN_ERROR)));
    assertThat(parseIncludedEvents("RECOVERY_CODE_LOGIN"), equalTo(ImmutableSet.of()));
  }
}
