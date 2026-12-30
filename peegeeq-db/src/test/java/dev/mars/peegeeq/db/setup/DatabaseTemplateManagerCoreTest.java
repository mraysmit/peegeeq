package dev.mars.peegeeq.db.setup;

import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.db.BaseIntegrationTest;
import dev.mars.peegeeq.db.connection.PgConnectionManager;
import dev.mars.peegeeq.db.config.PgConnectionConfig;
import dev.mars.peegeeq.db.config.PgPoolConfig;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.junit5.VertxTestContext;
import io.vertx.sqlclient.Pool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises database creation and teardown against PostgreSQL.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-11-27
 * @version 2.0
 */
@Tag(TestCategories.INTEGRATION)
@Execution(ExecutionMode.SAME_THREAD)  // Run tests sequentially to avoid database conflicts
public class DatabaseTemplateManagerCoreTest extends BaseIntegrationTest {

    private PgConnectionManager connectionManager;
    private Pool reactivePool;
    private DatabaseTemplateManager databaseTemplateManager;
    private PostgreSQLContainer postgres;

    @BeforeEach
    void setUp() throws Exception {
        // Create connection manager using the shared Vertx instance
        connectionManager = new PgConnectionManager(manager.getVertx(), null);

        // Get PostgreSQL container and create pool
        postgres = getPostgres();
        PgConnectionConfig connectionConfig = new PgConnectionConfig.Builder()
            .host(postgres.getHost())
            .port(postgres.getFirstMappedPort())
            .database(postgres.getDatabaseName())
            .username(postgres.getUsername())
            .password(postgres.getPassword())
            .schema(PostgreSQLTestConstants.TEST_SCHEMA)
            .build();

        PgPoolConfig poolConfig = new PgPoolConfig.Builder()
            .maxSize(3)
            .shared(false)
            .idleTimeout(Duration.ofSeconds(2))
            .connectionTimeout(Duration.ofSeconds(5))
            .build();

        reactivePool = connectionManager.getOrCreateReactivePool("peegeeq-main", connectionConfig, poolConfig);

        // Create database template manager
        databaseTemplateManager = new DatabaseTemplateManager(manager.getVertx());
    }

    @AfterEach
    void tearDown(VertxTestContext testContext) {
        if (connectionManager != null) {
            connectionManager.close()
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        } else {
            testContext.completeNow();
        }
    }

    @Test
    void testDatabaseTemplateManagerCreation() {
        assertNotNull(databaseTemplateManager);
    }

    @Test
    void testDatabaseExists(VertxTestContext testContext) {
        // Check if the test database exists
        reactivePool.withConnection(connection ->
            databaseTemplateManager.databaseExists(connection, postgres.getDatabaseName())
        )
        .onComplete(testContext.succeeding(exists -> testContext.verify(() -> {
            assertTrue(exists);
            testContext.completeNow();
        })));
    }

    @Test
    void testDatabaseDoesNotExist(VertxTestContext testContext) {
        // Check if a non-existent database exists
        reactivePool.withConnection(connection ->
            databaseTemplateManager.databaseExists(connection, "non_existent_database_12345")
        )
        .onComplete(testContext.succeeding(exists -> testContext.verify(() -> {
            assertFalse(exists);
            testContext.completeNow();
        })));
    }

    @Test
    void testCreateDatabaseFromTemplate(VertxTestContext testContext) {
        assertDatabaseCreated("template0", "UTF8", testContext);
    }

    @Test
    void testAcceptsNullTemplateAndEncoding(VertxTestContext testContext) {
        assertDatabaseCreated(null, null, testContext);
    }

