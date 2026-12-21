package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.failover.consul.ConsulClusterConfiguration;
import dev.mars.peegeeq.failover.consul.ConsulLeaseCoordinator;
import dev.mars.peegeeq.failover.consul.ConsulMemberPositions;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.containers.TestContainerImages;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static dev.mars.peegeeq.failover.PgReplicationFixture.STANDBYS;
import static dev.mars.peegeeq.failover.PgReplicationFixture.WRITER;
import static org.junit.jupiter.api.Assertions.*;

/** A supervisor takes over a stopped writer's released lease and serves a real three-node cluster. */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Isolated
@Timeout(value = 240, unit = TimeUnit.SECONDS)
@io.vertx.junit5.Timeout(value = 240, timeUnit = TimeUnit.SECONDS)
class PgSupervisorLoopIntegrationTest {
    private static final String TARGET = "pg-node-2";
    private static final String FOLLOWER = "pg-node-3";
    private static final String TOKEN = "unused-without-acls";
    private static final Duration BUDGET = Duration.ofSeconds(20);
    private static final GenericContainer<?> CONSUL = new GenericContainer<>(TestContainerImages.CONSUL_IMAGE)
        .withExposedPorts(8500)
        .withCommand("agent", "-dev", "-client=0.0.0.0", "-node=consul-1", "-log-level=warn")
        .waitingFor(Wait.forHttp("/v1/status/leader").forPort(8500).withStartupTimeout(Duration.ofSeconds(60)));
    private static final PgReplicationFixture NODES = new PgReplicationFixture();
    @TempDir Path directory;
    private Vertx vertx;
    private WebClient admin;
    private PgCommandRunner runner;
    private PgNodeConfig deployment;
    private PgPrimaryElector former;
    private PgPrimaryElector follower;
    private PgLocalStateStore store;
    private PgLocalStateStore followerStore;
    private PgMemberPositions positions;
    private PgMemberPositions followerPositions;
    private PgClusterConfiguration settings;
    private ObservedLeaseCoordinator coordinator;
    private PgSupervisorLoop loop;

    @BeforeAll static void startContainers() {
        CONSUL.start();
        NODES.start();
    }

    @AfterAll static void stopContainers() {
        NODES.close();
        CONSUL.stop();
    }

    @BeforeEach void setUp(Vertx vertx, VertxTestContext context) {
        this.vertx = vertx;
        admin = WebClient.create(vertx);
        runner = new LocalCommandRunner(vertx);
        String incarnation = "inc-" + UUID.randomUUID();
        deployment = config(TARGET, incarnation);
        former = elector(config(WRITER, incarnation));
        follower = elector(config(FOLLOWER, incarnation));
        settings = new ConsulClusterConfiguration(vertx, deployment, endpoint(), TOKEN);
        positions = new ConsulMemberPositions(vertx, deployment, endpoint(), "consul-1", TOKEN);
        followerPositions = new ConsulMemberPositions(vertx, config(FOLLOWER, incarnation), endpoint(), "consul-1", TOKEN);
        waitForLeader(System.nanoTime() + TimeUnit.SECONDS.toNanos(30))
            .compose(ignored -> memberStore(TARGET))
            .compose(opened -> {
                store = opened;
                return memberStore(FOLLOWER);
            }).onSuccess(opened -> {
                followerStore = opened;
                context.completeNow();
            }).onFailure(context::failNow);
    }

