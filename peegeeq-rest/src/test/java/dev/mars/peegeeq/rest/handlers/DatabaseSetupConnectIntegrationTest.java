package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.database.DatabaseConfig;
import dev.mars.peegeeq.api.database.EventStoreConfig;
import dev.mars.peegeeq.api.database.QueueConfig;
import dev.mars.peegeeq.api.setup.DatabaseSetupRequest;
import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.rest.PeeGeeQRestServer;
import dev.mars.peegeeq.runtime.PeeGeeQRuntime;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer.SchemaComponent;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.sqlclient.Tuple;
import dev.mars.peegeeq.api.async.AsyncLoop;
import io.vertx.core.Vertx;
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

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import dev.mars.peegeeq.test.vertx.TestCleanup;

/**
 * Integration tests for the non-destructive connect endpoint (Phase S.3):
 * - POST /api/v1/database-setup/connect
 *
 * <p>A separate provisioning service creates the database, schema and self-describing registry, then
 * closes non-destructively (the database persists). The REST server's own service then attaches to that
 * pre-provisioned database via the connect route, reconstituting the queues/event stores from the registry
 * — proving the route, the {@code RuntimeDatabaseSetupService} delegation, and reconstitution end-to-end.
 *
 * Classification: INTEGRATION TEST
 * - Uses real PostgreSQL database (TestContainers)
 * - Uses real Vert.x HTTP server
 */
