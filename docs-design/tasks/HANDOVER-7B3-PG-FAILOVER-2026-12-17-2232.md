# Handover: phase 7b.3, PostgreSQL failover supervisor

**Written:** 2026-10-26, at the end of the P2 session. **Last updated:** 2026-12-17 (UTC+8).
**Updated:**
- 2026-11-03: P3, P4 design.
- 2026-11-12: P4 to P6.
- 2026-11-13: end of the P7 session, after the owner stopped the regression run.
- 2026-11-14: P7 regression, two defect fixes from Jenkins build #37, P7 records.
- 2026-11-15 and 2026-11-16: automatic rewind and rebuild (plan §9.32).
- 2026-11-17: check against `git log` and the plan.
- 2026-11-18: restart and reload regression (plan §9.33), coordinator configuration CC1 to CC3 (plan §9.34), design of
  PostgreSQL parameters in the coordinator (plan §9.35). Committed by the owner on 2026-11-19 in `18c27376`.
- 2026-11-20: review against git, the code, the plan, and `logs/`; two review findings on plan §9.35.
- 2026-11-21: Jenkins builds #41 and #42 on `18c27376`; PP1 (plan §9.35, OD-76).
- 2026-11-21 13:37 (`HANDOVER-7B3-PG-FAILOVER-2026-11-21-1337.md` replaced `HANDOVER-7B3-PG-FAILOVER.md`):
  PP1 built; a review of every live document under `docs-design`; the task register rebuilt as an index; the plan's
  closed sections archived; 25 documents corrected; defects D1 to D13 recorded in the register.
- 2026-11-24 and 2026-11-25: local rerun of the 2026-11-14 and 2026-11-15 Jenkins-host evidence (§3); defects D27 to
  D29 found and closed (register).
- 2026-11-28: commit hashes, PP1, git state, and log locations corrected (§1, §3, §4, §7).
- 2026-11-29 17:52: PP2, PP3, PP5, the status endpoints, and the callbacks built (§2, §4). The file was renamed to
  `HANDOVER-7B3-PG-FAILOVER-2026-11-29-1752.md`, the date and time of this change.
- 2026-12-13 and 2026-12-14 00:04: checked against git, the code, the 2026-11-29 logs, the plan, and the register;
  out-of-date state corrected in §1 to §7. Defect D46 fixed and run on the Jenkins host (§1, §2, §3, §6). The file was
  renamed to `HANDOVER-7B3-PG-FAILOVER-2026-12-14-0004.md`, the date and time of this change.
- 2026-12-15 15:33: checked against git and the code on another workstation. CB3 and the plan §9.39 fixture change
  are committed (`e4b47336`, `c6c70631`), not in the working tree; Jenkins build #43 statements made consistent; plan
  §9.39 added (§1, §3, §4, §7). The file was renamed to `HANDOVER-7B3-PG-FAILOVER-2026-12-15-1533.md`, the date and
  time of this change.
