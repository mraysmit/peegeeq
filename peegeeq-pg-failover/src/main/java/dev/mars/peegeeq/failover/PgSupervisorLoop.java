package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.api.lifecycle.CloseSteps;
import io.vertx.core.Future;
import io.vertx.core.Timer;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Supervises one explicit takeover until the writer stops. The caller owns the settings port,
 * local store and monitor controls. Each attempt owns its lease adapter and uses a single
 * settings snapshot for acquisition, renewal and supervision. A takeover that resumes on its own
 * node finds PostgreSQL stopped and starts it in recovery first, once no other node can acquire the lease.
 */
public final class PgSupervisorLoop {
    static final String FAILURE_REASON = "Supervisor failed";
    static final String PUBLICATION_FAILURE = "Bootstrap publication failed";
    static final String COVERAGE_FAILURE = "Bootstrap coverage failed before activation";
    private static final Logger logger = LoggerFactory.getLogger(PgSupervisorLoop.class);
    private final Vertx vertx;
    private final PgNodeConfig config;
    private final PgPrimaryElector elector;
    private final PgFailoverMonitor monitor;
    private final PgRenewalLoop renewal;
    private final PgFailoverMode mode;
    private volatile PgControlRecord serving;
    private Future<PgControlRecord> restoring;
    private boolean restarting;
    private final Future<PgControlRecord> completion;
    private boolean stopping;
    private Timer waiting;

    public static Future<PgSupervisorLoop> takeOver(Vertx vertx, PgNodeConfig deployment,
            PgClusterConfiguration settings, Function<PgNodeConfig, PgLeaseCoordinator> leases,
            PgLocalStateStore store, PgFailoverMonitor.Builder controls, PgControlRecord observed, PgFailoverMode mode) {
        return takeOver(vertx, deployment, settings, leases, store, controls, observed, mode, mode);
    }

    /** An operator can resume an interrupted takeover without changing the deployment's writer profile. */
    static Future<PgSupervisorLoop> takeOver(Vertx vertx, PgNodeConfig deployment,
            PgClusterConfiguration settings, Function<PgNodeConfig, PgLeaseCoordinator> leases,
            PgLocalStateStore store, PgFailoverMonitor.Builder controls, PgControlRecord observed,
            PgFailoverMode acquisitionMode, PgFailoverMode deploymentMode) {
        return effectiveConfig(deployment, settings).compose(config ->
            Future.succeededFuture().map(ignored -> new PgPrimaryElector(config,
                    Objects.requireNonNull(leases.apply(config), "lease coordinator")))
                .compose(elector -> {
                    Future<PgSupervisorLoop> attempt = Future.succeededFuture()
                        .map(ignored -> controls.config(config).elector(elector).store(store).build())
                        .compose(monitor -> start(vertx, config, elector, monitor, store, observed,
                            acquisitionMode, deploymentMode),
                            PgSupervisorLoop::constructionFailed);
                    return attempt.compose(Future::succeededFuture, failure ->
                        closeAfter(Future.failedFuture(failure), elector));
                }, PgSupervisorLoop::constructionFailed))
            .andThen(outcome -> {
                if (outcome.failed()) logger.error("Supervisor takeover failed on node {}", deployment.nodeId(),
                    outcome.cause());
            });
    }

    static Future<PgSupervisorLoop> bootstrap(Vertx vertx, PgNodeConfig config, PgClusterConfiguration settings,
            PgLeaseCoordinator coordinator, PgLocalStateStore store, PgFailoverMonitor.Builder controls,
            java.nio.file.Path request, PgFailoverMode mode, PgControlRecord observed) {
        var elector = new PgPrimaryElector(config, coordinator);
        var attempt = Future.succeededFuture().map(ignored -> controls.config(config).elector(elector)
            .store(store).build()).compose(monitor -> {
                var renewal = new PgRenewalLoop(vertx, config, elector, monitor);
                var bootstrap = new PgBootstrap(vertx, config, elector, settings, store, monitor, renewal);
                var ownership = observed == null ? bootstrap.start(request) : bootstrap.resume(request, observed, mode);
                boolean confirmed = observed != null && observed.intent().containsKey("durabilityPolicy");
                return ownership.compose(held -> (confirmed
                    ? bootstrap.resumeConfirmed(held, mode) : bootstrap.serve(held, mode))
                    .map(record -> new PgSupervisorLoop(vertx, config, elector, monitor, renewal, record, mode))
                    .compose(Future::succeededFuture, failure -> stopRenewal(renewal).transform(ended -> {
                        if (ended.failed()) {
                            if (failure != ended.cause()) failure.addSuppressed(ended.cause());
                            return Future.failedFuture(failure);
                        }
                        return demoteAfterFailure(monitor, held, failure, bootstrap.stopReason());
                    })));
            });
        return attempt.compose(Future::succeededFuture, failure -> closeAfter(Future.failedFuture(failure), elector));
    }

