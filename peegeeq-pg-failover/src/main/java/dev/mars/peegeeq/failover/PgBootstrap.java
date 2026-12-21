package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.util.Objects;

/**
 * First-start bootstrap of the initial writer, up to a guarded primary start with application
 * admission closed. The request file is the provisioning evidence. The order is: verify the
 * request; refuse a node with a stored grant or quarantine; refuse when a control record exists;
 * write the cluster settings from this node's deployment timing, or accept equal ones (plan §9.34);
 * create the withdrawn initial intent through the conditional initial acquisition; start the
 * renewal loop; record the bootstrap receipt with the request as its immutable parameters; start
 * PostgreSQL through the monitor.
 *
 * <p>{@link #start} ends there. Policy installation, policy confirmation, and writer activation
 * are {@link #serve}. Bootstrap completion is derived from the confirmed policy, the serving
 * intent and the open grant. The bootstrap receipt has no result. The runtime inspects peers
 * before either first startup or explicit recovery of an interrupted first policy confirmation or publication.
 */
public final class PgBootstrap {
    public static final String BOOTSTRAP = "bootstrap";
    private static final Logger logger = LoggerFactory.getLogger(PgBootstrap.class);
    private final Vertx vertx;
    private final PgNodeConfig config;
    private final PgPrimaryElector elector;
    private final PgClusterConfiguration settings;
    private final PgLocalStateStore store;
    private final PgFailoverMonitor monitor;
    private final PgRenewalLoop loop;
    private final PgPolicyCutover cutover;

