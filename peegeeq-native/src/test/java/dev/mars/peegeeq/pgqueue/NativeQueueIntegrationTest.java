package dev.mars.peegeeq.pgqueue;

/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */


import dev.mars.peegeeq.api.QueueFactoryRegistrar;
import dev.mars.peegeeq.api.database.DatabaseService;
import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.api.messaging.QueueStats;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import dev.mars.peegeeq.api.messaging.MessageProducer;
import dev.mars.peegeeq.api.messaging.MessageConsumer;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.api.QueueFactoryProvider;
import dev.mars.peegeeq.db.PeeGeeQManager;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.db.provider.PgDatabaseService;
import dev.mars.peegeeq.db.provider.PgQueueFactoryProvider;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer.SchemaComponent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.Checkpoint;
import io.vertx.junit5.Timeout;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.config.PeeGeeQTestConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for the native PostgreSQL queue implementation.
 *
 * This class is part of the PeeGeeQ message queue system, providing
 * production-ready PostgreSQL-based message queuing capabilities.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-13
 * @version 1.0
 */
@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
class NativeQueueIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(NativeQueueIntegrationTest.class);

    @Container
    private static final PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private PeeGeeQManager manager;
    private QueueFactory queueFactory;
    private MessageProducer<String> producer;
    private MessageConsumer<String> consumer;
    private final List<PgNativeQueueFactory> extraFactories = new ArrayList<>();

    @BeforeEach
    void setUp(VertxTestContext testContext) {
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, PostgreSQLTestConstants.TEST_SCHEMA, SchemaComponent.NATIVE_QUEUE, SchemaComponent.OUTBOX, SchemaComponent.DEAD_LETTER_QUEUE);

        Properties testProps = PeeGeeQTestConfig.builder()
                .from(postgres)
                .schema(PostgreSQLTestConstants.TEST_SCHEMA)
                .property("peegeeq.database.pool.max-size", "5")
                .property("peegeeq.database.pool.connection-timeout-ms", "10000")
                .property("peegeeq.database.pool.idle-timeout-ms", "60000")
                .property("peegeeq.queue.polling-interval", "PT1S")
                .property("peegeeq.queue.visibility-timeout", "PT5S")
                .property("peegeeq.metrics.enabled", "true")
                .property("peegeeq.circuit-breaker.enabled", "true")
                .property("peegeeq.queue.consumer-group-retry.enabled", "false")
                .property("peegeeq.queue.dead-consumer-detection.enabled", "false")
                .build();

        PeeGeeQConfiguration config = new PeeGeeQConfiguration("default", testProps);
        manager = new PeeGeeQManager(config, new SimpleMeterRegistry());
        manager.start()
                .compose(v -> {
                    DatabaseService databaseService = new PgDatabaseService(manager);
                    QueueFactoryProvider provider = new PgQueueFactoryProvider();
                    PgNativeFactoryRegistrar.registerWith((QueueFactoryRegistrar) provider);
                    queueFactory = provider.createFactory("native", databaseService);
                    producer = queueFactory.createProducer("test-native-topic", String.class);
                    consumer = queueFactory.createConsumer("test-native-topic", String.class);
                    return manager.getPool().query("DELETE FROM queue_messages").execute().mapEmpty();
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @AfterEach
    void tearDown(VertxTestContext testContext) {
        Future<Void> closeExtras = Future.succeededFuture();
        for (PgNativeQueueFactory f : extraFactories) {
            closeExtras = closeExtras.transform(TestCleanup.cleanup(f::close));
        }
        closeExtras.transform(TestCleanup.cleanup(
                () -> {
                    if (producer != null) producer.close();
                    return Future.succeededFuture();
                },
                () -> queueFactory == null ? Future.succeededFuture() : queueFactory.close(),
                () -> manager == null ? Future.succeededFuture() : manager.closeReactive()))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }



    @Test
    @Timeout(value = 10, timeUnit = TimeUnit.SECONDS)
    void testBasicNativeQueueProducerAndConsumer(VertxTestContext testContext) {
        String testMessage = "Hello, Native Queue!";
        // A strict checkpoint: a second delivery fails the test.
        Checkpoint received = testContext.checkpoint();

        consumer.subscribe(message -> {
            testContext.verify(() -> assertEquals(testMessage, message.getPayload()));
            received.flag();
            return Future.succeededFuture();
        })
            .compose(v -> producer.send(testMessage))
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 10, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueWithHeaders(VertxTestContext testContext) {
        String testMessage = "Native queue message with headers";
        Map<String, String> headers = Map.of(
            "content-type", "text/plain",
            "priority", "high",
            "source", "native-test"
        );

        // A strict checkpoint: a second delivery fails the test.
        Checkpoint received = testContext.checkpoint();

        consumer.subscribe(message -> {
            testContext.verify(() -> {
                assertEquals(testMessage, message.getPayload());
                assertEquals("text/plain", message.getHeaders().get("content-type"));
                assertEquals("high", message.getHeaders().get("priority"));
                assertEquals("native-test", message.getHeaders().get("source"));
            });
            received.flag();
            return Future.succeededFuture();
        })
            .compose(v -> producer.send(testMessage, headers))
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 5, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueListenNotify(VertxTestContext testContext) {
        // LISTEN/NOTIFY delivers the message in real time, inside the 5 s bound.
        String testMessage = "Real-time notification test";
        // A strict checkpoint: a second delivery fails the test.
        Checkpoint received = testContext.checkpoint();

        consumer.subscribe(message -> {
            testContext.verify(() -> assertEquals(testMessage, message.getPayload()));
            received.flag();
            return Future.succeededFuture();
        })
            .compose(v -> producer.send(testMessage))
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueVisibilityTimeout(VertxTestContext testContext) {
        String testMessage = "Visibility timeout test";
        AtomicInteger processingAttempts = new AtomicInteger(0);
        Promise<Void> firstAttempt = Promise.promise();
        Promise<Void> secondAttempt = Promise.promise();

        // Set up consumer before sending so it can immediately pick up the message
        consumer.subscribe(message -> {
            int attempt = processingAttempts.incrementAndGet();
            if (attempt == 1) {
                firstAttempt.tryComplete();
                // Simulate processing failure by not completing the future
                return Promise.<Void>promise().future(); // Never completes
            } else {
                secondAttempt.tryComplete();
                return Future.succeededFuture();
            }
        })
                .compose(v -> producer.send(testMessage))
                .compose(v -> firstAttempt.future())
                .compose(v -> secondAttempt.future())
                .onSuccess(v -> testContext.verify(() -> {
                    assertTrue(processingAttempts.intValue() >= 2);
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueMultipleConsumers(VertxTestContext testContext) {
        int messageCount = 10;
        int consumerCount = 3;

        // Create additional consumers
        List<MessageConsumer<String>> consumers = new ArrayList<>();
        consumers.add(consumer); // Add the existing consumer

        for (int i = 1; i < consumerCount; i++) {
            DatabaseService additionalDatabaseService = new PgDatabaseService(manager);
            PgNativeQueueFactory additionalFactory = new PgNativeQueueFactory(additionalDatabaseService);
            extraFactories.add(additionalFactory);
            consumers.add(additionalFactory.createConsumer("test-native-topic", String.class));
        }

        // A strict checkpoint across all consumers: exactly ten deliveries in total.
        CountDownLatch allReceived = testContext.checkpoint().asLatch(messageCount);

        List<Future<Void>> subscriptions = new ArrayList<>();
        for (MessageConsumer<String> cons : consumers) {
            subscriptions.add(cons.subscribe(message -> {
                allReceived.countDown();
                return Future.succeededFuture();
            }));
        }

        Future.all(subscriptions)
            .compose(v -> {
                List<Future<Void>> sends = new ArrayList<>();
                for (int i = 0; i < messageCount; i++) {
                    sends.add(producer.send("Message " + i));
                }
                return Future.all(sends);
            })
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 15, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueMessageLocking(VertxTestContext testContext) {
        // This test verifies that messages are properly locked during processing
        String testMessage = "Locking test message";
        AtomicInteger processingCount = new AtomicInteger(0);
        Promise<Void> finishProcessing = Promise.promise();

        DatabaseService databaseService2 = new PgDatabaseService(manager);
        PgNativeQueueFactory testQueueFactory = new PgNativeQueueFactory(databaseService2);
        extraFactories.add(testQueueFactory);
        MessageConsumer<String> consumer2 = testQueueFactory.createConsumer("test-native-topic", String.class);

        Promise<Void> locked = Promise.promise();
        consumer.subscribe(message -> {
            processingCount.incrementAndGet();
            locked.tryComplete();
            return finishProcessing.future();
        })
        .compose(v -> producer.send(testMessage))
        .compose(v -> locked.future())
        // The second consumer completes a recovery scan while the first owns the lock.
        .compose(v -> consumer2.subscribe(message -> {
            processingCount.incrementAndGet();
            return Future.failedFuture(new AssertionError("Second consumer claimed a locked message"));
        }))
        .compose(v -> manager.getPool().preparedQuery("SELECT status FROM queue_messages WHERE topic = $1")
                .execute(Tuple.of("test-native-topic")))
        .map(rows -> {
            assertEquals(1, rows.size());
            assertEquals("LOCKED", rows.iterator().next().getString("status"));
            return rows;
        })
        .andThen(result -> finishProcessing.tryComplete())
        .compose(rows -> Future.join(consumer.closeAsync(), consumer2.closeAsync()))
        .onSuccess(v -> testContext.verify(() -> {
            assertEquals(1, processingCount.intValue());
            testContext.completeNow();
        }))
        .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueFailureAndRetry(VertxTestContext testContext) {
        String testMessage = "Retry test message";
        AtomicInteger attemptCount = new AtomicInteger(0);
        Promise<Void> success = Promise.promise();

        // Set up consumer that fails first few times
        consumer.subscribe(message -> {
            int attempt = attemptCount.incrementAndGet();
            if (attempt < 3) {
                // Fail the first 2 attempts
                return Future.failedFuture(
                    new RuntimeException("Simulated processing failure, attempt " + attempt));
            } else {
                // Succeed on the 3rd attempt
                success.tryComplete();
                return Future.succeededFuture();
            }
        })
                .compose(v -> producer.send(testMessage))
                .compose(v -> success.future())
                .compose(v -> consumer.closeAsync())
                .onSuccess(v -> testContext.verify(() -> {
                    assertEquals(3, attemptCount.intValue());
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
    void testFactoryCloseWaitsForNativeConsumerSettlementAndIsIdempotent(
            VertxTestContext testContext) {
        Promise<Void> handlerEntered = Promise.promise();
        Promise<Void> releaseHandler = Promise.promise();

        consumer.subscribe(message -> {
            handlerEntered.tryComplete();
            return releaseHandler.future();
        })
        .compose(v -> producer.send("Message held during factory close"))
        .compose(v -> handlerEntered.future())
        .compose(v -> {
            Future<Void> firstClose = queueFactory.close();
            Future<Void> repeatedClose = queueFactory.close();
            try {
                assertFalse(firstClose.isComplete(),
                        "Factory close must remain pending while a managed handler is pending");
                assertSame(firstClose, repeatedClose,
                        "Repeated factory close must observe the same settlement Future");
            } finally {
                releaseHandler.tryComplete();
            }
            return Future.join(firstClose, repeatedClose).map(ignored -> (Void) null);
        })
        .compose(v -> manager.getPool()
                .preparedQuery("SELECT COUNT(*) AS message_count FROM queue_messages WHERE topic = $1")
                .execute(Tuple.of("test-native-topic")))
        .onSuccess(rows -> testContext.verify(() -> {
            assertEquals(0L, rows.iterator().next().getLong("message_count"),
                    "Factory close must wait for terminal message deletion");
            testContext.completeNow();
        }))
        .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 60, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueDeadLetterIntegration(Vertx vertx, VertxTestContext testContext) {
        // Configure a message that will exceed retry limits
        String testMessage = "Dead letter test message";
        AtomicInteger attemptCount = new AtomicInteger(0);

        // Set up consumer that always fails
        consumer.subscribe(message -> {
            attemptCount.incrementAndGet();
            return Future.failedFuture(
                new RuntimeException("Always fails"));
        })
                .compose(v -> producer.send(testMessage))
                .compose(v -> observe(vertx, 55, () -> manager.getDeadLetterQueueManager()
                        .getStatistics().map(stats -> stats.totalMessages() > 0)))
                .onSuccess(v -> testContext.verify(() -> {
                    int maxRetries = manager.getConfiguration().getQueueConfig().getMaxRetries();
                    assertEquals(maxRetries + 1, attemptCount.intValue(),
                            "with max-retries N a native message is delivered N + 1 times before it is dead-lettered");
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 10, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueMetricsIntegration(Vertx vertx, VertxTestContext testContext) {
        String testMessage = "Metrics integration test";

        Promise<Void> handlerInvoked = Promise.promise();
        logger.debug("TEST: About to subscribe consumer to topic: test-native-topic");
        consumer.subscribe(message -> {
            logger.debug("TEST: Consumer received message: {}", message.getId());
            handlerInvoked.tryComplete();
            return Future.succeededFuture();
        })
                .compose(v -> producer.send(testMessage))
                .compose(v -> handlerInvoked.future())
                .compose(v -> observe(vertx, 8, () -> {
                    var metrics = manager.getMetrics().getSummary();
                    return Future.succeededFuture(metrics.getMessagesSent() > 0
                            && metrics.getMessagesReceived() > 0 && metrics.getMessagesProcessed() > 0);
                }))
                .onSuccess(v -> testContext.verify(() -> {
                    var metrics = manager.getMetrics().getSummary();
                    assertTrue(metrics.getMessagesSent() > 0);
                    assertTrue(metrics.getMessagesReceived() > 0);
                    assertTrue(metrics.getMessagesProcessed() > 0);
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    private Future<Void> observe(Vertx vertx, int seconds,
                                 java.util.function.Supplier<Future<Boolean>> confirmed) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        return AsyncLoop.repeatWhile(() -> confirmed.get().compose(ready -> {
            if (ready) return Future.succeededFuture(false);
            assertTrue(System.nanoTime() < deadline, "Expected native queue state was not observed");
            return vertx.timer(100).map(true);
        }));
    }

    @Test
    @Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueHealthCheckIntegration(VertxTestContext testContext) {
        manager.getHealthCheckManager().getOverallHealthAsync()
                .onSuccess(health -> testContext.verify(() -> {
                    assertTrue(health.components().containsKey("native-queue"));
                    assertTrue(health.components().containsKey("disk-space"));
                    health.components().forEach((name, status) -> {
                        // Only the host disk warning can coexist with a healthy queue in this fixture.
                        if ("disk-space".equals(name) && status.isDegraded()) return;
                        assertTrue(status.isHealthy(), () -> name + " " + status.message());
                    });
                    boolean allHealthy = health.getHealthyCount() == health.components().size();
                    assertEquals(allHealthy, health.isHealthy());
                    assertEquals(allHealthy, manager.isHealthy());
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    // testNativeQueueBackpressureIntegration deleted 2026-08-09 with the BackpressureManager
    // itself (metrics-stack review: constructed but never guarded any operation — the
    // "backpressure" it asserted was a side channel no queue operation ever passed through).

    @Test
    @Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
    void testProcessingTimePercentilesExposedOnStats(Vertx vertx, VertxTestContext testContext) {
        // Telemetry G1 (Phase T.1) end to end: real consumption feeds the
        // per-topic histogram, and getStats carries the derived distribution.
        // The native queue DELETES processed rows, so this app-side histogram
        // is the only latency source — stats must surface it.
        int messageCount = 20;

        Promise<QueueStats> covered = Promise.promise();
        consumer.subscribe(message -> Future.succeededFuture())
                .compose(v -> {
                    List<Future<Void>> sends = new ArrayList<>();
                    for (int i = 0; i < messageCount; i++) {
                        sends.add(producer.send("Percentile message " + i));
                    }
                    return Future.join(sends);
                })
                .compose(v -> observe(vertx, 25, () -> queueFactory.getStats("test-native-topic").map(stats -> {
                    var percentiles = stats.getProcessingTimePercentiles();
                    var delivery = stats.getDeliveryLatencyPercentiles();
                    if (percentiles != null && percentiles.sampleCount() >= messageCount
                            && delivery != null && delivery.sampleCount() >= messageCount) {
                        covered.tryComplete(stats);
                        return true;
                    }
                    return false;
                })))
                .compose(v -> covered.future())
                .onSuccess(stats -> testContext.verify(() -> {
                    var percentiles = stats.getProcessingTimePercentiles();
                    assertNotNull(percentiles);
                    assertTrue(percentiles.sampleCount() >= messageCount);
                    // Near-instant handlers can legitimately measure 0 ms, so
                    // the shape assertions are ordering, not magnitude.
                    assertTrue(percentiles.p50Ms() >= 0);
                    assertTrue(percentiles.p50Ms() <= percentiles.p95Ms());
                    assertTrue(percentiles.p95Ms() <= percentiles.p99Ms());
                    // The previously hardcoded 0.0 average is now the
                    // histogram mean — the two must agree exactly.
                    assertEquals(percentiles.meanMs(), stats.getAvgProcessingTimeMs(), 0.0001);
                    // Delivery latency (T.2): enqueue → claim on the DB clock,
                    // a distribution distinct from handler time.
                    var delivery = stats.getDeliveryLatencyPercentiles();
                    assertNotNull(delivery);
                    assertTrue(delivery.sampleCount() >= messageCount);
                    assertTrue(delivery.p50Ms() >= 0);
                    assertTrue(delivery.p50Ms() <= delivery.p95Ms());
                    assertTrue(delivery.p95Ms() <= delivery.p99Ms());
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, timeUnit = TimeUnit.SECONDS)
    void testNativeQueueConcurrentProducers(VertxTestContext testContext) {
        int producerCount = 3;
        int messagesPerProducer = 5;
        int totalMessages = producerCount * messagesPerProducer;

        // A strict checkpoint: exactly fifteen deliveries.
        CountDownLatch allReceived = testContext.checkpoint().asLatch(totalMessages);

        consumer.subscribe(message -> {
            allReceived.countDown();
            return Future.succeededFuture();
        })
            .compose(v -> {
                // Sends from every producer lane run concurrently.
                List<Future<Void>> sends = new ArrayList<>();
                for (int p = 0; p < producerCount; p++) {
                    for (int m = 0; m < messagesPerProducer; m++) {
                        sends.add(producer.send("Native-Producer-" + p + "-Message-" + m));
                    }
                }
                return Future.all(sends);
            })
            .onFailure(testContext::failNow);
    }
}
