package dev.mars.peegeeq.db.connection;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.pgclient.PgConnection;
import java.util.concurrent.TimeUnit;

/** SQL and HTTPS must name the same writable node within one probe deadline. */
final class PgWriterProbe {
    record Writer(String node, long generation, String holder, String operation, long revision) {}
    private final Vertx vertx;
    private final PgListenOptions settings;
    private final HttpClient client;

    PgWriterProbe(Vertx vertx, PgListenOptions settings) {
        this.vertx = vertx;
        this.settings = settings;
        if (settings.url() == null) {
            client = null;
        } else {
            var options = new HttpClientOptions().setSsl(true).setVerifyHost(true)
                .setConnectTimeout(settings.probe()).setKeepAlive(false);
            if (!settings.trustFile().isEmpty()) {
                options.setTrustOptions(new PemTrustOptions().addCertPath(settings.trustFile()));
            }
            client = vertx.createHttpClient(options);
        }
    }

    Future<Writer> check(PgConnection connection) {
        return connection.query("""
            SELECT current_setting('peegeeq.node_id', true) AS node_id,
                   pg_is_in_recovery() OR current_setting('transaction_read_only')::boolean AS read_only
            """).execute().compose(rows -> {
                var row = rows.iterator().next();
                if (!Boolean.FALSE.equals(row.getBoolean("read_only"))) throw invalid();
                String node = row.getString("node_id");
                if (client == null) return Future.succeededFuture(new Writer(node, 0, null, null, 0));
                if (node == null || node.isBlank()) throw invalid();
                return remote(node);
            }).timeout(settings.probe(), TimeUnit.MILLISECONDS);
    }

    private Future<Writer> remote(String node) {
        return vertx.fileSystem().readFile(settings.reference())
            .compose(Future::succeededFuture, failure -> Future.failedFuture(
                new IllegalStateException("Cannot read writer authentication reference", failure)))
            .compose(bytes -> {
                String token = bytes.toString().strip();
                if (!token.matches("[A-Za-z0-9._~+/-]+=*")) throw invalid();
                return client.request(new RequestOptions().setMethod(HttpMethod.GET)
                    .setAbsoluteURI(settings.url().toString()).setFollowRedirects(false).setTimeout(settings.probe()))
                    .compose(request -> request.putHeader("Authorization", "Bearer " + token)
                        .putHeader("Cache-Control", "no-cache").send());
            }).compose(response -> response.body().map(body -> {
                if (response.statusCode() != 200 || !"no-store".equalsIgnoreCase(response.getHeader("Cache-Control"))
                        || response.getHeader("Age") != null || body.length() > 16384) throw invalid();
                return parse(settings, node, body.toJsonObject());
            }));
    }

    static Writer parse(PgListenOptions config, String node, JsonObject json) {
        if (json == null || node == null || node.isBlank() || !node.equals(json.getValue("nodeId"))
                || !config.cluster().equals(json.getValue("clusterId"))
                || !config.incarnation().equals(json.getValue("incarnation"))
                || !config.profile().equals(json.getValue("profile"))
                || !(json.getValue("generation") instanceof JsonObject generation)
                || !("peegeeq/pg/" + config.cluster() + "/" + config.incarnation() + "/primary-lock")
                    .equals(generation.getValue("controlName"))
                || !(generation.getValue("leaseHolder") instanceof String holder) || holder.isBlank()
                || !(json.getValue("operationId") instanceof String operation)
                || !operation.matches("(?i)[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) throw invalid();
        return new Writer(node, positive(generation.getValue("generation")), holder, operation,
            positive(json.getValue("policyRevision")));
    }

    private static long positive(Object value) {
        if (!(value instanceof Long || value instanceof Integer) || ((Number) value).longValue() < 1) throw invalid();
        return ((Number) value).longValue();
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Writer eligibility was not established");
    }

    Future<Void> close() {
        return client == null ? Future.succeededFuture() : client.close();
    }
}
