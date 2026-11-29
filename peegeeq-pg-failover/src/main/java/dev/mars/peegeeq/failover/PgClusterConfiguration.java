package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import java.util.Optional;

/**
 * Coordinator port for the two cluster-wide records that every supervisor of a cluster must apply alike, separate from
 * the lease port (plan §9.34, contract 3, OD-68; plan §9.35, contract 2, OD-69):
 * <ul>
 *   <li>the cluster settings, the lease timing of every supervisor;</li>
 *   <li>the cluster parameters, the PostgreSQL settings of every server.</li>
 * </ul>
 * Each is one record per cluster incarnation, under its own key, so that access control can let a person tune
 * PostgreSQL without letting them change the lease timing, and the other way round. A write never needs the writer
 * lease; an edit is guarded by the record's revision instead. Every operation has a request deadline and fails with
 * {@link PgClusterConfigurationException}, including a synchronous throw; a timeout or lost reply never counts as
 * success. A stored value that is not a valid record fails the read; nothing is adjusted (OD-66, OD-71).
 */
public interface PgClusterConfiguration {
    /** An authoritative read of the cluster settings. Empty when no record exists. */
    Future<Optional<PgClusterSettingsRecord>> read();

    /** Writes the first cluster settings record and returns it as read back. Fails when a record exists. */
    Future<PgClusterSettingsRecord> create(PgClusterSettings settings);

    /**
     * Replaces the settings only when the record is still at the revision of {@code expected}, and returns the new record
     * as read back. A record that changed since fails the call and changes nothing.
     */
    Future<PgClusterSettingsRecord> update(PgClusterSettingsRecord expected, PgClusterSettings settings);

    /**
     * An authoritative read of the cluster parameters. Empty when no record exists: the cluster then has no
     * cluster-wide PostgreSQL settings, and each server keeps the settings of its own files (OD-73).
     */
    Future<Optional<PgClusterParametersRecord>> readParameters();

    /** Writes the first cluster parameters record and returns it as read back. Fails when a record exists. */
    Future<PgClusterParametersRecord> createParameters(PgClusterParameters parameters);

    /**
     * Replaces the parameters only when the record is still at the revision of {@code expected}, and returns the new
     * record as read back. A record that changed since fails the call and changes nothing.
     */
    Future<PgClusterParametersRecord> updateParameters(PgClusterParametersRecord expected,
                                                       PgClusterParameters parameters);

    /** Frees client resources. */
    Future<Void> close();
}
