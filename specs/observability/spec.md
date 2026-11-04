# Observability: Metrics and Trace Egress to an External Sink

## Overview

**Status:** Draft
**Owner:** Temporal FDE Team
**Created:** 2026-11-03
**Related:** `docs/DEVELOPMENT.md` (Prometheus metrics), `k8s/base/kustomization.yaml`,
`scripts/local-up.sh`, external sink stack `~/dev/temporal-jumpstart/observability/grafana`

### Executive Summary

Temporal SDK metrics from OMS workers do not leave the k3d or KinD cluster. Every
Spring Boot service exposes `/actuator/prometheus` on its management port, but
nothing inside the cluster scrapes it, and nothing on the host can reach pod IPs.
The OTLP endpoint baked into the k8s config
(`otel-collector.opentelemetry-operator-system:4317`) points at a collector that no
deploy script installs. Under `local-up.sh` the same metrics reach Grafana only
because the jumpstart collector statically scrapes `host.docker.internal:90xx`
from a target list hand-copied into the jumpstart repo. OMS emits no Temporal
traces in any mode: no service registers a tracing interceptor.

The observability pipeline (collector, Prometheus, Grafana, trace backend) stays
entirely in the jumpstart Docker stack and is started only when a demo needs it.
The jumpstart stack has no knowledge of OMS. It publishes a generic
[observability stack interface](#observability-stack-interface) (OTLP ingress plus
a drop-in directory for scrape-target files), and all OMS wiring lives in this repo
and targets that interface. OMS contributes:

1. **Pull metrics endpoints** on every Java service and the Python worker.
2. **OTLP trace export** from every Java service and the Python worker, with
   Temporal tracing interceptors so workflow, activity, and Nexus spans join one
   trace across bounded contexts.
3. **A scrape-targets file** (`observability/scrape/oms-local.yaml`) that
   `local-up.sh` copies into the stack's drop-in directory, and `local-down.sh`
   removes.
4. **An in-cluster OpenTelemetry Collector** for k3d and KinD that scrapes annotated
   pods, receives OTLP traces, applies the same labels, and forwards everything over
   OTLP to the stack's ingress on the host.

Application code, images, and telemetry wiring are identical in every
environment. Start the jumpstart stack, run either `local-up.sh` or the k3d/KinD
`demo-up.sh`, and the same dashboards and traces appear, differing only in
`environment`. Without the jumpstart stack, every mode runs exactly as it does today.

## Goals & Success Criteria

### Primary Goals

- Temporal SDK metrics and traces from every OMS worker and API reach the jumpstart
  sink from k3d and KinD without port-forwards or per-pod host port mappings.
- `local-up.sh` and the k8s modes produce identical metric names, label keys, and
  span names, so one set of dashboards and trace queries serves both.
