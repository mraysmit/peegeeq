package dev.mars.peegeeq.rest;

/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.runtime.PeeGeeQRuntime;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.Timeout;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Demonstration / integration test for the NON-DESTRUCTIVE live message stream
 * ({@code GET /api/v1/queues/{setupId}/{queueName}/messages/stream}, Phase 12.4), run against
 * <strong>both</strong> queue implementations — {@code native} (NOTIFY-driven tail) and
 * {@code outbox} (poll-driven tail).
 *
 * <p>For each implementation it produces 10 messages over the REST API, observes them streaming
 * back over an SSE connection, then proves the stream did not consume them (all 10 remain
 * browsable). Each producer send logs {@code PRODUCER[type]: …}, each SSE delivery logs
 * {@code SSE-CONSUMER[type]: …}, and the server handler logs each push. Run with {@code Tee-Object}
 * and inspect the log file to see the full producer→server→consumer flow for native and outbox.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-06-18
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SseMessageStreamDemoIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(SseMessageStreamDemoIntegrationTest.class);
    private static final int TEST_PORT = 18097;
    private static final int MESSAGE_COUNT = 10;

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private DatabaseSetupService setupService;
    private WebClient client;
    private String deploymentId;

    @BeforeAll
    void setUp(Vertx vertx, VertxTestContext testContext) {
        setupService = PeeGeeQRuntime.createDatabaseSetupService();
        RestServerConfig testConfig = new RestServerConfig(
                TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));
        vertx.deployVerticle(new PeeGeeQRestServer(testConfig, setupService))
                .map(id -> {
                    deploymentId = id;
                    client = WebClient.create(vertx);
                    return (Void) null;
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        TestCleanup.run(
                () -> {
                    if (client != null) {
                        client.close();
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
    @Timeout(value = 60, timeUnit = TimeUnit.SECONDS)
    void tenMessages_streamOverSse_nativeQueue(Vertx vertx, VertxTestContext ctx) {
        runTenMessageStreamDemo("native", vertx, ctx);
    }

    @Test
    @Timeout(value = 60, timeUnit = TimeUnit.SECONDS)
    void tenMessages_streamOverSse_outboxQueue(Vertx vertx, VertxTestContext ctx) {
        runTenMessageStreamDemo("outbox", vertx, ctx);
    }

    /**
     * Regression lock for the multi-setup native LISTEN/NOTIFY bug (Phase F1 fallout, fixed
     * 2026-06-27). A SECOND native setup on the same service must also stream over SSE. When the
     * per-setup managers shared one Vert.x (F1), the second setup's dedicated LISTEN connection
     * silently received no NOTIFYs and this timed out; with a per-setup Vert.x it delivers. Runs
     * alongside {@link #tenMessages_streamOverSse_nativeQueue} — two independent native SSE tails
     * (each its own setup/database) coexisting on one service.
     */
    @Test
    @Timeout(value = 60, timeUnit = TimeUnit.SECONDS)
    void secondNativeSetup_alsoStreamsOverSse(Vertx vertx, VertxTestContext ctx) {
        runTenMessageStreamDemo("native", vertx, ctx);
    }

    /**
     * Telemetry G6 (Phase T.3): a streamed message must carry the ENQUEUE timestamp and the
     * client's own headers, so a consumer can compute true end-to-end latency and verify
     * delay/FIFO ordering.
     *
     * <p>Before T.3 the frame carried only {@code timestamp} — {@code System.currentTimeMillis()}
     * at the moment the frame was WRITTEN. That is emit time, not enqueue time, and it is the
     * dangerous kind of wrong: it sits a few tens of milliseconds after the client's send, so a
     * latency computed from it looks entirely plausible while measuring nothing of the sort.
     * Verified against a running backend on 2026-08-05 before this test was written.
     *
     * <p>{@code timestamp} is deliberately LEFT IN PLACE and asserted here: the fix is additive so
     * no existing SSE consumer breaks. Its meaning is documented on the handler.
     */
    @Test
    @Timeout(value = 60, timeUnit = TimeUnit.SECONDS)
    void streamedMessage_carriesEnqueueTimestampAndClientHeaders(Vertx vertx, VertxTestContext ctx) {
        String setupId = "sse-g6-" + System.currentTimeMillis();
        String queueName = "sse_g6_queue";
        String sendTs = String.valueOf(System.currentTimeMillis());

        JsonObject body = new JsonObject()
                .put("payload", new JsonObject().put("probe", "g6"))
                .put("headers", new JsonObject().put("x-send-ts", sendTs));

        createSetupWithQueue(setupId, queueName, "native")
                .compose(v -> streamMessages(vertx, setupId, queueName, 1,
                        ready -> publishMessage(setupId, queueName, body)))
                .onSuccess(messages -> ctx.verify(() -> {
                    JsonObject data = messages.get(0);
                    assertEquals("g6", data.getJsonObject("payload").getString("probe"));
                    assertNotNull(data.getValue("enqueuedAt"), "Missing enqueue timestamp: " + data);
                    Instant enqueuedAt = Instant.parse(data.getString("enqueuedAt"));
                    assertTrue(enqueuedAt.toEpochMilli() > 0, "enqueuedAt must be a real instant");

                    JsonObject headers = data.getJsonObject("headers");
                    assertNotNull(headers, "Missing client headers: " + data);
                    assertEquals(sendTs, headers.getString("x-send-ts"),
                            "the client's x-send-ts header must be echoed back on the stream");
                    assertNotNull(data.getValue("timestamp"), "the existing emit-time 'timestamp' field must remain");
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    private Future<List<JsonObject>> streamMessages(Vertx vertx, String setupId, String queueName, int count,
            Function<Void, Future<Void>> produce) {
        HttpClient sseClient = vertx.createHttpClient();
        return Future.succeededFuture()
                .compose(v -> sseClient.request(HttpMethod.GET, TEST_PORT, "localhost",
                        "/api/v1/queues/" + setupId + "/" + queueName + "/messages/stream"))
                .compose(request -> request.putHeader("Accept", "text/event-stream").send())
                .compose(response -> {
                    assertEquals(200, response.statusCode());
                    assertEquals("text/event-stream", response.getHeader("Content-Type"));
                    Promise<Void> subscribed = Promise.promise();
                    Promise<List<String>> received = Promise.promise();
                    // The server sends subscribed once the tail can observe new messages.
                    Future<Void> published = subscribed.future().compose(produce);
                    List<String> frames = new ArrayList<>();
                    StringBuilder buffer = new StringBuilder();
                    response.exceptionHandler(received::tryFail);
                    response.endHandler(v -> received.tryFail(new AssertionError("Stream ended before all messages")));
                    response.handler(chunk -> {
                        buffer.append(chunk.toString());
                        int end;
                        while ((end = buffer.indexOf("\n\n")) != -1 && !received.future().isComplete()) {
                            String frame = buffer.substring(0, end);
                            buffer.delete(0, end + 2);
                            if (frame.startsWith("event: subscribed\n")) {
                                subscribed.tryComplete();
                            } else if (frame.startsWith("event: message\n")) {
                                frames.add(frame);
                                if (frames.size() == count) {
                                    received.tryComplete(List.copyOf(frames));
                                }
                            } else if (frame.startsWith("event: error\n")) {
                                received.tryFail(new AssertionError(frame));
                            }
                        }
                    });
                    return Future.all(published, received.future()).map(result -> {
                        List<String> delivered = result.resultAt(1);
                        return delivered.stream().map(frame -> {
                            String data = frame.lines().filter(line -> line.startsWith("data: ")).findFirst()
                                    .orElseThrow(() -> new AssertionError("SSE event missing data: " + frame));
                            JsonObject message = new JsonObject(data.substring(6));
                            assertEquals("message", message.getString("type"));
                            return message;
                        }).toList();
                    });
                })
                .timeout(25, TimeUnit.SECONDS)
                .transform(TestCleanup.cleanup(sseClient::close));
    }

    private void runTenMessageStreamDemo(String implementationType, Vertx vertx, VertxTestContext ctx) {
        String setupId = "sse-demo-" + implementationType + "-" + System.currentTimeMillis();
        String queueName = "sse_demo_" + implementationType + "_queue";
        String runId = implementationType + "-" + System.currentTimeMillis();

        createSetupWithQueue(setupId, queueName, implementationType)
                .compose(v -> streamMessages(vertx, setupId, queueName, MESSAGE_COUNT,
                        ready -> produceMessages(setupId, queueName, runId, implementationType)))
                .compose(messages -> {
                    Map<String, String> markersById = new HashMap<>();
                    for (JsonObject message : messages) {
                        String id = message.getString("messageId");
                        assertNotNull(id);
                        JsonObject payload = message.getJsonObject("payload");
                        int seq = payload.getInteger("seq");
                        assertTrue(seq >= 1 && seq <= MESSAGE_COUNT, "Unexpected sequence: " + seq);
                        String marker = marker(runId, seq);
                        assertEquals(marker, payload.getString("marker"));
                        markersById.put(id, marker);
                        logger.info("SSE-CONSUMER[{}]: received message #{} (id={}, marker={})",
                                implementationType, seq, id, marker);
                    }
                    assertEquals(MESSAGE_COUNT, markersById.size(), "Expected distinct message IDs");
                    for (int i = 1; i <= MESSAGE_COUNT; i++) {
                        assertTrue(markersById.containsValue(marker(runId, i)), "Missing streamed message " + i);
                    }
                    return verifyStillBrowsable(setupId, queueName, markersById);
                })
                .onSuccess(v -> ctx.completeNow())
                .onFailure(ctx::failNow);
    }

    private Future<Void> publishMessage(String setupId, String queueName, JsonObject body) {
        return client.post(TEST_PORT, "localhost", "/api/v1/queues/" + setupId + "/" + queueName + "/messages")
                .putHeader("content-type", "application/json")
                .timeout(10000)
                .sendJsonObject(body)
                .map(response -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    return (Void) null;
                });
    }

    /** Publishes MESSAGE_COUNT messages sequentially via the REST API, logging each send. */
    private Future<Void> produceMessages(String setupId, String queueName, String runId, String type) {
        Future<Void> chain = Future.succeededFuture();
        for (int i = 1; i <= MESSAGE_COUNT; i++) {
            final int seq = i;
            final String marker = marker(runId, seq);
            chain = chain.compose(v -> {
                logger.info("PRODUCER[{}]: sending message #{} (marker={})", type, seq, marker);
                JsonObject body = new JsonObject()
                        .put("payload", new JsonObject().put("marker", marker).put("seq", seq));
                return publishMessage(setupId, queueName, body);
            });
        }
        return chain;
    }

    /** Proves the stream was non-destructive: a browse must still return all 10 messages. */
    private Future<Void> verifyStillBrowsable(String setupId, String queueName, Map<String, String> markersById) {
        return client.get(TEST_PORT, "localhost",
                        "/api/v1/queues/" + setupId + "/" + queueName + "/messages?count=50")
                .timeout(10000)
                .send()
                .map(response -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    JsonArray messages = response.bodyAsJsonObject().getJsonArray("messages");
                    assertEquals(MESSAGE_COUNT, messages.size());
                    Map<String, String> remaining = new HashMap<>(markersById);
                    for (int i = 0; i < messages.size(); i++) {
                        JsonObject message = messages.getJsonObject(i);
                        String id = message.getString("id");
                        String marker = remaining.remove(id);
                        assertNotNull(marker, "Unexpected or duplicate browsed message ID " + id);
                        assertTrue(message.getString("payload").contains(marker), "Wrong payload for message " + id);
                    }
                    assertTrue(remaining.isEmpty(), "Messages lost after streaming: " + remaining);
                    return (Void) null;
                });
    }

    private Future<Void> createSetupWithQueue(String setupId, String queueName, String implementationType) {
        JsonObject setupRequest = new JsonObject()
                .put("setupId", setupId)
                .put("databaseConfig", new JsonObject()
                        .put("host", postgres.getHost())
                        .put("port", postgres.getFirstMappedPort())
                        .put("databaseName", "sse_demo_" + implementationType + "_" + System.currentTimeMillis())
                        .put("username", postgres.getUsername())
                        .put("password", postgres.getPassword())
                        .put("schema", PostgreSQLTestConstants.TEST_SCHEMA)
                        .put("templateDatabase", "template0")
                        .put("encoding", "UTF8"))
                .put("queues", new JsonArray()
                        .add(new JsonObject()
                                .put("queueName", queueName)
                                .put("implementationType", implementationType)
                                .put("maxRetries", 3)
                                .put("visibilityTimeoutSeconds", 30)))
                .put("eventStores", new JsonArray())
                .put("additionalProperties", new JsonObject());

        logger.info("Creating setup '{}' with '{}' queue '{}'", setupId, implementationType, queueName);
        return client.post(TEST_PORT, "localhost", "/api/v1/database-setup/create")
                .putHeader("content-type", "application/json")
                .timeout(30000)
                .sendJsonObject(setupRequest)
                .map(resp -> {
                    assertEquals(201, resp.statusCode(), resp.bodyAsString());
                    assertEquals(setupId, resp.bodyAsJsonObject().getString("setupId"));
                    return (Void) null;
                });
    }

    private static String marker(String runId, int seq) {
        // A delimiter keeps the marker for sequence 1 distinct from sequence 10 in browse text.
        return "sse-demo-" + runId + "-" + seq + "-end";
    }
}
