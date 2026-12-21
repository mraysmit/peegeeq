package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import static org.junit.jupiter.api.Assertions.*;

/** Settings failures must prevent even the construction of a lease adapter. */
@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgSupervisorLoopTest {
    private final PgNodeConfig deployment = new PgNodeConfig("supervisor", "inc-1", "pg-node-2",
        List.of("pg-node-1", "pg-node-2", "pg-node-3"), Duration.ofSeconds(30), Duration.ofSeconds(1),
        Duration.ofMillis(250), Duration.ofSeconds(6), PgWatchdogMode.REQUIRED);
    @TempDir Path directory;
    private PgLocalStateStore store;
    private Vertx vertx;

    @BeforeEach void setUp(Vertx vertx, VertxTestContext context) {
        this.vertx = vertx;
        PgLocalStateStore.open(vertx, directory, deployment.nodeId()).onSuccess(opened -> {
            store = opened;
            context.completeNow();
        }).onFailure(context::failNow);
    }

    @ParameterizedTest
    @ValueSource(strings = {"throw", "failed", "noFuture", "noResult", "timeout", "watchdog"})
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgClusterConfigurationException.class)
    void settingsFailurePreventsAcquisition(String fault, VertxTestContext context) {
        PgSupervisorLoop.takeOver(vertx, deployment, new Settings(fault), config -> {
            throw new AssertionError("A lease adapter was constructed after a settings failure");
        }, store, PgFailoverMonitor.builder(), released(), PgFailoverMode.MANUAL)
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgClusterConfigurationException.class, failure);
                switch (fault) {
                    case "timeout" -> assertInstanceOf(TimeoutException.class, failure.getCause());
                    case "watchdog" -> assertInstanceOf(IllegalArgumentException.class, failure.getCause());
                    case "throw", "failed" -> assertInstanceOf(IllegalStateException.class, failure.getCause());
                    default -> assertInstanceOf(NullPointerException.class, failure.getCause());
                }
                context.completeNow();
            })));
    }

    @ParameterizedTest
    @ValueSource(strings = {"throw", "null"})
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void aRejectedOrMissingAdapterFailsTheAttempt(String fault, VertxTestContext context) {
        PgSupervisorLoop.takeOver(vertx, deployment, new Settings("absent"), config -> {
            assertEquals(deployment, config);
            if ("throw".equals(fault)) throw new IllegalArgumentException("Invalid lease endpoint");
            return null;
        }, store, PgFailoverMonitor.builder(), released(), PgFailoverMode.MANUAL)
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgLeaseProtocolException.class, failure);
                if ("throw".equals(fault)) assertInstanceOf(IllegalArgumentException.class, failure.getCause());
                else assertInstanceOf(NullPointerException.class, failure.getCause());
                context.completeNow();
            })));
    }

    @ParameterizedTest
    @ValueSource(strings = {"throw", "failed", "noFuture"})
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Close step 'lease coordinator' failed",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = RuntimeException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void closingAFailedAttemptPreservesBothFailures(String fault, VertxTestContext context) {
        var adapter = new CloseFailure(fault);
        PgSupervisorLoop.takeOver(vertx, deployment, new Settings("absent"), config -> adapter,
            store, PgFailoverMonitor.builder(), released(), PgFailoverMode.MANUAL)
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgLeaseProtocolException.class, failure);
                assertInstanceOf(NullPointerException.class, failure.getCause());
                assertEquals("process", failure.getCause().getMessage());
                assertEquals(1, failure.getSuppressed().length);
                if ("noFuture".equals(fault)) assertInstanceOf(NullPointerException.class, failure.getSuppressed()[0]);
                else assertInstanceOf(IllegalStateException.class, failure.getSuppressed()[0]);
                context.completeNow();
            })));
    }

    /** A partially constructed supervisor can close the adapter but cannot attempt acquisition. */
    private record CloseFailure(String fault) implements PgLeaseCoordinator {
        @Override public Future<Void> close() {
            return switch (fault) {
                case "throw" -> throw new IllegalStateException("Close rejected");
                case "failed" -> Future.failedFuture(new IllegalStateException("Close failed"));
                case "noFuture" -> null;
                default -> throw new AssertionError(fault);
            };
        }

        @Override public Future<PgControlRecord> acquireInitial(JsonObject intent) {
            throw new AssertionError("Unexpected initial acquisition");
        }

        @Override public Future<PgControlRecord> acquireAfterRelease(PgControlRecord held, JsonObject intent) {
            throw new AssertionError("Acquired before the monitor was built");
        }

        @Override public Future<Optional<PgControlRecord>> read() { throw new AssertionError("Unexpected read"); }

        @Override public Future<PgControlRecord> renew(PgControlRecord held) { throw new AssertionError("Unexpected renewal"); }

        @Override public Future<PgControlRecord> update(PgControlRecord held, JsonObject intent) {
            throw new AssertionError("Unexpected update");
        }

        @Override public Future<PgControlRecord> release(PgControlRecord held) {
            throw new AssertionError("Unexpected release");
        }
    }

    private PgControlRecord released() {
        return new PgControlRecord(deployment.controlName(), 1, 2, null, new JsonObject()
            .put("operationId", UUID.randomUUID().toString()).put("phase", "SERVING").put("writerNodeId", "pg-node-1")
            .put("durabilityPolicy", new PgDurabilityPolicy(1, List.of("pg-node-2", "pg-node-3")).toJson()));
    }

    /** The read boundary can reject a call before returning a Future or fail while resolving it. */
    private record Settings(String fault) implements PgClusterConfiguration {
        @Override public Future<Optional<PgClusterSettingsRecord>> read() {
            return switch (fault) {
                case "throw" -> throw new IllegalStateException("Read rejected");
                case "failed" -> Future.failedFuture(new IllegalStateException("Read failed"));
                case "noFuture" -> null;
                case "noResult" -> Future.succeededFuture(null);
                case "timeout" -> Promise.<Optional<PgClusterSettingsRecord>>promise().future();
                case "watchdog" -> Future.succeededFuture(Optional.of(new PgClusterSettingsRecord(1,
                    new PgClusterSettings(Duration.ofSeconds(10), Duration.ofSeconds(1), Duration.ofSeconds(1),
                        Duration.ofSeconds(6)))));
                case "absent" -> Future.succeededFuture(Optional.empty());
                default -> throw new AssertionError(fault);
            };
        }

        @Override public Future<PgClusterSettingsRecord> create(PgClusterSettings value) {
            throw new AssertionError("Takeover must not create settings");
        }

        @Override public Future<PgClusterSettingsRecord> update(PgClusterSettingsRecord expected, PgClusterSettings value) {
            throw new AssertionError("Takeover must not edit settings");
        }

        @Override public Future<Optional<PgClusterParametersRecord>> readParameters() {
            throw new AssertionError("Unexpected parameters read");
        }

        @Override public Future<PgClusterParametersRecord> createParameters(PgClusterParameters value) {
            throw new AssertionError("Unexpected parameters write");
        }

        @Override public Future<PgClusterParametersRecord> updateParameters(PgClusterParametersRecord expected,
                                                                          PgClusterParameters value) {
            throw new AssertionError("Unexpected parameters update");
        }

        @Override public Future<Void> close() { throw new AssertionError("The caller owns this port"); }
    }
}
