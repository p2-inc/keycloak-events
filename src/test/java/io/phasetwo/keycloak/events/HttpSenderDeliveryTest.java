package io.phasetwo.keycloak.events;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.xgp.util.BackOff;
import com.sun.net.httpserver.HttpServer;
import io.phasetwo.keycloak.events.http.DisallowedDestinationException;
import io.phasetwo.keycloak.events.http.OutboundHttpPolicy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Webhook delivery doesn't follow redirects, times out, and refuses disallowed destinations. */
public class HttpSenderDeliveryTest {

  static final OutboundHttpPolicy LOOPBACK =
      OutboundHttpPolicy.builder().allowLoopback(true).build();

  ScheduledExecutorService exec;
  HttpServer server;
  int port;
  final AtomicInteger hookHits = new AtomicInteger();
  final AtomicInteger redirectTargetHits = new AtomicInteger();
  final AtomicInteger slowHits = new AtomicInteger();

  @BeforeEach
  void setUp() throws Exception {
    exec = Executors.newSingleThreadScheduledExecutor();
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/hook",
        x -> {
          hookHits.incrementAndGet();
          x.getRequestBody().readAllBytes();
          x.sendResponseHeaders(204, -1);
          x.close();
        });
    server.createContext(
        "/redirect",
        x -> {
          x.getRequestBody().readAllBytes();
          x.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/target");
          x.sendResponseHeaders(307, -1);
          x.close();
        });
    server.createContext(
        "/see-other",
        x -> {
          x.getRequestBody().readAllBytes();
          x.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/target");
          x.sendResponseHeaders(303, -1);
          x.close();
        });
    server.createContext(
        "/target",
        x -> {
          redirectTargetHits.incrementAndGet();
          x.getRequestBody().readAllBytes();
          x.sendResponseHeaders(200, -1);
          x.close();
        });
    server.createContext(
        "/slow",
        x -> {
          slowHits.incrementAndGet();
          x.getRequestBody().readAllBytes();
          try {
            Thread.sleep(3000);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          try {
            x.sendResponseHeaders(200, -1);
          } catch (IOException ignored) {
          }
          x.close();
        });
    server.setExecutor(Executors.newCachedThreadPool());
    server.start();
    port = server.getAddress().getPort();
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
    exec.shutdownNow();
  }

  HttpSenderEventListenerProvider provider(String url, OutboundHttpPolicy policy) {
    HttpSenderEventListenerProvider p = new HttpSenderEventListenerProvider(null, exec);
    Map<String, Object> config = new HashMap<>();
    config.put("targetUri", url);
    p.setConfig(config);
    p.setOutboundPolicy(policy);
    return p;
  }

  SenderEventListenerProvider.SenderException send(HttpSenderEventListenerProvider p) {
    return assertThrows(
        SenderEventListenerProvider.SenderException.class,
        () -> p.send(p.new SenderTask(Map.of("id", "e1"), BackOff.STOP_BACKOFF)));
  }

  @Test
  public void testDeliversWhenAllowed() throws Exception {
    HttpSenderEventListenerProvider p = provider("http://127.0.0.1:" + port + "/hook", LOOPBACK);
    p.send(p.new SenderTask(Map.of("id", "e1"), BackOff.STOP_BACKOFF));
    assertThat(hookHits.get(), is(1));
  }

  @Test
  public void testRedirectIsAFailureAndNotFollowed() {
    for (String path : new String[] {"/redirect", "/see-other"}) {
      HttpSenderEventListenerProvider p = provider("http://127.0.0.1:" + port + path, LOOPBACK);
      SenderEventListenerProvider.SenderException e = send(p);
      assertThat(path, e.getCause() == null, is(true)); // failed on the 3xx status itself
      assertThat(path, e.isRetryable(), is(false)); // same 3xx every time, so no retry
    }
    assertThat(redirectTargetHits.get(), is(0));
  }

  @Test
  public void testResponseTimeout() {
    OutboundHttpPolicy policy =
        OutboundHttpPolicy.builder().allowLoopback(true).responseTimeoutMillis(300).build();
    HttpSenderEventListenerProvider p = provider("http://127.0.0.1:" + port + "/slow", policy);
    long start = System.nanoTime();
    SenderEventListenerProvider.SenderException e = send(p);
    long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
    assertThat(e.getCause(), instanceOf(SocketTimeoutException.class));
    assertThat("timed out well before the receiver answered", elapsedMillis < 2500, is(true));
  }

  @Test
  public void testLoopbackRefusedByDefault() {
    for (String url :
        new String[] {
          "http://127.0.0.1:" + port + "/hook",
          "http://[::1]:" + port + "/hook",
          "http://localhost:" + port + "/hook",
        }) {
      HttpSenderEventListenerProvider p = provider(url, OutboundHttpPolicy.defaults());
      SenderEventListenerProvider.SenderException e = send(p);
      assertThat(url, e.isRetryable(), is(false));
      assertThat(url, e.getCause(), instanceOf(DisallowedDestinationException.class));
    }
    assertThat(hookHits.get(), is(0));
  }

  @Test
  public void testHttpsOnlyRefusesHttp() {
    OutboundHttpPolicy policy =
        OutboundHttpPolicy.builder().allowLoopback(true).httpsOnly(true).build();
    HttpSenderEventListenerProvider p = provider("http://127.0.0.1:" + port + "/hook", policy);
    SenderEventListenerProvider.SenderException e = send(p);
    assertThat(e.getCause(), instanceOf(DisallowedDestinationException.class));
    assertThat(hookHits.get(), is(0));
  }
}
