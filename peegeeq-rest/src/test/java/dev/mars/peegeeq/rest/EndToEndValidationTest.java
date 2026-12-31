package dev.mars.peegeeq.rest;

import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.rest.support.ControllableSetupService;
import dev.mars.peegeeq.runtime.PeeGeeQRuntime;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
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

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the REST server lifecycle and public HTTP endpoints without a database. */
@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EndToEndValidationTest {

    private static final Logger logger = LoggerFactory.getLogger(EndToEndValidationTest.class);

    private DatabaseSetupService setupService;
    private PeeGeeQRestServer server;
    private HttpClient httpClient;
    private String deploymentId;

    @BeforeAll
    void setUp(Vertx vertx, VertxTestContext testContext) {
        setupService = PeeGeeQRuntime.createDatabaseSetupService();
        RestServerConfig config = new RestServerConfig(0, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));
        server = new PeeGeeQRestServer(config, setupService);
        httpClient = vertx.createHttpClient();
        vertx.deployVerticle(server)
            .onSuccess(id -> {
                deploymentId = id;
                logger.info("Test server deployed with ID: {}", id);
                testContext.completeNow();
            })
            .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        TestCleanup.run(
            () -> httpClient == null ? Future.succeededFuture() : httpClient.close(),
            () -> {
                if (deploymentId != null) {
                    return vertx.undeploy(deploymentId);
                }
                return setupService == null ? Future.succeededFuture() : setupService.close();
            })
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    private Future<Buffer> get(int port, String path) {
        return httpClient.request(HttpMethod.GET, port, "localhost", path)
            .compose(HttpClientRequest::send)
            .compose(response -> {
                assertEquals(200, response.statusCode(), path);
                if ("/metrics".equals(path)) {
                    assertEquals("text/plain; version=0.0.4; charset=utf-8", response.getHeader("content-type"));
                }
                return response.body();
            });
    }

    @Test
    void testHealthCheckEndpoint(VertxTestContext testContext) {
        get(server.actualPort(), "/api/v1/health")
            .onSuccess(body -> testContext.verify(() -> {
                JsonObject healthResponse = body.toJsonObject();
                assertEquals("UP", healthResponse.getString("status"));
                assertTrue(healthResponse.containsKey("timestamp"));
                assertTrue(healthResponse.containsKey("uptime"));
                assertTrue(healthResponse.containsKey("version"));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    void testManagementOverviewEndpoint(VertxTestContext testContext) {
        get(server.actualPort(), "/api/v1/management/overview")
            .onSuccess(body -> testContext.verify(() -> {
                JsonObject overviewResponse = body.toJsonObject();
                assertTrue(overviewResponse.containsKey("setups"));
                assertTrue(overviewResponse.containsKey("systemStats"));
                assertTrue(overviewResponse.containsKey("timestamp"));

                JsonObject systemStats = overviewResponse.getJsonObject("systemStats");
                assertTrue(systemStats.containsKey("totalSetups"));
                assertTrue(systemStats.containsKey("totalQueues"));
                assertTrue(systemStats.containsKey("totalConsumerGroups"));
                assertTrue(systemStats.containsKey("totalEventStores"));
                assertTrue(systemStats.containsKey("uptime"));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    void testMetricsEndpoint(VertxTestContext testContext) {
        get(server.actualPort(), "/metrics")
            .onSuccess(body -> testContext.verify(() -> {
                String metricsText = body.toString();
                assertTrue(metricsText.contains("peegeeq_server_status"));
                assertTrue(metricsText.contains("process_uptime_seconds"));
                assertTrue(metricsText.contains("# HELP"));
                assertTrue(metricsText.contains("# TYPE"));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    void testManagementQueuesEndpoint(VertxTestContext testContext) {
        get(server.actualPort(), "/api/v1/management/queues")
            .onSuccess(body -> testContext.verify(() -> {
                JsonObject queuesResponse = body.toJsonObject();
                assertEquals("Queues retrieved successfully", queuesResponse.getString("message"));
                assertTrue(queuesResponse.containsKey("queueCount"));
                assertTrue(queuesResponse.containsKey("queues"));
                assertTrue(queuesResponse.containsKey("timestamp"));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    void testAllEndpointsIntegration(VertxTestContext testContext) {
        int port = server.actualPort();
        get(port, "/api/v1/health")
            .compose(health -> get(port, "/api/v1/management/overview"))
            .compose(overview -> get(port, "/metrics"))
            .onSuccess(metrics -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    void testServerStartupAndShutdown(Vertx vertx, VertxTestContext testContext) {
        RestServerConfig config = new RestServerConfig(0, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));
        PeeGeeQRestServer isolated = new PeeGeeQRestServer(config, ControllableSetupService.defaults());
        vertx.deployVerticle(isolated)
            .compose(id -> Future.succeededFuture()
                .compose(v -> get(isolated.actualPort(), "/api/v1/health"))
                .map(body -> {
                    assertEquals("UP", body.toJsonObject().getString("status"));
                    return id;
                })
                .transform(TestCleanup.cleanup(() -> vertx.undeploy(id))))
            .onSuccess(id -> testContext.verify(() -> {
                assertFalse(vertx.deploymentIDs().contains(id));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    void testConcurrentEndpointRequests(VertxTestContext testContext) {
        int port = server.actualPort();
        Future.all(get(port, "/api/v1/health"), get(port, "/api/v1/management/overview"),
                get(port, "/api/v1/management/queues"), get(port, "/metrics"))
            .onSuccess(results -> testContext.verify(() -> {
                assertEquals("UP", results.<Buffer>resultAt(0).toJsonObject().getString("status"));
                assertTrue(results.<Buffer>resultAt(1).toJsonObject().containsKey("systemStats"));
                assertTrue(results.<Buffer>resultAt(2).toJsonObject().containsKey("queues"));
                assertTrue(results.<Buffer>resultAt(3).toString().contains("peegeeq_server_status"));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }
}

