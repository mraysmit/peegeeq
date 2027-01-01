package dev.mars.peegeeq.rest.handlers;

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

import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.api.setup.DatabaseSetupStatus;
import dev.mars.peegeeq.rest.config.RestServerConfig;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClosedException;
import io.vertx.core.json.DecodeException;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.Counter;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Handles real-time system monitoring via WebSocket and SSE endpoints.
 * 
 * <p>
 * <strong>Hexagonal Architecture Compliance:</strong>
 * - Only depends on peegeeq-api interfaces (DatabaseSetupService, QueueFactory)
 * - Does NOT depend on ManagementApiHandler (sibling REST handler)
 * - Follows same data access patterns as other REST handlers
 * - All business logic resides in service layer (peegeeq-runtime)
 * 
 * <p>
 * <strong>Design Pattern:</strong> Per-connection streaming with jitter
 * - Each WebSocket/SSE connection gets its own timer
 * - Random jitter prevents synchronized load spikes
 * - Individual cleanup on disconnect (no resource leaks)
 * 
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-12-30
 * @version 1.0
 */
public class SystemMonitoringHandler {

    private static final Logger log = LoggerFactory.getLogger(SystemMonitoringHandler.class);

    // Dependencies (ONLY from peegeeq-api and peegeeq-runtime)
    private final DatabaseSetupService setupService;
    private final Vertx vertx;
    private final RestServerConfig.MonitoringConfig config;
    private final MeterRegistry meterRegistry;
    private final Random random;

    // Connection tracking
    private final Map<String, WebSocketConnection> wsConnections = new ConcurrentHashMap<>();
    private final Map<String, SSEConnection> sseConnections = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> connectionsByIp = new ConcurrentHashMap<>();
    private final AtomicInteger totalConnections = new AtomicInteger(0);
    private final AtomicLong connectionIdCounter = new AtomicLong(0);

    /** Shared consumer that fans management events out to every monitoring WebSocket; unregistered in {@link #close()}. */
    private io.vertx.core.eventbus.MessageConsumer<JsonObject> managementEventConsumer;

    // Collections can outlive their initiating sockets.
    private final Set<Future<Void>> collections = ConcurrentHashMap.newKeySet();
    private Future<Void> shutdown;

    // Metrics caching
    private final AtomicReference<CachedMetrics> cachedMetrics = new AtomicReference<>();

    // The handler-level prevTotalMessages/prevMessagesTimestampMs delta state that lived here
    // was DELETED by the metrics-stack remediation (2026-08-09): every streaming path
    // overwrote its output via withPerConnectionRate before any client saw it, so it was dead
    // state whose only effect was collection-cadence noise inside the cache. The per-CONNECTION
    // baselines below are a different thing and stay: they are the §4A consumer-side
    // baseline-and-delta, held for one client session — pinned by the §8.2 regression test.

    // The REST-local event-loop lag sampler that lived here (2026-08-08) was removed by the
    // metrics-stack remediation (2026-08-09): it sampled the REST server's OWN loop — never the
    // per-setup manager loops that carry queue work — and it made metric production depend on
    // the collector. The measurement now lives in PeeGeeQManager; this handler only reads
    // setupService.getSaturationSnapshotForSetup(setupId) at collection time.

    /**
     * Cached metrics with TTL to reduce GC pressure
     */
    private class CachedMetrics {
        final JsonObject json;
        final long timestamp;

        CachedMetrics(JsonObject json, long timestamp) {
            this.json = json;
            this.timestamp = timestamp;
        }

        boolean isExpired(long now, long cacheTtlMs) {
            return (now - timestamp) > cacheTtlMs;
        }
    }

    /**
     * Constructor with explicit configuration injection.
     * 
     * @param setupService DatabaseSetupService for accessing metrics
     * @param vertx        Vert.x instance for timers
     * @param config       Monitoring configuration (injected, not loaded from
     *                     env/sys)
     */
    public SystemMonitoringHandler(
            DatabaseSetupService setupService,
            Vertx vertx,
            RestServerConfig.MonitoringConfig config,
            MeterRegistry meterRegistry) {
        this.setupService = setupService;
        this.vertx = vertx;
        this.config = config;
        this.meterRegistry = meterRegistry;
        this.random = new Random();

        // Register tagged gauges for connections
        Gauge.builder("peegeeq.monitoring.connections", wsConnections, Map::size)
                .tag("type", "ws")
                .description("Active WebSocket monitoring connections")
                .register(this.meterRegistry);

        Gauge.builder("peegeeq.monitoring.connections", sseConnections, Map::size)
                .tag("type", "sse")
                .description("Active SSE monitoring connections")
                .register(this.meterRegistry);

        Gauge.builder("peegeeq.monitoring.connections.total", totalConnections, AtomicInteger::get)
                .description("Total active monitoring connections (WS + SSE)")
                .register(this.meterRegistry);

        // Fan management lifecycle events (published by ManagementApiHandler) out to every
        // connected monitoring WebSocket as a "management_event" frame for the notification
        // bell. Transient broadcast — nothing is stored.
        this.managementEventConsumer = vertx.eventBus().consumer(
                ManagementApiHandler.MANAGEMENT_EVENTS_ADDRESS, msg -> broadcastManagementEvent(msg.body()));
    }

