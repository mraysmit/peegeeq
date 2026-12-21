package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.async.AsyncLoop;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Configuration control through SQL on the local socket and {@code pg_ctl reload} (plan §9.33, contract 1). Each
 * operation has one budget that covers every command it runs.
 *
 * <p>No reload is sent for a file that PostgreSQL would reject: with an unknown parameter or a syntax error it applies
 * nothing and leaves the load time unchanged, and with an invalid {@code pg_hba.conf} rule it keeps the previous rules
 * (plan §9.33, checks 6 and 7). Both views read the files when they are queried, so they report these before the reload.
 * An invalid value of a known parameter carries the same error text as a valid change that waits for a restart; only
 * {@code pg_settings.pending_restart} after the reload tells them apart (check 8). PostgreSQL applies the other changes
 * of such a file (check 5), and the reload then fails, naming the invalid values.
 *
 * <p>The managed file {@code peegeeq-cluster.conf} holds the PostgreSQL settings that every server of the cluster shares
 * (plan §9.35, contract 3). This adapter reads, replaces, and removes it through the shell, and reports the lines
 * PostgreSQL reads from it. It does not decide what the file holds or when it is reloaded; that is the caller's.
 */
public final class PgSqlConfigurationControl implements PgConfigurationControl {
    @FunctionalInterface
    private interface Parser<T> { T parse(); }
    private static final Logger logger = LoggerFactory.getLogger(PgSqlConfigurationControl.class);
    private static final long POLL_MILLIS = 100;
    private static final String LOAD_TIME = "select extract(epoch from pg_conf_load_time())";
    private static final String SETTINGS = "select json_build_object("
        + "'postmasterStart', (extract(epoch from pg_postmaster_start_time()) * 1000000)::bigint, "
        + "'serverVersion', current_setting('server_version_num')::int, "
        + "'inRecovery', pg_is_in_recovery(), "
        + "'pendingRestart', coalesce((select json_agg(name order by name) from pg_settings where pending_restart), "
        + "'[]'::json))";
    /**
     * The shell commands of the managed file. The path and the content arrive as arguments {@code $1} and {@code $2},
     * unquoted: no argument may contain a double quote, because Windows drops it from a command argument. The data
     * directory path is therefore limited to characters the shell does not split or expand, and the content travels as
     * {@code base64}. A write goes to a temporary file beside the target and is moved into place, so that a reader sees
     * the old file or the new one, never a part.
     */
    private static final String READ_MANAGED = "[ -e $1 ] || exit 3; base64 $1";
    private static final String WRITE_MANAGED = "printf %s $1 | base64 -d > $2.tmp && mv -f $2.tmp $2";
    private static final String REMOVE_MANAGED = "rm -f $1";
    /**
     * The newest timeline history file, which holds every earlier switch, or empty text on the first timeline (OD-85). No
     * backslash and no double quote: the statement is one command argument.
     */
    private static final String HISTORY = "select coalesce((select pg_read_file('pg_wal/' || f) from pg_ls_dir('pg_wal') f "
        + "where f ~ '^[0-9A-F]{8}[.]history$' order by f desc limit 1), '')";
    private static final Pattern SAFE_PATH = Pattern.compile("[A-Za-z0-9_./-]+");
    private final Vertx vertx;
    private final PgCommandRunner runner;
    private final List<String> commandPrefix;
    private final String pgCtl;
    private final String psql;
    private final String dataDirectory;
    private final String managedPath;
    private final String entries;
    private final Duration commandTimeout;

