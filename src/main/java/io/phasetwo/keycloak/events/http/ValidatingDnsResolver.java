package io.phasetwo.keycloak.events.http;

import java.net.InetAddress;
import java.net.UnknownHostException;
import org.apache.http.conn.DnsResolver;
import org.apache.http.impl.conn.SystemDefaultDnsResolver;

/**
 * Resolves a host and checks every address it resolves to against an {@link OutboundHttpPolicy}.
 * If any address is not allowed, the host is refused; otherwise the checked addresses are returned
 * and the connection is made to one of them, so the address checked is the address connected to.
 *
 * <p>The HTTP client calls this for IP-literal hosts as well as host names (it parses literals
 * without a DNS lookup).
 */
public class ValidatingDnsResolver implements DnsResolver {

  private final OutboundHttpPolicy policy;
  private final DnsResolver delegate;

  public ValidatingDnsResolver(OutboundHttpPolicy policy) {
    this(policy, SystemDefaultDnsResolver.INSTANCE);
  }

  public ValidatingDnsResolver(OutboundHttpPolicy policy, DnsResolver delegate) {
    this.policy = policy;
    this.delegate = delegate;
  }

  @Override
  public InetAddress[] resolve(String host) throws UnknownHostException {
    String h = host;
    if (h != null && h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
    InetAddress[] addresses = delegate.resolve(h);
    if (addresses == null || addresses.length == 0) throw new UnknownHostException(host);
    for (InetAddress address : addresses) {
      policy.checkAddress(host, address);
    }
    return addresses.clone();
  }
}
