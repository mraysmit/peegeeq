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
import dev.mars.peegeeq.api.messaging.MessageConsumer;
import dev.mars.peegeeq.api.messaging.MessageProducer;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.db.PeeGeeQManager;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.db.provider.PgDatabaseService;
import dev.mars.peegeeq.db.provider.PgQueueFactoryProvider;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer.SchemaComponent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.test.config.PeeGeeQTestConfig;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Multi-tenant schema isolation tests for the native PostgreSQL queue implementation.
 * 
 * These tests verify that schema-based multi-tenancy works correctly and that
 * tenants are completely isolated from each other.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-12-22
 * @version 1.0
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
class MultiTenantSchemaIsolationTest {

    private static final Logger logger = LoggerFactory.getLogger(MultiTenantSchemaIsolationTest.class);

    @Container
    private static final PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private PeeGeeQManager managerTenantA;
    private PeeGeeQManager managerTenantB;
    private QueueFactory factoryTenantA;
    private QueueFactory factoryTenantB;

    @BeforeEach
    void setUp(VertxTestContext ctx) {
        logger.info("========== SETUP STARTING ==========");
        logger.info("Setting up multi-tenant schema isolation test");

        // Initialize two separate tenant schemas
        String schemaTenantA = "tenant_a";
        String schemaTenantB = "tenant_b";

        logger.info("About to initialize schema for Tenant A: {}", schemaTenantA);
        logger.info("Initializing schema for Tenant A: {}", schemaTenantA);
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, schemaTenantA,
            SchemaComponent.NATIVE_QUEUE, SchemaComponent.OUTBOX, SchemaComponent.DEAD_LETTER_QUEUE);
        logger.info("Finished initializing schema for Tenant A");

