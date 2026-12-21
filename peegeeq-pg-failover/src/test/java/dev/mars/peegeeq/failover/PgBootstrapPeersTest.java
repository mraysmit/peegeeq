package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgBootstrapPeersTest {
    private static final PgNodeConfig CONFIG = PgNodeConfig.defaults("orders", "first", "a", List.of("a", "b", "c"));

    private JsonObject evidence() {
        return new JsonObject().put("nodeId", "b").put("clusterId", "orders").put("incarnation", "first")
            .put("memberNodeIds", new JsonArray(List.of("b", "a", "c"))).put("state", "stopped")
            .put("hasLocalHistory", false).putNull("grant").putNull("quarantine").putNull("scheduledRestart");
    }

    @Test void stoppedAndRunningStandbyAreAccepted() {
        PgBootstrapPeers.requireSafe(CONFIG, "b", evidence());
        PgBootstrapPeers.requireSafe(CONFIG, "b", evidence().put("state", "running").put("postgresRole", "standby"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"nodeId", "clusterId", "incarnation", "memberNodeIds", "state", "grant",
        "quarantine", "scheduledRestart", "hasLocalHistory"})
    void partialStatusIsNotEvidence(String field) {
        var value = evidence();
        value.remove(field);
        assertThrows(PgOperatorServer.Conflict.class, () -> PgBootstrapPeers.requireSafe(CONFIG, "b", value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"nodeId", "clusterId", "incarnation", "state", "grant", "quarantine",
        "scheduledRestart", "hasLocalHistory", "memberNodeIds", "postgresRole"})
    void invalidOrConflictingEvidenceIsRefused(String field) {
        var value = evidence().put(field, "wrong");
        assertThrows(PgOperatorServer.Conflict.class, () -> PgBootstrapPeers.requireSafe(CONFIG, "b", value));
    }

    @Test void roleHistoryAndMembershipMustBeUnambiguous() {
        for (JsonObject node : List.of(evidence().put("state", "running"),
                evidence().put("state", "running").put("postgresRole", "primary"),
                evidence().put("grant", new JsonObject().put("state", "CLOSED")),
                evidence().put("hasLocalHistory", true),
                evidence().put("memberNodeIds", new JsonArray(List.of("a", "b", "b"))),
                evidence().put("memberNodeIds", new JsonArray(List.of("a", "b", "c", "c"))))) {
            assertThrows(PgOperatorServer.Conflict.class, () -> PgBootstrapPeers.requireSafe(CONFIG, "b", node));
        }
    }

    @Test void missingPeerCannotBeSkipped(Vertx vertx, VertxTestContext context) {
        PgBootstrapPeers.verify(vertx, CONFIG, Map.of())
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgOperatorServer.Conflict.class, failure);
                context.completeNow();
            })));
    }

    @ParameterizedTest
    @ValueSource(strings = {"grant.json.tmp", "quarantine.json", "scheduled-restart.json.tmp", "receipts"})
    void localHistoryIncludesInterruptedWrites(String name, @TempDir Path directory, Vertx vertx,
                                               VertxTestContext context) {
        PgLocalStateStore.open(vertx, directory, "a").compose(store -> store.hasLocalHistory().compose(found -> {
            assertFalse(found);
            return vertx.fileSystem().createFile(directory.resolve(name).toString());
        }).compose(ignored -> store.hasLocalHistory())).onSuccess(found -> context.verify(() -> {
            assertTrue(found);
            context.completeNow();
        })).onFailure(context::failNow);
    }
}
