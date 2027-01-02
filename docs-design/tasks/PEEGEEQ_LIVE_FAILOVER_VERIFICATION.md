# PeeGeeQ live failover verification

| Field | Value |
| --- | --- |
| Author | Mark A Ray-Smith, Cityline Ltd. |
| Document type | Live failover verification plan |
| Version | 0.3 |
| Document status | Draft |
| Created | 2027-01-02 |
| Last updated | 2027-01-02 |
| Code reviewed | `3479b536` |

## Scope

Verify a writer change through the normal PeeGeeQ application connection pool and HAProxy.
Check that the old writer could no longer commit before the successor took ownership.
Account for every probe. This procedure covers PeeGeeQ supervisors, Consul and PostgreSQL.
Externally managed failover and schema changes are outside its scope.

Run only in isolation until production exists. A live exercise requires a separately authorised
interruption and an accepted production deployment. Take the live run ID and release identity
from the operator's completed deployment record. The blank template is in
`PEEGEEQ_PRODUCTION_DEPLOYMENT.md`. For an isolated exercise, identify the test build and
environment in place of a production deployment ID.

## Failover record template

A **failover record** is the operator's account of one scenario. Copy this section into a file
or ticket outside the cluster before the run. Keep recovery actions in the same copy. Use a new
copy for a different scenario. Fill in the first table before starting. Use the second table
as the event log, the third for probe attempts and the last for decisions. Mark an inapplicable
field with the reason. Missing required inputs block the exercise.

| Field | Source and required detail | Value or evidence reference |
| --- | --- | --- |
| Run ID and scope | Operator assigns an ID and names the environment, scenario, permitted fault and UTC window. | |
| Release | Actual source commit and running digest. For live use, include the accepted deployment run ID and evidence location. | |
| People and authority | Name the operator, the database owner who can confirm exclusion and the incident lead who can stop the run. Record live authorisation and its limits. | |
| Topology | Installed cluster ID, incarnation, node IDs and profiles, Consul voters, HAProxy endpoints, supervisor read and edit addresses, application endpoint and pool | |
| Site actions | Target-specific steps to introduce and reverse the fault, block writes, prevent an old writer from restarting and restore service. Record who can perform them. | |
| Exclusion evidence | How to prove the old writer cannot commit, including after restart or resume. Identify the host or fencing event source. For live use, include prior qualification for this fault. | |
| Limits | Agree recovery time objective (RTO), recovery point objective (RPO), maximum reduced coverage time, acceptable interruption during restoration, stable observation period and abort deadline. Give units. | |
| Probes and clocks | Dedicated durable resource, client, read-back method, expected effect, probe interval, time source and clock uncertainty | |
| Rehearsal | For live use, record the isolated exercise ID, results and differences from the live target. | |

Use UTC throughout. Repeat the following rows as needed. Keep supporting evidence with the
record or enter its location. Exclude tokens, keys, lease session identifiers and customer data.

| Time | Actor or node | Fault, observation or command | Target, generation and control revision | Result, error or lost reply | Evidence |
| --- | --- | --- | --- | --- | --- |
| | | | | | |

| Probe ID and attempt | Sent at | Reply at and outcome | Durable effect on successor | Required standby checks | Resolution |
| --- | --- | --- | --- | --- | --- |
| | | | | | |

| Decision | Result, reason and evidence |
| --- | --- |
| Writer transition, including any assistance | |
| Configured mode, observed grant mode, writer response and application route before and after recovery and restoration | |
| Acknowledged writes, uncertain outcomes and recovery objectives | |
| Operator recovery, rejoin and full coverage | |
| Overall result, end time, incident lead and outstanding actions with owners | |

## Choose one scenario

| Scenario | Who starts the event | Who directs recovery |
| --- | --- | --- |
| 1. Automatic failover | Operator or test harness introduces an approved fault. | Supervisors in automatic mode (profile A) |
| 2. Planned switchover | Operator requests withdrawal. | Supervisors in profile A or an operator in manual mode (profile B) |
| 3. Manual recovery and exceptions | Operator responds to loss, an interrupted transition or reduced coverage. | Operator using the observed state |