    /**
     * Backward-compatible constructor using default configuration
     */
    /**
     * Backward-compatible constructor using default configuration and simple
     * registry
     */
    public SystemMonitoringHandler(DatabaseSetupService setupService, Vertx vertx) {
        this(setupService, vertx, RestServerConfig.MonitoringConfig.defaults(),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    /** Start shutdown for callers that do not own the setup service. */
    public void close() {
        closeAsync().onFailure(error -> log.error("Monitoring shutdown failed", error));
    }

    /** Stop new requests and wait for pending database reads before the setup service closes. */
    public synchronized Future<Void> closeAsync() {
        if (shutdown != null) return shutdown;
        Promise<Void> finished = Promise.promise();
        shutdown = finished.future();
        log.info("Closing SystemMonitoringHandler: {} WS, {} SSE connections",
                wsConnections.size(), sseConnections.size());

        var pending = new ArrayList<Future<?>>(collections);
        if (managementEventConsumer != null) {
            var consumer = managementEventConsumer;
            pending.add(Future.succeededFuture().compose(v -> Objects.requireNonNull(
                    consumer.unregister(), "Missing unregister future")));
            managementEventConsumer = null;
        }
        for (WebSocketConnection conn : new ArrayList<>(wsConnections.values())) {
            cleanupWebSocketConnection(conn.connectionId, conn.clientIp);
            if (!conn.webSocket.isClosed()) {
                pending.add(Future.succeededFuture().compose(v -> Objects.requireNonNull(
                        conn.webSocket.close((short) 1001, "Server shutting down"), "Missing WebSocket close future")));
            }
        }
        for (SSEConnection conn : new ArrayList<>(sseConnections.values())) {
            cleanupSSEConnection(conn.connectionId, conn.clientIp);
            if (!conn.response.ended() && !conn.response.closed()) {
                pending.add(Future.succeededFuture().compose(v -> Objects.requireNonNull(
                        conn.response.end(), "Missing monitoring response end future")));
            }
        }
        Future.join(pending).<Void>mapEmpty()
                .onSuccess(v -> log.info("SystemMonitoringHandler closed successfully"))
                .onComplete(finished);
        return shutdown;
    }

    /**
     * Forwards a management lifecycle event to every connected monitoring WebSocket as a
     * {@code {"type":"management_event","data":{action,resource,timestamp}}} frame. The frame
     * mirrors the client-side notification feed (the Overview listener forwards
     * {@code data.action}/{@code data.resource} straight to the bell). Transient — no storage.
     */
    private void broadcastManagementEvent(JsonObject event) {
        if (event == null || wsConnections.isEmpty()) {
            return;
        }
        String frame = new JsonObject()
                .put("type", "management_event")
                .put("data", event)
                .encode();
        wsConnections.values().forEach(conn -> {
            try {
                if (!conn.webSocket.isClosed()) {
                    conn.webSocket.writeTextMessage(frame)
                            .onFailure(SystemMonitoringHandler::reportStreamFailure);
                }
            } catch (Exception e) {
                log.debug("Failed to forward management_event to {}: {}", conn.connectionId, e.getMessage());
            }
        });
    }

    /**
     * Handle WebSocket monitoring connection at /ws/monitoring
     */
    public synchronized void handleWebSocketMonitoring(ServerWebSocket ws) {
        if (shutdown != null) {
            ws.close((short) 1001, "Server shutting down").onFailure(SystemMonitoringHandler::reportStreamFailure);
            return;
        }
        String clientIp = getClientIp(ws.remoteAddress().toString());

        // Check global connection limit
        if (totalConnections.getAcquire() >= config.maxConnections()) {
            log.warn("Rejecting WebSocket connection from {}: max connections reached", clientIp);
            ws.close()
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
            return;
        }

        // Check per-IP connection limit
        AtomicInteger ipConnections = connectionsByIp.computeIfAbsent(clientIp, k -> new AtomicInteger(0));
        if (ipConnections.getAcquire() >= config.maxConnectionsPerIp()) {
            log.warn("Rejecting WebSocket connection from {}: per-IP limit reached", clientIp);
            ws.close()
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
            return;
        }

        // Accept connection
        String connectionId = generateConnectionId();
        WebSocketConnection connection = new WebSocketConnection(connectionId, ws, clientIp);

        log.info("WebSocket monitoring connected: {} from {}", connectionId, clientIp);

        // Track connection
        wsConnections.put(connectionId, connection);
        totalConnections.incrementAndGet();
        ipConnections.incrementAndGet();

        // Send welcome message
        JsonObject welcome = new JsonObject()
                .put("type", "welcome")
                .put("connectionId", connectionId)
                .put("timestamp", System.currentTimeMillis())
                .put("message", "Connected to PeeGeeQ system monitoring");
        ws.writeTextMessage(welcome.encode())
                .onFailure(SystemMonitoringHandler::reportStreamFailure);

        // Send initial stats update immediately (off event loop).
        // This MUST be a fresh collection, not a cached one: the per-connection rate
        // baseline is seeded here. A stale cache (TTL can exceed the streaming interval)
        // would seed an out-of-date totalPendingMessages, making the next tick report a spurious
        // delta. Forcing a fresh collect also primes the shared cache so subsequent ticks
        // observe a consistent baseline.
        sendInitialMetricsToWebSocket(connection);

        // Start per-connection streaming. Jitter is a ONE-OFF PHASE offset (initial delay),
        // never an addition to the period: the T.5 probe measured the old period-added form
        // slowing every connection to 0.52 Hz when 1 Hz was requested (metrics-stack
        // remediation step 6, 2026-08-09). Spreading connections across the interval is the
        // initial delay's job; the period stays exactly what the client asked for.
        long jitter = config.jitterMs() > 0 ? random.nextInt((int) config.jitterMs()) : 0;
        long intervalMs = connection.updateInterval * 1000L;

        long timerId = vertx.setPeriodic(Math.max(1L, jitter), intervalMs, id -> {
            sendMetricsToWebSocket(connection);
        });

        connection.timerId = timerId;

        // Handle incoming messages (ping, configure, refresh)
        ws.textMessageHandler(text -> {
            try {
                JsonObject command = new JsonObject(text);
                handleWebSocketCommand(connection, command);
                connection.lastActivity = System.currentTimeMillis();
            } catch (DecodeException e) {
                // Malformed client input is a client error, not a server fault. Reply with a
                // structured error and keep the stream open; log at DEBUG without a stack trace.
                log.debug("Ignoring malformed WebSocket command from {}: {}", connectionId, e.getMessage());
                ws.writeTextMessage(new JsonObject()
                        .put("type", "error")
                        .put("message", "Invalid command format")
                        .encode())
                        .onFailure(SystemMonitoringHandler::reportStreamFailure);
            } catch (Exception e) {
                // Unexpected server-side fault while dispatching a well-formed command — keep this loud.
                log.error("Error handling WebSocket command from {}", connectionId, e);
                ws.writeTextMessage(new JsonObject()
                        .put("type", "error")
                        .put("message", "Invalid command format")
                        .encode())
                        .onFailure(SystemMonitoringHandler::reportStreamFailure);
            }
        });

        // Handle disconnect
        ws.closeHandler(v -> {
            log.info("WebSocket monitoring disconnected: {}", connectionId);
            cleanupWebSocketConnection(connectionId, clientIp);
        });

        ws.exceptionHandler(err -> {
            if (isClientDisconnect(err)) {
                // A client dropping the connection (clean close or TCP RST) is expected for a
                // long-lived monitoring stream — not a server error. Log quietly, clean up.
                log.debug("WebSocket client disconnected: {}", connectionId);
            } else {
                log.error("WebSocket error for {}", connectionId, err);
            }
            cleanupWebSocketConnection(connectionId, clientIp);
        });

        // Idle timeout check
        long idleCheckerId = vertx.setPeriodic(60000, id -> {
            long now = System.currentTimeMillis();
            if ((now - connection.lastActivity) > config.idleTimeoutMs()) {
                log.info("Closing idle WebSocket connection: {}", connectionId);
                ws.close()
                        .onFailure(SystemMonitoringHandler::reportStreamFailure);
            }
        });

        connection.idleCheckerId = idleCheckerId;
    }

    /**
     * Handle SSE monitoring connection at /sse/metrics
     */
    public synchronized void handleSSEMetrics(RoutingContext ctx) {
        if (shutdown != null) {
            ctx.response().setStatusCode(503).end("Server shutting down")
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
            return;
        }
        HttpServerRequest request = ctx.request();
        HttpServerResponse response = ctx.response();
        String clientIp = getClientIp(request.remoteAddress().toString());

        // Check global connection limit
        if (totalConnections.getAcquire() >= config.maxConnections()) {
            log.warn("Rejecting SSE connection from {}: max connections reached", clientIp);
            ctx.response().setStatusCode(503).end("Max connections reached")
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
            return;
        }

        // Check per-IP connection limit
        AtomicInteger ipConnections = connectionsByIp.computeIfAbsent(clientIp, k -> new AtomicInteger(0));
        if (ipConnections.getAcquire() >= config.maxConnectionsPerIp()) {
            log.warn("Rejecting SSE connection from {}: per-IP limit reached", clientIp);
            ctx.response().setStatusCode(429).end("Per-IP connection limit reached")
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
            return;
        }

        // Parse query parameters. A value that is not an integer is refused, never replaced by
        // the default.
        int interval;
        int heartbeat;
        try {
            interval = parseInterval(request.getParam("interval"));
            heartbeat = parseHeartbeat(request.getParam("heartbeat"));
        } catch (IllegalArgumentException invalid) {
            ctx.response().setStatusCode(400).end(invalid.getMessage())
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
            return;
        }

        // Setup SSE response headers
        response.putHeader("Content-Type", "text/event-stream")
                .putHeader("Cache-Control", "no-cache")
                .putHeader("Connection", "keep-alive")
                .setChunked(true);

        // Create connection
        String connectionId = generateConnectionId();
        SSEConnection connection = new SSEConnection(connectionId, response, clientIp, interval);

        log.info("SSE monitoring connected: {} from {} (interval={}s, heartbeat={}s)",
                connectionId, clientIp, interval, heartbeat);

        // Track connection
        sseConnections.put(connectionId, connection);
        totalConnections.incrementAndGet();
        ipConnections.incrementAndGet();

        // Send connection event
        StringBuilder connEvent = new StringBuilder();
        connEvent.append("event: connected\n");
        connEvent.append("data: {\"connectionId\":\"").append(connectionId).append("\"");
        connEvent.append(",\"timestamp\":").append(System.currentTimeMillis()).append("}\n\n");
        response.write(connEvent.toString())
                .onFailure(SystemMonitoringHandler::reportStreamFailure);

        // Send initial stats update immediately (off event loop)
        sendMetricsToSse(connection, () -> cleanupSSEConnection(connectionId, clientIp));

        // Start per-connection metrics streaming — jitter as phase offset only (see the
        // WebSocket connect-path comment).
        long jitter = config.jitterMs() > 0 ? random.nextInt((int) config.jitterMs()) : 0;
        long intervalMs = interval * 1000L;

        long metricsTimerId = vertx.setPeriodic(Math.max(1L, jitter), intervalMs, id -> {
            sendMetricsToSse(connection, () -> cleanupSSEConnection(connectionId, clientIp));
        });

        connection.metricsTimerId = metricsTimerId;

        // Start heartbeat timer
        long heartbeatTimerId = vertx.setPeriodic(heartbeat * 1000L, id -> {
            try {
                connection.sendHeartbeat();
            } catch (Exception e) {
                if (isClientDisconnect(e)) {
                    log.debug("SSE client disconnected during heartbeat: {}", connectionId);
                } else {
                    log.error("Error sending SSE heartbeat to {}", connectionId, e);
                }
                cleanupSSEConnection(connectionId, clientIp);
            }
        });

        connection.heartbeatTimerId = heartbeatTimerId;

        // Handle client disconnect
        response.closeHandler(v -> {
            log.info("SSE monitoring disconnected: {}", connectionId);
            cleanupSSEConnection(connectionId, clientIp);
        });

        response.exceptionHandler(err -> {
            if (isClientDisconnect(err)) {
                log.debug("SSE client disconnected: {}", connectionId);
            } else {
                log.error("SSE error for {}", connectionId, err);
            }
            cleanupSSEConnection(connectionId, clientIp);
        });

        // Idle timeout check
        long idleCheckerId = vertx.setPeriodic(60000, id -> {
            long now = System.currentTimeMillis();
            if ((now - connection.lastActivity) > config.idleTimeoutMs()) {
                log.info("Closing idle SSE connection: {}", connectionId);
                response.end()
                        .onFailure(SystemMonitoringHandler::reportStreamFailure);
            }
        });

        connection.idleCheckerId = idleCheckerId;
    }

    /**
     * Helper methods
     */

    private Future<JsonObject> getOrUpdateCachedMetrics() {
        long now = System.currentTimeMillis();
        CachedMetrics current = cachedMetrics.getAcquire();

        if (current == null || current.isExpired(now, config.cacheTtlMs())) {
            // Start timer for metrics collection overhead
            Timer.Sample sample = Timer.start(meterRegistry);

            return collectMetricsFromServices()
                    .map(metrics -> {
                        CachedMetrics newCache = new CachedMetrics(metrics, now);
                        // Atomic update attempt - if it fails, another thread succeeded, which is fine
                        cachedMetrics.compareAndSet(current, newCache);

                        sample.stop(Timer.builder("peegeeq.monitoring.collection.duration")
                                .description("Time taken to collect and aggregate system metrics")
                                .register(meterRegistry));

                        return newCache.json;
                    })
                    .transform(ar -> {
                        if (ar.failed()) {
                            log.error("Failed to collect monitoring metrics", ar.cause());
                            Counter.builder("peegeeq.monitoring.errors")
                                    .tag("operation", "collection")
                                    .description("Total errors during monitoring operations")
                                    .register(meterRegistry)
                                    .increment();
                            return Future.succeededFuture(
                                    current != null ? current.json : collectMinimalRuntimeMetrics());
                        }
                        return Future.succeededFuture(ar.result());
                    });
        }

        return Future.succeededFuture(current.json);
    }

    private JsonObject collectMinimalRuntimeMetrics() {
        Runtime runtime = Runtime.getRuntime();
        return new JsonObject()
                .put("timestamp", System.currentTimeMillis())
                .put("uptime", ManagementFactory.getRuntimeMXBean().getUptime())
                .put("cpuCores", runtime.availableProcessors())
                .put("memoryUsed", runtime.totalMemory() - runtime.freeMemory())
                .put("memoryTotal", runtime.totalMemory())
                .put("memoryMax", runtime.maxMemory());
    }

    /**
     * Collect metrics from service layer (peegeeq-runtime services).
     * 
     * <p>
     * <strong>Architecture Note:</strong>
     * This method replicates data collection logic from ManagementApiHandler
     * but does NOT call ManagementApiHandler directly. Both handlers independently
     * access the same DatabaseSetupService facade, maintaining clean separation.
     */
    private Future<JsonObject> collectMetricsFromServices() {
        long now = System.currentTimeMillis();
        Runtime runtime = Runtime.getRuntime();
        long uptime = ManagementFactory.getRuntimeMXBean().getUptime();

        return setupService.getAllActiveSetupIds()
                .compose(activeSetupIds -> {
                    // Collect metrics from each setup sequentially to avoid overwhelming the pool
                    Future<JsonObject> accumulator = Future.succeededFuture(new JsonObject()
                            .put("totalQueues", 0)
                            .put("totalConsumerGroups", 0)
                            .put("totalEventStores", 0)
                            .put("totalPendingMessages", 0L)
                            .put("activeConsumerConnections", 0)
                            .put("activeSubscriptions", 0)
                            .put("pausedSubscriptions", 0)
                            .put("deadSubscriptions", 0)
                            .put("cancelledSubscriptions", 0)
                            .put("subscribedTopics", new JsonArray())
                            .put("activeBackfills", new JsonArray())
                            .put("dbPoolPerSetup", new JsonArray())
                            .put("saturationPerSetup", new JsonArray())
                            .put("totalSetups", activeSetupIds.size()));

                    for (String setupId : activeSetupIds) {
                        accumulator = accumulator.compose(agg -> collectSetupMetrics(setupId, agg));
                    }

                    return accumulator;
                })
                .map(agg -> {
                    int totalPending_i = agg.getInteger("totalPendingMessages", 0);
                    long totalPendingMessages = agg.getLong("totalPendingMessages", (long) totalPending_i);
                    int totalConsumerGroups = agg.getInteger("totalConsumerGroups", 0);
                    // messagesPerSecond is NOT computed here: a rate needs two samples and a
                    // session to belong to, and this method is a stateless single collection.
                    // Each streaming connection derives its own rate from its own previous
                    // frame (withPerConnectionRate) — the §4A baseline-and-delta discipline,
                    // done by the consumer's session rather than by collector-held state.
                    JsonArray topicsArray = agg.getJsonArray("subscribedTopics", new JsonArray());

                    JsonObject stats = new JsonObject()
                            .put("type", "system_stats")
                            .put("timestamp", now)
                            .put("uptime", getUptimeString(uptime))
                            .put("memoryUsed", runtime.totalMemory() - runtime.freeMemory())
                            .put("memoryTotal", runtime.totalMemory())
                            .put("memoryMax", runtime.maxMemory())
                            .put("cpuCores", runtime.availableProcessors())
                            .put("threadsActive", Thread.activeCount())
                            // Phase 11: the old composite "activeConnections" (browser sessions +
                            // subscription count) was meaningless. Emit three distinct dimensions.
                                    .put("activeSubscriptions", agg.getInteger("activeConsumerConnections", 0))
                            .put("dbPool", new JsonObject()
                                    .put("active", agg.getInteger("dbPoolActive", 0))
                                    .put("idle", agg.getInteger("dbPoolIdle", 0))
                                    .put("pending", agg.getInteger("dbPoolPending", 0))
                                    .put("total", agg.getInteger("dbPoolTotal", 0))
                                    .put("perSetup", agg.getJsonArray("dbPoolPerSetup", new JsonArray())))
                            // Renamed from "totalMessages" 2026-08-09: the value has always
                            // been the summed PENDING backlog across queues, and the old name
                            // read as a lifetime total. The name now states the quantity.
                            .put("totalPendingMessages", totalPendingMessages)
                            .put("totalQueues", agg.getInteger("totalQueues", 0))
                            .put("totalConsumerGroups", totalConsumerGroups)
                            .put("totalEventStores", agg.getInteger("totalEventStores", 0))
                            .put("totalSetups", agg.getInteger("totalSetups", 0))
                            .put("subscriptionHealth", new JsonObject()
                                    .put("active", agg.getInteger("activeSubscriptions", 0))
                                    .put("paused", agg.getInteger("pausedSubscriptions", 0))
                                    .put("dead", agg.getInteger("deadSubscriptions", 0))
                                    .put("cancelled", agg.getInteger("cancelledSubscriptions", 0))
                                    .put("total", totalConsumerGroups)
                                    .put("topics", topicsArray.size()))
                            .put("activeBackfills", agg.getJsonArray("activeBackfills", new JsonArray()));

                    // Telemetry G3 (remediation step 1): per-setup event-loop lag, PRODUCED by
                    // each setup's own manager on its own Vert.x — this collector only reads
                    // snapshots. Top-level eventLoopLagMs is the WORST window-max across setups
                    // (the single saturation headline); the per-setup array carries attribution.
                    // Both are omitted when no setup has sampled — absence, never zero.
                    JsonArray saturation = agg.getJsonArray("saturationPerSetup", new JsonArray());
                    if (!saturation.isEmpty()) {
                        stats.put("saturation", saturation);
                        Double worstLag = agg.getDouble("eventLoopLagWorstMs");
                        if (worstLag != null) {
                            stats.put("eventLoopLagMs", worstLag);
                        }
                        Double worstAcquire = agg.getDouble("poolAcquireWaitWorstMs");
                        if (worstAcquire != null) {
                            stats.put("poolAcquireWaitMs", worstAcquire);
                        }
                    }
                    return stats;
                })
                .transform(ar -> {
                    if (ar.failed()) {
                        log.error("Error collecting metrics from services", ar.cause());
                        return Future.succeededFuture(new JsonObject()
                                .put("timestamp", now)
                                .put("uptime", ManagementFactory.getRuntimeMXBean().getUptime())
                                .put("cpuCores", runtime.availableProcessors())
                                .put("memoryUsed", runtime.totalMemory() - runtime.freeMemory())
                                .put("memoryTotal", runtime.totalMemory())
                                .put("memoryMax", runtime.maxMemory())
                                .put("error", "Could not collect full metrics: " + ar.cause().getMessage()));
                    }
                    return Future.succeededFuture(ar.result());
                });
    }

    /**
     * Collect metrics for a single setup and merge into the accumulator.
     */
    private Future<JsonObject> collectSetupMetrics(String setupId, JsonObject agg) {
        return setupService.getSetupResult(setupId)
                .compose(setupResult -> {
                    if (setupResult.getStatus() != DatabaseSetupStatus.ACTIVE) {
                        return Future.succeededFuture(agg);
                    }

                    // Queues and Messages - aggregate pending messages reactively
                    Map<String, QueueFactory> queueFactories = setupResult.getQueueFactories();
                    int setupQueues = queueFactories.size();

                    // Update queue/event-store counts up front (no DB call)
                    int setupEventStores = setupResult.getEventStores().size();
                    agg.put("totalQueues", agg.getInteger("totalQueues", 0) + setupQueues);
                    agg.put("totalEventStores", agg.getInteger("totalEventStores", 0) + setupEventStores);

                    // Gather pending message counts via reactive getStats per topic
                    java.util.List<Future<Long>> statFutures = new java.util.ArrayList<>();
                    for (Map.Entry<String, QueueFactory> entry : queueFactories.entrySet()) {
                        String topic = entry.getKey();
                        statFutures.add(Future.succeededFuture()
                                .compose(v -> Objects.requireNonNull(entry.getValue().getStats(topic), "Missing stats future"))
                                .map(s -> s.getPendingMessages()));
                    }

                    Future<Long> setupMessagesFut = statFutures.isEmpty()
                            ? Future.succeededFuture(0L)
                            : Future.join(statFutures).map(cf -> {
                                long sum = 0L;
                                for (int i = 0; i < cf.size(); i++) {
                                    Long v = cf.resultAt(i);
                                    if (v != null) sum += v;
                                }
                                return sum;
                            });

                    return setupMessagesFut.compose(setupMessages -> {
                        long totalPendingNow = agg.getLong("totalPendingMessages", 0L) + setupMessages;
                        agg.put("totalPendingMessages", totalPendingNow);

                        // Consumer Groups and Connections (async listSubscriptions returns Future)
                        dev.mars.peegeeq.api.subscription.SubscriptionService subService = setupService
                                .getSubscriptionServiceForSetup(setupId);
                        if (subService == null) {
                            return Future.succeededFuture(agg);
                        }

                        // Collect subscription metrics for each topic sequentially
                        Future<JsonObject> topicAccumulator = Future.succeededFuture(agg);
                        for (String topic : queueFactories.keySet()) {
                            topicAccumulator = topicAccumulator.compose(
                                    acc -> collectTopicSubscriptionMetrics(subService, topic, acc));
                        }
                        return topicAccumulator;
                    })
                    // Phase 11: collect this setup's live DB connection breakdown (active/idle/pending)
                    .compose(aggAfterSubs -> collectDbPoolForSetup(setupId)
                            .map(pool -> mergeDbPool(aggAfterSubs, pool)))
                    // Telemetry G3 (remediation step 1): read the setup's saturation snapshot.
                    // A pure read of core-produced state — this collector never measures.
                    .map(aggAfterPool -> mergeSaturation(setupId, aggAfterPool));
                })
                .transform(ar -> {
                    if (ar.failed()) {
                        log.debug("Could not process setup {}", setupId, ar.cause());
                        return Future.succeededFuture(agg);
                    }
                    return Future.succeededFuture(ar.result());
                });
    }

    /**
     * Collects the live PostgreSQL connection breakdown for a single setup by querying
     * {@code pg_stat_activity} (scoped to that setup's database via {@code current_database()}).
     * Mirrors the established temp-pool pattern in {@code ManagementApiHandler.getActiveConnectionsForSetup},
     * extended with the active/idle/pending state split. Returns a zero breakdown on any failure so a
     * single unreachable setup never breaks the aggregate.
     */
    private Future<JsonObject> collectDbPoolForSetup(String setupId) {
        return setupService.withAdminConnection(setupId, (dbConfig, connection) -> {
                    return connection
                            .preparedQuery("SELECT "
                                    + "COUNT(*) FILTER (WHERE state = 'active')::int AS active, "
                                    + "COUNT(*) FILTER (WHERE state = 'idle')::int   AS idle, "
                                    + "COUNT(*) FILTER (WHERE state IS NULL)::int     AS pending, "
                                    + "COUNT(*)::int                                  AS total "
                                    + "FROM pg_stat_activity WHERE datname = current_database()")
                            .execute()
                            .map(rows -> {
                                var row = rows.iterator().next();
                                return new JsonObject()
                                        .put("setupId", setupId)
                                        .put("active", row.getInteger("active"))
                                        .put("idle", row.getInteger("idle"))
                                        .put("pending", row.getInteger("pending"))
                                        .put("total", row.getInteger("total"));
                            });
                })
                .transform(ar -> {
                    if (ar.failed()) {
                        log.debug("Failed to collect DB pool metrics for setup {}: {}", setupId, ar.cause().getMessage());
                        return Future.succeededFuture(new JsonObject()
                                .put("setupId", setupId).put("active", 0).put("idle", 0).put("pending", 0).put("total", 0));
                    }
                    return Future.succeededFuture(ar.result());
                });
    }

    /**
     * Merges a setup's saturation snapshot into the accumulator (telemetry G3).
     *
     * <p>Read-only against core state: {@code getSaturationSnapshotForSetup} is idempotent and
     * the measurement exists whether or not this collector ever runs. A setup whose sampler has
     * not measured yet (manager starting, metrics disabled) contributes NOTHING — no zeroed
     * entry, matching the absence contract the failure paths in this class historically broke.
     */
    private JsonObject mergeSaturation(String setupId, JsonObject agg) {
        dev.mars.peegeeq.api.metrics.SetupSaturationSnapshot snapshot =
                setupService.getSaturationSnapshotForSetup(setupId);
        if (snapshot == null || (snapshot.eventLoopLag() == null && snapshot.poolAcquireWait() == null)) {
            return agg;
        }
        JsonObject entry = new JsonObject().put("setupId", setupId);
        dev.mars.peegeeq.api.metrics.SetupSaturationSnapshot.Window lag = snapshot.eventLoopLag();
        if (lag != null) {
            entry.put("eventLoopLagMaxMs", lag.maxMs())
                 .put("eventLoopLagLatestMs", lag.latestMs())
                 .put("sampleCount", lag.sampleCount())
                 .put("windowSeconds", lag.windowSeconds());
            Double worst = agg.getDouble("eventLoopLagWorstMs");
            agg.put("eventLoopLagWorstMs", worst == null ? lag.maxMs() : Math.max(worst, lag.maxMs()));
        }
        // The acquisition canary runs on a slower cadence (5 s) than the lag sampler (500 ms),
        // so each component is present independently — never zero-filled to line them up.
        dev.mars.peegeeq.api.metrics.SetupSaturationSnapshot.Window acquire = snapshot.poolAcquireWait();
        if (acquire != null) {
            entry.put("poolAcquireWaitMaxMs", acquire.maxMs())
                 .put("poolAcquireWaitLatestMs", acquire.latestMs())
                 .put("poolAcquireWaitSampleCount", acquire.sampleCount());
            Double worstAcquire = agg.getDouble("poolAcquireWaitWorstMs");
            agg.put("poolAcquireWaitWorstMs",
                    worstAcquire == null ? acquire.maxMs() : Math.max(worstAcquire, acquire.maxMs()));
        }
        agg.getJsonArray("saturationPerSetup", new JsonArray()).add(entry);
        return agg;
    }

    /** Merges a single setup's DB pool breakdown into the aggregate accumulator. */
    private JsonObject mergeDbPool(JsonObject agg, JsonObject pool) {
        agg.put("dbPoolActive", agg.getInteger("dbPoolActive", 0) + pool.getInteger("active", 0));
        agg.put("dbPoolIdle", agg.getInteger("dbPoolIdle", 0) + pool.getInteger("idle", 0));
        agg.put("dbPoolPending", agg.getInteger("dbPoolPending", 0) + pool.getInteger("pending", 0));
        agg.put("dbPoolTotal", agg.getInteger("dbPoolTotal", 0) + pool.getInteger("total", 0));
        agg.getJsonArray("dbPoolPerSetup", new JsonArray()).add(pool);
        return agg;
    }

    /**
     * Collect subscription metrics for a single topic and merge into the accumulator.
     */
    private Future<JsonObject> collectTopicSubscriptionMetrics(
            dev.mars.peegeeq.api.subscription.SubscriptionService subService,
            String topic, JsonObject agg) {
        return subService.listSubscriptions(topic)
                .map(subs -> {
                    agg.put("totalConsumerGroups",
                            agg.getInteger("totalConsumerGroups", 0) + subs.size());
                    agg.put("activeConsumerConnections",
                            agg.getInteger("activeConsumerConnections", 0) + subs.size());

                    JsonArray subscribedTopics = agg.getJsonArray("subscribedTopics", new JsonArray());
                    JsonArray activeBackfills = agg.getJsonArray("activeBackfills", new JsonArray());

                    for (dev.mars.peegeeq.api.subscription.SubscriptionInfo sub : subs) {
                        if (!subscribedTopics.contains(topic)) {
                            subscribedTopics.add(topic);
                        }
                        switch (sub.state()) {
                            case ACTIVE -> agg.put("activeSubscriptions",
                                    agg.getInteger("activeSubscriptions", 0) + 1);
                            case PAUSED -> agg.put("pausedSubscriptions",
                                    agg.getInteger("pausedSubscriptions", 0) + 1);
                            case DEAD -> agg.put("deadSubscriptions",
                                    agg.getInteger("deadSubscriptions", 0) + 1);
                            case CANCELLED -> agg.put("cancelledSubscriptions",
                                    agg.getInteger("cancelledSubscriptions", 0) + 1);
                        }
                        if ("IN_PROGRESS".equals(sub.backfillStatus())) {
                            long processed = sub.backfillProcessedMessages() != null
                                    ? sub.backfillProcessedMessages() : 0;
                            long total = sub.backfillTotalMessages() != null
                                    ? sub.backfillTotalMessages() : 0;
                            double percentComplete = total > 0
                                    ? (processed * 100.0) / total : 0.0;
                            activeBackfills.add(new JsonObject()
                                    .put("topic", sub.topic())
                                    .put("groupName", sub.groupName())
                                    .put("processedMessages", processed)
                                    .put("totalMessages", total)
                                    .put("percentComplete",
                                            Math.round(percentComplete * 10.0) / 10.0));
                        }
                    }
                    agg.put("subscribedTopics", subscribedTopics);
                    agg.put("activeBackfills", activeBackfills);
                    return agg;
                })
                .transform(ar -> {
                    if (ar.failed()) {
                        log.debug("Could not list subscriptions for topic {}", topic, ar.cause());
                        return Future.succeededFuture(agg);
                    }
                    return Future.succeededFuture(ar.result());
                });
    }

    private void handleWebSocketCommand(WebSocketConnection connection, JsonObject command) {
        String type = command.getString("type");

        switch (type) {
            case "ping":
                handlePing(connection, command);
                break;
            case "configure":
                handleConfigure(connection, command);
                break;
            case "refresh":
                sendMetricsToWebSocket(connection);
                break;
            default:
                JsonObject error = new JsonObject()
                        .put("type", "error")
                        .put("message", "Unknown command type: " + type);
                connection.webSocket.writeTextMessage(error.encode())
                        .onFailure(SystemMonitoringHandler::reportStreamFailure);
        }
    }

    private void handlePing(WebSocketConnection connection, JsonObject command) {
        JsonObject pong = new JsonObject()
                .put("type", "pong")
                .put("timestamp", System.currentTimeMillis());

        if (command.containsKey("id")) {
            pong.put("id", command.getValue("id"));
        }

        connection.webSocket.writeTextMessage(pong.encode())
                .onFailure(SystemMonitoringHandler::reportStreamFailure);
    }

    private synchronized void handleConfigure(WebSocketConnection connection, JsonObject command) {
        if (!wsConnections.containsKey(connection.connectionId)) return;
        int interval = command.getInteger("interval", config.defaultIntervalSeconds());

        if (interval < config.minIntervalSeconds() || interval > config.maxIntervalSeconds()) {
            JsonObject error = new JsonObject()
                    .put("type", "error")
                    .put("message", "Invalid interval: must be between " + config.minIntervalSeconds() + " and "
                            + config.maxIntervalSeconds());
            connection.webSocket.writeTextMessage(error.encode())
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
            return;
        }

        // Cancel old timer
        if (connection.timerId >= 0) {
            vertx.cancelTimer(connection.timerId);
        }

        // Start new timer — jitter as phase offset only (see the connect-path comment).
        long jitter = config.jitterMs() > 0 ? random.nextInt((int) config.jitterMs()) : 0;
        long intervalMs = interval * 1000L;

        long timerId = vertx.setPeriodic(Math.max(1L, jitter), intervalMs, id -> {
            sendMetricsToWebSocket(connection);
        });

        connection.timerId = timerId;
        connection.updateInterval = interval;

        // Send confirmation
        JsonObject confirmation = new JsonObject()
                .put("type", "configured")
                .put("interval", interval)
                .put("timestamp", System.currentTimeMillis());
        connection.webSocket.writeTextMessage(confirmation.encode())
                .onFailure(SystemMonitoringHandler::reportStreamFailure);
    }

    private synchronized void cleanupWebSocketConnection(String connectionId, String clientIp) {
        WebSocketConnection connection = wsConnections.remove(connectionId);
        if (connection != null) {
            if (connection.timerId >= 0)
                vertx.cancelTimer(connection.timerId);
            if (connection.idleCheckerId >= 0)
                vertx.cancelTimer(connection.idleCheckerId);
            // Decrement only when the connection was actually present — guards against
            // double-decrement when TCP RST fires both closeHandler and exceptionHandler.
            totalConnections.decrementAndGet();
            AtomicInteger ipCount = connectionsByIp.get(clientIp);
            if (ipCount != null) {
                ipCount.decrementAndGet();
                if (ipCount.getAcquire() <= 0) {
                    connectionsByIp.remove(clientIp);
                }
            }
        }
    }

    private synchronized void cleanupSSEConnection(String connectionId, String clientIp) {
        SSEConnection connection = sseConnections.remove(connectionId);
        if (connection != null) {
            if (connection.metricsTimerId >= 0)
                vertx.cancelTimer(connection.metricsTimerId);
            if (connection.heartbeatTimerId >= 0)
                vertx.cancelTimer(connection.heartbeatTimerId);
            if (connection.idleCheckerId >= 0)
                vertx.cancelTimer(connection.idleCheckerId);
            // Decrement only when the connection was actually present — guards against
            // double-decrement when TCP RST fires both closeHandler and exceptionHandler.
            // sseConnections.remove() is the idempotency gate (mirrors cleanupWebSocketConnection).
            totalConnections.decrementAndGet();
            AtomicInteger ipCount = connectionsByIp.get(clientIp);
            if (ipCount != null) {
                ipCount.decrementAndGet();
                if (ipCount.getAcquire() <= 0) {
                    connectionsByIp.remove(clientIp);
                }
            }
        }
    }

    private void sendMetricsToWebSocket(WebSocketConnection connection) {
        collectMetrics(false,
                metrics -> {
                    long now = System.currentTimeMillis();
                    if (connection.webSocket.isClosed() || !wsConnections.containsKey(connection.connectionId)) return;
                    connection.sendMetrics(withPerConnectionRate(metrics, now,
                            connection.prevTotalMessages, connection.prevMessagesTimestampMs));
                    connection.lastActivity = now;
                },
                error -> log.error("Error sending WebSocket metrics to {}", connection.connectionId, error));
    }

    /**
     * Returns a copy of {@code metrics} with {@code messagesPerSecond} set to this
     * connection's own delta: the change in the summed PENDING backlog since this
     * connection's previous frame, divided by the elapsed interval. That is what the field
     * has always measured (§8.2 pins "0 when nothing changed"), stated honestly: it is a
     * BACKLOG CHANGE RATE, not throughput — and since 2026-08-09 it is SIGNED, so a draining
     * backlog reads negative instead of being clamped to a fabricated 0.
     *
     * <p>This per-connection state is the §4A consumer-side baseline-and-delta, held for one
     * client session — not collector-owned metric state. The first frame reports {@code 0.0}
     * (no prior point to delta against).
     */
    private JsonObject withPerConnectionRate(JsonObject metrics, long nowMs,
            AtomicLong prevTotalMessages, AtomicLong prevMessagesTimestampMs) {
        long totalPending = metrics.getLong("totalPendingMessages", 0L);
        long prevMessages = prevTotalMessages.getAndSet(totalPending);
        long prevTs = prevMessagesTimestampMs.getAndSet(nowMs);
        long intervalMs = nowMs - prevTs;
        double rate = prevTs > 0 && intervalMs > 0
                ? (totalPending - prevMessages) / (intervalMs / 1000.0) : 0.0;
        return sessionMetrics(metrics, rate);
    }

    // Connection counts change independently of the database sample and its cache TTL.
    private JsonObject sessionMetrics(JsonObject metrics, double rate) {
        return metrics.copy().put("messagesPerSecond", rate).put("monitoringSessions", totalConnections.getAcquire());
    }

    /**
     * Initial metrics send for a freshly-connected WebSocket. Always performs a fresh
     * collection (bypassing the TTL cache) so the per-connection rate baseline reflects
     * current state, and primes the shared cache so subsequent ticks are consistent.
     * The reported {@code messagesPerSecond} is 0.0 — there is no prior sample to delta against.
     */
    private void sendInitialMetricsToWebSocket(WebSocketConnection connection) {
        long now = System.currentTimeMillis();
        // This is a genuine metrics collection (it bypasses the cache), so record the same
        // collection-duration timer that getOrUpdateCachedMetrics records — otherwise a client
        // that connects, reads the first frame, and disconnects before any periodic tick would
        // leave that timer at count 0.
        Timer.Sample sample = Timer.start(meterRegistry);
        collectMetrics(true,
                metrics -> {
                    sample.stop(Timer.builder("peegeeq.monitoring.collection.duration")
                            .description("Time taken to collect and aggregate system metrics")
                            .register(meterRegistry));
                    cachedMetrics.set(new CachedMetrics(metrics, now));
                    if (!wsConnections.containsKey(connection.connectionId)) return;
                    connection.prevTotalMessages.set(metrics.getLong("totalPendingMessages", 0L));
                    connection.prevMessagesTimestampMs.set(now);
                    connection.sendMetrics(sessionMetrics(metrics, 0.0));
                    connection.lastActivity = now;
                }, error ->
                        log.error("Error sending initial WebSocket metrics to {}", connection.connectionId, error));
    }

    private void sendMetricsToSse(SSEConnection connection, Runnable onError) {
        collectMetrics(false,
                metrics -> {
                    long now = System.currentTimeMillis();
                    if (!sseConnections.containsKey(connection.connectionId)) return;
                    connection.sendMetricsEvent(withPerConnectionRate(metrics, now,
                            connection.prevTotalMessages, connection.prevMessagesTimestampMs));
                    connection.lastActivity = now;
                },
                error -> {
                    if (isClientDisconnect(error)) {
                        log.debug("SSE client disconnected during metrics send: {}", connection.connectionId);
                    } else {
                        log.error("Error sending SSE metrics to {}", connection.connectionId, error);
                    }
                    if (onError != null) {
                        onError.run();
                    }
                });
    }

    private synchronized void collectMetrics(boolean fresh, java.util.function.Consumer<JsonObject> onSuccess,
            java.util.function.Consumer<Throwable> onFailure) {
        if (shutdown != null) return;
        Future<Void> collection = Future.succeededFuture()
                .compose(v -> fresh ? collectMetricsFromServices() : getOrUpdateCachedMetrics())
                .map(metrics -> {
                    onSuccess.accept(metrics);
                    return (Void) null;
                });
        collections.add(collection);
        collection.andThen(done -> collections.remove(collection)).onFailure(onFailure::accept);
    }

    /**
     * Returns true when the throwable represents an ordinary client-side disconnect rather
     * than a server fault. Covers Vert.x's clean-close signal ({@link HttpClosedException})
     * and the raw TCP transport drops a browser or proxy produces when it goes away
     * mid-stream — RST ("Connection reset"), broken pipe, etc. These are expected for
     * long-lived WebSocket/SSE monitoring streams and must be logged at DEBUG, not ERROR:
     * logging them as errors (with stack traces) is alarm-fatigue noise, not a real fault.
     */
    private static boolean isClientDisconnect(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof HttpClosedException) {
                return true;
            }
            if (t instanceof java.io.IOException) {
                String msg = t.getMessage();
                if (msg == null) {
                    // A message-less IOException on a stream connection is a transport drop.
                    return true;
                }
                String lower = msg.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("connection reset")
                        || lower.contains("broken pipe")
                        || lower.contains("connection was closed")
                        || lower.contains("connection reset by peer")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void reportStreamFailure(Throwable error) {
        if (isClientDisconnect(error)) {
            log.debug("Monitoring client disconnected", error);
        } else {
            log.warn("Monitoring stream operation failed", error);
        }
    }

    private int parseInterval(String param) {
        if (param == null)
            return config.defaultIntervalSeconds();
        try {
            int interval = Integer.parseInt(param);
            return Math.max(config.minIntervalSeconds(), Math.min(config.maxIntervalSeconds(), interval));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Query parameter 'interval' must be an integer: '" + param + "'", e);
        }
    }

    private int parseHeartbeat(String param) {
        if (param == null)
            return 30;
        try {
            return Math.max(10, Integer.parseInt(param));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Query parameter 'heartbeat' must be an integer: '" + param + "'", e);
        }
    }

    private String generateConnectionId() {
        return "monitoring-" + connectionIdCounter.incrementAndGet();
    }

    private String getUptimeString(long uptimeMs) {
        long days = uptimeMs / (24 * 60 * 60 * 1000);
        long hours = (uptimeMs % (24 * 60 * 60 * 1000)) / (60 * 60 * 1000);
        long minutes = (uptimeMs % (60 * 60 * 1000)) / (60 * 1000);
        long seconds = (uptimeMs % (60 * 1000)) / 1000;

        if (days > 0) {
            return String.format("%dd %dh %dm", days, hours, minutes);
        } else if (hours > 0) {
            return String.format("%dh %dm %ds", hours, minutes, seconds);
        } else if (minutes > 0) {
            return String.format("%dm %ds", minutes, seconds);
        } else {
            return String.format("%ds", seconds);
        }
    }

    private String getClientIp(String remoteAddress) {
        // Extract IP from "host:port" format
        int colonIndex = remoteAddress.lastIndexOf(':');
        return colonIndex > 0 ? remoteAddress.substring(0, colonIndex) : remoteAddress;
    }

    /**
     * Connection wrapper classes (non-static to access config)
     */

    private class WebSocketConnection {
        final String connectionId;
        final ServerWebSocket webSocket;
        final String clientIp;
        int updateInterval = config.defaultIntervalSeconds();
        long timerId = -1;
        long idleCheckerId = -1;
        long lastActivity = System.currentTimeMillis();
        // Per-connection delta tracking for messagesPerSecond.
        // The cached metrics JSON has a stale rate when cache TTL > WS interval;
        // recomputing per-tick here gives the correct change-per-interval value.
        final AtomicLong prevTotalMessages = new AtomicLong(0L);
        final AtomicLong prevMessagesTimestampMs = new AtomicLong(0L);

        WebSocketConnection(String connectionId, ServerWebSocket webSocket, String clientIp) {
            this.connectionId = connectionId;
            this.webSocket = webSocket;
            this.clientIp = clientIp;
        }

        void sendMetrics(JsonObject metrics) {
            JsonObject message = new JsonObject()
                    .put("type", "system_stats")
                    .put("data", metrics)
                    .put("timestamp", System.currentTimeMillis());
            webSocket.writeTextMessage(message.encode())
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
        }
    }

    private class SSEConnection {
        final String connectionId;
        final HttpServerResponse response;
        final String clientIp;
        int updateInterval;
        long metricsTimerId = -1;
        long heartbeatTimerId = -1;
        long idleCheckerId = -1;
        long lastActivity = System.currentTimeMillis();
        long eventId = 0;
        // Per-connection delta tracking for messagesPerSecond — identical to
        // WebSocketConnection so both transports report the same rate semantics.
        final AtomicLong prevTotalMessages = new AtomicLong(0L);
        final AtomicLong prevMessagesTimestampMs = new AtomicLong(0L);

        SSEConnection(String connectionId, HttpServerResponse response, String clientIp, int interval) {
            this.connectionId = connectionId;
            this.response = response;
            this.clientIp = clientIp;
            this.updateInterval = interval;
        }

        void sendMetricsEvent(JsonObject metrics) {
            eventId++;
            StringBuilder sse = new StringBuilder();
            sse.append("event: metrics\n");
            sse.append("id: ").append(eventId).append("\n");
            sse.append("data: ").append(metrics.encode()).append("\n\n");
            response.write(sse.toString())
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
        }

        void sendHeartbeat() {
            StringBuilder sse = new StringBuilder();
            sse.append("event: heartbeat\n");
            sse.append("data: {\"timestamp\":").append(System.currentTimeMillis()).append("}\n\n");
            response.write(sse.toString())
                    .onFailure(SystemMonitoringHandler::reportStreamFailure);
        }
    }
}

