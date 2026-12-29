package dev.mars.peegeeq.pgqueue;

import dev.mars.peegeeq.api.database.DatabaseService;
import dev.mars.peegeeq.api.messaging.MessageConsumer;
import dev.mars.peegeeq.api.messaging.MessageProducer;
import dev.mars.peegeeq.db.PeeGeeQManager;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.db.provider.PgDatabaseService;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.config.PeeGeeQTestConfig;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer.SchemaComponent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Promise;
import java.time.Duration;

import java.util.Properties;
import java.util.concurrent.TimeUnit;

import io.vertx.core.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fault-injection IT: forcibly closes the dedicated LISTEN connection and verifies
 * the consumer reconnects (with backoff) and continues to receive messages.
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
public class ListenReconnectFaultInjectionIT {

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();


    private PeeGeeQManager manager;
    private PgNativeQueueFactory factory;
    private MessageProducer<String> producer;
    private MessageConsumer<String> consumer;

    private static final String TOPIC = "reconnect-fault-test";

    @BeforeEach
    void setUp(VertxTestContext testContext) throws Exception {
        // Configure DB for this test run
        Properties testProps = PeeGeeQTestConfig.builder()
                .from(postgres)
                .schema(PostgreSQLTestConstants.TEST_SCHEMA)
                .property("peegeeq.database.pool.shared", "false")
                .property("peegeeq.queue.dead-consumer-detection.enabled", "false")
                .property("peegeeq.queue.consumer-group-retry.enabled", "false")
                .build();

        // Initialize schema
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, PostgreSQLTestConstants.TEST_SCHEMA, SchemaComponent.NATIVE_QUEUE,
                SchemaComponent.DEAD_LETTER_QUEUE);

        // Start manager using a dedicated profile
        PeeGeeQConfiguration cfg = new PeeGeeQConfiguration("listen-reconnect-test", testProps);
        manager = new PeeGeeQManager(cfg, new SimpleMeterRegistry());
        manager.start().onSuccess(v -> testContext.verify(() -> {
            // Use DatabaseService pattern for factory creation
            DatabaseService databaseService = new PgDatabaseService(manager);
            factory = new PgNativeQueueFactory(databaseService);
            producer = factory.createProducer(TOPIC, String.class);
            consumer = factory.createConsumer(TOPIC, String.class, new ConsumerConfig.Builder()
                .mode(ConsumerMode.LISTEN_NOTIFY_ONLY)
                .pollingInterval(Duration.ofMillis(1000))
                .consumerThreads(1)
                .build());
            testContext.completeNow();
        })).onFailure(testContext::failNow);
    }

    @AfterEach
    void tearDown(VertxTestContext context) {
        TestCleanup.run(() -> factory == null ? Future.succeededFuture() : factory.close(),
            () -> manager == null ? Future.succeededFuture() : manager.closeReactive())
            .onSuccess(done -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    void testListenReconnectAfterForcedDisconnect(Vertx vertx, VertxTestContext context) {
        var received = Promise.<String>promise();
        var concrete = (PgNativeQueueConsumer<?>) consumer;
        consumer.subscribe(message -> {
            received.tryComplete(message.getPayload());
            return Future.succeededFuture();
        }).compose(done -> {
            assertTrue(concrete.hasActiveListenConnection());
            concrete.closeSubscriberConnectionForTest();
            return observe(vertx, concrete::hasPendingListenReconnect);
        }).compose(done -> observe(vertx, concrete::hasActiveListenConnection))
            .compose(done -> producer.send("after-reconnect"))
            .compose(sent -> received.future().timeout(5, TimeUnit.SECONDS))
            .onSuccess(value -> context.verify(() -> {
                assertEquals("after-reconnect", value);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    void testUnsubscribeDoesNotReestablishListenConnection(Vertx vertx, VertxTestContext context) {
        var concrete = (PgNativeQueueConsumer<?>) consumer;
        consumer.subscribe(message -> Future.succeededFuture()).compose(done -> {
            concrete.closeSubscriberConnectionForTest();
            return observe(vertx, concrete::hasPendingListenReconnect);
        }).compose(done -> {
            consumer.unsubscribe();
            return consumer.closeAsync();
        }).onSuccess(done -> context.verify(() -> {
            assertFalse(concrete.hasActiveListenConnection());
            assertFalse(concrete.hasPendingListenReconnect());
            assertFalse(concrete.isSubscribed());
            context.completeNow();
        })).onFailure(context::failNow);
    }

    private Future<Void> observe(Vertx vertx, java.util.function.BooleanSupplier observed) {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        return AsyncLoop.repeatWhile(() -> {
            if (observed.getAsBoolean()) return Future.succeededFuture(false);
            assertTrue(System.nanoTime() < limit, "LISTEN state did not change");
            return vertx.timer(20).map(true);
        });
    }
}
