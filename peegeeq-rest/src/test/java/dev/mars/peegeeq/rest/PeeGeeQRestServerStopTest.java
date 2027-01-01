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

package dev.mars.peegeeq.rest;

import dev.mars.peegeeq.api.QueueFactoryProvider;
import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.api.database.EventStoreConfig;
import dev.mars.peegeeq.api.database.QueueConfig;
import dev.mars.peegeeq.api.deadletter.DeadLetterService;
import dev.mars.peegeeq.api.health.HealthService;
import dev.mars.peegeeq.api.setup.DatabaseSetupRequest;
import dev.mars.peegeeq.api.setup.DatabaseSetupResult;
import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.api.setup.DatabaseSetupStatus;
import dev.mars.peegeeq.api.subscription.SubscriptionService;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for PeeGeeQRestServer verticle lifecycle.
 *
 * These are pure unit tests no database, no Testcontainers.
 * They verify the shutdown contract: stop() must call setupService.close().
 */
@Tag("core")
@ExtendWith(VertxExtension.class)
class PeeGeeQRestServerStopTest {

    // Port outside the range used by other test classes
    private static final int TEST_PORT = 19095;

    /**
     * Builds a spy DatabaseSetupService that records whether close() was invoked.
     */
    private DatabaseSetupService spySetupService(AtomicBoolean closeCalled, IntFunction<Future<Set<String>>> activeIds) {
        AtomicInteger requests = new AtomicInteger();
        return new DatabaseSetupService() {
            @Override public Future<DatabaseSetupResult> createCompleteSetup(DatabaseSetupRequest r) { return Future.succeededFuture(null); }
            @Override public Future<Void> destroySetup(String id) { return Future.succeededFuture(); }
            @Override public Future<DatabaseSetupStatus> getSetupStatus(String id) { return Future.succeededFuture(DatabaseSetupStatus.ACTIVE); }
            @Override public Future<DatabaseSetupResult> getSetupResult(String id) { return Future.succeededFuture(null); }
            @Override public Future<Void> addQueue(String id, QueueConfig q) { return Future.succeededFuture(); }
            @Override public Future<Void> addEventStore(String id, EventStoreConfig e) { return Future.succeededFuture(); }
            @Override public Future<Void> removeEventStore(String id, String storeName) { return Future.succeededFuture(); }
            @Override public Future<Set<String>> getAllActiveSetupIds() { return activeIds.apply(requests.incrementAndGet()); }
            @Override public SubscriptionService getSubscriptionServiceForSetup(String id) { return null; }
            @Override public DeadLetterService getDeadLetterServiceForSetup(String id) { return null; }
            @Override public HealthService getHealthServiceForSetup(String id) { return null; }
            @Override public QueueFactoryProvider getQueueFactoryProviderForSetup(String id) { return null; }
            @Override public dev.mars.peegeeq.api.metrics.SetupSaturationSnapshot getSaturationSnapshotForSetup(String setupId) { return null; }
            @Override public Future<Void> close() {
                closeCalled.set(true);
                return Future.succeededFuture();
            }
        };
    }

