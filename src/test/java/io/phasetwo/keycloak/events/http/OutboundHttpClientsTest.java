package io.phasetwo.keycloak.events.http;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.conn.DnsResolver;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.conn.SystemDefaultDnsResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The client checks the connected address, including for IP-literal URLs, and never redirects. */
public class OutboundHttpClientsTest {

  HttpServer server;
  int port;
  final AtomicInteger hits = new AtomicInteger();
  final AtomicInteger targetHits = new AtomicInteger();
  final List<String> resolved = new CopyOnWriteArrayList<>();

  final DnsResolver recording =
      host -> {
        resolved.add(host);
        return SystemDefaultDnsResolver.INSTANCE.resolve(host);
      };

  @BeforeEach
  void setUp() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/hook",
        x -> {
          hits.incrementAndGet();
          x.getRequestBody().readAllBytes();
          x.sendResponseHeaders(200, -1);
          x.close();
        });
    server.createContext(
        "/moved",
        x -> {
          x.getRequestBody().readAllBytes();
          x.getResponseHeaders().add("Location", "/target");
          x.sendResponseHeaders(302, -1);
          x.close();
        });
    server.createContext(
        "/target",
        x -> {
          targetHits.incrementAndGet();
          x.sendResponseHeaders(200, -1);
          x.close();
        });
    server.start();
    port = server.getAddress().getPort();
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  @Test
  public void testResolverIsCalledForIpLiterals() throws Exception {
    OutboundHttpPolicy allow = OutboundHttpPolicy.builder().allowLoopback(true).build();
    try (CloseableHttpClient http = OutboundHttpClients.create(allow, 2000, 2000, recording);
        CloseableHttpResponse r =
            http.execute(new HttpPost("http://127.0.0.1:" + port + "/hook"))) {
      assertThat(r.getStatusLine().getStatusCode(), is(200));
    }
    assertThat(resolved, contains("127.0.0.1"));
    assertThat(hits.get(), is(1));
  }

  @Test
  public void testLiteralRefusedAtConnectWithoutUrlCheck() throws Exception {
    try (CloseableHttpClient http =
        OutboundHttpClients.create(OutboundHttpPolicy.defaults(), 2000, 2000, recording)) {
      assertThrows(
          DisallowedDestinationException.class,
          () -> http.execute(new HttpPost("http://127.0.0.1:" + port + "/hook")));
    }
    assertThat(hits.get(), is(0));
  }

  @Test
  public void testRedirectsAreNotFollowed() throws Exception {
    OutboundHttpPolicy allow = OutboundHttpPolicy.builder().allowLoopback(true).build();
    try (CloseableHttpClient http = OutboundHttpClients.create(allow);
        CloseableHttpResponse r =
            http.execute(
                new org.apache.http.client.methods.HttpGet(
                    "http://127.0.0.1:" + port + "/moved"))) {
      assertThat(r.getStatusLine().getStatusCode(), is(302));
    }
    assertThat(targetHits.get(), is(0));
  }
}
