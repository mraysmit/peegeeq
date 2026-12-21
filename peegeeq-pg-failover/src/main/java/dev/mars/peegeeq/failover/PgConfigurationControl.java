package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import java.util.List;
import java.util.Optional;

/**
 * The local server's configuration (plan §9.33, contract 1): its observation and its reload; and the managed file
 * {@code peegeeq-cluster.conf} in the data directory, which holds the cluster-wide PostgreSQL settings (plan §9.35,
 * contract 3). Observations are derived and never stored. Every operation fails with {@link PgConfigurationException}
 * when its result is not confirmed.
 */
public interface PgConfigurationControl {
    /** The name of the managed file in the data directory. Each node's {@code postgresql.conf} includes it. */
    String MANAGED_FILE = "peegeeq-cluster.conf";

    /** The postmaster start time, the server version, the role, and the parameters pending a restart. Fails while stopped. */
    Future<PgServerSettings> settings();

    /**
     * Reloads the configuration files and confirms that the reload happened (plan §9.33, contract 1). An error that makes
     * PostgreSQL reject a whole file (a syntax error, an unknown parameter, an invalid {@code pg_hba.conf} rule) fails
     * the call before any reload is sent. An invalid value of a known parameter can be told apart from a change that
     * waits for a restart only after the reload; it then fails the call, after PostgreSQL applied the other changes.
     */
    Future<Void> reload();

    /** The content of the managed file, byte for byte, or empty when the file does not exist. Needs no running server. */
    Future<Optional<String>> managedFile();

    /** The absolute managed path after confirming that the local role can inspect setting sources. */
    Future<String> verifiedManagedPath();

    /**
     * Replaces the managed file with {@code content} as a whole, then reads it back; the call fails unless the file then
     * holds exactly {@code content}. The file is written beside its final name and moved into place, so a reader sees
     * the old file or the new one, never a part. Nothing is reloaded.
     */
    Future<Void> writeManagedFile(String content);

    /** Removes the managed file and confirms that it is gone. A file that does not exist is not an error. */
    Future<Void> removeManagedFile();

    /**
     * Every line PostgreSQL reads from the managed file, in file order, with the state of the setting it names. Empty
     * when the file does not exist or no configuration file includes it. Fails while the server is stopped.
     */
    Future<List<PgManagedEntry>> managedEntries();

    /**
     * The timeline history of the local server's data, oldest switch first (plan §9.36, OD-82, OD-85). Empty on the first
     * timeline, which has no history file. Fails while the server is stopped, and on a history file that is not one.
     */
    Future<List<PgTimelineSwitch>> timelineHistory();
}