    @Test
    @DisplayName("stop() must call setupService.close() when verticle is undeployed")
    void stop_callsSetupServiceClose(Vertx vertx, VertxTestContext testContext) {
        AtomicBoolean closeCalled = new AtomicBoolean(false);
        DatabaseSetupService spy = spySetupService(closeCalled, request -> Future.succeededFuture(Collections.emptySet()));

        RestServerConfig config = new RestServerConfig(
                TEST_PORT,
                RestServerConfig.MonitoringConfig.defaults(),
                List.of("*"));

        vertx.deployVerticle(new PeeGeeQRestServer(config, spy))
                .compose(deploymentId -> vertx.undeploy(deploymentId))
                .onComplete(testContext.succeeding(v -> testContext.verify(() -> {
                    assertTrue(closeCalled.getAcquire(),
                            "PeeGeeQRestServer.stop() must call setupService.close() " +
                            "to cancel background timers (e.g. depth cache) on all active PeeGeeQManager instances");
                    testContext.completeNow();
                })));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopWaitsForBothMonitoringCollectionsAfterClientDisconnect(
            boolean newestFirst, Vertx vertx, VertxTestContext testContext) {
        AtomicBoolean closed = new AtomicBoolean();
        Promise<Set<String>> first = Promise.promise();
        Promise<Set<String>> second = Promise.promise();
        Promise<Void> firstRequested = Promise.promise();
        Promise<Void> secondRequested = Promise.promise();
        AtomicBoolean firstDisconnected = new AtomicBoolean();
        DatabaseSetupService service = spySetupService(closed, request -> {
            if (request == 1) {
                firstRequested.complete();
                return first.future();
            }
            // A periodic sample on the first socket cannot stand in for the second socket.
            if (firstDisconnected.getAcquire() && secondRequested.tryComplete()) return second.future();
            return Future.succeededFuture(Set.of());
        });
        Promise<Void> stopping = Promise.promise();
        var config = new RestServerConfig(0, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));
        var server = new PeeGeeQRestServer(config, service) {
            @Override public void stop(Promise<Void> stopped) {
                super.stop(stopped);
                stopping.complete();
            }
        };

        vertx.deployVerticle(server).compose(id -> {
            var client = vertx.createWebSocketClient();
            var http = vertx.createHttpClient();
            return disconnectDuringCollection(vertx, client, http, server.actualPort(), firstRequested)
                .compose(v -> {
                    firstDisconnected.set(true);
                    return disconnectDuringCollection(vertx, client, http, server.actualPort(), secondRequested);
                })
                .transform(TestCleanup.cleanup(client::close, http::close, () -> {
                    Future<Void> undeployed = vertx.undeploy(id);
                    return stopping.future().timeout(5, TimeUnit.SECONDS).map(v -> {
                        assertFalse(closed.getAcquire(), "Setup service closed with two collections pending");
                        (newestFirst ? second : first).complete(Set.of());
                        assertFalse(closed.getAcquire(), "Setup service closed with one collection pending");
                        return (Void) null;
                    }).transform(TestCleanup.cleanup(() -> {
                        first.tryComplete(Set.of());
                        second.tryComplete(Set.of());
                        return undeployed;
                    }));
                }));
        }).onSuccess(v -> testContext.verify(() -> {
            assertTrue(closed.getAcquire(), "Setup service must close once both collections finish");
            testContext.completeNow();
        })).onFailure(testContext::failNow);
    }

    private Future<Void> disconnectDuringCollection(Vertx vertx, WebSocketClient client, HttpClient http,
            int port, Promise<Void> requested) {
        var options = new WebSocketConnectOptions().setHost("localhost").setPort(port).setURI("/ws/monitoring");
        return client.connect(options)
                .compose(socket -> requested.future().compose(v -> webSocketCount(http, port))
                        .map(count -> {
                            assertEquals(1.0, count.doubleValue());
                            return (Void) null;
                        }).timeout(5, TimeUnit.SECONDS)
                        .transform(TestCleanup.cleanup(socket::close)))
                .compose(v -> {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    return AsyncLoop.repeatWhile(() -> webSocketCount(http, port).compose(count -> {
                        if (count == 0.0) return Future.succeededFuture(false);
                        if (System.nanoTime() >= deadline) {
                            return Future.failedFuture(new AssertionError("Monitoring socket still registered"));
                        }
                        return vertx.timer(20).map(true);
                    }));
                });
    }

    private Future<Double> webSocketCount(HttpClient http, int port) {
        return http.request(HttpMethod.GET, port, "localhost", "/metrics")
                .compose(HttpClientRequest::send)
                .compose(response -> {
                    assertEquals(200, response.statusCode());
                    return response.body();
                }).map(body -> {
                    String sample = body.toString().lines()
                            .filter(line -> line.startsWith("peegeeq_monitoring_connections{type=\"ws\""))
                            .findFirst().orElseThrow(() -> new AssertionError("Missing monitoring WebSocket gauge"));
                    return Double.parseDouble(sample.substring(sample.indexOf('}') + 1).trim());
                }).timeout(5, TimeUnit.SECONDS);
    }
}
