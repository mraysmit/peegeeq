package dev.mars.peegeeq.sidecar;

import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.BindException;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgPrimaryCheckMainTest {
    @Test
    void launcherUsesBundledPoolSizeAndValidatesOverrides() {
        var values = new java.util.Properties();
        assertEquals(2, PgPrimaryCheckMain.configuration(values).getInteger("pg.pool.max-size"));
        values.setProperty("pg.pool.max-size", "6");
        assertEquals(6, PgPrimaryCheckMain.configuration(values).getInteger("pg.pool.max-size"));
        values.setProperty("pg.pool.max-size", "bad");
        assertThrows(NumberFormatException.class, () -> PgPrimaryCheckMain.configuration(values));
    }

    private final BindException startup = new BindException("Port in use");

    @Test
    void startupFailureWaitsForShutdown(VertxTestContext ctx) {
        Promise<Void> closing = Promise.promise();
        var result = PgPrimaryCheckMain.closeAfterFailure(startup, closing::future);
        assertFalse(result.isComplete(), "The launcher could exit while Vert.x is still closing");
        result.onComplete(ctx.failing(failure -> ctx.verify(() -> {
            assertSame(startup, failure);
            assertEquals(0, failure.getSuppressed().length);
            ctx.completeNow();
        })));
        closing.complete();
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.sidecar.PgPrimaryCheckMain",
            message = "Close step 'Vert.x' failed: shutdown failed",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = IllegalStateException.class)
    void failedCloseFutureIsSuppressedOnStartupFailure(VertxTestContext ctx) {
        var rejected = new IllegalStateException("shutdown failed");
        Promise<Void> closing = Promise.promise();
        var result = PgPrimaryCheckMain.closeAfterFailure(startup, closing::future);
        closing.fail(rejected);
        result.onComplete(ctx.failing(failure -> ctx.verify(() -> {
            assertSame(startup, failure);
            assertArrayEquals(new Throwable[]{rejected}, failure.getSuppressed());
            ctx.completeNow();
        })));
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.sidecar.PgPrimaryCheckMain",
            message = "Close step 'Vert.x' failed: shutdown threw",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = IllegalArgumentException.class)
    void synchronousCloseFailureIsSuppressedOnStartupFailure(VertxTestContext ctx) {
        var thrown = new IllegalArgumentException("shutdown threw");
        PgPrimaryCheckMain.closeAfterFailure(startup, () -> {
            throw thrown;
        }).onComplete(ctx.failing(failure -> ctx.verify(() -> {
            assertSame(startup, failure);
            assertArrayEquals(new Throwable[]{thrown}, failure.getSuppressed());
            ctx.completeNow();
        })));
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.sidecar.PgPrimaryCheckMain",
            message = "Close step 'Vert.x' failed: returned no Future",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = NullPointerException.class)
    void missingCloseFutureIsSuppressedOnStartupFailure(VertxTestContext ctx) {
        PgPrimaryCheckMain.closeAfterFailure(startup, () -> null)
                .onComplete(ctx.failing(failure -> ctx.verify(() -> {
                    assertSame(startup, failure);
                    assertEquals(1, failure.getSuppressed().length);
                    assertInstanceOf(NullPointerException.class, failure.getSuppressed()[0]);
                    ctx.completeNow();
                })));
    }
}
