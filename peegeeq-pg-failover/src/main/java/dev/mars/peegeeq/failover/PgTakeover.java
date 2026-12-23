package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Takeover steps of the new writer: acquiring the lease after the former one expired or was released
 * (plan §9.29), the policy cutover after promotion (plan §9.23) and restoring coverage after a re-join
 * (plan §9.40). Every failure and refusal is logged
 * once at ERROR and returned.
 */
public final class PgTakeover {
    private static final Logger logger = LoggerFactory.getLogger(PgTakeover.class);
    private final PgNodeConfig config;
    private final PgPrimaryElector elector;
    private final PgLocalStateStore store;
    private final PgFailoverMonitor monitor;

    public PgTakeover(PgNodeConfig config, PgPrimaryElector elector, PgLocalStateStore store,
                      PgFailoverMonitor monitor) {
        this.config = Objects.requireNonNull(config, "config");
        this.elector = Objects.requireNonNull(elector, "elector");
        this.store = Objects.requireNonNull(store, "store");
        this.monitor = Objects.requireNonNull(monitor, "monitor");
    }

    /**
     * Takes over the observed control record after the former writer's lease expired or was released (plan §9.29).
     * The intent names this node as writer and the observed writer as previous writer, has a new operation, is
     * withdrawn, and carries the confirmed and pending policies unchanged. Returns the acquired record. The caller
     * starts its renewal loop directly afterwards, before promotion.
     *
     * <p>A record that already names this node as writer is this node's own takeover, which was interrupted or whose
     * writer was stopped. An operator resumes it here ({@link #resumes}): the operation, the previous writer and the
     * policies stay the same in a new generation. No other node has acquired the lease since, because the acquisition
     * is conditional on the observed revision, so this node still holds every acknowledged commit. Automatic mode does
     * not resume a takeover.
     *
     * <p>Refused before any coordinator write, so the elector stays available for a later attempt: a record that
     * still has a lease holder; a confirmed policy that does not name this node, or that names the recorded writer,
     * because only that writer can finish its takeover; a confirmed policy that leaves no other standby to cover the
     * new writer ({@link PgLeaseProtocolException}); quarantine ({@link PgLocalStateException}); in
     * {@code AUTOMATIC} mode, a candidacy that is not preferred ({@link PgLeaseProtocolException}). A manual takeover
     * names its target and is not ranked. The successor never waits for a reply from the former writer: its exclusion
     * is the former writer's own supervisor's demotion before the lease can expire.
     */
    public Future<PgControlRecord> acquire(PgControlRecord observed, PgFailoverMode mode) {
        return Future.<Void>succeededFuture()
            .compose(ignored -> {
                Objects.requireNonNull(observed, "observed");
                Objects.requireNonNull(mode, "mode");
                requireTakeoverCandidate(observed, mode);
                return requireNoQuarantine();
            })
            .compose(ignored -> monitor.requireAcknowledgedHistory(observed.intent().getJsonObject("durabilityPolicy")))
            .compose(ignored -> mode == PgFailoverMode.AUTOMATIC ? requirePreferred(observed)
                : Future.<Void>succeededFuture())
            .compose(ignored -> elector.acquireAfterRelease(observed, takeoverIntent(observed)))
            // andThen, not onFailure: the caller sees the failure only after it is logged.
            .andThen(outcome -> {
                if (outcome.failed()) {
                    logger.error("Takeover acquisition failed on node {}", config.nodeId(), outcome.cause());
                }
            });
    }

    /** Whether the record names this node as writer, so that an acquisition continues this node's own takeover. */
    boolean resumes(PgControlRecord observed) {
        return config.nodeId().equals(observed.intent().getString("writerNodeId"));
    }

