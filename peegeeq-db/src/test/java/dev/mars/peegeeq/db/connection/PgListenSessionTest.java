package dev.mars.peegeeq.db.connection;

import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgListenSessionTest {
    private PgListenOptions options(String... pairs) {
        var properties = new Properties();
        for (int i = 0; i < pairs.length; i += 2) properties.setProperty("peegeeq.database." + pairs[i], pairs[i+1]);
        return PgListenOptions.from(new PeeGeeQConfiguration("default", properties));
    }

    @ParameterizedTest
    @ValueSource(strings = {"listen.probe-timeout-ms", "listen.probe-interval-ms", "listen.connect-timeout-ms",
        "listen.initialization-timeout-ms", "listen.catch-up-timeout-ms", "listen.replay-poll-interval-ms",
        "listen.reconnect-max-delay-ms", "listen.port", "eligibility.auth-reference", "eligibility.url"})
    void invalidSettingsAreRejected(String name) {
        assertThrows(IllegalArgumentException.class, () -> options(name, "0"));
    }

    @Test void shutdownObservesAnOutstandingConnect(Vertx vertx, VertxTestContext context) {
        var pending = Promise.<io.vertx.pgclient.PgConnection>promise();
        var session = new PgListenSession(vertx, options(), pending::future,
            (connection, owner) -> Future.failedFuture(new AssertionError("Unexpected LISTEN")),
            owner -> Future.failedFuture(new AssertionError("Unexpected replay")), () -> {});
        var start = session.start();
        var stop = session.close();
        boolean returnedEarly = stop.isComplete();
        var error = new IllegalStateException("Connect cancelled");
        pending.fail(error);
        stop.compose(v -> start).onComplete(context.failing(failure -> context.verify(() -> {
            assertSame(error, failure);
            assertFalse(returnedEarly, "Shutdown returned before the connector settled");
            assertFalse(session.ready());
            assertFalse(session.reconnecting());
            context.completeNow();
        })));
    }

    @Test void retriesContinuePastFiveAndStopOnClose(Vertx vertx, VertxTestContext context) {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var seventh = Promise.<Void>promise();
        var session = new PgListenSession(vertx, options("listen.reconnect-max-delay-ms", "20"), () -> {
            if (calls.incrementAndGet() == 7) vertx.runOnContext(ignored -> seventh.tryComplete());
            return Future.failedFuture(new IllegalStateException("offline"));
        }, (connection, attempt) -> Future.succeededFuture(), attempt -> Future.succeededFuture(), () -> {});
        session.start().transform(first -> {
            assertInstanceOf(IllegalStateException.class, first.cause());
            return seventh.future().timeout(5, java.util.concurrent.TimeUnit.SECONDS);
        }).compose(v -> session.close()).compose(v -> session.start())
            .onComplete(context.failing(error -> context.verify(() -> {
                assertInstanceOf(IllegalStateException.class, error);
                assertTrue(error.getMessage().contains("closed"));
                assertTrue(calls.intValue() >= 7);
                assertFalse(session.ready());
                assertFalse(session.reconnecting());
                context.completeNow();
            })));
    }

    @Test void dedicatedEndpointDoesNotChangeThePoolEndpoint() {
        var original = new io.vertx.pgclient.PgConnectOptions().setHost("pool").setPort(6432);
        var settings = options("listen.host", "writer", "listen.port", "5432");
        var dedicated = settings.endpoint(original);
        assertEquals("writer", dedicated.getHost());
        assertEquals(5432, dedicated.getPort());
        assertEquals("pool", original.getHost());
        assertEquals(6432, original.getPort());
        assertEquals("pool", options().endpoint(original).getHost());
        assertThrows(IllegalArgumentException.class, () -> options("listen.host", "writer"));
        assertThrows(IllegalArgumentException.class, () -> options("listen.port", "5432"));
    }

    @Test void deadlinesAndBackoff() {
        assertThrows(IllegalArgumentException.class, () -> options("listen.probe-timeout-ms","5000"));
        assertThrows(IllegalArgumentException.class, () -> options("listen.connect-timeout-ms","10001"));
        assertThrows(IllegalArgumentException.class, () -> options("listen.replay-poll-interval-ms","30000"));
        var config = options("listen.reconnect-max-delay-ms", "3200");
        for (int attempt = 0; attempt < 100; attempt++) {
            long delay = config.delay(attempt);
            long base = attempt == 0 ? 1000 : attempt == 1 ? 2000 : 3200;
            assertTrue(delay >= base * 0.8 && delay <= base);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"profile", "clusterId", "incarnation", "nodeId", "operationId", "generation",
        "policyRevision", "controlName", "leaseHolder", "number"})
    void malformedOrMismatchedWriterFails(String field) {
        var settings = options("eligibility.url","https://localhost/writer", "eligibility.auth-reference","token",
            "eligibility.cluster-id","cluster", "eligibility.incarnation","first", "eligibility.profile","B");
        JsonObject generation = new JsonObject().put("controlName","peegeeq/pg/cluster/first/primary-lock")
            .put("generation",2).put("leaseHolder","session");
        var response = new JsonObject().put("profile","B").put("clusterId","cluster").put("incarnation","first")
            .put("nodeId","primary").put("generation",generation).put("policyRevision",1)
            .put("operationId",java.util.UUID.randomUUID().toString());
        assertEquals(2, PgWriterProbe.parse(settings, "primary", response).generation());
        switch (field) {
            case "number" -> generation.put("generation", 0);
            case "controlName", "leaseHolder" -> generation.put(field, "");
            default -> response.put(field, "wrong");
        }
        assertThrows(IllegalStateException.class, () -> PgWriterProbe.parse(settings, "primary", response));
    }

    @ParameterizedTest
    @ValueSource(strings = {"throw", "reject", "null", "empty", "timeout"})
    void connectFailureCannotReportReady(String mode, Vertx vertx, VertxTestContext context) {
        var session = new PgListenSession(vertx, options("listen.connect-timeout-ms", "75"), () -> switch (mode) {
            case "throw" -> throw new IllegalStateException("connect");
            case "reject" -> Future.failedFuture(new IllegalStateException("connect"));
            case "null" -> null;
            case "empty" -> Future.succeededFuture(null);
            default -> Promise.<io.vertx.pgclient.PgConnection>promise().future();
        }, (connection, attempt) -> Future.succeededFuture(), attempt -> Future.succeededFuture(), () -> {});
        session.start().transform(result -> {
            Class<? extends Throwable> expected = switch (mode) {
                case "timeout" -> java.util.concurrent.TimeoutException.class;
                case "null", "empty" -> NullPointerException.class;
                default -> IllegalStateException.class;
            };
            assertInstanceOf(expected, result.cause());
            assertFalse(session.ready());
            assertTrue(session.reconnecting());
            return session.close();
        }).onSuccess(done -> context.verify(() -> {
            assertFalse(session.reconnecting());
            context.completeNow();
        })).onFailure(context::failNow);
    }
}