- 2026-12-17 21:17: every module of `f3698281` run on the Jenkins host, one module at a time (§3). Plan §9.39 measured:
  `peegeeq-pg-failover` 986 tests in 1 h 26 min. Defect D47 found and fixed in `P4_BackfillVsOLTPTest`, not committed;
  D48 (the Jenkins UI stage's toolchain check) and D49 (`BackfillService` nesting, static) recorded in the register
  (§1, §3, §4, §6, §7). The file was renamed to `HANDOVER-7B3-PG-FAILOVER-2026-12-17-2117.md`.
- 2026-12-17 22:32: defects D49 to D51 fixed on the owner's approval, with `AsyncLoop` in `peegeeq-api` and the guard
  `RecursiveFutureLoopGuardTest`; D49 and D50 reproduced first on the Jenkins host (§1, §3, §4, §6, §7). The file was
  renamed to `HANDOVER-7B3-PG-FAILOVER-2026-12-17-2232.md`.

**Commit hashes.** On 2026-11-21 at 17:55 the history was rewritten to remove co-author trailers from commit messages
(reflog: "Remove 'Co-authored-by: Copilot' trailers"). Each commit kept its tree and its dates and got a new hash.
The old hashes resolve in no branch, so a fresh clone cannot find them. This file cites the new hashes, matched to the
old ones by tree. Jenkins consoles and logs written before the rewrite show the old hashes; for example builds #41
and #42 checked out `0ffaafb6`, which is now `18c27376`.

**For:** the next session that continues Task 8, phase 7b.3, in `peegeeq-pg-failover`.
**Status of this document:** a briefing, not state. Status lives in code, tests, and logs. Check each claim against the
artifact before relying on it. The authoritative records are:
- the task register `docs-design/tasks/tasks.md`: status, the ordered pending list, and defects D1 to D51;
- the plan `docs-design/failover and resilience/PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY_IMPLEMENTATION_PLAN.md`:
  contracts (§5), the evidence table (§8.1), the owner decisions of 2026-11-13 (§9.28), the PostgreSQL parameters
  (§9.35; PP4 open), the status endpoints (§9.36), the callbacks (§9.37), defect D46 (§9.38), and the test fixtures
  with their measured run (§9.39);
- the archived plan sections
  `docs-design/_archived/completed-records/PEEGEEQ_PG_FAILOVER_PLAN_CLOSED_SECTIONS_TO_2026-11-21.md`: §2 to §4, §8.2,
  §9.1 to §9.27, and §9.29 to §9.34, moved unchanged with their numbers on 2026-11-21. A reference such as
  "plan §9.32" in this handover or in code is found there.

## 1. Task and state

- **Task.** Task 8, phase 7b.3 (manual takeover) in `peegeeq-pg-failover`. The owner directed that PeeGeeQ duplicate
  Patroni's operations. Strict TDD (red before green), one increment at a time.
- **Done before 2026-11-13.** P1 promotion with CHECKPOINT (§9.21); P2 follow (§9.22); P3 policy cutover (§9.23); P4
  member slots on the writer (§9.24, §9.25); P5 lost-slot replacement (§9.26); P6 slots on standbys advanced to published
  positions (§9.27).
- **Owner decisions of 2026-11-13.** The owner answered fifteen questions on the open decisions. They are recorded
  verbatim, with every conflict found against the design set and the code, in plan §9.28, first table. Summary:
  - Kept: OD-27 (unbounded `max_slot_wal_keep_size` refused), OD-35, OD-36, OD-37; adopting an existing cluster is not
    supported (§9.20 row 26).
  - Reversed: OD-38 (member records are session-bound), OD-39 (positions rank covered candidates), OD-40 (publication and
    advance move into the monitor, which gets a builder), OD-41 (own exception and a contract suite).
  - New scope: automatic rewind and rebuild with data-directory removal on a failed rewind (§9.20 row 10; reverses P-6);
    restart, reload, `pending_restart` (row 9); tags `nofailover`, `nosync`, `noloadbalance`, `clonefrom` (row 19);
    cluster-wide configuration in the coordinator with a guarded edit (row 15); `/cluster`, `/history`, a node status
    endpoint, `/metrics` (row 17); the five Patroni callbacks, non-blocking (row 23).
  - Corrected 2026-11-21 and 2026-12-15: this line named an assistant memory file,
    `project-owner-answers-20261113.md`. Assistant memory is kept per workstation: the file was absent on the
    workstation checked on 2026-11-21 and present on the one checked on 2026-12-15. The repository's verbatim record of
    the answers is plan §9.28.
- **Owner direction, 2026-11-13.** "After verification proceed with implementation. Do not stop to ask me any
  questions. I expect you to complete all these tasks." The owner then stopped the session during the regression run
  and asked for this handover.
- **Owner direction, 2026-11-17** (recorded in `tasks.md`). Task 8 is completed before work on any other task starts,
  Task 9 included.
- **Owner directions since, recorded in `tasks.md`.** 2026-11-25: Task 10 was released to run ahead of Task 8; Task 9
  still waits for Task 8. 2026-11-26: no links in documents; a document names another by its name. 2026-11-28: "start
  D1 now" (a Task 9 defect; done and pushed the same day).
- **Owner rule, 2026-11-28** (`.claude/CLAUDE.md`, rule 9). Every run that starts a container or needs PostgreSQL goes
  to the Jenkins host or a Jenkins job build, even when the workstation has Docker: "why are you running these tests on
  my local machine when you have a powerful jenkins server".
- **Done 2026-11-13: P7 (answers 5 to 8), implemented and probed; regression not finished.**
  - P7a: `PgMemberPositionException`; neutral `PgMemberPositionsContract`; `ConsulMemberPositionsIntegrationTest` is its
    Consul binding.
  - P7b: `ConsulMemberPositions` holds its own member session (TTL = lease TTL, `Behavior=delete`, `LockDelay=0s`, no
    checks, read back and validated). `publish` renews or re-creates the session and writes with `?acquire`. `read`
    fails on a record no session holds. The constructor takes the Consul node name.
  - P7c: `PgFailoverMonitor.builder()`; the public constructor is deleted; `publishPosition()` and
    `advanceMemberSlots()` are monitor operations, serialized; `PgMemberSlots` is deleted.
  - P7d: `PgDurabilityControl.candidatePosition` (larger of received and replayed WAL; timeline of the receiver, else of
    the last restartpoint; refused on a writer); `PgCandidacy`; `PgFailoverMonitor.takeoverCandidacy(observed)`.
- **Done 2026-11-14.** P7 regression green on Jenkins (build #36). Two defects found by build #37 fixed:
  `PgSqlPromotionControl.follow` now requires the WAL receiver's `wait_event = WalReceiverMain` (PostgreSQL 15 shows
  `streaming` with the writer's address and slot before `START_REPLICATION` fails on a missing slot); 20 integration
  classes declare `io.vertx.junit5.Timeout` equal to their JUnit class limit. P7 records written (plan §8.1, §9.28;
  system design §1.1, §5.10; coordinator design §1.1, §3.3; `tasks.md`).
- **Done 2026-11-17 and 2026-11-18: restart, reload, `pending_restart` (answer 10, plan §9.33).** RS0 to RS3 are
  built (code `d09ed730` to `c8903e58`, tests `37425fa8` to `a5daf7b4`). The integration tier did not pass in one
  run on the workstation; it passed in one run in Jenkins build #41 on 2026-11-20 (§3).
- **Verified 2026-11-20 and 2026-11-21: Jenkins builds #41 and #42 on `18c27376`.** Every module from
  `peegeeq-pg-failover` on passed, the UI modules included. Re-join, restart and reload, and CC1 to CC3 are in this
  commit. Details in §3.
- **Done 2026-11-18: coordinator configuration CC1 to CC3 (answer 12, plan §9.34).** The four lease timing values are
  one coordinator record per incarnation, edited by a revision check; bootstrap writes the first record. Code and tests
  `8fd82032` to `bbfcd7c1`; design documents `ee0b9d62`, `f001d027`.
- **Designed 2026-11-18: PostgreSQL parameters in the coordinator (answer 12, plan §9.35).** Plan `f793b564`. The
  feature: an operator sets PostgreSQL settings once for the whole cluster; each node's supervisor writes them into
  `peegeeq-cluster.conf`, reloads, and checks that they took effect, so that no node runs different settings after a
  failover. PP2, PP3, and PP5 were built on 2026-11-29 (below). PP4, the apply, is not built.
- **Done 2026-11-21: PP1, `PgClusterParameters` (plan §9.35, contract 1, OD-76), commit `1c9697d9` (18:03).** The list of
  cluster-wide settings. It refuses a denied name, a name that is not lower case, and a value with a line break or NUL;
  converts to and from the JSON the coordinator will hold; and renders the file text with quotes and backslashes
  doubled. OD-76 decided review finding 2: `recovery_min_apply_delay`, the eight recovery target parameters, and
  `promote_trigger_file` are denied. Since 2026-11-29 `PgClusterParametersRecord`, `PgClusterConfiguration`,
  `ConsulClusterConfiguration`, and `PgStatusServer` use it; nothing outside tests constructs any of them. Files:
  `peegeeq-pg-failover/src/main/java/dev/mars/peegeeq/failover/PgClusterParameters.java` and
  `peegeeq-pg-failover/src/test/java/dev/mars/peegeeq/failover/PgClusterParametersTest.java` (16 tests).
- **Done 2026-11-29: PP2, PP3, and PP5 (plan §9.35), the status endpoints ST1 to ST4 (plan §9.36), and the callbacks
  CB1 and CB2 (plan §9.37).** Code and tests `171341a0` to `a7f9be8c`, documents `09010c4d` to `e96803e8`; pushed by
  the owner with `9831bfcd` on 2026-12-13 (Git, below). PP2: the parameters record of the cluster configuration port and
  its Consul key `peegeeq/pg/<cluster>/<incarnation>/postgresql`. PP3: the managed file `peegeeq-cluster.conf` and its
  entries. PP5: every start in recovery passes the control file's values of the five hot-standby parameters, because a
  standby started with less than the writer's value aborts recovery. ST1 to ST4: `PgStatusServer`, read-only
  `/node`, `/cluster`, `/history`, `/metrics`, on a loopback address only (OD-80). CB1 and CB2: `PgCallbacks` and the
  monitor's events. Left of these: PP4; `on_role_change` after a re-join (not built); a test of the `on_stop` of a
  demotion forced by a failed renewal; remote access to the status endpoints. Evidence in §3.
- **Done 2026-12-13: defect D46, committed by the owner in `9831bfcd`.** `PgCtlProcessControl` failed every operation that ran out of
  time with "Stop budget exhausted before PostgreSQL was confirmed stopped", also a start in recovery, an inspection, a
  rewind, and a rebuild, so the error named the wrong operation. Each operation now has a budget that carries its own
  message. Evidence in §3.
- **Done 2026-12-14: CB3, a Prometheus scrape probe, and Jenkins build #43.** CB3:
  `on_role_change standby` after a successful re-join of a node whose data directory ran as the writer (plan §9.37,
  OD-86, `PgDataDirectory.ranAsWriter()`); a standby, a refused re-join, and an unknown earlier role fire nothing.
  Committed by the owner in two commits: `e4b47336` (18:00) holds the tests and a `ranAsWriter()` that fails with "not
  implemented", the red state; `c6c70631` (23:35) holds the rule and the monitor's event. A real Prometheus server
  scraped `/metrics` in a probe that is not committed (plan §9.36). Build #43 on `9831bfcd` ran 933 of the module's
  978 tests with 0 failures and was stopped by the 150-minute limit inside the module (plan §9.38). Evidence in §3.
- **Committed 2026-12-14, measured 2026-12-16: test fixtures provision once per class (plan §9.39).** The module's
  integration classes provisioned PostgreSQL before each test (25 classes, by plan §9.39), so the integration tier no
  longer fits a job build's 150-minute limit; the owner directed on 2026-12-14 that this stop. In `c6c70631`, `PgSupervisedContainer` runs
  `initdb` once per container into `/var/lib/postgresql/template-initdb`, and `PgReplicationFixture` builds the
  three-node cluster once into `/var/lib/postgresql/template-cluster`; each test gets a `cp -a` copy in a new
  directory. `PgFixtureLeftoverServerContractIntegrationTest` has two new cases: a second three-node provisioning
  within 15 seconds, and a second provisioning and a second single-node directory without a table an earlier test
  wrote. On 2026-12-16 a host run of `f3698281` ran the module with every tag in 1 h 26 min: 44 classes, 986 tests, 0
  failures; the integration tier alone had taken 2 h 33 min before (plan §9.39, "Run, 2026-12-16"). The red run of
  the two new cases is not recorded.
- **Done 2026-12-17: every module of `f3698281` verified on the Jenkins host, one module at a time (§3).** The owner
  asked for module-by-module verification instead of one whole run. Every Java module and both UI modules passed;
  `peegeeq-benchmarking` passed after the fix of D47. D47 (register): `P4_BackfillVsOLTPTest` stalled in 2 of 4 module
  runs because its recursive `.compose()` publisher loop overflowed the event-loop thread's stack when it ended; the
  fix is in the working tree, not committed. D48 (register): the Jenkinsfile UI stage mounts only JDK 27, while the
  host's `toolchains.xml` also lists JDK 25, so the stage fails at Maven's toolchain check; reproduced outside Jenkins.
  The owner chose to mount JDK 25 in the stage; the `Jenkinsfile` change is in the working tree, not committed, and
  Jenkins validated its syntax.
  D49 to D51 (register): three production loops had the nested shape of D47, without a bound on their depth:
  `BackfillService` batches, `DurableBiTemporalSubscriptionCoordinator` replay pages, and `PgNativeQueueConsumer`
  deferred drains. The owner approved the fix ("ok proceed"). `AsyncLoop.repeatWhile` (`peegeeq-api`,
  `dev.mars.peegeeq.api.async`) runs a loop of asynchronous rounds with one `Promise`; the three loops use it. A
  backfill of 5,000 batches and a catch-up of 3,000 pages each hung on the old code on the Jenkins host and pass now;
  the catch-up's hang was confirmed as a stack overflow by a crash file. D51 is static, not reproduced; its rewrite
  also logs at ERROR a requested drain's failure, which the old `.eventually` discarded without a log line.
  `RecursiveFutureLoopGuardTest` rejects a new method that calls itself inside `.compose(`, `.transform(`,
  `.eventually(`, `.flatMap(`, or `.andThen(`; 150 existing methods are its baseline. The testing standard's Form 4
  poll and the coding principles (§3) now use `AsyncLoop`. Not committed.
- **Open for the owner (2026-11-21 and 2026-11-29):** whether the cluster-wide parameters may contain settings
  PostgreSQL runs as a shell command or loads as code (plan §9.35, "Danger found in PP1"); PP4 waits for it. How remote
  access to the status endpoints and any edit endpoint is authenticated (plan §9.36; recommendation: a bearer token on a
  TLS listener for reads, mutual TLS for edits, because an edit endpoint can stop or move the writer). Raising the
  Jenkins pipeline limit of 150 minutes (`Jenkinsfile` line 48, checked 2026-12-13): since build #43 (2026-12-14) it
  stops a build inside `peegeeq-pg-failover`, so no job build can pass the module. Whether a Prometheus image
  constant may be added to `TestContainerImages`, so that the scrape probe becomes a committed test. Whether defect D3
  means the code or the guide is wrong.
- **Document review, 2026-11-21.** Every live document under `docs-design` was read and checked against the code. The
  task register is now a short index; its earlier text is in `docs-design/tasks/archive/TASKS_REGISTER_TO_2026-11-21.md`.
  Six documents were archived. The review confirmed in code that nothing runs failover in production: no module
  depends on `peegeeq-pg-failover`, and it has no `main`. Checked again on 2026-12-13: no other pom names the module,
  its `src/main` has no `main` method, and outside its own file no `src/main` names `PgStatusServer` or `PgBootstrap`.
- **Git on 2026-12-17.** Local `master`, `origin/master`, and the remote `refs/heads/master` are `f3698281`
  (`git rev-parse`, `git ls-remote`). `f3698281` (2026-12-15 15:36) changes only this handover and `tasks.md`. The
  working tree holds this session's changes, not committed: `P4_BackfillVsOLTPTest.java` (D47), `Jenkinsfile` (the JDK
  25 mount of D48), the plan (§9.39 run), `tasks.md` (Task 8, D47 to D51), and this handover, renamed. For D49 to D51:
  `peegeeq-api` `AsyncLoop.java` and `AsyncLoopCoreTest.java` (new); `BackfillService.java` and
  `BackfillServiceIntegrationTest.java`; `DurableBiTemporalSubscriptionCoordinator.java` and
  `DurableBiTemporalReplayIntegrationTest.java`; `PgNativeQueueConsumer.java`; `RecursiveFutureLoopGuardTest.java` and
  `quality/recursive-future-loop-baseline.csv` (new); `pgq-coding-principles.md`,
  `PEEGEEQ_TESTING_STANDARDS_ANTIPATTERNS.md`, and `PEEGEEQ_TEST_GUARD.md`.
- **Git on 2026-12-15.** Local `master`, `origin/master`, and the remote `refs/heads/master` were `c6c70631`
  (`git rev-parse`, `git ls-remote`), and the working tree is clean. After `9831bfcd` the owner committed `e4b47336`
  (2026-12-14 18:00: CB3 tests and stub, this handover, `tasks.md`, the plan) and `c6c70631` (2026-12-14 23:35: CB3
  rule and event, the plan §9.39 fixtures and their test, the same three documents).
- **Git on 2026-12-14.** Local `master`, `origin/master`, and the remote `refs/heads/master` were `9831bfcd`
  (`git log`, `git ls-remote`). The owner committed `9831bfcd` on 2026-12-13 at 23:20 and pushed it with the 25 commits
  of 2026-11-29 (`171341a0` to `e96803e8`). It holds the D46 code and tests and the document edits as they stood at
  23:20, when this handover still had its 2026-11-29 name. Jenkins build #43, later on 2026-12-14, checked out
  `9831bfcd`; before it the last job build was #42 (2026-11-21).
- **Git on 2026-12-13, before that commit.** Local `master` was `e96803e8`, ahead 25; `origin/master` and the remote
  were `7e61f3b2`. `282a1726..7e61f3b2` holds 39 commits of 2026-11-28 (Task 9 D1 and D35, documents, and the
  Jenkins-host rule).
- **Git on 2026-11-28.** Local `master`, `origin/master`, and the remote `refs/heads/master` were `282a1726` (checked
  with `git rev-parse` and `git ls-remote`). The PP1 files and the document review edits were committed together in
  `1c9697d9` (2026-11-21 18:03, 61 paths; the archived files are recorded as additions and renames). Later commits:
  `7e93c567` (2026-11-21), the 2026-11-22 commits `0fa37c4d` to `d0560b9c` (D14 to D23 and D25 fixed, D24 and D26
  recorded), the D27 to D29 work
  of 2026-11-24 and 2026-11-25 (`606e0e87`, `2630f36e`, `e36c4d56`), and Task 10 (`75313be6`, `282a1726`). The
  2026-11-24 to 2026-11-27 commits reached this workstation by `git pull`.
- **Git, earlier.** On 2026-11-20 local `master`, `origin/master`, and the remote `refs/heads/master` were `18c27376` (checked
  with `git log`, `git rev-parse`, and `git ls-remote`), and the working tree was clean before that day's edits. `18c27376` (owner,
  2026-11-19) changes only this handover, `tasks.md`, and the plan. The 18 commits `8fd82032` to `4bacb13d` were made
  by Claude at the owner's request on 2026-11-18, one file each (checked 2026-11-20). The owner makes all commits
  unless they ask Claude to commit; do not reset or push without the owner's instruction.

