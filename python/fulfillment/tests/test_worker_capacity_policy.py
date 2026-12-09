"""Check the Python workers against the poller policy in specs/poller-autoscaling/spec.md.

For each poll type a worker uses, the worker must declare its slot count and
PollerBehaviorAutoscaling, and the maximum must not exceed slots / 4 (activity,
Nexus) or slots / 8 (workflow, which runs separate sticky and normal pools).
A worker with an activity executor must have activity slots equal to its
executor threads.
"""

from __future__ import annotations

import shutil
from concurrent.futures import ThreadPoolExecutor
from collections.abc import Awaitable, Callable
from typing import Any

import pytest
from temporalio.client import Client
from temporalio.testing import WorkflowEnvironment
from temporalio.worker import PollerBehaviorAutoscaling, PollerBehaviorSimpleMaximum, Worker

from src.converter import proto_pydantic_data_converter
from src.workers.fulfillment_worker import build_fulfillment_worker
from src.workers.location_events_worker import build_location_events_worker
from src.workers.shipping_worker import build_shipping_worker

# (poll type, config key that enables it, slot key, behavior key, legacy poller key, divisor)
_POOLS = (
    ("workflow", "workflows", "max_concurrent_workflow_tasks", "workflow_task_poller_behavior",
     "max_concurrent_workflow_task_polls", 8),
    ("activity", "activities", "max_concurrent_activities", "activity_task_poller_behavior",
     "max_concurrent_activity_task_polls", 4),
    ("nexus", "nexus_service_handlers", "max_concurrent_nexus_tasks", "nexus_task_poller_behavior",
     None, 4),
)


def violations(name: str, cfg: dict[str, Any]) -> list[str]:
    """Return one message per policy violation in a worker config; empty when it complies."""
    found: list[str] = []
    for poll_type, enabled_key, slot_key, behavior_key, legacy_key, divisor in _POOLS:
        if not cfg.get(enabled_key):
            continue
        slots = cfg.get(slot_key)
        behavior = cfg.get(behavior_key)
        if slots is None:
            found.append(f"{name}: {poll_type} slots are not declared")
        if legacy_key and cfg.get(legacy_key) is not None:
            found.append(f"{name}: {poll_type} sets legacy {legacy_key}, which overrides the poller behavior")
        if not isinstance(behavior, PollerBehaviorAutoscaling):
            found.append(f"{name}: {poll_type} poller behavior is not autoscaling")
            continue
        if slots is not None and behavior.maximum > slots // divisor:
            found.append(
                f"{name}: {poll_type} maximum {behavior.maximum} > slots / {divisor} ({slots // divisor})"
            )
    threads = getattr(cfg.get("activity_executor"), "_max_workers", None)
    activity_slots = cfg.get("max_concurrent_activities")
    if threads is not None and activity_slots is not None and activity_slots != threads:
        found.append(f"{name}: activity slots {activity_slots} != executor threads {threads}")
    return found


@pytest.mark.parametrize(
    "build",
    [build_fulfillment_worker, build_shipping_worker, build_location_events_worker],
    ids=["agents", "fulfillment-shipping", "fulfillment-location-events"],
)
async def test_worker_follows_poller_policy(
    build: Callable[[], Awaitable[Worker]], monkeypatch: pytest.MonkeyPatch
) -> None:
    async with await WorkflowEnvironment.start_local(
        data_converter=proto_pydantic_data_converter,
        dev_server_existing_path=shutil.which("temporal"),
    ) as env:

        async def connect(*_args: Any, **_kwargs: Any) -> Client:
            return env.client

        monkeypatch.setattr(Client, "connect", connect)
        worker = await build()
        assert violations(worker.task_queue, dict(worker.config())) == []


_COMPLIANT: dict[str, Any] = {
    "workflows": [object],
    "activities": [object],
    "max_concurrent_workflow_tasks": 100,
    "max_concurrent_activities": 100,
    "workflow_task_poller_behavior": PollerBehaviorAutoscaling(minimum=5, initial=5, maximum=12),
    "activity_task_poller_behavior": PollerBehaviorAutoscaling(minimum=5, initial=5, maximum=25),
}


def test_compliant_config_passes() -> None:
    assert violations("q", _COMPLIANT) == []


def test_flags_workflow_maximum_above_slots_over_eight() -> None:
    cfg = {**_COMPLIANT, "workflow_task_poller_behavior": PollerBehaviorAutoscaling(maximum=25)}
    assert violations("q", cfg) == ["q: workflow maximum 25 > slots / 8 (12)"]


def test_flags_activity_maximum_above_slots_over_four() -> None:
    cfg = {**_COMPLIANT, "max_concurrent_activities": 10}
    assert violations("q", cfg) == ["q: activity maximum 25 > slots / 4 (2)"]


def test_flags_undeclared_slots_and_default_behavior() -> None:
    cfg = {"nexus_service_handlers": [object()]}
    assert violations("q", cfg) == [
        "q: nexus slots are not declared",
        "q: nexus poller behavior is not autoscaling",
    ]


def test_flags_simple_maximum() -> None:
    cfg = {**_COMPLIANT, "activity_task_poller_behavior": PollerBehaviorSimpleMaximum(maximum=5)}
    assert violations("q", cfg) == ["q: activity poller behavior is not autoscaling"]


def test_flags_activity_slots_not_matching_executor_threads() -> None:
    cfg = {**_COMPLIANT, "activity_executor": ThreadPoolExecutor(max_workers=10)}
    assert violations("q", cfg) == ["q: activity slots 100 != executor threads 10"]


def test_flags_legacy_poller_count() -> None:
    cfg = {**_COMPLIANT, "max_concurrent_activity_task_polls": 5}
    assert violations("q", cfg) == [
        "q: activity sets legacy max_concurrent_activity_task_polls, which overrides the poller behavior"
    ]
