package dev.mars.peegeeq.failover.consul;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.failover.LocalCommandRunner;
import dev.mars.peegeeq.failover.PgAdmissionGate;
import dev.mars.peegeeq.failover.PgCallbacks;
import dev.mars.peegeeq.failover.PgCommandRunner;
import dev.mars.peegeeq.failover.PgControlRecord;
import dev.mars.peegeeq.failover.PgCtlProcessControl;
import dev.mars.peegeeq.failover.PgDeviceWatchdog;
import dev.mars.peegeeq.failover.PgFailoverMonitor;
import dev.mars.peegeeq.failover.PgHbaAdmissionGate;
import dev.mars.peegeeq.failover.PgLeaseProtocolException;
import dev.mars.peegeeq.failover.PgLocalStateStore;
import dev.mars.peegeeq.failover.PgMemberPositions;
import dev.mars.peegeeq.failover.PgNodeConfig;
import dev.mars.peegeeq.failover.PgPrimaryElector;
import dev.mars.peegeeq.failover.PgProcessControl;
import dev.mars.peegeeq.failover.PgProcessControlException;
import dev.mars.peegeeq.failover.PgProcessState;
import dev.mars.peegeeq.failover.PgRestartRequest;
import dev.mars.peegeeq.failover.PgSqlConfigurationControl;
import dev.mars.peegeeq.failover.PgSqlDurabilityControl;
import dev.mars.peegeeq.failover.PgSqlPromotionControl;
import dev.mars.peegeeq.failover.PgSupervisedContainer;
import dev.mars.peegeeq.failover.PgWatchdog;
import dev.mars.peegeeq.failover.PgWatchdogException;
import dev.mars.peegeeq.failover.PgWatchdogMode;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.containers.TestContainerImages;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The monitor's callbacks (plan §9.37, CB2): each event fires its command after its effect succeeded, with the role after
 * the event, and never delays the operation. A real coordinator, a real PostgreSQL that only the supervisor starts, real
 * node-local storage, and real child processes of this JVM's own launcher as the callback commands.
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Isolated
@Timeout(value = 180, unit = TimeUnit.SECONDS)
@io.vertx.junit5.Timeout(value = 180, timeUnit = TimeUnit.SECONDS)
class PgCallbacksIntegrationTest {
    private static final List<String> MEMBERS = List.of("pg-node-1", "pg-node-2", "pg-node-3");
    private static final String TOKEN = "unused-without-acls";
    private static final String JAVA = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(20);
    private static final GenericContainer<?> CONSUL = new GenericContainer<>(TestContainerImages.CONSUL_IMAGE)
        .withExposedPorts(8500)
        .withCommand("agent", "-dev", "-client=0.0.0.0", "-node=consul-1", "-log-level=warn")
        .waitingFor(Wait.forHttp("/v1/status/leader").forPort(8500).withStartupTimeout(Duration.ofSeconds(60)));
    private static final PgSupervisedContainer POSTGRES = new PgSupervisedContainer();
    @TempDir Path stateDirectory;
    @TempDir Path programs;
    private Vertx vertx;
    private WebClient admin;
    private PgCommandRunner runner;
    private PgNodeConfig config;
    private String dataDirectory;
    private PgPrimaryElector elector;
    private PgMemberPositions positions;
    private PgLocalStateStore store;
    private PgProcessControl process;
    private PgAdmissionGate gate;
    private PgCallbacks callbacks;
    private PgFailoverMonitor monitor;
    private Path calls;
    private Path record;
    private Path block;

    @BeforeAll static void startContainers() {
        CONSUL.start();
        POSTGRES.start();
    }

    @AfterAll static void stopContainers() {
        POSTGRES.close();
        CONSUL.stop();
    }

