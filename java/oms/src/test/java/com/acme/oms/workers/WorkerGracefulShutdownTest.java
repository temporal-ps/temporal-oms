package com.acme.oms.workers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.temporal.worker.WorkerFactory;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class WorkerGracefulShutdownTest {

  @Test
  void drainsWithoutInterruptingWhenTasksFinishInTime() {
    WorkerFactory factory = mock(WorkerFactory.class);
    when(factory.isTerminated()).thenReturn(true);
    var shutdown = new WorkerGracefulShutdown(List.of(factory), Duration.ofSeconds(30));
    shutdown.start();

    shutdown.stop();

    InOrder order = inOrder(factory);
    order.verify(factory).shutdown();
    order.verify(factory).awaitTermination(anyLong(), eq(TimeUnit.NANOSECONDS));
    verify(factory, never()).shutdownNow();
    assertThat(shutdown.isRunning()).isFalse();
  }

  @Test
  void interruptsTasksStillRunningAfterDrainTimeout() {
    WorkerFactory factory = mock(WorkerFactory.class);
    when(factory.isTerminated()).thenReturn(false);
    var shutdown = new WorkerGracefulShutdown(List.of(factory), Duration.ZERO);

    shutdown.stop();

    InOrder order = inOrder(factory);
    order.verify(factory).shutdown();
    order.verify(factory).awaitTermination(0L, TimeUnit.NANOSECONDS);
    order.verify(factory).shutdownNow();
  }

  @Test
  void stopsPollingOnEveryFactoryBeforeWaiting() {
    WorkerFactory first = mock(WorkerFactory.class);
    WorkerFactory second = mock(WorkerFactory.class);
    when(first.isTerminated()).thenReturn(true);
    when(second.isTerminated()).thenReturn(true);
    var shutdown = new WorkerGracefulShutdown(List.of(first, second), Duration.ofSeconds(30));

    shutdown.stop();

    InOrder order = inOrder(first, second);
    order.verify(first).shutdown();
    order.verify(second).shutdown();
    order.verify(first).awaitTermination(anyLong(), eq(TimeUnit.NANOSECONDS));
    order.verify(second).awaitTermination(anyLong(), eq(TimeUnit.NANOSECONDS));
  }
}
