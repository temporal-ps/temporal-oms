# Observability

OMS emits Temporal SDK metrics and traces in every run mode. It does not ship a
metrics store, trace store, or dashboards. Those come from an external
observability stack that you start only when you want to look at them. Without a
stack, OMS runs exactly the same.

Design and rationale: [specs/observability/spec.md](../specs/observability/spec.md).

## What OMS emits

| Signal | Java services | Python worker |
|---|---|---|
| Metrics | `/actuator/prometheus` on each management port (Temporal SDK + JVM) | `/metrics` on port `9074` (Temporal Core SDK) |
| Traces | OTLP gRPC to `OTEL_EXPORTER_OTLP_ENDPOINT` (default `http://localhost:4317`) | Same |

Temporal tracing interceptors on every client and worker put workflow, activity,
and Nexus spans for one order in one trace across `apps`, `processing`, and
`fulfillment`.

Every metric series carries `job="oms"`, `service`, `worker_instance`, and
`environment` (`local`, `k3d`, or `kind`). Workers also carry `build_id`; pods
carry `k8s_namespace`. Spans carry `service.name` and `deployment.environment`
with the same values.

## What a stack must provide

Any stack that implements this interface works with OMS. It needs no
OMS-specific configuration.

| Capability | Contract |
|---|---|
| OTLP ingress | gRPC `localhost:4317` on the host, for metrics and traces |
| Scrape-target registration | Scrapes every Prometheus file-SD file in `$OBS_SCRAPE_TARGETS_DIR` (default `~/.local/share/observability/scrape-targets.d`), keeping the labels in each file |
| Host reachability | Resolves `host.docker.internal` to the host |
| Trace storage | Stores traces received on OTLP ingress |

## Run it

1. Start your observability stack.
2. Start OMS in any mode:

   ```bash
   ./scripts/local-up.sh          # local processes
   ./scripts/k3d/demo-up.sh       # or k3d
   ./scripts/kind/demo-up.sh      # or KinD
   ```

3. Generate traffic, for example `./scripts/simulate_order.sh`.
4. Filter dashboards by `environment`.

### Local processes

`local-up.sh` copies `observability/scrape/oms-local.yaml` to
`$OBS_SCRAPE_TARGETS_DIR/fde-temporal-oms.yaml`, and `local-down.sh` removes it.
Processes push traces to `localhost:4317`. No extra process runs.

### k3d and KinD

`scripts/{k3d,kind}/infra-up.sh` installs an OpenTelemetry Collector in the
`temporal-oms-observability` namespace (`k8s/observability/`). It scrapes pods
annotated with `prometheus.io/scrape: "true"`, receives OTLP traces from pods,
and forwards both to the stack at `host.k3d.internal:4317` (k3d) or
`host.docker.internal:4317` (KinD). Set `OMS_OBSERVABILITY=off` before
`infra-up.sh` to skip it.

A new workload opts in by annotating its pod template:

```yaml
annotations:
  prometheus.io/scrape: "true"
  prometheus.io/port: "9092"
  prometheus.io/path: /actuator/prometheus
  oms.acme.com/service: apps-workers   # equals spring.application.name
```

## Verify

```bash
./scripts/observability/check-metrics.sh ports           # targets file covers local-up.sh ports
./scripts/observability/check-metrics.sh targets local   # or k3d, kind
./scripts/observability/check-metrics.sh parity k3d      # metric names match local
```

`targets` and `parity` query the stack's Prometheus at `$OBS_PROMETHEUS_URL`
(default `http://localhost:9090`).

## Worker pollers and slots

Every worker declares bounded poller autoscaling and fixed slot counts. The
policy and the values are in
[specs/poller-autoscaling/spec.md](../specs/poller-autoscaling/spec.md). This
section shows how to confirm the settings took effect and how to read them under
load.

### Metrics

| Metric | Labels | Meaning |
|---|---|---|
| `temporal_num_pollers` | `task_queue`, `poller_type` | Poll requests currently in flight |
| `temporal_worker_task_slots_used` | `task_queue`, `worker_type` | Slots running a task |
| `temporal_worker_task_slots_available` | `task_queue`, `worker_type` | Slot maximum minus slots running a task |
| Java: `temporal_workflow_task_schedule_to_start_latency_seconds`; Python: `temporal_workflow_task_schedule_to_start_latency` (milliseconds) | `task_queue` | Time a workflow task waited before a poll picked it up |

`poller_type` values:

