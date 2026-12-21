package dev.mars.peegeeq.failover;

import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Evidence for verifying a live bootstrap or recovering an initial writer stopped before admission. */
record PgBootstrapRecovery(PgBootstrapRequest request, PgControlRecord observed, PgFailoverMode mode) {
    boolean confirmed() {
        return observed.intent().containsKey("durabilityPolicy");
    }

    JsonObject withdrawnIntent() {
        var intent = request.initialIntent();
        if (confirmed()) intent.put("durabilityPolicy", intent.remove("pendingDurabilityPolicy"));
        return intent;
    }

    boolean matchesControl(PgNodeConfig config) {
        var withdrawn = withdrawnIntent();
        return observed.leaseHolder() == null && config.controlName().equals(observed.controlName())
            && config.nodeId().equals(request.initialWriterNodeId())
            && (withdrawn.equals(observed.intent())
                || confirmed() && withdrawn.put("phase", "SERVING").equals(observed.intent()));
    }

    boolean matchesServing(PgNodeConfig config) {
        return observed.leaseHolder() != null && config.controlName().equals(observed.controlName())
            && config.nodeId().equals(request.initialWriterNodeId()) && confirmed()
            && withdrawnIntent().put("phase", "SERVING").equals(observed.intent());
    }

    boolean matches(PgNodeConfig config, Optional<PgClusterSettingsRecord> settings) {
        return matchesControl(config)
            && settings.filter(record -> config.clusterSettings().equals(record.settings())).isPresent();
    }

    boolean matchesGrant(PgWriterGrant grant) {
        return confirmed() && grant.equals(new PgWriterGrant(mode, observed.generation(), request.operationId(),
            1, request.initialWriterNodeId(), observed.leaseHolder() == null ? PgGrantState.CLOSED : PgGrantState.OPEN));
    }

    boolean matchesReceipt(PgActionReceipt expected, PgActionReceipt actual, boolean hasGrant) {
        if (!PgFailoverMonitor.STOP_WRITER.equals(expected.action())) return expected.equals(actual);
        boolean latest = expected.generation() == observed.generation();
        if (expected.equals(actual)) return !latest || !hasGrant;
        if (!confirmed() || !hasGrant) return false;
        if (stop(expected.generation(), PgSupervisorLoop.PUBLICATION_FAILURE).equals(actual)) return true;
        return (!latest || "SERVING".equals(observed.intent().getString("phase")))
            && stop(expected.generation(), PgSupervisorLoop.COVERAGE_FAILURE).equals(actual);
    }

    private PgActionReceipt stop(long generation, String reason) {
        return new PgActionReceipt(generation, request.operationId(), PgFailoverMonitor.STOP_WRITER,
            request.initialWriterNodeId(), new JsonObject().put("reason", reason),
            PgActionResult.COMPLETED, new JsonObject().put("processState", PgProcessState.STOPPED.name()));
    }

    List<PgActionReceipt> expected(long generation) {
        String operation = request.operationId();
        String node = request.initialWriterNodeId();
        var receipts = new ArrayList<>(List.of(
            new PgActionReceipt(generation, operation, PgBootstrap.BOOTSTRAP, node, request.toJson(),
                PgActionResult.PENDING, new JsonObject()),
            new PgActionReceipt(generation, operation, PgFailoverMonitor.START_PRIMARY, node, new JsonObject(),
                PgActionResult.COMPLETED, new JsonObject().put("processState", PgProcessState.RUNNING.name())),
            new PgActionReceipt(generation, operation, PgFailoverMonitor.INSTALL_POLICY, node,
                request.initialIntent().getJsonObject("pendingDurabilityPolicy"), PgActionResult.COMPLETED,
                new JsonObject())));
        if (observed.leaseHolder() == null || generation != observed.generation()) {
            receipts.add(stop(generation, PgSupervisorLoop.FAILURE_REASON));
        }
        return receipts;
    }
}
