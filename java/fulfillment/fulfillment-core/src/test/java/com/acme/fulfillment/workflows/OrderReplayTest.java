package com.acme.fulfillment.workflows;

import com.acme.fulfillment.workflows.activities.Carriers;
import com.acme.fulfillment.workflows.activities.FulfillmentOptionsLoader;
import com.acme.oms.services.InventoryService;
import com.acme.oms.services.ShippingAgent;
import com.acme.proto.acme.common.v1.Address;
import com.acme.proto.acme.common.v1.Money;
import com.acme.proto.acme.fulfillment.domain.fulfillment.v1.*;
import io.nexusrpc.OperationException;
import io.nexusrpc.handler.OperationHandler;
import io.nexusrpc.handler.OperationImpl;
import io.nexusrpc.handler.ServiceImpl;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowUpdateException;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.WorkflowReplayer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Replays fulfillment.Order histories produced by each {@code OrderImpl} version against the next
 * version.
 *
 * <p>Each case runs a {@link Scenario} on the older version, fetches the resulting history, and replays
 * it against the newer version. Histories are produced on every run, so they always match the code
 * under test. Add a new version to the end of {@link #VERSIONS}.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OrderReplayTest {

    private static final String NEXUS_TASK_QUEUE = "fulfillment-nexus-replay";
    private static final String INVENTORY_ENDPOINT = "test-integrations";
    private static final String SHIPPING_AGENT_ENDPOINT = "test-shipping-agent";

    /** Order IDs whose first recommendShippingOption call fails with ERROR_UNAUTHORIZED. */
    private static final Set<String> FAIL_FIRST = ConcurrentHashMap.newKeySet();
    private static final Set<String> CALLED = ConcurrentHashMap.newKeySet();

    /** OrderImpl versions, oldest first. */
    private static final List<Class<? extends Order>> VERSIONS = List.of(
            com.acme.fulfillment.workflows.v1.OrderImpl.class,
            com.acme.fulfillment.workflows.v2.OrderImpl.class);

    private TestWorkflowEnvironment testEnv;
    private WorkflowClient client;

    private static String version(Class<? extends Order> impl) {
        var pkg = impl.getPackageName();
        return pkg.substring(pkg.lastIndexOf('.') + 1);
    }

    private static String taskQueue(Class<? extends Order> impl) {
        return "fulfillment-replay-" + version(impl);
    }

    @BeforeAll
    void startEnvironment() {
        // Real time: a time-skipping server fires the long fulfillment timer while the client sits
        // between Updates.
        testEnv = TestWorkflowEnvironment.newInstance(
                TestEnvironmentOptions.newBuilder().setUseTimeskipping(false).build());
        for (var impl : VERSIONS.subList(0, VERSIONS.size() - 1)) {
            var worker = testEnv.newWorker(taskQueue(impl));
            worker.registerWorkflowImplementationTypes(impl);
            worker.registerActivitiesImplementations(new FakeOptionsLoader());
        }
        testEnv.newWorker("fulfillment-carriers").registerActivitiesImplementations(new FakeCarriers());
        testEnv.newWorker(NEXUS_TASK_QUEUE)
                .registerNexusServiceImplementation(new FakeInventory(), new FakeShippingAgent());
        testEnv.createNexusEndpoint(INVENTORY_ENDPOINT, NEXUS_TASK_QUEUE);
        testEnv.createNexusEndpoint(SHIPPING_AGENT_ENDPOINT, NEXUS_TASK_QUEUE);
        testEnv.start();
        client = testEnv.getWorkflowClient();
    }

    @AfterAll
    void stopEnvironment() {
        testEnv.close();
    }

    @ParameterizedTest(name = "{1} replays {0} {2}")
    @MethodSource("cases")
    void replays(String olderName, String newerName, Scenario scenario) throws Exception {
        int newer = VERSIONS.stream().map(OrderReplayTest::version).toList().indexOf(newerName);
        var older = VERSIONS.get(newer - 1);
        var id = "replay-" + olderName + "-" + scenario.name().toLowerCase();
        if (scenario.failsFirstRecommendation) {
            FAIL_FIRST.add(id);
        }

        var order = startValidatedOrder(taskQueue(older), id, scenario.fulfillmentTimeoutSecs);
        scenario.drive(order, id);
        awaitClose(id, scenario.fulfillmentTimeoutSecs);

        WorkflowReplayer.replayWorkflowExecution(client.fetchHistory(id), VERSIONS.get(newer));
    }

    Stream<Arguments> cases() {
        return IntStream.range(1, VERSIONS.size()).boxed().flatMap(i -> Arrays.stream(Scenario.values())
                .map(s -> Arguments.of(version(VERSIONS.get(i - 1)), version(VERSIONS.get(i)), s)));
    }

    /**
     * Client-side interactions that drive an order after validateOrder. A history is replayed whether
     * or not the workflow has closed.
     */
    enum Scenario {
        SUCCESS(3_600, false) {
            @Override
            void drive(Order order, String id) {
                order.fulfillOrder(fulfillOrderRequest(id));
            }
        },
        TIMEOUT(2, false) {
            @Override
            void drive(Order order, String id) {
            }
        },
        CANCEL(3_600, false) {
            @Override
            void drive(Order order, String id) {
                order.cancelOrder(CancelFulfillmentOrderRequest.newBuilder()
                        .setOrderId(id).setReason("replay").build());
            }
        },
        FAIL_THEN_RETRY(3_600, true) {
            @Override
            void drive(Order order, String id) {
                expectUpdateFailure(() -> order.fulfillOrder(fulfillOrderRequest(id)));
                order.fulfillOrder(fulfillOrderRequest(id));
            }
        },
        FAIL_THEN_TIMEOUT(3, true) {
            @Override
            void drive(Order order, String id) {
                expectUpdateFailure(() -> order.fulfillOrder(fulfillOrderRequest(id)));
            }
        },
        FAIL_THEN_SIGNAL(3_600, true) {
            @Override
            void drive(Order order, String id) {
                expectUpdateFailure(() -> order.fulfillOrder(fulfillOrderRequest(id)));
                order.notifyDeliveryStatus(NotifyDeliveryStatusRequest.newBuilder()
                        .setOrderId(id)
                        .setDeliveryStatus(DeliveryStatus.DELIVERY_STATUS_DELIVERED)
                        .build());
            }
        };

        final long fulfillmentTimeoutSecs;
        final boolean failsFirstRecommendation;

        Scenario(long fulfillmentTimeoutSecs, boolean failsFirstRecommendation) {
            this.fulfillmentTimeoutSecs = fulfillmentTimeoutSecs;
            this.failsFirstRecommendation = failsFirstRecommendation;
        }

        abstract void drive(Order order, String id);
    }

    /**
     * Waits for the workflow to close: up to 3 seconds past a short fulfillment timeout, or 2 seconds
     * when the workflow may still be waiting on a 1-hour timer. An open history is replayed as is.
     */
    private void awaitClose(String id, long fulfillmentTimeoutSecs) throws Exception {
        long waitSecs = fulfillmentTimeoutSecs < 60 ? fulfillmentTimeoutSecs + 3 : 2;
        try {
            client.newUntypedWorkflowStub(id).getResult(waitSecs, TimeUnit.SECONDS, Void.class);
        } catch (TimeoutException stillRunning) {
            // Replay the open history.
        }
    }

    private Order startValidatedOrder(String taskQueue, String id, long fulfillmentTimeoutSecs) {
        Order order = client.newWorkflowStub(Order.class, WorkflowOptions.newBuilder()
                .setWorkflowId(id)
                .setTaskQueue(taskQueue)
                .build());
        WorkflowClient.start(order::execute, StartOrderFulfillmentRequest.newBuilder()
                .setOrderId(id)
                .setCustomerId("customer-1")
                .setOptions(StartOrderFulfillmentOptions.newBuilder()
                        .setFulfillmentTimeoutSecs(fulfillmentTimeoutSecs))
                .setPlacedOrder(PlacedOrder.newBuilder()
                        .setOrderId(id)
                        .addItems(FulfillmentItem.newBuilder().setSkuId("ELEC-001").setQuantity(1)))
                .build());
        order.validateOrder(ValidateOrderRequest.newBuilder()
                .setOrderId(id)
                .setAddress(Address.getDefaultInstance())
                .build());
        return order;
    }

    private static FulfillOrderRequest fulfillOrderRequest(String id) {
        return FulfillOrderRequest.newBuilder()
                .setProcessedOrder(ProcessedOrder.newBuilder()
                        .setOrderId(id)
                        .setCustomerId("customer-1")
                        .addItems(FulfillmentItem.newBuilder().setSkuId("ELEC-001").setQuantity(1)))
                .setDeliveryStatusRequest(NotifyDeliveryStatusRequest.newBuilder()
                        .setOrderId(id)
                        .setDeliveryStatus(DeliveryStatus.DELIVERY_STATUS_DELIVERED))
                .build();
    }

    private static void expectUpdateFailure(Runnable update) {
        try {
            update.run();
        } catch (WorkflowUpdateException expected) {
            return;
        }
        throw new AssertionError("expected fulfillOrder to fail");
    }

    @ServiceImpl(service = ShippingAgent.class)
    public static class FakeShippingAgent {
        @OperationImpl
        public OperationHandler<RecommendShippingOptionRequest, RecommendShippingOptionResponse> recommendShippingOption() {
            return OperationHandler.sync((ctx, details, request) -> {
                if (FAIL_FIRST.contains(request.getOrderId()) && CALLED.add(request.getOrderId())) {
                    throw OperationException.failed("recommendShippingOption failed",
                            ApplicationFailure.newNonRetryableFailure(
                                    "anthropic API rejected call_llm with HTTP 401: invalid x-api-key",
                                    Errors.ERROR_UNAUTHORIZED.name()));
                }
                return RecommendShippingOptionResponse.newBuilder()
                        .setRecommendation(ShippingRecommendation.newBuilder()
                                .setOutcome(RecommendationOutcome.PROCEED)
                                .setRecommendedOptionId("rate_001"))
                        .addOptions(ShippingOption.newBuilder()
                                .setId("rate_001")
                                .setRateId("rate_001")
                                .setShipmentId("shp_001")
                                .setCarrier("UPS")
                                .setCost(Money.newBuilder().setCurrency("USD").setUnits(500)))
                        .build();
            });
        }
    }

    @ServiceImpl(service = InventoryService.class)
    public static class FakeInventory {
        @OperationImpl
        public OperationHandler<LookupInventoryAddressRequest, LookupInventoryAddressResponse> lookupInventoryAddress() {
            return OperationHandler.sync((ctx, details, r) -> LookupInventoryAddressResponse.getDefaultInstance());
        }

        @OperationImpl
        public OperationHandler<FindAlternateWarehouseRequest, FindAlternateWarehouseResponse> findAlternateWarehouse() {
            return OperationHandler.sync((ctx, details, r) -> FindAlternateWarehouseResponse.getDefaultInstance());
        }

        @OperationImpl
        public OperationHandler<HoldItemsRequest, HoldItemsResponse> holdItems() {
            return OperationHandler.sync((ctx, details, r) -> HoldItemsResponse.newBuilder().setHoldId("hold-1").build());
        }

        @OperationImpl
        public OperationHandler<ReserveItemsRequest, ReserveItemsResponse> reserveItems() {
            return OperationHandler.sync((ctx, details, r) ->
                    ReserveItemsResponse.newBuilder().setReservationId("res-1").build());
        }

        @OperationImpl
        public OperationHandler<DeductInventoryRequest, DeductInventoryResponse> deductInventory() {
            return OperationHandler.sync((ctx, details, r) -> DeductInventoryResponse.getDefaultInstance());
        }

        @OperationImpl
        public OperationHandler<ReleaseHoldRequest, ReleaseHoldResponse> releaseHold() {
            return OperationHandler.sync((ctx, details, r) -> ReleaseHoldResponse.getDefaultInstance());
        }
    }

    static class FakeOptionsLoader implements FulfillmentOptionsLoader {
        @Override
        public FulfillmentOptions loadOptions(LoadFulfillmentOptionsRequest request) {
            return FulfillmentOptions.newBuilder()
                    .setShippingMargin(Money.newBuilder().setCurrency("USD").setUnits(1_000))
                    .setIntegrationsEndpoint(INVENTORY_ENDPOINT)
                    .setShippingAgentEndpoint(SHIPPING_AGENT_ENDPOINT)
                    .build();
        }
    }

    static class FakeCarriers implements Carriers {
        @Override
        public VerifyAddressResponse verifyAddress(VerifyAddressRequest request) {
            return VerifyAddressResponse.newBuilder().setAddress(request.getAddress()).build();
        }

        @Override
        public PrintShippingLabelResponse printShippingLabel(PrintShippingLabelRequest request) {
            return PrintShippingLabelResponse.newBuilder().setTrackingNumber("trk-1").build();
        }
    }
}
