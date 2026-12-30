package dev.mars.peegeeq.db.connection;

/*
 * Copyright 2026 Mark Andrew Ray-Smith Cityline Ltd
 */

import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.db.config.PgConnectionConfig;
import dev.mars.peegeeq.db.config.PgPoolConfig;
import dev.mars.peegeeq.db.resilience.CircuitBreakerManager;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxException;
import io.vertx.core.http.ConnectionPoolTooBusyException;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Timeout(30)
class PgPoolAvailabilityIntegrationTest {
    private static final String SERVICE = "availability";
    private static PostgreSQLContainer postgres;
    private PgConnectionManager manager;
    private CircuitBreaker breaker;

    @BeforeAll
    static void startPostgres() {
        postgres = PostgreSQLTestConstants.createStandardContainer();
        postgres.start();
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) postgres.stop();
    }

    @BeforeEach
    void setUp(Vertx vertx) {
        var properties = new Properties();
        properties.setProperty("peegeeq.circuit-breaker.enabled", "true");
        properties.setProperty("peegeeq.circuit-breaker.permitted-calls-in-half-open-state", "1");
        var breakers = new CircuitBreakerManager(
            new PeeGeeQConfiguration("default", properties).getCircuitBreakerConfig(), null);
        manager = new PgConnectionManager(vertx, null, null, null, breakers);
        breaker = breakers.getCircuitBreaker("db.pool." + SERVICE);
    }

    private Pool pool(int waiters) {
        var connection = new PgConnectionConfig.Builder()
            .host(postgres.getHost()).port(postgres.getFirstMappedPort())
            .database(postgres.getDatabaseName()).username(postgres.getUsername())
            .password(postgres.getPassword()).schema("public").build();
        var config = new PgPoolConfig.Builder().shared(false).maxSize(1)
            .maxWaitQueueSize(waiters).connectionTimeout(Duration.ofSeconds(1)).build();
        return manager.getOrCreateReactivePool(SERVICE, connection, config);
    }

    @AfterEach
    void tearDown(VertxTestContext context) {
        TestCleanup.run(() -> manager == null ? Future.succeededFuture() : manager.close())
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @ParameterizedTest
    @CsvSource({"23505,true,false", "22012,false,false", "40001,true,false", "57014,true,false",
        "25006,false,false", "25006,true,true", "08006,false,true", "57P03,true,true",
        "53100,true,true", "53200,false,true", "53300,true,true"})
    void sqlFailurePropagatesAndMeasuresReachability(String state, boolean writer, boolean outage,
                                                    VertxTestContext context) {
        pool(1);
        Function<SqlConnection, Future<Void>> statement = connection ->
            connection.query("do $$ begin raise sqlstate '" + state + "'; end $$").execute().mapEmpty();
        var result = writer ? manager.withTransaction(SERVICE, statement) : manager.withConnection(SERVICE, statement);
        result.onComplete(context.failing(failure -> context.verify(() -> {
            assertEquals(state, assertInstanceOf(PgException.class, failure).getSqlState());
            assertEquals(outage ? 1 : 0, breaker.getMetrics().getNumberOfFailedCalls());
            assertEquals(outage ? 0 : 1, breaker.getMetrics().getNumberOfSuccessfulCalls());
            context.completeNow();
        })));
    }

    @Test
    void wrappedServerRejectionKeepsOriginalFailure(VertxTestContext context) {
        pool(1);
        manager.withTransaction(SERVICE, connection ->
            connection.query("do $$ begin raise sqlstate '53300'; end $$").execute()
                .transform(result -> Future.failedFuture(new IllegalStateException(result.cause()))))
            .onComplete(context.failing(failure -> context.verify(() -> {
                var wrapper = assertInstanceOf(IllegalStateException.class, failure);
                assertEquals("53300", assertInstanceOf(PgException.class, wrapper.getCause()).getSqlState());
                assertEquals(1, breaker.getMetrics().getNumberOfFailedCalls());
                context.completeNow();
            })));
    }

    static Stream<Arguments> callerFailures() {
        var thrown = new IllegalArgumentException();
        Function<SqlConnection, Future<Void>> throwing = connection -> { throw thrown; };
        Function<SqlConnection, Future<Void>> missing = connection -> null;
        return Stream.of(Arguments.of(throwing, thrown), Arguments.of(missing, null),
            rejection(new IllegalStateException()), rejection(new CancellationException()),
            rejection(new TimeoutException()), rejection(new VertxException("Caller rejected work")));
    }

    private static Arguments rejection(Throwable failure) {
        Function<SqlConnection, Future<Void>> reject = connection -> Future.failedFuture(failure);
        return Arguments.of(reject, failure);
    }

    @ParameterizedTest
    @MethodSource("callerFailures")
    void callerFailuresDoNotConsumeHalfOpenProbes(Function<SqlConnection, Future<Void>> work,
                                                 Throwable expected, VertxTestContext context) {
        pool(1);
        breaker.transitionToOpenState();
        breaker.transitionToHalfOpenState();
        manager.withTransaction(SERVICE, work).transform(outcome -> {
            if (expected == null) assertInstanceOf(NullPointerException.class, outcome.cause());
            else assertSame(expected, outcome.cause());
            assertEquals(0, breaker.getMetrics().getNumberOfBufferedCalls());
            assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.getState());
            return manager.withConnection(SERVICE, connection -> connection.query("SELECT 1").execute());
        }).onComplete(context.succeeding(rows -> context.verify(() -> {
            assertEquals(1, rows.iterator().next().getInteger(0));
            assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());
            context.completeNow();
        })));
    }

    @ParameterizedTest
    @CsvSource({"0,false", "1,true"})
    void queueRejectionIsDistinctFromConnectionDeadline(int waiters, boolean deadline, VertxTestContext context) {
        pool(waiters).getConnection().compose(held ->
            manager.withConnection(SERVICE, connection -> connection.query("SELECT 1").execute())
                .transform(outcome -> {
                    if (deadline) {
                        assertInstanceOf(VertxException.class, outcome.cause());
                        assertFalse(outcome.cause() instanceof ConnectionPoolTooBusyException);
                    } else {
                        assertInstanceOf(ConnectionPoolTooBusyException.class, outcome.cause());
                    }
                    assertEquals(deadline ? 1 : 0, breaker.getMetrics().getNumberOfFailedCalls());
                    assertEquals(0, breaker.getMetrics().getNumberOfSuccessfulCalls());
                    return Future.<Void>succeededFuture();
                }).transform(TestCleanup.cleanup(held::close)))
            .onSuccess(v -> context.completeNow()).onFailure(context::failNow);
    }
}
