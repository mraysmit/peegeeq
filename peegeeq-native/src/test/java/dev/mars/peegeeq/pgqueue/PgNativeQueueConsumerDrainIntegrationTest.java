package dev.mars.peegeeq.pgqueue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.peegeeq.db.PeeGeeQManager;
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

    @Test
    @io.vertx.junit5.Timeout(value = 2, timeUnit = TimeUnit.MINUTES)
    void subscriptionWaitsForFiveThousandConsecutiveEmptyClaims(VertxTestContext context) {
        AtomicInteger completed = new AtomicInteger();
        consumer = new PgNativeQueueConsumer<>(adapter, new ObjectMapper(), TOPIC, String.class,
                null, configuration, listenOnly()) {
            @Override
            Future<RowSet<Row>> claimMessages(SqlConnection connection, String sql, Tuple params) {
                return super.claimMessages(connection, sql, params).map(rows -> {
                    assertEquals(0, rows.size());
                    if (completed.incrementAndGet() < 5_000) {
                        // The transaction still holds the single reservation. Both requests
                        // must result in just one more claim before subscribe completes.
                        processAvailableMessages();
                        processAvailableMessages();
                    }
                    return rows;
                });
            }
        };
        consumer.subscribe(message -> Future.failedFuture(new AssertionError("Unexpected delivery")))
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
                .compose(v -> adapter.getPool().preparedQuery("SELECT id FROM queue_messages WHERE topic = $1")
                        .execute(Tuple.of(TOPIC)))
                .onSuccess(rows -> context.verify(() -> {
                    assertEquals(List.of("late"), delivered);
                    assertEquals(0, rows.size(), "Subscription must wait for settlement of the deferred delivery");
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
                .onSuccess(v -> context.verify(() -> {
                    assertEquals(List.of("2201W"), states);
                    assertEquals(3, claims.intValue(), "A failure must not discard a pending request");
                    context.completeNow();
                }))
                .onFailure(context::failNow);
    }
}