        logger.info("About to initialize schema for Tenant B: {}", schemaTenantB);
        logger.info("Initializing schema for Tenant B: {}", schemaTenantB);
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, schemaTenantB,
            SchemaComponent.NATIVE_QUEUE, SchemaComponent.OUTBOX, SchemaComponent.DEAD_LETTER_QUEUE);
        logger.info("Finished initializing schema for Tenant B");

        var configTenantA = new PeeGeeQConfiguration("tenant-a",
                PeeGeeQTestConfig.builder().from(postgres).schema(schemaTenantA).build());
        var configTenantB = new PeeGeeQConfiguration("tenant-b",
                PeeGeeQTestConfig.builder().from(postgres).schema(schemaTenantB).build());
        managerTenantA = new PeeGeeQManager(configTenantA, new SimpleMeterRegistry());
        managerTenantB = new PeeGeeQManager(configTenantB, new SimpleMeterRegistry());
        managerTenantA.start()
                .compose(v -> {
                    PgDatabaseService dbServiceTenantA = new PgDatabaseService(managerTenantA);
                    PgQueueFactoryProvider providerTenantA = new PgQueueFactoryProvider();
                    PgNativeFactoryRegistrar.registerWith((QueueFactoryRegistrar) providerTenantA);
                    factoryTenantA = providerTenantA.createFactory("native", dbServiceTenantA);
                    return managerTenantB.start();
                })
                .onSuccess(v -> ctx.verify(() -> {
                    PgDatabaseService dbServiceTenantB = new PgDatabaseService(managerTenantB);
                    PgQueueFactoryProvider providerTenantB = new PgQueueFactoryProvider();
                    PgNativeFactoryRegistrar.registerWith((QueueFactoryRegistrar) providerTenantB);
                    factoryTenantB = providerTenantB.createFactory("native", dbServiceTenantB);
                    logger.info("Multi-tenant setup complete");
                    logger.info("========== SETUP COMPLETE ==========");
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    @AfterEach
    void tearDown(VertxTestContext ctx) {
        TestCleanup.run(
                () -> factoryTenantB != null ? factoryTenantB.close() : Future.succeededFuture(),
                () -> factoryTenantA != null ? factoryTenantA.close() : Future.succeededFuture(),
                () -> managerTenantB != null ? managerTenantB.closeReactive() : Future.succeededFuture(),
                () -> managerTenantA != null ? managerTenantA.closeReactive() : Future.succeededFuture())
                .onComplete(ctx.succeeding(v -> ctx.completeNow()));
    }

    private Future<Void> consumed(Vertx vertx, QueueFactory factory, String topic) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        return AsyncLoop.repeatWhile(() -> factory.countMessages(topic).compose(count -> {
            if (count == 0) return Future.succeededFuture(false);
            assertTrue(System.nanoTime() < deadline, "Message was not acknowledged");
            return vertx.timer(20).map(true);
        }));
    }

    private Future<Void> subscribe(QueueFactory factory, String topic, List<String> received) {
        MessageConsumer<String> consumer = factory.createConsumer(topic, String.class);
        return consumer.subscribe(message -> {
            received.add(message.getPayload());
            return Future.succeededFuture();
        });
    }

    @Test
    void testMessageIsolationBetweenTenants(Vertx vertx, VertxTestContext testContext) {
        String topic = "test-queue";
        var producer = factoryTenantA.createProducer(topic, String.class);
        var receivedA = new CopyOnWriteArrayList<String>();
        var receivedB = new CopyOnWriteArrayList<String>();
        subscribe(factoryTenantB, topic, receivedB)
                .compose(v -> producer.send("tenant-a-message"))
                .compose(v -> factoryTenantB.countMessages(topic))
                .compose(count -> {
                    assertEquals(0L, count);
                    return subscribe(factoryTenantA, topic, receivedA);
                })
                .compose(v -> consumed(vertx, factoryTenantA, topic))
                .andThen(done -> producer.close())
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertEquals(List.of("tenant-a-message"), receivedA);
                    assertTrue(receivedB.isEmpty());
                    testContext.completeNow();
                })));
    }

    /**
     * Test 2: Verify that queue statistics are isolated between tenants.
     */
    @Test
    void testStatsIsolationBetweenTenants(VertxTestContext testContext) {
        logger.info("Test 2: Testing stats isolation between tenants");

        // Tenant A sends 5 messages sequentially (must complete before getStats)
        MessageProducer<String> producerA = factoryTenantA.createProducer("stats-queue", String.class);
        Future<Void> sendsFutureA = producerA.send("tenant-a-message-0")
                .compose(v -> producerA.send("tenant-a-message-1"))
                .compose(v -> producerA.send("tenant-a-message-2"))
                .compose(v -> producerA.send("tenant-a-message-3"))
                .compose(v -> producerA.send("tenant-a-message-4"));

        // Tenant B sends 3 messages sequentially (must complete before getStats)
        MessageProducer<String> producerB = factoryTenantB.createProducer("stats-queue", String.class);
        Future<Void> sendsFutureB = producerB.send("tenant-b-message-0")
                .compose(v -> producerB.send("tenant-b-message-1"))
                .compose(v -> producerB.send("tenant-b-message-2"));

        // Get stats only after all sends have completed
        Future.join(sendsFutureA, sendsFutureB)
                .andThen(done -> producerA.close())
                .andThen(done -> producerB.close())
                .compose(cf -> factoryTenantA.getStats("stats-queue"))
                .compose(statsA -> factoryTenantB.getStats("stats-queue")
                        .map(statsB -> {
                            testContext.verify(() -> {
                                assertEquals(5, statsA.getPendingMessages(), "Tenant A should have 5 pending messages");
                                assertEquals(3, statsB.getPendingMessages(), "Tenant B should have 3 pending messages");
                            });
                            return statsB;
                        }))
                .onSuccess(v -> {
                    logger.info("Test 2: Stats isolation verified successfully");
                    testContext.completeNow();
                })
                .onFailure(testContext::failNow);

    }

    /**
     * Test 3: Verify that queue names can be the same across tenants without collision.
     */
    @Test
    void testSameQueueNameAcrossTenants(Vertx vertx, VertxTestContext testContext) {
        String topic = "shared-queue-name";
        var producerA = factoryTenantA.createProducer(topic, String.class);
        var producerB = factoryTenantB.createProducer(topic, String.class);
        var receivedA = new CopyOnWriteArrayList<String>();
        var receivedB = new CopyOnWriteArrayList<String>();
        Future.join(producerA.send("tenant-a-data"), producerB.send("tenant-b-data"))
                .compose(v -> Future.join(subscribe(factoryTenantA, topic, receivedA),
                        subscribe(factoryTenantB, topic, receivedB)))
                .compose(v -> Future.join(consumed(vertx, factoryTenantA, topic),
                        consumed(vertx, factoryTenantB, topic)))
                .andThen(done -> producerA.close())
                .andThen(done -> producerB.close())
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertEquals(List.of("tenant-a-data"), receivedA);
                    assertEquals(List.of("tenant-b-data"), receivedB);
                    testContext.completeNow();
                })));
    }
}