## 2. What exists in the module

| Item | Purpose |
|---|---|
| `PgFailoverMonitor.builder()` | Requires config, elector, store, process, gate, watchdog, durability, promotion, positions, configuration (added 2026-11-17); `build()` names a missing one (`NullPointerException` message = the name). `callbacks(PgCallbacks)` is optional (2026-11-29, plan §9.37) and defaults to `PgCallbacks.none()` |
| `PgFailoverMonitor.publishPosition()` | Serialized. Refused under quarantine. Observes `durability.position(self)` and publishes it |
| `PgFailoverMonitor.advanceMemberSlots()` | Serialized. Refused under quarantine. Ensures slots for other members, reads positions, advances. Returns the members advanced |
| `PgFailoverMonitor.takeoverCandidacy(observed)` | Serialized. Refused (synchronous, "rejected" log) when the confirmed policy does not name this node; refused under quarantine. Not preferred when another member of the confirmed policy published a higher timeline, or the same timeline beyond this node's candidate position. Missing records ignored |
| `PgCandidacy` | Record `(preferred, reason)`. Derived, never stored |
| `PgDurabilityControl.candidatePosition(nodeId)` | Standby only. SQL in `PgSqlDurabilityControl.CANDIDATE` |
| `PgMemberPositions` / `ConsulMemberPositions` | Port and adapter as in §1. Failures are `PgMemberPositionException` |
| `PgMemberPositionsContract` | Abstract contract: read-back, replace, empty, expiry, keep-alive, re-publish after expiry, unheld record, rejected write, malformed, non-member, filtered, unanswered, unreachable |
| `PgFailoverMonitor.rejoin(observed, writer, budget)` | Added 2026-11-15 (plan §9.32). Automatic rewind, and a rebuild when the rewind does not produce a caught-up standby, under the re-join quarantine. Refuses a record naming this node or with no lease holder, and a foreign quarantine. Checks the source (writable, same system, usable slot) before the stop and again before any removal. Another system or an unreadable directory outside an interrupted re-join gets the operator quarantine |
| `PgProcessControl.inspect`, `rewind`, `rebuild` | Added 2026-11-15. `pg_ctl status`, `pg_controldata` (C locale), `pg_rewind`, `pg_basebackup -S <own slot>`; binaries derived from the `pg_ctl` path. The node's top-level `*.conf` files are saved to `<data directory>.rejoin-saved` and restored; the inhibitor is recreated after every rewind and base backup. Since 2026-12-13 (D46) a step that would start after the operation's budget fails with that operation's message: "Rewind budget exhausted before the rewind finished", "Rebuild budget exhausted before the rebuild finished", "Command timeout exhausted before the data directory was inspected" |
| `PgProcessControl.startInRecovery` (`PgCtlProcessControl`) | Since 2026-11-29 (plan §9.35, PP5). A standby started with a lower value than the writer's for a hot-standby parameter aborts recovery, so each start in recovery reads `pg_controldata` and, through `postgres -D <dir> -C <name>`, the files' values of `max_connections`, `max_worker_processes`, `max_wal_senders`, `max_prepared_transactions`, and `max_locks_per_transaction`, and passes `-c <name>=<control-file value>` for each one the control file gives higher. The crash recovery before a rewind does the same. A failed or malformed read refuses the start before `pg_ctl start`. Since 2026-12-13 (D46) running out of the command timeout fails with "Start timeout exhausted before PostgreSQL could start in recovery" |
| `PgPromotionControl.observeSource`, `confirmCaughtUp` | Added 2026-11-15. `IDENTIFY_SYSTEM`, `READ_REPLICATION_SLOT`, and `pg_is_in_recovery()` through the node's replication role; catch-up = same system, streaming from the writer's address on its timeline, replay at or after its flush position |
| `PgConfigurationControl` / `PgSqlConfigurationControl` | Added 2026-11-17 (plan §9.33, contract 1). `settings()`: postmaster start time, server version, recovery, parameters pending a restart (`PgServerSettings`). `reload()`: refuses a file PostgreSQL rejects before the reload, confirms by `pg_conf_load_time()`, and fails on an invalid value after the reload. Failures are `PgConfigurationException`. Since 2026-11-29: `MANAGED_FILE` (`peegeeq-cluster.conf`), `managedFile()`, `writeManagedFile(content)` (written beside its name, moved into place, read back), `removeManagedFile()`, and `managedEntries()` (`PgManagedEntry`; plan §9.35, PP3, OD-77, OD-78); and `timelineHistory()` (`PgTimelineSwitch`; plan §9.36, OD-85). Nothing outside tests calls the managed-file operations; `PgStatusServer` calls `timelineHistory` |
| `PgConfigurationFiles` | Package-private. The one error query: `rejected`, `hba`, `invalid` lists. Also used by `PgSqlDurabilityControl.install`, `PgSqlPromotionControl.follow`, and `PgHbaAdmissionGate`, which refuse a `rejected` file; the gate's close ends the sessions first, then fails (OD-62) |
| `PgFailoverMonitor.reload()` | Serialized. No lease, no receipt. Allowed under quarantine (OD-61). Since 2026-11-29 it reads the settings after the reload and fires `on_reload` with the role, or with `unknown` and a WARN line when the settings cannot be read; the reload's own result is unchanged |
| `PgFailoverMonitor.restart(observed, request)` | Serialized. `PgRestartRequest` (own operation, `onlyIfPending`, role, `belowVersion`); `PgRestartResult(restarted, reason)`. Reload first; an unmet condition is a result (OD-57). Own stop and guarded start under the `restart` receipt, never `pg_ctl restart` (OD-54). A serving writer is admitted again with the same mode and revision (OD-58). Confirmed by a later postmaster start time |
| `PgFailoverMonitor.scheduleRestart`, `cancelScheduledRestart`, `runScheduledRestart(observed, now)` | One `PgScheduledRestart` per node in `scheduled-restart.json` (OD-59), with the postmaster start time when scheduled; a later start cancels it; removed after its attempt. Nothing outside tests calls `runScheduledRestart` |
| `PgClusterSettings`, `PgNodeConfig.clusterSettings()` / `withClusterSettings(settings)` | Added 2026-11-18 (plan §9.34, CC1). The four lease timing values with the lease and local-stop rule, the one copy of that rule; stored form `leaseTtlMillis`, `loopIntervalMillis`, `requestTimeoutMillis`, `stopTimeoutMillis`, exact fields, never adjusted |
| `PgClusterConfiguration` / `ConsulClusterConfiguration` | Added 2026-11-18 (plan §9.34, CC2). `read()` (consistent; no known leader, ACL filtering, or a refused status fails), `create(settings)` (`?cas=0`), `update(expected, settings)` (`?cas=<revision>`); a reply other than `true` fails; the record is read back. Key `peegeeq/pg/<cluster>/<incarnation>/config`. `PgClusterSettingsRecord(revision, settings)`. Failures are `PgClusterConfigurationException`. `PgBootstrap` calls `read` and `create`; nothing calls `update`, and nothing outside tests constructs `PgBootstrap`. Since 2026-11-29 (plan §9.35, PP2) the port also has `readParameters`, `createParameters(parameters)`, and `updateParameters(expected, parameters)` for the cluster parameters, key `peegeeq/pg/<cluster>/<incarnation>/postgresql`, record `PgClusterParametersRecord(revision, parameters)`, with the same read, write, and read-back rules; `PgStatusServer` calls `readParameters`, and nothing else outside tests calls them |
| `PgBootstrap(vertx, config, elector, settings, store, monitor, loop)` | Changed 2026-11-18 (plan §9.34, CC3). After the control-record check and before the initial intent, `start` writes the deployment timing as the first settings record, accepts an equal record, and refuses other values (`PgBootstrapException`); a failed read or write fails before the initial intent |
| `PgClusterParameters` | Added 2026-11-21 (plan §9.35, PP1), commit `1c9697d9`. The cluster-wide PostgreSQL settings: a sorted, unmodifiable map of name to value. The constructor refuses a denied name (the supervisor's own settings, per-node endpoints, file locations and directives, and the replay and promotion settings of OD-76), a name that is not lower case, and a value with a carriage return, line feed, or NUL. `toJson`/`fromJson`: exactly the field `parameters` with string values. `render()`: a header line, then `name = 'value'` lines in name order with each quote and backslash doubled. Stores nothing, writes no file. Used since 2026-11-29 by the parameters record, the configuration port and its Consul adapter, and `PgStatusServer`; only tests construct them |
| `PgStatusServer` | Added 2026-11-29 (plan §9.36, ST1 to ST4). An operator or a scraper on the node reads what the supervisor sees, without a shell: read-only `GET /node`, `/cluster`, `/history`, and `/metrics` (Prometheus text 0.0.4, ten gauges). The builder requires Vert.x, config, a loopback host (OD-80, because the endpoints have no authentication), process, configuration, store, lease, positions, and cluster configuration. Each answer is read live within the node's request timeout; a failed or late source answers 503 naming it, with one ERROR line. Nothing outside tests constructs it |
| `PgCallbacks` | Added 2026-11-29 (plan §9.37, CB1, CB2). The deployment's own commands for `on_start`, `on_stop`, `on_restart`, `on_reload`, and `on_role_change`, for example to move a virtual address. Each runs with `<action> <role> <cluster>` after its operation succeeded, queued one at a time (OD-84), on the supervisor's host without the PostgreSQL command prefix (OD-83). A failure, non-zero exit, or timeout is logged at ERROR and never changes or delays the operation. Since 2026-12-14 (CB3) `rejoin` fires `on_role_change standby` when the data directory it found ran as the writer (`PgDataDirectory.ranAsWriter()`: `in production`, `shut down`, `shutting down`, or `in crash recovery`). Nothing outside tests constructs it |
| `PgManagedEntry`, `PgTimelineSwitch` | Added 2026-11-29. Observations, never stored: one line of the managed file with its state (`applied`, error, pending restart, source, source file), and one timeline switch (timeline, switch position, reason) |
| Everything listed in the 2026-11-12 handover | Unchanged except bootstrap (row above): promotion, follow, slots, lost-slot replacement, policy cutover, renewal loop, watchdog modes, admission gate, local store |

## 3. Evidence

**Where the logs are.** On 2026-11-20 `logs/` in the checkout at `c:\Users\mraysmit\dev\idea-projects\peegeeq` held no
file dated after 2026-11-15. Missing there: every 2026-11-17 and 2026-11-18 log named below (`rs-*`, `cc1-*`, `cc2-*`,
`cc3-*`, `parameters-probe*`), and every 2026-11-13 P7 log named below except the three `p7-acquire` logs. `logs/` is
not tracked by git. A search of `C:\Users\mraysmit` to depth 6 for `*cc3-core-20261118*` found nothing, and the
repository has one worktree. Where these logs are now is not known. Until they are found, the counts below for 2026-11-13 and
for 2026-11-17 and 2026-11-18 rest on the plan's records only. The Jenkins host logs in
`/var/lib/jenkins/peegeeq-work/logs` were not checked on 2026-11-20.

Checked again on 2026-11-28. This workstation's `logs/` still lacks the same files, and it has no log dated 2026-11-24
or 2026-11-25 either: the runs of those days were made on the checkout whose commits reached this workstation by
`git pull`. The Jenkins host's `/var/lib/jenkins/peegeeq-work/logs` has no file dated 2026-11-13, 2026-11-17,
2026-11-18, 2026-11-24, or 2026-11-25; its newest files are the `rejoin-regress-*-20261115.log` set. So a log named
below for one of those dates is on the machine that ran it, if it still exists, and nowhere this workstation can read.

Since 2026-11-29 the runs are made on the Jenkins host clone `/var/lib/jenkins/verify-cg/repo`. Each run's script and
log are one level up, in `/var/lib/jenkins/verify-cg/` (for example `pp5-red.log`), and a copy of each log is under
this workstation's `logs/` with `-host-<date>` in its name (for example `logs/pp5-red-host-20261129.log`; 152 files
dated 20261129, checked 2026-12-13).

