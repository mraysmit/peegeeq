package dev.mars.peegeeq.integration.outbox;

import dev.mars.peegeeq.integration.SmokeTestBase;
import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.SMOKE)
@ExtendWith(VertxExtension.class)
@DisplayName("Outbox Pattern Smoke Tests")
public class OutboxSmokeTest extends SmokeTestBase {

    private static final String QUEUE_NAME = "outbox_smoke_queue";

    @Test
    @DisplayName("Verify basic outbox publish and delivery flow via Webhook")
    void testOutboxPublishAndDelivery(VertxTestContext testContext) {
        JsonObject message = new JsonObject()
            .put("payload", new JsonObject().put("data", "outbox-test-1"))
            .put("correlationId", "corr-1");
        deliver(List.of(message))
            .onSuccess(received -> testContext.verify(() -> {
                assertEquals(1, received.size());
                assertEquals("outbox-test-1", received.getFirst().getJsonObject("payload").getString("data"));
                assertEquals("corr-1", received.getFirst().getString("correlationId"));
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    @Test
    @DisplayName("Verify outbox messages are processed in FIFO order")
    void testOutboxOrdering(VertxTestContext testContext) {
        List<JsonObject> messages = List.of(1, 2, 3).stream()
            .map(seq -> new JsonObject().put("payload", new JsonObject().put("seq", seq)))
            .toList();
        deliver(messages)
            .onSuccess(received -> testContext.verify(() -> {
                assertEquals(List.of(1, 2, 3), received.stream()
                    .map(body -> body.getJsonObject("payload").getInteger("seq")).toList());
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    private Future<List<JsonObject>> deliver(List<JsonObject> messages) {
        String setupId = generateSetupId();
        JsonObject setupRequest = createDatabaseSetupRequest(setupId, QUEUE_NAME);
        setupRequest.getJsonArray("queues").getJsonObject(0)
            .put("implementationType", "outbox")
            .put("pollingInterval", "PT0.1S");
        String path = "/webhook-" + setupId;
        List<JsonObject> received = new CopyOnWriteArrayList<>();
        Promise<Void> delivered = Promise.promise();
        HttpServer receiver = vertx.createHttpServer().requestHandler(request ->
            request.body().compose(body -> {
                assertEquals(path, request.path());
                assertEquals("POST", request.method().name());
                received.add(body.toJsonObject());
                return request.response().setStatusCode(200).end();
            }).onSuccess(v -> {
                if (received.size() >= messages.size()) delivered.tryComplete();
            }).onFailure(delivered::tryFail));

        return receiver.listen(0, "127.0.0.1")
            .compose(server -> webClient.post("/api/v1/database-setup/create").sendJsonObject(setupRequest))
            .compose(created -> {
                assertEquals(201, created.statusCode(), created.bodyAsString());
                String url = "http://127.0.0.1:" + receiver.actualPort() + path;
                return webClient.post("/api/v1/setups/" + setupId + "/queues/" + QUEUE_NAME + "/webhook-subscriptions")
                    .sendJsonObject(new JsonObject().put("webhookUrl", url))
                    .compose(subscription -> {
                        assertEquals(201, subscription.statusCode(), subscription.bodyAsString());
                        String id = subscription.bodyAsJsonObject().getString("subscriptionId");
                        assertNotNull(id);
                        Future<Void> sent = Future.succeededFuture();
                        for (JsonObject message : messages) {
                            sent = sent.compose(v -> webClient.post("/api/v1/queues/" + setupId + "/" + QUEUE_NAME + "/messages")
                                .sendJsonObject(message).map(response -> {
                                    assertEquals(200, response.statusCode(), response.bodyAsString());
                                    return (Void) null;
                                }));
                        }
                        return sent.compose(v -> delivered.future().timeout(5, TimeUnit.SECONDS))
                            .transform(TestCleanup.cleanup(() -> webClient.delete("/api/v1/webhook-subscriptions/" + id)
                                .send().map(response -> {
                                    assertEquals(204, response.statusCode(), response.bodyAsString());
                                    return (Void) null;
                                })));
                    })
                    .transform(TestCleanup.cleanup(() -> cleanupSetupStrict(setupId)));
            })
            .transform(TestCleanup.cleanup(receiver::close))
            .map(v -> List.copyOf(received));
    }
}
