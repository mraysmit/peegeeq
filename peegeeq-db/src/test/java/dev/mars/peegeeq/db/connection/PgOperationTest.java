package dev.mars.peegeeq.db.connection;

import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgOperationTest {
    private enum Failure { THROWS, REJECTS, MISSING }

    @ParameterizedTest
    @EnumSource(Failure.class)
    void cleanupPreservesTheOriginalFailure(Failure mode, VertxTestContext context) {
        var original = new IllegalArgumentException("operation");
        var cleanup = new IllegalStateException("cleanup");
        PgOperation.cleanup(() -> switch (mode) {
            case THROWS -> throw cleanup;
            case REJECTS -> Future.failedFuture(cleanup);
            case MISSING -> null;
        }, original).onComplete(context.failing(error -> context.verify(() -> {
            assertSame(original, error);
            assertEquals(1, error.getSuppressed().length);
            if (mode == Failure.MISSING) assertInstanceOf(NullPointerException.class, error.getSuppressed()[0]);
            else assertSame(cleanup, error.getSuppressed()[0]);
            context.completeNow();
        })));
    }

    @Test
    void failedReleaseFailsASuccessfulCall(VertxTestContext context) {
        var failure = new IllegalStateException("release");
        PgOperation.cleanup(() -> Future.failedFuture(failure), null)
            .onComplete(context.failing(error -> context.verify(() -> {
                assertSame(failure, error);
                context.completeNow();
            })));
    }
}
