package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** A fresh read of the running supervisor, its local PostgreSQL and the coordinator. */
record PgWriterObservation(PgNodeConfig config, PgFailoverMode mode, PgCommandRunner runner,
                           List<String> prefix, PgDurabilityControl durability,
                           PgLocalStateStore store, PgPrimaryElector observer) {
    private static final String SQL = """
        select json_build_object('id', current_setting('peegeeq.node_id', true),
            'writable', not pg_is_in_recovery() and not current_setting('transaction_read_only')::boolean,
            'boundary', case when not pg_is_in_recovery() then pg_current_wal_flush_lsn()::text end,
            'policy', current_setting('synchronous_standby_names'))
        """;

    Future<JsonObject> read(PgControlRecord held, Predicate<PgControlRecord> owns) {
        return Future.succeededFuture().compose(ignored -> {
            var intent = held.intent();
            if (!config.controlName().equals(held.controlName()) || held.leaseHolder() == null
                    || !"SERVING".equals(intent.getValue("phase"))
                    || !config.nodeId().equals(intent.getValue("writerNodeId")) || !owns.test(held)) {
                throw new PgOperatorServer.Conflict();
            }
            var policy = PgDurabilityPolicy.fromJson(intent.getJsonObject("durabilityPolicy"));
            var expected = new PgWriterGrant(mode, held.generation(), intent.getString("operationId"),
                policy.revision(), config.nodeId(), PgGrantState.OPEN);
            var command = new ArrayList<>(prefix);
            command.addAll(List.of("psql", "-X", "-tA", "-v", "ON_ERROR_STOP=1", "-c", SQL));
            return runner.run(command, config.requestTimeout()).compose(result -> {
                if (result.exitCode() != 0) throw new PgOperatorServer.Conflict();
                var sql = new JsonObject(result.output().strip());
                if (!config.nodeId().equals(sql.getValue("id")) || !Boolean.TRUE.equals(sql.getValue("writable"))
                        || !policy.synchronousStandbyNames().equals(sql.getValue("policy"))) {
                    throw new PgOperatorServer.Conflict();
                }
                var boundary = PgLsn.parse(sql.getString("boundary"));
                return durability.peers().map(peers -> {
                    policy.requireCoveredAt(boundary, peers);
                    return peers;
                });
            }).compose(peers -> {
                if (peers.stream().anyMatch(peer -> policy.requiredStandbyNodeIds().contains(peer.applicationName())
                        && !"quorum".equals(peer.syncState()))) throw new PgOperatorServer.Conflict();
                return store.quarantine();
            }).compose(quarantine -> {
                if (quarantine.isPresent()) throw new PgOperatorServer.Conflict();
                return store.grant();
            }).compose(grant -> {
                if (!expected.equals(grant.orElseThrow())) throw new PgOperatorServer.Conflict();
                return observer.read();
            }).map(current -> {
                if (!held.equals(current.orElseThrow()) || !owns.test(held)) throw new PgOperatorServer.Conflict();
                return new JsonObject().put("profile", mode == PgFailoverMode.AUTOMATIC ? "A" : "B")
                    .put("clusterId", config.clusterId()).put("incarnation", config.incarnation())
                    .put("nodeId", config.nodeId()).put("generation", new JsonObject()
                        .put("controlName", held.controlName()).put("generation", held.generation())
                        .put("leaseHolder", held.leaseHolder()))
                    .put("operationId", expected.operationId()).put("policyRevision", policy.revision());
            });
        }).timeout(config.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
    }
}
