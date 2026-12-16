package io.phasetwo.keycloak.events.http;

import java.net.UnknownHostException;

/**
 * Thrown when an outbound request's URL or destination address isn't allowed by the {@link
 * OutboundHttpPolicy}. Extends {@link UnknownHostException} so that a {@link
 * org.apache.http.conn.DnsResolver} can refuse a host without a connection being attempted.
 */
public class DisallowedDestinationException extends UnknownHostException {

  public DisallowedDestinationException(String message) {
    super(message);
  }
}
