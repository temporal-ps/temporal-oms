"""Tests that call_llm heartbeats while the LLM request is in flight."""
from __future__ import annotations

import asyncio
import dataclasses
from datetime import timedelta

import pytest
from temporalio.testing import ActivityEnvironment

from acme.common.v1.llm_p2p import LlmContentBlock, LlmMessage, LlmRole, LlmTextBlock
from src.agents.activities.llm import LlmActivities

_MESSAGES = [
    LlmMessage(
        role=LlmRole.LLM_ROLE_USER,
        content=[LlmContentBlock(type="text", text=LlmTextBlock(text="hi"))],
    )
]


class _BlockingMessages:
    def __init__(self) -> None:
        self.cancelled = False

    async def create(self, **_: object) -> None:
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            self.cancelled = True
            raise


class _BlockingClient:
    def __init__(self) -> None:
        self.messages = _BlockingMessages()


def _env(heartbeat_timeout: timedelta | None) -> tuple[ActivityEnvironment, list]:
    env = ActivityEnvironment()
    env.info = dataclasses.replace(env.info, heartbeat_timeout=heartbeat_timeout)
    beats: list = []
    env.on_heartbeat = lambda *details: beats.append(details)
    return env, beats


@pytest.mark.asyncio
async def test_heartbeats_while_request_in_flight_and_stops_on_cancel() -> None:
    client = _BlockingClient()
    acts = LlmActivities.__new__(LlmActivities)
    acts._client = client  # type: ignore[assignment]
    env, beats = _env(timedelta(milliseconds=300))

    task = asyncio.create_task(env.run(acts.call_llm, _MESSAGES, []))
    await asyncio.sleep(0.35)
    assert len(beats) >= 3

    env.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert client.messages.cancelled

    count = len(beats)
    await asyncio.sleep(0.25)
    assert len(beats) == count


@pytest.mark.asyncio
async def test_no_heartbeat_without_heartbeat_timeout() -> None:
    acts = LlmActivities.__new__(LlmActivities)
    acts._client = _BlockingClient()  # type: ignore[assignment]
    env, beats = _env(None)

    task = asyncio.create_task(env.run(acts.call_llm, _MESSAGES, []))
    await asyncio.sleep(0.1)
    env.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert beats == []