    private static Future<PgNodeConfig> effectiveConfig(PgNodeConfig deployment, PgClusterConfiguration settings) {
        return Future.succeededFuture().compose(ignored -> Objects.requireNonNull(settings.read(), "settings read"))
            .timeout(deployment.requestTimeout().toMillis(), TimeUnit.MILLISECONDS)
            .map(found -> found.map(record -> deployment.withClusterSettings(record.settings())).orElse(deployment))
            .compose(Future::succeededFuture, failure -> Future.failedFuture(
                failure instanceof PgClusterConfigurationException ? failure
                    : new PgClusterConfigurationException("Could not load supervisor settings", failure)));
    }

    private static Future<PgSupervisorLoop> constructionFailed(Throwable failure) {
        return Future.failedFuture(new PgLeaseProtocolException("Could not construct the supervisor", failure));
    }

    private static Future<PgSupervisorLoop> start(Vertx vertx, PgNodeConfig config, PgPrimaryElector elector,
            PgFailoverMonitor monitor, PgLocalStateStore store, PgControlRecord observed,
            PgFailoverMode acquisitionMode, PgFailoverMode deploymentMode) {
        var renewal = new PgRenewalLoop(vertx, config, elector, monitor);
        var takeover = new PgTakeover(config, elector, store, monitor);
        return takeover.acquire(observed, acquisitionMode).compose(held -> renewal.start().compose(started ->
            (takeover.resumes(observed) ? monitor.startStandby() : Future.<Void>succeededFuture())
                .compose(ignored -> monitor.promoteStandby(held))
                .compose(ignored -> takeover.cutover(held, deploymentMode))
                .map(record -> new PgSupervisorLoop(vertx, config, elector, monitor, renewal, record, deploymentMode))
                .compose(Future::succeededFuture, failure -> stopRenewal(renewal).transform(ended -> {
                    // A failed renewal already demoted the node. Preserve the original stop receipt.
                    if (ended.failed()) {
                        if (failure != ended.cause()) failure.addSuppressed(ended.cause());
                        return Future.failedFuture(failure);
                    }
                    return demoteAfterFailure(monitor, held, failure);
                })), failure -> demoteAfterFailure(monitor, held, failure)));
    }

    private PgSupervisorLoop(Vertx vertx, PgNodeConfig config, PgPrimaryElector elector,
                             PgFailoverMonitor monitor, PgRenewalLoop renewal, PgControlRecord serving,
                             PgFailoverMode mode) {
        this.vertx = vertx;
        this.config = config;
        this.elector = elector;
        this.monitor = monitor;
        this.renewal = renewal;
        this.serving = serving;
        this.mode = mode;
        renewal.completion().onFailure(ignored -> requestStop());
        Future<PgControlRecord> shutdown = AsyncLoop.repeatWhile(this::round)
            .transform(ended -> finish(ended.cause()));
        completion = closeAfter(shutdown, elector).andThen(outcome -> {
            if (outcome.failed()) logger.error("Supervisor ended on node {}", config.nodeId(), outcome.cause());
        });
    }

    private static <T> Future<T> demoteAfterFailure(PgFailoverMonitor monitor, PgControlRecord held, Throwable cause) {
        return demoteAfterFailure(monitor, held, cause, FAILURE_REASON);
    }

    private static <T> Future<T> demoteAfterFailure(PgFailoverMonitor monitor, PgControlRecord held, Throwable cause,
                                                     String reason) {
        return monitor.demote(held, reason).transform(stopped -> {
            if (stopped.failed() && stopped.cause() != cause) cause.addSuppressed(stopped.cause());
            return Future.failedFuture(cause);
        });
    }

    private static <T> Future<T> closeAfter(Future<T> work, PgPrimaryElector elector) {
        return CloseSteps.after(work, logger).then("lease coordinator", elector::close)
            .result().map(ignored -> work.result());
    }

    private static Future<Void> stopRenewal(PgRenewalLoop renewal) {
        // A completed renewal loop can report a successful stop after an earlier lease loss.
        return renewal.stop().compose(ignored -> renewal.completion());
    }

