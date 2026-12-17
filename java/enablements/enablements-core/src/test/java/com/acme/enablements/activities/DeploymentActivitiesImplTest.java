package com.acme.enablements.activities;

import com.google.protobuf.util.Durations;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.deployment.v1.WorkerDeploymentInfo;
import io.temporal.api.workflowservice.v1.DescribeNamespaceRequest;
import io.temporal.api.workflowservice.v1.DescribeWorkerDeploymentRequest;
import io.temporal.api.workflowservice.v1.ListWorkflowExecutionsRequest;
import io.temporal.api.workflowservice.v1.RegisterNamespaceRequest;
import io.temporal.api.workflowservice.v1.SetWorkerDeploymentCurrentVersionRequest;
import io.temporal.api.workflowservice.v1.SetWorkerDeploymentManagerRequest;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.common.VersioningBehavior;
import io.temporal.common.WorkerDeploymentVersion;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.WorkerDeploymentOptions;
import io.temporal.worker.WorkerFactory;
import io.temporal.worker.WorkerOptions;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Routes a controller-managed Worker Deployment to unversioned workers and hands it back.
 *
 * <p>Requires a Temporal server with Worker Deployments enabled, such as one started by
 * {@code scripts/start-temporal-dev.sh}. Skipped when no server answers at
 * {@code TEMPORAL_IT_ADDRESS} (default {@code localhost:7233}).
 */
class DeploymentActivitiesImplTest {

    private static final String NAMESPACE = "enablements-it";
    private static final String CONTROLLER_IDENTITY = "temporal-worker-controller/it";

    private static WorkflowServiceStubs serviceStubs;
    private static WorkerFactory workerFactory;
    private static WorkflowClient client;

    @WorkflowInterface
    public interface Noop {
        @WorkflowMethod
        void run();
    }

    public static class NoopImpl implements Noop {
        @Override
        public void run() {
        }
    }

    @BeforeAll
    static void setUp() {
        var address = System.getenv().getOrDefault("TEMPORAL_IT_ADDRESS", "localhost:7233");
        serviceStubs = WorkflowServiceStubs.newServiceStubs(
                WorkflowServiceStubsOptions.newBuilder().setTarget(address).build());
        try {
            serviceStubs.healthCheck();
        } catch (RuntimeException e) {
            serviceStubs.shutdownNow();
            serviceStubs = null;
            assumeTrue(false, "No Temporal server at " + address + ": " + e.getMessage());
        }
        ensureNamespace();
        client = WorkflowClient.newInstance(serviceStubs,
                WorkflowClientOptions.newBuilder().setNamespace(NAMESPACE).build());
    }

    @AfterAll
    static void tearDown() {
        if (workerFactory != null) {
            workerFactory.shutdownNow();
        }
        if (serviceStubs != null) {
            serviceStubs.shutdownNow();
        }
    }

    @Test
    void serverDeploymentNameMatchesController() {
        assertThat(DeploymentActivitiesImpl.crdServerDeploymentName("temporal-oms-processing", "processing"))
                .isEqualTo("temporal-oms-processing/processing-workers");
    }

    @Test
    void routesControllerManagedDeploymentToUnversionedAndReleasesIt() throws Exception {
        var suffix = UUID.randomUUID().toString().substring(0, 8);
        var deploymentName = "it-ns/processing-workers-" + suffix;
        var buildId = "v1-" + suffix;
        startVersionedWorker("deployment-it-" + suffix, deploymentName, buildId);
        makeControllerManagedCurrent(deploymentName, buildId);

        var activities = new DeploymentActivitiesImpl(client);

        assertThat(activities.routeToUnversioned(deploymentName, NAMESPACE)).isTrue();
        var routed = describe(deploymentName);
        assertThat(routed.getRoutingConfig().getCurrentDeploymentVersion().getBuildId()).isEmpty();
        assertThat(routed.getManagerIdentity()).isEqualTo(DeploymentActivitiesImpl.MANAGER_IDENTITY);

        assertThat(activities.routeToUnversioned(deploymentName, NAMESPACE)).isTrue();

        activities.releaseManagerIdentity(deploymentName, NAMESPACE);
        assertThat(describe(deploymentName).getManagerIdentity()).isEmpty();
    }

