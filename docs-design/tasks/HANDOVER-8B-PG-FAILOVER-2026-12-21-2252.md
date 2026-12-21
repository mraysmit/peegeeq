# Task 8 handover for PostgreSQL failover, phase 8b

**Snapshot taken 2026-12-21 at 22:52 UTC+08:00 (Asia/Shanghai)**
**Repository**  PeeGeeQ on `master` at `c486d09f263dbab50830e433c84213566beaf74c`

Phase 8b remains open. The last passing quorum test used operator commands after the
majority returned. **Next, test automatic recovery after two of three Consul voters
return.** Keep the original Consul data and issue no takeover or follow commands.

**Safety warning.** With the watchdog off, two interruption tests committed writes
through HAProxy after the writer lease expired. Confirm independent exclusion of the
former writer before allowing another writer. Section 3 describes the evidence.

## 1. Data model and contracts

| State | Authority | How to use it |
| --- | --- | --- |
| Cluster identity, incarnation, membership, node identity, paths, timing, watchdog and mode | Deployment JSON and referenced local files | Use one supervisor and one persistent state directory per node. Mode defaults to `manual`. Automatic failover requires `automatic`. |
| Writer intent, generation, operation, serving state, confirmed and pending policy | Consul control record under `/v1/kv/peegeeq/pg/<clusterId>/<incarnation>/primary-lock` | Read consistently. The session determines current ownership. Use the observed modification revision to reject stale actions. Retain the record through lease expiry. |
| Standby positions | Separate expiring Consul sessions | Read fresh positions for election and coverage. Loss of a position says nothing conclusive about the PostgreSQL process. |
| Desired cluster settings and PostgreSQL parameters | Separate revisioned coordinator records | Replace each record as a whole. Check application on each member. |
| First-start request, action receipts, grant, quarantine and scheduled restart | Local persistent state | Preserve across process restarts. Match grant mode, generation, operation, policy revision, node and state. A pending receipt leaves the effect uncertain. |
| Process role, admission, replication coverage, routing and committed data | Live PostgreSQL, supervisor, HAProxy and client observations | Check each independently. Derive completion from evidence. Never infer a successful stop from a closed grant or a successful promotion from a route. |

The generation identifies the acquisition. The revision can change within a generation.
A released record can carry the previous intent with a newer revision. HTTP 503 from
`/cluster` leaves ownership unknown. Use zero generation and revision only for an
observed absent record.

### Operator interface and owner decisions

- Run `dev.mars.peegeeq.failover.PgSupervisorMain` as the PostgreSQL operating system
  user. Pass the deployment JSON path as the only argument. See plan §9.44 for the
  complete deployment fields, PostgreSQL includes, admission files and prerequisites.
- Use TLS with a bearer token for remote reads on the read port. Inspect `/node`,
  `/cluster`, `/metrics` and `/history`. Edits require mutual TLS on a separate port.
  Keep the operator trust bundle separate. Keep tokens, keys and passwords out of Git and logs.
- The owner permits shell commands and code-loading PostgreSQL options in PP4.
  Treat anyone authorised to change the settings as trusted to execute code on every
  member. Keep edit credentials away from monitoring clients.
- Each operator POST names `nodeId` and the observed `generation` and `revision`.
  Read again after each transition. A lost HTTP reply leaves an unknown outcome.
- `PATCH /config` takes `kind` (`settings` or `parameters`), that record's `revision`
  and complete `values`. Use `/apply` on each node for parameters. A successful
  `/restart` schedules work. Verify the postmaster start through `/node`.
- The owner approved the shared Prometheus image in `TestContainerImages`.
  The scrape test uses Prometheus v3.5.0. Keep container image versions in test support.

## 2. Startup and changes of writer

The source root is `peegeeq-pg-failover/src/main/java/dev/mars/peegeeq/failover/`.
The matching test root is `peegeeq-pg-failover/src/test/java/dev/mars/peegeeq/failover/`.