    /** Verify an unanswered bootstrap command without attempting any writer transition. */
    Future<Void> verifyBootstrap(PgControlRecord observed, PgLocalStateStore store, java.nio.file.Path request) {
        if (!servesOriginalWriter(observed)) return Future.failedFuture(new PgOperatorServer.Conflict());
        return PgBootstrapRequest.load(vertx, request, config).compose(loaded -> {
            var evidence = new PgBootstrapRecovery(loaded, observed, mode);
            if (!evidence.matchesServing(config)) throw new PgOperatorServer.Conflict();
            return store.matchesBootstrapHistory(evidence);
        }).compose(matches -> {
            if (!matches || !servesOriginalWriter(observed)) throw new PgOperatorServer.Conflict();
            return monitor.confirmServingCoverage(observed);
        }).map(ignored -> {
            if (!servesOriginalWriter(observed)) throw new PgOperatorServer.Conflict();
            return null;
        });
    }

    private synchronized boolean servesOriginalWriter(PgControlRecord observed) {
        return !stopping && restoring == null && serving.equals(observed) && elector.holds(observed)
            && !observed.intent().containsKey("previousWriterNodeId");
    }

    synchronized Future<PgControlRecord> restore(PgLocalStateStore store) {
        if (stopping || restarting || restoring != null || !elector.holds(serving)) {
            return Future.failedFuture(new PgOperatorServer.Conflict());
        }
        var change = new PgTakeover(config, elector, store, monitor)
            .restoreAfterRejoin(serving, mode);
        restoring = change;
        return change.andThen(result -> {
            synchronized (this) {
                if (result.succeeded()) serving = result.result();
                else if (!elector.holds(serving)) requestStop();
                restoring = null;
            }
        });
    }

    synchronized Future<PgParametersApplied> apply(PgClusterParameters parameters) {
        if (stopping || !elector.holds(serving)) return Future.failedFuture(new PgOperatorServer.Conflict());
        return monitor.applyParameters(parameters);
    }

    /** The latest serving record. This snapshot does not establish current ownership. */
    public PgControlRecord serving() {
        return serving;
    }

    synchronized boolean ownsServing(PgControlRecord observed) {
        return !stopping && !restarting && restoring == null && serving.equals(observed)
            && !renewal.completion().isComplete() && elector.holds(observed);
    }

    public synchronized Future<Void> scheduleRestart(PgRestartRequest request, Instant due) {
        if (stopping || !elector.holds(serving)) {
            var refusal = new PgLeaseProtocolException("Scheduling a restart requires a serving writer");
            logger.error("Restart refused on node {}", config.nodeId(), refusal);
            return Future.failedFuture(refusal);
        }
        return monitor.scheduleRestart(request, due);
    }

    /** Waits for an active restart before stopping PostgreSQL and releasing the lease. */
    public Future<PgControlRecord> stop() {
        requestStop();
        return completion;
    }

    /** Reports the released record or the failure that ended supervision, after closing the adapter. */
    public Future<PgControlRecord> completion() {
        return completion;
    }

    private synchronized void requestStop() {
        stopping = true;
        if (waiting != null) waiting.cancel();
    }

    private synchronized Future<Boolean> round() {
        if (stopping) return Future.succeededFuture(false);
        waiting = vertx.timer(config.loopInterval().toMillis());
        return waiting.transform(tick -> {
            synchronized (this) {
                waiting = null;
                if (stopping) return Future.succeededFuture(false);
                if (tick.failed()) return Future.failedFuture(tick.cause());
                if (restoring != null) return Future.succeededFuture(true);
                restarting = true;
            }
            return monitor.runScheduledRestart(serving, Instant.now()).andThen(ignored -> {
                synchronized (this) {
                    restarting = false;
                }
            }).map(true);
        });
    }

    private synchronized Future<PgControlRecord> finish(Throwable failure) {
        requestStop();
        if (restoring != null) {
            return restoring.transform(result -> {
                if (failure != null && result.failed() && result.cause() != failure) {
                    failure.addSuppressed(result.cause());
                }
                return finishStop(failure != null ? failure : result.cause());
            });
        }
        return finishStop(failure);
    }

    private Future<PgControlRecord> finishStop(Throwable failure) {
        return stopRenewal(renewal).transform(renewed -> {
            if (renewed.failed()) {
                if (failure != null && failure != renewed.cause()) renewed.cause().addSuppressed(failure);
                return Future.failedFuture(renewed.cause());
            }
            if (failure == null && elector.holds(serving)) {
                return monitor.stopAndRelease(serving, "Supervisor stopped");
            }
            Throwable cause = failure != null ? failure : new PgLeaseProtocolException("Writer ownership expired");
            return demoteAfterFailure(monitor, serving, cause);
        });
    }
}
