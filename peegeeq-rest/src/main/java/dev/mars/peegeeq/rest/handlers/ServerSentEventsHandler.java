package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.api.lifecycle.CloseSteps;
import dev.mars.peegeeq.api.messaging.QueueBrowser;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.api.setup.DatabaseSetupStatus;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-Sent Events (SSE) handler.
 *
 * <p>Serves the non-destructive queue-list update stream
 * ({@code GET /api/v1/sse/queues/{setupId}}): pushes a {@code queue-changed} event whenever a
 * queue is created, updated, or deleted in a setup. The frontend reacts by calling refetch();
 * it does not consume any messages.
 *
 * <p><b>Removed 2026-06-17 (data-loss hazard):</b> the consuming message stream
 * {@code GET /api/v1/queues/{setupId}/{queueName}/stream}. It created a real consumer and
 * subscribed, so it <i>drained</i> messages off the queue — observing a queue must never consume.
 * A non-destructive observe stream (LISTEN/NOTIFY + browser tail → plain {@code SELECT} → push)
 * is the replacement; consumption stays with the real consumer APIs.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-19
 */
public class ServerSentEventsHandler {

    private static final Logger logger = LoggerFactory.getLogger(ServerSentEventsHandler.class);

    private final Vertx vertx;
    private final DatabaseSetupService setupService;
    private final AtomicLong connectionIdCounter = new AtomicLong(0);

    private final Map<String, Stream> streams = new ConcurrentHashMap<>();
    private Future<Void> shutdown;

    private synchronized Stream open(HttpServerResponse response, String id) {
        if (response.closed() || response.ended()) return null;
        if (shutdown != null) {
            reject(response, 503, "Queue streaming is shutting down");
            return null;
        }
        Stream stream = new Stream(id, response);
        streams.put(id, stream);
        response.putHeader("Content-Type", "text/event-stream")
                .putHeader("Cache-Control", "no-cache")
                .putHeader("Connection", "keep-alive")
                .setChunked(true);
        response.closeHandler(v -> stream.release());
        response.exceptionHandler(error -> {
            logger.warn("Queue stream {} disconnected", id, error);
            stream.release();
        });
        return stream;
    }

    /** The registry owns each response until its cleanup completes. */
    private final class Stream {
        private final String id;
        private final HttpServerResponse response;
        private long timer = -1;
        private MessageConsumer<JsonObject> listener;
        private QueueBrowser<Object> browser;
        private volatile Future<Void> closing;

        private Stream(String id, HttpServerResponse response) {
            this.id = id;
            this.response = response;
        }

        private boolean active() {
            return closing == null && !response.closed() && !response.ended();
        }

        private synchronized void periodic(long interval, Runnable action) {
            if (!active()) return;
            timer = vertx.setPeriodic(interval, ignored -> {
                if (active()) action.run();
                else release();
            });
        }

        private void heartbeat() {
            periodic(30000L, () -> send("heartbeat", new JsonObject()
                    .put("type", "heartbeat")
                    .put("connectionId", id)
                    .put("timestamp", System.currentTimeMillis())));
        }

        private synchronized Future<Void> listen(String address) {
            if (!active()) return Future.failedFuture("Queue stream is closed");
            listener = vertx.eventBus().consumer(address, message -> {
                if (active()) send("queue-changed", message.body());
            });
            return Objects.requireNonNull(listener.completion(), "Queue listener returned no completion future");
        }

        private synchronized boolean attach(QueueBrowser<Object> acquired) {
            if (!active()) return false;
            browser = acquired;
            return true;
        }

        private Future<Void> write(String type, JsonObject data) {
            return Future.<Void>succeededFuture().compose(ignored -> {
                if (!active()) return Future.failedFuture("Queue stream is closed");
                return Objects.requireNonNull(response.write("event: " + type + "\ndata: " + data.encode() + "\n\n"),
                        "Queue stream write returned no future");
            });
        }

