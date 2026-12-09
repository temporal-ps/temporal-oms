package com.acme.fulfillment.workflows;

import com.acme.proto.acme.fulfillment.domain.fulfillment.v1.Errors;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.NexusOperationFailure;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Maps a failed ShippingAgent.recommendShippingOption Nexus operation to a typed domain failure.
 */
public final class ShippingAgentFailures {

    private static final Set<String> DOMAIN_ERROR_TYPES = Arrays.stream(Errors.values())
            .filter(e -> e != Errors.ERROR_UNSPECIFIED && e != Errors.UNRECOGNIZED)
            .map(Errors::name)
            .collect(Collectors.toUnmodifiableSet());

    private ShippingAgentFailures() {
    }

    /**
     * Returns a non-retryable ApplicationFailure whose type is the first {@link Errors} name found in
     * the cause chain of {@code failure}, or empty when the chain carries no domain error type.
     */
    public static Optional<ApplicationFailure> toDomainFailure(NexusOperationFailure failure) {
        for (Throwable t = failure.getCause(); t != null; t = t.getCause()) {
            if (t instanceof ApplicationFailure app && DOMAIN_ERROR_TYPES.contains(app.getType())) {
                return Optional.of(ApplicationFailure.newNonRetryableFailureWithCause(
                        "ShippingAgent.recommendShippingOption failed: " + app.getOriginalMessage(),
                        app.getType(),
                        failure));
            }
        }
        return Optional.empty();
    }
}
