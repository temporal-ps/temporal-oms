# Observability: Metrics and Trace Egress to an External Stack

## Overview

**Status:** Draft
**Owner:** Temporal FDE Team
**Created:** 2026-11-03
**Related:** `docs/DEVELOPMENT.md` (Prometheus metrics), `k8s/base/kustomization.yaml`,
`scripts/local-up.sh`

### Executive Summary

Temporal SDK metrics from OMS workers do not leave the k3d or KinD cluster. Every
Spring Boot service exposes `/actuator/prometheus` on its management port, but
nothing inside the cluster scrapes it, and nothing on the host can reach pod IPs.
The OTLP endpoint baked into the k8s config
(`otel-collector.opentelemetry-operator-system:4317`) points at a collector that no
deploy script installs. Under `local-up.sh`, metrics reach a dashboard only when an
external collector is hand-configured with OMS ports and service names. OMS emits
no Temporal traces in any mode: no service registers a tracing interceptor.

OMS does not own an observability backend. Collection, storage, and dashboards
belong to an **external observability stack** that runs on the developer's host,
is started only when a demo needs it, and is maintained outside this repo. This
spec defines the [observability stack interface](#observability-stack-interface)
that such a stack implements (OTLP ingress plus a drop-in directory for scrape
targets) and puts every piece of OMS wiring in this repo, targeting only that
interface. The stack needs no OMS-specific configuration, and this repo names no
particular stack.

OMS contributes:

1. **Pull metrics endpoints** on every Java service and the Python worker.
2. **OTLP trace export** from every Java service and the Python worker, with
   Temporal tracing interceptors so workflow, activity, and Nexus spans join one
   trace across bounded contexts.
3. **A scrape-targets file** that `local-up.sh` registers in the stack's drop-in
   directory and `local-down.sh` removes.
4. **An in-cluster OpenTelemetry Collector** for k3d and KinD that scrapes annotated
   pods, receives OTLP traces, applies the same labels, and forwards everything over
   OTLP to the stack's ingress on the host.

Application code, images, and telemetry wiring are identical in every
environment. With a stack running, `local-up.sh` and the k3d/KinD `demo-up.sh`
produce the same dashboards and traces, differing only in `environment`. Without
a stack, every mode runs exactly as it does today.

## Goals & Success Criteria

### Primary Goals

- Temporal SDK metrics and traces from every OMS worker and API reach the external
  stack from k3d and KinD without port-forwards or per-pod host port mappings.
- `local-up.sh` and the k8s modes produce identical metric names, label keys, and
  span names, so one set of dashboards and trace queries serves both.
- The application codebase does not change by environment (see
  [Environment invariance](#environment-invariance)).
- The stack is optional. OMS never requires it to start or run.
- The dependency points one way: OMS depends on the stack interface; the stack
  needs no OMS names, ports, paths, or labels in its own configuration.
- Worker Versioning rollouts are visible: new build pods are discovered
  automatically and carry their build ID.

### Acceptance Criteria

Metrics:

- [ ] With a stack implementing the interface running, `scripts/k3d/demo-up.sh`
      results in `temporal_*` series for every worker `service` in the stack's
      Prometheus with `environment="k3d"` within 2 minutes of pods becoming ready.
- [ ] Same for `scripts/kind/demo-up.sh` with `environment="kind"`.
- [ ] `scripts/local-up.sh` produces the same series with `environment="local"`,
      with no OMS-side collector process.
- [ ] The stack's configuration contains no OMS-specific targets, labels, or paths;
      OMS series appear solely through the interface.
- [ ] For each `service`, the set of `temporal_*` metric names and the set of label
      keys are identical between `local` and `k3d`. Verified by the check script.
- [ ] The upstream Temporal SDK dashboards
      ([temporalio/dashboards](https://github.com/temporalio/dashboards), Java/Go
      and Core SDK) render for both environments with no edits beyond selecting
      `environment`.
- [ ] During a TWC Progressive rollout of `processing-workers`, series for the new
      build ID appear and series for the drained build stop, with a `build_id`
      label on both.

Traces:

- [ ] One order submitted through `apps-api` produces a single trace in the stack's
      trace backend that spans `apps`, `processing`, and `fulfillment` (Java and
      Python), including the Nexus calls between them.
- [ ] Spans carry `service.name` and `deployment.environment` resource attributes
      matching the metrics `service` and `environment` labels.
- [ ] The trace has the same span names and parent/child shape under `local` and
      `k3d`.

General:

- [ ] With no stack running, `local-up.sh` and `demo-up.sh` succeed and every OMS
      workload stays healthy. Exporters and the in-cluster collector log failures
      without failing startup or crash-looping.
- [ ] No source file, Spring profile, or Python module branches on environment to
      configure telemetry. Verified by review against
      [Environment invariance](#environment-invariance).
- [ ] All new images and dependencies are pinned to explicit versions (no
      `:latest`), and deploy scripts emit no deprecated-API warnings.
- [ ] No OMS-owned observability config contains secrets, and no span attribute
      carries API keys or payload contents.

## Current State (As-Is)

### What exists today?

| Concern | `local-up.sh` | k3d / KinD |
|---|---|---|
| Java SDK metrics | Micrometer Prometheus registry on each management port (9050, 9052, 9071, 9072, 9081, 9082, 9091, 9092) | Same endpoints, inside pods (processing-api uses 9090 under the `k8s` profile) |
| Metrics collection | An external collector scrapes `host.docker.internal:<port>` from a static OMS target list maintained outside this repo | None |
| OTel SDK (`ObservabilityConfig`) | Only in `apps-core` (apps-api, apps-workers). Exports OTLP spans and OTel-API metrics to `localhost:4317`. Propagators are `noop`. Also declares a `SimpleMeterRegistry` bean. | Same code; endpoint `otel-collector.opentelemetry-operator-system:4317`, which does not exist |
| Temporal tracing | No tracing interceptor in any Java or Python worker or client | Same |
| Python worker (`python/fulfillment`) | No `Runtime` telemetry, no OpenTelemetry dependency | Same |

### Pain points / gaps

- **No egress from the cluster.** Pod IPs are unreachable from the host; nothing
  in-cluster scrapes, receives, or forwards.
- **Dead config.** `OTEL_EXPORTER_OTLP_ENDPOINT` and the
  `instrumentation.opentelemetry.io/inject-sdk` annotation on the WorkerDeployment
  template assume an OpenTelemetry Operator that is never installed.
- **OMS identity lives outside OMS.** Ports and service names are hand-copied into
  an external collector config. That list already lacks the Python worker and
  drifts whenever `local-up.sh` changes a port.
- **No traces.** Workflow, activity, and Nexus execution is invisible.
- **Python worker is dark.** No metrics or traces for the `agents` and
  `fulfillment-shipping` task queues.
- **Port-forward or NodePort workarounds do not fit.** Worker pod count and names
  change on every TWC rollout, and a Service in front of N pods returns one random
  pod's counters per scrape.

## Desired State (To-Be)

### Architecture Overview

```mermaid
flowchart LR
    subgraph repo["OMS repo (this repo)"]
        scrapeFile[["observability/scrape/oms-local.yaml"]]
        k8sCfg[["k8s/observability/"]]
    end

    subgraph host["Developer host"]
        subgraph local["local-up.sh processes"]
            javaLocal["Java services<br/>:90xx /actuator/prometheus"]
            pyLocal["Python worker<br/>:9074 /metrics"]
        end
        dropDir[["$OBS_SCRAPE_TARGETS_DIR<br/>fde-temporal-oms.yaml"]]
    end

    subgraph cluster["k3d / KinD cluster"]
        pods["OMS pods<br/>annotated for scrape"]
        inCluster["otel-collector<br/>temporal-oms-observability"]
    end

    subgraph stack["External observability stack (optional, not in this repo)"]
        stackCollector["Collector<br/>OTLP :4317, file-SD scrape job"]
        prometheus[(Metrics store)]
        traceBackend[(Trace store)]
        grafana["Dashboards"]
    end

    scrapeFile -. "copied by local-up.sh" .-> dropDir
    k8sCfg -. "applied by infra-up.sh" .-> inCluster
    dropDir -. "file-SD discovery" .-> stackCollector
    stackCollector -- "scrape via host.docker.internal" --> javaLocal
    stackCollector -- "scrape via host.docker.internal" --> pyLocal
    javaLocal -- "OTLP traces localhost:4317" --> stackCollector
    pyLocal -- "OTLP traces localhost:4317" --> stackCollector

    inCluster -- "scrape (kubernetes_sd, role: pod)" --> pods
    pods -- "OTLP traces" --> inCluster
    inCluster -- "OTLP gRPC host.k3d.internal:4317<br/>or host.docker.internal:4317" --> stackCollector

    stackCollector --> prometheus
    stackCollector --> traceBackend
    prometheus --> grafana
    traceBackend --> grafana
```

### Key Capabilities

- **The stack holds no OMS knowledge.** OMS runs no collector under
  `local-up.sh`. It registers its targets by copying a file into the stack's
  drop-in directory and pushes traces to `localhost:4317`. The stack scrapes
  whatever files it finds there, from any project.
- **In-cluster collector only where it is unavoidable.** k8s needs a scraper and an
  OTLP endpoint inside the pod network. It forwards both signals to the same stack
  ingress used locally.
- **One trace per order.** Temporal tracing interceptors on every client and
  worker, with W3C trace context, carry a trace from `apps-api` through workflows,
  activities, and Nexus operations into `processing` and `fulfillment`.
- **Opt-in by annotation in k8s.** A workload is scraped when its pod template
  carries `prometheus.io/scrape: "true"` plus port and path.
- **Explicit service identity.** `oms.acme.com/service` names the logical service
  (always the process's `spring.application.name`, for example `apps-workers`,
  even where the Deployment is named `apps-worker`), matching the
  `service` label locally and the OTel `service.name` everywhere.

## Observability stack interface

This is the contract between OMS and any observability stack. OMS depends only on
this table. A stack that implements it serves OMS, and any other project that
follows the same rules, without project-specific configuration.

| Capability | Contract |
|---|---|
| OTLP ingress | gRPC `localhost:4317`, HTTP `localhost:4318` on the host. Accepts metrics and traces. Resource attributes and labels pass through unchanged. |
| Scrape-target registration | Prometheus file-SD files (`*.yaml`, `*.json`) placed in `$OBS_SCRAPE_TARGETS_DIR`, default `~/.local/share/observability/scrape-targets.d`. The stack scrapes every listed target every 15s and picks up added, changed, or removed files within 30s. |
| Target labels | Labels in a file-SD entry are kept as-is, including `job` and `__metrics_path__`. The stack adds no project-specific labels. |
| Host reachability | Targets are written as `host.docker.internal:<port>`; the stack resolves that name to the host. |
| Dashboard label conventions | Temporal SDK dashboards filter on `service`, `worker_instance`, `environment`, and the SDK's own `namespace` label. |
| Trace storage | Traces received on OTLP ingress are stored and queryable alongside metrics. |

**Rules for a registering project (OMS follows these):**

- Write exactly one file, named after the project (`fde-temporal-oms.yaml`), and
  remove only that file. Projects never touch each other's files.
- Set a project-specific `job` label on every target.
- Set the dashboard label conventions on every target.
- Own port uniqueness on the host; the interface cannot detect collisions between
  projects.

**What a stack does to implement it** (reference, implemented in the stack's own
repo; Prometheus scrape config syntax):

```yaml
- job_name: file-sd
  scrape_interval: 15s
  file_sd_configs:
    - files: ['/etc/otel/scrape-targets.d/*.yaml', '/etc/otel/scrape-targets.d/*.json']
      refresh_interval: 30s
```

The directory, not individual files, is mounted into the stack's collector so
file-SD sees additions and removals:

```yaml
volumes:
  - ${OBS_SCRAPE_TARGETS_DIR:-${HOME}/.local/share/observability/scrape-targets.d}:/etc/otel/scrape-targets.d:ro
```

`refresh_interval` bounds discovery time when file-change events do not cross a
Docker Desktop bind mount (the Prometheus default is 5m). It affects only when
targets are found, not metric freshness, which is set by `scrape_interval` plus
the stack's own batching.

## Where configuration lives

Every OMS observability artifact lives in this repo. The only thing outside it is
a runtime copy on the developer's machine, which is the handoff point to the stack.

| Artifact | Location | Owner | Why it lives there |
|---|---|---|---|
| Local scrape targets | `observability/scrape/oms-local.yaml` | OMS | It describes ports and service names that `scripts/local-up.sh` defines. Keeping it in this repo means a port change and its target change land in one commit, checked by the port-coverage check. |
| Registered copy of local targets | `$OBS_SCRAPE_TARGETS_DIR/fde-temporal-oms.yaml` (user-level, not in any repo) | Written by `local-up.sh`, removed by `local-down.sh` | A neutral, well-known path both sides can find without referencing each other. It is runtime state, so it belongs to neither repo. |
| In-cluster collector | `k8s/observability/base/` (`collector.yaml`, `kustomization.yaml`, RBAC, Deployment, Service) | OMS | It exists only because OMS runs in a cluster. It sits beside the other k8s manifests and is applied by `scripts/{k3d,kind}/infra-up.sh`. |
| Per-cluster sink endpoint and environment | `k8s/observability/overlays/{k3d,kind}/` | OMS | The host alias differs per cluster runtime (`host.k3d.internal` vs `host.docker.internal`); overlays match the existing `k8s/overlays` pattern. |
| Scrape annotations and service identity | Pod templates in `k8s/base/*/deployment-*.yaml`, `k8s/base/templates/*.yaml`, `k8s/processing-versioned/base/` | OMS | Discovery follows the workload. A new Deployment opts in by its own annotations, with no collector change. |
| OTLP endpoint (k8s) | `temporal-oms-config` ConfigMaps (`k8s/base/kustomization.yaml`, `k8s/configmap.yaml`) | OMS | Same place the other per-environment settings (Temporal address) already live. Span `deployment.environment` is added by the collector, so app ConfigMaps stay the same across cluster runtimes. |
| OTLP resource attributes (local) | `scripts/local-up.sh` environment for started processes | OMS | `local-up.sh` is the local equivalent of the k8s ConfigMaps. |
| Java tracing and propagation | `java/oms/.../ObservabilityConfig.java` | OMS | `java/oms` is already a dependency of every bounded context, so one definition covers all services. |
| Python metrics and tracing | `python/fulfillment/src/telemetry.py` | OMS | One bootstrap shared by both workers in the process. |
| Collection, storage, dashboards, trace backend | The stack's own repo | The stack | Generic to every project; implements the interface above. |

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
- No process knows where telemetry ends up. Applications contain no stack address,
  no collector hostname, and no `if local` / `if k8s` branches for telemetry.
- The same container images run in k3d and KinD. `local-up.sh` runs the same jars
  and Python module those images package.

**Allowed to vary by environment (configuration only):**

| What varies | `local` | `k3d` / `kind` | Where it is set |
|---|---|---|---|
| Management port per service | `local-up.sh` `--management.server.port` | `application-k8s.yaml` / Deployment ports | Existing runtime config |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | unset (default `localhost:4317`, the stack's ingress) | `http://otel-collector.temporal-oms-observability:4317` | k8s ConfigMaps |
| Span `deployment.environment` | `OTEL_RESOURCE_ATTRIBUTES=deployment.environment=local`, exported by `local-up.sh` | set by the in-cluster collector's `resource` processor from its overlay | `local-up.sh` / collector overlay |
| Who scrapes metrics | the stack, via the registered targets file | in-cluster collector, via pod annotations | See [Where configuration lives](#where-configuration-lives) |
| Source of `service`, `worker_instance` metric labels | static labels in the targets file | `oms.acme.com/service` annotation, pod name | Same |
| `environment` metric label | `local` (targets file) | `k3d` / `kind` (collector overlay) | Same |

Adding a service means: depend on `java/oms` (Java) or reuse the worker bootstrap
(Python), add one entry to the targets file, and add the annotations to its pod
template.

## Technical Approach

### Design Decisions

| Decision | Rationale | Alternatives Considered |
|---|---|---|
| Collection, storage, and dashboards live in an external stack, not in OMS | OMS stays focused on the application. The stack runs only when a demo needs it, and other projects reuse it. | **Bundle a stack in OMS**: every demo carries backend config it may not use, and every project duplicates it |
| Local metrics are scraped by the stack from a drop-in directory; OMS runs no local collector | Pull metrics need someone to know the targets. A neutral user-level directory lets OMS register them without the stack naming OMS or OMS naming the stack. `local-up.sh` needs no Docker or extra process. | **Static OMS list in the stack**: couples the stack to OMS and already drifts. **Stack mounts a path inside the OMS checkout**: still OMS knowledge in the stack. **OMS-run collector pushing OTLP locally**: the interface shrinks to OTLP only, but every demo needs an extra local process. **Shared collector config fragment**: collector config merge replaces lists such as `scrape_configs`, so a fragment cannot add a job cleanly |
| In-cluster OTel Collector scrapes pods, receives OTLP, and pushes OTLP to the stack's ingress | Pod IPs are unreachable from the host. Scraping keeps the Prometheus exposition names the dashboards query. Pod discovery handles TWC's changing pod set. | **Apps push OTLP metrics directly** (Micrometer OTLP registry): changes metric naming for 8 Java services. **Pods export traces straight to the host**: splits egress config across every Deployment and loses the place to batch and retry. **NodePort / port-forward**: does not scale to N pods per build |
| Metrics are pulled, traces are pushed | Each follows its SDK's native model: Temporal SDK metrics are Prometheus-pull in both SDKs; spans are push-only. | OTLP push for both: see above |
| Remove the OTLP metric reader from `ObservabilityConfig`; keep the tracer provider | Metrics already arrive by scrape; a second OTLP metric stream risks duplicate series under a different `job` | Keep both and dedupe in a collector: more config for no benefit |
| Move `ObservabilityConfig` from `apps-core` to `java/oms` | Every bounded context already depends on `oms`; one definition gives every service identical tracing | Copy per context: four copies that drift |
| Temporal tracing via the Java SDK OpenTracing interceptor over the OTel OpenTracing shim; Python via `temporalio.contrib.opentelemetry.TracingInterceptor` | These are the SDKs' supported tracing integrations. Both export through the OTel SDK, so spans share one exporter and one propagator. | Hand-rolled interceptors: no benefit |
| W3C `tracecontext` + `baggage` propagators | Replaces today's `noop`; required for Java↔Python and HTTP↔Temporal continuity | B3 or Jaeger formats: no consumer needs them |
| Always-on sampling | Demo volume is small and every trace should be inspectable | Ratio sampling: revisit only if volume grows |
| Plain kustomize manifests for the in-cluster collector, not the Helm chart | One Deployment and one ConfigMap; the chart's inline `config:` values add a second config surface for no gain | Helm chart if the collector grows; OpenTelemetry Operator is too heavy for a 4 GB local cluster |
| Pod annotations for scrape discovery, `oms.acme.com/service` for identity | Explicit and per-workload; TWC copies template metadata onto every versioned pod | Derive from `app` label: values differ from the `service` names used locally |
| Single-replica Deployment, not a DaemonSet | Single-node local clusters; one replica avoids duplicate scrapes | DaemonSet: needed only for multi-node |

### Component Design

#### Label and resource contract

Every OMS metric series carries these labels, and every span carries the matching
resource attributes. Dashboards, trace queries, and the check script depend on
this table; changing it is a contract change.

| Metric label | Span resource attribute | `local` value | k8s value | Source |
|---|---|---|---|---|
| `job` | n/a | `oms` | `oms` | `job` label in the targets file / in-cluster scrape job name |
| `service` | `service.name` | `apps-api`, `apps-workers`, `processing-api`, `processing-workers`, `fulfillment-api`, `fulfillment-workers`, `fulfillment-python-worker`, `enablements-api`, `enablements-workers` | same (no `fulfillment-api` in k8s) | targets file / annotation for metrics; `spring.application.name` for spans |
| `worker_instance` | `service.instance.id` | `<service>-1` (workshop v2 workers: `<service>-v2`) | pod name | targets file / pod name; SDK default or `HOSTNAME` for spans |
| `environment` | `deployment.environment` | `local` | `k3d` or `kind` | targets file / collector overlay; `local-up.sh` or collector for spans |
| `k8s_namespace` | `k8s.namespace.name` | absent | pod namespace | pod metadata (collector adds it to spans with `k8sattributes`) |
| `build_id` | n/a | workers only: `local`, or `v3` for workshop v2 workers | `temporal.io/build-id` (Worker Controller pods) or `oms-build-id` (plain Deployments) | targets file / pod label |

`namespace` stays reserved for the Temporal namespace the SDK already emits. A
Java service's `service` value is its `spring.application.name`; annotations and
the targets file use the same value so metrics and spans match.

#### Local targets file (`observability/scrape/oms-local.yaml`)

Prometheus file-SD format. Each entry sets the target and its contract labels;
`__metrics_path__` selects the Spring or Python path per target.

```yaml
- targets: ['host.docker.internal:9092']
  labels:
    job: oms
    __metrics_path__: /actuator/prometheus
    service: apps-workers
    worker_instance: apps-workers-1
    environment: local
    build_id: local
- targets: ['host.docker.internal:9074']
  labels:
    job: oms
    __metrics_path__: /metrics
    service: fulfillment-python-worker
    worker_instance: fulfillment-python-worker-1
    environment: local
# ... one entry per local-up.sh process, including workshop v2 workers
```

A check fails when a `--management.server.port` in `scripts/local-up.sh` has no
matching entry.

#### Local registration (`local-up.sh` / `local-down.sh`)

- `local-up.sh` resolves `OBS_SCRAPE_TARGETS_DIR` (default
  `~/.local/share/observability/scrape-targets.d`), creates it if missing, and
  copies `observability/scrape/oms-local.yaml` to `<dir>/fde-temporal-oms.yaml`.
  It does this unconditionally: the copy is harmless when no stack is running.
- `local-down.sh` removes `<dir>/fde-temporal-oms.yaml`, so stopped OMS processes
  drop out of scraping instead of reporting `up=0`.
- `local-up.sh` exports `OTEL_RESOURCE_ATTRIBUTES=deployment.environment=local`
  for every process it starts.

#### Java tracing (`java/oms`)

- `apps-core`'s `ObservabilityConfig` is replaced by
  `com.acme.oms.observability.OmsObservabilityAutoConfiguration` in `java/oms`,
  registered as a Spring Boot auto-configuration, so every service gets it.
- It builds the SDK with `AutoConfiguredOpenTelemetrySdk`, so the standard
  `OTEL_*` variables apply exactly as they do in Python. Defaults: OTLP gRPC to
  `http://localhost:4317`, traces only (metrics and logs exporters `none`), W3C
  `tracecontext` and `baggage` propagators. `service.name` is forced to
  `spring.application.name`.
- The old OTLP metric reader and `SimpleMeterRegistry` bean are gone, so Spring
  Boot's Prometheus registry is the only Micrometer registry.
- The Temporal Spring Boot starter (1.40.0) already depends on
  `temporal-opentracing` and the OpenTelemetry OpenTracing shim. When an
  `OpenTelemetry` bean exists, its `OpenTracingAutoConfiguration` creates the shim
  tracer and registers `OpenTracingClientInterceptor` and
  `OpenTracingWorkerInterceptor` on every client and worker. The OMS
  auto-configuration runs before it. No service builds Temporal clients outside
  the starter, so no manual interceptor wiring is needed.

#### Python tracing and metrics (`python/fulfillment/src/telemetry.py`)

- Builds the `Runtime` (Prometheus metrics on `settings.metrics_bind_address`,
  default `0.0.0.0:9074`) and the OTel `TracerProvider` (OTLP gRPC exporter reading
  the standard `OTEL_*` env vars, `service.name=fulfillment-python-worker`, W3C
  propagators).
- Both `Client.connect` calls in `python/fulfillment/src/workers/` pass that
  `runtime` and `interceptors=[TracingInterceptor()]`.
- New dependencies in `python/pyproject.toml`: `opentelemetry-sdk`,
  `opentelemetry-exporter-otlp-proto-grpc`, and the `temporalio` `opentelemetry`
  extra.
- Span attributes stay at what the interceptor sets (workflow/activity types and
  IDs). LLM prompts, responses, and API keys never become span attributes.

#### In-cluster collector (`k8s/observability/`)

- **Image:** `otel/opentelemetry-collector-contrib:0.161.0`.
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
- **Exporter:** `otlp_grpc` (the `otlp` alias is deprecated in 0.161.0) to
  `${env:OBS_OTLP_ENDPOINT}`, `tls.insecure: true`, bounded
  sending queue and retry so a stopped stack does not grow memory.
- **Objects:** Namespace `temporal-oms-observability`, ServiceAccount, ClusterRole
  (`get/list/watch` on `pods`, `namespaces`, and `replicasets` for
  `k8sattributes`), ClusterRoleBinding, ConfigMap, Deployment (requests 64Mi,
  limit 256Mi), Service `otel-collector` (`4317`).
- **Overlays:** `k3d` sets `OBS_OTLP_ENDPOINT=host.k3d.internal:4317` and
  `OMS_ENVIRONMENT=k3d`; `kind` sets `host.docker.internal:4317` and
  `OMS_ENVIRONMENT=kind`.
- **Health:** `health_check` extension on `13133` for probes.

#### Workload changes

- Add `prometheus.io/scrape`, `prometheus.io/port`, `prometheus.io/path`, and
  `oms.acme.com/service` to the pod templates of every Deployment under
  `k8s/base/*/`, the WorkerDeployment templates (`k8s/base/templates/*.yaml`,
  `k8s/processing-versioned/base/temporal-worker-deployment.yaml`), and the Python
  worker Deployment.
- Remove `instrumentation.opentelemetry.io/inject-sdk` from WorkerDeployment templates.
- Point `OTEL_EXPORTER_OTLP_ENDPOINT` in the k8s ConfigMaps at the in-cluster
  collector, and remove `OTEL_SERVICE_NAME=temporal-oms`, which would otherwise
  give every Python span the same service name.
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
| `OBS_SCRAPE_TARGETS_DIR` | stack interface; read by `local-up.sh` / `local-down.sh` | `~/.local/share/observability/scrape-targets.d` |
| `OBS_OTLP_ENDPOINT` | in-cluster collector env, set per overlay | k3d `host.k3d.internal:4317`, KinD `host.docker.internal:4317` |
| `OMS_ENVIRONMENT` | in-cluster collector env, set per overlay | `k3d` / `kind` |
| `OMS_OBSERVABILITY` | `scripts/{k3d,kind}/infra-up.sh` | `on`: install the in-cluster collector. `off`: skip it |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | k8s ConfigMaps; unset locally | `http://localhost:4317` (SDK default) |
| `OTEL_RESOURCE_ATTRIBUTES` | `local-up.sh` and the workshop scripts | `deployment.environment=local` (k8s spans get it from the collector) |
| `METRICS_BIND_ADDRESS` | Python worker settings | `0.0.0.0:9074` |

## Implementation Strategy

### Phases

1. **Label contract and k8s collector (metrics).** `k8s/observability/` manifests
   and config, pod annotations, removal of the operator annotation, install from
   both `infra-up.sh` scripts, `service.name` alignment. Exit: k3d and KinD metrics
   criteria pass for Java services.
2. **Python worker metrics.** `Runtime` telemetry, setting, Deployment annotations,
   `local-up.sh` port check. Exit: `fulfillment-python-worker` series visible in k8s.
3. **Local registration.** `observability/scrape/oms-local.yaml`, registration in
   `local-up.sh` / `local-down.sh`, port-coverage check. Requires a stack that
   implements the scrape-target registration capability. Exit: local, parity, and
   no-OMS-config-in-stack criteria pass.
4. **Traces.** Move `ObservabilityConfig` to `java/oms`, Temporal interceptors in
   Java and Python, W3C propagation, OTLP endpoint and resource attributes in k8s and
   `local-up.sh`, collector `traces` pipeline. Requires a stack that implements trace
   storage. Exit: trace criteria pass in `local` and `k3d`.
5. **Validation script and docs.** `scripts/observability/check-metrics.sh`; updates
   to `docs/DEVELOPMENT.md`, `docs/GETTING_STARTED.md`, `k8s/README.md` describing
   the interface and how to point OMS at a stack; drop the stale "run a collector or
   disable OTEL" guidance.

### Critical Files / Modules

- New: `observability/scrape/oms-local.yaml`, `k8s/observability/**`,
  `scripts/observability/check-metrics.sh`, `python/fulfillment/src/telemetry.py`
- `java/apps/apps-core/.../ObservabilityConfig.java` → `java/oms/...`
- `java/pom.xml`, `java/oms/pom.xml` (tracing dependencies)
- `scripts/local-up.sh`, `scripts/local-down.sh`, `scripts/k3d/infra-up.sh`,
  `scripts/kind/infra-up.sh`, `scripts/*/infra-down.sh`
- `k8s/base/kustomization.yaml`, `k8s/configmap.yaml`, overlays
- `k8s/base/{apps,processing,fulfillment,enablements}/deployment-*.yaml`
- `k8s/base/templates/worker-deployment*.yaml`,
  `k8s/processing-versioned/base/temporal-worker-deployment.yaml`
- `java/enablements/.../DeploymentActivitiesImpl` (substitutes the template; confirm
  it preserves annotations)
- `java/enablements/enablements-workers/src/main/resources/application.yaml` (port default)
- `python/pyproject.toml`, `python/fulfillment/src/workers/*.py`,
  `python/fulfillment/src/config.py`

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
- Replay tests: interceptors do not change workflow commands. The repo has no
  history-based replay suites today; the workflow tests that do exist
  (`processing-core` `OrderTest`, Python `test_shipping_agent.py`) run with the
  interceptors registered.
- `scripts/observability/check-metrics.sh`:
  - `ports` (no stack needed): fails when a port in `scripts/local-up.sh` has no
    entry in `observability/scrape/oms-local.yaml`.
  - `targets <environment>`: queries the stack's Prometheus HTTP API
    (`OBS_PROMETHEUS_URL`, default `http://localhost:9090`) and fails when any
    expected `service` is not up, any worker has no `temporal_*` series, or any
    OMS series lacks a contract label.
  - `parity <k3d|kind>`: fails when the per-service set of `temporal_*` metric
    names differs from `local`.

### Load/Stress Testing

Not required. Cardinality check only: total active series per environment stays
within 2x of the current local-up count.

### Validation Checklist

- [ ] k3d: demo-up, run `simulate_order.sh`, check script passes, dashboards render,
      the order's trace spans all bounded contexts.
- [ ] KinD: same.
- [ ] local-up: same, with a stack running.
- [ ] No stack running: all three modes start and stay healthy.
- [ ] TWC rollout of processing-workers: build IDs transition in dashboards.
- [ ] `rg -n ':latest' k8s/observability` returns nothing.

## Risks & Mitigation

| Risk | Impact | Likelihood | Mitigation |
|---|---|---|---|
| Tracing interceptors change workflow behavior or replay | Non-determinism on existing histories | Low | The interceptors only add headers and spans. No history-based replay suite exists to prove it; replay a captured history from a running deployment before relying on this in a long-lived environment. |
| Trace context does not cross Nexus between Java and Python | Separate traces per bounded context | Medium | Verify Nexus header propagation for both SDK versions in Phase 4 (Java 1.40.0, Python 1.32.0). If unsupported, accept linked traces per context and record it as a known gap. |
| The k8s path adds an OTLP hop the local metrics path lacks, and the hop renames series | Dashboards show data for local but not k8s | Low | Both paths convert to the collector's internal model before the stack's storage exporter; the extra hop is OTLP to OTLP. The parity check catches any difference. |
| TWC does not propagate template annotations, or the build ID label key differs | Versioned workers not scraped or missing `build_id` | Low | Verify on a live rollout in Phase 1; the controller is pinned at chart 0.30.0. |
| `host.k3d.internal` / `host.docker.internal` resolution differs on Linux or Codespaces | No egress outside macOS Docker Desktop | Medium | The endpoint is an overlay setting. Document the Linux value; KinD already depends on `host.docker.internal` for Temporal. |
| Stack and OMS resolve `OBS_SCRAPE_TARGETS_DIR` differently (one overridden, the other default) | Local targets never scraped | Low | Both default to the same user-level path; the check script reports zero `job="oms"` targets explicitly and prints the directory `local-up.sh` wrote to. |
| Stale targets file left behind after a crash skips `local-down.sh` | `up=0` series for stopped OMS processes | Low | Harmless; the next `local-up.sh` overwrites it and `local-down.sh` removes it. |
| Another project registers targets on ports OMS uses | Scrapes hit the wrong process | Low | `local-up.sh` already fails on occupied ports. |
| Span exporters log errors when no stack is listening | Log noise in runs without observability | Medium | Confirm exporters never fail startup; lower the exporter loggers' level if the noise hides real errors. |
| In-cluster collector memory on the 4 GB local cluster | Pod evictions | Low | `memory_limiter`, requests/limits 64Mi/256Mi, `OMS_OBSERVABILITY=off` to skip. |

## Dependencies

### External Dependencies

- An observability stack implementing the
  [observability stack interface](#observability-stack-interface). Phase 3 needs
  scrape-target registration; Phase 4 needs trace storage.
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
- **Cloud vs local Temporal:** unaffected. Neither OMS collector path talks to
  Temporal. Temporal Cloud's own metrics endpoint is the stack's concern.

### Rollout Blockers

- Phase 3 and Phase 4 validation need a stack that implements the corresponding
  interface capabilities. OMS changes can merge before that; they are inert
  without a stack.

## Open Questions & Notes

### Resolved

- Python metrics port: `9074`.
- Python bind address: `0.0.0.0:9074`, matching how Spring binds Java management ports.
- Traces: in scope (Phase 4).
- Bundled stack for workshop attendees: not now.

### Questions for Tech Lead / Product

None open.

### Implementation Notes

- Micrometer timers publish histogram buckets only up to 30s by default, so p95
  above 30s reads as 30s on dashboards. That is an emitter-side fix (a
  `MeterFilter` raising `maximumExpectedValue`) and is out of scope here; track
  separately.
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
