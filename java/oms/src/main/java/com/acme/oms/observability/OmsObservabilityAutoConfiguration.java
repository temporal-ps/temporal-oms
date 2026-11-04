package com.acme.oms.observability;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Provides the OpenTelemetry SDK that exports traces over OTLP gRPC.
 *
 * <p>Standard {@code OTEL_*} environment variables and system properties override the defaults in
 * {@link #DEFAULTS}: for example {@code OTEL_EXPORTER_OTLP_ENDPOINT}, {@code
 * OTEL_RESOURCE_ATTRIBUTES}, and {@code OTEL_SDK_DISABLED}. {@code service.name} is always
 * {@code spring.application.name}. Metrics and logs are not exported through OpenTelemetry;
 * metrics are scraped from the Micrometer Prometheus endpoint.
 *
 * <p>The Temporal Spring Boot starter registers its tracing interceptors on every client and
 * worker when an {@link OpenTelemetry} bean exists, so this class runs before the starter's
 * tracing configuration.
 */
@AutoConfiguration(
    beforeName = {
      "io.temporal.spring.boot.autoconfigure.OpenTracingAutoConfiguration",
      "org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration"
    })
public class OmsObservabilityAutoConfiguration {

  static final AttributeKey<String> SERVICE_NAME = AttributeKey.stringKey("service.name");

  static final Map<String, String> DEFAULTS =
      Map.of(
          "otel.exporter.otlp.protocol", "grpc",
          "otel.exporter.otlp.endpoint", "http://localhost:4317",
          "otel.traces.exporter", "otlp",
          "otel.metrics.exporter", "none",
          "otel.logs.exporter", "none",
          "otel.propagators", "tracecontext,baggage");

  @Bean
  @ConditionalOnMissingBean(OpenTelemetry.class)
  public OpenTelemetrySdk openTelemetry(
      @Value("${spring.application.name:unknown_service:java}") String serviceName) {
    return AutoConfiguredOpenTelemetrySdk.builder()
        .addPropertiesSupplier(() -> DEFAULTS)
        .addResourceCustomizer(
            (resource, config) ->
                resource.merge(Resource.create(Attributes.of(SERVICE_NAME, serviceName))))
        .build()
        .getOpenTelemetrySdk();
  }
}
