package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

/** Local operations on a node whose operator has authenticated with a client certificate. */
@FunctionalInterface
public interface PgOperatorActions {
    default Future<JsonObject> writerStatus() {
        return Future.failedFuture(new IllegalStateException("No writer supervisor"));
    }

    Future<JsonObject> execute(String path, JsonObject request);
}