    private void requireTakeoverCandidate(PgControlRecord observed, PgFailoverMode mode) {
        JsonObject intent = observed.intent();
        JsonObject confirmed = intent.getJsonObject("durabilityPolicy");
        String writer = intent.getString("writerNodeId");
        if (observed.leaseHolder() != null) {
            throw new PgLeaseProtocolException("The control record is still owned; a takeover waits until the former "
                + "lease expires or is released");
        }
        if (confirmed == null) {
            throw new PgLeaseProtocolException("A takeover requires a confirmed durability policy");
        }
        if (!config.tagsOf(config.nodeId()).eligibleForTakeover()) {
            throw new PgLeaseProtocolException("This node is tagged nofailover or nosync; it is never a takeover target");
        }
        if (resumes(observed)) {
            if (mode == PgFailoverMode.AUTOMATIC) {
                throw new PgLeaseProtocolException("The control record names this node as writer; an operator resumes "
                    + "its takeover");
            }
            if (!intent.containsKey("previousWriterNodeId")) {
                throw new PgLeaseProtocolException("This node became the writer by bootstrap; there is no takeover to "
                    + "resume");
            }
        } else if (!names(confirmed, config.nodeId())) {
            throw new PgLeaseProtocolException("A takeover requires a confirmed durability policy that names this node");
        } else if (names(confirmed, writer)) {
            throw new PgLeaseProtocolException("The takeover by " + writer + " is not finished, and no standby could "
                + "cover this node; resume the takeover on " + writer);
        }
        if (remaining(PgDurabilityPolicy.fromJson(confirmed)).isEmpty()) {
            throw new PgLeaseProtocolException("The confirmed durability policy leaves no standby to cover "
                + config.nodeId() + " as writer; restore a standby first");
        }
    }

    private static boolean names(JsonObject policy, String nodeId) {
        return policy.getJsonArray("requiredStandbyNodeIds").contains(nodeId);
    }

    /** The standbys of the policy that can cover this node as writer. A member tagged nosync never can (plan §9.31). */
    private List<String> remaining(PgDurabilityPolicy confirmed) {
        return confirmed.requiredStandbyNodeIds().stream()
            .filter(standby -> !standby.equals(config.nodeId()) && !config.tagsOf(standby).noSync()).toList();
    }

    /** In automatic mode only a preferred candidate acquires (plan §9.28, P7d). */
    private Future<Void> requirePreferred(PgControlRecord observed) {
        return monitor.takeoverCandidacy(observed).map(candidacy -> {
            if (!candidacy.preferred()) {
                throw new PgLeaseProtocolException("This node is not a preferred takeover candidate: "
                    + candidacy.reason());
            }
            return null;
        });
    }

    /** Withdrawn intent for this node, with the observed writer as previous writer and both policies carried. */
    private JsonObject takeoverIntent(PgControlRecord observed) {
        JsonObject history = observed.intent();
        if (resumes(observed)) return history.put("phase", "WITHDRAWN");
        JsonObject intent = new JsonObject().put("writerNodeId", config.nodeId()).put("phase", "WITHDRAWN")
            .put("operationId", UUID.randomUUID().toString())
            .put("previousWriterNodeId", history.getString("writerNodeId"))
            .put("durabilityPolicy", history.getJsonObject("durabilityPolicy"));
        if (history.containsKey("pendingDurabilityPolicy")) {
            intent.put("pendingDurabilityPolicy", history.getJsonObject("pendingDurabilityPolicy"));
        }
        return intent;
    }