Both profiles monitor the writer lease and attempt local shutdown on renewal failure.
Only profile A initiates automatic takeover and standby follow. Both profiles use operator
commands to rejoin a former writer and restore full synchronous coverage.

## Evidence and preconditions

Use the supervisor's TLS read listener with bearer authentication for the following GET requests.
Check each response against the expected cluster and node. Take fresh observations before, during
and after the transition. Retain the original timestamps.

| Source | What to check |
| --- | --- |
| `GET /cluster` | Read `control.owned`, `control.generation`, `control.revision` and `control.intent`. The intent names the writer, phase, operation and durability policies. Use `durabilityPolicy` for confirmed coverage. |
| `GET /node` | Compare node identity, `state`, `postgresRole` when running, `grant`, `quarantine`, `tags` and `watchdogMode`. Verify actual fencing separately. |
| `GET /writer` | Require HTTP 200 on the serving node. Match `clusterId`, `incarnation`, `profile`, `nodeId`, `generation.generation`, `operationId` and `policyRevision` to the configuration and control record. Expect HTTP 503 on a reachable standby or withdrawn node. This response alone cannot prove that PostgreSQL stopped. |
| `GET /history` | Inspect local timeline changes on a running server. Obtain stop and restart evidence from the host or independent fencing system. |
| Consul, hosts and HAProxy | Capture quorum, ownership changes, process stops, fencing and routing events. Periodic route samples cannot exclude overlap between samples. |
| PostgreSQL and application | Check the primary role, transaction settings, replication identities, slots and positions. Read committed probes independently of client responses. |

Check `current_setting('peegeeq.node_id', true)` on each running PostgreSQL instance against
its supervisor's node ID. The configured mode determines the serving grant and writer response.

| Configured mode | `GET /node` grant.mode | `GET /writer` profile |
| --- | --- | --- |
| Automatic | `AUTOMATIC` | `A` |
| Manual | `MANUAL` | `B` |

Before introducing a fault or requesting a switchover, complete these checks.

1. Verify the inputs, authority, deadline, monitoring and recovery steps. For a live run, check
   the evidence from an isolated rehearsal of this fault and its reversal.
2. Verify Consul quorum and a single owned `SERVING` record with no pending policy. Match the
   writer's `OPEN` grant to the node, generation, operation and confirmed policy revision.
   Check that every HAProxy writer endpoint selects that same PostgreSQL primary.
3. For a new takeover in either profile, require a running, unquarantined standby in the confirmed
   `requiredStandbyNodeIds` with `noFailover=false` and `noSync=false`. At least one other
   covered standby must be able to acknowledge synchronously. A writer with just one standby
   cannot satisfy this takeover requirement. Check all required peers before disruption.
4. Start periodic synthetic writes through the existing application pool. Use a distinct ID per
   operation. Log each attempt externally before sending. Commit one probe and deliberately roll
   back a different one. Verify the committed probe on the writer and each required standby.
   Verify the rolled-back effect is absent. Keep the client running through recovery.
5. Start the event log before disruption. Record fault onset or switchover request, old writer
   exclusion, successor acquisition, first recovered commit, any intervention and full restoration.

**Stop conditions.** Stop the exercise on conflicting writers, uncertain exclusion, lost quorum,
missing essential evidence, missing acknowledged data or an exceeded deadline. Block affected
writes, isolate any possible stale writer, preserve both histories and involve the incident lead.
Never force lease release, promote directly or reconnect an unverified primary. An expected loss
of access to the failed node requires independent evidence of its exclusion.

## 1. Fully automated failover scenarios

Use profile A. Preserve the surviving quorum and normal client endpoint. Choose one fault.

| Fault | Required evidence |
| --- | --- |
| Writer loses access to Consul | Observe local PostgreSQL stop before lease expiry, takeover, remaining standbys following the successor and application recovery. |
| Writer host becomes unreachable | Prove exclusion independently of the failed host. Verify a commit through the original endpoint before the old host returns. |
| Supervisor loss (S54) | In isolation, prove that an independent mechanism excludes PostgreSQL when the supervisor cannot stop it. |
| Whole-VM pause and resume (S55) | In isolation, prove exclusion before takeover. Verify that no stale transaction or delayed promotion succeeds on resume. |