**2026-11-29, PP2, PP3, PP5, ST1 to ST4, CB1, and CB2 (plan §9.35 to §9.37).** Jenkins host clone at `7e61f3b2` with
the working tree copied in, SHA-256 compared with the workstation's files. Red, green, and mutation probes 150 to 223
are recorded step by step in the plan. Module run on the final code, per-class `Tests run:` lines read again on
2026-12-13: integration tier 29 classes, 513 tests; core 14 classes, 460 tests; guards 14 classes, 77 tests; 0
failures, errors, or skips (`final-module-integration-`, `final-module-core-`, `final-guards-host-20261129.log`). On
2026-12-13 the SHA-256 of each changed production file at `e96803e8` equalled its last probe record
(`ConsulClusterConfiguration` `18711c6e`, `PgSqlConfigurationControl` `f1e03a4d`, `PgCtlProcessControl` `a9ea4366`,
`PgStatusServer` `7c1df9ad`, `PgCallbacks` `95fca379`, `PgFailoverMonitor` `4fd2adcc`), and the host clone's 132
module files had the blob ids of `e96803e8`. So the runs tested the committed code. Jenkins build #43 ran it in
part (below, 2026-12-14).

**2026-11-13, as reported at that handover.** On 2026-11-18 each count below was checked against its log's
`Tests run:` lines, and the `-p7ab-mutation-sha-` before and after records were compared; they matched. (A check on
2026-11-14 had not found them.)

- **Red, then green, per increment.**
  - P7a/P7b red: `peegeeq-pg-failover-p7ab-red-20261113.log` (16 run, 12 failures, each the old exception type, no
    session, or a missing argument check). Green: `-p7ab-green-` 16 of 16, then `-p7ab-green2-` 18 of 18 after two added
    session tests.
  - P7c: the builder test was written after the builder code, so no compile-red log exists. Probe 43 is its behaviour red.
  - P7d red: `peegeeq-pg-failover-p7d-red-20261113.log` (9 run, 4 failures, 5 errors, all on the stub). Green:
    `-p7d-green-candidacy-` 6 of 6; `-p7d-green-adapter-` member-slot adapter 13 and positions binding 18;
    `-p7d-green-received2-` 1 of 1 (the paused-replay test, added before the probes; its first run hit the 30-second
    Vert.x default).
- **Mutation probes 34 to 50, all detected.** SHA-256 records: `-p7ab-mutation-sha-before-`/`-after-`
  (`ConsulMemberPositions.java` `20D3F01B...180D68`), `-p7c-mutation-sha-before-`/`-after-` (`PgFailoverMonitor.java`
  `1DE3229A...B2B102`, before P7d), `-p7d-mutation-sha-before-`/`-after-` (`PgFailoverMonitor.java` `72CC32B2...CB02728`,
  `PgSqlDurabilityControl.java` `95A83E1E...265C2C`). 34 acquire; 35 `Behavior=delete`; 36 unheld-record check; 37 session
  renewal; 38 re-create on 404; 39 session read-back; 40 and 41 quarantine in publish and advance; 42 slot step in
  advance; 43 builder null check; 44 higher-timeline rule; 45 same-timeline rule; 46 policy-name refusal; 47 candidacy
  quarantine; 48 writer refusal; 49 restartpoint-timeline fallback; 50 received position used.
- **Integration runs after P7c and before P7d** (`-p7c-*-20261113.log`): slot 11, takeover 11, monitor 23, bootstrap 7,
  renewal loop 13, bootstrap serving 15, promotion 17, follow 10, policy installation 14. Core after P7c: 410 in 11
  classes (`-p7c-core-`).
- **Regression on the final code** (rebuild `rebuild-peegeeq-pg-failover-p7-restored-20261113.log`, BUILD SUCCESS):
  durability 29, promotion adapter 19, promotion 17, bootstrap serving 15, all 0 failures (`-p7-regress-*-`). Also on
  the final P7d code: candidacy 6, member-slot adapter 13 plus the added test, positions binding 18. The takeover run
  (`-p7-regress-takeover-`) was stopped by the owner while running; its log has no result.

**2026-11-14.** Jenkins build #36 (`569564c7`): `peegeeq-pg-failover` 704 tests, downstream modules and UI suites
green. Jenkins build #38 (`ad56970b`): `peegeeq-pg-failover` 706 tests, 0 failures; for the downstream modules read
the build. Runs on the Jenkins host, logs in `/var/lib/jenkins/peegeeq-work/logs`: red runs of the follow test on the
pre-fix code (`red2-` to `red4-`), promotion class 20 of 20, integration tier 296 tests, core 410, guards 77,
acquire-refusal mutation probe with SHA-256 restored. Details in plan §9.28. Jenkins build #39 (`6afee3e5`):
SUCCESS, `peegeeq-pg-failover` 717 tests and every module after it green. Jenkins build #40 (`e3112c33`, member tags,
2026-11-15): SUCCESS. Test step: `peegeeq-pg-failover` 728, examples 178, benchmarking 153, migrations 56,
integration-tests 109, OpenAPI none ("No tests to run."). UI stage: management UI 128 unit and 419 e2e, utilities UI
836 unit and 246 e2e. The test step of these builds runs only the seven reactor modules from `peegeeq-pg-failover` on.

**2026-11-15 and 2026-11-16, automatic rewind and rebuild (plan §9.32).** Runs on the Jenkins host clone
`/var/lib/jenkins/peegeeq-phase5` (files equal to `56ef23c5` for the regression), logs in
`/var/lib/jenkins/peegeeq-work/logs`: PostgreSQL probes `rewind-probe*-20261115.log`; R1 red 21 on the stub, green 22;
R2 red 12 on the stub, green 12; probes 51 to 70 and 53b, all detected after the 53 test fix, SHA-256 equal;
regression `rejoin-regress-*-20261115.log`: integration tier 23 classes, 348 tests, core 416, guards 77, all 0
failures. No Jenkins job build has run this code.

