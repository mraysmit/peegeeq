package dev.mars.peegeeq.bitemporal;

import dev.mars.peegeeq.api.BiTemporalEvent;
import dev.mars.peegeeq.api.EventStore;
import dev.mars.peegeeq.api.messaging.MessageHandler;
import dev.mars.peegeeq.db.connection.PgListenSession;
import dev.mars.peegeeq.api.lifecycle.CloseSteps;
import io.vertx.core.Future;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Single-flight delivery. LISTEN is a wake-up hint; periodic reconciliation covers lost hints. */
final class DurableBiTemporalDelivery<T> {
    private static final Logger logger = LoggerFactory.getLogger(DurableBiTemporalDelivery.class);
    private final Vertx vertx;
    private final DurableBiTemporalSubscriptionCoordinator coordinator;
    private final DurableBiTemporalSubscriptionCoordinator.SubscriptionKey key;
    private final EventStore<T> events;
    private final MessageHandler<BiTemporalEvent<T>> handler;
    private final int batchSize;
    private final Promise<Void> completion = Promise.promise();
    private Future<Void> current = Future.succeededFuture();
    private Future<Void> startup = Future.succeededFuture();
    private Future<Void> closing;
    private long timer = -1;
    private PgListenSession session;
    private PgListenSession.Attempt owner;
    private boolean running;
    private boolean dirty;
    private boolean suspended;
    private boolean stopped;

    DurableBiTemporalDelivery(Vertx vertx, DurableBiTemporalSubscriptionCoordinator coordinator,
            DurableBiTemporalSubscriptionCoordinator.SubscriptionKey key, EventStore<T> events,
            MessageHandler<BiTemporalEvent<T>> handler, int batchSize) {
        this.vertx = vertx;
        this.coordinator = coordinator;
        this.key = key;
        this.events = events;
        this.handler = handler;
        this.batchSize = batchSize;
    }

    synchronized Future<Void> start() {
        if (stopped) return Future.failedFuture(new IllegalStateException("Delivery is stopped"));
        if (!(events instanceof PgBiTemporalEventStore<?> store)) {
            return Future.failedFuture(new IllegalStateException("Durable replay requires a PostgreSQL event store"));
        }
        var notifications = store.notifications();
        session = notifications.durableSession(this::signal, this::initialize,
            () -> vertx.runOnContext(v -> drainHints()));
        startup = session.start().map(v -> {
            synchronized (this) {
                if (stopped) throw new IllegalStateException("Delivery stopped during startup");
                timer = vertx.setPeriodic(notifications.settings().poll(), id -> signal());
            }
            return (Void) null;
        });
        return startup;
    }

    synchronized boolean ready() {
        return !stopped && !suspended && session != null && session.ready();
    }

    private synchronized Future<Void> initialize(PgListenSession.Attempt attempt) {
        // A timeout retires the connection. The old transaction and lease must still settle.
        return current.transform(previous -> {
            if (previous.failed()) logger.warn("Previous replay failed for {}", key, previous.cause());
            synchronized (this) {
                attempt.requireCurrent();
                if (stopped || suspended) return Future.failedFuture(new IllegalStateException("Delivery is inactive"));
                owner = attempt;
                return scan(attempt);
            }
        });
    }

    private synchronized void signal() {
        if (stopped || suspended) return;
        dirty = true;
        drainHints();
    }

    private synchronized void drainHints() {
        if (dirty && !running && ready()) {
            wake().onFailure(error -> logger.warn("Reconciliation failed for {}", key, error));
        }
    }

    synchronized Future<Void> wake() {
        if (stopped || suspended) return Future.succeededFuture();
        dirty = true;
        if (!ready()) return Future.failedFuture(new IllegalStateException("LISTEN is unavailable"));
        if (running) return current;
        var attempt = owner;
        return scan(attempt).timeout(attempt.remainingMillis(), TimeUnit.MILLISECONDS)
            .onFailure(attempt::failed);
    }

    private Future<Void> scan(PgListenSession.Attempt attempt) {
        running = true;
        dirty = false;
        Promise<Void> pass = Promise.promise();
        current = pass.future();
        Future.succeededFuture().compose(v -> coordinator.replay(key, events, message ->
            Future.succeededFuture().compose(ignored -> Objects.requireNonNull(handler.handle(message),
                "Handler returned a null Future")).onFailure(error -> {
                    if (attempt.current()) fail(error);
                    else logger.warn("Retired replay handler failed for {}", key, error);
                }), batchSize, attempt)).onComplete(result -> {
                    synchronized (this) {
                        running = false;
                        pass.handle(result);
                        if (result.succeeded()) vertx.runOnContext(v -> drainHints());
                    }
                });
        return pass.future();
    }

    synchronized Future<Void> suspend() {
        suspended = true;
        return current;
    }

    synchronized Future<Void> resume() {
        if (stopped) return Future.failedFuture(new IllegalStateException("Delivery stopped; register a new service handler"));
        suspended = false;
        return wake();
    }

    Future<Void> completion() { return completion.future(); }

    private synchronized void fail(Throwable error) {
        stopped = true;
        if (timer != -1) vertx.cancelTimer(timer);
        if (completion.tryFail(error)) {
            logger.error("Durable delivery failed for {}", key, error);
            if (session != null) session.close().onFailure(e -> logger.warn("Failed to close LISTEN for {}", key, e));
        }
    }

    synchronized Future<Void> close() {
        if (closing != null) return closing;
        stopped = true;
        if (timer != -1) vertx.cancelTimer(timer);
        // Delivery errors are logged and propagated through completion, independently of
        // whether resource cleanup succeeds. A failed handler must not prevent cleanup/restart.
        Future<Void> disconnected = session == null ? Future.succeededFuture() : session.close();
        Future<Void> settled = Future.join(startup, current).transform(delivered -> {
            if (delivered.failed()) {
                completion.tryFail(delivered.cause());
                logger.warn("Durable delivery ended for {}", key, delivered.cause());
            }
            return Future.succeededFuture();
        });
        closing = CloseSteps.after(Future.join(disconnected, settled).mapEmpty(), logger)
            .then("event store", events::close).result();
        return closing.onSuccess(v -> completion.tryComplete()).onFailure(this::fail);
    }
}