    /**
     * Cuts the durability policy over to the standbys that remain after this node's promotion, and
     * serves. The record is the takeover record that {@link PgFailoverMonitor#promoteStandby} accepted,
     * or that record with the pending policy this method wrote. Returns the serving record.
     *
     * <p>Refused before any effect: no fresh ownership of exactly {@code held}, a phase other than
     * {@code WITHDRAWN}, no previous writer or this node as previous writer, or a confirmed policy whose
     * commits this node does not hold ({@link PgLeaseProtocolException}); no completed
     * {@value PgFailoverMonitor#CHECKPOINT_AFTER_PROMOTE} receipt of this operation
     * ({@link PgPromotionException}); quarantine ({@link PgLocalStateException}); no standby left in
     * the confirmed set once this node is removed ({@link PgDurabilityException}).
     *
     * <p>The next policy is the confirmed set without this node, at one more than the larger of the
     * confirmed revision and any carried pending revision. A carried pending policy with that set is
     * used unchanged; otherwise the pending policy is written first, with the phase still withdrawn.
     * The serving sequence then installs, confirms, prepares, publishes, and activates (plan §9.23).
     */
    public Future<PgControlRecord> cutover(PgControlRecord held, PgFailoverMode mode) {
        return Future.<Void>succeededFuture()
            .compose(ignored -> {
                Objects.requireNonNull(held, "held");
                Objects.requireNonNull(mode, "mode");
                requireTakeoverRecord(held);
                return monitor.requireAcknowledgedHistory(held.intent().getJsonObject("durabilityPolicy"));
            })
            .compose(ignored -> requirePromotionCompleted(held))
            .compose(ignored -> requireNoQuarantine())
            .compose(ignored -> withNextPolicyPending(held))
            .compose(pending -> PgPolicyCutover.serve(elector, monitor, pending, mode))
            // andThen, not onFailure: the caller sees the failure only after it is logged.
            .andThen(outcome -> {
                if (outcome.failed()) {
                    logger.error("Takeover cutover failed on node {}", config.nodeId(), outcome.cause());
                }
            });
    }

    private void requireTakeoverRecord(PgControlRecord held) {
        JsonObject intent = held.intent();
        JsonObject confirmed = intent.getJsonObject("durabilityPolicy");
        String previous = intent.getString("previousWriterNodeId");
        if (!elector.holds(held) || !"WITHDRAWN".equals(intent.getString("phase"))
                || previous == null || previous.equals(config.nodeId()) || confirmed == null) {
            throw new PgLeaseProtocolException("The policy cutover requires fresh ownership of a withdrawn takeover "
                + "record that has a confirmed durability policy");
        }
    }

    /** The promotion sequence of this operation completed on this node, including its checkpoint. */
    private Future<Void> requirePromotionCompleted(PgControlRecord held) {
        String operation = held.intent().getString("operationId");
        return store.receipt(held.generation(), operation, PgFailoverMonitor.CHECKPOINT_AFTER_PROMOTE, config.nodeId())
            .map(receipt -> {
                if (receipt.filter(found -> found.result() == PgActionResult.COMPLETED).isEmpty()) {
                    throw new PgPromotionException("Operation " + operation + " has not completed its promotion on "
                        + "this node; its policy cannot be cut over");
                }
                return null;
            });
    }

    private Future<Void> requireNoQuarantine() {
        return store.quarantine().map(quarantine -> {
            if (quarantine.isPresent()) {
                throw new PgLocalStateException("Node is quarantined: " + quarantine.orElseThrow().reason());
            }
            return null;
        });
    }

    /** Returns the record with the next policy pending, writing it only when the record does not already hold it. */
    private Future<PgControlRecord> withNextPolicyPending(PgControlRecord held) {
        JsonObject intent = held.intent();
        PgDurabilityPolicy confirmed = PgDurabilityPolicy.fromJson(intent.getJsonObject("durabilityPolicy"));
        List<String> remaining = remaining(confirmed);
        if (remaining.isEmpty()) {
            throw new PgDurabilityException("No standby of the confirmed policy remains after the promotion of "
                + config.nodeId() + "; committed-write admission stays closed until a standby is restored");
        }
        JsonObject carried = intent.getJsonObject("pendingDurabilityPolicy");
        long highest = confirmed.revision();
        if (carried != null) {
            PgDurabilityPolicy pending = PgDurabilityPolicy.fromJson(carried);
            if (Set.copyOf(pending.requiredStandbyNodeIds()).equals(Set.copyOf(remaining))) {
                return Future.succeededFuture(held);
            }
            highest = Math.max(highest, pending.revision());
        }
        PgDurabilityPolicy next = new PgDurabilityPolicy(highest + 1, remaining);
        return elector.update(held, intent.put("pendingDurabilityPolicy", next.toJson()));
    }

