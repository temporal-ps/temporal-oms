"""Tests that both fulfillment workers share one metrics runtime and tracing interceptor."""
from __future__ import annotations

from typing import Any

import pytest
from opentelemetry import trace

from src import telemetry
from src.config import settings
from src.workers import fulfillment_worker, shipping_worker


@pytest.fixture(autouse=True)
def ephemeral_metrics_port(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(settings, "metrics_bind_address", "127.0.0.1:0")


def test_runtime_is_shared() -> None:
    assert telemetry.runtime() is telemetry.runtime()


def test_tracer_provider_names_the_service() -> None:
    telemetry.tracing_interceptor()
    resource = trace.get_tracer_provider().resource
    assert resource.attributes["service.name"] == telemetry.SERVICE


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("module", "build"),
    [
        (fulfillment_worker, fulfillment_worker.build_fulfillment_worker),
        (shipping_worker, shipping_worker.build_shipping_worker),
    ],
)
async def test_workers_connect_with_shared_telemetry(
    monkeypatch: pytest.MonkeyPatch, module: Any, build: Any
) -> None:
    connect_kwargs: dict[str, Any] = {}

    async def fake_connect(*_args: Any, **kwargs: Any) -> object:
        connect_kwargs.update(kwargs)
        return object()

    monkeypatch.setattr(module.Client, "connect", fake_connect)
    monkeypatch.setattr(module, "Worker", lambda *_args, **_kwargs: object())

    await build()

    assert connect_kwargs["runtime"] is telemetry.runtime()
    assert connect_kwargs["interceptors"] == [telemetry.tracing_interceptor()]
