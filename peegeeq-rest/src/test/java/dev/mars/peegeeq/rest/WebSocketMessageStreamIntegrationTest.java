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
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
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

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration test for the NON-DESTRUCTIVE live message stream over <strong>WebSocket</strong>
 * ({@code WS /ws/queues/{setupId}/{queueName}} → {@code WebSocketHandler.startMessageStreaming},
 * Phase 12.6 — WebSocket parity with the SSE {@code /messages/stream}). The WS handler observes
 * via {@code QueueBrowser.tail()} (LISTEN/NOTIFY + browse → plain SELECT); it never
 * {@code createConsumer()}/{@code subscribe()}s, so it cannot steal messages from real consumers.
 *
 * <p>The WebSocket counterpart of {@link SseMessageStreamDemoIntegrationTest}: for both queue
 * implementations ({@code native} NOTIFY-driven tail and {@code outbox} poll-driven tail) it opens
 * a WS connection, waits for the {@code subscribed} frame (tail live, FROM_NOW watermark seeded),
 * produces 10 messages over REST, observes all 10 stream back as {@code data} frames, then proves
 * the stream did not consume them (all 10 remain browsable).
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-07-09
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WebSocketMessageStreamIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(WebSocketMessageStreamIntegrationTest.class);
    private static final int TEST_PORT = 18099;
    private static final int MESSAGE_COUNT = 10;

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private WebClient client;
    private WebSocketClient wsClient;
    private DatabaseSetupService setupService;
    private String deploymentId;

    @BeforeAll
    void setUp(Vertx vertx, VertxTestContext testContext) {
        client = WebClient.create(vertx);
        wsClient = vertx.createWebSocketClient();
        setupService = PeeGeeQRuntime.createDatabaseSetupService();
        RestServerConfig testConfig = new RestServerConfig(
                TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));
        vertx.deployVerticle(new PeeGeeQRestServer(testConfig, setupService))
                .onSuccess(id -> {
                    deploymentId = id;
                    logger.info("REST server deployed on port {} for WS stream test", TEST_PORT);
                    testContext.completeNow();
                })
                .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        TestCleanup.run(
                () -> wsClient == null ? Future.succeededFuture() : wsClient.close(),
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
    void tenMessages_streamOverWebSocket_nativeQueue(VertxTestContext ctx) {
        runTenMessageWsStreamDemo("native", ctx);
    }

    @Test
    @Timeout(value = 60, timeUnit = TimeUnit.SECONDS)
    void tenMessages_streamOverWebSocket_outboxQueue(VertxTestContext ctx) {
        runTenMessageWsStreamDemo("outbox", ctx);
    }

    /**
     * Produces {@link #MESSAGE_COUNT} messages and asserts they all stream back over the WebSocket
     * and remain browsable (non-destructive), for a queue of the given implementation type.
     */
    private void runTenMessageWsStreamDemo(String implementationType, VertxTestContext ctx) {
        String setupId = "ws-stream-" + implementationType + "-" + System.currentTimeMillis();
        String queueName = "ws_stream_" + implementationType + "_queue";
        String runId = implementationType + "-" + System.currentTimeMillis();

        WebSocketConnectOptions options = new WebSocketConnectOptions()
                .setHost("localhost")
                .setPort(TEST_PORT)
                .setURI("/ws/queues/" + setupId + "/" + queueName);

        logger.info("=== WS stream test START for '{}' queue (setup={}, queue={}) ===",
                implementationType, setupId, queueName);

        createSetupWithQueue(setupId, queueName, implementationType)
                .compose(v -> wsClient.connect(options))
                .compose(ws -> Future.succeededFuture()
                        .compose(v -> observeMessages(ws, setupId, queueName, runId, implementationType))
                        .timeout(50, TimeUnit.SECONDS)
                        .transform(TestCleanup.cleanup(ws::close)))
                .onSuccess(v -> ctx.completeNow())
                .onFailure(ctx::failNow);
    }

    private Future<Void> observeMessages(WebSocket ws, String setupId, String queueName,
            String runId, String implementationType) {
        Promise<Void> subscribed = Promise.promise();
        Promise<Set<String>> received = Promise.promise();
        Set<Integer> sequences = new HashSet<>();
        Set<String> ids = new HashSet<>();
        ws.exceptionHandler(failure -> {
            subscribed.tryFail(failure);
            received.tryFail(failure);
        });
        ws.closeHandler(v -> {
            AssertionError closed = new AssertionError("Queue WebSocket closed before all messages arrived");
            subscribed.tryFail(closed);
            received.tryFail(closed);
        });
        ws.textMessageHandler(frame -> {
            try {
                JsonObject message = new JsonObject(frame);
                String type = message.getString("type");
                if ("subscribed".equals(type)) {
                    subscribed.tryComplete();
                } else if ("error".equals(type)) {
                    throw new AssertionError(frame);
                } else if ("data".equals(type)) {
                    assertTrue(subscribed.future().succeeded(), "Message arrived before subscription");
                    JsonObject payload = message.getJsonObject("payload");
                    int seq = payload.getInteger("seq");
                    assertTrue(seq >= 1 && seq <= MESSAGE_COUNT);
                    assertEquals(marker(runId, seq), payload.getString("marker"));
                    assertTrue(sequences.add(seq), "Repeated sequence " + seq);
                    String id = message.getString("messageId");
                    assertNotNull(id);
                    assertTrue(ids.add(id), "Repeated message ID " + id);
                    if (ids.size() == MESSAGE_COUNT) {
                        received.tryComplete(Set.copyOf(ids));
                    }
                }
            } catch (RuntimeException | AssertionError failure) {
                logger.error("Invalid queue frame", failure);
                subscribed.tryFail(failure);
                received.tryFail(failure);
            }
        });

        Future<Void> sent = subscribed.future()
                .compose(v -> produceMessages(setupId, queueName, runId, implementationType));
        return Future.all(sent, received.future())
                .compose(v -> verifyStillBrowsable(setupId, queueName, received.future().result()));
    }

    /** Publishes MESSAGE_COUNT messages sequentially via the REST API, logging each send. */
    private Future<Void> produceMessages(String setupId, String queueName, String runId, String type) {
        String sendUrl = "/api/v1/queues/" + setupId + "/" + queueName + "/messages";
        Future<Void> chain = Future.succeededFuture();
        for (int i = 1; i <= MESSAGE_COUNT; i++) {
            final int seq = i;
            final String marker = marker(runId, seq);
            chain = chain.compose(v -> {
                logger.info("PRODUCER[{}]: sending message #{} (marker={})", type, seq, marker);
                JsonObject body = new JsonObject()
                        .put("payload", new JsonObject().put("marker", marker).put("seq", seq));
                return client.post(TEST_PORT, "localhost", sendUrl)
                        .putHeader("content-type", "application/json")
                        .sendJsonObject(body)
                        .map(resp -> {
                            assertEquals(200, resp.statusCode(), resp.bodyAsString());
                            logger.info("PRODUCER[{}]: message #{} accepted (HTTP {})", type, seq, resp.statusCode());
                            return (Void) null;
                        });
            });
        }
        return chain;
    }

    /** Proves the stream was non-destructive: a browse must still return all 10 messages. */
    private Future<Void> verifyStillBrowsable(String setupId, String queueName, Set<String> streamedIds) {
        return client.get(TEST_PORT, "localhost",
                        "/api/v1/queues/" + setupId + "/" + queueName + "/messages?count=50")
                .send()
                .map(resp -> {
                    assertEquals(200, resp.statusCode(), resp.bodyAsString());
                    JsonArray rows = resp.bodyAsJsonObject().getJsonArray("messages");
                    assertEquals(MESSAGE_COUNT, rows.size());
                    Set<String> browsedIds = new HashSet<>();
                    for (int index = 0; index < rows.size(); index++) {
                        Object id = rows.getJsonObject(index).getValue("id");
                        assertNotNull(id);
                        browsedIds.add(id.toString());
                    }
                    assertEquals(streamedIds, browsedIds, "Every streamed message must remain browsable");
                    return (Void) null;
                });
    }

    private Future<Void> createSetupWithQueue(String setupId, String queueName, String implementationType) {
        JsonObject setupRequest = new JsonObject()
                .put("setupId", setupId)
                .put("databaseConfig", new JsonObject()
                        .put("host", postgres.getHost())
                        .put("port", postgres.getFirstMappedPort())
                        .put("databaseName", "ws_stream_" + implementationType + "_" + System.currentTimeMillis())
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
                    logger.info("Setup '{}' created (HTTP {})", setupId, resp.statusCode());
                    return (Void) null;
                });
    }

    private static String marker(String runId, int seq) {
        return "ws-stream-" + runId + "-" + seq;
    }
}