**2026-11-24, local rerun of the 2026-11-15 and 2026-11-14 Jenkins-host evidence.** The Jenkins host did not answer
within 8 seconds; local Docker 29.9.3. Logs in `logs/`.
- Checks 1 to 11 (`review-rewind-facts-probe2-`, `review-rewind-checks-probe-`, `review-lost-slot-probe-20261124.log`):
  as recorded, except check 4 (D27) and check 10 (D28).
- `PgRejoinControlIntegrationTest` 23 of 23 (`-review-conf-green-class-`). `PgRejoinIntegrationTest` 12 of 13
  (`-review-r2-class-`); the 13th stopped on the fixture's standby base backup, a `docker exec` over its 30-second
  limit, and passed alone, 1 of 1 (`-review-r2-rerun-`).
- The list of probes 51 to 70 is only in the Jenkins log. In its place, 38 mutations, one per rule of §9.32 contracts
  1 to 6, the 2026-11-14 follow fix, and the acquire refusal (`review-rejoin-mutation-summary-20261124.log`): 31
  detected, each on an assertion of the mutated rule; SHA-256 of the four production files equal before and after.
  Seven not detected (D29): restore and saved copy after a failed rewind, the source slot-row check, the timeline and
  system-identifier conditions of the catch-up, the monitor's catch-up step, and the second source check before the
  removal. The follow fix (P9) and the acquire refusal (K1) were detected, as recorded on 2026-11-14.
- 2026-11-25: six tests close D29; each failed with its mutation in place, and both classes then passed whole, 27
  of 27 and 15 of 15 (register D29). Probes 34 to 50 were rerun from the rule names above, because their 2026-11-13
  logs are missing: 17 of 17 detected, each on an assertion of its rule; SHA-256 of the three production files equal
  before and after (`review-p7-mutation-summary-run3-20261125.log`; probe 43, a core test, in
  `review-p7-mutation-summary-20261125.log`). `ConsulMemberPositionsIntegrationTest` without a mutation: 19 of 19.

**2026-11-17 and 2026-11-18, restart, reload, `pending_restart` (plan §9.33).** Owner's workstation, local Docker
29.9.3; the Jenkins host did not answer either day. Logs in `logs/`. RS1 to RS3 red and green, probes 71 to 103 (no
89), SHA-256 equal: plan §9.33. Integration tier, 2026-11-17, 18:20 to 20:13, on files equal to the 20:08 commits
(checked 2026-11-18, plan §9.33) (`peegeeq-pg-failover-rs-regress-integration-20261117.log`): 26 classes, 396 tests,
1 failure, 11 errors, each of the 12 on a `docker exec` over its limit. 2026-11-18 at `6a0b7c5e`: rebuild BUILD SUCCESS; those 12 alone 12 of 12
(`-rs-rerun-failed-20261118.log`); core 424 in 11 classes (`-rs-core-20261118.log`); guards 77 in 14 classes
(`peegeeq-test-support-guards-rs-20261118.log`). Second tier run, 2026-11-18, 13:12:50 to 15:12:01, on the classes
at `6a0b7c5e` (`peegeeq-pg-failover-rs-regress-integration-20261118.log`): 396 tests, 2 errors, both in
`PgFailoverMonitorIntegrationTest` (a set-up `initdb` over 30 s; a primary start that outlasted the class's 12-second
ownership budget while `docker exec` calls stalled); 25 classes whole; the two alone 2 of 2
(`-rs-rerun-monitor-20261118.log`). The tier has not passed in one run. No Jenkins job build has run this code.

**2026-11-18, coordinator configuration CC1 to CC3 (plan §9.34).** Owner's workstation, local Docker; the Jenkins host
did not answer within 8 seconds at 13:12 and at 15:46. Logs in `logs/`, `peegeeq-pg-failover-cc1-*`, `-cc2-*`,
`-cc3-*`, with their rebuild logs. CC1: red 11 on the stubs, `PgClusterSettingsTest` 9 and `PgNodeConfigTest` 29,
probes 104 to 114. CC2: red 21 on the stubs, `ConsulClusterConfigurationIntegrationTest` 27 of 27 (`-cc2-final-`),
probes 115 to 127. CC3: red 3 on the stub, `PgBootstrapIntegrationTest` 11 and `PgBootstrapServingIntegrationTest` 15
(`-cc3-touched-`), probes 128 to 131. Each probe set detected, SHA-256 equal before and after (plan §9.34). Core 436
(`-cc3-core-`), guards 77 (`peegeeq-test-support-guards-cc3-20261118.log`). No Java file changed after the CC3 final
rebuild (15:59). The module's integration tier and a Jenkins job build have not run this code.

**2026-11-18, PostgreSQL parameter checks (plan §9.35).** Throwaway `postgres:15.13-alpine3.20` containers on local
Docker 29.9.3 (the Jenkins host did not answer at 17:42). Logs `logs/parameters-probe*-20261118.log`; the void runs are
named in plan §9.35. Checks 1 to 12.

**2026-11-20, plan §9.35 review probe.** Throwaway `postgres:15.13-alpine3.20` container, local Docker 29.9.3, log
`logs/parameters-probe-filesettings-20261120.log`: `pg_file_settings.applied` is true for a value written but not yet
reloaded. Plan §9.35, "Review findings, 2026-11-20", finding 1.

**2026-11-20 and 2026-11-21, Jenkins builds #41 and #42 on `18c27376`.** Both checked out `18c27376`. The consoles are
saved as `logs/jenkins-build41-console-20261120.log` and `logs/jenkins-build42-console-20261121.log`.
- Build #41 used `TEST_SUITE=all` and `ALL_TESTS_START_MODULE=peegeeq-pg-failover`. Java stage:
  `-Pall-tests -rf :peegeeq-pg-failover`, BUILD SUCCESS in 2 h 21 min. `peegeeq-pg-failover` ran 863 tests in 39
  classes, 27 of them integration classes, with 0 failures, 0 errors, and 0 skipped. It took 2 h 10 min. The other
  modules: examples 178, benchmarking 153, migrations 56, integration-tests 109, all 0 failures; OpenAPI "No tests to
  run.". The pipeline's 150-minute limit (`Jenkinsfile` line 48) then stopped the UI stage, after the management UI
  unit tests had passed 128 of 128. Result `ABORTED` after 150.2 min.
- Build #42 used the same commit and `ALL_TESTS_START_MODULE=peegeeq-management-ui`. The Java stage ran no test, by
  design. UI stage: management UI unit 128 and e2e 419; utilities UI unit 836 and e2e 246; all passed. Result
  `SUCCESS` in 31.8 min.
- Longest `peegeeq-pg-failover` classes in build #41 (Surefire "Time elapsed"): durability 849 s, re-join control
  774 s, promotion adapter 643 s, promotion 550 s, bootstrap serving 533 s, re-join 453 s, takeover 447 s, policy
  installation 433 s. The JUnit `@Timeout` on these classes applies to each test method (for example 180 s in
  durability and 300 s in re-join control), not to the class.

**2026-11-21, PP1 (plan §9.35).** Owner's workstation, local Docker 29.9.3 (used only for the name list of OD-76,
`logs/parameters-probe-recovery-names-20261121.log`). Logs `logs/peegeeq-pg-failover-pp1-*-20261121.log`. Red against
the stub: 15 run, 8 failures, 4 errors. Green 15 of 15. A test for a name of 100 001 dot-separated parts reproduced a
`StackOverflowError` in the first name check (a regular expression with a repeated group); the check now matches each
part. Green 16 of 16. Mutation probes 132 to 149, each detected; SHA-256 equal before and after
(`-pp1-mutation-sha-before2-`, `-after-`). Core 452 in 13 classes (`-pp1-core-`); guards 77 in 14 classes. The
comments of both files were rewritten afterwards (no code change; rebuild, and the class 16 of 16, `-pp1-comments-`),
so the production file's SHA-256 now differs from the probe record. No integration class ran: nothing uses the class.

**2026-11-21, document review.** No build or test of product code. Guards after the last document edit: 77 in 14
classes, 0 failures (`logs/peegeeq-test-support-guards-docreview-20261121.log`). A link check of the live documents
found no broken relative link.

**2026-12-13, D46 (plan §9.38).** Jenkins host clone `/var/lib/jenkins/verify-cg/repo`, its module files checked
equal to `e96803e8` first; the changed files copied in, SHA-256 compared. Logs `logs/bm-*-host-20261213.log`. Red on the
committed production file (`a9ea4366`): 5 run, 4 failures, each the stop message where the operation's own message was
expected. Green: `PgCtlProcessControlIntegrationTest` 21 of 21, `PgRejoinControlIntegrationTest` 27 of 27. Probes 224
to 229 detected, each on its own case; SHA-256 of `PgCtlProcessControl.java` `90dce27d` before and after. Module on the
fixed code: integration tier 29 classes, 518 tests (513 plus the 5 new cases), in 2 h 33 min; core 14 classes, 460
tests; 0 failures, errors, or skips (`bm-module-integration-`, `bm-module-core-host-20261213.log`). Guards after the
last test and document edit: 14 classes, 77 tests, 0 failures (`bm-guards-`, `bm-guards2-host-20261214.log`).

**2026-12-14, CB3 (plan §9.37, "CB3 status").** Jenkins host clone, on the files of `9831bfcd` with the CB3 files
copied in. Logs `cb3-*-host-20261214.log`. Red: `PgDataDirectoryTest` 3 run, 3 errors ("not implemented"); the three
re-join cases 3 run, 1 failure (the rewound former writer fired nothing). Green: `PgDataDirectoryTest` 3 of 3,
`PgRejoinIntegrationTest` 18 of 18, `PgCallbacksIntegrationTest` 10 of 10. Probes 230 to 237 detected, SHA-256 equal
before and after.

**2026-12-14, Jenkins build #43 (plan §9.38).** `TEST_SUITE=all` from `peegeeq-pg-failover`, checked out `9831bfcd`.
Console `logs/jenkins-build43-console-20261214.log`. 38 of the module's 43 classes, 933 tests, 0 failures, errors, or
skips; then `ABORTED` by the 150-minute limit while `PgBootstrapIntegrationTest` ran. No module after
`peegeeq-pg-failover` and no UI suite ran.

**2026-12-14, plan §9.39 fixtures.** No run was recorded that day; the measured run is below (2026-12-16).