Qualify S54 and S55 separately on infrastructure matching the target. See
`docs-design/failover and resilience/PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md`.
Lease expiry, a missing route or a guest timer alone cannot establish exclusion.

An operator or test harness may inject the fault. Observe recovery without issuing takeover or
follow commands, changing routes or restarting clients. If assistance is needed to resume writes,
record **failed** for automation. Prioritise containment and continue under section 3 only when
safe. Record subsequent rejoin and coverage restoration separately.

## 2. Operator-initiated switchover scenarios

For planned maintenance, send `POST /switchover` to the serving writer using the command
requirements below. Record route withdrawal, PostgreSQL stop and lease release. Check that the
stop preceded release. A failed request or lost reply requires fresh observations.

- **Profile A.** After the request, apply the automatic recovery rules in section 1. Observe
  which eligible node takes over. The request does not select the successor.
- **Profile B.** After verified exclusion and release, use the manual procedure in section 3.

Apply the transition checks below. Report this as a planned switchover. Test unplanned loss
separately. Returning to a previous writer requires a new authorised change and eligible topology.

## 3. Manual recovery and exceptional scenarios

### Manual takeover and follow

For profile B, after withdrawal or unplanned writer loss, confirm exclusion, a free lease,
an eligible target and remaining synchronous coverage. Stop if any condition is missing.

1. Send `POST /takeover` to the selected standby. Monitor `GET /cluster` while the request is
   outstanding. Do not wait for takeover completion before checking for the pending policy.
2. Verify ownership by the expected successor. When `pendingDurabilityPolicy` appears, send
   `POST /follow` to each standby listed in its `requiredStandbyNodeIds`. Use fresh control
   values for every command.
3. Verify all outcomes, confirmed coverage and the application checks below. Keep writes
   blocked if the required coverage cannot be established.

### Interrupted takeover or lost reply

Keep affected traffic closed. Compare the event log with fresh control, grant, process and
timeline evidence. A lost reply can follow a successful action. Verify the result before
deciding whether another command is necessary.

For an interrupted promotion, an unowned `WITHDRAWN` record alone is insufficient. Check
`writerNodeId`, `previousWriterNodeId`, operation, confirmed policy and any pending policy.
For a confirmed interrupted takeover, verify the named writer is stopped and the previous
writer remains excluded before an authorised same-node `POST /takeover`. Never redirect a
resume to another node. If the interruption concerns a different operation or its identity is
uncertain, stop and escalate. A manual recovery leaves the automatic result unchanged.

**Verify the resumed writer.** While the interrupted node is stopped and its supervisor is
reachable, require HTTP 503 from `GET /writer` with no writer identity. After the same node
resumes, require a higher generation and the original takeover operation ID. Operator
authorisation applies to acquisition only. On an automatic deployment, require an `OPEN`
`AUTOMATIC` grant and HTTP 200 with profile A. On a manual deployment, require an `OPEN`
`MANUAL` grant and HTTP 200 with profile B. Check the HAProxy route and a committed probe
separately. Keep business traffic closed if any check fails.

### Former writer rejoin and restoration of standby coverage

1. Keep the old writer out of service while reversing the fault. Preserve its evidence.
   Verify the owned `SERVING` record names it as `previousWriterNodeId` and excludes it from
   the confirmed required standbys. Confirm all intended standbys permit synchronous replication.
2. Obtain explicit rebuild approval before `POST /rejoin` on the former writer. This operation
   can replace its local data. Verify it follows the current writer on the correct timeline
   through its assigned replication slot. Recheck its local PostgreSQL node ID after rejoin.
3. Allow for a second interruption. `POST /restore` on the serving writer withdraws write
   admission while changing the synchronous policy. Measure this separately. Verify the same
   writer and generation, the new confirmed policy revision, the full standby set, an open
   grant and successful client writes. Repeat the writer response checks against the new
   revision. The configured profile must remain unchanged. Leave the current writer in service.

