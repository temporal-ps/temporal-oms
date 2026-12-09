from __future__ import annotations

import logging
from datetime import timedelta

from temporalio.client import Client
from temporalio.worker import PollerBehaviorAutoscaling, Worker

from src import telemetry
from src.config import settings
from src.converter import proto_pydantic_data_converter
from src.agents.activities.llm import LlmActivities
from src.agents.activities.location_events import LocationEventsActivities
from src.agents.workflows.shipping_agent import ShippingAgent
from src.services.shipping_agent_impl import ShippingAgentImpl


_TASK_QUEUE = "agents"
_log = logging.getLogger(__name__)


async def build_fulfillment_worker() -> Worker:
    client = await Client.connect(
        settings.temporal_fulfillment_address,
        namespace=settings.temporal_fulfillment_namespace,
        api_key=settings.temporal_fulfillment_api_key or None,
        data_converter=proto_pydantic_data_converter,
        runtime=telemetry.runtime(),
        interceptors=[telemetry.tracing_interceptor()],
    )
    _log.info("[%s] connected — workflows: ShippingAgent | activities: build_system_prompt, call_llm, get_location_events | nexus: ShippingAgent", _TASK_QUEUE)
    llm_activities = LlmActivities()
    location_activities = LocationEventsActivities()
    return Worker(
        client,
        task_queue=_TASK_QUEUE,
        workflows=[ShippingAgent],
        activities=[
            llm_activities.build_system_prompt,
            llm_activities.call_llm,
            location_activities.get_location_events,
        ],
        nexus_service_handlers=[ShippingAgentImpl()],
        # Poller bounds follow specs/poller-autoscaling/spec.md.
        max_concurrent_workflow_tasks=100,
        max_concurrent_activities=100,
        max_concurrent_nexus_tasks=100,
        workflow_task_poller_behavior=PollerBehaviorAutoscaling(minimum=5, initial=5, maximum=12),
        activity_task_poller_behavior=PollerBehaviorAutoscaling(minimum=5, initial=5, maximum=25),
        nexus_task_poller_behavior=PollerBehaviorAutoscaling(minimum=5, initial=5, maximum=25),
        graceful_shutdown_timeout=timedelta(seconds=settings.worker_shutdown_drain_seconds),
    )
