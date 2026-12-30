package dev.mars.peegeeq.sidecar;

import dev.mars.peegeeq.api.lifecycle.CloseSteps;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Supplier;

/**
 * Standalone launcher for {@link PgPrimaryCheckVerticle}.
 *
 * <p>Reads configuration from system properties. Deploy one instance per PostgreSQL node.
 *
 * <pre>
 * java -Dpg.host=db-node-1 \
 *      -Dpg.port=5432 \
 *      -Dpg.pool.max-size=2 \
 *      -Dpg.database=postgres \
 *      -Dpg.user=haproxy_check \
 *      -Dpg.password= \
 *      -Dhttp.port=8008 \
 *      -jar peegeeq-pg-sidecar.jar
 * </pre>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-05-10
 */
public class PgPrimaryCheckMain {

    private static final Logger logger = LoggerFactory.getLogger(PgPrimaryCheckMain.class);

    static Future<Void> closeAfterFailure(Throwable startup, Supplier<Future<Void>> close) {
        return CloseSteps.after(Future.failedFuture(startup), logger)
                .then("Vert.x", close)
                .result();
    }

    static JsonObject configuration(java.util.Properties supplied) {
        var config = new JsonObject();
        var defaults = PgPrimaryCheckVerticle.DEFAULTS;
        for (String key : defaults.keySet()) {
            String value = supplied.getProperty(key, defaults.getString(key));
            switch (key) {
                case "pg.port", "pg.pool.max-size", "http.port" -> config.put(key, Integer.parseInt(value));
                default -> config.put(key, value);
            }
        }
        return config;
    }

    public static void main(String[] args) {
        JsonObject config = configuration(System.getProperties());

        logger.info("Starting PgPrimaryCheckVerticle with config: pg={}:{}, http.port={}",
                config.getString("pg.host"),
                config.getInteger("pg.port"),
                config.getInteger("http.port"));

        Vertx vertx = Vertx.vertx();

        vertx.deployVerticle(
                new PgPrimaryCheckVerticle(),
                new DeploymentOptions().setConfig(config)
        ).onFailure(failure -> closeAfterFailure(failure, vertx::close)
                .onFailure(cause -> {
                    logger.error("Failed to start PgPrimaryCheckVerticle", cause);
                    System.exit(1);
                }));
    }
}