    public PgBootstrap(Vertx vertx, PgNodeConfig config, PgPrimaryElector elector, PgClusterConfiguration settings,
                       PgLocalStateStore store, PgFailoverMonitor monitor, PgRenewalLoop loop) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.config = Objects.requireNonNull(config, "config");
        this.elector = Objects.requireNonNull(elector, "elector");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.store = Objects.requireNonNull(store, "store");
        this.monitor = Objects.requireNonNull(monitor, "monitor");
        this.loop = Objects.requireNonNull(loop, "loop");
        cutover = new PgPolicyCutover(elector, monitor);
    }

    /**
     * Bootstraps this node as the initial writer and returns the held control record. A refusal
     * changes nothing. A failure after the initial intent exists stops the renewal loop; the
     * record remains as history, so a later rerun is refused.
     */
    public Future<PgControlRecord> start(Path requestFile) {
        return PgBootstrapRequest.load(vertx, requestFile, config)
            .compose(request -> requireNoLocalHistory().map(request))
            .compose(request -> requireNoControlRecord(request).map(request))
            .compose(request -> requireClusterSettings().map(request))
            .compose(request -> elector.createInitialIntent(request.initialIntent())
                .compose(held -> startUnderOwnership(request, held)))
            // andThen, not onFailure: the caller sees the failure only after it is logged.
            .andThen(outcome -> {
                if (outcome.succeeded()) return;
                Throwable failure = outcome.cause();
                if (failure instanceof PgBootstrapException) {
                    logger.error("Bootstrap refused on node {}", config.nodeId(), failure);
                } else {
                    logger.error("Bootstrap failed on node {}", config.nodeId(), failure);
                }
            });
    }

    /** Reacquire only after a confirmed stop before activation of the original policy. */
    Future<PgControlRecord> resume(Path requestFile, PgControlRecord observed, PgFailoverMode mode) {
        return PgBootstrapRequest.load(vertx, requestFile, config).compose(request -> {
            var recovery = new PgBootstrapRecovery(request, observed, mode);
            return settings.read().compose(found -> {
                if (!recovery.matches(config, found)) throw new PgOperatorServer.Conflict();
                return store.matchesBootstrapHistory(recovery);
            }).compose(matches -> {
                if (!matches) throw new PgOperatorServer.Conflict();
                return elector.resumeInitialIntent(recovery);
            }).compose(held -> startUnderOwnership(request, held));
        });
    }

    /**
     * Completes first-start bootstrap on the writer that {@link #start} left running with admission
     * closed and withdrawn intent. In order: ensure a replication slot for every other member, install the
     * pending policy, confirm revision 1 by moving the pending policy into the control record's confirmed
     * policy, prepare the grant for that
     * revision, publish {@code SERVING} intent, and activate the matching grant. Returns the serving
     * record. A failure at any step stops the sequence; admission stays closed and the control
     * record stays as the failed step left it. The caller keeps the renewal loop running and the
     * standbys started. There is no bootstrap ready flag: the result is the confirmed policy, the
     * serving intent, and the open grant.
     */
    public Future<PgControlRecord> serve(PgControlRecord held, PgFailoverMode mode) {
        Objects.requireNonNull(held, "held");
        Objects.requireNonNull(mode, "mode");
        return reportAdmission(cutover.serve(held, mode));
    }

    Future<PgControlRecord> resumeConfirmed(PgControlRecord held, PgFailoverMode mode) {
        return reportAdmission(cutover.resumeConfirmed(held, mode));
    }

    String stopReason() {
        return switch (cutover.failure()) {
            case PUBLICATION -> PgSupervisorLoop.PUBLICATION_FAILURE;
            case COVERAGE -> PgSupervisorLoop.COVERAGE_FAILURE;
            case OTHER -> PgSupervisorLoop.FAILURE_REASON;
        };
    }

    private Future<PgControlRecord> reportAdmission(Future<PgControlRecord> admission) {
        return admission.andThen(outcome -> {
            if (outcome.failed()) {
                logger.error("Bootstrap admission failed on node {}", config.nodeId(), outcome.cause());
            }
        });
    }

    private Future<PgControlRecord> startUnderOwnership(PgBootstrapRequest request, PgControlRecord held) {
        // Renewal starts first, so the start effect cannot delay it.
        return loop.start()
            .compose(ignored -> store.begin(held.generation(), request.operationId(), BOOTSTRAP, config.nodeId(),
                request.toJson()))
            .compose(receipt -> monitor.startPrimary(held))
            .transform(started -> {
                if (started.succeeded()) return Future.succeededFuture(held);
                Throwable cause = started.cause();
                return loop.stop().transform(stopped -> {
                    if (stopped.failed()) cause.addSuppressed(stopped.cause());
                    return Future.<PgControlRecord>failedFuture(cause);
                });
            });
    }

    private Future<Void> requireNoLocalHistory() {
        return store.quarantine().compose(quarantine -> {
            if (quarantine.isPresent()) {
                throw new PgBootstrapException("The node is quarantined: " + quarantine.orElseThrow().reason());
            }
            return store.grant();
        }).map(grant -> {
            if (grant.isPresent()) {
                throw new PgBootstrapException("The node has a stored writer grant, so it has admitted a writer before");
            }
            return null;
        });
    }

    /**
     * Writes this node's deployment timing as the incarnation's first cluster settings record (plan §9.34, contract 5). An
     * existing record with equal settings is accepted, as a rerun after an interruption finds it; one with other settings
     * refuses the bootstrap, because the incarnation is not new.
     */
    private Future<Void> requireClusterSettings() {
        PgClusterSettings own = config.clusterSettings();
        return settings.read().compose(found -> {
            if (found.isEmpty()) return settings.create(own).<Void>mapEmpty();
            PgClusterSettings stored = found.orElseThrow().settings();
            if (!own.equals(stored)) {
                throw new PgBootstrapException("Cluster settings of this incarnation already exist with other values ("
                    + stored + "); the incarnation is not new");
            }
            return Future.<Void>succeededFuture();
        });
    }

    private Future<Void> requireNoControlRecord(PgBootstrapRequest request) {
        return elector.read().map(found -> {
            if (found.isEmpty()) return null;
            PgControlRecord existing = found.orElseThrow();
            if (request.operationId().equals(existing.intent().getString("operationId"))) {
                throw new PgBootstrapException("Bootstrap operation " + request.operationId()
                    + " was interrupted after its initial intent was created; reconcile it before resuming");
            }
            throw new PgBootstrapException("A control record already exists for this cluster incarnation");
        });
    }
}
