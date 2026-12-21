package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.failover.consul.ConsulLeaseCoordinator;
import dev.mars.peegeeq.failover.consul.ConsulMemberPositions;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import java.net.URI;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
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
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** Applies the coordinator's rendering and checks the live server, its file and rollback. */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Isolated
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@io.vertx.junit5.Timeout(value = 120, timeUnit = TimeUnit.SECONDS)
class PgApplyParametersIntegrationTest {
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(20);
    private static final String LOAD_TIME = "select extract(epoch from pg_conf_load_time())";
    private static final PgSupervisedContainer POSTGRES = new PgSupervisedContainer();
    @TempDir Path localDirectory;
    private Vertx vertx;
    private PgCommandRunner runner;
    private String dataDirectory;
    private PgProcessControl process;
    private PgConfigurationControl control;
    private PgPrimaryElector elector;
    private PgMemberPositions positions;
    private PgLocalStateStore store;
    private PgFailoverMonitor monitor;
    private static final PgClusterParameters GOOD = new PgClusterParameters(Map.of("work_mem", "8MB"));

    @BeforeAll static void startContainer() {
        POSTGRES.start();
    }

    @AfterAll static void stopContainer() {
        POSTGRES.close();
    }

    @BeforeEach void setUp(Vertx vertx, VertxTestContext context) {
        this.vertx = vertx;
        runner = new LocalCommandRunner(vertx);
        POSTGRES.newDataDirectory(runner).compose(created -> {
            dataDirectory = created;
            process = new PgCtlProcessControl(runner, POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, created,
                POSTGRES.logFile(created), COMMAND_TIMEOUT);
            var prefix = POSTGRES.prefix();
            String ctl = PgSupervisedContainer.PG_CTL;
            control = new PgSqlConfigurationControl(vertx, runner, prefix, ctl, "psql", created, COMMAND_TIMEOUT);
            return PgLocalStateStore.open(vertx, localDirectory, "pg-node-1");
        }).compose(opened -> {
            store = opened;
            var config = new PgNodeConfig("apply", "inc", "pg-node-1", List.of("pg-node-1", "pg-node-2", "pg-node-3"),
                Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5),
                PgWatchdogMode.OFF);
            URI unused = URI.create("http://127.0.0.1:1");
            elector = new PgPrimaryElector(config, new ConsulLeaseCoordinator(vertx, config, unused, "consul", "unused"));
            positions = new ConsulMemberPositions(vertx, config, unused, "consul", "unused");
            var prefix = POSTGRES.prefix();
            String ctl = PgSupervisedContainer.PG_CTL;
            monitor = PgFailoverMonitor.builder().config(config).process(process).store(store).elector(elector)
                .configuration(control).positions(positions)
                .watchdog(new PgDeviceWatchdog(vertx, localDirectory.resolve("device"), localDirectory.resolve("timeout")))
                .gate(new PgHbaAdmissionGate(vertx, runner, prefix, ctl, "psql", dataDirectory,
                    POSTGRES.openHba(dataDirectory), POSTGRES.closedHba(dataDirectory), COMMAND_TIMEOUT))
                .durability(new PgSqlDurabilityControl(vertx, runner, prefix, ctl, "psql", dataDirectory, COMMAND_TIMEOUT))
                .promotion(new PgSqlPromotionControl(vertx, runner, prefix, ctl, "psql", dataDirectory, COMMAND_TIMEOUT))
                .build();
            return process.startPrimary();
        }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @AfterEach void tearDown(VertxTestContext context) {
        TestCleanup.run(() -> positions == null ? Future.succeededFuture() : positions.close(),
                () -> elector == null ? Future.succeededFuture() : elector.close(),
                () -> POSTGRES.forceStop(runner, dataDirectory))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void applyAndClearWhileQuarantined(VertxTestContext context) {
        var parameters = new PgClusterParameters(Map.of("work_mem", "8MB", "max_connections", "150"));
        include().compose(ignored -> store.quarantine("reconciliation"))
            .compose(ignored -> monitor.applyParameters(parameters)).compose(applied -> {
                assertEquals(new PgParametersApplied(true, List.of("max_connections")), applied);
                return sql("show work_mem");
            }).compose(value -> {
                assertEquals("8MB", value);
                return monitor.applyParameters(new PgClusterParameters(Map.of()));
            }).compose(cleared -> {
                assertEquals(new PgParametersApplied(true, List.of()), cleared);
                return sql("show work_mem");
            }).onSuccess(value -> context.verify(() -> {
                assertEquals("4MB", value);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void resumeAfterWriteStillReloads(VertxTestContext context) {
        include().compose(ignored -> control.writeManagedFile(GOOD.render())).compose(ignored -> sql("show work_mem"))
            .compose(before -> {
                assertEquals("4MB", before);
                return monitor.applyParameters(GOOD);
            }).compose(applied -> {
                assertFalse(applied.changed());
                return sql("show work_mem");
            }).onSuccess(value -> context.verify(() -> {
                assertEquals("8MB", value);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgConfigurationException.class)
    void invalidValueRestoresTheEffectiveConfiguration(VertxTestContext context) {
        var invalid = new PgClusterParameters(Map.of("work_mem", "16MB", "checkpoint_timeout", "nonsense"));
        include().compose(ignored -> monitor.applyParameters(GOOD))
            .compose(ignored -> refusal(invalid, "checkpoint_timeout")).compose(previous -> {
                assertEquals(Optional.of(GOOD.render()), previous);
                return sql("show work_mem");
            }).onSuccess(value -> context.verify(() -> {
                assertEquals("8MB", value);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgConfigurationException.class)
    void unknownNameRemovesTheNewFileWithoutReload(VertxTestContext context) {
        include().compose(ignored -> sql(LOAD_TIME)).compose(before ->
            refusal(new PgClusterParameters(Map.of("no_such_parameter", "1")), "no_such_parameter")
                .compose(previous -> {
                    assertTrue(previous.isEmpty());
                    return sql(LOAD_TIME);
                }).map(after -> {
                    assertEquals(before, after);
                    return null;
                })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgConfigurationException.class)
    void missingIncludeFailsAndKeepsTheRendering(VertxTestContext context) {
        refusal(GOOD, "include").onSuccess(current -> context.verify(() -> {
            assertEquals(Optional.of(GOOD.render()), current);
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgConfigurationException.class)
    void aLaterFileWinsAndIsReported(VertxTestContext context) {
        include().compose(ignored -> sql("alter system set work_mem = '16MB'"))
            .compose(ignored -> refusal(GOOD, "work_mem")).compose(current -> {
                assertEquals(Optional.of(GOOD.render()), current);
                return sql("show work_mem");
            }).onSuccess(value -> context.verify(() -> {
                assertEquals("16MB", value);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    void stoppedServerKeepsItsFile(VertxTestContext context) {
        process.stop(COMMAND_TIMEOUT).compose(ignored -> monitor.applyParameters(GOOD).transform(attempt -> {
            assertTrue(attempt.failed());
            assertInstanceOf(PgProcessControlException.class, attempt.cause());
            return control.managedFile();
        })).onSuccess(file -> context.verify(() -> {
            assertTrue(file.isEmpty());
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void aRoleWithoutSourceAccessIsRejected(VertxTestContext context) {
        sql("create role limited login").compose(ignored -> {
            var prefix = new java.util.ArrayList<>(POSTGRES.prefix());
            prefix.addAll(List.of("env", "PGUSER=limited", "PGDATABASE=postgres"));
            return new PgSqlConfigurationControl(vertx, runner, prefix, PgSupervisedContainer.PG_CTL,
                "psql", dataDirectory, COMMAND_TIMEOUT).verifiedManagedPath();
        }).onComplete(context.failing(failure -> context.verify(() -> {
            assertInstanceOf(PgConfigurationException.class, failure);
            assertTrue(failure.getMessage().contains("pg_read_all_settings"), failure.getMessage());
            context.completeNow();
        })));
    }

    private Future<Optional<String>> refusal(PgClusterParameters parameters, String reason) {
        return monitor.applyParameters(parameters).transform(result -> {
            assertTrue(result.failed());
            assertInstanceOf(PgConfigurationException.class, result.cause());
            assertTrue(result.cause().getMessage().contains(reason), result.cause().getMessage());
            return control.managedFile();
        });
    }

    private Future<Void> include() {
        return appendConfiguration("postgresql.conf", "include_if_exists \\047" + PgConfigurationControl.MANAGED_FILE + "\\047");
    }

    private Future<Void> appendConfiguration(String file, String printfLines) {
        return POSTGRES.exec(runner, "sh", "-c", "printf '" + printfLines + "\\n' >> " + dataDirectory + "/" + file)
            .map(result -> {
                assertEquals(0, result.exitCode(), result.output());
                return null;
            });
    }

    /** One statement through the local socket; a non-zero exit fails the chain. The trimmed output is the result. */
    private Future<String> sql(String statement) {
        return POSTGRES.sql(runner, statement).map(result -> {
            assertEquals(0, result.exitCode(), result.output());
            return result.output().strip();
        });
    }
}
