package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.lifecycle.CloseSteps;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.TrustOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Status and operator listeners with separate TLS policies. The caller owns the node and coordinator ports. */
public final class PgOperatorServer {
    private static final Logger logger = LoggerFactory.getLogger(PgOperatorServer.class);
    private static final int MAX_BODY = 65536;
    private static final Set<String> COMMANDS = Set.of("/takeover", "/switchover", "/restart", "/apply",
        "/follow", "/rejoin", "/restore", "/bootstrap", "/standby");
    private final HttpServer reads;
    private final HttpServer edits;

    private PgOperatorServer(HttpServer reads, HttpServer edits) {
        this.reads = reads;
        this.edits = edits;
    }

    public static Future<PgOperatorServer> listen(Vertx vertx, String host, int readPort, int editPort,
            KeyCertOptions identity, TrustOptions operators, String token, PgStatusServer status,
            PgClusterConfiguration records, PgOperatorActions actions) {
        return Future.succeededFuture().compose(ignored -> {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(records, "records");
            Objects.requireNonNull(actions, "actions");
            Objects.requireNonNull(identity, "server identity");
            Objects.requireNonNull(operators, "operator trust");
            if (token == null || !token.matches("[A-Za-z0-9._~+/-]+=*")) {
                throw new IllegalArgumentException("A bearer token is required");
            }
            if (readPort == editPort && readPort != 0) throw new IllegalArgumentException("Use distinct ports");
            byte[] expected = ("Bearer " + token).getBytes(StandardCharsets.US_ASCII);
            HttpServer reads = vertx.createHttpServer(options(identity)).requestHandler(request -> {
                var credentials = request.headers().getAll("Authorization");
                if (credentials.size() != 1 || !MessageDigest.isEqual(expected,
                        credentials.get(0).getBytes(StandardCharsets.UTF_8))) {
                    request.response().putHeader("WWW-Authenticate", "Bearer");
                    error(request, 401, "Authentication required");
                    return;
                }
                if ("/writer".equals(request.path())) {
                    if (request.method() != HttpMethod.GET) {
                        request.response().putHeader("Allow", "GET");
                        error(request, 405, "GET required");
                        return;
                    }
                    Future.succeededFuture().compose(start -> Objects.requireNonNull(actions.writerStatus()))
                        .map(answer -> Objects.requireNonNull(answer, "Missing writer observation"))
                        .timeout(2, TimeUnit.SECONDS)
                        .onSuccess(answer -> reply(request, 200, answer))
                        .onFailure(cause -> {
                            logger.warn("Writer check failed ({})", cause.getClass().getSimpleName());
                            error(request, 503, "Writer unavailable");
                        });
                    return;
                }
                status.handle(request);
            });
            HttpServer edits = vertx.createHttpServer(options(identity).setTrustOptions(operators)
                .setClientAuth(ClientAuth.REQUIRED)).requestHandler(request -> edit(request, records, actions));
            return bind(reads, edits, host, readPort, editPort);
        });
    }

    /** Bind the two configured listeners in order and close both if either bind fails. */
    static Future<PgOperatorServer> bind(HttpServer reads, HttpServer edits, String host, int readPort, int editPort) {
        var server = new PgOperatorServer(reads, edits);
        return reads.listen(readPort, host).compose(bound -> edits.listen(editPort, host)).map(server)
            .compose(Future::succeededFuture, failure -> server.closeAfter(Future.failedFuture(failure)).mapEmpty());
    }

    private static HttpServerOptions options(KeyCertOptions identity) {
        return new HttpServerOptions().setSsl(true).setKeyCertOptions(identity)
            .setEnabledSecureTransportProtocols(Set.of("TLSv1.3", "TLSv1.2")).setIdleTimeout(60);
    }

    public int readPort() { return reads.actualPort(); }
    public int editPort() { return edits.actualPort(); }
    public Future<Void> stop() { return closeAfter(Future.succeededFuture()); }

