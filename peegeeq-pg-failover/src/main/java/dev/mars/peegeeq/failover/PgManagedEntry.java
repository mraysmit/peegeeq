package dev.mars.peegeeq.failover;

import java.util.Objects;
import java.util.Optional;

/**
 * One line of the managed file {@code peegeeq-cluster.conf} as PostgreSQL reads it, with the state of the setting it
 * names (plan §9.35, contract 3). The supervisor writes the cluster-wide PostgreSQL settings into that file; this is how
 * it sees whether each setting took effect, waits for a restart, was overridden by another file, or was refused.
 * Observed live, never stored.
 *
 * @param name           the setting name as the line spells it; empty for a line with no setting name (a syntax error)
 * @param applied        PostgreSQL's {@code pg_file_settings.applied}: the value of this line is the one the files now
 *                       select. It describes the files, not what is in effect: before a reload it can be true for a
 *                       value that is not yet in effect (plan §9.35, review finding 1)
 * @param error          the error PostgreSQL reports for this line, if any
 * @param pendingRestart the setting changed in a file and waits for a restart; false when PostgreSQL does not know the
 *                       name
 * @param source         where the value in effect comes from ({@code pg_settings.source}), for example
 *                       {@code configuration file}, {@code command line}, or {@code default}; empty when PostgreSQL
 *                       does not know the name
 * @param sourceFile     the file the value in effect comes from ({@code pg_settings.sourcefile}); empty when it does
 *                       not come from a file or PostgreSQL does not know the name (OD-77)
 */
public record PgManagedEntry(Optional<String> name, boolean applied, Optional<String> error, boolean pendingRestart,
                             Optional<String> source, Optional<String> sourceFile) {
    public PgManagedEntry {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(error, "error");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(sourceFile, "sourceFile");
    }
}
