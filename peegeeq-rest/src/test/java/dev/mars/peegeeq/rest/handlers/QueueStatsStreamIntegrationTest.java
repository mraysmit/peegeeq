package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.rest.PeeGeeQRestServer;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.runtime.PeeGeeQRuntime;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for the fast per-queue stats stream (telemetry G4 — metrics-stack
 * remediation step 6): {@code GET /api/v1/queues/{setupId}/{queueName}/stats/stream}.
 *
 * <p>Contracts pinned here:
 * <ul>
 *   <li>the stream emits {@code stats} frames at at least the requested cadence — the defect
 *       class this exists to prevent is the /sse/metrics one, where a period bug halved the
 *       delivered rate;</li>
 *   <li>each frame carries the SAME flat shape as {@code GET .../stats} (one shared builder,
 *       {@code QueueHandler.queueStatsJson}) — utilities-ui parses these exact field names;</li>
 *   <li>frames are FRESH per-tick reads, not a cached snapshot: messages sent mid-stream
 *       appear in a later frame's {@code pendingMessages};</li>
 *   <li>an unknown queue or setup answers 404 rather than an empty stream.</li>
 * </ul>
 *
 * Classification: INTEGRATION TEST — real PostgreSQL (TestContainers) + deployed REST server.
 */
@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class QueueStatsStreamIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(QueueStatsStreamIntegrationTest.class);
    private static final int TEST_PORT = 18119;
    private static final String QUEUE_NAME = "stats_stream_queue";

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private DatabaseSetupService setupService;
    private String deploymentId;
    private String setupId;
    private WebClient webClient;

    @BeforeAll
    void setupServer(Vertx vertx, VertxTestContext testContext) {
        setupId = "stats-stream-test-" + System.currentTimeMillis();

        setupService = PeeGeeQRuntime.createDatabaseSetupService();
        RestServerConfig testConfig = new RestServerConfig(
            TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), java.util.List.of("*"));
        PeeGeeQRestServer server = new PeeGeeQRestServer(testConfig, setupService);
        vertx.deployVerticle(server)
            .compose(id -> {
                deploymentId = id;
                webClient = WebClient.create(vertx);
                return createSetupWithQueue();
            })
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    private Future<Void> createSetupWithQueue() {
        JsonObject setupRequest = new JsonObject()
            .put("setupId", setupId)
            .put("databaseConfig", new JsonObject()
                .put("host", postgres.getHost())
                .put("port", postgres.getFirstMappedPort())
                .put("databaseName", "stats_stream_db_" + System.currentTimeMillis())
                .put("username", postgres.getUsername())
                .put("password", postgres.getPassword())
                .put("schema", PostgreSQLTestConstants.TEST_SCHEMA)
                .put("templateDatabase", "template0")
                .put("encoding", "UTF8"))
            .put("queues", new JsonArray()
                .add(new JsonObject()
                    .put("queueName", QUEUE_NAME)
                    .put("implementationType", "native")
                    .put("maxRetries", 3)
                    .put("visibilityTimeoutSeconds", 30)))
            .put("eventStores", new JsonArray())
            .put("additionalProperties", new JsonObject());

        return webClient.post(TEST_PORT, "localhost", "/api/v1/database-setup/create")
            .putHeader("content-type", "application/json")
            .timeout(60000)
            .sendJsonObject(setupRequest)
            .compose(response -> {
                if (response.statusCode() == 201) {
                    return Future.succeededFuture();
                }
                return Future.failedFuture("Failed to create setup: " + response.statusCode()
                    + " - " + response.bodyAsString());
            });
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        TestCleanup.run(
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

    @Test
    @DisplayName("stats stream - delivers /stats-shaped frames at at least the requested cadence")
    void testStreamDeliversFramesAtRequestedCadence(Vertx vertx, VertxTestContext testContext) {
        List<JsonObject> frames = new CopyOnWriteArrayList<>();
        Promise<Void> measured = Promise.promise();
        // Measure the full three-second window, including the time to connect.
        long timer = vertx.setTimer(3000, id -> measured.tryComplete());
        observeStats(vertx, measured, frames::add)
            .transform(TestCleanup.cleanup(() -> {
                vertx.cancelTimer(timer);
                return Future.succeededFuture();
            }))
            .onSuccess(v -> testContext.verify(() -> {
                assertTrue(frames.size() >= 8, "Expected at least 8 stats frames in 3 s at 250 ms, got " + frames.size());
                JsonObject first = frames.get(0);
                assertEquals(QUEUE_NAME, first.getString("queueName"));
                assertEquals(setupId, first.getString("setupId"));
                assertEquals("native", first.getString("implementationType"));
                assertNotNull(first.getLong("pendingMessages"), "frame must carry pendingMessages");
                assertNotNull(first.getLong("totalMessages"), "frame must carry totalMessages");
                assertNotNull(first.getBoolean("healthy"), "frame must carry healthy");
                assertNotNull(first.getLong("timestamp"), "frame must carry timestamp");
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    @DisplayName("stats stream - mid-stream sends appear in later frames")
    void testFramesAreFreshReads(Vertx vertx, VertxTestContext testContext) {
        Promise<Long> baseline = Promise.promise();
        Promise<Void> visible = Promise.promise();
        Promise<Void> done = Promise.promise();
        Future<Void> sends = baseline.future().compose(initial -> sendMessages(3));
        Future.all(sends, visible.future())
            .onSuccess(v -> done.tryComplete())
            .onFailure(done::tryFail);

        observeStats(vertx, done, frame -> {
            long pending = frame.getLong("pendingMessages");
            if (!baseline.tryComplete(pending) && pending >= baseline.future().result() + 3) {
                visible.tryComplete();
            }
        })
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @DisplayName("Finding 19 - a non-numeric intervalMs is refused with 400")
    void testNonNumericIntervalAnswers400(Vertx vertx, VertxTestContext testContext) {
        readStreamError(vertx, "/api/v1/queues/" + setupId + "/" + QUEUE_NAME + "/stats/stream?intervalMs=fast", 400)
            .onSuccess(body -> testContext.verify(() -> {
                assertTrue(body.contains("intervalMs"), "the refusal must name the parameter: " + body);
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    @DisplayName("stats stream - unknown queue answers 404")
    void testUnknownQueueAnswers404(Vertx vertx, VertxTestContext testContext) {
        readStreamError(vertx, "/api/v1/queues/" + setupId + "/no_such_queue/stats/stream", 404)
            .onSuccess(body -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @DisplayName("stats stream - unknown setup answers 404")
    void testUnknownSetupAnswers404(Vertx vertx, VertxTestContext testContext) {
        readStreamError(vertx, "/api/v1/queues/no-such-setup/" + QUEUE_NAME + "/stats/stream", 404)
            .onSuccess(body -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    private Future<String> readStreamError(Vertx vertx, String path, int status) {
        HttpClient client = vertx.createHttpClient();
        return Future.succeededFuture()
            .compose(v -> client.request(HttpMethod.GET, TEST_PORT, "localhost", path))
            .compose(HttpClientRequest::send)
            .compose(response -> {
                // An accepted stream never ends. Check status before reading the error body.
                assertEquals(status, response.statusCode(), path);
                return response.body();
            })
            .map(body -> body.toString())
            .timeout(10, TimeUnit.SECONDS)
            .transform(TestCleanup.cleanup(client::close));
    }

    private Future<Void> observeStats(Vertx vertx, Promise<Void> done, Consumer<JsonObject> onStats) {
        HttpClient client = vertx.createHttpClient();
        return Future.succeededFuture()
            .compose(v -> client.request(HttpMethod.GET, TEST_PORT, "localhost",
                "/api/v1/queues/" + setupId + "/" + QUEUE_NAME + "/stats/stream?intervalMs=250"))
            .compose(HttpClientRequest::send)
            .compose(response -> {
                assertEquals(200, response.statusCode());
                assertEquals("text/event-stream", response.getHeader("Content-Type"));
                StringBuilder buffer = new StringBuilder();
                response.exceptionHandler(done::tryFail);
                response.endHandler(v -> done.tryFail(new AssertionError("Stats stream ended early")));
                response.handler(chunk -> {
                    buffer.append(chunk.toString());
                    int end;
                    while ((end = buffer.indexOf("\n\n")) != -1 && !done.future().isComplete()) {
                        String frame = buffer.substring(0, end);
                        buffer.delete(0, end + 2);
                        if (frame.startsWith("event: error\n")) {
                            done.tryFail(new AssertionError("Stream reported an error: " + frame));
                        } else if (frame.startsWith("event: stats\n")) {
                            try {
                                String data = frame.lines().filter(line -> line.startsWith("data: ")).findFirst()
                                    .orElseThrow(() -> new AssertionError("Missing stats data: " + frame));
                                onStats.accept(new JsonObject(data.substring(6)));
                            } catch (RuntimeException | AssertionError failure) {
                                logger.error("Cannot process stats frame", failure);
                                done.tryFail(failure);
                            }
                        }
                    }
                });
                return done.future();
            })
            .timeout(15, TimeUnit.SECONDS)
            .transform(TestCleanup.cleanup(client::close));
    }

    private Future<Void> sendMessages(int count) {
        List<Future<Void>> sends = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            sends.add(webClient.post(TEST_PORT, "localhost",
                    "/api/v1/queues/" + setupId + "/" + QUEUE_NAME + "/messages")
                .putHeader("content-type", "application/json")
                .timeout(10000)
                .sendJsonObject(new JsonObject()
                    .put("payload", new JsonObject().put("probe", "g4-stream").put("seq", i)))
                .map(response -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    return (Void) null;
                }));
        }
        return Future.join(sends).mapEmpty();
    }
}
