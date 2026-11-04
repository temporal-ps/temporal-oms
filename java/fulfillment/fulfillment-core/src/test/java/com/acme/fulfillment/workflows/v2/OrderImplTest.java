package com.acme.fulfillment.workflows.v2;

import com.acme.fulfillment.workflows.Order;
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
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowUpdateException;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OrderImplTest {

    private static final String TASK_QUEUE = "fulfillment";
    private static final String NEXUS_TASK_QUEUE = "fulfillment-nexus-test";
    private static final String INVENTORY_ENDPOINT = "test-integrations";
    private static final String SHIPPING_AGENT_ENDPOINT = "test-shipping-agent";
    private static final String ORDER_ID = "order-1";

    private TestWorkflowEnvironment testEnv;
    private WorkflowClient client;
    private FakeInventory inventory;
    private FakeShippingAgent shippingAgent;

    @BeforeEach
    void setUp() {
        // Real time: the tests depend on a Nexus handler running while the workflow timer is pending.
        testEnv = TestWorkflowEnvironment.newInstance(
                TestEnvironmentOptions.newBuilder().setUseTimeskipping(false).build());
        inventory = new FakeInventory();
        shippingAgent = new FakeShippingAgent();

        Worker worker = testEnv.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(OrderImpl.class);
        worker.registerActivitiesImplementations(new FakeOptionsLoader());

        Worker carriersWorker = testEnv.newWorker("fulfillment-carriers");
        carriersWorker.registerActivitiesImplementations(new FakeCarriers());

        Worker nexusWorker = testEnv.newWorker(NEXUS_TASK_QUEUE);
        nexusWorker.registerNexusServiceImplementation(inventory, shippingAgent);
        testEnv.createNexusEndpoint(INVENTORY_ENDPOINT, NEXUS_TASK_QUEUE);
        testEnv.createNexusEndpoint(SHIPPING_AGENT_ENDPOINT, NEXUS_TASK_QUEUE);

        testEnv.start();
        client = testEnv.getWorkflowClient();
    }

    @AfterEach
    void tearDown() {
        testEnv.close();
    }

    @Test
    void unauthorizedRecommendationFailsUpdateAndAllowsRetry() throws Exception {
        shippingAgent.failFirstCall = true;
        Order order = startValidatedOrder(3_600);

        catchUpdate(() -> order.fulfillOrder(fulfillOrderRequest()), true);
        var response = order.fulfillOrder(fulfillOrderRequest());

        assertThat(response.getTrackingNumber()).isEqualTo("trk-1");
        var state = order.getState();
        assertThat(state.getErrorsList())
                .anySatisfy(e -> assertThat(e).startsWith(Errors.ERROR_UNAUTHORIZED.name() + ": "));
        WorkflowStub.fromTyped(order).getResult(30, TimeUnit.SECONDS, Void.class);
        assertThat(order.getState().getStatus()).isEqualTo(FulfillmentStatus.FULFILLMENT_STATUS_DELIVERED);
        assertThat(inventory.releaseHoldCalls.get()).isZero();
    }

    @Test
    void unauthorizedFailureCarriesDomainTypeOnUpdate() {
        shippingAgent.failFirstCall = true;
        Order order = startValidatedOrder(3_600);

        var failure = catchUpdate(() -> order.fulfillOrder(fulfillOrderRequest()), true);

        var app = findApplicationFailure(failure, Errors.ERROR_UNAUTHORIZED.name());
        assertThat(app.isNonRetryable()).isTrue();
        assertThat(order.getState().getStatus()).isEqualTo(FulfillmentStatus.FULFILLMENT_STATUS_VALIDATED);
    }

    @Test
    void timeoutDuringInFlightFulfillOrderDoesNotReleaseHold() throws Exception {
        shippingAgent.delayMillis = 4_000;
        Order order = startValidatedOrder(2);

        var response = CompletableFuture.supplyAsync(() -> order.fulfillOrder(fulfillOrderRequest()))
                .get(30, TimeUnit.SECONDS);

        assertThat(response.getTrackingNumber()).isEqualTo("trk-1");
        WorkflowStub.fromTyped(order).getResult(30, TimeUnit.SECONDS, Void.class);
        assertThat(order.getState().getStatus()).isEqualTo(FulfillmentStatus.FULFILLMENT_STATUS_DELIVERED);
        assertThat(inventory.releaseHoldCalls.get()).isZero();
    }

    @Test
    void timeoutAfterFailedFulfillOrderReleasesHold() throws Exception {
        shippingAgent.failFirstCall = true;
        Order order = startValidatedOrder(3);

        catchUpdate(() -> order.fulfillOrder(fulfillOrderRequest()), true);
        WorkflowStub.fromTyped(order).getResult(30, TimeUnit.SECONDS, Void.class);

        assertThat(order.getState().getStatus()).isEqualTo(FulfillmentStatus.FULFILLMENT_STATUS_CANCELED);
        assertThat(inventory.releaseHoldCalls.get()).isEqualTo(1);
    }

    private Order startValidatedOrder(long fulfillmentTimeoutSecs) {
        Order order = client.newWorkflowStub(Order.class,
                WorkflowOptions.newBuilder().setWorkflowId(ORDER_ID).setTaskQueue(TASK_QUEUE).build());
        WorkflowClient.start(order::execute, StartOrderFulfillmentRequest.newBuilder()
                .setOrderId(ORDER_ID)
                .setCustomerId("customer-1")
                .setOptions(StartOrderFulfillmentOptions.newBuilder()
                        .setFulfillmentTimeoutSecs(fulfillmentTimeoutSecs))
                .setPlacedOrder(PlacedOrder.newBuilder().setOrderId(ORDER_ID))
                .build());
        order.validateOrder(ValidateOrderRequest.newBuilder()
                .setOrderId(ORDER_ID)
                .setAddress(Address.getDefaultInstance())
                .build());
        return order;
    }

    private static FulfillOrderRequest fulfillOrderRequest() {
        return FulfillOrderRequest.newBuilder()
                .setProcessedOrder(ProcessedOrder.newBuilder()
                        .setOrderId(ORDER_ID)
                        .setCustomerId("customer-1")
                        .addItems(FulfillmentItem.newBuilder().setSkuId("ELEC-001").setQuantity(1)))
                .setDeliveryStatusRequest(NotifyDeliveryStatusRequest.newBuilder()
                        .setOrderId(ORDER_ID)
                        .setDeliveryStatus(DeliveryStatus.DELIVERY_STATUS_DELIVERED))
                .build();
    }

    private static Throwable catchUpdate(Runnable update, boolean expectFailure) {
        try {
            update.run();
        } catch (WorkflowUpdateException e) {
            assertThat(expectFailure).as("unexpected update failure: %s", e).isTrue();
            return e;
        }
        assertThat(expectFailure).as("expected update failure").isFalse();
        return null;
    }

    private static ApplicationFailure findApplicationFailure(Throwable failure, String type) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof ApplicationFailure app && type.equals(app.getType())) {
                return app;
            }
        }
        throw new AssertionError("no ApplicationFailure of type " + type + " in " + failure);
    }

    @ServiceImpl(service = ShippingAgent.class)
    public static class FakeShippingAgent {
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean failFirstCall;
        volatile long delayMillis;

        @OperationImpl
        public OperationHandler<RecommendShippingOptionRequest, RecommendShippingOptionResponse> recommendShippingOption() {
            return OperationHandler.sync((ctx, details, request) -> {
                if (calls.incrementAndGet() == 1 && failFirstCall) {
                    throw OperationException.failed("recommendShippingOption failed",
                            ApplicationFailure.newNonRetryableFailure(
                                    "anthropic API rejected call_llm with HTTP 401: invalid x-api-key",
                                    Errors.ERROR_UNAUTHORIZED.name()));
                }
                if (delayMillis > 0) {
                    try {
                        Thread.sleep(delayMillis);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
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
        final AtomicInteger releaseHoldCalls = new AtomicInteger();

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
            return OperationHandler.sync((ctx, details, r) -> {
                releaseHoldCalls.incrementAndGet();
                return ReleaseHoldResponse.getDefaultInstance();
            });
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
