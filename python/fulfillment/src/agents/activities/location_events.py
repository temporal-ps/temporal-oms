from __future__ import annotations

from temporalio import activity

from acme.fulfillment.domain.v1.shipping_agent_p2p import (
    GetLocationEventsRequest,
    GetLocationEventsResponse,
)
from temporalio.exceptions import ApplicationError

from src.services.enablements_integrations import (
    EnablementsIntegrationError,
    EnablementsIntegrationsClient,
)


class LocationEventsActivities:
    """Sync activities that call the blocking location-events client.

    Registered on the ``fulfillment-location-events`` worker, which runs each
    activity on its own executor thread.
    """

    def __init__(self, client: EnablementsIntegrationsClient | None = None) -> None:
        self._client = client or EnablementsIntegrationsClient()

    @activity.defn
    def get_location_events(
        self,
        request: GetLocationEventsRequest,
    ) -> GetLocationEventsResponse:
        activity.logger.info(
            "get_location_events via enablements-api for %.4f,%.4f",
            request.coordinate.latitude,
            request.coordinate.longitude,
        )
        try:
            return self._client.get_location_events(request)
        except EnablementsIntegrationError as e:
            raise ApplicationError(str(e), type=e.code, non_retryable=e.status < 500) from e
