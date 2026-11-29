package dev.mars.peegeeq.failover;

import java.util.Objects;

/**
 * The stored cluster-wide PostgreSQL parameters with the coordinator's revision of the record. An operator edits the
 * parameters by naming the revision that the edit was based on, so that an edit made from an older read cannot replace a
 * newer one. The revision is coordinator metadata; it is not part of the stored value.
 */
public record PgClusterParametersRecord(long revision, PgClusterParameters parameters) {
    public PgClusterParametersRecord {
        Objects.requireNonNull(parameters, "parameters");
    }
}
