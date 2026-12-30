package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.setup.DatabaseSetupResult;
import dev.mars.peegeeq.api.setup.DatabaseSetupStatus;
import dev.mars.peegeeq.rest.PeeGeeQRestServer;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.rest.support.ControllableSetupService;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import dev.mars.peegeeq.test.vertx.TestCleanup;

/**
 * TDD error-path tests for ManagementApiHandler.
 *
 * Deploys PeeGeeQRestServer with a ControllableSetupService test double.
 * No database. No Testcontainers. The HTTP server is real; only the service is controlled.
 *
 * Read paths propagate failures (finding 2): the queue, consumer-group and event-store listings
 * answer 503 when the service fails, and leave out only a setup removed while it was listed.
 *
 * Port 18112: class-level server with defaults() — used by C1 (overview), C2 (queues),
 *             C4 (createQueue body missing), C7 (deleteQueue), C8 (updateQueue).
 * Port 18129: per-test inline servers — used by C3, C5, C6 (custom service configurations).
 */
@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManagementApiHandlerErrorTest {

    private static final int TEST_PORT = 18112;
    private static final int AUX_PORT = 18129;

    private static final Logger logger = LoggerFactory.getLogger(ManagementApiHandlerErrorTest.class);

    private String deploymentId;
    private WebClient webClient;

    @BeforeAll
    void deployServer(Vertx vertx, VertxTestContext testContext) {
        RestServerConfig config = new RestServerConfig(
                TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));

        vertx.deployVerticle(new PeeGeeQRestServer(config, ControllableSetupService.defaults()))
                .onComplete(testContext.succeeding(id -> testContext.verify(() -> {
                    deploymentId = id;
                    webClient = WebClient.create(vertx);
                    testContext.completeNow();
                })));
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        (deploymentId != null ? vertx.undeploy(deploymentId) : Future.<Void>succeededFuture())
                .onComplete(testContext.succeeding(v -> testContext.completeNow()));
    }

    // =========================================================================
    // C1  getSystemOverview with no setups returns 200 with empty setups array
    //
    // defaults() service returns Set.of() from getAllActiveSetupIds().
    // Handler composes to an empty JsonArray and returns 200.
    // Route: GET /api/v1/management/overview
    // RED means: handler crashes on empty result or returns wrong status.
    // =========================================================================

    @Test
    void getOverview_noSetups_returns200(VertxTestContext testContext) {
        webClient.get(TEST_PORT, "localhost", "/api/v1/management/overview")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C2  getQueues with no setups returns 200 with empty queues array
    //
    // defaults() service returns Set.of(). getRealQueues() returns empty array.
    // Route: GET /api/v1/management/queues
    // RED means: handler crashes on empty result or returns wrong status.
    // =========================================================================

    @Test
    void getQueues_noSetups_returns200(VertxTestContext testContext) {
        webClient.get(TEST_PORT, "localhost", "/api/v1/management/queues")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode());
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C3  getSystemOverview where getAllActiveSetupIds fails returns 503
    //
    // getSystemOverview calls getAllActiveSetupIds() directly and composes on it.
    // Unlike getRealQueues/ConsumerGroups/EventStores, it does NOT absorb failures
    // with .transform — onFailure(503) fires.
    // Per-test server with alwaysFailing("service down").
    // Route: GET /api/v1/management/overview
    // RED means: handler silently absorbs the failure and returns 200 instead of 503.
    // =========================================================================

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.rest.handlers.ManagementApiHandler",
            message = "Error getting system overview: service down",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = RuntimeException.class)
    @ExpectedErrorLog(
            logger = "io.vertx.ext.web.handler.LoggerHandler",
            message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void getOverview_serviceFails_returns503(Vertx vertx, VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C3: getSystemOverview service failure → 503) ---");
        ControllableSetupService svc = ControllableSetupService.alwaysFailing("service down");
        RestServerConfig config = new RestServerConfig(
                AUX_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));

        vertx.deployVerticle(new PeeGeeQRestServer(config, svc))
                .compose(auxId ->
                        webClient.get(AUX_PORT, "localhost", "/api/v1/management/overview")
                                .send()
                                .transform(TestCleanup.cleanup(() -> vertx.undeploy(auxId))))
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(503, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C4  createQueue with missing body returns 400
    //
    // ctx.body().asJsonObject() returns null; ConfigParser.getSetupId(null, null)
    // throws NullPointerException caught by catch(Exception) → 400.
    // Route: POST /api/v1/management/queues
    // RED means: handler crashes without sending a response.
    // =========================================================================

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.rest.handlers.ManagementApiHandler",
            message = "Error parsing create queue request",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = NullPointerException.class)
    void createQueue_missingBody_returns400(VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C1: createQueue missing body → 400, NullPointerException) ---");
        webClient.post(TEST_PORT, "localhost", "/api/v1/management/queues")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(400, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C5  createQueue where addQueue fails with "Setup not found" returns 404
    //
    // Per-test server: the handler checks cause.getMessage().contains("Setup not found").
    // RED means: handler returns 503  message-based check not triggering.
    // =========================================================================

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.rest.handlers.ManagementApiHandler",
            message = "Error creating queue 'test-q' in setup 'test-setup': Setup not found: test-setup",
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void createQueue_serviceFailsWithSetupNotFound_returns404(Vertx vertx, VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C2: createQueue Setup not found → 404, RuntimeException) ---");
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withAddQueue((id, cfg) -> Future.failedFuture(new RuntimeException("Setup not found: " + id)));
        RestServerConfig config = new RestServerConfig(
                AUX_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));

        JsonObject body = JsonObject.of("queueName", "test-q", "setup", "test-setup");

        vertx.deployVerticle(new PeeGeeQRestServer(config, svc))
                .compose(auxId ->
                        webClient.post(AUX_PORT, "localhost", "/api/v1/management/queues")
                                .putHeader("Content-Type", "application/json")
                                .sendJsonObject(body)
                                .transform(TestCleanup.cleanup(() -> vertx.undeploy(auxId))))
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(404, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C6  createQueue where addQueue fails with unrelated error returns 503
    //
    // Per-test server: the failure message does not contain "Setup not found"  503.
    // RED means: handler returns 404 (wrong branch) or 400.
    // =========================================================================

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.rest.handlers.ManagementApiHandler",
            message = "Error creating queue 'test-q' in setup 'test-setup': database connection failed",
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    @ExpectedErrorLog(
            logger = "io.vertx.ext.web.handler.LoggerHandler",
            message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void createQueue_serviceFails_returns503(Vertx vertx, VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C3: createQueue service failure → 503, RuntimeException) ---");
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withAddQueue((id, cfg) -> Future.failedFuture(new RuntimeException("database connection failed")));
        RestServerConfig config = new RestServerConfig(
                AUX_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));

        JsonObject body = JsonObject.of("queueName", "test-q", "setup", "test-setup");

        vertx.deployVerticle(new PeeGeeQRestServer(config, svc))
                .compose(auxId ->
                        webClient.post(AUX_PORT, "localhost", "/api/v1/management/queues")
                                .putHeader("Content-Type", "application/json")
                                .sendJsonObject(body)
                                .transform(TestCleanup.cleanup(() -> vertx.undeploy(auxId))))
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(503, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C7  deleteQueue where queue is not in setup factory map returns 404
    //
    // defaults() service returns ACTIVE setup with empty queue factory map.
    // getSetupResult  ACTIVE, getQueueFactories().get("test-q") = null
    //  ResponseException(404)  sendError(ctx, 404).
    // Route: DELETE /api/v1/management/queues/:setupId/:queueName
    // RED means: handler returns 200 or 503 instead of 404.
    // =========================================================================

    @Test
    void deleteQueue_queueNotFound_returns404(VertxTestContext testContext) {
        webClient.delete(TEST_PORT, "localhost", "/api/v1/management/queues/setup1/test-q")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(404, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C8  updateQueue where queue is not in setup factory map returns 404
    //
    // Same service condition as C4 but via PUT.
    // Route: PUT /api/v1/management/queues/:setupId/:queueName
    // RED means: handler returns 200 or wrong status.
    // =========================================================================

    @Test
    void updateQueue_queueNotFound_returns404(VertxTestContext testContext) {
        webClient.put(TEST_PORT, "localhost", "/api/v1/management/queues/setup1/test-q")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(404, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C9  pauseConsumerGroup where setup is not ACTIVE returns 404
    //
    // Per-test server: getSetupResult returns FAILED status.
    // Handler detects non-ACTIVE via ResponseException(404).
    // Route: POST /api/v1/management/consumer-groups/:setupId/:queueName/:groupName/pause
    // =========================================================================

    @Test
    void pauseConsumerGroup_setupNotActive_returns404(Vertx vertx, VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C9: pauseConsumerGroup setup not ACTIVE → 404, ResponseException) ---");
        DatabaseSetupResult failedResult = new DatabaseSetupResult(
                "test-setup", Map.of(), Map.of(), DatabaseSetupStatus.FAILED);
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withGetSetupResult(id -> Future.succeededFuture(failedResult));
        RestServerConfig config = new RestServerConfig(
                AUX_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));

        vertx.deployVerticle(new PeeGeeQRestServer(config, svc))
                .compose(auxId ->
                        webClient.post(AUX_PORT, "localhost",
                                        "/api/v1/management/consumer-groups/test-setup/test-queue/test-group/pause")
                                .send()
                                .transform(TestCleanup.cleanup(() -> vertx.undeploy(auxId))))
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(404, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C10  pauseConsumerGroup where subscription service is null returns 503
    //
    // defaults() service: getSubscriptionServiceForSetup returns null.
    // Handler detects null via ResponseException(503).
    // Route: POST /api/v1/management/consumer-groups/:setupId/:queueName/:groupName/pause
    // Uses class-level TEST_PORT server (defaults()).
    // =========================================================================

    @Test
    @ExpectedErrorLog(
            logger = "io.vertx.ext.web.handler.LoggerHandler",
            message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void pauseConsumerGroup_subscriptionServiceUnavailable_returns503(VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C10: pauseConsumerGroup subscription service null → 503, ResponseException) ---");
        webClient.post(TEST_PORT, "localhost",
                        "/api/v1/management/consumer-groups/setup1/test-queue/test-group/pause")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(503, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C11  resumeConsumerGroup where setup is not ACTIVE returns 404
    //
    // Per-test server: getSetupResult returns FAILED status.
    // Route: POST /api/v1/management/consumer-groups/:setupId/:queueName/:groupName/resume
    // =========================================================================

    @Test
    void resumeConsumerGroup_setupNotActive_returns404(Vertx vertx, VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C11: resumeConsumerGroup setup not ACTIVE → 404, ResponseException) ---");
        DatabaseSetupResult failedResult = new DatabaseSetupResult(
                "test-setup", Map.of(), Map.of(), DatabaseSetupStatus.FAILED);
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withGetSetupResult(id -> Future.succeededFuture(failedResult));
        RestServerConfig config = new RestServerConfig(
                AUX_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));

        vertx.deployVerticle(new PeeGeeQRestServer(config, svc))
                .compose(auxId ->
                        webClient.post(AUX_PORT, "localhost",
                                        "/api/v1/management/consumer-groups/test-setup/test-queue/test-group/resume")
                                .send()
                                .transform(TestCleanup.cleanup(() -> vertx.undeploy(auxId))))
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(404, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C12  resumeConsumerGroup where subscription service is null returns 503
    //
    // defaults() service: getSubscriptionServiceForSetup returns null.
    // Route: POST /api/v1/management/consumer-groups/:setupId/:queueName/:groupName/resume
    // Uses class-level TEST_PORT server (defaults()).
    // =========================================================================

    @Test
    @ExpectedErrorLog(
            logger = "io.vertx.ext.web.handler.LoggerHandler",
            message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void resumeConsumerGroup_subscriptionServiceUnavailable_returns503(VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C12: resumeConsumerGroup subscription service null → 503, ResponseException) ---");
        webClient.post(TEST_PORT, "localhost",
                        "/api/v1/management/consumer-groups/setup1/test-queue/test-group/resume")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(503, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C13  backfillConsumerGroup where setup is not ACTIVE returns 404
    //
    // Per-test server: getSetupResult returns FAILED status.
    // Route: POST /api/v1/management/consumer-groups/:setupId/:queueName/:groupName/backfill
    // =========================================================================

    @Test
    void backfillConsumerGroup_setupNotActive_returns404(Vertx vertx, VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C13: backfillConsumerGroup setup not ACTIVE → 404, ResponseException) ---");
        DatabaseSetupResult failedResult = new DatabaseSetupResult(
                "test-setup", Map.of(), Map.of(), DatabaseSetupStatus.FAILED);
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withGetSetupResult(id -> Future.succeededFuture(failedResult));
        RestServerConfig config = new RestServerConfig(
                AUX_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));

        vertx.deployVerticle(new PeeGeeQRestServer(config, svc))
                .compose(auxId ->
                        webClient.post(AUX_PORT, "localhost",
                                        "/api/v1/management/consumer-groups/test-setup/test-queue/test-group/backfill")
                                .send()
                                .transform(TestCleanup.cleanup(() -> vertx.undeploy(auxId))))
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(404, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // C14  backfillConsumerGroup where subscription service is null returns 503
    //
    // defaults() service: getSubscriptionServiceForSetup returns null.
    // Route: POST /api/v1/management/consumer-groups/:setupId/:queueName/:groupName/backfill
    // Uses class-level TEST_PORT server (defaults()).
    // =========================================================================

    @Test
    @ExpectedErrorLog(
            logger = "io.vertx.ext.web.handler.LoggerHandler",
            message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void backfillConsumerGroup_subscriptionServiceUnavailable_returns503(VertxTestContext testContext) {
        logger.info("--- EXPECTED ERROR (C14: backfillConsumerGroup subscription service null → 503, ResponseException) ---");
        webClient.post(TEST_PORT, "localhost",
                        "/api/v1/management/consumer-groups/setup1/test-queue/test-group/backfill")
                .send()
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(503, response.statusCode());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    // =========================================================================
    // Finding 2: a failed read is a failure, never an empty list answered 200.
    // Finding 12: a failure that is not "setup not found" is not answered 404,
    // an update that applies nothing does not report success, and a delete
    // reports the outcome of the queue close.
    // =========================================================================

    private static final String MANAGEMENT_LOGGER = "dev.mars.peegeeq.rest.handlers.ManagementApiHandler";

    @Test
    @ExpectedErrorLog(logger = MANAGEMENT_LOGGER, message = "Error retrieving queues",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = RuntimeException.class)
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void getQueues_serviceFails_returns503(Vertx vertx, VertxTestContext testContext) {
        expectStatus(vertx, ControllableSetupService.alwaysFailing("service down"),
                "/api/v1/management/queues", 503, testContext);
    }

    @Test
    @ExpectedErrorLog(logger = MANAGEMENT_LOGGER, message = "Error retrieving consumer groups",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = RuntimeException.class)
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void getConsumerGroups_serviceFails_returns503(Vertx vertx, VertxTestContext testContext) {
        expectStatus(vertx, ControllableSetupService.alwaysFailing("service down"),
                "/api/v1/management/consumer-groups", 503, testContext);
    }

    @Test
    @ExpectedErrorLog(logger = MANAGEMENT_LOGGER, message = "Error retrieving event stores",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = RuntimeException.class)
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void getEventStores_serviceFails_returns503(Vertx vertx, VertxTestContext testContext) {
        expectStatus(vertx, ControllableSetupService.alwaysFailing("service down"),
                "/api/v1/management/event-stores", 503, testContext);
    }

    @Test
    @ExpectedErrorLog(logger = MANAGEMENT_LOGGER, message = "Error retrieving queues",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = RuntimeException.class)
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void getQueues_setupReadFails_returns503(Vertx vertx, VertxTestContext testContext) {
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withGetAllActiveSetupIds(() -> Future.succeededFuture(java.util.Set.of("s1")))
                .withGetSetupResult(id -> Future.failedFuture(new RuntimeException("database unreachable")));
        expectStatus(vertx, svc, "/api/v1/management/queues", 503, testContext);
    }

    @Test
    void getQueues_setupDeletedWhileListing_returns200WithoutThatSetup(Vertx vertx, VertxTestContext testContext) {
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withGetAllActiveSetupIds(() -> Future.succeededFuture(java.util.Set.of("s1")))
                .withGetSetupResult(id -> Future.failedFuture(
                        new dev.mars.peegeeq.api.setup.SetupNotFoundException("Setup not found: " + id)));
        withAuxServer(vertx, svc, () -> webClient.get(AUX_PORT, "localhost", "/api/v1/management/queues").send())
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    assertEquals(0, response.bodyAsJsonObject().getInteger("queueCount"));
                    testContext.completeNow();
                })));
    }

    @Test
    @ExpectedErrorLog(logger = MANAGEMENT_LOGGER, message = "Error updating queue 'test-q' in setup 'test-setup'",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = RuntimeException.class)
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void updateQueue_setupReadFails_returns503Not404(Vertx vertx, VertxTestContext testContext) {
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withGetSetupResult(id -> Future.failedFuture(new RuntimeException("database unreachable")));
        withAuxServer(vertx, svc, () -> webClient.put(AUX_PORT, "localhost",
                        "/api/v1/management/queues/test-setup/test-q")
                        .sendJsonObject(new JsonObject().put("maxRetries", 5)))
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(503, response.statusCode(),
                            "a failed read is not 'setup or queue not found': " + response.bodyAsString());
                    testContext.completeNow();
                })));
    }

    @Test
    @ExpectedErrorLog(logger = MANAGEMENT_LOGGER, message = "Error deleting queue 'test-q' from setup 'test-setup'",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = RuntimeException.class)
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void deleteQueue_setupReadFails_returns503Not404(Vertx vertx, VertxTestContext testContext) {
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withGetSetupResult(id -> Future.failedFuture(new RuntimeException("database unreachable")));
        withAuxServer(vertx, svc, () -> webClient.delete(AUX_PORT, "localhost",
                        "/api/v1/management/queues/test-setup/test-q").send())
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(503, response.statusCode(),
                            "a failed read is not 'setup or queue not found': " + response.bodyAsString());
                    testContext.completeNow();
                })));
    }

    @Test
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void updateQueue_existingQueue_isRefusedBecauseNothingIsApplied(Vertx vertx, VertxTestContext testContext) {
        java.util.Map<String, dev.mars.peegeeq.api.messaging.QueueFactory> factories = new java.util.HashMap<>();
        factories.put("test-q", new TestQueueFactory(Future.succeededFuture()));
        DatabaseSetupResult active = new DatabaseSetupResult("test-setup", factories, Map.of(), DatabaseSetupStatus.ACTIVE);
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withGetSetupResult(id -> Future.succeededFuture(active));
        withAuxServer(vertx, svc, () -> webClient.put(AUX_PORT, "localhost",
                        "/api/v1/management/queues/test-setup/test-q")
                        .sendJsonObject(new JsonObject().put("maxRetries", 5)))
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(501, response.statusCode(),
                            "an update that changes nothing must not report success: " + response.bodyAsString());
                    testContext.completeNow();
                })));
    }

    @Test
    @ExpectedErrorLog(logger = MANAGEMENT_LOGGER, message = "Error deleting queue 'test-q' from setup 'test-setup'",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = IllegalStateException.class)
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void deleteQueue_closeFails_returns503AndKeepsTheQueue(Vertx vertx, VertxTestContext testContext) {
        java.util.Map<String, dev.mars.peegeeq.api.messaging.QueueFactory> factories = new java.util.HashMap<>();
        factories.put("test-q", new TestQueueFactory(
                Future.failedFuture(new IllegalStateException("consumer close failed"))));
        DatabaseSetupResult active = new DatabaseSetupResult("test-setup", factories, Map.of(), DatabaseSetupStatus.ACTIVE);
        ControllableSetupService svc = ControllableSetupService.defaults()
                .withGetSetupResult(id -> Future.succeededFuture(active));
        withAuxServer(vertx, svc, () -> webClient.delete(AUX_PORT, "localhost",
                        "/api/v1/management/queues/test-setup/test-q").send())
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(503, response.statusCode(),
                            "a failed close must fail the delete: " + response.bodyAsString());
                    assertTrue(factories.containsKey("test-q"),
                            "a queue whose close failed must stay listed, so the operator can retry");
                    testContext.completeNow();
                })));
    }

    private enum CloseFailure { THROWS, REJECTS, MISSING }

    @ParameterizedTest
    @EnumSource(CloseFailure.class)
    @ExpectedErrorLog(logger = MANAGEMENT_LOGGER, message = "Error deleting queue 'test-q' from setup 'test-setup'",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = RuntimeException.class)
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void deleteQueueByName_closeFails_keepsQueue(CloseFailure failure, Vertx vertx, VertxTestContext testContext) {
        var factories = new java.util.HashMap<String, dev.mars.peegeeq.api.messaging.QueueFactory>();
        factories.put("test-q", new TestQueueFactory(() -> switch (failure) {
            case THROWS -> throw new IllegalStateException("close threw");
            case REJECTS -> Future.failedFuture(new IllegalStateException("close failed"));
            case MISSING -> null;
        }));
        var active = new DatabaseSetupResult("test-setup", factories, Map.of(), DatabaseSetupStatus.ACTIVE);
        var svc = ControllableSetupService.defaults().withGetSetupResult(id -> Future.succeededFuture(active));
        withAuxServer(vertx, svc, () -> webClient.delete(AUX_PORT, "localhost",
                "/api/v1/queues/test-setup/test-q").send())
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(503, response.statusCode(), response.bodyAsString());
                    assertTrue(factories.containsKey("test-q"));
                    testContext.completeNow();
                })));
    }

    private void expectStatus(Vertx vertx, ControllableSetupService svc, String path, int status,
                              VertxTestContext testContext) {
        withAuxServer(vertx, svc, () -> webClient.get(AUX_PORT, "localhost", path).send())
                .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                    assertEquals(status, response.statusCode(), response.bodyAsString());
                    assertNotNull(response.bodyAsJsonObject().getString("error"));
                    testContext.completeNow();
                })));
    }

    private <T> Future<T> withAuxServer(Vertx vertx, ControllableSetupService svc,
                                        java.util.function.Supplier<Future<T>> request) {
        RestServerConfig config = new RestServerConfig(
                AUX_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));
        return vertx.deployVerticle(new PeeGeeQRestServer(config, svc))
                .compose(auxId -> request.get().transform(TestCleanup.cleanup(() -> vertx.undeploy(auxId))));
    }

    /** A queue implementation whose close returns the given result. It creates nothing. */
    private static final class TestQueueFactory implements dev.mars.peegeeq.api.messaging.QueueFactory {
        private final java.util.function.Supplier<Future<Void>> closeResult;

        private TestQueueFactory(Future<Void> closeResult) {
            this(() -> closeResult);
        }

        private TestQueueFactory(java.util.function.Supplier<Future<Void>> closeResult) {
            this.closeResult = closeResult;
        }

        @Override
        public Future<Long> countMessages(String topic) {
            return Future.succeededFuture(0L);
        }

        @Override
        public Future<Integer> purgeMessages(String topic) {
            return Future.succeededFuture(0);
        }

        @Override
        public <T> dev.mars.peegeeq.api.messaging.MessageProducer<T> createProducer(String topic, Class<T> type) {
            throw new UnsupportedOperationException("This test factory creates no producer");
        }

        @Override
        public <T> dev.mars.peegeeq.api.messaging.MessageConsumer<T> createConsumer(String topic, Class<T> type) {
            throw new UnsupportedOperationException("This test factory creates no consumer");
        }

        @Override
        public <T> dev.mars.peegeeq.api.messaging.ConsumerGroup<T> createConsumerGroup(
                String groupName, String topic, Class<T> type) {
            throw new UnsupportedOperationException("This test factory creates no consumer group");
        }

        @Override
        public <T> Future<dev.mars.peegeeq.api.messaging.QueueBrowser<T>> createBrowser(String topic, Class<T> type) {
            return Future.failedFuture(new UnsupportedOperationException("This test factory creates no browser"));
        }

        @Override
        public String getImplementationType() {
            return "test";
        }

        @Override
        public Future<Boolean> isHealthy() {
            return Future.succeededFuture(true);
        }

        @Override
        public Future<Void> close() {
            return closeResult.get();
        }
    }
}
