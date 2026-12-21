package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

/** Local operations on a node whose operator has authenticated with a client certificate. */
@FunctionalInterface
public interface PgOperatorActions {
    Future<JsonObject> execute(String path, JsonObject request);
}