    /**
     * Restores synchronous coverage of the former writer after it returns as a standby. Its own
     * supervisor runs {@link PgFailoverMonitor#rejoin}. This writer keeps the lease and every
     * confirmed standby. A retry with the matching withdrawn record repeats the live checks
     * under the same operation and revision. Returns the serving record.
     */
    public Future<PgControlRecord> restoreAfterRejoin(PgControlRecord held, PgFailoverMode mode) {
        return Future.<Void>succeededFuture().compose(ignored -> {
            Objects.requireNonNull(held, "held");
            Objects.requireNonNull(mode, "mode");
            PgDurabilityPolicy next = rejoinPolicy(held);
            return requireNoQuarantine().compose(clear -> withdrawAndRevoke(held, next));
        }).compose(pending -> PgPolicyCutover.serve(elector, monitor, pending, mode))
            .andThen(outcome -> {
                if (outcome.failed()) {
                    logger.error("Re-join cutover failed on node {}", config.nodeId(), outcome.cause());
                }
            });
    }

    private PgDurabilityPolicy rejoinPolicy(PgControlRecord held) {
        JsonObject intent = held.intent();
        String former = intent.getString("previousWriterNodeId");
        String phase = intent.getString("phase");
        if (!elector.holds(held) || !config.nodeId().equals(intent.getString("writerNodeId"))
                || former == null || former.equals(config.nodeId()) || !intent.containsKey("durabilityPolicy")
                || !("SERVING".equals(phase) || "WITHDRAWN".equals(phase))) {
            throw new PgLeaseProtocolException("Re-join requires fresh ownership and a distinct former writer");
        }
        PgDurabilityPolicy confirmed = PgDurabilityPolicy.fromJson(intent.getJsonObject("durabilityPolicy"));
        List<String> covered = confirmed.requiredStandbyNodeIds();
        if (covered.contains(config.nodeId()) || covered.contains(former)) {
            throw new PgLeaseProtocolException("The confirmed policy must exclude the writer and the returning node");
        }
        List<String> peers = config.memberNodeIds().stream()
            .filter(node -> node.equals(former) || covered.contains(node)).toList();
        if (peers.size() != covered.size() + 1 || peers.stream().anyMatch(node -> config.tagsOf(node).noSync())) {
            throw new PgDurabilityException("Re-join requires the former writer and all covered standbys to allow sync");
        }
        var next = new PgDurabilityPolicy(Math.incrementExact(confirmed.revision()), peers);
        if ("WITHDRAWN".equals(phase) && !next.toJson().equals(intent.getJsonObject("pendingDurabilityPolicy"))) {
            throw new PgLeaseProtocolException("The withdrawn policy does not match the requested re-join");
        }
        return next;
    }

    /** An uncertain withdrawal or an unconfirmed close cannot leave the previously admitted writer running. */
    private Future<PgControlRecord> withdrawAndRevoke(PgControlRecord held, PgDurabilityPolicy next) {
        Future<PgControlRecord> withdrawal = "SERVING".equals(held.intent().getString("phase"))
            ? elector.withdrawForRejoin(held, next) : Future.succeededFuture(held);
        return withdrawal.transform(written -> {
            if (written.failed()) return stopAfterFailure(held, written.cause());
            PgControlRecord pending = written.result();
            return monitor.revokeWriter("Restoring synchronous coverage after re-join").transform(closed ->
                closed.succeeded() ? Future.succeededFuture(pending) : stopAfterFailure(pending, closed.cause()));
        });
    }

    private Future<PgControlRecord> stopAfterFailure(PgControlRecord held, Throwable failure) {
        return monitor.demote(held, "Re-join withdrawal failed").transform(stopped -> {
            if (stopped.failed()) failure.addSuppressed(stopped.cause());
            return Future.failedFuture(failure);
        });
    }
}
