package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The watchdog device adapter where no watchdog device exists, against a real directory.
 * Activation, keepalive, and magic close on a real device need a Linux host with a watchdog
 * driver and are not covered here.
 */
@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class PgDeviceWatchdogTest {
    @TempDir Path directory;

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: activate",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = NoSuchFileException.class)
    void activationFailsWhenTheDeviceIsAbsent(Vertx vertx, VertxTestContext context) throws IOException {
        var watchdog = new PgDeviceWatchdog(vertx, directory.resolve("watchdog"), timeoutFile("10"));
        watchdog.activate().onComplete(context.failing(failure -> context.verify(() -> {
            assertInstanceOf(PgWatchdogException.class, failure);
            assertInstanceOf(NoSuchFileException.class, failure.getCause());
            context.completeNow();
        })));
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: activate",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = NoSuchFileException.class)
    void activationFailsWhenTheTimeoutCannotBeRead(Vertx vertx, VertxTestContext context) {
        var watchdog = new PgDeviceWatchdog(vertx, directory.resolve("watchdog"), directory.resolve("timeout"));
        watchdog.activate().onComplete(context.failing(failure -> context.verify(() -> {
            assertInstanceOf(PgWatchdogException.class, failure);
            assertInstanceOf(NoSuchFileException.class, failure.getCause());
            context.completeNow();
        })));
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: activate",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = NumberFormatException.class)
    void aMalformedTimeoutIsRejectedBeforeTheDeviceIsOpened(Vertx vertx, VertxTestContext context)
            throws IOException {
        // The device is absent too. The failure names the timeout, so the device was not opened.
        var watchdog = new PgDeviceWatchdog(vertx, directory.resolve("watchdog"), timeoutFile("ten"));
        watchdog.activate().onComplete(context.failing(failure -> context.verify(() -> {
            assertInstanceOf(PgWatchdogException.class, failure);
            assertInstanceOf(NumberFormatException.class, failure.getCause());
            context.completeNow();
        })));
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: activate",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgWatchdogException.class)
    void aTimeoutThatIsNotPositiveIsRejected(Vertx vertx, VertxTestContext context) throws IOException {
        var watchdog = new PgDeviceWatchdog(vertx, directory.resolve("watchdog"), timeoutFile("0"));
        watchdog.activate().onComplete(context.failing(failure -> context.verify(() -> {
            assertInstanceOf(PgWatchdogException.class, failure);
            assertNull(failure.getCause());
            context.completeNow();
        })));
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: keepalive",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgWatchdogException.class)
    void keepaliveWithoutAnActiveWatchdogFails(Vertx vertx, VertxTestContext context) throws IOException {
        var watchdog = new PgDeviceWatchdog(vertx, directory.resolve("watchdog"), timeoutFile("10"));
        watchdog.keepalive().onComplete(context.failing(failure -> context.verify(() -> {
            assertInstanceOf(PgWatchdogException.class, failure);
            context.completeNow();
        })));
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: activate",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = NoSuchFileException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: keepalive",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgWatchdogException.class)
    void aFailedActivationLeavesTheWatchdogInactive(Vertx vertx, VertxTestContext context) throws IOException {
        var watchdog = new PgDeviceWatchdog(vertx, directory.resolve("watchdog"), timeoutFile("10"));
        watchdog.activate().transform(activation -> {
            assertTrue(activation.failed());
            return watchdog.keepalive();
        }).onComplete(context.failing(failure -> context.verify(() -> {
            assertInstanceOf(PgWatchdogException.class, failure);
            context.completeNow();
        })));
    }

    @Test void disarmWithoutAnActiveWatchdogSucceeds(Vertx vertx, VertxTestContext context) throws IOException {
        var watchdog = new PgDeviceWatchdog(vertx, directory.resolve("watchdog"), timeoutFile("10"));
        watchdog.disarm().onComplete(context.succeedingThenComplete());
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: keepalive",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgWatchdogException.class)
    void ownershipExpiresWhileTheKeepaliveWaitsForTheDevice(Vertx vertx, VertxTestContext context)
            throws IOException {
        Path device = Files.createFile(directory.resolve("watchdog"));
        var watchdog = new PgDeviceWatchdog(vertx, device, timeoutFile("10"));
        watchdog.activate().compose(timeout -> watchdog.keepalive(() -> true)).compose(ignored -> {
            boolean[] fresh = {true};
            synchronized (watchdog) {
                var pending = watchdog.keepalive(() -> fresh[0]);
                fresh[0] = false;
                return pending;
            }
        }).transform(TestCleanup.cleanup(watchdog::disarm))
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgWatchdogException.class, failure);
                assertEquals("Ownership expired before watchdog keepalive", failure.getMessage());
                assertArrayEquals(new byte[] {0, 'V'}, Files.readAllBytes(device));
                context.completeNow();
            })));
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: keepalive",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = IllegalStateException.class)
    void failedOwnershipCheckPreventsKeepalive(Vertx vertx, VertxTestContext context) throws IOException {
        rejectedCheck(vertx, context, () -> { throw new IllegalStateException("Unavailable"); },
            IllegalStateException.class);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: keepalive",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = NullPointerException.class)
    void missingOwnershipCheckPreventsKeepalive(Vertx vertx, VertxTestContext context) throws IOException {
        rejectedCheck(vertx, context, null, NullPointerException.class);
    }

    private void rejectedCheck(Vertx vertx, VertxTestContext context, BooleanSupplier check,
                               Class<? extends Throwable> cause) throws IOException {
        Path device = Files.createFile(directory.resolve("watchdog"));
        var watchdog = new PgDeviceWatchdog(vertx, device, timeoutFile("10"));
        watchdog.activate().compose(timeout -> watchdog.keepalive(check))
            .transform(TestCleanup.cleanup(watchdog::disarm))
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgWatchdogException.class, failure);
                assertInstanceOf(cause, failure.getCause());
                assertArrayEquals(new byte[] {'V'}, Files.readAllBytes(device));
                context.completeNow();
            })));
    }

    private Path timeoutFile(String content) throws IOException {
        return Files.writeString(directory.resolve("timeout"), content + "\n");
    }
}
