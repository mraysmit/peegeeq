# PostgreSQL Failover: Coordinator Lease and Local Supervision — Design

**Author**: Mark A Ray-Smith Cityline Ltd.
**Document type**: Target design
**Design revision**: 2026-10-08, Patroni-style local supervision, coordinator port, optional watchdog
**Module**: `peegeeq-pg-failover`
**Corrected:** 2026-11-21 against `18c27376`: supervisor count, `PgNodeConfig` contents, `PgFailoverMonitor` role, commit enforcement status, build status line.
**Build status (checked 2026-12-13)**: The supervisor exists as tested components in `peegeeq-pg-failover`. No production entry point runs it: no other pom names `peegeeq-pg-failover`, its `src/main` has no `main` method, and nothing outside the module's own files constructs `PgFailoverMonitor`, `PgBootstrap`, or `PgStatusServer`. The cluster-wide PostgreSQL parameters design is in [implementation plan §9.35](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY_IMPLEMENTATION_PLAN.md); its parameter list class `PgClusterParameters` was built on 2026-11-21 and committed in `1c9697d9`. On 2026-11-29 the coordinator record that stores the list (`PgClusterConfiguration.readParameters`, `createParameters`, `updateParameters`, plan §9.35, PP2), the managed file `peegeeq-cluster.conf` (`PgConfigurationControl`, PP3), and the start in recovery with the control file's values (PP5) were built; nothing applies the list to a server yet (PP4 waits for an owner decision). The status endpoints (`PgStatusServer`, plan §9.36) and the callbacks (`PgCallbacks`, plan §9.37) were built the same day.

## 1. Purpose and Scope

This document defines PeeGeeQ's PostgreSQL control model. One PeeGeeQ supervisor runs with
each PostgreSQL node. It implements the Patroni approach: the writer's supervisor maintains
its own coordination lease, stops its local PostgreSQL on lease loss, and can use an independent
watchdog to protect against supervisor failure. A surviving standby acquires ownership and
promotes locally. It does not require a remote shutdown reply from the failed host.

The document is for developers implementing the supervisor and operators deploying the same
containerised components on Linux hosts/VMs, Docker hosts, and Kubernetes. It defines target
contracts, not current runtime behaviour or qualification. The Patroni product is not required.

The supervisor uses a coordinator port and never a coordinator product directly (§3). Consul is
the first adapter. Qraft is supported through its own adapter once it meets the port's
obligations. Both automatic A and operator-initiated B use the same lease and enforcement.
B disables autonomous takeover; it does not remove coordination or self-demotion.

The failure model includes host failure, network partitions, supervisor death, frozen
PostgreSQL, delayed messages, and VM pause/resume. An application connectivity failure alone
does not authorise promotion. An isolated PostgreSQL can remain healthy and serve other clients.
Survivors must therefore establish exclusive ownership under the qualified exclusion contract.

Read the data model first. Section 3 defines the elector above the coordinator port and the
Consul adapter. Section 4 defines local enforcement.
Sections 5 and 6 define takeover, bootstrap, durability, and standby re-join. Section 8 defines
required fault evidence. Application connections and LISTEN recovery are in
[the system design](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md).
[The sidecar guide](PEEGEEQ_PG_SIDECAR.md) defines read-only eligibility.
[The implementation plan](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY_IMPLEMENTATION_PLAN.md)
defines phase order and qualification gates.

### 1.1 Data Model and Contracts

