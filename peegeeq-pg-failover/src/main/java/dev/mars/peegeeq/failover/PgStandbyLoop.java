package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.async.AsyncLoop;
import io.vertx.core.Future;
import io.vertx.core.Timer;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Duration;
import java.util.Objects;

/** Polls a started standby. Decisions are derived from a validated control record on every pass. */
final class PgStandbyLoop {
    enum Action { WAIT, PUBLISH, TAKEOVER, FOLLOW }
    @FunctionalInterface interface Step { Future<Void> run(); }

    private static final Logger logger = LoggerFactory.getLogger(PgStandbyLoop.class);
    private final Vertx vertx;
    private final Duration interval;
    private final Step step;
    private final Future<Void> completion;
    private boolean stopping;
    private Timer waiting;

    PgStandbyLoop(Vertx vertx, Duration interval, Step step) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.interval = Objects.requireNonNull(interval, "interval");
        this.step = Objects.requireNonNull(step, "step");
        completion = AsyncLoop.repeatWhile(this::round)
            .andThen(result -> {
                if (result.failed()) logger.error("Standby supervision ended", result.cause());
            });
    }

    synchronized Future<Void> stop() {
        stopping = true;
        if (waiting != null) waiting.cancel();
        return completion;
    }

    private synchronized Future<Boolean> round() {
        if (stopping) return Future.succeededFuture(false);
        waiting = vertx.timer(interval.toMillis());
        return waiting.transform(tick -> {
            synchronized (this) {
                waiting = null;
                if (stopping) return Future.succeededFuture(false);
            }
            if (tick.failed()) return Future.failedFuture(tick.cause());
            return Future.succeededFuture().compose(ignored -> Objects.requireNonNull(step.run(), "standby step"))
                .transform(outcome -> {
                    synchronized (this) {
                        if (stopping && outcome.failed()) return Future.failedFuture(outcome.cause());
                        if (outcome.failed()) logger.warn("Standby operation failed. Rechecking control", outcome.cause());
                        return Future.succeededFuture(!stopping);
                    }
                });
        });
    }

    /**
     * Whether a stopped member can start again as a standby under this record: the policy requires it as a standby. A
     * former writer has to re-join instead; no policy names it before that, because a policy never names its own writer.
     */
    static boolean canReturn(PgNodeConfig config, PgControlRecord record) {
        var intent = record.intent();
        // Before the first policy is confirmed, the pending one names the standbys that provisioning created.
        var policy = intent.getJsonObject(intent.containsKey("durabilityPolicy") ? "durabilityPolicy"
            : "pendingDurabilityPolicy");
        return !config.nodeId().equals(intent.getString("writerNodeId"))
            && PgDurabilityPolicy.fromJson(policy).requiredStandbyNodeIds().contains(config.nodeId());
    }

    static Action action(PgNodeConfig config, PgControlRecord record) {
        var intent = record.intent();
        String local = config.nodeId();
        String writer = intent.getString("writerNodeId");
        if (local.equals(writer) || !intent.containsKey("durabilityPolicy")) return Action.WAIT;
        var covered = PgDurabilityPolicy.fromJson(intent.getJsonObject("durabilityPolicy")).requiredStandbyNodeIds();
        if (!covered.contains(local)) return Action.WAIT;
        if ("SERVING".equals(intent.getString("phase"))) {
            if (record.leaseHolder() != null) return Action.PUBLISH;
            return config.tagsOf(local).eligibleForTakeover()
                && covered.stream().anyMatch(peer -> !local.equals(peer) && !config.tagsOf(peer).noSync())
                ? Action.TAKEOVER : Action.WAIT;
        }
        String previous = intent.getString("previousWriterNodeId");
        if (record.leaseHolder() == null || !"WITHDRAWN".equals(intent.getString("phase"))
                || previous == null || previous.equals(local) || previous.equals(writer) || !covered.contains(writer)
                || !intent.containsKey("pendingDurabilityPolicy")) return Action.WAIT;
        var next = PgDurabilityPolicy.fromJson(intent.getJsonObject("pendingDurabilityPolicy"));
        return next.requiredStandbyNodeIds().contains(local) ? Action.FOLLOW : Action.WAIT;
    }
}
