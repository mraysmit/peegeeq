package dev.mars.peegeeq.failover;

import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Coordinator-neutral contract for {@link PgClusterConfiguration} adapters: the cluster settings (plan §9.34, contract 3)
 * and the cluster parameters (plan §9.35, contract 2). Each case states one obligation of the port. Each adapter binds
 * this suite to its real service. Every failure of the port is a {@link PgClusterConfigurationException}.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public abstract class PgClusterConfigurationContract {
    protected static final List<String> MEMBERS = List.of("pg-node-1", "pg-node-2", "pg-node-3");
    protected static final PgClusterSettings FIRST = new PgClusterSettings(Duration.ofSeconds(30), Duration.ofSeconds(5),
        Duration.ofSeconds(3), Duration.ofSeconds(5));
    protected static final PgClusterSettings SECOND = new PgClusterSettings(Duration.ofSeconds(20), Duration.ofSeconds(2),
        Duration.ofSeconds(4), Duration.ofSeconds(3));
    protected static final PgClusterParameters FIRST_PARAMETERS = new PgClusterParameters(
        Map.of("max_connections", "150", "work_mem", "8MB"));
    /** A value with a single quote, a backslash, and a double quote must be stored and read back unchanged. */
    protected static final PgClusterParameters SECOND_PARAMETERS = new PgClusterParameters(
        Map.of("log_line_prefix", "it's a\\b \"q\" ", "work_mem", "16MB"));
    protected Vertx vertx;
    protected String incarnation;
    private final List<PgClusterConfiguration> opened = new ArrayList<>();

    /** Prepares the binding for one test. On completion the service accepts requests. */
    protected abstract Future<Void> prepareBinding();

    /** Frees binding resources. */
    protected abstract Future<Void> releaseBinding();

    /** Node configuration of this incarnation. Its request timeout bounds every request. */
    protected abstract PgNodeConfig nodeConfig(String nodeId);

    /** An adapter permitted to read and write both records. */
    protected abstract Future<PgClusterConfiguration> configuration(PgNodeConfig node);

    /** An adapter whose writes of the settings record the service rejects. Its reads of that record are permitted. */
    protected abstract Future<PgClusterConfiguration> writeRejectedConfiguration(PgNodeConfig node);

    /** An adapter whose requests are accepted and never answered. */
    protected abstract Future<PgClusterConfiguration> silentConfiguration(PgNodeConfig node);

    /** An adapter whose service cannot be reached. */
    protected abstract PgClusterConfiguration unreachableConfiguration(PgNodeConfig node);

    /** Stores a raw value as the settings record of this incarnation without the port. */
    protected abstract Future<Void> storeExternally(String value);

    /** Stores a raw value as the parameters record of this incarnation without the port. */
    protected abstract Future<Void> storeParametersExternally(String value);

    @BeforeEach
    public void setUpContract(Vertx vertx, VertxTestContext context) {
        this.vertx = vertx;
        incarnation = "inc-" + UUID.randomUUID();
        prepareBinding().onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @AfterEach
    public void tearDownContract(VertxTestContext context) {
        Future.join(opened.stream().map(PgClusterConfiguration::close).toList())
            .transform(closed -> releaseBinding().compose(ignored -> closed.succeeded()
                ? Future.<Void>succeededFuture() : Future.<Void>failedFuture(closed.cause())))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- read, create, update

    @Test public void anAbsentRecordReadsAsEmpty(VertxTestContext context) {
        authorised().compose(PgClusterConfiguration::read)
            .onSuccess(read -> context.verify(() -> {
                assertEquals(Optional.empty(), read, "No record was written, so none may be read");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test public void aCreatedRecordIsReadBackWithItsRevision(VertxTestContext context) {
        authorised().compose(writer -> writer.create(FIRST).compose(created -> {
            assertEquals(FIRST, created.settings());
            assertTrue(created.revision() > 0, "A stored record has a positive revision");
            return authorised().compose(PgClusterConfiguration::read).map(read -> {
                assertEquals(Optional.of(created), read, "Another adapter must read the created record");
                return null;
            });
        })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test public void aSecondCreateIsRefusedAndChangesNothing(VertxTestContext context) {
        authorised().compose(writer -> writer.create(FIRST).compose(created -> writer.create(SECOND).transform(second -> {
            refused(second, "A second create replaced an existing record");
            return writer.read();
        }).map(read -> {
            assertEquals(Optional.of(created), read, "A refused create changed the record");
            return null;
        }))).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test public void aSecondCreateWithEqualSettingsIsRefused(VertxTestContext context) {
        // A create states that no record exists; equal settings do not make an existing record new.
        authorised().compose(writer -> writer.create(FIRST).compose(created -> writer.create(FIRST).transform(second -> {
            refused(second, "A second create of equal settings was reported as a new record");
            return writer.read();
        }).map(read -> {
            assertEquals(Optional.of(created), read, "A refused create changed the record");
            return null;
        }))).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test public void anUpdateAtTheReadRevisionReplacesTheSettings(VertxTestContext context) {
        authorised().compose(writer -> writer.create(FIRST).compose(created -> writer.update(created, SECOND)
            .compose(updated -> {
                assertEquals(SECOND, updated.settings());
                assertTrue(updated.revision() > created.revision(), "An update must advance the revision");
                return writer.read().map(read -> {
                    assertEquals(Optional.of(updated), read);
                    return null;
                });
            }))).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test public void anUpdateFromAnOlderReadIsRefusedAndChangesNothing(VertxTestContext context) {
        // Two editors read the same record. The first update wins; the second is refused.
        var third = new PgClusterSettings(Duration.ofSeconds(40), Duration.ofSeconds(5), Duration.ofSeconds(3),
            Duration.ofSeconds(5));
        authorised().compose(first -> first.create(FIRST).compose(created -> first.update(created, SECOND)
            .compose(updated -> authorised().compose(second -> second.update(created, third).transform(stale -> {
                refused(stale, "An update from an older read replaced a newer record");
                return second.read();
            })).map(read -> {
                assertEquals(Optional.of(updated), read, "A refused update changed the record");
                return null;
            })))).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test public void anUpdateOfARecordThatDoesNotExistIsRefused(VertxTestContext context) {
        authorised().compose(writer -> writer.update(new PgClusterSettingsRecord(1, FIRST), SECOND).transform(update -> {
            refused(update, "An update created a record that did not exist");
            return writer.read();
        })).onSuccess(read -> context.verify(() -> {
            assertEquals(Optional.empty(), read, "A refused update stored a record");
            context.completeNow();
        })).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- stored values that are not cluster settings

    @Test public void aMalformedStoredValueFailsTheRead(VertxTestContext context) {
        failsTheRead("not-json", context);
    }

    @Test public void aStoredValueThatBreaksTheTimingRuleFailsTheRead(VertxTestContext context) {
        // loop + 2 x retry = 31 s exceeds the 30 s TTL. The value is refused, not adjusted (OD-66).
        failsTheRead(FIRST.toJson().put("loopIntervalMillis", 25_000L).put("stopTimeoutMillis", 1_000L).encode(), context);
    }

    @Test public void aStoredValueWithAnUnknownFieldFailsTheRead(VertxTestContext context) {
        failsTheRead(FIRST.toJson().put("watchdogMode", "required").encode(), context);
    }

    @Test public void aStoredValueWithAMissingFieldFailsTheRead(VertxTestContext context) {
        JsonObject value = FIRST.toJson();
        value.remove("stopTimeoutMillis");
        failsTheRead(value.encode(), context);
    }

    // ---------------------------------------------------------------- failures

    @Test public void aWriteThatTheServiceRejectsFailsAndStoresNothing(VertxTestContext context) {
        writeRejectedConfiguration(nodeConfig("pg-node-1")).map(this::track)
            .compose(rejected -> rejected.create(FIRST).transform(create -> {
                refused(create, "A rejected write was reported as stored");
                return rejected.read();
            })).onSuccess(read -> context.verify(() -> {
                assertEquals(Optional.empty(), read, "A rejected write stored a record");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test public void anUnansweredServiceFailsEveryOperationWithinTheRequestDeadline(VertxTestContext context) {
        long started = System.nanoTime();
        silentConfiguration(nodeConfig("pg-node-1")).map(this::track).compose(silent -> silent.read()
            .transform(read -> refused(read, "An unanswered read returned settings"))
            .compose(ignored -> silent.create(FIRST).transform(create -> refused(create,
                "An unanswered create was reported as stored")))
            .compose(ignored -> silent.update(new PgClusterSettingsRecord(1, FIRST), SECOND).transform(update -> refused(
                update, "An unanswered update was reported as stored"))))
            .onSuccess(ignored -> context.verify(() -> {
                // Each request is bounded by the request deadline; a write may need a write and a read back.
                assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(15), "The request deadline was not honoured");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test public void anUnreachableServiceFailsEveryOperation(VertxTestContext context) {
        var unreachable = track(unreachableConfiguration(nodeConfig("pg-node-1")));
        unreachable.read().transform(read -> refused(read, "An unreachable service returned settings"))
            .compose(ignored -> unreachable.create(FIRST).transform(create -> refused(create,
                "A create to an unreachable service was reported as stored")))
            .compose(ignored -> unreachable.update(new PgClusterSettingsRecord(1, FIRST), SECOND).transform(update ->
                refused(update, "An update to an unreachable service was reported as stored")))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- cluster parameters: read, create, update

    @Test public void anAbsentParametersRecordReadsAsEmpty(VertxTestContext context) {
        authorised().compose(PgClusterConfiguration::readParameters)
            .onSuccess(read -> context.verify(() -> {
                assertEquals(Optional.empty(), read, "No parameters were written, so none may be read");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test public void aCreatedParametersRecordIsReadBackWithItsRevision(VertxTestContext context) {
        authorised().compose(writer -> writer.createParameters(SECOND_PARAMETERS).compose(created -> {
            assertEquals(SECOND_PARAMETERS, created.parameters());
            assertTrue(created.revision() > 0, "A stored record has a positive revision");
            return authorised().compose(PgClusterConfiguration::readParameters).map(read -> {
                assertEquals(Optional.of(created), read,
                    "Another adapter must read the created parameters, quotes and backslashes included");
                return null;
            });
        })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test public void aSecondParametersCreateIsRefusedAndChangesNothing(VertxTestContext context) {
        authorised().compose(writer -> writer.createParameters(FIRST_PARAMETERS).compose(created ->
            writer.createParameters(SECOND_PARAMETERS).transform(second -> {
                refused(second, "A second create replaced existing parameters");
                return writer.readParameters();
            }).map(read -> {
                assertEquals(Optional.of(created), read, "A refused create changed the parameters");
                return null;
            }))).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test public void aParametersUpdateAtTheReadRevisionReplacesTheParameters(VertxTestContext context) {
        authorised().compose(writer -> writer.createParameters(FIRST_PARAMETERS).compose(created ->
            writer.updateParameters(created, SECOND_PARAMETERS).compose(updated -> {
                assertEquals(SECOND_PARAMETERS, updated.parameters());
                assertTrue(updated.revision() > created.revision(), "An update must advance the revision");
                return writer.readParameters().map(read -> {
                    assertEquals(Optional.of(updated), read);
                    return null;
                });
            }))).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test public void aParametersUpdateFromAnOlderReadIsRefusedAndChangesNothing(VertxTestContext context) {
        // Two editors read the same record. The first update wins; the second is refused.
        var third = new PgClusterParameters(Map.of("work_mem", "32MB"));
        authorised().compose(first -> first.createParameters(FIRST_PARAMETERS).compose(created ->
            first.updateParameters(created, SECOND_PARAMETERS).compose(updated -> authorised().compose(second ->
                second.updateParameters(created, third).transform(stale -> {
                    refused(stale, "An update from an older read replaced newer parameters");
                    return second.readParameters();
                })).map(read -> {
                    assertEquals(Optional.of(updated), read, "A refused update changed the parameters");
                    return null;
                })))).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test public void aParametersUpdateOfARecordThatDoesNotExistIsRefused(VertxTestContext context) {
        authorised().compose(writer -> writer.updateParameters(new PgClusterParametersRecord(1, FIRST_PARAMETERS),
                SECOND_PARAMETERS).transform(update -> {
            refused(update, "An update created parameters that did not exist");
            return writer.readParameters();
        })).onSuccess(read -> context.verify(() -> {
            assertEquals(Optional.empty(), read, "A refused update stored parameters");
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test public void theSettingsAndTheParametersAreSeparateRecords(VertxTestContext context) {
        // Each record has its own key and revision: writing one neither creates nor changes the other (OD-69).
        authorised().compose(writer -> writer.create(FIRST).compose(settings -> writer.readParameters()
            .compose(noParameters -> {
                assertEquals(Optional.empty(), noParameters, "Creating the settings created a parameters record");
                return writer.createParameters(FIRST_PARAMETERS);
            })
            .compose(parameters -> writer.updateParameters(parameters, SECOND_PARAMETERS))
            .compose(updated -> writer.read().map(read -> {
                assertEquals(Optional.of(settings), read, "Writing the parameters changed the settings record");
                return null;
            })))).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- stored values that are not cluster parameters

    @Test public void aMalformedStoredParametersValueFailsTheRead(VertxTestContext context) {
        failsTheParametersRead("not-json", context);
    }

    @Test public void aStoredParametersValueWithADeniedNameFailsTheRead(VertxTestContext context) {
        // The supervisor sets synchronous_standby_names itself; a stored value that sets it is refused, not ignored.
        failsTheParametersRead(new JsonObject().put("parameters", new JsonObject()
            .put("synchronous_standby_names", "*")).encode(), context);
    }

    @Test public void aStoredParametersValueWithANonStringValueFailsTheRead(VertxTestContext context) {
        failsTheParametersRead(new JsonObject().put("parameters", new JsonObject().put("work_mem", 8)).encode(), context);
    }

    // ---------------------------------------------------------------- cluster parameters: failures

    @Test public void anUnansweredServiceFailsEveryParametersOperationWithinTheRequestDeadline(VertxTestContext context) {
        long started = System.nanoTime();
        silentConfiguration(nodeConfig("pg-node-1")).map(this::track).compose(silent -> silent.readParameters()
            .transform(read -> refused(read, "An unanswered read returned parameters"))
            .compose(ignored -> silent.createParameters(FIRST_PARAMETERS).transform(create -> refused(create,
                "An unanswered create was reported as stored")))
            .compose(ignored -> silent.updateParameters(new PgClusterParametersRecord(1, FIRST_PARAMETERS),
                SECOND_PARAMETERS).transform(update -> refused(update, "An unanswered update was reported as stored"))))
            .onSuccess(ignored -> context.verify(() -> {
                // Each request is bounded by the request deadline; a write may need a write and a read back.
                assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(15), "The request deadline was not honoured");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test public void anUnreachableServiceFailsEveryParametersOperation(VertxTestContext context) {
        var unreachable = track(unreachableConfiguration(nodeConfig("pg-node-1")));
        unreachable.readParameters().transform(read -> refused(read, "An unreachable service returned parameters"))
            .compose(ignored -> unreachable.createParameters(FIRST_PARAMETERS).transform(create -> refused(create,
                "A create to an unreachable service was reported as stored")))
            .compose(ignored -> unreachable.updateParameters(new PgClusterParametersRecord(1, FIRST_PARAMETERS),
                SECOND_PARAMETERS).transform(update ->
                    refused(update, "An update to an unreachable service was reported as stored")))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- helpers

    protected Future<PgClusterConfiguration> authorised() {
        return configuration(nodeConfig("pg-node-1")).map(this::track);
    }

    protected PgClusterConfiguration track(PgClusterConfiguration configuration) {
        opened.add(configuration);
        return configuration;
    }

    private void failsTheRead(String value, VertxTestContext context) {
        storeExternally(value).compose(ignored -> authorised()).compose(PgClusterConfiguration::read)
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgClusterConfigurationException.class, failure);
                context.completeNow();
            })));
    }

    private void failsTheParametersRead(String value, VertxTestContext context) {
        storeParametersExternally(value).compose(ignored -> authorised()).compose(PgClusterConfiguration::readParameters)
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgClusterConfigurationException.class, failure);
                context.completeNow();
            })));
    }

    /** The outcome failed with the port's exception. The next step follows through {@code compose}. */
    protected static Future<Void> refused(AsyncResult<?> outcome, String message) {
        assertTrue(outcome.failed(), message);
        assertInstanceOf(PgClusterConfigurationException.class, outcome.cause());
        return Future.succeededFuture();
    }
}