    @BeforeEach void setUp(Vertx vertx, VertxTestContext context) throws IOException {
        this.vertx = vertx;
        admin = WebClient.create(vertx);
        runner = new LocalCommandRunner(vertx);
        calls = programs.resolve("calls");
        record = Files.writeString(programs.resolve("Record.java"), "class Record { public static void main(String[] a) "
            + "throws Exception { java.nio.file.Files.writeString(java.nio.file.Path.of(a[0]), String.join(\" \", "
            + "java.util.Arrays.copyOfRange(a, 1, a.length)) + \"\\n\", java.nio.file.StandardOpenOption.CREATE, "
            + "java.nio.file.StandardOpenOption.APPEND); } }");
        block = Files.writeString(programs.resolve("Block.java"),
            "class Block { public static void main(String[] a) throws Exception { System.in.read(); } }");
        // A 60-second lease and an 8-second stop budget give 52 seconds of ownership without a renewal loop.
        config = new PgNodeConfig("callback-tests", "inc-" + UUID.randomUUID(), "pg-node-1", MEMBERS,
            Duration.ofSeconds(60), Duration.ofMillis(250), Duration.ofSeconds(2), Duration.ofSeconds(8),
            PgWatchdogMode.OFF);
        elector = new PgPrimaryElector(config, new ConsulLeaseCoordinator(vertx, config, endpoint(), "consul-1", TOKEN));
        positions = new ConsulMemberPositions(vertx, config, endpoint(), "consul-1", TOKEN);
        Map<PgCallbacks.Event, List<String>> commands = new EnumMap<>(PgCallbacks.Event.class);
        for (PgCallbacks.Event event : PgCallbacks.Event.values()) {
            commands.put(event, List.of(JAVA, record.toString(), calls.toString()));
        }
        callbacks = new PgCallbacks(runner, commands, Duration.ofSeconds(30), config.clusterId());
        waitForLeader(System.nanoTime() + TimeUnit.SECONDS.toNanos(30))
            .compose(ignored -> POSTGRES.newDataDirectory(runner))
            .compose(created -> {
                dataDirectory = created;
                return POSTGRES.provisionAdmission(runner, created);
            }).compose(ignored -> PgLocalStateStore.open(vertx, stateDirectory, config.nodeId()))
            .onSuccess(opened -> context.verify(() -> {
                store = opened;
                process = control(PgSupervisedContainer.PG_CTL);
                gate = new PgHbaAdmissionGate(vertx, runner, POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, "psql",
                    dataDirectory, POSTGRES.openHba(dataDirectory), POSTGRES.closedHba(dataDirectory), COMMAND_TIMEOUT);
                monitor = monitorWith(callbacks, process);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @AfterEach void tearDown(VertxTestContext context) {
        TestCleanup.run(
                () -> callbacks.drained(),
                () -> POSTGRES.forceStop(runner, dataDirectory),
                () -> elector.close(),
                () -> positions.close(),
                () -> {
                    admin.close();
                    return Future.<Void>succeededFuture();
                })
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aStandbyStartFiresOnStartAsStandby(VertxTestContext context) {
        monitor.startStandby().compose(ignored -> callbacks.drained())
            .onSuccess(ignored -> context.verify(() -> {
                assertEquals(List.of("on_start standby callback-tests"), lines());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aPrimaryStartFiresOnStartAsPrimary(VertxTestContext context) {
        elector.createInitialIntent(initialIntent()).compose(held -> monitor.startPrimary(held))
            .compose(ignored -> callbacks.drained())
            .onSuccess(ignored -> context.verify(() -> {
                assertEquals(List.of("on_start primary callback-tests"), lines());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aDemotionFiresOnStopAsStopped(VertxTestContext context) {
        elector.createInitialIntent(initialIntent()).compose(held -> monitor.startPrimary(held)
                .compose(ignored -> monitor.demote(held, "test demotion")))
            .compose(ignored -> callbacks.drained())
            .onSuccess(ignored -> context.verify(() -> {
                assertEquals(List.of("on_start primary callback-tests", "on_stop stopped callback-tests"), lines());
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
        message = "Demoting local PostgreSQL on node pg-node-1: Lease renewal failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void aFailedRenewalFiresOnStopAfterAConfirmedStop(VertxTestContext context) {
        loseLease(monitor).compose(failure -> {
            assertEquals(0, failure.getSuppressed().length, "Demotion failed");
            return process.status();
        }).compose(status -> {
            assertEquals(PgProcessState.STOPPED, status);
            return callbacks.drained();
        }).onSuccess(ignored -> context.verify(() -> {
            assertEquals(List.of("on_start primary callback-tests", "on_stop stopped callback-tests"), lines());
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
        message = "Demoting local PostgreSQL on node pg-node-1: Lease renewal failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local writer stop is unconfirmed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    void aFailedRenewalFiresNoOnStopWhenTheWriterKeepsRunning(VertxTestContext context) {
        var broken = monitorWith(callbacks, control("/nonexistent/pg_ctl"));
        loseLease(broken).compose(failure -> {
            assertEquals(1, failure.getSuppressed().length);
            assertInstanceOf(PgProcessControlException.class, failure.getSuppressed()[0]);
            return process.status();
        }).compose(status -> {
            assertEquals(PgProcessState.RUNNING, status);
            return callbacks.drained();
        }).onSuccess(ignored -> context.verify(() -> {
            assertEquals(List.of("on_start primary callback-tests"), lines());
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgDeviceWatchdog",
        message = "Watchdog operation failed: keepalive",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgWatchdogException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Demoting local PostgreSQL on node pg-node-1: Watchdog keepalive failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgWatchdogException.class)
    void aFailedKeepaliveFiresOnStopAfterAConfirmedStop(VertxTestContext context) throws IOException {
        // The adapter writes to a regular file so this test never arms the host's watchdog.
        Path device = Files.createFile(stateDirectory.resolve("watchdog"));
        Path timeout = Files.writeString(stateDirectory.resolve("timeout"), "15\n");
        var watchdog = new PgDeviceWatchdog(vertx, device, timeout);
        var required = new PgNodeConfig(config.clusterId(), config.incarnation(), config.nodeId(), MEMBERS,
            config.leaseTtl(), config.loopInterval(), config.requestTimeout(), config.stopTimeout(), PgWatchdogMode.REQUIRED);
        var owner = new PgPrimaryElector(required,
            new ConsulLeaseCoordinator(vertx, required, endpoint(), "consul-1", TOKEN));
        var supervised = monitorWith(callbacks, process, required, owner, watchdog);
        owner.createInitialIntent(initialIntent()).compose(supervised::startPrimary)
            .compose(ignored -> supervised.renew())
            .compose(renewed -> {
                assertTrue(owner.holds(renewed));
                // Leave Consul available. Only the watchdog loses its active channel.
                return watchdog.disarm();
            })
            .compose(ignored -> supervised.renew().transform(renewal -> {
                assertTrue(renewal.failed(), "The monitor accepted a failed keepalive");
                assertInstanceOf(PgWatchdogException.class, renewal.cause());
                assertEquals(0, renewal.cause().getSuppressed().length, "Demotion failed");
                assertFalse(owner.hasFreshOwnership());
                return process.status();
            }))
            .compose(status -> {
                assertEquals(PgProcessState.STOPPED, status);
                return callbacks.drained();
            })
            .transform(TestCleanup.cleanup(watchdog::disarm, owner::close))
            .onSuccess(ignored -> context.verify(() -> {
                assertArrayEquals(new byte[] {0, 'V'}, Files.readAllBytes(device));
                assertEquals(List.of("on_start primary callback-tests", "on_stop stopped callback-tests"), lines());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    private enum KeepaliveFault { THROWS, NO_FUTURE, LATE_REPLY }

    /** Interrupt only the guarded call. The device handles activation, writes and disarm. */
    private record InterruptedKeepalive(PgDeviceWatchdog device, PgPrimaryElector owner, KeepaliveFault fault)
            implements PgWatchdog {
        @Override public Future<Duration> activate() { return device.activate(); }
        @Override public Future<Void> disarm() { return device.disarm(); }
        @Override public Future<Void> keepalive() { return device.keepalive(); }

        @Override public Future<Void> keepalive(BooleanSupplier fresh) {
            assertTrue(fresh.getAsBoolean());
            return switch (fault) {
                case THROWS -> throw new IllegalStateException("Keepalive rejected");
                case NO_FUTURE -> null;
                case LATE_REPLY -> device.keepalive(fresh).map(ignored -> {
                    owner.retire();
                    return null;
                });
            };
        }
    }

    @ParameterizedTest
    @EnumSource(KeepaliveFault.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Demoting local PostgreSQL on node pg-node-1: Watchdog keepalive failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = RuntimeException.class)
    void anInterruptedKeepaliveStopsTheWriter(KeepaliveFault fault, VertxTestContext context) throws IOException {
        Path device = Files.createFile(stateDirectory.resolve("watchdog"));
        Path timeout = Files.writeString(stateDirectory.resolve("timeout"), "15\n");
        var required = new PgNodeConfig(config.clusterId(), config.incarnation(), config.nodeId(), MEMBERS,
            config.leaseTtl(), config.loopInterval(), config.requestTimeout(), config.stopTimeout(), PgWatchdogMode.REQUIRED);
        var owner = new PgPrimaryElector(required,
            new ConsulLeaseCoordinator(vertx, required, endpoint(), "consul-1", TOKEN));
        var watchdog = new InterruptedKeepalive(new PgDeviceWatchdog(vertx, device, timeout), owner, fault);
        var supervised = monitorWith(callbacks, process, required, owner, watchdog);
        owner.createInitialIntent(initialIntent()).compose(supervised::startPrimary)
            .compose(ignored -> supervised.renew().transform(renewal -> {
                assertTrue(renewal.failed(), "The monitor accepted " + fault);
                switch (fault) {
                    case THROWS -> assertInstanceOf(IllegalStateException.class, renewal.cause());
                    case NO_FUTURE -> assertInstanceOf(NullPointerException.class, renewal.cause());
                    case LATE_REPLY -> assertInstanceOf(PgWatchdogException.class, renewal.cause());
                }
                assertEquals(0, renewal.cause().getSuppressed().length, "Demotion failed");
                assertFalse(owner.hasFreshOwnership());
                return process.status();
            })).compose(status -> {
                assertEquals(PgProcessState.STOPPED, status);
                return callbacks.drained();
            }).transform(TestCleanup.cleanup(watchdog::disarm, owner::close))
            .onSuccess(ignored -> context.verify(() -> {
                assertArrayEquals(fault == KeepaliveFault.LATE_REPLY ? new byte[] {0, 'V'} : new byte[] {'V'},
                    Files.readAllBytes(device));
                assertEquals(List.of("on_start primary callback-tests", "on_stop stopped callback-tests"), lines());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aPlannedStopWithReleaseFiresOnStopAsStopped(VertxTestContext context) {
        elector.createInitialIntent(initialIntent()).compose(held -> monitor.startPrimary(held)
                .compose(ignored -> monitor.stopAndRelease(held, "test stop")))
            .compose(ignored -> callbacks.drained())
            .onSuccess(ignored -> context.verify(() -> {
                assertEquals(List.of("on_start primary callback-tests", "on_stop stopped callback-tests"), lines());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aStandbyRestartFiresOnRestartAsStandby(VertxTestContext context) {
        monitor.startStandby().compose(ignored -> monitor.restart(standbyRecord(), PgRestartRequest.now()))
            .compose(result -> {
                assertTrue(result.restarted(), result.reason());
                return callbacks.drained();
            })
            .onSuccess(ignored -> context.verify(() -> {
                assertEquals(List.of("on_start standby callback-tests", "on_restart standby callback-tests"), lines());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aRestartThatDoesNotRunFiresNothing(VertxTestContext context) {
        // A restart that requires a pending parameter, with none pending, restarts nothing and reports nothing.
        var onlyIfPending = new PgRestartRequest(UUID.randomUUID().toString(), true, java.util.Optional.empty(),
            java.util.OptionalInt.empty());
        monitor.startStandby().compose(ignored -> monitor.restart(standbyRecord(), onlyIfPending))
            .compose(result -> {
                assertFalse(result.restarted(), result.reason());
                return callbacks.drained();
            })
            .onSuccess(ignored -> context.verify(() -> {
                assertEquals(List.of("on_start standby callback-tests"), lines());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aReloadFiresOnReloadWithTheObservedRole(VertxTestContext context) {
        monitor.startStandby().compose(ignored -> monitor.reload()).compose(ignored -> callbacks.drained())
            .onSuccess(ignored -> context.verify(() -> {
                assertEquals(List.of("on_start standby callback-tests", "on_reload standby callback-tests"), lines());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aPromotionFiresOnRoleChangeAsPrimary(VertxTestContext context) {
        // The promoted writer holds a slot for each other member, which needs a bounded retention (OD-27).
        POSTGRES.exec(runner, "sh", "-c", "printf 'max_slot_wal_keep_size = 1GB\\n' >> " + dataDirectory
                + "/postgresql.conf")
            .compose(appended -> {
                assertEquals(0, appended.exitCode(), appended.output());
                return monitor.startStandby();
            })
            .compose(ignored -> takeover())
            .compose(held -> monitor.promoteStandby(held))
            .compose(ignored -> callbacks.drained())
            .onSuccess(ignored -> context.verify(() -> {
                assertEquals(List.of("on_start standby callback-tests", "on_role_change primary callback-tests"),
                    lines());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation rejected on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void aRefusedOperationFiresNothing(VertxTestContext context) {
        var unowned = new PgControlRecord(config.controlName(), 1, 1, UUID.randomUUID().toString(), initialIntent());
        monitor.startPrimary(unowned).transform(start -> {
            assertTrue(start.failed(), "A primary start without ownership succeeded");
            return callbacks.drained();
        }).onSuccess(ignored -> context.verify(() -> {
            assertEquals(List.of(), lines(), "A refused operation fired a callback");
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgCallbacks",
        message = "Callback on_start could not run",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aCallbackThatHangsDoesNotDelayTheOperation(VertxTestContext context) {
        // The on_start command blocks until the runner kills it at its 5-second timeout. The start completes first.
        callbacks = new PgCallbacks(runner, Map.of(PgCallbacks.Event.ON_START, List.of(JAVA, block.toString())),
            Duration.ofSeconds(5), config.clusterId());
        var hanging = monitorWith(callbacks, process);
        hanging.startStandby().compose(ignored -> {
            assertFalse(callbacks.drained().isComplete(), "The start waited for its callback");
            // The test ends after the callback's timeout, so that its ERROR line falls inside this test.
            return callbacks.drained();
        }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /**
     * A takeover record held by this node, as the promotion tests build it: pg-node-2 creates the record, confirms a
     * policy that names this node and pg-node-3, and releases it; this node acquires it with withdrawn intent that names
     * pg-node-2 as the previous writer and carries the policy unchanged.
     */
    private Future<PgControlRecord> takeover() {
        var former = new PgNodeConfig(config.clusterId(), config.incarnation(), "pg-node-2", MEMBERS,
            config.leaseTtl(), config.loopInterval(), config.requestTimeout(), config.stopTimeout(), PgWatchdogMode.OFF);
        var history = new PgPrimaryElector(former, new ConsulLeaseCoordinator(vertx, former, endpoint(), "consul-1",
            TOKEN));
        JsonObject policy = new JsonObject().put("revision", 1L)
            .put("requiredStandbyNodeIds", new JsonArray().add("pg-node-1").add("pg-node-3"));
        JsonObject first = new JsonObject().put("writerNodeId", "pg-node-2").put("phase", "WITHDRAWN")
            .put("operationId", UUID.randomUUID().toString()).put("pendingDurabilityPolicy", policy);
        JsonObject takeoverIntent = new JsonObject().put("writerNodeId", "pg-node-1").put("phase", "WITHDRAWN")
            .put("operationId", UUID.randomUUID().toString()).put("previousWriterNodeId", "pg-node-2")
            .put("durabilityPolicy", policy);
        return history.createInitialIntent(first).compose(held -> {
            JsonObject confirmed = held.intent();
            confirmed.put("durabilityPolicy", confirmed.remove("pendingDurabilityPolicy"));
            return history.update(held, confirmed);
        }).compose(history::release)
            .compose(released -> elector.acquireAfterRelease(released, takeoverIntent))
            .transform(TestCleanup.cleanup(history::close));
    }

    /** Renew once with the monitor that will attempt the stop, then remove its control record in Consul. */
    private Future<PgLeaseProtocolException> loseLease(PgFailoverMonitor renewing) {
        return elector.createInitialIntent(initialIntent()).compose(held -> monitor.startPrimary(held))
            .compose(ignored -> renewing.renew())
            .compose(renewed -> admin.deleteAbs(endpoint() + "/v1/kv/" + config.controlName()).timeout(2000).send())
            .compose(response -> {
                assertEquals(200, response.statusCode());
                assertEquals("true", response.bodyAsString());
                return renewing.renew().transform(renewal -> {
                    assertTrue(renewal.failed(), "Renewal succeeded after the record was removed");
                    assertFalse(elector.hasFreshOwnership());
                    return Future.succeededFuture(assertInstanceOf(PgLeaseProtocolException.class, renewal.cause()));
                });
            });
    }

    private PgProcessControl control(String pgCtl) {
        return new PgCtlProcessControl(runner, POSTGRES.prefix(), pgCtl, dataDirectory,
            POSTGRES.logFile(dataDirectory), COMMAND_TIMEOUT);
    }

    private PgFailoverMonitor monitorWith(PgCallbacks commands, PgProcessControl control) {
        var watchdog = new PgDeviceWatchdog(vertx, stateDirectory.resolve("no-watchdog"),
            stateDirectory.resolve("no-watchdog-timeout"));
        return monitorWith(commands, control, config, elector, watchdog);
    }

    private PgFailoverMonitor monitorWith(PgCallbacks commands, PgProcessControl control, PgNodeConfig node,
                                          PgPrimaryElector owner, PgWatchdog watchdog) {
        return PgFailoverMonitor.builder().config(node).elector(owner).store(store).process(control).gate(gate)
            .watchdog(watchdog)
            .durability(new PgSqlDurabilityControl(vertx, runner, POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, "psql",
                dataDirectory, COMMAND_TIMEOUT))
            .promotion(new PgSqlPromotionControl(vertx, runner, POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, "psql",
                dataDirectory, COMMAND_TIMEOUT))
            .positions(positions)
            .configuration(new PgSqlConfigurationControl(vertx, runner, POSTGRES.prefix(), PgSupervisedContainer.PG_CTL,
                "psql", dataDirectory, COMMAND_TIMEOUT))
            .callbacks(commands)
            .build();
    }

    private List<String> lines() throws IOException {
        return Files.exists(calls) ? Files.readAllLines(calls) : List.of();
    }

    /** A record that names another member as writer, as a standby observes it. */
    private PgControlRecord standbyRecord() {
        return new PgControlRecord(config.controlName(), 1, 1, UUID.randomUUID().toString(),
            initialIntent().put("writerNodeId", "pg-node-2"));
    }

    private static JsonObject initialIntent() {
        return new JsonObject().put("writerNodeId", "pg-node-1").put("phase", "WITHDRAWN")
            .put("operationId", UUID.randomUUID().toString())
            .put("pendingDurabilityPolicy", new JsonObject().put("revision", 1L)
                .put("requiredStandbyNodeIds", new JsonArray().add("pg-node-2").add("pg-node-3")));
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