**2026-12-16 and 2026-12-17, every module of `f3698281`, one module at a time.** The owner asked for the verification
to run module by module, because one whole run takes too long. Jenkins host clone `/var/lib/jenkins/verify-1216/repo`,
a new clone of `origin/master` at `f3698281`, clean; rebuild `mvn clean install -DskipTests`, BUILD SUCCESS. Each Java
module: `mvn clean test -Pall-tests -pl :<module>` (`verify-1216/test-module.sh`), every tag. Each UI module: the
Jenkinsfile UI stage's image and `docker` arguments with `xvfb-run -a mvn clean test -Pall-tests -pl :<module>`
(`verify-1216/ui-module.sh`), plus a read-only JDK 25 mount (D48). Logs copied to this checkout's `logs/` as
`verify1216-host-<name>.gz`, SHA-256 equal to the host's; the originals are in `/var/lib/jenkins/verify-1216/`.

| Module | Classes | Tests | Failures, errors, skips | Time |
|---|---:|---:|---|---|
| `peegeeq-test-support` | 18 | 101 | 0 | 24 s |
| `peegeeq-api` | 51 | 251 | 0 | 6 s |
| `peegeeq-db` | 130 | 1181 | 0 | 2 min 37 s |
| `peegeeq-outbox` | 113 | 683 | 0 | 8 min 40 s |
| `peegeeq-native` | 80 | 409 | 0 | 7 min 22 s |
| `peegeeq-bitemporal` | 37 | 506 | 0 | 6 min 11 s |
| `peegeeq-runtime` | 7 | 48 | 0 | 13 s |
| `peegeeq-rest` | 84 | 575 | 0 | 3 min 3 s |
| `peegeeq-rest-client` | 5 | 48 | 0 | 9 s |
| `peegeeq-service-manager` | 10 | 78 | 0 | 32 s |
| `peegeeq-pg-sidecar` | 3 | 10 | 0 | 24 s |
| `peegeeq-pg-failover` | 44 | 986 | 0 | 1 h 26 min |
| `peegeeq-examples` | 35 | 169 | 0 | 2 min 24 s |
| `peegeeq-benchmarking` | 30 | 142 | 1 error at `f3698281` (D47); 0 with the fix, three runs | 5 min 13 s to 6 min 18 s |
| `peegeeq-migrations` | 6 | 56 | 0 | 30 s |
| `peegeeq-openapi` | none | "No tests to run." | | 7 s |
| `peegeeq-integration-tests` | 37 | 109 | 0 | 2 min 27 s |
| `peegeeq-management-ui` | | Vitest 128, Playwright 419 | 0, no flaky line | 18 min 19 s |
| `peegeeq-utilities-ui` | | Vitest 836, Playwright 246 | 0, no flaky line | 9 min 39 s |

Classes are the per-class `Tests run:` lines of each log. Classes that report 0 tests: two in `peegeeq-api`, five in
`peegeeq-outbox`, three in `peegeeq-native`, two in `peegeeq-rest`; each was read and holds only `@Nested` classes, which
report their own counts. Counts lower than earlier records, checked against git: `peegeeq-examples` 169 against 178 in
build #41 (`ShutdownTest` 3 and `CleanupResultSupportTest` 6 deleted since); `peegeeq-benchmarking` 142 against 153
(`VertxPerformanceOptimizationExampleTest` 6 and `ParameterizedPerformanceDemoTest` 5 deleted since). The guards ran
again after the D47 edit: 18 classes, 101 tests, 0 failures (`verify1216-host-guards-after-p4fix-20261217.log.gz`). The
D47 runs and probes are recorded in the register, D47.

**2026-12-17, D49 to D51 and `AsyncLoop`.** `AsyncLoopCoreTest` ran on the workstation (core, no database): red on the
stub, 8 run, 1 failure, 7 errors; green 8 of 8; mutations M1 and M2 detected, SHA-256 equal before and after
(`logs/peegeeq-api-asyncloop-*-20261217.log`). The rest ran on the Jenkins host clone `verify-1216/repo` with the
changed files copied in and their SHA-256 compared. Red, with only the new tests applied: the 5,000-batch backfill and
the 3,000-page catch-up each failed at their 5-minute timeout; the catch-up run with
`-XX:AbortVMOnException=java.lang.StackOverflowError` aborted with 9,839 Java frames of future completion on one
event-loop thread. Green after a rebuild: the two classes 13 of 13 and 16 of 16; modules with every tag, 0 failures:
`peegeeq-api` 52 classes, 259 tests; `peegeeq-db` 130, 1182; `peegeeq-native` 80, 409; `peegeeq-bitemporal` 37, 507;
`peegeeq-outbox` 113, 683; `peegeeq-rest` 84, 575; `peegeeq-runtime` 7, 48; `peegeeq-rest-client` 5, 48; `peegeeq-service-manager` 10, 78;
`peegeeq-examples` 35, 169;
`peegeeq-benchmarking` 30, 142; `peegeeq-integration-tests` 37, 109; management UI Vitest 128 and Playwright 419;
utilities UI Vitest 836 and Playwright 246. The UI runs started the reuse container `recursing_wu` again; it was
stopped by hand. A mutation that drops every deferred native drain was not
detected (409 of 409); by reading, a drain starts whenever a message settles, which covers the deferred one. Logs `logs/verify1216-host-d49-*`, `-d50-*`, and
`-d49-d51-*-20261217.log.gz`; the details are in the register, D49 to D51. Guards last, on the workstation:
`peegeeq-test-support` core, 14 classes, 79 tests, 0 failures (`logs/guards-after-d49-d51-20261217.log`).

**Where these logs are, checked 2026-12-15.** The checkout checked on 2026-12-15 (`C:\Users\markr\dev\java\corejava\peegeeq`)
has no file with `-host-` in its name and no log dated after 2026-11-25 under `logs/`. The copies of the 2026-11-29 to
2026-12-14 logs named above are recorded under the `logs/` of the checkout that ran them, and the originals under
`/var/lib/jenkins/verify-cg/` on the Jenkins host. The Jenkins host did not answer within 8 seconds on 2026-12-15, and
that checkout has no `.env/jenkins-tools.ps1`, so neither copy was read that day.

## 4. Next steps

The ordered list of pending Task 8 work is in the task register, `docs-design/tasks/tasks.md`, section "Task 8"; it
is not repeated here, so that the two cannot disagree. PP2 (the parameters operations on the cluster configuration
port, their contract cases, and the Consul binding, plan §9.35, contract 2) was built on 2026-11-29; its record is
plan §9.35, "PP2 status". PP3 (the managed file) and PP5 (the start in recovery with the control file's values) were
built the same day, and so were the status endpoints (plan §9.36, `PgStatusServer`) and the callbacks (plan §9.37,
`PgCallbacks`). PP4 waits for the owner's decision on settings that run as code, and remote access to the status
endpoints waits for the owner's decision on its authentication (register, Task 8). The next item without a ruling is
the rest of 7b.3 (register, Task 8, item 4).

State on 2026-12-17: `origin/master` is `f3698281`. Every module of it passed on the Jenkins host, one module at a
time, with the D47 fix applied to `peegeeq-benchmarking` (§3). D49 to D51 are fixed and their modules passed on the
host (§3). The D47 to D51 fixes and this session's document edits are in the working tree, not committed (§1, Git). No Jenkins job build has run `c6c70631` or later. The `Jenkinsfile` mount
that removes D48 is in the working tree too; a job build reaches it only after the owner commits and pushes it.

State on 2026-12-15: everything above, CB3 and the plan §9.39 fixtures included, is on `origin/master`
(`c6c70631`, §1, Git), and the working tree is clean. Jenkins build #43 ran the 2026-11-29 work and D46 and was
stopped by the 150-minute limit inside the module (§3). Plan §9.39 has no recorded run: its red run, its green run,
and the integration tier's time before and after (its success condition) are not in the plan.

Completed items and their commits, for orientation (the run records are in the plan and its archived sections):
P7 regression and records, the build #37 defect fixes, takeover after real lease expiry (`51e0af37`, `1ccd8f91`,
`45232321`), planned stop with release (`6afee3e5`), member tags (`bb9502c9`), automatic rewind and rebuild
(`f588dfe7`, `56ef23c5`, `24fea508`), restart and reload (code `d09ed730` to `c8903e58`, tests `37425fa8` to
`a5daf7b4`), coordinator configuration CC1 to CC3 (`8fd82032` to `4bacb13d`), PP1 (`1c9697d9`), and PP2, PP3, PP5,
ST1 to ST4, CB1, and CB2 (`171341a0` to `a7f9be8c`), D46 (`9831bfcd`), CB3 (`e4b47336`, `c6c70631`), and the
plan §9.39 fixtures (`c6c70631`, measured 2026-12-16).

Each item is designed in its own plan section, with its data model and contracts, before its tests.

## 5. How to work here

- **Pre-work (mandatory, from `.claude/CLAUDE.md`).** Read `docs-design/dev/pgq-coding-principles.md` and
  `docs-design/testing/PEEGEEQ_TESTING_STANDARDS_ANTIPATTERNS.md` in full. Read every file to modify and its tests in
  full. Run the banned-pattern grep and show its output.
- **Read before you ask or recommend.** On 2026-11-13 the owner's questions were framed before the document set and
  the code were read, and the owner corrected this. Read the five design documents, the plan, the Task 8 entries, and the
  module before any question, recommendation, or design text.
- **Design first.** Data model and contracts go into the plan before any test. Record each implementer choice as
  reversible. Record where the code differs from the design text ("As built").
- **Style.** Short declarative sentences. State only gaps the repository cannot answer.
- **Comments and messages say why, in plain words (owner, 2026-11-21).** A class comment starts with what the feature
  is for and why it is needed. Every reason is written out; a plan section or decision number may follow a reason,
  never replace it. A comment never states unbuilt design as current behaviour and never carries a dated status.
  Error messages and file headers that a person reads at run time use no plan terms.
