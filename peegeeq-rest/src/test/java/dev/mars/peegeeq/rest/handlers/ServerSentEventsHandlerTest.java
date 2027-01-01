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
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.rest.PeeGeeQRestServer;
import dev.mars.peegeeq.runtime.PeeGeeQRuntime;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for Server-Sent Events (SSE) handler functionality.
 *
 * Uses TestContainers and real PeeGeeQRuntime to test actual SSE endpoints.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-19
 * @version 2.0
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServerSentEventsHandlerTest {

    private static final Logger logger = LoggerFactory.getLogger(ServerSentEventsHandlerTest.class);
    private static final int TEST_PORT = 18099;

    @Container
    static PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();

    private WebClient client;
    private String deploymentId;
    private String testSetupId;
    private String testQueueName;

    @BeforeAll
    void setUp(Vertx vertx, VertxTestContext testContext) {
        logger.info("=== Starting SSE Integration Test ===");

        client = WebClient.create(vertx);
        testSetupId = "sse-test-" + System.currentTimeMillis();
        testQueueName = "sse_test_queue";

        // Create the setup service using PeeGeeQRuntime - handles all wiring internally
        DatabaseSetupService setupService = PeeGeeQRuntime.createDatabaseSetupService();

        // Deploy the REST server
        RestServerConfig testConfig = new RestServerConfig(TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), java.util.List.of("*"));
        vertx.deployVerticle(new PeeGeeQRestServer(testConfig, setupService))
            .onSuccess(id -> {
                deploymentId = id;
                logger.info("REST server deployed on port {}", TEST_PORT);
                testContext.completeNow();
            })
            .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        logger.info("=== Tearing Down SSE Test ===");

        if (client != null) {
            client.close();
        }
        if (deploymentId != null) {
            vertx.undeploy(deploymentId)
                .onSuccess(v -> {
                    logger.info("Test cleanup completed");
                    testContext.completeNow();
                })
                .onFailure(testContext::failNow);
        } else {
            testContext.completeNow();
        }
    }

    @Test
    @Order(1)
    void testCreateDatabaseSetupWithQueue(VertxTestContext testContext) {
        logger.info("=== Test 1: Create Database Setup with Queue ===");

        JsonObject setupRequest = new JsonObject()
            .put("setupId", testSetupId)
            .put("databaseConfig", new JsonObject()
                .put("host", postgres.getHost())
                .put("port", postgres.getFirstMappedPort())
                .put("databaseName", "sse_test_" + System.currentTimeMillis())
                .put("username", postgres.getUsername())
                .put("password", postgres.getPassword())
                .put("schema", PostgreSQLTestConstants.TEST_SCHEMA)
                .put("templateDatabase", "template0")
                .put("encoding", "UTF8"))
            .put("queues", new JsonArray()
                .add(new JsonObject()
                    .put("queueName", testQueueName)
                    .put("maxRetries", 3)
                    .put("visibilityTimeoutSeconds", 30)))
            .put("eventStores", new JsonArray())
            .put("additionalProperties", new JsonObject());

        client.post(TEST_PORT, "localhost", "/api/v1/database-setup/create")
            .putHeader("content-type", "application/json")
            .timeout(30000)
            .sendJsonObject(setupRequest)
            .onComplete(testContext.succeeding(response -> testContext.verify(() -> {
                assertEquals(201, response.statusCode(), "Setup should return 201 Created");
                JsonObject body = response.bodyAsJsonObject();
                assertEquals("ACTIVE", body.getString("status"));
                logger.info("Database setup with queue created successfully");
                testContext.completeNow();
            })));
    }

    @Test
    @Order(5)
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.rest.handlers.ServerSentEventsHandler",
        message = "SSE message stream ", messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void testSSEEventFormat(VertxTestContext testContext) {
        String missing = testQueueName + "_missing";
        client.get(TEST_PORT, "localhost", "/api/v1/queues/" + testSetupId + "/" + missing + "/messages/stream")
            .timeout(5000)
            .send()
            .onSuccess(response -> testContext.verify(() -> {
                assertEquals(200, response.statusCode());
                assertEquals("text/event-stream", response.getHeader("Content-Type"));
                String[] frames = response.bodyAsString().split("\n\n", -1);
                assertEquals(3, frames.length, response.bodyAsString());
                assertEquals("", frames[2], "The final frame must end at a blank line");
                JsonObject connected = event(frames[0], "connected");
                assertEquals(testSetupId, connected.getString("setupId"));
                assertEquals(missing, connected.getString("queueName"));
                JsonObject error = event(frames[1], "error");
                assertNotNull(connected.getString("connectionId"));
                assertEquals(connected.getString("connectionId"), error.getString("connectionId"));
                assertEquals("Queue '" + missing + "' not found in setup '" + testSetupId + "'", error.getString("error"));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    private static JsonObject event(String frame, String type) {
        String prefix = "event: " + type + "\ndata: ";
        assertTrue(frame.startsWith(prefix), frame);
        JsonObject data = new JsonObject(frame.substring(prefix.length()));
        assertEquals(type, data.getString("type"));
        assertNotNull(data.getLong("timestamp"));
        return data;
    }
}