| Area | Read these classes first |
| --- | --- |
| Deployment and lifecycle | `PgSupervisorMain`, `PgNodeRuntime`, `PgOperatorServer`, `PgStatusServer` |
| First start and durable evidence | `PgBootstrapPeers`, `PgBootstrapRequest`, `PgBootstrapRecovery`, `PgLocalStateStore` |
| Election and renewal | `PgStandbyLoop`, `PgPrimaryElector`, `PgRenewalLoop`, `consul/ConsulLeaseCoordinator` |
| Supervision, admission and stop | `PgSupervisorLoop`, `PgFailoverMonitor`, `PgHbaAdmissionGate`, `PgCtlProcessControl` |
| Promotion and replication policy | `PgTakeover`, `PgPolicyCutover`, `PgParameterApplication` |

Start provisioned replicas with `/standby`. Place `bootstrap-request.json` in the
initial writer's state directory. Use `/bootstrap` there after peer inspection.
In automatic mode the standby loop runs after `/standby` or `/rejoin`.

For planned manual switchover, call `/switchover` on the writer. Verify the stop and
released record. Use the released revision for `/takeover` on the target. Have the
remaining standby `/follow` the pending writer. Verify required synchronous coverage,
the serving generation and a committed write through the original client pool.
Rejoin the stopped former writer with `/rejoin`. The `allowRebuild` option permits
replacement of the old data directory after rewind failure. Require explicit consent
for that data replacement. Check restored coverage before closing the operation.

### Decisions after an uncertain bootstrap response

Keep the original request, all receipts, the grant and the coordinator history.
Re-read status on the original node. The plan defines the exact predicates in
§§9.49–9.52. Use this table to select the applicable procedure.

| Observed state | Required evidence and action |
| --- | --- |
| Original writer still serving | Repeat the authenticated request using current observations. Require live ownership, the same operation, exact first policy, matching open grant, complete start and installation receipts, no current stop and fresh coverage. Confirm completion without restarting or reacquiring. The test discarded the reply. A broken transport at every step remains untested. |
| Stopped before first confirmation | Wait for an unowned record. Require withdrawn intent, the original pending policy, unchanged settings, fresh peers and exact completed bootstrap, start, install and stop receipts for every attempted generation. See §9.50. |
| Confirmation succeeded before the reply was lost | Require the exact confirmed policy, withdrawn intent and no grant. Apply §9.51. |
| Publication failed or its reply was lost | Require the specific publication stop reason and matching closed grant. Check the intent and all earlier evidence under §9.51. |
| Coverage failed after publication and before activation | Require serving intent, the specific completed stop and matching closed grant. Follow §9.52. |
| Admission might have opened, history conflicts, a receipt is pending or evidence is missing | Refuse replay. Preserve the evidence and reconcile the actual database state. |

A permitted stopped retry checks the released revision, retains the operation ID,
acquires a new generation and checks coverage before opening a new grant.
Never delete local state or recreate missing coordinator history to force startup.

## 3. Supervisor loss and fencing

Plan §9.53 uses a child JVM in `PgSupervisorProcess` with a real PostgreSQL process.
Takeover was disabled for the writer-loss checks. The results establish the hazard.
The tests did not create two simultaneous writers.

| Interruption with watchdog off | Durable evidence | Live observation |
| --- | --- | --- |
| Writer supervisor killed externally | Open grant remained on disk | PostgreSQL still accepted a routed commit after lease expiry. |
| Child exited before sending the stop command, exit 81 | Closed grant and pending `stop-writer` | PostgreSQL still accepted a routed commit after expiry. |
| Child exited after successful stop and before recording the result, exit 82 | Closed grant and pending `stop-writer` | PostgreSQL had stopped and the writer route was unavailable. |
| Standby observer lost | Its position expired independently | The writer retained its lease, the standby remained in recovery and a routed write succeeded. |

