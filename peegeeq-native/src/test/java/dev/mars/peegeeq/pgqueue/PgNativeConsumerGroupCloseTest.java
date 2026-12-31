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

import dev.mars.peegeeq.api.messaging.ConsumerGroup;
import dev.mars.peegeeq.api.messaging.DeliveryOutcome;
import dev.mars.peegeeq.api.messaging.Message;
import dev.mars.peegeeq.api.messaging.MessageHandler;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.Properties;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgNativeConsumerGroupCloseTest {

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.pgqueue.PgNativeConsumerGroup",
            message = "Error closing native consumer for group 'close-test' during close: controlled close failure",
            throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
            throwableType = IllegalStateException.class)
    void failedCloseIsTerminal(Vertx vertx, VertxTestContext testContext) {
        var pool = PgBuilder.pool().using(vertx).build();
        var adapter = new VertxPoolAdapter(vertx, pool, PgConnectOptions::new);
        Properties settings = new Properties();
        settings.setProperty("peegeeq.database.schema", PostgreSQLTestConstants.TEST_SCHEMA);
        var config = new PeeGeeQConfiguration("test", settings);
        var failure = new IllegalStateException("controlled close failure");
        ConsumerGroup<String> group = new PgNativeConsumerGroup<>("close-test", "orders", String.class,
                adapter, null, null, config, null, null, null,
                (minimumId, minimumTime) -> new FailingConsumer(failure));

        group.start()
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
                .transform(TestCleanup.cleanup(pool::close))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    private record FailingConsumer(IllegalStateException failure) implements NativeGroupConsumer<String> {
        @Override
        public Future<Void> subscribe(MessageHandler<String> handler) {
            return Future.succeededFuture();
        }

        @Override
        public Future<Void> subscribeGroup(String name, Function<Message<String>, Future<DeliveryOutcome>> handler) {
            return Future.succeededFuture();
        }

        @Override
        public void unsubscribe() {
            // No external subscription exists for this controlled consumer.
        }

        @Override
        public void close() {
            throw failure;
        }
    }
}
