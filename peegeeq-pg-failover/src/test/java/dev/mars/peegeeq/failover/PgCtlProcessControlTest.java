package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgCtlProcessControlTest {
    @ParameterizedTest
    @ValueSource(strings = {"-bad-path", "/data/unsafe path"})
    void invalidRecoveryPathRefusesBothOperationsBeforeAnyCommand(String path, VertxTestContext context) {
        var writer = new PgWriterEndpoint("pg-node-2", 5432, "/run/pgpass");
        var budget = Duration.ofSeconds(10);
        PgCommandRunner runner = (command, timeout) -> {
            throw new AssertionError("Unexpected command " + command);
        };
        var control = new PgCtlProcessControl(runner, List.of(), "pg_ctl", path, "/tmp/pg.log", budget);
        assertRefused(control.rewind(writer, "pg-node-1", budget))
            .compose(v -> assertRefused(control.rebuild(writer, "pg-node-1", budget)))
            .onSuccess(v -> context.completeNow())
            .onFailure(context::failNow);
    }

    private static Future<Void> assertRefused(Future<Void> operation) {
        return operation.transform(result -> {
            assertTrue(result.failed());
            assertInstanceOf(PgProcessControlException.class, result.cause());
            assertEquals("Unsafe recovery configuration path", result.cause().getMessage());
            return Future.succeededFuture();
        });
    }
}