The two stop interruptions left identical grant and receipt states. HAProxy's
PostgreSQL health check cannot establish Consul ownership. Promoting another node
while the old one can write risks divergent histories and loss of acknowledged data.

1. Keep takeover disabled while the former writer can still serve. Preserve the
   control record, receipts, PostgreSQL data and client transaction evidence.
2. Independently confirm that the former writer is stopped and cannot restart or
   accept writes. Reconcile timelines and acknowledged transactions before promotion.
3. The launcher refused a running PostgreSQL process in the test. After an external
   stop, reopening the same state closed the grant and bootstrap replay returned 409.
   A supervisor restart alone cannot provide fencing.
4. Qualify the required watchdog on the actual deployment platform before relying on
   automatic exclusion. Both `logs/7b3-host-soft2-0-20261220.log` and
   `logs/7b3-host-soft2-1-20261220.log` contain `SOFTDOG_VERIFIED`. Linux
   `soft_noboot=1` suppressed reboot. Physical reset, VM pause and independent
   sidecar failure remain unverified.

## 4. Consul quorum tests and the next change

Start in `PgNodeRuntimeIntegrationTest.java`. This isolated class exercises three
PostgreSQL nodes, a real three-voter Consul cluster, HAProxy and a client pool.
Use method names to find the tests if the line numbers move.

| Existing test at `c486d09f` | Fault and observed result | Remaining distinction |
| --- | --- | --- |
| `oneLostConsulFollowerPreservesOwnershipAndAllowsSwitchover` near line 322 | Paused a non-leader identified from Raft. Generation 1 retained its record and committed a second row. After an explicit switchover, node 2 took over automatically and node 3 followed. A third commit succeeded with the voter still paused. | A majority remained available throughout. |
| `minorityCannotKeepOrReplaceTheWriter` near line 369 | Paused servers 2 and 3. Renewal failed. The writer stopped with a closed grant. Both standbys remained in recovery. HAProxy had no writer, a transaction failed, cluster status returned 503 without control evidence and manual takeover returned 409. | This fixture uses manual mode. Recovery needed explicit takeover and follow. |
| `standbyInitiatesTakeoverAndPeerFollowsWithoutOperatorCommands` near line 477 | Exercises automatic election and peer follow. | Use the existing automatic assertions when designing the new test. |
| `losingConsulStopsTheWriterBeforeAutomaticTakeover` near line 516 | Isolated the writer's coordinator connection through a proxy. | The other nodes still had a healthy majority. |

After both paused servers resumed in the manual test, a consistent read returned
three registrations. The original intent was unowned at generation 1 with a higher
revision. The old revision still returned 409. The released revision allowed node 2
to take generation 2 with node 3 required for synchronous replication. A second
insert through the original pool brought the count to two. The former writer stayed
stopped with its grant closed.

### Proposed automatic majority recovery test

Keep the manual regression. Add a separate integration method. The expected results
below are acceptance criteria. This test has yet to run.

1. Use the existing automatic fixture with `automatic` and `sharedAgent` enabled.
   Keep separate registered identities. Route all supervisors through reachable
   `consul-1`. Match the manual test's 15-second lease. Establish initial ownership,
   call `awaitPositions` and commit the first row through HAProxy.
2. Pause only Consul servers 2 and 3. Arrange `TestCleanup.cleanup` so both servers
   resume and cleanup failures propagate even if an assertion fails. Keep the
   original data directories. Do not inject an operator command after the fault.
3. Prove exclusion while the minority persists. Reuse `verifyClosed`,
   `verifyStandby` and `verifyTransactionRefused`. Assert zero writer routes, no
   standby grants and unavailable authoritative status. Capture renewal failures
   and observer errors. Check that an in-flight position update cannot authorise a writer.
