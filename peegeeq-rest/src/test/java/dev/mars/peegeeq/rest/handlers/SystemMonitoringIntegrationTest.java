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
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for System Monitoring Handler.
 * Verifies WebSocket monitoring, SSE metrics, and connection limits.
 *
 * Classification: INTEGRATION TEST
 * - Uses real PostgreSQL database (TestContainers)
 * - Uses real Vert.x HTTP server
 * - Uses real /metrics, /sse/metrics, and /ws/monitoring endpoints
 */
@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class SystemMonitoringIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(SystemMonitoringIntegrationTest.class);
    private static final int REST_PORT = 18099;

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private DatabaseSetupService setupService;
    private String deploymentId;
    private WebClient webClient;
    private WebSocketClient wsClient;

    @BeforeAll
    void setupServer(Vertx vertx, VertxTestContext testContext) {
        logger.info("=== Setting up System Monitoring Integration Test ===");

        // Configure strict monitoring limits for testing
        RestServerConfig.MonitoringConfig monitoringConfig = new RestServerConfig.MonitoringConfig(
                5, // maxConnections (low for testing)
                5, // maxConnectionsPerIp
                1, // defaultIntervalSeconds
                1, // minIntervalSeconds
                5, // maxIntervalSeconds
                5000, // idleTimeoutMs
                100, // cacheTtlMs
                0 // jitterMs (0 for predictable tests)
        );

        RestServerConfig testConfig = new RestServerConfig(REST_PORT, monitoringConfig, java.util.List.of("*"));

        // Create service and server
        setupService = PeeGeeQRuntime.createDatabaseSetupService();
        PeeGeeQRestServer server = new PeeGeeQRestServer(testConfig, setupService);

        vertx.deployVerticle(server)
                .map(id -> {
                    deploymentId = id;
                    webClient = WebClient.create(vertx);
                    wsClient = vertx.createWebSocketClient();
                    logger.info("Server deployed with ID: {}", id);
                    return (Void) null;
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        TestCleanup.run(
                () -> wsClient == null ? Future.succeededFuture() : wsClient.close(),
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
    @Order(1)
    @DisplayName("Metrics Endpoint - Should return Prometheus formatted metrics")
    void testMetricsEndpoint(VertxTestContext testContext) {
        // 1. Perform a precursor HTTP request to record HTTP metrics
        webClient.get(REST_PORT, "localhost", "/health")
                .send()
                .compose(healthResp -> {
                    assertEquals(200, healthResp.statusCode());

                    // 2. Open a WebSocket connection to trigger metrics collection and connection
                    // gauges
                    WebSocketConnectOptions wsOptions = new WebSocketConnectOptions()
                            .setPort(REST_PORT)
                            .setHost("localhost")
                            .setURI("/ws/monitoring");

                    return wsClient.connect(wsOptions);
                })
                .compose(ws -> readStats(ws, 1))
                .compose(v -> {
                    // 3. Now scrape metrics
                    return webClient.get(REST_PORT, "localhost", "/metrics").send();
                })
                .onSuccess(response -> {
                    testContext.verify(() -> {
                        assertEquals(200, response.statusCode());
                        String body = response.bodyAsString();
                        assertNotNull(body);

                        // Check for specific metrics we registered
                        assertTrue(body.contains("jvm_memory_used_bytes"),
                                "Should contain JVM memory metrics");
                        assertTrue(body.contains("peegeeq_http_requests_total"),
                                "Should contain HTTP request counter");
                        assertTrue(body.contains("peegeeq_monitoring_connections{type=\"ws\""),
                                "Should contain tagged WebSocket connections metric");
                        assertTrue(body.contains("peegeeq_monitoring_collection_duration_seconds_count"),
                                "Should contain metrics collection performance timer count");
                        assertTrue(body.contains("peegeeq_server_status"),
                                "Should contain server status gauge");

                        testContext.completeNow();
                    });
                })
                .onFailure(testContext::failNow);
    }

    @Test
    @Order(2)
    @DisplayName("WebSocket Monitoring - Should stream system stats")
    void testWebSocketMonitoring(VertxTestContext testContext) {
        // Use WebSocketClient
        WebSocketConnectOptions options = new WebSocketConnectOptions()
                .setPort(REST_PORT)
                .setHost("localhost")
                .setURI("/ws/monitoring");

        wsClient.connect(options)
                .compose(ws -> readStats(ws, 2))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    private Future<Void> readStats(WebSocket ws, int required) {
        Promise<Void> received = Promise.promise();
        AtomicInteger messageCount = new AtomicInteger();
        ws.exceptionHandler(received::tryFail);
        ws.closeHandler(v -> received.tryFail(new AssertionError("WebSocket closed before system_stats")));
        ws.textMessageHandler(message -> {
            if (received.future().isComplete()) {
                return;
            }
            try {
                JsonObject payload = new JsonObject(message);
                String type = payload.getString("type");
                if ("welcome".equals(type)) {
                    assertNotNull(payload.getString("connectionId"));
                } else if ("system_stats".equals(type)) {
                    JsonObject data = payload.getJsonObject("data");
                    assertNotNull(data);
                    assertTrue(data.containsKey("uptime"));
                    assertTrue(data.containsKey("memoryUsed"));
                    if (messageCount.incrementAndGet() >= required) {
                        received.tryComplete();
                    }
                }
            } catch (RuntimeException | AssertionError failure) {
                logger.error("Invalid monitoring message", failure);
                received.tryFail(failure);
            }
        });
        return received.future()
                .timeout(5, TimeUnit.SECONDS)
                .transform(TestCleanup.cleanup(ws::close));
    }

    @Test
    @Order(3)
    @DisplayName("SSE Metrics - Should stream metrics events")
    void testSSEMetrics(Vertx vertx, VertxTestContext testContext) {
        HttpClient client = vertx.createHttpClient();
        Future.succeededFuture()
                .compose(v -> client.request(HttpMethod.GET, REST_PORT, "localhost", "/sse/metrics?interval=1"))
                .compose(HttpClientRequest::send)
                .compose(response -> {
                    assertEquals(200, response.statusCode());
                    assertTrue(response.getHeader("Content-Type").contains("text/event-stream"));

                    Promise<Void> metrics = Promise.promise();
                    StringBuilder buffer = new StringBuilder();
                    response.exceptionHandler(metrics::tryFail);
                    response.endHandler(v -> metrics.tryFail(new AssertionError("Stream ended before metrics")));
                    response.handler(chunk -> {
                        buffer.append(chunk.toString());
                        int end;
                        while ((end = buffer.indexOf("\n\n")) != -1) {
                            String raw = buffer.substring(0, end);
                            buffer.delete(0, end + 2);
                            if (raw.startsWith("event: metrics\n")) {
                                metrics.tryComplete();
                                return;
                            }
                        }
                    });
                    return metrics.future();
                })
                .timeout(5, TimeUnit.SECONDS)
                .transform(TestCleanup.cleanup(client::close))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }
}
