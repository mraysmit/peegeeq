package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.AsyncResult;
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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The configuration adapter (plan §9.33, contract 1) against a real PostgreSQL that only the test starts and stops: the
 * settings observation, a reload that takes effect, and a reload refused before it is sent because a configuration file
 * holds an error that PostgreSQL would apply in part or not at all (checks 5 to 7). Also the managed file that holds the
 * cluster-wide PostgreSQL settings (plan §9.35, contract 3): its write, read back, removal, and the entries PostgreSQL
 * reads from it.
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Isolated
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@io.vertx.junit5.Timeout(value = 120, timeUnit = TimeUnit.SECONDS)
class PgSqlConfigurationControlIntegrationTest {
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(20);
    private static final String LOAD_TIME = "select extract(epoch from pg_conf_load_time())";
    private static final PgSupervisedContainer POSTGRES = new PgSupervisedContainer();
    @TempDir Path localDirectory;
    private Vertx vertx;
    private PgCommandRunner runner;
    private String dataDirectory;
    private PgProcessControl process;
    private PgConfigurationControl control;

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
            control = control(runner, POSTGRES.prefix(), "psql", COMMAND_TIMEOUT);
            return process.startPrimary();
        }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @AfterEach void tearDown(VertxTestContext context) {
        POSTGRES.forceStop(runner, dataDirectory).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- settings

    @Test void theSettingsReportTheRunningServer(VertxTestContext context) {
        sql("select (extract(epoch from pg_postmaster_start_time()) * 1000000)::bigint || '|' "
                + "|| current_setting('server_version_num')").compose(expected -> control.settings().map(settings -> {
            String[] parts = expected.split("\\|");
            assertEquals(Long.parseLong(parts[0]), settings.postmasterStartMicros(), "The postmaster start time differs");
            assertEquals(Integer.parseInt(parts[1]), settings.serverVersion(), "The server version differs");
            assertFalse(settings.inRecovery(), "A writable server was observed in recovery");
            assertEquals(List.of(), settings.pendingRestart(), "A new server has no parameter pending a restart");
            return null;
        })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aServerInRecoveryIsReportedInRecovery(VertxTestContext context) {
        process.stop(COMMAND_TIMEOUT).compose(ignored -> process.startInRecovery())
            .compose(ignored -> control.settings())
            .onSuccess(settings -> context.verify(() -> {
                assertTrue(settings.inRecovery(), "A server in recovery was observed writable");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aRestartParameterChangedByAlterSystemIsPendingAfterTheReload(VertxTestContext context) {
        // Plan §9.33, check 3: a postmaster parameter keeps its value until a restart and is reported pending.
        sql("alter system set max_connections = 150").compose(ignored -> control.reload())
            .compose(ignored -> control.settings()).compose(settings -> {
                assertEquals(List.of("max_connections"), settings.pendingRestart());
                return sql("show max_connections");
            }).onSuccess(effective -> context.verify(() -> {
                assertEquals("100", effective, "A restart parameter took effect without a restart");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- reload

    @Test void aReloadableParameterTakesEffectAndTheLoadTimeChanges(VertxTestContext context) {
        sql(LOAD_TIME).compose(before -> sql("alter system set work_mem = '8MB'")
            .compose(ignored -> control.reload())
            .compose(ignored -> sql("show work_mem"))
            .compose(workMem -> {
                assertEquals("8MB", workMem, "The reloaded setting is not in effect");
                return sql(LOAD_TIME);
            }).map(after -> {
                assertNotEquals(before, after, "The reload did not change the configuration load time");
                return null;
            })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aReloadCommandThatReportsSuccessButIsNotProcessedFailsWithinItsBudget(VertxTestContext context) {
        // The load time is the evidence of a reload, not the exit code of pg_ctl reload (plan §9.33, contract 1). The
        // budget leaves room for slow docker exec calls on the test host (3.7 s for one psql call was seen).
        var budget = Duration.ofSeconds(10);
        var unprocessed = control(new ReloadDoesNotReloadCommandRunner(runner), POSTGRES.prefix(), "psql", budget);
        long started = System.nanoTime();
        sql("alter system set work_mem = '8MB'").compose(ignored -> unprocessed.reload().transform(reload -> {
            refused(reload, "The configuration load time did not change within the budget");
            assertTrue(System.nanoTime() - started < budget.plusSeconds(10).toNanos(), "The wait overran its budget");
            return sql("show work_mem");
        })).onSuccess(workMem -> context.verify(() -> {
            assertEquals("4MB", workMem, "The reload was processed although its signal was not sent");
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void anInvalidValueFailsTheReloadNamesItAndStatesThatTheOtherChangesWereApplied(VertxTestContext context) {
        // Check 5: PostgreSQL applies work_mem and skips checkpoint_timeout. Before a reload an invalid value cannot be
        // told apart from a pending restart (check 8), so the reload is sent, and its failure must say what happened.
        appendConfiguration("postgresql.conf", "work_mem = 8MB\\ncheckpoint_timeout = nonsense")
            .compose(ignored -> control.reload().transform(reload -> {
                assertTrue(reload.failed(), "A reload of a file with an invalid value succeeded");
                assertInstanceOf(PgConfigurationException.class, reload.cause());
                String message = reload.cause().getMessage();
                assertTrue(message.contains("checkpoint_timeout"), message);
                assertTrue(message.contains("applied the other changes"), message);
                return sql("show work_mem");
            }))
            .onSuccess(workMem -> context.verify(() -> {
                assertEquals("8MB", workMem, "The failure says the other changes were applied, and they were not");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void anInvalidValueOfARestartParameterFailsTheReloadAndIsNotReportedPending(VertxTestContext context) {
        // Check 8: shared_buffers = nonsense and a valid max_connections change carry the same error text. Only the
        // invalid one is an error; a restart with it would not start.
        appendConfiguration("postgresql.conf", "shared_buffers = nonsense")
            .compose(ignored -> sql("alter system set max_connections = 150"))
            .compose(ignored -> control.reload().transform(reload -> {
                assertTrue(reload.failed(), "A reload of a file with an invalid restart parameter succeeded");
                assertInstanceOf(PgConfigurationException.class, reload.cause());
                String message = reload.cause().getMessage();
                assertTrue(message.contains("shared_buffers"), message);
                assertFalse(message.contains("max_connections"), "A valid pending restart was reported as an error: "
                    + message);
                return control.settings();
            }))
            .onSuccess(settings -> context.verify(() -> {
                assertEquals(List.of("max_connections"), settings.pendingRestart());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void anUnknownParameterFailsTheReloadAtOnceInsteadOfAtTheEndOfTheBudget(VertxTestContext context) {
        // Check 6: PostgreSQL applies nothing and the load time never changes, so a wait for it would end only at the
        // budget. The failure must come at once and name the parameter.
        long started = System.nanoTime();
        appendConfiguration("postgresql.conf", "no_such_parameter = 1")
            .compose(ignored -> refusedWithoutReload("no_such_parameter"))
            .onSuccess(ignored -> context.verify(() -> {
                assertTrue(System.nanoTime() - started < COMMAND_TIMEOUT.toNanos() / 2,
                    "The refusal waited for the budget instead of failing at once");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void anInvalidAdmissionRuleFailsTheReloadBeforeItIsSent(VertxTestContext context) {
        // Check 7: PostgreSQL changes the load time and keeps its previous pg_hba.conf rules.
        appendConfiguration("pg_hba.conf", "notatype all all trust")
            .compose(ignored -> refusedWithoutReload("notatype"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aReloadAfterARecoveryStartWithTheControlFileValueSucceedsAndReportsItPending(VertxTestContext context) {
        // Plan §9.35, contract 5: a start in recovery passes the control file's 150 for max_connections on the command
        // line, and the files give 100. Before a reload the files' row carries "setting could not be applied" and the
        // parameter is not pending a restart (check 11). After the reload PostgreSQL 15.13 reports it pending a restart
        // (probe of 2026-11-29), so the reload's check of invalid values, which reads after the reload, leaves it out.
        // A restart does not clear it while the control file holds the higher value.
        process.stop(COMMAND_TIMEOUT)
            .compose(ignored -> POSTGRES.raiseControlFileMaxConnections(runner, process, dataDirectory, COMMAND_TIMEOUT))
            .compose(ignored -> process.startInRecovery())
            .compose(ignored -> control.reload())
            .compose(ignored -> control.settings())
            .compose(settings -> {
                assertEquals(List.of("max_connections"), settings.pendingRestart(),
                    "After the reload the command-line value is not reported pending a restart");
                return sql("select setting || '|' || source from pg_settings where name = 'max_connections'");
            })
            .onSuccess(observed -> context.verify(() -> {
                assertEquals("150|command line", observed, "The recovery start did not pass the control file's value");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- dependency failures

    @Test void aStoppedServerFailsBothOperations(VertxTestContext context) {
        process.stop(COMMAND_TIMEOUT)
            .compose(ignored -> control.settings().transform(settings -> refused(settings, "Local SQL failed with exit")))
            .compose(ignored -> control.reload().transform(reload -> refused(reload, "Local SQL failed with exit")))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aRunnerThatReturnsNoResultFailsBothOperations(VertxTestContext context) {
        var silent = control(new NoResultCommandRunner(runner), POSTGRES.prefix(), "psql", COMMAND_TIMEOUT);
        String noResult = "Command returned no result";
        silent.settings().transform(settings -> refused(settings, noResult))
            .compose(ignored -> silent.reload().transform(reload -> refused(reload, noResult)))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void outputThatIsNotAnObservationIsRejected(VertxTestContext context) {
        // echo exits 0 and prints its arguments, so the output is not a query result.
        var echoing = control(runner, POSTGRES.prefix(), "echo", COMMAND_TIMEOUT);
        String malformed = "Malformed configuration observation";
        echoing.settings().transform(settings -> refused(settings, malformed))
            .compose(ignored -> echoing.reload().transform(reload -> refused(reload, malformed)))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.LocalCommandRunner",
        message = "Command could not run: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = IOException.class,
        minOccurrences = 2,
        maxOccurrences = 2)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSqlConfigurationControl",
        message = "Configuration command failed: psql",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class,
        minOccurrences = 2,
        maxOccurrences = 2)
    void aCommandThatCannotRunFailsBothOperationsAndIsLogged(VertxTestContext context) {
        // The command prefix names a program that does not exist on this host.
        var unreachable = control(runner, List.of(localDirectory.resolve("absent").toString()), "psql", COMMAND_TIMEOUT);
        String failed = "Command failed: psql";
        unreachable.settings().transform(settings -> refused(settings, failed))
            .compose(ignored -> unreachable.reload().transform(reload -> refused(reload, failed)))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aBudgetThatCannotCoverOneCommandFailsPromptly(VertxTestContext context) {
        var hurried = control(runner, POSTGRES.prefix(), "psql", Duration.ofMillis(1));
        String exhausted = "Configuration budget exhausted";
        long started = System.nanoTime();
        hurried.settings().transform(settings -> refused(settings, exhausted))
            .compose(ignored -> hurried.reload().transform(reload -> refused(reload, exhausted)))
            .onSuccess(ignored -> context.verify(() -> {
                assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "An exhausted budget did not fail promptly");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- managed file (plan §9.35, contract 3)

    @Test void anAbsentManagedFileReadsAsEmptyAndHasNoEntries(VertxTestContext context) {
        control.managedFile().compose(file -> {
            assertEquals(Optional.empty(), file, "No managed file was written, so none may be read");
            return control.managedEntries();
        }).onSuccess(entries -> context.verify(() -> {
            assertEquals(List.of(), entries, "A file that does not exist has no entries");
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void aWrittenManagedFileIsReadBackAndIsTheFileOnTheServer(VertxTestContext context) {
        // A single quote, a backslash, and a double quote must reach the file unchanged; the rendering doubles the
        // first two, and Windows drops a double quote from a command argument, so the write must not pass the content
        // as plain text.
        String content = new PgClusterParameters(Map.of("log_line_prefix", "it's a\\b \"q\" ", "work_mem", "8MB"))
            .render();
        control.writeManagedFile(content).compose(ignored -> control.managedFile()).compose(read -> {
            assertEquals(Optional.of(content), read, "The managed file read back differs from what was written");
            return sql("select encode(pg_read_binary_file('" + managedPath() + "'), 'base64')");
        }).onSuccess(onServer -> context.verify(() -> {
            assertEquals(content, new String(Base64.getMimeDecoder().decode(onServer), StandardCharsets.UTF_8),
                "The file PostgreSQL reads differs from what was written");
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void aSecondWriteReplacesTheWholeFile(VertxTestContext context) {
        String first = new PgClusterParameters(Map.of("work_mem", "8MB", "maintenance_work_mem", "128MB")).render();
        String second = new PgClusterParameters(Map.of("work_mem", "16MB")).render();
        control.writeManagedFile(first).compose(ignored -> control.writeManagedFile(second))
            .compose(ignored -> control.managedFile())
            .onSuccess(read -> context.verify(() -> {
                assertEquals(Optional.of(second), read, "A setting left out of the new content stayed in the file");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aRemovedManagedFileIsGoneAndARemovalOfAnAbsentFileSucceeds(VertxTestContext context) {
        control.writeManagedFile(new PgClusterParameters(Map.of("work_mem", "8MB")).render())
            .compose(ignored -> control.removeManagedFile())
            .compose(ignored -> control.removeManagedFile())
            .compose(ignored -> control.managedFile())
            .compose(read -> {
                assertEquals(Optional.empty(), read, "The removed managed file is still read");
                return POSTGRES.exec(runner, "test", "-e", managedPath());
            }).onSuccess(exists -> context.verify(() -> {
                assertEquals(1, exists.exitCode(), "The removed managed file still exists on the server");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aRemovalThatLeavesTheFileInPlaceFails(VertxTestContext context) {
        // The removal command is run as echo: it exits 0 and removes nothing. The exit code is not the evidence.
        var keeping = control(new EchoInsteadCommandRunner(runner, "rm -f $1"), POSTGRES.prefix(), "psql",
            COMMAND_TIMEOUT);
        String content = new PgClusterParameters(Map.of("work_mem", "8MB")).render();
        control.writeManagedFile(content)
            .compose(ignored -> keeping.removeManagedFile()
                .transform(remove -> refused(remove, "The managed file still exists after its removal")))
            .compose(ignored -> control.managedFile())
            .onSuccess(read -> context.verify(() -> {
                assertEquals(Optional.of(content), read, "The test's removal command removed the file after all");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void theEntriesReportAnAppliedAPendingAnOverriddenAndAnInvalidLine(VertxTestContext context) {
        // Plan §9.35, checks 2 to 5: work_mem takes effect from the managed file; max_connections waits for a restart;
        // log_min_duration_statement is overridden by ALTER SYSTEM, whose file is read later; checkpoint_timeout has an
        // invalid value, so the reload fails after applying the other lines.
        String content = new PgClusterParameters(Map.of("checkpoint_timeout", "nonsense",
            "log_min_duration_statement", "1s", "max_connections", "150", "work_mem", "8MB")).render();
        appendConfiguration("postgresql.conf", "include_if_exists \\047" + PgConfigurationControl.MANAGED_FILE + "\\047")
            .compose(ignored -> sql("alter system set log_min_duration_statement = '250ms'"))
            .compose(ignored -> control.writeManagedFile(content))
            .compose(ignored -> control.reload().transform(reload -> {
                assertTrue(reload.failed(), "A reload of a managed file with an invalid value succeeded");
                return control.managedEntries();
            }))
            .onSuccess(entries -> context.verify(() -> {
                assertEquals(List.of("checkpoint_timeout", "log_min_duration_statement", "max_connections", "work_mem"),
                    entries.stream().map(entry -> entry.name().orElseThrow()).toList(),
                    "The entries are not the lines of the managed file in file order");
                PgManagedEntry invalid = entries.get(0);
                assertFalse(invalid.applied(), "An invalid value was reported applied");
                assertTrue(invalid.error().isPresent(), "An invalid value has no error");
                assertFalse(invalid.pendingRestart(), "An invalid value was reported pending a restart");
                PgManagedEntry overridden = entries.get(1);
                assertFalse(overridden.applied(), "A line that another file overrides was reported applied");
                assertEquals(Optional.empty(), overridden.error(), "An overridden line has no error");
                assertTrue(overridden.sourceFile().orElseThrow().endsWith("/postgresql.auto.conf"),
                    "The value in effect does not come from postgresql.auto.conf: " + overridden.sourceFile());
                PgManagedEntry pending = entries.get(2);
                assertFalse(pending.applied(), "A value that waits for a restart was reported applied");
                assertTrue(pending.error().isPresent(), "PostgreSQL reports a value that waits for a restart as an error");
                assertTrue(pending.pendingRestart(), "A changed postmaster setting was not reported pending a restart");
                PgManagedEntry applied = entries.get(3);
                assertTrue(applied.applied(), "A value that took effect was not reported applied");
                assertEquals(Optional.empty(), applied.error(), "A value that took effect has an error");
                assertEquals(Optional.of("configuration file"), applied.source());
                assertEquals(Optional.of(managedPath()), applied.sourceFile(),
                    "The value in effect does not come from the managed file");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aWriteWhoseReadBackDiffersFails(VertxTestContext context) {
        // The read runs for real, and its output then shows other content: another writer changed the file.
        String other = Base64.getEncoder().encodeToString("work_mem = '1MB'\n".getBytes(StandardCharsets.UTF_8));
        var rewritten = control(new RewrittenOutputCommandRunner(runner, "exit 3", output -> other), POSTGRES.prefix(),
            "psql", COMMAND_TIMEOUT);
        rewritten.writeManagedFile(new PgClusterParameters(Map.of("work_mem", "8MB")).render())
            .transform(write -> refused(write, "The managed file read back differs from the content written"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aManagedFileReadThatIsNotFileContentIsRejected(VertxTestContext context) {
        var rewritten = control(new RewrittenOutputCommandRunner(runner, "exit 3", output -> "sh: not base64 output!"),
            POSTGRES.prefix(), "psql", COMMAND_TIMEOUT);
        control.writeManagedFile(new PgClusterParameters(Map.of("work_mem", "8MB")).render())
            .compose(ignored -> rewritten.managedFile())
            .transform(read -> refused(read, "Malformed configuration observation"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aWriteThatTheShellCannotCompleteFailsAndIsNotReadBack(VertxTestContext context) {
        // The data directory does not exist, so the shell cannot create the file.
        var absent = new PgSqlConfigurationControl(vertx, runner, POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, "psql",
            dataDirectory + "-absent", COMMAND_TIMEOUT);
        absent.writeManagedFile(new PgClusterParameters(Map.of("work_mem", "8MB")).render())
            .transform(write -> refused(write, "Managed file write failed with exit"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void anEntriesOutputThatIsNotAnObservationIsRejected(VertxTestContext context) {
        var echoing = control(runner, POSTGRES.prefix(), "echo", COMMAND_TIMEOUT);
        echoing.managedEntries().transform(entries -> refused(entries, "Malformed configuration observation"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aStoppedServerFailsTheEntries(VertxTestContext context) {
        process.stop(COMMAND_TIMEOUT)
            .compose(ignored -> control.managedEntries().transform(entries -> refused(entries, "Local SQL failed with exit")))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aRunnerThatReturnsNoResultFailsTheManagedFileOperations(VertxTestContext context) {
        var silent = control(new NoResultCommandRunner(runner), POSTGRES.prefix(), "psql", COMMAND_TIMEOUT);
        String noResult = "Command returned no result";
        silent.managedFile().transform(read -> refused(read, noResult))
            .compose(ignored -> silent.writeManagedFile("x").transform(write -> refused(write, noResult)))
            .compose(ignored -> silent.removeManagedFile().transform(remove -> refused(remove, noResult)))
            .compose(ignored -> silent.managedEntries().transform(entries -> refused(entries, noResult)))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.LocalCommandRunner",
        message = "Command could not run: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = IOException.class,
        minOccurrences = 4,
        maxOccurrences = 4)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSqlConfigurationControl",
        message = "Configuration command failed: sh",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class,
        minOccurrences = 3,
        maxOccurrences = 3)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSqlConfigurationControl",
        message = "Configuration command failed: psql",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aCommandThatCannotRunFailsTheManagedFileOperationsAndIsLogged(VertxTestContext context) {
        var unreachable = control(runner, List.of(localDirectory.resolve("absent").toString()), "psql", COMMAND_TIMEOUT);
        String failed = "Command failed: ";
        unreachable.managedFile().transform(read -> refused(read, failed))
            .compose(ignored -> unreachable.writeManagedFile("x").transform(write -> refused(write, failed)))
            .compose(ignored -> unreachable.removeManagedFile().transform(remove -> refused(remove, failed)))
            .compose(ignored -> unreachable.managedEntries().transform(entries -> refused(entries, failed)))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aBudgetThatCannotCoverOneCommandFailsTheManagedFileOperationsPromptly(VertxTestContext context) {
        var hurried = control(runner, POSTGRES.prefix(), "psql", Duration.ofMillis(1));
        String exhausted = "Configuration budget exhausted";
        hurried.managedFile().transform(read -> refused(read, exhausted))
            .compose(ignored -> hurried.writeManagedFile("x").transform(write -> refused(write, exhausted)))
            .compose(ignored -> hurried.removeManagedFile().transform(remove -> refused(remove, exhausted)))
            .compose(ignored -> hurried.managedEntries().transform(entries -> refused(entries, exhausted)))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aDataDirectoryPathThatTheShellWouldSplitIsRefusedAtConstruction() {
        // The path reaches the shell unquoted, because Windows drops a double quote from a command argument.
        for (String path : List.of("/var/lib/postgresql/data dir", "/data;rm", "/data'x", "/data$HOME", "")) {
            assertThrows(IllegalArgumentException.class, () -> new PgSqlConfigurationControl(vertx, runner,
                POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, "psql", path, COMMAND_TIMEOUT), path);
        }
    }

    // ---------------------------------------------------------------- timeline history (plan §9.36, OD-82, OD-85)

    @Test void theFirstTimelineHasAnEmptyHistory(VertxTestContext context) {
        control.timelineHistory().onSuccess(history -> context.verify(() -> {
            assertEquals(List.of(), history, "A new cluster has had no promotion");
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void eachPromotionAddsItsSwitchToTheHistory(VertxTestContext context) {
        // Two promotions: timeline 1 ends, then timeline 2. The newest history file holds both switches.
        promote().compose(ignored -> promote())
            .compose(ignored -> sql("select pg_current_wal_lsn()"))
            .compose(current -> control.timelineHistory().map(history -> {
                assertEquals(List.of(1L, 2L), history.stream().map(PgTimelineSwitch::timeline).toList());
                assertTrue(history.get(0).switchPosition().compareTo(history.get(1).switchPosition()) <= 0,
                    "The switches are not in WAL order: " + history);
                assertTrue(history.get(1).switchPosition().compareTo(PgLsn.parse(current)) <= 0,
                    "A switch lies beyond the current WAL position: " + history);
                assertFalse(history.get(0).reason().isBlank(), "A switch has no reason: " + history);
                return null;
            }))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aStoppedServerFailsTheHistory(VertxTestContext context) {
        process.stop(COMMAND_TIMEOUT)
            .compose(ignored -> control.timelineHistory().transform(history -> refused(history, "Local SQL failed with exit")))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aHistoryFileThatIsNotOneIsRejected(VertxTestContext context) {
        // The newest history file name holds text that is not a timeline switch.
        POSTGRES.exec(runner, "sh", "-c", "printf 'not a switch\\n' > " + dataDirectory + "/pg_wal/00000009.history")
            .compose(written -> {
                assertEquals(0, written.exitCode(), written.output());
                return control.timelineHistory().transform(history -> refused(history,
                    "Malformed configuration observation"));
            })
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /** Ends the current timeline: a stop, a start in recovery, and a promotion, which waits until it is writable. */
    private Future<Void> promote() {
        return process.stop(COMMAND_TIMEOUT).compose(ignored -> process.startInRecovery())
            .compose(ignored -> POSTGRES.exec(runner, PgSupervisedContainer.PG_CTL, "promote", "-D", dataDirectory, "-w"))
            .map(promoted -> {
                assertEquals(0, promoted.exitCode(), promoted.output());
                return null;
            });
    }

    // ---------------------------------------------------------------- helpers

    private String managedPath() {
        return dataDirectory + "/" + PgConfigurationControl.MANAGED_FILE;
    }

    /**
     * The reload fails with a {@link PgConfigurationException} that names the entry, and no reload was sent: the load
     * time is unchanged.
     */
    private Future<Void> refusedWithoutReload(String entry) {
        return sql(LOAD_TIME).compose(before -> control.reload().transform(reload -> {
            assertTrue(reload.failed(), "A reload of a configuration file with an error succeeded");
            assertInstanceOf(PgConfigurationException.class, reload.cause());
            assertTrue(reload.cause().getMessage().contains(entry), reload.cause().getMessage());
            return sql(LOAD_TIME);
        }).map(after -> {
            assertEquals(before, after, "A reload was sent for a configuration file with an error");
            return null;
        }));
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

    private PgConfigurationControl control(PgCommandRunner commands, List<String> prefix, String psql, Duration timeout) {
        return new PgSqlConfigurationControl(vertx, commands, prefix, PgSupervisedContainer.PG_CTL, psql, dataDirectory,
            timeout);
    }

    /**
     * Asserts that the operation failed with a {@link PgConfigurationException} whose message starts with the prefix,
     * and succeeds, so that a failed assertion ends the chain with its own message.
     */
    private static Future<Void> refused(AsyncResult<?> outcome, String messagePrefix) {
        assertTrue(outcome.failed(), "The operation succeeded; expected a failure starting with: " + messagePrefix);
        assertInstanceOf(PgConfigurationException.class, outcome.cause());
        assertTrue(outcome.cause().getMessage().startsWith(messagePrefix), outcome.cause().getMessage());
        return Future.succeededFuture();
    }
}