| Poll type | Java | Python |
|---|---|---|
| Workflow, normal queue | `workflow_task` | `workflow_task` |
| Workflow, sticky queue | `workflow_sticky_task` | `sticky_workflow_task` |
| Activity | `activity_task` | `activity_task` |
| Nexus | `nexus_task` | `nexus_task` |

Each in-flight poll reserves a slot before the poll is issued. Neither slot
gauge counts those reservations: `slots_available` drops only when a task starts
running. Slots held by polling equal the matching `temporal_num_pollers` series,
and workflow polling is the sum of the normal and sticky series.

### Confirm the settings took effect

With no traffic, `temporal_num_pollers` equals the declared `initial` for each
poll type: 5, or 2 for `fulfillment-shipping` and `fulfillment-location-events`.
Workflow tasks show 5 on the
normal queue and 5 on the sticky queue. Under load the count rises toward the
declared maximum and returns to the minimum when idle.

```promql
sum by (service, task_queue, poller_type) (temporal_num_pollers)
```

`slots_used + slots_available` equals the declared slot count (200 for Java
workers, 100 for the Python `agents` worker, 10 for `fulfillment-shipping` and
`fulfillment-location-events`, each matching its executor threads):

```promql
sum by (service, task_queue, worker_type) (
  temporal_worker_task_slots_used + temporal_worker_task_slots_available
)
```

A value that does not match the declared settings means the worker is not using
the configuration you expect. In Java, check that the poller settings sit under
the worker's `capacity:` block; Spring ignores misplaced keys without an error.

### Share of slots held by polling

The policy keeps each share at or below 0.25.

```promql
# Workflow
sum by (service, worker_instance, task_queue) (
  temporal_num_pollers{poller_type=~"workflow_task|workflow_sticky_task|sticky_workflow_task"}
)
/
sum by (service, worker_instance, task_queue) (
  temporal_worker_task_slots_used{worker_type="WorkflowWorker"}
  + temporal_worker_task_slots_available{worker_type="WorkflowWorker"}
)

# Activity (for Nexus use poller_type="nexus_task" and worker_type="NexusWorker")
sum by (service, worker_instance, task_queue) (temporal_num_pollers{poller_type="activity_task"})
/
sum by (service, worker_instance, task_queue) (
  temporal_worker_task_slots_used{worker_type="ActivityWorker"}
  + temporal_worker_task_slots_available{worker_type="ActivityWorker"}
)
```

### Sticky queue latency (Java)

Java reports sticky workflow tasks under `task_queue="<queue>:sticky"`. A rising
sticky p95 next to a low sticky poller count means sticky polls are not getting
slots. Python does not separate sticky from normal in this metric.

```promql
histogram_quantile(0.95, sum by (le, service, task_queue) (
  rate(temporal_workflow_task_schedule_to_start_latency_seconds_bucket{task_queue=~".*:sticky"}[5m])
))
```

### Reading the combinations

| Pattern | Likely cause |
|---|---|
| Pollers at maximum, backlog growing, `slots_available` near 0 | Execution-bound. More pollers will not help; add workers or slots. |
| Pollers at maximum, backlog growing, `slots_available` high | Poll-bound. Raising the maximum is justified if the polling share stays within policy. |
| Pollers flat below maximum, backlog present | The SDK withholds scale-up when ingestion is not growing, which usually means execution-bound; or the server is holding the target because a task queue rate limit is active. |
| Pollers dropping with no change in load (Java, Go) | Poll errors such as `CANCELLED` or `DEADLINE_EXCEEDED` each lower the target by one. Check for proxy or load balancer timeouts on long polls. |
| Pollers stay at `initial` under a sustained backlog | Autoscaling is not active, or the server does not send scaling decisions. |

## Settings

| Setting | Where | Default |
|---|---|---|
| `OBS_SCRAPE_TARGETS_DIR` | `local-up.sh`, `local-down.sh` | `~/.local/share/observability/scrape-targets.d` |
| `OMS_OBSERVABILITY` | `scripts/{k3d,kind}/infra-up.sh` | `on` |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | each process | `http://localhost:4317`; `http://otel-collector.temporal-oms-observability:4317` in k8s |
| `OTEL_RESOURCE_ATTRIBUTES` | each process | `deployment.environment=local` from `local-up.sh`; the in-cluster collector sets it for k8s |
| `OTEL_SDK_DISABLED` | Java services | unset; `true` turns off trace export |
| `METRICS_BIND_ADDRESS` | Python worker | `0.0.0.0:9074` |
