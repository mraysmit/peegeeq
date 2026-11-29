package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The callback queue (plan §9.37, CB1) with real child processes of this JVM's own launcher, through the production
 * command runner: the command receives the action, the role, and the cluster; callbacks run one at a time in the order
 * of their events; a command that fails, cannot start, or outlives its timeout is logged at ERROR, and the next one still
 * runs. No database.
 */
@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
@Timeout(value = 90, unit = TimeUnit.SECONDS)
@io.vertx.junit5.Timeout(value = 90, timeUnit = TimeUnit.SECONDS)
class PgCallbacksTest {
    private static final String JAVA = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    @TempDir Path directory;
    private Path out;
    private Path record;
    private Path slowRecord;
    private Path fail;
    private Path block;

    @BeforeEach void writePrograms() throws IOException {
        out = directory.resolve("calls");
        // Appends its arguments after the first, as one line, to the file the first names.
        String append = "java.nio.file.Files.writeString(java.nio.file.Path.of(a[0]), String.join(\" \", "
            + "java.util.Arrays.copyOfRange(a, 1, a.length)) + \"\\n\", java.nio.file.StandardOpenOption.CREATE, "
            + "java.nio.file.StandardOpenOption.APPEND);";
        record = Files.writeString(directory.resolve("Record.java"),
            "class Record { public static void main(String[] a) throws Exception { " + append + " } }");
        // Waits a second before it appends, so that a callback that did not wait for it would append first.
        slowRecord = Files.writeString(directory.resolve("SlowRecord.java"),
            "class SlowRecord { public static void main(String[] a) throws Exception { Object o = new Object(); "
                + "synchronized (o) { o.wait(1000); } " + append + " } }");
        fail = Files.writeString(directory.resolve("Fail.java"),
            "class Fail { public static void main(String[] a) { System.out.println(\"refused\"); System.exit(3); } }");
        // Blocks reading standard input, which the runner leaves open and unwritten.
        block = Files.writeString(directory.resolve("Block.java"),
            "class Block { public static void main(String[] a) throws Exception { System.in.read(); } }");
    }

    @Test void noCallbacksRunNothing(VertxTestContext context) {
        PgCallbacks none = PgCallbacks.none();
        none.fire(PgCallbacks.Event.ON_START, "primary");
        none.drained().onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aCallbackReceivesTheActionTheRoleAndTheCluster(Vertx vertx, VertxTestContext context) {
        var callbacks = new PgCallbacks(new LocalCommandRunner(vertx),
            Map.of(PgCallbacks.Event.ON_ROLE_CHANGE, command(record)), TIMEOUT, "cluster-a");
        callbacks.fire(PgCallbacks.Event.ON_ROLE_CHANGE, "primary");
        callbacks.drained().onSuccess(ignored -> context.verify(() -> {
            assertEquals(List.of("on_role_change primary cluster-a"), lines());
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void callbacksRunOneAtATimeInTheOrderOfTheirEvents(Vertx vertx, VertxTestContext context) {
        var callbacks = new PgCallbacks(new LocalCommandRunner(vertx), Map.of(
            PgCallbacks.Event.ON_STOP, command(slowRecord),
            PgCallbacks.Event.ON_START, command(record),
            PgCallbacks.Event.ON_RELOAD, command(record)), TIMEOUT, "c");
        callbacks.fire(PgCallbacks.Event.ON_STOP, "stopped");
        callbacks.fire(PgCallbacks.Event.ON_START, "standby");
        callbacks.fire(PgCallbacks.Event.ON_RELOAD, "standby");
        callbacks.drained().onSuccess(ignored -> context.verify(() -> {
            assertEquals(List.of("on_stop stopped c", "on_start standby c", "on_reload standby c"), lines());
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void anEventWithoutACommandRunsNothing(Vertx vertx, VertxTestContext context) {
        var callbacks = new PgCallbacks(new LocalCommandRunner(vertx), Map.of(PgCallbacks.Event.ON_START,
            command(record)), TIMEOUT, "c");
        callbacks.fire(PgCallbacks.Event.ON_STOP, "stopped");
        callbacks.drained().onSuccess(ignored -> context.verify(() -> {
            assertFalse(Files.exists(out), "A callback ran for an event without a command");
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgCallbacks",
        message = "Callback on_stop failed: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aCommandThatExitsNonZeroIsLoggedAndTheNextCallbackStillRuns(Vertx vertx, VertxTestContext context) {
        var callbacks = new PgCallbacks(new LocalCommandRunner(vertx), Map.of(
            PgCallbacks.Event.ON_STOP, List.of(JAVA, fail.toString()),
            PgCallbacks.Event.ON_START, command(record)), TIMEOUT, "c");
        callbacks.fire(PgCallbacks.Event.ON_STOP, "stopped");
        callbacks.fire(PgCallbacks.Event.ON_START, "standby");
        callbacks.drained().onSuccess(ignored -> context.verify(() -> {
            assertEquals(List.of("on_start standby c"), lines());
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.LocalCommandRunner",
        message = "Command could not run: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = IOException.class,
        minOccurrences = 1,
        maxOccurrences = 1)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgCallbacks",
        message = "Callback on_start could not run",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aCommandThatCannotStartIsLogged(Vertx vertx, VertxTestContext context) {
        var callbacks = new PgCallbacks(new LocalCommandRunner(vertx), Map.of(PgCallbacks.Event.ON_START,
            List.of(directory.resolve("absent").toString())), TIMEOUT, "c");
        callbacks.fire(PgCallbacks.Event.ON_START, "primary");
        callbacks.drained().onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgCallbacks",
        message = "Callback on_reload could not run",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aCommandThatOutlivesItsTimeoutIsKilledAndLogged(Vertx vertx, VertxTestContext context) {
        var callbacks = new PgCallbacks(new LocalCommandRunner(vertx), Map.of(PgCallbacks.Event.ON_RELOAD,
            List.of(JAVA, block.toString())), Duration.ofSeconds(3), "c");
        long started = System.nanoTime();
        callbacks.fire(PgCallbacks.Event.ON_RELOAD, "primary");
        callbacks.drained().onSuccess(ignored -> context.verify(() -> {
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(20), "The callback outlived its timeout");
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void anInvalidTimeoutOrAnEmptyCommandIsRefused(Vertx vertx) {
        var runner = new LocalCommandRunner(vertx);
        assertThrows(IllegalArgumentException.class, () -> new PgCallbacks(runner, Map.of(), Duration.ZERO, "c"));
        assertThrows(IllegalArgumentException.class, () -> new PgCallbacks(runner,
            Map.of(PgCallbacks.Event.ON_START, List.of()), TIMEOUT, "c"));
    }

    /** A command that runs the given program with the output file as its first argument. */
    private List<String> command(Path program) {
        return List.of(JAVA, program.toString(), out.toString());
    }

    private List<String> lines() throws IOException {
        return Files.exists(out) ? Files.readAllLines(out) : List.of();
    }
}
