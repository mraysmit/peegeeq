# PeeGeeQ Connection Management and HAProxy Failover — Implementation Plan

**Document revision** 2026-12-27. Verified takeover after uncertain lease release on the Jenkins host (§9.63).
2026-12-26. Verified recovery after interrupted planned stops (§9.62),
policy installation (§9.61) and standby follow (§9.60).
2026-12-25. Verified recovery after interrupted promotion and checkpoint (§9.59).
2026-12-24. Verified cluster and incarnation isolation on a shared Consul quorum (§9.58).
2026-12-24. Verified rejection of malformed Consul lease data in phase 8b (§9.57).
2026-12-24. Phase 5 complete in Jenkins build #46 (§9.56).
2026-12-23. Tested automatic recovery after Consul quorum loss (§9.55).
2026-12-21. Tested first admission, interrupted stops, supervisor loss and manual recovery after Consul quorum loss (§§9.49–9.54).
2026-12-20. Verified the stop callback after a failed lease renewal or keepalive (§9.37)
and the return to two required standbys after re-join (§9.40). Added writer supervision after explicit
takeover (§9.41) and a permanent Prometheus scrape test (§9.36).
Verified PostgreSQL parameter application (§9.42), authenticated access (§9.43), routed switchovers
(§9.44), restart admission (§9.45) and automatic initiation after release and expiry (§9.46).
Linux softdog checks and the per-class verification results are in §§9.47 and 9.48.
2026-12-17. A module run on the Jenkins host measured the test fixtures of §9.39:
`peegeeq-pg-failover`, every tag, 986 tests in 1 h 26 min with 0 failures (§9.39, "Run, 2026-12-16"). 2026-12-14. CB3 built, `on_role_change` after a re-join of a former writer (§9.37, OD-86); a
real Prometheus server scraped `/metrics` in a probe (§9.36); Jenkins build #43 ran 933 tests of the module and was
stopped by the 150-minute limit (§9.38). 2026-12-13: Defect D46 fixed in `PgCtlProcessControl` (§9.38). Status text that still
described the state of 2026-11-21 corrected (this header, the section table, §8 phase 7b.3, §8.1, the §9 map), and the
guard run of 2026-11-29 added to §9.37. 2026-11-29: PP2, PP3, and PP5 of §9.35 built (the parameters record in
`PgClusterConfiguration` and its Consul binding; the managed file; the start in recovery with the control file's
values). §9.36 (status endpoints) and §9.37 (callbacks) designed and built. 2026-11-21: PP1 of §9.35 built (`PgClusterParameters`, OD-76). On the same day the closed
sections (§2 to §4, §8.2, §9.1 to §9.27, §9.29 to §9.34) moved unchanged, with their numbers, to
[the archived closed sections](../_archived/completed-records/PEEGEEQ_PG_FAILOVER_PLAN_CLOSED_SECTIONS_TO_2026-11-21.md).
This plan now holds the contracts and gates (§5), the method (§6, §7), the phases and the evidence table (§8), the
owner decisions of 2026-11-13 (§9.28), the PostgreSQL parameters (§9.35, PP4 in §9.42), the status endpoints (§9.36), the
callbacks (§9.37), defect D46 (§9.38), the test fixtures (§9.39), synchronous coverage after re-join (§9.40)
and writer supervision (§9.41). Sections 9.42 to 9.46 cover parameters, authenticated operation,
startup, restart admission and automatic takeover. The decisions are OD-1 to OD-86.
**Corrected**: 2026-11-25, the P7 probes rerun (§9.28 status). 2026-11-28: PP1 is committed in `1c9697d9`. On
2026-11-21 at 17:55 the history was rewritten to remove co-author trailers; each commit kept its tree and dates and got
a new hash, and the old hashes resolve in no branch. Every hash in this plan is now the `master` commit with the same
tree. Jenkins consoles from before the rewrite show the old hashes; for example builds #41 and #42 checked out
`0ffaafb6`, which is `18c27376`.
**Created**: 2026-10-07 at commit `41fe8f56`
**Controls**: Task 8 of the [task register](../tasks/tasks.md). The register holds the status and the next step;
§8.1 here lists what is built and where its evidence is.
**Design**: [PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md),
design revision 2026-10-08, Patroni-style local supervision with a coordinator port and optional watchdog.

**Contract corrections, 2026-10-08:** watchdog support is optional (§5.2.1), and failover
depends on a coordinator port, not on Consul (P-38). The four design documents were aligned
with both on 2026-10-08 (§9.10). Machine-reset testing and additional host/VM access are not
prerequisites for the next implementation phase.

| Section | Content |
|---|---|
| §1 | Purpose and scope |
| §2 to §4 | Baseline gap, findings, and run evidence of 2026-10-07 to 2026-10-11 (archived) |
| §5 | Adopted design contracts and deployment gates |
| §6 | TDD method |
| §7 | Scenario coverage |
| §8 | Phases, and §8.1 what is built with its evidence |
| §9 | Map of the increment records; §9.28 owner decisions of 2026-11-13; §9.35 PostgreSQL parameters (PP4 in §9.42); §9.36 status endpoints; §9.37 callbacks; §9.38 defect D46; §9.39 test fixtures provisioned once per class, §9.40 re-join, §9.41 writer supervision, §9.42 parameters, §9.43 TLS access, §9.44 node startup, §9.45 restart admission, §9.46 automatic initiation |

---

## 1. Purpose and Scope

This plan defines the work and verification required to implement PeeGeeQ's PostgreSQL
connection, failover, and recovery design. It is for developers selecting the next phase,
reviewers assessing completion evidence, and operators selecting production dependencies.
The design documents specify the target behaviour. This plan records dated findings,
implementation order, acceptance obligations, deployment gates, and the evidence from runs.

**The outcome the work must deliver.** PeeGeeQ application instances must use a stable SQL
endpoint to reach one authorised PostgreSQL writer. A writer is a primary permitted to accept
application writes under current node-owned lease and local admission. Failover must exclude the
former writer before a replacement serves, preserve acknowledged writes under the synchronous
policy, replace unusable pool and LISTEN connections, and complete required durable catch-up.
LISTEN is the database subscription mechanism for notification channels. Its notifications
request processing; durable database state determines the work still to deliver.

The intended production topology has one primary and two synchronous standbys, redundant
HAProxy and status endpoints, and optional redundant PgBouncer poolers. Sidecars observe
writer eligibility. Per-node `peegeeq-pg-failover` supervisors will coordinate writer ownership
through a coordinator port. Consul is the first adapter. Qraft is a planned second adapter. Local lease-loss shutdown is the normal exclusion mechanism. Watchdog support
provides optional independent protection when the supervisor cannot execute shutdown.
The lease belongs to that node. Safe handover must establish old-writer exclusion.
The qualified expiry path requires no remote stop reply from an unreachable host.

**How the execution order is organised.** Manual profile B uses operator-directed transitions
through the same local supervisor, lease, admission, and configured watchdog mode as A. Automatic A
adds autonomous takeover initiation. Both modes use the same coordinator adapter. G-7 qualifies an adapter
and its safety claims incrementally alongside the supervisor implementation.
The common architecture supports Linux hosts/VMs,
Docker hosts, and Kubernetes. Deployment bindings are qualified before production support. Phase 7 first
implements production-manager commit enforcement, then bootstrap and manual transitions.
Manual transition and re-join tests precede automatic transition work.
Later phases complete operation deadlines, migration to shared pooled access, LISTEN recovery, readiness,
and endpoint failure handling. Full recovery qualification follows those integrations.

For example, a test that promotes a standby and runs a query does not finish the work for a
primary-crash scenario. Its evidence must also establish the former writer's fence, surviving
acknowledged data, replacement synchronous coverage, application connection recovery, and
required subscription catch-up. Local Docker process tests do not prove watchdog or whole-VM pause safety.
Production qualification requires real enforcement evidence for every claimed environment.
The 45-second recovery objective is a qualified workload target, not a result inferred from
configuration defaults or an earlier component test.

**How to interpret the records.** Requirement identifiers `R-` describe system obligations.
Scenario identifiers `S1` to `S59` describe acceptance cases in the system design. The plan's
`P-` entries record adopted design contracts; `G-` entries identify deployment selections and
qualification gates. `IMP-`, `TST-`, and `CFG-` entries record dated implementation, test, and
configuration findings. Read their dates and evidence before using them to scope new work.

Sections 2 to 4 retain historical assessments and run records. They do not establish the
current repository state or revised scenario coverage. A requirement table does not prove
an implementation. Completion requires the current code, configuration, and fresh logs for
the relevant scope. Record per-class executed test counts and failures. Keep dependency
failure and teardown failure visible. No old test count closes a new acceptance obligation.

