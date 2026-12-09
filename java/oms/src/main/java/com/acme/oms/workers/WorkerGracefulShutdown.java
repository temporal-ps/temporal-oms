package com.acme.oms.workers;

import io.temporal.worker.WorkerFactory;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Drains Temporal workers when the Spring context closes.
 *
 * <p>{@link #stop()} calls {@link WorkerFactory#shutdown()} so the workers stop polling, then
 * waits up to {@code drainTimeout} for in-flight workflow, activity, and Nexus tasks to finish.
 * Tasks still running after the timeout are interrupted with {@link
 * WorkerFactory#shutdownNow()}; Temporal retries those activities on another worker.
 *
 * <p>The Kubernetes {@code terminationGracePeriodSeconds} for the pod must exceed {@code
 * drainTimeout}, or the kubelet sends SIGKILL before the drain completes.
 */
public class WorkerGracefulShutdown implements SmartLifecycle {

  private static final Logger log = LoggerFactory.getLogger(WorkerGracefulShutdown.class);

  private final List<WorkerFactory> factories;
  private final Duration drainTimeout;
  private volatile boolean running;

  public WorkerGracefulShutdown(List<WorkerFactory> factories, Duration drainTimeout) {
    this.factories = factories;
    this.drainTimeout = drainTimeout;
  }

  @Override
  public void start() {
    running = true;
  }

  @Override
  public void stop() {
    running = false;
    if (factories.isEmpty()) {
      return;
    }
    log.info("Draining Temporal workers for up to {}", drainTimeout);
    factories.forEach(WorkerFactory::shutdown);

    long deadline = System.nanoTime() + drainTimeout.toNanos();
    for (WorkerFactory factory : factories) {
      long remaining = Math.max(0, deadline - System.nanoTime());
      factory.awaitTermination(remaining, TimeUnit.NANOSECONDS);
      if (!factory.isTerminated()) {
        log.warn("Temporal workers did not drain within {}; interrupting in-flight tasks", drainTimeout);
        factory.shutdownNow();
      }
    }
    log.info("Temporal workers stopped");
  }

  @Override
  public boolean isRunning() {
    return running;
  }
}