    @Test
    void missingDeploymentAlreadyRoutesToUnversioned() throws Exception {
        var activities = new DeploymentActivitiesImpl(client);
        var deploymentName = "it-ns/absent-" + UUID.randomUUID().toString().substring(0, 8);

        assertThat(activities.routeToUnversioned(deploymentName, NAMESPACE)).isTrue();
        activities.releaseManagerIdentity(deploymentName, NAMESPACE);
    }

    private static void startVersionedWorker(String taskQueue, String deploymentName, String buildId) {
        workerFactory = WorkerFactory.newInstance(client);
        workerFactory.newWorker(taskQueue, WorkerOptions.newBuilder()
                        .setDeploymentOptions(WorkerDeploymentOptions.newBuilder()
                                .setUseVersioning(true)
                                .setVersion(new WorkerDeploymentVersion(deploymentName, buildId))
                                .setDefaultVersioningBehavior(VersioningBehavior.PINNED)
                                .build())
                        .build())
                .registerWorkflowImplementationTypes(NoopImpl.class);
        workerFactory.start();
    }

    /** Make the version current and hand ManagerIdentity to a stand-in controller identity. */
    private static void makeControllerManagedCurrent(String deploymentName, String buildId)
            throws InterruptedException {
        var deadline = Instant.now().plusSeconds(30);
        while (true) {
            try {
                serviceStubs.blockingStub().setWorkerDeploymentCurrentVersion(
                        SetWorkerDeploymentCurrentVersionRequest.newBuilder()
                                .setNamespace(NAMESPACE)
                                .setDeploymentName(deploymentName)
                                .setBuildId(buildId)
                                .setIdentity(CONTROLLER_IDENTITY)
                                .build());
                break;
            } catch (StatusRuntimeException e) {
                if (Instant.now().isAfter(deadline)) {
                    throw e;
                }
                Thread.sleep(500);
            }
        }
        serviceStubs.blockingStub().setWorkerDeploymentManager(SetWorkerDeploymentManagerRequest.newBuilder()
                .setNamespace(NAMESPACE)
                .setDeploymentName(deploymentName)
                .setSelf(true)
                .setIdentity(CONTROLLER_IDENTITY)
                .build());
        assertThat(describe(deploymentName).getManagerIdentity()).isEqualTo(CONTROLLER_IDENTITY);
    }

    private static WorkerDeploymentInfo describe(String deploymentName) {
        return serviceStubs.blockingStub().describeWorkerDeployment(DescribeWorkerDeploymentRequest.newBuilder()
                        .setNamespace(NAMESPACE)
                        .setDeploymentName(deploymentName)
                        .build())
                .getWorkerDeploymentInfo();
    }

    private static void ensureNamespace() {
        var stub = serviceStubs.blockingStub();
        try {
            stub.describeNamespace(DescribeNamespaceRequest.newBuilder().setNamespace(NAMESPACE).build());
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() != Status.Code.NOT_FOUND) {
                throw e;
            }
            stub.registerNamespace(RegisterNamespaceRequest.newBuilder()
                    .setNamespace(NAMESPACE)
                    .setWorkflowExecutionRetentionPeriod(Durations.fromDays(1))
                    .build());
        }
        var deadline = Instant.now().plusSeconds(30);
        while (true) {
            try {
                stub.listWorkflowExecutions(ListWorkflowExecutionsRequest.newBuilder()
                        .setNamespace(NAMESPACE)
                        .setPageSize(1)
                        .build());
                return;
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() != Status.Code.NOT_FOUND || Instant.now().isAfter(deadline)) {
                    throw e;
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }
}
