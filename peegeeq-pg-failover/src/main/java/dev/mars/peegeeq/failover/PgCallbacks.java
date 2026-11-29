package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The deployment's own commands that run when the supervisor starts, stops, restarts, or reloads PostgreSQL, or
 * changes the node's role (plan §9.37, owner answer 14), for example to move a virtual address or tell a load balancer.
 * Patroni has the same five callbacks and passes "the action, role and cluster name"; this class passes those three
 * arguments, in that order, after the configured command.
 *
 * <p>A callback never changes or delays the operation it follows: {@link #fire} queues the command and returns at once.
 * Callbacks run one at a time, in the order of their events, so that a stop and the start after it reach the
 * deployment in that order (OD-84). A command that exits non-zero, cannot start, or outlives the timeout is logged at
 * ERROR with its output, and the next callback still runs. Callbacks run on the supervisor's own host, without the
 * PostgreSQL command prefix (OD-83).
 */
public final class PgCallbacks {
    private static final Logger logger = LoggerFactory.getLogger(PgCallbacks.class);

    /** The events a callback can follow, with the action name the command receives. */
    public enum Event {
        ON_START("on_start"), ON_STOP("on_stop"), ON_RESTART("on_restart"), ON_RELOAD("on_reload"),
        ON_ROLE_CHANGE("on_role_change");

        private final String action;

        Event(String action) {
            this.action = action;
        }

        public String action() {
            return action;
        }
    }

    private final PgCommandRunner runner;
    private final Map<Event, List<String>> commands;
    private final Duration timeout;
    private final String clusterId;
    private Future<Void> tail = Future.succeededFuture();

    /**
     * @param commands  the command of each event, as a list of arguments; an event without an entry has no callback
     * @param timeout   how long one command may run before the runner kills it
     * @param clusterId the cluster identity every command receives as its last argument
     */
    public PgCallbacks(PgCommandRunner runner, Map<Event, List<String>> commands, Duration timeout, String clusterId) {
        Objects.requireNonNull(commands, "commands");
        Map<Event, List<String>> copied = new EnumMap<>(Event.class);
        commands.forEach((event, command) -> {
            if (Objects.requireNonNull(command, "command").isEmpty()) {
                throw new IllegalArgumentException("The callback command of " + event.action() + " is empty");
            }
            copied.put(Objects.requireNonNull(event, "event"), List.copyOf(command));
        });
        if (timeout == null || timeout.toMillis() <= 0) {
            throw new IllegalArgumentException("The callback timeout must be positive");
        }
        PgNodeConfig.requireIdentity(clusterId);
        if (!copied.isEmpty()) Objects.requireNonNull(runner, "runner");
        this.runner = runner;
        this.commands = Map.copyOf(copied);
        this.timeout = timeout;
        this.clusterId = clusterId;
    }

    /** No callbacks: every event runs nothing. */
    public static PgCallbacks none() {
        return new PgCallbacks(null, Map.of(), Duration.ofSeconds(1), "none");
    }

    /**
     * Queues the event's command behind the earlier callbacks and returns at once. The command receives the action, the
     * role after the event, and the cluster identity. Its outcome is logged, never returned to the operation.
     */
    public synchronized void fire(Event event, String role) {
        List<String> command = commands.get(Objects.requireNonNull(event, "event"));
        if (command == null) return;
        List<String> full = new ArrayList<>(command);
        full.add(event.action());
        full.add(Objects.requireNonNull(role, "role"));
        full.add(clusterId);
        tail = tail.transform(previous -> run(event, full));
    }

    /** Completes when every callback fired so far has ended, whatever its outcome. */
    public synchronized Future<Void> drained() {
        return tail;
    }

    private Future<Void> run(Event event, List<String> command) {
        Future<PgCommandResult> ran;
        try {
            ran = runner.run(command, timeout);
        } catch (RuntimeException rejected) {
            ran = Future.failedFuture(rejected);
        }
        return ran.transform(outcome -> {
            if (outcome.failed()) {
                logger.error("Callback {} could not run: {}", event.action(), command, outcome.cause());
            } else if (outcome.result() == null) {
                logger.error("Callback {} returned no result: {}", event.action(), command);
            } else if (outcome.result().exitCode() != 0) {
                logger.error("Callback {} failed: exit {} from {}: {}", event.action(), outcome.result().exitCode(),
                    command, outcome.result().output().strip());
            }
            return Future.<Void>succeededFuture();
        });
    }
}
