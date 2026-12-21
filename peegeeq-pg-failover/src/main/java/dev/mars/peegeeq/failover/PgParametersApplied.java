package dev.mars.peegeeq.failover;

import java.util.List;

/** The file change and the server's restart flags observed after applying cluster parameters. */
public record PgParametersApplied(boolean changed, List<String> pendingRestart) {
    public PgParametersApplied {
        pendingRestart = List.copyOf(pendingRestart);
    }
}
