package dev.mars.peegeeq.db.connection;

import dev.mars.peegeeq.api.lifecycle.CloseSteps;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;

/** One dedicated subscription. Only the current attempt may publish readiness or deliver notifications. */
public final class PgListenSession {
    @FunctionalInterface public interface Connector { Future<PgConnection> open(); }

    public final class Attempt {
        private PgConnection connection;
        private PgWriterProbe.Writer identity;
        private volatile long deadline;
        private long timer = -1;
        private Future<Void> probeInFlight = Future.succeededFuture();

        public boolean current() {
            return attempt == this && !closed && (deadline == 0 || System.nanoTime() - deadline < 0);
        }

        public void requireCurrent() {
            if (!current()) throw new IllegalStateException("Retired LISTEN attempt");
        }

        public void failed(Throwable error) {
            retire(this, error);
        }

        public long remainingMillis() {
            requireCurrent();
            return deadline == 0 ? settings.catchUp()
                : Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        }
    }

    private static final Logger logger = LoggerFactory.getLogger(PgListenSession.class);
    private final Vertx vertx;
    private final PgListenOptions settings;
    private final Connector connector;
    private final BiFunction<PgConnection, Attempt, Future<Void>> listen;
    private final Function<Attempt, Future<Void>> recoverBatch;
    private final Runnable initialized;
    private final PgWriterProbe probe;
    private volatile Attempt attempt;
    private volatile boolean ready;
    private volatile boolean closed;
    private volatile long reconnect = -1;
    private int failures;
    private Future<Void> starting;
    private Future<Void> cleanup = Future.succeededFuture();
    private Future<Void> closing;

    public PgListenSession(Vertx vertx, PgListenOptions settings, Connector connector,
                           BiFunction<PgConnection, Attempt, Future<Void>> listen,
                           Function<Attempt, Future<Void>> recoverBatch, Runnable initialized) {
        this.vertx = vertx;
        this.settings = settings;
        this.connector = connector;
        this.listen = listen;
        this.recoverBatch = recoverBatch;
        this.initialized = initialized;
        this.probe = new PgWriterProbe(vertx, settings);
    }

    public boolean ready() { return ready; }
    public boolean reconnecting() { return reconnect != -1; }

    public synchronized Future<Void> start() {
        if (closed) return Future.failedFuture(new IllegalStateException("LISTEN session is closed"));
        if (reconnecting()) return Future.failedFuture(new IllegalStateException("LISTEN reconnect pending"));
        if (attempt != null) return starting;
        var owner = new Attempt();
        attempt = owner;
        owner.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.initialization());
        starting = Future.succeededFuture().compose(ignored -> Objects.requireNonNull(connector.open()))
            .compose(socket -> attach(owner, Objects.requireNonNull(socket)))
            .timeout(settings.connect(), TimeUnit.MILLISECONDS)
            .compose(socket -> probe.check(socket))
            .compose(identity -> {
                owner.requireCurrent();
                owner.identity = identity;
                return Objects.requireNonNull(listen.apply(owner.connection, owner));
            }).timeout(settings.initialization(), TimeUnit.MILLISECONDS)
            .compose(ignored -> {
                owner.requireCurrent();
                owner.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.catchUp());
                return Objects.requireNonNull(recoverBatch.apply(owner))
                    .compose(done -> verify(owner)).timeout(settings.catchUp(), TimeUnit.MILLISECONDS);
            }).map(ignored -> {
                synchronized (this) {
                    owner.requireCurrent();
                    owner.deadline = 0;
                    owner.timer = vertx.setPeriodic(settings.interval(), tick -> check(owner));
                    ready = true;
                    initialized.run();
                    failures = 0;
                }
                return (Void) null;
            }).andThen(outcome -> {
                if (outcome.failed()) retire(owner, outcome.cause());
            });
        return starting;
    }

    private synchronized Future<PgConnection> attach(Attempt owner, PgConnection connection) {
        if (!owner.current()) {
            return connection.close().onFailure(error -> logger.warn("Late LISTEN close failed", error))
                .compose(done -> Future.failedFuture(new IllegalStateException("Late LISTEN connection")));
        }
        owner.connection = connection;
        connection.exceptionHandler(error -> retire(owner, error));
        connection.closeHandler(done -> retire(owner, new IllegalStateException("LISTEN connection closed")));
        return Future.succeededFuture(connection);
    }

    private Future<Void> verify(Attempt owner) {
        owner.requireCurrent();
        return probe.check(owner.connection).map(identity -> {
            owner.requireCurrent();
            if (!owner.identity.equals(identity)) throw new IllegalStateException("Writer generation changed");
            return null;
        });
    }

    private synchronized void check(Attempt owner) {
        if (!owner.current() || !owner.probeInFlight.isComplete()) return;
        owner.probeInFlight = Future.succeededFuture().compose(done -> verify(owner))
            .andThen(result -> {
                if (result.failed()) retire(owner, result.cause());
            });
    }

    private synchronized void retire(Attempt owner, Throwable cause) {
        if (attempt != owner || closed) return;
        ready = false;
        attempt = null;
        if (owner.timer != -1) vertx.cancelTimer(owner.timer);
        long delay = settings.delay(failures);
        failures = Math.min(22, failures + 1);
        logger.warn("LISTEN session retired. Retrying in {} ms", delay, cause);
        if (owner.connection != null) {
            Future<Void> retired = Future.succeededFuture().compose(done -> owner.connection.close())
                .timeout(settings.connect(), TimeUnit.MILLISECONDS)
                .onFailure(error -> logger.warn("Retired LISTEN close failed", error));
            cleanup = cleanup.succeeded() ? retired : Future.join(cleanup, retired).mapEmpty();
        }
        reconnect = vertx.setTimer(delay, timer -> {
            synchronized (this) {
                if (closed || reconnect != timer) return;
                reconnect = -1;
                start().onFailure(error -> logger.debug("LISTEN retry failed", error));
            }
        });
    }

    public Future<Void> close() {
        return close(connection -> CloseSteps.after(Future.succeededFuture(), logger)
            .then("unlisten", () -> connection.query("UNLISTEN *").execute()
                .timeout(settings.probe(), TimeUnit.MILLISECONDS).mapEmpty())
            .then("listen connection", () -> connection.close().timeout(settings.connect(), TimeUnit.MILLISECONDS))
            .result());
    }

    /** The owner can supply channel-specific UNLISTEN and connection cleanup. */
    public synchronized Future<Void> close(Function<PgConnection, Future<Void>> shutdown) {
        if (closing != null) return closing;
        closed = true;
        ready = false;
        if (reconnect != -1) vertx.cancelTimer(reconnect);
        reconnect = -1;
        var owner = attempt;
        attempt = null;
        if (owner != null && owner.timer != -1) vertx.cancelTimer(owner.timer);
        Future<Void> stopped = owner == null || owner.connection == null ? cleanup
            : Future.join(cleanup, Future.succeededFuture().compose(v -> shutdown.apply(owner.connection))).mapEmpty();
        // Start and probe failures belong to their own callers. Observe their bounded
        // completion before releasing the HTTP client, preserving all cleanup failures.
        Future<Void> observed = owner == null || starting == null ? Future.succeededFuture()
            : Future.join(starting, owner.probeInFlight).transform(result -> {
                if (result.failed()) logger.debug("LISTEN operation ended during shutdown", result.cause());
                return Future.succeededFuture();
            });
        closing = CloseSteps.after(Future.join(stopped, observed), logger)
            .then("writer status client", probe::close).result();
        return closing;
    }
}
