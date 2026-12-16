package io.phasetwo.keycloak.events.http;

import com.google.common.base.Strings;
import com.google.common.net.InetAddresses;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.keycloak.Config;

/**
 * Rules for outbound HTTP requests made by the event senders (webhook delivery and OAuth2 token
 * requests): which URL schemes and destination addresses are allowed, and the connect and response
 * timeouts. Read from the event listener's SPI configuration.
 *
 * <p>Loopback, link-local, unspecified, multicast, broadcast and reserved addresses are always
 * refused. Private-network addresses are allowed unless {@link #ALLOW_PRIVATE_NETWORKS} is false.
 * Addresses in {@link #DENIED_CIDRS} are refused.
 */
public final class OutboundHttpPolicy {

  /** Allow destinations in private-use and shared address ranges. Default {@code true}. */
  public static final String ALLOW_PRIVATE_NETWORKS = "allow-private-networks";

  /** Refuse {@code http} URLs. Default {@code false}. */
  public static final String HTTPS_ONLY = "https-only";

  /** A comma-separated list of additional CIDR ranges to refuse. Default empty. */
  public static final String DENIED_CIDRS = "denied-cidrs";

  /** Connect timeout in milliseconds. Default {@code 5000}. */
  public static final String CONNECT_TIMEOUT_MS = "connect-timeout-ms";

  /** Response (socket read) timeout in milliseconds. Default {@code 10000}. */
  public static final String RESPONSE_TIMEOUT_MS = "response-timeout-ms";

  /**
   * Allow loopback destinations. Default {@code false}. Intended only for tests and local
   * development, where the receiver runs on the same host.
   */
  public static final String ALLOW_LOOPBACK = "allow-loopback";

  public static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;
  public static final int DEFAULT_RESPONSE_TIMEOUT_MS = 10000;

  private static final OutboundHttpPolicy DEFAULTS = builder().build();

  private final boolean allowPrivateNetworks;
  private final boolean httpsOnly;
  private final List<Cidr> deniedCidrs;
  private final int connectTimeoutMillis;
  private final int responseTimeoutMillis;
  private final boolean allowLoopback;

  private OutboundHttpPolicy(Builder b) {
    this.allowPrivateNetworks = b.allowPrivateNetworks;
    this.httpsOnly = b.httpsOnly;
    this.deniedCidrs = List.copyOf(b.deniedCidrs);
    this.connectTimeoutMillis = b.connectTimeoutMillis;
    this.responseTimeoutMillis = b.responseTimeoutMillis;
    this.allowLoopback = b.allowLoopback;
  }

  /**
   * @return the default policy
   */
  public static OutboundHttpPolicy defaults() {
    return DEFAULTS;
  }

  /**
   * Read the policy from an SPI configuration scope, using defaults for unset options.
   *
   * @param scope the provider's configuration scope
   * @return the policy
   * @throws IllegalArgumentException if an option has an invalid value
   */
  public static OutboundHttpPolicy fromScope(Config.Scope scope) {
    Builder b = builder();
    if (scope == null) return b.build();
    b.allowPrivateNetworks(scope.getBoolean(ALLOW_PRIVATE_NETWORKS, true));
    b.httpsOnly(scope.getBoolean(HTTPS_ONLY, false));
    b.allowLoopback(scope.getBoolean(ALLOW_LOOPBACK, false));
    b.connectTimeoutMillis(scope.getInt(CONNECT_TIMEOUT_MS, DEFAULT_CONNECT_TIMEOUT_MS));
    b.responseTimeoutMillis(scope.getInt(RESPONSE_TIMEOUT_MS, DEFAULT_RESPONSE_TIMEOUT_MS));
    String denied = scope.get(DENIED_CIDRS);
    if (!Strings.isNullOrEmpty(denied)) {
      for (String cidr : denied.split(",")) {
        if (!cidr.isBlank()) b.deniedCidr(cidr.trim());
      }
    }
    return b.build();
  }

  public static Builder builder() {
    return new Builder();
  }

  public boolean isAllowPrivateNetworks() {
    return allowPrivateNetworks;
  }

  public boolean isHttpsOnly() {
    return httpsOnly;
  }

  public List<Cidr> getDeniedCidrs() {
    return deniedCidrs;
  }

  public int getConnectTimeoutMillis() {
    return connectTimeoutMillis;
  }

  public int getResponseTimeoutMillis() {
    return responseTimeoutMillis;
  }

  public boolean isAllowLoopback() {
    return allowLoopback;
  }