- **Commands.** From `docs-design/testing/PEEGEEQ-TEST-COMMANDS.md`, PowerShell, `Tee-Object`, the full console stream
  shown, then read the saved log. Corrected 2026-11-21: this line said to send console output to `$null`; the owner's
  rule is that test runs are shown in the console.
  - A mutation probe runs `mvn clean test`: without `clean`, Maven can report "Nothing to compile" and run a class the
    IDE compiled into `target/` (PP1, probe 132).
  - Rebuild: `mvn clean install -DskipTests -pl ":peegeeq-pg-failover" -am 2>&1 | Tee-Object -FilePath logs\<name>-<YYYYMMDD>.log`
  - One class: `mvn test -Pintegration-tests -pl ":peegeeq-pg-failover" "-Dtest=<Class>"`; methods: `"-Dtest=Class#a+b"`
  - Core: `mvn test -pl ":peegeeq-pg-failover"`; guards: `mvn test -pl ":peegeeq-test-support"`
  - On the Jenkins host the same commands run with `-B`, `JAVA_HOME=/usr/lib/jvm/temurin-27-jdk-amd64`, and
    `/opt/maven/bin` on the path, from a script started with `nohup`, its output sent to a log. Since 2026-11-29 the
    clone is `/var/lib/jenkins/verify-cg/repo` (at `7e61f3b2`, with the later work copied over it). Before a run,
    compare its module files with the workstation's `HEAD` and working tree (blob ids or SHA-256).
- **Class run times on 2026-11-13** (Surefire "Time elapsed"; the command adds build time): durability 8 min 26 s
  (29 tests), promotion 6 min 4 s, promotion adapter
  6 min 1 s, bootstrap serving 5 min 33 s, slot 4 min 40 s, policy installation 4 min 30 s, takeover 4 min 19 s,
  member-slot adapter 3 min 53 s, follow 3 min 47 s, candidacy 2 min 47 s, monitor plus renewal loop plus bootstrap
  3 min 28 s together, positions binding 1 min 16 s. Jenkins build #41 times are in §3. Corrected 2026-11-21: this
  line said the durability class was "near the 10-minute limit". No class-level limit exists. The class's `@Timeout`
  and the `junit.jupiter.execution.timeout.*` defaults in the poms apply to each test method, and the class ran 849 s
  in build #41.
- **TDD sequence.** Tests; stubs that fail with "not implemented"; red; implementation; green; mutation probes with
  SHA-256 before and after, restored from a scratchpad copy; the touched classes; core; guards last.

## 6. Pitfalls found

All pitfalls of the 2026-11-12 handover still apply (teardown noise, `io.vertx.junit5.Timeout`, `TestCleanup` instead of
`.eventually(`, close calls inside `context.verify`, chained refusal checks, standby admission, replication rules,
slots and the fixture, slots on a standby, Consul ACL `list` rule, server-start overrides, `andThen` for declared ERROR
logs, Windows quoting, Git Bash paths, stale IDE diagnostics, no Python, Jenkins). New on 2026-11-13:

- **One positions adapter per member.** The member session belongs to the adapter instance. A second adapter for the
  same member cannot acquire the key while the first adapter's session is live (`Consul did not store the member
  position under the member's session`). Each monitor holds one adapter; tests reuse the monitor for every publication.
- **Session timing.** Consul accepts session TTLs of 10 s to 86 400 s. A record can outlive its TTL by up to the TTL
  again; tests wait up to three TTLs.
- **ACL for publication.** A member token needs `session "<consul node>" { policy = "write" }` as well as write on its
  own key and read on the prefix.
- **Unexpected-ERROR gate in a contract.** A refusal before sending is logged under the adapter's own logger, so that
  case lives in the binding, not in the neutral contract.
- **Vert.x test-context timeout.** The extension reads only `io.vertx.junit5.Timeout` (method, then class; not
  inherited). Since 2026-11-14 each integration class declares it equal to its JUnit limit; a new class must do the same,
  and a concrete subclass of an abstract contract declares it itself.
- **Where to run probes and targeted tests.** First check whether the Jenkins host is available. If it is, run there
  through `Invoke-QraftJenkinsShell` (`.env/jenkins-tools.ps1`): a clone under `/var/lib/jenkins/peegeeq-work`, changed
  files copied in base64 chunks below 64 KB, long commands started with `nohup` and read from their log. Do not run there
  while a PeeGeeQ job build runs (shared `.m2`). If it does not answer, look for another Jenkins server; do not start
  containers on the workstation (owner rule of 2026-11-28, `.claude/CLAUDE.md` rule 9). (Corrected 2026-12-13: this
  line said to run locally when the host is not available. The 2026-11-17 to 2026-11-25 runs in §3 were made that way,
  before the rule.)
- **WAL receiver observations.** `pg_stat_wal_receiver` shows `streaming` with the sender address and slot before
  replication has started. Only `wait_event = WalReceiverMain` shows a receiver inside its streaming loop.
- **PostgreSQL 15.13 facts (observed in tests and probe 49).** After the writer is stopped, a standby has no
  `pg_stat_wal_receiver` row with a timeline, `pg_last_wal_receive_lsn()` keeps its last value, and
  `pg_control_checkpoint().timeline_id` was 1. With `pg_wal_replay_pause()`, the receiver keeps receiving while replay
  stays behind.
- **The `PgDurabilityControl` port grew a method.** Five test wrappers implement it (takeover, bootstrap serving, policy
  installation twice, promotion); each passes `candidatePosition` through.

New on 2026-11-15 (plan §9.32):

- **`pg_rewind` removes `standby.signal`** and copies the source's `postgresql.conf`, `postgresql.auto.conf`,
  `pg_hba.conf`, and `pg_ident.conf`. The 2026-11-15 record does not name `postgresql.conf`. A probe on 2026-11-24
  on 15.13 showed it: source and target had different ports, and after the rewind the target had the source's port
  (`logs/review-rewind-facts-probe2-20261124.log`). The adapter saves and restores every top-level `*.conf` file.
  `PgRejoinControlIntegrationTest` marks `postgresql.conf`, `pg_hba.conf`, and `pg_ident.conf` of the target, so a
  lost copy of either of the first two fails it (mutation probes M1 and M2, 2026-11-24). A base backup without `-R`
  writes no `standby.signal`. Either would start the node writable; the adapter recreates the inhibitor after both.