@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class DatabaseSetupConnectIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(DatabaseSetupConnectIntegrationTest.class);
    private static final int TEST_PORT = 18110;
    /** Connecting applies no DDL, so the refusal of an incomplete schema names the upgrade path. */
    static final String MISSING_TABLES_REMEDY = "Connecting applies no DDL. Add the missing tables "
            + "with the Flyway migrations in peegeeq-migrations, or with the base template scripts in "
            + "db/templates/base, then connect again.";

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createContainer(
            "peegeeq_connect_test", "peegeeq_test", "peegeeq_test");

    private PeeGeeQRestServer server;
    private String deploymentId;
    private WebClient webClient;
    private DatabaseSetupService provisioningService;
    private DatabaseSetupService serverSetupService;

    private String provisionedSetupId;
    private String provisionedDbName;

    @BeforeAll
    void setupServer(Vertx vertx, VertxTestContext testContext) {
        logger.info("=== Setting up Database Setup Connect Integration Test ===");

        // Initialize the container's default schema (mirrors SetupManagementIntegrationTest).
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, PostgreSQLTestConstants.TEST_SCHEMA, SchemaComponent.OUTBOX);

        long ts = System.currentTimeMillis();
        provisionedSetupId = "connect-rest-" + ts;
        provisionedDbName = "connect_rest_db_" + ts;

        DatabaseConfig dbConfig = new DatabaseConfig.Builder()
                .host(postgres.getHost())
                .port(postgres.getFirstMappedPort())
                .databaseName(provisionedDbName)
                .username(postgres.getUsername())
                .password(postgres.getPassword())
                .schema(PostgreSQLTestConstants.TEST_SCHEMA)
                .templateDatabase("template0")
                .encoding("UTF8")
                .build();

        QueueConfig queue = new QueueConfig.Builder().queueName("connectqueue").maxRetries(3).build();
        EventStoreConfig store = new EventStoreConfig.Builder()
                .eventStoreName("connectstore").tableName("connectstore").build();

        DatabaseSetupRequest createReq = new DatabaseSetupRequest(
                provisionedSetupId, dbConfig, List.of(queue), List.of(store), Map.of());

        var adminSettings = new java.util.Properties();
        adminSettings.setProperty("peegeeq.database.pool.admin-max-size", "1");
        adminSettings.setProperty("peegeeq.database.pool.max-wait-queue-size", "0");
        serverSetupService = PeeGeeQRuntime.createDatabaseSetupService(
                dev.mars.peegeeq.runtime.RuntimeConfig.defaults(), adminSettings);

        RestServerConfig testConfig = new RestServerConfig(TEST_PORT,
                RestServerConfig.MonitoringConfig.defaults(), java.util.List.of("*"));
        server = new PeeGeeQRestServer(testConfig, serverSetupService);

        // Pre-provision the database/schema/registry with a SEPARATE service, so the server's own service
        // does not already hold the setup active (the duplicate-attach guard would refuse the connect).
        // Keep the provisioning service for teardown. It owns the manager that remains attached after
        // provisioning; closing only the REST server releases the separately connected server-side manager.
        provisioningService = PeeGeeQRuntime.createDatabaseSetupService();
        provisioningService.createCompleteSetup(createReq)
                .compose(created -> {
                    logger.info("Provisioned setup '{}' in database '{}'", provisionedSetupId, provisionedDbName);
                    return vertx.deployVerticle(server);
                })
                .onSuccess(id -> {
                    deploymentId = id;
                    logger.info("REST server deployed with ID: {}", deploymentId);
                    webClient = WebClient.create(vertx);
                    testContext.completeNow();
                })
                .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        logger.info("=== Tearing down Database Setup Connect Integration Test ===");

        if (webClient != null) webClient.close();
        Future<Void> undeploy = deploymentId != null
                ? vertx.undeploy(deploymentId)
                : Future.succeededFuture();

        undeploy
                .transform(TestCleanup.cleanup(() -> provisioningService != null
                        ? provisioningService.close()
                        : Future.<Void>succeededFuture()))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @Test
    @Order(1)
    @DisplayName("Connect to existing setup - reconstitutes queues + event stores from the registry")
    void testConnectReconstitutesFromRegistry(VertxTestContext testContext) {
        JsonObject connectRequest = new JsonObject()
                .put("setupId", provisionedSetupId)
                .put("databaseConfig", new JsonObject()
                        .put("host", postgres.getHost())
                        .put("port", postgres.getFirstMappedPort())
                        .put("databaseName", provisionedDbName)
                        .put("username", postgres.getUsername())
                        .put("password", postgres.getPassword())
                        .put("schema", PostgreSQLTestConstants.TEST_SCHEMA)
                        .put("templateDatabase", "template0")
                        .put("encoding", "UTF8"))
                // queues/eventStores are ignored on connect (reconstituted from the schema).
                .put("queues", new JsonArray())
                .put("eventStores", new JsonArray());

        webClient.post(TEST_PORT, "localhost", "/api/v1/database-setup/connect")
                .putHeader("content-type", "application/json")
                .timeout(60000)
                .sendJsonObject(connectRequest)
                .onSuccess(response -> {
                    testContext.verify(() -> {
                        logger.info("Connect response: {} - {}", response.statusCode(), response.bodyAsString());
                        assertEquals(200, response.statusCode(),
                                "Expected 200 for connect, got: " + response.statusCode());
                        JsonObject body = response.bodyAsJsonObject();
                        assertNotNull(body, "Response should be a JSON object");
                        assertEquals(provisionedSetupId, body.getString("setupId"),
                                "setupId should be recovered from peegeeq_setup_metadata");
                        assertEquals("ACTIVE", body.getString("status"), "connected setup should be ACTIVE");
                        assertTrue(body.getInteger("queueCount") >= 1,
                                "queue should be reconstituted from the object registry");
                        assertTrue(body.getInteger("eventStoreCount") >= 1,
                                "event store should be reconstituted from the object registry");
                    });
                    testContext.completeNow();
                })
                .onFailure(testContext::failNow);
    }

    @Test
    @Order(2)
    void deleteUnregistersWithoutPurgingAndSurvivesReconnect(VertxTestContext ctx) {
        var queue = new QueueConfig.Builder().queueName("preserved").implementationType("native").build();
        String id = provisionedSetupId;
        serverSetupService.addQueue(id, queue)
                .compose(v -> serverSetupService.getSetupResult(id))
                .compose(result -> {
                    var factory = result.getQueueFactories().get("preserved");
                    var producer = factory.createProducer("preserved", String.class);
                    return producer.send("saved").transform(TestCleanup.cleanup(() -> {
                        producer.close();
                        return Future.succeededFuture();
                    }));
                })
                .compose(v -> webClient.delete(TEST_PORT, "localhost", "/api/v1/queues/" + id + "/preserved").send())
                .compose(response -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    assertEquals(0, response.bodyAsJsonObject().getInteger("deletedMessages"));
                    return serverSetupService.getSetupResult(id);
                }).compose(result -> {
                    assertNull(result.getQueueConfig("preserved"));
                    assertFalse(result.getQueueFactories().containsKey("preserved"));
                    return serverSetupService.getDatabaseConfig(id);
                }).compose(db -> serverSetupService.detachSetup(id).compose(v ->
                        serverSetupService.connectToExistingSetup(
                                new DatabaseSetupRequest(id, db, List.of(), List.of(), Map.of()))))
                .compose(result -> {
                    assertFalse(result.getQueueFactories().containsKey("preserved"));
                    assertTrue(result.getQueueFactories().containsKey("connectqueue"));
                    return serverSetupService.addQueue(id, queue);
                }).compose(v -> serverSetupService.getSetupResult(id))
                .compose(result -> result.getQueueFactories().get("preserved").countMessages("preserved"))
                .compose(count -> {
                    assertEquals(1L, count);
                    return webClient.delete(TEST_PORT, "localhost", "/api/v1/management/queues/" + id + "/preserved").send();
                }).onComplete(ctx.succeeding(response -> ctx.verify(() -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    assertEquals(0, response.bodyAsJsonObject().getInteger("deletedMessages"));
                    ctx.completeNow();
                })));
    }

    @Test
    @Order(3)
    @DisplayName("Connect with an absent PeeGeeQ schema returns 400")
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "VALIDATION FAILED: Missing required tables: [outbox, queue_messages, queue_message_group_exclusions, dead_letter_queue, queue_template, event_store_template, outbox_topics, outbox_topic_subscriptions, outbox_consumer_groups, processed_ledger, consumer_group_index, bitemporal_subscriptions, peegeeq_object_registry, peegeeq_setup_metadata]",
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "Failed to connect to existing setup 'does-not-exist': Database infrastructure validation failed - missing tables: [outbox, queue_messages, queue_message_group_exclusions, dead_letter_queue, queue_template, event_store_template, outbox_topics, outbox_topic_subscriptions, outbox_consumer_groups, processed_ledger, consumer_group_index, bitemporal_subscriptions, peegeeq_object_registry, peegeeq_setup_metadata]. "
                    + DatabaseSetupConnectIntegrationTest.MISSING_TABLES_REMEDY,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = IllegalStateException.class)
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.rest.handlers.DatabaseSetupHandler",
            message = "Error connecting to existing database setup: does-not-exist",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = RuntimeException.class)
    void testConnectMissingSchemaReturns400(VertxTestContext testContext) {
        JsonObject connectRequest = new JsonObject()
                .put("setupId", "does-not-exist")
                .put("databaseConfig", new JsonObject()
                        .put("host", postgres.getHost())
                        .put("port", postgres.getFirstMappedPort())
                        // Reachable database, but a schema that holds no PeeGeeQ registry.
                        .put("databaseName", postgres.getDatabaseName())
                        .put("username", postgres.getUsername())
                        .put("password", postgres.getPassword())
                        .put("schema", "no_peegeeq_schema")
                        .put("templateDatabase", "template0")
                        .put("encoding", "UTF8"));

        webClient.post(TEST_PORT, "localhost", "/api/v1/database-setup/connect")
                .putHeader("content-type", "application/json")
                .timeout(60000)
                .sendJsonObject(connectRequest)
                .onSuccess(response -> {
                    testContext.verify(() -> {
                        logger.info("Connect (absent schema) response: {} - {}",
                                response.statusCode(), response.bodyAsString());
                        assertEquals(400, response.statusCode(),
                                "Expected 400 when the PeeGeeQ schema is absent, got: " + response.statusCode());
                        assertTrue(response.bodyAsString().contains(MISSING_TABLES_REMEDY),
                                "the refusal must tell the operator how to add the tables: " + response.bodyAsString());
                    });
                    testContext.completeNow();
                })
                .onFailure(testContext::failNow);
    }

    @Test
    @Order(4)
    void queueLocksMatchManagementBeforeAndAfterReconnect(Vertx vertx, VertxTestContext ctx) {
        var first = new QueueConfig.Builder().queueName("short_lock").implementationType("native")
                .visibilityTimeoutSeconds(12).batchSize(2).maxRetries(1).build();
        var second = new QueueConfig.Builder().queueName("long_lock").implementationType("native")
                .visibilityTimeoutSeconds(63).batchSize(8).maxRetries(5).build();
        String id = provisionedSetupId;
        serverSetupService.addQueue(id, first)
                .compose(v -> serverSetupService.addQueue(id, second))
                .compose(v -> serverSetupService.getDatabaseConfig(id))
                .compose(db -> checkDelivery(vertx, db, first)
                        .compose(v -> checkDelivery(vertx, db, second))
                        .compose(v -> serverSetupService.detachSetup(id))
                        .compose(v -> serverSetupService.connectToExistingSetup(
                                new DatabaseSetupRequest(id, db, List.of(), List.of(), Map.of())))
                        .compose(v -> checkDelivery(vertx, db, first))
                        .compose(v -> checkDelivery(vertx, db, second)))
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    @Test
    @Order(5)
    void publishedSetupExampleCreatesAndReconnects(VertxTestContext ctx) throws Exception {
        var spec = new YAMLMapper().readTree(Path.of("..", "peegeeq-openapi", "src", "main", "resources",
                "peegeeq-api.yaml").toFile());
        var request = spec.at("/components/schemas/DatabaseSetupRequest");
        assertEquals(List.of("setupId", "databaseConfig"),
                new JsonArray(request.required("required").toString()).getList());
        var example = new JsonObject(request.required("example").toString());
        var db = example.getJsonObject("databaseConfig");
        db.put("host", postgres.getHost()).put("port", postgres.getFirstMappedPort())
                .put("username", postgres.getUsername()).put("password", postgres.getPassword());
        String id = example.getString("setupId");
        webClient.post(TEST_PORT, "localhost", "/api/v1/setups").sendJsonObject(example)
                .compose(response -> {
                    assertEquals(201, response.statusCode(), response.bodyAsString());
                    assertEquals(1, response.bodyAsJsonObject().getInteger("queueCount"));
                    return serverSetupService.detachSetup(id);
                })
                .compose(v -> webClient.post(TEST_PORT, "localhost", "/api/v1/database-setup/connect")
                        .sendJsonObject(example))
                .compose(response -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    assertEquals(1, response.bodyAsJsonObject().getInteger("queueCount"));
                    return serverSetupService.getDatabaseConfig(id);
                })
                .onComplete(ctx.succeeding(config -> ctx.verify(() -> {
                    assertEquals(db.getJsonObject("poolConfig").getInteger("maxSize"),
                            config.getPoolConfig().getMaxSize());
                    ctx.completeNow();
                })));
    }

    @Test
    @Order(6)
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.rest.handlers.DatabaseTelemetryHandler",
            message = "Failed to collect database telemetry for setup: connect-rest-",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = java.util.concurrent.RejectedExecutionException.class)
    @ExpectedErrorLog(
            logger = "io.vertx.ext.web.handler.LoggerHandler",
            message = "127.0.0.1 - - [",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void telemetryHonoursAdministrativeCapacity(VertxTestContext ctx) {
        String path = "/api/v1/setups/" + provisionedSetupId + "/db-telemetry";
        serverSetupService.withAdminConnection(provisionedSetupId, (db, connection) ->
                webClient.get(TEST_PORT, "localhost", path).timeout(5000).send())
                .compose(response -> {
                    assertEquals(503, response.statusCode(), response.bodyAsString());
                    assertTrue(response.bodyAsString().contains("Administrative connection queue full"));
                    return webClient.get(TEST_PORT, "localhost", path).send();
                })
                .onComplete(ctx.succeeding(response -> ctx.verify(() -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    ctx.completeNow();
                })));
    }

    private Future<Void> checkDelivery(Vertx vertx, DatabaseConfig db, QueueConfig expected) {
        String topic = expected.getQueueName();
        long seconds = expected.getVisibilityTimeout().toSeconds();
        return webClient.get(TEST_PORT, "localhost", "/api/v1/queues/" + provisionedSetupId + "/" + topic)
                .send().compose(response -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    var config = response.bodyAsJsonObject().getJsonObject("config");
                    assertEquals(seconds, config.getLong("visibilityTimeoutSeconds"));
                    assertEquals(expected.getMaxRetries(), config.getInteger("maxRetries"));
                    assertEquals(expected.getBatchSize(), config.getInteger("batchSize"));
                    return serverSetupService.getSetupResult(provisionedSetupId);
                }).compose(setup -> {
                    var factory = setup.getQueueFactories().get(topic);
                    var consumer = factory.createConsumer(topic, String.class);
                    var producer = factory.createProducer(topic, String.class);
                    Promise<Void> checked = Promise.promise();
                    return serverSetupService.withAdminConnection(provisionedSetupId, (config, conn) ->
                            conn.query("SELECT clock_timestamp()").execute()
                                    .map(rows -> rows.iterator().next().getOffsetDateTime(0)))
                            .compose(start -> consumer.subscribe(message ->
                                    serverSetupService.withAdminConnection(provisionedSetupId, (config, conn) ->
                                            conn.preparedQuery("SELECT lock_until, clock_timestamp() FROM "
                                                    + db.getSchema() + ".queue_messages WHERE topic = $1 AND status = 'LOCKED'")
                                                    .execute(Tuple.of(topic)))
                                            .<Void>map(rows -> {
                                                assertEquals(topic, message.getPayload());
                                                var row = rows.iterator().next();
                                                var claimed = row.getOffsetDateTime(0).minusSeconds(seconds);
                                                assertFalse(claimed.isBefore(start));
                                                assertFalse(claimed.isAfter(row.getOffsetDateTime(1)));
                                                return null;
                                            }).andThen(checked)))
                            .compose(v -> producer.send(topic))
                            .compose(v -> checked.future().timeout(10, java.util.concurrent.TimeUnit.SECONDS))
                            .compose(v -> AsyncLoop.repeatWhile(() -> factory.countMessages(topic)
                                    .compose(count -> count == 0 ? Future.succeededFuture(false) : vertx.timer(20).map(true)))
                                    .timeout(10, java.util.concurrent.TimeUnit.SECONDS))
                            .transform(TestCleanup.cleanup(() -> {
                                producer.close();
                                return consumer.closeAsync();
                            }));
                });
    }
}