        private void send(String type, JsonObject data) {
            write(type, data).onFailure(this::writeFailed);
        }

        private void writeFailed(Throwable error) {
            logger.warn("Could not write to queue stream {}", id, error);
            release();
        }

        private void endWithError(JsonObject data) {
            write("error", data)
                    .onSuccess(ignored -> release())
                    .onFailure(this::writeFailed);
        }

        private void release() {
            close().onFailure(error -> logger.warn("Queue stream {} cleanup failed", id, error));
        }

        private synchronized Future<Void> close() {
            if (closing != null) return closing;
            Promise<Void> finished = Promise.promise();
            closing = finished.future();
            CloseSteps steps = CloseSteps.after(Future.succeededFuture(), logger);
            if (timer != -1) {
                steps.then("queue stream timer", () -> {
                    vertx.cancelTimer(timer);
                    return Future.succeededFuture();
                });
            }
            if (listener != null) steps.then("queue update listener", listener::unregister);
            if (browser != null) {
                steps.then("queue stream browser", () -> {
                    browser.close();
                    return Future.succeededFuture();
                });
            }
            steps.then("queue stream response", () -> response.closed() || response.ended()
                    ? Future.succeededFuture() : response.end())
                .result().onComplete(outcome -> {
                    streams.remove(id, this);
                    finished.handle(outcome);
                });
            return closing;
        }
    }

