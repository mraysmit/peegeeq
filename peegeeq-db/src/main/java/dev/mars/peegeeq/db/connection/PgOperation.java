package dev.mars.peegeeq.db.connection;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.db.config.PgPoolConfig;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.VertxException;
import io.vertx.core.http.ConnectionPoolTooBusyException;
import io.vertx.pgclient.PgConnection;
import io.vertx.pgclient.PgException;
import io.vertx.pgclient.impl.codec.PgCodec;
import io.vertx.sqlclient.ClosedConnectionException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.codec.SocketConnectionBase;
import io.vertx.sqlclient.impl.pool.SqlConnectionPool;
import io.vertx.sqlclient.internal.SqlConnectionInternal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** One managed call. The timer, pool and caller can complete on different contexts. */
final class PgOperation<T> {
    private static final Logger logger = LoggerFactory.getLogger(PgOperation.class);
    private final String service;
    private final boolean writer;
    private final long timeout;
    private final long deadline;
    private final Promise<T> result = Promise.promise();
    private SqlConnection borrowed;
    private boolean acquiredConnection;
    private boolean committing;
    private boolean rollbackFailed;
    private Throwable primaryFailure;
    private Throwable expired;

    PgOperation(String service, PgPoolConfig config, boolean writer) {
        this.service = service;
        this.writer = writer;
        timeout = config.getOperationTimeout().toMillis();
        deadline = System.nanoTime() + config.getOperationTimeout().toNanos();
    }

    Future<T> run(Vertx vertx, Pool pool, Function<SqlConnection, Future<T>> work) {
        var timer = vertx.timer(timeout);
        timer.onSuccess(ignored -> expire()).onFailure(failure -> {
            if (!result.future().isComplete()) {
                logger.warn("Operation timer failed for service '{}'", service, failure);
                expire();
            }
        });
        AsyncLoop.repeatWhile(() -> {
            if (expired()) return Future.failedFuture(expired);
            return pool.getConnection().compose(this::acquired);
        }).compose(ignored -> {
            SqlConnection connection;
            synchronized (this) {
                if (expired()) return Future.<T>failedFuture(expired);
                connection = borrowed;
            }
            return work.apply(connection);
        }).transform(this::release).onComplete(this::finish);
        return result.future().andThen(ignored -> timer.cancel());
    }

    private synchronized Future<Boolean> acquired(SqlConnection connection) {
        if (expired()) return cleanup(connection::close, expired).map(false);
        // The periodic pool cleaner can run after the next checkout.
        if (aged(connection, true)) return discard(connection).map(true);
        acquiredConnection = true;
        borrowed = connection;
        return Future.succeededFuture(false);
    }

    synchronized boolean expired() {
        if (System.nanoTime() - deadline >= 0) expire();
        return expired != null;
    }

    synchronized Future<Void> checkDeadline() {
        return expired() ? Future.failedFuture(expired) : Future.succeededFuture();
    }

    synchronized Future<Void> checkBackend(boolean readOnly) {
        if (writer && readOnly) {
            return Future.failedFuture(new PgException(
                "Required writer transaction is read-only for service '" + service + "'", "ERROR", "25006", null));
        }
        return checkDeadline();
    }

    synchronized Future<Void> rollback(Step step, Throwable failure) {
        if (expired()) return Future.failedFuture(expired);
        primaryFailure = failure;
        return cleanup(() -> invoke(step).andThen(outcome -> {
            synchronized (this) {
                rollbackFailed = outcome.failed();
            }
        }), failure);
    }

    synchronized Future<Void> commit(Step step) {
        if (expired()) return Future.failedFuture(expired);
        committing = true;
        return invoke(step).transform(outcome -> {
            synchronized (this) {
                if (expired()) return Future.failedFuture(expired);
                committing = false;
            }
            return outcome.failed() ? Future.failedFuture(new PgCommitOutcomeUnknownException(outcome.cause()))
                : Future.succeededFuture();
        });
    }

    private synchronized void expire() {
        if (result.future().isComplete() || expired != null) return;
        var cause = new TimeoutException("Database operation for service '" + service + "' exceeded " + timeout + "ms");
        if (primaryFailure != null) {
            primaryFailure.addSuppressed(cause);
            expired = primaryFailure;
        } else {
            expired = committing ? new PgCommitOutcomeUnknownException(cause) : cause;
        }
        SqlConnection connection = borrowed;
        borrowed = null;
        if (connection != null) {
            // Cancellation travels on another socket. Never wait for its reply before removing this one.
            if (connection instanceof PgConnection pg) observe("cancel", invoke(pg::cancelRequest));
            observe("discard", discard(connection));
        }
        result.fail(expired);
    }

    private void observe(String action, Future<Void> cleanup) {
        cleanup.timeout(timeout, TimeUnit.MILLISECONDS).onFailure(failure -> {
            if (failure != expired) expired.addSuppressed(failure);
            logger.warn("Failed to {} expired database operation for service '{}'", action, service, failure);
        });
    }

