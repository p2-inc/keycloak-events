package io.phasetwo.keycloak.events.http;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.common.net.InetAddresses;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.Config;

public class OutboundHttpPolicyTest {

  static InetAddress ip(String s) {
    return InetAddresses.forString(s);
  }

  @Test
  public void testDefaults() {
    OutboundHttpPolicy p = OutboundHttpPolicy.defaults();
    assertThat(p.isAllowPrivateNetworks(), is(true));
    assertThat(p.isHttpsOnly(), is(false));
    assertThat(p.isAllowLoopback(), is(false));
    assertThat(p.getDeniedCidrs().isEmpty(), is(true));
    assertThat(p.getConnectTimeoutMillis(), is(5000));
    assertThat(p.getResponseTimeoutMillis(), is(10000));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://example.com/hook",
        "http://example.com/hook",
        "HTTPS://EXAMPLE.COM/hook",
        "http://my_service:8080/hook",
        "http://10.0.0.5/hook",
        "http://172.17.0.2:8080/hook",
        "http://192.168.1.10/hook",
        "http://100.64.1.1/hook",
        "http://[fd00::1]/hook",
        "https://8.8.8.8/hook",
        "https://[2001:4860:4860::8888]/hook",
        "http://localhost/hook", // host names are checked when resolved, not here
      })
  public void testDefaultAllows(String url) {
    assertDoesNotThrow(() -> OutboundHttpPolicy.defaults().checkUrl(url));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://127.0.0.1/hook",
        "http://127.1.2.3:9000/hook",
        "http://[::1]/hook",
        "http://[::ffff:127.0.0.1]/hook",
        "http://[0:0:0:0:0:ffff:7f00:1]/hook",
        "http://169.254.169.254/latest",
        "http://[fe80::1]/hook",
        "http://0.0.0.0/hook",
        "http://[::]/hook",
        "http://224.0.0.1/hook",
        "http://[ff02::1]/hook",
        "http://255.255.255.255/hook",
        "http://user:pass@127.0.0.1/hook",
        "ftp://example.com/hook",
        "file:///etc/hosts",
        "example.com/hook",
        "",
      })
  public void testDefaultRefuses(String url) {
    assertThrows(
        DisallowedDestinationException.class, () -> OutboundHttpPolicy.defaults().checkUrl(url));
  }

  @Test
  public void testMessages() {
    DisallowedDestinationException e =
        assertThrows(
            DisallowedDestinationException.class,
            () -> OutboundHttpPolicy.defaults().checkUrl("http://127.0.0.1/hook"));
    assertThat(e.getMessage(), containsString("127.0.0.1"));
    assertThat(e.getMessage(), containsString("loopback"));

    e =
        assertThrows(
            DisallowedDestinationException.class,
            () -> OutboundHttpPolicy.defaults().checkUrl("ftp://example.com/"));
    assertThat(e.getMessage(), containsString("http or https"));
  }

  @Test
  public void testHostNameMessageIncludesAddress() {
    DisallowedDestinationException e =
        assertThrows(
            DisallowedDestinationException.class,
            () ->
                OutboundHttpPolicy.builder()
                    .allowPrivateNetworks(false)
                    .build()
                    .checkAddress("hooks.example.com", ip("10.0.0.1")));
    assertThat(e.getMessage(), containsString("hooks.example.com"));
    assertThat(e.getMessage(), containsString("10.0.0.1"));
    assertThat(e.getMessage(), containsString("private"));
  }

  @Test
  public void testHttpsOnly() {
    OutboundHttpPolicy p = OutboundHttpPolicy.builder().httpsOnly(true).build();
    assertDoesNotThrow(() -> p.checkUrl("https://example.com/hook"));
    DisallowedDestinationException e =
        assertThrows(
            DisallowedDestinationException.class, () -> p.checkUrl("http://example.com/hook"));
    assertThat(e.getMessage(), containsString("https"));
  }

  @Test
  public void testPrivateNetworksCanBeRefused() {
    OutboundHttpPolicy p = OutboundHttpPolicy.builder().allowPrivateNetworks(false).build();
    for (String a :
        List.of(
            "10.0.0.1", "172.16.5.4", "192.168.0.1", "100.64.0.1", "fd00::1", "::ffff:10.1.1.1")) {
      assertThat(a, p.isAllowed(ip(a)), is(false));
      assertThat(a, OutboundHttpPolicy.defaults().isAllowed(ip(a)), is(true));
    }
    assertThat(p.isAllowed(ip("8.8.8.8")), is(true));
  }

  @Test
  public void testLoopbackOnlyWhenExplicitlyAllowed() {
    OutboundHttpPolicy p = OutboundHttpPolicy.builder().allowLoopback(true).build();
    assertThat(p.isAllowed(ip("127.0.0.1")), is(true));
    assertThat(p.isAllowed(ip("::1")), is(true));
    // allowing loopback doesn't allow the other always-refused categories
    assertThat(p.isAllowed(ip("169.254.1.1")), is(false));
    assertThat(p.isAllowed(ip("0.0.0.0")), is(false));
    assertThat(OutboundHttpPolicy.defaults().isAllowed(ip("127.0.0.1")), is(false));
  }

  @Test
  public void testDeniedCidrs() {
    OutboundHttpPolicy p =
        OutboundHttpPolicy.builder()
            .deniedCidr("203.0.113.0/24")
            .deniedCidr("10.20.0.0/16")
            .deniedCidr("2001:db8::/32")
            .deniedCidr("198.51.100.7")
            .build();
    assertThat(p.isAllowed(ip("203.0.113.9")), is(false));
    assertThat(p.isAllowed(ip("203.0.114.9")), is(true));
    assertThat(p.isAllowed(ip("10.20.30.40")), is(false));
    assertThat(p.isAllowed(ip("10.21.0.1")), is(true));
    assertThat(p.isAllowed(ip("::ffff:10.20.1.1")), is(false));
    assertThat(p.isAllowed(ip("2001:db8:1::5")), is(false));
    assertThat(p.isAllowed(ip("2001:db9::5")), is(true));
    assertThat(p.isAllowed(ip("198.51.100.7")), is(false));
    assertThat(p.isAllowed(ip("198.51.100.8")), is(true));
  }

  @Test
  public void testCidrParsing() {
    assertThat(Cidr.parse("10.0.0.0/8").contains(ip("10.9.9.9")), is(true));
    assertThat(Cidr.parse("0.0.0.0/0").contains(ip("8.8.8.8")), is(true));
    assertThat(Cidr.parse("0.0.0.0/0").contains(ip("2001:db8::1")), is(false));
    assertThat(Cidr.parse("172.16.0.0/12").contains(ip("172.31.255.255")), is(true));
    assertThat(Cidr.parse("172.16.0.0/12").contains(ip("172.32.0.0")), is(false));
    assertThat(Cidr.parse(" ::ffff:10.0.0.0/104 ").contains(ip("10.1.2.3")), is(true));
    for (String bad : List.of("", "10.0.0.0/33", "10.0.0.0/-1", "10.0.0/8", "example.com/8", "x")) {
      assertThrows(IllegalArgumentException.class, () -> Cidr.parse(bad), bad);
    }
  }

  @Test
  public void testInvalidTimeouts() {
    assertThrows(
        IllegalArgumentException.class, () -> OutboundHttpPolicy.builder().connectTimeoutMillis(0));
    assertThrows(
        IllegalArgumentException.class,
        () -> OutboundHttpPolicy.builder().responseTimeoutMillis(-1));
  }

  @Test
  public void testHostOf() {
    assertThat(OutboundHttpPolicy.hostOf(URI.create("http://my_service:8080/x")), is("my_service"));
    assertThat(OutboundHttpPolicy.hostOf(URI.create("http://u@my_service/x")), is("my_service"));
    assertThat(OutboundHttpPolicy.hostOf(URI.create("http://[::1]:80/x")), is("[::1]"));
    assertThat(OutboundHttpPolicy.hostOf(URI.create("http://example.com/x")), is("example.com"));
  }

  @Test
  public void testFromScope() {
    OutboundHttpPolicy p =
        OutboundHttpPolicy.fromScope(
            new MapScope(
                Map.of(
                    "allow-private-networks", "false",
                    "https-only", "true",
                    "denied-cidrs", "203.0.113.0/24, 2001:db8::/32,",
                    "connect-timeout-ms", "1500",
                    "response-timeout-ms", "2500")));
    assertThat(p.isAllowPrivateNetworks(), is(false));
    assertThat(p.isHttpsOnly(), is(true));
    assertThat(p.isAllowLoopback(), is(false));
    assertThat(p.getDeniedCidrs().size(), is(2));
    assertThat(p.getConnectTimeoutMillis(), is(1500));
    assertThat(p.getResponseTimeoutMillis(), is(2500));

    OutboundHttpPolicy d = OutboundHttpPolicy.fromScope(new MapScope(Map.of()));
    assertThat(d.toString(), is(OutboundHttpPolicy.defaults().toString()));

    assertThrows(
        IllegalArgumentException.class,
        () -> OutboundHttpPolicy.fromScope(new MapScope(Map.of("denied-cidrs", "not-a-cidr"))));
  }

  @Test
  public void testResolverRefusesIfAnyAddressIsDisallowed() {
    OutboundHttpPolicy p = OutboundHttpPolicy.defaults();
    ValidatingDnsResolver allPublic =
        new ValidatingDnsResolver(p, h -> new InetAddress[] {ip("8.8.8.8"), ip("2001:db8::1")});
    assertDoesNotThrow(() -> allPublic.resolve("hooks.example.com"));

    ValidatingDnsResolver mixed =
        new ValidatingDnsResolver(p, h -> new InetAddress[] {ip("8.8.8.8"), ip("127.0.0.1")});
    DisallowedDestinationException e =
        assertThrows(
            DisallowedDestinationException.class, () -> mixed.resolve("hooks.example.com"));
    assertThat(e.getMessage(), containsString("127.0.0.1"));

    ValidatingDnsResolver mapped =
        new ValidatingDnsResolver(p, h -> new InetAddress[] {ip("::ffff:169.254.1.1")});
    assertThrows(DisallowedDestinationException.class, () -> mapped.resolve("hooks.example.com"));

    ValidatingDnsResolver empty = new ValidatingDnsResolver(p, h -> new InetAddress[0]);
    assertThrows(UnknownHostException.class, () -> empty.resolve("hooks.example.com"));
  }

  @Test
  public void testResolverChecksLiteralsAndLocalhost() throws Exception {
    // the system resolver parses literals without a lookup; their addresses are still checked
    ValidatingDnsResolver r = new ValidatingDnsResolver(OutboundHttpPolicy.defaults());
    assertThrows(DisallowedDestinationException.class, () -> r.resolve("127.0.0.1"));
    assertThrows(DisallowedDestinationException.class, () -> r.resolve("[::1]"));
    assertThrows(DisallowedDestinationException.class, () -> r.resolve("::1"));
    assertThrows(DisallowedDestinationException.class, () -> r.resolve("169.254.169.254"));
    assertThrows(DisallowedDestinationException.class, () -> r.resolve("localhost"));
    assertThat(r.resolve("10.1.2.3")[0], is(ip("10.1.2.3")));
  }

  /** A {@link Config.Scope} backed by a map, as Keycloak's SPI configuration would provide. */
  static class MapScope implements Config.Scope {
    final Map<String, String> values;

    MapScope(Map<String, String> values) {
      this.values = values;
    }

    @Override
    public String get(String key) {
      return values.get(key);
    }

    @Override
    public String get(String key, String defaultValue) {
      return values.getOrDefault(key, defaultValue);
    }

    @Override
    public String[] getArray(String key) {
      String v = values.get(key);
      return v == null ? null : v.split(",");
    }

    @Override
    public Integer getInt(String key) {
      return getInt(key, null);
    }

    @Override
    public Integer getInt(String key, Integer defaultValue) {
      String v = values.get(key);
      return v == null ? defaultValue : Integer.valueOf(v);
    }

    @Override
    public Long getLong(String key) {
      return getLong(key, null);
    }

    @Override
    public Long getLong(String key, Long defaultValue) {
      String v = values.get(key);
      return v == null ? defaultValue : Long.valueOf(v);
    }

    @Override
    public Boolean getBoolean(String key) {
      return getBoolean(key, null);
    }

    @Override
    public Boolean getBoolean(String key, Boolean defaultValue) {
      String v = values.get(key);
      return v == null ? defaultValue : Boolean.valueOf(v);
    }

    @Override
    public Config.Scope scope(String... scope) {
      return new MapScope(Map.of());
    }

    @Override
    public java.util.Set<String> getPropertyNames() {
      return values.keySet();
    }

    @Override
    public Config.Scope root() {
      return this;
    }
  }
}
