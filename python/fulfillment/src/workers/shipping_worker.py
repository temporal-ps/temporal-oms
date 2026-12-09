from __future__ import annotations

import logging
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta

from temporalio.client import Client
from src.converter import proto_pydantic_data_converter
from temporalio.worker import PollerBehaviorAutoscaling, Worker

from src import telemetry
from src.config import settings
from src.agents.activities.shipping import ShippingActivities

_TASK_QUEUE = "fulfillment-shipping"
_log = logging.getLogger(__name__)


async def build_shipping_worker() -> Worker:
    client = await Client.connect(
        settings.temporal_fulfillment_address,
        namespace=settings.temporal_fulfillment_namespace,
        api_key=settings.temporal_fulfillment_api_key or None,
        data_converter=proto_pydantic_data_converter,
        runtime=telemetry.runtime(),
        interceptors=[telemetry.tracing_interceptor()],
    )
    _log.info("[%s] connected — activities: verify_address, get_carrier_rates (enablements-api)", _TASK_QUEUE)
    shipping_activities = ShippingActivities()
    activity_slots = 10
    return Worker(
        client,
        task_queue=_TASK_QUEUE,
        activities=[
            shipping_activities.verify_address,
            shipping_activities.get_carrier_rates,
        ],
        # Sync activities run one per thread, so slots match the executor size.
        activity_executor=ThreadPoolExecutor(max_workers=activity_slots),
        max_concurrent_activities=activity_slots,
        max_task_queue_activities_per_second=3.0,
        # Poller bounds follow specs/poller-autoscaling/spec.md: maximum is
        # slots / 4 and the floor of 5 is clamped to that maximum.
        activity_task_poller_behavior=PollerBehaviorAutoscaling(minimum=2, initial=2, maximum=2),
        graceful_shutdown_timeout=timedelta(seconds=settings.worker_shutdown_drain_seconds),
    )
