package dev.mars.peegeeq.pgqueue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.peegeeq.db.PeeGeeQManager;
import dev.mars.peegeeq.db.connection.PgCommitOutcomeUnknownException;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.db.provider.PgDatabaseService;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.config.PeeGeeQTestConfig;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer.SchemaComponent;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Future;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** D51. An empty claim releases capacity without a message settlement to start another drain. */
@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
class PgNativeQueueConsumerDrainIntegrationTest {
    private static final String TOPIC = "deferred-drain";
    private static final String LOGGER = "dev.mars.peegeeq.pgqueue.PgNativeQueueConsumer";

    @Container
    static final PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private PeeGeeQManager manager;
    private PeeGeeQConfiguration configuration;
    private VertxPoolAdapter adapter;
    private PgNativeQueueConsumer<String> consumer;

    @BeforeEach
    void setUp(VertxTestContext context) {
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, PostgreSQLTestConstants.TEST_SCHEMA,
                SchemaComponent.NATIVE_QUEUE, SchemaComponent.DEAD_LETTER_QUEUE);
        configuration = new PeeGeeQConfiguration("native-drain-test", PeeGeeQTestConfig.builder()
                .from(postgres)
                .schema(PostgreSQLTestConstants.TEST_SCHEMA)
                .property("peegeeq.metrics.enabled", "false")
                .property("peegeeq.database.pool.shared", "false")
                .property("peegeeq.queue.dead-consumer-detection.enabled", "false")
                .property("peegeeq.queue.consumer-group-retry.enabled", "false")
                .build());
        manager = new PeeGeeQManager(configuration, new SimpleMeterRegistry());
        manager.start()
                .onSuccess(v -> context.verify(() -> {
                    PgDatabaseService database = new PgDatabaseService(manager);
                    adapter = new VertxPoolAdapter(database.getVertx(), database.getPool(), database);
                    context.completeNow();
                }))
                .onFailure(context::failNow);
    }

    @AfterEach
    void tearDown(VertxTestContext context) {
        TestCleanup.run(
                () -> consumer == null ? Future.succeededFuture() : consumer.closeAsync(),
                () -> manager == null ? Future.succeededFuture() : manager.closeReactive())
                .onSuccess(v -> context.completeNow())
                .onFailure(context::failNow);
    }

    private static ConsumerConfig listenOnly() {
        return ConsumerConfig.builder().mode(ConsumerMode.LISTEN_NOTIFY_ONLY)
                .consumerThreads(1).batchSize(1).build();
    }

    private Future<Void> enqueue(String topic) {
        return adapter.getPool().preparedQuery("""
            INSERT INTO queue_messages (topic, payload, headers, status, created_at, visible_at, priority)
            VALUES ($1, '{"value":"pending"}', '{}', 'AVAILABLE', now(), now(), 5)
            """).execute(Tuple.of(topic)).mapEmpty();
    }

    @Test
    @ExpectedErrorLog(logger = LOGGER, message = "Error processing messages for topic missing-outcome: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = IllegalStateException.class)
    void missingDispatcherOutcomeFailsRecovery(VertxTestContext context) {
        String topic = "missing-outcome";
        consumer = new PgNativeQueueConsumer<>(adapter, new ObjectMapper(), topic, String.class,
            null, configuration, listenOnly());
        enqueue(topic).compose(v -> consumer.subscribeGroup("group", message -> Future.succeededFuture(null)))
            .onComplete(context.failing(error -> context.verify(() -> {
                assertInstanceOf(IllegalStateException.class, error);
                assertTrue(error.getMessage().contains("no delivery outcome"));
                assertFalse(consumer.hasActiveListenConnection());
                context.completeNow();
            })));
    }

    @Test
    @ExpectedErrorLog(logger = LOGGER, message = "Error processing messages for topic uncertain-1: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = PgCommitOutcomeUnknownException.class)
    void uncertainClaimCannotStartDelivery(VertxTestContext context) {
        uncertainCommit(1, context);
    }

    @Test
    @ExpectedErrorLog(logger = LOGGER, message = "Error processing messages for topic uncertain-2: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = PgCommitOutcomeUnknownException.class)
    @ExpectedErrorLog(logger = LOGGER, message = "Failed to delete message ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = PgCommitOutcomeUnknownException.class)
    void uncertainDeletionCannotConfirmRecovery(VertxTestContext context) {
        uncertainCommit(2, context);
    }

    private void uncertainCommit(int loseReply, VertxTestContext context) {
        String topic = "uncertain-" + loseReply;
        var transactions = new AtomicInteger();
        var deliveries = new AtomicInteger();
        var unknown = new PgCommitOutcomeUnknownException(new IllegalStateException("lost commit reply"));
        var intercepted = new VertxPoolAdapter(adapter.getVertx(), adapter.getPool(), new PgDatabaseService(manager)) {
            @Override
            <U> Future<U> transaction(java.util.function.Function<SqlConnection, Future<U>> operation) {
                int ordinal = transactions.incrementAndGet();
                return super.transaction(operation).compose(result ->
                    ordinal == loseReply ? Future.failedFuture(unknown) : Future.succeededFuture(result));
            }
        };
        consumer = new PgNativeQueueConsumer<>(intercepted, new ObjectMapper(), topic, String.class,
            null, configuration, listenOnly());
        enqueue(topic).compose(v -> consumer.subscribe(message -> {
            deliveries.incrementAndGet();
            return Future.succeededFuture();
        })).transform(outcome -> {
            assertSame(unknown, outcome.cause());
            assertFalse(consumer.hasActiveListenConnection());
            assertEquals(loseReply, transactions.intValue());
            assertEquals(loseReply - 1, deliveries.intValue());
            return adapter.getPool().preparedQuery("SELECT status FROM queue_messages WHERE topic=$1").execute(Tuple.of(topic));
        }).onSuccess(rows -> context.verify(() -> {
            assertEquals(2 - loseReply, rows.size());
            if (loseReply == 1) assertEquals("LOCKED", rows.iterator().next().getString("status"));
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test
    void reconnectWaitsForTheOccupiedSlotThenExecutesAClaim(VertxTestContext context) {
        var entered = io.vertx.core.Promise.<Void>promise();
        var release = io.vertx.core.Promise.<Void>promise();
        var connections = new AtomicInteger();
        var claims = new AtomicInteger();
        var tracked = new VertxPoolAdapter(adapter.getVertx(), adapter.getPool(), new PgDatabaseService(manager)) {
            @Override
            public io.vertx.pgclient.PgConnectOptions getConnectOptions() {
                connections.incrementAndGet();
                return super.getConnectOptions();
            }
        };
        String topic = "occupied-reconnect";
        consumer = new PgNativeQueueConsumer<>(tracked, new ObjectMapper(), topic, String.class,
            null, configuration, listenOnly()) {
            @Override
            Future<RowSet<Row>> claimMessages(SqlConnection connection, String sql, Tuple params) {
                claims.incrementAndGet();
                return super.claimMessages(connection, sql, params);
            }
        };
        consumer.subscribe(message -> {
            entered.tryComplete();
            return release.future();
        }).compose(v -> enqueue(topic)).compose(v -> {
            consumer.processAvailableMessages();
            return entered.future();
        }).compose(v -> {
            consumer.closeSubscriberConnectionForTest();
            return observe(() -> connections.intValue() >= 2);
        }).compose(v -> {
            assertFalse(consumer.hasActiveListenConnection());
            int before = claims.intValue();
            release.complete();
            return observe(() -> consumer.hasActiveListenConnection()).map(done -> {
                assertTrue(claims.intValue() > before, "Readiness requires a new claim");
                return (Void) null;
            });
        }).timeout(10, TimeUnit.SECONDS).transform(TestCleanup.cleanup(() -> {
            release.tryComplete();
            return Future.succeededFuture();
        })).onSuccess(v -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    void recoveryEndsBeforeTheNextClaimSettles(VertxTestContext context) {
        var release = io.vertx.core.Promise.<Void>promise();
        var next = io.vertx.core.Promise.<Void>promise();
        var claims = new AtomicInteger();
        consumer = new PgNativeQueueConsumer<>(adapter, new ObjectMapper(), TOPIC, String.class,
                null, configuration, listenOnly()) {
            @Override
            Future<RowSet<Row>> claimMessages(SqlConnection connection, String sql, Tuple params) {
                if (claims.incrementAndGet() == 1) processAvailableMessages();
                else {
                    next.tryComplete();
                    return release.future().compose(v -> super.claimMessages(connection, sql, params));
                }
                return super.claimMessages(connection, sql, params);
            }
        };
        var subscribed = consumer.subscribe(message -> Future.failedFuture(new AssertionError("Unexpected delivery")));
        Future.all(subscribed, next.future()).timeout(5, TimeUnit.SECONDS)
            .transform(TestCleanup.cleanup(() -> {
                release.tryComplete();
                return Future.succeededFuture();
            })).onSuccess(done -> context.verify(() -> {
                assertEquals(2, claims.intValue());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    void aMissingWriterSecretCannotFallBackToRoleOnly(VertxTestContext context) {
        var options = new PeeGeeQConfiguration("native-drain-test", PeeGeeQTestConfig.builder()
            .from(postgres).schema(PostgreSQLTestConstants.TEST_SCHEMA)
            .property("peegeeq.database.eligibility.url", "https://localhost/writer")
            .property("peegeeq.database.eligibility.profile", "A")
            .property("peegeeq.database.eligibility.cluster-id", "test")
            .property("peegeeq.database.eligibility.incarnation", "one")
            .property("peegeeq.database.eligibility.auth-reference", "missing-writer-token-" + java.util.UUID.randomUUID())
            .build());
        consumer = new PgNativeQueueConsumer<>(adapter, new ObjectMapper(), TOPIC, String.class,
            null, options, listenOnly());
        consumer.subscribe(message -> Future.failedFuture(new AssertionError("Unexpected delivery")))
            .onComplete(context.failing(error -> context.verify(() -> {
                assertInstanceOf(IllegalStateException.class, error);
                assertFalse(consumer.hasActiveListenConnection());
                assertTrue(consumer.hasPendingListenReconnect());
                context.completeNow();
            })));
    }

    @Test
    @io.vertx.junit5.Timeout(value = 2, timeUnit = TimeUnit.MINUTES)
    void deferredDrainExecutesFiveThousandConsecutiveEmptyClaims(VertxTestContext context) {
        AtomicInteger completed = new AtomicInteger();
        consumer = new PgNativeQueueConsumer<>(adapter, new ObjectMapper(), TOPIC, String.class,
                null, configuration, listenOnly()) {
            @Override
            Future<RowSet<Row>> claimMessages(SqlConnection connection, String sql, Tuple params) {
                return super.claimMessages(connection, sql, params).map(rows -> {
                    assertEquals(0, rows.size());
                    if (completed.incrementAndGet() < 5_000) {
                        // The transaction still holds the single reservation. Both requests
                        // must result in just one more claim.
                        processAvailableMessages();
                        processAvailableMessages();
                    }
                    return rows;
                });
            }
        };
        consumer.subscribe(message -> Future.failedFuture(new AssertionError("Unexpected delivery")))
                .compose(done -> observe(() -> completed.intValue() >= 5_000))
                .onSuccess(v -> context.verify(() -> {
                    assertEquals(5_000, completed.intValue());
                    context.completeNow();
                }))
                .onFailure(context::failNow);
    }

    @Test
    void deferredDrainDeliversMessageInsertedAfterEmptyClaim(VertxTestContext context) {
        List<String> delivered = new CopyOnWriteArrayList<>();
        AtomicInteger claims = new AtomicInteger();
        consumer = new PgNativeQueueConsumer<>(adapter, new ObjectMapper(), TOPIC, String.class,
                null, configuration, listenOnly()) {
            @Override
            Future<RowSet<Row>> claimMessages(SqlConnection connection, String sql, Tuple params) {
                return super.claimMessages(connection, sql, params).compose(rows -> {
                    if (claims.incrementAndGet() != 1) {
                        return Future.succeededFuture(rows);
                    }
                    assertEquals(0, rows.size());
                    processAvailableMessages();
                    return connection.preparedQuery("""
                            INSERT INTO queue_messages (topic, payload, headers, status, created_at, visible_at, priority)
                            VALUES ($1, '{"value":"late"}', '{}', 'AVAILABLE', now(), now(), 5)
                            """).execute(Tuple.of(TOPIC)).map(rows);
                });
            }
        };
        consumer.subscribe(message -> {
                    delivered.add(message.getPayload());
                    return Future.succeededFuture();
                })
                .compose(done -> observe(() -> !delivered.isEmpty() && claims.intValue() >= 3))
                .compose(v -> adapter.getPool().preparedQuery("SELECT id FROM queue_messages WHERE topic = $1")
                        .execute(Tuple.of(TOPIC)))
                .onSuccess(rows -> context.verify(() -> {
                    assertEquals(List.of("late"), delivered);
                    assertEquals(0, rows.size(), "Deferred delivery must be settled");
                    context.completeNow();
                }))
                .onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(logger = LOGGER, message = "A requested message drain failed for topic " + TOPIC + ": ",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = PgException.class)
    void failedDeferredClaimIsLoggedOnceAndKeepsTheFirstResult(VertxTestContext context) {
        AtomicInteger claims = new AtomicInteger();
        List<String> states = new CopyOnWriteArrayList<>();
        consumer = new PgNativeQueueConsumer<>(adapter, new ObjectMapper(), TOPIC, String.class,
                null, configuration, listenOnly()) {
            @Override
            Future<RowSet<Row>> claimMessages(SqlConnection connection, String sql, Tuple params) {
                int attempt = claims.incrementAndGet();
                if (attempt <= 2) {
                    processAvailableMessages();
                }
                // PostgreSQL rejects a negative LIMIT on the second claim.
                Tuple arguments = attempt == 2 ? Tuple.of(TOPIC, -1, params.getLong(2)) : params;
                return super.claimMessages(connection, sql, arguments).andThen(result -> {
                    if (result.cause() instanceof PgException error) {
                        states.add(error.getSqlState());
                    }
                });
            }
        };
        consumer.subscribe(message -> Future.failedFuture(new AssertionError("Unexpected delivery")))
                .compose(done -> observe(() -> claims.intValue() >= 3))
                .onSuccess(v -> context.verify(() -> {
                    assertEquals(List.of("2201W"), states);
                    assertEquals(3, claims.intValue(), "A failure must not discard a pending request");
                    context.completeNow();
                }))
                .onFailure(context::failNow);
    }
    private Future<Void> observe(java.util.function.BooleanSupplier confirmed) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(110);
        return dev.mars.peegeeq.api.async.AsyncLoop.repeatWhile(() -> {
            if (confirmed.getAsBoolean()) return Future.succeededFuture(false);
            assertTrue(System.nanoTime() < deadline, "Deferred drain did not finish");
            return adapter.getVertx().timer(20).map(true);
        });
    }
}
