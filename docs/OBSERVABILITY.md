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

## Settings

| Setting | Where | Default |
|---|---|---|
| `OBS_SCRAPE_TARGETS_DIR` | `local-up.sh`, `local-down.sh` | `~/.local/share/observability/scrape-targets.d` |
| `OMS_OBSERVABILITY` | `scripts/{k3d,kind}/infra-up.sh` | `on` |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | each process | `http://localhost:4317`; `http://otel-collector.temporal-oms-observability:4317` in k8s |
| `OTEL_RESOURCE_ATTRIBUTES` | each process | `deployment.environment=local` from `local-up.sh`; the in-cluster collector sets it for k8s |
| `OTEL_SDK_DISABLED` | Java services | unset; `true` turns off trace export |
| `METRICS_BIND_ADDRESS` | Python worker | `0.0.0.0:9074` |
