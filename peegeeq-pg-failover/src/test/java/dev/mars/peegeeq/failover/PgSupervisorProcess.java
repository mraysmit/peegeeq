package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.async.AsyncLoop;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs one supervisor in a disposable JVM. Its PostgreSQL server lives in the replication fixture. A test can end the
 * JVM from outside with {@link #crash}, or name a point at which the supervisor ends itself: {@code before:} or
 * {@code after:} followed by text of a local command. The supervisor then ends right before that command runs, or
 * right after it succeeded and before its result is known. PostgreSQL keeps the effect in both cases.
 */
final class PgSupervisorProcess {
    private static final String BEFORE = "before:";
    private static final String AFTER = "after:";
    private static final int EXIT_BEFORE = 81;
    private static final int EXIT_AFTER = 82;
    private final Vertx vertx;
    private final Path directory;
    private final String nodeId;
    private final String point;
    private volatile Process process;
    private int read;
    private int edit;

    PgSupervisorProcess(Vertx vertx, Path directory, String nodeId) {
        this(vertx, directory, nodeId, "external");
    }

    PgSupervisorProcess(Vertx vertx, Path directory, String nodeId, String point) {
        this.point = point;
        this.vertx = vertx;
        this.directory = directory;
        this.nodeId = nodeId;
    }

    String nodeId() {
        return nodeId;
    }

    int readPort(String id) {
        assertEquals(nodeId, id);
        return read;
    }

    int editPort(String id) {
        assertEquals(nodeId, id);
        return edit;
    }

    Future<Void> start(Path deployment, List<String> prefix) {
        var report = directory.resolve("ports.json").toString();
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), PgSupervisorProcess.class.getName(),
            deployment.toString(), report, point));
        command.addAll(prefix);
        return vertx.<Void>executeBlocking(() -> {
            process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            return null;
        }, false).compose(ignored -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            return AsyncLoop.repeatWhile(() -> vertx.fileSystem().exists(report).compose(ready -> {
                if (!process.isAlive()) return Future.failedFuture(new AssertionError(
                    "Supervisor exited during startup with code " + process.exitValue()));
                if (ready) return Future.succeededFuture(false);
                if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError("No port report"));
                return vertx.timer(100).map(true);
            }));
        }).compose(ignored -> vertx.fileSystem().readFile(report)).map(buffer -> {
            var ports = buffer.toJsonObject();
            read = ports.getInteger("read");
            edit = ports.getInteger("edit");
            assertTrue(read > 0 && edit > 0);
            assertNotEquals(read, edit);
            return null;
        });
    }

    Future<Void> crash() {
        return vertx.executeBlocking(() -> {
            assertTrue(process.isAlive(), "Supervisor exited before the fault");
            assertTrue(process.destroyForcibly().waitFor(10, TimeUnit.SECONDS), "Supervisor still running");
            assertNotEquals(0, process.exitValue());
            return null;
        }, false);
    }

    Future<Void> verifyInterruption() {
        return vertx.executeBlocking(() -> {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), "Supervisor still running");
            if (point.startsWith(BEFORE)) assertEquals(EXIT_BEFORE, process.exitValue());
            else if (point.startsWith(AFTER)) assertEquals(EXIT_AFTER, process.exitValue());
            else assertNotEquals(0, process.exitValue());
            return null;
        }, false);
    }

    Future<Void> close() {
        return process == null || !process.isAlive() ? Future.succeededFuture() : crash();
    }

    public static void main(String[] args) {
        Vertx vertx = Vertx.vertx();
        var prefix = List.of(args).subList(3, args.length);
        var local = new LocalCommandRunner(vertx);
        String point = args[2];
        String marker = point.startsWith(BEFORE) ? point.substring(BEFORE.length())
            : point.startsWith(AFTER) ? point.substring(AFTER.length()) : null;
        PgCommandRunner runner = (command, budget) -> {
            String text = String.join(" ", command.subList(prefix.size(), command.size()));
            if (marker == null || !text.contains(marker)) return local.run(command, budget);
            // Only this child JVM is interrupted. The monitor never receives the result of the command.
            if (point.startsWith(BEFORE)) System.exit(EXIT_BEFORE);
            return local.run(command, budget).map(result -> {
                if (result.exitCode() == 0) System.exit(EXIT_AFTER);
                return result;
            });
        };
        PgSupervisorMain.start(vertx, Path.of(args[0]), prefix, runner).compose(runtime -> {
            var ports = new JsonObject().put("read", runtime.readPort()).put("edit", runtime.editPort());
            var files = vertx.fileSystem();
            return files.writeFile(args[1] + ".tmp", ports.toBuffer())
                .compose(ignored -> files.move(args[1] + ".tmp", args[1]));
        }).onFailure(failure -> {
            LoggerFactory.getLogger(PgSupervisorProcess.class).error("Supervisor fixture startup failed", failure);
            System.exit(1);
        });
    }
}
