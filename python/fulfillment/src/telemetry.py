"""Process-wide telemetry for the fulfillment Python worker.

Metrics: the Temporal Core SDK serves Prometheus metrics on
``settings.metrics_bind_address`` (default ``0.0.0.0:9074``).

Traces: the OpenTelemetry SDK exports spans over OTLP gRPC. Standard ``OTEL_*``
environment variables configure the exporter endpoint (default
``http://localhost:4317``), propagators, and extra resource attributes.
``service.name`` is always ``fulfillment-python-worker``.

Both workers in the process share one ``Runtime`` and one tracer provider.
"""
from __future__ import annotations

from functools import cache

from opentelemetry import trace
from opentelemetry.exporter.otlp.proto.grpc.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import SERVICE_NAME, Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from temporalio.contrib.opentelemetry import TracingInterceptor
from temporalio.runtime import PrometheusConfig, Runtime, TelemetryConfig

from src.config import settings

SERVICE = "fulfillment-python-worker"


@cache
def runtime() -> Runtime:
    """Return the shared Temporal runtime that serves Prometheus metrics."""
    return Runtime(
        telemetry=TelemetryConfig(
            metrics=PrometheusConfig(bind_address=settings.metrics_bind_address)
        )
    )


@cache
def tracing_interceptor() -> TracingInterceptor:
    """Install the global tracer provider and return the shared Temporal tracing interceptor."""
    provider = TracerProvider(resource=Resource.create({SERVICE_NAME: SERVICE}))
    provider.add_span_processor(BatchSpanProcessor(OTLPSpanExporter()))
    trace.set_tracer_provider(provider)
    return TracingInterceptor()
