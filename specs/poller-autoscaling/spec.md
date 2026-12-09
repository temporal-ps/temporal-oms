# Poller Autoscaling: Default, Bounded, Declared

## Overview

**Feature Name:** Poller autoscaling policy for OMS workers
**Status:** Implementing
**Owner:** Temporal FDE Team
**Created:** 2026-12-09
**Updated:** 2026-12-09

### Executive Summary

Every OMS worker uses poller autoscaling. The decision this spec codifies is
not *whether* to autoscale but *how to bound it*. Each in-flight poll holds an
execution slot before it knows whether a task exists, so the poller ceiling is
a claim on execution capacity. The SDK defaults (minimum 1, initial 5, maximum
100) let polling hold half of a 200-slot Java worker, and on workflow tasks,
where sticky and normal queues each get their own `[min, max]` pool, all of it.
We saw this in production as sticky and normal workflow queues starving each
other for slots.

The policy: declare autoscaling explicitly on every poll type a worker uses,
declare slot counts explicitly, set the poller maximum from the slot count so
polling can never hold more than 25% of slots, and set the floor to the SDK
initial value of 5, clamped by that maximum. Pinning a fixed poller count is
reserved for controlled measurement. The spec also defines a guardrail test
and documents how to observe the settings. Teaching material built on these
observations is deferred; this is not a discrete workshop.

---

## Goals & Success Criteria

### Primary Goals
- Every worker declares its poller behavior and slot counts in version control,
  so behavior does not depend on namespace auto-enroll.
- No poll type can hold more than 25% of its slot pool with in-flight polls.
- Operators can confirm each setting took effect, and read it under load, from
  metrics alone.