[System design §1.1](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md#11-data-model-and-safety-contracts)
owns the canonical field contract. This document creates no second writer authority.

| Data | Source of truth or derivable | Contract |
|---|---|---|
| Cluster, incarnation, node IDs, membership, mode, endpoints, watchdog mode and device, and the deployment timing values | Authoritative deployment configuration | One supervisor owns one node. Fixed membership and one coordinator per incarnation. The deployment timing values bound the settings read and apply while no settings record exists. |
| `peegeeq/pg/<clusterId>/<incarnation>/config` | Authoritative coordinator record of the cluster settings: lease TTL, loop interval, retry budget, stop budget | Satisfies the timing rule of [system design §5.4](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md#54-supervisor-configuration-and-timing) when written and read; never adjusted. Edited by revision, without a lease. A lease keeps the settings read before its acquisition until it ends. |
| `peegeeq/pg/<clusterId>/<incarnation>/postgresql` | Authoritative coordinator record of the cluster PostgreSQL parameters: parameter name to value | The same PostgreSQL settings on every server. A denied name or a malformed value is refused when written and fails a read; never adjusted. Edited by revision, without a lease. Its own key, so the tokens that may write it are separate from those that may write the cluster settings. |
| `peegeeq/pg/<clusterId>/<incarnation>/primary-lock` | Authoritative coordinator control record | Contains writer and transition intent plus confirmed/pending policy. Retain history after normal lease release. |
| Lease holder, generation, and revision | Authoritative coordinator metadata | The lease belongs to the writer's node-local supervisor. Control record, generation, and lease holder identify a writer generation; the revision guards updates. |
| `writerNodeId`, phase, operation, previous writer, confirmed/pending policy | Authoritative control-record intent in both modes | Persist withdrawn intent before local effects. Missing policy never grants ordinary promotion eligibility. |
| Operator takeover request | Authoritative authenticated request in transition intent | Manual target and operation approval. Not a separate lease or provider-owned authority. |
| Quarantine, local action receipts, and local writer grants | Authoritative node-local supervisor storage | Reuse existing receipt/grant contracts locally. Load admission closed on restart. Receipts never authorise writing by themselves. |
| Lease freshness, safe deadline, watchdog health, PostgreSQL role, WAL, peer coverage, and eligibility | Derived live observations | Recompute on each required check and after restart. No persisted reusable expiry or watchdog-ready flag. |
| `peegeeq/pg/<clusterId>/<incarnation>/members/<nodeId>` | Coordinator; a non-authoritative copy of that member's live WAL position, written only by its supervisor and held by its own session | Used to advance member slots on standbys and to order covered takeover candidates ([system design §1.1](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md#11-data-model-and-safety-contracts)). Never an eligibility, exclusion, coverage, or policy input. Deleted when the member's session expires. |
| Provisioning evidence | Authoritative deployment evidence referenced by immutable bootstrap receipt parameters | New cluster/incarnation/membership/initial writer. Empty Consul state is not evidence. |
| Credentials | Deployment secret store | Separate application, sidecar observation, supervisor mutation, local process control, and watchdog privileges. |

At most one node accepts PeeGeeQ writes. The old writer must be excluded before lease
handover. Qualified TTL expiry plus local self-demotion/watchdog enforcement permits takeover
without a former-host acknowledgement. Voluntary release requires confirmed local writer
exclusion. Unknown histories or unsupported watchdog semantics require stopped reconciliation.

The former central provider, cluster-wide generation-installation barrier, and provider-owned
manual generations are removed. Each supervisor reconciles its own effects under its node-owned
lease. No remote controller can keep another node's writer lease alive.

## 2. Responsibilities and Topology

| Component | Responsibility |
|---|---|
| `PgNodeConfig` | Immutable node identity, membership, timing values (lease TTL, loop interval, request timeout, stop timeout), watchdog mode, and member tags. Coordinator endpoints, tokens, and the watchdog device path are constructor arguments of the adapters and of `PgDeviceWatchdog`, not fields of this record |
| `PgLeaseCoordinator` port | The leased control record: conditional acquisition, authoritative read, renewal, conditional update, and guarded release |
| `ConsulLeaseCoordinator` | The Consul adapter for the port (§3.3) |
| `PgClusterConfiguration` port and `ConsulClusterConfiguration` | The cluster settings record and the cluster parameters record: for each, authoritative read, create, and revision-guarded update (§3.3) |
| `PgStatusServer` | Read-only status endpoints of this supervisor (`/node`, `/cluster`, `/history`, `/metrics`), on a loopback address only, because they have no authentication (implementation plan §9.36) |
| `PgCallbacks` | The deployment's own commands for `on_start`, `on_stop`, `on_restart`, `on_reload`, and `on_role_change`, each called with the action, the role, and the cluster after its effect succeeded; queued one at a time; a failure is logged at ERROR and never changes or delays the operation (implementation plan §9.37) |
| `PgPrimaryElector` | Per-node ownership state above the port: intent validation, freshness deadline, retirement, and late-reply rejection |
| `PgFailoverMonitor` | Per-node supervision operations: local process supervision, ownership-loss shutdown, takeover, and reconciliation. It has no loop of its own. `PgRenewalLoop` schedules lease renewal; nothing yet schedules the other operations |
| Local process/admission boundary | Guarded start/stop/promotion, closed/prepared/open grants, write quiescence, receipts, and restart quarantine |
| Optional independent watchdog | When active, exclude the local writer when its supervisor cannot complete exclusion before handover |
| `peegeeq-pg-sidecar` | Read-only eligibility combining lease, local grant, watchdog state under the selected mode, database role/identity, and synchronous coverage |
| HAProxy | Stable routing and backend-down session shutdown; health observations do not fence writers |

The first ten responsibilities belong to the `peegeeq-pg-failover` supervisor.
It runs once per database node. It is separate from `peegeeq-service-manager` federation and
from the read-only sidecar. All supervisors use the same coordination namespace and protocol.

The writer supervisor renews the lease itself. Standbys cannot renew it for the writer.
Renewal and watchdog maintenance cannot queue behind SQL probes, promotion, rewind, or handlers.
Local process control remains usable when PostgreSQL's SQL endpoint is frozen.

Containers start through the supervisor. Docker restart policies, Kubernetes reconciliation,
and host service startup must not start a writable PostgreSQL outside it. A watchdog facility, when used,
is supplied by the host/VM. Its concrete pause/reset behaviour is qualified before deployment;
the takeover algorithm contains no Docker, Kubernetes, or hypervisor shutdown API.

## 3. Coordinator Port and Consul Adapter

The supervisor depends on the coordinator port, not on Consul.
[System design §5.10](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md#510-coordination-port-and-adapters)
defines the port: its neutral terms, its seven operations, the obligations every adapter must
meet, and the single contract suite every adapter must pass. This section defines what
`PgPrimaryElector` does above the port and how the Consul adapter implements it.

### 3.1 The elector above the port

`PgPrimaryElector` is coordinator-neutral. It owns everything that is true for any coordinator:

- It validates intent before sending it: known fields, a member writer, a known phase, a UUID
  operation, valid confirmed and pending policies, and a pending revision above the confirmed one.
- It keeps the local view of ownership: the held control record and a freshness deadline derived
  from the last successful renewal. A value mutation does not extend that deadline.
- It retires itself permanently on any failed or changed observation. Reconciliation uses a new
  instance and fresh observations.
- It rejects a reply that arrives after retirement or after the freshness deadline. A late reply
  cannot grant ownership, reopen a grant, or feed a watchdog.
- It allows one ownership-sensitive operation at a time.
- Only the node-local lease holder renews. Closing the elector preserves the lease and the
  control history. Generic cleanup, an exception handler, or an exit hook never releases.
  Besides a planned switchover, the one path that releases is the supervisor's planned stop
  (`PgFailoverMonitor.stopAndRelease`, OD-15): it releases only after every local stop step,
  including the confirmed PostgreSQL stop, has succeeded.

The elector imports no coordinator product type and makes no product API call.

### 3.2 Use of the port during a transition

- On takeover, read the retained record, then acquire after release with withdrawn intent.
  Preserve confirmed and pending policy and the previous writer. An existing owner or a changed
  revision rejects the acquisition.
- Do not deliberately expire or destroy a lease to make an unreachable node fail over early.
  Expiry is safe only under the local exclusion contract in §4.1.
- Release voluntarily only after confirmed local writer stop and effect reconciliation.
- Lease expiry can be later than the configured TTL. A timeout is not proof of acquisition and
  does not establish a recovery-time upper bound.
- Missing history after a prior deployment requires stopped reconciliation. Restoration uses a
  new incarnation after excluding every old writer.

### 3.3 Consul adapter

`ConsulLeaseCoordinator` implements the port against the Consul HTTP API.

| Port element | Consul implementation |
|---|---|
| Deployment | A three-server quorum across separate failure domains |
| Lease | A session created with an explicit TTL, `Behavior=release`, `LockDelay=0s`, and empty node and service checks. The adapter reads the session back and rejects any setting that differs, and any check that could invalidate it early |
| Lease holder, generation, revision | Session ID, `LockIndex`, `ModifyIndex` |
| Acquire initial | One transaction: `check-not-exists`, `lock` with the new session, `get` |
| Acquire after release | One transaction: `check-index` on the revision read, `lock` with the new session, `get` |
| Read | KV read with `?consistent`. A response without a known leader, or filtered by ACLs, is a failure |
| Renew | Session renew, then a consistent read that must show the same holder, generation, revision, and intent |
| Update | One transaction: `check-session`, `check-index`, `lock` with the same session, `get`. A same-session `lock` preserves `LockIndex` |
| Release | One transaction: `check-session`, `check-index`, `unlock`, `get` |
| Access control | ACL tokens scoped to the control key and the node's own sessions. ACLs restrict clients; they do not impose lock ownership on otherwise authorised writes |
| Transport | HTTPS. Loopback HTTP is accepted for local fixtures only |
| Member positions (`ConsulMemberPositions`) | KV key `peegeeq/pg/<clusterId>/<incarnation>/members/<nodeId>`, value `{"timeline": n, "lsn": "X/Y"}`, written with `PUT ?acquire=<member session>`; the write fails unless Consul answers `true`. The member session belongs to the adapter instance: on the node's own Consul node, TTL equal to the lease TTL, `Behavior=delete`, `LockDelay=0s`, no checks, read back and validated after creation. `publish` renews it, or creates it when it has none or the renewal finds it gone. Read is a recursive list of the members prefix. A response that ACLs filtered (`X-Consul-Results-Filtered-By-ACLs`), a malformed value, a key of a node outside the membership, or a record that no session holds fails the read. One adapter per member: a second adapter for the same member cannot acquire the key while the first one's session lives |
| Cluster settings (`ConsulClusterConfiguration`) | KV key `peegeeq/pg/<clusterId>/<incarnation>/config`, value `{"leaseTtlMillis": n, "loopIntervalMillis": n, "requestTimeoutMillis": n, "stopTimeoutMillis": n}`, revision `ModifyIndex`, held by no session. Read with `?consistent`; a refused request, a response without a known leader, or one filtered by ACLs fails. Create writes with `?cas=0`, update with `?cas=<revision>`; a reply other than `true` fails, and the written record is read back and must hold the settings written, with a later revision on an update. A lease TTL that is not whole seconds between 10 and 86 400 is refused before sending and fails a read |
| Cluster settings access control | Every supervisor's token reads the key; the token of bootstrap and of the operator's edit writes it |
| Cluster parameters (`ConsulClusterConfiguration`) | KV key `peegeeq/pg/<clusterId>/<incarnation>/postgresql`, value `{"parameters": {"<name>": "<value>", ...}}` with every value a string, revision `ModifyIndex`, held by no session. Read, create, and update follow the cluster settings row: `?consistent`, `?cas=0`, `?cas=<revision>`, a reply other than `true` fails, and the record is read back and must hold the parameters written, with a later revision on an update. A stored value with a denied name, a name that is not lower case, a value that is not a string, or any other field fails the read |
| Cluster parameters access control | Every supervisor's token reads the key; only the operator's tuning token writes it. A token that writes only the settings key can neither read nor write the parameters key, and a token that writes only the parameters key cannot write the settings key (checked on Consul 1.22.1) |
| Member position access control | Each node's token may write its own member key, read the members prefix, and write sessions on its own Consul node (`session "<node>" { policy = "write" }`). It holds no `list` rule on the prefix: on Consul 1.22.1 a `list` rule lets a recursive read return every value |

The adapter validates the range Consul accepts for a session TTL and sends the TTL explicitly.
It does not copy Patroni's Consul TTL conversion. Node deregistration and session destruction
by other parties are prevented by ACL, because either would end a lease early.

[Consul sessions](https://developer.hashicorp.com/consul/docs/automate/session)
defines advisory ownership, release behaviour, early invalidation paths, and TTL semantics.
[Consul transactions](https://developer.hashicorp.com/consul/api-docs/txn)
defines conditional operations. Neither API directly stops PostgreSQL.

### 3.4 Other coordinators

| Option | Contract |
|---|---|
| Qraft adapter | Implements the same port against Qraft as an external service, in its own module. Qraft must provide conditional create, conditional update and release by lease holder and revision, a TTL lease with renewal, linearizable reads, and a generation and revision on every record |
| Managed profile C | An external cluster manager supplies equivalent writer exclusion, synchronous durability, a stable endpoint, and client status |
| Manual profile B | Uses the selected coordinator. Manual initiation does not remove the writer lease |

An adapter is selectable only after it passes the coordinator contract suite against its real
service. The suite covers concurrent acquisition, obsolete owners, minority partitions, expiry,
lost and late replies, restart, restore, namespace isolation, and unauthorised calls.

## 4. Node-Control Provider Contract

The section anchor is retained for existing document links. The implementation is now the
node-local supervisor. There is no independent central provider service.

| Local operation | Preconditions | Required result |
|---|---|---|
| Prepare local generation | This node owns the live lease; matching withdrawn intent | Close loaded/previous grants; reconcile this node's in-flight effects. No remote node installation barrier. |
| Bootstrap initial primary | Authenticated provisioning; initial lease; watchdog mode satisfied; withdrawn intent/pending revision 1 | Start only this provisioned primary with admission closed. Observe local start and retain immutable evidence. |
| Revoke writer | Local policy transition or ownership loss | Block new application work on every local route. Observe quiescence. On ownership loss stop PostgreSQL within the exclusion budget. |
| Self-demote | Ownership rejected or renewal budget exhausted | Stop local PostgreSQL using process control. Keep an active watchdog armed until exclusion is confirmed. Do not depend on SQL responsiveness. |
| Inspect local action | Matching receipt identity | Pending/completed/rejected/unknown result and observed local effect. Never fabricate success. |
| Promote local standby | Safe ownership handover; this node's live lease; watchdog mode satisfied; covered target; withdrawn intent | Serialise with local stop/start and ownership-loss handling. Observe role and replay. Admission remains closed. |
| Install policy | Current ownership and pending intent; writes quiescent; authenticated peers validated | Apply and observe the effective quoted policy. Uncertain result keeps admission closed. |
| Prepare writer | Current ownership; writable role; confirmed policy; watchdog mode satisfied | Create matching `PREPARED` local grant; no application traffic yet. |
| Activate writer | Matching `SERVING` intent and prepared grant; fresh lease/watchdog/role/coverage | Open exactly that grant. Loss of ownership/revocation defeats delayed activation. |
| Start/admit standby | Closed writer admission; rewind/rebuild and standby configuration validated | Start in recovery; validate identity/timeline/WAL. Never start writable from an old data directory by default. For `max_connections`, `max_worker_processes`, `max_wal_senders`, `max_prepared_transactions`, and `max_locks_per_transaction`, a value in the control file higher than the files' value is passed on the command line, because a standby started with less than the writer's value aborts recovery (implementation plan §9.35, contract 5); the crash recovery before a rewind does the same. |
| Reload configuration | Running server; no configuration file error that makes PostgreSQL reject a whole file | Reload and confirm by the configuration load time. An invalid value of a known parameter fails the reload after PostgreSQL applied the other changes. No lease and no receipt; allowed under quarantine. |
| Restart | Running server, no quarantine; on the writer, its own fresh lease; a reload without error; the request's conditions met (a parameter pending a restart, the node's role, a version below a bound) | The supervisor's own stop and guarded start, never `pg_ctl restart`, under a receipt keyed by the request's own operation. A writer that served with the open grant of exactly the current record is admitted again with a grant of the same mode and revision; a failed start demotes it. Confirmed by a later postmaster start time. An unmet condition restarts nothing. |
| Scheduled restart | A due time and a restart request; running server, no quarantine | One schedule per node, held in node-local storage with the postmaster start time when scheduled. When due it runs as a restart and is removed whatever the outcome; a postmaster that started since cancels it. |

Receipts use generation/operation/action/target identity and immutable parameters. Reuse with
changed parameters is rejected. A lost effect reply requires local observation, not an
unguarded duplicate action. A client timeout does not cancel an accepted PostgreSQL effect.

### 4.1 Lease and Watchdog Boundary

Before writable start or promotion, apply the configured watchdog mode
([system design §5.4](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md#54-supervisor-configuration-and-timing)).
In `required` mode a missing device, an unsafe actual timeout, an activation failure, or lost
protection prevents writer admission. In `automatic` mode those conditions are reported and the
supervisor continues under lease and local-demotion checks. In `off` mode no watchdog is used.
Watchdog health is a live observation; a stored grant does not prove it.

Ownership-loss shutdown must exclude local PostgreSQL before the earliest next-owner
acquisition. Use the lease and local-stop timing rule in system design §5.4. With an active
watchdog, keep it armed throughout promotion, start, and uncertain stop. Do not disable or feed
it after ownership loss merely to keep the host alive.

Local shutdown covers a supervisor that is running and scheduled. It does not cover a dead or
starved supervisor or a paused VM. An active, qualified watchdog covers those cases. Without
one, the deployment makes no old-writer exclusion claim for them
([system design §5.5](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md#55-fencing-local-self-demotion-and-watchdog)).

The admission gate closes new SQL/LISTEN routes and confirms quiescence during policy changes.
It is not the takeover fence. Buffered or already executing transactions require actual writer
exclusion before another node can take over. Stale HAProxy observations cannot bypass that boundary.

Whole-VM pause/resume is a separate qualification case. A watchdog running only inside the
paused guest is not assumed to exclude stale execution before resume. The host/VM facility must
prove that property. Container pause and supervisor death are tested against the independent
watchdog, not against a substitute timer.

[Patroni watchdog support](https://patroni.readthedocs.io/en/latest/watchdog.html)
is the reference control model. The safety contract, not a product name, determines acceptance.

### 4.2 Interruption and Reconciliation

| Interrupted point | Required action |
|---|---|
| Acquisition or renewal response lost | Establish current ownership within the safe budget. No grant opening or stale keepalive from a late response. |
| Promotion/start in flight when lease is lost | Close admission, cancel unstarted work, stop any resulting local writer, and retain any active watchdog protection. |
| Stop response lost | Observe local process state. Do not voluntarily release until exclusion is confirmed. Survivors can use qualified expiry independently. |
| Policy or publication reply lost | Keep admission closed, read intent and inspect the same local action. |
| Activation reply lost | Observe matching grant plus live lease/watchdog/role/coverage. Receipt loss is not permission for another writer. |
| Supervisor restarts | Load local evidence with grants closed. Establish fresh ownership and safety; otherwise stop/reconcile and re-join as standby. |
| Former host returns after takeover | Exclude writer startup and stale effects. Rewind/rebuild before standby operation. |

## 5. State Machine and Recovery

| Stage | Action |
|---|---|
| Existing writer | Renew own lease. On renewal failure close admission and self-demote. An active watchdog protects a stalled supervisor. |
| Surviving nodes | Observe suspicion; only covered standbys can attempt safe lease handover. |
| `WITHDRAWN` | Winner acquires ownership, preserves history, persists operation, applies its watchdog mode, and reconciles local effects. |
| `FENCING` | Establish qualified old-ownership exclusion. No failed-host reply or all-node generation barrier. |
| `PROMOTING` | Promote local running standby; establish surviving synchronous coverage; confirm policy and prepare local grant. |
| `SERVING` | Publish intent, then activate exact matching local grant. |
| Re-join | Former node returns closed; rewind/rebuild and validate standby; restore policy coverage separately. |

Manual B requires an authenticated request naming the target. The target owns the lease;
an operator or remote monitor does not renew on its behalf. Planned switchover confirms old
local stop before voluntary release. Unplanned takeover uses qualified expiry.

A healthy writer retaining ownership is not replaced because an application or observer cannot
reach it. Sidecar death alone does not transfer ownership. Writer-supervisor death is different:
an active watchdog excludes orphan PostgreSQL before another owner can take over. Without one,
that case has no independent exclusion.

A coordinator outage denies unverified eligibility. A writer unable to renew self-demotes.
No surviving node promotes without quorum acquisition. The initial implementation does not
enable the optional Patroni DCS failsafe extension.
[Patroni failsafe mode](https://patroni.readthedocs.io/en/latest/dcs_failsafe_mode.html)

### 5.1 First-Start Bootstrap

Follow [system design §5.11](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md#511-first-start-bootstrap).
Only authenticated verified provisioning permits initial intent without confirmed policy.
Use the port's initial acquisition for both modes. B also requires the operator
request. Empty state after a prior deployment is not provisioning evidence.

Confirm provisioned nodes cannot independently start writable. Acquire the initial writer's
lease, apply its watchdog mode, and start with closed admission. Validate standbys and fresh WAL,
install/confirm initial policy, prepare, publish, and activate. All-node provisioning evidence
is a first-start requirement; it is not an unreachable-host takeover barrier.

## 6. Durability and Re-Join

The Patroni control approach does not replace PeeGeeQ's durability policy.
[System design §5.8](PEEGEEQ_PG_CONNECTION_MANAGEMENT_HAPROXY.md#58-durability-and-uncertain-writes)
requires both named physical standbys initially:
`ANY 2 ("pg-node-2", "pg-node-3")`, with required commits using `synchronous_commit=on`.
After node 2 promotion, node 3 must provide `ANY 1 ("pg-node-3")` coverage before writes resume.

The production manager's owned commit enforcement is built. `PgConnectionManager` sets
`synchronous_commit=on` for the transaction at the commit boundary of every manager-owned
transaction; `PgConnectionManagerDurabilityIntegrationTest` covers it. Raw test SQL does not
qualify that path. No automatic asynchronous downgrade or
automatic transaction retry is permitted. Unknown commit acknowledgement remains unknown.

A rebuilt former writer remains excluded until a withdrawn, quiescent policy cutover validates
it and restores the two-peer policy. Pending membership grants no promotion eligibility.
A two-node pair cannot resume required writes after promotion until a standby is restored.

The local supervisor keeps former-writer startup closed. Rewind requires checksums or
`wal_log_hints=on`, `full_page_writes=on`, and usable WAL. Failure requires rebuild.
Validate identity, recovery mode, timeline, and observed replay before standby admission.
Rewind and rebuild are automatic (`PgFailoverMonitor.rejoin`, implementation plan §9.32): the
member stays quarantined throughout; it rewinds against the writer, and removes its data
directory and takes a new base backup only when the rewind does not produce a caught-up standby.
Before any removal the writer must hold the lease, be writable, share the member's system
identifier, and hold the member's usable slot. A different system identifier, or an unreadable
data directory outside an interrupted re-join, is left for the operator.
[PostgreSQL rewind](https://www.postgresql.org/docs/current/app-pgrewind.html)

## 7. Configuration and Time Budgets

Use the single configuration contract in system design §5.4. No second setting family. The cluster PostgreSQL
parameters (§1.1) are PostgreSQL's own settings, not supervisor settings; system design §1.1 and §5.4 name them.
Every observation, lease request, local action, and cleanup result is bounded and observed.

The 45-second objective is an application-recovery measurement target. Lease expiry may be
delayed. Promotion, surviving-peer attachment, proxy selection, pool recovery, and required
LISTEN catch-up each contribute. No default timeout or documentation revision proves the target.

## 8. Acceptance and Dependency Failures

Use real PostgreSQL, the real coordinator quorum, HAProxy, and local supervisor effects. Where a
watchdog is claimed, use actual watchdog enforcement. Container process tests do not qualify host/VM pause semantics.

The system design defines S1 to S59. S59 is the coordinator adapter contract suite. Required added evidence includes supervisor death with
PostgreSQL still running, container pause, whole-VM pause/resume, renewal/keepalive races,
unexpected early session invalidation, route-only failure, and takeover without any remote
control connection to the old host. Continuously attempt uniquely identified writes on old and
new routes. Reject overlap and verify acknowledged data, not only post-failover connectivity.

Inject failed, thrown, null/malformed, timed-out, lost-reply, and stale-completion results for
every called dependency before implementation. Include unsafe/missing watchdog activation,
uncertain local stop, in-flight promotion after lease loss, closed grants after restart,
manual requests, quorum outage, namespaces, bootstrap, policy cutover, and former-writer re-join.

Observe real postconditions with deadlines. Assert authority, watchdog, process state, role,
identity, durability, and application outcomes separately. Teardown failure fails the test.
Qualify each claimed Linux/VM, Docker, and Kubernetes operating environment before production
support is reported. Platform selection is not a prerequisite for the common design.
