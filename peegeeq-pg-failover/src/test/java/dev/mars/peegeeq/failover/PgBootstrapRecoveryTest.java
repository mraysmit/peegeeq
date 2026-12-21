package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgBootstrapRecoveryTest {
    private static final PgNodeConfig CONFIG = PgNodeConfig.defaults("orders", "first", "a", List.of("a", "b", "c"));
    private static final PgBootstrapRequest REQUEST = new PgBootstrapRequest("orders", "first", List.of("a", "b", "c"),
        "a", UUID.randomUUID().toString(), List.of("b", "c"));
    private static final Optional<PgClusterSettingsRecord> SETTINGS =
        Optional.of(new PgClusterSettingsRecord(7, CONFIG.clusterSettings()));
    @TempDir Path directory;

    private PgBootstrapRecovery recovery(long generation) {
        return new PgBootstrapRecovery(REQUEST,
            new PgControlRecord(CONFIG.controlName(), generation, 15, null, REQUEST.initialIntent()), PgFailoverMode.MANUAL);
    }

    @Test void onlyTheUnownedOriginalIntentWithUnchangedSettingsCanResume() {
        var intent = REQUEST.initialIntent();
        assertTrue(recovery(1).matches(CONFIG, SETTINGS));
        assertFalse(recovery(1).matches(CONFIG, Optional.empty()));
        var changed = new PgClusterSettings(Duration.ofSeconds(60), Duration.ofSeconds(5),
            Duration.ofSeconds(3), Duration.ofSeconds(5));
        assertFalse(recovery(1).matches(CONFIG, Optional.of(new PgClusterSettingsRecord(8, changed))));
        for (var observed : List.of(new PgControlRecord("other", 1, 15, null, intent),
                new PgControlRecord(CONFIG.controlName(), 1, 15, "owner", intent),
                new PgControlRecord(CONFIG.controlName(), 1, 15, null, intent.copy().put("phase", "SERVING")),
                new PgControlRecord(CONFIG.controlName(), 1, 15, null, intent.copy().put("writerNodeId", "b")),
                new PgControlRecord(CONFIG.controlName(), 1, 15, null, intent.copy().put("operationId", "other")),
                new PgControlRecord(CONFIG.controlName(), 1, 15, null, intent.copy().put("durabilityPolicy",
                    intent.getJsonObject("pendingDurabilityPolicy"))))) {
            assertFalse(new PgBootstrapRecovery(REQUEST, observed, PgFailoverMode.MANUAL).matches(CONFIG, SETTINGS));
        }
    }

    private PgBootstrapRecovery confirmed(String phase) {
        var intent = REQUEST.initialIntent().put("phase", phase);
        intent.put("durabilityPolicy", intent.remove("pendingDurabilityPolicy"));
        return new PgBootstrapRecovery(REQUEST,
            new PgControlRecord(CONFIG.controlName(), 1, 15, null, intent), PgFailoverMode.MANUAL);
    }

    @Test void confirmedPolicyMustMatchEveryOriginalField() {
        assertTrue(confirmed("WITHDRAWN").matches(CONFIG, SETTINGS));
        assertTrue(confirmed("SERVING").matches(CONFIG, SETTINGS));
        assertFalse(confirmed("PROMOTING").matches(CONFIG, SETTINGS));
        var intent = confirmed("WITHDRAWN").observed().intent();
        var changedRevision = intent.copy();
        changedRevision.getJsonObject("durabilityPolicy").put("revision", 2);
        var changedStandbys = intent.copy();
        changedStandbys.getJsonObject("durabilityPolicy").getJsonArray("requiredStandbyNodeIds").remove(0);
        for (var changed : List.of(changedRevision, changedStandbys, intent.copy().put("previousWriterNodeId", "b"),
                intent.copy().put("operationId", UUID.randomUUID().toString()),
                intent.copy().put("writerNodeId", "b"))) {
            var record = new PgControlRecord(CONFIG.controlName(), 1, 15, null, changed);
            assertFalse(new PgBootstrapRecovery(REQUEST, record, PgFailoverMode.MANUAL).matches(CONFIG, SETTINGS));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"WITHDRAWN", "SERVING"})
    void publicationNeedsTheMatchingClosedGrant(String phase, Vertx vertx, VertxTestContext context) {
        var recovery = confirmed(phase);
        PgLocalStateStore.open(vertx, directory, "a").compose(store -> record(store, 1, "publication")
            .compose(ignored -> store.matchesBootstrapHistory(recovery)).compose(found -> {
                assertFalse(found);
                return store.prepare(PgFailoverMode.MANUAL, 1, REQUEST.operationId(), 1);
            }).compose(prepared -> store.matchesBootstrapHistory(recovery).compose(found -> {
                assertFalse(found);
                return store.activate(prepared);
            })).compose(ignored -> store.matchesBootstrapHistory(recovery)).compose(found -> {
                assertFalse(found);
                return store.closeGrant();
            }).compose(ignored -> store.matchesBootstrapHistory(recovery)))
            .onSuccess(found -> context.verify(() -> {
                assertTrue(found);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aLostConfirmationReplyNeedsNoGrantAndWithdrawnIntent(Vertx vertx, VertxTestContext context) {
        PgLocalStateStore.open(vertx, directory, "a").compose(store -> record(store, 1, "complete")
            .compose(ignored -> store.matchesBootstrapHistory(confirmed("WITHDRAWN"))).compose(found -> {
                assertTrue(found);
                return store.matchesBootstrapHistory(confirmed("SERVING"));
            })).onSuccess(found -> context.verify(() -> {
                assertFalse(found);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mode", "generation", "operation", "revision", "genericStop", "pendingControl", "temporary"})
    void aClosedGrantCannotReplacePublicationEvidence(String fault, Vertx vertx, VertxTestContext context) {
        PgLocalStateStore.open(vertx, directory, "a").compose(store ->
            record(store, 1, fault.equals("genericStop") ? "complete" : "publication")
                .compose(ignored -> store.prepare(fault.equals("mode") ? PgFailoverMode.AUTOMATIC : PgFailoverMode.MANUAL,
                    fault.equals("generation") ? 2 : 1,
                    fault.equals("operation") ? UUID.randomUUID().toString() : REQUEST.operationId(),
                    fault.equals("revision") ? 2 : 1))
                .compose(ignored -> store.closeGrant())
                .compose(ignored -> fault.equals("temporary")
                    ? vertx.fileSystem().createFile(directory.resolve("grant.json.tmp").toString())
                    : Future.succeededFuture())
                .compose(ignored -> store.matchesBootstrapHistory(fault.equals("pendingControl")
                    ? recovery(1) : confirmed("SERVING"))))
            .onSuccess(found -> context.verify(() -> {
                assertFalse(found);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgLocalStateStore",
        message = "Node-local storage failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = io.vertx.core.json.DecodeException.class)
    void aCorruptGrantCannotCountAsAbsent(Vertx vertx, VertxTestContext context) {
        PgLocalStateStore.open(vertx, directory, "a").compose(store -> record(store, 1, "publication")
            .compose(ignored -> vertx.fileSystem().createFile(directory.resolve("grant.json").toString()))
            .compose(ignored -> store.matchesBootstrapHistory(confirmed("SERVING"))))
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgLocalStateException.class, failure);
                context.completeNow();
            })));
    }

    private PgBootstrapRecovery live(long generation) {
        return new PgBootstrapRecovery(REQUEST, new PgControlRecord(CONFIG.controlName(), generation, 15, "owner",
            confirmed("SERVING").observed().intent()), PgFailoverMode.MANUAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"coverage", "publication", "complete"})
    void aLiveWriterNeedsAnOpenGrantAndOnlyEarlierStops(String prior, Vertx vertx, VertxTestContext context) {
        var current = live(2);
        PgLocalStateStore.open(vertx, directory, "a").compose(store -> record(store, 1, prior)
            .compose(ignored -> record(store, 2, "missing"))
            .compose(ignored -> store.prepare(PgFailoverMode.MANUAL, 2, REQUEST.operationId(), 1))
            .compose(prepared -> store.matchesBootstrapHistory(current).compose(found -> {
                assertFalse(found);
                return store.activate(prepared);
            })).compose(ignored -> store.matchesBootstrapHistory(current)).compose(found -> {
                assertTrue(found);
                return store.closeGrant();
            }).compose(ignored -> store.matchesBootstrapHistory(current)))
            .onSuccess(found -> context.verify(() -> {
                assertFalse(found);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mode", "operation", "revision", "foreign", "unknown", "stop", "quarantine",
        "interruptedWrite", "changedRequest"})
    void inconsistentLiveEvidenceIsRefused(String fault, Vertx vertx, VertxTestContext context) {
        PgLocalStateStore.open(vertx, directory, "a").compose(store ->
            record(store, 1, fault.equals("stop") ? "complete" : "live-" + fault)
                .compose(ignored -> store.prepare(fault.equals("mode") ? PgFailoverMode.AUTOMATIC : PgFailoverMode.MANUAL,
                    1, fault.equals("operation") ? UUID.randomUUID().toString() : REQUEST.operationId(),
                    fault.equals("revision") ? 2 : 1))
                .compose(store::activate)
                .compose(ignored -> switch (fault) {
                    case "quarantine" -> store.quarantine("test");
                    case "interruptedWrite" -> vertx.fileSystem().createFile(directory.resolve("grant.json.tmp").toString());
                    default -> Future.<Void>succeededFuture();
                }).compose(ignored -> store.matchesBootstrapHistory(live(1))))
            .onSuccess(found -> context.verify(() -> {
                assertFalse(found);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aCoverageStopRequiresPublishedIntentAndTheMatchingClosedGrant(Vertx vertx, VertxTestContext context) {
        var serving = confirmed("SERVING");
        PgLocalStateStore.open(vertx, directory, "a").compose(store -> record(store, 1, "coverage")
            .compose(ignored -> store.matchesBootstrapHistory(serving)).compose(found -> {
                assertFalse(found);
                return store.prepare(PgFailoverMode.MANUAL, 1, REQUEST.operationId(), 1);
            }).compose(ignored -> store.closeGrant())
            .compose(ignored -> store.matchesBootstrapHistory(confirmed("WITHDRAWN"))).compose(found -> {
                assertFalse(found);
                return store.matchesBootstrapHistory(serving);
            })).onSuccess(found -> context.verify(() -> {
                assertTrue(found);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void everyGenerationNeedsTheSameRequestAndConfirmedEffects(Vertx vertx, VertxTestContext context) {
        PgLocalStateStore.open(vertx, directory, "a").compose(store ->
            store.matchesBootstrapHistory(recovery(1)).compose(found -> {
                assertFalse(found);
                return record(store, 1, "complete");
            }).compose(ignored -> store.matchesBootstrapHistory(recovery(1))).compose(found -> {
                assertTrue(found);
                return store.matchesBootstrapHistory(recovery(Long.MAX_VALUE));
            }).compose(found -> {
                assertFalse(found);
                return record(store, 2, "complete");
            }).compose(ignored -> store.matchesBootstrapHistory(recovery(2))).compose(found -> {
                assertTrue(found);
                return store.matchesBootstrapHistory(recovery(1));
            })).onSuccess(found -> context.verify(() -> {
                assertFalse(found);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @ParameterizedTest
    @ValueSource(strings = {"foreign", "missing", "unknown", "pending", "wrongEffect", "changedRequest",
        "wrongPolicy", "grant.json", "grant.json.tmp", "quarantine.json", "scheduled-restart.json.tmp",
        "receipts/extra.tmp"})
    void uncertainOrUnrelatedHistoryIsRefused(String fault, Vertx vertx, VertxTestContext context) {
        PgLocalStateStore.open(vertx, directory, "a").compose(store -> record(store, 1, fault)
            .compose(ignored -> fault.contains(".") ? vertx.fileSystem().createFile(directory.resolve(fault).toString())
                : Future.succeededFuture())
            .compose(ignored -> store.matchesBootstrapHistory(recovery(1))))
            .onSuccess(found -> context.verify(() -> {
                assertFalse(found);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgLocalStateStore",
        message = "Node-local storage failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = io.vertx.core.file.FileSystemException.class)
    void unreadableReceiptsFailRecovery(Vertx vertx, VertxTestContext context) {
        PgLocalStateStore.open(vertx, directory, "a").compose(store ->
            vertx.fileSystem().createFile(directory.resolve("receipts").toString())
                .compose(ignored -> store.matchesBootstrapHistory(recovery(1))))
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgLocalStateException.class, failure);
                context.completeNow();
            })));
    }

    private Future<Void> record(PgLocalStateStore store, long generation, String scenario) {
        boolean live = scenario.startsWith("live-");
        String fault = live ? scenario.substring(5) : scenario;
        String operation = fault.equals("foreign") ? UUID.randomUUID().toString() : REQUEST.operationId();
        var request = REQUEST.toJson();
        if (fault.equals("changedRequest")) request.put("incarnation", "other");
        var policy = REQUEST.initialIntent().getJsonObject("pendingDurabilityPolicy");
        if (fault.equals("wrongPolicy")) policy.put("revision", 2);
        return store.begin(generation, operation, "bootstrap", "a", request)
            .compose(ignored -> store.begin(generation, operation, "start-primary", "a", new JsonObject()))
            .compose(ignored -> store.record(generation, operation, "start-primary", "a", PgActionResult.COMPLETED,
                new JsonObject().put("processState", "RUNNING")))
            .compose(ignored -> store.begin(generation, operation, "install-policy", "a", policy))
            .compose(ignored -> store.record(generation, operation, "install-policy", "a",
                fault.equals("unknown") ? PgActionResult.UNKNOWN : PgActionResult.COMPLETED, new JsonObject()))
            .compose(ignored -> {
                if (live || fault.equals("missing")) return Future.<Void>succeededFuture();
                String reason = switch (fault) {
                    case "coverage" -> "Bootstrap coverage failed before activation";
                    case "publication" -> "Bootstrap publication failed";
                    default -> "Supervisor failed";
                };
                return store.begin(generation, operation, "stop-writer", "a",
                    new JsonObject().put("reason", reason)).compose(started -> {
                        if (fault.equals("pending")) return Future.<Void>succeededFuture();
                        return store.record(generation, operation, "stop-writer", "a", PgActionResult.COMPLETED,
                            new JsonObject().put("processState", fault.equals("wrongEffect") ? "RUNNING" : "STOPPED"))
                            .<Void>mapEmpty();
                    });
            });
    }
}
