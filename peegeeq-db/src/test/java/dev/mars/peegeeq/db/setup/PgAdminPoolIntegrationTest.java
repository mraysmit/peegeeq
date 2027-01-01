package dev.mars.peegeeq.db.setup;

import dev.mars.peegeeq.api.database.DatabaseConfig;
import dev.mars.peegeeq.db.BaseIntegrationTest;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import java.util.Properties;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.INTEGRATION)
class PgAdminPoolIntegrationTest extends BaseIntegrationTest {
    private enum Failure { THROWS, REJECTS, MISSING }

    private DatabaseConfig database(String name) {
        return new DatabaseConfig.Builder().host(getPostgres().getHost()).port(getPostgres().getFirstMappedPort())
                .databaseName(name).username(getPostgres().getUsername()).password(getPostgres().getPassword())
                .schema(configuration.getDatabaseConfig().getSchema()).build();
    }

    @ParameterizedTest
    @EnumSource(Failure.class)
    void failedTransactionReleasesItsSession(Failure mode, Vertx vertx, VertxTestContext context) {
        var admin = new PgAdminPool(vertx, configuration);
        var db = database(getPostgres().getDatabaseName());
        var error = new IllegalArgumentException("rejected");
        admin.withTransaction(db, connection -> {
            assertNotNull(connection.transaction());
            return switch (mode) {
                case THROWS -> throw error;
                case REJECTS -> Future.failedFuture(error);
                case MISSING -> null;
            };
        }).transform(outcome -> {
            if (mode == Failure.MISSING) assertInstanceOf(NullPointerException.class, outcome.cause());
            else assertSame(error, outcome.cause());
            return admin.withConnection(db, connection -> {
                assertNull(connection.transaction());
                return connection.query("SELECT current_database()").execute();
            });
        }).onComplete(context.succeeding(rows -> context.verify(() -> {
            assertEquals(db.getDatabaseName(), rows.iterator().next().getString(0));
            context.completeNow();
        })));
    }

    @Test
    void administrativeLimitSpansPrivatePoolsAndReleasesExpiredWaiters(Vertx vertx, VertxTestContext context) {
        var settings = new Properties();
        settings.setProperty("peegeeq.database.pool.admin-max-size", "1");
        settings.setProperty("peegeeq.database.pool.connection-timeout-ms", "750");
        var admin = new PgAdminPool(vertx, new PeeGeeQConfiguration("default", settings));
        var db = database(getPostgres().getDatabaseName());
        admin.withConnection(db, first -> admin.withConnection(db, other -> other.query("SELECT 1").execute())
                .transform(outcome -> {
                    assertInstanceOf(TimeoutException.class, outcome.cause());
                    return first.query("SELECT 2").execute();
                }))
                .compose(rows -> admin.withConnection(db, next -> next.query("SELECT 3").execute()))
                .onComplete(context.succeeding(rows -> context.verify(() -> {
                    assertEquals(3, rows.iterator().next().getInteger(0));
                    context.completeNow();
                })));
    }

    @Test
    void closeDrainsQueuedWorkAfterFailureAndRefusesNewRequests(Vertx vertx, VertxTestContext context) {
        var settings = new Properties();
        settings.setProperty("peegeeq.database.pool.admin-max-size", "1");
        var admin = new PgAdminPool(vertx, new PeeGeeQConfiguration("default", settings));
        var db = database(getPostgres().getDatabaseName());
        Promise<Void> release = Promise.promise();
        var expected = new IllegalStateException("transaction failed");
        Future<Void> first = admin.withTransaction(db, connection -> release.future())
                .transform(outcome -> {
                    assertSame(expected, outcome.cause());
                    return Future.succeededFuture();
                });
        Future<Integer> second = admin.withConnection(db, connection -> {
            assertFalse(admin.close().isComplete(), "The queued session still owns a pool");
            return connection.query("SELECT 2").execute().map(rows -> rows.iterator().next().getInteger(0));
        });
        Future<Void> closing = admin.close();
        Future<Void> refused = admin.withConnection(db, connection ->
                Future.failedFuture(new AssertionError("Late work reached PostgreSQL")))
                .transform(outcome -> {
                    assertInstanceOf(RejectedExecutionException.class, outcome.cause());
                    return Future.succeededFuture();
                });
        boolean pending = !closing.isComplete();
        release.fail(expected);
        Future.join(first, second, closing, refused)
                .onComplete(context.succeeding(done -> context.verify(() -> {
                    assertTrue(pending, "Close completed before the transaction settled");
                    assertEquals(2, second.result());
                    assertSame(closing, admin.close());
                    context.completeNow();
                })));
    }

    @Test
    void missingDatabasePreservesServerRejection(Vertx vertx, VertxTestContext context) {
        new PgAdminPool(vertx, configuration).withConnection(database("missing_" + System.nanoTime()),
                connection -> Future.failedFuture(new AssertionError("Unexpected connection")))
            .onComplete(context.failing(error -> context.verify(() -> {
                assertEquals("3D000", assertInstanceOf(PgException.class, error).getSqlState());
                context.completeNow();
            })));
    }
}
