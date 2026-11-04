package com.acme.oms.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class OmsObservabilityAutoConfigurationTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(OmsObservabilityAutoConfiguration.class))
          .withPropertyValues("spring.application.name=apps-workers");

  @Test
  void providesSdkWithW3cPropagation() {
    runner.run(
        context -> {
          OpenTelemetrySdk sdk = context.getBean(OpenTelemetrySdk.class);
          assertThat(sdk.getPropagators().getTextMapPropagator().fields())
              .contains("traceparent", "tracestate", "baggage");
        });
  }

  @Test
  void setsServiceNameFromSpringApplicationName() {
    runner.run(
        context ->
            assertThat(context.getBean(OpenTelemetrySdk.class).getSdkTracerProvider().toString())
                .contains("service.name=\"apps-workers\""));
  }

  @Test
  void keepsResourceAttributesFromOtelConfiguration() {
    runner
        .withSystemProperties("otel.resource.attributes=deployment.environment=local")
        .run(
            context ->
                assertThat(
                        context.getBean(OpenTelemetrySdk.class).getSdkTracerProvider().toString())
                    .contains("deployment.environment=\"local\"")
                    .contains("service.name=\"apps-workers\""));
  }

  @Test
  void backsOffWhenAnOpenTelemetryBeanExists() {
    runner
        .withBean(OpenTelemetry.class, OpenTelemetry::noop)
        .run(context -> assertThat(context).doesNotHaveBean(OpenTelemetrySdk.class));
  }
}
