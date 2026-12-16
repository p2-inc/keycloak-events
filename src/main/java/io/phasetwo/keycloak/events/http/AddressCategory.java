package io.phasetwo.keycloak.events.http;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * The kind of network an IP address belongs to, as far as outbound webhook delivery is concerned.
 * IPv6 addresses that embed an IPv4 address (IPv4-mapped {@code ::ffff:a.b.c.d}, IPv4-compatible
 * {@code ::a.b.c.d} and NAT64 {@code 64:ff9b::a.b.c.d}) are classified by the embedded address.
 */
public enum AddressCategory {
  /** A globally routable address. */
  PUBLIC,
  /**
   * A private-use or shared address: {@code 10.0.0.0/8}, {@code 172.16.0.0/12}, {@code
   * 192.168.0.0/16}, {@code 100.64.0.0/10}, {@code fc00::/7} and the deprecated site-local {@code
   * fec0::/10}.
   */
  PRIVATE,
  /** {@code 127.0.0.0/8} and {@code ::1}. */
  LOOPBACK,
  /** {@code 169.254.0.0/16} and {@code fe80::/10}. */
  LINK_LOCAL,
  /** {@code 0.0.0.0/8} and {@code ::}. */
  UNSPECIFIED,
  /** {@code 224.0.0.0/4} and {@code ff00::/8}. */
  MULTICAST,
  /** {@code 255.255.255.255}. */
  BROADCAST,
  /** {@code 240.0.0.0/4}, other than the broadcast address. */
  RESERVED;

  /**
   * Classify an address.
   *
   * @param address the address
   * @return its category
   */
  public static AddressCategory of(InetAddress address) {
    InetAddress a = normalize(address);
    byte[] b = a.getAddress();
    return b.length == 4 ? ofIpv4(b) : ofIpv6(b);
  }

  /**
   * The IPv4 address embedded in an IPv4-mapped, IPv4-compatible or NAT64 IPv6 address, or the
   * address itself.
   *
   * @param address the address
   * @return the address to classify and match against
   */
  public static InetAddress normalize(InetAddress address) {
    if (!(address instanceof Inet6Address)) return address;
    byte[] b = address.getAddress();
    if (isZero(b, 0, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
      return ipv4(b); // ::ffff:a.b.c.d
    }
    if (isZero(b, 0, 12) && !(isZero(b, 12, 15) && (b[15] == 0 || b[15] == 1))) {
      return ipv4(b); // ::a.b.c.d, but not :: or ::1
    }
    if ((b[0] & 0xff) == 0x00
        && (b[1] & 0xff) == 0x64
        && (b[2] & 0xff) == 0xff
        && (b[3] & 0xff) == 0x9b
        && isZero(b, 4, 12)) {
      return ipv4(b); // 64:ff9b::a.b.c.d
    }
    return address;
  }

  private static AddressCategory ofIpv4(byte[] b) {
    int o0 = b[0] & 0xff;
    int o1 = b[1] & 0xff;
    if (o0 == 0) return UNSPECIFIED;
    if (o0 == 127) return LOOPBACK;
    if (o0 == 169 && o1 == 254) return LINK_LOCAL;
    if (o0 >= 224 && o0 <= 239) return MULTICAST;
    if (o0 == 255 && o1 == 255 && (b[2] & 0xff) == 255 && (b[3] & 0xff) == 255) return BROADCAST;
    if (o0 >= 240) return RESERVED;
    if (o0 == 10) return PRIVATE;
    if (o0 == 172 && o1 >= 16 && o1 <= 31) return PRIVATE;
    if (o0 == 192 && o1 == 168) return PRIVATE;
    if (o0 == 100 && o1 >= 64 && o1 <= 127) return PRIVATE;
    return PUBLIC;
  }

  private static AddressCategory ofIpv6(byte[] b) {
    if (isZero(b, 0, 16)) return UNSPECIFIED;
    if (isZero(b, 0, 15) && b[15] == 1) return LOOPBACK;
    int o0 = b[0] & 0xff;
    int o1 = b[1] & 0xff;
    if (o0 == 0xff) return MULTICAST;
    if (o0 == 0xfe && (o1 & 0xc0) == 0x80) return LINK_LOCAL;
    if (o0 == 0xfe && (o1 & 0xc0) == 0xc0) return PRIVATE;
    if ((o0 & 0xfe) == 0xfc) return PRIVATE;
    return PUBLIC;
  }

  private static boolean isZero(byte[] b, int from, int to) {
    for (int i = from; i < to; i++) {
      if (b[i] != 0) return false;
    }
    return true;
  }

  private static InetAddress ipv4(byte[] b) {
    try {
      return Inet4Address.getByAddress(new byte[] {b[12], b[13], b[14], b[15]});
    } catch (UnknownHostException e) {
      throw new IllegalStateException(e); // not reachable: the length is always 4
    }
  }
}
