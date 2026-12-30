package dev.mars.peegeeq.db.setup;

import dev.mars.peegeeq.api.database.DatabaseConfig;
import dev.mars.peegeeq.api.database.ConnectionPoolConfig;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import java.time.Duration;
import dev.mars.peegeeq.api.database.DatabaseService;
import dev.mars.peegeeq.api.database.QueueConfig;
import dev.mars.peegeeq.api.messaging.ConsumerGroup;
import dev.mars.peegeeq.api.messaging.MessageConsumer;
import dev.mars.peegeeq.api.messaging.MessageProducer;
import dev.mars.peegeeq.api.messaging.QueueBrowser;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.api.setup.DatabaseSetupRequest;
import dev.mars.peegeeq.db.BaseIntegrationTest;
import dev.mars.peegeeq.db.provider.PgQueueFactory;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Future;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import dev.mars.peegeeq.test.vertx.TestCleanup;

/**
 * Integration tests for queue factory creation failures during
 * {@link PeeGeeQDatabaseSetupService#createCompleteSetup}.
 *
 * A setup that requests a queue must either hold a factory for that queue or fail. Each test
 * registers a queue implementation type through the service's own
 * {@code addFactoryRegistration} extension point and drives one failure mode of
 * {@code QueueFactoryProvider.createFactory}: the creator throws, or the creator returns null.
 * A third test proves that a factory created before the failing one is closed.
 */
@Tag(TestCategories.INTEGRATION)
class SetupQueueFactoryFailureIntegrationTest extends BaseIntegrationTest {

    private static final String THROWING_TYPE = "throwing";
    private static final String NULL_TYPE = "nullfactory";
    private static final String WORKING_TYPE = "working";
    private static final String THROWING_QUEUE = "factory_failure_throwing_queue";
    private static final String EARLIER_WORKING_QUEUE = "factory_failure_earlier_queue";
    private static final String LATER_THROWING_QUEUE = "factory_failure_later_queue";
    private static final String NULL_QUEUE = "factory_failure_null_queue";
    private static final String CREATOR_FAILURE = "queue factory creator rejected the configuration";
    private static final String REGISTRATION_FAILURE = "queue factory registration rejected the registrar";

    private DatabaseConfig setupDb(String dbName) {
        return new DatabaseConfig.Builder()
                .host(getPostgres().getHost())
                .port(getPostgres().getFirstMappedPort())
                .databaseName(dbName)
                .username(getPostgres().getUsername())
                .password(getPostgres().getPassword())
                .schema(PostgreSQLTestConstants.TEST_SCHEMA)
                .templateDatabase("template0")
                .encoding("UTF8")
                .build();
    }

