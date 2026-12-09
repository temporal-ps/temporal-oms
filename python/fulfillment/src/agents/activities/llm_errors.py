"""Provider-neutral classification of LLM API failures into domain errors.

Each provider adapter catches its SDK's HTTP status error and calls
`raise_if_non_retryable`. Failures that a retry cannot fix become a
non-retryable `ApplicationError` whose `type` is an `Errors` enum name.
All other failures (429, 5xx, overloaded, connection, timeout) are left to
the caller to re-raise so the activity retry policy applies.
"""
from __future__ import annotations

from temporalio.exceptions import ApplicationError

from acme.fulfillment.domain.v1.values_p2p import Errors

_NON_RETRYABLE_STATUS: dict[int, Errors] = {
    400: Errors.ERROR_BAD_REQUEST,
    401: Errors.ERROR_UNAUTHORIZED,
    403: Errors.ERROR_FORBIDDEN,
    404: Errors.ERROR_BAD_REQUEST,
    422: Errors.ERROR_BAD_REQUEST,
}


def non_retryable_error_type(status_code: int | None) -> Errors | None:
    """Return the domain error for an HTTP status a retry cannot fix, else None."""
    if status_code is None:
        return None
    return _NON_RETRYABLE_STATUS.get(status_code)


def raise_if_non_retryable(
    err: BaseException,
    *,
    provider: str,
    status_code: int | None,
    request_id: str | None = None,
) -> None:
    """Raise a non-retryable typed ApplicationError for `err` when its status is not retryable.

    Returns normally when the status is retryable; the caller then re-raises `err`.
    The message carries the provider's error text, which does not include the API key.
    """
    error_type = non_retryable_error_type(status_code)
    if error_type is None:
        return
    raise ApplicationError(
        f"{provider} API rejected call_llm with HTTP {status_code}: {err}",
        {"provider": provider, "status_code": status_code, "request_id": request_id},
        type=error_type.name,
        non_retryable=True,
    ) from err
