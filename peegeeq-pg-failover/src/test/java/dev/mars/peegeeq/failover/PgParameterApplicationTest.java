package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.Arguments;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

/** Failure boundaries for the serialized apply. The SQL adapter is exercised separately with PostgreSQL. */
@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgParameterApplicationTest {
    private static final PgClusterParameters REQUEST = new PgClusterParameters(Map.of("work_mem", "8MB"));

    private static Stream<Arguments> faults() {
        return Stream.of("status", "access", "read", "write", "reload", "entries", "settings",
                "restore", "remove", "secondReload")
            .flatMap(step -> Stream.of("throw", "failed", "noFuture", "noResult")
                .filter(mode -> !"noResult".equals(mode)
                    || List.of("status", "access", "read", "entries", "settings").contains(step))
                .map(mode -> Arguments.of(step, mode)));
    }

    @ParameterizedTest
    @MethodSource("faults")
    void aFailedStepCannotReportSuccess(String step, String mode, VertxTestContext context) {
        var port = new Control(step, mode);
        PgParameterApplication.apply(() -> port.call("status", PgProcessState.RUNNING), port, REQUEST)
            .onComplete(context.failing(failure -> context.verify(() -> {
                if ("status".equals(step)) assertInstanceOf(PgProcessControlException.class, failure);
                else assertInstanceOf(PgConfigurationException.class, failure);
                if (port.rollback()) {
                    assertSame(port.original, failure);
                    assertEquals(1, failure.getSuppressed().length);
                    assertInstanceOf(PgConfigurationException.class, failure.getSuppressed()[0]);
                }
                assertTrue(port.reached, step);
                if (List.of("status", "access", "read").contains(step)) assertEquals(0, port.writes);
                context.completeNow();
            })));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "unexpected", "unnamed", "duplicate", "wrongFile", "unknownSource"})
    void incompleteOrUnconfirmedEntriesFail(String fault, VertxTestContext context) {
        var port = new Control("rows", fault);
        PgParameterApplication.apply(() -> Future.succeededFuture(PgProcessState.RUNNING), port, REQUEST)
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgConfigurationException.class, failure);
                assertEquals(1, port.writes);
                assertEquals(1, port.reloads);
                context.completeNow();
            })));
    }

    @ParameterizedTest
    @ValueSource(strings = {"pending", "command", "effective"})
    void effectiveSettingsAndDeferredChangesAreConfirmed(String source, VertxTestContext context) {
        var port = new Control("rows", source);
        PgParameterApplication.apply(() -> Future.succeededFuture(PgProcessState.RUNNING), port, REQUEST)
            .onSuccess(result -> context.verify(() -> {
                assertEquals(new PgParametersApplied(true, List.of("max_connections")), result);
                assertEquals(1, port.reloads);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    private static final class Control implements PgConfigurationControl {
        private static final String PATH = "/db/" + MANAGED_FILE;
        private final PgConfigurationException original = new PgConfigurationException("Partial reload");
        private final String step;
        private final String mode;
        private int writes;
        private int reloads;
        private boolean reached;

        Control(String step, String mode) {
            this.step = step;
            this.mode = mode;
        }

        boolean rollback() {
            return List.of("restore", "remove", "secondReload").contains(step);
        }

        <T> Future<T> call(String operation, T result) {
            if (!operation.equals(step)) return Future.succeededFuture(result);
            reached = true;
            return switch (mode) {
                case "throw" -> throw new IllegalStateException(operation);
                case "failed" -> Future.failedFuture(new IllegalStateException(operation));
                case "noFuture" -> null;
                case "noResult" -> Future.succeededFuture(null);
                default -> throw new AssertionError(mode);
            };
        }

        @Override public Future<String> verifiedManagedPath() { return call("access", PATH); }

        @Override public Future<Optional<String>> managedFile() {
            return call("read", "remove".equals(step) ? Optional.empty() : Optional.of("old"));
        }

        @Override public Future<Void> writeManagedFile(String content) {
            writes++;
            assertEquals(writes == 1 ? REQUEST.render() : "old", content);
            return call(writes == 1 ? "write" : "restore", null);
        }

        @Override public Future<Void> removeManagedFile() { return call("remove", null); }

        @Override public Future<Void> reload() {
            if (++reloads == 1 && rollback()) return Future.failedFuture(original);
            return call(reloads == 1 ? "reload" : "secondReload", null);
        }

        @Override public Future<List<PgManagedEntry>> managedEntries() {
            var row = new PgManagedEntry("unnamed".equals(mode) ? Optional.empty()
                : Optional.of("unexpected".equals(mode) ? "maintenance_work_mem" : "work_mem"),
                true, Optional.empty(), "pending".equals(mode),
                Optional.of("command".equals(mode) ? "command line" : "configuration file"),
                switch (mode) {
                    case "pending", "command", "unknownSource" -> Optional.empty();
                    case "wrongFile" -> Optional.of("/other/" + MANAGED_FILE);
                    default -> Optional.of(PATH);
                });
            return call("entries", switch (mode) {
                case "missing" -> List.of();
                case "duplicate" -> List.of(row, row);
                default -> List.of(row);
            });
        }

        @Override public Future<PgServerSettings> settings() {
            return call("settings", new PgServerSettings(1, 150000, false, List.of("max_connections")));
        }

        @Override public Future<List<PgTimelineSwitch>> timelineHistory() { throw new AssertionError(); }
    }
}
