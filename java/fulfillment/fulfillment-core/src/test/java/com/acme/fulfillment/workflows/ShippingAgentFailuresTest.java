package com.acme.fulfillment.workflows;

import com.acme.proto.acme.fulfillment.domain.fulfillment.v1.Errors;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.NexusOperationFailure;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ShippingAgentFailuresTest {

    private static NexusOperationFailure nexusFailure(Throwable cause) {
        return new NexusOperationFailure("operation failed", 1L, "shipping-agent", "ShippingAgent",
                "recommendShippingOption", "", cause);
    }

    @Test
    void mapsNestedDomainErrorToNonRetryableFailure() {
        // Python handler shape: OperationError wrapper whose cause is the Update's typed error.
        var domain = ApplicationFailure.newNonRetryableFailure(
                "anthropic API rejected call_llm with HTTP 401: invalid x-api-key",
                Errors.ERROR_UNAUTHORIZED.name());
        var operationError = ApplicationFailure.newNonRetryableFailureWithCause(
                "recommendShippingOption failed", "OperationError", domain);

        var result = ShippingAgentFailures.toDomainFailure(nexusFailure(operationError));

        assertThat(result).isPresent();
        assertThat(result.get().getType()).isEqualTo(Errors.ERROR_UNAUTHORIZED.name());
        assertThat(result.get().isNonRetryable()).isTrue();
        assertThat(result.get().getOriginalMessage()).contains("invalid x-api-key");
    }

    @Test
    void returnsEmptyWhenNoDomainErrorInChain() {
        var other = ApplicationFailure.newFailure("overloaded", "OverloadedError");

        assertThat(ShippingAgentFailures.toDomainFailure(nexusFailure(other))).isEmpty();
    }
}
