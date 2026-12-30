package dev.mars.peegeeq.runtime;

import dev.mars.peegeeq.api.EventStore;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.bitemporal.BiTemporalEventStoreFactory;
import dev.mars.peegeeq.db.PeeGeeQDefaults;
import dev.mars.peegeeq.db.PeeGeeQManager;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.outbox.OutboxFactory;
import dev.mars.peegeeq.pgqueue.PgNativeQueueFactory;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.config.PeeGeeQTestConfig;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer.SchemaComponent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
class ManagedWriteIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();
    private static final String SCHEMA = PostgreSQLTestConstants.TEST_SCHEMA;
    private PeeGeeQManager manager;
    private QueueFactory factory;
    private EventStore<String> events;

    @BeforeEach
    void start(Vertx vertx, VertxTestContext ctx) {
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, SCHEMA,
                SchemaComponent.QUEUE_ALL, SchemaComponent.BITEMPORAL);
        var config = new PeeGeeQConfiguration("blocked", PeeGeeQTestConfig.builder().from(postgres).schema(SCHEMA)
                .property("peegeeq.database.operation-timeout-ms", "2000")
                .property("peegeeq.database.statement-timeout-ms", "300").build());
        manager = new PeeGeeQManager(config, new SimpleMeterRegistry(), vertx);
        manager.start().onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    @AfterEach
    void close(VertxTestContext ctx) {
        TestCleanup.run(
                () -> events == null ? Future.succeededFuture() : events.close(),
                () -> factory == null ? Future.succeededFuture() : factory.close(),
                () -> manager == null ? Future.succeededFuture() : manager.closeReactive())
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.pgqueue.PgNativeQueueProducer",
            message = "Failed to send message to topic locked_native:", messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void nativeWriteTimesOut(VertxTestContext ctx) {
        factory = new PgNativeQueueFactory(manager.getDatabaseService(), manager.getConfiguration());
        checkProducer("queue_messages", "locked_native", ctx);
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.outbox.OutboxProducer",
            message = "Failed to send message to outbox topic locked_outbox",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = PgException.class)
    void outboxWriteTimesOut(VertxTestContext ctx) {
        factory = new OutboxFactory(manager.getDatabaseService(), manager.getConfiguration());
        checkProducer("outbox", "locked_outbox", ctx);
    }

    private void checkProducer(String table, String topic, VertxTestContext ctx) {
        var producer = factory.createProducer(topic, String.class);
        blocked(table, "topic = '" + topic + "'", () -> producer.send("payload"))
                .transform(TestCleanup.cleanup(() -> {
                    producer.close();
                    return Future.succeededFuture();
                })).onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.bitemporal.PgBiTemporalEventStore",
            message = "Failed to append bi-temporal event:", messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = PgException.class)
    void eventAppendTimesOut(Vertx vertx, VertxTestContext ctx) {
        events = new BiTemporalEventStoreFactory(vertx, manager)
                .createEventStore(String.class, "bitemporal_event_log");
        blocked("bitemporal_event_log", "event_type = 'LockedEvent'",
                () -> events.appendBuilder().eventType("LockedEvent").validTime(Instant.now()).payload("value").execute())
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    private Future<Void> blocked(String table, String predicate, Supplier<Future<?>> write) {
        String qualified = SCHEMA + "." + table;
        var metrics = manager.getCircuitBreakerManager()
                .getCircuitBreaker("db.pool." + PeeGeeQDefaults.DEFAULT_POOL_ID).getMetrics();
        int before = metrics.getNumberOfSuccessfulCalls();
        return manager.getPool().withTransaction(lock -> lock.query("LOCK TABLE " + qualified + " IN SHARE MODE")
                .execute().compose(v -> write.get().timeout(4, TimeUnit.SECONDS))
                .transform(result -> {
                    var cancelled = assertInstanceOf(PgException.class, result.cause());
                    assertEquals("57014", cancelled.getSqlState());
                    // A PostgreSQL cancellation response proves the server was reachable.
                    assertTrue(metrics.getNumberOfSuccessfulCalls() > before);
                    return Future.<Void>succeededFuture();
                }))
                .compose(v -> manager.getPool().query("SELECT count(*) FROM " + qualified + " WHERE " + predicate).execute())
                .map(rows -> {
                    assertEquals(0L, rows.iterator().next().getLong(0));
                    return null;
                });
    }
}
