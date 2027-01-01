package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.api.messaging.ConsumerGroup;
import dev.mars.peegeeq.api.messaging.Message;
import dev.mars.peegeeq.api.messaging.MessageConsumer;
import dev.mars.peegeeq.api.messaging.MessageHandler;
import dev.mars.peegeeq.api.messaging.MessageProducer;
import dev.mars.peegeeq.api.messaging.QueueBrowser;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.api.setup.DatabaseSetupResult;
import dev.mars.peegeeq.api.setup.DatabaseSetupStatus;
import dev.mars.peegeeq.rest.support.ControllableSetupService;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpClosedException;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class ServerSentEventsBrowserTest {
    private static final String LOGGER = "dev.mars.peegeeq.rest.handlers.ServerSentEventsHandler";

    private enum Failure {
        THROWS, REJECTS, NULL_FUTURE, NULL_BROWSER;

        <T> Future<T> result() {
            return switch (this) {
                case THROWS -> throw new IllegalStateException("Browser unavailable");
                case REJECTS -> Future.failedFuture("Browser unavailable");
                case NULL_FUTURE -> null;
                case NULL_BROWSER -> Future.succeededFuture(null);
            };
        }
    }

    @ParameterizedTest
    @EnumSource(Failure.class)
    @ExpectedErrorLog(logger = LOGGER, message = "SSE message stream ",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void acquisitionFailureEndsTheStream(Failure failure, Vertx vertx, VertxTestContext context) {
        verifyFailure(vertx, new BrowserFactory(failure, null), 0, context);
    }

    @ParameterizedTest
    @EnumSource(value = Failure.class, mode = EnumSource.Mode.EXCLUDE, names = "NULL_BROWSER")
    @ExpectedErrorLog(logger = LOGGER, message = "SSE message stream ",
            messageMatch = ExpectedErrorLog.MessageMatch.PREFIX, throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void tailFailureReleasesTheBrowserAndEndsTheStream(Failure failure, Vertx vertx, VertxTestContext context) {
        verifyFailure(vertx, new BrowserFactory(null, failure), 1, context);
    }

    private void verifyFailure(Vertx vertx, BrowserFactory factory, int expectedBrowsers, VertxTestContext context) {
        // body() completes only when the server ends the response. Failure must never signal subscribed.
        withStream(vertx, factory, (handler, response, serverResponse) -> response.body().map(body -> {
            String[] frames = body.toString().split("\n\n", -1);
            assertEquals(3, frames.length, body::toString);
            JsonObject connected = data(frames[0], "connected");
            assertEquals("setup", connected.getString("setupId"));
            assertEquals("orders", connected.getString("queueName"));
            assertNotNull(connected.getString("connectionId"));
            JsonObject error = data(frames[1], "error");
            assertEquals(connected.getString("connectionId"), error.getString("connectionId"));
            assertFalse(error.getString("error").isBlank(), body::toString);
            assertEquals("", frames[2]);
            assertEquals(1, factory.acquisitions.getAcquire());
            assertEquals(expectedBrowsers, factory.tails.getAcquire());
            assertEquals(expectedBrowsers, factory.closes.getAcquire());
            assertEquals(0, handler.getActiveConnectionCount());
            return null;
        })).onSuccess(v -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    void browserAcquiredAfterDisconnectIsReleasedWithoutStartingATail(Vertx vertx, VertxTestContext context) {
        var factory = new BrowserFactory(null, null);
        withStream(vertx, factory, (handler, response, serverResponse) -> factory.requested.future().compose(v -> {
            int live = handler.getActiveConnectionCount();
            Promise<Throwable> disconnect = Promise.promise();
            response.exceptionHandler(disconnect::tryComplete);
            return response.request().connection().close()
                .compose(closed -> disconnect.future())
                .compose(error -> {
                    assertInstanceOf(HttpClosedException.class, error);
                    return awaitDisconnect(vertx, serverResponse);
                })
                .compose(disconnected -> {
                    factory.allowAcquisition.complete();
                    return factory.released.future();
                })
                .map(released -> {
                    assertEquals(1, live);
                    assertEquals(1, factory.acquisitions.getAcquire());
                    assertEquals(0, factory.tails.getAcquire());
                    assertEquals(1, factory.closes.getAcquire());
                    return (Void) null;
                });
        })).onSuccess(v -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> awaitDisconnect(Vertx vertx, HttpServerResponse response) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        return AsyncLoop.repeatWhile(() -> {
            if (response.closed()) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) {
                return Future.failedFuture(new AssertionError("Server did not observe the disconnect"));
            }
            return vertx.timer(20).map(true);
        });
    }

    private static JsonObject data(String frame, String event) {
        String prefix = "event: " + event + "\ndata: ";
        assertTrue(frame.startsWith(prefix), frame);
        JsonObject data = new JsonObject(frame.substring(prefix.length()));
        assertEquals(event, data.getString("type"));
        return data;
    }

    @FunctionalInterface
    private interface Check {
        Future<Void> run(ServerSentEventsHandler handler, HttpClientResponse response, HttpServerResponse serverResponse);
    }

    private Future<Void> withStream(Vertx vertx, BrowserFactory factory, Check check) {
        var setup = new DatabaseSetupResult("setup", Map.of("orders", factory), Map.of(), DatabaseSetupStatus.ACTIVE);
        var service = ControllableSetupService.defaults().withGetSetupResult(id -> Future.succeededFuture(setup));
        ServerSentEventsHandler handler = new ServerSentEventsHandler(vertx, service);
        Promise<HttpServerResponse> accepted = Promise.promise();
        Router router = Router.router(vertx);
        router.get("/api/v1/queues/:setupId/:queueName/messages/stream").handler(ctx -> {
            accepted.complete(ctx.response());
            handler.handleQueueMessageStream(ctx);
        });
        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient client = vertx.createHttpClient();
        return Future.succeededFuture()
            .compose(v -> server.listen(0))
            .compose(listening -> client.request(HttpMethod.GET, listening.actualPort(), "localhost",
                    "/api/v1/queues/setup/orders/messages/stream"))
            .compose(HttpClientRequest::send)
            .compose(response -> {
                assertEquals(200, response.statusCode());
                assertEquals("text/event-stream", response.getHeader("Content-Type"));
                return accepted.future().compose(peer -> check.run(handler, response, peer));
            })
            .timeout(3, TimeUnit.SECONDS)
            .transform(TestCleanup.cleanup(client::close, () -> {
                // Unblock a pending acquisition even if the disconnect check failed.
                factory.allowAcquisition.tryComplete();
                return Future.succeededFuture();
            }, handler::close, server::close));
    }

    private static final class BrowserFactory implements QueueFactory {
        private final Failure acquisitionFailure;
        private final Failure tailFailure;
        private final AtomicInteger acquisitions = new AtomicInteger();
        private final AtomicInteger tails = new AtomicInteger();
        private final AtomicInteger closes = new AtomicInteger();
        private final Promise<Void> requested = Promise.promise();
        private final Promise<Void> allowAcquisition = Promise.promise();
        private final Promise<Void> released = Promise.promise();

        BrowserFactory(Failure acquisitionFailure, Failure tailFailure) {
            this.acquisitionFailure = acquisitionFailure;
            this.tailFailure = tailFailure;
        }

        @Override public <T> Future<QueueBrowser<T>> createBrowser(String topic, Class<T> type) {
            acquisitions.incrementAndGet();
            requested.tryComplete();
            if (acquisitionFailure != null) return acquisitionFailure.result();
            QueueBrowser<T> browser = new QueueBrowser<>() {
                @Override public String getTopic() { return topic; }
                @Override public Future<List<Message<T>>> browse(int limit, int offset) {
                    throw new AssertionError("A stream uses tail");
                }
                @Override public Future<Void> tail(MessageHandler<T> onMessage) {
                    tails.incrementAndGet();
                    return tailFailure == null ? Future.succeededFuture() : tailFailure.result();
                }
                @Override public void close() {
                    closes.incrementAndGet();
                    released.tryComplete();
                }
            };
            return tailFailure == null ? allowAcquisition.future().map(browser) : Future.succeededFuture(browser);
        }

        @Override public String getImplementationType() { return "native"; }
        @Override public Future<Boolean> isHealthy() { return Future.succeededFuture(true); }
        @Override public Future<Void> close() { return Future.succeededFuture(); }
        @Override public <T> MessageProducer<T> createProducer(String topic, Class<T> type) { throw new AssertionError(); }
        @Override public <T> MessageConsumer<T> createConsumer(String topic, Class<T> type) { throw new AssertionError(); }
        @Override public <T> ConsumerGroup<T> createConsumerGroup(String group, String topic, Class<T> type) {
            throw new AssertionError();
        }
    }
}