- **`pg_rewind` cannot complete crash recovery while `standby.signal` exists** ("standby mode is not supported by
  single-user servers"). The adapter starts the target in recovery with `primary_conninfo=''` and stops it fast first.
  A test of the rewind must put the inhibitor in place, as the monitor's stop does; without it `pg_rewind` recovers the
  target itself and the adapter's step is not exercised (probe 53).
- **`pg_ctl status` exit 4** is both "no such directory" and "not a database cluster directory". Absence is `test -e`.
- **A server started in recovery does not write its parameters to the control file.** To make a test target without
  `wal_log_hints`, run it once outside recovery and check `pg_controldata`.
- **Surefire `-Dtest`**: classes are separated by commas, methods of one class by `+`. `A#m+B#n` runs only `A#m`.
- **The IDE compiles into `target/` (seen 2026-11-21, probe 132).** `mvn test` then reports "Nothing to compile" and
  runs the IDE's class, not Maven's. Mutation probes use `mvn clean test`.
- **A Java regular expression with a repeated group recurses once per repetition (2026-11-21).** A long input then
  ends in `StackOverflowError`, not a refusal. Check repeated parts in a loop instead.
- **Python `os.walk` on Windows returns backslash paths.** A folder filter written for `/` can pass everything; check
  the output before trusting it.
- **Host tooling.** `.env/jenkins-tools.ps1` fails under Windows PowerShell 5.1 (`powershell.exe`,
  `NullReferenceException` in `Invoke-WebRequest`); call it from `pwsh.exe`. A poll loop must not send stderr to
  `/dev/null` and must have a deadline: the 2026-11-15 build-#40 poller looped for 12 hours. In a PowerShell sync
  script, keep a one-item file list an array (`@(...)`); splatting a string passes its characters.

New on 2026-11-17 and 2026-11-18 (plan §9.33):

- **Slow `docker exec` on the workstation.** During long runs single `docker exec` calls stall: `initdb` over 30 s
  (2.3 to 2.4 s alone), `pg_basebackup` over 30 s, and `psql` or `pg_ctl` past a short remaining budget. 12 of 396
  tests in the 2026-11-17 tier run failed this way and passed when rerun without the rest of the tier. The cause is
  not known. Read the cause of each failure before treating it as a defect. The tier log also holds
  `AccessDeniedException` traces on receipt `.tmp` files; those are the storage-fault tests, which place a directory
  where the store writes its temporary file and expect the error.
- **The gate has one more command.** Since RS1b, `PgHbaAdmissionGate.close` reads the configuration file errors after
  it installs the closed file and before the reload, inside its budget (the stop budget, 8 s in
  `PgFollowIntegrationTest` and `PgPromotionIntegrationTest`). `open` reads them before it installs the open file,
  inside the gate's command timeout.
- **Configuration error views.** `pg_file_settings` gives the same error text for a valid change pending a restart and
  for an invalid value; only `pg_settings.pending_restart` after a reload separates them (check 8). With a rejected
  `postgresql.conf`, a reload still applies `pg_hba.conf` but leaves the load time unchanged (check 9).
- **The builder grew a dependency.** Every test that builds a monitor passes `configuration(...)`; a new test class
  must too.
- **No renewal loop in `PgFailoverMonitorIntegrationTest`.** Its ownership lasts 12 s (TTL 20 s less the 8 s stop
  budget) from acquisition. A start path slowed by `docker exec` stalls outlasts it and the node is demoted ("Ownership
  was lost while PostgreSQL started"). Read the timing before treating that message as a defect.
- **Timing rule has one home (plan §9.34, CC1).** `PgClusterSettings` holds the lease and local-stop rule;
  `PgNodeConfig` calls it. Change the rule there only.
- **`PgBootstrap` takes a settings port (plan §9.34, CC3).** A test that builds a `PgBootstrap` passes a
  `PgClusterConfiguration` and closes it in teardown. A bootstrap on an incarnation whose settings record holds other
  values is refused.

New on 2026-11-18 (plan §9.35 checks):

- **Hot-standby parameters.** A standby whose `max_connections` is below the writer's does not start (checked for
  `max_connections` only; Patroni treats four more parameters the same way). A running standby pauses replay when the
  writer restarts with a higher value; it still flushes WAL and counts as a synchronous standby. Read
  `pg_get_wal_replay_pause_state()` before treating a stalled replay as a defect.
- **Backslashes in tool input.** A doubled backslash typed into a Bash tool command reached the shell as one. Build
  such bytes with `printf` octal escapes (`\134`) and check them with `od -c`.
- **`docker exec` paths from Git Bash.** Set `MSYS_NO_PATHCONV=1`, or Git Bash rewrites `/tmp/...` into a Windows path
  (seen 2026-11-18: `tail` opened `C:/Users/.../Temp/s.log`).
- **`pg_basebackup` without `-c fast`** was still running several minutes after the check 10 probe started at 09:48
  UTC, while the writer's checkpointer ran; the cause was not measured. Checks 11 and 12 used `-c fast` and finished in
  under a minute.

New on 2026-11-29 (plan §9.35 to §9.37):

- **Restart loop after a start in recovery (danger, plan §9.35 "As built (PP5)").** After a start in recovery with
  the control file's value, a reload reports that parameter pending a restart, and a restart does not clear it. A
  supervisor loop that restarts whenever `pending_restart` is set would restart that standby on every pass. Lost: the
  standby's availability and replay, repeatedly. Trigger: the writer raised a hot-standby parameter that the standby's
  files give lower. Blast radius: every standby in that state. Detectable: `pending_restart` stays true and the
  postmaster start time changes on every pass. Safety net: none, but nothing calls `restart` outside tests today.
  Severity: ERROR. The supervisor loop must not treat that parameter as a restart reason, or PP4 must raise the files'
  value to the writer's.
- **The managed file travels as one command argument.** Linux limits one argument to 128 KiB (`MAX_ARG_STRLEN`), so a
  rendering above about 96 KiB before `base64` would fail the write with the runner's error. No check and no test.
- **A failed managed-file write can leave `peegeeq-cluster.conf.tmp`** in the data directory. PostgreSQL does not read
  it, and the re-join's `*.conf` copy does not match it.
- **The status server needs the coordinator.** Its builder requires the lease, positions, and cluster configuration
  ports, so `PgStatusServerIntegrationTest` runs a Consul server and gives each test its own incarnation.

New on 2026-12-13 (D46):

- **Two forms of "out of time" in `PgCtlProcessControl`.** A step that would start after the operation's deadline
  fails with the operation's budget message (since D46 it names the operation). A step that starts with less than one
  millisecond left fails in `run` with "No time remains to run <program>". A 1 ms budget gives the second form; only
  a command that answers late gives the first, so the D46 tests use `LateAnsweringCommandRunner`, which returns a
  real command's result when its timeout has ended.

New on 2026-12-16 and 2026-12-17 (module-by-module verification):

- **A recursive `.compose()` loop can overflow when it ends (D47).** A loop written as `step().compose(v -> loop())`
  unwinds its stack between steps, but its final completion passes back through every nested future on one thread.
  About 2,700 nested futures overflowed a 1 MB event-loop stack. Vert.x logged nothing, and the future never
  completed, so the test only timed out. Whether it overflows varies from run to run. Write such a loop with
  `AsyncLoop.repeatWhile` (`peegeeq-api`, since 2026-12-17); `RecursiveFutureLoopGuardTest` rejects a new recursive
  one. To confirm a suspected overflow, add `-XX:+UnlockDiagnosticVMOptions
  -XX:AbortVMOnException=java.lang.StackOverflowError` to the module's `argLine` in a host clone, or pass it as
  `-DargLine=...` when the module's pom sets no `argLine` (bitemporal, D50): the JVM writes an `hs_err_pid*.log` with
  the overflowing stack.
- **A test can hide the overflow (D50).** A Future completed on another Vert.x instance hands its listeners to that
  instance's event loop instead of calling them at once, which breaks the nesting. The replay test passed on the old
  code while its service ran on the test's Vert.x and the pool on the manager's; it failed once the service ran on the
  manager's Vert.x, started on its context.
- **A thread dump of the test JVM.** `pgrep -f surefirebooter` matches the `/bin/sh` wrapper first, and `jstack` on it
  fails ("not ready to participate in attach handshake"). Select the `java` process.
- **The Jenkins UI stage's JDK mount (D48).** Running a UI module in the stage's container fails at the toolchain goal
  until a JDK 25 directory is mounted, because the host's `toolchains.xml` lists it. The `Jenkinsfile` mounts it since
  2026-12-17 (not committed). A JDK added to that file later needs its own mount in the stage.
- **The UI tests' PostgreSQL container is a Testcontainers reuse container** (`org.testcontainers.lang=node`, created
  2026-09-10). A UI run starts it again, and the teardown leaves it running. It was stopped by hand on 2026-12-17.
- **A monitor of a host log must report before it is killed.** A watcher that expires without reporting the end of a
  run lost 19 hours on 2026-12-17. A poller must end on its own deadline, inside the monitor's limit, and print that
  the run is still going when it does.
- **Shell output size.** `Invoke-QraftJenkinsShell` returned a truncated `base64` body for a file of about 3.2 MB;
  files were copied in 1.5 MB parts (`split -b 1500000`) and checked by SHA-256.

## 7. Not checked at handover

- The follow confirmation rests on PostgreSQL 15 behaviour: the REL_15_STABLE source and one 3000-sample probe on
  15.13. Other major versions were not checked.
- `twoCandidatesAtTheSamePositionAreBothPreferred` assumes both standbys received the same WAL before the writer stopped.
  `PgCandidacyIntegrationTest` ran 6 of 6 in each of Jenkins builds #36 to #39 (checked 2026-11-15). Whether it can be
  timing-dependent under heavier load was not measured.
- The items carried from 2026-11-12: re-join through an advanced slot, a lost slot on a standby, the production
  retention bound, the publication and advance cadence, Consul token provisioning outside tests, a second coordinator
  adapter, an armed watchdog, password-file provisioning, member address configuration, any production entry point, and
  a Jenkins build from `beginning` (the whole-repository gate). Takeover after real expiry is done (plan §9.29), and
  Jenkins job builds of the module ran (#36 to #41).
- The whole-repository gate cannot finish within the pipeline's 150-minute limit (`Jenkinsfile` line 48). In build #41
  the Java stage from `peegeeq-pg-failover` alone took 2 h 21 min. A build from `beginning` adds the modules before
  `peegeeq-pg-failover`. Changing the limit needs a `Jenkinsfile` commit by the owner.
- Re-join (plan §9.32): a real host loss and return; a large data directory (budget, spread checkpoint of
  `pg_basebackup`); a rebuild from a `clonefrom` member (OD-52); configuration files outside the data directory; the
  caller that decides to re-join (no supervisor loop); the re-join policy cutover.
- Restart and reload (plan §9.33): PostgreSQL versions other than 15.13; configuration files outside the data directory; a restart under a running renewal loop and an
  armed watchdog (`PgRestartIntegrationTest` has no renewal loop and runs watchdog mode `OFF`); who calls `runScheduledRestart` (no
  supervisor loop); the four as-built cases of §9.33.
- Coordinator configuration (plan §9.34): TLS to Consul (G-7); a Consul quorum of three servers; the supervisor loop
  that reads the settings before an acquisition; the operator's entry point to `update`.
- PostgreSQL parameters (plan §9.35): whether a paused standby can be promoted; the effect of a too-low
  `max_replication_slots` or `max_wal_senders`; the base64 file write through Java's process runner on Windows (the
  checks used Git Bash); whether `recovery_min_apply_delay` or a recovery target stops or delays a PostgreSQL 15
  standby's replay (review finding 2 is static reading, not reproduced).
- The 2026-11-13, 2026-11-17, 2026-11-18, 2026-11-24, and 2026-11-25 logs named in §3 are not in this checkout's
  `logs/` or on the Jenkins host (checked 2026-11-28, §3 "Where the logs are"). They can be read only on the machine
  that ran them.
- PP1 (2026-11-21): no limit on name length (none is designed). Since 2026-11-29 PostgreSQL reads files rendered by
  `PgClusterParameters` in `PgSqlConfigurationControlIntegrationTest` (the entries case), and a rendered quote,
  backslash, and double quote reach the file unchanged. No test reads the value in effect of a rendered quote or
  backslash; that rests on the check 7 probe of 2026-11-18.
- 2026-11-29 work (plan §9.35 to §9.37): no status request was made while other supervisor operations ran (no
  supervisor loop exists); no test covers the `on_stop` of a demotion forced by a failed renewal or keepalive (static,
  not reproduced); nothing applies the cluster parameters to a server (PP4); and a managed file above about 96 KiB was
  not tried. The Prometheus scrape is checked by a probe only, not a committed test (plan §9.36). Jenkins build #43
  ran 38 of the module's 43 classes and no downstream module or UI suite (plan §9.38).
- CB3 (2026-12-14): the writer states `shutting down` and `in crash recovery` rest on a reading of PostgreSQL's
  source; no test produces them. CB3 is on `origin/master` since `c6c70631`. No job build has run that commit: the
  last build is #43 on `9831bfcd` (checked 2026-12-16).
- Plan §9.39: the red run of the two new fixture cases is not recorded, and the integration tier was not timed alone
  on the new fixtures; the module with every tag took 1 h 26 min (2026-12-16).
- D51: the nesting of deferred native drains is static reading, not reproduced, and no test covers the new ERROR line
  for a requested drain's failure. D50: that a hung replay keeps its lease renewed is static reading.
- No Jenkins job build has run the module-by-module result of §3; it comes from host runs only. A job build of the
  D47 to D51 fixes needs the owner's commit. After D49 to D51 every module that depends on a changed module ran
  again on the host (§3), except `peegeeq-pg-failover`: it depends on `peegeeq-db` but names none of the changed
  classes (search of its `src`), and its run takes 1 h 26 min. `peegeeq-test-support` ran as the guard run, last.
- The document review of 2026-11-21 read code and did not run it. Defects D4 and D10 to D12 in the register come from
  reading by review agents and need a probe. Java comments still name documents by paths archived before 2026-11-21
  (D13).
- Task 8 phase 5: the repaired `HaProxyConnectionFailoverTest` (`9e7f12b0`) has never run in a Jenkins job build
  (checked 2026-11-15). On 2026-11-15 it ran on the Jenkins host at `e3112c33`: 6 tests, 0 failures
  (archived register, Task 8 phase 5). The phase closes on a Jenkins build from `beginning`.
