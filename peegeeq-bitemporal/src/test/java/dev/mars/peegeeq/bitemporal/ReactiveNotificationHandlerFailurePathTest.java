/*
 * Copyright (c) 2025 Cityline Ltd
 * All rights reserved.
 *
 * This software is the confidential and proprietary information of Cityline Ltd.
 * You shall not disclose such confidential information and shall use it only in
 * accordance with the terms of the license agreement you entered into with Cityline Ltd.
 */

package dev.mars.peegeeq.bitemporal;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.peegeeq.api.BiTemporalEvent;
import dev.mars.peegeeq.api.messaging.MessageHandler;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.VertxException;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Isolated;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
@Testcontainers
@Isolated
class ReactiveNotificationHandlerFailurePathTest {

    private static final Logger logger = LoggerFactory.getLogger(ReactiveNotificationHandlerFailurePathTest.class);

    @Container
    static PostgreSQLContainer postgres = createPostgresContainer();

    private static PostgreSQLContainer createPostgresContainer() {
        PostgreSQLContainer container = PostgreSQLTestConstants.createStandardContainer();
        container.withDatabaseName("reactive_failure_path_test");
        container.withUsername("test_user");
        container.withPassword("test_password");
        container.withSharedMemorySize(256 * 1024 * 1024L);
        container.withReuse(false);
        return container;
    }

    /**
     * Builds the exact channel name the handler LISTENs on for an event-type suffix,
     * including the 63-character truncation (the schema-prefixed raw name exceeds the
     * PostgreSQL identifier limit, so naive concatenation would not match).
     */
    private static String channelFor(String suffix) {
        return ReactiveNotificationHandler.createSafeChannelName(
                PostgreSQLTestConstants.TEST_SCHEMA + "_bitemporal_events_",
                "bitemporal_event_log", suffix);
    }

    private PgConnectOptions connectOptions;

    @BeforeEach
    void setUp() {
        connectOptions = new PgConnectOptions()
                .setHost(postgres.getHost())
                .setPort(postgres.getFirstMappedPort())
                .setDatabase(postgres.getDatabaseName())
                .setUser(postgres.getUsername())
                .setPassword(postgres.getPassword());
    }

    @Test
    void lateChannelAcknowledgementCannotRestoreStoppedSubscription(Vertx vertx, VertxTestContext context) {
        Promise<Void> acknowledgement = Promise.promise();
        var handler = new TestableReactiveNotificationHandler(vertx, connectOptions,
            id -> Future.succeededFuture(null), () -> connect(vertx), new AtomicInteger(),
            new CopyOnWriteArrayList<>(), channel -> acknowledgement.future(),
            channel -> Future.succeededFuture(), new AtomicBoolean());
        handler.start().compose(v -> {
            Future<Void> subscription = handler.subscribe("test.event", null, message -> Future.succeededFuture());
            return handler.stop().compose(done -> {
                acknowledgement.complete();
                return subscription;
            });
        }).onComplete(context.failing(error -> context.verify(() -> {
            assertInstanceOf(IllegalStateException.class, error);
            assertFalse(handler.isActive());
            assertTrue(handler.listeningChannelsView().isEmpty());
            assertTrue(handler.subscriptionsView().isEmpty());
            context.completeNow();
        })));
    }