    private static String reason(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private static void reject(HttpServerResponse response, int status, String error) {
        if (response.closed() || response.ended()) return;
        response.setStatusCode(status)
                .putHeader("content-type", "application/json")
                .end(new JsonObject().put("error", error).encode())
                .onFailure(failure -> logger.warn("Queue stream rejection failed", failure));
    }

    public ServerSentEventsHandler(Vertx vertx, DatabaseSetupService setupService) {
        this.vertx = vertx;
        this.setupService = setupService;
    }

    /**
     * Handles SSE connections for a NON-DESTRUCTIVE live message stream.
     * SSE URL: GET /api/v1/queues/{setupId}/{queueName}/messages/stream
     *
     * <p>Backed by {@code QueueBrowser.tail(...)} — it <strong>observes</strong> new messages and
     * pushes them, but never consumes (no {@code subscribe}, no ack, no delete). Observed messages
     * remain in the queue and are still delivered to the application's real consumers. The tail is
     * torn down ({@code browser.close()}) when the client disconnects.
     *
     * <p><b>Message frame fields, and their two different clocks (telemetry G6, Phase T.3):</b>
     * <ul>
     *   <li>{@code enqueuedAt} — when the message was ENQUEUED (its {@code created_at}). This is
     *       the one to measure end-to-end latency against, and to verify delay/FIFO ordering.
     *       Absent if unknown; never zeroed.</li>
     *   <li>{@code headers} — the message's own headers, carrying any client correlation or
     *       send-time header (e.g. {@code x-send-ts}) needed to join client and server timings.
     *       Absent when the message has none.</li>
     *   <li>{@code timestamp} — the moment THIS FRAME WAS WRITTEN by the server. It is emit time,
     *       not enqueue time. It predates T.3 and is kept so existing consumers keep working, but
     *       a latency computed from it measures only how long the server took to emit the frame —
     *       a small, plausible-looking number that means almost nothing. Use {@code enqueuedAt}.</li>
     * </ul>
     */
    public void handleQueueMessageStream(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");
        String connectionId = "msg-stream-" + connectionIdCounter.incrementAndGet();

        HttpServerResponse response = ctx.response();
        Stream stream = open(response, connectionId);
        if (stream == null) return;
        response.putHeader("Access-Control-Allow-Origin", "*")
                .putHeader("Access-Control-Allow-Headers", "Cache-Control");
        AtomicLong observed = new AtomicLong();
        stream.heartbeat();
        stream.write("connected", new JsonObject()
                .put("type", "connected")
                .put("connectionId", connectionId)
                .put("setupId", setupId)
                .put("queueName", queueName)
                .put("timestamp", System.currentTimeMillis()))
                .onFailure(stream::writeFailed)
                .compose(v -> Objects.requireNonNull(setupService.getSetupResult(setupId),
                        "Setup lookup returned no future"))
                .compose(setupResult -> {
                    if (!stream.active()) return Future.<QueueBrowser<Object>>failedFuture("Queue stream is closed");
                    Objects.requireNonNull(setupResult, "Setup result is missing");
                    if (setupResult.getStatus() != DatabaseSetupStatus.ACTIVE) {
                        return Future.<QueueBrowser<Object>>failedFuture(
                                new IllegalStateException("Setup '" + setupId + "' is not active"));
                    }
                    QueueFactory factory = setupResult.getQueueFactories().get(queueName);
                    if (factory == null) {
                        return Future.<QueueBrowser<Object>>failedFuture(
                                new IllegalArgumentException("Queue '" + queueName + "' not found in setup '" + setupId + "'"));
                    }
                    return Objects.requireNonNull(factory.createBrowser(queueName, Object.class),
                            "Queue browser acquisition returned no future");
                })
                .compose(browser -> {
                    Objects.requireNonNull(browser, "Queue browser is missing");
                    if (!stream.attach(browser)) {
                        browser.close();
                        return Future.<Void>succeededFuture();
                    }
                    return Objects.requireNonNull(browser.tail(message -> {
                        long n = observed.incrementAndGet();
                        logger.info("SSE message stream {}: pushing message #{} (id={}) to client",
                                connectionId, n, message.getId());
                        JsonObject frame = new JsonObject()
                                .put("type", "message")
                                .put("connectionId", connectionId)
                                .put("messageId", message.getId())
                                .put("payload", message.getPayload())
                                // EMIT time — the moment this frame was written. Kept for
                                // compatibility; it is NOT the enqueue time. See enqueuedAt.
                                .put("timestamp", System.currentTimeMillis());

                        // Telemetry G6: the ENQUEUE timestamp, so a consumer can compute true
                        // end-to-end latency and verify delay/FIFO ordering. Absent rather than
                        // zeroed when unknown — a fabricated instant would be worse than none.
                        if (message.getCreatedAt() != null) {
                            frame.put("enqueuedAt", message.getCreatedAt().toString());
                        }
                        // Telemetry G6: the message's own headers, which carry any client
                        // correlation/send-time header (e.g. x-send-ts) for the latency join.
                        if (message.getHeaders() != null && !message.getHeaders().isEmpty()) {
                            JsonObject headers = new JsonObject();
                            message.getHeaders().forEach(headers::put);
                            frame.put("headers", headers);
                        }

                        return stream.write("message", frame).onFailure(stream::writeFailed);
                    }), "Queue browser tail returned no future");
                })
                .onSuccess(v -> {
                    if (!stream.active()) return;
                    // The browser has established its watermark. Publishers can send messages now.
                    stream.send("subscribed", new JsonObject()
                            .put("type", "subscribed")
                            .put("connectionId", connectionId)
                            .put("queueName", queueName)
                            .put("timestamp", System.currentTimeMillis()));
                })
                .onFailure(err -> {
                    if (!stream.active()) {
                        logger.warn("Queue stream {} closed during startup", connectionId, err);
                        stream.release();
                        return;
                    }
                    logger.error("SSE message stream {} failed for queue '{}': {}",
                            connectionId, queueName, reason(err));
                    stream.endWithError(new JsonObject()
                            .put("type", "error")
                            .put("connectionId", connectionId)
                            .put("error", reason(err))
                            .put("timestamp", System.currentTimeMillis()));
                });
    }

    /**
     * Handles SSE connections for real-time queue list updates.
     * SSE URL: GET /api/v1/sse/queues/{setupId}
     *
     * <p>Pushes a {@code queue-changed} event whenever a queue is created, updated, or deleted in
     * the given setup. The frontend reacts by calling refetch() — it does not use the event payload
     * directly. This stream is purely observational: it reads nothing off the queue and consumes
     * no messages.
     */
    public void handleQueueUpdates(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String connectionId = "queue-updates-" + connectionIdCounter.incrementAndGet();

        HttpServerResponse response = ctx.response();
        Stream stream = open(response, connectionId);
        if (stream == null) return;
        response.putHeader("Access-Control-Allow-Origin", "*")
                .putHeader("Access-Control-Allow-Headers", "Cache-Control");

        String address = ManagementApiHandler.QUEUES_CHANGED_ADDRESS_PREFIX + setupId;
        Future.succeededFuture()
                .compose(v -> stream.listen(address))
                .compose(v -> stream.write("connected", new JsonObject()
                        .put("type", "connected")
                        .put("connectionId", connectionId)
                        .put("setupId", setupId)
                        .put("timestamp", System.currentTimeMillis())))
                .onSuccess(v -> stream.heartbeat())
                .onFailure(error -> {
                    logger.warn("Could not start queue updates {}", connectionId, error);
                    stream.release();
                });
    }

    // ── Fast per-queue stats stream (telemetry G4 — metrics-stack remediation step 6) ────────
    //
    // §5 of the telemetry requirements wants ≥ 1 Hz per-queue figures for G.1b's breaking-point
    // attribution. /sse/metrics cannot honestly provide that: it aggregates every setup behind
    // a 5 s system-stats cache. This stream is the decided alternative — per-QUEUE, built on
    // the same typed core seam as GET .../stats (QueueFactory.getStats → QueueStats →
    // QueueHandler.queueStatsJson), so the frame shape is identical to /stats by construction.
    // The collector holds no metric state: every tick is a fresh idempotent read of
    // core-produced numbers, and rate/delta derivation stays with the consumer (§4A).

    /** Interval clamp: ≥ 1 Hz is the requirement; 200 ms is the floor so a typo cannot turn a stats stream into load. */
    private static final long STATS_STREAM_MIN_INTERVAL_MS = 200L;
    private static final long STATS_STREAM_MAX_INTERVAL_MS = 10_000L;
    private static final long STATS_STREAM_DEFAULT_INTERVAL_MS = 1_000L;

    /**
     * SSE URL: GET /api/v1/queues/{setupId}/{queueName}/stats/stream?intervalMs=1000
     *
     * <p>Emits a {@code stats} event per tick carrying exactly the GET .../stats payload.
     * Non-destructive: getStats is a read. A tick that FAILS ends the stream with an
     * {@code error} event carrying the reason — a stream that silently stopped sampling would
     * read as a healthy queue with frozen numbers.
     */
    public void handleQueueStatsStream(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");

        if (!dev.mars.peegeeq.api.messaging.TopicNameValidator.isValid(queueName)) {
            reject(ctx.response(), 400, "Invalid queue name");
            return;
        }

        long intervalMs;
        try {
            intervalMs = parseIntervalMs(ctx.request().getParam("intervalMs"));
        } catch (IllegalArgumentException invalid) {
            logger.debug("Rejected queue stats interval", invalid);
            reject(ctx.response(), 400, reason(invalid));
            return;
        }

        Future.succeededFuture()
                .compose(v -> Objects.requireNonNull(setupService.getSetupResult(setupId),
                        "Setup lookup returned no future"))
                .map(setupResult -> {
                    Objects.requireNonNull(setupResult, "Setup result is missing");
                    if (setupResult.getStatus() != DatabaseSetupStatus.ACTIVE) {
                        throw new IllegalStateException("Setup not found or not active: " + setupId);
                    }
                    QueueFactory factory = setupResult.getQueueFactories().get(queueName);
                    if (factory == null) throw new IllegalStateException("Queue not found: " + queueName);
                    return factory;
                })
                .onSuccess(factory -> startQueueStatsStream(ctx, setupId, queueName, factory, intervalMs))
                .onFailure(err -> reject(ctx.response(), 404, reason(err)));
    }

    private void startQueueStatsStream(RoutingContext ctx, String setupId, String queueName,
            QueueFactory factory, long intervalMs) {
        String connectionId = "stats-stream-" + connectionIdCounter.incrementAndGet();
        Stream stream = open(ctx.response(), connectionId);
        if (stream == null) return;

        // Hold the guard through the write. A slow sample or socket must not accumulate reads.
        AtomicBoolean tickRunning = new AtomicBoolean();
        Runnable tick = () -> {
            if (!stream.active() || !tickRunning.compareAndSet(false, true)) return;
            Future.succeededFuture()
                    .compose(v -> Objects.requireNonNull(factory.isHealthy(), "Queue health check returned no future"))
                    .compose(healthy -> {
                        if (!stream.active()) return Future.<JsonObject>failedFuture("Queue stream is closed");
                        Objects.requireNonNull(healthy, "Queue health is missing");
                        return Objects.requireNonNull(factory.getStats(queueName), "Queue stats returned no future")
                                .map(stats -> QueueHandler.queueStatsJson(
                                        setupId, queueName, factory.getImplementationType(), healthy,
                                        Objects.requireNonNull(stats, "Queue stats are missing")));
                    })
                    .onSuccess(json -> {
                        if (!stream.active()) return;
                        stream.write("stats", json)
                                .onSuccess(v -> tickRunning.set(false))
                                .onFailure(stream::writeFailed);
                    })
                    .onFailure(err -> {
                        logger.warn("Queue stats stream {} ending after failed read for {}/{}: {}",
                                connectionId, setupId, queueName, reason(err));
                        if (!stream.active()) return;
                        stream.endWithError(new JsonObject()
                                .put("error", "Stats read failed: " + reason(err))
                                .put("timestamp", System.currentTimeMillis()));
                    });
        };

        stream.write("connected", new JsonObject()
                .put("connectionId", connectionId)
                .put("setupId", setupId)
                .put("queueName", queueName)
                .put("intervalMs", intervalMs)
                .put("timestamp", System.currentTimeMillis()))
                .onSuccess(v -> {
                    // The first sample can fail immediately. Its cleanup must own the timer already.
                    stream.periodic(intervalMs, tick);
                    tick.run();
                })
                .onFailure(stream::writeFailed);
    }

    /**
     * An absent interval gives the default; an integer is clamped to the allowed range.
     *
     * @throws IllegalArgumentException if the value is not an integer: it is refused, never
     *                                  replaced by the default
     */
    private static long parseIntervalMs(String param) {
        if (param == null) {
            return STATS_STREAM_DEFAULT_INTERVAL_MS;
        }
        try {
            long requested = Long.parseLong(param);
            return Math.max(STATS_STREAM_MIN_INTERVAL_MS,
                    Math.min(STATS_STREAM_MAX_INTERVAL_MS, requested));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Query parameter 'intervalMs' must be an integer: '" + param + "'", e);
        }
    }

    public int getActiveConnectionCount() {
        return (int) streams.values().stream().filter(Stream::active).count();
    }

    public JsonObject getConnectionInfo() {
        return new JsonObject()
                .put("activeConnections", getActiveConnectionCount())
                .put("timestamp", System.currentTimeMillis());
    }

    /** Stop accepting streams and finish every listener and response before setup shutdown. */
    public synchronized Future<Void> close() {
        if (shutdown != null) return shutdown;
        Promise<Void> finished = Promise.promise();
        shutdown = finished.future();
        CloseSteps steps = CloseSteps.after(Future.succeededFuture(), logger);
        for (Stream stream : List.copyOf(streams.values())) {
            // Start every cleanup immediately so a slow socket cannot delay another stream's timer cancellation.
            Future<Void> pending = stream.close();
            steps.then("queue stream " + stream.id, () -> pending);
        }
        steps.result().onComplete(finished);
        return shutdown;
    }
}