4. Resume both voters and use `awaitQuorum` near line 668. Check consistent
   availability and all three registrations. Observe the next owned generation
   through bounded polling. An automatic contender can acquire between reads.
   Requiring the test to observe a transient unowned revision can make it fail
   even when automatic recovery succeeds.
5. Require one eligible writer, the expected synchronous peer, fresh coverage and
   a single HAProxy route. Verify the old writer remains stopped and closed. Use the
   original pool for a second transaction. Check both committed rows and that the
   refused transaction left no row. Inspect transitions for competing grants.
6. Keep the manual and surviving-majority cases as controls. If the new case fails,
   inspect the sequence of lease expiry, position recovery, acquisition, policy
   confirmation, admission and route convergence before changing any production code.

`awaitUnowned` near line 1056 and `takeOverAndFollow` near line 1259 belong to
the manual procedure. The latter sends operator commands. Reusing it would hide
the failure the automatic test must detect.

### Fixture failures that informed the current test

- `logs/8b-host-quorum-probe-21-it-20261221.log` paused only one voter. The writer
  continued running. This is the negative control for the majority fault.
- `logs/8b-host-quorum-live-21-it-20261221.log` reached the stop after losing two
  voters. The first five-second consistent read timed out during recovery.
- `awaitQuorum` now has a 30-second total budget. Each request gets at most five
  seconds and the remaining budget. Only a timeout is retried. Other transport
  failures propagate. Account separately for session expiry and route convergence.
  The usual `waitForRoute` budget is 25 seconds. Avoid fixed sleeps.

**Restored coordinator history requires a separate procedure.** These runs resumed
the original voters with their data intact. If history is missing or a snapshot has
been restored, use system design §5.7. Exclude all old writers and reconcile the
stopped cluster before establishing a new incarnation. A stale snapshot cannot
establish that a writer has stopped.

## 5. Repository and build status

At the snapshot, local `HEAD`, `origin/master` and a live query of
`refs/heads/master` on `origin` all returned `c486d09f263dbab50830e433c84213566beaf74c`.
The branch was zero ahead and zero behind. Git listed no changes before this document.
Git warned that it could not read the user-level ignore file.

The range `f3698281..c486d09f` contains 72 commits. Each touched one file.
The net change contains 31 additions, 38 modifications and 3 deletions. Use the
complete revision for builds. Intermediate commits can depend on subsequent files.

| Revision references | Work to inspect |
| --- | --- |
| `675477a2`, `dd744e2a`, `c4c7213c` | Stack-safe asynchronous iteration, recursive loop guard and related fixes across benchmark, backfill, replay, native drain and partition fetch paths |
| `a0d5bbbc`, `8a8e89cd` | Queue purge safeguards, tests and rebuilt web assets |
| `cc4b9b7d`, `5d6c0121`, `b89a9434`, `5879ecf5` | Shared Prometheus image, module dependencies, PP4 application and endpoint access |
| `2186d0da`, `75fe3ade`, `817abc30` | Peer inspection, bootstrap recovery evidence and local state |
| `ed7f44d2`, `ee64b248`, `e7924845`, `f731a97e`, `aef58c2b` | Election, monitoring, policy, bootstrap and takeover |
| `3d106d61`, `9b521787`, `f082ad2a`, `8752cd00` | Standby, writer supervision, runtime and launcher |
| `f2b7a1c4`, `faea78f9` | Child JVM fixture and routed runtime tests |
| `80be8b99`, `121805fd` | Pipeline timeouts, JDK mounts and pipeline tests |
| `c4b35477`, `24da51d2`, `b5978cf4`, `c486d09f` | Handover history, implementation plan and task register |

`git diff --check f3698281..c486d09f` reported trailing whitespace in the generated
`peegeeq-rest/src/main/resources/webroot/assets/index-UJMxRhVI.js` at lines 18, 19
and 27. This handover leaves the generated bundle unchanged.

### Jenkins release check remains open

