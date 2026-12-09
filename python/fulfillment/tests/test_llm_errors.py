"""Tests for call_llm failure classification into domain Errors."""
from __future__ import annotations

import anthropic
import httpx2
import pytest
from temporalio.exceptions import ApplicationError
from temporalio.testing import ActivityEnvironment

from acme.common.v1.llm_p2p import LlmContentBlock, LlmMessage, LlmRole, LlmTextBlock
from acme.fulfillment.domain.v1.values_p2p import Errors
from src.agents.activities.llm import LlmActivities
from src.agents.activities.llm_errors import non_retryable_error_type


def _status_error(exc_type: type[anthropic.APIStatusError], status: int) -> anthropic.APIStatusError:
    request = httpx2.Request("POST", "https://api.anthropic.com/v1/messages")
    response = httpx2.Response(status, request=request, headers={"request-id": "req_test"})
    return exc_type("invalid x-api-key", response=response, body=None)


class _RaisingMessages:
    def __init__(self, err: Exception) -> None:
        self._err = err

    async def create(self, **_: object) -> None:
        raise self._err


class _RaisingClient:
    def __init__(self, err: Exception) -> None:
        self.messages = _RaisingMessages(err)


def _activities_raising(err: Exception) -> LlmActivities:
    acts = LlmActivities.__new__(LlmActivities)
    acts._client = _RaisingClient(err)  # type: ignore[assignment]
    return acts


_MESSAGES = [
    LlmMessage(
        role=LlmRole.LLM_ROLE_USER,
        content=[LlmContentBlock(type="text", text=LlmTextBlock(text="hi"))],
    )
]


@pytest.mark.parametrize(
    ("status", "expected"),
    [
        (400, Errors.ERROR_BAD_REQUEST),
        (401, Errors.ERROR_UNAUTHORIZED),
        (403, Errors.ERROR_FORBIDDEN),
        (404, Errors.ERROR_BAD_REQUEST),
        (422, Errors.ERROR_BAD_REQUEST),
        (408, None),
        (409, None),
        (429, None),
        (500, None),
        (529, None),
        (None, None),
    ],
)
def test_non_retryable_error_type_by_status(status: int | None, expected: Errors | None) -> None:
    assert non_retryable_error_type(status) == expected


@pytest.mark.asyncio
async def test_call_llm_unauthorized_is_non_retryable_typed_error() -> None:
    acts = _activities_raising(_status_error(anthropic.AuthenticationError, 401))

    with pytest.raises(ApplicationError) as exc_info:
        await ActivityEnvironment().run(acts.call_llm, _MESSAGES, [])

    err = exc_info.value
    assert err.type == Errors.ERROR_UNAUTHORIZED.name
    assert err.non_retryable is True
    assert err.details[0]["provider"] == "anthropic"
    assert err.details[0]["status_code"] == 401
    assert err.details[0]["request_id"] == "req_test"


@pytest.mark.asyncio
async def test_call_llm_rate_limit_propagates_as_retryable() -> None:
    acts = _activities_raising(_status_error(anthropic.RateLimitError, 429))

    with pytest.raises(anthropic.RateLimitError):
        await ActivityEnvironment().run(acts.call_llm, _MESSAGES, [])
