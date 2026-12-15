package io.phasetwo.keycloak.events.http;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import com.google.common.net.InetAddresses;
import java.net.Inet6Address;
import java.net.InetAddress;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

public class AddressCategoryTest {

  @ParameterizedTest(name = "{0} is {1}")
  @CsvSource({
    // IPv4
    "8.8.8.8, PUBLIC",
    "93.184.216.34, PUBLIC",
    "1.1.1.1, PUBLIC",
    "0.0.0.0, UNSPECIFIED",
    "0.1.2.3, UNSPECIFIED",
    "127.0.0.1, LOOPBACK",
    "127.255.255.254, LOOPBACK",
    "169.254.0.1, LINK_LOCAL",
    "169.254.169.254, LINK_LOCAL",
    "169.253.255.255, PUBLIC",
    "169.255.0.0, PUBLIC",
    "10.0.0.1, PRIVATE",
    "10.255.255.255, PRIVATE",
    "11.0.0.0, PUBLIC",
    "172.15.255.255, PUBLIC",
    "172.16.0.0, PRIVATE",
    "172.31.255.255, PRIVATE",
    "172.32.0.0, PUBLIC",
    "192.168.0.1, PRIVATE",
    "192.169.0.1, PUBLIC",
    "100.63.255.255, PUBLIC",
    "100.64.0.0, PRIVATE",
    "100.100.100.100, PRIVATE",
    "100.127.255.255, PRIVATE",
    "100.128.0.0, PUBLIC",
    "224.0.0.1, MULTICAST",
    "239.255.255.255, MULTICAST",
    "240.0.0.1, RESERVED",
    "255.255.255.254, RESERVED",
    "255.255.255.255, BROADCAST",
    // IPv6
    "::, UNSPECIFIED",
    "::1, LOOPBACK",
    "fe80::1, LINK_LOCAL",
    "febf:ffff::1, LINK_LOCAL",
    "fec0::1, PRIVATE",
    "fc00::1, PRIVATE",
    "fd12:3456:789a::1, PRIVATE",
    "fe00::1, PUBLIC",
    "ff02::1, MULTICAST",
    "ff05::2, MULTICAST",
    "2001:4860:4860::8888, PUBLIC",
    "2606:4700:4700::1111, PUBLIC",
    // IPv6 forms of IPv4 addresses
    "::ffff:127.0.0.1, LOOPBACK",
    "::ffff:169.254.169.254, LINK_LOCAL",
    "::ffff:10.0.0.1, PRIVATE",
    "::ffff:8.8.8.8, PUBLIC",
    "::ffff:0.0.0.0, UNSPECIFIED",
    "::127.0.0.1, LOOPBACK",
    "::0.0.0.2, UNSPECIFIED",
    "::10.0.0.1, PRIVATE",
    "64:ff9b::127.0.0.1, LOOPBACK",
    "64:ff9b::192.168.1.1, PRIVATE",
    "64:ff9b::8.8.8.8, PUBLIC",
  })
  public void testClassify(String address, AddressCategory expected) {
    assertThat(AddressCategory.of(InetAddresses.forString(address)), is(expected));
  }

  @ParameterizedTest(name = "{0} is {1}")
  @CsvSource({
    "::ffff:127.0.0.1, LOOPBACK",
    "::ffff:169.254.1.1, LINK_LOCAL",
    "::ffff:192.168.0.1, PRIVATE",
    "::ffff:255.255.255.255, BROADCAST",
    "::ffff:8.8.4.4, PUBLIC",
  })
  public void testClassifyMappedInet6Address(String address, AddressCategory expected)
      throws Exception {
    // the JDK and Guava turn ::ffff:a.b.c.d into an Inet4Address; build a real Inet6Address too
    byte[] bytes = new byte[16];
    bytes[10] = (byte) 0xff;
    bytes[11] = (byte) 0xff;
    System.arraycopy(
        InetAddresses.forString(address.substring("::ffff:".length())).getAddress(),
        0,
        bytes,
        12,
        4);
    InetAddress mapped = Inet6Address.getByAddress(null, bytes, -1);
    assertThat(mapped instanceof Inet6Address, is(true));
    assertThat(AddressCategory.of(mapped), is(expected));
  }
}
