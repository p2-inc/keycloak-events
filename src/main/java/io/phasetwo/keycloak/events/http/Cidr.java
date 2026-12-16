package io.phasetwo.keycloak.events.http;

import com.google.common.net.InetAddresses;
import java.net.InetAddress;

/** An IPv4 or IPv6 address range in CIDR notation, such as {@code 203.0.113.0/24}. */
public final class Cidr {

  private final String text;
  private final byte[] network;
  private final int prefixLength;

  private Cidr(String text, byte[] network, int prefixLength) {
    this.text = text;
    this.network = network;
    this.prefixLength = prefixLength;
  }

  /**
   * Parse a range. An address without a prefix length is a range of one address. Never does a DNS
   * lookup.
   *
   * @param text the range, such as {@code 10.1.0.0/16} or {@code 2001:db8::/32}
   * @return the range
   * @throws IllegalArgumentException if the text is not a valid range
   */
  public static Cidr parse(String text) {
    String s = text == null ? "" : text.trim();
    int slash = s.indexOf('/');
    String addressPart = slash < 0 ? s : s.substring(0, slash);
    if (!InetAddresses.isInetAddress(addressPart)) {
      throw new IllegalArgumentException(String.format("%s is not a valid CIDR range", text));
    }
    byte[] network = AddressCategory.normalize(InetAddresses.forString(addressPart)).getAddress();
    int bits = network.length * 8;
    int prefix = bits;
    if (slash >= 0) {
      try {
        prefix = Integer.parseInt(s.substring(slash + 1));
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(String.format("%s is not a valid CIDR range", text));
      }
      // an IPv4-mapped range such as ::ffff:10.0.0.0/104 is matched as its IPv4 equivalent
      if (network.length == 4 && addressPart.contains(":")) {
        prefix -= 96;
      }
      if (prefix < 0 || prefix > bits) {
        throw new IllegalArgumentException(String.format("%s is not a valid CIDR range", text));
      }
    }
    return new Cidr(s, network, prefix);
  }

  /**
   * Whether the range contains an address. IPv4-mapped and similar IPv6 forms of an IPv4 address
   * are matched as the IPv4 address.
   *
   * @param address the address
   * @return true if the address is in the range
   */
  public boolean contains(InetAddress address) {
    byte[] b = AddressCategory.normalize(address).getAddress();
    if (b.length != network.length) return false;
    int full = prefixLength / 8;
    for (int i = 0; i < full; i++) {
      if (b[i] != network[i]) return false;
    }
    int rest = prefixLength % 8;
    if (rest == 0) return true;
    int mask = (0xff << (8 - rest)) & 0xff;
    return (b[full] & mask) == (network[full] & mask);
  }

  @Override
  public String toString() {
    return text;
  }
}
