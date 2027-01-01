package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.rest.PeeGeeQRestServer;
import dev.mars.peegeeq.runtime.PeeGeeQRuntime;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for the queue-list SSE notification endpoint.
 *
 * Verifies GET /api/v1/sse/queues/{setupId}:
 * - Connection establishment and initial "connected" event
 * - "queue-changed" event emitted when a queue is created via management API
 * - "queue-changed" event emitted when a queue is deleted via management API
 * - Multiple simultaneous clients all receive the notification
 * - Connection cleanup on client disconnect
 * - Listener removal on handler shutdown with a client still connected
 */
@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SSEQueueUpdatesIntegrationTest {

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private WebClient webClient;
    private DatabaseSetupService setupService;
    private int port;
    private String deploymentId;
    private String testSetupId;

    @BeforeAll
    void setUpAll(Vertx vertx, VertxTestContext testContext) {
        testSetupId = "sse-updates-test-" + System.currentTimeMillis();

        setupService = PeeGeeQRuntime.createDatabaseSetupService();
        RestServerConfig config = new RestServerConfig(0, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));
        PeeGeeQRestServer server = new PeeGeeQRestServer(config, setupService);

        vertx.deployVerticle(server)
            .compose(id -> {
                deploymentId = id;
                port = server.actualPort();
                webClient = WebClient.create(vertx);
                return createDatabaseSetupViaRestApi();
            })
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    private Future<Void> createDatabaseSetupViaRestApi() {
        JsonObject setupRequest = new JsonObject()
            .put("setupId", testSetupId)
            .put("databaseConfig", new JsonObject()
                .put("host", postgres.getHost())
                .put("port", postgres.getFirstMappedPort())
                .put("databaseName", "sse_updates_db_" + System.currentTimeMillis())
                .put("username", postgres.getUsername())
                .put("password", postgres.getPassword())
                .put("schema", PostgreSQLTestConstants.TEST_SCHEMA)
                .put("templateDatabase", "template0")
                .put("encoding", "UTF8"))
            .put("queues", new JsonArray())
            .put("eventStores", new JsonArray());

        return webClient.post(port, "localhost", "/api/v1/database-setup/create")
            .putHeader("content-type", "application/json")
            .timeout(60000)
            .sendJsonObject(setupRequest)
            .compose(r -> r.statusCode() == 201 || r.statusCode() == 200
                ? Future.succeededFuture()
                : Future.failedFuture("Create setup failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    @AfterAll
    void tearDownAll(Vertx vertx, VertxTestContext testContext) {
        TestCleanup.run(
            () -> webClient == null ? Future.succeededFuture() :
                webClient.delete(port, "localhost", "/api/v1/database-setup/" + testSetupId)
                    .timeout(30000)
                    .send()
                    .compose(r -> r.statusCode() == 200 || r.statusCode() == 204
                        ? Future.succeededFuture()
                        : Future.failedFuture("Delete setup failed: " + r.statusCode() + " " + r.bodyAsString())),
            () -> {
                if (webClient != null) {
                    webClient.close();
                }
                return Future.succeededFuture();
            },
            () -> {
                if (deploymentId != null) {
                    return vertx.undeploy(deploymentId);
                }
                return setupService == null ? Future.succeededFuture() : setupService.close();
            })
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    private Future<Void> createQueueViaManagementApi(String queueName) {
        return webClient.post(port, "localhost", "/api/v1/management/queues")
            .putHeader("content-type", "application/json")
            .timeout(10000)
            .sendJsonObject(new JsonObject()
                .put("setupId", testSetupId)
                .put("name", queueName)
                .put("type", "native"))
            .compose(r -> r.statusCode() == 201
                ? Future.succeededFuture()
                : Future.failedFuture("Create queue failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private Future<Void> deleteQueueViaManagementApi(String queueName) {
        return webClient.delete(port, "localhost",
                "/api/v1/management/queues/" + testSetupId + "/" + queueName)
            .timeout(10000)
            .send()
            .compose(r -> r.statusCode() == 200 || r.statusCode() == 204
                ? Future.succeededFuture()
                : Future.failedFuture("Delete queue failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private record QueueUpdates(String connectionId, Future<String> changed) {}

    private Future<Void> withQueueUpdates(Vertx vertx, Function<QueueUpdates, Future<Void>> afterConnected) {
        return withQueueUpdates(vertx, port, afterConnected);
    }

    private Future<Void> withQueueUpdates(Vertx vertx, int streamPort, Function<QueueUpdates, Future<Void>> afterConnected) {
        HttpClient client = vertx.createHttpClient();
        return Future.succeededFuture()
            .compose(v -> client.request(HttpMethod.GET, streamPort, "localhost", "/api/v1/sse/queues/" + testSetupId))
            .compose(HttpClientRequest::send)
            .compose(this::readQueueUpdates)
            .compose(afterConnected)
            .timeout(20, TimeUnit.SECONDS)
            .transform(TestCleanup.cleanup(client::close));
    }

    private Future<QueueUpdates> readQueueUpdates(HttpClientResponse response) {
        assertEquals(200, response.statusCode());
        assertEquals("text/event-stream", response.getHeader("Content-Type"));
        assertEquals("no-cache", response.getHeader("Cache-Control"));

        Promise<String> connected = Promise.promise();
        Promise<String> changed = Promise.promise();
        StringBuilder buffer = new StringBuilder();
        response.exceptionHandler(error -> {
            connected.tryFail(error);
            changed.tryFail(error);
        });
        response.endHandler(v -> {
            connected.tryFail(new AssertionError("Stream ended before connected"));
            changed.tryFail(new AssertionError("Stream ended before queue-changed"));
        });
        response.handler(chunk -> {
            buffer.append(chunk.toString());
            int end;
            while ((end = buffer.indexOf("\n\n")) != -1) {
                String frame = buffer.substring(0, end);
                buffer.delete(0, end + 2);
                if (frame.startsWith("event: connected\n")) {
                    connected.tryComplete(frame);
                } else if (frame.startsWith("event: queue-changed\n")) {
                    changed.tryComplete(frame);
                }
            }
        });
        return connected.future().map(frame -> {
            JsonObject data = eventData(frame);
            assertEquals("connected", data.getString("type"));
            assertEquals(testSetupId, data.getString("setupId"));
            String connectionId = data.getString("connectionId");
            assertNotNull(connectionId);
            assertFalse(connectionId.isBlank());
            return new QueueUpdates(connectionId, changed.future());
        });
    }

    private static JsonObject eventData(String frame) {
        String data = frame.lines().filter(line -> line.startsWith("data: ")).findFirst()
            .orElseThrow(() -> new AssertionError("SSE event missing data: " + frame));
        return new JsonObject(data.substring(6));
    }

    private Future<Void> verifyChange(QueueUpdates stream, String queueName, String event) {
        return stream.changed().map(frame -> {
            JsonObject data = eventData(frame);
            assertEquals(testSetupId, data.getString("setupId"));
            assertEquals(queueName, data.getString("queueName"));
            assertEquals(event, data.getString("event"));
            return (Void) null;
        });
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testConnectionEstablishment(Vertx vertx, VertxTestContext testContext) {
        withQueueUpdates(vertx, connected -> Future.succeededFuture())
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testQueueCreateTriggersNotification(Vertx vertx, VertxTestContext testContext) {
        String queue = "sse_notify_create_" + System.currentTimeMillis();
        withQueueUpdates(vertx, stream -> createQueueViaManagementApi(queue)
            .compose(v -> verifyChange(stream, queue, "QUEUE_CREATED")))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testQueueDeleteTriggersNotification(Vertx vertx, VertxTestContext testContext) {
        String queue = "sse_notify_delete_" + System.currentTimeMillis();
        createQueueViaManagementApi(queue)
            .compose(v -> withQueueUpdates(vertx, stream -> deleteQueueViaManagementApi(queue)
                .compose(deleted -> verifyChange(stream, queue, "QUEUE_DELETED"))))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testMultipleClientsReceiveNotification(Vertx vertx, VertxTestContext testContext) {
        String queue = "sse_multi_client_" + System.currentTimeMillis();
        withQueueUpdates(vertx, first -> withQueueUpdates(vertx, second -> {
            assertNotEquals(first.connectionId(), second.connectionId());
            return createQueueViaManagementApi(queue)
                .compose(v -> Future.all(
                    verifyChange(first, queue, "QUEUE_CREATED"),
                    verifyChange(second, queue, "QUEUE_CREATED")).mapEmpty());
        }))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testConnectionCleanupOnDisconnect(Vertx vertx, VertxTestContext testContext) {
        String queue = "sse_cleanup_" + System.currentTimeMillis();
        withQueueUpdates(vertx, connected -> Future.succeededFuture())
            .compose(closed -> awaitQueueListenerRemoval(vertx))
            .compose(removed -> createQueueViaManagementApi(queue))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testHandlerCloseUnregistersQueueListener(Vertx vertx, VertxTestContext testContext) {
        String queue = "sse_shutdown_" + System.currentTimeMillis();
        ServerSentEventsHandler handler = new ServerSentEventsHandler(vertx, setupService);
        Router router = Router.router(vertx);
        router.get("/api/v1/sse/queues/:setupId").handler(handler::handleQueueUpdates);
        HttpServer server = vertx.createHttpServer().requestHandler(router);

        Future.succeededFuture()
            .compose(v -> server.listen(0))
            .compose(listening -> withQueueUpdates(vertx, listening.actualPort(), stream ->
                createQueueViaManagementApi(queue)
                    .compose(v -> verifyChange(stream, queue, "QUEUE_CREATED"))
                    .compose(v -> {
                        assertEquals(1, handler.getActiveConnectionCount(), "Connected queue listener");
                        return handler.close();
                    })
                    .compose(closed -> {
                        assertEquals(0, handler.getActiveConnectionCount(), "Closed queue listener");
                        return probeQueueListener(vertx);
                    })
                    .map(failure -> {
                        assertEquals(ReplyFailure.NO_HANDLERS, failure);
                        return (Void) null;
                    })))
            .transform(TestCleanup.cleanup(handler::close, server::close))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    private Future<Void> awaitQueueListenerRemoval(Vertx vertx) {
        // A client can close its socket before the peer observes the disconnect.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        return AsyncLoop.repeatWhile(() -> probeQueueListener(vertx).map(failure -> {
            if (failure == ReplyFailure.TIMEOUT && System.nanoTime() < deadline) {
                return true;
            }
            assertEquals(ReplyFailure.NO_HANDLERS, failure);
            return false;
        }));
    }

    private Future<ReplyFailure> probeQueueListener(Vertx vertx) {
        // A registered listener forwards an update to SSE without replying to the bus request.
        String address = ManagementApiHandler.QUEUES_CHANGED_ADDRESS_PREFIX + testSetupId;
        return vertx.eventBus().request(address, new JsonObject(), new DeliveryOptions().setSendTimeout(250))
            .transform(result -> {
                assertTrue(result.failed(), "Unexpected reply from queue listener");
                ReplyException failure = assertInstanceOf(ReplyException.class, result.cause());
                return Future.succeededFuture(failure.failureType());
            });
    }
}
