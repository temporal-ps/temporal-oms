package com.acme.oms.workers;

import io.temporal.worker.WorkerFactory;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;

/**
 * Registers {@link WorkerGracefulShutdown} for every application that has a {@link WorkerFactory}
 * bean.
 *
 * <p>{@code oms.workers.shutdown-drain-timeout} sets the drain window. {@code acme.oms.yaml} binds
 * it to the {@code WORKER_SHUTDOWN_DRAIN_SECONDS} environment variable, which the Kubernetes worker
 * manifests set next to {@code terminationGracePeriodSeconds}.
 */
@AutoConfiguration(
    afterName = "io.temporal.spring.boot.autoconfigure.RootNamespaceAutoConfiguration")
@ConditionalOnBean(WorkerFactory.class)
public class WorkerGracefulShutdownAutoConfiguration {

  @Bean
  public WorkerGracefulShutdown workerGracefulShutdown(
      ObjectProvider<WorkerFactory> factories,
      @Value("${oms.workers.shutdown-drain-timeout:30s}") Duration drainTimeout) {
    return new WorkerGracefulShutdown(factories.orderedStream().toList(), drainTimeout);
  }
}