The live `PeeGeeQ` job showed no queued or running build. The latest run was
**#43, ABORTED**, started 2026-12-14 at 17:50:52 UTC+08:00 on `9831bfcd`.
It selected `TEST_SUITE=all` and `ALL_TESTS_START_MODULE=peegeeq-pg-failover`.
The last successful build was #42. Neither run validates `c486d09f`.

The Jenkins host was also used for targeted runs in an isolated checkout based on
`f3698281` with transferred changes. Those logs establish individual test results.
They do not establish a successful Jenkins pipeline on the published revision.

**Owner release check for phase 5.** Recheck the job and its checkout SHA. Run
`TEST_SUITE=all` with `ALL_TESTS_START_MODULE=beginning` against the published
revision. Confirm that `peegeeq-db` runs and that management and utilities both
execute their Vitest and Playwright checks. Inspect the archived reports for
missing classes, zero counts, failures, errors and skips. Record the build number,
revision, duration and first failure. Leave this full run to the owner unless
explicitly requested.

The Jenkinsfile sets 360 minutes for the full suite and 150 minutes otherwise.
The Playwright image is `v1.60.0-noble`. Check the JDK 25 and 27 mounts and JDK 27
selection in the container. The following local files cover supporting checks only.

| File under `logs/` | Evidence |
| --- | --- |
| `8b-pipeline-green-20261221.log` | 14 pipeline tests passed |
| `8b-timeout-lint-20261221.log` | Jenkinsfile validation succeeded |
| `8b-host-jdk-ui-validate-20261221.log` | Maven validation succeeded for both UI modules. Browser execution remains open. |
| `8b-host-profile-d-it-20261221.log` | `HaProxyConnectionFailoverTest` ran 6 cases under the HAProxy TCP Failover Integration Tests display name |

## 6. Verification evidence

These are saved runs from the Jenkins host. No tests were rerun to write this
handover. The `logs/` directory is local and ignored by Git. Preserve the files
before switching machines. Each row below had zero failures, errors and skips.
Counts from different runs overlap.

### Latest three increments on 2026-12-21

Use the filename pattern `logs/8b-host-<name>-20261221.log`. For example, the final
manual case is in `logs/8b-host-quorum-return-21-it-20261221.log`.

| Plan | Name | Per-class tests run |
| --- | --- | --- |
| §9.52 | `admission-green-21-core` | `PgSupervisorLoopTest` 11, `PgLocalStateStoreTest` 36, `PgBootstrapRequestTest` 14, `PgBootstrapRecoveryTest` 40 |
| §9.52 | `admission-green-21-it` | `PgNodeRuntimeIntegrationTest` 4 |
| §9.52 | `admission-regression-21-it` | `PgNodeRuntimeIntegrationTest` 4, `PgTakeoverIntegrationTest` 1 |
| §9.52 | `admission-regression-21-guards` | 22 across the seven classes below |
| §9.53 | `supervisor-loss-21-core` | `PgSupervisorMainTest` 4, `PgLocalStateStoreTest` 4, `PgBootstrapRecoveryTest` 40 |
| §9.53 | `supervisor-loss-21-it` | `PgNodeRuntimeIntegrationTest` 5, `PgCtlProcessControlIntegrationTest` 2 |
| §9.53 | `supervisor-loss-21-guards` | 22 across the seven classes below |
| §9.54 | `quorum-return-21-it` | `PgNodeRuntimeIntegrationTest` 1 |
| §9.54 | `quorum-recheck-21-it` | `PgNodeRuntimeIntegrationTest` 3, `ConsulLeaseCoordinatorIntegrationTest` 3 |
| §9.54 | `quorum-recheck-21-guards` | 22 across the seven classes below |

The increments ran 132, 77 and 29 tests respectively. These counts exclude the
initial failing probes. The corresponding clean builds succeeded under
`admission-green-21-build`, `supervisor-loss-21-build` and `quorum-return-21-build`.
Those builds compiled tests and skipped execution.

