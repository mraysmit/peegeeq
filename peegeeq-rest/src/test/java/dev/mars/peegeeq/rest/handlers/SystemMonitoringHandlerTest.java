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

package dev.mars.peegeeq.rest.handlers;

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
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for SystemMonitoringHandler functionality.
 *
 * Tests real-time monitoring via WebSocket and SSE endpoints:
 * - /ws/monitoring - WebSocket system monitoring stream
 * - /sse/metrics - SSE system metrics stream
 *
 * Uses TestContainers and real PeeGeeQRuntime to test actual monitoring endpoints.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-12-30
 * @version 1.0
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SystemMonitoringHandlerTest {

    private static final Logger logger = LoggerFactory.getLogger(SystemMonitoringHandlerTest.class);
    private static final int TEST_PORT = 18097;

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private DatabaseSetupService setupService;
    private WebClient client;
    private WebSocketClient wsClient;
    private HttpClient httpClient;
    private String deploymentId;
    private String testSetupId;
    private String testQueueName;

    @BeforeAll
    void setUp(Vertx vertx, VertxTestContext testContext) {
        client = WebClient.create(vertx);
        wsClient = vertx.createWebSocketClient();
        httpClient = vertx.createHttpClient();
        testSetupId = "monitoring-test-" + System.currentTimeMillis();
        testQueueName = "monitoring_test_queue";

        // Create the setup service using PeeGeeQRuntime - handles all wiring internally
        setupService = PeeGeeQRuntime.createDatabaseSetupService();

        // Deploy the REST server with monitoring enabled
        RestServerConfig testConfig = new RestServerConfig(TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), java.util.List.of("*"));
        vertx.deployVerticle(new PeeGeeQRestServer(testConfig, setupService))
            .onSuccess(id -> {
                deploymentId = id;
                testContext.completeNow();
            })
            .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        TestCleanup.run(
                () -> wsClient == null ? Future.succeededFuture() : wsClient.close(),
                () -> httpClient == null ? Future.succeededFuture() : httpClient.close(),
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
    @Order(1)
    void testCreateDatabaseSetupWithQueues(VertxTestContext testContext) {
        JsonObject setupRequest = new JsonObject()
            .put("setupId", testSetupId)
            .put("databaseConfig", new JsonObject()
                .put("host", postgres.getHost())
                .put("port", postgres.getFirstMappedPort())
                .put("databaseName", "monitoring_test_" + System.currentTimeMillis())
                .put("username", postgres.getUsername())
                .put("password", postgres.getPassword())
                .put("schema", PostgreSQLTestConstants.TEST_SCHEMA)
                .put("templateDatabase", "template0")
                .put("encoding", "UTF8"))
            .put("queues", new JsonArray()
                .add(new JsonObject()
                    .put("queueName", testQueueName)
                    .put("maxRetries", 3)
                    .put("visibilityTimeoutSeconds", 30))
                .add(new JsonObject()
                    .put("queueName", "monitoring_queue_2")
                    .put("maxRetries", 5)
                    .put("visibilityTimeoutSeconds", 60)))
            .put("eventStores", new JsonArray())
            .put("additionalProperties", new JsonObject());

        client.post(TEST_PORT, "localhost", "/api/v1/database-setup/create")
            .putHeader("content-type", "application/json")
            .timeout(30000)
            .sendJsonObject(setupRequest)
            .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                assertEquals(201, response.statusCode(), "Setup should return 201 Created");
                JsonObject body = response.bodyAsJsonObject();
                assertEquals("ACTIVE", body.getString("status"));
                testContext.completeNow();
            })));
    }

    @Test
    @Order(2)
    void testWebSocketMonitoringConnection(VertxTestContext testContext) {
        monitor(10, (ws, msg, done) -> {
            assertEquals("welcome", msg.getString("type"));
            assertNotNull(msg.getString("connectionId"), "connectionId should be present");
            assertNotNull(msg.getLong("timestamp"), "timestamp should be present");
            assertEquals("Connected to PeeGeeQ system monitoring", msg.getString("message"));
            done.tryComplete();
        }).onSuccess(v -> testContext.completeNow()).onFailure(testContext::failNow);
    }

    /**
     * Telemetry gap G3 — event-loop lag, PRODUCED per setup in core (remediation step 1,
     * 2026-08-09).
     *
     * <p>The measurement lives in {@code PeeGeeQManager}: each setup samples its OWN Vert.x —
     * the loop that carries its queue work — and this handler only reads
     * {@code getSaturationSnapshotForSetup} at collection time. The 2026-08-08 version sampled
     * the REST server's loop inside this handler, which measured the wrong loop and made
     * production depend on the collector.
     *
     * <p>This test provisions a setup, so its manager's sampler runs; the field must appear on
     * frames that see the setup, carrying per-setup attribution. Values are asserted as real
     * measurements (present, non-negative, evidenced by a sample count), never against a
     * threshold — a threshold would pin the test box, not the metric.
     */
    @Test
    @Order(3)
    void testMetricsCarryEventLoopLag(VertxTestContext testContext) {
        monitor(15, (ws, msg, done) -> {
            if (!"system_stats".equals(msg.getString("type"))) {
                return;
            }
            JsonObject probe = msg.getJsonObject("data");
            // Absence on early frames is CORRECT behaviour, twice over: frames before
            // the setup is visible have nothing to read, and frames within ~500 ms of
            // manager start precede the sampler's first tick (observed in a real run:
            // a frame 670 ms after setup creation legitimately carried no lag). The
            // contract is presence-EVENTUALLY; the VertxTestContext timeout bounds it,
            // so a deleted sampler fails this test as a timeout.
            if (probe == null
                    || probe.getInteger("totalSetups", 0) < 1
                    || probe.getNumber("eventLoopLagMs") == null) {
                return;
            }
            Number lag = probe.getNumber("eventLoopLagMs");
            assertTrue(lag.doubleValue() >= 0.0,
                "eventLoopLagMs must be a real measurement, not negative: " + lag);

            // Attribution: the per-setup array names the loop the figure came from.
            JsonArray saturation = probe.getJsonArray("saturation");
            assertNotNull(saturation, "saturation per-setup array must accompany the headline");
            assertTrue(saturation.size() >= 1, "at least the provisioned setup must report");
            JsonObject entry = saturation.getJsonObject(0);
            assertNotNull(entry.getString("setupId"), "each entry names its setup");
            assertTrue(entry.getLong("sampleCount") >= 1,
                "the figure must be backed by at least one sample: " + entry.encode());
            assertEquals(60, entry.getInteger("windowSeconds"),
                "the rolling-window length is part of the contract");
            done.tryComplete();
        }).onSuccess(v -> testContext.completeNow()).onFailure(testContext::failNow);
    }

    // testMetricsCarryNotifyQueueUsage was removed 2026-08-09: notifyQueueUsage moved to the
    // db-telemetry cluster block, where DatabaseTelemetryHandlerIntegrationTest pins it. The
    // metrics-stack review puts DB-produced signals beside the other PostgreSQL cluster
    // signals, not in the monitoring stream.

    @Test
    @Order(3)
    void testWebSocketMonitoringReceivesMetrics(VertxTestContext testContext) {
        monitor(10, (ws, msg, done) -> {
            if ("system_stats".equals(msg.getString("type"))) {
                // Verify metrics structure always present (Runtime-sourced)
                JsonObject data = msg.getJsonObject("data");
                assertNotNull(data, "Metrics data should be present");
                assertNotNull(data.getLong("timestamp"), "timestamp should be present");
                assertNotNull(data.getLong("memoryUsed"), "memoryUsed should be present");
                assertNotNull(data.getInteger("cpuCores"), "cpuCores should be present");
                assertNull(data.getString("error"), "Metrics collection failed: " + data);
                assertNotNull(data.getString("uptime"), "uptime should be present");
                JsonObject health = data.getJsonObject("subscriptionHealth");
                assertNotNull(health, "subscriptionHealth should be present in monitoring payload");
                assertNotNull(health.getInteger("active"), "subscriptionHealth.active should be present");
                assertNotNull(health.getInteger("paused"), "subscriptionHealth.paused should be present");
                assertNotNull(health.getInteger("dead"), "subscriptionHealth.dead should be present");
                assertNotNull(health.getInteger("cancelled"), "subscriptionHealth.cancelled should be present");
                assertNotNull(health.getInteger("total"), "subscriptionHealth.total should be present");
                assertNotNull(health.getInteger("topics"), "subscriptionHealth.topics should be present");

                done.tryComplete();
            }
        }).onSuccess(v -> testContext.completeNow()).onFailure(testContext::failNow);
    }

    @Test
    @Order(4)
    void testWebSocketMonitoringPingPong(VertxTestContext testContext) {
        monitor(10, (ws, msg, done) -> {
            if ("welcome".equals(msg.getString("type"))) {
                // Send ping
                JsonObject ping = new JsonObject()
                    .put("type", "ping")
                    .put("id", "test-ping-monitoring-123");
                ws.writeTextMessage(ping.encode()).onFailure(done::tryFail);
            } else if ("pong".equals(msg.getString("type"))) {
                assertEquals("test-ping-monitoring-123", msg.getString("id"));
                assertNotNull(msg.getLong("timestamp"));
                done.tryComplete();
            }
        }).onSuccess(v -> testContext.completeNow()).onFailure(testContext::failNow);
    }

    @Test
    @Order(5)
    void testWebSocketMonitoringConfigure(VertxTestContext testContext) {
        monitor(10, (ws, msg, done) -> {
            if ("welcome".equals(msg.getString("type"))) {
                // Send configure message
                JsonObject configure = new JsonObject()
                    .put("type", "configure")
                    .put("interval", 10);
                ws.writeTextMessage(configure.encode()).onFailure(done::tryFail);
            } else if ("configured".equals(msg.getString("type"))) {
                assertEquals(10, msg.getInteger("interval"));
                assertNotNull(msg.getLong("timestamp"));
                done.tryComplete();
            }
        }).onSuccess(v -> testContext.completeNow()).onFailure(testContext::failNow);
    }

    @Test
    @Order(6)
    void testWebSocketMonitoringRefresh(VertxTestContext testContext) {
        AtomicInteger metricsCount = new AtomicInteger();
        monitor(5, (ws, msg, done) -> {
            if ("system_stats".equals(msg.getString("type"))) {
                if (metricsCount.incrementAndGet() == 1) {
                    // Wait for the initial stats before asking for the next sample.
                    ws.writeTextMessage(new JsonObject().put("type", "refresh").encode())
                            .onFailure(done::tryFail);
                } else {
                    assertNotNull(msg.getJsonObject("data"));
                    done.tryComplete();
                }
            }
        }).onSuccess(v -> testContext.completeNow()).onFailure(testContext::failNow);
    }

    @Test
    @Order(7)
    void testSSEMetricsConnection(VertxTestContext testContext) {
        readSseEvent("/sse/metrics", "connected", 5)
                .onSuccess(event -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @Test
    @Order(8)
    void testSSEMetricsWithInterval(VertxTestContext testContext) {
        readSseEvent("/sse/metrics?interval=2&heartbeat=10", "metrics", 10)
                .onSuccess(event -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @Test
    @Order(9)
    void testWebSocketMonitoringInvalidCommand(VertxTestContext testContext) {
        monitor(10, (ws, msg, done) -> {
            if ("welcome".equals(msg.getString("type"))) {
                // Send invalid command
                JsonObject invalid = new JsonObject()
                    .put("type", "invalid_command_type");
                ws.writeTextMessage(invalid.encode()).onFailure(done::tryFail);
            } else if ("error".equals(msg.getString("type"))) {
                assertNotNull(msg.getString("message"));
                assertTrue(msg.getString("message").contains("Unknown command type"));
                done.tryComplete();
            }
        }).onSuccess(v -> testContext.completeNow()).onFailure(testContext::failNow);
    }

    @Test
    @Order(10)
    void testWebSocketMonitoringInvalidInterval(VertxTestContext testContext) {
        monitor(10, (ws, msg, done) -> {
            if ("welcome".equals(msg.getString("type"))) {
                // Send configure with out-of-bounds interval (too small)
                JsonObject configure = new JsonObject()
                    .put("type", "configure")
                    .put("interval", 0);  // Invalid: below minimum
                ws.writeTextMessage(configure.encode()).onFailure(done::tryFail);
            } else if ("error".equals(msg.getString("type"))) {
                assertNotNull(msg.getString("message"));
                assertTrue(msg.getString("message").contains("Invalid interval"));
                done.tryComplete();
            }
        }).onSuccess(v -> testContext.completeNow()).onFailure(testContext::failNow);
    }

    // ── §8.1 regression: totalConnections must never go negative ──────────────

    @Test
    @Order(11)
    @Tag("regression")
    void testActiveConnectionCountNeverNegativeAcrossLifecycle(Vertx vertx, VertxTestContext testContext) {
        // Both the exception and close callbacks can run for one reset.
        // The session counter must include the new observer exactly once.
        resetConnections(vertx, "/ws/monitoring", 101)
                .compose(v -> observeSessions())
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    // ── §8.2 regression: messagesPerSecond must be a delta rate, not a lifetime average ──

    @Test
    @Order(12)
    @Tag("regression")
    void testMessagesPerSecondIsZeroWhenPendingCountUnchangedBetweenTicks(VertxTestContext testContext) {
        List<Future<?>> sends = new ArrayList<>();
        for (int seq = 1; seq <= 5; seq++) {
            sends.add(client.post(TEST_PORT, "localhost",
                            "/api/v1/queues/" + testSetupId + "/" + testQueueName + "/messages")
                    .putHeader("content-type", "application/json")
                    .timeout(10000)
                    .sendJsonObject(new JsonObject()
                            .put("payload", new JsonObject().put("seq", seq).put("source", "regression-8.2"))
                            .put("headers", new JsonObject().put("test", "true")))
                    .map(response -> {
                        assertEquals(200, response.statusCode(), response.bodyAsString());
                        return response;
                    }));
        }

        AtomicInteger statsTick = new AtomicInteger();
        AtomicBoolean configured = new AtomicBoolean();
        Future.join(sends)
                .compose(v -> monitor(15, (ws, msg, done) -> {
                    String type = msg.getString("type");
                    if ("welcome".equals(type)) {
                        ws.writeTextMessage(new JsonObject()
                                .put("type", "configure").put("interval", 2).encode())
                                .onFailure(done::tryFail);
                    } else if ("configured".equals(type)) {
                        configured.set(true);
                    } else if ("system_stats".equals(type) && configured.getAcquire()) {
                        JsonObject data = msg.getJsonObject("data");
                        assertNull(data.getString("error"), data::encode);
                        // A cached sample can precede the first collection after the five sends.
                        if (statsTick.getAcquire() == 0 && data.getLong("totalPendingMessages", -1L) == 0L) {
                            return;
                        }
                        assertEquals(5L, data.getLong("totalPendingMessages"), data::encode);
                        if (statsTick.incrementAndGet() == 2) {
                            assertEquals(0.0, data.getDouble("messagesPerSecond"), 0.01,
                                    "Five pending messages with no change must produce a zero rate");
                            done.tryComplete();
                        }
                    }
                }))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    // ── SSE disconnect log-level regression (renumbered from 11 → 13) ────────

    @Test
    @Order(13)
    void testSseClientDisconnectLogsDebugNotError(VertxTestContext testContext) {
        ch.qos.logback.classic.Logger handlerLogger = (ch.qos.logback.classic.Logger)
                LoggerFactory.getLogger(SystemMonitoringHandler.class);
        Promise<String> disconnected = Promise.promise();
        ListAppender<ILoggingEvent> capture = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                super.append(event);
                String text = event.getFormattedMessage();
                if (text.startsWith("SSE monitoring disconnected: ")) {
                    disconnected.tryComplete(text);
                }
            }
        };
        capture.start();
        handlerLogger.addAppender(capture);

        readSseEvent("/sse/metrics", "connected", 5)
                .compose(event -> disconnected.future().timeout(5, TimeUnit.SECONDS)
                        .map(log -> {
                            String id = new JsonObject(event.substring(event.indexOf("data: ") + 6))
                                    .getString("connectionId");
                            assertEquals("SSE monitoring disconnected: " + id, log);
                            return event;
                        }))
                .transform(TestCleanup.cleanup(() -> {
                    handlerLogger.detachAppender(capture);
                    capture.stop();
                    return Future.succeededFuture();
                }))
                .onSuccess(v -> testContext.verify(() -> {
                    assertNoSseErrors(capture);
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    // ── §8.1 (SSE variant): abrupt SSE disconnect must not drive the shared
    //     connection counter negative via double cleanup ────────────────────────

    @Test
    @Order(14)
    @Tag("regression")
    void testSseAbruptDisconnectKeepsConnectionCountNonNegative(Vertx vertx, VertxTestContext testContext) {
        // SSE and WebSocket sessions contribute to the same counter.
        ch.qos.logback.classic.Logger handlerLogger = (ch.qos.logback.classic.Logger)
                LoggerFactory.getLogger(SystemMonitoringHandler.class);
        ListAppender<ILoggingEvent> capture = new ListAppender<>();
        capture.start();
        handlerLogger.addAppender(capture);

        resetConnections(vertx, "/sse/metrics", 200)
                .compose(v -> observeSessions())
                .transform(TestCleanup.cleanup(() -> {
                    handlerLogger.detachAppender(capture);
                    capture.stop();
                    return Future.succeededFuture();
                }))
                .onSuccess(v -> testContext.verify(() -> {
                    assertNoSseErrors(capture);
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    private static void assertNoSseErrors(ListAppender<ILoggingEvent> capture) {
        List<String> errors = capture.list.stream()
                .filter(e -> e.getLevel().equals(Level.ERROR))
                .map(ILoggingEvent::getFormattedMessage)
                .filter(text -> text.contains("SSE error for") || text.contains("Error sending SSE"))
                .toList();
        assertTrue(errors.isEmpty(), "Client disconnect logged at ERROR level: " + errors);
    }

    private Future<Void> resetConnections(Vertx vertx, String path, int expectedStatus) {
        String headers = path.equals("/ws/monitoring")
                ? "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"
                : "Accept: text/event-stream\r\n";
        String request = "GET " + path + " HTTP/1.1\r\nHost: localhost:" + TEST_PORT + "\r\n" + headers + "\r\n";
        List<Future<?>> resets = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            resets.add(vertx.executeBlocking(() -> {
                try (java.net.Socket socket = new java.net.Socket("localhost", TEST_PORT)) {
                    socket.setSoLinger(true, 0); // Send a TCP reset when the socket closes.
                    socket.setSoTimeout(5000);
                    socket.getOutputStream().write(request.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    var in = socket.getInputStream();
                    StringBuilder response = new StringBuilder();
                    while (response.indexOf("\r\n\r\n") < 0) {
                        int next = in.read();
                        assertNotEquals(-1, next, "Connection ended before the response headers");
                        response.append((char) next);
                    }
                    assertTrue(response.toString().startsWith("HTTP/1.1 " + expectedStatus + " "), response::toString);
                }
                return null;
            }, false));
        }
        return Future.join(resets).mapEmpty();
    }

    // ── Recovery: malformed / unknown WS commands are reported and the stream survives ──

    @Test
    @Order(15)
    @Tag("regression")
    void testMalformedAndUnknownCommandsAreReportedAndStreamSurvives(VertxTestContext testContext) {
        // A monitoring client can send garbage (non-JSON) or an unknown command type.
        // The handler must (1) contain the decode/dispatch failure so no exception escapes
        // to the event loop, (2) reply with a structured {"type":"error", ...} message,
        // (3) keep the connection open so metrics keep streaming, and (4) NOT log malformed
        // client input at ERROR with a stack trace (that is client error, not a server fault).
        // This proves recovery happens quietly at the boundary — not by throwing (and logging)
        // exceptions everywhere.

        ch.qos.logback.classic.Logger handlerLogger = (ch.qos.logback.classic.Logger)
                LoggerFactory.getLogger(SystemMonitoringHandler.class);
        ListAppender<ILoggingEvent> capture = new ListAppender<>();
        capture.start();
        handlerLogger.addAppender(capture);
        AtomicInteger errorsSeen = new AtomicInteger();
        AtomicBoolean configured = new AtomicBoolean();

        monitor(15, (ws, msg, done) -> {
            switch (msg.getString("type", "")) {
                case "welcome" -> ws.writeTextMessage("this-is-not-json").onFailure(done::tryFail);
                case "error" -> {
                    int seen = errorsSeen.incrementAndGet();
                    assertNotNull(msg.getString("message"), "error response must carry a human-readable message");
                    if (seen == 1) {
                        ws.writeTextMessage(new JsonObject().put("type", "bogus-command").encode())
                                .onFailure(done::tryFail);
                    } else if (seen == 2) {
                        ws.writeTextMessage(new JsonObject().put("type", "configure").put("interval", 1).encode())
                                .onFailure(done::tryFail);
                    } else {
                        fail("Unexpected error after valid configure: " + msg);
                    }
                }
                case "configured" -> configured.set(true);
                case "system_stats" -> {
                    if (configured.getAcquire()) {
                        assertEquals(2, errorsSeen.getAcquire(), "Both invalid commands must be rejected");
                        done.tryComplete();
                    }
                }
                default -> { /* Ignore unrelated management events. */ }
            }
        }).transform(TestCleanup.cleanup(() -> {
            handlerLogger.detachAppender(capture);
            capture.stop();
            return Future.succeededFuture();
        })).onSuccess(v -> testContext.verify(() -> {
            List<ILoggingEvent> errors = capture.list.stream()
                    .filter(e -> e.getLevel().equals(Level.ERROR)).toList();
            assertFalse(errors.stream().anyMatch(e ->
                            e.getFormattedMessage().contains("Error handling WebSocket command")),
                    "Malformed input logged at ERROR level: " + errors);
            testContext.completeNow();
        })).onFailure(testContext::failNow);
    }

    // ── Recovery: connect/disconnect churn restores the baseline connection count ──

    @Test
    @Order(16)
    @Tag("regression")
    void testConnectDisconnectChurnRestoresBaselineConnectionCount(VertxTestContext testContext) {
        Future<Void> chain = Future.succeededFuture();
        for (int i = 0; i < 6; i++) {
            chain = chain.compose(v -> monitor(5, (ws, msg, done) -> {
                if ("welcome".equals(msg.getString("type"))) {
                    done.tryComplete();
                }
            }));
        }
        chain.compose(v -> observeSessions())
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    // ── Reconnection: a returning client is accepted cleanly with fresh state ──
    //
    // This handler has NO session-resume protocol — no Last-Event-ID, no reconnect token,
    // no session restore. generateConnectionId() is a monotonic counter and every connect
    // is independent. So "reconnection" here means: after a client drops, it can reconnect
    // and the server serves it cleanly — a NEW connectionId, metrics resume, and the dropped
    // connection is fully cleaned up so the counter does not drift.

    @Test
    @Order(17)
    @Tag("regression")
    void testWebSocketReconnectAfterDropResumesWithFreshSession(VertxTestContext testContext) {
        AtomicReference<String> firstId = new AtomicReference<>();
        monitor(10, (ws, msg, done) -> {
            if ("welcome".equals(msg.getString("type"))) {
                assertNotNull(msg.getString("connectionId"));
                firstId.set(msg.getString("connectionId"));
                done.tryComplete();
            }
        }).compose(v -> observeSessions(firstId.getAcquire()))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    private Future<Void> observeSessions() {
        return observeSessions(null);
    }

    private Future<Void> observeSessions(String firstId) {
        AtomicBoolean configured = new AtomicBoolean();
        AtomicInteger samples = new AtomicInteger();
        return monitor(12, (ws, msg, done) -> {
            String type = msg.getString("type");
            if ("welcome".equals(type)) {
                if (firstId != null) {
                    String secondId = msg.getString("connectionId");
                    assertNotNull(secondId, "reconnect must receive a welcome carrying a connectionId");
                    assertNotEquals(firstId, secondId,
                            "reconnect must get a fresh connectionId, not reuse the dropped one");
                    // connectionId is allocated from a monotonic counter, so the
                    // reconnect's id must be strictly newer than the dropped one.
                    long firstNum = Long.parseLong(firstId.substring("monitoring-".length()));
                    long secondNum = Long.parseLong(secondId.substring("monitoring-".length()));
                    assertTrue(secondNum > firstNum,
                            "reconnect connectionId (" + secondId + ") must be strictly newer than " +
                            "the dropped one (" + firstId + ")");
                }
                ws.writeTextMessage(new JsonObject().put("type", "configure").put("interval", 1).encode())
                        .onFailure(done::tryFail);
            } else if ("configured".equals(type)) {
                configured.set(true);
            } else if ("system_stats".equals(type) && configured.getAcquire()) {
                // Check a subsequent tick after the connection's initial sample.
                int sessions = msg.getJsonObject("data").getInteger("monitoringSessions", -1);
                assertTrue(sessions >= 1, "The observer must be counted: " + sessions);
                if (samples.incrementAndGet() == 2) {
                    assertEquals(1, sessions, "Only the new observer should remain open");
                    done.tryComplete();
                }
            }
        });
    }

    @Test
    @Order(18)
    @Tag("regression")
    void testSseReconnectResumesWithFreshEventNumbering(VertxTestContext testContext) {
        // SSE has no Last-Event-ID resume here, so a reconnect is a brand-new stream. Verify a
        // client can drop an SSE stream and reopen it cleanly: the reopened stream resumes
        // delivering metric events, and its event ids start fresh at 1 (per-connection eventId —
        // no stale numbering leaked from the dropped stream).

        readSseEvent("/sse/metrics", "metrics", 10)
                .compose(first -> {
                    assertTrue(first.contains("id: "), "First stream has no event ID: " + first);
                    return readSseEvent("/sse/metrics", "metrics", 10);
                })
                .onSuccess(event -> testContext.verify(() -> {
                    assertTrue(event.contains("id: 1\n"), "Reopened stream must start at ID 1: " + event);
                    assertTrue(event.contains("data:"), "Reopened stream must include metrics: " + event);
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @FunctionalInterface
    private interface MonitoringMessageHandler {
        void accept(WebSocket socket, JsonObject message, Promise<Void> done);
    }

    private Future<Void> monitor(int timeoutSeconds, MonitoringMessageHandler handler) {
        WebSocketConnectOptions options = new WebSocketConnectOptions()
                .setHost("localhost").setPort(TEST_PORT).setURI("/ws/monitoring");
        return wsClient.connect(options).compose(ws -> {
            Promise<Void> done = Promise.promise();
            ws.exceptionHandler(done::tryFail);
            ws.closeHandler(v -> done.tryFail(new AssertionError("WebSocket closed before expected frame")));
            ws.textMessageHandler(message -> {
                if (done.future().isComplete()) {
                    return;
                }
                try {
                    handler.accept(ws, new JsonObject(message), done);
                } catch (RuntimeException | AssertionError failure) {
                    logger.error("Invalid monitoring message", failure);
                    done.tryFail(failure);
                }
            });
            return done.future()
                    .timeout(timeoutSeconds, TimeUnit.SECONDS)
                    .transform(TestCleanup.cleanup(ws::close));
        });
    }

    private Future<String> readSseEvent(String path, String eventName, int timeoutSeconds) {
        return httpClient.request(HttpMethod.GET, TEST_PORT, "localhost", path)
                .compose(request -> request.putHeader("Accept", "text/event-stream").send())
                .compose(response -> Future.succeededFuture().compose(v -> {
                    assertEquals(200, response.statusCode(), "SSE endpoint should return 200");
                    String contentType = response.getHeader("Content-Type");
                    assertTrue(contentType != null && contentType.contains("text/event-stream"),
                            "Content-Type should be text/event-stream");
                    Promise<String> event = Promise.promise();
                    StringBuilder buffer = new StringBuilder();
                    response.exceptionHandler(event::tryFail);
                    response.endHandler(end -> event.tryFail("Stream ended before event " + eventName));
                    response.handler(chunk -> {
                        buffer.append(chunk.toString());
                        int end;
                        while ((end = buffer.indexOf("\n\n")) >= 0) {
                            String raw = buffer.substring(0, end);
                            buffer.delete(0, end + 2);
                            if (raw.startsWith("event: " + eventName + "\n")) {
                                event.tryComplete(raw);
                                return;
                            }
                        }
                    });
                    return event.future();
                }).timeout(timeoutSeconds, TimeUnit.SECONDS)
                  .transform(TestCleanup.cleanup(response.request().connection()::close)));
    }

    // Finding 19: a non-numeric SSE parameter was replaced by the default and the stream opened
    // with 200, so the client could not tell that its setting was ignored.

    @Test
    @Order(19)
    void sseMetricsRefusesANonNumericInterval(Vertx vertx, VertxTestContext testContext) {
        assertSseParameterRefused(vertx, testContext, "/sse/metrics?interval=abc", "interval");
    }

    @Test
    @Order(20)
    void sseMetricsRefusesANonNumericHeartbeat(Vertx vertx, VertxTestContext testContext) {
        assertSseParameterRefused(vertx, testContext, "/sse/metrics?heartbeat=ten", "heartbeat");
    }

    /**
     * The status is checked when the headers arrive: an accepted stream never ends, so reading
     * its body would wait for the test timeout instead of failing with the status.
     */
    private void assertSseParameterRefused(Vertx vertx, VertxTestContext testContext, String path, String parameter) {
        HttpClient sseClient = vertx.createHttpClient();
        sseClient.request(HttpMethod.GET, TEST_PORT, "localhost", path)
                .compose(request -> request.send())
                .compose(response -> response.statusCode() == 400
                        ? response.body()
                        : io.vertx.core.Future.<io.vertx.core.buffer.Buffer>failedFuture(new AssertionError(
                                "a non-numeric " + parameter + " must be refused with 400, got " + response.statusCode())))
                .transform(TestCleanup.cleanup(sseClient::close))
                .onSuccess(body -> testContext.verify(() -> {
                    assertTrue(body.toString().contains(parameter), "the refusal must name the parameter: " + body);
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

}
