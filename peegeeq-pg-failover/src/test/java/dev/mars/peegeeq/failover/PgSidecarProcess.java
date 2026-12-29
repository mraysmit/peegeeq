package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.sidecar.PgPrimaryCheckMain;
import dev.mars.peegeeq.test.containers.TestContainerImages;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.web.client.WebClient;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** A disposable sidecar JVM and a separate HAProxy listener that depends on its HTTP check. */
final class PgSidecarProcess {
    private final Vertx vertx;
    private final PgSupervisedContainer writer;
    private final WebClient stats;
    private final Path log;
    private volatile Process process;
    private GenericContainer<?> proxy;
    private int port;

    PgSidecarProcess(Vertx vertx, PgSupervisedContainer writer, WebClient stats, Path log) {
        this.vertx = vertx;
        this.writer = writer;
        this.stats = stats;
        this.log = log;
    }

    GenericContainer<?> proxy() {
        return proxy;
    }

    Future<Void> start() {
        return vertx.executeBlocking(() -> {
            try (var socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            Testcontainers.exposeHostPorts(port);
            String config = """
                defaults
                    mode tcp
                    timeout connect 2s
                    timeout client 60s
                    timeout server 60s
                listen health
                    bind *:8404
                    mode http
                    stats enable
                    stats uri /stats
                listen checked
                    bind *:5400
                    option httpchk GET /primary
                    http-check expect status 200
                    server writer host.testcontainers.internal:%d check port %d inter 300ms fall 1 rise 1 on-marked-down shutdown-sessions
                """.formatted(writer.mappedPort(), port);
            proxy = new GenericContainer<>(TestContainerImages.HAPROXY_IMAGE)
                .withAccessToHost(true).withExposedPorts(5400, 8404)
                .withCopyToContainer(Transferable.of(config), "/usr/local/etc/haproxy/haproxy.cfg")
                .waitingFor(Wait.forHttp("/stats").forPort(8404));
            proxy.start();
            return null;
        }, false).compose(ignored -> restart());
    }

    Future<Void> restart() {
        return vertx.executeBlocking(() -> {
            assertTrue(process == null || !process.isAlive());
            process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), "-Dpg.host=" + writer.host(),
                "-Dpg.port=" + writer.mappedPort(), "-Dhttp.port=" + port, PgPrimaryCheckMain.class.getName())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
            return null;
        }, false).compose(ignored -> awaitRoute(true));
    }

    Future<Void> awaitRoute(boolean up) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        return AsyncLoop.repeatWhile(() -> stats.get(proxy.getMappedPort(8404), proxy.getHost(), "/stats;csv")
            .timeout(3000).send().compose(reply -> {
                assertEquals(200, reply.statusCode());
                if (up && !process.isAlive()) {
                    return vertx.fileSystem().readFile(log.toString()).compose(output -> Future.failedFuture(
                        new AssertionError("Sidecar exited with code " + process.exitValue() + ": " + output)));
                }
                var lines = reply.bodyAsString().lines().toList();
                var columns = List.of(lines.getFirst().split(","));
                var row = lines.stream().filter(line -> line.startsWith("checked,writer,"))
                    .findFirst().orElseThrow().split(",", -1);
                String status = row[columns.indexOf("status")];
                if (up ? "UP".equals(status) && "L7OK".equals(row[columns.indexOf("check_status")])
                        && "200".equals(row[columns.indexOf("check_code")]) : "DOWN".equals(status)) {
                    return Future.succeededFuture(false);
                }
                if (System.nanoTime() >= deadline) {
                    return Future.failedFuture(new AssertionError("Unexpected HAProxy status " + status));
                }
                return vertx.timer(100).map(true);
            }));
    }

    Future<Void> crash() {
        return vertx.executeBlocking(() -> {
            assertTrue(process.isAlive(), "Sidecar exited before the fault");
            assertTrue(process.destroyForcibly().waitFor(10, TimeUnit.SECONDS), "Sidecar still running");
            assertNotEquals(0, process.exitValue());
            return null;
        }, false);
    }

    Future<Void> close() {
        return TestCleanup.run(() -> process == null || !process.isAlive() ? Future.succeededFuture() : crash(),
            () -> vertx.executeBlocking(() -> {
                if (proxy != null) proxy.stop();
                return null;
            }, false));
    }
}