  /**
   * Check a URL's scheme and, if its host is a literal IP address, the address. Host names are not
   * resolved here; their addresses are checked when a connection is made.
   *
   * @param url the URL
   * @throws DisallowedDestinationException if the URL is not allowed
   */
  public void checkUrl(String url) throws DisallowedDestinationException {
    if (Strings.isNullOrEmpty(url)) throw new DisallowedDestinationException("url is empty");
    URI uri;
    try {
      uri = new URI(url);
    } catch (URISyntaxException e) {
      throw new DisallowedDestinationException(String.format("%s is not a valid URL", url));
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (httpsOnly && !"https".equals(scheme)) {
      throw new DisallowedDestinationException(
          String.format("%s is not allowed: the URL must use https", url));
    }
    if (!"https".equals(scheme) && !"http".equals(scheme)) {
      throw new DisallowedDestinationException(
          String.format("%s is not allowed: the URL must use http or https", url));
    }
    String host = hostOf(uri);
    if (Strings.isNullOrEmpty(host)) {
      throw new DisallowedDestinationException(
          String.format("%s is not allowed: the URL has no host", url));
    }
    InetAddress literal = parseLiteral(host);
    if (literal != null) checkAddress(host, literal);
  }

  /**
   * The URL's host. {@link URI#getHost()} is null for host names {@code java.net.URI} doesn't
   * accept as server-based (such as names with underscores), which the HTTP client still connects
   * to, so fall back to the authority.
   */
  static String hostOf(URI uri) {
    if (uri.getHost() != null) return uri.getHost();
    String authority = uri.getRawAuthority();
    if (authority == null) return null;
    int at = authority.lastIndexOf('@');
    String hostPort = at < 0 ? authority : authority.substring(at + 1);
    if (hostPort.startsWith("[")) {
      int end = hostPort.indexOf(']');
      return end < 0 ? hostPort : hostPort.substring(0, end + 1);
    }
    int colon = hostPort.lastIndexOf(':');
    return colon < 0 ? hostPort : hostPort.substring(0, colon);
  }

  /**
   * The address of a host that is an IP literal (with or without IPv6 brackets), or null for a host
   * name. Never does a DNS lookup.
   */
  static InetAddress parseLiteral(String host) {
    String h = host;
    if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
    return InetAddresses.isInetAddress(h) ? InetAddresses.forString(h) : null;
  }

  /**
   * Check an address a host resolved to.
   *
   * @param host the host name, for the message
   * @param address the address
   * @throws DisallowedDestinationException if the address is not allowed
   */
  public void checkAddress(String host, InetAddress address) throws DisallowedDestinationException {
    String reason = refusalReason(address);
    if (reason != null) {
      String ip = AddressCategory.normalize(address).getHostAddress();
      throw new DisallowedDestinationException(
          host == null || host.equals(ip) || host.equals("[" + ip + "]")
              ? String.format("destination %s is not allowed: %s", ip, reason)
              : String.format("destination %s (%s) is not allowed: %s", host, ip, reason));
    }
  }

  /**
   * @param address the address
   * @return true if the address is allowed
   */
  public boolean isAllowed(InetAddress address) {
    return refusalReason(address) == null;
  }

  private String refusalReason(InetAddress address) {
    AddressCategory category = AddressCategory.of(address);
    switch (category) {
      case PUBLIC:
        break;
      case PRIVATE:
        if (!allowPrivateNetworks) return "private network addresses are not allowed";
        break;
      case LOOPBACK:
        if (!allowLoopback) return "loopback addresses are not allowed";
        break;
      case LINK_LOCAL:
        return "link-local addresses are not allowed";
      case UNSPECIFIED:
        return "unspecified addresses are not allowed";
      case MULTICAST:
        return "multicast addresses are not allowed";
      case BROADCAST:
        return "broadcast addresses are not allowed";
      default:
        return "reserved addresses are not allowed";
    }
    for (Cidr cidr : deniedCidrs) {
      if (cidr.contains(address)) return String.format("address is in denied range %s", cidr);
    }
    return null;
  }

  @Override
  public String toString() {
    return String.format(
        "%s=%b, %s=%b, %s=%s, %s=%d, %s=%d, %s=%b",
        ALLOW_PRIVATE_NETWORKS,
        allowPrivateNetworks,
        HTTPS_ONLY,
        httpsOnly,
        DENIED_CIDRS,
        deniedCidrs,
        CONNECT_TIMEOUT_MS,
        connectTimeoutMillis,
        RESPONSE_TIMEOUT_MS,
        responseTimeoutMillis,
        ALLOW_LOOPBACK,
        allowLoopback);
  }

  public static final class Builder {
    private boolean allowPrivateNetworks = true;
    private boolean httpsOnly = false;
    private final List<Cidr> deniedCidrs = new ArrayList<>();
    private int connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS;
    private int responseTimeoutMillis = DEFAULT_RESPONSE_TIMEOUT_MS;
    private boolean allowLoopback = false;

    private Builder() {}

    public Builder allowPrivateNetworks(boolean allow) {
      this.allowPrivateNetworks = allow;
      return this;
    }

    public Builder httpsOnly(boolean httpsOnly) {
      this.httpsOnly = httpsOnly;
      return this;
    }

    /**
     * @param cidr a CIDR range to refuse
     * @throws IllegalArgumentException if the range is not valid
     */
    public Builder deniedCidr(String cidr) {
      this.deniedCidrs.add(Cidr.parse(cidr));
      return this;
    }

    public Builder connectTimeoutMillis(int millis) {
      if (millis <= 0) {
        throw new IllegalArgumentException(CONNECT_TIMEOUT_MS + " must be greater than 0");
      }
      this.connectTimeoutMillis = millis;
      return this;
    }

    public Builder responseTimeoutMillis(int millis) {
      if (millis <= 0) {
        throw new IllegalArgumentException(RESPONSE_TIMEOUT_MS + " must be greater than 0");
      }
      this.responseTimeoutMillis = millis;
      return this;
    }

    /** For tests and local development only. */
    public Builder allowLoopback(boolean allow) {
      this.allowLoopback = allow;
      return this;
    }

    public OutboundHttpPolicy build() {
      return new OutboundHttpPolicy(this);
    }
  }
}
