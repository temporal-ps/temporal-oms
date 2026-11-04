# Observability: Metrics and Trace Egress - Progress

**Status:** Implementing (OMS side complete; end-to-end validation pending a stack that implements the interface)
**Spec:** [spec.md](spec.md)

## Spec Review

- [ ] Tech lead review
- [x] Open questions resolved (2026-11-04): Python port 9074, bind `0.0.0.0` like Java, traces in scope, no attendee stack for now

## Phases

| Phase | Status |
|---|---|
| Label contract and k8s collector (metrics) | Implemented; not yet applied to a cluster |
| Python worker metrics | Implemented |
| Local registration | Implemented; needs a stack with the file-SD drop-in |
| Traces | Implemented; needs a stack with trace storage |
| Validation script and docs | Implemented (`scripts/observability/check-metrics.sh`, `docs/OBSERVABILITY.md`) |

## Validation (2026-11-04)

- `mvn -f java/pom.xml test`: 65 tests, 0 failures (includes new `OmsObservabilityAutoConfigurationTest` and the full-context `OrderTest`).
- `uv run --project python pytest`: 48 passed (includes new `test_telemetry.py`).
- `kubectl kustomize` renders `k8s/observability/overlays/{k3d,kind}` and the existing app overlays.
- Collector config validates and starts on `otel/opentelemetry-collector-contrib:0.161.0` with no deprecation warnings.
- `check-metrics.sh ports` passes.

## Remaining

- Apply to k3d and KinD and run `check-metrics.sh targets` / `parity` against a stack.
- Confirm one order produces a single trace across Java and Python, including Nexus.
- Replay a captured workflow history with interceptors registered.

## Feedback Items

_None yet._
