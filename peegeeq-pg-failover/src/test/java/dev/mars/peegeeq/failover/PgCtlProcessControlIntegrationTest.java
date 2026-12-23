package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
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
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** Local process control against a real PostgreSQL that only the supervisor starts and stops. */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Isolated
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@io.vertx.junit5.Timeout(value = 120, timeUnit = TimeUnit.SECONDS)
class PgCtlProcessControlIntegrationTest {
    private static final Logger logger = LoggerFactory.getLogger(PgCtlProcessControlIntegrationTest.class);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration STOP_BUDGET = Duration.ofSeconds(10);
    /** A budget or command timeout that a late answer uses up in a test of an exhausted budget. */
    private static final Duration SHORT_TIMEOUT = Duration.ofSeconds(2);
    private static final PgSupervisedContainer POSTGRES = new PgSupervisedContainer();
    private Vertx vertx;
    private PgCommandRunner runner;
    private String dataDirectory;
    private PgProcessControl control;

    @BeforeAll static void startContainer() {
        POSTGRES.start();
    }

    @AfterAll static void stopContainer() {
        POSTGRES.close();
    }

    @BeforeEach void setUp(Vertx vertx, VertxTestContext context) {
        this.vertx = vertx;
        runner = new LocalCommandRunner(vertx);
        POSTGRES.newDataDirectory(runner).onSuccess(created -> context.verify(() -> {
            dataDirectory = created;
            control = control(PgSupervisedContainer.PG_CTL, created);
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @AfterEach void tearDown(VertxTestContext context) {
        POSTGRES.forceStop(runner, dataDirectory)
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void statusReportsStoppedThenRunning(VertxTestContext context) {
        control.status().compose(before -> {
            assertEquals(PgProcessState.STOPPED, before);
            return control.startPrimary();
        }).compose(ignored -> control.status())
            .onSuccess(after -> context.verify(() -> {
                assertEquals(PgProcessState.RUNNING, after);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void primaryStartIsWritable(VertxTestContext context) {
        control.startPrimary().compose(ignored -> POSTGRES.sql(runner, "create table started_writable(i int)"))
            .compose(created -> {
                assertEquals(0, created.exitCode(), created.output());
                return POSTGRES.sql(runner, "select pg_is_in_recovery()");
            }).onSuccess(recovery -> context.verify(() -> {
                assertEquals("f", recovery.output().strip());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void recoveryStartIsReadOnly(VertxTestContext context) {
        control.startInRecovery().compose(ignored -> POSTGRES.sql(runner, "select pg_is_in_recovery()"))
            .compose(recovery -> {
                assertEquals("t", recovery.output().strip());
                return POSTGRES.sql(runner, "create table rejected(i int)");
            }).onSuccess(rejected -> context.verify(() -> {
                assertNotEquals(0, rejected.exitCode());
                assertTrue(rejected.output().contains("read-only"), rejected.output());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void stopEndsTheProcessAndExistingSessions(VertxTestContext context) {
        control.startPrimary().compose(ignored -> {
            Future<PgCommandResult> session = POSTGRES.sql(runner, "select pg_sleep(90)");
            return waitForBackend("pg_sleep", System.nanoTime() + TimeUnit.SECONDS.toNanos(20))
                .compose(observed -> control.stop(STOP_BUDGET))
                .compose(stopped -> session);
        }).compose(session -> {
            assertNotEquals(0, session.exitCode(), "The session survived the stop: " + session.output());
            return control.status();
        }).onSuccess(status -> context.verify(() -> {
            assertEquals(PgProcessState.STOPPED, status);
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void aSecondEntryPointCannotStartAWriterAfterStop(VertxTestContext context) {
        control.startPrimary().compose(ignored -> control.stop(STOP_BUDGET))
            // Bypass the supervisor: start PostgreSQL directly, as an orchestrator or operator would.
            .compose(ignored -> POSTGRES.exec(runner, PgSupervisedContainer.PG_CTL, "start", "-D", dataDirectory,
                "-w", "-t", "20", "-l", POSTGRES.logFile(dataDirectory)))
            .compose(started -> {
                assertEquals(0, started.exitCode(), started.output());
                return POSTGRES.sql(runner, "select pg_is_in_recovery()");
            }).compose(recovery -> {
                assertEquals("t", recovery.output().strip(), "The second entry point started a writable server");
                return POSTGRES.sql(runner, "create table second_entry(i int)");
            }).onSuccess(rejected -> context.verify(() -> {
                assertNotEquals(0, rejected.exitCode());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void stopWhenAlreadyStoppedSucceedsAndStillInhibitsAWriter(VertxTestContext context) {
        control.stop(STOP_BUDGET).compose(ignored -> control.status()).compose(status -> {
            assertEquals(PgProcessState.STOPPED, status);
            return POSTGRES.exec(runner, PgSupervisedContainer.PG_CTL, "start", "-D", dataDirectory,
                "-w", "-t", "20", "-l", POSTGRES.logFile(dataDirectory));
        }).compose(started -> POSTGRES.sql(runner, "select pg_is_in_recovery()"))
            .onSuccess(recovery -> context.verify(() -> {
                assertEquals("t", recovery.output().strip());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void startWhileRunningFails(VertxTestContext context) {
        control.startPrimary().compose(ignored -> control.startPrimary())
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgProcessControlException.class, failure);
                context.completeNow();
            })));
    }

    @Test void missingDataDirectoryFailsStatusStartAndStop(VertxTestContext context) {
        PgProcessControl absent = control(PgSupervisedContainer.PG_CTL, "/var/lib/postgresql/absent");
        absent.status().transform(status -> refused(status, ""))
            .compose(ignored -> absent.startPrimary().transform(start -> refused(start, "")))
            .compose(ignored -> absent.stop(STOP_BUDGET).transform(stop -> refused(stop, "")))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void missingControlBinaryFailsEveryOperation(VertxTestContext context) {
        PgProcessControl broken = control("/nonexistent/pg_ctl", dataDirectory);
        broken.status().transform(status -> refused(status, ""))
            .compose(ignored -> broken.startInRecovery().transform(start -> refused(start, "")))
            .compose(ignored -> broken.stop(STOP_BUDGET).transform(stop -> refused(stop, "")))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aRunnerThatReturnsNoResultFailsEveryOperation(VertxTestContext context) {
        var silent = new PgCtlProcessControl(new NoResultCommandRunner(runner), POSTGRES.prefix(),
            PgSupervisedContainer.PG_CTL, dataDirectory, POSTGRES.logFile(dataDirectory), COMMAND_TIMEOUT);
        String noResult = "Command returned no result";
        silent.status().transform(status -> refused(status, noResult))
            .compose(ignored -> silent.startPrimary().transform(start -> refused(start, noResult)))
            .compose(ignored -> silent.startInRecovery().transform(recovery -> refused(recovery, noResult)))
            .compose(ignored -> silent.stop(STOP_BUDGET).transform(stop -> refused(stop, noResult)))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- start in recovery (plan §9.35, contract 5)

    @Test void aRecoveryStartUsesTheControlFileValueWhenItIsHigherThanTheFiles(VertxTestContext context) {
        // Checks 8 and 11: the control file holds 150 from the last writable run, the files now say 100. A standby
        // started with 100 aborts recovery; started with the option it runs, and the value comes from the command line.
        POSTGRES.raiseControlFileMaxConnections(runner, control, dataDirectory, STOP_BUDGET)
            .compose(ignored -> control.startInRecovery())
            .compose(ignored -> POSTGRES.sql(runner, "select setting || '|' || source || '|' || pg_is_in_recovery() "
                + "from pg_settings where name = 'max_connections'"))
            .onSuccess(observed -> context.verify(() -> {
                assertEquals(0, observed.exitCode(), observed.output());
                assertEquals("150|command line|true", observed.output().strip());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aRecoveryStartWithEqualValuesPassesNoOption(VertxTestContext context) {
        control.startInRecovery()
            .compose(ignored -> POSTGRES.sql(runner, "select count(*) from pg_settings where source = 'command line' "
                + "and name in ('max_connections', 'max_worker_processes', 'max_wal_senders', "
                + "'max_prepared_transactions', 'max_locks_per_transaction')"))
            .onSuccess(observed -> context.verify(() -> {
                assertEquals(0, observed.exitCode(), observed.output());
                assertEquals("0", observed.output().strip(), "A start option was passed although no value is higher");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void anInvalidFileValueRefusesTheRecoveryStartBeforePgCtlStart(VertxTestContext context) {
        // Check 12: postgres -C fails on a file with an invalid value, so the start is refused before pg_ctl start, and
        // no server log is written.
        POSTGRES.exec(runner, "sh", "-c", "printf 'max_connections = nonsense\\n' >> " + dataDirectory + "/postgresql.conf")
            .compose(appended -> {
                assertEquals(0, appended.exitCode(), appended.output());
                return control.startInRecovery().transform(start -> refused(start, "postgres -C max_connections"));
            })
            .compose(ignored -> control.status())
            .compose(status -> {
                assertEquals(PgProcessState.STOPPED, status, "A refused start left PostgreSQL running");
                return POSTGRES.exec(runner, "test", "-e", POSTGRES.logFile(dataDirectory));
            })
            .onSuccess(log -> context.verify(() -> {
                assertEquals(1, log.exitCode(), "pg_ctl start ran although the start was refused");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aRecoveryStartAcceptsAnOptionalConfigurationFileThatDoesNotExist(VertxTestContext context) {
        // Every node's postgresql.conf includes the managed file, and a cluster without shared settings has none. The
        // server then logs a line into the output that the start options are read from (plan §9.35, check 1).
        POSTGRES.exec(runner, "sh", "-c", "printf 'include_if_exists \\047" + PgConfigurationControl.MANAGED_FILE
                + "\\047\\n' >> " + dataDirectory + "/postgresql.conf")
            .compose(appended -> {
                assertEquals(0, appended.exitCode(), appended.output());
                return control.startInRecovery();
            }).compose(ignored -> POSTGRES.sql(runner, "select pg_is_in_recovery()"))
            .onSuccess(recovery -> context.verify(() -> {
                assertEquals("t", recovery.output().strip());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aSettingWithoutOneNumericValueRefusesTheRecoveryStart(VertxTestContext context) {
        // postgres exits 0 without a number, or with two. Neither says what the files give.
        noOrTwoNumbers("no value").compose(ignored -> noOrTwoNumbers("100\n200"))
            .compose(ignored -> control.status())
            .onSuccess(status -> context.verify(() -> {
                assertEquals(PgProcessState.STOPPED, status, "A refused start left PostgreSQL running");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    private Future<Void> noOrTwoNumbers(String output) {
        return new PgCtlProcessControl(new RewrittenOutputCommandRunner(runner, "max_connections", real -> output),
            POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, dataDirectory, POSTGRES.logFile(dataDirectory),
            COMMAND_TIMEOUT).startInRecovery().transform(start -> refused(start, "Malformed value of max_connections"));
    }

    @Test void theCrashRecoveryBeforeARewindUsesTheControlFileValueWhenItIsHigherThanTheFiles(VertxTestContext context) {
        // A rewind first completes the crash recovery of its target with a start in recovery (plan §9.32, check 3),
        // which aborts like any standby start when the files give a lower value than the control file (check 8). The
        // node crashes while running with 150, and its files then give 100. Against an unreachable source the rewind
        // then fails at pg_rewind, after the crash recovery completed.
        var nowhere = new PgWriterEndpoint("pg-nonexistent", 5432, dataDirectory + ".pgpass");
        control.startPrimary()
            .compose(ignored -> POSTGRES.sql(runner, "alter system set max_connections = 150"))
            .compose(altered -> {
                assertEquals(0, altered.exitCode(), altered.output());
                return control.stop(STOP_BUDGET);
            })
            .compose(ignored -> control.startPrimary())
            .compose(ignored -> POSTGRES.exec(runner, PgSupervisedContainer.PG_CTL, "stop", "-D", dataDirectory,
                "-m", "immediate", "-w"))
            .compose(crashed -> {
                assertEquals(0, crashed.exitCode(), crashed.output());
                return POSTGRES.exec(runner, "sed", "-i", "/max_connections/d", dataDirectory + "/postgresql.auto.conf");
            })
            .compose(removed -> {
                assertEquals(0, removed.exitCode(), removed.output());
                return control.rewind(nowhere, "pg-node-2", Duration.ofSeconds(60))
                    .transform(rewind -> refused(rewind, "pg_rewind failed with exit"));
            })
            .compose(ignored -> control.inspect())
            .onSuccess(observed -> context.verify(() -> {
                assertTrue(observed.orElseThrow().shutDownCleanly(),
                    "The crash recovery did not complete: " + observed.orElseThrow().clusterState());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aControlFileThatCannotBeReadRefusesTheRecoveryStart(VertxTestContext context) {
        // pg_controldata runs as echo: it exits 0, and its output is not control data.
        var unreadable = new PgCtlProcessControl(new EchoInsteadCommandRunner(runner, "pg_controldata"),
            POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, dataDirectory, POSTGRES.logFile(dataDirectory),
            COMMAND_TIMEOUT);
        unreadable.startInRecovery().transform(start -> refused(start, "Malformed control data"))
            .compose(ignored -> control.status())
            .onSuccess(status -> context.verify(() -> {
                assertEquals(PgProcessState.STOPPED, status, "A refused start left PostgreSQL running");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    /**
     * Asserts that the operation failed with a {@link PgProcessControlException} whose message starts with the prefix,
     * and succeeds. The next step follows through {@code compose}, so a failed assertion ends the chain with its own
     * message instead of reaching the next step as an unexpected failure.
     */
    private static Future<Void> refused(io.vertx.core.AsyncResult<?> outcome, String messagePrefix) {
        assertTrue(outcome.failed(), "The operation succeeded; expected a failure starting with: " + messagePrefix);
        assertInstanceOf(PgProcessControlException.class, outcome.cause());
        assertTrue(outcome.cause().getMessage().startsWith(messagePrefix), outcome.cause().getMessage());
        return Future.succeededFuture();
    }

    @Test void stopThatCannotFinishFailsWithinItsBudget(VertxTestContext context) {
        // A one-millisecond budget cannot cover one command. The failure must still be prompt.
        long started = System.nanoTime();
        control.startPrimary().compose(ignored -> control.stop(Duration.ofMillis(1)))
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(PgProcessControlException.class, failure);
                assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(30));
                context.completeNow();
            })));
    }

    // ---------------------------------------------------------------- a budget that runs out names its operation

    // Each operation fails when its time runs out between two steps. The failure must name that operation, so that an
    // operator who reads it knows which operation did not finish: a stop, a start, an inspection, a rewind, or a rebuild.

    @Test void aStopWhoseBudgetRunsOutSaysThatTheStopIsUnconfirmed(VertxTestContext context) {
        // The inhibitor is created at the end of the budget, so the status check after it cannot start.
        late("touch", COMMAND_TIMEOUT).stop(SHORT_TIMEOUT)
            .transform(stop -> refused(stop, "Stop budget exhausted before PostgreSQL was confirmed stopped"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aRecoveryStartWhoseTimeRunsOutSaysSoAndStartsNothing(VertxTestContext context) {
        // The inhibitor is created at the end of the command timeout, so the start options cannot be read.
        late("touch", SHORT_TIMEOUT).startInRecovery()
            .transform(start -> refused(start, "Start timeout exhausted before PostgreSQL could start in recovery"))
            .compose(ignored -> control.status())
            .onSuccess(status -> context.verify(() -> {
                assertEquals(PgProcessState.STOPPED, status, "A refused start left PostgreSQL running");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void anInspectionWhoseTimeRunsOutSaysSo(VertxTestContext context) {
        // The existence check answers at the end of the command timeout, so the status check cannot start.
        late("test", SHORT_TIMEOUT).inspect()
            .transform(inspect -> refused(inspect, "Command timeout exhausted before the data directory was inspected"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aRewindWhoseBudgetRunsOutSaysSo(VertxTestContext context) {
        // The existence check answers at the end of the budget, so the rewind stops before it changes anything.
        var nowhere = new PgWriterEndpoint("pg-nonexistent", 5432, dataDirectory + ".pgpass");
        late("test", COMMAND_TIMEOUT).rewind(nowhere, "pg-node-2", SHORT_TIMEOUT)
            .transform(rewind -> refused(rewind, "Rewind budget exhausted before the rewind finished"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aRebuildWhoseBudgetRunsOutSaysSoAndKeepsTheDataDirectory(VertxTestContext context) {
        // The existence check answers at the end of the budget, so the rebuild stops before it removes anything.
        var nowhere = new PgWriterEndpoint("pg-nonexistent", 5432, dataDirectory + ".pgpass");
        late("test", COMMAND_TIMEOUT).rebuild(nowhere, "pg-node-2", SHORT_TIMEOUT)
            .transform(rebuild -> refused(rebuild, "Rebuild budget exhausted before the rebuild finished"))
            .compose(ignored -> control.inspect())
            .onSuccess(observed -> context.verify(() -> {
                assertTrue(observed.isPresent(), "A rebuild that ran out of time removed the data directory");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    /** Process control whose commands that run the program answer only when their timeout has ended. */
    private PgProcessControl late(String program, Duration commandTimeout) {
        return new PgCtlProcessControl(new LateAnsweringCommandRunner(vertx, runner, program), POSTGRES.prefix(),
            PgSupervisedContainer.PG_CTL, dataDirectory, POSTGRES.logFile(dataDirectory), commandTimeout);
    }

    private PgProcessControl control(String pgCtl, String directory) {
        return new PgCtlProcessControl(runner, POSTGRES.prefix(), pgCtl, directory, POSTGRES.logFile(directory),
            COMMAND_TIMEOUT);
    }

    /** Polls every 100 ms until a backend running the given text is visible, and fails on the deadline. */
    private Future<Void> waitForBackend(String text, long deadline) {
        return POSTGRES.sql(runner, "select count(*) from pg_stat_activity where query like '%" + text
                + "%' and pid <> pg_backend_pid()").compose(result -> {
            if (result.exitCode() == 0 && !"0".equals(result.output().strip())) return Future.succeededFuture();
            if (System.nanoTime() >= deadline) {
                return Future.failedFuture(new AssertionError("Backend did not appear: " + result.output()));
            }
            logger.debug("Waiting for backend: {}", result.output());
            return vertx.timer(100).compose(ignored -> waitForBackend(text, deadline));
        });
    }
}
