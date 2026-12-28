package dev.mars.peegeeq.outbox;

import dev.mars.peegeeq.api.messaging.ConsumerGroup;
import dev.mars.peegeeq.api.messaging.Message;
import dev.mars.peegeeq.api.messaging.MessageHandler;
import dev.mars.peegeeq.db.PeeGeeQManager;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.db.provider.PgDatabaseService;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.config.PeeGeeQTestConfig;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer.SchemaComponent;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A filtered claim must leave every later row in the database's (created_at, id) order reachable. */
@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
@Execution(ExecutionMode.SAME_THREAD)
class OutboxFilteredScanOrderIntegrationTest {
    private static final String OUTBOX = PostgreSQLTestConstants.TEST_SCHEMA + ".outbox";

    @Container
    private static final PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private PeeGeeQManager manager;
    private OutboxFactory factory;
    private final String topic = "filtered-order-" + UUID.randomUUID();

    @AfterEach
    void tearDown(VertxTestContext context) {
        TestCleanup.run(
                        () -> factory != null ? factory.close() : Future.succeededFuture(),
                        () -> manager != null ? manager.closeReactive() : Future.succeededFuture())
                .onSuccess(v -> context.completeNow())
                .onFailure(context::failNow);
    }

    @Test
    void groupRejectionDoesNotHideALowerId(VertxTestContext context) {
        verifyDelivery(1, true, false, context);
    }

    @Test
    void memberRejectionDoesNotHideALowerId(VertxTestContext context) {
        verifyDelivery(1, false, false, context);
    }

    @Test
    void fullRejectedBatchDoesNotHideALowerId(VertxTestContext context) {
        verifyDelivery(3, true, false, context);
    }

    @Test
    void equalTimestampsAdvanceById(VertxTestContext context) {
        verifyDelivery(1, true, true, context);
    }

    private void verifyDelivery(int slots, boolean groupFilter, boolean tied, VertxTestContext context) {
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, PostgreSQLTestConstants.TEST_SCHEMA,
                SchemaComponent.QUEUE_ALL);
        var properties = PeeGeeQTestConfig.builder().from(postgres)
                .schema(PostgreSQLTestConstants.TEST_SCHEMA)
                .property("peegeeq.queue.polling-interval", "PT0.5S")
                .property("peegeeq.consumer.threads", Integer.toString(slots))
                .build();
        var config = new PeeGeeQConfiguration("default", properties);
        manager = new PeeGeeQManager(config, new SimpleMeterRegistry());
        manager.start().compose(v -> {
            factory = new OutboxFactory(new PgDatabaseService(manager), config);
            var producer = factory.createProducer(topic, String.class);
            ConsumerGroup<String> group = factory.createConsumerGroup("test-group", topic, String.class);
            Set<String> rejected = ConcurrentHashMap.newKeySet();
            AtomicInteger deliveries = new AtomicInteger();
            Promise<Void> delivered = Promise.promise();
            Predicate<Message<String>> filter = message -> {
                if ("Keep".equals(message.getPayload())) return true;
                rejected.add(message.getPayload());
                return false;
            };
            MessageHandler<String> handler = message -> {
                context.verify(() -> {
                    assertEquals("Keep", message.getPayload());
                    assertEquals(Set.of("Drop-1", "Drop-2", "Drop-3"), rejected);
                });
                deliveries.incrementAndGet();
                delivered.tryComplete();
                return Future.succeededFuture();
            };
            if (groupFilter) {
                group.setGroupFilter(filter);
                group.addConsumer("member-1", handler);
            } else {
                group.addConsumer("member-1", handler, filter);
            }

            // For the tied case Keep has the highest id. Otherwise it has the lowest id and latest timestamp.
            return producer.send(tied ? "Drop-1" : "Keep")
                    .compose(sent -> producer.send("Drop-2"))
                    .compose(sent -> producer.send("Drop-3"))
                    .compose(sent -> producer.send(tied ? "Keep" : "Drop-1"))
                    .compose(sent -> setClaimOrder(tied))
                    .compose(updated -> group.start())
                    .compose(started -> delivered.future())
                    .compose(received -> group.stop())
                    .compose(stopped -> manager.getPool().preparedQuery("""
                            SELECT payload->>'value' AS body, status, retry_count
                            FROM %s WHERE topic = $1
                            """.formatted(OUTBOX)).execute(Tuple.of(topic)))
                    .map(rows -> {
                        assertEquals(1, deliveries.intValue());
                        assertEquals(4, rows.size());
                        for (var row : rows) {
                            boolean keep = "Keep".equals(row.getString("body"));
                            assertEquals(keep ? "COMPLETED" : "PENDING", row.getString("status"));
                            assertEquals(0, row.getInteger("retry_count"));
                        }
                        return (Void) null;
                    });
        }).onSuccess(v -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> setClaimOrder(boolean tied) {
        String sql = """
                UPDATE %s SET created_at = CASE WHEN payload->>'value' = 'Keep' AND NOT $2
                    THEN now() + INTERVAL '1 microsecond' ELSE now() END
                WHERE topic = $1
                """.formatted(OUTBOX);
        return manager.getPool().withTransaction(connection -> connection.preparedQuery(sql)
                .execute(Tuple.of(topic, tied))).map(rows -> {
                    assertEquals(4, rows.rowCount());
                    return null;
                });
    }
}
