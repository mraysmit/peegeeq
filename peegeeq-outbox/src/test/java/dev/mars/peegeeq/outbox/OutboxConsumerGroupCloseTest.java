package dev.mars.peegeeq.outbox;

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

import dev.mars.peegeeq.api.messaging.MessageConsumer;
import dev.mars.peegeeq.api.messaging.MessageHandler;
import dev.mars.peegeeq.api.messaging.SubscriptionOptions;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class OutboxConsumerGroupCloseTest {

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.outbox.OutboxConsumerGroup",
            message = "Error closing outbox consumer during close for group 'close-test': controlled close failure",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = IllegalStateException.class)
    void failedCloseIsTerminal(VertxTestContext testContext) {
        var failure = new IllegalStateException("controlled close failure");
        var group = group(Future.succeededFuture(), Future.failedFuture(failure));
        group.start(SubscriptionOptions.defaults())
                .compose(v -> {
                    assertFalse(group.isClosed());
                    Future<Void> closing = group.close();
                    return closing.transform(result -> {
                        assertSame(failure, result.cause());
                        assertTrue(group.isClosed());
                        assertSame(closing, group.close());
                        assertInstanceOf(IllegalStateException.class, group.start().cause());
                        return Future.<Void>succeededFuture();
                    });
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @Test
    void missingConsumerFailsStartupWithoutLeavingTheGroupStarting() {
        var group = new OutboxConsumerGroup<>("close-test", "orders", String.class,
                null, null, null, null, null, null, null, null, enforceBounds -> null);
        assertInstanceOf(NullPointerException.class, group.start().cause());
        assertEquals(OutboxConsumerGroup.State.NEW, group.getState());
        assertTrue(group.close().succeeded());
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.outbox.OutboxConsumerGroup",
            message = "Failed to subscribe consumer group 'close-test' for topic 'orders': Missing subscription future",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = NullPointerException.class)
    void missingSubscriptionFutureReleasesTheConsumerBeforeReportingFailure(VertxTestContext testContext) {
        Promise<Void> release = Promise.promise();
        var group = group(null, release.future());
        var starting = group.start();
        boolean early = starting.isComplete();
        release.complete();
        starting.transform(result -> {
                    assertFalse(early);
                    assertInstanceOf(NullPointerException.class, result.cause());
                    assertEquals(OutboxConsumerGroup.State.NEW, group.getState());
                    return group.close();
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.outbox.OutboxConsumerGroup",
            message = "Error closing outbox consumer during close for group 'close-test': Missing consumer close future",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = NullPointerException.class)
    void missingCloseFutureIsATerminalFailure() {
        var group = group(Future.succeededFuture(), null);
        assertTrue(group.start().succeeded());
        assertInstanceOf(NullPointerException.class, group.close().cause());
        assertTrue(group.isClosed());
    }

    @Test
    void closeDuringStartKeepsTheGroupClosed(VertxTestContext testContext) {
        Promise<Void> subscription = Promise.promise();
        var group = group(subscription.future(), Future.succeededFuture());
        var starting = group.start();
        assertFalse(starting.isComplete());
        var closing = group.close();
        subscription.complete();
        Future.all(closing, starting.transform(Future::succeededFuture))
                .onSuccess(v -> testContext.verify(() -> {
                    assertInstanceOf(IllegalStateException.class, starting.cause());
                    assertTrue(group.isClosed());
                    assertFalse(group.isActive());
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    void closeWaitsForPendingStopAndKeepsTheGroupClosed(VertxTestContext testContext) {
        Promise<Void> release = Promise.promise();
        var group = group(Future.succeededFuture(), release.future());
        group.start(SubscriptionOptions.defaults())
                .compose(v -> {
                    var stopping = group.stop();
                    var closing = group.close();
                    boolean early = closing.isComplete();
                    release.complete();
                    return Future.all(stopping, closing).map(done -> {
                        assertFalse(early, "Close must wait until the consumer releases its resources");
                        assertTrue(group.isClosed());
                        assertFalse(group.isActive());
                        return (Void) null;
                    });
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    private static OutboxConsumerGroup<String> group(Future<Void> subscribe, Future<Void> close) {
        return new OutboxConsumerGroup<>("close-test", "orders", String.class,
                null, null, null, null, null, null, null, null,
                enforceBounds -> new ControlledConsumer(subscribe, close));
    }

    private record ControlledConsumer(Future<Void> subscription, Future<Void> release) implements MessageConsumer<String> {
        @Override
        public Future<Void> subscribe(MessageHandler<String> handler) {
            return subscription;
        }

        @Override
        public void unsubscribe() {
            // No external subscription exists for this controlled consumer.
        }

        @Override
        public void close() {
            throw new AssertionError("The group must observe the asynchronous release");
        }

        @Override
        public Future<Void> closeAsync() {
            return release;
        }
    }
}
