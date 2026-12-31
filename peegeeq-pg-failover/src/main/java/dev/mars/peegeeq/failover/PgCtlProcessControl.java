package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Process control through PostgreSQL's {@code pg_ctl}, run as child processes of the supervisor
 * against the local data directory.
 *
 * <p>Start inhibitor: {@code standby.signal} in the data directory. While it exists, a start by
 * any entry point comes up in recovery and accepts no writes. {@link #stop} creates it before
 * stopping. Only {@link #startPrimary} removes it.
 */
public final class PgCtlProcessControl implements PgProcessControl {
    private static final Logger logger = LoggerFactory.getLogger(PgCtlProcessControl.class);
    private static final String INHIBITOR = "/standby.signal";
    // Match the command transport in PgSqlConfigurationControl. Only a safe path and base64 payload
    // cross the shell boundary. Write beside the target so that replacement is atomic.
    private static final String WRITE_RECOVERY =
        "umask 077; tmp=$(mktemp $2.XXXXXX) || exit 1; trap 'rm -f $tmp' EXIT; "
        + "sed -e '/^[[:space:]]*primary_conninfo[[:space:]]*=/d' "
        + "-e '/^[[:space:]]*primary_slot_name[[:space:]]*=/d' $2 > $tmp "
        + "&& printf %s $1 | base64 -d >> $tmp && mv -f $tmp $2";
    private static final int EXIT_RUNNING = 0;
    private static final int EXIT_STOPPED = 3;
    // pg_ctl status exits 4 for a path that does not exist and for a directory that is not a database cluster.
    private static final int EXIT_NOT_A_CLUSTER = 4;
    /**
     * The parameters whose value on a standby must be at least the writer's, with their labels in {@code pg_controldata}
     * (PostgreSQL 15). Patroni treats the same five this way ({@code effective_configuration}, plan §9.35, fact 5).
     */
    private static final Map<String, String> HOT_STANDBY = orderedLabels();
    private final PgCommandRunner runner;
    private final List<String> commandPrefix;
    private final String pgCtl;
    private final String pgRewind;
    private final String pgBasebackup;
    private final String pgControldata;
    private final String postgres;
    private final String dataDirectory;
    private final String logFile;
    private final Duration commandTimeout;

    /**
     * @param commandPrefix arguments placed before every command, for example to run as the
     *                      PostgreSQL operating-system user; empty when none is needed
     * @param commandTimeout bound for status and start commands
     */
    public PgCtlProcessControl(PgCommandRunner runner, List<String> commandPrefix, String pgCtl,
                               String dataDirectory, String logFile, Duration commandTimeout) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.commandPrefix = List.copyOf(commandPrefix);
        this.pgCtl = requireText(pgCtl, "pgCtl");
        // Derived, never configured: the server programs share the directory of pg_ctl (plan §9.32).
        this.pgRewind = sibling(pgCtl, "pg_rewind");
        this.pgBasebackup = sibling(pgCtl, "pg_basebackup");
        this.pgControldata = sibling(pgCtl, "pg_controldata");
        this.postgres = sibling(pgCtl, "postgres");
        this.dataDirectory = requireText(dataDirectory, "dataDirectory");
        this.logFile = requireText(logFile, "logFile");
        if (commandTimeout == null || commandTimeout.toSeconds() < 1) {
            throw new IllegalArgumentException("Command timeout must be at least one second");
        }
        this.commandTimeout = commandTimeout;
    }

    @Override
    public Future<PgProcessState> status() {
        return status(commandTimeout);
    }

    /**
     * A standby whose files give a lower value than the writer's for one of {@link #HOT_STANDBY} aborts recovery at
     * start (plan §9.35, check 8). Each start in recovery therefore passes the control file's value on the command line
     * for every such parameter, as Patroni does (OD-75).
     */
    @Override
    public Future<Void> startInRecovery() {
        Budget budget = Budget.of(commandTimeout, "Start timeout exhausted before PostgreSQL could start in recovery");
        return inhibit(commandTimeout)
            .compose(ignored -> recoveryOptions(budget))
            .compose(options -> start(options));
    }

    @Override
    public Future<Void> startPrimary() {
        return run(commandTimeout, "rm", "-f", inhibitor())
            .map(result -> requireSuccess(result, "Removing the start inhibitor"))
            .compose(ignored -> start(List.of()));
    }

    @Override
    public Future<Void> stop(Duration budget) {
        if (budget == null || budget.toMillis() <= 0) {
            return Future.failedFuture(new PgProcessControlException("Stop requires a positive budget"));
        }
        Budget limit = Budget.of(budget, "Stop budget exhausted before PostgreSQL was confirmed stopped");
        // Inhibit first, so that an interrupted stop still cannot be followed by a writable start.
        // A failed inhibitor does not cancel the stop; it fails the result.
        return bounded(limit, remaining -> inhibit(remaining)).transform(inhibited ->
            bounded(limit, this::status).compose(state -> state == PgProcessState.STOPPED
                    ? Future.succeededFuture(state)
                    : bounded(limit, remaining -> stopWith("fast", remaining.dividedBy(2), remaining))
                        .compose(ignored -> bounded(limit, this::status)))
                .compose(state -> state == PgProcessState.STOPPED
                    ? Future.succeededFuture(state)
                    : bounded(limit, remaining -> stopWith("immediate", remaining, remaining))
                        .compose(ignored -> bounded(limit, this::status)))
                .compose(state -> {
                    if (state != PgProcessState.STOPPED) {
                        throw new PgProcessControlException("PostgreSQL is still running after fast and immediate stop");
                    }
                    return inhibited.succeeded() ? Future.<Void>succeededFuture()
                        : Future.<Void>failedFuture(inhibited.cause());
                }));
    }

    @Override
    public Future<Optional<PgDataDirectory>> inspect() {
        return inspect(Budget.of(commandTimeout, "Command timeout exhausted before the data directory was inspected"));
    }

    /**
     * Refused while PostgreSQL runs or when there is no data directory. A target that was not shut down cleanly is
     * first recovered by a start in recovery, with the inhibitor in place and no primary connection, and a fast stop
     * (plan §9.32, check 3). The configuration files are saved before {@code pg_rewind}. Afterwards, whatever its
     * outcome, the inhibitor is recreated, because a rewind removes it (check 4), and the saved files are restored. The
     * saved copy is removed only after the rewound node has its own connection and slot for recovery.
     */
    @Override
    public Future<Void> rewind(PgWriterEndpoint source, String nodeId, Duration budget) {
        Objects.requireNonNull(source, "source");
        String sourceServer = source.connectionInfo(nodeId) + " dbname=postgres";
        if (budget == null || budget.toMillis() <= 0) {
            return Future.failedFuture(new PgProcessControlException("A rewind requires a positive budget"));
        }
        Budget limit = Budget.of(budget, "Rewind budget exhausted before the rewind finished");
        return requireSafeRecoveryPath().compose(ignored -> requireStopped(limit)).compose(exists -> {
            if (!exists) throw new PgProcessControlException("There is no data directory to rewind");
            return inspect(limit);
        }).compose(observed -> observed.orElseThrow().shutDownCleanly() ? Future.<Void>succeededFuture()
                : recoverAfterCrash(limit))
            .compose(ignored -> saveConfiguration(limit))
            // -R makes pg_rewind write the inhibitor itself, so that an interruption after it cannot leave a directory
            // that starts writable. The connection settings it adds are replaced by the saved configuration.
            .compose(ignored -> bounded(limit, remaining -> run(remaining, pgRewind, "-D", dataDirectory, "-R",
                    "--source-server", sourceServer))
                .map(result -> requireSuccess(result, "pg_rewind"))
                .transform(rewound -> afterRewind(limit)
                    .transform(after -> firstFailure(rewound, after))))
            .compose(ignored -> configureRecovery(limit, dataDirectory, source, nodeId))
            .compose(ignored -> removeSavedConfiguration(limit));
    }

    /**
     * Refused while PostgreSQL runs. Saves the configuration files when the data directory exists and no saved copy
     * exists, removes the data directory, and takes a base backup through the node's own slot on the source, without
     * {@code -C}. The backup is taken beside the data directory. There the inhibitor is created, which a base backup
     * without {@code -R} does not write (plan §9.32, check 9). The saved files are restored and the writer
     * and slot are set in the staged copy before PostgreSQL can use it. Only then does the
     * copy take the place of the data directory, and the saved files are removed. An interruption at any step
     * therefore leaves no data directory or a complete one that cannot start writable, never a part of one. The old
     * directory is renamed before its removal for the same reason. A failed base backup keeps the saved files.
     */
    @Override
    public Future<Void> rebuild(PgWriterEndpoint source, String nodeId, Duration budget) {
        Objects.requireNonNull(source, "source");
        String connection = source.connectionInfo(nodeId);
        String slot = PgNodeConfig.slotName(nodeId);
        if (budget == null || budget.toMillis() <= 0) {
            return Future.failedFuture(new PgProcessControlException("A rebuild requires a positive budget"));
        }
        Budget limit = Budget.of(budget, "Rebuild budget exhausted before the rebuild finished");
        String copy = dataDirectory + ".rejoin-copy";
        String old = dataDirectory + ".rejoin-old";
        return requireSafeRecoveryPath().compose(ignored -> requireStopped(limit))
            .compose(exists -> !exists ? Future.<Void>succeededFuture() : saveConfiguration(limit)
                .compose(ignored -> step(limit, "Removing an earlier data directory", "rm", "-rf", old))
                .compose(ignored -> step(limit, "Setting the data directory aside", "mv", dataDirectory, old)))
            .compose(ignored -> step(limit, "Removing the data directory", "rm", "-rf", old, copy))
            .compose(ignored -> step(limit, "pg_basebackup", pgBasebackup, "-d", connection, "-D", copy, "-Fp", "-Xs",
                "-S", slot))
            .compose(ignored -> step(limit, "Creating the start inhibitor", "touch", copy + INHIBITOR))
            .compose(ignored -> restoreConfiguration(limit, copy))
            .compose(ignored -> configureRecovery(limit, copy, source, nodeId))
            .compose(ignored -> step(limit, "Installing the base backup", "mv", copy, dataDirectory))
            .compose(ignored -> removeSavedConfiguration(limit));
    }

    /** Runs one command within the budget. A non-zero exit fails with the name of the step. */
    private Future<Void> step(Budget budget, String action, String... command) {
        return bounded(budget, remaining -> run(remaining, command)).map(result -> requireSuccess(result, action));
    }

    /**
     * Absence first, by the path itself: {@code pg_ctl status} exits 4 both for a path that does not exist and for a
     * directory that is not a database cluster, and only the first is absent. Then the status, then the control file.
     */
    private Future<Optional<PgDataDirectory>> inspect(Budget budget) {
        return bounded(budget, this::exists).compose(exists -> {
            if (!exists) return Future.succeededFuture(Optional.<PgDataDirectory>empty());
            return bounded(budget, this::clusterStatus)
                // The labels are read in the C locale, whatever the host's locale.
                .compose(running -> bounded(budget, remaining -> run(remaining, "env", "LC_ALL=C", pgControldata, "-D",
                    dataDirectory)))
                .map(result -> {
                    requireSuccess(result, "pg_controldata");
                    return Optional.of(controlData(result.output()));
                });
        });
    }

    /**
     * True when the data directory exists and PostgreSQL is stopped, false when the path does not exist. Refused while
     * PostgreSQL runs, and for an existing path that is not a database cluster: a rebuild must never remove it.
     */
    private Future<Boolean> requireStopped(Budget budget) {
        return bounded(budget, this::exists).compose(exists -> !exists ? Future.succeededFuture(false)
            : bounded(budget, this::clusterStatus).map(running -> {
                if (running) {
                    throw new PgProcessControlException(
                        "PostgreSQL is running; a rewind or a rebuild needs a stopped server");
                }
                return true;
            }));
    }

    /** Whether anything exists at the data directory path. */
    private Future<Boolean> exists(Duration timeout) {
        return run(timeout, "test", "-e", dataDirectory).map(result -> result.exitCode() == 0);
    }

    /** Running or stopped, for an existing path. Exit 4 there is a directory that is not a database cluster. */
    private Future<Boolean> clusterStatus(Duration timeout) {
        return run(timeout, pgCtl, "status", "-D", dataDirectory).map(status -> {
            if (status.exitCode() == EXIT_RUNNING) return true;
            if (status.exitCode() == EXIT_STOPPED) return false;
            if (status.exitCode() == EXIT_NOT_A_CLUSTER) {
                throw new PgProcessControlException(dataDirectory + " exists but is not a database cluster directory: "
                    + status.output());
            }
            throw new PgProcessControlException("pg_ctl status exit " + status.exitCode() + ": " + status.output());
        });
    }

    /**
     * Completes crash recovery without removing the inhibitor: a start in recovery with no primary connection, so that
     * only local WAL is replayed, then a fast stop. A clean state is then required.
     */
    private Future<Void> recoverAfterCrash(Budget budget) {
        return bounded(budget, this::inhibit)
            .compose(ignored -> recoveryOptions(budget))
            .compose(options -> bounded(budget, remaining -> run(remaining, pgCtl, "start", "-D", dataDirectory, "-w",
                "-t", String.valueOf(Math.max(1, remaining.toSeconds())), "-l", logFile, "-o",
                startOptions(prepend("-c primary_conninfo=''", options)))))
            .map(result -> requireSuccess(result, "Starting PostgreSQL in recovery to complete crash recovery"))
            .compose(ignored -> bounded(budget, remaining -> stopWith("fast", remaining, remaining)))
            .compose(ignored -> inspect(budget))
            .map(observed -> {
                PgDataDirectory state = observed.orElseThrow();
                if (!state.shutDownCleanly()) {
                    throw new PgProcessControlException("The data directory is not shut down cleanly after crash "
                        + "recovery: " + state.clusterState());
                }
                return null;
            });
    }

    /**
     * Copies every regular top-level {@code *.conf} file of the data directory to the saved copy, unless a saved copy
     * exists: then it holds the files from before the first change of an earlier rewind or rebuild, which are the ones
     * to keep. The copy is written under a temporary name and renamed, so a saved copy is never partial.
     */
    private Future<Void> saveConfiguration(Budget budget) {
        String staging = saved() + ".tmp";
        return bounded(budget, remaining -> run(remaining, "test", "-d", saved())).compose(present -> {
            if (present.exitCode() == 0) return Future.<Void>succeededFuture();
            return bounded(budget, remaining -> run(remaining, "rm", "-rf", staging))
                .map(result -> requireSuccess(result, "Removing a partial configuration copy"))
                .compose(ignored -> bounded(budget, remaining -> run(remaining, "mkdir", "-p", staging)))
                .map(result -> requireSuccess(result, "Creating the configuration copy"))
                .compose(ignored -> bounded(budget, remaining -> run(remaining, "find", dataDirectory, "-maxdepth", "1",
                    "-type", "f", "-name", "*.conf", "-exec", "cp", "-p", "{}", staging + "/", ";")))
                .map(result -> requireSuccess(result, "Copying the configuration files"))
                .compose(ignored -> bounded(budget, remaining -> run(remaining, "mv", staging, saved())))
                .map(result -> requireSuccess(result, "Keeping the configuration copy"));
        });
    }

    /**
     * After a rewind: recreates the inhibitor and restores the saved configuration files, each step run
     * even when the other fails.
     */
    private Future<Void> afterRewind(Budget budget) {
        Future<Void> inhibited = bounded(budget, this::inhibit);
        return inhibited.transform(inhibit -> restoreConfiguration(budget, dataDirectory)
            .transform(restore -> firstFailure(inhibit, restore)));
    }

    /** Reject an unsupported shell path before changing the existing data directory. */
    private Future<Void> requireSafeRecoveryPath() {
        if (!dataDirectory.matches("[A-Za-z0-9_./-]+") || dataDirectory.startsWith("-")) {
            return Future.failedFuture(new PgProcessControlException("Unsafe recovery configuration path"));
        }
        return Future.succeededFuture();
    }

    /** Recovery can need WAL before the standby accepts SQL. The verified writer and local slot
     * replace any previous replication settings while preserving other node settings. */
    private Future<Void> configureRecovery(Budget budget, String directory, PgWriterEndpoint source, String nodeId) {
        String settings = "\nprimary_conninfo = '" + source.connectionInfo(nodeId) + "'\n"
            + "primary_slot_name = '" + PgNodeConfig.slotName(nodeId) + "'\n";
        String encoded = Base64.getEncoder().encodeToString(settings.getBytes(StandardCharsets.UTF_8));
        return step(budget, "Installing recovery settings", "sh", "-c", WRITE_RECOVERY,
            "peegeeq-recovery", encoded, directory + "/postgresql.auto.conf");
    }

    private Future<Void> removeSavedConfiguration(Budget budget) {
        return step(budget, "Removing the configuration copy", "rm", "-rf", saved());
    }

    private Future<Void> restoreConfiguration(Budget budget, String directory) {
        return bounded(budget, remaining -> run(remaining, "test", "-d", saved())).compose(present -> {
            if (present.exitCode() != 0) return Future.<Void>succeededFuture();
            return bounded(budget, remaining -> run(remaining, "find", saved(), "-maxdepth", "1", "-type", "f",
                "-name", "*.conf", "-exec", "cp", "-p", "{}", directory + "/", ";"))
                .map(result -> requireSuccess(result, "Restoring the configuration files"));
        });
    }

    /** The first failure of two settled steps, with the second attached; success when both succeeded. */
    private static Future<Void> firstFailure(io.vertx.core.AsyncResult<?> first, io.vertx.core.AsyncResult<?> second) {
        if (first.failed()) {
            if (second.failed()) first.cause().addSuppressed(second.cause());
            return Future.failedFuture(first.cause());
        }
        return second.failed() ? Future.failedFuture(second.cause()) : Future.succeededFuture();
    }

    /** Parses the three fields of {@code pg_controldata} that a re-join reads. */
    private static PgDataDirectory controlData(String output) {
        String identifier = field(output, "Database system identifier");
        String state = field(output, "Database cluster state");
        String timeline = field(output, "Latest checkpoint's TimeLineID");
        try {
            return new PgDataDirectory(identifier, state, Long.parseLong(Objects.requireNonNull(timeline, "timeline")));
        } catch (RuntimeException malformed) {
            throw new PgProcessControlException("Malformed control data: " + output, malformed);
        }
    }

    private static String field(String output, String label) {
        for (String line : output.split("\n")) {
            if (line.startsWith(label + ":")) return line.substring(label.length() + 1).strip();
        }
        return null;
    }

    /** Where the configuration files are kept during a rewind or a rebuild: next to the data directory, never in it. */
    private String saved() {
        return dataDirectory + ".rejoin-saved";
    }

    /** A PostgreSQL program in the directory of the configured {@code pg_ctl}, or on the path when that has no directory. */
    private static String sibling(String pgCtl, String program) {
        int slash = pgCtl.lastIndexOf('/');
        return slash < 0 ? program : pgCtl.substring(0, slash + 1) + program;
    }

    /**
     * The start options of a start in recovery (plan §9.35, contract 5): {@code -c <name>=<value>} for each parameter of
     * {@link #HOT_STANDBY} whose control-file value is higher than the value the configuration files give. The
     * control file holds the values of the writer whose WAL the node last replayed (check 10); {@code postgres -C}
     * reads the files as a start would (check 11). A read that fails, or output that is not a number, refuses the start
     * before {@code pg_ctl start}; so does a file with an invalid value, which {@code postgres -C} rejects (check 12).
     */
    private Future<List<String>> recoveryOptions(Budget budget) {
        // The labels are read in the C locale, whatever the host's locale.
        Future<String> controlData = bounded(budget, remaining -> run(remaining, "env", "LC_ALL=C", pgControldata,
            "-D", dataDirectory)).map(result -> {
                requireSuccess(result, "pg_controldata");
                return result.output();
            });
        return controlData.compose(output -> {
            Future<List<String>> chain = Future.succeededFuture(new ArrayList<>());
            for (var parameter : HOT_STANDBY.entrySet()) {
                long fromControlFile = number(field(output, parameter.getValue()), "Malformed control data: " + output);
                chain = chain.compose(collected -> bounded(budget, remaining -> run(remaining, postgres, "-D",
                        dataDirectory, "-C", parameter.getKey()))
                    .map(result -> {
                        requireSuccess(result, "postgres -C " + parameter.getKey());
                        long fromFiles = settingValue(parameter.getKey(), result.output());
                        if (fromControlFile > fromFiles) collected.add("-c " + parameter.getKey() + "=" + fromControlFile);
                        return collected;
                    }));
            }
            return chain;
        });
    }

    /**
     * The value that {@code postgres -C} prints. The server logs into the same output, for example that the optional
     * file {@value PgConfigurationControl#MANAGED_FILE} does not exist yet, so the value is the one line that is a number.
     */
    private static long settingValue(String name, String output) {
        List<String> numbers = output.lines().map(String::strip).filter(line -> line.matches("\\d+")).toList();
        return number(numbers.size() == 1 ? numbers.get(0) : null,
            "Malformed value of " + name + " from postgres -C: " + output);
    }

    private static Map<String, String> orderedLabels() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("max_connections", "max_connections setting");
        labels.put("max_worker_processes", "max_worker_processes setting");
        labels.put("max_wal_senders", "max_wal_senders setting");
        labels.put("max_prepared_transactions", "max_prepared_xacts setting");
        labels.put("max_locks_per_transaction", "max_locks_per_xact setting");
        return Collections.unmodifiableMap(labels);
    }

    private static long number(String text, String failure) {
        try {
            return Long.parseLong(Objects.requireNonNull(text, "value"));
        } catch (RuntimeException malformed) {
            throw new PgProcessControlException(failure, malformed);
        }
    }

    private static List<String> prepend(String first, List<String> options) {
        List<String> all = new ArrayList<>();
        all.add(first);
        all.addAll(options);
        return all;
    }

    /** {@code pg_ctl start -o} takes the server options as one argument. */
    private static String startOptions(List<String> options) {
        return String.join(" ", options);
    }

    private Future<Void> start(List<String> options) {
        return status().compose(state -> {
            if (state != PgProcessState.STOPPED) {
                throw new PgProcessControlException("PostgreSQL is already running; start refused");
            }
            List<String> command = new ArrayList<>(List.of(pgCtl, "start", "-D", dataDirectory, "-w",
                "-t", String.valueOf(commandTimeout.toSeconds()), "-l", logFile));
            if (!options.isEmpty()) {
                command.add("-o");
                command.add(startOptions(options));
            }
            return run(commandTimeout.plusSeconds(5), command.toArray(String[]::new));
        }).map(result -> requireSuccess(result, "pg_ctl start")).compose(ignored -> status()).map(state -> {
            if (state != PgProcessState.RUNNING) {
                throw new PgProcessControlException("PostgreSQL is not running after start");
            }
            return null;
        });
    }

    private Future<PgProcessState> status(Duration timeout) {
        return run(timeout, pgCtl, "status", "-D", dataDirectory).map(result -> {
            if (result.exitCode() == EXIT_RUNNING) return PgProcessState.RUNNING;
            if (result.exitCode() == EXIT_STOPPED) return PgProcessState.STOPPED;
            throw new PgProcessControlException("pg_ctl status exit " + result.exitCode() + ": " + result.output());
        });
    }

    /** A stop command's own exit code is not the evidence. The following status observation is. */
    private Future<Void> stopWith(String mode, Duration wait, Duration timeout) {
        return run(timeout, pgCtl, "stop", "-D", dataDirectory, "-m", mode, "-w",
            "-t", String.valueOf(Math.max(1, wait.toSeconds()))).map(result -> {
                if (result.exitCode() != 0) {
                    logger.warn("pg_ctl stop -m {} exit {}: {}", mode, result.exitCode(), result.output());
                }
                return null;
            });
    }

    private Future<Void> inhibit(Duration timeout) {
        return run(timeout, "touch", inhibitor())
            .map(result -> requireSuccess(result, "Creating the start inhibitor"));
    }

    private String inhibitor() {
        return dataDirectory + INHIBITOR;
    }

    @FunctionalInterface
    private interface Step<T> { Future<T> within(Duration remaining); }

    /**
     * The time one operation may take, with the failure that names the operation when that time runs out. An operator
     * who reads the failure then knows which operation did not finish: a stop, a start, an inspection, a rewind, or a
     * rebuild. Derived for each call, never stored.
     */
    private record Budget(long deadline, String exhausted) {
        static Budget of(Duration length, String exhausted) {
            return new Budget(System.nanoTime() + length.toNanos(), exhausted);
        }
    }

    /** Runs the step with the time that remains, or fails with the budget's own failure when none remains. */
    private static <T> Future<T> bounded(Budget budget, Step<T> step) {
        long remaining = budget.deadline() - System.nanoTime();
        if (remaining <= 0) return Future.failedFuture(new PgProcessControlException(budget.exhausted()));
        return step.within(Duration.ofNanos(remaining));
    }

    private Future<PgCommandResult> run(Duration timeout, String... command) {
        if (timeout.toMillis() <= 0) {
            return Future.failedFuture(new PgProcessControlException("No time remains to run " + command[0]));
        }
        List<String> full = new ArrayList<>(commandPrefix);
        full.addAll(List.of(command));
        return Future.succeededFuture()
            .compose(ignored -> Objects.requireNonNull(runner.run(full, timeout), "Missing command future"))
            .transform(outcome -> {
                if (outcome.failed()) {
                    return Future.failedFuture(outcome.cause() instanceof PgProcessControlException
                        ? outcome.cause()
                        : new PgProcessControlException("Command failed: " + command[0], outcome.cause()));
                }
                if (outcome.result() == null) {
                    return Future.failedFuture(new PgProcessControlException("Command returned no result: " + command[0]));
                }
                return Future.succeededFuture(outcome.result());
            });
    }

    private static Void requireSuccess(PgCommandResult result, String action) {
        if (result.exitCode() != 0) {
            throw new PgProcessControlException(action + " failed with exit " + result.exitCode() + ": " + result.output());
        }
        return null;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value;
    }
}
