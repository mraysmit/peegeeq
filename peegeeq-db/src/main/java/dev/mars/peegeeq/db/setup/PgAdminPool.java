package dev.mars.peegeeq.db.setup;

import dev.mars.peegeeq.api.database.DatabaseConfig;
import dev.mars.peegeeq.api.lifecycle.CloseSteps;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.sqlclient.PoolOptions;
import java.util.ArrayDeque;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.RejectedExecutionException;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetClientOptions;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.SslMode;
import io.vertx.sqlclient.SqlConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.function.Function;

/** Short-lived pools for database setup and inspection, including targets without a running manager. */
public final class PgAdminPool {
    private static final Logger logger = LoggerFactory.getLogger(PgAdminPool.class);
    private final Vertx vertx;
    private final PoolOptions limits;
    private final ArrayDeque<Promise<Void>> waiting = new ArrayDeque<>();
    private int active;
    private Promise<Void> drained;

    public PgAdminPool(Vertx vertx, PeeGeeQConfiguration configuration) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.limits = Objects.requireNonNull(configuration, "configuration").getAdminPoolOptions();
    }

    public <T> Future<T> withConnection(DatabaseConfig database, Function<SqlConnection, Future<T>> work) {
        return execute(options(database), false, work);
    }

    <T> Future<T> withTransaction(DatabaseConfig database, Function<SqlConnection, Future<T>> work) {
        return execute(options(database), true, work);
    }

    // PostgreSQL CREATE DATABASE and DROP DATABASE must run outside a transaction.
    Future<Void> maintenance(PgConnectOptions options, Function<SqlConnection, Future<Void>> work) {
        return execute(options, false, work);
    }

    private static PgConnectOptions options(DatabaseConfig db) {
        return new PgConnectOptions()
                .setHost(db.getHost()).setPort(db.getPort()).setDatabase(db.getDatabaseName())
                .setUser(db.getUsername()).setPassword(db.getPassword())
                .setSslMode(db.isSslEnabled() ? SslMode.REQUIRE : SslMode.DISABLE);
    }

    // A private pool holds a single session. Bound their combined concurrency per setup service.
    private synchronized Future<Void> acquire() {
        if (drained != null) {
            return Future.failedFuture(new RejectedExecutionException("Administrative pool is closed"));
        }
        if (active < limits.getMaxSize()) {
            active++;
            return Future.succeededFuture();
        }
        if (limits.getMaxWaitQueueSize() >= 0 && waiting.size() >= limits.getMaxWaitQueueSize()) {
            return Future.failedFuture(new RejectedExecutionException("Administrative connection queue full"));
        }
        Promise<Void> waiter = Promise.promise();
        long timer = vertx.setTimer(limits.getConnectionTimeout(), ignored -> {
            synchronized (this) {
                if (!waiting.remove(waiter)) return;
            }
            waiter.fail(new TimeoutException("Administrative connection wait expired"));
        });
        waiting.addLast(waiter);
        return waiter.future().andThen(done -> vertx.cancelTimer(timer));
    }

    private void release() {
        Promise<Void> next;
        Promise<Void> finished;
        synchronized (this) {
            next = waiting.pollFirst();
            if (next == null) active--;
            finished = active == 0 ? drained : null;
        }
        if (next != null) next.complete();
        if (finished != null) finished.complete();
    }

    /** Refuse new work and wait for every admitted operation to close its private pool. */
    synchronized Future<Void> close() {
        if (drained == null) {
            drained = Promise.promise();
            if (active == 0) drained.complete();
        }
        return drained.future();
    }

    private <T> Future<T> execute(PgConnectOptions options, boolean transaction,
                                  Function<SqlConnection, Future<T>> work) {
        return Future.succeededFuture().compose(v -> acquire())
                .compose(v -> open(options, transaction, work).andThen(done -> release()));
    }

    private <T> Future<T> open(PgConnectOptions options, boolean transaction,
                               Function<SqlConnection, Future<T>> work) {
        return Future.succeededFuture().compose(ignored -> {
            var settings = new PoolOptions(limits).setMaxSize(1);
            var pool = PgBuilder.pool().with(settings)
                    .with(new NetClientOptions().setConnectTimeout(settings.getConnectionTimeout()))
                    .connectingTo(options).using(vertx).build();
            Function<SqlConnection, Future<T>> guarded = connection -> Future.succeededFuture()
                    .compose(v -> Objects.requireNonNull(work.apply(connection), "Missing admin operation Future"));
            Future<T> result = Future.succeededFuture().compose(v -> transaction
                    ? pool.withTransaction(guarded) : pool.withConnection(guarded));
            return CloseSteps.after(result, logger).then("administrative pool", pool::close)
                    .result().compose(v -> result);
        });
    }
}
