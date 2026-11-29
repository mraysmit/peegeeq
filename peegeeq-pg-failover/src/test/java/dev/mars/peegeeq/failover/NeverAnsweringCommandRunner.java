package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Wraps the real command runner. A command with an argument that contains the marker is not run, and its Future never
 * completes: the port forbids that, because a runner bounds every command by its timeout. Every other command reaches
 * the real runner unchanged. This makes the contract violation happen, so that a caller's own deadline is exercised.
 */
public final class NeverAnsweringCommandRunner implements PgCommandRunner {
    private final PgCommandRunner real;
    private final String marker;

    public NeverAnsweringCommandRunner(PgCommandRunner real, String marker) {
        this.real = Objects.requireNonNull(real, "real");
        this.marker = Objects.requireNonNull(marker, "marker");
    }

    @Override
    public Future<PgCommandResult> run(List<String> command, Duration timeout) {
        if (command.stream().noneMatch(argument -> argument.contains(marker))) return real.run(command, timeout);
        return Promise.<PgCommandResult>promise().future();
    }
}
