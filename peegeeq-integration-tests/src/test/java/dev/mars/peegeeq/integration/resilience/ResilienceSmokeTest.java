package dev.mars.peegeeq.integration.resilience;

import dev.mars.peegeeq.api.database.DatabaseConfig;
import dev.mars.peegeeq.api.setup.DatabaseSetupRequest;
import dev.mars.peegeeq.integration.SmokeTestBase;
import dev.mars.peegeeq.api.async.AsyncLoop;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.junit5.Timeout;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import dev.mars.peegeeq.test.vertx.TestCleanup;

/**
 * Resilience smoke tests that verify system behaviour when PostgreSQL becomes
 * unavailable and subsequently recovers.
 *
 * <p>Docker pause and unpause calls run on a Vert.x worker. Health transitions
 * are observed through bounded Future polling, and the test context owns the
 * terminal success or failure signal.</p>
 */
@DisplayName("System Resilience Smoke Tests")
@Tag("integration")
@ExtendWith(VertxExtension.class)
public class ResilienceSmokeTest extends SmokeTestBase {


    @Test
    @DisplayName("Verify 503 Service Unavailable when DB connection is lost")
    void testDatabaseConnectionLossReturns503(Vertx vertx, VertxTestContext testContext) {
        String setupId = UUID.randomUUID().toString();
        DatabaseSetupRequest request = setupRequest(
                setupId,
                "peegeeq_resilience_" + setupId.replace("-", "_"),
                "resilience_schema");

        setupService.createCompleteSetup(request)
                .compose(v -> awaitDatabaseState(vertx, setupId, "HEALTHY"))
                .compose(v -> pauseDatabase(vertx)
                        .compose(ignored -> awaitDatabaseState(vertx, setupId, "UNHEALTHY"))
                        .transform(TestCleanup.cleanup(() -> unpauseDatabase(vertx))))
                .compose(v -> awaitDatabaseState(vertx, setupId, "HEALTHY"))
                .transform(TestCleanup.cleanup(() -> setupService.destroySetup(setupId)))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @Test
    @Timeout(value = 60, timeUnit = TimeUnit.SECONDS)
    @DisplayName("Verify Circuit Breaker opens under load/failure")
    void testCircuitBreakerOpen(Vertx vertx, VertxTestContext testContext) {
        String setupId = UUID.randomUUID().toString();
        DatabaseSetupRequest request = setupRequest(
                setupId,
                "peegeeq_cb_" + setupId.replace("-", "_"),
                "cb_schema");

        setupService.createCompleteSetup(request)
                .compose(v -> pauseDatabase(vertx)
                        .compose(ignored -> awaitCachedFailure(vertx, setupId))
                        .compose(ignored -> verifyFastFailure(setupId))
                        .transform(TestCleanup.cleanup(() -> unpauseDatabase(vertx))))
                .transform(TestCleanup.cleanup(() -> setupService.destroySetup(setupId)))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    private DatabaseSetupRequest setupRequest(String setupId, String databaseName, String schema) {
        DatabaseConfig dbConfig = new DatabaseConfig.Builder()
                .host(postgres.getHost())
                .port(postgres.getFirstMappedPort())
                .databaseName(databaseName)
                .username(postgres.getUsername())
                .password(postgres.getPassword())
                .schema(schema)
                .build();

        return new DatabaseSetupRequest(
                setupId,
                dbConfig,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyMap());
    }

    private Future<Void> pauseDatabase(Vertx vertx) {
        return vertx.<Void>executeBlocking(() -> {
            postgres.getDockerClient().pauseContainerCmd(postgres.getContainerId()).exec();
            return null;
        });
    }

    private Future<Void> unpauseDatabase(Vertx vertx) {
        return vertx.<Void>executeBlocking(() -> {
            postgres.getDockerClient().unpauseContainerCmd(postgres.getContainerId()).exec();
            return null;
        });
    }

    private Future<Void> awaitDatabaseState(Vertx vertx, String setupId, String expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        return AsyncLoop.repeatWhile(() -> databaseHealth(setupId).compose(database -> {
            if (expected.equals(database.getString("state"))) return Future.succeededFuture(false);
            assertTrue(System.nanoTime() < deadline, "Expected database state " + expected + " but received " + database);
            return vertx.timer(250).map(true);
        }));
    }

    private Future<Void> awaitCachedFailure(Vertx vertx, String setupId) {
        // An open breaker returns the cached probe instead of issuing a new database query.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        var previous = new java.util.concurrent.atomic.AtomicReference<String>();
        return AsyncLoop.repeatWhile(() -> databaseHealth(setupId).compose(database -> {
            String timestamp = database.getString("timestamp");
            org.junit.jupiter.api.Assertions.assertNotNull(timestamp);
            if ("UNHEALTHY".equals(database.getString("state"))
                    && timestamp.equals(previous.getAndSet(timestamp))) {
                return Future.succeededFuture(false);
            }
            assertTrue(System.nanoTime() < deadline, "The breaker did not return cached database failures");
            return vertx.timer(250).map(true);
        }));
    }

    private Future<Void> verifyFastFailure(String setupId) {
        long startNanos = System.nanoTime();
        return databaseHealth(setupId).map(database -> {
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(durationMs < 800,
                    "Circuit breaker should fail fast (took " + durationMs + "ms)");
            assertEquals("UNHEALTHY", database.getString("state"));
            return (Void) null;
        });
    }

    private Future<JsonObject> databaseHealth(String setupId) {
        return webClient.get("/api/v1/setups/" + setupId + "/health")
                .timeout(10_000)
                .send()
                .map(response -> {
                    JsonObject body = response.bodyAsJsonObject();
                    JsonObject components = body.getJsonObject("components");
                    JsonObject database = components.getJsonObject("database");
                    boolean allHealthy = components.fieldNames().stream()
                            .allMatch(name -> "HEALTHY".equals(components.getJsonObject(name).getString("state")));
                    assertEquals(allHealthy, body.getBoolean("healthy"), body.encode());
                    assertEquals(allHealthy ? 200 : 503, response.statusCode(), body.encode());
                    if ("HEALTHY".equals(database.getString("state"))) {
                        components.fieldNames().forEach(name -> {
                            String state = components.getJsonObject(name).getString("state");
                            if ("disk-space".equals(name) && "DEGRADED".equals(state)) return;
                            assertEquals("HEALTHY", state, body.encode());
                        });
                    }
                    return database;
                });
    }
}