    private synchronized Future<T> release(AsyncResult<T> outcome) {
        primaryFailure = outcome.cause();
        if (expired()) return Future.failedFuture(expired);
        SqlConnection connection = borrowed;
        if (connection == null) return outcome.succeeded()
            ? Future.succeededFuture(outcome.result()) : Future.failedFuture(outcome.cause());
        // Transfer ownership to close before a successful release can hand the socket to another caller.
        borrowed = null;
        boolean remove = rollbackFailed || aged(connection, false) || mustDiscard(outcome.cause());
        return cleanup(remove ? () -> discard(connection) : connection::close, outcome.cause()).map(outcome.result());
    }

    private synchronized void finish(AsyncResult<T> outcome) {
        if (expired()) {
            if (outcome.failed() && outcome.cause() != expired) {
                logger.warn("Database call ended after its deadline for service '{}'", service, outcome.cause());
            }
            return;
        }
        if (outcome.failed()) result.fail(outcome.cause());
        else result.complete(outcome.result());
    }

    boolean mustDiscard(Throwable failure) {
        return failure instanceof PgCommitOutcomeUnknownException || lostSession(sqlState(failure));
    }

    private boolean lostSession(String state) {
        return state != null && (state.startsWith("08") || "57P01".equals(state)
            || "57P02".equals(state) || "57P03".equals(state) || writer && "25006".equals(state));
    }

    enum Availability { AVAILABLE, UNAVAILABLE, INCONCLUSIVE }

    // A caller can fail independently of PostgreSQL. Only a server response proves
    // reachability, and only a managed deadline or transport failure proves an outage.
    synchronized Availability availability(Throwable failure) {
        if (failure == null) return Availability.AVAILABLE;
        if (expired != null) return Availability.UNAVAILABLE;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectionPoolTooBusyException || cause instanceof CancellationException) {
                return Availability.INCONCLUSIVE;
            }
            if (cause instanceof PgException pg) {
                String state = pg.getSqlState();
                if (state == null) return Availability.INCONCLUSIVE;
                return lostSession(state) || state.startsWith("53")
                    ? Availability.UNAVAILABLE : Availability.AVAILABLE;
            }
            if (cause instanceof ClosedConnectionException
                    || !acquiredConnection && (cause instanceof VertxException
                        || cause instanceof IOException || cause instanceof TimeoutException)) {
                return Availability.UNAVAILABLE;
            }
        }
        return Availability.INCONCLUSIVE;
    }

    static String sqlState(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof PgException pg) return pg.getSqlState();
        }
        return null;
    }

    // Vert.x 5.1.10 exposes no public per-lease eviction API. A logical close returns the
    // session to the pool. Closing the underlying socket triggers the pool's removal listener.
    private static boolean aged(SqlConnection connection, boolean checkout) {
        long now = System.currentTimeMillis();
        return connection instanceof SqlConnectionInternal sql
            && sql.unwrap() instanceof SqlConnectionPool.PooledConnection lease
            && (now >= lease.lifetimeEvictionTimestamp || checkout && now >= lease.idleEvictionTimestamp);
    }

    private static Future<Void> discard(SqlConnection connection) {
        return invoke(() -> {
            if (connection instanceof SqlConnectionInternal sql
                    && sql.unwrap().unwrap() instanceof SocketConnectionBase transport) {
                // PgEncoder.close sends Terminate but does not complete the close promise.
                // Start below the PostgreSQL codec so a frozen peer cannot retain a lease.
                var channel = transport.socket().channelHandlerContext().channel();
                if (!channel.isOpen()) return Future.succeededFuture();
                var codec = channel.pipeline().context(PgCodec.class);
                if (codec == null) {
                    return Future.failedFuture(new IllegalStateException("Missing PostgreSQL codec"));
                }
                Promise<Void> closed = Promise.promise();
                codec.close().addListener(done -> {
                    if (done.isSuccess()) closed.complete();
                    else closed.fail(done.cause());
                });
                return closed.future();
            }
            return Future.failedFuture(new IllegalStateException("Cannot discard PostgreSQL transport"));
        });
    }

    @FunctionalInterface
    interface Step { Future<Void> run(); }

    private static Future<Void> invoke(Step step) {
        return Future.succeededFuture().compose(ignored -> Objects.requireNonNull(step.run(), "Missing step future"));
    }

    static Future<Void> cleanup(Step step, Throwable primary) {
        return invoke(step).transform(outcome -> {
            if (outcome.failed()) {
                logger.warn("Database operation cleanup failed", outcome.cause());
                if (primary == null) return Future.failedFuture(outcome.cause());
                if (primary != outcome.cause()) primary.addSuppressed(outcome.cause());
            }
            return primary == null ? Future.succeededFuture() : Future.failedFuture(primary);
        });
    }
}
