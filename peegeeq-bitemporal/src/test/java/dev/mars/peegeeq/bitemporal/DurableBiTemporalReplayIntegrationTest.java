package dev.mars.peegeeq.bitemporal;

import dev.mars.peegeeq.api.EventStore;
import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.api.messaging.SubscriptionOptions;
import dev.mars.peegeeq.db.PeeGeeQManager;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import dev.mars.peegeeq.test.config.PeeGeeQTestConfig;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer;
import dev.mars.peegeeq.test.schema.PeeGeeQTestSchemaInitializer.SchemaComponent;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.INTEGRATION)
@Testcontainers
@ExtendWith(VertxExtension.class)
class DurableBiTemporalReplayIntegrationTest {
    private static final String TABLE = "bitemporal_event_log";
    @Container
    private static final PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();
    private PeeGeeQManager manager;
    private DurableBiTemporalSubscriptionCoordinator service;
    private EventStore<String> store;
    private String schema;
    private Promise<Void> releaseWriter;
    private Future<Void> writer;
    private DurableBiTemporalSubscriptionCoordinator competitor;
    private PeeGeeQManager otherManager;
    private EventStore<String> otherStore;
    private EventStore<Payload> typedStore;

    public record Payload(String name, int quantity) {}

    @BeforeEach
    void setUp(Vertx vertx, VertxTestContext context) {
        schema = "replay_" + UUID.randomUUID().toString().replace("-", "");
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, schema, SchemaComponent.BITEMPORAL);
        manager = new PeeGeeQManager(new PeeGeeQConfiguration("default", PeeGeeQTestConfig.builder()
            .from(postgres).schema(schema).property("peegeeq.health.enabled", "false")
            .property("peegeeq.metrics.enabled", "false").build()));
        manager.start().map(v -> {
            var factory = new BiTemporalEventStoreFactory(vertx, manager);
            service = factory.createBiTemporalSubscriptionService();
            store = factory.createEventStore(String.class, TABLE);
            return (Void) null;
        }).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @AfterEach
    void tearDown(VertxTestContext context) {
        if (releaseWriter != null) releaseWriter.tryComplete();
        // Finish the writer and its dependants before shutting down either manager's event loop.
        TestCleanup.run(
                () -> writer == null ? Future.succeededFuture() : writer,
                () -> competitor == null ? Future.succeededFuture() : competitor.close(),
                () -> service == null ? Future.succeededFuture() : service.close(),
                () -> otherStore == null ? Future.succeededFuture() : otherStore.close(),
                () -> typedStore == null ? Future.succeededFuture() : typedStore.close(),
                () -> store == null ? Future.succeededFuture() : store.close())
            .transform(TestCleanup.cleanup(
                () -> otherManager == null ? Future.succeededFuture() : otherManager.closeReactive(),
                () -> manager == null ? Future.succeededFuture() : manager.closeReactive()))
            .onSuccess(v -> context.completeNow())
            .onFailure(context::failNow);
    }

    private Future<Void> register(String filter, String aggregate) {
        return service.registerDefinition(TABLE, "orders", "billing", filter, aggregate,
            SubscriptionOptions.builder().durableEnabled(true).subscriptionName("orders")
                .startPosition(dev.mars.peegeeq.api.messaging.StartPosition.FROM_BEGINNING).build());
    }

    private DurableBiTemporalSubscriptionCoordinator.SubscriptionKey key() {
        return new DurableBiTemporalSubscriptionCoordinator.SubscriptionKey(TABLE, "orders", "billing");
    }

