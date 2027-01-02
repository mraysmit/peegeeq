# PeeGeeQ production deployment

| Field | Value |
| --- | --- |
| Author | Mark A Ray-Smith, Cityline Ltd. |
| Document type | Production deployment plan |
| Version | 0.3 |
| Document status | Draft |
| Created | 2027-01-02 |
| Last updated | 2027-01-02 |
| Code reviewed | `3479b536` |

## Scope

Use this plan to release PeeGeeQ to an existing, compatible database. Until production exists,
rehearse only in isolation. Identify the environment in every result. An isolated rehearsal
cannot approve a production release.

This plan covers the first application release and later application updates. It excludes
database provisioning, schema migrations, customer database upgrades and deliberate failover.
If the target needs database work, stop before installing the release.

## Deployment record template

A **deployment record** is the operator's account of one deployment attempt. Copy this section
into a new file or an existing ticket for each rehearsal or live attempt. Keep it outside the
systems being replaced. The copy is the complete record. No separate form is required.

Fill in the first table before starting. Record values or references to accessible evidence.
Use the run ID to identify the attempt. Use a change ticket number if one exists. The code
revision in this document's header identifies the source reviewed when writing the plan.
Enter the actual release revision below.

| Field | Where to obtain the information | Value or evidence reference |
| --- | --- | --- |
| Run ID, rehearsal or live, target environment and UTC window | Operator and target inventory | |
| Operator, release owner and incident contact | Name who runs the steps, who decides whether to release and who handles a failure. Record authorisation for a live change. | |
| Source commit and full regression | Actual build revision. For live use, include the matching Jenkins checkout, build number, parameters and report locations. | |
| Deployable artifact | Release build output, build command, source commit, immutable location and digest | |
| Services and traffic | Target hosts, instances, client entry points, enabled features, producers and consumers | |
| Configuration | Effective profile, override versions, TLS settings and secret references on each instance | |
| Database and setups | Expected writer endpoint, database, schema, setup IDs, queues and event stores from the application and database configuration | |
| PeeGeeQ supervisors, if used | Cluster ID, incarnation, each node ID, configured failover mode, supervisor read addresses and HAProxy writer endpoints | |
| Data recovery | Database owner's compatibility check. For existing data, include backup location and evidence of a recovery rehearsal. | |
| Synthetic checks | Dedicated resources, test client, expected effects, where to read them and how to retire test data | |
| Rollout limits | Release owner's traffic stages, observation time per stage, metric limits with units and latest time to start rollback | |
| Site commands | Exact commands or automation steps to install, start, route, drain, stop, verify and undo the release on this target | |
| Recovery choice | Previous artifact digest and configuration for an update, or steps to close traffic and stop all new instances for a first release | |
| Rehearsal evidence for live use | Run ID, target differences, artifact digest, results and observed rollback or withdrawal time | |

Add a row for each action, check or decision. Use UTC. Include failed attempts and retries.

| Time | Operator, instance and stage | Action or probe ID | Expected result or limit | Observed result and evidence | Decision |
| --- | --- | --- | --- | --- | --- |
| | | | | | |

Complete the record after the attempt.

| Field | Entry |
| --- | --- |
| End time, final traffic state and running artifact and configuration versions | |
| Unresolved outcomes, follow-up actions and owners | |
| Result, reason, release owner and decision time | |

Store only redacted evidence. Omit credentials, private keys, full connection strings and
customer payloads. Mark an inapplicable item with the reason. A missing required input blocks
the attempt. During rehearsal, fill in the results as they become available.

## Before installation

1. Check the target identity and release permissions. Confirm the operator can withdraw traffic
   and stop background work. Rehearse installation and reversal in isolation with the exact
   artifact before live use. Allow enough time for recovery within the window.
2. For a live release, check the full Jenkins run for the release commit. Require
   `TEST_SUITE=all` and `ALL_TESTS_START_MODULE=beginning`. Inspect the Java and both UI
   suites for missing reports, zero tests, failures, errors and skips. Resolve discrepancies
   before proceeding.
3. Verify the release build separately. The `Jenkinsfile` archives logs and test reports.
   Obtain the deployable artifact and its digest from the build that packaged it. For live use,
   match its source commit to the tested commit and its digest to the rehearsed artifact.
   Stop if any required match is missing.
4. Check the effective database identity, TLS settings, pool limits and deadlines against
   `docs/PEEGEEQ_CONFIGURATION_GUIDE.md` and the target values. For `StartRestServer`, check
   the service working directory, optional `conf/rest-server.json`, environment and JVM
   properties. Keep the values of secrets out of the record.
5. Confirm the existing setup is compatible and that business consumers and webhooks cannot
   receive the probes. Capture baseline health, error rate, latency, database connections,
   backlog, age of outstanding work and dead letters where applicable. Check alert delivery.
   For a first release, take these measurements during startup as described below.