    /**
     * @param dataDirectory  the data directory; only letters, digits, {@code _}, {@code .}, {@code /}, and {@code -},
     *                       because the managed file's commands pass its path to the shell unquoted
     * @param commandTimeout the budget of one operation, covering every command it runs
     */
    public PgSqlConfigurationControl(Vertx vertx, PgCommandRunner runner, List<String> commandPrefix, String pgCtl,
                                     String psql, String dataDirectory, Duration commandTimeout) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.runner = Objects.requireNonNull(runner, "runner");
        this.commandPrefix = List.copyOf(commandPrefix);
        this.pgCtl = requireText(pgCtl, "pgCtl");
        this.psql = requireText(psql, "psql");
        this.dataDirectory = requireText(dataDirectory, "dataDirectory");
        if (!SAFE_PATH.matcher(dataDirectory).matches()) {
            throw new IllegalArgumentException("The data directory path may hold only letters, digits, '_', '.', '/', "
                + "and '-', because the supervisor passes it to the shell unquoted: " + dataDirectory);
        }
        if (commandTimeout == null || commandTimeout.toMillis() <= 0) {
            throw new IllegalArgumentException("Command timeout must be positive");
        }
        this.commandTimeout = commandTimeout;
        this.managedPath = dataDirectory + "/" + MANAGED_FILE;
        // One row per line PostgreSQL reads from the managed file, with the state of the setting it names. The path is
        // a literal: SAFE_PATH holds no quote. pg_settings.sourcefile is the file the value in effect comes from (OD-77).
        this.entries = "select coalesce(json_agg(json_build_object('name', f.name, 'applied', f.applied, "
            + "'error', f.error, 'pendingRestart', coalesce(s.pending_restart, false), 'source', s.source, "
            + "'sourceFile', s.sourcefile) order by f.seqno), '[]'::json) from pg_file_settings f "
            + "left join pg_settings s on s.name = lower(f.name) where f.sourcefile = '" + managedPath + "'";
    }

    @Override
    public Future<PgServerSettings> settings() {
        return sql(deadline(), SETTINGS).map(output -> {
            JsonObject observed = observation(output, () -> new JsonObject(output));
            if (!(observed.getValue("postmasterStart") instanceof Number start)
                    || !(observed.getValue("serverVersion") instanceof Number version)
                    || !(observed.getValue("inRecovery") instanceof Boolean inRecovery)
                    || !(observed.getValue("pendingRestart") instanceof JsonArray pending)) {
                throw new PgConfigurationException("Malformed configuration observation: " + output);
            }
            return observation(output, () -> new PgServerSettings(start.longValue(), version.intValue(), inRecovery,
                pending.stream().map(name -> (String) name).toList()));
        });
    }

    @Override
    public Future<Void> reload() {
        long deadline = deadline();
        return fileErrors(deadline).map(before -> {
                // An invalid value cannot be told apart from a pending restart before the reload (check 8).
                List<Object> refused = before.wholeFile();
                if (!refused.isEmpty()) {
                    throw PgConfigurationException.rejected("The configuration files hold errors that PostgreSQL would "
                        + "reject, so no reload was sent: " + refused);
                }
                return null;
            })
            .compose(ignored -> sql(deadline, LOAD_TIME))
            .compose(before -> run(deadline, pgCtl, "reload", "-D", dataDirectory)
                .map(result -> requireSuccess(result, "pg_ctl reload"))
                .compose(ignored -> awaitChange(deadline, before)))
            .compose(ignored -> fileErrors(deadline)).map(after -> {
                if (!after.wholeFile().isEmpty()) {
                    throw new PgConfigurationException("A configuration file changed during the reload and now holds "
                        + "errors that PostgreSQL rejects: " + after.wholeFile());
                }
                if (!after.invalid().isEmpty()) {
                    throw new PgConfigurationException("PostgreSQL applied the other changes of the reload and reports "
                        + "invalid values, which a restart would not start with: " + after.invalid());
                }
                return null;
            });
    }

    @Override
    public Future<String> verifiedManagedPath() {
        return sql(deadline(), "select pg_has_role(current_user, 'pg_read_all_settings', 'USAGE') "
            + "and has_table_privilege('pg_catalog.pg_file_settings', 'SELECT') "
            + "and current_setting('data_directory') = '" + dataDirectory + "'").map(allowed -> {
                if (!"t".equals(allowed)) {
                    throw new PgConfigurationException("Applying parameters requires pg_read_all_settings, access to "
                        + "pg_file_settings and the configured data directory");
                }
                return managedPath;
            });
    }

    @Override
    public Future<Optional<String>> managedFile() {
        return managedFile(deadline());
    }

    @Override
    public Future<Void> writeManagedFile(String content) {
        if (content == null) {
            return Future.failedFuture(new PgConfigurationException("No content was given for the managed file"));
        }
        long deadline = deadline();
        String encoded = Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
        return run(deadline, "sh", "-c", WRITE_MANAGED, "sh", encoded, managedPath)
            .map(result -> requireSuccess(result, "Managed file write"))
            .compose(ignored -> managedFile(deadline))
            .map(read -> {
                if (!read.equals(Optional.of(content))) {
                    throw new PgConfigurationException("The managed file read back differs from the content written: "
                        + managedPath);
                }
                return null;
            });
    }

    @Override
    public Future<Void> removeManagedFile() {
        long deadline = deadline();
        return run(deadline, "sh", "-c", REMOVE_MANAGED, "sh", managedPath)
            .map(result -> requireSuccess(result, "Managed file removal"))
            .compose(ignored -> managedFile(deadline))
            .map(read -> {
                if (read.isPresent()) {
                    throw new PgConfigurationException("The managed file still exists after its removal: " + managedPath);
                }
                return null;
            });
    }

    @Override
    public Future<List<PgManagedEntry>> managedEntries() {
        return sql(deadline(), entries).map(output -> observation(output, () -> parseEntries(output)));
    }

    @Override
    public Future<List<PgTimelineSwitch>> timelineHistory() {
        return sql(deadline(), HISTORY).map(output -> observation(output, () -> parseHistory(output)));
    }

    /**
     * The lines of a history file: the timeline that ended, the switch position, and the reason. Blank lines and lines
     * that start with {@code #} are skipped, as PostgreSQL skips them.
     */
    private static List<PgTimelineSwitch> parseHistory(String content) {
        List<PgTimelineSwitch> switches = new ArrayList<>();
        for (String line : content.split("\n")) {
            String text = line.strip();
            if (text.isEmpty() || text.startsWith("#")) continue;
            String[] parts = text.split("\\s+", 3);
            if (parts.length < 2) throw new IllegalArgumentException("Not a timeline switch: " + line);
            switches.add(new PgTimelineSwitch(Long.parseLong(parts[0]), PgLsn.parse(parts[1]),
                parts.length == 3 ? parts[2] : ""));
        }
        return List.copyOf(switches);
    }

    /**
     * Exit 3 is the file's absence (OD-78). The content arrives as {@code base64}: the runner merges standard error into
     * the output, and the strict decoder then refuses any message mixed into it instead of reading it as file content.
     */
    private Future<Optional<String>> managedFile(long deadline) {
        return run(deadline, "sh", "-c", READ_MANAGED, "sh", managedPath).map(result -> {
            if (result.exitCode() == 3) return Optional.<String>empty();
            requireSuccess(result, "Managed file read");
            String encoded = result.output().replaceAll("\\s", "");
            return Optional.of(observation(result.output(),
                () -> new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8)));
        });
    }

    private static List<PgManagedEntry> parseEntries(String output) {
        List<PgManagedEntry> entries = new ArrayList<>();
        for (Object row : new JsonArray(output)) {
            if (!(row instanceof JsonObject entry)
                    || !(entry.getValue("applied") instanceof Boolean applied)
                    || !(entry.getValue("pendingRestart") instanceof Boolean pendingRestart)) {
                throw new IllegalArgumentException("Not an observation of managed file entries");
            }
            entries.add(new PgManagedEntry(text(entry, "name"), applied, text(entry, "error"), pendingRestart,
                text(entry, "source"), text(entry, "sourceFile")));
        }
        return List.copyOf(entries);
    }

    /** A field that is a string or JSON null; anything else is not an observation. */
    private static Optional<String> text(JsonObject entry, String field) {
        Object value = entry.getValue(field);
        if (value == null) return Optional.empty();
        if (!(value instanceof String string)) {
            throw new IllegalArgumentException("Managed file entry field " + field + " is not text: " + value);
        }
        return Optional.of(string);
    }

    private Future<PgConfigurationFiles.Errors> fileErrors(long deadline) {
        return sql(deadline, PgConfigurationFiles.ERRORS)
            .map(output -> observation(output, () -> PgConfigurationFiles.parse(output)));
    }

    /**
     * A reload is asynchronous. It is confirmed when the configuration load time has changed. The wait ends with a
     * failure when another observation would not fit in the budget.
     */
    private Future<Void> awaitChange(long deadline, String before) {
        return AsyncLoop.repeatWhile(() -> {
            long started = System.nanoTime();
            return sql(deadline, LOAD_TIME).compose(current -> {
                if (!current.equals(before)) return Future.succeededFuture(false);
                long observation = System.nanoTime() - started;
                if (deadline - System.nanoTime() < 2 * observation + TimeUnit.MILLISECONDS.toNanos(POLL_MILLIS)) {
                    return Future.failedFuture(new PgConfigurationException(
                        "The configuration load time did not change within the budget after pg_ctl reload"));
                }
                return vertx.timer(POLL_MILLIS).map(true);
            });
        });
    }

    /** One statement through the local socket. The trimmed output is the result. */
    private Future<String> sql(long deadline, String statement) {
        return run(deadline, psql, "-X", "-tA", "-v", "ON_ERROR_STOP=1", "-c", statement).map(result -> {
            requireSuccess(result, "Local SQL");
            return result.output().strip();
        });
    }

    /** Every command is bounded by the time that remains. An exhausted budget is a failure. */
    private Future<PgCommandResult> run(long deadline, String... command) {
        long remaining = deadline - System.nanoTime();
        if (remaining < 1_000_000) {
            return Future.failedFuture(new PgConfigurationException(
                "Configuration budget exhausted before " + command[0] + " could run"));
        }
        List<String> full = new ArrayList<>(commandPrefix);
        full.addAll(List.of(command));
        return runner.run(full, Duration.ofNanos(remaining)).transform(outcome -> {
            if (outcome.failed()) {
                PgConfigurationException failure = new PgConfigurationException("Command failed: " + command[0],
                    outcome.cause());
                logger.error("Configuration command failed: {}", command[0], failure);
                return Future.failedFuture(failure);
            }
            if (outcome.result() == null) {
                return Future.failedFuture(new PgConfigurationException("Command returned no result: " + command[0]));
            }
            return Future.succeededFuture(outcome.result());
        });
    }

    private long deadline() {
        return System.nanoTime() + commandTimeout.toNanos();
    }

    private static <T> T observation(String output, Parser<T> parser) {
        try {
            return parser.parse();
        } catch (RuntimeException malformed) {
            throw new PgConfigurationException("Malformed configuration observation: " + output, malformed);
        }
    }

    private static Void requireSuccess(PgCommandResult result, String action) {
        if (result.exitCode() != 0) {
            throw new PgConfigurationException(action + " failed with exit " + result.exitCode() + ": " + result.output());
        }
        return null;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value;
    }
}