    private Future<Void> closeAfter(Future<Void> preceding) {
        return CloseSteps.after(preceding, logger).then("operator listener", edits::close)
            .then("status listener", reads::close).result();
    }

    private static void edit(HttpServerRequest request, PgClusterConfiguration records, PgOperatorActions actions) {
        String path = request.path();
        boolean patch = "/config".equals(path);
        if (!patch && !COMMANDS.contains(path)) {
            error(request, 404, "Unknown operation");
            return;
        }
        if (request.method() != (patch ? HttpMethod.PATCH : HttpMethod.POST)) {
            error(request, 405, "Unsupported method");
            return;
        }
        String content = request.getHeader("Content-Type");
        if (content == null || !"application/json".equalsIgnoreCase(content.split(";", 2)[0].strip())) {
            error(request, 415, "JSON required");
            return;
        }
        String size = request.getHeader("Content-Length");
        if (size == null || request.headers().contains("Transfer-Encoding") || !size.matches("[0-9]{1,9}")) {
            error(request, 411, "Content length required");
            return;
        }
        if (Integer.parseInt(size) > MAX_BODY) {
            error(request, 413, "Request too large");
            return;
        }
        request.body().timeout(10, TimeUnit.SECONDS).compose(buffer -> {
            JsonObject body = buffer.toJsonObject();
            return Objects.requireNonNull(patch ? update(records, body) : actions.execute(path, body), "command Future");
        }).map(body -> Objects.requireNonNull(body, "command result"))
            .onSuccess(body -> reply(request, 200, body))
            .onFailure(failure -> {
                if (failure instanceof IllegalArgumentException || failure instanceof DecodeException) {
                    error(request, 400, "Invalid request");
                } else if (failure instanceof Conflict || failure instanceof PgLeaseProtocolException) {
                    error(request, 409, "State changed or operation refused");
                } else {
                    logger.warn("Operator request failed on {} ({})", path, failure.getClass().getSimpleName());
                    error(request, 503, "Operation failed. Check current state before retrying");
                }
            });
    }

    static final class Conflict extends RuntimeException {
        Conflict() { super("The observed revision is no longer current"); }
    }

    static long revision(JsonObject body, String key) {
        Object value = body.getValue(key);
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0) {
            throw new IllegalArgumentException("Invalid revision");
        }
        return ((Number) value).longValue();
    }

    private static Future<JsonObject> update(PgClusterConfiguration records, JsonObject body) {
        if (!body.fieldNames().equals(Set.of("kind", "revision", "values"))
                || !(body.getValue("values") instanceof JsonObject values)) {
            throw new IllegalArgumentException("Invalid configuration edit");
        }
        long expected = revision(body, "revision");
        if ("settings".equals(body.getValue("kind"))) {
            var next = PgClusterSettings.fromJson(values);
            return records.read().compose(found -> {
                if (found.map(PgClusterSettingsRecord::revision).orElse(0L) != expected) throw new Conflict();
                return found.isEmpty() ? records.create(next) : records.update(found.orElseThrow(), next);
            }).map(record -> new JsonObject().put("revision", record.revision()));
        }
        if (!"parameters".equals(body.getValue("kind"))) throw new IllegalArgumentException("Unknown record");
        var next = PgClusterParameters.fromJson(new JsonObject().put("parameters", values));
        return records.readParameters().compose(found -> {
            if (found.map(PgClusterParametersRecord::revision).orElse(0L) != expected) throw new Conflict();
            return found.isEmpty() ? records.createParameters(next) : records.updateParameters(found.orElseThrow(), next);
        }).map(record -> new JsonObject().put("revision", record.revision()));
    }

    private static void error(HttpServerRequest request, int status, String message) {
        reply(request, status, new JsonObject().put("error", message));
    }

    private static void reply(HttpServerRequest request, int status, JsonObject body) {
        request.response().setStatusCode(status).putHeader("Cache-Control", "no-store")
            .putHeader("Content-Type", "application/json").end(body.encode())
            .onFailure(cause -> logger.warn("Operator response could not be delivered", cause));
    }
}