    private static boolean chainContains(Throwable error, Class<? extends Throwable> type, String messagePart) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (type.isInstance(t) && t.getMessage() != null && t.getMessage().contains(messagePart)) {
                return true;
            }
        }
        return false;
    }

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "Failed to create queue factory for queue: " + THROWING_QUEUE,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = IllegalStateException.class)
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "Failed to create database setup: factory-failure-throwing-",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void createFailsWhenQueueFactoryCreatorThrows(VertxTestContext ctx) {
        String dbName = "factory_failure_throwing_db_" + System.currentTimeMillis();
        String setupId = "factory-failure-throwing-" + System.currentTimeMillis();

        PeeGeeQDatabaseSetupService service = new PeeGeeQDatabaseSetupService();
        service.addFactoryRegistration(registrar -> registrar.registerFactory(THROWING_TYPE,
                (databaseService, configuration) -> {
                    throw new IllegalStateException(CREATOR_FAILURE);
                }));
        QueueConfig queue = new QueueConfig.Builder()
                .queueName(THROWING_QUEUE)
                .implementationType(THROWING_TYPE)
                .build();
        DatabaseSetupRequest request = new DatabaseSetupRequest(
                setupId, setupDb(dbName), List.of(queue), List.of(), Map.of());

        service.createCompleteSetup(request)
                .transform(ar -> {
                    if (ar.succeeded()) {
                        // The create reported success without a factory for the requested queue.
                        // Remove the provisioned database before failing the test.
                        return service.destroySetup(setupId).transform(destroyed -> Future.failedFuture(
                                new AssertionError("create must fail when the queue factory creator throws, "
                                        + "but returned status " + ar.result().getStatus()
                                        + " with queue factories " + ar.result().getQueueFactories().keySet())));
                    }
                    assertTrue(chainContains(ar.cause(), IllegalStateException.class, CREATOR_FAILURE),
                            "failure must carry the creator's exception, got: " + ar.cause());
                    return Future.succeededFuture();
                })
                .compose(v -> service.getSetupStatus(setupId).transform(ar -> {
                    assertTrue(ar.failed(), "the setup must not remain active after the failed create");
                    return Future.succeededFuture();
                }))
                .transform(TestCleanup.cleanup(() -> service.close()))
                .onSuccess(v -> ctx.completeNow())
                .onFailure(ctx::failNow);
    }

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "Failed to create queue factory for queue: " + NULL_QUEUE,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = IllegalStateException.class)
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "Failed to create database setup: factory-failure-null-",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void createFailsWhenQueueFactoryCreatorReturnsNull(VertxTestContext ctx) {
        String dbName = "factory_failure_null_db_" + System.currentTimeMillis();
        String setupId = "factory-failure-null-" + System.currentTimeMillis();

        PeeGeeQDatabaseSetupService service = new PeeGeeQDatabaseSetupService();
        service.addFactoryRegistration(registrar -> registrar.registerFactory(NULL_TYPE,
                (databaseService, configuration) -> null));
        QueueConfig queue = new QueueConfig.Builder()
                .queueName(NULL_QUEUE)
                .implementationType(NULL_TYPE)
                .build();
        DatabaseSetupRequest request = new DatabaseSetupRequest(
                setupId, setupDb(dbName), List.of(queue), List.of(), Map.of());

        service.createCompleteSetup(request)
                .transform(ar -> {
                    if (ar.succeeded()) {
                        // The create reported success with a null factory for the requested queue.
                        // Remove the provisioned database before failing the test.
                        return service.destroySetup(setupId).transform(destroyed -> Future.failedFuture(
                                new AssertionError("create must fail when the queue factory creator returns null, "
                                        + "but returned status " + ar.result().getStatus()
                                        + " with queue factories " + ar.result().getQueueFactories())));
                    }
                    assertTrue(chainContains(ar.cause(), IllegalStateException.class, NULL_QUEUE),
                            "failure must name the queue whose factory was null, got: " + ar.cause());
                    return Future.succeededFuture();
                })
                .compose(v -> service.getSetupStatus(setupId).transform(ar -> {
                    assertTrue(ar.failed(), "the setup must not remain active after the failed create");
                    return Future.succeededFuture();
                }))
                .transform(TestCleanup.cleanup(() -> service.close()))
                .onSuccess(v -> ctx.completeNow())
                .onFailure(ctx::failNow);
    }

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "Failed to create queue factory for queue: " + LATER_THROWING_QUEUE,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = IllegalStateException.class)
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "Failed to create database setup: factory-failure-earlier-",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void createClosesEarlierFactoriesWhenLaterCreatorThrows(VertxTestContext ctx) {
        String dbName = "factory_failure_earlier_db_" + System.currentTimeMillis();
        String setupId = "factory-failure-earlier-" + System.currentTimeMillis();

        AtomicReference<QueueFactory> earlierFactory = new AtomicReference<>();
        PeeGeeQDatabaseSetupService service = new PeeGeeQDatabaseSetupService();
        service.addFactoryRegistration(registrar -> {
            registrar.registerFactory(WORKING_TYPE, (databaseService, configuration) -> {
                QueueFactory factory = new WorkingQueueFactory(databaseService);
                earlierFactory.set(factory);
                return factory;
            });
            registrar.registerFactory(THROWING_TYPE, (databaseService, configuration) -> {
                throw new IllegalStateException(CREATOR_FAILURE);
            });
        });
        QueueConfig earlierQueue = new QueueConfig.Builder()
                .queueName(EARLIER_WORKING_QUEUE)
                .implementationType(WORKING_TYPE)
                .build();
        QueueConfig laterQueue = new QueueConfig.Builder()
                .queueName(LATER_THROWING_QUEUE)
                .implementationType(THROWING_TYPE)
                .build();
        DatabaseSetupRequest request = new DatabaseSetupRequest(
                setupId, setupDb(dbName), List.of(earlierQueue, laterQueue), List.of(), Map.of());

        service.createCompleteSetup(request)
                .<Boolean>transform(ar -> {
                    if (ar.succeeded()) {
                        return service.destroySetup(setupId).transform(destroyed -> Future.<Boolean>failedFuture(
                                new AssertionError("create must fail when a later queue factory creator throws, "
                                        + "but returned status " + ar.result().getStatus())));
                    }
                    assertTrue(chainContains(ar.cause(), IllegalStateException.class, CREATOR_FAILURE),
                            "failure must carry the creator's exception, got: " + ar.cause());
                    assertNotNull(earlierFactory.get(), "the earlier queue's factory must have been created");
                    return earlierFactory.get().isHealthy();
                })
                .compose(healthy -> {
                    assertFalse(healthy, "the factory created before the failure must be closed, "
                            + "because the failed setup does not own it");
                    return Future.succeededFuture();
                })
                .transform(TestCleanup.cleanup(() -> service.close()))
                .onSuccess(v -> ctx.completeNow())
                .onFailure(ctx::failNow);
    }

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "Failed to apply factory registration: " + REGISTRATION_FAILURE,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = IllegalStateException.class)
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService",
            message = "Failed to create database setup: factory-failure-registration-",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void createFailsWhenFactoryRegistrationThrows(VertxTestContext ctx) {
        String dbName = "factory_failure_registration_db_" + System.currentTimeMillis();
        String setupId = "factory-failure-registration-" + System.currentTimeMillis();

        PeeGeeQDatabaseSetupService service = new PeeGeeQDatabaseSetupService();
        service.addFactoryRegistration(registrar -> {
            throw new IllegalStateException(REGISTRATION_FAILURE);
        });
        DatabaseSetupRequest request = new DatabaseSetupRequest(
                setupId, setupDb(dbName), List.of(), List.of(), Map.of());

        service.createCompleteSetup(request)
                .transform(ar -> {
                    if (ar.succeeded()) {
                        // The create reported success although a factory registration failed.
                        // Remove the provisioned database before failing the test.
                        return service.destroySetup(setupId).transform(destroyed -> Future.failedFuture(
                                new AssertionError("create must fail when a factory registration throws, "
                                        + "but returned status " + ar.result().getStatus())));
                    }
                    assertTrue(chainContains(ar.cause(), IllegalStateException.class, REGISTRATION_FAILURE),
                            "failure must carry the registration's exception, got: " + ar.cause());
                    return Future.succeededFuture();
                })
                .compose(v -> service.getSetupStatus(setupId).transform(ar -> {
                    assertTrue(ar.failed(), "the setup must not remain active after the failed create");
                    return Future.succeededFuture();
                }))
                .transform(TestCleanup.cleanup(() -> service.close()))
                .onSuccess(v -> ctx.completeNow())
                .onFailure(ctx::failNow);
    }

    @Test
    void queueFactoriesReceiveIsolatedSettingsOnCreateAndReconnect(VertxTestContext ctx) {
        String id = "scoped_" + System.currentTimeMillis();
        var service = new PeeGeeQDatabaseSetupService();
        var seen = new java.util.ArrayList<PeeGeeQConfiguration>();
        service.addFactoryRegistration(registrar -> registrar.registerFactory("native", (database, options) -> {
            seen.add((PeeGeeQConfiguration) options.get("peeGeeQConfiguration"));
            return new WorkingQueueFactory(database);
        }));
        var db = new DatabaseConfig.Builder().host(getPostgres().getHost()).port(getPostgres().getFirstMappedPort())
                .username(getPostgres().getUsername()).password(getPostgres().getPassword()).databaseName(id)
                .schema(PostgreSQLTestConstants.TEST_SCHEMA)
                .poolConfig(new ConnectionPoolConfig(0, 4, Duration.ofMinutes(2),
                        Duration.ofSeconds(7), Duration.ofSeconds(9))).build();
        var queues = List.of(
                new QueueConfig.Builder().queueName("early").implementationType("native").maxRetries(1)
                        .visibilityTimeoutSeconds(11).batchSize(2).pollingInterval(Duration.ofSeconds(2)).build(),
                new QueueConfig.Builder().queueName("late").implementationType("native").maxRetries(6)
                        .visibilityTimeoutSeconds(57).batchSize(8).pollingInterval(Duration.ofSeconds(8)).build());
        var request = new DatabaseSetupRequest(id, db, queues, List.of(), Map.of());
        service.createCompleteSetup(request)
                .compose(created -> service.detachSetup(id))
                .compose(v -> service.connectToExistingSetup(request))
                .map(connected -> {
                    assertEquals(4, seen.size());
                    for (var expected : queues) {
                        assertEquals(2, seen.stream().filter(config -> {
                            var actual = config.getQueueConfig();
                            return actual.getBatchSize() == expected.getBatchSize()
                                    && actual.getMaxRetries() == expected.getMaxRetries()
                                    && actual.getPollingInterval().equals(expected.getPollingInterval())
                                    && actual.getVisibilityTimeout().equals(expected.getVisibilityTimeout());
                        }).count());
                    }
                    for (var config : seen) {
                        assertEquals(4, config.getPoolConfig().getMaxSize());
                        assertEquals(Duration.ofSeconds(7), config.getPoolConfig().getConnectionTimeout());
                        assertEquals(Duration.ofSeconds(9), config.getPoolConfig().getIdleTimeout());
                        assertEquals(Duration.ofMinutes(2), config.getPoolConfig().getMaxLifetime());
                        assertEquals(db.getPassword(), config.getDatabaseConfig().getPassword());
                    }
                    return (Void) null;
                }).transform(TestCleanup.cleanup(service::close))
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    @Test
    void rememberedSetupRestoresPoolLimits(VertxTestContext ctx) {
        String id = "remember_" + System.currentTimeMillis();
        var registry = new DatabaseConfig.Builder().host(getPostgres().getHost())
                .port(getPostgres().getFirstMappedPort()).databaseName(getPostgres().getDatabaseName())
                .username(getPostgres().getUsername()).password(getPostgres().getPassword()).schema(id).build();
        var db = new DatabaseConfig.Builder().host(registry.getHost()).port(registry.getPort())
                .username(registry.getUsername()).password(registry.getPassword()).databaseName(id).schema(id)
                .poolConfig(new ConnectionPoolConfig(0, 3, null, Duration.ofSeconds(7), Duration.ZERO)).build();
        var writer = new PeeGeeQDatabaseSetupService(null, registry, ref -> Future.succeededFuture(db.getPassword()));
        var reader = new PeeGeeQDatabaseSetupService(null, registry, ref -> Future.succeededFuture(db.getPassword()));
        writer.createCompleteSetup(new DatabaseSetupRequest(id, db, List.of(), List.of(), Map.of(), true, "ref"))
                .transform(TestCleanup.cleanup(writer::close))
                .compose(v -> reader.reloadPersistedSetups())
                .compose(report -> reader.getDatabaseConfig(id))
                .map(actual -> {
                    assertEquals(3, actual.getPoolConfig().getMaxSize());
                    assertEquals(Duration.ofSeconds(7), actual.getPoolConfig().getConnectionTimeout());
                    assertEquals(Duration.ZERO, actual.getPoolConfig().getIdleTimeout());
                    assertNull(actual.getPoolConfig().getMaxLifetime());
                    return (Void) null;
                }).transform(TestCleanup.cleanup(reader::close))
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    @Test
    void failedCloseRestoresQueueAndAllowsRetry(VertxTestContext ctx) {
        String id = "retry_" + System.currentTimeMillis();
        var service = new PeeGeeQDatabaseSetupService();
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        service.addFactoryRegistration(registrar -> registrar.registerFactory("native", (database, options) ->
                first.getAndSet(false) ? new WorkingQueueFactory(database) {
                    @Override
                    public Future<Void> close() {
                        return Future.failedFuture(new IllegalStateException("failed close"));
                    }
                } : new WorkingQueueFactory(database)));
        var queue = new QueueConfig.Builder().queueName("retry_queue").implementationType("native").build();
        var request = new DatabaseSetupRequest(id, setupDb(id), List.of(queue), List.of(), Map.of());
        service.createCompleteSetup(request).compose(setup -> {
            var original = setup.getQueueFactories().get("retry_queue");
            return service.removeQueue(id, "retry_queue").transform(result -> {
                assertInstanceOf(IllegalStateException.class, result.cause());
                assertNotNull(setup.getQueueConfig("retry_queue"));
                assertNotSame(original, setup.getQueueFactories().get("retry_queue"));
                return service.removeQueue(id, "retry_queue");
            });
        }).compose(v -> service.detachSetup(id))
                .compose(v -> service.connectToExistingSetup(request))
                .map(reloaded -> {
                    assertFalse(reloaded.getQueueFactories().containsKey("retry_queue"));
                    assertNull(reloaded.getQueueConfig("retry_queue"));
                    return (Void) null;
                }).transform(TestCleanup.cleanup(service::close))
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    /** Queue factory that creates successfully. Its messaging operations are not exercised. */
    private static class WorkingQueueFactory extends PgQueueFactory {
        WorkingQueueFactory(DatabaseService databaseService) {
            super(databaseService);
        }

        @Override
        public <T> MessageProducer<T> createProducer(String topic, Class<T> payloadType) {
            throw new UnsupportedOperationException("not exercised by this test");
        }

        @Override
        public <T> MessageConsumer<T> createConsumer(String topic, Class<T> payloadType) {
            throw new UnsupportedOperationException("not exercised by this test");
        }

        @Override
        public <T> ConsumerGroup<T> createConsumerGroup(String groupName, String topic, Class<T> payloadType) {
            throw new UnsupportedOperationException("not exercised by this test");
        }

        @Override
        public <T> Future<QueueBrowser<T>> createBrowser(String topic, Class<T> payloadType) {
            return Future.failedFuture(new UnsupportedOperationException("not exercised by this test"));
        }

        @Override
        public String getImplementationType() {
            return WORKING_TYPE;
        }

        @Override
        protected Future<Void> closeResources() {
            return Future.succeededFuture();
        }
    }
}