| Guard class | Tests per run |
| --- | ---: |
| `SchemaInitializerTestInfrastructureGuardTest` | 1 |
| `RecursiveFutureLoopGuardTest` | 3 |
| `VertxAsyncForbiddenPatternsGuardTest` | 3 |
| `OnSuccessExceptionSwallowingGuardTest` | 8 |
| `DisabledTestsGuardTest` | 2 |
| `VertxTeardownAfterFailureGuardTest` | 3 |
| `InvalidDurationLiteralGuardTest` | 2 |

### Earlier supporting evidence

| File under `logs/` | Per-class tests run |
| --- | --- |
| `8b-host-peer-green-tls-20261221.log` | `PgBootstrapPeersIntegrationTest` 1, `PgStatusServerIntegrationTest` 25 |
| `7b3-host-pp4-first-core-20261220.log` | `PgParameterApplicationTest` 44 |
| `7b3-host-pp4-first-it-20261220.log` | `PgApplyParametersIntegrationTest` 8, `PgSqlConfigurationControlIntegrationTest` 34 |
| `7b3-host-restore-green-integration-20261220.log` | `PgTakeoverIntegrationTest` 22, `PgPrimaryElectorQueueingIntegrationTest` 4 |
| `7b3-host-watchdog-final-integration-20261220.log` | `PgCallbacksIntegrationTest` 13 |

## 7. Reproducing the quorum checks

1. Check `git status --short --branch --untracked-files=all`, `git rev-parse HEAD`
   and `git ls-remote origin refs/heads/master`. Recheck the Jenkins job separately.
2. Use a clean isolated checkout on the Jenkins host with Docker and Testcontainers.
   Verify the SHA, JDK, Maven and Docker access. Keep the job workspace separate.
   For an unpublished test change, transfer only the intended tracked and new files.
   Compare SHA-256 checksums. Do not assume an old scratch directory is current.
3. Read `AGENTS.md`, `docs-design/dev/pgq-coding-principles.md` and
   `docs-design/testing/PEEGEEQ_TESTING_STANDARDS_ANTIPATTERNS.md` in full. Read
   every target file and related tests. Scan for forbidden patterns before and after
   editing. Check failure-handler bodies and teardown. Use the existing asynchronous
   patterns, real dependencies and Testcontainers. List dependency failures and add
   failing tests first. See `docs-design/testing/PEEGEEQ-TEST-COMMANDS.md` for profiles.
4. After every Java or Maven change, rebuild the affected reactor slice before
   testing. Run the new method alone first. The commands below reproduce the
   existing §9.54 checks in PowerShell from the repository root. Use a fresh log
   prefix for every run. Preserve exit codes through any remote shell pipeline.

```powershell
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
New-Item -ItemType Directory -Force -Path logs | Out-Null
$prefix = "logs/8b-quorum-$stamp"

mvn clean install -DskipTests -pl :peegeeq-pg-failover -am 2>&1 | Tee-Object -FilePath "$prefix-build.log"
if ($LASTEXITCODE -ne 0) { throw 'Reactor build failed' }

mvn test -Pintegration-tests -pl :peegeeq-pg-failover '-Dtest=PgNodeRuntimeIntegrationTest#minorityCannotKeepOrReplaceTheWriter' 2>&1 | Tee-Object -FilePath "$prefix-manual.log"
if ($LASTEXITCODE -ne 0) { throw 'Manual quorum recovery failed' }

$runtime = 'PgNodeRuntimeIntegrationTest#oneLostConsulFollowerPreservesOwnershipAndAllowsSwitchover+losingConsulStopsTheWriterBeforeAutomaticTakeover+writesSurviveTwoOperatorTakeoversAndRejoins'
$leases = 'ConsulLeaseCoordinatorIntegrationTest#minorityCannotRenewOrReturnAuthoritativeRead+releaseWithoutQuorumFailsAndRetires+acquisitionAfterExpiryNeedsNoReplyFromFormerOwner'
mvn test -Pintegration-tests -pl :peegeeq-pg-failover "-Dtest=$runtime,$leases" 2>&1 | Tee-Object -FilePath "$prefix-regression.log"
if ($LASTEXITCODE -ne 0) { throw 'Quorum regression failed' }

mvn test -pl :peegeeq-test-support '-Dtest=*GuardTest' 2>&1 | Tee-Object -FilePath "$prefix-guards.log"
if ($LASTEXITCODE -ne 0) { throw 'Guard tests failed' }

Select-String -Path "$prefix-*.log" -Pattern 'Tests run:|BUILD SUCCESS|BUILD FAILURE'
```

