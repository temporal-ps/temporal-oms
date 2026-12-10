package com.acme.apps.config;

import com.acme.oms.services.AppsService;
import io.temporal.client.NexusClient;
import io.temporal.client.NexusServiceClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Nexus service clients for the apps API.
 *
 * <p>{@link NexusClient} comes from the Temporal Spring Boot starter ({@code temporalNexusClient}),
 * which binds it to the root namespace, data converter, and Nexus client interceptors and
 * customizers in {@code spring.temporal}.
 */
@Configuration
public class AppsNexusClientConfiguration {

    /** Client for {@link AppsService} operations on the {@code oms.apps.nexus.endpoints.apps} endpoint. */
    @Bean
    public NexusServiceClient<AppsService> appsServiceClient(
            NexusClient nexusClient,
            @Value("${oms.apps.nexus.endpoints.apps}") String appsEndpoint) {
        return nexusClient.newNexusServiceClient(AppsService.class, appsEndpoint);
    }
}
