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
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for backend management-event publishing (Phase 8).
 *
 * <p>Resource lifecycle mutations (queue/event-store/consumer-group create/delete) publish a
 * transient event on the {@code peegeeq.management.events} bus address; {@code SystemMonitoringHandler}
 * forwards each to connected {@code /ws/monitoring} clients as a
 * {@code {"type":"management_event","data":{eventName,entity,action,state,name,setupId,timestamp}}}
 * frame that drives the notification bell. Nothing is persisted.</p>
 *
 * <p>Event names follow the {@code {entity}.{action}.{state}} convention from the PeeGeeQ Financial
 * Services Event Catalogue (kebab-case entities, e.g. {@code event-store.creation.completed}).</p>
 *
 * <p>Verified against a real PostgreSQL via TestContainers:</p>
 * <ul>
 *   <li>each lifecycle mutation (queue/event-store/consumer-group create &amp; delete) emits the
 *       correctly-named, correctly-structured {@code management_event};</li>
 *   <li>publishing a <em>message</em> (not a lifecycle change) does NOT emit a {@code management_event};</li>
 *   <li>the event is broadcast to every connected monitoring WebSocket, not just one.</li>
 * </ul>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-06-23
 * @version 1.0
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManagementEventPublishingIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(ManagementEventPublishingIntegrationTest.class);
    private static final int TEST_PORT = 18114;

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private DatabaseSetupService setupService;
    private String deploymentId;
    private WebClient webClient;
    private WebSocketClient wsClient;
    private String testSetupId;

    @BeforeAll
    void setUp(Vertx vertx, VertxTestContext testContext) {
        testSetupId = "mgmt-event-" + System.currentTimeMillis();
        webClient = WebClient.create(vertx);
        wsClient = vertx.createWebSocketClient();

        setupService = PeeGeeQRuntime.createDatabaseSetupService();
        RestServerConfig testConfig = new RestServerConfig(
                TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), java.util.List.of("*"));

        vertx.deployVerticle(new PeeGeeQRestServer(testConfig, setupService))
            .compose(id -> {
                deploymentId = id;
                return webClient.post(TEST_PORT, "localhost", "/api/v1/database-setup/create")
                    .putHeader("content-type", "application/json")
                    .timeout(60000)
                    .sendJsonObject(new JsonObject()
                        .put("setupId", testSetupId)
                        .put("databaseConfig", new JsonObject()
                            .put("host", postgres.getHost())
                            .put("port", postgres.getFirstMappedPort())
                            .put("databaseName", "mgmt_event_db_" + System.currentTimeMillis())
                            .put("username", postgres.getUsername())
                            .put("password", postgres.getPassword())
                            .put("schema", PostgreSQLTestConstants.TEST_SCHEMA)
                            .put("templateDatabase", "template0")
                            .put("encoding", "UTF8"))
                        .put("queues", new JsonArray())
                        .put("eventStores", new JsonArray()))
                    .compose(r -> (r.statusCode() == 201 || r.statusCode() == 200)
                        ? Future.succeededFuture()
                        : Future.failedFuture("Setup failed: " + r.statusCode() + " " + r.bodyAsString()));
            })
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        TestCleanup.run(
                () -> wsClient == null ? Future.succeededFuture() : wsClient.close(),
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

    // ── REST mutation helpers (mirror ManagementApiIntegrationTest request shapes) ───────────────

    private Future<Void> createQueue(String name) {
        return webClient.post(TEST_PORT, "localhost", "/api/v1/management/queues")
            .putHeader("content-type", "application/json").timeout(10000)
            .sendJsonObject(new JsonObject().put("setupId", testSetupId).put("name", name).put("type", "native"))
            .compose(r -> ok(r.statusCode()) ? Future.<Void>succeededFuture()
                : Future.failedFuture("create queue failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    /** Standard REST delete — the path the management UI actually uses. */
    private Future<Void> deleteQueue(String name) {
        return webClient.delete(TEST_PORT, "localhost", "/api/v1/queues/" + testSetupId + "/" + name)
            .timeout(10000).send()
            .compose(r -> ok(r.statusCode()) ? Future.<Void>succeededFuture()
                : Future.failedFuture("delete queue failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private Future<Void> createEventStore(String name) {
        return webClient.post(TEST_PORT, "localhost", "/api/v1/management/event-stores")
            .putHeader("content-type", "application/json").timeout(20000)
            .sendJsonObject(new JsonObject().put("name", name).put("setup", testSetupId))
            .compose(r -> ok(r.statusCode()) ? Future.<Void>succeededFuture()
                : Future.failedFuture("create event store failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private Future<Void> deleteEventStore(String name) {
        // Composite storeId = {setupId}-{storeName}
        return webClient.delete(TEST_PORT, "localhost", "/api/v1/management/event-stores/" + testSetupId + "-" + name)
            .timeout(10000).send()
            .compose(r -> ok(r.statusCode()) ? Future.<Void>succeededFuture()
                : Future.failedFuture("delete event store failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private Future<Void> createConsumerGroup(String group, String queue) {
        return webClient.post(TEST_PORT, "localhost", "/api/v1/management/consumer-groups")
            .putHeader("content-type", "application/json").timeout(10000)
            .sendJsonObject(new JsonObject().put("name", group).put("setup", testSetupId).put("queueName", queue))
            .compose(r -> ok(r.statusCode()) ? Future.<Void>succeededFuture()
                : Future.failedFuture("create consumer group failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private Future<Void> deleteConsumerGroup(String group, String queue) {
        return webClient.delete(TEST_PORT, "localhost",
                "/api/v1/management/consumer-groups/" + testSetupId + "/" + queue + "/" + group)
            .timeout(10000).send()
            .compose(r -> ok(r.statusCode()) ? Future.<Void>succeededFuture()
                : Future.failedFuture("delete consumer group failed: " + r.statusCode() + " " + r.bodyAsString()));
    }

    private static boolean ok(int status) {
        return status == 200 || status == 201 || status == 204;
    }

    private record Monitor(Future<Void> welcome, Future<JsonObject> event) {}

    private Future<Void> withMonitor(Function<Monitor, Future<Void>> operation) {
        WebSocketConnectOptions opts = new WebSocketConnectOptions()
                .setHost("localhost").setPort(TEST_PORT).setURI("/ws/monitoring");

        return wsClient.connect(opts)
            .compose(ws -> Future.succeededFuture()
                .compose(v -> operation.apply(observe(ws)))
                .timeout(25, TimeUnit.SECONDS)
                .transform(TestCleanup.cleanup(ws::close)));
    }

    private Monitor observe(WebSocket ws) {
        Promise<Void> welcome = Promise.promise();
        Promise<JsonObject> event = Promise.promise();
        Consumer<Throwable> fail = failure -> {
            welcome.tryFail(failure);
            event.tryFail(failure);
        };
        ws.exceptionHandler(fail::accept);
        ws.closeHandler(v -> fail.accept(new AssertionError("Monitoring socket closed before the event")));
        ws.textMessageHandler(message -> {
            try {
                JsonObject msg = new JsonObject(message);
                if ("welcome".equals(msg.getString("type"))) {
                    welcome.tryComplete();
                } else if ("management_event".equals(msg.getString("type"))) {
                    assertTrue(welcome.future().succeeded(), "Management event preceded welcome");
                    JsonObject data = msg.getJsonObject("data");
                    assertNotNull(data, "management_event must carry a data object");
                    event.tryComplete(data);
                }
            } catch (RuntimeException | AssertionError failure) {
                logger.error("Invalid management event", failure);
                fail.accept(failure);
            }
        });
        return new Monitor(welcome.future(), event.future());
    }

    private void assertManagementEventOnMutation(VertxTestContext testContext,
            Function<Void, Future<Void>> mutation, Consumer<JsonObject> dataAssertions) {
        withMonitor(monitor -> Future.all(monitor.welcome().compose(mutation), monitor.event())
            .map(v -> {
                dataAssertions.accept(monitor.event().result());
                return (Void) null;
            }))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    /** Asserts the catalogue-aligned envelope for a single resource lifecycle event. */
    private void assertEvent(JsonObject data, String entity, String action, String name) {
        assertEquals(entity + "." + action + ".completed", data.getString("eventName"));
        assertEquals(entity, data.getString("entity"));
        assertEquals(action, data.getString("action"));
        assertEquals("completed", data.getString("state"));
        assertEquals(name, data.getString("name"));
        assertEquals(testSetupId, data.getString("setupId"));
        assertNotNull(data.getLong("timestamp"), "management_event data must carry a timestamp");
    }

    // ── tests ───────────────────────────────────────────────────────────────────────────────────

    @Test @Order(1) @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testQueueCreationEmitsEvent(VertxTestContext testContext) {
        String q = "mgmt_q_create_" + System.currentTimeMillis();
        assertManagementEventOnMutation(testContext,
            ignored -> createQueue(q),
            data -> assertEvent(data, "queue", "creation", q));
    }

    @Test @Order(2) @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testQueueDeletionEmitsEvent(VertxTestContext testContext) {
        String q = "mgmt_q_delete_" + System.currentTimeMillis();
        createQueue(q)
            .onSuccess(v -> assertManagementEventOnMutation(testContext,
                ignored -> deleteQueue(q),
                data -> assertEvent(data, "queue", "deletion", q)))
            .onFailure(testContext::failNow);
    }

    @Test @Order(3) @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testEventStoreCreationEmitsEvent(VertxTestContext testContext) {
        String store = "mgmt_es_create_" + System.currentTimeMillis();
        assertManagementEventOnMutation(testContext,
            ignored -> createEventStore(store),
            data -> assertEvent(data, "event-store", "creation", store));
    }

    @Test @Order(4) @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testEventStoreDeletionEmitsEvent(VertxTestContext testContext) {
        String store = "mgmt_es_delete_" + System.currentTimeMillis();
        createEventStore(store)
            .onSuccess(v -> assertManagementEventOnMutation(testContext,
                ignored -> deleteEventStore(store),
                data -> assertEvent(data, "event-store", "deletion", store)))
            .onFailure(testContext::failNow);
    }

    @Test @Order(5) @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testConsumerGroupCreationEmitsEvent(VertxTestContext testContext) {
        String q = "mgmt_cg_create_q_" + System.currentTimeMillis();
        String group = "mgmt_cg_create_g_" + System.currentTimeMillis();
        createQueue(q)
            .onSuccess(v -> assertManagementEventOnMutation(testContext,
                ignored -> createConsumerGroup(group, q),
                data -> assertEvent(data, "consumer-group", "creation", group)))
            .onFailure(testContext::failNow);
    }

    @Test @Order(6) @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testConsumerGroupDeletionEmitsEvent(VertxTestContext testContext) {
        String q = "mgmt_cg_delete_q_" + System.currentTimeMillis();
        String group = "mgmt_cg_delete_g_" + System.currentTimeMillis();
        createQueue(q)
            .compose(v -> createConsumerGroup(group, q))
            .onSuccess(v -> assertManagementEventOnMutation(testContext,
                ignored -> deleteConsumerGroup(group, q),
                data -> assertEvent(data, "consumer-group", "deletion", group)))
            .onFailure(testContext::failNow);
    }

    @Test @Order(7) @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testNoManagementEventForMessagePublish(VertxTestContext testContext) {
        String queueName = "mgmt_msg_" + System.currentTimeMillis();
        String control = "mgmt_control_" + System.currentTimeMillis();

        // The first management event after the acknowledged send must be the control creation.
        createQueue(queueName)
            .onSuccess(v -> assertManagementEventOnMutation(testContext,
                ignored -> webClient.post(TEST_PORT, "localhost",
                            "/api/v1/queues/" + testSetupId + "/" + queueName + "/messages")
                    .putHeader("content-type", "application/json").timeout(10000)
                    .sendJsonObject(new JsonObject()
                        .put("payload", new JsonObject().put("test", true))
                        .put("headers", new JsonObject()))
                    .compose(response -> {
                        assertEquals(200, response.statusCode(), response.bodyAsString());
                        return createQueue(control);
                    }),
                data -> assertEvent(data, "queue", "creation", control)))
            .onFailure(testContext::failNow);
    }

    @Test @Order(8) @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testManagementEventBroadcastToAllConnectedClients(VertxTestContext testContext) {
        String q = "mgmt_bcast_" + System.currentTimeMillis();
        withMonitor(first -> withMonitor(second -> {
            Future<Void> created = Future.all(first.welcome(), second.welcome())
                .compose(v -> createQueue(q));
            return Future.all(created, first.event(), second.event())
                .map(v -> {
                    assertEvent(first.event().result(), "queue", "creation", q);
                    assertEvent(second.event().result(), "queue", "creation", q);
                    return (Void) null;
                });
        }))
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }
}
