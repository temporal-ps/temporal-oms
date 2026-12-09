"""Worker for the ``fulfillment-location-events`` task queue.

``get_location_events`` calls a dependency that has only a blocking client.
This worker runs it as a sync activity, one per executor thread, with activity
slots equal to threads, so the worker claims only tasks it can start at once.
"""
from __future__ import annotations

import logging
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta

from temporalio.client import Client
from temporalio.worker import PollerBehaviorAutoscaling, Worker

from src import telemetry
from src.agents.activities.location_events import LocationEventsActivities
from src.config import settings
from src.converter import proto_pydantic_data_converter

TASK_QUEUE = "fulfillment-location-events"
_log = logging.getLogger(__name__)


async def build_location_events_worker() -> Worker:
    client = await Client.connect(
        settings.temporal_fulfillment_address,
        namespace=settings.temporal_fulfillment_namespace,
        api_key=settings.temporal_fulfillment_api_key or None,
        data_converter=proto_pydantic_data_converter,
        runtime=telemetry.runtime(),
        interceptors=[telemetry.tracing_interceptor()],
    )
    _log.info("[%s] connected; activities: get_location_events (enablements-api)", TASK_QUEUE)
    location_activities = LocationEventsActivities()
    activity_slots = 10
    return Worker(
        client,
        task_queue=TASK_QUEUE,
        activities=[location_activities.get_location_events],
        # Sync activities run one per thread, so slots match the executor size.
        activity_executor=ThreadPoolExecutor(max_workers=activity_slots),
        max_concurrent_activities=activity_slots,
        # Poller bounds follow specs/poller-autoscaling/spec.md: maximum is
        # slots / 4 and the floor of 5 is clamped to that maximum.
        activity_task_poller_behavior=PollerBehaviorAutoscaling(minimum=2, initial=2, maximum=2),
        graceful_shutdown_timeout=timedelta(seconds=settings.worker_shutdown_drain_seconds),
    )
