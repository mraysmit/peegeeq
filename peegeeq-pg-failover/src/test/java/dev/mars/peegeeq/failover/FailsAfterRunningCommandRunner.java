package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Reports exit 1 after the selected program and arguments run successfully. The command can include a container
 * prefix. Other commands and real failures pass through unchanged.
 */
public final class FailsAfterRunningCommandRunner implements PgCommandRunner {
    private final PgCommandRunner real;
    private final List<String> command;

    public FailsAfterRunningCommandRunner(PgCommandRunner real, String... command) {
        this.real = Objects.requireNonNull(real, "real");
        this.command = List.of(command);
        if (this.command.isEmpty()) throw new IllegalArgumentException("A program is required");
    }

    @Override
    public Future<PgCommandResult> run(List<String> command, Duration timeout) {
        if (Collections.indexOfSubList(command, this.command) < 0) return real.run(command, timeout);
        return real.run(command, timeout).map(result -> result.exitCode() != 0 ? result
            : new PgCommandResult(1, result.output() + "\n" + this.command.getFirst() + " ran; its result is reported as a failure"));
    }
}
