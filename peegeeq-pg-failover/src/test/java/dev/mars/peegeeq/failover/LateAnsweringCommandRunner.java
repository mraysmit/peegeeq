package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Wraps the real command runner. A command that runs the named program runs for real, and its result is returned only
 * when the command's timeout has ended, as from a command that used all of its time. Every other command reaches the
 * real runner unchanged. A caller's budget then runs out after one step succeeded and before the next can start, so
 * that the failure the caller reports for an exhausted budget is exercised.
 */
public final class LateAnsweringCommandRunner implements PgCommandRunner {
    private final Vertx vertx;
    private final PgCommandRunner real;
    private final String program;

    public LateAnsweringCommandRunner(Vertx vertx, PgCommandRunner real, String program) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.real = Objects.requireNonNull(real, "real");
        this.program = Objects.requireNonNull(program, "program");
    }

    @Override
    public Future<PgCommandResult> run(List<String> command, Duration timeout) {
        if (!command.contains(program)) return real.run(command, timeout);
        long answerAt = System.nanoTime() + timeout.toNanos();
        return real.run(command, timeout).compose(result -> {
            // Rounded up to whole milliseconds, so that the answer never comes before the timeout has ended.
            long waitMillis = Math.max(1, (answerAt - System.nanoTime() + 999_999) / 1_000_000);
            return vertx.timer(waitMillis).map(ignored -> result);
        });
    }
}
