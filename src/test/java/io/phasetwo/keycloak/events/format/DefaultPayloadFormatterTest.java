package io.phasetwo.keycloak.events.format;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import io.phasetwo.keycloak.representation.ExtendedAdminEvent;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.keycloak.util.JsonSerialization;

public class DefaultPayloadFormatterTest {

  static ExtendedAdminEvent event(String id) {
    ExtendedAdminEvent e = new ExtendedAdminEvent();
    e.setId(id);
    e.setType("access.LOGIN");
    return e;
  }

  @Test
  public void testSingleEventIsUnchanged() throws Exception {
    ExtendedAdminEvent e = event("e1");
    FormattedPayload p = new DefaultPayloadFormatter().format(List.of(e), Map.of());
    assertThat(p.bodyAsString(), is(JsonSerialization.writeValueAsString(e)));
  }

  @Test
  public void testBatchingSendsAnArray() throws Exception {
    DefaultPayloadFormatter f = new DefaultPayloadFormatter();
    Map<String, String> batched = Map.of("batch.enabled", "true");
    ExtendedAdminEvent e1 = event("e1");
    ExtendedAdminEvent e2 = event("e2");
    assertThat(
        f.format(List.of(e1), batched).bodyAsString(),
        is(JsonSerialization.writeValueAsString(List.of(e1))));
    assertThat(
        f.format(List.of(e1, e2), batched).bodyAsString(),
        is(JsonSerialization.writeValueAsString(List.of(e1, e2))));
  }
}
