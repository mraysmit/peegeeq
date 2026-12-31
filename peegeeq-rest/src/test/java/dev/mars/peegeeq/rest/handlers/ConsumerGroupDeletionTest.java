package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.rest.PeeGeeQRestServer;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.api.messaging.SubscriptionOptions;
import dev.mars.peegeeq.api.subscription.SubscriptionInfo;
import dev.mars.peegeeq.api.subscription.SubscriptionService;
import dev.mars.peegeeq.api.subscription.SubscriptionStore;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import dev.mars.peegeeq.rest.support.ControllableSetupService;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.handler.HttpException;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;


import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConsumerGroupDeletionTest {
    private static final int TEST_PORT = 18158;
    private String deploymentId;
    private WebClient webClient;

    @BeforeAll
    void deployServer(Vertx vertx, VertxTestContext testContext) {
        RestServerConfig config = new RestServerConfig(
            TEST_PORT, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));
        var setup = ControllableSetupService.defaults().withSubscriptionServiceForSetup(id -> {
            if ("missing".equals(id)) return null;
            if ("unavailable".equals(id)) throw new IllegalStateException("Setup unavailable");
            return new FailingSubscriptionService();
        });
        vertx.deployVerticle(new PeeGeeQRestServer(config, setup))
            .onSuccess(id -> {
                deploymentId = id;
                webClient = WebClient.create(vertx);
                testContext.completeNow();
            })
            .onFailure(testContext::failNow);
    }

    @AfterAll
    void tearDown(Vertx vertx, VertxTestContext testContext) {
        if (webClient != null) webClient.close();
        (deploymentId != null ? vertx.undeploy(deploymentId) : Future.<Void>succeededFuture())
            .onSuccess(v -> testContext.completeNow())
            .onFailure(testContext::failNow);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unavailable", "read-throw", "read-null", "read-fail",
        "cancel-throw", "cancel-null", "cancel-fail"})
    @ExpectedErrorLog(logger = "io.vertx.ext.web.handler.LoggerHandler", message = "127.0.0.1 - - [",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void failureReturnsUnavailable(String mode, VertxTestContext testContext) {
        checkDelete(mode, 503, testContext);
    }

    @Test
    void subscriptionLookupFollowsTheCurrentSetupLifetime() {
        var original = new FailingSubscriptionService();
        var replacement = new FailingSubscriptionService();
        var setup = ControllableSetupService.defaults().withSubscriptionServiceForSetup(id -> original);
        var factory = new SubscriptionManagerFactory(setup);
        assertSame(original, factory.getManager("orders"));
        setup.withSubscriptionServiceForSetup(id -> null);
        assertEquals(404, assertThrows(HttpException.class, () -> factory.getManager("orders")).getStatusCode());
        setup.withSubscriptionServiceForSetup(id -> { throw new IllegalStateException("Unavailable"); });
        assertThrows(IllegalStateException.class, () -> factory.getManager("orders"));
        setup.withSubscriptionServiceForSetup(id -> replacement);
        assertSame(replacement, factory.getManager("orders"));
    }

    @Test
    void missingSetupReturnsNotFound(VertxTestContext testContext) {
        checkDelete("missing", 404, testContext);
    }

    @Test
    void absentSubscriptionDoesNotNeedCancellation(VertxTestContext testContext) {
        checkDelete("absent", 204, testContext);
    }

    private void checkDelete(String mode, int expectedStatus, VertxTestContext testContext) {
        webClient.delete(TEST_PORT, "localhost",
                "/api/v1/consumer-groups/" + mode + "/orders/" + mode + "/subscription")
            .timeout(10000).send()
            .onSuccess(response -> testContext.verify(() -> {
                assertEquals(expectedStatus, response.statusCode(), response.bodyAsString());
                if (expectedStatus == 503) {
                    assertEquals("Failed to cancel subscription", response.bodyAsJsonObject().getString("error"));
                }
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    private static final class FailingSubscriptionService implements SubscriptionService {
        @Override
        public Future<SubscriptionInfo> getSubscription(String topic, String groupName) {
            return switch (groupName) {
                case "read-throw" -> throw new IllegalStateException("Lookup failed");
                case "read-fail" -> Future.failedFuture("Lookup failed");
                case "read-null" -> null;
                case "absent" -> Future.succeededFuture(null);
                default -> Future.succeededFuture(SubscriptionInfo.builder().topic(topic).groupName(groupName).build());
            };
        }

        @Override
        public Future<Void> cancel(String topic, String groupName) {
            return switch (groupName) {
                case "cancel-throw" -> throw new IllegalStateException("Cancellation failed");
                case "cancel-null" -> null;
                case "cancel-fail" -> Future.failedFuture("Cancellation failed");
                default -> throw new AssertionError("Unexpected cancellation of " + groupName);
            };
        }

        @Override public Future<Void> subscribe(String t, String g, SubscriptionStore s) { throw new AssertionError(); }
        @Override public Future<Void> subscribe(String t, String g, SubscriptionStore s, SubscriptionOptions o) { throw new AssertionError(); }
        @Override public Future<Void> pause(String t, String g) { throw new AssertionError(); }
        @Override public Future<Void> resume(String t, String g) { throw new AssertionError(); }
        @Override public Future<Void> updateHeartbeat(String t, String g) { throw new AssertionError(); }
        @Override public Future<List<SubscriptionInfo>> listSubscriptions(String t) { throw new AssertionError(); }
    }
}
