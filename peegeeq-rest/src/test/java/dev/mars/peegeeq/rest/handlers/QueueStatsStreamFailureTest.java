package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.messaging.ConsumerGroup;
import dev.mars.peegeeq.api.messaging.MessageConsumer;
import dev.mars.peegeeq.api.messaging.MessageProducer;
import dev.mars.peegeeq.api.messaging.QueueBrowser;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.api.messaging.QueueStats;
import dev.mars.peegeeq.api.setup.DatabaseSetupResult;
import dev.mars.peegeeq.api.setup.DatabaseSetupStatus;
import dev.mars.peegeeq.rest.support.ControllableSetupService;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class QueueStatsStreamFailureTest {
    private enum Failure {
        THROWS, REJECTS, NULL_FUTURE, NULL_VALUE;

        <T> Future<T> result() {
            return switch (this) {
                case THROWS -> throw new IllegalStateException("unavailable");
                case REJECTS -> Future.failedFuture("unavailable");
                case NULL_FUTURE -> null;
                case NULL_VALUE -> Future.succeededFuture(null);
            };
        }
    }

    @ParameterizedTest
    @EnumSource(Failure.class)
    void lookupFailureRefusesTheStream(Failure failure, Vertx vertx, VertxTestContext context) {
        var service = ControllableSetupService.defaults().withGetSetupResult(id -> failure.result());
        withServer(vertx, service, (handler, client, port) ->
            request(client, port, "orders", 404, "application/json").map(body -> {
                assertFalse(new JsonObject(body).getString("error").isBlank(), body);
                assertEquals(0, handler.getActiveConnectionCount());
                return null;
            }))
            .onSuccess(v -> context.completeNow()).onFailure(context::failNow);
    }

    @ParameterizedTest
    @EnumSource(Failure.class)
    void firstHealthFailureEndsTheStream(Failure failure, Vertx vertx, VertxTestContext context) {
        verifyReadFailure(new StatsFactory(failure, null), 0, vertx, context);
    }

    @ParameterizedTest
    @EnumSource(Failure.class)
    void firstStatsFailureEndsTheStream(Failure failure, Vertx vertx, VertxTestContext context) {
        verifyReadFailure(new StatsFactory(null, failure), 1, vertx, context);
    }

    private void verifyReadFailure(StatsFactory broken, int expectedStatsCalls, Vertx vertx, VertxTestContext context) {
        var probe = new StatsFactory(null, null);
        var setup = new DatabaseSetupResult("setup", Map.of("orders", broken, "probe", probe),
                Map.of(), DatabaseSetupStatus.ACTIVE);
        var service = ControllableSetupService.defaults().withGetSetupResult(id -> Future.succeededFuture(setup));
        withServer(vertx, service, (handler, client, port) ->
            request(client, port, "orders", 200, "text/event-stream").compose(body -> {
                assertFrames(body, "orders", false);
                assertEquals(0, handler.getActiveConnectionCount());
                // Keep the client open through a real periodic sample on a second stream.
                // A timer installed after the first stream ended would sample orders again.
                return request(client, port, "probe", 200, "text/event-stream");
            }).map(body -> {
                assertFrames(body, "probe", true);
                assertEquals(2, probe.statsCalls.getAcquire());
                assertEquals(1, broken.healthCalls.getAcquire(), "A failed stream kept sampling");
                assertEquals(expectedStatsCalls, broken.statsCalls.getAcquire());
                assertEquals(0, handler.getActiveConnectionCount());
                return null;
            }))
            .onSuccess(v -> context.completeNow()).onFailure(context::failNow);
    }

    private static void assertFrames(String body, String queue, boolean hasSample) {
        String[] frames = body.split("\n\n", -1);
        assertEquals(hasSample ? 4 : 3, frames.length, body);
        assertEquals(queue, data(frames[0], "connected").getString("queueName"));
        if (hasSample) {
            assertEquals(queue, data(frames[1], "stats").getString("queueName"));
        }
        String error = data(frames[frames.length - 2], "error").getString("error");
        assertTrue(error.startsWith("Stats read failed:"), body);
        assertFalse(error.substring("Stats read failed:".length()).isBlank(), body);
        assertEquals("", frames[frames.length - 1], "Expected the error frame to end the response");
    }

    private static JsonObject data(String frame, String event) {
        String prefix = "event: " + event + "\ndata: ";
        assertTrue(frame.startsWith(prefix), frame);
        return new JsonObject(frame.substring(prefix.length()));
    }

    /** body() completes only when the server ends the HTTP response. */
    private Future<String> request(HttpClient client, int port, String queue, int status, String contentType) {
        return client.request(HttpMethod.GET, port, "localhost",
                "/api/v1/queues/setup/" + queue + "/stats/stream?intervalMs=200")
            .compose(HttpClientRequest::send)
            .compose(response -> {
                assertEquals(status, response.statusCode());
                assertTrue(response.getHeader("Content-Type").startsWith(contentType));
                return response.body();
            }).map(body -> body.toString());
    }

    @FunctionalInterface
    private interface Check {
        Future<Void> run(ServerSentEventsHandler handler, HttpClient client, int port);
    }

    private Future<Void> withServer(Vertx vertx, ControllableSetupService service, Check check) {
        ServerSentEventsHandler handler = new ServerSentEventsHandler(vertx, service);
        Router router = Router.router(vertx);
        router.get("/api/v1/queues/:setupId/:queueName/stats/stream").handler(handler::handleQueueStatsStream);
        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient client = vertx.createHttpClient();
        return Future.succeededFuture()
            .compose(v -> server.listen(0))
            .compose(listening -> check.run(handler, client, listening.actualPort()))
            .timeout(5, TimeUnit.SECONDS)
            .transform(TestCleanup.cleanup(client::close, handler::close, server::close));
    }

    /** Without an injected failure the probe returns one sample and fails on its first periodic tick. */
    private static final class StatsFactory implements QueueFactory {
        private final Failure healthFailure;
        private final Failure statsFailure;
        private final AtomicInteger healthCalls = new AtomicInteger();
        private final AtomicInteger statsCalls = new AtomicInteger();

        StatsFactory(Failure healthFailure, Failure statsFailure) {
            this.healthFailure = healthFailure;
            this.statsFailure = statsFailure;
        }

        @Override public Future<Boolean> isHealthy() {
            healthCalls.incrementAndGet();
            return healthFailure == null ? Future.succeededFuture(true) : healthFailure.result();
        }

        @Override public Future<QueueStats> getStats(String topic) {
            int sample = statsCalls.incrementAndGet();
            if (statsFailure != null) return statsFailure.result();
            return sample == 1 ? QueueFactory.super.getStats(topic) : Future.failedFuture("probe complete");
        }

        @Override public String getImplementationType() { return "native"; }
        @Override public Future<Void> close() { return Future.succeededFuture(); }
        @Override public <T> MessageProducer<T> createProducer(String topic, Class<T> type) { throw new AssertionError(); }
        @Override public <T> MessageConsumer<T> createConsumer(String topic, Class<T> type) { throw new AssertionError(); }
        @Override public <T> ConsumerGroup<T> createConsumerGroup(String group, String topic, Class<T> type) {
            throw new AssertionError();
        }
        @Override public <T> Future<QueueBrowser<T>> createBrowser(String topic, Class<T> type) {
            return Future.failedFuture("Unexpected browser");
        }
    }
}
