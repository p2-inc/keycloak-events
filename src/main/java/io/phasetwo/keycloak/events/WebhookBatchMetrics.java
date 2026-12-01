package io.phasetwo.keycloak.events;

import io.phasetwo.keycloak.events.WebhookBatcher.BatchQueue;
import io.phasetwo.keycloak.events.WebhookBatcher.DropReason;

/**
 * What {@link WebhookBatcher} reports about its queues and sends. {@link #NOOP} when metrics are
 * off or Micrometer isn't available; otherwise {@link MicrometerWebhookBatchMetrics}.
 */
interface WebhookBatchMetrics {

  /** Called once, when the batcher is created. */
  default void bind(WebhookBatcher batcher) {}

  /** A queue was created for a webhook. */
  default void queueCreated(BatchQueue q) {}

  /** A webhook's queue was idle and has been forgotten. */
  default void queueRetired(BatchQueue q) {}

  /** An event was queued. */
  default void enqueued(BatchQueue q) {}

  /**
   * A request was sent and answered or failed.
   *
   * @param q the queue
   * @param events events in the request
   * @param bytes request body size
   * @param nanos how long the request took
   * @param success whether the receiver accepted it
   */
  default void request(BatchQueue q, int events, int bytes, long nanos, boolean success) {}

  /** Events were delivered. */
  default void delivered(BatchQueue q, int events) {}

  /** Events were dropped. */
  default void dropped(BatchQueue q, DropReason reason, int events) {}

  /** The batcher has shut down. */
  default void close() {}

  WebhookBatchMetrics NOOP = new WebhookBatchMetrics() {};
}
