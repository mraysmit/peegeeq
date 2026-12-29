# Task 8 handover for PostgreSQL failover, phases 8c and 8d

29 December 2026, Asia/Shanghai. This supplements the [8b handover](HANDOVER-8B-PG-FAILOVER-2026-12-21-2252.md).

## Data and contracts

- Consul owns the lease, generation, intent and confirmed durability policy. A pending
  policy cannot justify serving. A lease expiry does not stop a PostgreSQL process.
- The local grant records the mode, generation, operation, policy revision, node and
  admission state. Check it against the current record and observe the local process.
- Check ownership immediately before the watchdog write. The supervisor checks
  it again when the write completes. No new state is persisted.
- Verify routes in HAProxy. Verify the effective policy and primary role inside the
  production manager's transaction. Check replication identities and flush positions
  on the writer. Check committed rows directly on each required standby.

## 8c infrastructure results

The local fault tests passed. **Independent exclusion is still unqualified.** Keep S54
and S55 open for the actual deployment. Do not enable a safety claim for supervisor
death or a VM pause based on these tests.

- Freezing the PostgreSQL container withdrew its route. Consul renewed the lease while
  the database was frozen. The same postmaster accepted the next write after resume.
- The unreachable-host test killed the writer supervisor, forced an immediate database
  stop and paused its container. The survivors replaced it without a stop receipt or
  release command. The interrupted transaction failed on the old connection. The new
  writer contained the acknowledged rows and excluded row 99 after rejoin.
  This simulates lost processes and connectivity. No physical host lost power.
- The adapter rejects stale, absent and throwing ownership checks before writing.
  The monitor stopped real PostgreSQL on a failed keepalive, a thrown call, a missing
  future and a successful reply after retirement. The stop callback followed the stop.
  Custom adapters need the guarded keepalive overload. The default implementation
  rejects the call. The original no-argument call remains available for device probes.
- In an isolated QEMU guest the Linux software watchdog had a six-second timeout and
  `nowayout=1`. Killing or suspending the Java device probe triggered a guest reboot.
  After an 18-second **whole-guest** pause, the probe fed the watchdog again before
  reboot. The probe used the raw device API. It had no PostgreSQL, Consul or supervisor.
  This disproves reliance on the guest timer alone. It does not demonstrate a stale
  database commit. Test independent exclusion on the target hypervisor or hardware.

## 8d automatic transitions

`PgNodeRuntimeIntegrationTest.acknowledgedWritesSurviveTwoAutomaticTakeovers`
passed with three PostgreSQL nodes, three Consul voters, automatic supervisors,
HAProxy and one production `PgConnectionManager` pool. Watchdog mode was `OFF`.
Node 3 was a synchronous standby with promotion disabled.

| Event | Generation | Writer | Confirmed revision | Required standbys | Verified rows |
| --- | --- | --- | --- | --- | --- |
| Bootstrap | 1 | 1 | 1 | 2, 3 | 1–2 |
| Node 1 loses Consul | 2 | 2 | 2 | 3 | 1–3 |
| Rejoin node 1 and restore | 2 | 2 | 3 | 1, 3 | 1–4 |
| Node 2 loses Consul | 3 | 1 | 4 | 3 | 1–5 |
| Rejoin node 2 and restore | 3 | 1 | 5 | 2, 3 | 1–6 |

Each former writer stopped and closed its grant while its lease was still owned.
The pool refused a transaction during each route gap. The survivors performed takeover
and follow automatically. The test issued authenticated `/rejoin` and `/restore`
commands to restore two-standby coverage. Route checks sample HAProxy state.
They cannot exclude a transient overlap between samples.

## Verification records

Tests ran in a private Linux checkout on the Jenkins host. The base was `16fc5a58`.
Transferred sources were checked against local SHA-256 values before Maven ran.
Commit `ce6a3993` contains the watchdog change and first infrastructure tests.
The final verification also included the callback and repeated takeover tests.
These were targeted runs, separate from the published branch pipeline.

The reactor build was `mvn clean install -DskipTests -pl :peegeeq-pg-failover -am`.
Each row identifies a local `logs/8cd-<run>-20261229.log`. Counts include repeated
executions. The two failing development runs, `wd-red` and `cb-red`, each failed all
three new cases before the corresponding change. They are excluded below.

| Run | Passing cases by class |
| --- | --- |
| infra | PgNodeRuntimeIntegrationTest 2 |
| infra-reg | ConsulLeaseCoordinatorIntegrationTest 14, PgCallbacksIntegrationTest 1, PgBootstrapServingIntegrationTest 1, PgNodeRuntimeIntegrationTest 3 |
| wd | PgDeviceWatchdogTest 10, PgDeviceWatchdogLogOrderTest 300 |
| cb | PgCallbacksIntegrationTest 4 |
| transition | PgNodeRuntimeIntegrationTest 1 |
| guards | SchemaInitializerTestInfrastructureGuardTest 1, RecursiveFutureLoopGuardTest 3, VertxAsyncForbiddenPatternsGuardTest 3, OnSuccessExceptionSwallowingGuardTest 8, DisabledTestsGuardTest 2, VertxTeardownAfterFailureGuardTest 3, InvalidDurationLiteralGuardTest 2 |
| transition-reg | PgBootstrapServingIntegrationTest 3, PgNodeRuntimeIntegrationTest 5 |