- The application codebase does not change by environment (see
  [Environment invariance](#environment-invariance)).
- The observability stack is optional. OMS never requires it to start or run.
- The dependency points one way: OMS depends on the generic stack interface; the
  jumpstart repo contains no OMS names, ports, paths, or labels.
- Worker Versioning rollouts are visible: new build pods are discovered
  automatically and carry their build ID.

### Acceptance Criteria

Metrics:

- [ ] With the jumpstart stack up (`--profile local`), `scripts/k3d/demo-up.sh`
      results in `temporal_*` series for every worker `service` in host Prometheus
      with `environment="k3d"` within 2 minutes of pods becoming ready.
- [ ] Same for `scripts/kind/demo-up.sh` with `environment="kind"`.
- [ ] `scripts/local-up.sh` produces the same series with `environment="local"`,
      with no OMS-side collector process.
- [ ] `rg -iw 'oms|fde-temporal-oms' ~/dev/temporal-jumpstart/observability` returns
      nothing. All OMS targets, labels, and paths live in this repo.
- [ ] For each `service`, the set of `temporal_*` metric names and the set of label
      keys are identical between `local` and `k3d`. Verified by the check script.
- [ ] The jumpstart "Temporal Java/Go SDK (Tally)" and "Temporal Core SDK"
      dashboards render for both environments with no dashboard edits beyond
      selecting `environment`.
- [ ] During a TWC Progressive rollout of `processing-workers`, series for the new
      build ID appear and series for the drained build stop, with a `build_id`
      label on both.

Traces:

- [ ] One order submitted through `apps-api` produces a single trace in the
      jumpstart trace backend that spans `apps`, `processing`, and `fulfillment`
      (Java and Python), including the Nexus calls between them.
- [ ] Spans carry `service.name` and `deployment.environment` resource attributes
      matching the metrics `service` and `environment` labels.
- [ ] The trace has the same span names and parent/child shape under `local` and
      `k3d`.

General:

- [ ] With the jumpstart stack stopped, `local-up.sh` and `demo-up.sh` succeed and
      every OMS workload stays healthy. Exporters and the in-cluster collector log
      failures without failing startup or crash-looping.
- [ ] No source file, Spring profile, or Python module branches on environment to
      configure telemetry. Verified by review against
      [Environment invariance](#environment-invariance).
- [ ] All new images and dependencies are pinned to explicit versions (no
      `:latest`), and deploy scripts emit no deprecated-API warnings.
- [ ] No OMS-owned observability config contains secrets, and no span attribute
      carries API keys or payload contents. Temporal Cloud `/v1/metrics` scraping
      stays in the jumpstart stack.

## Current State (As-Is)

### What exists today?

| Concern | `local-up.sh` | k3d / KinD |
|---|---|---|
| Java SDK metrics | Micrometer Prometheus registry on each management port (9050, 9052, 9071, 9072, 9081, 9082, 9091, 9092) | Same endpoints, inside pods (processing-api uses 9090 under the `k8s` profile) |
| Metrics collection | Jumpstart `otel-collector-local` scrapes `host.docker.internal:<port>` from a static list in the jumpstart repo | None |
| OTel SDK (`ObservabilityConfig`) | Only in `apps-core` (apps-api, apps-workers). Exports OTLP spans and OTel-API metrics to `localhost:4317`. Propagators are `noop`. Also declares a `SimpleMeterRegistry` bean. | Same code; endpoint `otel-collector.opentelemetry-operator-system:4317`, which does not exist |
| Temporal tracing | No tracing interceptor in any Java or Python worker or client | Same |
| Python worker (`python/fulfillment`) | No `Runtime` telemetry, no OpenTelemetry dependency | Same |
| Jumpstart trace backend | None; collector sends traces to a `debug` exporter | n/a |

### Pain points / gaps

- **No egress from the cluster.** Pod IPs are unreachable from the host; nothing
  in-cluster scrapes, receives, or forwards.
- **Dead config.** `OTEL_EXPORTER_OTLP_ENDPOINT` and the
  `instrumentation.opentelemetry.io/inject-sdk` annotation on the WorkerDeployment
  template assume an OpenTelemetry Operator that is never installed.
- **OMS identity lives in another repo.** OMS ports and service names are
  hand-copied into the jumpstart collector config. That list already lacks the
  Python worker and drifts whenever `local-up.sh` changes a port.
- **No traces.** Spans exported today, if any, are unrelated HTTP/framework spans
  from two services with propagation disabled. Workflow, activity, and Nexus
  execution is invisible.
- **Python worker is dark.** No metrics or traces for the `agents` and
  `fulfillment-shipping` task queues.
- **Port-forward or NodePort workarounds do not fit.** Worker pod count and names
  change on every TWC rollout, and a Service in front of N pods returns one random
  pod's counters per scrape.

## Desired State (To-Be)

### Architecture Overview

```mermaid
flowchart LR
    subgraph local["local-up.sh (host processes)"]
        javaLocal["Java services<br/>:90xx /actuator/prometheus"]
        pyLocal["Python worker<br/>:9074 /metrics"]
        scrapeFile[["observability/scrape/oms-local.yaml<br/>targets + labels, owned by OMS"]]
    end

    subgraph cluster["k3d / KinD cluster"]
        pods["OMS pods<br/>annotated for scrape"]
        inCluster["otel-collector<br/>temporal-oms-observability"]
    end

    subgraph jumpstart["jumpstart Docker stack (optional)"]
        sinkCollector["otel-collector-local<br/>otlp :4317, generic file_sd job"]
        dropDir[["scrape-targets drop-in dir<br/>~/.local/share/observability/scrape-targets.d"]]
        prometheus[(Prometheus)]
        traceBackend[(Trace backend)]
        grafana["Grafana :4000"]
    end

    sinkCollector -- "scrape via host.docker.internal" --> javaLocal
    sinkCollector -- "scrape via host.docker.internal" --> pyLocal
    scrapeFile -. "copied by local-up.sh" .-> dropDir
    dropDir -. "bind mount, file_sd" .-> sinkCollector
    javaLocal -- "OTLP traces localhost:4317" --> sinkCollector
    pyLocal -- "OTLP traces localhost:4317" --> sinkCollector

    inCluster -- "scrape (kubernetes_sd, role: pod)" --> pods
    pods -- "OTLP traces" --> inCluster
    inCluster -- "OTLP gRPC host.k3d.internal:4317<br/>or host.docker.internal:4317" --> sinkCollector

    sinkCollector -- "metrics (remote write)" --> prometheus
    sinkCollector -- traces --> traceBackend
    prometheus --> grafana
    traceBackend --> grafana
```

### Key Capabilities

- **Local pipeline lives in jumpstart; OMS knowledge does not.** OMS runs no
  collector under `local-up.sh`. It registers its targets by copying a file into
  the stack's drop-in directory and pushes traces to `localhost:4317`. The stack
  scrapes whatever files it finds there, from any project.
- **In-cluster collector only where it is unavoidable.** k8s needs a scraper and an
  OTLP endpoint inside the pod network. It forwards both signals to the same
  jumpstart collector.
- **One trace per order.** Temporal tracing interceptors on every client and
  worker, with W3C trace context, carry a trace from `apps-api` through workflows,
  activities, and Nexus operations into `processing` and `fulfillment`.
- **Opt-in by annotation in k8s.** A workload is scraped when its pod template
  carries `prometheus.io/scrape: "true"` plus port and path.
- **Explicit service identity.** `oms.acme.com/service` names the logical service
  (`apps-worker`, not the Deployment's `apps-workers` label), matching the
  `service` label locally and the OTel `service.name` everywhere.

## Environment invariance

The application codebase is the same in `local`, `k3d`, and `kind`. Environment
differences live only in deployment configuration and in where collection happens.

**Invariant in every environment (code and images):**

- Every Java service exposes Temporal SDK and JVM metrics through the Micrometer
  Prometheus registry at `/actuator/prometheus` on its management port. The
  Temporal Spring Boot starter binds the SDK metrics scope to that registry. No
  profile enables or disables it.
- The Python worker always builds one `temporalio.runtime.Runtime` with
  `PrometheusConfig` bound to `0.0.0.0:9074`, the same all-interfaces behavior
  Spring uses for Java management ports.
- Every Java service and the Python worker always initialize an OpenTelemetry
  tracer provider with an OTLP gRPC span exporter and register Temporal tracing
  interceptors on their clients and workers. The exporter endpoint is read from the
  standard `OTEL_EXPORTER_OTLP_ENDPOINT` setting, default `http://localhost:4317`.
- `service.name` comes from configuration that already exists per service
  (`spring.application.name`, Python settings), not from environment detection.
- No process knows where telemetry ends up. Applications contain no sink address,
  no collector hostname, and no `if local` / `if k8s` branches for telemetry.
- The same container images run in k3d and KinD. `local-up.sh` runs the same jars
  and Python module those images package.

**Allowed to vary by environment (configuration only):**

| What varies | `local` | `k3d` / `kind` | Where it is set |
|---|---|---|---|
| Management port per service | `local-up.sh` `--management.server.port` | `application-k8s.yaml` / Deployment ports | Existing runtime config |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | unset (default `localhost:4317`, jumpstart) | `http://otel-collector.temporal-oms-observability:4317` | k8s ConfigMaps |
| `OTEL_RESOURCE_ATTRIBUTES` (`deployment.environment`) | `deployment.environment=local`, exported by `local-up.sh` | `deployment.environment=k3d` / `kind`, k8s overlay | Env var, read by the OTel SDK |
| Who scrapes metrics | observability stack, via `observability/scrape/oms-local.yaml` copied into its drop-in directory | in-cluster collector, via pod annotations | Scrape file / kustomize manifests |
| Source of `service`, `worker_instance` metric labels | static labels in the scrape file | `oms.acme.com/service` annotation, pod name | Same |
| `environment` metric label | `local` (scrape file) | `k3d` / `kind` (collector overlay) | Same |

Adding a service means: depend on the shared observability module (Java) or reuse
the worker bootstrap (Python), add one entry to the scrape file, and add the
annotations to its pod template.

## Technical Approach

### Design Decisions

| Decision | Rationale | Alternatives Considered |
|---|---|---|
| Local collection stays in the jumpstart Docker stack | The stack already scrapes host ports and listens on `:4317`. OMS runs no extra process, needs no Docker for `local-up.sh`, and nothing runs when a demo skips observability. | **OMS-run collector under `local-up.sh`**: one OMS-owned pipeline in both modes, but a process and Docker dependency on every local run for a feature used only in some demos |
| The stack exposes a generic drop-in directory at a user-level path; OMS copies its file-SD targets file there | Pull metrics need someone to know the targets. A neutral, well-known directory lets OMS register them without the stack naming OMS, and without OMS naming the jumpstart repo. Service names, ports, and labels stay next to `local-up.sh`, which defines them. File SD reloads on change. | **Static list in jumpstart**: couples jumpstart to OMS and already drifts. **Jumpstart mounts a path inside the OMS checkout**: still OMS knowledge in jumpstart. **OMS-run collector pushing OTLP locally**: the interface shrinks to OTLP only, but every demo needs an extra local process. **Shared collector config fragment**: collector config merge replaces lists such as `scrape_configs`, so a fragment cannot add a job cleanly |
| In-cluster OTel Collector scrapes pods, receives OTLP, and pushes OTLP to the jumpstart collector | Pod IPs are unreachable from host Docker. Scraping keeps the Prometheus exposition names the dashboards query. Pod discovery handles TWC's changing pod set. | **Apps push OTLP metrics directly** (Micrometer OTLP registry): changes metric naming for 8 Java services. **Pods export traces straight to the host**: works, but splits egress config across every Deployment and loses the place to batch and retry. **NodePort / port-forward**: does not scale to N pods per build |
| Metrics are pulled, traces are pushed | Each follows its SDK's native model: Temporal SDK metrics are Prometheus-pull in both SDKs; spans are push-only. | OTLP push for both: see above |
| Remove the OTLP metric reader from `ObservabilityConfig`; keep the tracer provider | Metrics already arrive by scrape; a second OTLP metric stream risks duplicate series under a different `job` | Keep both and dedupe in the collector: more config for no benefit |
| Move `ObservabilityConfig` from `apps-core` to the shared `java/oms` module | Every bounded context already depends on `oms`; one definition gives every service identical tracing | Copy per context: four copies that drift |
| Temporal tracing via the Java SDK OpenTracing interceptor over the OTel OpenTracing shim; Python via `temporalio.contrib.opentelemetry.TracingInterceptor` | These are the SDKs' supported tracing integrations. Both export through the OTel SDK, so spans share one exporter and one propagator. | Hand-rolled interceptors: no benefit |
| W3C `tracecontext` + `baggage` propagators | Replaces today's `noop`; required for Java↔Python and HTTP↔Temporal continuity | B3 or Jaeger formats: no consumer needs them |
| Always-on sampling | Demo volume is small and every trace should be inspectable | Ratio sampling: revisit only if volume grows |
| Plain kustomize manifests for the in-cluster collector, not the Helm chart | One Deployment and one ConfigMap; the chart's inline `config:` values add a second config surface for no gain | Helm chart if the collector grows; OpenTelemetry Operator is too heavy for a 4 GB local cluster |
| Pod annotations for scrape discovery, `oms.acme.com/service` for identity | Explicit and per-workload; TWC copies template metadata onto every versioned pod | Derive from `app` label: values differ from the `service` names used locally |
| Single-replica Deployment, not a DaemonSet | Single-node local clusters; one replica avoids duplicate scrapes | DaemonSet: needed only for multi-node |

### Component Design

#### Label and resource contract

Every OMS metric series in the sink carries these labels, and every span carries
the matching resource attributes. Dashboards, trace queries, and the check script
depend on this table; changing it is a contract change.

| Metric label | Span resource attribute | `local` value | k8s value | Source |
|---|---|---|---|---|
| `job` | n/a | `oms` | `oms` | `job` label in the scrape file / in-cluster scrape job name |
| `service` | `service.name` | `apps-api`, `apps-worker`, `processing-api`, `processing-worker`, `fulfillment-api`, `fulfillment-worker`, `fulfillment-python-worker`, `enablements-api`, `enablements-worker` | same | scrape file / annotation for metrics; app config for spans |
| `worker_instance` | `service.instance.id` | `<service>-1` (workshop v2 workers: `<service>-v2`) | pod name | scrape file / pod name; SDK default or `HOSTNAME` for spans |
| `environment` | `deployment.environment` | `local` | `k3d` or `kind` | scrape file / collector overlay; `OTEL_RESOURCE_ATTRIBUTES` for spans |
| `k8s_namespace` | `k8s.namespace.name` | absent | pod namespace | pod metadata (collector adds it to spans with `k8sattributes`) |
| `build_id` | n/a | absent | TWC build ID pod label | pod label (exact TWC label key to confirm) |

`namespace` stays reserved for the Temporal namespace the SDK already emits. Each
service's `spring.application.name` (or Python setting) must equal its `service`
value; Phase 1 aligns any that differ.

#### OMS scrape-targets file (`observability/scrape/oms-local.yaml`)

Prometheus file-SD format. Each entry sets the target and its contract labels;
`__metrics_path__` selects the Spring or Python path per target.

```yaml
- targets: ['host.docker.internal:9092']
  labels:
    job: oms
    __metrics_path__: /actuator/prometheus
    service: apps-worker
    worker_instance: apps-worker-1
    environment: local
- targets: ['host.docker.internal:9074']
  labels:
    job: oms
    __metrics_path__: /metrics
    service: fulfillment-python-worker
    worker_instance: fulfillment-python-worker-1
    environment: local
# ... one entry per local-up.sh process, including workshop v2 workers
```

The file is committed. A check fails when a `--management.server.port` in
`scripts/local-up.sh` has no matching entry.

#### Observability stack interface

This is the contract between any application and the observability stack. The
stack implements it without knowing which applications use it. OMS (and any other
project) depends only on this contract, never on the jumpstart repo's layout.

| Capability | Contract |
|---|---|
| OTLP ingress | gRPC `localhost:4317`, HTTP `localhost:4318` on the host. Accepts metrics and traces. Resource attributes and labels are passed through unchanged. |
| Scrape-target registration | Prometheus file-SD files (`*.yaml`, `*.json`) placed in `$OBS_SCRAPE_TARGETS_DIR`, default `~/.local/share/observability/scrape-targets.d`. The stack scrapes every target listed, every 15s, and picks up added, changed, or removed files within 30s. Removing a file stops scraping its targets. |
| Target labels | Labels in a file-SD entry are kept as-is, including `job` and `__metrics_path__`. The stack adds no application-specific labels. |
| Host reachability | Targets are written as `host.docker.internal:<port>`, which the stack's containers resolve to the host. |
| Dashboard label conventions | Temporal SDK dashboards filter on `service`, `worker_instance`, `environment`, and the SDK's own `namespace` label. Applications that set these get working dashboards. |
| Trace storage | Traces received on OTLP ingress are stored and queryable from Grafana. |

Jumpstart-side changes (cross-repo, generic only):

- Delete every application-specific scrape target and comment from
  `otel-collector-config-local.yaml` and `otel-collector-config-both.yaml`.
- Add one generic job:

  ```yaml
  - job_name: file-sd
    scrape_interval: 15s
    file_sd_configs:
      - files: ['/etc/otel/scrape-targets.d/*.yaml', '/etc/otel/scrape-targets.d/*.json']
        refresh_interval: 30s
  ```

  `refresh_interval` bounds discovery time when file-change events do not cross
  the Docker Desktop bind mount (the Prometheus default is 5m). It affects only
  when targets are found, not metric freshness, which is set by
  `scrape_interval` plus the stack's `batch` timeout.

- Mount the directory, not individual files, so file SD sees additions and removals:

  ```yaml
  volumes:
    - ${OBS_SCRAPE_TARGETS_DIR:-${HOME}/.local/share/observability/scrape-targets.d}:/etc/otel/scrape-targets.d:ro
  ```

- Add a trace backend (Grafana Tempo fits the existing Grafana) with a provisioned
  datasource, and route the `traces` pipeline to it instead of `debug/traces`.
- Document the interface table above in the jumpstart observability README.

#### OMS registration (`local-up.sh` / `local-down.sh`)

- `local-up.sh` resolves `OBS_SCRAPE_TARGETS_DIR` (same default as the stack),
  creates it if missing, and copies `observability/scrape/oms-local.yaml` to
  `<dir>/fde-temporal-oms.yaml`. It does this unconditionally: the copy is harmless
  when no stack is running.
- `local-down.sh` removes `<dir>/fde-temporal-oms.yaml`, so stopped OMS processes
  drop out of scraping instead of reporting `up=0`.
- Each entry sets `job: oms` so local series match the k8s path, where the
  in-cluster collector's scrape job is also named `oms`.

#### Java tracing (`java/oms`)

- `ObservabilityConfig` moves to `java/oms` and is picked up by every service.
- It builds an `OpenTelemetrySdk` with: resource from `spring.application.name`
  plus `OTEL_RESOURCE_ATTRIBUTES`; `BatchSpanProcessor` with `OtlpGrpcSpanExporter`
  on `otel.exporter.otlp.endpoint`; W3C `tracecontext` and `baggage` propagators.
- It drops the OTLP metric reader and the `SimpleMeterRegistry` bean, so Spring
  Boot's Prometheus registry stays the only Micrometer registry.
- It exposes an `io.opentracing.Tracer` from `OpenTracingShim` for the Temporal
  OpenTracing interceptors. Confirm in Phase 4 whether the Temporal Spring Boot
  starter registers `OpenTracingClientInterceptor` / `OpenTracingWorkerInterceptor`
  from a `Tracer` bean automatically; if not, register them through the starter's
  client and worker factory customizers.
- `enablements-core` uses plain `temporal-sdk`; wire the same interceptors where it
  builds its clients and workers.
- New dependencies, versions managed in `java/pom.xml`:
  `io.temporal:temporal-opentracing` (same version as the SDK) and
  `io.opentelemetry:opentelemetry-opentracing-shim`.

#### Python tracing and metrics (`python/fulfillment`)

- One bootstrap module builds the `Runtime` (Prometheus metrics on
  `settings.metrics_bind_address`, default `0.0.0.0:9074`) and the OTel
  `TracerProvider` (OTLP gRPC exporter reading the standard `OTEL_*` env vars,
  `service.name=fulfillment-python-worker`, W3C propagators).
- Both `Client.connect` calls in `python/fulfillment/src/workers/` pass that
  `runtime` and `interceptors=[TracingInterceptor()]`.
- New dependencies in `python/pyproject.toml`: `opentelemetry-sdk`,
  `opentelemetry-exporter-otlp-proto-grpc`, and the `temporalio` `opentelemetry`
  extra.
- Span attributes stay at what the interceptor sets (workflow/activity types and
  IDs). LLM prompts, responses, and API keys never become span attributes.

#### In-cluster collector (`k8s/observability/`)

- **Image:** `otel/opentelemetry-collector-contrib:<pinned>`.
- **Config:** `k8s/observability/base/collector.yaml`, packaged by a kustomize
  `configMapGenerator` (name hash kept so config edits roll the Deployment).
- **Receivers:**
  - `prometheus`: `job_name: oms`, 15s interval, `kubernetes_sd_configs`
    (`role: pod`, namespaces `temporal-oms-*`), relabeling that keeps annotated
    pods, sets `__metrics_path__` and port from annotations, and maps the contract
    labels.
  - `otlp`: gRPC `:4317`, for spans from every pod.
- **Processors:** `memory_limiter`; `k8sattributes` (traces: namespace, pod name);
  `resource` (adds `environment` to metrics from `OMS_ENVIRONMENT`); `batch`.
- **Pipelines:** `metrics` (prometheus → otlp), `traces` (otlp → otlp).
- **Exporter:** `otlp` to `${env:OMS_METRICS_SINK_OTLP_ENDPOINT}`,
  `tls.insecure: true`, bounded sending queue and retry so a stopped sink does not
  grow memory.
- **Objects:** Namespace `temporal-oms-observability`, ServiceAccount, ClusterRole
  (`get/list/watch` on `pods`, `namespaces`, and `replicasets` for
  `k8sattributes`), ClusterRoleBinding, ConfigMap, Deployment (requests 64Mi,
  limit 256Mi), Service `otel-collector` (`4317`).
- **Overlays:** `k3d` sets `host.k3d.internal:4317` and `OMS_ENVIRONMENT=k3d`;
  `kind` sets `host.docker.internal:4317` and `OMS_ENVIRONMENT=kind`.
- **Health:** `health_check` extension on `13133` for probes.

#### Workload changes

- Add `prometheus.io/scrape`, `prometheus.io/port`, `prometheus.io/path`, and
  `oms.acme.com/service` to the pod templates of every Deployment under
  `k8s/base/*/`, the WorkerDeployment templates (`k8s/base/templates/*.yaml`,
  `k8s/processing-versioned/base/temporal-worker-deployment.yaml`), and the Python
  worker Deployment.
- Remove `instrumentation.opentelemetry.io/inject-sdk` from WorkerDeployment templates.
- Set `OTEL_EXPORTER_OTLP_ENDPOINT` and `OTEL_RESOURCE_ATTRIBUTES` in the k8s
  ConfigMaps (`k8s/base/kustomization.yaml`, `k8s/configmap.yaml`, overlays).
- `local-up.sh` exports `OTEL_RESOURCE_ATTRIBUTES=deployment.environment=local`
  for every process it starts.
- Change the `enablements-workers` default management port from 9072 (collides with
  `fulfillment-workers`) to 9052, the value `local-up.sh` already uses.

### Data Model / Schemas

No protobuf or workflow payload changes. Temporal tracing interceptors add trace
context to Temporal headers, which are not part of payload contracts. Metric names
are whatever the Java (Micrometer) and Python (Core) SDKs emit today; this spec
adds labels only.

### Configuration / Deployment

| Setting | Where | Default |
|---|---|---|
| `OMS_METRICS_SINK_OTLP_ENDPOINT` | in-cluster collector env, set per overlay | k3d `host.k3d.internal:4317`, KinD `host.docker.internal:4317` |
| `OMS_ENVIRONMENT` | in-cluster collector env, set per overlay | `k3d` / `kind` |
| `OMS_METRICS` | `scripts/{k3d,kind}/infra-up.sh` | `on`: install the in-cluster collector. `off`: skip it |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | k8s ConfigMaps; unset locally | `http://localhost:4317` (SDK default) |
| `OTEL_RESOURCE_ATTRIBUTES` | k8s overlays; `local-up.sh` | `deployment.environment=<environment>` |
| `METRICS_BIND_ADDRESS` | Python worker settings | `0.0.0.0:9074` |
| `OBS_SCRAPE_TARGETS_DIR` | stack interface; read by the stack's compose file and by `local-up.sh` / `local-down.sh` | `~/.local/share/observability/scrape-targets.d` |

## Implementation Strategy

### Phases

1. **Label contract and k8s collector (metrics).** `k8s/observability/` manifests
   and config, pod annotations, removal of the operator annotation, install from
   both `infra-up.sh` scripts, `service.name` alignment. Exit: k3d and KinD metrics
   criteria pass for Java services.
2. **Python worker metrics.** `Runtime` telemetry, setting, Deployment annotations,
   `local-up.sh` port check. Exit: `fulfillment-python-worker` series visible in k8s.
3. **Stack interface and local registration.** Jumpstart implements the generic
   interface (file-SD drop-in job and mount, OMS targets removed).
   OMS adds `observability/scrape/oms-local.yaml`, registration in `local-up.sh` /
   `local-down.sh`, and the port-coverage check. Exit: local, parity, and
   no-OMS-in-jumpstart criteria pass.
4. **Traces.** Move `ObservabilityConfig` to `java/oms`, Temporal interceptors in
   Java and Python, W3C propagation, OTLP endpoint and resource attributes in k8s and
   `local-up.sh`, collector `traces` pipeline, jumpstart trace backend. Exit: trace
   criteria pass in `local` and `k3d`.
5. **Validation script and docs.** `scripts/observability/check-metrics.sh`; updates
   to `docs/DEVELOPMENT.md`, `docs/GETTING_STARTED.md`, `k8s/README.md`; drop the
   stale "run a collector or disable OTEL" guidance.

### Critical Files / Modules

- New: `observability/scrape/oms-local.yaml`, `k8s/observability/**`,
  `scripts/observability/check-metrics.sh`, Python telemetry bootstrap module
- `java/apps/apps-core/.../ObservabilityConfig.java` → `java/oms/...`
- `java/pom.xml`, `java/oms/pom.xml` (tracing dependencies)
- `java/enablements/enablements-core` (plain SDK client/worker construction)
- `scripts/local-up.sh`, `scripts/k3d/infra-up.sh`, `scripts/kind/infra-up.sh`,
  `scripts/*/infra-down.sh`
- `k8s/base/kustomization.yaml`, `k8s/configmap.yaml`, overlays
- `k8s/base/{apps,processing,fulfillment,enablements}/deployment-*.yaml`
- `k8s/base/templates/worker-deployment*.yaml`,
  `k8s/processing-versioned/base/temporal-worker-deployment.yaml`
- `java/enablements/.../DeploymentActivitiesImpl` (substitutes the template; confirm
  it preserves annotations)
- `java/enablements/enablements-workers/src/main/resources/application.yaml` (port default)
- `python/pyproject.toml`, `python/fulfillment/src/workers/*.py`,
  `python/fulfillment/src/config.py`
- Jumpstart (generic interface only, no OMS references):
  `observability/grafana/otel-collector-config-local.yaml`,
  `otel-collector-config-both.yaml`, `docker-compose.otel.yaml`, datasource
  provisioning, `README.md`

## Testing Strategy

### Unit Tests

- Python: worker builders pass a `Runtime` with Prometheus telemetry and a
  `TracingInterceptor`.
- Java: `ObservabilityConfig` context test asserts W3C propagators, one Micrometer
  Prometheus registry, and no OTLP metric reader.
- In-cluster collector config: `otelcol-contrib validate --config` in CI.

### Integration Tests

- Java and Python: a workflow test against the CLI dev server with an in-memory
  span exporter asserts workflow, activity, and Nexus spans share one trace ID
  across a Java caller and Python handler where the test harness allows; otherwise
  per-SDK.
- Replay tests: interceptors do not change workflow commands; existing replay
  suites must pass unchanged with interceptors registered.
- `scripts/observability/check-metrics.sh <environment>` queries the sink
  Prometheus HTTP API and fails when:
  - any expected `service` has no `temporal_*` series for that `environment`;
  - any OMS series lacks a contract label;
  - `count by (__name__)` for a service differs between `local` and the given
    environment;
  - a `--management.server.port` in `scripts/local-up.sh` has no entry in
    `observability/scrape/oms-local.yaml`.

### Load/Stress Testing

Not required. Cardinality check only: total active series per environment stays
within 2x of the current local-up count.

### Validation Checklist

- [ ] k3d: demo-up, run `simulate_order.sh`, check script passes, dashboards render,
      the order's trace spans all bounded contexts.
- [ ] KinD: same.
- [ ] local-up: same, with the jumpstart stack up.
- [ ] Jumpstart stack down: all three modes start and stay healthy.
- [ ] TWC rollout of processing-workers: build IDs transition in Grafana.
- [ ] `rg -n ':latest' k8s/observability` returns nothing.

## Risks & Mitigation

| Risk | Impact | Likelihood | Mitigation |
|---|---|---|---|
| Tracing interceptors change workflow behavior or replay | Non-determinism on existing histories | Low | The interceptors only add headers and spans. Existing replay tests must pass with interceptors registered before merge. |
| Trace context does not cross Nexus between Java and Python | Separate traces per bounded context | Medium | Verify Nexus header propagation for both SDK versions in Phase 4 (Java 1.40.0, Python 1.32.0). If unsupported, accept linked traces per context and record it as a known gap. |
| The k8s path adds an OTLP hop the local metrics path lacks, and the hop renames series | Dashboards show data for local but not k8s | Low | Both paths leave through the same `prometheusremotewrite` exporter; the extra hop is OTLP to OTLP. The parity check catches any difference. Fallback: the in-cluster collector remote-writes straight to jumpstart Prometheus. |
| TWC does not propagate template annotations, or the build ID label key differs | Versioned workers not scraped or missing `build_id` | Low | Verify on a live rollout in Phase 1; the controller is pinned at chart 0.30.0. |
| `host.k3d.internal` / `host.docker.internal` resolution differs on Linux or Codespaces | No egress outside macOS Docker Desktop | Medium | The endpoint is an overlay setting. Document the Linux value; KinD already depends on `host.docker.internal` for Temporal. |
| Stack and OMS resolve `OBS_SCRAPE_TARGETS_DIR` differently (one overridden, the other default) | Local targets never scraped | Low | Both default to the same user-level path; the check script reports zero `job="oms"` targets explicitly and prints the directory `local-up.sh` wrote to. |
| Stale target file left behind after a crash skips `local-down.sh` | `up=0` series for stopped OMS processes | Low | Harmless; the next `local-up.sh` overwrites it and `local-down.sh` removes it. |
| Span exporters log errors when no collector is listening | Log noise in runs without observability | Medium | Confirm exporters never fail startup; lower the exporter loggers' level if the noise hides real errors. |
| In-cluster collector memory on the 4 GB local cluster | Pod evictions | Low | `memory_limiter`, requests/limits 64Mi/256Mi, `OMS_METRICS=off` to skip. |

## Dependencies

### External Dependencies

- An observability stack implementing the
  [observability stack interface](#observability-stack-interface). Today that is the
  jumpstart Grafana stack (`--profile local` or `both`); any stack implementing the
  interface works.
- `otel/opentelemetry-collector-contrib` image, pinned.
- `io.temporal:temporal-opentracing`, `io.opentelemetry:opentelemetry-opentracing-shim`,
  Python `opentelemetry-sdk`, `opentelemetry-exporter-otlp-proto-grpc`.
- Temporal Worker Controller 0.30.0 pod template behavior.

### Cross-Cutting Concerns

- **Security:** in-cluster collector ClusterRole is read-only. No credentials in
  OMS-owned observability config. Spans carry identifiers only, never payloads,
  prompts, or keys.
- **Determinism:** tracing lives in interceptors and the OTel SDK outside workflow
  code; no workflow code changes.
- **Cloud vs local Temporal:** unaffected. Neither collector talks to Temporal
  except the jumpstart Cloud metrics job, which is unchanged.

### Rollout Blockers

- The jumpstart interface changes (file-SD drop-in, OMS targets removed) must land
  with Phase 3; the trace backend must land with Phase 4. Neither change references
  OMS.

## Open Questions & Notes

### Resolved

- Python metrics port: `9074`.
- Python bind address: `0.0.0.0:9074`, matching how Spring binds Java management ports.
- Traces: in scope (Phase 4).
- Minimal sink for workshop attendees without jumpstart: not now.

### Questions for Tech Lead / Product

None open.

### Implementation Notes

- The jumpstart README records a 30s histogram ceiling on Micrometer timers. That
  is an emitter-side fix (MeterFilter) and is out of scope here; track separately.
- `processing-api` management port is 9081 locally and 9090 under the `k8s`
  profile. The annotation carries the k8s value; the label contract hides the
  difference.

## References & Links

- [OpenTelemetry Collector](https://github.com/open-telemetry/opentelemetry-collector)
- [OpenTelemetry Collector Prometheus receiver](https://github.com/open-telemetry/opentelemetry-collector-contrib/tree/main/receiver/prometheusreceiver)
- [Prometheus `file_sd_config`](https://prometheus.io/docs/prometheus/latest/configuration/configuration/#file_sd_config)
- [Prometheus `kubernetes_sd_config`](https://prometheus.io/docs/prometheus/latest/configuration/configuration/#kubernetes_sd_config)
- [Temporal SDK metrics reference](https://docs.temporal.io/references/sdk-metrics)
- [Temporal Java SDK tracing](https://docs.temporal.io/develop/java/observability#tracing)
- [Temporal Python SDK tracing](https://docs.temporal.io/develop/python/observability#tracing)
- [Temporal dashboards](https://github.com/temporalio/dashboards)
- Sink stack: `~/dev/temporal-jumpstart/observability/grafana/README.md`
