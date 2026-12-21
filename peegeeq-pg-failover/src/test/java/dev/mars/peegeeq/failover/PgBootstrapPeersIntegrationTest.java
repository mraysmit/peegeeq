package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class PgBootstrapPeersIntegrationTest {
    private static final String HOST = "127.0.0.1";
    private static final PgNodeConfig CONFIG = PgNodeConfig.defaults("orders", "first", "a", List.of("a", "b"));
    @TempDir Path directory;
    private HttpServer server;
    private volatile String response = "valid";
    private volatile int received;

    @AfterEach void close(VertxTestContext context) {
        if (server == null) context.completeNow();
        else server.close().onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void onlyAuthenticatedFreshEvidenceIsAccepted(Vertx vertx, VertxTestContext context) {
        var tls = new PgTlsFixture(directory);
        var node = new JsonObject().put("clusterId", "orders").put("incarnation", "first")
            .put("nodeId", "b").put("memberNodeIds", new JsonArray(List.of("a", "b")))
            .put("state", "running").put("postgresRole", "standby").put("hasLocalHistory", false)
            .putNull("grant").putNull("quarantine").putNull("scheduledRestart");
        tls.create(new LocalCommandRunner(vertx)).compose(ignored -> tls.writeSecrets(vertx)).compose(ignored -> {
            server = vertx.createHttpServer(new HttpServerOptions().setSsl(true).setKeyCertOptions(tls.identity("server")))
                .requestHandler(request -> {
                    received++;
                    if (!"/node".equals(request.uri()) || !("Bearer " + tls.token).equals(request.getHeader("Authorization"))) {
                        request.response().setStatusCode(401).end().onFailure(context::failNow);
                        return;
                    }
                    var reply = request.response().putHeader("Content-Type", "application/json");
                    switch (response) {
                        case "timeout" -> { return; }
                        case "redirect" -> reply.setStatusCode(302).putHeader("Location", "/other").end().onFailure(context::failNow);
                        case "unavailable" -> reply.setStatusCode(503).end().onFailure(context::failNow);
                        case "empty" -> reply.end().onFailure(context::failNow);
                        case "invalid" -> reply.end("{").onFailure(context::failNow);
                        case "null" -> reply.end("null").onFailure(context::failNow);
                        default -> reply.end(node.encode()).onFailure(context::failNow);
                    }
                });
            return server.listen(0, HOST);
        }).compose(bound -> {
            int port = bound.actualPort();
            var peer = peer(port, "token", "server.pem");
            Future<Void> steps = PgBootstrapPeers.verify(vertx, CONFIG, Map.of("b", peer));
            for (var invalid : List.of(peer(port, "missing", "server.pem"), peer(port, "token", "missing"),
                    peer(port, "token", "operator.pem"), peer(port, "password", "server.pem"))) {
                steps = steps.compose(ignored -> refused(vertx, CONFIG, invalid));
            }
            for (String fault : List.of("redirect", "unavailable", "empty", "invalid", "null", "timeout")) {
                steps = steps.compose(ignored -> {
                    response = fault;
                    var timing = new PgClusterSettings(Duration.ofSeconds(30), Duration.ofSeconds(1),
                        Duration.ofSeconds(1), Duration.ofSeconds(3));
                    return refused(vertx, CONFIG.withClusterSettings(timing), peer);
                });
            }
            return steps.compose(ignored -> {
                assertEquals(8, received, "A redirect must never send a second request");
                response = "valid";
                return PgBootstrapPeers.verify(vertx, CONFIG, Map.of("b", peer));
            }).compose(ignored -> server.close()).compose(ignored -> {
                server = null;
                return refused(vertx, CONFIG, peer);
            });
        }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private PgBootstrapPeers.Endpoint peer(int port, String token, String trust) {
        return new PgBootstrapPeers.Endpoint(HOST, port, directory.resolve(token), directory.resolve(trust));
    }

    private Future<Void> refused(Vertx vertx, PgNodeConfig config, PgBootstrapPeers.Endpoint peer) {
        return PgBootstrapPeers.verify(vertx, config, Map.of("b", peer)).transform(result -> {
            assertTrue(result.failed(), response);
            assertInstanceOf(IllegalStateException.class, result.cause());
            return Future.succeededFuture();
        });
    }
}