**Reading guide and boundaries.** Begin with
[the system design](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md#1-purpose-and-scope) to understand
the architecture and terms. Use [the Consul design](PEEGEEQ_FAILOVER_CONSUL_DESIGN.md) and
[the sidecar guide](PEEGEEQ_PG_SIDECAR.md) for component contracts. In this plan, §5 contains
adopted decisions and deployment gates, §6 defines the test-driven implementation method,
§7 groups acceptance cases by phase, and §8 defines execution order. Section 9 records source
reads and revision history. Use Task 8 in the consolidated task register to locate assigned
work, then verify its reported state against the corresponding artifacts and run evidence.

The scope below includes connection management, database transitions, client recovery,
configuration contracts, and real-component acceptance. Application-instance federation and
routing are separate work. External side effects retain their application delivery and
idempotency contracts. This plan does not promise exactly-once processing or qualify an
unselected production deployment.

The data model and field sources of truth are in the design §1.1. Configuration is authoritative
for cluster identity and membership. The coordinator's control record stores transition intent and ownership metadata.
Each local supervisor stores action receipts, quarantine, and local execution grants. The writer's
supervisor owns the coordinator lease. Lease deadlines and watchdog health are derived, never stored
as reusable authority. The central provider and all-node generation barrier are removed. Profile authority stores confirmed and pending
durability policy intent. Counts, role, peer health, replay boundary, and readiness are computed.
Bitemporal replay reuses the existing tenant cursor and lease with the stable writer barrier.
No parallel cursor, acknowledgement ledger, or generic idempotency-result table is introduced.

In scope:

- The single endpoint, sidecar eligibility, fencing, synchronous durability, and safe re-join.
- Shared pooled access, operation deadlines, error classification, LISTEN recovery, and health.
- The existing `peegeeq-pg-failover` module, a planned supervisor per node, local process control,
  and optional independent watchdog support.
- Real-component acceptance for S1 to S59, local infrastructure, and a scenario runbook.
- Configuration loader, defaults, property contract tests, and configuration guide updates
  when proposed keys are implemented.

Out of scope:

- PeeGeeQ federation and application-instance routing in `peegeeq-service-manager`.
- Patroni as an implementation requirement.
- An implicit exactly-once guarantee for external side effects or consumer delivery.
- Treating a local Docker adapter as qualification of production watchdog enforcement.

Each revision updates this implementation plan and Task 8 from source and saved logs. Section 9
records what each revision read, changed, and ran.

Full production write recovery uses three PostgreSQL nodes with synchronous acknowledgement
coverage. A two-node pair preserves safety but cannot resume required synchronous writes
after promotion until a standby is restored. There is no automatic asynchronous downgrade.

_Sections 2 to 4 (the gap, findings, and run evidence of 2026-10-07 to 2026-10-11) were moved on 2026-11-21 to [the archived closed sections](../_archived/completed-records/PEEGEEQ_PG_FAILOVER_PLAN_CLOSED_SECTIONS_TO_2026-11-21.md), numbering unchanged._

## 5. Adopted Design Contracts and Deployment Gates

The user requested application of the review recommendations on 2026-10-07. These are the
resulting design contracts. They replace the former open-position table. They are design
decisions, not implementation completion or runtime evidence.

| ID | Adopted contract | Canonical design reference |
|---|---|---|
| P-0 | Local supervision belongs to the existing `peegeeq-pg-failover` module, one planned process per database node. It is independent of federation. | §1, §5.1 |
| P-1 | Implement Patroni's node-owned lease and local-demotion approach, with optional watchdog support, without requiring the Patroni product. | §4; plan §5.2.1 |
| P-2 | Production HAProxy checks sidecar eligibility. Protocol checks are development only. | §5.3, §9 |
| P-3 | Local self-demotion/watchdog excludes the writer before safe lease handover. Qualified expiry requires no failed-host stop acknowledgement. Voluntary release requires confirmed local stop. | §5.5 |
| P-4 | Route-only failure does not establish database failure. An active watchdog provides independent protection on writer-supervisor failure. Without it, supervisor-death exclusion is not established by the lease alone. A sidecar restart does not transfer ownership. | §5.7; plan §5.2.1 |
| P-5 | Writer ID names a database node. The lease belongs to its local supervisor. Control record, generation, and lease holder identify a writer generation. | §1.1, §5.10 |
| P-6 | Reversed by owner answer 9 (§9.28, row 9) and implemented 2026-11-15 (§9.32): rewind and rebuild are automatic under quarantine, followed by standby and WAL validation. A different system identifier and an unreadable data directory outside an interrupted re-join stay with the operator. The text before the reversal was "Rewind or rebuild is operator-controlled under quarantine, followed by standby and WAL validation." | §5.5, §5.9 |
| P-7 | HAProxy uses scheduled observations and closes sessions when configured failures mark a backend down. Admission enforcement and fencing protect safety during delay. No fixed backup preference chooses a former writer. | §5.3 |
| P-8 | Every module uses the shared pooled access path and schema contract. | §6.1, §6.3 |
| P-9 | Maximum lifetime limits reuse at idle. Active operations have independent deadlines. Read-only errors require context. | §6.4, §6.7 |
| P-10 | Classify database availability failures. Business SQL, deliberate cancellation, and local saturation are distinct outcomes. | §6.5 |
| P-11 | LISTEN reconnects indefinitely with bounded jitter, checks eligibility, re-establishes channels, and catches up. | §6.6 |
| P-12 | Readiness checks eligibility, durability, and required catch-up. Liveness remains separate. | §7 |
| P-13 | Sidecar's request deadline covers acquisition and every eligibility dependency. | §9.1 |
| P-14 | Profile D remains a connection-recovery exercise. Move production convergence assertions to role-and-authority tests. Preserve the dated red evidence. | §4, §12 |
| P-15 | Effective endpoints apply consistently to setup service and every module. LISTEN can bypass transaction pooling. | §6.2, §8 |
| P-16 | Infrastructure partitions, supervisor/VM pauses, coordination quorum, and S1 to S58 are acceptance obligations. | §10 |
| P-17 | At most one writer. Zero is permitted during recovery. | §1.1, R-1 |
| P-18 | Three-node production topology protects acknowledged commits and retains a synchronous peer after promotion. Two-node recovery waits for restored redundancy. | §5.8 |
| P-19 | Unknown mutation and commit outcomes require reconciliation. No automatic transaction retry or exactly-once claim. | §5.6, §5.8 |
| P-20 | Local supervisor serialises node effects with lease-loss shutdown and configured optional watchdog protection. Controller-side checks or session cleanup alone are insufficient. | §5.1, §5.5; plan §5.2.1 |
| P-21 | Cluster and incarnation namespace isolation protects independent deployments and coordination restoration. | §1.1, §5.7 |
| P-22 | Redundant proxies and tested stable-address transfer are production requirements. | §5.9 |
| P-23 | Replicated system identifier is cluster identity. Tests need independent node-local identity. | §12 |
| P-24 | The writer's local supervisor alone renews its lease. Standbys and remote controllers cannot retain ownership for an unreachable writer. | §5.1, §5.6 |
| P-25 | Winner acquires safe ownership with withdrawn intent, applies the configured watchdog mode, and reconciles its local effects. Local prepare/publish/activate remains recoverable. Remove central generation installation and provider-owned manual authority. | §1.1, §5.6; Consul design §4; plan §5.2.1 |
| P-26 | Generate individually quoted standby names. Every listed peer is required. Acknowledgement count is derived. | §5.8 |
| P-27 | Confirmed and pending policy intent govern repeated failover and standby re-join. A withdrawn quiescent cutover restores two-peer coverage. Pending peers are excluded. | §1.1, §5.8 |
| P-28 | Reuse tenant cursor, replay lease, short writer barrier, finite upper boundary, and one serialized scan. Delivery is stable append-ID order and at least once. | §6.6 |
| P-29 | Clients use authenticated read-only `/writer`, matching SQL node identity, and separate deadlines. Backoff resets after initialized channels and finite catch-up. | §6.2, §6.6, §9 |
| P-30 | Consul ACLs restrict access. Atomic session/revision conditions guard ownership-sensitive writes; ACLs do not impose lock ownership. | §1.1, §5.1; Consul design §3 |
| P-31 | Optional PgBouncer and its address owner receive the same redundancy and session-loss qualification as HAProxy. | §5.9, §8 |
| P-32 | Consul is the first coordinator adapter for A/B supervision. G-7 qualifies an adapter: TTL-only ownership, conditional revisions, authoritative reads, safe release, restore, and security. Qraft is a second adapter behind the same port, qualified by the same contract suite. | §5.10 |
| P-33 | Production-manager commit enforcement precedes phase 7 application-write preservation assertions. Broader module migration remains phase 11. | §5.8, §6.3 |
| P-34 | Authenticated bootstrap requires verified provisioning, initial node-owned lease, configured watchdog-mode checks, closed admission, guarded start, and confirmed initial policy. Missing history is not bootstrap permission. | §1.1, §5.11; plan §5.2.1 |
| P-35 | Native recovery requires one executed finite claim batch and its confirmed processing acknowledgements. Skipped/deferred work never establishes readiness. Delayed scheduling and final eligibility are observed. | §6.6 |
| P-36 | Same containerised local-supervisor protocol on Linux hosts/VMs, Docker hosts, and Kubernetes. Runtime enforcement is qualified per environment before support is claimed. | §5.2, §12 |
| P-37 | Watchdog modes are planned as `automatic` (default), `off`, and `required`. Only `required` refuses writer start/promotion because the watchdog is unavailable. Qualify independent exclusion before claiming supervisor-death or whole-VM pause safety. Device/reset tests are conditional qualification work, not a prerequisite for implementing local supervision. | Plan §5.2.1; S54–S58 |
| P-38 | Database failover has no hard dependency on Consul. The supervisor, the sidecar, and the elector use a coordinator port, `PgLeaseCoordinator`, with neutral terms: control record, lease, lease holder, generation, revision, and intent. Consul is one adapter, `ConsulLeaseCoordinator`. A Qraft adapter is a separate module. One adapter serves an incarnation. Every adapter passes one shared contract suite against its real service. Directed by the owner on 2026-10-08, because Qraft may be used in place of Consul. | §3 R-20, §5.4, §5.10, S59; coordinator design §3 |

### 5.1 Required Deployment Selections

Phase 7a selects the common architecture. These gates qualify its implementation and deployment.

| Gate | Required artifact before implementation or release |
|---|---|
| G-1 Local supervision and optional watchdog | Implement the same node-local PostgreSQL lifecycle on all three environments. Bind writer start/promotion to own lease, admission, and the selected watchdog mode. Docker tests qualify local shutdown and restart quarantine. Actual device/reset and whole-VM tests qualify independent protection only when claimed. Without that evidence, freeze and orphan-writer safety remain unqualified. No failed-host stop reply is required by the qualified expiry path. |
| G-2 Local admission and observations | Implement local SQL/LISTEN admission, quiescence, grants/receipts, and sidecar read-only status. Prove withdrawn intent before effects, safe lease preparation, selected watchdog-mode checks, prepare/publish/activate, revocation, local reconciliation, and late-effect exclusion. Loaded grants start closed. |
| G-3 Stable production endpoints | Use configurable stable SQL/HTTP addresses through redundant proxies; optional redundant poolers. Bind the deployed address owner/load balancer before deployment. Qualify surviving routes, address loss, active transactions, idle sessions, and LISTEN bypass. No platform-specific address choice blocks common implementation. |
| G-4 Durability enforcement | Implement and verify the production-manager owned commit boundary in 7b.1 before preservation assertions. Prove quoted policy, weaker caller settings, authenticated peers, confirmed/pending policy cutover, restored coverage, and repeated failover. Full migration remains phase 11. |
| G-5 Replay and idempotency | Qualify the existing cursor/lease/writer-barrier finite replay and native finite claim/acknowledgement contract. Cover delayed low IDs, handler failure, unknown cursor/acknowledgement commits, capacity, scheduling, and stale completions. No second progress mechanism. |
| G-6 Runtime and timing | Pin separate service/artifact versions. Measure application recovery under declared workload, deadlines, and failure cases. Defaults and historical counts do not prove an SLO. |
| G-7 Coordinator qualification | An adapter is qualified by the shared coordinator contract suite (S59) against its real service. Consul is the first adapter; its protocol slice has recorded component evidence in §8.1. Complete stopped-before-release, restore/incarnation, TLS, supervisor integration, and expiry versus old-writer exclusion alongside the remaining implementation. These are qualification obligations, not a requirement to obtain machine-reset infrastructure before coding. A Qraft adapter requires Qraft to provide the port's operations first (§5.1.1). |

No production gate is closed by a document edit. G-1/G-2/G-7 apply to B as well as A because both
use the same continuously enforced writer lease. B's only difference is operator initiation.

#### 5.1.1 Qraft Assessment and Decision Artifact

The Qraft option means the local Java project, not an unrelated public project with the same name.
The source assessment on 2026-10-07 read `../qraft/src/main/proto/distributed_state.proto` and
`DistributedStateGrpcService`. The reviewed API exposes unconditional Put/Delete requests and
Get/List read local state without a quorum-read step in those methods. It does not expose the
conditional ownership, revision, or lease fields required by the coordinator port (P-38).
These are static observations of that API, not results of a Qraft runtime or full-source audit.

The reviewed POMs target Java 27 for Qraft and Java 25 for PeeGeeQ. PeeGeeQ moved to Java 27 on
2026-11-21. Qraft's project standards
prohibit Vert.x in Qraft. If selected, use Qraft as an external service and define an asynchronous
PeeGeeQ adapter. Do not change either project's runtime standards to embed the other runtime.

G-7 must produce an operation-by-operation authority mapping and qualification evidence. Required
cases include simultaneous owners, obsolete leaders and minority partitions, ownership expiry,
stale reads, conflicting revisions, lost replies, restart/snapshot/restore, namespace isolation,
and unauthorised calls. Define how ownership generations reach local supervision and watchdog enforcement and
how sidecars observe authority. A Raft term alone is not the reference lock generation.
Retaining Consul also requires a recorded decision and its existing real-component acceptance.

No Qraft capability is marked implemented or qualified by this document. For Qraft work, read
its `docs/TESTING.md` and `docs/PROJECT_STANDARDS.md`, reuse their Maven commands in the visible
VS Code integrated terminal, and retain output through `Tee-Object`. Do not create verification
wrapper scripts. A Qraft adapter implements the coordinator port in its own module. No other
component changes when it is selected.

### 5.2 Phase 7a Architecture Selection, 2026-10-08

The canonical data model is system design §1.1. Phase 7a selects Patroni-style node-local
supervision. Linux hosts/VMs, Docker hosts, and Kubernetes are all deployment targets.
No selection of one hosting platform is required to finish this design phase.

| Selected input | Source of truth or derivable | Contract |
|---|---|---|
| Cluster/incarnation/membership/node identities | Authoritative configuration | Fixed namespace and one supervisor per node. Replica system identifier is not node identity. |
| Writer lease and intent | Authoritative coordinator metadata/value | Owned and renewed by writer's supervisor; same protocol in A/B. |
| Local receipts, quarantine, grants | Authoritative persistent node storage | No central store. On restart load grants closed and reconcile local effects. |
| Lease TTL, loop/retry/stop budgets, watchdog device/mode | Authoritative configuration | Separate local-demotion timing from optional watchdog timing. The modes and their safety limits are below. Their implementation is recorded in §8.1. |
| Lease freshness, watchdog health, roles, WAL, eligibility | Derived observations | No persisted lease expiry or watchdog-ready permission. |
| SQL/LISTEN/status/local control endpoints | Authoritative configuration; mapped test addresses derived from fixtures | Redundant stable routing; separate credentials; no platform API in takeover. |

#### 5.2.1 Common Runtime Selection

Use one PeeGeeQ supervisor per PostgreSQL node. Its entry point owns PostgreSQL process startup,
local admission, lease renewal, promotion, shutdown, and re-join. The sidecar remains read-only.
The supervisor renews ownership independently of SQL probes and slow actions. Do not let another
controller renew its lease. Do not start PostgreSQL through a second orchestrator entry point.

Use Linux local process control. Lease loss withdraws admission and stops local PostgreSQL
within the verified shutdown budget. Implement and test this path with the available Docker
workflow. It does not require a watchdog device or another Linux host/VM.

Optional watchdog support follows Patroni's modes:

| Mode | Contract |
|---|---|
| `automatic` (default) | Use the watchdog when available. Report absence or activation failure. Continue through verified lease and local-demotion checks without claiming independent watchdog protection. |
| `off` | Do not open or activate a watchdog. Retain lease-loss shutdown, guarded startup, and admission checks. |
| `required` | Refuse writer startup/promotion when the watchdog cannot be activated or its timing is unsafe. |

Mode and device configuration are authoritative. Watchdog activation and health are derived.
No persisted watchdog-ready flag grants permission after restart. Device errors remain visible.
The modes are implemented in `PgFailoverMonitor` with the `PgDeviceWatchdog` adapter (OD-5,
§8.1). The isolated Linux softdog device checks are in §9.47. Hardware reset remains unverified.
See [Patroni's watchdog documentation](https://patroni.readthedocs.io/en/latest/watchdog.html)
and [the pinned v4.1.5 mode implementation](https://github.com/patroni/patroni/blob/v4.1.5/patroni/watchdog/base.py).

Optional support does not remove old-writer exclusion from takeover. Local shutdown cannot
prove exclusion while its supervisor is dead or the whole VM is paused. Coordinator lease expiry
alone does not stop PostgreSQL. Record these cases as unqualified until independent exclusion
is demonstrated. A paused guest's own timer is not sufficient evidence. Implementing the
common runtime proceeds before this production qualification. The protocol does not call
Docker, Kubernetes, or hypervisor remote stop APIs.

Use local persistent node storage for quarantine, grants, and action receipts. The coordinator's control record owns
transition and durability intent. Do not create a separate central generation/admission service.
Local grants and admission observe current ownership and the selected watchdog-mode checks. First-start provisioning
requires verified node state; ordinary unreachable-host takeover does not require all-node replies.

#### 5.2.2 Local Acceptance Fixture Selection

Use the existing Docker/Testcontainers workflow.
Reuse [PostgreSQLTestConstants](../../peegeeq-test-support/src/main/java/dev/mars/peegeeq/test/PostgreSQLTestConstants.java)
factories/image constant and the production schema initializer.
The [streaming-replication test](../../peegeeq-db/src/test/java/dev/mars/peegeeq/db/resilience/HaProxyStreamingReplicationFailoverTest.java)
provides source patterns. Its exit-code-only readiness query and direct container construction
must not be copied. Assert real authenticated replication rows and fresh flush/replay.

7b.1 uses an isolated primary plus two physical standbys and a fixed test-only HAProxy route to
qualify the production manager's commit boundary. Weaker policy, missing peers, rollback, and
lost replies must have observable assertions. This fixture does not qualify writer admission.

7b.2 has implemented the coordinator port, the Consul adapter, local supervision and admission,
the renewal loop, the optional watchdog modes, and bootstrap scopes A and B (§8.1). Bootstrap scope B
uses a separate fresh fixture of one primary and two standbys (OD-8). 7b.3 verifies
manual takeover through the full admitted route. Persist local node storage across restarts.
Destroying a test container is teardown, not restart-inhibition proof.

Docker/Testcontainers supplies the next implementation fixtures. No machine reset or additional
host/VM access is a prerequisite. If watchdog device support is qualified later, its reset tests
need an isolated environment for the actual reset scope. Container process tests do not prove
whole-VM or independent watchdog exclusion.

#### 5.2.3 Deployment Bindings Before Production Qualification

| Target | Same runtime contract | Binding to qualify |
|---|---|---|
| Linux host/VM | Supervisor owns local PostgreSQL, lease, and admission | Process privileges, persistent storage, restart control; optional watchdog device and pause/resume exclusion if claimed |
| Docker host | Same supervisor image/entry point | Storage, process privileges, restart through supervisor; optional device access and ownership if enabled |
| Kubernetes | Same supervisor image/entry point | Storage, scheduling/failure domains, lifecycle/startup; optional node/device policy and ownership if enabled |

When watchdog support is enabled, a watchdog resetting a host affects every colocated workload. Define exclusive device ownership
and the actual reset scope. Do not assume several database containers can independently own one
host watchdog. Verify VM resume behaviour against the actual facility before support is declared.

Stable endpoints are configured addresses through redundant proxies and optional poolers. Bind
the deployed load balancer/address owner and credentials before qualification. No specific
orchestrator service is a design dependency. G-1/G-2/G-3/G-7 remain implementation/qualification
gates. Phase 7a closes architecture selection only; it does not qualify production safety.

### 5.3 Design Decisions of Phase 7b.2 (OD-1 to OD-8, all decided)

A full read of all five documents on 2026-10-08 found three points the design requires and
does not specify. Each is the owner's decision. The search covered every document in this
folder. Later scopes found five more, OD-4 to OD-8. All eight are decided below: OD-1 to OD-3
by the implementer, not reviewed by the owner; OD-4 to OD-8 by the owner.

| ID | What the design says | What is not specified | Blocked, before the decision |
|---|---|---|---|
| OD-1 Local admission mechanism | A local admission gate covers every application SQL and LISTEN path, sits between HAProxy and PostgreSQL, blocks new work when closed, and observes quiescence of existing writes (system design §5.1, §5.2) | What the gate is. The documents name no mechanism: not `pg_hba.conf` management, not a local proxy, not a listen-address or firewall control. `pg_hba` appears twice in the set, both times about the sidecar role | §8.2 item 5 |
| OD-2 Local process control | The supervisor owns PostgreSQL start, stop, promotion, and rewind admission through local process control, and no second entry point can start a writable PostgreSQL (system design §5.1; coordinator design §2) | The commands used, the container entry point, and how the supervisor and PostgreSQL share a container or host | §8.2 item 4 |
| OD-3 Node-local storage | Grants, action receipts, and quarantine are durable node-local supervisor storage, with the fields in system design §1.1 | Location, format, and durability mechanism | §8.2 item 3 |

**OD-3 decided for implementation, 2026-10-08.** The owner instructed that all §8.2 steps
proceed without stopping. The implementer chose the mechanism; the owner has not reviewed it and
can reverse it. The choice is confined to `PgLocalStateStore`.

- Location: one existing directory on the node's persistent storage, given to the supervisor as
  configuration. The store does not create it. One supervisor process writes it.
- Format: one JSON file per record. `grant.json`, `quarantine.json`, and
  `receipts/<generation>+<operationId>+<action>+<targetNodeId>.json`. Unknown fields, unknown
  enum values, a record for another node, and a receipt whose content differs from its file
  name are rejected.
- Durability: write a temporary file opened for synchronous writes, flush, close, then replace
  the record by an atomic move. The parent directory is not synced; Vert.x offers no call for it.
- Nothing is cached. Every operation reads the files. Operations run one at a time in
  submission order.

**OD-2 decided for implementation, 2026-10-08.** Same basis as OD-3: the implementer's choice
under the owner's instruction to proceed, not reviewed by the owner, reversible. The choice is
confined to `PgCtlProcessControl` and `LocalCommandRunner`, behind the `PgProcessControl` port.

- Commands: PostgreSQL's own `pg_ctl status`, `start`, and `stop`, run as child processes of the
  supervisor against the local data directory. A configured command prefix runs them as the
  PostgreSQL operating-system user. `touch` and `rm` manage the inhibitor file.
- Co-location: the supervisor and PostgreSQL share one host or container. The container entry
  point is the supervisor. The image entry point does not start PostgreSQL.
- Start inhibitor: `standby.signal` in the data directory. While it exists, a start by any entry
  point comes up in recovery and accepts no writes. `stop` creates it before stopping. Only the
  guarded primary start removes it. An experiment against `postgres:15.13-alpine3.20` on
  2026-10-08 showed: `pg_ctl status` exits 0 when running and 3 when stopped; a fast stop ends
  an existing session; with the file present a direct `pg_ctl start` gives
  `pg_is_in_recovery() = t` and rejects `CREATE TABLE`; `pg_ctl promote` removes the file.
- Stop: fast stop for half the remaining budget, then immediate stop for the rest. The exit code
  of the stop command is not the evidence; the following `pg_ctl status` observation is.
- Not decided: promotion, rewind, and rebuild commands. They belong to 7b.3.

**OD-1 decided for implementation, 2026-10-08.** Same basis as OD-3 and OD-2: the implementer's
choice under the owner's instruction to proceed, not reviewed by the owner, reversible. This
entry was written on 2026-10-09 from the source and from the message of commit `eb42d42e`. The
choice is confined to `PgHbaAdmissionGate`, behind the `PgAdmissionGate` port.

- Mechanism: PostgreSQL host-based authentication. The deployment provisions two files. One
  admits application connections and one rejects them. Both keep the local socket for the
  supervisor and keep the replication rules. The gate copies one of them over `pg_hba.conf`,
  compares the result with the source, and runs `pg_ctl reload`.
- Reload evidence: the value of `pg_conf_load_time()` changes, and `pg_hba_file_rules` then has
  no row with an error.
- Close: installs the closed file and reloads. A reload blocks new connections only, so the gate
  also ends every client backend that has a client address and polls `pg_stat_activity` until
  none remains. All of it runs inside one budget. With PostgreSQL stopped, the gate installs the
  closed file for the next start and does nothing else.
- Open: requires PostgreSQL to be running. Installs the open file and reloads.
- Scope: connections over the network. A connection through the local socket is not gated.
- The gate is not the takeover fence. Writer exclusion is the local stop.
- Not decided: the content of the two files for a deployment, and how they are provisioned.

**OD-4 decided by the owner, 2026-10-21: ownership operations queue.** Before this decision
`PgPrimaryElector` refused `renew`, `update`, and `release` while another of them was in flight.
With a renewal timer, a tick during an update was refused, and `PgFailoverMonitor.renew()`
demoted the writer on that refusal; an update during a renewal was refused as well. The owner
chose queueing over a separate busy signal and over pausing the timer around updates.

- `renew`, `update`, and `release` run one at a time in arrival order. A waiting operation is
  checked against the ownership state when it starts, not when it arrives.
- The request deadline and the freshness deadline of a waiting renewal are measured from the
  start of its request. A reply after either deadline is still rejected.
- An operation queued behind one that failed meets the retired state and is refused.
- Acquisitions keep their refusal rule: they are the first operation of an instance.

**OD-5 decided by the owner, 2026-10-21: watchdog device mechanism and its verification.**
Linux sets a watchdog timeout with an `ioctl`, which plain Java cannot call. The owner chose a
plain-Java adapter over Java FFM `ioctl` calls and over a port without a device adapter, and chose
to defer real-device tests to a Linux host.

- `PgDeviceWatchdog` opens the device to arm it, writes one byte other than `V` per keepalive,
  and writes `V` before closing to disarm it (magic close). It never sets the timeout. The
  deployment sets it.
- Before opening the device the adapter reads the actual timeout from the device's sysfs
  `timeout` file. A device whose timeout cannot be read is never armed.
- The monitor accepts the timeout only when it is at most half the lease TTL, longer than one
  loop-and-retry cycle, and longer than the stop budget. Otherwise it disarms the watchdog and
  treats it as unavailable.
- Device activation, keepalive, magic close, `nowayout` behaviour, and the timeout check
  ran on 2026-12-20 in Linux guests with `softdog soft_noboot=1` (§9.47). The development
  machine's Docker kernel (WSL2 6.18) builds softdog as a module that is not loaded, and has no
  `/dev/watchdog` (`logs/probe-docker-watchdog-20261021.log`).

**OD-6, OD-7, OD-8 decided by the owner, 2026-10-21: first-start bootstrap.** System design
§5.11 does not define the form of provisioning evidence, how the initial writer learns the state
of the other members, or where policy installation is built.

- OD-6 Evidence: a request file, `bootstrap-request.json`, in the supervisor's state directory.
  Filesystem permissions are its only authentication. It has exactly the fields `clusterId`,
  `incarnation`, `memberNodeIds`, `initialWriterNodeId`, `operationId`, and
  `requiredStandbyNodeIds`, and each must match the node's configuration. The owner chose this
  over a signed request and over a caller-authenticated value. The file relies on local permissions.
  The operator must also present a client certificate to issue the bootstrap command (§9.44).
- OD-7 All-node evidence was deferred in October. The initial writer now checks every peer (§9.49).
- OD-8 Scope: two scopes. Scope A: request verification, refusal against local and coordinator
  history, the conditional initial intent, the renewal loop, the bootstrap receipt, and the
  guarded primary start with admission closed. Scope B: standby provisioning, the replication
  check and policy installer, revision-1 confirmation, and prepare/publish/activate, on a
  primary-plus-two-standby fixture shared with 7b.3.

**OD-9 to OD-12 decided by the owner, 2026-10-22: bootstrap scope B.** System design §5.8 and
§5.11 require a guarded policy installation, provisioned standbys, and replication identity
bound to authenticated configured nodes. They do not name the mechanisms.

- OD-9 Policy installation: `ALTER SYSTEM SET synchronous_standby_names` through the local
  socket, then `pg_ctl reload`. The reload is confirmed when `pg_conf_load_time()` changes. The
  setting in effect must then equal the generated value, and every required standby must report
  quorum synchronous state. The setting persists in `postgresql.auto.conf`. The owner chose this
  over a managed include file.
- OD-10 Standby data: the deployment provisions each standby's data directory by base backup with
  `standby.signal` before bootstrap. Scope B starts and validates standbys; it takes no base
  backup. A supervisor base-backup action stays with rebuild and re-join (7b.3).
- OD-11 Peer identity: each standby authenticates with its own replication role. A peer is bound
  to its node when `pg_stat_replication.usename` is that node's role and `application_name` equals
  the node identity. The implementer chose, and the owner can reverse, that the role name equals
  the node identity, so the mapping is derived from membership and not stored.
- OD-12 Production-manager write: included in scope B. `peegeeq-db` becomes a test-scope
  dependency of `peegeeq-pg-failover`. The write goes directly to the writer node, not through
  HAProxy, because the sidecar is still role-only.

Defaults applied without a separate decision, because each follows an existing pattern or
decision: SQL runs through `psql` on the local socket through `LocalCommandRunner`, as in
`PgHbaAdmissionGate`. Each standby is started by its own supervisor. First startup checks remote
status (§9.49). The writer uses `pg_stat_replication` to verify replication coverage.

## 6. TDD method

Every phase that changes Java follows these steps in order.

1. **Pre-work.** Complete the six mandatory steps in `AGENTS.md`. Read the coding principles
   and testing antipattern standard in full. Read every file the phase will
   modify, in full. Read the existing tests in the same module. Search each file for the banned
   patterns and record the count.
2. **Failure modes.** List the failure modes of each dependency the new code calls: a failed
   Future, a thrown exception, a null, a timeout, a connection that stays open and silent.
3. **Red.** Write one failing test per failure mode, and one for the normal path. Each test uses
   real containers. The test follows the pattern of the nearest existing test in the module.
4. **Prove red.** Rebuild with `mvn clean install -DskipTests -pl :<module> -am` through
   `Tee-Object`. Run the single test class with its profile. Read the saved log. Record the
   per-class `Tests run:` line and the failure message. A test that passes at this step is
   recorded as existing coverage, and no production change is made for it.
5. **Green.** Make the smallest production change that passes the test.
6. **Prove green.** Rebuild. Run the new class and the existing classes for the changed code.
   Record every per-class `Tests run:` line. `Tests run: 0` is a failure.
7. **Standards check.** Validate the changed files against
   `PEEGEEQ_TESTING_STANDARDS_ANTIPATTERNS.md`. Run the guard tests in `peegeeq-test-support`.
8. **Record.** Update Task 8 in the register with the counts. Update §8.1 of this plan.
   Preserve the dated §2 to §4 baseline.
   Report, and state what was not checked.

The test rules are in §12 of the design: identify the node, wait on an observable with a
deadline, assert the failure type, no mocks. In addition: one subject per test class, and every
endpoint is read from the live container.

---

## 7. Acceptance Coverage Obligations

The design §10 defines S1 to S59. No current runtime coverage audit was run in this documentation phase.
The historical seven-class baseline in §4 concerns the earlier design. Do not mark any revised
contract met from those counts.

| Scenario group | Implementation phase | Required evidence |
|---|---|---|
| S2 to S5, S6, S31, S32, S35 | 7: manual profile and re-join | Role, node identity, fencing, quarantine, data continuity, and replacement synchronous policy |
| S13, S25, S38, S40 | 7: durability | Acknowledged-write preservation, unknown commit outcomes, blocked writes without a synchronous peer, and target rejection |
| S1, S15 to S24, S30, S33, S34, S36, S37, S39 | 8: automatic authority and local supervision | Real control and node effects, generations, reconciliation, restart inhibition, and partition safety |
| S9, S14, S26 | 9 and 13: deadlines and connection failures | Specific failures, operation deadlines, connection discard, and observed cleanup |
| S7, S8, S27 | 10: LISTEN and durable replay | Unlimited reconnect, eligibility, acknowledged channels, stable append-ID catch-up after the writer barrier, and delivery identity |
| S11 | 11: shared pooled path and PgBouncer | Every module's configured schema and separate LISTEN endpoint |
| S12 | 12: readiness | Eligibility, durability, catch-up, specific failing checks, and recovery |
| S10, S28, S29 | 13: endpoint recovery | Redundant proxies, stable-address transfer, session recovery, and differing proxy observations |
| S41, S42 | 7b and 8a to 8c: local admission | Own lease, selected watchdog-mode checks, withdrawn intent, local reconciliation, interrupted publication/activation/revocation, and lease loss during in-flight node effects |
| S43, S44 | 7b and 8c: policy lifecycle | Loaded quoted syntax, effective policy, rebuilt-peer exclusion, restored two-peer coverage, and repeated failover |
| S45, S46, S47, S50 | 10 and 12: client recovery | Bounded retry, authenticated writer status, SQL identity matching, writer barrier, lease ownership, uncertain cursor commit, and finite readiness |
| S48 | 13: pooler and address recovery | Both pool modes, complete surviving paths, interrupted transactions, and LISTEN bypass |
| S49 | 8b: Consul conditions and credentials | Atomic rejection, unauthorised access, retained policy history, lost replies, and guarded release |
| S51 | 7b.2 and 8b/8c: first-start bootstrap | Verified stopped or standby-only provisioning, conditional initial intent, guarded starts, confirmed first policy, every interruption, and refusal against existing or ambiguous history |
| S52 | 10 and 12: native recovery | Executed bounded claim, capacity waiting, confirmed processing acknowledgements, delayed scheduling, continuous arrivals, uncertain outcomes, and no readiness from skipped or retired work |
| S53 | 7b.1 and 7b.3: application commit enforcement | Production manager rejects weaker durability outcomes before transition assertions; lost commit replies and acknowledged data are verified through eligible promotion |
| S54 to S58 | Local fault cases in 7b.2/7b.3 and 8c/8d; independent exclusion at production qualification | Supervisor death and starvation, VM pause/resume, delayed renewal/keepalive, route-only failure, and safe takeover without failed-host remote acknowledgement. Device/reset cases apply to optional watchdog qualification. Unqualified cases remain open; they do not block local-supervisor implementation. |
| S59 | 7b.2: coordinator port | One contract suite run against each adapter's real service. The suite is `PgLeaseCoordinatorContract`; its Consul binding is `ConsulLeaseCoordinatorIntegrationTest`. It includes acquisition after release and guarded release. |

Each dependency needs separate failed-Future, throw, null or malformed, timeout, lost-response,
and stale-completion cases where its interface admits that mode. Add class and method mappings
only after reading the relevant module's tests. Record fresh per-class counts and logs after
each implementation phase. A requirements table is not test evidence.

## 8. Phases

One phase at a time. Each Java or Maven phase rebuilds its affected reactor slice before
targeted verification. Report exact per-class counts and unverified paths. No phase advances
on zero executed tests or swallowed teardown failure.

| Phase | Work and completion condition |
|---|---|
| 1 to 4 | Earlier document review and baseline. Dated records remain in §4 and §9. They do not establish revised acceptance. |
| 5 | Complete 2026-12-24. Jenkins #46 ran the full suite from `beginning` on `97345f0c`. All six profile D cases passed with repair `9e7f12b0`. Both UI modules passed Vitest and Playwright (§9.56). |
| 6 | Completed earlier document alignment. The optional-watchdog correction superseded its mandatory wording. The companion designs were aligned on 2026-10-08 (§9.10). No Java or Maven change in this reconciliation. |
| 7a | Architecture selection complete. One local supervisor, node-owned Consul lease, optional watchdog modes, local admission, persistent node storage, and configurable redundant endpoints. Same protocol on Linux hosts/VMs, Docker hosts, and Kubernetes. G-1 to G-7 remain qualification gates. |
| 7b.1 | Complete: production-manager owned commit-policy enforcement and bounded failure observation. Recorded evidence in §8.1. Broad caller migration remains phase 11. |
| 7b.2 | The coordinator port, the Consul adapter, acquisition after release, guarded release, the watchdog timing correction, local persistent contracts, supervisor-owned start and lease-loss shutdown, local admission, and the renewal loop with queued ownership operations are implemented and tested (§8.1, §9.11, §9.12). Optional watchdog modes are implemented with no-device tests (§9.13). Bootstrap scope A is implemented and tested (§9.14). Scope B increment B1, the durability boundary, is implemented and tested (§9.15). Scope B increment B2 is implemented and tested (§9.16 to §9.19, complete 2026-10-25). The Linux softdog run passed in isolated guests (§9.47). Complete G-7 incrementally. Machine-reset qualification is not an implementation prerequisite. |
| 7b.3 | Manual takeover and re-join through HAProxy tested 2026-12-20. See §8.1 and §§9.40–9.44 for policy restoration, supervision, PP4, authenticated access and node startup. Restart coverage and two-node unavailability passed (§9.45). Interrupted effects remain open. |
| 8a | Opt-in standby polling and automatic takeover tested on the Jenkins host (§9.46). Two supervisors contested one revision through a Consul quorum. The writer isolation test covered demotion before expiry. Failed activation closed the grant. Interrupted release left the writer stopped until expiry. See §9.53 for process death during service and revocation with the watchdog off. |
| 8b | Verified peer checks, bootstrap recovery, supervisor loss with the watchdog off, loss of one Consul follower, and manual and automatic recovery after quorum loss (§§9.49–9.55). Verified malformed Consul lease data, namespace isolation and recovery after interrupted promotion, checkpoint, standby follow, policy installation, planned stops and uncertain lease release (§§9.57–9.63). Verify other interrupted effects, restored history, other invalid records and independent sidecar loss. |
| 8c | Verify automatic infrastructure failover: host loss, asymmetric partition, supervisor death, pauses/resume, delayed ownership/keepalive, in-flight effects, and unreachable-host takeover. No remote stop receipt requirement. |
| 8d | Verify automatic database transition safety with three PostgreSQL nodes, Consul quorum, supervisors, selected watchdog mode, proxies, and confirmed policies. Use the production-manager commit path. Full application timing waits for phases 10 to 14. Qualify independent protection separately before claiming supervisor-death or whole-VM pause safety. |
| 9 | Complete operation and statement deadlines, millisecond precision, lifetime at idle, context-aware discard, and observed cleanup. Retain the verified phase 7 commit boundary and its required bounded failure observation. Add loader, defaults, property-contract, and guide changes for proposed keys. |
| 10 | Implement authenticated `/writer` observation, SQL node identity, separate LISTEN deadlines, initialized-success backoff reset, and shutdown. Reuse the stable writer-barrier replay and lease contract. Implement finite native recovery with executed/skipped/deferred distinctions, capacity waiting, confirmed acknowledgements, and delayed wake-ups. Verify continuous arrivals, uncertain mutations, and retired completions. No second progress mechanism. |
| 11 | Move each remaining module to the verified shared pooled access and classified availability breakers. Preserve phase 7 commit enforcement; do not first introduce it here. Verify schemas through PgBouncer transaction mode. One module per sub-phase. |
| 12 | Implement readiness for writer eligibility, durability, and required catch-up. Keep workload conditions separate from database availability. |
| 13 | Complete frozen-node, in-flight operation, redundant HAProxy/PgBouncer, SQL/HTTP address ownership, and differing-observation scenarios. Qualify the selected G-3 topology and remaining fault cases. |
| 14 | Build target stacks and runbook. Execute every scenario, including policy cutover/repeated failover, controlled membership/profile change, and restored coordination. Measure the recovery objective under specified backlog, handler latency, retry state, and deployed deadlines. Save platform-specific evidence. |
| 15 | Reassess every historical finding against code and fresh logs. Complete G-1 to G-7. Update task register and external documentation links. Close only when all revised requirements and S1 to S59 have matching evidence. |

Phase 7b.1 is a commit-enforcement component test. Use an isolated real synchronous fixture
with a fixed test-only proxy route to its known primary. It verifies the production manager
before the local admission integration is implemented; it does not qualify profile A or B routing.
Bootstrap tests use separate newly provisioned fixtures. Phases 7b.2/7b.3 and 8 repeat application
write evidence through the full admitted stable endpoint. No component fixture closes an
admission, fencing, or whole-application recovery obligation.

The full production recovery objective is 45 seconds for the qualified three-node workload and
fault case. The deadline defaults do not prove it. Two-node synchronous promotion has no committed-write recovery target until a standby
is restored. Do not admit a replacement where the selected fault case lacks established
old-writer exclusion. Optional watchdog mode alone is not exclusion evidence.

This reconciliation records completed implementation slices. It does not close any new
runtime or production qualification obligation. Task 8 carries the same status and next scope.

### 8.1 Current Implementation and Recorded Evidence, 2026-10-08 to 2026-12-27

Source inventory and saved logs were checked for the 2026-10-08 reconciliation. The runs dated
2026-10-08 are recorded runs, not new test executions. The runs dated 2026-10-09 were executed
for that day's revision. The rows dated 2026-10-21 and 2026-10-22 have their runs in §9.12 to
§9.15. The rows dated 2026-10-24 to 2026-11-18 have their runs in §9.16 to §9.34. The rows dated 2026-11-21 to
2026-12-13 have their runs in §9.35 to §9.38. The 2026-12-20 runs are in §9.37 and §9.40. None is a release gate.

| Slice | State | Artifact and limit |
|---|---|---|
| 5 full regression | Complete | Jenkins #46 passed 5,603 Java and 1,645 UI tests in one run. Profile D checks connection recovery. Production failover qualification remains open (§9.56). |
| 8b Consul lease validation | Tested locally | All 72 cases in `ConsulLeaseCoordinatorIntegrationTest` passed on rerun. The first run had one timeout (§9.57). |
| 8b namespace isolation (S37) | Tested locally | Two cases in `PgNamespaceIsolationIntegrationTest` passed with separate Consul node identities and scoped tokens. Coordinator restore (S36) remains open (§9.58). |
| 8b interrupted promotion and checkpoint (S22, S24) | Tested on the Jenkins host | The monitor reconciled unknown results under the same lease. A restarted supervisor preserved earlier receipts across ten takeover interruptions. Windows runs had command timeouts (§9.59). |
| 8b interrupted standby follow | Tested locally | Both retries completed the same receipt and confirmed streaming with admission closed. All ten cases passed on rerun after one command timeout (§9.60). |
| 8b interrupted policy installation | Tested locally | All three retries completed the original receipt. Both standbys reported quorum and the writer refused application connections (§9.61). |
| 8b interrupted planned stop | Tested locally | After a failed command or a lost stop reply, local demotion confirmed the stop and completed the original receipt. The grant stayed closed and the node remained quarantined (§9.62). |
| 8b uncertain lease release | Tested on the Jenkins host | The successor acquired after expiry or confirmed release. A retry by the retired writer left the successor's record unchanged (§9.63). |
| 7a architecture | Complete | Dedicated local-supervisor architecture. The mandatory-watchdog decision is superseded by §5.2.1. No deployment qualification follows from this status. |
| 7b.1 managed commit boundary | Complete | `PgConnectionManager` owns begin/commit/rollback and observed close, restores transaction-local `synchronous_commit=on`, checks caller-completed transactions, and reports uncertain commits through `PgCommitOutcomeUnknownException`. The fixture uses HAProxy, a primary, and two physical synchronous standbys. Direct-pool callers and post-promotion durability remain unqualified. |
| 7b.2 coordinator port (P-38, S59) | Implemented and component-tested, 2026-10-08 | `PgLeaseCoordinator` is the port with seven operations. `PgControlRecord` carries `controlName`, `generation`, `revision`, `leaseHolder`, and `intent`. `PgPrimaryElector(PgNodeConfig, PgLeaseCoordinator)` holds intent validation, the freshness deadline, retirement, late-reply rejection, and one ownership operation at a time (queued since OD-4); it makes no product call. `ConsulLeaseCoordinator` in package `dev.mars.peegeeq.failover.consul` holds every Consul HTTP call and the Consul TTL range check. A search of `peegeeq-pg-failover/src` outside `consul/` for `/v1/`, `X-Consul`, `session`, `LockIndex`, `ModifyIndex`, and `consul` returns no match. |
| 7b.2 acquisition after release, and guarded release | Implemented and component-tested, 2026-10-08 | Acquisition after release is one Consul transaction: `check-index`, `lock` with a new session, `get`. Release is one transaction: `check-session`, `check-index`, `unlock` with the value resent, `get`. The elector requires withdrawn intent that names this node, names the released writer as previous writer, and carries both policies unchanged. Release retires the elector whatever the outcome. Release does not require local freshness; the coordinator's conditions guard it. |
| 7b.2 policy validation | Corrected, 2026-10-08 | The earlier elector rejected any policy that named the writer. A takeover intent must carry the former writer's policy, which names the new writer. The rule is now: a policy this node introduces never names the writer; a policy carried unchanged from the prior record may; a `SERVING` confirmed policy never names the writer. |
| 7b.2 timing and watchdog configuration | Corrected and tested, 2026-10-08 | `PgWatchdogMode` is `AUTOMATIC`, `OFF`, or `REQUIRED`. `PgNodeConfig` applies the lease rule in every mode: `loop + 2 × retry <= TTL` and `loop + retry + stop < TTL`. Only `REQUIRED` rejects a configuration without watchdog slack (`loop + retry < TTL/2` and `stop < TTL/2`). `ownershipBudget()` is derived: `TTL − stop` in `OFF` or when watchdog timing is not usable; otherwise the smaller of that and `TTL − TTL/2`. The elector's freshness deadline uses it. The watchdog device adapter was added on 2026-10-21 (watchdog modes row). |
| 7b.2 local persistent contracts | Implemented and tested, 2026-10-08 | `PgLocalStateStore` with `PgWriterGrant` (mode, generation, operation, policy revision, node, state), `PgQuarantine`, and `PgActionReceipt` (generation, operation, action, target node, immutable parameters, result, effect). A grant loaded at open is closed durably before the store is returned. Quarantine blocks preparation and activation and survives restart. A receipt begun twice with equal parameters is one receipt; changed parameters are rejected; a final result is never replaced. `PgLocalStateStoreTest` runs 29 tests against a real directory: `logs/phase7b2-local-state-core-20261008.log`; guards 14: `logs/phase7b2-local-state-guards-20261008.log`. `PgFailoverMonitor` and `PgBootstrap` use the store. |
| 7b.2 supervisor-owned start and local shutdown | Implemented and tested, 2026-10-08 | `PgProcessControl` port; `PgCtlProcessControl` adapter; `LocalCommandRunner`. `PgFailoverMonitor` has `startStandby`, `startPrimary(held)`, `renew`, and `demote`. Primary start is refused without fresh ownership or under quarantine, runs with admission closed, and records a `start-primary` receipt. A failed renewal retires ownership, closes the grant, stops PostgreSQL within the stop budget, and records a `stop-writer` receipt. An unconfirmed stop fails the demotion, quarantines the node, and records the receipt as `UNKNOWN`. Local effects run one at a time; renewal does not queue behind them. Tests use a real PostgreSQL whose container entry point does not start it, a real Consul server, and a real state directory. The loop timer that calls `renew` was added on 2026-10-21 (renewal loop row). Promotion was added by 7b.3 increment P1 on 2026-10-26 (P1 row). |
| 7b.2 local admission (OD-1) | Implemented 2026-10-08, compiled and tested 2026-10-09 | `PgAdmissionGate` port; `PgHbaAdmissionGate` adapter (§5.3). `PgFailoverMonitor` has `prepareWriter`, `activateWriter`, and `revokeWriter`; `PgPrimaryElector` has `holds`. Standby start and primary start close the gate first. Preparation requires fresh ownership and a confirmed policy. Activation requires fresh ownership of `SERVING` intent and the matching prepared grant; if the gate does not open, admission is revoked and the call fails. Revocation closes the grant and the gate and leaves PostgreSQL running. Commit `eb42d42e` contained this code before it had been compiled. `PgHbaAdmissionGateIntegrationTest` (6 tests) covers the gate's failure modes: an active file that does not hold the installed rules, a `pg_ctl status` exit code other than 0 or 3, a reload with invalid rules on open and on close, an exhausted or non-positive budget, and `open` while PostgreSQL is stopped. A close with invalid rules fails and PostgreSQL keeps the rules that admit applications, so the caller must stop the writer. Each test was confirmed by removing the behaviour from the gate (§9.11). |
| 7b.2 failure logging | Corrected and tested, 2026-10-09 | The module had twelve WARN statements, and eleven of them reported failed, refused, or forced operations. The test-support gate fails a test on an undeclared ERROR and does not see WARN, so no test had to declare them. Those eleven now log at ERROR or, for a requested demotion or revocation, at INFO. `pg_ctl stop` returning a non-zero exit code stays at WARN because the following status check decides. `PgLocalStateStore` reports a storage or decoding fault as "Node-local storage failed", apart from a refusal by one of its rules. Failures that were returned to the caller without any log are now reported too: `PgFailoverMonitor` logs every failed operation at its boundary, and `PgPrimaryElector` logs every refused operation and every late reply. 75 test methods declare the errors they cause with 82 `@ExpectedErrorLog` declarations (§9.11). |
| Sidecar | Role-only | `PgPrimaryCheckVerticle` answers `/primary` from `pg_is_in_recovery()` alone. Commit `f718becb` (2026-11-08) made `stop` fail when the pool close fails and added `PgPrimaryCheckReplicaIntegrationTest`; findings IMP-05 and IMP-12 of §3 (archived) were not reassessed against it. It has no coordinator read, grant check, node identity check, coverage check, `/writer` route, authentication, or request deadline. |
| 7b.2 renewal loop (OD-4) | Implemented and tested, 2026-10-21 | `PgRenewalLoop` calls `PgFailoverMonitor.renew()` on the loop interval, never with a renewal in flight, and starts renewals at least one interval apart. Start requires fresh ownership and is allowed once. A failed renewal ends the loop after the monitor has demoted the writer; `completion()` fails with that failure. `stop()` cancels the next renewal, waits for one in flight, and changes neither ownership nor the writer. A timer that cannot be scheduled fails `start()`; mid-run it demotes the writer and ends the loop. `PgPrimaryElector` queues `renew`, `update`, and `release` (OD-4, §5.3). `PgBootstrap` starts the loop directly after the initial acquisition. `PgSupervisorMain` wires both through the node runtime and supervisor loop (§9.44). |
| 7b.2 optional watchdog modes (OD-5) | Implemented 2026-10-21; no-device paths tested | `PgWatchdog` port; `PgDeviceWatchdog` adapter (§5.3). `PgFailoverMonitor` applies the mode before a primary start: `off` never uses the watchdog; `automatic` arms it or reports at ERROR and continues; `required` refuses the start when it cannot be armed with a safe timeout. An armed watchdog is fed only after a successful renewal; a failed keepalive demotes the writer. A confirmed stop disarms it; an unconfirmed stop leaves it armed and unfed. The armed state is in memory only. The Linux softdog device was tested on 2026-12-20 (§9.47). Since 7b.3 increment P1 (2026-10-26) the mode is applied before a primary start and before a promotion (`PgFailoverMonitor.promoteStandby`). |
| 7b.2 bootstrap scope A (OD-6 to OD-8) | Implemented and tested, 2026-10-21 | `PgBootstrapRequest` reads and verifies the request file. `PgBootstrap.start` refuses a quarantined node, a node with any stored grant, and an existing control record; a record of the same operation is reported as an interrupted bootstrap. It then creates the withdrawn initial intent with pending policy revision 1, starts the renewal loop, records the `bootstrap` receipt with the request as parameters, and starts PostgreSQL through the monitor with admission closed. A failed start stops the loop. The receipt has no result; completion is derived in scope B. Fresh startup refuses a rerun. For explicit recovery see §§9.50–9.52. The request file relies on OS permissions (OD-6). The runtime also requires an operator certificate (§9.44). See §9.49 for peer inspection (OD-7). |
| 7b.2 bootstrap scope B, increment B1 (OD-9 to OD-11) | Implemented and tested, 2026-10-22 | `PgDurabilityControl` port; `PgSqlDurabilityControl` adapter. It reads the writer's WAL flush boundary (refused in recovery), lists replication peers, and installs a policy by OD-9. `PgDurabilityPolicy` is the typed form of the control record's policy: it generates the quoted setting and holds the coverage rule (OD-11). `PgLsn` and `PgReplicationPeer` are derived observations. No command argument contains a double quote: the installed value is an escape string. Nothing calls the port yet. |
| 7b.2 bootstrap scope B, increment B2, step 1: guarded policy installation | Implemented and tested, 2026-10-24 | `PgDurabilityControl.confirmCovered` observes one fresh flush boundary and waits for every required standby to cover it within the adapter's budget. `PgFailoverMonitor.installPendingPolicy(held)` derives the policy from the held record's pending policy, closes the grant and the gate, confirms coverage, and installs under the `install-policy` receipt (`COMPLETED`, or `UNKNOWN` after a failed install). The control record is not changed. `PgFailoverMonitor` takes a `PgDurabilityControl`. See §9.16. |
| 7b.2 bootstrap scope B, increment B2, step 2: confirmation, publication, activation | Implemented and tested, 2026-10-24 | `PgBootstrap.serve(held, mode)` runs after `start`: install the pending policy, confirm revision 1 (the pending policy becomes `durabilityPolicy`), prepare the grant, publish `SERVING`, activate the grant. A failure at any step leaves admission closed and the record where the step left it. No bootstrap receipt result is written; completion is derived. See §9.17. |
| 7b.2 bootstrap scope B, increment B2, step 3: production-manager write (OD-12) | Implemented and tested, 2026-10-25 | `peegeeq-db` is a test-scope dependency. The production `PgConnectionManager` connects directly to the writer node (the fixture publishes its port), not through HAProxy. Three tests in `PgBootstrapServingIntegrationTest`: a write before serving is rejected by the closed gate; a write after serving is acknowledged by both standbys (flush position checked); a caller that sets `synchronous_commit = off` still waits for both standbys and gets `PgCommitOutcomeUnknownException` with one standby stopped. See §9.19. |
| 7b.2 bootstrap scope B | Manual startup tested on the Jenkins host (§9.44) | `PgSupervisorMain` starts the node. The bootstrap operation starts renewal and serves under the configured watchdog mode. See §9.51 for recovery before activation. Ambiguous activation still blocks startup. |
| 7b.3 increment P1: guarded local promotion with CHECKPOINT | Implemented and tested, 2026-10-26 | `PgPromotionControl` and `PgSqlPromotionControl` (`pg_ctl promote`, role observation, forced and verified CHECKPOINT); `PgFailoverMonitor.promoteStandby(held)` under `promote` and `checkpoint-after-promote` receipts, with admission closed. See §9.21. Not in P1: slots, repointing standbys, the policy cutover, planned stop with release, expiry takeover. |
| 7b.3 increment P2: a standby follows the new writer | Implemented and tested, 2026-10-26 | `PgPromotionControl.follow`, `PgWriterEndpoint` (host, port, password-file path; no password), `PgFailoverMonitor.followWriter` under a `follow-writer` receipt, no lease required. See §9.22. Not in P2: the policy cutover, slots, following after a rewind. |
| 7b.3 increment P3: the policy cutover on the new writer | Implemented and tested, 2026-11-03 | `PgTakeover.cutover(held, mode)` derives the next policy (confirmed set minus the new writer, next revision), persists it as pending, then runs the serving sequence shared with `PgBootstrap.serve`. Fixture finding: standby admission files lacked replication rules. See §9.23. |
| 7b.3 increment P4: member replication slots on the writer | Implemented and tested, 2026-11-12 | `PgNodeConfig.slotName` (derived, never stored); `PgDurabilityControl.ensureSlots` (creates missing physical slots; refuses an unbounded `max_slot_wal_keep_size` (OD-27) and a logical slot under a member name; its refusal in recovery was removed by P6, OD-35); `PgFailoverMonitor.ensureMemberSlots`; the slot step after the checkpoint in `promoteStandby` and first in `PgPolicyCutover.serve`; `follow` streams through the node's own slot; coverage fails at once for a required standby whose slot is lost (OD-33). See §9.24 and §9.25. Not in P4: slots on replicas, removing a departed member's slot. |
| 7b.3 increment P5: replacing a lost member slot for a rebuild | Implemented and tested, 2026-11-12 | `PgDurabilityControl.replaceLostSlot` (only a lost slot is dropped, then re-created reserved) and `PgFailoverMonitor.replaceLostMemberSlot` (ownership, membership, quarantine). The fixture rebuilds the member through the new slot. See §9.26. Not in P5: the rebuild decision and the member-side commands outside the fixture (§9.20 row 10). |
| 7b.3 increment P6: slots on standbys, advanced to published member positions | Implemented and tested, 2026-11-12 | A second coordinator port `PgMemberPositions` with its Consul adapter; every node holds the member slots (OD-35); `PgMemberSlots` publishes this node's position and advances a standby's slots to the smaller of the published and the replay position, same timeline only. Closes the gap of §9.24: a standby stopped before a takeover follows the new writer. See §9.27. Not in P6: the loop that runs it, removing a departed member's record. |
| 7b.3 increment P7: session-bound member positions, their contract, the monitor builder, candidate ranking | Implemented and tested, 2026-11-13; module green on Jenkins build #36 | `PgMemberPositionException` and `PgMemberPositionsContract` with the Consul binding; each member record is held by the member's own Consul session and disappears at its expiry, which removes a departed member's record; `PgFailoverMonitor.builder()`, with `publishPosition` and `advanceMemberSlots` as serialized monitor operations (`PgMemberSlots` deleted); `PgDurabilityControl.candidatePosition` and `PgFailoverMonitor.takeoverCandidacy`. See §9.28. Not in P7: the automatic initiation that acts on the candidacy (phase 8a), the supervisor loop. |
| 7b.3 takeover after real lease expiry | Implemented and tested, 2026-11-14; module green on Jenkins build #39 | `PgTakeover.acquire(observed, mode)` builds the withdrawn takeover intent from an unowned record and acquires it. It refuses before any coordinator write a record still owned, a record naming this node as writer, a node outside the confirmed policy, quarantine, and in automatic mode a candidacy that is not preferred. `PgTakeoverAfterExpiryIntegrationTest` covers a lost former host and a former writer cut off from the coordinator whose own supervisor stops PostgreSQL before the successor acquires. See §9.29. |
| 7b.3 planned stop with release (OD-15) | Implemented and tested, 2026-11-14; module green on Jenkins build #39 | `PgFailoverMonitor.stopAndRelease(held, reason)` stops PostgreSQL, then releases the lease only after a confirmed stop. An unconfirmed stop retires ownership and fails without a release. `demoteNow` retires, then stops. See §9.30. |
| 7b.3 member tags (answer 11) | Implemented and tested, 2026-11-14 (Jenkins host runs; Jenkins build #40 on `e3112c33`, 2026-11-15: SUCCESS, `peegeeq-pg-failover` 728 tests, 0 failures) | `PgMemberTags` (`nofailover`, `nosync`, `noloadbalance`, `clonefrom`) in `PgNodeConfig` as deployment configuration. A node tagged `nofailover` or `nosync` never acquires a takeover, is never promoted, and is ignored as a rival candidate. A new policy cannot require a `nosync` member, and the cutover does not count a `nosync` standby. `noloadbalance` and `clonefrom` are validated and stored; nothing acts on them yet. See §9.31. |
| 7b.3 automatic rewind and rebuild (answer 9) | Implemented and tested, 2026-11-16 (Jenkins host runs); module green in Jenkins build #41 on `18c27376`, 2026-11-20 (§9.33, "Jenkins builds #41 and #42") | `PgFailoverMonitor.rejoin(observed, writer, budget)` under the re-join quarantine: a rewind (`pg_rewind`, after a crash recovery that keeps the inhibitor), and a rebuild (`pg_basebackup` through the node's slot) when the rewind does not produce a caught-up standby. The source must hold the lease, be writable, share the system identifier, and hold the node's usable slot, checked before the stop and before any removal. Own configuration files kept; inhibitor recreated after every rewind and base backup. Reverses P-6. See §9.32. |
| 7b.3 restart, reload, and `pending_restart` (answer 10) | Implemented and tested, 2026-11-17 and 2026-11-18 (owner's workstation, local Docker; the integration tier did not pass in one run there); module green in Jenkins build #41 on `18c27376`, 2026-11-20 (§9.33, "Jenkins builds #41 and #42") | `PgConfigurationControl` and `PgSqlConfigurationControl`: `settings()` and a `reload()` that refuses a file PostgreSQL rejects and reports an invalid value after the reload. The three existing reload sites (policy installation, follow, the admission gate) refuse a rejected file; the gate's close still installs the closed rules and ends the sessions before it fails (OD-62). `PgFailoverMonitor.reload`, `restart(observed, request)` (own stop and guarded start, re-admission of a serving writer, confirmation by postmaster start time), `scheduleRestart`, `cancelScheduledRestart`, `runScheduledRestart(observed, now)`; the schedule is node-local (`scheduled-restart.json`). `PgSupervisorLoop` schedules and runs due restarts after takeover. See §9.33 and §9.41. |
| 7b.3 coordinator configuration CC1 to CC3 (answer 12) | Implemented and tested, 2026-11-18 (owner's workstation; the classes touched, core, and guards ran); module green in Jenkins build #41 on `18c27376`, 2026-11-20 (§9.33, "Jenkins builds #41 and #42") | `PgClusterSettings` holds the lease and local-stop rule, the one copy of it; `PgNodeConfig.clusterSettings()` and `withClusterSettings(settings)`. `PgClusterConfiguration` (`read`, `create`, `update` under a revision check) with `PgClusterConfigurationContract` and the Consul adapter on `peegeeq/pg/<cluster>/<incarnation>/config`. `PgBootstrap.start` writes the deployment timing as the first record, accepts an equal record, and refuses other values before the initial intent. `PgSupervisorLoop` reads settings before takeover (§9.41). See §9.34. |
| 7b.3 cluster parameters record, PP2 (answer 12) | Implemented and tested, 2026-11-29 (Jenkins host runs; no Jenkins job build) | `PgClusterConfiguration.readParameters`, `createParameters`, `updateParameters`; `PgClusterParametersRecord(revision, parameters)`; `ConsulClusterConfiguration` binds them to `peegeeq/pg/<cluster>/<incarnation>/postgresql` with the read, write, and read-back rules of the settings record. 12 contract cases and 12 Consul wire cases. The operator and runtime use them (§9.43 and §9.44). See §9.35, "PP2 status" |
| 7b.3 managed file and start in recovery, PP3 and PP5 (answer 12) | Implemented and tested, 2026-11-29 (Jenkins host runs; no Jenkins job build) | `PgConfigurationControl` writes, reads back, and removes `peegeeq-cluster.conf` and reports its entries (`PgManagedEntry`); `PgCtlProcessControl` passes the control file's values for the five hot-standby parameters at every start in recovery, the crash recovery before a rewind included. `PgFailoverMonitor.applyParameters` applies the rendering (§9.42). See §9.35, "PP3 status" and "PP5 status" |
| 7b.3 status endpoints and callbacks (answers 13 and 14) | Implemented and tested, 2026-11-29 (Jenkins host runs; no Jenkins job build) | `PgStatusServer` with `GET /node`, `/cluster`, `/history`, `/metrics`, on loopback (§9.36) and through the authenticated listener (§9.43); `PgCallbacks` and the monitor's events (§9.37), and since 2026-12-14 `on_role_change` after a re-join of a former writer (CB3). `PgStatusServerIntegrationTest` includes a real Prometheus scrape from 2026-12-20. See §9.36 and §9.37 status records |
| 7b.3 stop callback after a failed lease renewal or watchdog keepalive | Tested on the Jenkins host, 2026-12-20 | `PgCallbacksIntegrationTest` passed 13 of 13. The renewal cases detected a missing notification and a false one. The watchdog case detected a missing notification (§9.37). |
| 7b.3 budget messages of `PgCtlProcessControl` (defect D46) | Fixed and tested, 2026-12-13 (Jenkins host runs; commit `9831bfcd`; no Jenkins job build) | Each operation that runs out of time names itself: stop, start in recovery, inspection, rewind, rebuild. Before, every one said "Stop budget exhausted". See §9.38 |
| 7b.3 re-join policy cutover | Tested on the Jenkins host, 2026-12-20 | `PgTakeover.restoreAfterRejoin` restores both peers after a former writer rejoins as a standby. A missing peer leaves the new policy pending and admission closed (§9.40). |
| 7b.3 supervised takeover | Explicit invocation (§9.41) | `PgSupervisorLoop` owns the lease adapter. It loads settings, starts renewal, promotes the standby, waits for coverage and checks scheduled restarts until shutdown. |
| 7b.3 manual operation | Tested on the Jenkins host, 2026-12-20 | TLS reads and mutual TLS edits (§9.43), local startup and operator commands (§9.44). The production manager wrote through HAProxy across two planned switchovers and controlled re-joins. |
| G-7 full coordinator qualification | Open | Snapshot/restore, TLS, stopped-before-release, and expiry versus independent old-writer exclusion remain unverified. Component success does not close G-7. |

Recorded clean installs used `mvn clean install -DskipTests -pl :<changed-module> -am`:

| Module | Saved successful rebuild |
|---|---|
| `peegeeq-db` | `logs/phase7b1-standby-compatible-rebuild-20261008.log` |
| `peegeeq-pg-failover` | `logs/phase7b2-lease-verified-rebuild-20261008.log` |

Every class below reports zero failures, errors, and skips in its saved final run.

| Slice and profile | Class | Tests run | Saved log under `logs/` |
|---|---|---:|---|
| 7b.1 `integration-tests` | `PgConnectionManagerDurabilityIntegrationTest` | 15 | `phase7b1-completion-tests-20261008.log` |
| 7b.1 `integration-tests` | `PgConnectionManagerCoreTest` | 22 | `phase7b1-completion-tests-20261008.log` |
| 7b.1 `integration-tests` | `PgPoolCircuitBreakerIntegrationTest` | 1 | `phase7b1-completion-tests-20261008.log` |
| 7b.1 default/core guards | `DisabledTestsGuardTest` | 2 | `phase7b1-completion-guards-20261008.log` |
| 7b.1 default/core guards | `InvalidDurationLiteralGuardTest` | 2 | `phase7b1-completion-guards-20261008.log` |
| 7b.1 default/core guards | `OnSuccessExceptionSwallowingGuardTest` | 8 | `phase7b1-completion-guards-20261008.log` |
| 7b.1 default/core guards | `SchemaInitializerTestInfrastructureGuardTest` | 1 | `phase7b1-completion-guards-20261008.log` |
| 7b.1 default/core guards | `VertxAsyncForbiddenPatternsGuardTest` | 1 | `phase7b1-completion-guards-20261008.log` |
| 7b.2 `integration-tests` | `ConsulLeaseProtocolIntegrationTest` | 28 | `phase7b2-lease-verified-integration-20261008.log` |
| 7b.2 default/core | `PgNodeConfigTest` | 8 | `phase7b2-lease-verified-core-20261008.log` |
| 7b.2 default/core guards | `DisabledTestsGuardTest` | 2 | `phase7b2-lease-verified-guards-20261008.log` |
| 7b.2 default/core guards | `InvalidDurationLiteralGuardTest` | 2 | `phase7b2-lease-verified-guards-20261008.log` |
| 7b.2 default/core guards | `OnSuccessExceptionSwallowingGuardTest` | 8 | `phase7b2-lease-verified-guards-20261008.log` |
| 7b.2 default/core guards | `SchemaInitializerTestInfrastructureGuardTest` | 1 | `phase7b2-lease-verified-guards-20261008.log` |
| 7b.2 default/core guards | `VertxAsyncForbiddenPatternsGuardTest` | 1 | `phase7b2-lease-verified-guards-20261008.log` |
| 7b.2 port and timing `integration-tests` | `ConsulLeaseCoordinatorIntegrationTest` | 60 | `phase7b2-watchdog-timing-integration-20261008.log` |
| 7b.2 port and timing default/core | `PgNodeConfigTest` | 17 | `phase7b2-watchdog-timing-core-20261008.log` |
| 7b.2 port and timing guards | `DisabledTestsGuardTest` | 2 | `phase7b2-watchdog-timing-guards-20261008.log` |
| 7b.2 port and timing guards | `InvalidDurationLiteralGuardTest` | 2 | `phase7b2-watchdog-timing-guards-20261008.log` |
| 7b.2 port and timing guards | `OnSuccessExceptionSwallowingGuardTest` | 8 | `phase7b2-watchdog-timing-guards-20261008.log` |
| 7b.2 port and timing guards | `SchemaInitializerTestInfrastructureGuardTest` | 1 | `phase7b2-watchdog-timing-guards-20261008.log` |
| 7b.2 port and timing guards | `VertxAsyncForbiddenPatternsGuardTest` | 1 | `phase7b2-watchdog-timing-guards-20261008.log` |

Final runs for §8.2 items 1 to 4, after the last source change on 2026-10-08. Rebuild:
`phase7b2-process-control-rebuild-20261008.log`. Every class reports zero failures, errors, and skips.

| Profile | Class | Tests run | Saved log under `logs/` |
|---|---|---:|---|
| `integration-tests` | `ConsulLeaseCoordinatorIntegrationTest` | 60 | `phase7b2-process-control-integration-20261008.log` |
| `integration-tests` | `PgFailoverMonitorIntegrationTest` | 9 | `phase7b2-process-control-integration-20261008.log` |
| `integration-tests` | `PgCtlProcessControlIntegrationTest` | 10 | `phase7b2-process-control-integration-20261008.log` |
| default/core | `LocalCommandRunnerTest` | 5 | `phase7b2-process-control-core-20261008.log` |
| default/core | `PgLocalStateStoreTest` | 29 | `phase7b2-process-control-core-20261008.log` |
| default/core | `PgNodeConfigTest` | 17 | `phase7b2-process-control-core-20261008.log` |
| default/core guards | five guard classes | 14 | `phase7b2-process-control-guards-20261008.log` |

Red evidence for each scope: `phase7b2-port-red-20261008.log` (compilation),
`phase7b2-watchdog-timing-red-20261008.log` (compilation),
`phase7b2-watchdog-budget-red-20261008.log` (2 run, 1 failure: ownership lapsed before its
budget in `off` mode), `phase7b2-local-state-red-20261008.log` (compilation), and
`phase7b2-process-control-red-20261008.log` (compilation).

`ConsulLeaseProtocolIntegrationTest` (28 cases) was deleted on 2026-10-08. Its cases run in
`ConsulLeaseCoordinatorIntegrationTest`: 20 through the neutral contract suite
`PgLeaseCoordinatorContract`, and 8 as Consul wire cases in the binding. The rebuild for the
60-test run is `phase7b2-watchdog-timing-rebuild-20261008.log`.

The intermediate `phase7b2-lease-generation-tests-20261008.log` records 22 tests and one
failure: the close-verification read returned HTTP 403. The isolated close diagnostic ran
one test successfully. The final full class ran 28 successfully. The intermediate failure's
cause remains unverified. Do not report it as fixed or add a retry to conceal it.

Not checked by the 2026-10-08 reconciliation: new runtime behavior, Java regressions after a code
change, end-to-end admission/takeover, production TLS/restore, independent watchdog
exclusion, whole-VM pause/resume, or the 45-second recovery objective.

Runs of 2026-10-09, executed on a second development machine after the last source change of
that day. The logs dated 2026-10-08 named above are untracked files (`logs/` is ignored by git)
and were not present on that machine, so none of them was reread. Rebuild:
`rebuild-peegeeq-pg-failover-gaps-green-20261009.log`. Every class reports zero failures,
errors, and skips.

| Profile | Class | Tests run | Saved log under `logs/` |
|---|---|---:|---|
| `integration-tests` | `ConsulLeaseCoordinatorIntegrationTest` | 61 | `peegeeq-pg-failover-integration-gaps-green-20261009.log` |
| `integration-tests` | `PgFailoverMonitorIntegrationTest` | 20 | `peegeeq-pg-failover-integration-gaps-green-20261009.log` |
| `integration-tests` | `PgCtlProcessControlIntegrationTest` | 10 | `peegeeq-pg-failover-integration-gaps-green-20261009.log` |
| `integration-tests` | `PgHbaAdmissionGateIntegrationTest` | 6 | `peegeeq-pg-failover-integration-gaps-green-20261009.log` |
| default/core | `LocalCommandRunnerTest` | 6 | `peegeeq-pg-failover-core-gaps-green-20261009.log` |
| default/core | `PgLocalStateStoreTest` | 29 | `peegeeq-pg-failover-core-gaps-green-20261009.log` |
| default/core | `PgNodeConfigTest` | 17 | `peegeeq-pg-failover-core-gaps-green-20261009.log` |
| default/core guards | five guard classes | 14 | `peegeeq-test-support-core-guards-errorlevels-20261009.log` |

After these runs the gate source was changed for a probe and restored to the same SHA-256.
`PgHbaAdmissionGateIntegrationTest` then passed 6 of 6 again:
`peegeeq-pg-failover-gate-restored-20261009.log`.

Red evidence of 2026-10-09:

- `peegeeq-pg-failover-integration-20261009.log`: 88 run, 1 failure. The first test of
  `ConsulLeaseCoordinatorIntegrationTest` failed in its setup with HTTP 403 (§9.11).
- `pg-failover-consul-acl-red-run1-20261009.log` to `-run6-`: one contract test run alone six
  times before the fixture correction. Four runs failed, two with HTTP 403 in setup and two with
  HTTP 500 from session creation. `pg-failover-consul-acl-green-run1-20261009.log` to `-run10-`:
  the same test passed ten times after the correction.
- `peegeeq-pg-failover-core-errorlevels-red-20261009.log`: 51 run, 23 failures.
  `peegeeq-pg-failover-integration-errorlevels-red-20261009.log`: 91 run, 43 failures. These runs
  had the `@ExpectedErrorLog` declarations and the unchanged production code. Every failure is
  "Expected ERROR occurrence mismatch" with `observed=0`.
- `peegeeq-pg-failover-integration-gaps-red-20261009.log`: 97 run, 14 failures, the same reason,
  for the refusals and late replies that were not yet logged.
- `peegeeq-pg-failover-core-gaps-red-20261009.log`: 52 run, 1 failure. The new
  interrupted-command test found an output file that could not be deleted.
- `peegeeq-pg-failover-gate-mutation-red-20261009.log` and
  `peegeeq-pg-failover-gate-mutation-c-red-20261009.log`: the six gate tests against a gate with
  each behaviour removed. All six failed.

Whole-repository run of 2026-10-09, after the last source change. `mvn clean test -Pall-tests`
stopped at `peegeeq-db`: `peegeeq-test-support` 87 tests and `peegeeq-api` 228 tests passed;
`peegeeq-db` ran 1,124 tests with 1 failure. The failure is
`HaProxyConnectionFailoverTest.testFailbackAfterPrimaryRecovery`, at the step that §4.2 records
as red since 2026-10-07: the pool that served queries during the outage did not reach the
replacement primary within 30,000 ms. Log: `all-tests-20261009.log`. No file in `peegeeq-db` was
changed on 2026-10-09. After `mvn clean install -DskipTests -pl :peegeeq-db -am`, the run was
resumed with `mvn test -Pall-tests -rf :peegeeq-outbox`. All 17 remaining modules passed.
Log: `all-tests-resume-outbox-20261009.log`.

| Module | Tests run | Failures |
|---|---:|---:|
| `peegeeq-outbox` | 667 | 0 |
| `peegeeq-native` | 361 | 0 |
| `peegeeq-bitemporal` | 506 | 0 |
| `peegeeq-runtime` | 48 | 0 |
| `peegeeq-rest` | 521 | 0 |
| `peegeeq-rest-client` | 48 | 0 |
| `peegeeq-service-manager` | 76 | 0 |
| `peegeeq-pg-sidecar` | 9 | 0 |
| `peegeeq-pg-failover` | 149 | 0 |
| `peegeeq-examples` | 178 | 0 |
| `peegeeq-benchmarking` | 151 | 0 |
| `peegeeq-migrations` | 53 | 0 |
| `peegeeq-integration-tests` | 109 | 0 |
| `peegeeq-management-ui` | Vitest 128, Playwright 419 | 0 |
| `peegeeq-utilities-ui` | Vitest 836, Playwright 246 | 0 |

No module total reports a skipped test. Twelve classes report zero tests. Each is an outer class
whose tests are in nested classes, and the nested counts equal the test annotations in the
source. The 2026-10-09 run failed the phase 5 check. See §9.56 for the successful full run.

Not checked on 2026-10-09: end-to-end admission through a proxy, takeover, production
TLS/restore, independent watchdog exclusion, whole-VM pause/resume, and the 45-second recovery
objective.

_§8.2 (the completed 7b.2 scope) was moved on 2026-11-21 to [the archived closed sections](../_archived/completed-records/PEEGEEQ_PG_FAILOVER_PLAN_CLOSED_SECTIONS_TO_2026-11-21.md), numbering unchanged._

## 9. Records

Where the records of each increment are:

| Sections | Where |
|---|---|
| §9.1 to §9.27 (reading record, document history, 7b.2 increments, P1 to P6) | [Archived closed sections](../_archived/completed-records/PEEGEEQ_PG_FAILOVER_PLAN_CLOSED_SECTIONS_TO_2026-11-21.md) |
| §9.28 (owner decisions of 2026-11-13, and P7) | Below |
| §9.29 to §9.34 (takeover after expiry, planned stop, member tags, rewind and rebuild, restart and reload, coordinator configuration) | [Archived closed sections](../_archived/completed-records/PEEGEEQ_PG_FAILOVER_PLAN_CLOSED_SECTIONS_TO_2026-11-21.md) |
| §9.35 (PostgreSQL parameters in the coordinator; PP4 in §9.42) | Below |
| §9.36 (status and metrics endpoints) | Below |
| §9.37 (callbacks) | Below |
| §9.38 (defect D46, the budget message of `PgCtlProcessControl`) | Below |
| §9.39 (test fixtures provisioned once per class, and the module run that measured them) | Below |
| §9.40 (restoring synchronous coverage after re-join) | Below |
| §9.41 (supervising a writer after takeover) | Below |
| §9.42 to §9.55 (node operation, watchdog and quorum recovery) | Below |
| §9.56 (phase 5 full regression) | Below |
| §9.57 (phase 8b Consul lease validation) | Below |
| §9.58 (phase 8b namespace isolation) | Below |
| §9.59 (phase 8b interrupted promotion and checkpoint) | Below |
| §9.60 (phase 8b interrupted standby follow) | Below |
| §9.61 (phase 8b interrupted policy installation) | Below |
| §9.62 (phase 8b interrupted planned stop) | Below |
| §9.63 (phase 8b uncertain lease release) | Below |

### 9.28 Owner Decisions of 2026-11-13, and Increment P7: Session-Bound Member Positions, Their Contract, the Monitor Builder, and Candidate Ranking (design)

**Owner decisions, 2026-11-13.** The owner answered fifteen questions on the open decisions of §9.20, §9.24, and §9.27,
then directed: "After verification proceed with implementation. Do not stop to ask me any questions." The questions
were asked before the whole document set and the module were read. The full reading was done afterwards, on the same
day: the five design documents, this plan, the Task 8 register entries, every production file of
`peegeeq-pg-failover`, and its test classes. Each row below states the decision and every conflict that reading found,
with its location. Where a decision conflicts with a design document, the document is changed in the increment that
implements the decision, not before.

| # | Item | Decision | Conflicts found, and what changes |
|---|---|---|---|
| 1 | OD-27 | Kept: an unbounded `max_slot_wal_keep_size` is refused | None. OD-27 is reviewed |
| 2 | OD-35 | Kept: every node holds a slot for each other member | None |
| 3 | OD-36 | Kept: member positions have their own port | None |
| 4 | OD-37 | Kept: the writer publishes its position too | None |
| 5 | OD-38 | Reversed: each member's record is held by that member's own coordinator session, and disappears when the session expires (Patroni's member keys) | System design §1.1, row "Published member position" ("It has no lease and no expiry"); §5.10, "Member positions" ("It has no lease and no expiry"); coordinator design §3.3, row "Member positions" ("plain PUT with no session"). Built code: `ConsulMemberPositions`. Increment P7b |
| 6 | OD-39 | Reversed in part: published positions rank the takeover candidates, as Patroni's leader race does | System design §1.1, same row ("Never read for eligibility, promotion, coverage, routing, or policy"); §5.10 ("a position is never authority"); coordinator design §1.1 ("Never an eligibility, promotion, or policy input"); OD-17 (§9.21). Eligibility stays membership in the last confirmed policy (system design §5.8 "Only nodes covered by the prior acknowledged-commit policy are eligible targets"; S40). A position only orders eligible candidates; it never makes a node eligible. Increment P7d |
| 7 | OD-40 | Reversed: publication and slot advancing move into `PgFailoverMonitor`, which is built by a builder instead of a constructor | OD-21 (§9.22), OD-29 (§9.24), and OD-40 each avoided a ninth constructor argument. That reason is removed. OD-21 and OD-29 keep their placement, which has other reasons. Increment P7c |
| 8 | OD-41 | Reversed: the positions port gets its own exception and a contract suite now, with Consul as the first binding | None beyond §9.27 "As built". Increment P7a |
| 9 | §9.20 row 10 | Rewind and rebuild are automatic; when a rewind fails, the data directory is removed and the member is rebuilt | Reverses P-6 (§5, "Rewind or rebuild is operator-controlled under quarantine"). Consistent with S31 and system design §5.9: quarantine is kept during the rewind or rebuild, a failed rewind is followed by a rebuild, and admission waits for standby validation (invariant 6). Operator reconciliation stays required for missing history, unexpected key deletion, two writable nodes, and restored coordination state (system design §5.7), and for missing policy history or conflicting receipts (§5.8). Coordinator design §6 rewind prerequisites apply. Its own increment |
| 10 | §9.20 row 9 | Restart (conditional and scheduled), reload, and `pending_restart` | Not in the design. Its own increment |
| 11 | §9.20 row 19 | Member tags `nofailover`, `nosync`, `noloadbalance`, `clonefrom` | `nosync`: a member that is never in a required set is never covered, so it is never a promotion target (§5.8); `nosync` therefore implies no promotion. `noloadbalance` needs a read-only replica endpoint, which does not exist (§9.20 row 16). `clonefrom` selects a rebuild source (row 10). Its own increment |
| 12 | §9.20 row 15 | Cluster-wide settings in the coordinator, changed by a guarded edit | System design §1.1, row "Lease TTL, HA-loop interval, retry budget, watchdog mode/device, and manual/automatic mode" ("Authoritative cluster configuration"); §5.4. Identity, membership, endpoints, the coordinator selection, and credentials stay in deployment configuration, because the supervisor needs them to reach the coordinator, and membership changes stay with phase 14 (S39). Every stored value must satisfy the timing rule of §5.4. Its own increment |
| 13 | §9.20 row 17 | `/cluster`, `/history`, a node status endpoint, and `/metrics` | Sidecar guide §1.1 and system design §9.1 ("Other paths: 404"); the sidecar is read-only and observes only eligibility. The supervisor has no HTTP server. The placement is decided in that increment's design. Its own increment |
| 14 | §9.20 row 23 | Callbacks `on_start`, `on_stop`, `on_restart`, `on_reload`, `on_role_change`; each failure logged at ERROR, none blocks the operation | The optional-step pattern of the coding principles §3 applies. Its own increment |
| 15 | §9.20 row 26 | Adopting an existing cluster is not supported | None; bootstrap keeps refusing existing history (§5.11) |

The owner also asked for these decisions not to be lost. They are this table; the register entry of 2026-11-13 points
to it.

**Order of work.** P7 (answers 5 to 8) comes first, because the next item of §9.27, takeover after a real lease
expiry, depends on the monitor's construction and on the candidate rule. Then, in order: takeover after real lease
expiry; planned stop with release (OD-15); member tags (11); automatic rewind and rebuild (9); restart and reload (10);
coordinator configuration (12); the status and metrics endpoints (13); callbacks (14). Each is designed in its own
section before its tests.

#### P7 data model

| Datum | Source of truth or derivable | Contract |
|---|---|---|
| Published member position | Coordinator record per member, under the incarnation's `members/` prefix, held by that member's own session; a copy of the member's live observation | It exists only while the member's session lives. A member that stops publishing loses its record when the session expires. It is never authority for exclusion, coverage, policy, or routing. It orders covered candidates (P7d) |
| Member session | Coordinator metadata, created and renewed by the adapter; its identifier is held in the adapter's memory only | One per member supervisor, separate from the writer lease, so the lease port and its contract are unchanged (OD-36). TTL equals the lease TTL. Expiry deletes the records it holds. Closing the adapter does not destroy it: the record ends at expiry |
| Candidate order | Derived on each call from this node's live position and the published positions of the other covered candidates | Never stored |
| Candidate position of a standby | Derived live: the larger of its received and replayed WAL position, on the timeline of its WAL receiver, or of its last restartpoint when it has no receiver | Observed after the writer is lost, when the standby no longer streams. Never published |

#### P7 contracts

1. **P7a, own exception and contract suite.** Every failure of `PgMemberPositions` is a `PgMemberPositionException`,
   including a synchronous throw. `PgMemberPositionsContract` states the port's obligations as tests: a publication is
   read back by every member; a later one replaces the earlier; an empty namespace reads as no positions; another
   node's position is refused before anything is sent; a publication the service rejects fails; a malformed record and
   a record of a non-member fail the read; a filtered read fails; an unanswered request fails within the request
   deadline; an unreachable service fails both operations. `ConsulMemberPositionsIntegrationTest` becomes its binding
   and keeps the Consul wire cases.
2. **P7b, session-bound records.** `ConsulMemberPositions` takes the Consul node name, as the lease adapter does, and
   validates it and the TTL range. `publish` renews the adapter's session, or creates one when it has none or the
   renewal finds it gone, and then writes the record with `?acquire=<session>`. The session has the lease TTL,
   `Behavior=delete`, `LockDelay=0s`, and no checks; it is read back and any differing setting fails. A write that
   Consul does not acquire (`false`) fails. `read` fails on a record that no session holds, because it is not a
   session-bound publication. Contract additions: a record whose member stops publishing disappears after the session
   TTL; a record without a session fails the read. ACL: each node's token writes its own member key, reads the prefix
   without a `list` rule (§3.3), and writes sessions on its own Consul node.
3. **P7c, the monitor builder.** `PgFailoverMonitor.builder()` sets the configuration, elector, store, process control,
   gate, watchdog, durability control, promotion control, and member positions; `build()` refuses a missing one by name.
   The public constructor is deleted. `PgFailoverMonitor.publishPosition()` and `advanceMemberSlots()` replace
   `PgMemberSlots`, with its contract, and run serialized with the other local effects. `PgMemberSlots` is deleted.
   Their failures are logged by the monitor's single boundary log line.
4. **P7d, candidate ranking.** `PgDurabilityControl.candidatePosition(nodeId)` observes the candidate position of the
   table above; it is refused on a writer. `PgFailoverMonitor.takeoverCandidacy(observed)` is refused when the observed
   record's confirmed policy does not name this node (`PgLeaseProtocolException`), and under quarantine. It reads this
   node's candidate position and the published positions, and returns `PgCandidacy(preferred, reason)`: not preferred
   when another member of the confirmed policy published a position on a higher timeline, or on the same timeline
   strictly beyond this node's position. A missing or expired record is ignored, as Patroni ignores a member it cannot
   reach. Equal positions leave both preferred; the lease acquisition decides. A published position is at most the
   member's present position, so a node defers only to a member that is ahead. Manual takeover names its target and is
   not ranked. The automatic initiation that acts on the result is phase 8a.

#### P7 dependency failure modes, each with a failing test before its code

| Dependency | Modes | Test class |
|---|---|---|
| Positions port, every adapter | failed request, rejected write, malformed or filtered read, non-member record, unanswered request, unreachable service, another node's position | `PgMemberPositionsContract` through its Consul binding |
| Consul member session | creation rejected; setting differs on read-back; renewal finds the session gone; record not acquired; record expires with the session | `ConsulMemberPositionsIntegrationTest` |
| Monitor builder | each dependency missing | `PgFailoverMonitorBuilderTest` (core) |
| Monitor publication and advance | quarantine; unreachable coordinator; the advance end to end | `PgSlotIntegrationTest`, `PgTakeoverIntegrationTest` |
| Candidate position | writer; streaming standby; standby without a receiver; command failure; malformed output; no result; no budget | `PgSqlMemberSlotIntegrationTest` |
| Candidacy | not named by the confirmed policy; quarantine; another candidate ahead; equal; another candidate's record expired; unreachable coordinator | `PgCandidacyIntegrationTest` |

**Order of work.** P7a, P7b, P7c, P7d, each with tests and stubs, red, implementation, green, probes with SHA-256
records, the touched classes, core, and the guards last.

**As built, where the code differs from the design text above.**

- P7a and P7b were written as one TDD cycle: one red run covered the exception type, the session, and the argument
  checks.
- P7c: the builder test was written after the builder code; probe 43 (the builder's null check) is its red.
- P7d: `PgSqlDurabilityControl.CANDIDATE` reads `pg_last_wal_receive_lsn()`, `pg_last_wal_replay_lsn()`,
  `received_tli` of the receiver, and `pg_control_checkpoint().timeline_id`. The adapter takes the larger of the two
  positions, on the receiver's timeline, else on the checkpoint's; a standby with neither position fails. A
  paused-replay test shows that the received position is used when replay is behind.
- PostgreSQL 15.13 facts used by P7d: after the writer is stopped, a standby has no `pg_stat_wal_receiver` row with a
  timeline, `pg_last_wal_receive_lsn()` keeps its last value, and `pg_control_checkpoint().timeline_id` was 1; with
  `pg_wal_replay_pause()` the receiver keeps receiving while replay stays behind.
- One positions adapter per member: a second adapter for the same member cannot acquire the key while the first
  adapter's session lives. Test added 2026-11-14:
  `aPublicationThatConsulDoesNotAcquireFailsAndLeavesTheHeldRecord`.

**Status, 2026-11-14.** Implemented (commits `2c93a803`, `569564c7`, `babfc070`), green, and the module green on
Jenkins. The design documents describe P7 (system design §1.1 and §5.10; coordinator design §1.1 and §3.3). The red,
green, and probe logs of 2026-11-13 that the handover names (`peegeeq-pg-failover-p7*-20261113.log`, probes 34 to 50)
are not in `logs/` on the owner's workstation; their results are as reported in the handover and were not re-checked.
On 2026-11-25 the 17 probes were rerun on local Docker, each built from its rule name in the handover: 17 of 17
detected, with SHA-256 of `ConsulMemberPositions.java`, `PgFailoverMonitor.java`, and `PgSqlDurabilityControl.java`
equal before and after (`logs/review-p7-mutation-summary-run3-20261125.log`; probe 43 in
`logs/review-p7-mutation-summary-20261125.log`).

| Step | Evidence |
|---|---|
| Module on `569564c7` | Jenkins build #36: `all` from `peegeeq-pg-failover`, SUCCESS in 101 minutes; `peegeeq-pg-failover` 30 classes, 704 tests, 0 failures, errors, or skips; downstream modules and both UI suites green |
| Acquire refusal | `aPublicationThatConsulDoesNotAcquireFailsAndLeavesTheHeldRecord` on `babfc070`: Jenkins build #37, `ConsulMemberPositionsIntegrationTest` 19 of 19. Probe on the Jenkins host (`logs/mutation-acquire-20261114.log`): with the `"true"` check removed the test fails ("A write that Consul did not acquire was reported as stored"); SHA-256 of `ConsulMemberPositions.java` `20d3f01b...7a180d68` before and after, equal to the handover's record |
| Build #37 defects | Build #37 failed two tests on `babfc070`. (1) `aWriterWithoutTheFollowersSlotIsNotReportedAsFollowedAndTheWaitEndsWithinItsBudget`: `follow` confirmed a receiver whose slot did not exist on the writer. Fixed below. (2) `aStoppedServerFailsTheInstall` timed out at the 30-second Vert.x default. Fixed below |

**Follow confirmation, 2026-11-14 (defect from build #37).** PostgreSQL 15 sets `status = streaming` in
`pg_stat_wal_receiver` when the receiver starts, and records `sender_host` and `sender_port` once it has connected;
only then does it send `START_REPLICATION` with the slot, which fails when the slot is missing (walreceiver.c,
REL_15_STABLE). `follow` accepted the first row showing the writer's address and the slot, so a poll inside that window
confirmed a follow that never started, and `PgFailoverMonitor.followWriter` recorded a `FOLLOW_WRITER` receipt for it.
The confirmation now also requires the receiver's `wait_event` in `pg_stat_activity` to be `WalReceiverMain`, which the
receiver waits on only inside its streaming loop. Probe on PostgreSQL 15.13 (Jenkins host, two containers, 3000
samples each): with no slot, 2998 samples had no receiver row and 2 showed `streaming`, the address, and the slot with no
wait event; after the slot was created, 3000 of 3000 showed `WalReceiverMain`.

| Step | Evidence under `logs/` on the Jenkins host (`/var/lib/jenkins/peegeeq-work`) |
|---|---|
| Test | `aReceiverObservedBeforeItsReplicationStartsIsNotReportedAsFollowed`, with `ReceiverWindowCommandRunner`: the receiver query runs on the real follower, repeated inside one `DO` block until the row shows the writer's address and the slot, and that real result is returned. A short `wal_retrieve_retry_interval` makes the window recur. The test also asserts that at least one observation from inside the window was returned |
| Red | `red2-` and `red3-receiver-window-20261114.log`, and `red4-` with the committed test: on the pre-fix code, `follow` reported the receiver as following. The first attempt (`red-`) failed for a test defect: `CREATE FUNCTION` is refused on a read-only standby |
| Green | `green2-promotion-class-20261114.log`: `PgSqlPromotionControlIntegrationTest` 20 of 20 |
| Module | `green-module-20261114.log`: 19 classes, 296 tests, 1 failure, the new test's earlier assertion that the last observation lies inside the window, which the committed test replaced with the count above |
| Core | `core-pg-failover-20261114.log`: 11 classes, 410 tests, 0 failures |
| Guards | `guards2-20261114.log`, after the last test edit: 77 tests, 0 failures |

**Vert.x test-context timeouts, 2026-11-14 (defect from build #37).** The integration classes declare a JUnit class
timeout of 120 to 300 seconds, but the Vert.x extension reads only `io.vertx.junit5.Timeout` (method, then class;
checked in the 5.1.10 bytecode; the annotation is not inherited), so every method without its own annotation had 30
seconds. `aStoppedServerFailsTheInstall` runs a forced stop with a 20-second `pg_ctl` wait and an install with a
20-second budget, and timed out at 30.58 seconds. Each of the 18 classes that declare a JUnit class timeout, and the
two Consul subclasses of the abstract contracts, now declares `io.vertx.junit5.Timeout` equal to its JUnit limit (20
classes). In the module run above every class passed with these limits, apart from the one failure named there.

### 9.35 Phase 7b.3: PostgreSQL Parameters in the Coordinator (Owner Answer 12), 2026-11-18 (design)

The rest of owner answer 12 (§9.28, row 12; §9.20 row 15). §9.34, "Not decided here", leaves PostgreSQL parameters in
the coordinator (Patroni's `postgresql.parameters`) out of its own design, and §9.33's data model row "Configuration
content" names them as the later item of answer 12. This section is their design. §9.28 row 12's scope boundary
applies: identity, membership, endpoints, the coordinator selection, and credentials stay in deployment configuration.

**Purpose.** An operator sets PostgreSQL parameters for the whole cluster in one place, under a revision check. Each
supervisor writes them into a file it owns, reloads, and reports the parameters that wait for a restart. Success: a
parameter that a contract of this design sets or depends on is never taken from the record; a value that PostgreSQL
rejects never stays in the file; a value that another file overrides is reported, not hidden; the order in which the
members restart never keeps a standby from starting because of a hot-standby parameter.

**Sources read, 2026-11-18.** Patroni v4.1.5 source: `patroni/postgresql/config.py` (`CMDLINE_OPTIONS`,
`write_postgresql_conf`, `reload_config`, `get_server_parameters`, `effective_configuration`, `_sanitize_auto_conf`),
`patroni/config.py` (`_process_postgresql_parameters`, `_safe_copy_dynamic_configuration`,
`_build_effective_configuration`, `set_dynamic_configuration`), `patroni/postgresql/__init__.py`
(`handle_parameter_change`, the start through `effective_configuration`), `patroni/ha.py` (the call of
`handle_parameter_change`), and `patroni/__main__.py` (`_run_cycle`, `reload_config`). This plan's §9.20, §9.22,
§9.24, §9.28, §9.32, §9.33, and §9.34; system design §1.1 and §5.4; coordinator design §1.1, §3.3, §6, and §7. The code
of `PgConfigurationControl`, `PgSqlConfigurationControl`, `PgConfigurationFiles`, `PgServerSettings`,
`PgProcessControl`, `PgCtlProcessControl`, `PgDataDirectory`, `PgCommandRunner`, and `PgHbaAdmissionGate`, and the
`ALTER SYSTEM` sites of `PgSqlDurabilityControl` and `PgSqlPromotionControl`.

Facts from those sources that the design rests on:

1. Patroni writes its own `postgresql.conf`. It renames the deployment's file to `postgresql.base.conf` and writes an
   `include` of it as the first line, then the parameters. Later lines win. It removes recovery parameters from
   `postgresql.auto.conf`.
2. Patroni lists fifteen parameters (`CMDLINE_OPTIONS`, among them `max_connections`, `wal_level`, `hot_standby`,
   `max_wal_senders`, `max_replication_slots`, `wal_log_hints`, `listen_addresses`, `port`) and passes them, except
   `wal_keep_segments` and `wal_keep_size`, on the command line, so that `ALTER SYSTEM` cannot change them. It drops
   them from the local configuration, and validates them in the dynamic configuration; a value that fails is replaced
   by the default, with a WARNING. `listen_addresses`, `port`, and
   `cluster_name` come from local configuration, and `hot_standby` is always on.
3. Patroni sets `synchronous_standby_names` itself when synchronous mode is on, and keeps `pg_hba` and `pg_ident` as
   separate settings.
4. Patroni applies a changed dynamic configuration on its next loop: it compares each parameter with `pg_settings`,
   rewrites the file, reloads, and reads `pg_settings.pending_restart` afterwards. A name that `pg_settings` does not
   know is removed from the parameters with a WARNING, except custom names with a dot.
5. On a replica, Patroni starts PostgreSQL with the higher of the configured value and the control file's value for
   `max_connections`, `max_prepared_transactions`, `max_locks_per_transaction`, `max_worker_processes`, and
   `max_wal_senders` (`effective_configuration`), and flags a pending restart. In its replica path, on PostgreSQL 14
   and later, it resumes a paused replay (`handle_parameter_change`).

**Checks run, 2026-11-18,** on throwaway `postgres:15.13-alpine3.20` containers (PostgreSQL 15.13) on the owner's
workstation with local Docker 29.9.3 (the Jenkins host did not answer within 8 seconds at 17:42 local time). Logs under
`logs/`: `parameters-probe-20261118.log` (checks 1 to 6, 8, 9; its check 7 is void: `psql` sets its own
`application_name`), `-check7d-` (check 7; `-check7-` to `-check7c-` are void: the shell or the tool input dropped a
backslash), `-check10-`, `-check11-`, `-check12-` (check 12a; its 12b is void: the standby's name did not match), and
`-check12b-`. The containers were removed.

1. `include_if_exists 'peegeeq-cluster.conf'` as the last line of `postgresql.conf`, with no such file: the server
   started, and logged "skipping missing configuration file" each time the files were read.
2. `work_mem = '8MB'` in that file, then a reload: in effect, `pg_settings.sourcefile` is the file, and its
   `pg_file_settings` row has `applied = true`.
3. Then `ALTER SYSTEM SET work_mem = '16MB'` and a reload: `16MB` in effect; the file's row has `applied = false` and no
   error; the `postgresql.auto.conf` row has `applied = true`.
4. `max_connections = '150'` in the file, then a reload: `100` in effect, `pending_restart = true`; the file's row has
   `applied = false` and error "setting could not be applied".
5. `checkpoint_timeout = 'nonsense'` in the file: the same error, before and after the reload; after it,
   `pending_restart = false`. This is §9.33 check 8 for this file.
6. `no_such_parameter = '1'` in the file: error "unrecognized configuration parameter"; a reload left the load time
   unchanged and applied nothing of the file (`work_mem` stayed `8MB`). This is §9.33 check 6. A custom name
   `peegeeq.probe = 'x'` was accepted and applied.
7. The line `log_line_prefix = 'it''s a\\b "q" '`, written by decoding base64 inside the container and renamed into
   place, was read back byte for byte. In effect: `it's a\b "q" ` (13 characters). A doubled single quote is one quote,
   a doubled backslash is one backslash, and a double quote is literal. A single backslash is an escape: `\b` became one
   character.
8. A standby whose file says `max_connections = '100'`, base-backed-up from a writer running `150`: the start failed,
   `FATAL: recovery aborted because of insufficient parameter settings`, `DETAIL: max_connections = 100 is a lower
   setting than on the primary server, where its value was 150`.
9. The same standby with `150`: it started and streamed.
10. The standby's `pg_controldata` shows `max_connections setting: 150` after the base backup. The writer lowered the
    value to `120` and restarted: the running standby (`150`) kept streaming, and its control file showed `120`. The
    writer raised it to `200` and restarted: the running standby (`150`) stayed running in recovery with replay paused,
    `WARNING: hot standby is not possible because of insufficient parameter settings`, `LOG: recovery has paused`,
    `DETAIL: If recovery is unpaused, the server will shut down`; its control file showed `200`.
11. Resuming replay on that paused standby shut it down (`FATAL: recovery aborted ...`). `postgres -D <dir> -C
    max_connections` printed `150`, the value of its files, both while stopped and while running. `pg_controldata`
    showed `200`. Started with `-o "-c max_connections=200"`, it streamed with replay not paused; `pg_settings` showed
    `200`, source `command line`, `pending_restart = false`; the file's row (`150`) had `applied = false` and error
    "setting could not be applied".
12. While a standby was paused as in check 10: it kept receiving and flushing WAL (receive position equal to the
    writer's flush position, replay position unchanged, receiver `streaming`); as the writer's only synchronous standby
    it stayed `sync`, and a commit with `synchronous_commit = on` succeeded. `postgres -C max_connections` with
    `max_connections = 'nonsense'` in a file exited 1 with `FATAL: configuration file ... contains errors`.

So check 11's start option makes §9.33 contract 1's error rule report an invalid value: an error entry whose parameter
is not pending a restart. Contract 5 below narrows that rule.

**Data model.** One stored record is added: the cluster parameters.

| Datum | Source of truth or derivable | Contract |
|---|---|---|
| Cluster parameters: PostgreSQL parameter name to value | Coordinator, one record per incarnation, `peegeeq/pg/<clusterId>/<incarnation>/postgresql`; authoritative | Names and values satisfy contract 1 when written and when read; a denied name, an invalid name, or a value that is not a string fails. Never adjusted (as OD-66) |
| Parameters revision | Coordinator metadata (Consul `ModifyIndex`) | Guards the edit. Not stored in the value |
| Managed file `peegeeq-cluster.conf` in the data directory | Derived: the rendering of the record (contract 1); written only by the supervisor | Replaced whole, never edited in place. No revision or time is written into it. Saved and restored with the other top-level `*.conf` files by a re-join (§9.32) |
| Include line `include_if_exists 'peegeeq-cluster.conf'` | Deployment: the last line of each node's `postgresql.conf` | Without it no entry of the file takes effect, and an apply with parameters fails (contract 4). A missing file is skipped (check 1) |
| Whether a node applied the record | Derived live: the file's content against the record's rendering; the file's `pg_file_settings` rows; `pg_settings.pending_restart` | Never stored |
| The writer's hot-standby values as a standby last replayed them: `max_connections`, `max_worker_processes`, `max_wal_senders`, `max_prepared_transactions`, `max_locks_per_transaction` | Derived live: the standby's `pg_controldata` (check 10) | Read before every start in recovery (contract 5) |
| The value a start would read from the files | Derived live: `postgres -D <dir> -C <name>` (check 11) | Read before every start in recovery |
| Start option `-c <name>=<value>` | Derived per start: the control-file value, for each of the five parameters whose control-file value is higher than the file's | Never stored. Observed afterwards as `pg_settings.source = 'command line'` |
| Parameters the supervisor sets itself: `synchronous_standby_names`, `primary_conninfo`, `primary_slot_name` | `postgresql.auto.conf` through `ALTER SYSTEM` (existing: OD-9, §9.22) | Denied in the record (contract 1) |

**Contracts.**

1. `PgClusterParameters` (record): a map of name to value, kept in name order.
   - A name is lower case: `[a-z_][a-z0-9_]*`, or a custom name `[a-z_][a-z0-9_]*(\.[a-z_][a-z0-9_]*)+`. A value is a
     string with no carriage return, line feed, or NUL.
   - Denied names, each because a contract of this design sets it, requires its value, or reads it from deployment
     configuration:
     - `synchronous_standby_names` (policy installation, OD-9);
     - `primary_conninfo` and `primary_slot_name` (follow, §9.22);
     - `synchronous_commit` and `fsync` (R-17; coordinator design §6);
     - `wal_level`, `wal_log_hints`, and `full_page_writes` (replication and rewind, §9.32; coordinator design §6);
     - `hot_standby` (the supervisor's SQL on a standby);
     - `max_slot_wal_keep_size` (deployment and observed, OD-27, §9.24);
     - `listen_addresses`, `port`, and `unix_socket_directories` (node endpoints and the supervisor's local socket,
       §9.28 row 12);
     - `data_directory`, `config_file`, `hba_file`, `ident_file`, and `external_pid_file` (file locations; the admission
       gate owns `pg_hba.conf`, §9.33);
     - `include`, `include_if_exists`, and `include_dir` (file directives);
     - `recovery_min_apply_delay`, the eight parameters of PostgreSQL 15's "Recovery Target" category
       (`recovery_target`, `recovery_target_action`, `recovery_target_inclusive`, `recovery_target_lsn`,
       `recovery_target_name`, `recovery_target_time`, `recovery_target_timeline`, `recovery_target_xid`), and
       `promote_trigger_file` (re-join, follow, and the lease; OD-76).
   - A name is checked part by part between the dots, not by one expression that repeats a group: in Java such an
     expression recurses once per repetition, and a stored name of 100 001 parts ended in a `StackOverflowError`
     (PP1).
   - `toJson` and `fromJson`: exactly the field `parameters`, an object of string values. An unknown or missing field,
     a value that is not a string, or a name or value that breaks the rules above fails.
   - `render()`: the line `# PeeGeeQ cluster-wide PostgreSQL settings, written by the PeeGeeQ supervisor. Do not
     edit: the supervisor replaces this file.` (changed in PP1 from a line that said "coordinator record", which a
     person reading the file on a server cannot interpret),
     then one line per parameter in name order, `name = 'value'`, with each single quote and each backslash in the
     value doubled (check 7).
2. `PgClusterConfiguration` gains `readParameters()`, `createParameters(parameters)`, and
   `updateParameters(expected, parameters)`, returning `PgClusterParametersRecord(revision, parameters)`, with the rules
   of §9.34 contract 3: an authoritative read; a create that fails when a record exists; an update that fails and
   changes nothing when the record moved; an unanswered request fails within the request deadline; every failure is a
   `PgClusterConfigurationException`. `PgClusterConfigurationContract` gains the cases, and
   `ConsulClusterConfiguration` binds them to the second key with the wire rules of §9.34 contract 4 (`?consistent`,
   `?cas=0`, `?cas=<revision>`, reply `true`, read back).
3. `PgConfigurationControl` gains the managed file:
   - `managedFile()`: the file's content, or empty when it does not exist.
   - `writeManagedFile(content)`: writes through the runner as
     `sh -c 'printf %s $1 | base64 -d > $2.tmp && mv -f $2.tmp $2' sh <content as base64> <path>`, then reads the file
     back and requires it equal to `content`. No argument contains a double quote, because Windows drops it from an
     argument (`PgConfigurationFiles`). The adapter refuses a data directory path outside `[A-Za-z0-9_./-]+` when it is
     constructed, because the path is unquoted.
   - `removeManagedFile()`: removes it and confirms it is gone.
   - `managedEntries()`: for each `pg_file_settings` row of the file, the name, `applied`, the error, and the
     parameter's `pending_restart` and `source` from `pg_settings`.
   Every failure is a `PgConfigurationException`, as in §9.33 contract 1.
4. `PgFailoverMonitor.applyParameters(parameters)`. Serialized. No lease and no receipt: the effect is observable (the
   file, the load time), as OD-28 and OD-34 decide for slot steps and §9.33 contract 2 for reload. Allowed under
   quarantine, as reload is (OD-61). Refused before any effect while PostgreSQL is stopped
   (`PgProcessControlException`), because the file cannot be checked without the server. Then:
   1. Render the record. When the file already holds the rendering, skip the write and continue with the reload in step 3.
   2. Keep the current content, or its absence. Write the rendering.
   3. Reload through §9.33 contract 1. A refusal for a whole-file error (check 6) or a reported invalid value (check 5)
      restores the kept content, or removes the file when there was none, and fails the call. After an invalid value
      the restore is followed by a reload; a failure of the restore or of that reload is attached to the failure.
   4. The record has parameters but the file has no `pg_file_settings` row: fail, "the include line is missing".
   5. Confirm each requested name exactly once with this file as its effective source, or its parameter pending a restart, or its parameter set on the command
      line (contract 5). Any other row fails the call and names it: another file overrides the value (check 3). The
      file is kept: its values are valid, and the failure shows the conflict.
   6. Return `PgParametersApplied(changed, pendingRestart)`: whether the file changed, and the names pending a restart.
5. Every start in recovery (`PgCtlProcessControl.startInRecovery` and the crash-recovery start of a rewind) reads the
   five control-file values and, through `postgres -C`, the five file values, and passes `-c <name>=<value>` for each
   parameter whose control-file value is higher (checks 8, 10, 11; fact 5). A failed or malformed read fails the start
   before `pg_ctl start`; an invalid value in a file fails `postgres -C` (check 12). `PgConfigurationFiles`'s `invalid`
   list leaves out a parameter whose `pg_settings.source` is `command line`: its file value cannot take effect until a
   start without the option, and that start's `postgres -C` reads it first.

**Danger, and the safety net.** One record edit reaches every member at its next apply: the blast radius is the
cluster. An invalid value would stop the next start of every member (§9.33 check 8); the apply reloads first and
restores the previous file on a rejection (contract 4.3), so a member keeps such a value only when its apply is
interrupted between the write and the restore. A raised hot-standby parameter that takes effect on the writer first,
at the writer's restart, pauses the replay of every standby that runs with a lower value (check 10); the
standby still flushes WAL and still counts as a synchronous standby (check 12), so commits succeed while its replay
stops. Whether a promotion of such a standby succeeds was not checked. A restart of that standby starts it with the
writer's value (contract 5), and a restart of every standby before the writer avoids the pause. Every parameter whose
value a contract of this design sets or requires is denied (contract 1). A parameter that bounds a resource, such as
`max_replication_slots` or `max_wal_senders`, is allowed; the effect of a value too low on the operations that need
it was not checked. Other parameters can still stop service, for example `default_transaction_read_only = on`.
Access control limits who edits: the record has its own key and its own write tokens, so a token that edits parameters
cannot change the lease timing.

**Conflict found, 2026-11-18.** Coordinator design §7 says "Use the single configuration contract in system design §5.4.
No second setting family." The record holds PostgreSQL's own parameters, not supervisor settings. PP2 adds the record
to system design §1.1 and §5.4, so that the single contract names it. Done on 2026-11-29; coordinator design §1.1,
§2, §3.3, and §7 name it too.

**Decisions of the implementer, 2026-11-18, under the owner's direction of 2026-11-13 to proceed without questions.
Reversible.**

- OD-69: the parameters are a second record under their own key, `peegeeq/pg/<clusterId>/<incarnation>/postgresql`, in
  the same port. Reason: the lease timing of §9.34 keeps its contracts and tests unchanged, the two records are applied
  by different steps (an acquisition and an apply), and separate keys let access control separate who may change the
  lease timing from who may tune PostgreSQL. Patroni keeps both in one key (§9.34 fact 1); that is a difference: an
  edit of both is two edits.
- OD-70: the parameters reach PostgreSQL through the managed file and a deployment include line, not `ALTER SYSTEM`.
  Reason: `postgresql.auto.conf` holds the supervisor's own three settings and any operator `ALTER SYSTEM`; a file that
  the supervisor replaces whole removes a parameter by leaving it out, can be compared with the record, and is not
  edited by `ALTER SYSTEM`. Patroni also writes its own file (fact 1); unlike Patroni, the supervisor does not rename or
  rewrite the deployment's `postgresql.conf`.
- OD-71: the denied names of contract 1 are refused, not replaced by defaults. Reason: OD-66; Patroni replaces a value
  that fails validation (fact 2), which changes a setting nobody asked for.
- OD-72: names are lower case and values are strings. Reason: PostgreSQL names are not case sensitive, so two keys that
  differ only in case would be one parameter; a string value renders one way.
- OD-73: no record means no managed parameters, and nothing is written; the caller does not apply. A record with no
  parameters renders a file with only its first line. Bootstrap writes no parameters record. Reason: the deployment's
  files then apply unchanged, as they do today; a record that disappears does not change a running node's
  configuration.
- OD-74: an overridden value fails the apply and keeps the file (contract 4.5). Reason: the value is valid; restoring
  the old file would hide which file overrides it, and the failure names it.
- OD-75: a start in recovery uses the control-file value when it is higher, as Patroni does (fact 5), and does not
  refuse. Reason: check 8 shows that a standby cannot start otherwise, so a refusal would leave the standby down after a
  writer restart. The option is visible as source `command line`. The resume of a paused replay (fact 5) is not
  adopted here: it shuts the standby down (check 11), and only a caller that then starts it, the supervisor loop, may
  do it.
- OD-76, 2026-11-21 (PP1, review finding 2): deny `recovery_min_apply_delay`, the eight recovery target parameters,
  and `promote_trigger_file`. Reason: the purpose of this design requires it, because contracts of this design depend
  on their values. `rewindOrRebuild` treats a re-join that does not reach `confirmCaughtUp` as failed and rebuilds.
  `follow` (§9.22) and the re-join need a standby that follows the new timeline. Only the lease holder may promote:
  PostgreSQL documents that a standby leaves recovery when the file `promote_trigger_file` names exists, so a record
  that names an existing file would promote a standby without the lease. The list is the "Recovery Target" category of
  `pg_settings` on PostgreSQL 15.13 (`logs/parameters-probe-recovery-names-20261121.log`). The denial is by exact name:
  `recovery_prefetch` and `recovery_init_sync_method` stay allowed. Static reading: none of the three effects was
  reproduced.
- OD-77, 2026-11-29 (PP3): each entry of `managedEntries()` also reports `pg_settings.sourcefile` of its parameter.
  Reason: review finding 1 shows that `pg_file_settings.applied` describes the files as they are, not what PostgreSQL
  applied, and recommends that PP4 confirms each entry by the file the setting in effect came from. Reporting it now
  keeps the port from changing again in PP4. The supervisor's local SQL already reads `pg_file_settings` at every
  reload (§9.33), so it needs no new right.
- OD-78, 2026-11-29 (PP3): the managed file is read as `base64` output; the adapter removes the line breaks and decodes
  the rest with the strict decoder, which refuses any character outside the alphabet. So its bytes are compared
  exactly, a final line break included, and no `-w` option is needed (BusyBox and GNU `base64` differ there). A missing file is the exit code 3 of `[ -e <path> ] || exit 3`; any other non-zero exit
  fails. Reason: the text output of `cat` passes through the command runner, which merges standard error into the
  output, so an error message could be read as file content.

**Dependency failure modes, each with a failing test before its code.**

| Dependency | Mode | Test class |
|---|---|---|
| Parameters value | each denied name; upper case, empty, and malformed names; a custom name; a value with a line feed, a carriage return, or NUL; a non-string value; unknown or missing field; round trip; rendering of a quote and a backslash | `PgClusterParametersTest` (core) |
| Settings port, parameters, every adapter | absent record; create and read back; second create refused; update at the read revision; update after another edit refused and nothing changed; malformed stored value; stored denied name; unanswered request; unreachable service | `PgClusterConfigurationContract` through its Consul binding |
| Consul wire, parameters key | read without a known leader; read filtered by ACLs; write answered `false`; token without write on the parameters key, and the timing token on it | `ConsulClusterConfigurationIntegrationTest` |
| Managed file through the runner | absent; written and read back; a quote, a backslash, and a double quote in a value; read back different; command failure; no result; data directory path with a space refused at construction; entries of an applied, an overridden, a pending, and an invalid row | `PgSqlConfigurationControlIntegrationTest` |
| Apply | reloadable value in effect; postmaster value pending; unchanged file not rewritten; parameter removed; unknown parameter restored and refused; invalid value restored, reloaded, and refused; missing include line; overridden by `ALTER SYSTEM`; stopped server; quarantine | `PgParameterApplyIntegrationTest` (new) |
| Start in recovery | control-file value higher: started with the option, streaming; equal: no option; invalid file value: start refused before `pg_ctl start`; `pg_controldata` failure; the start option's row is not an invalid value | `PgCtlProcessControlIntegrationTest`, `PgConfigurationFilesIntegrationTest` |

**Order of work.** PP1: `PgClusterParameters` (contract 1, core tests). PP2: the port's parameters operations, the
contract cases, and the Consul binding (contract 2). PP3: the managed file in `PgConfigurationControl` (contract 3).
PP4: `applyParameters` (contract 4). PP5: the start in recovery and the narrowed `invalid` list (contract 5). Each:
tests and stubs that fail with "not implemented", red, implementation, green, mutation probes with SHA-256 records, the
touched classes, core, and guards last. The design documents change in PP2 and PP5: system design §1.1 (a row for the
cluster parameters) and §5.4, coordinator design §1.1 and §3.3.

**Review findings, 2026-11-20.** Found by a review of this section before PP1. Finding 2 concerns contract 1's
denied names, so PP1 decides it. Finding 1 concerns contract 4, so PP4 decides it.

1. `pg_file_settings.applied` describes the files as they are now, not what PostgreSQL applied. Run on a throwaway
   `postgres:15.13-alpine3.20` container on the owner's workstation (local Docker 29.9.3), log
   `logs/parameters-probe-filesettings-20261120.log`: with `work_mem = '8MB'` written to `peegeeq-cluster.conf` and no
   reload, the file's row had `applied = t` and no error, while `work_mem` in effect was `4MB` (`pg_settings.source`
   `default`) and the load time had not changed. After a reload, `pg_settings` showed `8192` with source
   `configuration file` and the managed file as `sourcefile`. Consequence for contract 4: an apply interrupted after
   step 2's write and before step 3's reload leaves a file that holds the rendering. The next apply takes step 1's
   shortcut, skips the reload, passes step 5 on `applied`, and returns success with none of the values in effect.
   Recommendation: the shortcut skips only the write, and the reload still runs. Step 5 confirms each entry through
   `pg_settings`: `sourcefile` is the managed file, or `pending_restart`, or source `command line`. Patroni compares
   with `pg_settings` (fact 4). `sourcefile` is visible only to a superuser or a member of `pg_read_all_settings`. The
   supervisor's local role must have one of them, and PP4 must check this.
2. Static reading, not reproduced: contract 1 allows parameters that change replay on a standby.
   `PgFailoverMonitor.rewindOrRebuild` treats a rewind that does not end in `confirmCaughtUp` as failed, and rebuilds,
   which removes the data directory. If `recovery_min_apply_delay` is longer than the re-join budget, every re-join
   becomes a rebuild, and the rebuild then fails the same check. `recovery_target_timeline` other than `latest` stops
   a standby from following the new timeline after a promotion, which `follow` (§9.22) and the re-join depend on.
   Whether the other recovery target parameters (`recovery_target`, `_lsn`, `_name`, `_time`, `_xid`, `_action`,
   `_inclusive`) stop a standby's replay in PostgreSQL 15 was not checked. Recommendation: deny
   `recovery_min_apply_delay` and the `recovery_target*` family in contract 1. Contract 1's purpose already requires
   this: a contract of this design depends on their values. Decided in PP1 as OD-76, which also denies
   `promote_trigger_file`.

**Not decided here.** Who reads the record and calls `applyParameters`, and when (the supervisor loop), including the
apply before a start. The resume of a paused replay and the start that follows it (the supervisor loop). How an
operator reaches `updateParameters` (answer 13). Restarting every member in turn, standbys before the writer
(§9.33, "Not decided here"). `pg_hba` and `pg_ident` content in the coordinator, which Patroni has (fact 3): the
admission gate owns `pg_hba.conf`.

**Owner decision, 2026-12-20.** Allow shell commands and code loading in the cluster parameters, subject to
the existing contract 1 restrictions. Examples include `archive_command`, `restore_command` and
`shared_preload_libraries`. Treat permission to write this key as permission to execute code as the PostgreSQL
operating system user on every node. PP4 must preserve that trust boundary.

**PP1 status, 2026-11-21.** Built: `PgClusterParameters` (contract 1, OD-76) and its core test
`PgClusterParametersTest` (16 cases), committed in `1c9697d9` (2026-11-21 18:03). Nothing outside tests uses it. Owner's workstation, local Docker 29.9.3 used only
for the name list of OD-76. Logs under `logs/`:

| Step | Evidence |
|---|---|
| Red, against the stub | `rebuild-peegeeq-pg-failover-pp1-stub-20261121.log` BUILD SUCCESS; `peegeeq-pg-failover-pp1-red-20261121.log`: 15 run, 8 failures, 4 errors, each a missing check or "not implemented". `parametersNextToTheDeniedNamesAreAllowed`, `aCustomNameWithADotIsAllowed`, and `anEmptyValueAndOtherCharactersAreAllowed` passed on the stub, which accepts everything; probes 147, 146, and 148 are their red |
| Green | `rebuild-...-pp1-impl-`, `-pp1-green-`: 15 of 15 |
| Long name | An IDE warning (S5998) on the name expression `[a-z_][a-z0-9_]*(\.[a-z_][a-z0-9_]*)*`. Test `aNameWithManyPartsIsCheckedWithoutAStackOverflow` added: `-pp1-longname-red-`, 16 run, 1 error, `java.lang.StackOverflowError` in `java.util.regex.Pattern$Loop`. The check now matches each part between the dots: `rebuild-...-pp1-impl2-`, `-pp1-green2-`: 16 of 16 |
| Probes 132 to 137 | On the first version, SHA-256 `034777CA...03D17FA0` (`-pp1-mutation-sha-before-`). The first run of 132 used a class the IDE had compiled into `target/` (Maven printed "Nothing to compile"); it was repeated with `clean`, and every later probe ran `mvn clean test`. 132 the name check, 133 the denied check, 134 `promote_trigger_file` dropped from the list, 135 the value check, 136 the NUL clause alone, 137 the sorted copy: each guarding test failed with the message of its own behaviour |
| Probes 138 to 149 | On the revised version, SHA-256 `2B89B3EF...CA33246B` before (`-pp1-mutation-sha-before2-`) and after (`-pp1-mutation-sha-after-`). 138 the part check, 139 the empty last part (`work_mem.`), 140 the exact field set, 141 the object check, 142 the string check, 143 the backslash doubling, 144 the quote doubling, 145 the header line, 146 names with a dot refused, 147 denial by the prefix `recovery`, 148 empty value and tab refused, 149 the unmodifiable wrapper: each guarding test failed with the message of its own behaviour. Logs `-pp1-mutation132-` to `-149-20261121.log` |
| Core | `rebuild-...-pp1-final-` BUILD SUCCESS; `-pp1-core-`: 13 classes, 452, 0 failures (436 plus 16) |
| Guards | `peegeeq-test-support-guards-pp1-20261121.log`: 14 classes, 77, 0 failures; again after these document edits, `-guards-pp1-docs-`: 14 classes, 77, 0 failures |

The banned-pattern grep of `.claude/CLAUDE.md` step 5 over the two new files found no match. Probes 133 to 137 ran on
the first version; the code they changed is the same in the revised version, apart from the constant `PARAMETERS`
renamed `FIELD`. Not run: any integration class, because nothing outside the new test uses the value.

After the probes, the comments of both files were corrected, and no code changed. They had said that the coordinator
stores the record and that each supervisor renders it into its managed file. No code does either: storage is PP2, the
file is PP3. The production file's SHA-256 therefore differs from the probe record. `rebuild-...-pp1-javadoc-`
BUILD SUCCESS; `-pp1-javadoc-`: 16 of 16.

**PP2 status, 2026-11-29.** Built: contract 2. `PgClusterConfiguration` gains `readParameters()`,
`createParameters(parameters)`, and `updateParameters(expected, parameters)`; `PgClusterParametersRecord(revision,
parameters)` is new; `ConsulClusterConfiguration` binds them to `peegeeq/pg/<clusterId>/<incarnation>/postgresql`.
The adapter's read, write, read-back, and revision checks are now one copy shared by the two records; the settings
messages are unchanged except the read-back message, which now names the record twice ("... read back differ from the
cluster settings written"). Nothing outside tests calls the parameters operations. Design documents changed: system
design §1.1 (a row for the cluster parameters) and §5.4; coordinator design §1.1, §2, §3.3, §7, and its build status
line. All runs on the Jenkins host clone `/var/lib/jenkins/verify-cg/repo` at `7e61f3b2` with the PP2 files copied in
and their SHA-256 compared with the workstation's; Temurin 27, Consul 1.22.1. Logs under `logs/`, named
`pp2-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Red, against the stubs | `pp2-red-build-` BUILD SUCCESS; `pp2-red-`: `ConsulClusterConfigurationIntegrationTest` 50 run, 15 failures, 7 errors. The 22 are the new parameters cases, each failing on the stub's `UnsupportedOperationException` "not implemented" where the port's exception or a result was expected. The 27 earlier cases passed. `aTokenThatWritesOnlyTheParametersCannotWriteTheTiming` passed on the stub: it writes the settings record, which was already built, and Consul's ACLs refuse it; it is existing coverage of the key separation |
| Green | `pp2-green-build-` BUILD SUCCESS; `pp2-green-`: 50 of 50 |
| Test added before the probes | `aParametersUpdateThatReadsBackOtherParametersFails`: the probe plan showed that no case guarded the read-back check of an update. `pp2-green2-`: 51 of 51. Its red is probe 155 |
| Probes 150 to 156 | `pp2-mutation150-` to `-156-`, summary `pp2-mutations-`; SHA-256 of `ConsulClusterConfiguration.java` `18711c6e...1f0dda1e` before and after (`pp2-mutation-sha-before-`, `-after-`), equal to the workstation file. 150 `readParameters` reads the settings key: 16 cases failed, among them the malformed, denied-name, and non-string reads and the key check. 151 the parameters key renamed: 14 failed, three read-back cases on the key check and eleven cases on the real Consul with HTTP 403, because the tokens grant only the designed key. 152 create with `cas=1`: 7 failed, "a record already exists". 153 update with `cas=0`: 4 failed, among them "An update created parameters that did not exist". 154 create without the read-back check: `aWrittenParametersRecordThatReadsBackOtherParametersFails`. 155 update without the read-back check: `aParametersUpdateThatReadsBackOtherParametersFails`. 156 update without the revision-advance check: `aParametersUpdateWhoseReadBackDoesNotAdvanceTheRevisionFails`. Each guarding case failed on its own rule |
| Touched classes | `pp2-final-build-` BUILD SUCCESS; `pp2-touched-`: `ConsulClusterConfigurationIntegrationTest` 51, `PgBootstrapIntegrationTest` 11, `PgBootstrapServingIntegrationTest` 15, 0 failures. The two bootstrap classes read and create the settings record through the refactored adapter |
| Core | `pp2-core-`: 13 classes, 452, 0 failures |
| Guards | `pp2-guards-`: 14 classes, 77, 0 failures, after the last test edit; `pp2-guards2-`, again after this record |

**As built, where the code and tests differ from the design text above.**

- The contract has three cases the failure-mode table does not list: the two records are separate (writing the
  parameters neither creates nor changes the settings record), a stored value that is not a string fails the read, and
  an update from an older read is refused. The binding has four: a token that only reads the parameters key cannot
  write it; a token that writes only the settings key can neither read nor write the parameters key; a token that
  writes only the parameters key cannot write the settings key (OD-69's reason, checked against Consul's ACLs); and
  missing arguments are refused before sending, with the port's exception and one ERROR line each.
- A `null` parameters argument is refused by `Objects.requireNonNull` before any request. Without that call the
  adapter still throws before sending, from `parameters.toJson()`, so no probe can separate the two; no probe was run
  for it.
- `?consistent`, the known-leader and ACL-filter checks, the cardinality, revision, and value checks of a read, and
  the refused-status check are one copy shared with the settings record. CC2's probes 115 to 127 guard that copy
  through the settings cases; the parameters cases for the leader and filter checks also pass through it.

**PP3 status, 2026-11-29.** Built: contract 3, with OD-77 and OD-78. `PgConfigurationControl` gains
`MANAGED_FILE`, `managedFile()`, `writeManagedFile(content)`, `removeManagedFile()`, and `managedEntries()`;
`PgManagedEntry(name, applied, error, pendingRestart, source, sourceFile)` is new; `PgSqlConfigurationControl`
implements them through `sh` and SQL, and its constructor refuses a data directory path outside `[A-Za-z0-9_./-]+`.
Nothing outside tests calls the managed-file operations. Same host clone and method as PP2; logs `pp3-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Red, against the stubs | `pp3-red-build-` BUILD SUCCESS; `pp3-red-`: `PgSqlConfigurationControlIntegrationTest` 28 run, 9 failures, 5 errors, each one of the 14 new cases on "not implemented" or the missing path check; the 14 earlier cases passed |
| Green | `pp3-green-build-`, `pp3-green-`: 28 of 28 |
| Test added before the probes | `aRemovalThatLeavesTheFileInPlaceFails`: the removal's "still exists" check had no case that could fail it, because the real `rm` always removes the file. The removal command runs as `echo` through `EchoInsteadCommandRunner`. `pp3-green2-`: 29 of 29. Its red is probe 159 |
| Probes 157 to 164 | Each run on the 15 managed-file cases, `pp3-mutation157-` to `-164-`, summary `pp3-mutations-`; SHA-256 of `PgSqlConfigurationControl.java` `324c469a...aece7b80` before and after, equal to the workstation file. 157 absence by exit 3: the absent-file and removal cases fail with "exit 3". 158 read-back check of a write: `aWriteWhoseReadBackDiffersFails`. 159 removal confirmation: `aRemovalThatLeavesTheFileInPlaceFails`. 160 line breaks not removed before the strict decoder: 5 cases, "Malformed configuration observation" on BusyBox's 76-column output. 161 path check: the construction case. 162 entries of other files: the absent-file and entries cases. 163 `sourcefile` not reported: the entries case. 164 `pending_restart` not reported: the entries case. Each guarding case failed on its own rule |

**As built (PP3).**

- `managedFile()` and the removal need no running server; `managedEntries()` does, and fails on a stopped one.
- The content travels as one command argument. Linux limits one argument to 128 KiB (`MAX_ARG_STRLEN`), so a rendering
  larger than about 96 KiB before `base64` would fail the write with the runner's error. A rendering of every
  PostgreSQL 15 parameter is far below that; no check was added, and no test covers it.
- The temporary file `peegeeq-cluster.conf.tmp` of a write that failed after the redirect stays in the data directory.
  PostgreSQL does not read it, and the re-join's `*.conf` copy does not match it.

**PP5 status, 2026-11-29.** Built: contract 5 for both starts in recovery. `PgCtlProcessControl.startInRecovery` and
the crash-recovery start before a rewind read the five values from `pg_controldata` and, through `postgres -D <dir>
-C <name>`, from the files, and pass `-c <name>=<control-file value>` for each parameter whose control-file value is
higher. A failed or malformed read refuses the start before `pg_ctl start`. Not built: the narrowed `invalid` list of
contract 5. A probe showed that it changes nothing, so it was removed again (see "As built (PP5)"). Same host clone and
method; logs `pp5-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Red, on the unchanged production files | `pp5-red-main-unchanged-` (empty diff of the two production files); `pp5-red-build-` BUILD SUCCESS; `pp5-red-`: `PgCtlProcessControlIntegrationTest` 16 run, 3 failures, 1 error: the higher control-file value (`pg_ctl start failed with exit 1`), the invalid file value (failed at `pg_ctl start`, not before it), the crash recovery before a rewind ("Starting PostgreSQL in recovery to complete crash recovery failed with exit 1"), and the unreadable control file (the start succeeded). `aRecoveryStartWithEqualValuesPassesNoOption` passed on the old code; probe 165 is its red. The reload case of `PgSqlConfigurationControlIntegrationTest` failed at its start. The server's own log of the failed starts was not read |
| Green | `pp5-green-build-`, `pp5-green-`: `PgCtlProcessControlIntegrationTest` 16 of 16, `PgSqlConfigurationControlIntegrationTest` 30 of 30 |
| Probes 165 to 170 | On the six contract-5 cases, `pp5-mutation165-` to `-170-`, summary `pp5-mutations-`; SHA-256 before and after equal: `PgCtlProcessControl.java` `a9ea4366...fc13472`, `PgConfigurationFiles.java` `7e007114...bbdf354b5` (the narrowed version). 165 an option also for an equal value: the equal-values case (5 options passed). 166 no option ever: the higher-value, crash-recovery, and reload cases. 167 the exit code of `postgres -C` not checked: the invalid-value case ("Malformed value of max_connections"). 168 the crash-recovery start without the options: the crash-recovery case. 170 the control-file value read as 0: the higher-value, crash-recovery, unreadable, and reload cases. **169, the command-line exclusion removed from the `invalid` list: no case failed** |
| Module, after PP2, PP3, and PP5 | `pp5-final-build-` BUILD SUCCESS; the renamed reload case `pp5-green2-` 1 of 1; `pp5-files-restored-` empty (`PgConfigurationFiles` equal to `7e61f3b2`). Integration tier of `peegeeq-pg-failover`, `pp-module-integration-`: 27 classes, 478 tests, 0 failures, errors, or skips. Core, `pp-module-core-`: 13 classes, 452, 0 failures |
| Probe after 169 | `pp5-cmdline-probe-` (throwaway `postgres:15.13-alpine3.20` container on the host): control file 150, files 100, start with `-o "-c max_connections=150"`. Before a reload: `pg_settings` 150, source `command line`, `pending_restart` false; the files' row `applied = f`, error "setting could not be applied". After `pg_ctl reload`: the same row, and `pending_restart` **true**. The check 11 shape (files 150, command line 200) gave the same row error before a reload |

**As built (PP5).**

- The narrowed `invalid` list is not built. `PgSqlConfigurationControl.reload()` reads the list only after the reload,
  when PostgreSQL already reports the parameter pending a restart, and the list leaves out a parameter pending a
  restart. Before a reload the list is read only by `reload()`'s first check, which uses `rejected` and `hba`, not
  `invalid`. The change had no effect, so it was removed (`PgConfigurationFiles` is unchanged from `7e61f3b2`). The
  reload case now asserts what PostgreSQL 15.13 does: the reload succeeds and reports `max_connections` pending a
  restart (`aReloadAfterARecoveryStartWithTheControlFileValueSucceedsAndReportsItPending`).
- **Danger found, for the supervisor loop.** After a start in recovery with the control file's value, a reload reports
  the parameter pending a restart, and a restart does not clear it: the next start in recovery passes the same option
  while the control file holds the higher value. A loop that restarts a node whenever `pending_restart` is set
  (`PgFailoverMonitor.restart` with `onlyIfPending`) would restart that standby on every pass. What is lost: the
  standby's availability and replay, repeatedly. Trigger: the writer raised a hot-standby parameter that the standby's
  files give lower. Blast radius: every standby in that state. Detectability: `pending_restart` stays true, and the
  postmaster start time changes on every pass. Safety net: none; nothing calls `restart` outside tests today.
  Severity: ERROR (availability). The supervisor loop must not treat this parameter as a restart reason, or the
  cluster parameters (PP4) must raise the files' value to the writer's. Recorded for the supervisor loop.
- The value of each parameter is read with one `postgres -C` call, five calls per start in recovery, inside the start's
  command budget. Output with anything but the number (a log line on standard error) refuses the start.

### 9.36 Phase 7b.3: Status and Metrics Endpoints (Owner Answer 13), 2026-11-29 (design)

Owner answer 13 (§9.28, row 13; §9.20 row 17): `/cluster`, `/history`, a node status endpoint, and `/metrics`, as
Patroni has them. §9.28 row 13 leaves the placement to this design and names the conflict: the sidecar answers only
`/primary` (sidecar guide §1.1, "Other paths: 404"), and the supervisor has no HTTP server.

**Purpose.** An operator, and a monitoring system, can see what each supervisor sees without a shell on the node: this
node's process, role, grant, quarantine, and scheduled restart; the cluster's writer, lease generation, policies, member
positions, and cluster-wide records; the timeline history; and the same facts as Prometheus metrics. Success: every
answer is read live from the source that owns the fact; a source that cannot be read makes the answer fail and names
the source, never an older or partial success; reading changes nothing; and an endpoint that has no authentication is
reachable only from the node itself.

**Sources read, 2026-11-29.** Patroni REST API page (`rest_api.html`, read through a fetch agent; the agent's report is
the evidence, the page was not quoted in full): the fields of `/patroni`, `/cluster`, `/history`, and `/metrics`; the
page says nothing about authentication or access control. The sidecar guide in full. The code of `PgLeaseCoordinator`,
`PgControlRecord`, `PgMemberPositions`, `PgClusterConfiguration`, `PgLocalStateStore`, `PgWriterGrant`,
`PgQuarantine`, `PgScheduledRestart`, `PgNodeConfig`, `PgProcessControl`, `PgConfigurationControl`, and
`PgDurabilityControl`.

Facts the design rests on:

1. Patroni serves these endpoints from its own agent, beside the health checks. Its `/history` rows are the timeline,
   the switch LSN, the reason, and a timestamp, "very similar to the content of history files in the pg_wal
   directory". Its `/metrics` is Prometheus text with `scope` and `name` labels on every sample.
2. Every fact these endpoints report is held by a port or a store of `peegeeq-pg-failover`: the control record (lease
   port), member positions (positions port), cluster settings and parameters (configuration port), grant, quarantine,
   and scheduled restart (local store), process state (process control), and server settings (configuration
   control). The sidecar holds none of them.
3. The local store runs one operation at a time in submission order, so a status read waits behind a store write
   and never interleaves with it.

**Data model.** Nothing is stored. Every field is derived per request.

| Datum | Source of truth or derivable | Contract |
|---|---|---|
| Node status (`/node`) | Derived: `PgNodeConfig`, process status, server settings when running, grant, quarantine, scheduled restart | One request reads each source once. A stopped server has no settings; that is reported as stopped, not as a failure |
| Cluster status (`/cluster`) | Derived: the control record, the member positions, the cluster settings record, the cluster parameters record, `PgNodeConfig` membership and tags | A missing record is reported as absent; a failed read fails the answer |
| Timeline history (`/history`) | Derived: PostgreSQL's timeline history files of the local server, read through SQL | Requires a running server. Patroni's timestamp is not available from the files; it is left out |
| Metrics (`/metrics`) | Derived from the node and cluster status | Prometheus text format 0.0.4, labels `cluster`, `incarnation`, `node` |
| Listen address and port | Deployment configuration of the status server | A loopback address only (OD-80) |

**Contracts.**

1. `PgStatusServer`: one Vert.x HTTP server per supervisor, given the node configuration and the ports and store
   above. `start()` binds the configured loopback address and port and fails when the address is not loopback or the
   bind fails; `stop()` closes the server and fails when the close fails. It owns no port or store and closes none.
2. Routes: `GET /node`, `GET /cluster`, `GET /history`, `GET /metrics`. Any other path is 404; any other method on a
   route is 405. No route changes state.
3. One end-to-end deadline per request, the node's request timeout. Every source of an answer is read; a failed or
   late source makes the answer 503 with a JSON body that names each failed source and its cause. No answer is
   cached. Every response carries `Cache-Control: no-store`.
4. Each failed request is logged once at ERROR with the failed sources: an operator who cannot read the node's state
   is a visible fault, and the log is the only trace when no monitor reads the 503.

**Decisions of the implementer, 2026-11-29, under the owner's direction of 2026-11-13 to proceed without questions.
Reversible.**

- OD-79: the endpoints are served by the supervisor (`peegeeq-pg-failover`), not by the sidecar. Reason: fact 2; the
  sidecar would need the supervisor's ports, store, and credentials, and its contract is a read-only eligibility
  check. Patroni also serves them from the agent (fact 1).
- OD-80: the status server binds a loopback address only, and refuses any other address. Reason: these endpoints have
  no authentication, and they expose the cluster's membership, writer, positions, and PostgreSQL parameters. Remote
  access requires the policy below. A node-local scraper or an operator on the node can use the loopback listener.
- OD-81: the operator's edit endpoints (Patroni's `PATCH /config`, `POST /switchover`, `POST /restart`, and the
  others) are not built here. Reason: each one changes the cluster, and needs authentication before it can be
  exposed; §9.34 and §9.35 name this answer as the operator's way to `update` and `updateParameters`, which stays open.
- OD-82: `/history` reads PostgreSQL's history files (`pg_ls_dir('pg_wal')` and `pg_read_file`), not a coordinator
  record. Reason: the files are the source of truth for the timelines; a coordinator copy would be stored derivable
  data. The timestamp Patroni adds is not in the files and is left out.
- OD-85 (ST3): the read is `PgConfigurationControl.timelineHistory()`, beside `managedEntries()`. Reason: it is an
  observation of the local server's files through the same local SQL, and this port has one implementation and no
  test wrapper, so no other class changes. The newest history file holds the whole chain of earlier timelines, so
  only that file is read; on the first timeline there is none, and the history is empty.

**Owner decision, 2026-12-20.** Remote reads require a bearer token over TLS. Edits require mutual TLS.
This includes configuration changes, switchover and restart. Keep ST1 to ST4 on loopback until remote
authentication is implemented and tested.

**Dependency failure modes, each with a failing test before its code.**

| Dependency | Mode | Test class |
|---|---|---|
| HTTP server | non-loopback address refused; bind failure; stop; unknown path 404; wrong method 405 | `PgStatusServerIntegrationTest` |
| Node sources | running writer; stopped server; quarantine; grant; scheduled restart; process control failure; store failure; settings failure | `PgStatusServerIntegrationTest` |
| Cluster sources | no control record; owned record; positions; settings and parameters records; coordinator unreachable; malformed record | `PgStatusServerIntegrationTest` (Consul) |
| History | first timeline (no history file); after a promotion; stopped server; malformed file | `PgStatusServerIntegrationTest` |
| Metrics | text format, labels, and values for a writer and a stopped node; a source failure answers 503 | `PgStatusServerIntegrationTest` |
| Deadline | a source that never answers ends the request with 503 within the deadline | `PgStatusServerIntegrationTest` |

**Order of work.** ST1: the server and `/node`. ST2: `/cluster`. ST3: `/history`. ST4: `/metrics`. Each: tests and
stubs that fail with "not implemented", red, implementation, green, mutation probes with SHA-256 records, core, and
guards last. The design documents change in ST1: system design §1.1 component table and coordinator design §2.

**ST1 status, 2026-11-29.** Built: `PgStatusServer` (builder; `start`, `stop`, `actualPort`) and `GET /node`. The JSON
holds `clusterId`, `incarnation`, `nodeId`, `state` (`running` or `stopped`), `watchdogMode`, `tags`, `grant`,
`quarantine` (its reason), and `scheduledRestart`, and, while PostgreSQL runs, `postgresRole` (`primary` or `standby`),
`postmasterStartMicros`, `serverVersion`, and `pendingRestart`. A failed source answers 503 with
`{"failed": [{"source", "error"}]}` and one ERROR line "Status request failed: ...". Test helper
`NeverAnsweringCommandRunner` (a runner whose command never completes, for the deadline case). Nothing outside tests
constructs the server. Host clone as before; logs `st1-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Red, against the stub | `st1-red-build-` BUILD SUCCESS; `st1-red-`: `PgStatusServerIntegrationTest` 12 run, 2 failures, 10 errors, each on "not implemented" or the missing loopback and missing-source checks |
| Green | `st1-green-`: 11 of 12; the one error was a test fault (the case read the port after it stopped the server). Fixed, and the store case widened before the probes so that all three store reads must be named (`grant`, `quarantine`, `scheduledRestart`); `st1-green2-`: 12 of 12 |
| Probes 171 to 182 | `st1-mutation171-` to `-182-`, summary `st1-mutations-`; SHA-256 of `PgStatusServer.java` `127fa3c9...0a914c53f` before and after, equal to the workstation file at that step. 171 loopback check; 172, 173, 174, 181, 182 each source's failure entry (process, settings, grant, quarantine, scheduled restart); 175 the request deadline (the client timed out after 10 s); 176 `Cache-Control: no-store` (5 cases); 177 the GET-only check (405); 178 settings read only on a running server; 179 the standby role; 180 a missing source refused by name. Each guarding case failed on its own rule |

**ST2 status, 2026-11-29.** Built: `GET /cluster`, and the builder's required `lease`, `positions`, and
`clusterConfiguration`. The JSON holds `clusterId`, `incarnation`, `members` (in membership order, each with `nodeId`,
`tags`, and its published `position` with `timeline` and `lsn`, or null), `control` (`name`, `generation`,
`revision`, `owned`, and the `intent`; the lease holder's session identifier is not shown), `clusterSettings`, and
`clusterParameters` (each `revision` and `values`, or null). Failed sources are named `control`, `positions`,
`clusterSettings`, and `clusterParameters`. The test class now runs a Consul 1.22.1 server and gives each test its own
incarnation. Logs `st2-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Red | `st2-red-`: 15 run, 3 failures, the three `/cluster` cases ("No such status endpoint: /cluster"); the 12 ST1 cases passed with the new fixture. `aMissingSourceIsRefusedByName` passed on the stub, whose builder already held the three new checks; probe 189 is the red of those checks |
| Green | `st2-green-build-`, `st2-green2-`: 15 of 15 |
| Probes 183 to 191 | `st2-mutation183-` to `-191-`, summary `st2-mutations-`; SHA-256 of `PgStatusServer.java` `46cb69f3...cade7c73` before and after. 183 to 186 each cluster source's failure entry; 187 `owned`; 188 the member position; 189 a missing `lease`; 190 the `/cluster` dispatch (3 cases); 191 the parameter values. Each guarding case failed on its own rule |

**ST3 status, 2026-11-29.** Built: `PgConfigurationControl.timelineHistory()` (OD-85), `PgTimelineSwitch(timeline,
switchPosition, reason)`, and `GET /history`, which answers `{"history": [{"timeline", "switchPosition", "reason"}]}`,
oldest switch first, or 503 naming `history`. The adapter reads the newest `pg_wal/<8 hex>.history` file through
`pg_read_file` and skips blank lines and `#` lines. Logs `st3-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Red | `st3-red-`: the four adapter cases and the two server cases, 6 run, 6 failed on "not implemented", the stub's exception type, or "No such status endpoint: /history" |
| Green | `st3-green-build-`, `st3-green2-`: `PgSqlConfigurationControlIntegrationTest` 34 of 34, `PgStatusServerIntegrationTest` 17 of 17 |
| Probes 192 to 197 | On the six cases, `st3-mutation192-` to `-197-`, summary `st3-mutations-`; SHA-256 before and after equal: `PgSqlConfigurationControl.java` `f1e03a4d...9f73633e`, `PgStatusServer.java` `c49b0aa4...91b95262`. 192 the oldest file read instead of the newest: the two-promotion case. 193 every timeline read as 1: the same. 194 the `/history` dispatch: both server cases. 195 the source failure not named: the stopped case. 196 the route: both server cases. 197 the reason dropped: the two-promotion and server cases |

**ST4 status, 2026-11-29.** Built: `GET /metrics`, Prometheus text 0.0.4 (`text/plain; version=0.0.4;
charset=utf-8`), ten gauges, each with `# HELP` and `# TYPE` lines and the labels `cluster`, `incarnation`, and `node`:
`peegeeq_pg_postgres_running`, `_primary`, `_standby`, `_postmaster_start_time_seconds`, `_server_version`,
`_pending_restart`, `_quarantined`, `_writer_grant_open`, `_cluster_unlocked`, `_lease_generation`. Both the node and
the cluster answers are read; a failed source fails the scrape with 503, so that a scraper never reads zeros as a
stopped node. `_primary` is the writable role only; its help text says it is no proof of the writer lease. Logs
`st4-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Red | `st4-red-`: 3 run, 3 failures, "No such status endpoint: /metrics" |
| Cases added before green | The writer case now also opens a grant and sets a parameter pending a restart, and `aStandbyHasStandbyMetrics` is new, because no case could fail a probe that forced `_writer_grant_open`, `_pending_restart`, or `_standby` to 0. Their red is probes 202, 204, and 206 |
| Green | `st4-green-build-`, `st4-green2-`: `PgStatusServerIntegrationTest` 21 of 21 |
| Probes 198 to 209 | On the four metrics cases, `st4-mutation198-` to `-209-`, summary `st4-mutations-`; SHA-256 of `PgStatusServer.java` `7c1df9ad...19466c8dda` before and after. 198 the route; 199 the content type; 200 `_postgres_running` inverted; 201 `_primary`; 202 `_standby`; 203 the start time; 204 `_pending_restart`; 205 `_quarantined`; 206 `_writer_grant_open`; 207 `_cluster_unlocked`; 208 `_lease_generation`; 209 a failed source no longer failing the scrape. Each failed at least one metrics case |

**Not checked for ST1 to ST4.** A request while the supervisor's other operations run; and
the timestamp column of Patroni's `/history`, which the files do not hold (OD-82).

**Prometheus scrape, checked 2026-12-14 by a probe.** A probe class, not committed
(`logs/PgStatusServerPrometheusProbeTest-host-20261214.java`), ran on the Jenkins host clone with the fixture of
`PgStatusServerIntegrationTest`: a running writer holding the lease, an open grant, and `max_connections` pending a
restart. A real Prometheus server (`prom/prometheus:v3.5.0`, on the host network so that it reaches the loopback
address) scraped `/metrics` every second. Prometheus reported the target `up` with an empty `lastError` (scrape 0.17
s); `promtool check metrics` on the live body exited 0 with no message; and each of the ten gauges read back through
the query API with its value and the labels `cluster`, `incarnation`, `node`, and `job`. Log
`logs/prometheus-probe-host-20261214.log`: 1 of 1. The probe file was removed from the clone after the run, and no
probe container was left. The owner approved the shared Prometheus image constant on 2026-12-20.

**Permanent scrape test contract.** The node and cluster sources above supply all ten gauges. The test queries
Prometheus for one series per gauge and checks the writer's identity, labels and values. No new field is stored.
Container startup, transport, malformed responses, a missing or unhealthy target, a missing or duplicate series,
a rejected exposition and cleanup failures must fail the test. Bound the wait for a successful scrape.

**Checked on the Jenkins host, 2026-12-20.** `PgStatusServerIntegrationTest.prometheusScrapesEveryWriterGauge`
uses `TestContainerImages.PROMETHEUS_IMAGE` (v3.5.0). Testcontainers forwards the loopback port to the scraper.
Prometheus reported the target up with no error and returned all ten gauges for the writer. The test also
ran `promtool check metrics`. All 22 status server cases passed in
`logs/7b3-host-metrics-check-metrics-20261220.log`.

### 9.37 Phase 7b.3: Callbacks (Owner Answer 14), 2026-11-29 (design)

Owner answer 14 (§9.28, row 14; §9.20 row 23): the callbacks `on_start`, `on_stop`, `on_restart`, `on_reload`, and
`on_role_change`, as Patroni has them; each failure is logged at ERROR, and none blocks the operation.

**Purpose.** A deployment can run its own command when the supervisor starts, stops, restarts, or reloads PostgreSQL,
or changes the node's role, for example to move a virtual address, tell a load balancer, or page an operator. Success:
the command runs after the effect it reports, with the event, the role, and the cluster; a command that fails, hangs,
or cannot start is logged at ERROR and never changes or delays the result of the operation; callbacks run one at a
time in the order of their events.

**Sources read, 2026-11-29.** §9.20 row 23. `PgFailoverMonitor` in full. Patroni's YAML configuration page
(`yaml_configuration.html`, section `postgresql.callbacks`, read through a fetch agent): "Patroni will pass the action,
role and cluster name"; `on_restart` runs "when the postgres restarts (without changing role)"; `on_role_change` runs
"when the postgres is being promoted or demoted"; the separate `before_stop` "runs synchronously, as opposed to a
callback". The page does not state the order of the arguments, whether Patroni waits for a callback, what happens when
one is still running, or a timeout. The argument order `<action> <role> <cluster>` below follows the page's wording;
the queue and the timeout are this design's (OD-84).

**Data model.**

| Datum | Source of truth or derivable | Contract |
|---|---|---|
| Callback command per event | Deployment configuration of each node (as the watchdog mode, OD-64) | A command as a list of arguments; no shell is added. Absent means no callback for the event |
| Callback timeout | Deployment configuration | Positive; the runner kills a command that outlives it |
| Arguments of one call | Derived from the event: the event name, the role after the event (`primary`, `standby`, or `stopped`), and the cluster identity | Never stored |

**Contracts.**

1. `PgCallbacks`: the commands by event, the timeout, and the command runner. `PgCallbacks.none()` runs nothing.
2. `PgFailoverMonitor.builder().callbacks(callbacks)`, optional; without it the monitor runs none. Reason: callbacks
   are optional in Patroni, and every caller that builds a monitor today has none.
3. Events, each fired only after its effect succeeded, with the role after the effect: `on_start` after
   `startStandby` (standby) and `startPrimary` (primary); `on_stop` after a confirmed stop of `demote`, a demotion
   forced by a failed renewal or keepalive, and `stopAndRelease` (stopped); `on_restart` after a restart that ran
   (the node's role); `on_reload` after `reload` (the role observed by the reload's settings, or `unknown`);
   `on_role_change` after `promoteStandby` (primary) and after a `rejoin` of a node that was a writer (standby).
4. The operation's Future completes with its own result before the callback finishes; the callback is queued behind
   earlier callbacks, and its failure, non-zero exit, or timeout is logged at ERROR with the event and the command's
   output. Nothing else observes it.

**Decisions of the implementer, reversible.** OD-83: callbacks run on the supervisor's own host, through the local
command runner without the PostgreSQL command prefix, because they act on the deployment, not on PostgreSQL. OD-84:
callbacks are queued one at a time instead of killing a running one as Patroni does, because a killed command can leave
a half-done effect (for example a half-moved address), and the timeout already bounds each one.

**Dependency failure modes, each with a failing test before its code.** The command writes its arguments to a file
(normal path, every event); exits non-zero; cannot start; outlives its timeout; an operation that fails fires no
callback; a slow callback does not delay the operation; two events run in order. Test class:
`PgCallbacksIntegrationTest` (a real PostgreSQL, the monitor's operations).

**Order of work.** CB1: `PgCallbacks` and the queue (core test with a real local command). CB2: the monitor's events
(integration). Built after ST1 to ST4.

**CB1 status, 2026-11-29.** Built: `PgCallbacks` (`Event` with the five actions, `fire(event, role)`, `drained()`,
`none()`). The test `PgCallbacksTest` (core) runs child processes of the JVM's own launcher with small Java sources,
as `LocalCommandRunnerTest` does, so it needs no shell. Logs `cb1-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Red | `cb1-red-`: 8 run, 1 failure, 7 errors, on "not implemented" or the missing refusal |
| Green | `cb1-green2-`: 8 of 8 |
| Probes 210 to 215 | `cb1-mutation210-` to `-215-`, summary `cb1-mutations-`; SHA-256 of `PgCallbacks.java` `95fca379...7242fe` before and after. 210 no queue: the order case; 211 a non-zero exit not logged: its ERROR contract; 212 the action argument dropped: three cases; 213 the empty-command refusal; 214 the timeout refusal; 215 the failure log of a command that cannot run or outlives its timeout: two ERROR contracts |

**CB2 status, 2026-11-29.** Built: `PgFailoverMonitor.builder().callbacks(callbacks)` (optional, default none) and
the events, each fired after its operation succeeded and before the caller sees the result (`andThen`):
`startStandby` `on_start standby`; `startPrimary` `on_start primary`; `demote`, `stopAndRelease`, and a demotion forced
by a failed renewal or keepalive `on_stop stopped`; a restart that ran `on_restart` with the node's role, also when a
scheduled restart runs; `reload` `on_reload` with the role the settings show after the reload, or `unknown` with a WARN
line when they cannot be read; `promoteStandby` `on_role_change primary`. Test class `PgCallbacksIntegrationTest`
(10 cases; Consul in dev mode, one PostgreSQL; the promotion case builds its takeover record as the promotion tests do).
Logs `cb2-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Red | `cb2-red-`: 10 run, 8 failures, 1 error. The nine event cases failed on "no callback"; the promotion case first failed on its own fixture (the elector refuses an initial record whose policy names the writer), which was then built through a release and `acquireAfterRelease`. `aRefusedOperationFiresNothing` passed on the stub; probe 222 is its red |
| Green | `cb2-green-build-`, `cb2-green2-`: 10 of 10 |
| Probes 216 to 223 | `cb2-mutation216-` to `-223-`, summary `cb2-mutations-`; SHA-256 of `PgFailoverMonitor.java` `4fd2adcc...dfc4e46a8` before and after. 216 the standby start event (6 cases); 217 the primary start event (3); 218 the stop events (2); 219 the restart event; 220 the reload event; 221 the promotion event; 222 an event fired for a refused start; 223 the restart's role |

**As built (CB2).**

- `on_role_change` after a re-join, in the design above, was not built here: a re-join test needs a writer and a
  standby (`PgRejoinIntegrationTest`'s fixture). Built on 2026-12-14 as CB3, below.
- The original ten cases did not cover forced demotion. The 2026-12-20 cases below cover failed lease renewal
  and a failed keepalive with a file in place of the watchdog device.
- `reload` now also reads the settings after the reload, for the callback's role. The reload's own result is
  unchanged; a failed read gives the role `unknown` and a WARN line, because only the callback's argument depends on it.

**Module run after ST1 to ST4, CB1, and CB2, 2026-11-29.** On the Jenkins host, on `7e61f3b2` with the working tree
uploaded on top. Logs `final-*-host-20261129.log`:

| Step | Evidence |
|---|---|
| Build | `final-build-`: BUILD SUCCESS |
| Integration tier | `final-module-integration-`: 29 classes, 513 tests, 0 failures, errors, or skips; every class tagged `INTEGRATION` in the module ran, `PgStatusServerIntegrationTest` 21 and `PgCallbacksIntegrationTest` 10 among them |
| Core tier | `final-module-core-`: 14 classes, 460 tests, 0 failures, errors, or skips; every class tagged `CORE` ran, `PgCallbacksTest` 8 among them |
| Guards | `final-guards-`: `peegeeq-test-support`, 14 classes, 77 tests, 0 failures, errors, or skips, after the last test edit (added to this record on 2026-12-13, from the saved log) |

**CB3, 2026-12-14 (design): `on_role_change` after a re-join.** Contract 3 names this event, and "As built (CB2)"
left it out. Purpose: a deployment that moves an address or tells a load balancer when a node stops being the writer
learns that the former writer is back as a standby, as Patroni's `on_role_change` tells it. Success: a re-join of a node
that last ran as the writer fires `on_role_change standby <cluster>` once, after the re-join succeeded; a re-join of a
standby, and a re-join that fails, fire nothing.

| Datum | Source of truth or derivable | Contract |
|---|---|---|
| The role before the re-join | Derived: the cluster state in the data directory's control file, as `inspect` reads it at the start of the re-join | Never stored. Read before the re-join changes the directory |

- OD-86 (implementer, reversible): a node was the writer when that state is `in production` (it stopped without a
  shutdown, as a lost host stops), `shut down` (a clean stop of a writable server), `shutting down` (set only by a
  writer's shutdown checkpoint; a standby's shutdown writes `shut down in recovery`), or `in crash recovery` (a start
  without `standby.signal`, which is a writable start; a start with it is `in archive recovery`). The last two rest on
  a reading of PostgreSQL 15's `xlog.c`, not on a probe. `shut down in recovery`, `in archive recovery`, and
  `starting up` are not a writer, so the role does not change or is not known. An absent or unreadable data directory
  gives no role. In both cases nothing fires. Reason: Patroni
  fires `on_role_change` only when the role changes, and the control file is the one record of the earlier role that
  the supervisor reads before it changes the directory. `PgDataDirectory.ranAsWriter()` holds the rule, beside
  `shutDownCleanly()`.
- Fired as the other events are: after the operation succeeded and before the caller sees the result (`andThen`).

**Dependency failure modes, each with a failing test before its code.** `PgDataDirectoryTest` (core): each cluster
state of PostgreSQL 15's control file. `PgRejoinIntegrationTest`: a diverged former writer that is rewound fires
`on_role_change standby`; a stopped standby that re-joins fires nothing; a former writer whose re-join is refused fires
nothing. The callback command is the child Java program of `PgCallbacksIntegrationTest`.

**CB3 status, 2026-12-14.** Built: `PgDataDirectory.ranAsWriter()` and, in `PgFailoverMonitor.rejoin`, the event
`on_role_change standby` after a successful re-join of a directory that ran as the writer. Every member monitor of
`PgRejoinIntegrationTest` now has a recording callback for each event, and its teardown drains them first. Jenkins host
clone, on the files of `9831bfcd` with the CB3 files copied in and SHA-256 compared; logs `cb3-*-host-20261214.log`:

| Step | Evidence |
|---|---|
| Red | `cb3-red-monitor-unchanged-` (empty diff of `PgFailoverMonitor.java`); `cb3-red-build-` BUILD SUCCESS. `cb3-red-core-`: `PgDataDirectoryTest` 3 run, 3 errors, each "not implemented". `cb3-red-`: the three re-join cases, 3 run, 1 failure: the rewound former writer fired nothing where `on_role_change standby rejoin-tests` was expected. The two cases that fire nothing passed on the old code, with their preconditions met (`shut down in recovery`, `shut down`); probes 231, 235, and 236 are their red |
| Green | `cb3-green-build-` BUILD SUCCESS; `cb3-green-core-`: `PgDataDirectoryTest` 3 of 3; `cb3-green-`: `PgRejoinIntegrationTest` 18 of 18, `PgCallbacksIntegrationTest` 10 of 10 |
| Probes 230 to 237 | On the core class and the three cases, `cb3-mutation230-` to `-237-`, summary `cb3-mutations-`; SHA-256 before and after equal and equal to the workstation files: `PgDataDirectory.java` `c166bb7e...`, `PgFailoverMonitor.java` `7241a1c4...`. 230 no state a writer: the core case and the rewound case. 231 every state a writer: two core cases and the standby case. 232 `in production` dropped: the core case and the rewound case. 233 `shutting down` dropped and 234 `in crash recovery` dropped: the core case. 235 fired on a failed re-join: the refused case. 236 fired on every successful re-join: the standby case. 237 the role `primary`: the rewound case. Each failed on its own rule |

**CB2 follow-up, 2026-12-20.** The control record in Consul determines ownership. The test reads the process
state through `pg_ctl status` and the callback arguments from the child process output file. No stored field changed.

Both new cases in `PgCallbacksIntegrationTest` started a primary, renewed once, deleted this test's control
record in Consul and attempted renewal again. Both observed `PgLeaseProtocolException` and loss of ownership.
With a confirmed stop, PostgreSQL was stopped and the callback list contained one `on_start primary` followed
by one `on_stop stopped`. With an absent `pg_ctl` executable on the stopping monitor, PostgreSQL was still
running. The renewal exception carried a suppressed `PgProcessControlException` and only `on_start primary`
ran. A separate working process control checked the server in that case. The fixture now polls for the Consul
leader through `AsyncLoop` with the same deadline.

Local Docker, PostgreSQL and Consul in Testcontainers. Logs under `logs/` with prefix `cb2-renewal-` and
suffix `-20261220.log`.

| Step | Evidence |
|---|---|
| Existing production code | `build` succeeded. `integration` ran 12 tests with no failures, errors or skips. |
| Reversed callback condition | `mutation-build` succeeded. In `mutation`, both new cases failed on the callback list. The stopped writer lacked the notification and the running writer produced one. The temporary test copy of `PgFailoverMonitor` was removed. The production SHA-256 matched before and after (`mutation-hashes`). |
| Final verification | `final-build` succeeded. `final` ran all 12 callback integration tests. `guards` ran 22 tests in seven quality guard classes. Both runs had zero failures, errors and skips. |

**Watchdog keepalive and the stop callback, 2026-12-20.** The adapter's open channel determines whether it can
write a keepalive. The elector supplies lease freshness, the process control supplies PostgreSQL status and the
callback command records its arguments. No production field changes.

The test uses `PgDeviceWatchdog` in required mode with a temporary file for the device and a separate timeout
file. A successful renewal must write a keepalive. The test then disarms the adapter without telling the monitor.
The next renewal must report `PgWatchdogException`, retire ownership, stop the writer and fire one
`on_stop stopped`. A lease failure, an unconfirmed stop, a missing callback or a second callback fails the test.
File errors, a failed or missing Future, a timeout and cleanup failures must also fail the test. This checks
the inactive adapter path. It cannot qualify a Linux watchdog or host reset.

The Jenkins host ran the working tree in a separate checkout of `f3698281`. Logs have prefix
`logs/7b3-host-` and suffix `-20261220.log`. Each clean reactor build succeeded.

| Run | Result |
|---|---|
| `renewal-integration` | All 12 cases passed, including both renewal failures. |
| `watchdog-red-test` | The temporary test copy omitted the stop event on a watchdog failure. The new case failed because the callback list contained only the start event. |
| `watchdog-final-integration`, `watchdog-final-guards` | After removal of the test copy, all 13 callback cases and 22 guard tests passed with no skips. |

### 9.38 Defect D46: The Budget Message of `PgCtlProcessControl`, 2026-12-13

**Purpose.** When an operation of the local process control runs out of time, its error must name that operation, so
that an operator who reads it looks at the right one: a stop, a start in recovery, an inspection, a rewind, or a
rebuild.

**Defect.** Found by reading on 2026-12-13, during a check of the 7b.3 handover against the code. `bounded`, the one
helper that runs every time-limited step of `PgCtlProcessControl`, failed with "Stop budget exhausted before PostgreSQL
was confirmed stopped" for every operation. Since §9.32 (inspection, rewind, rebuild) and PP5 (the option reads of a
start in recovery) it also ran their steps, so a re-join or a standby start that ran out of time reported a stop. The
failure itself was returned and logged; only its text named the wrong operation. The red run below reproduced it.

**Data model.** One derived value, `Budget(deadline, exhausted)`: the operation's deadline and the message that names
it. Created per call, never stored.

**Contract.** Each operation creates its own budget, and every step and helper of that operation takes it:

| Operation | Time limit | Message when a step would start after the deadline |
|---|---|---|
| `stop(budget)` | the stop budget | "Stop budget exhausted before PostgreSQL was confirmed stopped" (unchanged) |
| `startInRecovery()` | the command timeout | "Start timeout exhausted before PostgreSQL could start in recovery" |
| `inspect()` | the command timeout | "Command timeout exhausted before the data directory was inspected" |
| `rewind(source, nodeId, budget)` | the rewind budget | "Rewind budget exhausted before the rewind finished" |
| `rebuild(source, nodeId, budget)` | the rebuild budget | "Rebuild budget exhausted before the rebuild finished" |

The helpers that a rewind or a rebuild runs (existence and status checks, the inspection, the crash recovery, saving
and restoring the configuration files, the inhibitor) take the operation's budget instead of making a deadline of
their own. Each of them used to make one equal to the time that remained, so the time limits are unchanged.

**Dependency failure mode, with a failing test before the code.** The command runner answers successfully, but only
when the command's timeout has ended, as a slow command does. The test runner `LateAnsweringCommandRunner` returns a
real command's result at that moment, so the next step finds no time left. A 1 ms budget does not reach the message:
`run` refuses first, with "No time remains to run <program>". Five cases in `PgCtlProcessControlIntegrationTest`, one
per operation; the rebuild case also checks that the data directory is still there.

Runs on the Jenkins host clone `/var/lib/jenkins/verify-cg/repo` (its 132 module files had the blob ids of `e96803e8`
before the change), the changed files copied in and their SHA-256 compared with the workstation's. Logs under `logs/`,
named `bm-*-host-20261213.log`:

| Step | Evidence |
|---|---|
| Red, on the unchanged production file | `bm-red-main-sha-` (`a9ea4366...fc13472`, the committed file); `bm-red-build-` BUILD SUCCESS; `bm-red-`: 5 run, 4 failures, each "Stop budget exhausted before PostgreSQL was confirmed stopped" where the operation's own message was expected. The stop case passed: it pins the unchanged stop message, and probe 228 is its red |
| Green | `bm-green-build-` BUILD SUCCESS; `bm-green-`: `PgCtlProcessControlIntegrationTest` 21 of 21, `PgRejoinControlIntegrationTest` 27 of 27 (the rewind and the rebuild through the changed helpers) |
| Probes 224 to 229 | On the five cases, `bm-mutation224-` to `-229-`, summary `bm-mutations-`; SHA-256 of `PgCtlProcessControl.java` `90dce27d...5289ab6` before and after, equal to the workstation file. 224 to 227: the start, inspection, rewind, and rebuild message each replaced by the stop message; 228: the stop message replaced. Each failed its own case only. 229: the deadline check disabled; all five cases failed with "No time remains to run ..." |
| Module | `bm-final-build-` BUILD SUCCESS. Integration tier, `bm-module-integration-`: 29 classes, 518 tests (the 513 of 2026-11-29 and the 5 new cases), 0 failures, errors, or skips, in 2 h 33 min; every class tagged `INTEGRATION` ran, because every stop, start in recovery, rewind, and rebuild of the module's tests passes through the changed deadlines. Core tier, `bm-module-core-`: 14 classes, 460, 0 failures |
| Guards | `bm-guards-host-20261214.log`: `peegeeq-test-support`, 14 classes, 77 tests, 0 failures, after the last test and document edit, with the documents of 2026-12-14 in the clone; `bm-guards2-host-20261214.log` again after this record |

**Jenkins build #43, 2026-12-14.** `TEST_SUITE=all` from `peegeeq-pg-failover`; it checked out `9831bfcd`, which holds
the 2026-11-29 work and D46. Console `logs/jenkins-build43-console-20261214.log`. The Java stage ran 38 of the module's
43 test classes, 933 tests, with 0 failures, errors, or skips. The pipeline's 150-minute limit (`Jenkinsfile` line 48)
then stopped the build while `PgBootstrapIntegrationTest` ran. Not run: that class, `PgFollowIntegrationTest`,
`PgPrimaryElectorQueueingIntegrationTest`, `PgBootstrapRequestTest`, `LocalCommandRunnerTest`, every module after
`peegeeq-pg-failover`, and the UI stage. Result `ABORTED`. In build #41 (2026-11-20) the module ran 863 tests in 2 h 10
min; it now has 978, so a job build cannot finish this module inside the limit. The five classes it did not reach ran
in the host runs of the same code (`bm-module-*-host-20261213.log`).

### 9.39 Test Fixtures: Provision Once per Class, 2026-12-14 (design)

**Purpose.** The module's integration tier took 2 h 33 min on the Jenkins host and no longer fits a job build's
150-minute limit (§9.38). Every one of its 25 integration classes provisions PostgreSQL in `@BeforeEach`: one `initdb`
per test on a single node, and an `initdb`, a writer start, and two base backups per test on the three-node fixture
(20 to 35 seconds before each test, by the fixture's own comment). The owner directed on 2026-12-14 that this stop.
Success: each class builds its clusters once; every test still starts from an identical, untouched cluster; the tier's
time falls, measured before and after.

**Data model.**

| Datum | Source of truth or derivable | Contract |
|---|---|---|
| Template cluster, per container | Derived: built once per class by the existing procedure, left stopped, under `/var/lib/postgresql/template-initdb` (single node) or `/var/lib/postgresql/template-cluster` (three nodes, with each node's password files beside it) | Never started and never written by a test |
| A test's data directory | Derived: a `cp -a` copy of the template under a new path per test, as now | The path stays per test, so a server an earlier test left running is still stopped by path, and log files stay per test |

**Contracts.** `PgSupervisedContainer.newDataDirectory` and `PgReplicationFixture.provision` keep their signatures and
their stop of an earlier server. The first call of a class builds the template; every call then copies it. A
template that failed to build is built again by the next call. Every copy of a cluster has the template's system
identifier: tests that need a different system create it themselves, as `aDataDirectoryOfAnotherSystemIsLeftForTheOperator`
does.

**Failing tests first** (`PgFixtureLeftoverServerContractIntegrationTest`): a second three-node provisioning finishes
within 15 seconds (red on the current fixture, which rebuilds); a second provisioning, and a second single-node data
directory, start without the table that a test wrote into the first.

**Run, 2026-12-16 (module, every tag).** The success condition above is a lower tier time. This run measures it on the
committed fixtures. Jenkins host clone `/var/lib/jenkins/verify-1216/repo`, a new clone of `origin/master` at
`f3698281` (equal to the workstation's `HEAD`, clean working tree), Temurin 27.0.1.1. Rebuild `mvn clean install
-DskipTests`: BUILD SUCCESS in 2 min 30 s. Then `mvn clean test -Pall-tests -pl :peegeeq-pg-failover`, 22:49:33 to
00:15:53 host time: 44 classes, 986 tests, 0 failures, errors, or skips; Maven "Total time: 01:26 h". The core and the
integration classes ran in one invocation. `PgFixtureLeftoverServerContractIntegrationTest` ran 6 of 6, its two new
cases among them. Logs under `logs/`: `verify1216-host-rebuild-20261216.log.gz`, `verify1216-host-pg-failover-20261216.log.gz`.

Before the change, the integration tier alone took 2 h 33 min on the same host (§9.38, `bm-module-integration-`). This
run, both tiers, took 1 h 26 min. The eight longest classes of Jenkins build #41, with Surefire's "Time elapsed" and
the test count of each run (`logs/jenkins-build41-console-20261120.log` and this run's log):

| Class | Build #41, 2026-11-20 | This run |
|---|---:|---:|
| `PgSqlDurabilityControlIntegrationTest` | 849 s, 29 tests | 589 s, 29 tests |
| `PgRejoinControlIntegrationTest` | 774 s, 23 tests | 605 s, 27 tests (D29 added 4) |
| `PgSqlPromotionControlIntegrationTest` | 643 s, 20 tests | 407 s, 20 tests |
| `PgPromotionIntegrationTest` | 550 s, 17 tests | 348 s, 17 tests |
| `PgBootstrapServingIntegrationTest` | 533 s, 15 tests | 321 s, 15 tests |
| `PgRejoinIntegrationTest` | 453 s, 13 tests | 502 s, 18 tests (D29 added 2, CB3 3) |
| `PgTakeoverIntegrationTest` | 447 s, 12 tests | 304 s, 12 tests |
| `PgPolicyInstallationIntegrationTest` | 433 s, 14 tests | 213 s, 14 tests |

Build #41 ran in a job build, and this run ran from a shell on the same host. Not recorded: the red run of the two new
fixture cases, and a run of the integration tier alone on the new fixtures. No Jenkins job build has run `c6c70631` or
later.

### 9.40 Phase 7b.3. Restoring synchronous coverage after re-join, 2026-12-20

**Data model.** The control record supplies the current writer, former writer, operation, confirmed policy
and pending policy. Membership and tags come from the node configuration. No stored field is added.
The writer derives the next set from the confirmed standbys and the returning former writer in membership
order. The revision increases by one. The lease and generation stay the same. A new operation ID separates
the installation receipt from the earlier takeover receipt. Ordinary updates keep their operation ID.

**Contract.** Only the current holder may start from serving intent. Refuse quarantine, a missing former writer,
a member tagged `nosync`, or a policy that already includes the returning node. Withdraw and publish the
pending policy in one guarded update. Revoke admission before slot work. Use the existing installation,
confirmation and serving sequence. A retry of the matching withdrawn record reuses its operation and revision.
Until confirmation, the former writer is excluded from the confirmed set.

**Failures to test.** A coordinator throw, failed Future, missing Future, missing record or lost reply makes
the withdrawal uncertain. Stop the local writer and report the original failure. Do the same when revocation
fails. Preserve a stop failure as a suppressed error. A missing standby must leave admission closed, the old
policy confirmed and the new one pending. A retry after catch-up must verify both peers before opening admission.

**Activation.** The writer role and standby coverage come from PostgreSQL. Recheck both against a fresh flush
boundary after publishing `SERVING` and before activating the grant (system design §5.8, step 5). A peer may
disconnect after installation. A failed observation must leave the grant prepared and application access closed.
The test stops the returning node after the real publication in Consul and before the writer gets its reply.

**Jenkins host runs.** Separate checkouts of `f3698281` with working files checked by SHA-256. The logs have
prefix `logs/7b3-host-` and suffix `-20261220.log`. Each test run followed a clean reactor build.

| Run | Evidence |
|---|---|
| `restore-red-integration` | Eight cases failed with the new method unimplemented. One case reported a later assertion instead of the first. The test now checks each refusal separately. |
| `restore-stop-red-integration` | The unconfirmed stop case failed on the unimplemented method. The ordinary update refused an operation ID change. |
| `restore-green-integration` | Before the activation check, 22 takeover and 4 elector cases passed. A missing node 1 left only node 3 confirmed. Node 1 rejoined node 2 and the retry kept the pending operation, installed revision 3 and admitted an application write. Both peers streamed in quorum state. |
| `activation-red-integration` | One case failed. After node 1 rejoined, the test stopped it during publication. The cutover still returned success. |
| `activation-final-integration` | 42 passed with no failures, errors or skips. All of `PgTakeoverIntegrationTest` (22), `PgPrimaryElectorQueueingIntegrationTest` (5) and `PgCallbacksIntegrationTest` (13). Two cases from `PgBootstrapServingIntegrationTest` checked revision 1 admission and a production manager write acknowledged by both standbys. |
| `activation-final-guards` | 22 passed with no failures, errors or skips. Schema initializer 1, recursive loops 3, forbidden async patterns 3, exception swallowing 8, disabled tests 2, teardown 3, duration literals 2. |
| `activation-final-cases` | Surefire case names and SHA-256 values for the seven Java files and the guard baseline. All eight matched the working tree. |

**D53.** A writer could report success after a required peer disconnected during publication. That leaves
clients exposed to a wait for synchronous commit. The test did not measure lost writes. The control phase
alone cannot detect this condition. The new check reads PostgreSQL after publication, before the local grant
opens. It applies to bootstrap, takeover and re-join through `PgPolicyCutover`.

The disconnect case now observed `PgDurabilityException`, a prepared grant for revision 3 and a refused
application connection. An ordinary update still refused to replace the operation ID. That test now belongs
to the elector suite. The three integration classes use `AsyncLoop` for four polls removed from the recursive
loop baseline. No supervisor loop invokes the new operation yet. A host reset, repeated failover and access
through HAProxy remain outside this run.

### 9.41 Phase 7b.3. Supervising a writer after takeover, 2026-12-20

**Data model.** The coordinator settings record supplies the four lease timings. Deployment supplies
identity, membership, tags and watchdog mode. Deployment also bounds the settings read and supplies the
timings when no record exists. The supervisor derives one configuration per acquisition and keeps it for
that lease (§9.34). The control record supplies writer identity, generation, operation and policy. The local
store owns the restart schedule, grant, quarantine and receipts. No stored field is added.

**Contract.** An explicit takeover uses the observed unowned record. Read settings before creating the lease
adapter. Use one configuration for that adapter, the elector, the monitor and the renewal loop. Start renewal
before promotion. The surviving standby follows through its own monitor. Start checking scheduled restarts
after the writer serves. Run one check at a time. Renewal continues during a restart. A settings edit applies
at the next acquisition. A pending PostgreSQL parameter alone never schedules a restart.

**Failure cases.** A settings read can throw, fail, return no Future or no result, time out, or supply timings
that a required watchdog cannot use. Each must prevent acquisition. Refuse a missing or throwing lease factory.
An acquisition refusal must leave the standby alone. After acquisition a failed promotion, cutover, timer
or due restart must stop the writer without releasing an uncertain lease. A rejected request to store a
schedule fails the request. A failed renewal already demotes the writer. A planned stop waits for any restart
and renewal, then stops before releasing. Report failures to the caller, preserving secondary cleanup errors.
Close the per-lease adapter on every exit.

**Implementation.** `PgSupervisorLoop.takeOver` accepts the observed record, deployment configuration and
a factory for the lease adapter. The caller owns the settings port, store and controls. `serving()` returns
the record at cutover. It cannot prove current ownership. Both `stop()` and `completion()` return the result
after adapter cleanup. The module uses `AsyncLoop` and `CloseSteps` from `peegeeq-api`. The production
connection manager in `peegeeq-db` remains a test dependency.

**Concurrent failures.** With one standby missing, a failed renewal while the promoted node waited for
coverage led to two stop attempts. The second used a different reason for the same receipt. The local store
rejected it (`logs/7b3-host-cutover-red-race-20261220.log`, one failure). The supervisor now waits for
renewal to finish. On renewal failure it keeps the original stop receipt and attaches the renewal failure
to the cutover failure. The monitor serializes demotion behind the coverage check. The test exercises a
withdrawn writer with a 60-second lease and a 20-second coverage budget. In the final
run the renewal error preceded the start of demotion by 19.853 seconds. The test establishes the stop
receipt and failure reporting. It does not establish a demotion deadline under shorter leases.

**Verification on the Jenkins host, 2026-12-20.** An isolated checkout used the working tree versions of
the supervisor and its dependencies, including `AsyncLoop.java`. A clean install of `peegeeq-test-support`
and `peegeeq-pg-failover` with dependencies compiled the tests. The default core profile and
`integration-tests` ran the selected classes below. All 62 tests passed with no skips. Logs use
`logs/7b3-host-writer-verified-<step>-20261220.log` with steps `build`, `core`, `integration` and `guards`.

| Step | Class | Tests run |
|---|---|---:|
| core | `PgSupervisorLoopTest` | 11 |
| integration | `PgStatusServerIntegrationTest` | 22 |
| integration | `PgSupervisorLoopIntegrationTest` | 7 |
| guards | `SchemaInitializerTestInfrastructureGuardTest` | 1 |
| guards | `RecursiveFutureLoopGuardTest` | 3 |
| guards | `VertxAsyncForbiddenPatternsGuardTest` | 3 |
| guards | `OnSuccessExceptionSwallowingGuardTest` | 8 |
| guards | `DisabledTestsGuardTest` | 2 |
| guards | `VertxTeardownAfterFailureGuardTest` | 3 |
| guards | `InvalidDurationLiteralGuardTest` | 2 |

The restart test observed a successful renewal while the receipt was pending. It checked the postmaster
start time, an application write and process state at release. See §§9.42–9.45 for subsequent parameter,
access, startup and routing checks. Real watchdog qualification and the Jenkins pipeline remain open.

### 9.42 Phase 7b.3. Applying PostgreSQL parameters, 2026-12-20

**Data model.** The coordinator record is authoritative. The managed file is its rendering. The prior
bytes or absence are retained only during an apply. PostgreSQL owns effective sources and restart flags.
`PgParametersApplied` reports file change and the server's pending restart names. No new state is persisted.

**Contract and failures.** Serialize the operation with other monitor effects. Check process state and
visibility of setting sources first. A missing, throwing or failed operation, a missing observation,
malformed data or timeout must fail. A stopped server cannot validate a file. An identical file still
needs a reload. Restore the file after a rejected reload and reload the previous configuration after a
partial change. Preserve failures of restore, removal and the second reload. Keep valid overrides visible.
Reject missing, duplicate, unexpected or unconfirmed entries. A source on the command line or a pending
restart can explain a value that has yet to take effect.

**Verified on the Jenkins host.** The first run against the stub failed all 44 core and eight integration
cases. After implementation `PgParameterApplicationTest` passed 44, `PgApplyParametersIntegrationTest`
passed eight, `PgSqlConfigurationControlIntegrationTest` passed 34 and the seven guards passed 22.
See `logs/7b3-host-pp4-first-*-20261220.log`. The reload poll now uses `AsyncLoop`. A partial reload
restored the prior effective value. A preflight refusal removed the new file without reloading.

### 9.43 Phase 7b.3. Remote access, 2026-12-20

**Data model.** Deployment supplies the bind address, two ports, a server identity, operator trust bundle
and read token. Secrets stay in the deployment. Status and edit responses derive from the existing ports.
Configuration edits name the record, its expected revision (zero for creation) and the full replacement.
Node operations name the local node and observed control generation and revision. The coordinator owns
the current control record. Operator input cannot supply a lease holder, command, directory or peer address.

**Contract and failure cases.** Serve reads only with a TLS bearer token and accept edits only with
a certificate issued by the configured operator authority. Reject missing, invalid and duplicate credentials,
untrusted certificates, invalid bodies, unrecognized routes, oversized input and stale revisions. Bind
both ports or close the first if the second fails. Observe failed and missing command futures, exceptions,
invalid results and close failures. The loopback-only status server remains available for local deployments.

**Verification.** `PgStatusServerIntegrationTest` passed 25 cases. These include the certificate
and bearer checks, a stale edit and a failed second bind followed by a new bind on the read port.
The seven guard classes passed 22 cases. See `logs/7b3-host-tls-ports-*-20261220.log`.

### 9.44 Phase 7b.3. Operator-directed node lifecycle, 2026-12-20

**Data model.** Deployment owns node identity, peers, data and state directories, watchdog selection,
command budgets, listener and coordinator addresses, and secret file locations. The coordinator owns the
control record and desired settings. First start requires the existing local bootstrap request. The local
store owns the grant, quarantine, receipts and restart schedule. Live ownership stays with the supervisor
for that acquisition. No additional state file or owner flag is used.

**Contract and failure cases.** Reject malformed deployment, missing credentials or state directory and
failed binds. Refuse stale commands and concurrent local transitions. A shutdown waits for active work.
Start a provisioned standby only on explicit instruction. Bootstrap only from a local request. A planned
switchover stops and releases first. On the target, acquire the observed release, then have the remaining
standby follow the pending writer. Rejoin the stopped former writer before restoring coverage.
Re-read the control record for each command. Rejoin can replace the old data directory after rewind
failure. Require explicit consent to that fallback. Verify committed data and write admission through
one HAProxy endpoint before and after two changes of writer.

**Deployment contract.** Run `dev.mars.peegeeq.failover.PgSupervisorMain` as the PostgreSQL
operating system user with the deployment JSON path as its only argument. Provision stopped PostgreSQL,
local socket access, the PostgreSQL tools on PATH, replication roles, passfiles and admission files
`pg_hba.open.conf` and `pg_hba.closed.conf` inside each data directory. Include
`include_if_exists 'peegeeq-cluster.conf'` in `postgresql.conf`. Use a separate persistent state directory
on each node. Supply all fields below except the optional mode.

| Deployment fields | Meaning |
| --- | --- |
| `clusterId`, `incarnation`, `nodeId` | Cluster identity, incarnation and local member |
| `members` | Object keyed by ID with `host`, `port` and optional `noFailover`, `noSync`, `noLoadBalance`, `cloneFrom`. On the initial writer configure `status` on each remote member (§9.49). |
| `dataDirectory`, `stateDirectory`, `passfile` | Absolute paths on the node |
| `consul`, `consulNode`, `consulTokenFile` | Coordinator URI, registered agent name and local ACL token file |
| `watchdog`, `timing` | Mode and the four millisecond fields from §9.34 |
| `mode` | Optional. Use `manual` by default or `automatic` to enable standby polling after `/standby` or `/rejoin`. |
| `host`, `readPort`, `editPort` | Bind host and distinct listening ports |
| `keyStore`, `keyPasswordFile`, `operatorTrust`, `readTokenFile` | PKCS#12 identity, password file, dedicated operator PEM trust and bearer file |

Keep secret files readable only by the supervisor. Grant a client certificate only to an operator trusted
to run code on all members. Use TLS to Consul outside the isolated test network. Provision only one supervisor
per node. Stop the writer through the operator endpoint before terminating the service. Abrupt process loss
requires separate fencing qualification.

**Operations.** Read `GET /cluster` with the bearer token. Send JSON to the edit port with an operator
certificate. For each POST include `nodeId` and the observed control `generation` and `revision`.
Use zero for both when the record is absent. Refresh the observation after each transition. Treat a
lost response as an unknown outcome. Inspect status before the next action.

1. Start fresh replicas with `/standby`. Provision `bootstrap-request.json` in the initial writer's state
   directory and call `/bootstrap` there. If the reply is lost, read the current generation and
   revision. Repeat the command on the original running writer to confirm completion (§9.52).
   For a stopped writer, verify a failure before admission and wait for the record to become
   unowned. Retry only with the evidence and released revision specified in §§9.50–9.52.
   Preserve all receipts. Never delete control or history to force startup.
2. Use `PATCH /config` with `kind` set to `settings` or `parameters`, the record's `revision`
   and the complete replacement `values`. Call `/apply` on each node to apply the parameter record.
   A successful `/restart` schedules a writer restart. Check `/node` for the actual postmaster start.
3. Call `/switchover` on the writer. Confirm success and release before calling `/takeover`.
   If the reply is lost, inspect control and the local stop receipt (§9.53). With the watchdog
   off, expiry cannot prove the old writer stopped. Exclude the old writer before manual takeover.
   While that request runs, observe the pending policy and call `/follow` on the remaining standby.
4. After the target serves, call `/rejoin` on the former writer with `allowRebuild` set to true only
   when replacement of its data directory is authorized. Call `/restore` on the new writer and check
   the confirmed peers.

**Initial evidence.** The startup tests failed on the unimplemented launcher. The first live
manual run passed four startup cases and one routed case. See `logs/7b3-host-node-first-*-20261220.log`.
The three supervisors used a single Consul agent, separate TLS endpoints and three PostgreSQL
containers. The fixture used the PostgreSQL admission check in HAProxy. Watchdog mode was off.
The test used one `PgConnectionManager` pool and checked the row count after each transaction.
A later run added a live parameter edit and writer restart before the first switchover. The target
reported a disconnected standby, refused admission and demoted. See §9.45.

### 9.45 Phase 7b.3. Admission after writer restart

**Data model.** The confirmed durability policy in the serving record names the required replicas.
Live coverage comes from the writer's flush position and replication peers. A pre-restart grant
identifies the previous admission. It cannot establish current replication coverage.

**Failure cases.** A missing required peer, a failed observation or expired ownership must keep the
grant and application gate closed. A restart that loses coverage must report failure. Exercise the
missing-peer case by stopping one required standby before a restart. Exercise the normal case with
live PostgreSQL replicas and an immediate operator switchover after an observed postmaster change.

**D54.** `PgRestartIntegrationTest#missingStandbyPreventsReadmissionAfterRestart` first failed
because restart succeeded without the third node. The restart now checks the same live replication
boundary as first admission before preparing the replacement grant. It verifies ownership again before
activating the grant. The test now observes a durability failure, a closed grant and a refused TCP
connection. The other selected cases verify successful reopening and revocation when reopening the
gate fails. All three passed with zero skips. See `logs/7b3-host-restart-red-it-20261220.log` and
`logs/7b3-host-readmission-it-20261220.log`.

**Routed evidence.** The two `PgNodeRuntimeIntegrationTest` cases passed on the Jenkins host.
A live parameter edit reached the writer. The test observed the 8 MB `work_mem` setting and both
required peers streaming in quorum mode before and after restart. The postmaster start time advanced.
The same manager pool then wrote through the two switchovers. In the two-member configuration the
successor could not form a synchronous set. The target stopped with withdrawn intent, HAProxy showed
no writer and the manager could not begin a new transaction.

### 9.46 Phase 8a. Starting an automatic takeover

**Data model.** The deployment selects manual or automatic initiation. Manual remains the default.
The existing control record supplies the owner, operation, generation, revision and confirmed and
pending policies. The existing member positions rank covered survivors. The standby's follow receipt
identifies an operation already completed. Eligibility and the next action are derived on each poll.
No second authority, stored election state or generation check is added.

**Contract.** Only a provisioned, started standby participates. A serving writer renews through its
own loop. While following a serving writer the standby publishes its observed WAL position. After a
release or expiry it can try the existing automatic takeover path only if the confirmed policy covers
it and its tags permit promotion. The coordinator transaction decides ownership. A survivor follows
the new writer when the pending policy requires that survivor. It must never follow itself. Recovery
from interrupted or ambiguous control history is separate. Starting a new cluster and allowing a
rebuild require explicit operator action.

**Failure cases.** An absent record, an unknown operation, malformed data, a failed coordinator read,
quarantine and missing coverage cannot authorize promotion. No overlapping effects. Observe exceptions,
failed futures and missing futures. Closing cancels the wait and waits for active work. Exercise
the live transition through the same proxy and manager, without a takeover or follow request.

**Receiver loss.** The first automatic transition made the expected data and control changes, but
a publication during shutdown reported an error because the sender had already disconnected.
Periodic publication now skips an explicitly absent receiver. The strict position operation still
requires one. Malformed or failed observations still fail. Coverage, reload and quorum checks now
use `AsyncLoop` with the original command deadlines.

**Lease expiry check.** The authoritative lease and both standby observations remain in Consul.
A test proxy forwards only the original writer's Consul traffic. After both standby positions appear,
return an unavailable response on that path. Require a stopped original postmaster and an empty
HAProxy route while the original record is still owned. The remaining nodes must restore a covered
writer after expiry without a release or promotion command. The manager must commit through the
same pool and read both rows.

**Initial verification on the Jenkins host.** Ten `PgStandbyLoopTest` cases and the new routed case
failed before implementation. After the receiver change the core run passed `PgStandbyLoopTest` 10,
`PgSupervisorMainTest` 4 and `PgSupervisorLoopTest` 11. `PgNodeRuntimeIntegrationTest` passed three
cases. The eligible standby acquired generation 2 after a planned release and the other standby, tagged
`noFailover`, followed. No takeover or follow request was sent. The manager committed and read two rows.

In `ConsulLeaseCoordinatorIntegrationTest`, two simultaneous successors produced exactly one acquisition
and an acquisition while owned failed. Eleven more cases covered ACLs, history, lost responses, expiry,
invalid operations and quorum loss. `PgBootstrapIntegrationTest` passed three refusals.
`PgTakeoverAfterExpiryIntegrationTest` passed three checks for host loss, coordinator isolation and
standby ranking. These were component checks. The initial routed tests used a single Consul agent.
See `logs/7b3-host-automatic-*-20261220.log`, `logs/7b3-host-auto-first-it-20261220.log`
and `logs/7b3-host-ownership-it-20261220.log`. The earlier `auto-first` run includes the receiver error.

**Concurrent acquisition contract.** Use Consul's existing revision and the two actual acquisition
requests as evidence. Both standby supervisors must submit a lock against the same released revision.
The test holds the first request until both arrive, then forwards node 2 before node 3. Expect one
HTTP 200 and one HTTP 409. A timeout, a missing request, a repeated acquisition, an unexpected status,
or a failed proxy request fails the test. Node 3 must become the required standby of node 2. The same
manager pool must commit and read both rows through the sole HAProxy writer.

**Routed quorum contract.** Give each PostgreSQL supervisor its corresponding Consul server as the
agent and session node. Use a private three-server network. Require all three nodes in the consistent
catalog before provisioning. Agent or catalog failures must fail the test. Run both contention and
writer isolation with these independent endpoints. Preserve empty response bodies in the fault proxy.
An initial HTTP 404 for missing state has no body. Passing that null buffer to Vert.x failed in
`logs/7b3-host-routed-expiry-it-20261220.log`. The routed fixture keeps ACL testing in the separate
coordinator suite. It does not qualify a reset device or independent supervisor processes.

**Interrupted admission and release.** The control record describes intent. The node grant,
the process and the application connection are independent observations. On the disposable promotion
target make the open admission file unavailable after standby startup. Require the new generation
to publish serving intent, revoke the grant and stop. Verify the empty HAProxy route and refusal
of a new transaction. For the release case, reject only the Consul unlock transaction. Require
a refused switchover, a stopped writer, its closed grant, no route and continued ownership of
generation 1. Then require a new routed commit after actual expiry. Record every coordinator,
process and proxy failure. A missing fault or an unexpected reply fails the test. After failed
activation, check the closed grant, empty route and refused transaction again after expiry.
The stopped process alone does not establish that demotion has finished.

**Routed quorum results.** Five cases passed with three Consul servers. Each supervisor used
its own Consul agent. The two eligible supervisors attempted the same revision. Node 2 acquired
it and node 3 received HTTP 409 and followed. When the writer lost its path to Consul, PostgreSQL
stopped and HAProxy showed no writer before the original lease expired. The original pool
committed on the successor. The same fixture covered a two-member refusal, a planned automatic
takeover and two manual switchovers with re-joins.

In the last three-case run, failed activation left a closed grant and the target stopped despite
published serving intent. HAProxy had no writer and a transaction failed before and after expiry.
An interrupted unlock left the old writer stopped and the lease held. The manager committed through
the new writer after expiry. The writer isolation case also passed again. See §9.48. The three
supervisors ran in one JVM. The database tests used watchdog mode off. Process death, VM suspension,
recovery of interrupted bootstrap and the release topology still require separate verification.

### 9.47 Linux softdog verification, 2026-12-20

The Linux guest owns the device, the actual timeout, the armed state and the nowayout setting.
Use separate disposable guest boots with software emulation and no host devices, disks or network.
Load only the guest's software watchdog with reboot disabled. Verify identity, an inactive device
and the guest marker before allowing the adapter to open the device. Require the adapter to return
the actual timeout. Send keepalives across more than one timeout and check the kernel for premature
expiry. After magic close, check the kernel's state and expiry events through a full interval.
Expect an inactive device with normal close and a still active device with nowayout. Refuse to count
a missing device, a failed write, an unexpected state, a failed guest shutdown or a missing result.
A guest with reboot suppressed cannot demonstrate physical reset or exclusion during a VM pause.

**Result.** Two offline QEMU guests ran Linux 6.12.122+deb13-amd64 with `soft_noboot=1`.
The guest class and the rebuilt `PgDeviceWatchdog.class` had the same SHA-256 digest.
In both guests the adapter reported six seconds and the kernel remained active through four
keepalives two seconds apart. With `nowayout=0`, magic close left the device inactive. No expiry
was observed in the next eight seconds. With `nowayout=1`, disarm completed but the device
remained active. Linux reported that nowayout prevented stopping the watchdog. Six seconds later
it reported expiry and suppressed the reboot. Do not rely on a successful close to stop a
nowayout device. Both guests powered down. No Jenkins host device was used.

The initial probe lacked a Java completion marker after Vert.x shutdown. The repeat required the
marker after the final device-state check, the guest kernel result and shutdown. See
`logs/7b3-host-soft2-0-20261220.log` and `logs/7b3-host-soft2-1-20261220.log`.
The probe, guest scripts, Dockerfile and serial logs are in `logs/7b3-linux-softdog-20261220.tar.gz`.
These are adapter probes. They do not test a full PostgreSQL deployment with a watchdog armed.

### 9.48 Task 8 verification on the Jenkins host, 2026-12-20

These are distinct cases from successive targeted runs in the isolated checkout based on `f3698281`.
Each row had zero failures, errors and skips in the listed class results. The sum is 223.
Reruns of the same methods count once. The earlier `node-routed` and `auto-first` logs include
failures in a different class, `PgNodeRuntimeIntegrationTest`. The later routed results replace them.
The empty-body failure in the test proxy was corrected before the two `race-proxy` cases passed.
The seven-case `interruption` run caught teardown during demotion. The corrected test waits
for the failed owner's lease to expire and verifies refusal again. The last three-case run includes
that case, interrupted release and writer isolation. The five-case quorum run already included
writer isolation. The other cases used the same management and application clients.
Use `logs/7b3-host-<stage>-20261220.log` for each stage below.

The rebuild used `mvn clean install -DskipTests -pl :peegeeq-pg-failover -am`.
Core tests ran with `mvn test -pl :peegeeq-pg-failover`. Integration tests added
`-Pintegration-tests`. The quality checks used `mvn test -pl :peegeeq-test-support '-Dtest=*GuardTest'`.

| Class | Tests run | Scope | Stage |
| --- | ---: | --- | --- |
| `PgParameterApplicationTest` | 44 | Class | pp4-first-core |
| `PgBootstrapRequestTest` | 14 | Class | routed-expiry-core |
| `PgSupervisorMainTest` | 4 | Class | routed-expiry-core |
| `PgStandbyLoopTest` | 10 | Class | automatic-core |
| `PgSupervisorLoopTest` | 11 | Class | automatic-core |
| `PgApplyParametersIntegrationTest` | 8 | Class | pp4-first-it |
| `PgSqlConfigurationControlIntegrationTest` | 34 | Class | pp4-first-it |
| `PgStatusServerIntegrationTest` | 25 | Class | tls-ports-it |
| `PgSupervisorLoopIntegrationTest` | 7 | Class | node-routed-it |
| `PgRestartIntegrationTest` | 3 | Selected | readmission-it |
| `ConsulLeaseCoordinatorIntegrationTest` | 13 | Selected | auto-first-it (2), ownership-it (11) |
| `PgBootstrapIntegrationTest` | 3 | Selected | ownership-it |
| `PgTakeoverAfterExpiryIntegrationTest` | 3 | Selected | ownership-it |
| `PgSqlDurabilityControlIntegrationTest` | 3 | Selected | automatic-policy |
| `PgSqlMemberSlotIntegrationTest` | 4 | Selected | automatic-policy |
| `PgNodeRuntimeIntegrationTest` | 7 | Selected | quorum-it (5), closed-grant-it (3, one repeated) |
| `PgBootstrapServingIntegrationTest` | 3 | Selected | quorum-admission |
| `PgFailoverMonitorIntegrationTest` | 3 | Selected | quorum-admission |
| `PgPlannedStopIntegrationTest` | 2 | Selected | quorum-admission |
| `SchemaInitializerTestInfrastructureGuardTest` | 1 | Class | closed-grant-guards |
| `RecursiveFutureLoopGuardTest` | 3 | Class | closed-grant-guards |
| `VertxAsyncForbiddenPatternsGuardTest` | 3 | Class | closed-grant-guards |
| `OnSuccessExceptionSwallowingGuardTest` | 8 | Class | closed-grant-guards |
| `DisabledTestsGuardTest` | 2 | Class | closed-grant-guards |
| `VertxTeardownAfterFailureGuardTest` | 3 | Class | closed-grant-guards |
| `InvalidDurationLiteralGuardTest` | 2 | Class | closed-grant-guards |

Selected method filters for `-Dtest`

```text
ConsulLeaseCoordinatorIntegrationTest#twoSuccessorsCannotBothAcquireReleasedRecord+acquisitionWhileOwnedIsRejected
ConsulLeaseCoordinatorIntegrationTest#restartedElectorCannotReinitialiseExistingHistory+accessDeniedCannotCreateAuthority+expiryRetainsPolicyHistoryAndWithdrawsOwnership+guardedReleaseRetainsHistoryAndEndsOwnership+releaseWithoutQuorumFailsAndRetires+acquisitionAfterExpiryNeedsNoReplyFromFormerOwner+acquisitionMustPreservePolicyHistory+acquisitionWithInvalidOperationIdentityIsRejected+accessDeniedCannotAcquireReleasedRecord+malformedTakeoverReplyCannotGrantOwnership+lostTakeoverReplyRequiresObservation
PgBootstrapIntegrationTest#aRerunAfterAnInterruptedBootstrapIsRefusedAndStartsNothing+aQuarantinedNodeRefusesBootstrap+anExistingControlRecordOfAnotherOperationRefusesBootstrap
PgTakeoverAfterExpiryIntegrationTest#aTakeoverAfterTheFormerWritersHostIsLostServesTheNewWriter+aFormerWriterCutOffFromTheCoordinatorIsStoppedBeforeTheSuccessorAcquires+inAutomaticModeACandidateBehindAnotherDoesNotAcquireAndTheOneAheadDoes
PgSqlDurabilityControlIntegrationTest#installingThePolicyPutsTheQuotedSettingInEffectWithBothPeersInQuorum+aRequiredStandbyThatIsNotConnectedFailsCoverageWithinItsBudgetAndNamesTheStandby+aStandbyThatConnectsDuringTheWaitIsConfirmedCovered
PgSqlMemberSlotIntegrationTest#aStandbyThatIsNotStreamingHasNoPosition+aStreamingStandbysPositionIsTheTimelineAndFlushedPositionOfItsReceiver+theWritersPositionIsItsTimelineAndItsFlushPosition+malformedOutputNoResultAndNoBudgetFailBothOperations
PgRestartIntegrationTest#missingStandbyPreventsReadmissionAfterRestart+aServingWriterRestartsUnderItsLeaseAndServesAgain+aGateThatDoesNotOpenAgainRevokesAdmissionAndFails
PgBootstrapServingIntegrationTest#aFailedPublicationLeavesAPreparedGrantUnopenedAndAdmissionClosed+aGateThatDoesNotOpenClosesTheGrantAndAdmitsNothing+aCoordinatorThatStopsAnsweringBeforePublicationLeavesAPreparedGrantUnopenedAndAdmissionClosed
PgFailoverMonitorIntegrationTest#activationAfterOwnershipIsRetiredIsRefused+revocationBlocksNewConnectionsEndsExistingOnesAndKeepsPostgresRunning+leaseLossWithdrawsAdmissionStopsTheWriterAndEndsSessions
PgPlannedStopIntegrationTest#anUnconfirmedStopQuarantinesTheNodeAndKeepsTheLease+aFailedReleaseLeavesPostgreSQLStoppedAndTheLeaseToExpire
PgNodeRuntimeIntegrationTest#publishedIntentCannotRouteToAFailedAdmission+anInterruptedReleaseLeavesTheRouteClosedUntilExpiry+losingConsulStopsTheWriterBeforeAutomaticTakeover
```

### 9.49 Phase 8b. First-start peer inspection, 2026-12-21

**Data model.** The initial writer's deployment supplies a `status` object on each remote member
with `host`, `port`, `tokenFile` and `trustFile`. Use the peer's read-only bearer credential and a
PEM file for server authentication. Keep tokens outside the JSON and independent of Consul and
operator credentials. Each supervisor's deployment owns its identity and membership. The local
store owns grants, quarantine, schedules and receipts. Derive history from directory entries.
Never store the observation as bootstrap authority.

**Contract.** Inspect every other member on a fresh first start. Require TLS with hostname
verification, no redirects, and a bounded GET of `/node`. Check the exact cluster, incarnation,
node and membership set. Require a stopped peer or a running standby. Check local history too.
Mutual TLS for the operator, the local request and conditional initial acquisition still apply.
Ordinary takeover must not depend on the old writer's status.

**Failure cases.** Refuse incomplete configuration, missing or invalid credential files, connection
and trust failures, timeouts, redirects, non-200 responses, null or malformed bodies, identity
conflicts, partial observations, prior grants, quarantine, restart schedules and action receipts.
Close each client on success or failure. Require a stopped writer and absent control key after
refusal. An interrupted bootstrap requires separate reconciliation.

**Deployment.** Set the following field inside each remote entry in `members` on the initial
writer. Omit it for the local node. Use the remote TLS read port and a name in its certificate.
Use absolute paths and a different bearer credential for each peer.

```json
{
  "status": {
    "host": "pg-node-2.example.test",
    "port": 8443,
    "tokenFile": "/etc/peegeeq/pg-node-2.token",
    "trustFile": "/etc/peegeeq/status-ca.pem"
  }
}
```

Start the remote supervisors first. The `/node` response includes `memberNodeIds` and
`hasLocalHistory`. Even an empty receipts directory counts as history. A conflicting observation
or incomplete peer list returns HTTP 409. A failed status request returns HTTP 503. Inspect
the actual state before retrying. The checks are observations made before lease acquisition.
They provide neither an atomic lock across machines nor proof of physical fencing.

**Jenkins.** The full suite, including a resumed full suite, now has a 360-minute pipeline
timeout in the working tree. Targeted runs keep 150 minutes. The regression stage contract
failed before the change and all 14 cases passed afterwards. Jenkins validated the pipeline
definition. Offline Maven validation passed for both UI modules in the Playwright image with
JDK 25 and JDK 27 mounted. This checked toolchain selection only. The full job and browser
tests still require verification. See `logs/8b-timeout-lint-20261221.log` and
`logs/8b-host-jdk-ui-validate-20261221.log`.

**Verification on the Jenkins host.** The new routed refusal case returned 200 before the
change. It now checks HTTP 409, stopped PostgreSQL and absent Consul control. The reactor
rebuild passed. All listed tests ran without failures, errors or skips. Logs have prefix
`logs/8b-host-peer-green-` and suffix `-20261221.log`.

| Scope | Class | Tests run |
| --- | --- | ---: |
| core | PgSupervisorMainTest | 4 |
| core | PgLocalStateStoreTest | 36 |
| core | PgBootstrapPeersTest | 26 |
| integration | PgBootstrapPeersIntegrationTest | 1 |
| integration | PgStatusServerIntegrationTest | 25 |
| integration | PgNodeRuntimeIntegrationTest | 8 |
| guards | SchemaInitializerTestInfrastructureGuardTest | 1 |
| guards | RecursiveFutureLoopGuardTest | 3 |
| guards | VertxAsyncForbiddenPatternsGuardTest | 3 |
| guards | OnSuccessExceptionSwallowingGuardTest | 8 |
| guards | DisabledTestsGuardTest | 2 |
| guards | VertxTeardownAfterFailureGuardTest | 3 |
| guards | InvalidDurationLiteralGuardTest | 2 |

**Profile D.** The separate integration run of `HaProxyConnectionFailoverTest` passed all
6 tests with no errors or skips in the isolated Jenkins host checkout. See
`logs/8b-host-profile-d-it-20261221.log`. The subsequent full run from `beginning` is in §9.56.

### 9.50 Phase 8b. Interrupted first policy confirmation, 2026-12-21

**Data model.** Use the existing local request, action receipts, current process state,
deployment, peer status, stored cluster settings and Consul control record. Derive eligibility
at command time. Add no persistent fields. Only the initial writer can resume, under a new
generation and the unchanged operation ID.

**Contract.** Accept an explicit certificate-authenticated `POST /bootstrap` with the observed
generation and revision after lease expiry. Require the original withdrawn intent, no confirmed
policy and the exact original pending policy. Require the settings to exist and equal deployment.
Verify all peers again. Require stopped PostgreSQL and exactly four receipts per generation
from first acquisition through the observed generation. The bootstrap receipt holds the original
request. Primary start, installation of the first policy and subsequent stop after supervisor
failure must each have completed with the expected result. Check the exact retained revision
in the acquisition transaction. Renew before starting and repeat coverage and policy checks
before admitting writes.

**Refusals and failures.** Reject missing, stale or owned control, changed operation or settings,
unavailable peers, grants, quarantine, restarts, partial writes, missing or foreign receipts
and uncertain effects. Propagate file, coordinator and monitor failures. Never release another
owner's lease or recreate missing settings during recovery. A lost response after confirmation
or after publication remains outside this procedure.

**Verification on the Jenkins host.** In `PgNodeRuntimeIntegrationTest`, the coordinator proxy
rejected the first policy confirmation. The original retry failed with HTTP 409 after expiry
(`logs/8b-host-resume-red-it-20261221.log`). After the change, the test observed a stopped
writer, no HAProxy route, and refusal while owned and on a stale revision. A retry with the
released revision served generation 2 with the same operation ID. The production manager
committed a row through HAProxy and read the row count.

The reactor rebuild passed. The following runs had zero failures, errors and skips. Logs have
prefix `logs/8b-host-resume-green-` and suffix `-20261221.log`.

| Scope | Class or method | Tests run |
| --- | --- | ---: |
| core | PgSupervisorLoopTest | 11 |
| core | PgLocalStateStoreTest | 36 |
| core | PgBootstrapPeersTest | 26 |
| core | PgBootstrapRecoveryTest | 15 |
| integration | PgNodeRuntimeIntegrationTest.interruptedConfirmationResumesOnlyAfterExpiry | 1 |
| guards | Same seven classes and per-class counts as §9.49 | 22 |

**Regression checks after recovery changes.** In `logs/8b-host-resume-regression-it-20261221.log`,
`PgBootstrapIntegrationTest` ran 11 tests and `PgPrimaryElectorQueueingIntegrationTest` ran 5.
`PgNodeRuntimeIntegrationTest` reran 2 methods, `priorPeerHistoryRefusesBootstrapBeforeCreatingControl`
and `writesSurviveTwoOperatorTakeoversAndRejoins`. All passed without skips. The final guard run
repeated all 22 checks with the same counts and no failures, errors or skips. See
`logs/8b-host-resume-final-guards-20261221.log`.

**Limits.** No automatic retry. No recovery from an unknown process effect, a confirmed policy
without publication, or a published intent without an active grant. This run did not qualify
independent fencing, whole-VM pause or restored coordination.

### 9.51 Phase 8b. Recover the first confirmed policy before activation

**Data model.** Consul owns the revision, lease, operation and confirmed policy. The local
request and action receipts still identify each attempted generation. The existing stop
receipt's reason records failure during publication, before activation can begin. The grant
file records its mode, generation, operation, policy revision, node and state. A closed grant
alone cannot distinguish failed publication from a supervisor failure after admitting writes.
No new persistent field or recovery flag is needed.

**Contract.** Keep §9.50 for an unconfirmed first policy. Also accept an exact first confirmed
policy with withdrawn intent after loss of the confirmation reply. Require no grant in that
case. After rejected publication or a lost publication reply, require the specific stop reason
and a matching closed grant. Accept only withdrawn or serving intent for the original operation.
All peer, process, settings, receipt, lease expiry and operator revision checks still apply.
Reacquire withdrawn intent without removing the confirmed policy. Reinstall that policy with
admission closed. Check replication before installation and after publication. Prepare and
activate a new generation's grant. Never reuse the old grant.

**Failure cases.** Refuse an unrelated, open, prepared, stale or missing required grant, an
ambiguous stop, partial storage, mismatched revision or standby set, prior takeover, or any
uncertain local effect. Propagate storage failures. Reject stale acquisition and lost ownership.
A failed policy installation, publication, coverage check or activation keeps admission closed.
Test a rejected update and a committed update whose reply is lost at both coordinator steps.
Verify a write through the original endpoint only after the new generation serves.

**Operator procedure.** Read `/cluster` and `/node` over TLS. Check the request and local
receipts on the initial writer. Wait for the old lease to expire. Leave the files and the
Consul record intact. Use the current generation and revision from the unowned record for
`POST /bootstrap` on that writer's certificate-authenticated edit port. Use the same deployment
mode. The following table assumes a stopped process and all other §9.50 checks.

| Retained first policy and phase | Local grant | Completed stop reason | Action |
| --- | --- | --- | --- |
| Pending, withdrawn | Absent | Supervisor failed | Repeat installation and confirmation |
| Confirmed, withdrawn | Absent | Supervisor failed | Reinstall the confirmed policy |
| Confirmed, withdrawn | Matching and closed | Bootstrap publication failed | Reinstall and retry publication |
| Confirmed, serving | Matching and closed | Bootstrap publication failed | Withdraw at acquisition, reinstall and republish |
| Other combinations | Any | Any | Refuse recovery |

A generation with a failed activation cannot use the publication failure reason. Older
installations that recorded a generic stop alongside a closed grant lack the evidence for
this retry. A stale revision or conflicting state returns HTTP 409. Inspect storage and
coordinator failures before issuing another command. Never remove a grant to force recovery.

**Before the change.** The three new fault cases returned HTTP 409 even on a current retry.
The rejected-confirmation case passed. Five of the 27 recovery tests failed. See
`logs/8b-host-confirmed-red-it-20261221.log` and `logs/8b-host-confirmed-history-red-core-20261221.log`.

**Run on the Jenkins host, 2026-12-21.** Rebuilt `peegeeq-pg-failover` with its dependencies.
The four cases in `PgNodeRuntimeIntegrationTest.interruptedBootstrapResumesOnlyAfterExpiry`
covered rejection before and loss of the successful reply after each of confirmation and
publication. The proxy returned HTTP 503 in place of the reply after checking that Consul had
returned 200 in the two lost-reply cases. Every case observed a stopped process and no writer
route, refused an owned record and a stale revision, then reacquired withdrawn intent at the
current revision. The test decoded the acquisition transaction and checked the complete intent.
All four retained the operation and first policy, served under generation 2 and committed a
row through HAProxy. This was an explicit retry in manual mode. The coordinator used three
Consul servers. The logs have prefix `logs/8b-host-confirmed-green-` and suffix `-20261221.log`.

| Scope | Class | Tests run |
| --- | --- | ---: |
| core | PgSupervisorLoopTest | 11 |
| core | PgLocalStateStoreTest | 36 |
| core | PgBootstrapPeersTest | 26 |
| core | PgBootstrapRecoveryTest | 27 |
| integration | PgNodeRuntimeIntegrationTest | 4 |

**Regression checks.** The two logs are `logs/8b-host-confirmed-regression-it-20261221.log`
and `logs/8b-host-confirmed-regression-guards-20261221.log`. Across the final runs all 142
tests passed with no failures, errors or skips. The regression runs used the integration
profile in `peegeeq-pg-failover` and `*GuardTest` in `peegeeq-test-support`.

| Scope | Class | Tests run |
| --- | --- | ---: |
| integration | PgBootstrapServingIntegrationTest | 5 |
| integration | PgTakeoverIntegrationTest | 2 |
| integration | PgPolicyInstallationIntegrationTest | 4 |
| integration | PgPrimaryElectorQueueingIntegrationTest | 5 |
| guards | SchemaInitializerTestInfrastructureGuardTest | 1 |
| guards | RecursiveFutureLoopGuardTest | 3 |
| guards | VertxAsyncForbiddenPatternsGuardTest | 3 |
| guards | OnSuccessExceptionSwallowingGuardTest | 8 |
| guards | DisabledTestsGuardTest | 2 |
| guards | VertxTeardownAfterFailureGuardTest | 3 |
| guards | InvalidDurationLiteralGuardTest | 2 |

The integration regression selection was

```text
PgBootstrapServingIntegrationTest#servingInstallsConfirmsPreparesPublishesAndOpensAdmissionForRevisionOne+aFailedConfirmationLeavesThePolicyPendingAndAdmissionClosed+aFailedPublicationLeavesAPreparedGrantUnopenedAndAdmissionClosed+aGateThatDoesNotOpenClosesTheGrantAndAdmitsNothing+aRerunAfterAFailedPublicationIsRefusedBecauseOwnershipWasRetired
PgPolicyInstallationIntegrationTest#installationWithoutAPendingPolicyIsRefused+installationWhileTheIntentIsNotWithdrawnIsRefused+aFailedInstallationRecordsAnUnknownReceiptAndLeavesAdmissionClosed+ownershipLostWhileThePolicyIsInstalledFailsTheCallAndKeepsAdmissionClosed
PgTakeoverIntegrationTest#theCutoverServesTheNewWriterWithOnlyTheSurvivingStandbyRequired+rejoinKeepsAdmissionClosedWhenAPeerIsLostAfterPublication
PgPrimaryElectorQueueingIntegrationTest
```

**Limits.** The operator still needs evidence of a completed stop. An interrupted grant
activation or an unconfirmed process stop requires separate reconciliation. No automatic
retry, abrupt supervisor death, VM pause, independent fencing or restored coordinator was
tested in this run.

### 9.52 Phase 8b. Distinguish completed activation from interrupted admission

**Data model.** The current control record, the original bootstrap request, the local action
receipts and the grant remain authoritative. Derive a completed operation from the running
supervisor's ownership, an exact serving first policy, the matching open grant, the completed
start and installation receipts and fresh writer coverage. An active generation has no stop
receipt. Earlier generations still require confirmed stops. Store no completion flag.

**Contract.** After an uncertain operator response read the current generation and revision
and repeat the authenticated command on the original node. Check a live result without
restarting PostgreSQL, changing policy, reacquiring ownership or reopening admission. Reject
a stale observation, changed request, conflicting history or unverified ownership. A
post-publication coverage failure precedes any attempt to activate the grant. Distinguish
that failure in the existing stop reason. Only the serving first policy, a matching closed
grant and a completed stop for that failure can use this additional retry after expiry.

**Failure cases.** Reject unowned or unrelated observations for a live result, malformed or
missing evidence, a closed or prepared live grant, a stop in the current live generation,
quarantine and unverified replication coverage. Propagate failed file and coordinator reads
and failed coverage checks. If the supervisor attempted to open admission, failed activation
can no longer prove absence of writes. Keep the stopped writer closed after expiry and refuse
bootstrap. Inspect control, grant, process state and the actual routed transaction result.

**Operator procedure.** Keep the original request, state directory and control entry.
Read `/cluster` and `/node` with the TLS bearer credential. Send the original writer's
`nodeId` and the newly observed `generation` and `revision` to `POST /bootstrap` with the
operator certificate. Zero values apply only when the control record is absent.

| Evidence | Meaning and next action |
| --- | --- |
| Original supervisor holds the exact serving record with an open grant | Verify the request, start and installation receipts, writer role, coverage and lease freshness. A completed response acknowledges the original operation. |
| Unowned serving record, stopped writer, matching closed grant and completed stop with reason `Bootstrap coverage failed before activation` | Restore the required standby. Recheck peer evidence and retry with the released revision under §§9.50–9.51. |
| The grant could have opened, or the stop is uncertain | Keep admission closed. Inspect the writer, replicas, receipts and coordinator history under system design §5.7. Bootstrap cannot establish which writes were acknowledged. |

The live check reports completion only for the observed operation. Check the application
route separately. On a conflict refresh the observation. On a failed read or coverage
check investigate the failure before retrying. A general supervisor failure alongside a
closed grant still cannot establish whether admission opened.

**Before the change.** The repeat command on the live writer and the retry after a failed
coverage check both returned HTTP 409. Four of the 40 recovery tests failed. The first
gate test resolved the PostgreSQL path before provisioning. It failed during setup and
provided no gate evidence. The corrected test reads the path after provisioning. See
`logs/8b-host-admission-red-21-it-20261221.log`,
`logs/8b-host-admission-history-red-21-core-20261221.log` and
`logs/8b-host-admission-evidence-red-21-it-20261221.log`.

**Verification on the Jenkins host, 2026-12-21.** The isolated checkout passed
`mvn clean install -DskipTests -pl :peegeeq-pg-failover -am`. The default test profile ran
`PgSupervisorLoopTest` (11), `PgLocalStateStoreTest` (36), `PgBootstrapRequestTest` (14)
and `PgBootstrapRecoveryTest` (40). The `integration-tests` profile ran four methods in
`PgNodeRuntimeIntegrationTest`. All 105 tests passed with no skips.

| Method | Observed result |
| --- | --- |
| `aLostOperatorReplyCanBeVerifiedWithoutRestartingTheWriter` | The client discarded the first reply. Zero generation and revision returned 409. The current observation confirmed completion. The control record and PostgreSQL start time stayed unchanged. A second write committed through HAProxy. |
| `liveVerificationNeedsOriginalEvidenceAndCurrentCoverage` | A different operation returned 409. An unreadable JSON request and a missing standby each returned 503. Restoring the request and standby allowed confirmation and another write. |
| `coverageFailureBeforeActivationCanResumeAfterExpiry` | The writer stopped with a closed grant and no route. After lease expiry and standby recovery, generation 2 served the original intent. A repeat command confirmed completion between routed writes. |
| `aFailedGateOpenCannotBeReplayedAfterExpiry` | Restoring the admission file after expiry left bootstrap blocked with HTTP 409. PostgreSQL stayed stopped, the grant stayed closed, HAProxy had no writer and the unowned control record stayed unchanged. |

The reply test discards a received response. It does not interrupt the transport.
Logs are `logs/8b-host-admission-green-21-build-20261221.log`,
`logs/8b-host-admission-green-21-core-20261221.log` and
`logs/8b-host-admission-green-21-it-20261221.log`.

**Regression checks.** The `integration-tests` profile also passed
`PgNodeRuntimeIntegrationTest#interruptedBootstrapResumesOnlyAfterExpiry` (4) and
`PgTakeoverIntegrationTest#rejoinKeepsAdmissionClosedWhenAPeerIsLostAfterPublication` (1).
The four bootstrap cases covered rejection and lost replies at confirmation and publication.
Each refused the stale revision and committed a write through HAProxy under generation 2.

The `peegeeq-test-support` selection `*GuardTest` passed 22 tests.

| Class | Tests run |
| --- | ---: |
| `SchemaInitializerTestInfrastructureGuardTest` | 1 |
| `RecursiveFutureLoopGuardTest` | 3 |
| `VertxAsyncForbiddenPatternsGuardTest` | 3 |
| `OnSuccessExceptionSwallowingGuardTest` | 8 |
| `DisabledTestsGuardTest` | 2 |
| `VertxTeardownAfterFailureGuardTest` | 3 |
| `InvalidDurationLiteralGuardTest` | 2 |

All 132 tests across the four selections passed with zero failures, errors or skips.
See `logs/8b-host-admission-regression-21-it-20261221.log` and
`logs/8b-host-admission-regression-21-guards-20261221.log`.
These checks exclude abrupt supervisor death, VM pause, hardware watchdog fencing,
coordinator restore and the full release pipeline.

### 9.53 Phase 8b. Supervisor process loss with the watchdog off

**Data model and contract.** Consul owns the writer lease, generation and intent. The
standby position belongs to a separate session. The durable grant records local permission
for one operation. Only a live supervisor with fresh ownership can authorise admission.
PostgreSQL process state, the HAProxy route and committed writes are independent observations.
No new production state is stored. Child process ports are temporary fixture data.

**Failure cases.** A failed launch, early child exit, missing or malformed port report,
timeout, failed termination or failed cleanup must fail the test. A lost standby observer
must not authorise promotion. The writer must retain its record through expiry of that
observer's position. For a lost writer supervisor with no watchdog, check the actual
PostgreSQL process and routed transaction after expiry with takeover disabled. A new
supervisor must refuse a running PostgreSQL process. After a confirmed external stop,
open the same state directory, check the closed grant and refuse bootstrap replay.
Neither a successful write nor a failed write alone proves independent exclusion.

**Interruption during revocation.** Check both sides of the real `pg_ctl stop` command
during a planned switchover. Terminate the child before sending the command or after
a successful exit and before delivery of that result. Require a lost HTTP reply, the
selected child exit code, a closed grant, a pending stop receipt and the original owned
record before expiry. A failed command, missing receipt, premature release or successful
operator reply fails the test. Recheck the physical process and route independently.
A pending stop cannot establish exclusion or authorise bootstrap after expiry.

**Test setup.** `PgSupervisorProcess` runs a single supervisor in a separate JVM.
Its PostgreSQL instance remains in its own container. `PgSupervisorMain` accepts a
package-private command runner for this test. The production entry point still creates
`LocalCommandRunner`. The test forwards commands to that runner. In the two stop cases
the child exits immediately before sending `pg_ctl stop` (81) or after the process returns
zero and before reporting the result (82). The test driver checks the exit code separately
from the failed HTTP request. Neither the deployment file nor the operator API accepts
a fault setting.

The observer case enables automatic takeover on the surviving eligible standby. The
writer death and stop cases use manual takeover and leave the record unowned after
expiry. They test exclusion without introducing a second writer. The HAProxy fixture
uses a PostgreSQL protocol check. It has no independent lease check.

**Initial checks.** The assertion that PostgreSQL had stopped after writer lease expiry
failed with `RUNNING` in `logs/8b-host-supervisor-probe-21-it-20261221.log`. The standby
observer case passed. Before enabling the stop interruptions, both tests failed because
the switchover returned an HTTP response. See
`logs/8b-host-revocation-probe-21-it-20261221.log`.

**Results on the Jenkins host, 2026-12-21.** With the watchdog off, the old writer
committed through HAProxy after its lease expired in two cases. The following results
cover the unprotected branch of S19 and S54 and restart evidence for S24.

| Fault | Observed result |
| --- | --- |
| Standby observer JVM killed | Its published position expired. Its PostgreSQL process remained running. The writer retained the same owned record and committed another write. |
| Writer supervisor JVM killed | The stored grant was open. After expiry, PostgreSQL was still running and committed another write through HAProxy. |
| Child exited before sending the stop command | The grant was closed and the stop receipt was pending. After expiry, PostgreSQL was still running and committed another write through HAProxy. |
| Child exited after successful stop and before recording the result | The grant was closed and the same type of receipt remained pending. PostgreSQL was stopped. HAProxy had no writer. |

In both interrupted stops, the original record remained owned immediately after the lost
reply. It expired without a voluntary release. Startup refused a running writer. The
fixture stopped that writer externally before reopening its directory. In all three
writer cases, restart reported a stopped process and closed grant. Bootstrap returned
409 with the current unowned revision. Control stayed unchanged and a transaction
could not start. Both interrupted stop receipts remained pending.

**Operator action.** Treat unexpected supervisor loss with no independent fencing as
an unprotected writer incident. Prevent a second writer, confirm exclusion of the old
writer and reconcile transactions before resuming service. Preserve the original
history. A closed grant and a pending stop receipt alone do not establish exclusion.

**Verification.** The isolated checkout passed
`mvn clean install -DskipTests -pl :peegeeq-pg-failover -am`. The three test selections
passed 77 tests with zero failures, errors or skips.

| Selection | Class | Tests run |
| --- | --- | ---: |
| Core | `PgSupervisorMainTest` | 4 |
| Core | `PgLocalStateStoreTest` | 4 |
| Core | `PgBootstrapRecoveryTest` | 40 |
| Integration | `PgNodeRuntimeIntegrationTest` | 5 |
| Integration | `PgCtlProcessControlIntegrationTest` | 2 |
| Guard | `SchemaInitializerTestInfrastructureGuardTest` | 1 |
| Guard | `RecursiveFutureLoopGuardTest` | 3 |
| Guard | `VertxAsyncForbiddenPatternsGuardTest` | 3 |
| Guard | `OnSuccessExceptionSwallowingGuardTest` | 8 |
| Guard | `DisabledTestsGuardTest` | 2 |
| Guard | `VertxTeardownAfterFailureGuardTest` | 3 |
| Guard | `InvalidDurationLiteralGuardTest` | 2 |

```text
mvn test -pl :peegeeq-pg-failover -Dtest=PgSupervisorMainTest,PgLocalStateStoreTest#loadedOpenGrantStartsClosedDurably+loadedPreparedGrantStartsClosed+pendingReceiptSurvivesRestartAndStaysPending+quarantineClosesTheGrantAndBlocksAdmissionAcrossRestart,PgBootstrapRecoveryTest
mvn test -Pintegration-tests -pl :peegeeq-pg-failover -Dtest=PgNodeRuntimeIntegrationTest#standbyObserverDeathDoesNotTransferOwnership+writerDeathWithoutWatchdogLeavesPostgresUnprotected+interruptedRevocationKeepsTheStopPending+standbyInitiatesTakeoverAndPeerFollowsWithoutOperatorCommands,PgCtlProcessControlIntegrationTest#missingControlBinaryFailsEveryOperation+aRunnerThatReturnsNoResultFailsEveryOperation
mvn test -pl :peegeeq-test-support '-Dtest=*GuardTest'
```

Logs have prefix `logs/8b-host-supervisor-loss-21-` and suffix `-20261221.log`.
The four sections are `build`, `core`, `it` and `guards`. The test used a standby observer.
It did not exercise an independent sidecar, a qualified watchdog, VM pause, concurrent
takeover from an orphan writer, coordinator restore or the full release pipeline.

### 9.54 Phase 8b. Consul quorum loss and recovery

**Data model and contract.** Consul owns the control record, session, generation and
revision. Local grants and receipts remain node evidence. PostgreSQL role, process state,
routing and transaction results are independent observations. The fixture pauses members of
one three-voter group. Its supervisors use a reachable agent throughout the fault. No
persistent field is added.

**Failure cases.** One unavailable follower must leave the current writer in service and
permit a later authorised ownership change under the surviving majority (S17). Without a
majority, unverified control cannot authorise a takeover. The writer must close its grant
and stop. Check both standby roles, the status response, the HAProxy route and a real
transaction. After the original quorum returns, check the next writer and the previously
committed data (S18). Pause, inspection or resume errors, missing votes, absent status
evidence and expired test deadlines must fail the test. Attempt cleanup of each paused
container even when a check or another cleanup fails.

**Fault selection.** Each supervisor keeps its own Consul node identity and uses the
first server's HTTP endpoint. For S17 the test checks all three voters and the single
leader in the Raft configuration, then pauses a follower other than that endpoint.
The standby supervisors run in automatic mode. For S18 the test pauses the other
two servers and uses manual mode to check explicit takeover refusal and stale revisions.
Both cases inspect the Docker pause state and run cleanup on success and failure.

**Initial checks.** With only one follower paused, the minority test failed at
`pg-node-1 still running` and the switchover case passed
(`logs/8b-host-quorum-probe-21-it-20261221.log`). With two paused servers the writer
lost renewal and stopped. The first consistent catalog read after resuming the servers
timed out. That run failed before proving recovery
(`logs/8b-host-quorum-live-21-it-20261221.log`). The fixture now retries a timed-out
catalog read within the original 30-second readiness deadline. Each request is bounded by
five seconds and the remaining budget. Other transport failures propagate immediately.

**Minority result, 2026-12-21.** In manual mode, loss of two voters ended renewal.
The original PostgreSQL writer stopped with its grant closed. No HAProxy writer was up
and the pool refused a transaction. `GET /cluster` returned 503 without control evidence.
Both standbys remained in recovery with no grants. The second node refused an operator
takeover with HTTP 409. Once the same servers resumed, the test read all three registered
members consistently and observed the original intent without an owner. The released
revision was higher. The former revision still returned 409. With the released revision,
node 2 acquired generation 2 and node 3 followed. A second routed insert committed and
the table contained two rows. The old writer remained stopped with its grant closed.
See `logs/8b-host-quorum-return-21-it-20261221.log`.

**Operator procedure.** Treat unavailable cluster status as unknown ownership. Keep
the existing state and control record. Restore the original quorum, read the current
generation and revision, and check the writer stop and standby roles. For manual
takeover use the observed unowned revision and follow the procedure in §9.44.
If coordinator history is missing or was restored from a snapshot, follow system
design §5.7 instead. The quorum return test preserved the original Consul data.

**Surviving majority and regression results.** With one follower paused, the writer
committed a second insert through HAProxy and retained the original owned control record.
The operator then requested switchover. The old writer stopped with a closed grant. The
standbys completed takeover and follow automatically while the voter remained paused.
Generation 2 served with node 3 required for synchronous replication. A third insert
committed and the table contained three rows.

**Verification on the Jenkins host.** The isolated checkout passed the clean reactor
build and 29 tests with zero failures, errors or skips. The two runtime selections
ran one and three cases respectively. The counts exclude the initial fault checks.

| Class | Tests run |
| --- | ---: |
| `PgNodeRuntimeIntegrationTest` | 4 |
| `ConsulLeaseCoordinatorIntegrationTest` | 3 |
| `SchemaInitializerTestInfrastructureGuardTest` | 1 |
| `RecursiveFutureLoopGuardTest` | 3 |
| `VertxAsyncForbiddenPatternsGuardTest` | 3 |
| `OnSuccessExceptionSwallowingGuardTest` | 8 |
| `DisabledTestsGuardTest` | 2 |
| `VertxTeardownAfterFailureGuardTest` | 3 |
| `InvalidDurationLiteralGuardTest` | 2 |

```text
mvn clean install -DskipTests -pl :peegeeq-pg-failover -am
mvn test -Pintegration-tests -pl :peegeeq-pg-failover -Dtest=PgNodeRuntimeIntegrationTest#minorityCannotKeepOrReplaceTheWriter
mvn test -Pintegration-tests -pl :peegeeq-pg-failover -Dtest=PgNodeRuntimeIntegrationTest#oneLostConsulFollowerPreservesOwnershipAndAllowsSwitchover+losingConsulStopsTheWriterBeforeAutomaticTakeover+writesSurviveTwoOperatorTakeoversAndRejoins,ConsulLeaseCoordinatorIntegrationTest#minorityCannotRenewOrReturnAuthoritativeRead+releaseWithoutQuorumFailsAndRetires+acquisitionAfterExpiryNeedsNoReplyFromFormerOwner
mvn test -pl :peegeeq-test-support '-Dtest=*GuardTest'
```

Logs are `logs/8b-host-quorum-return-21-build-20261221.log`,
`logs/8b-host-quorum-return-21-it-20261221.log`,
`logs/8b-host-quorum-recheck-21-it-20261221.log` and
`logs/8b-host-quorum-recheck-21-guards-20261221.log`.
The automatic connectivity regression isolated the writer from a healthy quorum.
See §9.55 for automatic recovery after loss of the majority. Independent sidecar behavior,
hardware watchdog operation, restored coordination history and the full release pipeline
require separate verification.

### 9.55 Phase 8b. Automatic recovery after Consul quorum loss

**Purpose.** After the coordinator majority returns, the cluster must restore a writer without an
operator command. During the loss no standby may become a writer. This is the automatic branch of S18.
§9.54 covers the manual branch.

**Data model and contract.** No stored field is added and no production code changed. Consul owns the
control record, its generation and its revision. PostgreSQL role, process state, the HAProxy route and
transaction results are independent observations. A standby derives its next action from the record on
each poll (§9.46). An unreadable record authorises nothing. Elapsed time authorises nothing. When the
majority returns, the record can name the old writer as owner until its session expires. Only an
unowned serving record permits the takeover.

**Failure cases.** A standby that read an owned record before the fault may still publish its position
after it. That update must fail and must not authorise a writer. A standby must not promote when its
own estimate of the lease ends. The old writer must stay stopped with a closed grant. A second route, a
route before the new record serves, a changed intent under generation 1, a pause or resume error and an
expired deadline must fail the test. Resume of both servers runs on success and on failure.

**Test setup.** `standbyTakesOverWithoutOperatorCommandsAfterTheMajorityReturns` in
`PgNodeRuntimeIntegrationTest` uses the three-voter group of §9.54, automatic mode, a 15 second lease
and the watchdog off. Node 3 is tagged `noFailover`. `HeldAnswerCommandRunner` runs the position query
of both standbys and holds its result. The test pauses two Consul servers while both results are held,
then releases them. Each standby therefore has one position update in flight on every run. The test
sends no takeover and no follow request after the fault.

**Checks during the loss.** Node 1 stopped within 10 seconds with a closed grant. HAProxy had no writer
and the pool refused a transaction. `GET /cluster` returned 503. Until the full lease time had passed
since the pause, repeated checks found no route and both standbys in recovery without a grant.

**Checks after the return.** Each reading of the record showed either generation 1 with the original
intent, or generation 2 owned by node 2. HAProxy never listed a writer before generation 2 served. Node 2
served in automatic mode with an open grant and node 3 required for synchronous replication. A second
insert committed through the original pool and the table contained two rows. Node 3 remained a standby.
Node 1 remained stopped with a closed grant.

**Expected ERROR lines.** One failed supervision operation on each standby comes from the held position
update. The writer logs one failed renewal, one demotion and one end of its loops. Each standby then
logs one failed coordinator read every 3.5 seconds until the majority returns. The runs logged 7 or 8
coordinator lines in total. The declared limit is 29, from the lease time plus the 30 second quorum
deadline. A longer outage in production produces proportionally more of these lines.

**Can the test fail.** Three changes were made in separate copies on the Jenkins host. Each failed the
new test for its own reason. See `logs/8b-host-auto-quorum-mutations-20261223.log`.

| Change | Failure |
| --- | --- |
| `PgStandbyLoop.action` waits instead of taking over | After 90 seconds the record was unowned at generation 1. The takeover comes from the standby loop alone. |
| Only one Consul server is paused | `pg-node-1 still running` |
| Node 2 is promoted by SQL during the loss | Expected role `standby`, found `primary` |

**Which server led.** The test does not choose the Raft leader before the fault. Two probe copies that
are not committed fixed it. With the leader on the server that stayed up, that server was the leader again
after the fault. With the leader on a paused server, leadership moved to the server that stayed up. Both
runs passed. In both, a consistent read succeeded within 0.5 seconds of the resume and generation 2
served 34.8 seconds after it. This is a measurement with a 15 second lease on one host. It is not a
recovery target. Logs are `logs/8b-host-auto-quorum-leader-survives-20261223.log` and
`logs/8b-host-auto-quorum-leader-paused-20261223.log`.

**Verification on the Jenkins host, 2026-12-23.** An isolated checkout of `d519ba79` held the two test
files of this section, compared by SHA-256. The clean reactor build passed.
`PgNodeRuntimeIntegrationTest` ran in four parallel parts of 6, 5, 6 and 6 cases that together ran every
case of the class once. The new test ran in the second part with the other quorum tests in one JVM. All
48 tests below passed with zero failures, errors or skips.

| Selection | Class | Tests run |
| --- | --- | ---: |
| Integration | `PgNodeRuntimeIntegrationTest` | 23 |
| Integration | `ConsulLeaseCoordinatorIntegrationTest` | 3 |
| Guard | `SchemaInitializerTestInfrastructureGuardTest` | 1 |
| Guard | `RecursiveFutureLoopGuardTest` | 3 |
| Guard | `VertxAsyncForbiddenPatternsGuardTest` | 3 |
| Guard | `OnSuccessExceptionSwallowingGuardTest` | 8 |
| Guard | `DisabledTestsGuardTest` | 2 |
| Guard | `VertxTeardownAfterFailureGuardTest` | 3 |
| Guard | `InvalidDurationLiteralGuardTest` | 2 |

```text
mvn clean install -DskipTests -pl :peegeeq-pg-failover -am
mvn test -Pintegration-tests -pl :peegeeq-pg-failover -Dtest=PgNodeRuntimeIntegrationTest#standbyTakesOverWithoutOperatorCommandsAfterTheMajorityReturns
mvn test -Pintegration-tests -pl :peegeeq-pg-failover -Dtest=PgNodeRuntimeIntegrationTest#twoEligibleSupervisorsRaceForOneRevisionAndTheLoserFollows+standbyObserverDeathDoesNotTransferOwnership+writerDeathWithoutWatchdogLeavesPostgresUnprotected+interruptedRevocationKeepsTheStopPending+aFailedGateOpenCannotBeReplayedAfterExpiry
mvn test -Pintegration-tests -pl :peegeeq-pg-failover -Dtest=PgNodeRuntimeIntegrationTest#oneLostConsulFollowerPreservesOwnershipAndAllowsSwitchover+minorityCannotKeepOrReplaceTheWriter+standbyTakesOverWithoutOperatorCommandsAfterTheMajorityReturns+standbyInitiatesTakeoverAndPeerFollowsWithoutOperatorCommands+losingConsulStopsTheWriterBeforeAutomaticTakeover
mvn test -Pintegration-tests -pl :peegeeq-pg-failover -Dtest=PgNodeRuntimeIntegrationTest#publishedIntentCannotRouteToAFailedAdmission+anInterruptedReleaseLeavesTheRouteClosedUntilExpiry+writesSurviveTwoOperatorTakeoversAndRejoins+aPairWithoutAnotherStandbyCannotResumeWrites+priorPeerHistoryRefusesBootstrapBeforeCreatingControl+aLostOperatorReplyCanBeVerifiedWithoutRestartingTheWriter
mvn test -Pintegration-tests -pl :peegeeq-pg-failover -Dtest=PgNodeRuntimeIntegrationTest#interruptedBootstrapResumesOnlyAfterExpiry+liveVerificationNeedsOriginalEvidenceAndCurrentCoverage+coverageFailureBeforeActivationCanResumeAfterExpiry
mvn clean test -Pintegration-tests -pl :peegeeq-pg-failover -Dtest=ConsulLeaseCoordinatorIntegrationTest#minorityCannotRenewOrReturnAuthoritativeRead+releaseWithoutQuorumFailsAndRetires+acquisitionAfterExpiryNeedsNoReplyFromFormerOwner
mvn clean test -pl :peegeeq-test-support '-Dtest=*GuardTest'
```

The new test also passed three runs of its own, in 114.9, 152.4 and 113.8 seconds. After the first run
two comments were shortened. After the second the limit of the coordinator lines changed from 35 to 29.
The third run, the class parts and the guards used the final files. Logs have prefix
`logs/8b-host-auto-quorum-` and suffix `-20261223.log`. The sections are `build`, `run1` to `run3`,
`class-1` to `class-4`, `coordinator` and `guards`.

One attempt started six of these fixtures at the same time. Disk load on the host made `pg_ctl start`
time out in all six before any fault was injected (`overloaded`). Those runs are not counted. Run at most
four of these fixtures at once on this host, with staggered starts.

**Operator procedure.** In automatic mode no command is needed after the original quorum returns. Expect
the takeover only after the old session expires. Confirm the new generation, the open grant and the
former writer's stop before `/rejoin` (§9.44). With the watchdog off, the exclusion of the old writer
rests on its own supervisor. §9.53 shows the case where that supervisor is lost.

**Limits.** The original Consul data was preserved. Restored or missing coordinator history, an
independent sidecar, a hardware watchdog and a VM pause require separate verification.

### 9.56 Phase 5. Full Jenkins regression, 2026-12-24

**Acceptance.** The PeeGeeQ job must check out the published revision and run `TEST_SUITE=all`
with `ALL_TESTS_START_MODULE=beginning`. Check the actual cases in the archived XML against the
console and source inventory. Require the profile D repair, all Java modules in the reactor
and both UI modules under Vitest and Playwright. No production state changed.

| Build | Revision | Duration | Result |
| --- | --- | --- | --- |
| #44 | `2b5872e4` | 2 h 50 min 25 s | One failure in 5,127 tests. The Java failure prevented UI execution. |
| #45 | `2b5872e4` | 43 min 35 s | All 2,121 cases passed from `peegeeq-examples`. This partial run checked the remaining modules. |
| #46 | `97345f0c7c75e499b0ee2dabfe5eabd72054a74b` | 3 h 30 min 21 s | Full run from `beginning`. All 7,248 cases passed with zero failures, errors or skips. |

**First failure and repair.** In #44, `PgRejoinControlIntegrationTest` ran 29 cases.
`aRebuildRemovesWhatAnInterruptedOneLeft` failed because the fixture interrupted the first
`mv`, which saved the configuration. The test required an interruption after setting the old
data directory aside. Commit `97345f0c` matched the program and both paths and checked
`PG_VERSION` in the renamed directory before retrying. It also chained two discarded
assertion futures. Only the test and its command runner changed.

**Local verification.** After `mvn clean install -DskipTests -pl :peegeeq-pg-failover -am`,
the integration profile ran the failing method alone (1), four related methods (4) and
the whole `PgRejoinControlIntegrationTest` class (29). All passed. The selections overlap.
The seven `*GuardTest` classes in `peegeeq-test-support` passed 22 cases with the per-class
counts in §9.54. See `logs/phase5-44-rejoin-{build,method,related,class}.log` and
`logs/phase5-44-guards.log`.

**Build #46.** Jenkins applied the six-hour limit and rebuilt all 21 reactor entries.
The Playwright image `v1.60.0-noble` mounted JDKs 25 and 27 read-only and ran Java 27.0.1.1.

| Scope | Tests run | Checks included |
| --- | ---: | --- |
| `peegeeq-db` | 1,186 | `HaProxyConnectionFailoverTest` 6, including failback to the replacement primary |
| `peegeeq-pg-failover` | 1,217 | `PgRejoinControlIntegrationTest` 29 |
| Other Java modules | 3,200 | Includes all seven guard classes |
| Management UI | 563 | Vitest 144, Playwright 419 |
| Utilities UI | 1,082 | Vitest 836, Playwright 246 |

The 635 Java reports and four UI reports all contained executed cases. The 12 zero-count
console entries were outer classes with nested tests. Each corresponding XML report contained
6 to 70 cases. The three abstract coordinator contracts ran through their concrete Consul
classes. The separate `partitioned-release` job selection was outside phase 5.
The suite names and counts matched the combined inventory of #44 and #45.

Local evidence for each build uses `logs/phase5-jenkins-<number>-` followed by `console.log`,
`per-class.log`, `artifacts.zip` or `counts.csv`. The CSV lists actual case counts per report.
This closes the regression check. Independent fencing, restored coordinator history and the
45-second application recovery objective still require separate verification.

### 9.57 Phase 8b. Invalid Consul lease data, 2026-12-24

Consul supplies the session ID and lock delay. A released key omits `Session`. A present
field must contain a full UUID. The lock delay must be integer zero. No new state is stored.

The test acquired a lease through a proxy to a three-server Consul quorum. The proxy
changed the holder in a read reply. The elector had to fail the read and retire local
ownership. An independent client then checked the original record. A separate test changed
the session settings before acquisition and checked that the key remained absent.

Both reactor rebuilds passed. The integration profile ran `ConsulLeaseCoordinatorIntegrationTest`.
The local logs use `logs/8b-consul-session-<run>-20261224.log`. The selections overlap.

| Run | Tests | Failures | Errors | Skipped | Observation |
| --- | ---: | ---: | ---: | ---: | --- |
| `red` | 10 | 5 | 0 | 0 | The adapter accepted null, empty, whitespace-only and shortened session IDs. It granted ownership with a lock delay of 0.5. Consul omitted the session field after release. |
| `green` | 72 | 0 | 1 | 0 | The new cases passed. The coordinator exceeded the one-second deadline in `ownershipLapsesAtTheLeaseBudgetWithoutAWatchdog`. |
| `lapse` | 1 | 0 | 0 | 0 | The same method passed alone. |
| `class` | 72 | 0 | 0 | 0 | The full class passed with unchanged deadlines. |

The two Consul readiness polls now use `AsyncLoop`. Their entries were removed from the
recursive loop baseline. All 22 tests in the seven `peegeeq-test-support` guard classes passed
with zero skips (`guards`). The per-class counts match §9.54.

The cause of the timeout remains unknown. These checks cover the lease adapter and elector.
They do not establish end-to-end writer admission during coordinator restore or sidecar loss.

### 9.58 Phase 8b. Cluster and incarnation isolation (S37), 2026-12-24

Deployment configuration supplies the cluster ID, incarnation and member names. The four
Consul key paths derive from these values. Consul controls sessions by Consul node identity.
On a shared quorum, assign each independent supervisor its own Consul node identity and
restrict session writes to that node. Scope key permissions to the cluster and incarnation.
No production code or stored fields changed for S37.

Each case ran two PostgreSQL clusters with identical member names. Each had a writer and two
physical standbys. Both writers used the same three-server Consul quorum with default-deny
access control, manual bootstrap and the watchdog off. The first case varied the cluster ID
with a common incarnation. The other varied the incarnation with a common cluster ID.

Both writers served and committed through TCP. The tests checked separate lease holders,
different WAL positions, cluster settings and PostgreSQL parameter records. In both directions,
Consul returned HTTP 403 for reads, writes and deletes of the other deployment's four keys
with both supervisor and tuning tokens. It also refused supervisor requests to renew or destroy
the other writer and member sessions. The tests read back both sets of records. After the first
writer stopped and released its lease, the second retained its records and committed another change.

**Negative check.** Temporarily granting session writes on the shared `consul-` prefix allowed
one cluster to renew the other's lease. The test failed on HTTP 200 instead of 403. The restored
test file matched its original SHA-256 digest. The three reactor rebuilds passed.

| Run under `integration-tests` | Class | Tests | Failures | Errors | Skipped |
| --- | --- | ---: | ---: | ---: | ---: |
| `isolation` | `PgNamespaceIsolationIntegrationTest` | 2 | 0 | 0 | 0 |
| `mutation` | `PgNamespaceIsolationIntegrationTest` (different clusters only) | 1 | 1 | 0 | 0 |
| `classes` | `ConsulLeaseCoordinatorIntegrationTest` | 72 | 0 | 0 | 0 |
| `classes` | `PgNamespaceIsolationIntegrationTest` | 2 | 0 | 0 | 0 |

All 22 tests in the seven core guard classes passed with the counts in §9.54 (`guards-final`).
Local logs use `logs/8b-s37-<run>-20261224.log`. The selections overlap. The tests used fresh
coordinator state and test credentials. They did not restore a snapshot, check deployed
permissions or route through HAProxy.

### 9.59 Phase 8b. Interrupted promotion and checkpoint, 2026-12-25

Consul supplies the generation and operation ID. PostgreSQL supplies the live role and checkpoint
position. Local receipts record each action by generation, operation, action name and node.
No stored fields or takeover rules changed.

With the lease still held, a failed promotion or checkpoint left an `UNKNOWN` receipt. The tests
failed each command before it ran and discarded its reply after it succeeded. A retry checked
the role, completed both receipts on the same lease and kept application access closed. Retrying
an unknown checkpoint advanced the checkpoint position. A completed checkpoint was not repeated.

The takeover test now ends the supervisor immediately before and after the forced checkpoint.
Both cases left a completed promotion and a pending checkpoint in generation 2. HAProxy had
no writer route and a transaction failed. After expiry, the operator resumed the same operation
on the same node. Generation 3 had completed receipts for both actions. The earlier receipts
were unchanged. A routed write brought the row count to two.

**Verification on the Jenkins host.** The isolated checkout used `e6bf1364` and the same
five-file patch in all three directories. The reactor rebuild passed. Logs use
`logs/8b-host-checkpoint-<run>-20261224.log`. Every row had zero failures, errors and skips.

| Run | Class | Scope | Tests |
| --- | --- | --- | ---: |
| `startup` | `PgSupervisorMainTest` | Core, full class | 11 |
| `promotion` | `PgPromotionIntegrationTest` | Integration, full class | 19 |
| `runtime` | `PgNodeRuntimeIntegrationTest` | `anInterruptedTakeoverResumesOnItsOwnNode` | 10 |
| `interruptions` | `PgNodeRuntimeIntegrationTest` | Revocation (2), interrupted follow (2), re-join (4), restore (2) | 10 |

All 22 tests in the seven core guard classes passed with zero skips.
See `logs/8b-host-checkpoint-guards-20261225.log`.

**Windows runs.** All ten initial takeover cases failed during startup. The host treated
the Linux data path as relative. One of 11 core tests reproduced this. Startup now checks
for an absolute Unix data path under `docker exec`. Local deployments retain host path checks.
All 11 core tests then passed. All ten takeover cases next failed on unexpected socket reset
logs. The interrupted command now uses a separate TLS connection and checks any socket errors
as well as the failed request and child exit. The Consul readiness poll in the promotion class
now uses `AsyncLoop`.

The next Windows run had one error in ten cases (`pg_ctl status`). The repeat had two failures
in ten cases (standby start and a bootstrap admission query). The commands exceeded their
deadlines. The cause remains unknown. The deadlines are unchanged. See
`logs/8b-interrupted-checkpoint-<run>-20261224.log` for `runtime`, `paths-red`, `paths-final`,
`takeover`, `recovery` and `takeover-final`. These tests used watchdog mode off for recovery.
They do not cover independent fencing or restored coordinator history.

### 9.60 Phase 8b. Interrupted standby follow, 2026-12-26

The Consul control record supplies the generation, operation ID and writer identity. The
standby's local `follow-writer` receipt records the requested host, port and result.
PostgreSQL supplies the live receiver state through `pg_stat_wal_receiver`. No production
code or stored fields changed.

`PgFollowIntegrationTest` now injects failures at two points in the follow operation.
When the call failed before the follow began, the standby had no receiver connected to the
new writer. When the test discarded the reply after PostgreSQL confirmed streaming, the
standby had one receiver connected to the new writer. In both cases the monitor returned
the injected failure and recorded `UNKNOWN` with the requested address.

In both cases the retry completed the same receipt and confirmed streaming from the new
writer through the standby's own slot. The writer's elector still held the original record.
Before and after the retry the standby had no fresh ownership or open grant and refused
an application connection. The Consul readiness poll now uses `AsyncLoop`. Its entry was
removed from the recursive loop baseline.

**Local verification on Windows.** Both reactor builds passed (`build-red` and `build-final`).
The integration profile ran the following selections of `PgFollowIntegrationTest`.
The selections overlap. Logs use `logs/8b-follow-<run>-20261226.log`.

| Run | Scope | Tests | Failures | Errors | Skipped | Observation |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| `red` | Both retry cases | 2 | 1 | 0 | 0 | The original fixture failed before the follow in both cases. The lost-reply case expected one receiver and found zero. |
| `final` | Full class | 10 | 1 | 0 | 0 | Admission closure timed out before the lost-reply case could inject its failure. |
| `repeat` | Full class | 10 | 0 | 0 | 0 | Both retry cases passed with unchanged code and deadlines. |

The timed-out `docker exec` command had 576 ms left to query `pg_conf_load_time()`.
The cause remains unknown. All 22 core guard tests passed with the per-class counts in
§9.54 (`guards`). The fixture used one Consul agent with the watchdog off. The tests did
not restart a supervisor, route through HAProxy or restore coordinator history.

### 9.61 Phase 8b. Interrupted policy installation, 2026-12-26

The Consul control record supplies the generation, operation ID and pending durability
policy. The writer's local `install-policy` receipt records the requested policy and
result. PostgreSQL supplies the effective `synchronous_standby_names` setting and the
replication state of each standby. No production code or stored fields changed.

`PgPolicyInstallationIntegrationTest` now exercises the monitor instead of writing an
`UNKNOWN` result directly. The test observed three states before retrying.

| Interruption | Receipt | Effective setting |
| --- | --- | --- |
| The installation call failed before it changed PostgreSQL. | `UNKNOWN` | Empty |
| The test discarded the reply after PostgreSQL applied the policy. | `UNKNOWN` | `ANY 2 ("pg-node-2", "pg-node-3")` |
| The writer could not save the result after PostgreSQL applied the policy. | `PENDING` | `ANY 2 ("pg-node-2", "pg-node-3")` |

Each retry completed the original receipt with unchanged policy parameters. PostgreSQL
reported both required standbys in quorum. Before and after each retry the writer held
the original Consul record, had no open grant and refused an application connection.
The Consul readiness check now uses `AsyncLoop`. Its recursive loop baseline entry was removed.

**Local verification on Windows.** Both reactor builds passed (`build-red` and `build-final`).
The integration profile ran two overlapping selections of `PgPolicyInstallationIntegrationTest`.
Logs use `logs/8b-policy-<run>-20261226.log`.

| Run | Scope | Tests | Failures | Errors | Skipped | Observation |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| `red` | Three retry cases | 3 | 1 | 0 | 0 | The fixture failed before installation in both `UNKNOWN` cases. The lost-reply check detected an empty setting. |
| `final` | Full class | 15 | 0 | 0 | 0 | The lost-reply case installed the policy before returning the injected failure. |

All 22 core guard tests passed with the per-class counts in §9.54 (`guards`).
The fixture used one Consul agent with the watchdog off. It did not restart the
supervisor, route traffic through HAProxy or restore coordinator history.

### 9.62 Phase 8b. Interrupted planned stop, 2026-12-26

Consul holds the lease record. The writer stores its grant, quarantine and `stop-writer`
receipt locally. The generation, operation ID, action and node identify the receipt.
The stop reason is immutable. The process control reports whether PostgreSQL is running.
No production code or stored fields changed.

In `PgPlannedStopIntegrationTest`, an unavailable `pg_ctl` left the writer running.
Discarding the reply after a real stop left it stopped. In both cases the monitor
retired ownership and an independent Consul read returned the original record.
A second `stopAndRelease` failed with `PgLeaseProtocolException`. The receipt was
`UNKNOWN` with no recorded effect. An application connection failed.

The test then called `demote` with the original record and reason. Both calls completed
the original receipt with effect `STOPPED`. A separate status check confirmed the stop
and the test found `standby.signal` in the data directory. The grant stayed closed and
the quarantine remained in place. The Consul leader and lease renewal polls now use
`AsyncLoop`. Both entries were removed from the recursive loop baseline.

**Local verification on Windows.** Both reactor builds passed (`build-red` and `build-final`).
The integration profile ran two overlapping selections of `PgPlannedStopIntegrationTest`.
Logs use `logs/8b-stop-<run>-20261226.log`.

| Run | Scope | Tests | Failures | Errors | Skipped | Observation |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| `red` | Both interruption cases | 2 | 2 | 0 | 0 | Both used the unavailable command. The lost-reply check expected `STOPPED` and observed `RUNNING`. Both cases also logged admission command timeouts. |
| `final` | Full class | 5 | 0 | 0 | 0 | The lost-reply case ran the real stop first. Both interruption cases passed with unchanged deadlines. |

All 22 core guard tests passed with the per-class counts in §9.54 (`guards`).
The initial run timed out during a `pg_conf_load_time()` query and a `pg_ctl status`
check. The cause remains unknown. The fixture used one Consul agent with the watchdog
off. The interruption cases did not wait for lease expiry, restart the supervisor or
test successor acquisition after an unconfirmed stop.

### 9.63 Phase 8b. Uncertain lease release after a confirmed stop, 2026-12-27

Consul holds the authoritative lease record. A completed local stop receipt confirms the
PostgreSQL stop. It cannot establish whether Consul released the lease. No stored fields
or production code changed.

`PgPlannedStopIntegrationTest` now checks two outcomes. In the first case the release
fails before reaching Consul. An independent reader must see the unchanged record,
then observe expiry. In the second case the coordinator releases the lease and the
test discards its reply. The first independent read must show no holder.

Both cases require the successor to refuse the old record and acquire only from a
newer unowned revision with the same generation and intent. A retry by the retired
writer must leave the successor's record unchanged. The test checks the stopped
process, closed grant, completed receipt and absence of quarantine before and after
acquisition. It ends before promotion.

**Jenkins host verification.** Both rebuilds passed in an isolated checkout of
`64d436e8` with the working tree test changes. Logs use
`logs/8b-release-host-<run>-20261227.log` with `build-red`, `red`, `build-green`,
`green` and `guards`. The integration runs overlap.

| Run | Scope | Tests | Failures | Errors | Skipped |
| --- | --- | ---: | ---: | ---: | ---: |
| `red` | Both release cases with the request withheld in both | 2 | 1 | 0 | 0 |
| `green` | Full `PgPlannedStopIntegrationTest` with both release outcomes | 6 | 0 | 0 | 0 |
| `guards` | All seven `peegeeq-test-support` guard classes | 22 | 0 | 0 | 0 |

The initial lost-reply case detected that Consul still had a lease holder.
With the real release applied before discarding the reply, the first read showed
no holder. When the request never reached Consul, the reader observed the original
record and then expiry. In both cases the successor refused the old record and
acquired a new generation. The retired writer's retry left that record unchanged.
The fixture used one Consul agent with the watchdog off. This run tested manual
acquisition only. It did not exercise promotion, HAProxy routing or a full pipeline.