6. For PeeGeeQ-managed failover, verify the existing cluster before opening traffic.
   On each running PostgreSQL node, compare `current_setting('peegeeq.node_id', true)`
   with that node's configured supervisor ID. Stop if any identity is missing or wrong.
   Use the authenticated supervisor read checks in `PEEGEEQ_LIVE_FAILOVER_VERIFICATION.md`.
   Require one owned `SERVING` writer, an `OPEN` grant and HTTP 200 from that writer's
   `/writer` endpoint. Match grant mode and response profile to the configuration
   (`AUTOMATIC` and A, or `MANUAL` and B). Verify each HAProxy writer route independently.
   Leave the writer and its policy unchanged.

## Rollout and checks

Install and start one instance using the recorded steps. Withhold business traffic from that
instance and control background consumption. Match the installed digest and configuration to
the recorded values. Capture the idle baseline for a first release. Allow only the intended
test clients and probe consumer. Identify which instance handled each check.

Run the checks for the features in use. Use the normal client path for application checks.
Use the restricted administration or monitoring path for setup and metrics checks. Replace
route parameters in braces with the values for this run.

| Check | Required observation |
| --- | --- |
| Supervised database | Through the application pool, verify that `pg_is_in_recovery()` is false and `current_setting('peegeeq.node_id', true)` matches the serving writer. Repeat the supervisor checks if the writer changes. |
| REST process | `GET /health` returns HTTP 200 and `status=UP`. Check setup readiness separately. |
| Existing REST setup | Check `GET /api/v1/setups/{setupId}/status` on the instance. For HTTP 200, require the expected ID and `status=ACTIVE`. Skip attachment if active. For a confirmed setup-not-found response (HTTP 404), use the connection procedure below. Stop on any other result. |
| Setup readiness | For each required setup, `GET /api/v1/setups/{setupId}/health` returns HTTP 200 and `healthy=true`. For a degraded response, inspect `GET /api/v1/setups/{setupId}/health/components` and stop rollout. |
| Monitoring and console | Verify a fresh `GET /metrics` scrape. If deployed, open `/ui/` and load the expected setup. |
| Queue | Send a unique synthetic ID in the payload through the deployed producer. For REST, send `POST /api/v1/queues/{setupId}/{queueName}/messages` with the same ID in `correlationId`. Expect HTTP 200. The response uses that correlation ID as `messageId`. Verify the expected durable effect at the consumer independently. |
| Caller-owned transaction | Commit one probe and roll back a different probe through the application. From a separate transaction, verify the committed effect and the absence of the rolled-back effect. |
| Event store | Append an event with a probe ID in the payload and an explicit valid time. For REST, send `eventType`, `eventData` and `validTime` to `POST /api/v1/eventstores/{setupId}/{eventStoreName}/events`. Expect HTTP 201 and `eventId`. Use that returned ID for `GET /api/v1/eventstores/{setupId}/{eventStoreName}/events/{eventId}` from a separate client. Check HTTP 200, event identity, payload and valid time. |

**Connecting an existing setup.** First verify the database and schema independently. Use
`POST /api/v1/database-setup/connect` on the intended instance only if attachment is needed.
Supply `setupId` and `databaseConfig` through the protected administration path. Use the
target host, port, database name, schema, TLS settings and credentials. Keep the request body
out of the record. Require HTTP 200, the expected `setupId`, `status=ACTIVE` and matching
resource counts. Stop on an identity mismatch or failed attachment. Never substitute setup
creation, database deletion or a schema change.

Use a fresh ID for each new operation. Count delivery attempts separately from durable effects.
After a timeout or lost response, reconcile the original ID. Never replay a confirmed success.
Retry only if the original operation could not have committed or the application prevents a
second effect. Record any uncertainty.

Admit traffic in the recorded stages. Repeat the applicable checks and compare measurements
with the limits for the entire observation period at each stage. Drain retiring instances before
stopping them. Verify that their connections and subscriptions close.

## Stop, recover and close the record

Stop rollout on a failed check, unexpected target, missing required evidence, breached limit
or insufficient time to recover. Record the first failure and time.

If installation has not started, record **blocked** and stop. Otherwise withdraw affected
traffic, pause affected producers and consumers and account for work in progress. Preserve
committed data. Use the applicable recovery path for a failed rollout or a rehearsal reversal.

- **Update.** Restore the previous artifact and configuration together. Verify their identities,
  repeat the checks and restore traffic in stages. For a failed rollout, record **rolled back**
  only after verifying the previous service.
- **First release.** Stop the new instances and confirm that traffic and background work remain
  closed. For a failed rollout, record **withdrawn** only after confirming withdrawal.

If recovery or any write outcome remains uncertain, record **unresolved**, keep affected
traffic closed and notify the named incident contact. Database restoration and writer changes
are outside this procedure.

For a successful rehearsal, record **rehearsed** with the rollout and reversal evidence.
For a live run, the release owner records **accepted** only after the final traffic stage
meets every applicable check and limit for the agreed period and all writes are reconciled.
For a separate failover exercise, enter this run ID in a copy of the record template in
`PEEGEEQ_LIVE_FAILOVER_VERIFICATION.md`.

## Source references

For the build, REST and supervisor checks, see `Jenkinsfile`, `StartRestServer`,
`PeeGeeQRestServer`, `DatabaseSetupHandler`, `PeeGeeQDatabaseSetupService`, `HealthHandler`,
`QueueHandler`, `EventStoreHandler` and `PgWriterObservation`.