## Operator command requirements

Use the separate mutual TLS edit listener. Before each POST, read `control` from a fresh
`GET /cluster`. Send `application/json` with `Content-Length` and no transfer encoding.
Set `nodeId` to the node receiving the command. Copy the integers `control.generation` and
`control.revision` into `generation` and `revision`. Never use a policy or settings revision.
For rejoin only, add the boolean `allowRebuild=true`. Send no other fields.

Record the request fields, time and outcome in the event log. Check HTTP 200 and
`completed=true` for these commands, then verify the resulting state. On HTTP 409, HTTP 503,
timeout or lost reply, inspect the state before taking further action. Stop on any unexpected
response. Never retry an uncertain command automatically.

## Transition checks and decisions

1. For each handover, establish exclusion before successor acquisition. Require the same
   cluster incarnation, a higher generation, one owned `SERVING` writer, no pending policy and
   one writer identity across routes. Check existing sessions and new connections. Record any
   refused, interrupted or timed-out transaction.
2. In a transaction through the original pool, verify `pg_is_in_recovery()` is false,
   `current_setting('peegeeq.node_id', true)` names the expected writer and
   `synchronous_standby_names` matches the confirmed policy. Commit a probe and read it back.
   On the writer, match each required replication identity and role, streaming state, quorum
   participation and flush position. Verify replay on every required standby. Repeat after restore.
3. Reconcile every operation ID and attempt. Treat a lost commit reply as unknown. Check durable
   state before replay. Retry only when previous execution is excluded or the application can
   prevent duplicate effects. Preserve the original attempt and outcome.

| Measure | How to decide |
| --- | --- |
| Recovery time | Measure from fault onset or switchover request to the first verified commit in a sustained healthy interval. Include manual intervention time. Compare with the RTO. Also report the duration of reduced coverage and any interruption during restore. |
| Recovery point | Match each acknowledged probe to its recovered durable effect. A missing effect fails the run. Report gaps and the last contiguous recovered point. Compare with the RPO only where the evidence bounds data loss. Sampled probes alone cannot establish zero loss for all application writes. |
| Integrity | Require no unresolved transactions, rolled-back effects or duplicate business effects. Count redeliveries separately. |
| Restored service | Verify all required peers, application health and normal alerts for the agreed period after restoration. |

Record **blocked** if a prerequisite prevents starting. Record **failed** for a breached limit,
missing acknowledged write or failed required check. Otherwise record **inconclusive** when
evidence is insufficient, including when clock uncertainty prevents ordering exclusion and
takeover. Record **passed** only when all required checks and limits hold. Identify untested
faults and unresolved actions. Limit conclusions to this platform, scenario and workload.

## Implementation and test references

See `PgOperatorServer`, `PgStatusServer`, `PgWriterObservation`, `PgNodeRuntime`,
`PgSupervisorLoop`, `PgStandbyLoop`, `PgFailoverMonitor`, `PgTakeover`
and `PgDurabilityPolicy` in `peegeeq-pg-failover`.

Examples in `PgNodeRuntimeIntegrationTest` cover the following scenarios in isolation.

| Scenario | Method |
| --- | --- |
| Automatic writer loss and recovery | `losingConsulStopsTheWriterBeforeAutomaticTakeover` |
| Automatic transitions with operator restoration between them | `acknowledgedWritesSurviveTwoAutomaticTakeovers` |
| Planned switchover with automatic takeover | `standbyInitiatesTakeoverAndPeerFollowsWithoutOperatorCommands` |
| Manual takeover, rejoin and profile B writer response | `writesSurviveTwoOperatorTakeoversAndRejoins` |
| Insufficient remaining coverage | `aPairWithoutAnotherStandbyCannotResumeWrites` |
| Interrupted promotion, operator resume and profile A before and after restoration | `anInterruptedAutomaticTakeoverWaitsForTheOperator` |

The interrupted promotion test checks the authenticated writer response separately from
HAProxy's PostgreSQL health check. It verifies committed rows on the restored standbys.
Qualify the actual routing configuration and independent fencing on the target platform
in isolation before any live exercise.