All seven passing runs had zero failures, errors and skips. The 366 executions
include reruns and 300 repetitions of the log-order test. The final eight regression
cases included automatic recovery after the Consul majority returned, competing
supervisors, writer isolation, a frozen database, an unreachable writer, refusal
before serving, synchronous acknowledgement and an unknown commit outcome.
The last case cancelled a commit waiting on a missing standby. The manager reported
uncertainty and the row was visible locally.

The exact commands, per-class counts and final source hashes are in
`logs/8cd-per-class-20261229.log`. The guest probe, scripts, class checksum and
serial traces are in `logs/8cd-watchdog-20261229.tar.gz`. Git ignores these logs.
Preserve them when moving to another workstation.

### Repeating the targeted tests

Use the reactor build above first. Run the following commands individually with
Maven output captured through `Tee-Object`. Check the exit code and every class count.
The first two runs preceded the watchdog changes. The later regression repeats
the affected node scenarios on the final sources.

```powershell
mvn test -Pintegration-tests -pl :peegeeq-pg-failover '-Dtest=PgNodeRuntimeIntegrationTest#unreachableWriterIsReplacedBeforeItsHostReturns+frozenDatabaseLosesItsRouteButKeepsItsLease' 2>&1 | Tee-Object -FilePath "logs/recheck-infra.log"
mvn test -Pintegration-tests -pl :peegeeq-pg-failover '-Dtest=ConsulLeaseCoordinatorIntegrationTest#initialIntentOwnsTtlOnlySession+lateRenewalCannotUndoRetirement+timedOutRenewalCannotRegainAuthorityFromLateReply+invalidSessionFailsTheReadAndRetiresOwnership+unsafeSessionConfigurationCannotGrantOwnership+lateTakeoverReplyAfterRetirementCannotGrantOwnership+lateReleaseReplyAfterRetirementIsRejected+acquisitionAfterExpiryNeedsNoReplyFromFormerOwner,PgBootstrapServingIntegrationTest#ownershipThatExpiresInRealTimeDuringTheInstallationStopsBeforeConfirmation,PgCallbacksIntegrationTest#aFailedKeepaliveFiresOnStopAfterAConfirmedStop,PgNodeRuntimeIntegrationTest#losingConsulStopsTheWriterBeforeAutomaticTakeover+writerDeathWithoutWatchdogLeavesPostgresUnprotected+anInterruptedAutomaticTakeoverWaitsForTheOperator' 2>&1 | Tee-Object -FilePath "logs/recheck-infra-reg.log"
mvn test -pl :peegeeq-pg-failover '-Dtest=PgDeviceWatchdogTest,PgDeviceWatchdogLogOrderTest' 2>&1 | Tee-Object -FilePath "logs/recheck-wd.log"
mvn test -Pintegration-tests -pl :peegeeq-pg-failover '-Dtest=PgCallbacksIntegrationTest#anInterruptedKeepaliveStopsTheWriter+aFailedKeepaliveFiresOnStopAfterAConfirmedStop' 2>&1 | Tee-Object -FilePath "logs/recheck-cb.log"
mvn test -Pintegration-tests -pl :peegeeq-pg-failover '-Dtest=PgNodeRuntimeIntegrationTest#acknowledgedWritesSurviveTwoAutomaticTakeovers' 2>&1 | Tee-Object -FilePath "logs/recheck-transition.log"
mvn test -pl :peegeeq-test-support '-Dtest=*GuardTest' 2>&1 | Tee-Object -FilePath "logs/recheck-guards.log"
mvn test -Pintegration-tests -pl :peegeeq-pg-failover '-Dtest=PgNodeRuntimeIntegrationTest#unreachableWriterIsReplacedBeforeItsHostReturns+frozenDatabaseLosesItsRouteButKeepsItsLease+losingConsulStopsTheWriterBeforeAutomaticTakeover+standbyTakesOverWithoutOperatorCommandsAfterTheMajorityReturns+twoEligibleSupervisorsRaceForOneRevisionAndTheLoserFollows,PgBootstrapServingIntegrationTest#aProductionManagerWriteBeforeServingIsRejectedByTheClosedGate+aProductionManagerWriteAfterServingIsAcknowledgedByBothStandbys+aWeakenedCommitPolicyStillWaitsForBothStandbysAndReportsAnUnknownOutcome' 2>&1 | Tee-Object -FilePath "logs/recheck-transition-reg.log"
```

## Remaining work

The next implementation phase is 9. It covers operation and statement deadlines,
millisecond precision, idle lifetime, connection discard and cleanup.
Independent protection against a dead supervisor and a suspended VM needs separate
deployment qualification. No physical power-loss test, application recovery timing
test or full release pipeline ran for this handover.
