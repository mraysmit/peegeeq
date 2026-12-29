package dev.mars.peegeeq.pgqueue;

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

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.peegeeq.api.messaging.Message;
import dev.mars.peegeeq.api.messaging.MessageHandler;
import io.vertx.core.Future;
import dev.mars.peegeeq.db.connection.PgListenSession;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Live, <strong>non-destructive</strong> observer of new messages on a native queue topic — the
 * push counterpart to {@link PgNativeQueueBrowser#browse(int, int)}. Backs
 * {@code QueueBrowser.tail(...)}.
 *
 * <p>Mirrors the established {@link PgNativeQueueConsumer} LISTEN pattern: a dedicated non-pooled
 * connection holds the LISTEN; the notification/close/exception handlers are registered inline on
 * that connection's context; {@code closeHandler}-driven reconnect with bounded backoff. Because
 * notification delivery and the drain both run on the connection's single context, the watermark
 * and drain flags are naturally serialized — no cross-context hopping.
 *
 * <p>This best-effort observer uses notifications to request a scan above the last observed ID.
 * It can miss a lower ID that commits after a higher ID was delivered.
 *
 * <p>Start position is FROM_NOW: the watermark is seeded to {@code MAX(id)} at start, so only
 * messages arriving after subscription are observed (history is {@code browse}).
 *
 * <p>Full design: {@code docs-design/dev/non-destructive-queue-observer-design-18-Jun-2026.md}.
 *
 * @param <T> the message payload type
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-06-18
 */
final class PgNativeQueueObserver<T> {

    private static final Logger logger = LoggerFactory.getLogger(PgNativeQueueObserver.class);

    private static final int  DRAIN_BATCH_LIMIT = 200;
    private static final long HANDLER_FAILURE_ESCALATION_THRESHOLD = 3;

    private final String topic;
    private final Class<T> payloadType;
    private final String schema;
    private final Pool pool;                       // non-destructive drain/seed SELECTs
    private final VertxPoolAdapter poolAdapter;    // dedicated LISTEN connection + Vert.x
    private final ObjectMapper objectMapper;
    private final MessageHandler<T> onMessage;
    private final String channel;

    private PgListenSession session;
    private volatile PgListenSession.Attempt owner;
    private boolean seeded;
    private volatile boolean shutdown;
    private volatile long highWaterId;             // highest id pushed; advanced only within a drain

    // Touched only on the LISTEN connection's context (notification handler, drain, finishDrain).
    private boolean draining;
    private boolean rescanPending;


    private final AtomicLong handlerFailures = new AtomicLong(0);

    PgNativeQueueObserver(String topic, Class<T> payloadType, String schema, Pool pool,
            VertxPoolAdapter poolAdapter, ObjectMapper objectMapper, MessageHandler<T> onMessage) {
        this.topic = topic;
        this.payloadType = payloadType;
        this.schema = schema;
        this.pool = pool;
        this.poolAdapter = poolAdapter;
        this.objectMapper = objectMapper;
        this.onMessage = onMessage;
        this.channel = NativeQueueChannels.channelFor(schema, topic);
    }

    /**
     * Establishes the live tail: opens the dedicated LISTEN connection, seeds the watermark to
     * {@code MAX(id)} (FROM_NOW), and begins observing. The returned Future resolves once the
     * subscription is in place; a connect/LISTEN/seed failure propagates to the caller (it is
     * never swallowed into a silent hang).
     */
    synchronized Future<Void> start() {
        if (session != null) return session.start();
        var settings = poolAdapter.listenOptions();
        var vertx = poolAdapter.getVertx();
        session = new PgListenSession(vertx, settings,
            () -> PgConnection.connect(vertx, settings.endpoint(poolAdapter.getConnectOptions())
                .addProperty("application_name", channel)),
            (conn, attempt) -> {
                owner = attempt;
                conn.notificationHandler(notification -> {
                    if (attempt.current() && channel.equals(notification.getChannel())) drain();
                });
                conn.exceptionHandler(error -> {
                    if (attempt.current()) {
                        logger.error("tail: LISTEN connection error on channel {}: {}", channel, error.getMessage());
                        attempt.failed(error);
                    }
                });
                return conn.query("LISTEN \"" + channel + "\"").execute().mapEmpty();
            }, attempt -> seeded ? Future.succeededFuture() : readMaxId().map(id -> {
                attempt.requireCurrent();
                highWaterId = id;
                seeded = true;
                return null;
            }), () -> vertx.runOnContext(v -> drain()));
        return session.start();
    }

    boolean isActive() {
        return session != null && session.ready();
    }

    synchronized Future<Void> stop() {
        shutdown = true;
        return session == null ? Future.succeededFuture() : session.close();
    }

    private synchronized void drain() {
        if (!isActive() || shutdown) {
            return;
        }
        if (draining) {
            rescanPending = true;   // coalesce concurrent wakes
            return;
        }
        draining = true;
        var attempt = owner;
        long from = highWaterId;
        String sql = String.format("""
                SELECT id, payload, headers, created_at, status
                FROM %s.queue_messages
                WHERE topic = $1 AND id > $2
                ORDER BY id ASC
                LIMIT $3
                """, schema);
        pool.preparedQuery(sql)
                .execute(Tuple.of(topic, from, DRAIN_BATCH_LIMIT))
                .compose(rows -> pushAll(rows, attempt))
                .onSuccess(pushed -> finishDrain(pushed == DRAIN_BATCH_LIMIT))
                .onFailure(err -> {
                    if (shutdown) {
                        logger.debug("tail: drain stopped during shutdown for topic {}: {}",
                                topic, err.getMessage());
                    } else {
                        logger.error("tail: drain failed for topic {} (will retry on next wake): {}",
                                topic, err.getMessage());
                    }
                    finishDrain(false);
                });
    }

    /** Clears the single-flight guard and re-drains if the batch was full or a wake was coalesced. */
    private synchronized void finishDrain(boolean more) {
        draining = false;
        if (more || rescanPending) {
            rescanPending = false;
            drain();
        }
    }

    /** Pushes rows sequentially (backpressure-respecting); returns the number pushed. */
    private Future<Integer> pushAll(RowSet<Row> rows, PgListenSession.Attempt attempt) {
        Future<Void> chain = Future.succeededFuture();
        int count = 0;
        for (Row row : rows) {
            if (!attempt.current()) break;
            long id = row.getLong("id");
            Message<T> message = PgNativeMessages.map(row, objectMapper, payloadType);
            if (message == null) {
                // Unparseable row: skip it but advance past it so the drain makes progress and
                // does not re-read it on every wake.
                advanceWatermark(id);
                continue;
            }
            count++;
            chain = chain.compose(v -> attempt.current() ? pushOne(message, id, attempt) : Future.succeededFuture());
        }
        int total = count;
        return chain.map(total);
    }

    private Future<Void> pushOne(Message<T> message, long id, PgListenSession.Attempt attempt) {
        logger.debug("tail: pushing message id={} on topic {}", id, topic);
        return onMessage.handle(message).transform(ar -> {
            if (attempt.current()) advanceWatermark(id);   // advance even on handler failure: the observer is a best-effort
                                    // viewer, not a delivery guarantee; never wedge the drain on one row
            if (ar.failed()) {
                logHandlerFailure(id, ar.cause());
            } else {
                handlerFailures.set(0);
            }
            return Future.<Void>succeededFuture();
        });
    }

    private void advanceWatermark(long id) {
        if (id > highWaterId) {
            highWaterId = id;
        }
    }

    private void logHandlerFailure(long id, Throwable err) {
        long failures = handlerFailures.incrementAndGet();
        if (failures >= HANDLER_FAILURE_ESCALATION_THRESHOLD) {
            logger.error("tail: handler failed for message {} on channel {} ({} consecutive failures): {}",
                    id, channel, failures, err.getMessage());
        } else {
            logger.warn("tail: handler failed for message {} on channel {}: {}",
                    id, channel, err.getMessage());
        }
    }

    private Future<Long> readMaxId() {
        String sql = String.format(
                "SELECT COALESCE(MAX(id), 0) AS hw FROM %s.queue_messages WHERE topic = $1", schema);
        return pool.preparedQuery(sql)
                .execute(Tuple.of(topic))
                .map(rows -> rows.iterator().next().getLong("hw"));
    }
}
