package io.phasetwo.keycloak.events.http;

import org.apache.http.client.config.RequestConfig;
import org.apache.http.config.Registry;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.DnsResolver;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.BasicHttpClientConnectionManager;

/**
 * Builds the HTTP clients used for webhook delivery and OAuth2 token requests: connect and response
 * timeouts, no redirects, and destination addresses checked against an {@link OutboundHttpPolicy}
 * at connect time.
 */
public final class OutboundHttpClients {

  private OutboundHttpClients() {}

  /**
   * A client with the policy's timeouts.
   *
   * @param policy the policy
   * @return a new client, which the caller closes
   */
  public static CloseableHttpClient create(OutboundHttpPolicy policy) {
    return create(
        policy, policy.getConnectTimeoutMillis(), policy.getResponseTimeoutMillis(), null);
  }

  /**
   * A client with the given timeouts.
   *
   * @param policy the policy
   * @param connectTimeoutMillis the connect (and connection-pool) timeout
   * @param responseTimeoutMillis the socket read timeout
   * @return a new client, which the caller closes
   */
  public static CloseableHttpClient create(
      OutboundHttpPolicy policy, int connectTimeoutMillis, int responseTimeoutMillis) {
    return create(policy, connectTimeoutMillis, responseTimeoutMillis, null);
  }

  /** Visible for tests: resolve with {@code dns} instead of the system resolver. */
  static CloseableHttpClient create(
      OutboundHttpPolicy policy,
      int connectTimeoutMillis,
      int responseTimeoutMillis,
      DnsResolver dns) {
    Registry<ConnectionSocketFactory> sockets =
        RegistryBuilder.<ConnectionSocketFactory>create()
            .register("http", PlainConnectionSocketFactory.getSocketFactory())
            .register("https", SSLConnectionSocketFactory.getSocketFactory())
            .build();
    ValidatingDnsResolver resolver =
        dns == null ? new ValidatingDnsResolver(policy) : new ValidatingDnsResolver(policy, dns);
    BasicHttpClientConnectionManager connections =
        new BasicHttpClientConnectionManager(sockets, null, null, resolver);
    RequestConfig requestConfig =
        RequestConfig.custom()
            .setConnectTimeout(connectTimeoutMillis)
            .setConnectionRequestTimeout(connectTimeoutMillis)
            .setSocketTimeout(responseTimeoutMillis)
            .setRedirectsEnabled(false)
            .build();
    return HttpClients.custom()
        .setConnectionManager(connections)
        .setDefaultRequestConfig(requestConfig)
        .disableRedirectHandling()
        .build();
  }
}