### Acceptance Criteria
- [x] Every Java worker sets `capacity.*-task-pollers-configuration.poller-behavior-autoscaling` for each poll type it uses, and no poller configuration appears outside `capacity`.
- [x] Every Java worker sets `capacity.max-concurrent-*-executors` for each poll type it uses.
- [x] Every Python worker sets `*_task_poller_behavior=PollerBehaviorAutoscaling(...)` and `max_concurrent_*` for each poll type it uses.
- [x] Every pool satisfies the bounds in [Bounding rules](#bounding-rules).
- [x] A build-time test fails when any of the previous criteria is violated.
- [x] `docs/OBSERVABILITY.md` documents how to confirm the settings and queries for poller count, slot use, polling share of slots, and sticky schedule-to-start latency.

---

## Current State (As-Is)

### What exists today?

| Service | Task queue | Poll types | Declared poller behavior | Declared slots |
|---|---|---|---|---|
| apps | `apps` | workflow, activity, Nexus | Autoscaling, but nested outside `capacity` (ignored) | none |
| processing | `processing` | workflow, activity, Nexus | none | none |
| processing | `commerce-app` (150/s limit) | activity | none | none |
| processing | `support` | workflow, activity | none | none |
| fulfillment | `fulfillment` | workflow, activity, Nexus | none | none |
| fulfillment | `fulfillment-carriers` (2/s limit) | activity | none | none |
| enablements | `enablements`, `commerce`, `payments` | workflow, activity | none | none |
| enablements | `integrations` | Nexus | none | none |
| enablements | `commerce-app` (150/s limit) | activity | none | none |
| fulfillment (Python) | `agents` | workflow, activity, Nexus | none | none |
| fulfillment (Python) | `fulfillment-shipping` (3/s limit) | activity (sync, 10 threads) | none | none (100 by default) |

SDK versions: Java 1.42.0, Python 1.38.0.

### Pain points / gaps
- **Ignored config.** The Spring starter binds poller configuration only under
  `capacity`. Spring drops unknown keys without error, so the apps setting has
  never taken effect.
- **Ambient defaults.** Undeclared workers get `SimpleMaximum(5)` on a local dev
  server and `PollerBehaviorAutoscaling(1, 100, 5)` on a Cloud namespace that
  advertises `PollerAutoscalingAutoEnroll`. The same code behaves differently
  per environment.
- **Unbounded slot claims.** Default autoscaling maximum 100 against default
  200 Java slots is 1:2 for activity and Nexus, and up to 1:1 for workflow tasks.
- **Thread and slot mismatch.** `fulfillment-shipping` runs sync activities on
  10 threads but accepts up to 100 activity slots, so tasks queue inside the
  worker holding slots.

---

## Desired State (To-Be)

### How a poll consumes capacity

```mermaid
sequenceDiagram
    participant P as Poll loop
    participant S as Slot supplier
    participant M as Matching service
    P->>S: reserveSlot()
    S-->>P: permit
    P->>M: long poll (up to 60s)
    alt task returned
        M-->>P: task + scaling decision
        Note over P,S: slot stays reserved through execution
    else empty poll
        M-->>P: empty
        P->>S: releaseSlot(neverUsed)
    end
```

The slot is reserved before the poll is issued (`AsyncPoller` in sdk-java).
The poller ceiling is therefore a ceiling on slots held by polling.

### Key Capabilities
- Autoscaling adds pollers under backlog and removes them when idle, within
  declared bounds.
- Polling can hold at most 25% of any slot pool.
- Behavior is identical on local, k3d, KinD, and Cloud because nothing is left
  to auto-enroll.

---

## Technical Approach

### Bounding rules

Apply per worker, per poll type the worker uses.

| Poll type | Slots | `maximum` | `minimum` = `initial` |
|---|---|---|---|
| Activity | declared | `floor(slots / 4)` | `min(5, maximum)` |
| Nexus | declared | `floor(slots / 4)` | `min(5, maximum)` |
| Workflow | declared | `floor(slots / 8)` | `min(5, maximum)` |

Workflow tasks divide by 8 because the sticky and normal queues each run their
own autoscaling pool with the full `[minimum, maximum]` range, and both reserve
from the same workflow slot supplier. Two pools at `slots / 8` hold at most
`slots / 4`.

Slot defaults stay at the SDK values (Java 200, Python 100) unless the worker
has a reason to differ. The value is declared anyway so the ratio is visible
and testable.

A Python worker that runs sync activities sets activity slots equal to its
`activity_executor` threads. Each sync activity runs on its own thread, so equal
counts mean the worker claims only tasks it can start at once. A blocking
dependency gets its own sync worker and task queue for this reason:
`fulfillment-shipping` and `fulfillment-location-events` each run 10 slots on
10 threads.

Resulting values:

| SDK | Slots | Workflow max | Activity / Nexus max | min = initial |
|---|---|---|---|---|
| Java | 200 | 25 | 50 | 5 |
| Python | 100 | 12 | 25 | 5 |
| Python `fulfillment-shipping` | 10 | n/a | 2 | 2 |
| Python `fulfillment-location-events` | 10 | n/a | 2 | 2 |

### When to change the bounds

| Workload | Change | Why |
|---|---|---|
| Bursty, or latency-sensitive dispatch | Raise `initial` and `minimum` | Scale-up is +1 per poll round trip; a higher start skips the ramp. Idle decay still applies. |
| Nexus on partitioned queues | Raise `minimum` | Nexus tasks do not backlog, and the add/dispatch ratio signal is skipped on non-root partitions, so scale-up is weak. |
| Small slot pool | Lower `minimum` (the clamp does this) | Every floor poller holds a slot continuously. |
| Task queue rate limit | None | Since temporalio/temporal#11618 the server returns no scaling decision while rate limiting is active. The slot ceiling bounds any residual noise on older servers. |

### Pinning

Pinning (`minimum == initial == maximum`) is reserved for controlled
measurement: benchmarks, load tests, and labs that must hold poller count
constant to isolate another variable. It is not a production recommendation for
any workload in this repository. When used in Java, pin with
`PollerBehaviorAutoscaling(n, n, n)`, not `SimpleMaximum(n)`, to keep the async
poller that does not block a thread per poll.

### Design Decisions

| Decision | Rationale | Alternative Considered |
|---|---|---|
| Autoscaling on every poll type | Matches the Cloud default; adapts to variable load; decays to the floor when idle and releases slots | `SimpleMaximum(N)`: holds N slots continuously and a thread per poll in Java |
| Declare behavior explicitly | Removes per-environment divergence from auto-enroll | Rely on auto-enroll: differs between local dev server and Cloud |
| `maximum` from slots, 1:4 | Bounds slots held by polling to 25%. Throughput rarely needs more: pollers needed ≈ dispatch rate × poll round trip, slots needed ≈ dispatch rate × task duration | SDK default 100: allows 50% or more |
| Workflow uses slots / 8 | Sticky and normal are two pools on one slot supplier | slots / 4 per pool: allows 50% |
| `minimum = initial = 5` | SDK initial value; shortens the ramp at a small fixed cost (5 of 200 slots per pool) | SDK minimum 1: slower first ramp after idle |
| No rate-limit-derived cap | Server holds the target while limited (#11618); the slot cap already bounds the worst case | `maximum = 2 × limit × RTT`: adds an RTT assumption for little benefit |
| No pinning outside measurement | Every case considered is better served by adjusting bounds | Pin rate-limited and Nexus queues: loses adaptation, no measured benefit |

### Configuration / Deployment

Java (Spring Boot starter). All poller and slot settings live under `capacity`:

```yaml
- task-queue: processing
  capacity:
    max-concurrent-workflow-task-executors: 200
    max-concurrent-activity-executors: 200
    max-concurrent-nexus-task-executors: 200
    workflow-task-pollers-configuration:
      poller-behavior-autoscaling:
        min-concurrent-task-pollers: 5
        initial-concurrent-task-pollers: 5
        max-concurrent-task-pollers: 25
    activity-task-pollers-configuration:
      poller-behavior-autoscaling:
        min-concurrent-task-pollers: 5
        initial-concurrent-task-pollers: 5
        max-concurrent-task-pollers: 50
    nexus-task-pollers-configuration:
      poller-behavior-autoscaling:
        min-concurrent-task-pollers: 5
        initial-concurrent-task-pollers: 5
        max-concurrent-task-pollers: 50
```

Python:

```python
Worker(
    ...,
    max_concurrent_workflow_tasks=100,
    workflow_task_poller_behavior=PollerBehaviorAutoscaling(minimum=5, initial=5, maximum=12),
)
```

---

## Implementation Strategy

### Phases

**Phase 1: Policy and worker configuration**
- This spec.
- Apply the bounding rules to every Java worker YAML (versioned and
  unversioned) and both Python workers.
- Move the apps poller configuration under `capacity`.
- Set `fulfillment-shipping` activity slots to match its 10-thread executor.

**Phase 2: Guardrail test**
- `java/oms/src/test/java/com/acme/oms/workers/WorkerCapacityPolicyTest.java`
  finds every `*-core/src/main/resources/acme.*.yaml`, binds `spring.temporal`
  with Spring's `NoUnboundElementsBindHandler`, builds each worker's
  `WorkerOptions` through the starter's `WorkerOptionsTemplate`, and fails when:
  any key under `spring.temporal` is not bound (which catches poller
  configuration outside `capacity`); a used poll type lacks declared slots,
  autoscaling, or an explicit minimum, initial, and maximum; `maximum > slots / 4`
  (activity, Nexus) or `maximum > slots / 8` (workflow); or the SDK rejects the
  bounds. `workflow-classes` keys are removed before binding because `oms`
  cannot load the workflow classes; their presence marks a worker as polling
  workflow tasks.
- `python/fulfillment/tests/test_worker_capacity_policy.py` builds every Python
  worker against a local dev server and applies the same rules to
  `Worker.config()`, plus a check that no legacy `max_concurrent_*_polls`
  setting overrides the behavior and that a worker with an activity executor has
  activity slots equal to its threads.
- Both tests include fixtures that show each rule failing.
- The unbound `spring.temporal.namespaces[0].nexus-service-clients` key was
  removed from `acme.apps.yaml`; apps-api reads Nexus endpoints from
  `oms.apps.nexus.endpoints.*`.

**Phase 3: Observability**
- "Worker pollers and slots" section in `docs/OBSERVABILITY.md`: metric names
  and labels for Java and Python, how to confirm the declared settings took
  effect, polling share of slots, sticky schedule-to-start latency, and how to
  read the combinations.
- Metric names, labels, and gauge semantics were captured from a Java 1.42.0
  and a Python 1.38.0 worker scraped against a local dev server.

**Deferred: teaching material**

Not a discrete workshop. These are candidate teaching moments to build later on
top of the observability section:

| Topic | Setup | What it shows |
|---|---|---|
| Silent config drop | Revert the apps config to its old nesting | `num_pollers` does not match the YAML, and the guardrail test catches it |
| Ramp and decay | Burst orders through `WorkerVersionEnablement` | Target climbs by +1 per round trip, then returns to `minimum` when idle |
| Ratio stress | Tight slot pool; workflow `maximum` at slots / 2 versus slots / 8 | Slots held by polls and the effect on workflow task latency, sticky queue included |
| Small slot pool | `fulfillment-shipping` with `minimum` 5 versus the clamped 2 | The floor's share of a 10-slot pool |
| Rate-limited queue | `fulfillment-carriers` under load | The target holds steady while the limit is active, on servers with temporalio/temporal#11618 |

### Critical Files / Modules

To Create:
- `specs/poller-autoscaling/PROGRESS.md` - status tracking
- `java/oms/src/test/java/com/acme/oms/workers/WorkerCapacityPolicyTest.java` - Phase 2 guardrail
- `python/fulfillment/tests/test_worker_capacity_policy.py` - Phase 2 guardrail

To Modify:
- `java/apps/apps-core/src/main/resources/acme.apps.yaml`, `acme.apps-unversioned.yaml`
- `java/processing/processing-core/src/main/resources/acme.processing.yaml`, `acme.processing-unversioned.yaml`
- `java/fulfillment/fulfillment-core/src/main/resources/acme.fulfillment.yaml`, `acme.fulfillment-unversioned.yaml`
- `java/enablements/enablements-core/src/main/resources/acme.enablements.yaml`
- `python/fulfillment/src/workers/fulfillment_worker.py`, `shipping_worker.py`
- `docs/OBSERVABILITY.md`
- `specs/README.md` - list this spec

---

## Testing Strategy

### Unit Tests
- Guardrail tests in Phase 2 cover every rule in [Bounding rules](#bounding-rules).

### Integration Tests
- Start each Java worker module and confirm `temporal_num_pollers` reports the
  declared `initial` per poll type at startup, then decays toward `minimum`
  when idle.
- Confirm the Python workers start without the executor-size warning.

### Load/Stress Testing
- Not in scope for Phase 1 to 3. The deferred ramp-and-decay and ratio-stress
  topics would double as load validation.

### Validation Checklist
- [x] `mvn -f java/pom.xml test` passes
- [x] `uv run --project python pytest` passes
- [ ] Workers start locally and on k3d with declared pollers visible in metrics
- [ ] Documentation complete

---

## Risks & Mitigation

| Risk | Impact | Likelihood | Mitigation |
|---|---|---|---|
| Lower poller ceiling (50 vs 100) limits throughput on a hot queue | Med | Low | Little's law: 50 pollers at 80ms RTT dispatch about 600 tasks/s per worker. Scale out workers before relaxing the ratio. |
| Floor of 5 per pool holds slots on idle workers | Low | High | 5 of 200 slots per pool. The clamp lowers it on small pools. |
| Python core may not split workflow polling into two pools | Low | Med | slots / 8 is conservative either way. Confirm and record under Open Questions. |
| Spring silently drops misnamed keys again | Med | Med | Phase 2 guardrail test. |
| Older servers emit noisy scaling decisions on rate-limited queues | Low | Med | Slot ceiling bounds the damage to 25%. |

---

## Dependencies

### External Dependencies
- Java SDK 1.42.0 or later: includes the sticky-aware `WorkflowPollerBalancer` (temporalio/sdk-java#3208).
- Python SDK 1.38.0.
- Temporal Server with poller scaling decisions. Rate-limit hold requires temporalio/temporal#11618, not yet in an OSS release as of v1.32.3.

### Cross-Cutting Concerns
- Worker Versioning: new build-ID pods start at `initial`; old pinned versions
  decay to `minimum` as they drain and release slots.
- Observability: depends on the metrics pipeline in `specs/observability/`.

### Rollout Blockers
- None for Phase 1.

---

## Open Questions & Notes

### Questions for Tech Lead / Product
- [ ] Does Python 1.38 (Rust core) run sticky and normal workflow polling as two autoscaling pools, as Java does? Observed: with `initial=5`, an idle Python worker reports 5 `sticky_workflow_task` and 5 `workflow_task` pollers, consistent with two pools. The maximum per pool is not yet confirmed in source.
- [ ] Does Python 1.38 auto-enroll into autoscaling on Cloud the way Java does?
- [ ] Where is the sdk-java #3159 poller target visible: UI, `temporal worker describe`, or server only?
- [ ] Which Cloud server build first includes temporalio/temporal#11618?

### Implementation Notes
- `enabled: true` alone enables autoscaling with SDK defaults; always set all three values.
- Setting a legacy `max-concurrent-*-task-pollers` together with a poller behavior for the same poll type fails at worker build time.
- Local activity slots are not tied to polling and are not declared by this policy.

---

## References & Links

- `temporal-sdk/.../internal/worker/AsyncPoller.java` (sdk-java): slot reservation before poll; one pool per poll task
- `temporal-sdk/.../internal/worker/WorkflowPollerBalancer.java` (sdk-java 1.42.0): sticky/normal admission
- `temporal-sdk/.../internal/worker/PollScaleReportHandle.java` (sdk-java): client-side scale-up gate and error handling
- `service/matching/physical_task_queue_manager.go` (temporal): `makePollerScalingDecisionImpl`
- temporalio/sdk-java#3208: Prioritize sticky workflow polls during autoscaling
- temporalio/temporal#11618: Fix poller scaling decisions for backlog tasks and rate-limited queues
- [Worker performance](https://docs.temporal.io/develop/worker-performance)
