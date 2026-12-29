package io.phasetwo.keycloak.events;

import io.phasetwo.keycloak.events.WebhookBatcher.BatchQueue;
import io.phasetwo.keycloak.events.WebhookBatcher.DropReason;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.jbosslog.JBossLog;

/**
 * Keeps failures of the metrics it wraps away from {@link WebhookBatcher}, which calls them while
 * it changes its queues. Keycloak's registry is shared, so other extensions' meter filters and
 * listeners run inside these calls and may throw. A failure is logged, at most once a minute, and
 * whatever was being reported is lost.
 */
@JBossLog
final class GuardedWebhookBatchMetrics implements WebhookBatchMetrics {

  static final long LOG_NANOS = TimeUnit.MINUTES.toNanos(1);

  private final WebhookBatchMetrics delegate;
  private final AtomicLong nextLogNanos = new AtomicLong(System.nanoTime());

  GuardedWebhookBatchMetrics(WebhookBatchMetrics delegate) {
    this.delegate = delegate;
  }

  private void guard(Runnable call) {
    try {
      call.run();
    } catch (Throwable t) {
      long now = System.nanoTime();
      long next = nextLogNanos.get();
      if (now - next >= 0 && nextLogNanos.compareAndSet(next, now + LOG_NANOS)) {
        log.warn("Unable to update webhook batch metrics. Webhooks are still sent.", t);
      }
    }
  }

  @Override
  public void bind(WebhookBatcher batcher) {
    guard(() -> delegate.bind(batcher));
  }

  @Override
  public void queueCreated(BatchQueue q) {
    guard(() -> delegate.queueCreated(q));
  }

  @Override
  public void queueRetired(BatchQueue q) {
    guard(() -> delegate.queueRetired(q));
  }

  @Override
  public void enqueued(BatchQueue q) {
    guard(() -> delegate.enqueued(q));
  }

  @Override
  public void request(BatchQueue q, int events, int bytes, long nanos, boolean success) {
    guard(() -> delegate.request(q, events, bytes, nanos, success));
  }

  @Override
  public void delivered(BatchQueue q, int events) {
    guard(() -> delegate.delivered(q, events));
  }

  @Override
  public void dropped(BatchQueue q, DropReason reason, int events) {
    guard(() -> delegate.dropped(q, reason, events));
  }

  @Override
  public void close() {
    guard(delegate::close);
  }
}
