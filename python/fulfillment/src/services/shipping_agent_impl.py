from __future__ import annotations

import uuid

import nexusrpc
from nexusrpc.handler import StartOperationContext, service_handler, sync_operation
from temporalio import nexus
from temporalio.client import WithStartWorkflowOperation, WorkflowUpdateFailedError
from temporalio.common import WorkflowIDConflictPolicy, WorkflowIDReusePolicy

from acme.fulfillment.domain.v1.shipping_agent_p2p import (
    RecommendShippingOptionRequest,
    RecommendShippingOptionResponse,
    StartShippingAgentRequest,
)
from src.agents.workflows.shipping_agent import ShippingAgent


@service_handler(name="ShippingAgent")
class ShippingAgentImpl:
    @sync_operation(name="recommendShippingOption")
    async def recommend_shipping_option(
        self,
        ctx: StartOperationContext,
        input: RecommendShippingOptionRequest,
    ) -> RecommendShippingOptionResponse:
        client = nexus.client()
        # Use request_id from the Nexus context as the update ID so that
        # retries of the same Nexus operation reuse the same update attempt
        # (idempotent), but a genuinely new call gets a new update.
        update_id = ctx.request_id or str(uuid.uuid4())
        try:
            return await client.execute_update_with_start_workflow(
                ShippingAgent.recommend_shipping_option,
                args=[input],
                id=update_id,
                result_type=RecommendShippingOptionResponse,
                start_workflow_operation=WithStartWorkflowOperation(
                    ShippingAgent.run,
                    args=[StartShippingAgentRequest(customer_id=input.customer_id)],
                    id=input.customer_id,
                    task_queue="agents",
                    id_conflict_policy=WorkflowIDConflictPolicy.USE_EXISTING,
                    id_reuse_policy=WorkflowIDReusePolicy.ALLOW_DUPLICATE_FAILED_ONLY,
                ),
            )
        except WorkflowUpdateFailedError as err:
            # A retry reuses update_id and returns the same failed outcome, so the
            # operation fails without retry. The Update's ApplicationError (for
            # example type ERROR_UNAUTHORIZED) is the cause seen by the caller.
            raise nexusrpc.OperationError(
                f"recommendShippingOption failed: {err.cause}",
                state=nexusrpc.OperationErrorState.FAILED,
            ) from err.cause
