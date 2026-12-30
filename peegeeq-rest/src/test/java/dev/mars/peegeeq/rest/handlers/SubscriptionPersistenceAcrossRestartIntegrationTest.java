package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.rest.PeeGeeQRestServer;
import dev.mars.peegeeq.runtime.PeeGeeQRuntime;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;



import static org.junit.jupiter.api.Assertions.*;

/** Tests persisted subscription options through REST reconnect and direct SQL checks. */
@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class SubscriptionPersistenceAcrossRestartIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(SubscriptionPersistenceAcrossRestartIntegrationTest.class);
    private static final int TEST_PORT = 18085;

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private Vertx managedVertx;
    private PeeGeeQRestServer server;
    private String deploymentId;
    private WebClient webClient;
    // Reactive verification pool  used by tests 3 and 5 to query the database directly without JDBC.
    private Pool verifyPool;

    // Test data - persisted across restart
    private String setupId;
    private String databaseName;
    private JsonObject connectRequest;
    private static final String QUEUE_NAME = "persistence_test_queue";
    private static final String GROUP_NAME = "persistence_test_group";

    @BeforeAll
    void initializeDatabase(Vertx vertx) throws Exception {
        managedVertx = vertx;

        // Unique database per run — the module convention (see every other REST integration
        // test). It must NOT be the container's default database: `create` is non-destructive
        // and refuses with 409 when the database already exists, so provisioning into the
        // shared database can never succeed.
        databaseName = "persistence_test_db_" + System.currentTimeMillis();

        // Build a long-lived reactive pool for direct database verification (tests 3 and 5).
        // It targets the database test01 provisions; Vert.x pools connect lazily, and the first
        // query runs in test03, after that provisioning has happened.
        PgConnectOptions connectOptions = new PgConnectOptions()
            .setHost(postgres.getHost())
            .setPort(postgres.getFirstMappedPort())
            .setDatabase(databaseName)
            .setUser(postgres.getUsername())
            .setPassword(postgres.getPassword());
        verifyPool = PgBuilder.pool()
            .with(new PoolOptions().setMaxSize(2))
            .connectingTo(connectOptions)
            .using(managedVertx)
            .build();

    }

    @AfterAll
    void closeResources(VertxTestContext testContext) {
        stopServer(managedVertx)
            .transform(TestCleanup.cleanup(() -> verifyPool == null ? Future.succeededFuture() : verifyPool.close()))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @Order(1)
    void test01_StartServerAndCreateSubscription(VertxTestContext testContext) throws Exception {
        logger.info("\n=== TEST 1: Start Server & Create Subscription ===");
        logger.info("PURPOSE: Create subscription via REST API and verify it's stored in database");

        // Start first server instance using our managed Vertx
        startServer(managedVertx)
            .compose(v -> {
                logger.info(" Server started successfully");

                // Create database setup with topic - use existing TestContainer database
                setupId = "persistence_test_" + System.currentTimeMillis();

                JsonObject setupRequest = new JsonObject()
                    .put("setupId", setupId)
                    .put("databaseConfig", new JsonObject()
                        .put("host", postgres.getHost())
                        .put("port", postgres.getFirstMappedPort())
                        .put("databaseName", databaseName)  // unique per run — create provisions it
                        .put("username", postgres.getUsername())
                        .put("password", postgres.getPassword())
                        .put("schema", PostgreSQLTestConstants.TEST_SCHEMA)
                        .put("templateDatabase", "template0")
                        .put("encoding", "UTF8"))
                    .put("queues", new JsonArray()
                        .add(new JsonObject()
                            .put("queueName", QUEUE_NAME)
                            .put("maxRetries", 3)
                            .put("visibilityTimeoutSeconds", 30)))
                    .put("eventStores", new JsonArray());

                connectRequest = new JsonObject().put("setupId", setupId)
                    .put("databaseConfig", setupRequest.getJsonObject("databaseConfig"));
                logger.info("Creating database setup: {}", setupId);

                return webClient.post(TEST_PORT, "localhost", "/api/v1/setups")
                    .sendJsonObject(setupRequest)
                    .compose(response -> {
                        if (response.statusCode() == 200 || response.statusCode() == 201) {
                            logger.info(" Database setup created: {}", setupId);
                            return Future.succeededFuture();
                        } else {
                            return Future.failedFuture("Failed to create setup: " + response.statusCode()
                                + " - " + response.bodyAsString());
                        }
                    });
            })
            .compose(v -> {
                // Step 1: Create consumer group first
                logger.info("Creating consumer group: {}", GROUP_NAME);
                JsonObject createGroupRequest = new JsonObject()
                    .put("groupName", GROUP_NAME)
                    .put("maxMembers", 5);

                String createGroupPath = String.format("/api/v1/queues/%s/%s/consumer-groups",
                    setupId, QUEUE_NAME);

                return webClient.post(TEST_PORT, "localhost", createGroupPath)
                    .sendJsonObject(createGroupRequest)
                    .compose(response -> {
                        if (response.statusCode() == 200 || response.statusCode() == 201) {
                            logger.info(" Consumer group created successfully");
                            return Future.succeededFuture();
                        } else {
                            return Future.failedFuture("Failed to create consumer group: " + response.statusCode()
                                + " - " + response.bodyAsString());
                        }
                    });
            })
            .compose(v -> {
                // Step 2: Set subscription options
                JsonObject subscriptionOptions = new JsonObject()
                    .put("startPosition", "FROM_BEGINNING")
                    .put("heartbeatIntervalSeconds", 60)
                    .put("heartbeatTimeoutSeconds", 180);

                String path = String.format("/api/v1/consumer-groups/%s/%s/%s/subscription",
                    setupId, QUEUE_NAME, GROUP_NAME);

                logger.info("Setting subscription options: queue={}, group={}", QUEUE_NAME, GROUP_NAME);
                logger.info("Subscription options: {}", subscriptionOptions.encodePrettily());

                return webClient.post(TEST_PORT, "localhost", path)
                    .sendJsonObject(subscriptionOptions)
                    .compose(response -> {
                        if (response.statusCode() == 200 || response.statusCode() == 204) {
                            logger.info(" Subscription created successfully");
                            return Future.succeededFuture();
                        } else {
                            return Future.failedFuture("Failed to create subscription: " + response.statusCode()
                                + " - " + response.bodyAsString());
                        }
                    });
            })
            .compose(v -> {
                // Verify subscription exists via REST API
                String path = String.format("/api/v1/consumer-groups/%s/%s/%s/subscription",
                    setupId, QUEUE_NAME, GROUP_NAME);

                logger.info("Verifying subscription exists via GET: {}", path);

                return webClient.get(TEST_PORT, "localhost", path)
                    .send()
                    .compose(response -> {
                        if (response.statusCode() == 200) {
                            JsonObject body = response.bodyAsJsonObject();
                            logger.info(" Subscription retrieved: {}", body.encodePrettily());

                            // Response format: { "subscriptionOptions": { ... } }
                            JsonObject options = body.getJsonObject("subscriptionOptions");
                            assertNotNull(options, "subscriptionOptions should be present");

                            // Verify subscription options
                            assertEquals("FROM_BEGINNING", options.getString("startPosition"),
                                "StartPosition should be FROM_BEGINNING");
                            assertEquals(60, options.getInteger("heartbeatIntervalSeconds"),
                                "Heartbeat interval should be 60 seconds");
                            assertEquals(180, options.getInteger("heartbeatTimeoutSeconds"),
                                "Heartbeat timeout should be 180 seconds");

                            logger.info(" Subscription options verified correct");
                            return Future.succeededFuture();
                        } else {
                            return Future.failedFuture("Failed to retrieve subscription: " + response.statusCode());
                        }
                    });
            })
            .compose(v -> {
                // Skip direct database verification - the real test is whether subscription survives restart (test03)
                logger.info(" Subscription created via REST API - persistence will be verified after restart");
                return Future.succeededFuture();
            })
            .onSuccess(v -> {
                logger.info("TEST 1 PASSED: Subscription created and persisted");
                testContext.completeNow();
            })
            .onFailure(testContext::failNow);

    }

    @Test
    @Order(2)
    void test02_StopServer(VertxTestContext testContext) throws Exception {
        logger.info("\n=== TEST 2: Stop Server ===");
        logger.info("PURPOSE: Cleanly shut down server to simulate restart scenario");

        stopServer(managedVertx)
            .onSuccess(v -> {
                logger.info("TEST 2 PASSED: Server stopped successfully");
                testContext.completeNow();
            })
            .onFailure(testContext::failNow);

    }

    @Test
    @Order(3)
    void test03_VerifyDatabasePersistenceDirectly(VertxTestContext testContext) throws Exception {
        logger.info("\n=== TEST 3: Verify Database Persistence Directly ===");
        logger.info("PURPOSE: Verify subscription data is persisted in database (bypassing REST API cache)");

        // The subscription is stored under the topic of the consumer group: the queue name.
        String expectedTopic = QUEUE_NAME;
        // Schema-qualified from the SAME constant the setup was provisioned with — a hardcoded
        // "peegeeq" here queried a schema that was never created (the setup uses TEST_SCHEMA).
        String sql = """
            SELECT topic, group_name, subscription_status,
                   start_from_message_id, heartbeat_interval_seconds, heartbeat_timeout_seconds
            FROM %s.outbox_topic_subscriptions
            WHERE topic = $1 AND group_name = $2
            """.formatted(PostgreSQLTestConstants.TEST_SCHEMA);
        verifyPool.withConnection(conn ->
            conn.preparedQuery(sql).execute(Tuple.of(expectedTopic, GROUP_NAME)))
            .onSuccess(rowSet -> {
                if (rowSet.size() == 0) {
                    testContext.failNow(new AssertionError("Subscription NOT FOUND in database!"));
                    return;
                }
                Row row = rowSet.iterator().next();
                String topic = row.getString("topic");
                String groupName = row.getString("group_name");
                String status = row.getString("subscription_status");
                int heartbeatInterval = row.getInteger("heartbeat_interval_seconds");
                int heartbeatTimeout = row.getInteger("heartbeat_timeout_seconds");

                logger.info(" Subscription found in database:");
                logger.info("  - Topic: {}", topic);
                logger.info("  - Group: {}", groupName);
                logger.info("  - Status: {}", status);
                logger.info("  - Heartbeat Interval: {}s", heartbeatInterval);
                logger.info("  - Heartbeat Timeout: {}s", heartbeatTimeout);

                testContext.verify(() -> {
                    assertEquals(expectedTopic, topic, "Topic should match");
                    assertEquals(GROUP_NAME, groupName, "Group name should match");
                    assertEquals("ACTIVE", status, "Status should be ACTIVE");
                    assertEquals(60, heartbeatInterval, "Heartbeat interval should be 60");
                    assertEquals(180, heartbeatTimeout, "Heartbeat timeout should be 180");
                });

                logger.info("TEST 3 PASSED: Subscription data persisted correctly in database");
                testContext.completeNow();
            })
            .onFailure(testContext::failNow);

    }

    @Test
    @Order(4)
    void test04_RestartAndReconnectToPersistedSubscription(VertxTestContext testContext) {
        startServer(managedVertx)
            .compose(v -> reconnectAndVerifyOptions())
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @Order(5)
    void test05_VerifyDatabasePersistenceAcrossMultipleRestarts(VertxTestContext testContext) {
        stopServer(managedVertx)
            .compose(v -> verifySubscriptionInDatabase(testContext, 1))
            .compose(v -> startServer(managedVertx))
            .compose(v -> reconnectAndVerifyOptions())
            .compose(v -> stopServer(managedVertx))
            .compose(v -> verifySubscriptionInDatabase(testContext, 2))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    private Future<Void> reconnectAndVerifyOptions() {
        String path = String.format("/api/v1/consumer-groups/%s/%s/%s/subscription",
            setupId, QUEUE_NAME, GROUP_NAME);
        return webClient.post(TEST_PORT, "localhost", "/api/v1/database-setup/connect")
            .sendJsonObject(connectRequest)
            .compose(response -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                return webClient.get(TEST_PORT, "localhost", path).send();
            })
            .map(response -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                JsonObject body = response.bodyAsJsonObject();
                assertEquals("ACTIVE", body.getString("status"));
                JsonObject options = body.getJsonObject("subscriptionOptions");
                assertEquals("FROM_BEGINNING", options.getString("startPosition"));
                assertEquals(60, options.getInteger("heartbeatIntervalSeconds"));
                assertEquals(180, options.getInteger("heartbeatTimeoutSeconds"));
                return (Void) null;
            });
    }

    private Future<Void> verifySubscriptionInDatabase(VertxTestContext testContext, int cycleNumber) {
        logger.info("Checking restart cycle {} - verifying database persistence...", cycleNumber);

        String expectedTopic = QUEUE_NAME;
        String sql = """
            SELECT topic, group_name, subscription_status,
                   heartbeat_interval_seconds, heartbeat_timeout_seconds
            FROM %s.outbox_topic_subscriptions
            WHERE topic = $1 AND group_name = $2
            """.formatted(PostgreSQLTestConstants.TEST_SCHEMA);

        return verifyPool.withConnection(conn ->
                conn.preparedQuery(sql).execute(Tuple.of(expectedTopic, GROUP_NAME)))
            .compose(rowSet -> {
                if (rowSet.size() == 0) {
                    return Future.failedFuture(new AssertionError(
                        "Subscription NOT FOUND in database after restart cycle " + cycleNumber));
                }
                Row row = rowSet.iterator().next();
                String status = row.getString("subscription_status");
                int heartbeatInterval = row.getInteger("heartbeat_interval_seconds");
                int heartbeatTimeout = row.getInteger("heartbeat_timeout_seconds");

                testContext.verify(() -> {
                    assertEquals("ACTIVE", status, "Status should be ACTIVE after restart cycle " + cycleNumber);
                    assertEquals(60, heartbeatInterval, "Heartbeat interval should be 60 after restart cycle " + cycleNumber);
                    assertEquals(180, heartbeatTimeout, "Heartbeat timeout should be 180 after restart cycle " + cycleNumber);
                });

                logger.info(" Restart cycle {}: Subscription verified in database (status={}, interval={}s, timeout={}s)",
                    cycleNumber, status, heartbeatInterval, heartbeatTimeout);
                return Future.<Void>succeededFuture();
            });
    }


    // ==================== Helper Methods ====================

    /**
     * Start the REST server and initialize HTTP clients.
     * Uses the managed Vertx instance that persists across test methods.
     */
    private Future<Void> startServer(Vertx vertx) {
        logger.info("Starting REST server on port {}...", TEST_PORT);

        // Create the setup service using PeeGeeQRuntime - handles all wiring internally
        DatabaseSetupService setupService = PeeGeeQRuntime.createDatabaseSetupService();

        RestServerConfig testConfig = new RestServerConfig(TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), java.util.List.of("*"));
        server = new PeeGeeQRestServer(testConfig, setupService);

        return vertx.deployVerticle(server)
            .map(id -> {
                deploymentId = id;
                logger.info("REST server deployed with ID: {}", deploymentId);

                // Create HTTP clients. The deployVerticle Future only resolves after
                // PeeGeeQRestServer.start(Promise) completes, which itself only completes
                // after httpServer.listen() succeeds  so the server is fully ready here.
                webClient = WebClient.create(vertx);
                return null;
            });
    }

    /**
     * Stop the REST server and clean up HTTP clients.
     */
    private Future<Void> stopServer(Vertx vertx) {
        logger.info("Stopping REST server...");

        if (deploymentId != null) {
            return vertx.undeploy(deploymentId)
                .compose(v -> {
                    logger.info(" Server undeployed: {}", deploymentId);
                    deploymentId = null;
                    server = null;

        if (webClient != null) {
            webClient.close();
            webClient = null;
        }

                    return Future.succeededFuture();
                });
        } else {
            logger.info(" No server to stop");
            return Future.succeededFuture();
        }
    }

}
