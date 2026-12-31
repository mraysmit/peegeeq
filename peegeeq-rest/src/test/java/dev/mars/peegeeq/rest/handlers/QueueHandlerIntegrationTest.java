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

package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.rest.PeeGeeQRestServer;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.runtime.PeeGeeQRuntime;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Integration tests for Phase 9: live queue message count via the queue-updates SSE.
 *
 * <p>{@code QueueHandler.sendMessage}/{@code sendMessages} and {@code ManagementApiHandler.purgeQueue}
 * publish a {@code queue-changed} event to the per-setup event-bus address on success;
 * {@code ServerSentEventsHandler.handleQueueUpdates} forwards it to {@code GET /api/v1/sse/queues/:setupId}
 * so the management UI refreshes the live message count without waiting for its 30s poll.</p>
 *
 * <p>Verified against a real PostgreSQL via TestContainers: an SSE client connected to the
 * queue-updates stream receives a {@code queue-changed} event after a message send and after a purge.
 * The mutation is triggered exactly when the SSE {@code connected} handshake arrives — no timer-based
 * readiness guard — mirroring {@code SSEQueueUpdatesIntegrationTest}.</p>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-06-25
 * @version 1.0
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QueueHandlerIntegrationTest {

    private static final int TEST_PORT = 18115;

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private String deploymentId;
    private WebClient webClient;
    private DatabaseSetupService setupService;
    private String testSetupId;

    @BeforeAll
    void setUpAll(Vertx vertx, VertxTestContext testContext) {
        testSetupId = "qh-sse-" + System.currentTimeMillis();
        setupService = PeeGeeQRuntime.createDatabaseSetupService();
        RestServerConfig testConfig = new RestServerConfig(
                TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), java.util.List.of("*"));

        vertx.deployVerticle(new PeeGeeQRestServer(testConfig, setupService))
            .compose(id -> {
                deploymentId = id;
                webClient = WebClient.create(vertx);
                return webClient.post(TEST_PORT, "localhost", "/api/v1/database-setup/create")
                    .putHeader("content-type", "application/json")
                    .timeout(60000)
                    .sendJsonObject(new JsonObject()
                        .put("setupId", testSetupId)
                        .put("databaseConfig", new JsonObject()
                            .put("host", postgres.getHost())
                            .put("port", postgres.getFirstMappedPort())
                            .put("databaseName", "qh_sse_db_" + System.currentTimeMillis())
                            .put("username", postgres.getUsername())
                            .put("password", postgres.getPassword())
                            .put("schema", PostgreSQLTestConstants.TEST_SCHEMA)
                            .put("templateDatabase", "template0")
                            .put("encoding", "UTF8"))
                        .put("queues", new JsonArray())
                        .put("eventStores", new JsonArray()))
                    .compose(r -> r.statusCode() == 201
                        ? Future.succeededFuture()
                        : Future.failedFuture("Setup failed: " + r.statusCode() + " " + r.bodyAsString()));
            })
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDownAll(Vertx vertx, VertxTestContext testContext) {
        TestCleanup.run(
            () -> {
                if (webClient != null) {
                    webClient.close();
                }
                return Future.succeededFuture();
            },
            () -> {
                if (deploymentId != null) {
                    return vertx.undeploy(deploymentId);
                }
                return setupService == null ? Future.succeededFuture() : setupService.close();
            })
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    // ── helpers (mirror SSEQueueUpdatesIntegrationTest) ─────────────────────────

    private Future<Void> createQueue(String queueName) {
        return webClient.post(TEST_PORT, "localhost", "/api/v1/management/queues")
            .putHeader("content-type", "application/json")
            .timeout(10000)
            .sendJsonObject(new JsonObject().put("setupId", testSetupId).put("name", queueName).put("type", "native"))
            .compose(r -> r.statusCode() == 201
                ? Future.succeededFuture()
                : Future.failedFuture("Create queue failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private Future<Void> publishMessage(String queueName) {
        return webClient.post(TEST_PORT, "localhost", "/api/v1/queues/" + testSetupId + "/" + queueName + "/messages")
            .putHeader("content-type", "application/json")
            .timeout(10000)
            .sendJsonObject(new JsonObject().put("payload", new JsonObject().put("test", true)).put("headers", new JsonObject()))
            .compose(r -> r.statusCode() == 200
                ? Future.succeededFuture()
                : Future.failedFuture("Publish message failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private Future<Void> purgeQueue(String queueName) {
        return webClient.post(TEST_PORT, "localhost", "/api/v1/queues/" + testSetupId + "/" + queueName + "/purge")
            .timeout(10000)
            .send()
            .compose(r -> r.statusCode() == 200
                ? Future.succeededFuture()
                : Future.failedFuture("Purge failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private Future<JsonObject> readQueueChange(Vertx vertx, String queueName, Function<String, Future<Void>> mutate) {
        HttpClient client = vertx.createHttpClient();
        return Future.succeededFuture()
            .compose(v -> client.request(HttpMethod.GET, TEST_PORT, "localhost", "/api/v1/sse/queues/" + testSetupId))
            .compose(HttpClientRequest::send)
            .compose(response -> {
                assertEquals(200, response.statusCode());
                assertEquals("text/event-stream", response.getHeader("Content-Type"));
                Promise<Void> connected = Promise.promise();
                Promise<String> changed = Promise.promise();
                Future<Void> accepted = connected.future().compose(v -> mutate.apply(queueName));
                StringBuilder buffer = new StringBuilder();
                response.exceptionHandler(changed::tryFail);
                response.endHandler(v -> changed.tryFail(new AssertionError("Stream ended before queue-changed")));
                response.handler(chunk -> {
                    buffer.append(chunk.toString());
                    int end;
                    while ((end = buffer.indexOf("\n\n")) != -1) {
                        String frame = buffer.substring(0, end);
                        buffer.delete(0, end + 2);
                        if (frame.startsWith("event: connected\n")) {
                            connected.tryComplete();
                        } else if (frame.startsWith("event: queue-changed\n")) {
                            changed.tryComplete(frame);
                        } else if (frame.startsWith("event: error\n")) {
                            changed.tryFail(new AssertionError(frame));
                        }
                    }
                });
                // A queue update can arrive before the HTTP response to the mutation.
                return Future.all(accepted, changed.future()).map(result -> {
                    String frame = result.resultAt(1);
                    String data = frame.lines().filter(line -> line.startsWith("data: ")).findFirst()
                        .orElseThrow(() -> new AssertionError("SSE event missing data: " + frame));
                    JsonObject event = new JsonObject(data.substring(6));
                    assertEquals(testSetupId, event.getString("setupId"));
                    assertEquals(queueName, event.getString("queueName"));
                    return event;
                });
            })
            .timeout(15, TimeUnit.SECONDS)
            .transform(TestCleanup.cleanup(client::close));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testMessageSendTriggersQueueChanged(Vertx vertx, VertxTestContext testContext) {
        String queueName = "qh_msg_send_" + System.currentTimeMillis();
        createQueue(queueName)
            .compose(v -> readQueueChange(vertx, queueName, this::publishMessage))
            .onSuccess(event -> testContext.verify(() -> {
                assertEquals("MESSAGE_SENT", event.getString("event"));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testPurgeTriggersQueueChanged(Vertx vertx, VertxTestContext testContext) {
        String queueName = "qh_purge_" + System.currentTimeMillis();
        createQueue(queueName)
            .compose(v -> publishMessage(queueName))
            .compose(v -> readQueueChange(vertx, queueName, this::purgeQueue))
            .onSuccess(event -> testContext.verify(() -> {
                assertEquals("QUEUE_PURGED", event.getString("event"));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }
}