    @Test
    void startShouldReplayListenChannelsForExistingSubscriptions(Vertx vertx, VertxTestContext testContext) {
        Promise<PgConnection> connectPromise = Promise.promise();
        AtomicInteger connectCalls = new AtomicInteger(0);
        CopyOnWriteArrayList<String> listenChannels = new CopyOnWriteArrayList<>();

        TestableReactiveNotificationHandler handler = new TestableReactiveNotificationHandler(
                vertx,
                connectOptions,
                eventId -> Future.succeededFuture(null),
                connectPromise::future,
                connectCalls,
                listenChannels,
                channel -> Future.succeededFuture(),
                channel -> Future.succeededFuture(),
                new AtomicBoolean(false));

        handler.subscriptionsView().put(SubscriptionKey.of("order.created", null), new CopyOnWriteArrayList<>());
        handler.listeningChannelsView().add("stale_channel_state_should_be_cleared");

        Future<Void> startFuture = handler.start();
        connect(vertx)
                .compose(connection -> {
                    connectPromise.complete(connection);
                    return startFuture.compose(v -> handler.stop());
                })
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertEquals(1, connectCalls.intValue(), "Expected a single connect attempt");
                    assertTrue(listenChannels.contains(channelFor("order_created")),
                            "Existing subscriptions should re-issue LISTEN commands after connect");
                    assertFalse(handler.listeningChannelsView().contains("stale_channel_state_should_be_cleared"),
                            "Reconnect replay should discard stale in-memory LISTEN state");
                    testContext.completeNow();
                })));
    }

    @Test
    void startShouldDeduplicateConcurrentCalls(Vertx vertx, VertxTestContext testContext) {
        Promise<PgConnection> connectPromise = Promise.promise();
        AtomicInteger connectCalls = new AtomicInteger(0);

        TestableReactiveNotificationHandler handler = new TestableReactiveNotificationHandler(
                vertx,
                connectOptions,
                eventId -> Future.succeededFuture(null),
                connectPromise::future,
                connectCalls,
                new CopyOnWriteArrayList<>(),
                channel -> Future.succeededFuture(),
                channel -> Future.succeededFuture(),
                new AtomicBoolean(false));

        Future<Void> first = handler.start();
        Future<Void> second = handler.start();

        assertSame(first, second, "Concurrent start calls should return the same in-progress future");
        assertEquals(1, connectCalls.intValue(), "Only one physical connect attempt should be started");

        connect(vertx)
                .compose(connection -> {
                    connectPromise.complete(connection);
                    return first.compose(v -> {
                        testContext.verify(() -> assertTrue(handler.isActive(), "Handler should become active after connection succeeds"));
                        return handler.stop();
                    });
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @Test
    void reconnectShouldRetryAfterTransientConnectFailure(Vertx vertx, VertxTestContext testContext) {
        AtomicInteger connectCalls = new AtomicInteger(0);
        AtomicReference<PgConnection> initialConnection = new AtomicReference<>();

        TestableReactiveNotificationHandler handler = new TestableReactiveNotificationHandler(
                vertx,
                connectOptions,
                eventId -> Future.succeededFuture(null),
                () -> {
                    int attempt = connectCalls.intValue();
                    if (attempt == 2) {
                        return Future.failedFuture(new VertxException("forced transient reconnect failure"));
                    }
                    return connect(vertx).onSuccess(connection -> {
                        if (attempt == 1) {
                            initialConnection.setRelease(connection);
                        }
                    });
                },
                connectCalls,
                new CopyOnWriteArrayList<>(),
                channel -> Future.succeededFuture(),
                channel -> Future.succeededFuture(),
                new AtomicBoolean(false));

        handler.start()
                .compose(v -> initialConnection.getAcquire().close())
                .compose(v -> waitForCondition(
                        vertx,
                        () -> connectCalls.intValue() >= 3 && handler.isActive(),
                        24))
                .compose(v -> handler.stop())
                .onSuccess(v -> testContext.verify(() -> {
                    assertEquals(3, connectCalls.intValue(),
                            "Handler should retry after a transient reconnect failure");
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.bitemporal.ReactiveNotificationHandler",
            message = "Failed to stop reactive notification handler cleanly: forced unlisten failure",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = RuntimeException.class)
    void stopShouldFailWhenUnlistenFailsAndStillCleanupState(Vertx vertx, VertxTestContext testContext) {
        AtomicBoolean closeCalled = new AtomicBoolean(false);
        logger.info("THIS IS AN INTENTIONAL TEST ERROR: Negative-path case = stop() must fail when UNLISTEN fails, while still cleaning internal state");

        TestableReactiveNotificationHandler handler = new TestableReactiveNotificationHandler(
                vertx,
                connectOptions,
                eventId -> Future.succeededFuture(null),
                () -> connect(vertx),
                new AtomicInteger(0),
                new CopyOnWriteArrayList<>(),
                channel -> Future.succeededFuture(),
                channel -> channelFor("test_event").equals(channel)
                        ? Future.failedFuture(new RuntimeException("forced unlisten failure"))
                        : Future.succeededFuture(),
                closeCalled);

        handler.start()
                .compose(v -> handler.subscribe("test.event", null, message -> Future.<Void>succeededFuture()))
                .compose(v -> handler.stop().compose(stop -> Future.failedFuture("stop should have failed")))
                .onSuccess(v -> testContext.failNow(new AssertionError("stop should have failed")))
                .onFailure(error -> testContext.verify(() -> {
                    assertTrue(error.getMessage().contains("forced unlisten failure"));
                    assertFalse(handler.isActive());
                    assertFalse(handler.hasListenConnection());
                    assertTrue(handler.listeningChannelsView().isEmpty(), "Listening channels should be cleaned up on failed stop");
                    assertTrue(handler.subscriptionsView().isEmpty(), "Subscriptions should be cleaned up on failed stop");
                    assertTrue(closeCalled.getAcquire(), "stop() should attempt to close connection even after UNLISTEN failure");
                    logger.info("THIS IS AN INTENTIONAL TEST ERROR: Confirmed expected UNLISTEN failure path and cleanup behavior");
                    testContext.completeNow();
                }));
    }

    @Test
    void stopShouldSucceedWhenListenerConnectionIsAlreadyClosing(Vertx vertx, VertxTestContext testContext) {
        AtomicBoolean closeCalled = new AtomicBoolean(false);
        TestableReactiveNotificationHandler handler = new TestableReactiveNotificationHandler(
                vertx,
                connectOptions,
                eventId -> Future.succeededFuture(null),
                () -> connect(vertx),
                new AtomicInteger(0),
                new CopyOnWriteArrayList<>(),
                channel -> Future.succeededFuture(),
                channel -> Future.failedFuture(
                        new VertxException("Connection is not active now, current status: CLOSING")),
                closeCalled);

        handler.start()
                .compose(v -> handler.subscribe("test.event", null, message -> Future.<Void>succeededFuture()))
                .compose(v -> handler.stop())
                .onSuccess(v -> testContext.verify(() -> {
                    assertFalse(handler.isActive());
                    assertFalse(handler.hasListenConnection());
                    assertTrue(handler.listeningChannelsView().isEmpty());
                    assertTrue(handler.subscriptionsView().isEmpty());
                    assertTrue(closeCalled.getAcquire(), "stop() should still close an already-closing connection");
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    void subscribeShouldRejectNullHandlerBeforeActiveCheck(Vertx vertx, VertxTestContext testContext) {
        ReactiveNotificationHandler<String> handler = new ReactiveNotificationHandler<>(
                vertx,
                connectOptions,
                new ObjectMapper(),
                String.class,
                eventId -> Future.succeededFuture(null), PostgreSQLTestConstants.TEST_SCHEMA, "bitemporal_event_log");

        handler.subscribe("order.created", null, (MessageHandler<BiTemporalEvent<String>>) null)
                .onSuccess(v -> testContext.failNow(new AssertionError("subscribe should have failed")))
                .onFailure(error -> testContext.verify(() -> {
                    assertTrue(error instanceof IllegalArgumentException);
                    assertTrue(error.getMessage().contains("Handler cannot be null"));
                    testContext.completeNow();
                }));
    }

    @Test
    @ExpectedErrorLog(
            logger = "dev.mars.peegeeq.bitemporal.ReactiveNotificationHandler",
            message = "Failed to establish reactive subscription: forced listen failure",
            throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void subscribeShouldRollbackStateWhenListenSetupFails(Vertx vertx, VertxTestContext testContext) {
        String failingChannel = channelFor("test_event");
        logger.info("THIS IS AN INTENTIONAL TEST ERROR: Negative-path case = subscribe() must fail and rollback state when LISTEN setup fails");
        TestableReactiveNotificationHandler handler = new TestableReactiveNotificationHandler(
                vertx,
                connectOptions,
                eventId -> Future.succeededFuture(null),
                () -> connect(vertx),
                new AtomicInteger(0),
                new CopyOnWriteArrayList<>(),
                channel -> failingChannel.equals(channel)
                        ? Future.failedFuture(new RuntimeException("forced listen failure"))
                        : Future.succeededFuture(),
                channel -> Future.succeededFuture(),
                new AtomicBoolean(false));

        handler.start()
                .compose(v -> handler.subscribe("test.event", null, message -> Future.<Void>succeededFuture())
                        .compose(ignored -> Future.<Void>failedFuture("subscribe should have failed"))
                        .transform(ar -> {
                               if (ar.succeeded()) return Future.<Void>failedFuture("Expected subscribe to fail");
                            Throwable error = ar.cause();
                            testContext.verify(() -> {
                                assertTrue(error.getMessage().contains("forced listen failure"));
                                assertTrue(handler.subscriptionsView().isEmpty(), "Failed subscribe should not retain handler state");
                                assertTrue(handler.listeningChannelsView().isEmpty(), "Failed subscribe should not retain channel state");
                                logger.info("THIS IS AN INTENTIONAL TEST ERROR: Confirmed expected LISTEN setup failure and state rollback");
                            });
                            return handler.stop();
                        }))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @Test
    void subscribeShouldRejectPartialWildcardSegments(Vertx vertx, VertxTestContext testContext) {
        ReactiveNotificationHandler<String> handler = new ReactiveNotificationHandler<>(
                vertx,
                connectOptions,
                new ObjectMapper(),
                String.class,
                eventId -> Future.succeededFuture(null), PostgreSQLTestConstants.TEST_SCHEMA, "bitemporal_event_log");

        handler.subscribe("order*created", null, message -> Future.<Void>succeededFuture())
                .onSuccess(v -> testContext.failNow(new AssertionError("subscribe should have failed")))
                .onFailure(error -> testContext.verify(() -> {
                    assertTrue(error instanceof IllegalArgumentException);
                    assertTrue(error.getMessage().contains("Invalid eventType"));
                    testContext.completeNow();
                }));
    }

    private Future<PgConnection> connect(Vertx vertx) {
        return PgConnection.connect(vertx, connectOptions);
    }

    private static Future<Void> waitForCondition(
            Vertx vertx, BooleanSupplier condition, int attemptsRemaining) {
        if (condition.getAsBoolean()) {
            return Future.succeededFuture();
        }
        if (attemptsRemaining == 0) {
            return Future.failedFuture("Condition was not met before retry attempts were exhausted");
        }
        return vertx.timer(250)
                .compose(ignored -> waitForCondition(vertx, condition, attemptsRemaining - 1));
    }

    private static final class TestableReactiveNotificationHandler extends ReactiveNotificationHandler<String> {
        private final ConnectBehavior connectBehavior;
        private final AtomicInteger connectCalls;
        private final List<String> listenedChannels;
        private final Function<String, Future<Void>> listenBehavior;
        private final Function<String, Future<Void>> unlistenBehavior;
        private final AtomicBoolean closeCalled;

        private TestableReactiveNotificationHandler(Vertx vertx,
                PgConnectOptions connectOptions,
                Function<String, Future<BiTemporalEvent<String>>> eventRetriever,
                ConnectBehavior connectBehavior,
                AtomicInteger connectCalls,
                List<String> listenedChannels,
                Function<String, Future<Void>> listenBehavior,
                Function<String, Future<Void>> unlistenBehavior,
                AtomicBoolean closeCalled) {
            super(vertx, connectOptions, new ObjectMapper(), String.class, eventRetriever,
                    PostgreSQLTestConstants.TEST_SCHEMA, "bitemporal_event_log");
            this.connectBehavior = connectBehavior;
            this.connectCalls = connectCalls;
            this.listenedChannels = listenedChannels;
            this.listenBehavior = listenBehavior;
            this.unlistenBehavior = unlistenBehavior;
            this.closeCalled = closeCalled;
        }

        @Override
        Future<PgConnection> connectReactive() {
            connectCalls.incrementAndGet();
            return connectBehavior.connect();
        }

        @Override
        Future<Void> listenOnChannel(PgConnection connection, String channel) {
            listenedChannels.add(channel);
            return listenBehavior.apply(channel);
        }

        @Override
        Future<Void> unlistenChannel(PgConnection connection, String channel) {
            return unlistenBehavior.apply(channel);
        }

        @Override
        Future<Void> closeListenConnection(PgConnection connection) {
            closeCalled.set(true);
            return super.closeListenConnection(connection);
        }
    }

    @FunctionalInterface
    private interface ConnectBehavior {
        Future<PgConnection> connect();
    }
}