Compare each class with §6. Expect one manual case, six regression cases and
22 guard cases at this revision. A missing class or zero tests fails verification.
Check cleanup and expected exception logs. Record the exact selection, class counts,
commit or transferred files, failures, remaining gaps and log locations in the plan.
Update the task register from the evidence. Report one phase at a time.

## 8. Work after the next test

Use §8 of the implementation plan to determine the order. Keep phase numbers
within Task 8 distinct from project task numbers.

| Phase | Remaining work |
| --- | --- |
| 5 | Complete the full Jenkins check in §5. The published revision includes the profile D repair `9e7f12b0`. |
| 8b | Finish automatic majority recovery, interrupted effects, namespace isolation, invalid records, coordinator restore and independent sidecar loss. |
| 8c | Exercise host loss, asymmetric partitions, supervisor death, pauses, delayed renewal, in-flight actions and takeover with an unreachable former host. |
| 8d | Verify automatic database transitions with three nodes, quorum, selected watchdog mode, proxies, confirmed policy and production-manager commits. |
| 9 | Finish operation and statement deadlines, precision, idle lifetime, discard, cleanup and configuration contracts. |
| 10 | Verify authenticated `/writer` observation, SQL identity, LISTEN deadlines and shutdown. Implement and test finite native recovery and acknowledgements. |
| 11 | Migrate callers one module at a time to shared pooled access. Verify schemas in PgBouncer transaction mode. |
| 12 | Verify readiness against eligibility, durability and catch-up. Distinguish workload readiness from database availability. |
| 13 | Exercise frozen processes, in-flight work, redundant routes, endpoint ownership and conflicting observations. |
| 14 | Build the target stacks and runbook. Measure the 45-second recovery objective under specified load, retries and deadlines. |
| 15 | Recheck historical findings. Require evidence for G-1 through G-7 and S1 through S59 before closure. |

**Project Task 9 and D52.** The backfill design remains open. The stack-depth
repair did not resolve delivery semantics. Define group obligations across subscription
changes, pause, cancellation, retention and prior delivery outcomes. Verify competing
groups and partial backfill completion. Use the resulting contract to decide which
tracking data can be retired. The earlier single-group comparisons have limited scope.

### Reference documents

- `docs-design/tasks/tasks.md` indexes Task 8, owner decisions, defect records and Task 9.
- `docs-design/tasks/HANDOVER-7B3-PG-FAILOVER-2026-12-17-2232.md` preserves the earlier
  session history. Use this snapshot for the later repository and Jenkins observations.
- Under `docs-design/failover and resilience/` read
  `PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY_IMPLEMENTATION_PLAN.md` §8 and
  §§9.40–9.54. Consult `PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md` §§5.4–5.11
  and its scenario matrix. Use `PEEGEEQ_FAILOVER_CONSUL_DESIGN.md` for coordinator
  rules and `PEEGEEQ_PG_SIDECAR.md` for independent observation.

**Verification limits.** The available evidence does not establish automatic recovery
after majority loss, safety after an actual machine reset or VM pause, safe recovery
from restored coordinator history, the application recovery objective or release
readiness on the published revision.