    @AfterEach void tearDown(VertxTestContext context) {
        TestCleanup.run(() -> loop == null ? Future.succeededFuture() : loop.stop(),
                () -> NODES.forceStopAll(runner), () -> followerPositions.close(), () -> positions.close(),
                () -> settings.close(), () -> follower.close(), () -> former.close(), () -> {
                    admin.close();
                    return Future.succeededFuture();
                })
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void takeoverUsesStoredTimingRestartsOnceAndStopsBeforeRelease(VertxTestContext context) {
        var timing = new PgClusterSettings(Duration.ofSeconds(30), Duration.ofMillis(200),
            Duration.ofSeconds(2), Duration.ofSeconds(8));
        var request = PgRestartRequest.now();
        settings.create(timing).compose(record -> startWriter().compose(serving -> {
            assertEquals("SERVING", serving.intent().getString("phase"));
            var renewedDuringRestart = Promise.<Void>promise();
            coordinator.onRenew(held -> coordinator.realRenew(held).compose(renewed ->
                store.receipt(held.generation(), request.operationId(), PgFailoverMonitor.RESTART, TARGET)
                    .map(found -> {
                        if (found.filter(receipt -> receipt.result() == PgActionResult.PENDING).isPresent()) {
                            renewedDuringRestart.tryComplete();
                        }
                        return renewed;
                    })));
            return assertSessionTtl(serving, "30s")
                .compose(ignored -> settings.update(record, deployment.clusterSettings()))
                .compose(updated -> startTime())
                .compose(before -> loop.scheduleRestart(request, Instant.now().minusSeconds(1))
                    .compose(ignored -> waitForRestart(serving, request))
                    .compose(ignored -> startTime()).map(after -> {
                        assertTrue(after > before, "The scheduled restart did not start a new postmaster");
                        assertTrue(renewedDuringRestart.future().succeeded(), "No renewal during the pending restart");
                        coordinator.clearHooks();
                        return after;
                    })).compose(after -> {
                        int renewed = coordinator.renewStarts().size();
                        return awaitRenewals(renewed + 2).compose(ignored -> startTime()).map(again -> {
                            assertEquals(after, again, "A completed schedule ran twice");
                            return null;
                        });
                    }).compose(ignored -> assertSessionTtl(serving, "30s"))
                .compose(ignored -> store.grant()).compose(grant -> {
                    assertEquals(PgGrantState.OPEN, grant.orElseThrow().state());
                    assertEquals(2L, grant.orElseThrow().policyRevision());
                    return NODES.node(TARGET).applicationSql(runner, "create table after_scheduled_restart (id int)");
                }).compose(write -> {
                    assertEquals(0, write.exitCode(), write.output());
                    coordinator.onRelease(held -> NODES.control(runner, TARGET).status().compose(state -> {
                        assertEquals(PgProcessState.STOPPED, state);
                        return coordinator.realRelease(held);
                    }));
                    return loop.stop();
                });
        })).compose(released -> {
            assertNull(released.leaseHolder());
            assertEquals(released, loop.completion().result());
            return former.read().map(read -> read.orElseThrow());
        }).onSuccess(record -> context.verify(() -> {
            assertNull(record.leaseHolder());
            assertEquals(TARGET, record.intent().getString("writerNodeId"));
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgPrimaryElector",
        message = "Coordinator operation failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Demoting local PostgreSQL on node pg-node-2: Lease renewal failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgRenewalLoop",
        message = "Renewal loop ended on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor ended on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void absentSettingsUseDeploymentTimingAndRenewalFailureStopsTheWriter(VertxTestContext context) {
        startWriter().compose(serving -> assertSessionTtl(serving, "60s"))
            .compose(ignored -> loop.scheduleRestart(PgRestartRequest.now(), Instant.now().plusSeconds(3600)))
            .compose(ignored -> {
                coordinator.onRenew(asked -> Future.failedFuture(new PgLeaseProtocolException("Renewal lost")));
                return loop.completion().transform(ended -> {
                    loop = null;
                    assertTrue(ended.failed());
                    assertInstanceOf(PgLeaseProtocolException.class, ended.cause());
                    return store.scheduledRestart();
                });
            }).compose(schedule -> {
                assertTrue(schedule.isPresent(), "A future schedule was consumed on lease loss");
                return assertStoppedWithoutRelease();
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLocalStateException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor ended on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLocalStateException.class)
    void aFailedScheduledRestartStopsTheWriterAndFailsCompletion(VertxTestContext context) {
        startWriter().compose(serving -> loop.scheduleRestart(PgRestartRequest.now(), Instant.now().plusSeconds(3600)))
            .compose(ignored -> store.quarantine("operator reconciliation"))
            .compose(ignored -> store.scheduledRestart()).compose(found -> {
                var schedule = found.orElseThrow();
                return store.clearScheduledRestart().compose(cleared -> store.scheduleRestart(new PgScheduledRestart(
                    TARGET, schedule.request(), Instant.now().minusSeconds(1), schedule.postmasterStartMicros())));
            }).compose(ignored -> loop.completion().transform(ended -> {
                loop = null;
                assertTrue(ended.failed());
                assertInstanceOf(PgLocalStateException.class, ended.cause());
                return store.scheduledRestart();
            })).compose(schedule -> {
                assertTrue(schedule.isEmpty(), "The failed attempt left a schedule that would repeat");
                return assertStoppedWithoutRelease();
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgTakeover",
        message = "Takeover acquisition failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void anOwnedRecordRefusesTakeoverWithoutStoppingTheStandby(VertxTestContext context) {
        provision().compose(owned -> acquire(owned, Promise.promise()).transform(attempt -> {
            assertTrue(attempt.failed());
            assertInstanceOf(PgLeaseProtocolException.class, attempt.cause());
            return NODES.control(runner, TARGET).status();
        }).compose(state -> {
            assertEquals(PgProcessState.RUNNING, state);
            return former.read();
        }).map(read -> {
            assertEquals(owned, read.orElseThrow());
            return null;
        })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgTakeover",
        message = "Takeover cutover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    void aMissingFollowerStopsThePromotedNodeWithoutRelease(VertxTestContext context) {
        releaseFormer().compose(released -> acquire(released, Promise.promise()).transform(attempt -> {
            assertTrue(attempt.failed(), "The writer served without its required follower");
            assertInstanceOf(PgDurabilityException.class, attempt.cause());
            assertEquals(0, attempt.cause().getSuppressed().length);
            return assertStoppedWithoutRelease();
        })).compose(ignored -> former.read()).onSuccess(read -> context.verify(() -> {
            var pending = read.orElseThrow().intent();
            assertEquals("WITHDRAWN", pending.getString("phase"));
            assertEquals(new PgDurabilityPolicy(2, List.of(FOLLOWER)).toJson(),
                pending.getJsonObject("pendingDurabilityPolicy"));
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgPrimaryElector",
        message = "Coordinator operation failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor ended on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void aFailedReleaseFailsStopAndLeavesTheWriterStopped(VertxTestContext context) {
        startWriter().compose(serving -> {
            coordinator.onRelease(held -> Future.failedFuture(new PgLeaseProtocolException("Release failed")));
            return loop.stop().transform(stopped -> {
                assertTrue(stopped.failed());
                assertInstanceOf(PgLeaseProtocolException.class, stopped.cause());
                assertSame(stopped.cause(), loop.completion().cause());
                loop = null;
                return assertStoppedWithoutRelease();
            });
        }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgTakeover",
        message = "Takeover cutover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgPrimaryElector",
        message = "Coordinator operation failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Demoting local PostgreSQL on node pg-node-2: Lease renewal failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgRenewalLoop",
        message = "Renewal loop ended on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void renewalLossDuringCutoverPreservesTheStopReceipt(VertxTestContext context) {
        var pending = Promise.<PgControlRecord>promise();
        var lost = new PgLeaseProtocolException("Renewal lost during cutover");
        releaseFormer().compose(released -> {
            Future<PgSupervisorLoop> attempt = acquire(released, pending).onFailure(pending::tryFail);
            return pending.future().compose(record -> {
                // Complete one renewal of the pending policy so the monitor can identify the stop receipt.
                coordinator.onRenew(held -> coordinator.realRenew(held).map(renewed -> {
                    coordinator.onRenew(next -> Future.failedFuture(lost));
                    return renewed;
                }));
                return attempt.transform(ended -> {
                    assertTrue(ended.failed());
                    assertInstanceOf(PgDurabilityException.class, ended.cause());
                    assertArrayEquals(new Throwable[] {lost}, ended.cause().getSuppressed());
                    return store.receipt(record.generation(), record.intent().getString("operationId"),
                        PgFailoverMonitor.STOP_WRITER, TARGET);
                });
            });
        }).compose(found -> {
            var receipt = found.orElseThrow();
            assertEquals(PgActionResult.COMPLETED, receipt.result());
            assertEquals("Lease renewal failed", receipt.parameters().getString("reason"));
            return assertStoppedWithoutRelease();
        }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> assertStoppedWithoutRelease() {
        return NODES.control(runner, TARGET).status().compose(state -> {
            assertEquals(PgProcessState.STOPPED, state);
            return former.read();
        }).map(found -> {
            assertNotNull(found.orElseThrow().leaseHolder(), "An uncertain lease was released");
            return null;
        });
    }

    private Future<Void> assertSessionTtl(PgControlRecord serving, String expected) {
        return admin.getAbs(endpoint() + "/v1/session/info/" + serving.leaseHolder() + "?consistent")
            .timeout(2000).send().map(reply -> {
                assertEquals(200, reply.statusCode());
                assertEquals(expected, reply.bodyAsJsonArray().getJsonObject(0).getString("TTL"));
                return null;
            });
    }

    private Future<Void> waitForRestart(PgControlRecord serving, PgRestartRequest request) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        return AsyncLoop.repeatWhile(() -> store.scheduledRestart().compose(found -> {
            if (found.isEmpty()) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError("Restart still scheduled"));
            return vertx.timer(100).map(true);
        })).compose(ignored -> store.receipt(serving.generation(), request.operationId(), PgFailoverMonitor.RESTART, TARGET))
            .map(receipt -> {
                assertEquals(PgActionResult.COMPLETED, receipt.orElseThrow().result());
                return null;
            });
    }

    private Future<Void> awaitRenewals(int count) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        return AsyncLoop.repeatWhile(() -> {
            if (coordinator.renewStarts().size() >= count) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError("Renewals ended"));
            return vertx.timer(50).map(true);
        });
    }

    private Future<Long> startTime() {
        return NODES.node(TARGET).sql(runner, "select (extract(epoch from pg_postmaster_start_time()) * 1000000)::bigint")
            .map(result -> Long.parseLong(result.output().strip()));
    }

    private Future<PgControlRecord> provision() {
        var intent = new JsonObject().put("writerNodeId", WRITER).put("phase", "WITHDRAWN")
            .put("operationId", UUID.randomUUID().toString())
            .put("pendingDurabilityPolicy", new PgDurabilityPolicy(1, STANDBYS).toJson());
        return NODES.provision(runner)
            .compose(ignored -> NODES.control(runner, WRITER).startPrimary())
            .compose(ignored -> NODES.control(runner, TARGET).startInRecovery())
            .compose(ignored -> NODES.control(runner, FOLLOWER).startInRecovery())
            .compose(ignored -> durability(WRITER).confirmCovered(new PgDurabilityPolicy(1, STANDBYS)))
            .compose(ignored -> former.createInitialIntent(intent)).compose(initial -> {
                JsonObject confirmed = initial.intent();
                confirmed.put("durabilityPolicy", confirmed.remove("pendingDurabilityPolicy"));
                return former.update(initial, confirmed.put("phase", "SERVING"));
            });
    }

    private Future<PgControlRecord> releaseFormer() {
        return provision().compose(held -> NODES.control(runner, WRITER).stop(Duration.ofSeconds(8))
            .compose(ignored -> former.release(held)));
    }

    private Future<PgControlRecord> startWriter() {
        var ready = Promise.<PgControlRecord>promise();
        return releaseFormer().compose(released -> {
                var standby = controls(FOLLOWER, followerPositions).config(config(FOLLOWER, deployment.incarnation()))
                    .elector(follower).store(followerStore).build();
                Future<PgSupervisorLoop> started = acquire(released, ready).onFailure(ready::tryFail);
                Future<Void> followed = ready.future().compose(record ->
                    standby.followWriter(record, NODES.endpoint(TARGET, FOLLOWER)));
                return Future.join(started, followed).map(done -> loop.serving());
            });
    }

    private Future<PgSupervisorLoop> acquire(PgControlRecord record, Promise<PgControlRecord> ready) {
        return PgSupervisorLoop.takeOver(vertx, deployment, settings, effective -> {
            coordinator = new ObservedLeaseCoordinator(new ConsulLeaseCoordinator(vertx, effective, endpoint(),
                "consul-1", TOKEN));
            coordinator.onUpdate((held, intent) -> coordinator.realUpdate(held, intent).map(written -> {
                if (intent.containsKey("pendingDurabilityPolicy")) ready.tryComplete(written);
                return written;
            }));
            return coordinator;
        }, store, controls(TARGET, positions), record, PgFailoverMode.MANUAL).map(started -> {
            loop = started;
            return started;
        });
    }

    private PgFailoverMonitor.Builder controls(String id, PgMemberPositions adapter) {
        var node = NODES.node(id);
        String data = NODES.dataDirectory();
        String pgCtl = PgSupervisedContainer.PG_CTL;
        return PgFailoverMonitor.builder().process(NODES.control(runner, id)).positions(adapter)
            .gate(new PgHbaAdmissionGate(vertx, runner, node.prefix(), pgCtl, "psql", data,
                node.openHba(data), node.closedHba(data), BUDGET))
            .watchdog(new PgDeviceWatchdog(vertx, directory.resolve("no-watchdog"), directory.resolve("no-timeout")))
            .durability(durability(id))
            .promotion(new PgSqlPromotionControl(vertx, runner, node.prefix(), pgCtl, "psql", data, BUDGET))
            .configuration(new PgSqlConfigurationControl(vertx, runner, node.prefix(), pgCtl, "psql", data, BUDGET));
    }

    private PgDurabilityControl durability(String id) {
        return new PgSqlDurabilityControl(vertx, runner, NODES.node(id).prefix(), PgSupervisedContainer.PG_CTL, "psql",
            NODES.dataDirectory(), BUDGET);
    }

    private PgPrimaryElector elector(PgNodeConfig config) {
        return new PgPrimaryElector(config, new ConsulLeaseCoordinator(vertx, config, endpoint(), "consul-1", TOKEN));
    }

    private Future<PgLocalStateStore> memberStore(String id) {
        Path path = directory.resolve(id);
        return vertx.fileSystem().mkdirs(path.toString()).compose(ignored -> PgLocalStateStore.open(vertx, path, id));
    }

    private static PgNodeConfig config(String id, String incarnation) {
        return new PgNodeConfig("supervisor-tests", incarnation, id, List.of(WRITER, TARGET, FOLLOWER),
            Duration.ofSeconds(60), Duration.ofMillis(400), Duration.ofSeconds(2), Duration.ofSeconds(8), PgWatchdogMode.OFF);
    }

    private static URI endpoint() {
        return URI.create("http://" + CONSUL.getHost() + ":" + CONSUL.getMappedPort(8500));
    }

    private Future<Void> waitForLeader(long deadline) {
        return AsyncLoop.repeatWhile(() -> admin.getAbs(endpoint() + "/v1/status/leader").timeout(1000).send()
            .compose(response -> {
                if (response.statusCode() == 200 && response.bodyAsString().length() > 2) {
                    return Future.succeededFuture(false);
                }
                if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError("Consul has no leader"));
                return vertx.timer(100).map(true);
            }));
    }
}
