"""Entry point for python -m src.worker (as invoked by the Dockerfile).

Starts three Temporal workers in a single process concurrently:
  - agents                       (ShippingAgent workflow, LLM activities, ShippingAgent Nexus service)
  - fulfillment-shipping         (fixture-backed shipping activities, sync)
  - fulfillment-location-events  (location-events activity, sync)
"""
from __future__ import annotations

import asyncio
import logging
import signal

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)-8s %(name)s %(message)s",
    datefmt="%Y-%m-%dT%H:%M:%S",
)

from src.config import settings
from src.workers.fulfillment_worker import build_fulfillment_worker
from src.workers.location_events_worker import build_location_events_worker
from src.workers.shipping_worker import build_shipping_worker

_log = logging.getLogger(__name__)


async def main() -> None:
    _log.info("Connecting to Temporal at %s (namespace: %s)", settings.temporal_fulfillment_address, settings.temporal_fulfillment_namespace)

    workers = await asyncio.gather(
        build_fulfillment_worker(),
        build_shipping_worker(),
        build_location_events_worker(),
    )
    fulfillment, shipping, location_events = workers

    loop = asyncio.get_running_loop()
    shutdown_event = asyncio.Event()

    def _handle_sigterm(*_: object) -> None:
        shutdown_event.set()

    loop.add_signal_handler(signal.SIGTERM, _handle_sigterm)
    loop.add_signal_handler(signal.SIGINT, _handle_sigterm)

    async with fulfillment, shipping, location_events:
        _log.info("All workers polling; press Ctrl+C to stop")
        await shutdown_event.wait()
        # Drain all workers at once so the total stays within one drain window
        # (worker_shutdown_drain_seconds), not one window per worker.
        _log.info("Draining workers for up to %ss", settings.worker_shutdown_drain_seconds)
        await asyncio.gather(*(w.shutdown() for w in workers))


if __name__ == "__main__":
    asyncio.run(main())