    private Future<Long> append(String type, String payload, String aggregate) {
        return store.append(type, payload, Instant.now(), Map.of("source", "test"), "correlation", null, aggregate)
            .compose(event -> manager.getPool().preparedQuery("SELECT id FROM " + schema + "." + TABLE
                + " WHERE event_id=$1").execute(io.vertx.sqlclient.Tuple.of(event.getEventId())))
            .map(rows -> rows.iterator().next().getLong("id"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"throw", "reject", "null", "lostReply"})
    void uncertainCursorCommitReloadsConfirmedProgress(String mode, Vertx vertx, VertxTestContext context) {
        var unknown = new dev.mars.peegeeq.db.connection.PgCommitOutcomeUnknownException(
            new IllegalStateException("Lost cursor commit reply"));
        var calls = new AtomicInteger();
        var ids = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var factory = new BiTemporalEventStoreFactory(vertx, manager);
        competitor = new DurableBiTemporalSubscriptionCoordinator(manager.getPool(), schema, factory, vertx, mutation -> {
            calls.incrementAndGet();
            return switch (mode) {
                case "throw" -> throw unknown;
                case "reject" -> Future.failedFuture(unknown);
                case "null" -> null;
                default -> manager.getClientFactory().getConnectionManager().withTransaction(null, mutation)
                    .compose(committed -> Future.failedFuture(unknown));
            };
        });
        append("order.created", "first", "a").compose(last ->
            competitor.subscribe(TABLE, "orders", "billing", null, null, String.class, message -> {
                ids.add(message.getPayload().getEventId());
                return Future.succeededFuture();
            }, liveOptions()).transform(started -> {
                if (mode.equals("null")) assertInstanceOf(NullPointerException.class, started.cause());
                else assertSame(unknown, started.cause());
                assertEquals(1, calls.intValue());
                assertFalse(competitor.isReady(TABLE, "orders", "billing"));
                return service.getCurrentCursor(key());
            }).compose(cursor -> {
                assertEquals(mode.equals("lostReply") ? last : 0L, cursor);
                return service.catchUp(TABLE, "orders", "billing", String.class, message -> {
                    ids.add(message.getPayload().getEventId());
                    return Future.succeededFuture();
                }, 1);
            }).compose(v -> service.getCurrentCursor(key())).map(cursor -> {
                assertEquals(last, cursor);
                assertEquals(mode.equals("lostReply") ? 1 : 2, ids.size());
                assertEquals(ids.getFirst(), ids.getLast());
                return cursor;
            })).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void occupiedReplayLeaseCannotConfirmStartup(VertxTestContext context) {
        register(null, null).compose(v -> manager.getPool().query("UPDATE " + schema
            + ".bitemporal_subscriptions SET lease_owner=gen_random_uuid(), "
            + "lease_until=clock_timestamp()+interval '1 minute'").execute())
            .compose(v -> service.subscribe(TABLE, "orders", "billing", null, null, String.class,
                message -> Future.failedFuture(new AssertionError("Lease not acquired")), liveOptions()))
            .onComplete(context.failing(error -> context.verify(() -> {
                assertInstanceOf(IllegalStateException.class, error);
                assertTrue(error.getMessage().contains("owned"));
                context.completeNow();
            })));
    }

    @Test
    void blockedWriterBarrierDoesNotConfirmEmptyHistory(Vertx vertx, VertxTestContext context) {
        Promise<Void> inserted = Promise.promise();
        releaseWriter = Promise.promise();
        register(null, null).compose(v -> startWithShortDeadline(vertx)).compose(v -> {
            writer = manager.getPool().withTransaction(connection -> store.appendBuilder()
                .eventType("order.created").payload("low").validTime(Instant.now())
                .inTransaction(connection).execute().compose(event -> {
                    inserted.complete();
                    return releaseWriter.future();
                })).onFailure(inserted::tryFail);
            return inserted.future();
        }).compose(v -> competitor.subscribe(TABLE, "orders", "billing", null, null, String.class,
            message -> Future.failedFuture(new AssertionError("Uncommitted event was visible")), liveOptions()))
            .transform(started -> {
                assertTrue(started.cause() instanceof java.util.concurrent.TimeoutException
                    || started.cause() instanceof io.vertx.pgclient.PgException pg && "55P03".equals(pg.getSqlState()),
                    () -> "Expected a bounded writer lock failure, got " + started.cause());
                assertFalse(competitor.isReady(TABLE, "orders", "billing"));
                return service.getCurrentCursor(key());
            }).compose(cursor -> {
                assertEquals(0L, cursor);
                releaseWriter.complete();
                return writer;
            }).compose(v -> service.subscribe(TABLE, "orders", "billing", null, null, String.class, message -> {
                assertEquals("low", message.getPayload().getPayload());
                return Future.succeededFuture();
            }, liveOptions())).compose(v -> service.getCurrentCursor(key()))
            .onSuccess(cursor -> context.verify(() -> {
                assertTrue(cursor > 0);
                assertTrue(service.isReady(TABLE, "orders", "billing"));
                context.completeNow();
            })).onFailure(context::failNow);
    }

    private Future<Void> startWithShortDeadline(Vertx vertx) {
        otherManager = new PeeGeeQManager(new PeeGeeQConfiguration("default", PeeGeeQTestConfig.builder()
            .from(postgres).schema(schema).property("peegeeq.health.enabled", "false")
            .property("peegeeq.metrics.enabled", "false")
            .property("peegeeq.database.listen.catch-up-timeout-ms", "800")
            .property("peegeeq.database.listen.replay-poll-interval-ms", "100")
            .property("peegeeq.queue.dead-consumer-detection.enabled", "false")
            .property("peegeeq.queue.consumer-group-retry.enabled", "false").build()));
        return otherManager.start().map(v -> {
            competitor = new BiTemporalEventStoreFactory(vertx, otherManager).createBiTemporalSubscriptionService();
            return null;
        });
    }

    @Test
    void lateHandlerCannotAdvanceCursorAfterStartupDeadline(Vertx vertx, VertxTestContext context) {
        Promise<Void> handler = Promise.promise();
        Promise<Void> entered = Promise.promise();
        startWithShortDeadline(vertx).compose(v -> append("order.created", "late", "a")).compose(last -> {
            Future<Void> startup = competitor.subscribe(TABLE, "orders", "billing", null, null, String.class,
                message -> {
                    entered.tryComplete();
                    return handler.future();
                }, liveOptions()).onFailure(entered::tryFail);
            return entered.future().compose(v -> startup.timeout(4, java.util.concurrent.TimeUnit.SECONDS))
                .transform(result -> {
                    handler.complete();
                    assertTrue(startup.failed(), "The subscription must enforce its own deadline");
                    assertInstanceOf(java.util.concurrent.TimeoutException.class, result.cause());
                    return service.getCurrentCursor(key());
                }).compose(cursor -> {
                    assertEquals(0L, cursor);
                    return service.catchUp(TABLE, "orders", "billing", String.class, message -> {
                        assertEquals("late", message.getPayload().getPayload());
                        return Future.succeededFuture();
                    }, 1);
                }).compose(v -> service.getCurrentCursor(key())).map(cursor -> {
                    assertEquals(last, cursor);
                    return cursor;
                });
        }).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void failedRegistrationDoesNotPoisonTheLocalHandlerKey(VertxTestContext context) {
        var wrong = SubscriptionOptions.builder().durableEnabled(true).subscriptionName("wrong").build();
        service.subscribe(TABLE, "orders", "billing", null, null, String.class,
            message -> Future.succeededFuture(), wrong).transform(result -> {
                assertInstanceOf(IllegalArgumentException.class, result.cause());
                return service.subscribe(TABLE, "orders", "billing", null, null, String.class,
                    message -> Future.succeededFuture(), liveOptions());
            }).onComplete(context.succeeding(v -> context.completeNow()));
    }

    private SubscriptionOptions liveOptions() {
        return SubscriptionOptions.builder().durableEnabled(true).subscriptionName("orders")
            .startPosition(dev.mars.peegeeq.api.messaging.StartPosition.FROM_BEGINNING).replayBatchSize(1).build();
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.bitemporal.DurableBiTemporalDelivery",
        message = "Durable delivery failed for SubscriptionKey[tableName=bitemporal_event_log, subscriptionName=orders, consumerGroup=billing]",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = IllegalStateException.class)
    void liveFailureIsObservableAndRecreatedServiceCanRetry(Vertx vertx, VertxTestContext context) {
        IllegalStateException failure = new IllegalStateException("live handler failed");
        service.subscribe(TABLE, "orders", "billing", null, null, String.class,
            message -> Future.failedFuture(failure), liveOptions())
            .compose(v -> append("order.created", "retry", "a"))
            .compose(last -> service.deliveryCompletion(TABLE, "orders", "billing")
                .timeout(10, java.util.concurrent.TimeUnit.SECONDS).transform(result -> {
                    assertSame(failure, result.cause());
                    return service.getCurrentCursor(key());
                }).compose(cursor -> {
                    assertEquals(0L, cursor);
                    return service.close();
                }).compose(v -> {
                    competitor = new BiTemporalEventStoreFactory(vertx, manager).createBiTemporalSubscriptionService();
                    return competitor.catchUp(TABLE, "orders", "billing", String.class, message -> {
                        assertEquals("retry", message.getPayload().getPayload());
                        return Future.succeededFuture();
                    }, 1);
                }).compose(v -> competitor.getCurrentCursor(key())).map(cursor -> {
                    assertEquals(last, cursor);
                    return cursor;
                })).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void pauseResumeAndCancelRespectCommittedProgress(VertxTestContext context) {
        List<String> received = new ArrayList<>();
        service.subscribe(TABLE, "orders", "billing", null, null, String.class, message -> {
            received.add(message.getPayload().getPayload());
            return Future.succeededFuture();
        }, liveOptions()).compose(v -> service.pause(TABLE, "orders", "billing"))
            .compose(v -> append("order.created", "paused", "a"))
            .compose(last -> service.getCurrentCursor(key()).compose(cursor -> {
                assertEquals(0L, cursor);
                assertTrue(received.isEmpty());
                return service.resume(TABLE, "orders", "billing");
            }).compose(v -> service.cancel(TABLE, "orders", "billing"))
                .compose(v -> append("order.created", "cancelled", "a"))
                .compose(v -> service.getCurrentCursor(key())).map(cursor -> {
                    assertEquals(last, cursor);
                    assertEquals(List.of("paused"), received);
                    return cursor;
                })).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void periodicReconciliationDeliversACommitWithoutNotify(VertxTestContext context) {
        Promise<Void> received = Promise.promise();
        service.subscribe(TABLE, "orders", "billing", null, null, String.class, message -> {
            assertEquals("silent", message.getPayload().getPayload());
            received.tryComplete();
            return Future.succeededFuture();
        }, liveOptions()).compose(v -> manager.getPool().withTransaction(connection ->
            connection.query("SET LOCAL session_replication_role='replica'").execute()
                .compose(ignored -> store.appendBuilder().eventType("order.created").payload("silent")
                    .validTime(Instant.now()).inTransaction(connection).execute())))
            .compose(v -> received.future().timeout(5, java.util.concurrent.TimeUnit.SECONDS))
            .compose(v -> service.pause(TABLE, "orders", "billing"))
            .onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void restartRecreatesManagerAndOnlyDeliversUnacknowledgedHistory(Vertx vertx, VertxTestContext context) {
        List<String> received = new ArrayList<>();
        register(null, null).compose(v -> append("order.created", "old", "a"))
            .compose(v -> service.catchUp(TABLE, "orders", "billing", String.class,
                message -> Future.succeededFuture(), 1))
            .compose(v -> Future.join(service.close(), store.close()))
            .compose(v -> manager.closeReactive()).compose(v -> {
                manager = new PeeGeeQManager(new PeeGeeQConfiguration("default", PeeGeeQTestConfig.builder()
                    .from(postgres).schema(schema).property("peegeeq.health.enabled", "false")
                    .property("peegeeq.metrics.enabled", "false").build()));
                return manager.start();
            }).compose(v -> {
                var factory = new BiTemporalEventStoreFactory(vertx, manager);
                service = factory.createBiTemporalSubscriptionService();
                store = factory.createEventStore(String.class, TABLE);
                return append("order.created", "new", "a");
            }).compose(last -> service.subscribe(TABLE, "orders", "billing", null, null, String.class, message -> {
                received.add(message.getPayload().getPayload());
                return Future.succeededFuture();
            }, liveOptions()).compose(v -> service.pause(TABLE, "orders", "billing"))
                .compose(v -> service.getCurrentCursor(key())).map(cursor -> {
                    assertEquals(last, cursor);
                    assertEquals(List.of("new"), received);
                    return cursor;
                })).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void typedObjectPayloadUsesTheEventStoreSerializer(Vertx vertx, VertxTestContext context) {
        typedStore = new BiTemporalEventStoreFactory(vertx, manager).createEventStore(Payload.class, TABLE);
        Payload payload = new Payload("order", 42);
        List<Payload> received = new ArrayList<>();
        register(null, null).compose(v -> typedStore.append("order.created", payload, Instant.now()))
            .compose(v -> service.catchUp(TABLE, "orders", "billing", Payload.class, message -> {
                received.add(message.getPayload().getPayload());
                return Future.succeededFuture();
            }, 1)).map(v -> {
                assertEquals(List.of(payload), received);
                return v;
            }).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void sameIdentityInTwoSchemasDeliversOnlyItsOwnPayload(Vertx vertx, VertxTestContext context) {
        String otherSchema = "replay_" + UUID.randomUUID().toString().replace("-", "");
        PeeGeeQTestSchemaInitializer.initializeSchema(postgres, otherSchema, SchemaComponent.BITEMPORAL);
        otherManager = new PeeGeeQManager(new PeeGeeQConfiguration("default", PeeGeeQTestConfig.builder()
            .from(postgres).schema(otherSchema).property("peegeeq.health.enabled", "false")
            .property("peegeeq.metrics.enabled", "false").build()));
        List<String> own = new ArrayList<>();
        List<String> other = new ArrayList<>();
        otherManager.start().compose(v -> {
            var factory = new BiTemporalEventStoreFactory(vertx, otherManager);
            competitor = factory.createBiTemporalSubscriptionService();
            otherStore = factory.createEventStore(String.class, TABLE);
            return Future.join(append("order.created", "tenant-a", "a"),
                otherStore.append("order.created", "tenant-b", Instant.now()));
        }).compose(v -> Future.join(service.subscribe(TABLE, "orders", "billing", null, null, String.class, message -> {
            own.add(message.getPayload().getPayload());
            return Future.succeededFuture();
        }, liveOptions()), competitor.subscribe(TABLE, "orders", "billing", null, null, String.class, message -> {
            other.add(message.getPayload().getPayload());
            return Future.succeededFuture();
        }, liveOptions()))).compose(v -> Future.join(service.close(), competitor.close())).map(v -> {
            assertEquals(List.of("tenant-a"), own);
            assertEquals(List.of("tenant-b"), other);
            return v;
        }).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void expiredLeaseAllowsTakeoverButFencesTheOldAcknowledgement(Vertx vertx, VertxTestContext context) {
        competitor = new BiTemporalEventStoreFactory(vertx, manager).createBiTemporalSubscriptionService();
        List<String> received = new ArrayList<>();
        register(null, null).compose(v -> append("order.created", "one", "a")).compose(last ->
            service.catchUp(TABLE, "orders", "billing", String.class, message -> {
                received.add("old");
                return manager.getPool().withTransaction(connection -> connection.query("UPDATE " + schema
                    + ".bitemporal_subscriptions SET lease_until=clock_timestamp()-interval '1 second'")
                    .execute().mapEmpty()).compose(v -> competitor.catchUp(TABLE, "orders", "billing", String.class,
                        replayed -> {
                            received.add("new");
                            return Future.succeededFuture();
                        }, 1));
            }, 1).transform(result -> {
                assertInstanceOf(IllegalStateException.class, result.cause());
                assertTrue(result.cause().getMessage().contains("stale owner"));
                assertEquals(List.of("old", "new"), received);
                return service.getCurrentCursor(key());
            }).map(cursor -> {
                assertEquals(last, cursor);
                return cursor;
            })).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void renewsLeaseWhileWaitingForHandlerAcknowledgement(Vertx vertx, VertxTestContext context) {
        var options = SubscriptionOptions.builder().durableEnabled(true).subscriptionName("orders")
            .startPosition(dev.mars.peegeeq.api.messaging.StartPosition.FROM_BEGINNING)
            .heartbeatIntervalSeconds(1).heartbeatTimeoutSeconds(3).build();
        service.registerDefinition(TABLE, "orders", "billing", null, null, options)
            .compose(v -> append("order.created", "one", "a"))
            .compose(last -> service.catchUp(TABLE, "orders", "billing", String.class, message ->
                manager.getPool().query("SELECT lease_until FROM " + schema + ".bitemporal_subscriptions")
                    .execute().compose(rows -> waitForRenewal(vertx,
                        rows.iterator().next().getOffsetDateTime("lease_until"), System.nanoTime() + 4_000_000_000L)), 1)
                .compose(v -> service.getCurrentCursor(key())).map(cursor -> {
                    assertEquals(last, cursor);
                    return cursor;
                })).onComplete(context.succeeding(v -> context.completeNow()));
    }

    private Future<Void> waitForRenewal(Vertx vertx, java.time.OffsetDateTime initial, long deadline) {
        return AsyncLoop.repeatWhile(() -> manager.getPool().query("SELECT lease_until FROM " + schema + ".bitemporal_subscriptions")
            .execute().compose(rows -> {
                if (rows.iterator().next().getOffsetDateTime("lease_until").isAfter(initial)) return Future.succeededFuture(false);
                if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError("Lease was not renewed"));
                return vertx.timer(10).map(true);
            }));
    }

    @Test
    void competingReplayCannotDispatchUntilOwnerReleases(Vertx vertx, VertxTestContext context) {
        competitor = new BiTemporalEventStoreFactory(vertx, manager).createBiTemporalSubscriptionService();
        Promise<Void> entered = Promise.promise();
        releaseWriter = Promise.promise();
        register(null, null).compose(v -> append("order.created", "one", "a")).compose(last -> {
            writer = service.catchUp(TABLE, "orders", "billing", String.class, message -> {
                entered.tryComplete();
                return releaseWriter.future();
            }, 1).onFailure(entered::tryFail);
            return entered.future().compose(v -> competitor.catchUp(TABLE, "orders", "billing", String.class,
                message -> Future.failedFuture(new AssertionError("Competing owner dispatched")), 1))
                .transform(result -> {
                    assertInstanceOf(IllegalStateException.class, result.cause());
                    assertTrue(result.cause().getMessage().contains("owned"));
                    releaseWriter.complete();
                    return writer;
                }).compose(v -> competitor.catchUp(TABLE, "orders", "billing", String.class,
                    message -> Future.failedFuture(new AssertionError("Acknowledged event redelivered")), 1))
                .compose(v -> competitor.getCurrentCursor(key())).map(cursor -> {
                    assertEquals(last, cursor);
                    return cursor;
                });
        }).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void handsOffWritesDuringCatchUpAndContinuesLiveWithoutDuplicates(Vertx vertx, VertxTestContext context) {
        List<String> received = new ArrayList<>();
        Promise<Void> live = Promise.promise();
        var options = SubscriptionOptions.builder().durableEnabled(true).subscriptionName("orders")
            .startPosition(dev.mars.peegeeq.api.messaging.StartPosition.FROM_BEGINNING)
            .replayBatchSize(1).build();
        append("order.created", "history", "a").compose(v -> service.subscribe(TABLE, "orders", "billing",
            null, null, String.class, message -> {
                String payload = message.getPayload().getPayload();
                received.add(payload);
                if (payload.equals("history")) return append("order.created", "handoff", "a").mapEmpty();
                if (payload.equals("handoff")) return append("order.created", "live", "a").mapEmpty();
                if (payload.equals("live")) live.tryComplete();
                return Future.succeededFuture();
            }, options)).compose(v -> live.future().timeout(10, java.util.concurrent.TimeUnit.SECONDS))
            .compose(v -> service.pause(TABLE, "orders", "billing"))
            .map(v -> {
                assertEquals(List.of("history", "handoff", "live"), received);
                return v;
            }).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void delayedLowerIdCommitCannotBeSkipped(Vertx vertx, VertxTestContext context) {
        List<String> received = new ArrayList<>();
        Promise<Void> inserted = Promise.promise();
        releaseWriter = Promise.promise();
        register(null, null).compose(v -> {
            writer = manager.getPool().withTransaction(connection -> store.appendBuilder()
                .eventType("order.created").payload("low").validTime(Instant.now())
                .inTransaction(connection).execute().map(event -> {
                    inserted.complete();
                    return (Void) null;
                }).compose(ignored -> releaseWriter.future())).onFailure(inserted::tryFail);
            return inserted.future();
        }).compose(v -> append("order.created", "high", "a"))
            .compose(high -> {
                Future<Void> replay = service.catchUp(TABLE, "orders", "billing", String.class, message -> {
                    received.add(message.getPayload().getPayload());
                    return Future.succeededFuture();
                }, 1);
                return waitForWriterBarrier(vertx, replay, System.nanoTime() + 4_000_000_000L)
                    .compose(v -> {
                        releaseWriter.complete();
                        return Future.join(writer, replay);
                    }).compose(v -> service.getCurrentCursor(key())).map(cursor -> {
                        assertEquals(high, cursor);
                        assertEquals(List.of("low", "high"), received);
                        return cursor;
                    });
            }).onComplete(context.succeeding(v -> context.completeNow()));
    }

    private Future<Void> waitForWriterBarrier(Vertx vertx, Future<Void> replay, long deadline) {
        return AsyncLoop.repeatWhile(() -> {
            assertFalse(replay.isComplete(), "Replay bypassed the uncommitted lower ID");
            return manager.getPool().preparedQuery("SELECT COUNT(*) AS waiting FROM pg_locks "
                + "WHERE relation=$1::regclass AND mode='ShareLock' AND NOT granted")
                .execute(io.vertx.sqlclient.Tuple.of(schema + "." + TABLE)).compose(rows -> {
                    if (rows.iterator().next().getLong("waiting") > 0) return Future.succeededFuture(false);
                    assertTrue(System.nanoTime() < deadline, "No replay writer barrier observed");
                    return vertx.timer(10).map(true);
                });
        });
    }

    @Test
    void replaysMultipleBoundedBatchesAndDoesNotRedeliverAcknowledgedEvents(VertxTestContext context) {
        List<String> received = new ArrayList<>();
        register(null, null).compose(v -> append("order.created", "one", "a"))
            .compose(v -> append("order.created", "two", "a"))
            .compose(v -> append("order.created", "three", "a"))
            .compose(last -> service.catchUp(TABLE, "orders", "billing", String.class, message -> {
                assertEquals("test", message.getHeaders().get("source"));
                assertEquals("correlation", message.getPayload().getCorrelationId());
                received.add(message.getPayload().getPayload());
                return Future.succeededFuture();
            }, 2).compose(v -> service.getCurrentCursor(key())).compose(cursor -> {
                assertEquals(last, cursor);
                assertEquals(List.of("one", "two", "three"), received);
                return service.catchUp(TABLE, "orders", "billing", String.class, message ->
                    Future.failedFuture(new AssertionError("Acknowledged event redelivered")), 2);
            })).onComplete(context.succeeding(v -> context.completeNow()));
    }

    /**
     * A catch-up of thousands of pages completes (D50).
     *
     * <p>The replay returned each page's Future from the one before it, three nested Futures per page.
     * When the last page finished, the completion passed back through all of them in one call on one
     * thread; about 2,700 nested Futures overflowed a 1 MB event-loop stack (D47). The catch-up's
     * Future then never completed and its lease was never released, with nothing logged. Three
     * thousand events in pages of one would nest about 9,000.</p>
     *
     * <p>The service runs on the manager's own Vert.x, which also runs the pool, and the catch-up
     * starts on it. A Future completed on another Vert.x hands its listeners to its own event loop
     * instead of calling them at once, which breaks the nesting; the service of {@code setUp} runs on
     * the test's Vert.x, so it would not show the fault.</p>
     */
    @Test
    @io.vertx.junit5.Timeout(value = 5, timeUnit = java.util.concurrent.TimeUnit.MINUTES)
    @org.junit.jupiter.api.Timeout(value = 5, unit = java.util.concurrent.TimeUnit.MINUTES)
    void aCatchUpOfThreeThousandPagesCompletes(VertxTestContext context) {
        int events = 3_000;
        AtomicInteger appended = new AtomicInteger();
        AtomicLong last = new AtomicLong();
        AtomicInteger delivered = new AtomicInteger();
        competitor = new BiTemporalEventStoreFactory(manager.getVertx(), manager).createBiTemporalSubscriptionService();
        register(null, null)
            .compose(v -> AsyncLoop.repeatWhile(() -> append("order.created", "event", "a").map(id -> {
                last.set(id);
                return appended.incrementAndGet() < events;
            })))
            .compose(v -> {
                Promise<Void> caughtUp = Promise.promise();
                manager.getVertx().runOnContext(ignored -> competitor.catchUp(TABLE, "orders", "billing",
                    String.class, message -> {
                        delivered.incrementAndGet();
                        return Future.succeededFuture();
                    }, 1).onComplete(caughtUp));
                return caughtUp.future();
            })
            .compose(v -> competitor.getCurrentCursor(key()))
            .map(cursor -> {
                assertEquals(last.longValue(), cursor);
                assertEquals(events, delivered.intValue(), "Every event must be delivered, one page each");
                return cursor;
            }).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void wildcardAndAggregateFiltersAdvancePastNonmatchingRows(VertxTestContext context) {
        List<String> received = new ArrayList<>();
        register("order.*", "a").compose(v -> append("order.created", "match", "a"))
            .compose(v -> append("order.created.extra", "wrong-depth", "a"))
            .compose(v -> append("order.created", "wrong-aggregate", "b"))
            .compose(last -> service.catchUp(TABLE, "orders", "billing", String.class, message -> {
                received.add(message.getPayload().getPayload());
                return Future.succeededFuture();
            }, 1).compose(v -> service.getCurrentCursor(key())).map(cursor -> {
                assertEquals(last, cursor);
                assertEquals(List.of("match"), received);
                return cursor;
            })).onComplete(context.succeeding(v -> context.completeNow()));
    }

    @Test
    void handlerFailurePreservesLastAcknowledgementAndCanResume(VertxTestContext context) {
        IllegalStateException failure = new IllegalStateException("handler failure");
        register(null, null).compose(v -> append("order.created", "one", "a"))
            .compose(first -> append("order.created", "two", "a").compose(last ->
                service.catchUp(TABLE, "orders", "billing", String.class, message ->
                    "two".equals(message.getPayload().getPayload()) ? Future.failedFuture(failure)
                        : Future.succeededFuture(), 2).transform(result -> {
                    assertSame(failure, result.cause());
                    return service.getCurrentCursor(key());
                }).compose(cursor -> {
                    assertEquals(first, cursor);
                    return service.catchUp(TABLE, "orders", "billing", String.class, message -> {
                        assertEquals("two", message.getPayload().getPayload());
                        return Future.succeededFuture();
                    }, 2);
                }).compose(v -> service.getCurrentCursor(key())).map(cursor -> {
                    assertEquals(last, cursor);
                    return cursor;
                }))).onComplete(context.succeeding(v -> context.completeNow()));
    }
}
