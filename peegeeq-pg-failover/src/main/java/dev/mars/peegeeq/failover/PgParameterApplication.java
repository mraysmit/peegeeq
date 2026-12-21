package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Applies one authoritative rendering under the monitor's serialization. */
final class PgParameterApplication {
    @FunctionalInterface
    interface Operation<T> { Future<T> execute(); }

    private PgParameterApplication() {
    }

    static Future<PgParametersApplied> apply(Operation<PgProcessState> status,
            PgConfigurationControl control, PgClusterParameters parameters) {
        return Future.succeededFuture().compose(ignored -> Objects.requireNonNull(status.execute(), "status Future"))
            .compose(state -> state == PgProcessState.RUNNING
                    ? observe(control::verifiedManagedPath)
                    : Future.<String>failedFuture(new PgProcessControlException("Applying parameters needs a running server")),
                cause -> Future.failedFuture(cause instanceof PgProcessControlException ? cause
                    : new PgProcessControlException("Could not observe PostgreSQL", cause)))
            .compose(path -> observe(control::managedFile).compose(previous -> {
                String rendering = parameters.render();
                boolean changed = !previous.equals(Optional.of(rendering));
                Future<Void> written = changed ? call(() -> control.writeManagedFile(rendering)) : Future.succeededFuture();
                // A previous attempt may have written this rendering without reloading it.
                return written.compose(ignored -> call(control::reload).compose(Future::succeededFuture,
                        failure -> changed ? restore(control, previous, failure) : Future.failedFuture(failure)))
                    .compose(ignored -> observe(control::managedEntries))
                    .compose(entries -> {
                        confirm(parameters, entries, path);
                        return observe(control::settings);
                    }).map(settings -> new PgParametersApplied(changed, settings.pendingRestart()));
            }));
    }

    private static Future<Void> restore(PgConfigurationControl control, Optional<String> previous, Throwable failure) {
        Future<Void> restored = previous.isPresent()
            ? call(() -> control.writeManagedFile(previous.orElseThrow())) : call(control::removeManagedFile);
        return restored.compose(ignored -> failure instanceof PgConfigurationException rejected && rejected.beforeReload()
            ? Future.<Void>succeededFuture() : call(control::reload)).transform(rollback -> {
                if (rollback.failed() && failure != rollback.cause()) failure.addSuppressed(rollback.cause());
                return Future.failedFuture(failure);
            });
    }

    private static void confirm(PgClusterParameters parameters, List<PgManagedEntry> entries, String path) {
        var missing = new HashSet<>(parameters.parameters().keySet());
        if (!missing.isEmpty() && entries.isEmpty()) {
            throw new PgConfigurationException("The include line is missing for " + path);
        }
        for (PgManagedEntry entry : entries) {
            if (entry == null || entry.name().isEmpty() || !missing.remove(entry.name().orElseThrow())) {
                throw new PgConfigurationException("Unexpected or duplicate managed entry in " + path);
            }
            if (entry.pendingRestart() || entry.source().filter("command line"::equals).isPresent()) continue;
            if (!entry.applied() || entry.error().isPresent() || !entry.sourceFile().equals(Optional.of(path))) {
                throw new PgConfigurationException("Parameter " + entry.name().orElseThrow()
                    + " is not effective from " + path + ". Source: "
                    + entry.sourceFile().orElse(entry.source().orElse("unknown")));
            }
        }
        if (!missing.isEmpty()) throw new PgConfigurationException("Missing managed parameters: " + missing);
    }

    private static <T> Future<T> observe(Operation<T> operation) {
        return call(operation).map(value -> {
            if (value == null) throw new PgConfigurationException("Missing configuration observation");
            return value;
        });
    }

    private static <T> Future<T> call(Operation<T> operation) {
        return Future.succeededFuture().compose(ignored -> Objects.requireNonNull(operation.execute(), "configuration Future"))
            .compose(Future::succeededFuture, failure -> Future.failedFuture(
                failure instanceof PgConfigurationException ? failure
                    : new PgConfigurationException("Parameter application failed", failure)));
    }
}
