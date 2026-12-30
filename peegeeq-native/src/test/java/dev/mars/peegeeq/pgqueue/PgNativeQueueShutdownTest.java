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

import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import dev.mars.peegeeq.test.vertx.TestCleanup;
import java.util.Properties;

import java.util.concurrent.TimeUnit;
import io.vertx.core.Promise;
import io.vertx.junit5.Timeout;

import io.vertx.core.Future;

import static org.junit.jupiter.api.Assertions.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tests for PgNativeQueue shutdown scenarios and race condition handling.
 * Validates the fixes for "Pool closed" errors during shutdown.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-09-07
 * @version 1.0
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
class PgNativeQueueShutdownTest {
    private static final Logger logger = LoggerFactory.getLogger(PgNativeQueueShutdownTest.class);


    @Container
    private static final PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private PeeGeeQManager manager;
    private PgNativeQueueFactory queueFactory;
    private MessageProducer<String> producer;
    private MessageConsumer<String> consumer;

    @BeforeEach
    void setUp(VertxTestContext ctx) {
        logger.info("Setting up: configuring database and starting PeeGeeQManager");
        // Configure test properties - following existing pattern exactly
        Properties testProps = PeeGeeQTestConfig.builder()
                .from(postgres)
                .schema(PostgreSQLTestConstants.TEST_SCHEMA)
                .property("peegeeq.queue.polling-interval", "PT1S")
                .property("peegeeq.queue.visibility-timeout", "PT30S")
                .property("peegeeq.metrics.enabled", "true")
                .property("peegeeq.circuit-breaker.enabled", "true")
                .build();

        // Ensure required schema exists for native queue tests
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, PostgreSQLTestConstants.TEST_SCHEMA, SchemaComponent.NATIVE_QUEUE, SchemaComponent.OUTBOX, SchemaComponent.DEAD_LETTER_QUEUE);

        PeeGeeQConfiguration config = new PeeGeeQConfiguration("default", testProps);
        manager = new PeeGeeQManager(config, new SimpleMeterRegistry());
        manager.start()
                .map(v -> {
                    // Initialize native queue components using DatabaseService pattern
                    DatabaseService databaseService = new PgDatabaseService(manager);
                    queueFactory = new PgNativeQueueFactory(databaseService);
                    producer = queueFactory.createProducer("test-native-topic", String.class);
                    consumer = queueFactory.createConsumer("test-native-topic", String.class);
                    return consumer;
                })
                .onSuccess(v -> ctx.completeNow())
                .onFailure(ctx::failNow);
    }

    @AfterEach
    void tearDown(VertxTestContext testContext) {
        TestCleanup.run(
                () -> {
                    if (producer != null) producer.close();
                    return Future.succeededFuture();
                },
                () -> queueFactory == null ? Future.succeededFuture() : queueFactory.close(),
                () -> manager == null ? Future.succeededFuture() : manager.closeReactive())
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 10, timeUnit = TimeUnit.SECONDS)
    void testBasicShutdownWithoutErrors(VertxTestContext testContext) {
        String testMessage = "Basic shutdown test";
        Promise<String> received = Promise.promise();
        consumer.subscribe(message -> {
            received.tryComplete(message.getPayload());
            return Future.succeededFuture();
        })
        .compose(v -> producer.send(testMessage))
        .compose(v -> received.future())
        .compose(payload -> consumer.closeAsync().map(payload))
        .onSuccess(payload -> testContext.verify(() -> {
            assertEquals(testMessage, payload);
            assertTrue(((PgNativeQueueConsumer<?>) consumer).isClosed());
            testContext.completeNow();
        }))
        .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 10, timeUnit = TimeUnit.SECONDS)
    void testShutdownDuringMessageProcessing(VertxTestContext testContext) {
        Promise<Void> started = Promise.promise();
        Promise<Void> release = Promise.promise();
        consumer.subscribe(message -> {
            started.tryComplete();
            return release.future();
        })
        .compose(v -> producer.send("Shutdown during processing test"))
        .compose(v -> started.future())
        .compose(v -> {
            Future<Void> closing = consumer.closeAsync();
            try {
                assertFalse(closing.isComplete(), "Close must wait for the handler");
            } finally {
                release.tryComplete();
            }
            return closing;
        })
        .onSuccess(v -> testContext.verify(() -> {
            assertTrue(((PgNativeQueueConsumer<?>) consumer).isClosed());
            testContext.completeNow();
        }))
        .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 10, timeUnit = TimeUnit.SECONDS)
    void testFactoryCloseClosesCreatedConsumers(VertxTestContext testContext) {
        PgNativeQueueConsumer<?> concrete = (PgNativeQueueConsumer<?>) consumer;
        consumer.subscribe(message -> Future.succeededFuture())
            .compose(v -> {
                assertFalse(concrete.isClosed());
                assertTrue(concrete.hasActiveListenConnection());
                return queueFactory.close();
            })
            .onSuccess(v -> testContext.verify(() -> {
                assertTrue(concrete.isClosed());
                assertFalse(concrete.isSubscribed());
                assertFalse(concrete.hasActiveListenConnection());
                assertFalse(concrete.hasPendingListenReconnect());
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }
}

