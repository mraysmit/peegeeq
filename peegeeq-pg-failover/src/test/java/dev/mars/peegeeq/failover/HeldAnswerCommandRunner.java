package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Wraps the real command runner. After {@link #hold}, a command with an argument that contains the marker runs for
 * real, and its result is returned only after {@link #release}. Every other command reaches the real runner unchanged.
 * A test can then cause a fault while the caller is between that command and its next step, a moment that otherwise
 * lasts milliseconds.
 */
public final class HeldAnswerCommandRunner implements PgCommandRunner {
    private final PgCommandRunner real;
    private final String marker;
    private final Promise<Void> reached = Promise.promise();
    private final Promise<Void> released = Promise.promise();
    private volatile boolean holding;

    public HeldAnswerCommandRunner(PgCommandRunner real, String marker) {
        this.real = Objects.requireNonNull(real, "real");
        this.marker = Objects.requireNonNull(marker, "marker");
    }

    @Override
    public Future<PgCommandResult> run(List<String> command, Duration timeout) {
        if (!holding || command.stream().noneMatch(argument -> argument.contains(marker))) {
            return real.run(command, timeout);
        }
        return real.run(command, timeout).compose(result -> {
            reached.tryComplete();
            return released.future().map(result);
        });
    }

    /** Holds the answers from now on. The result completes when the first one is held. */
    public Future<Void> hold() {
        holding = true;
        return reached.future();
    }

    /** Returns every held answer. Later commands are answered at once. */
    public void release() {
        released.tryComplete();
    }
}
