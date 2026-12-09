# Poller Autoscaling: Progress

**Status:** Phases 1 to 3 complete; teaching material deferred
**Spec:** [spec.md](spec.md)

## Phases

| Phase | Status | Notes |
|---|---|---|
| 1. Policy and worker configuration | Complete | Java YAMLs verified by strict bind and `WorkerOptions` construction; Python workers verified by construction against a local dev server |
| 2. Guardrail test | Complete | `WorkerCapacityPolicyTest` (Java, 15 tests) and `test_worker_capacity_policy.py` (Python, 8 tests); unbound `nexus-service-clients` key removed from `acme.apps.yaml` |
| 3. Observability | Complete | "Worker pollers and slots" in `docs/OBSERVABILITY.md`; metric names verified against live Java and Python workers |
| Teaching material | Deferred | Not a discrete workshop; candidate topics listed in the spec |

## Open items

- Python core: two workflow polling pools observed at startup; per-pool maximum not confirmed in source.
- Python auto-enroll behavior on Cloud.
- Visibility of the sdk-java #3159 poller target.
- Cloud server build that includes temporalio/temporal#11618.
- Workers not yet observed on k3d with the declared pollers visible in metrics.

## Feedback Items

_None yet._
