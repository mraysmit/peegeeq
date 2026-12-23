package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.mars.peegeeq.failover.PgStandbyLoop.Action.*;
import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgStandbyLoopTest {
    private final PgNodeConfig config = PgNodeConfig.defaults("test", "inc", "b", List.of("a", "b", "c"));
    private final JsonObject serving = new JsonObject().put("operationId", UUID.randomUUID().toString())
        .put("writerNodeId", "a").put("phase", "SERVING")
        .put("durabilityPolicy", new PgDurabilityPolicy(1, List.of("b", "c")).toJson());

    private PgControlRecord record(JsonObject intent, boolean owned) {
        return new PgControlRecord(config.controlName(), 1L, 1L, owned ? "session" : null, intent);
    }

    @Test void aServingOwnerAllowsPublicationOnly() {
        assertEquals(PUBLISH, PgStandbyLoop.action(config, record(serving, true)));
    }

    @Test void releasedServingHistoryAllowsAnEligibleCoveredStandby() {
        assertEquals(TAKEOVER, PgStandbyLoop.action(config, record(serving, false)));
    }

    @Test void tagsCanPreventPromotion() {
        for (var tags : List.of(new PgMemberTags(true, false, false, null),
                new PgMemberTags(false, true, false, null))) {
            assertEquals(WAIT, PgStandbyLoop.action(config.withMemberTags(Map.of("b", tags)), record(serving, false)));
        }
    }

    @Test void uncoveredMembersAndTheFormerWriterCannotAcquire() {
        assertEquals(WAIT, PgStandbyLoop.action(config, record(serving.copy().put("writerNodeId", "b"), false)));
        assertEquals(WAIT, PgStandbyLoop.action(config, record(serving.copy().put("durabilityPolicy",
            new PgDurabilityPolicy(1, List.of("c")).toJson()), false)));
    }

    @Test void aPairCannotRestoreCoverageOnItsOwn() {
        assertEquals(WAIT, PgStandbyLoop.action(config, record(serving.copy().put("durabilityPolicy",
            new PgDurabilityPolicy(1, List.of("b")).toJson()), false)));
    }

    @Test void followRequiresAnOwnedPendingCutoverToACoveredSuccessor() {
        var next = serving.copy().put("writerNodeId", "c").put("previousWriterNodeId", "a")
            .put("phase", "WITHDRAWN").put("pendingDurabilityPolicy", new PgDurabilityPolicy(2, List.of("b")).toJson());
        assertEquals(FOLLOW, PgStandbyLoop.action(config, record(next, true)));
        assertEquals(WAIT, PgStandbyLoop.action(config, record(next, false)));
        assertEquals(WAIT, PgStandbyLoop.action(config, record(next.copy().put("writerNodeId", "b"), true)));
        assertEquals(WAIT, PgStandbyLoop.action(config, record(next.copy().put("previousWriterNodeId", "b"), true)));
        next.remove("pendingDurabilityPolicy");
        assertEquals(WAIT, PgStandbyLoop.action(config, record(next, true)));
    }

    @Test void aStandbyThatThePolicyRequiresCanReturnWhetherOrNotTheLeaseIsOwned() {
        assertTrue(PgStandbyLoop.canReturn(config, record(serving, true)));
        assertTrue(PgStandbyLoop.canReturn(config, record(serving, false)));
        // Another standby's takeover is not cut over yet: the confirmed policy names the new writer and this standby.
        var unfinished = serving.copy().put("writerNodeId", "c").put("previousWriterNodeId", "a")
            .put("phase", "WITHDRAWN");
        assertTrue(PgStandbyLoop.canReturn(config, record(unfinished, false)));
    }

    @Test void aWriterAndANodeOutsideThePolicyCannotReturnAsAStandby() {
        var policy = new PgDurabilityPolicy(2, List.of("c")).toJson();
        assertFalse(PgStandbyLoop.canReturn(config, record(serving.copy().put("durabilityPolicy", policy), true)));
        // This node's own takeover is not cut over: the confirmed policy still names it.
        assertFalse(PgStandbyLoop.canReturn(config, record(serving.copy().put("writerNodeId", "b"), false)));
    }

    @Test void beforeTheFirstConfirmationThePendingPolicyNamesTheStandbys() {
        var bootstrap = serving.copy().put("phase", "WITHDRAWN");
        bootstrap.put("pendingDurabilityPolicy", bootstrap.remove("durabilityPolicy"));
        assertTrue(PgStandbyLoop.canReturn(config, record(bootstrap, true)));
        // Once a policy is confirmed, a pending one does not count.
        var restoring = serving.copy().put("durabilityPolicy", new PgDurabilityPolicy(2, List.of("c")).toJson())
            .put("pendingDurabilityPolicy", new PgDurabilityPolicy(3, List.of("b", "c")).toJson());
        assertFalse(PgStandbyLoop.canReturn(config, record(restoring, true)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"throw", "failed", "null"})
    void aFailedObservationRetriesAndStopWaitsForTheActiveOne(String mode, Vertx vertx, VertxTestContext context) {
        var entered = Promise.<Void>promise();
        var pending = Promise.<Void>promise();
        var calls = new AtomicInteger();
        var loop = new PgStandbyLoop(vertx, Duration.ofMillis(5), () -> {
            if (calls.incrementAndGet() == 1) {
                if (mode.equals("throw")) throw new IllegalStateException("rejected");
                if (mode.equals("null")) return null;
                return Future.failedFuture("no observation");
            }
            entered.tryComplete();
            return pending.future();
        });
        entered.future().compose(ignored -> {
            var stopped = loop.stop();
            assertFalse(stopped.isComplete());
            pending.complete();
            return stopped;
        }).compose(ignored -> loop.stop()).onSuccess(ignored -> context.verify(() -> {
            assertEquals(2, calls.intValue());
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void stoppingDuringTheWaitCancelsTheNextObservation(Vertx vertx, VertxTestContext context) {
        var calls = new AtomicInteger();
        var loop = new PgStandbyLoop(vertx, Duration.ofHours(1), () -> {
            calls.incrementAndGet();
            return Future.succeededFuture();
        });
        loop.stop().onSuccess(ignored -> context.verify(() -> {
            assertEquals(0, calls.intValue());
            context.completeNow();
        })).onFailure(context::failNow);
    }
}