    private void assertDatabaseCreated(String template, String encoding, VertxTestContext testContext) {
        String testDbName = "valid_db_name_" + System.currentTimeMillis();
        databaseTemplateManager.createDatabaseFromTemplate(
                postgres.getHost(), postgres.getFirstMappedPort(), postgres.getUsername(),
                postgres.getPassword(), testDbName, template, encoding, new HashMap<>())
            .compose(v -> reactivePool.withConnection(connection ->
                databaseTemplateManager.databaseExists(connection, testDbName)))
            .transform(TestCleanup.cleanup(() -> databaseTemplateManager.dropDatabaseFromAdmin(
                postgres.getHost(), postgres.getFirstMappedPort(),
                postgres.getUsername(), postgres.getPassword(), testDbName)))
            .onSuccess(exists -> testContext.verify(() -> {
                assertTrue(exists, "Database creation must succeed before cleanup");
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    void testDropDatabase(VertxTestContext testContext) {
        String testDbName = "test_db_drop_" + System.currentTimeMillis();

        // First create a database
        databaseTemplateManager.createDatabaseFromTemplate(
            postgres.getHost(),
            postgres.getFirstMappedPort(),
            postgres.getUsername(),
            postgres.getPassword(),
            testDbName,
            "template0",
            "UTF8",
            new HashMap<>()
        )
        // Verify it exists
        .compose(v -> reactivePool.withConnection(connection ->
            databaseTemplateManager.databaseExists(connection, testDbName)
        ))
        .onComplete(testContext.succeeding(existsBefore -> testContext.verify(() -> {
            assertTrue(existsBefore);
            // Drop the database
            reactivePool.withConnection(connection ->
                databaseTemplateManager.dropDatabase(connection, testDbName)
            )
            .compose(v -> reactivePool.withConnection(connection ->
                databaseTemplateManager.databaseExists(connection, testDbName)
            ))
            .onComplete(testContext.succeeding(existsAfter -> testContext.verify(() -> {
                assertFalse(existsAfter);
                testContext.completeNow();
            })));
        })));
    }

    @Test
    void testDropDatabaseFromAdmin(VertxTestContext testContext) {
        String testDbName = "test_db_drop_admin_" + System.currentTimeMillis();

        // First create a database
        databaseTemplateManager.createDatabaseFromTemplate(
            postgres.getHost(),
            postgres.getFirstMappedPort(),
            postgres.getUsername(),
            postgres.getPassword(),
            testDbName,
            "template0",
            "UTF8",
            new HashMap<>()
        )
        // Verify it exists
        .compose(v -> reactivePool.withConnection(connection ->
            databaseTemplateManager.databaseExists(connection, testDbName)
        ))
        .onComplete(testContext.succeeding(existsBefore -> testContext.verify(() -> {
            assertTrue(existsBefore);
            // Drop the database using admin method
            databaseTemplateManager.dropDatabaseFromAdmin(
                postgres.getHost(),
                postgres.getFirstMappedPort(),
                postgres.getUsername(),
                postgres.getPassword(),
                testDbName
            )
            .compose(v -> reactivePool.withConnection(connection ->
                databaseTemplateManager.databaseExists(connection, testDbName)
            ))
            .onComplete(testContext.succeeding(existsAfter -> testContext.verify(() -> {
                assertFalse(existsAfter);
                testContext.completeNow();
            })));
        })));
    }

    @Test
    void testCreateDatabaseFromTemplateWithNullTemplate(VertxTestContext testContext) {
        assertDatabaseCreated(null, "UTF8", testContext);
    }

    @Test
    void testCreateDatabaseFromTemplateWithNullEncoding(VertxTestContext testContext) {
        assertDatabaseCreated("template0", null, testContext);
    }

    // ========================================
    // C1/H5 remediation: SQL injection prevention tests
    // ========================================

    @Test
    void testCreateDatabaseRejectsInjectionInDatabaseName() {
        assertThrows(IllegalArgumentException.class, () ->
            databaseTemplateManager.createDatabaseFromTemplate(
                postgres.getHost(), postgres.getFirstMappedPort(),
                postgres.getUsername(), postgres.getPassword(),
                "test; DROP TABLE users;--", "template0", "UTF8", new HashMap<>()
            )
        );
    }

    @Test
    void testCreateDatabaseRejectsInjectionInTemplateName() {
        assertThrows(IllegalArgumentException.class, () ->
            databaseTemplateManager.createDatabaseFromTemplate(
                postgres.getHost(), postgres.getFirstMappedPort(),
                postgres.getUsername(), postgres.getPassword(),
                "valid_db", "template0; DROP DATABASE postgres", "UTF8", new HashMap<>()
            )
        );
    }

    @Test
    void testCreateDatabaseRejectsInvalidEncoding() {
        assertThrows(IllegalArgumentException.class, () ->
            databaseTemplateManager.createDatabaseFromTemplate(
                postgres.getHost(), postgres.getFirstMappedPort(),
                postgres.getUsername(), postgres.getPassword(),
                "valid_db", "template0", "UTF8'; DROP TABLE x;--", new HashMap<>()
            )
        );
    }

    @Test
    void testDropDatabaseRejectsInjection(VertxTestContext testContext) {
        reactivePool.withConnection(connection ->
            databaseTemplateManager.dropDatabase(connection, "db; DROP TABLE users;--")
        )
        .onComplete(testContext.failing(cause -> testContext.verify(() -> {
            assertInstanceOf(IllegalArgumentException.class, cause);
            testContext.completeNow();
        })));
    }

    @Test
    void testCreateDatabaseAcceptsValidEncoding(VertxTestContext testContext) {
        String testDbName = "test_db_encoding_" + System.currentTimeMillis();
        databaseTemplateManager.createDatabaseFromTemplate(
                postgres.getHost(), postgres.getFirstMappedPort(), postgres.getUsername(),
                postgres.getPassword(), testDbName, "template0", "UTF8", new HashMap<>())
            .compose(v -> reactivePool.preparedQuery(
                "SELECT pg_encoding_to_char(encoding) FROM pg_database WHERE datname = $1")
                .execute(io.vertx.sqlclient.Tuple.of(testDbName)))
            .transform(TestCleanup.cleanup(() -> databaseTemplateManager.dropDatabaseFromAdmin(
                postgres.getHost(), postgres.getFirstMappedPort(),
                postgres.getUsername(), postgres.getPassword(), testDbName)))
            .onSuccess(rows -> testContext.verify(() -> {
                assertEquals(1, rows.size());
                assertEquals("UTF8", rows.iterator().next().getString(0));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }
}
