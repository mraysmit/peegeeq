package dev.mars.peegeeq.failover.consul;

import dev.mars.peegeeq.failover.PgClusterConfiguration;
import dev.mars.peegeeq.failover.PgClusterConfigurationException;
import dev.mars.peegeeq.failover.PgClusterParameters;
import dev.mars.peegeeq.failover.PgClusterParametersRecord;
import dev.mars.peegeeq.failover.PgClusterSettings;
import dev.mars.peegeeq.failover.PgClusterSettingsRecord;
import dev.mars.peegeeq.failover.PgNodeConfig;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/**
 * Consul adapter for the cluster-configuration port. It keeps the two cluster-wide records of an incarnation in the
 * Consul key-value store, one key each, so that a Consul token can be allowed to write one record and not the other:
 * <ul>
 *   <li>the cluster settings (plan §9.34, contract 4) in {@code peegeeq/pg/<clusterId>/<incarnation>/config};</li>
 *   <li>the cluster PostgreSQL parameters (plan §9.35, contract 2, OD-69) in
 *       {@code peegeeq/pg/<clusterId>/<incarnation>/postgresql}.</li>
 * </ul>
 * Each value is the record as JSON, and its revision is the key's {@code ModifyIndex}. A read is consistent, so that it
 * never returns a value an older Consul leader served; a reply without a known leader, or one that ACLs filtered, fails.
 * A create writes with {@code ?cas=0}, so it fails when a record exists, and an update writes with
 * {@code ?cas=<revision>}, so it fails when the record changed since it was read. A write that Consul does not answer
 * with {@code true} was not stored and fails. A written record is read back and must hold what was written. Settings
 * whose lease TTL Consul cannot serve as a session TTL (whole seconds, 10 to 86 400) are refused before sending and fail
 * a read.
 */
public final class ConsulClusterConfiguration implements PgClusterConfiguration {
    @FunctionalInterface
    private interface Operation<T> { Future<T> execute(); }
    /** One record of the incarnation: its key, and the words that name it in a failure message. */
    private record Kind(String key, String name) {}
    /** A record as Consul holds it: its revision and its value as JSON. */
    private record Stored(long revision, JsonObject value) {}
    private static final Logger logger = LoggerFactory.getLogger(ConsulClusterConfiguration.class);
    private final WebClient client;
    private final String endpoint;
    private final String token;
    private final Kind settingsRecord;
    private final Kind parametersRecord;
    private final long requestTimeoutMillis;
    private boolean closed;

    public ConsulClusterConfiguration(Vertx vertx, PgNodeConfig config, URI endpoint, String token) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(endpoint, "endpoint");
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Consul token is required");
        if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null
                || endpoint.getFragment() != null || !Set.of("", "/").contains(endpoint.getPath())
                || !("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme())
                    && Set.of("localhost", "127.0.0.1", "[::1]").contains(endpoint.getHost()))) {
            throw new IllegalArgumentException("Consul requires HTTPS, or loopback HTTP for local fixtures");
        }
        this.endpoint = endpoint.toString().replaceAll("/$", "");
        this.token = token;
        String prefix = "peegeeq/pg/" + config.clusterId() + "/" + config.incarnation() + "/";
        this.settingsRecord = new Kind(prefix + "config", "cluster settings");
        this.parametersRecord = new Kind(prefix + "postgresql", "cluster PostgreSQL parameters");
        this.requestTimeoutMillis = config.requestTimeout().toMillis();
        client = WebClient.create(Objects.requireNonNull(vertx, "vertx"));
    }

    @Override
    public Future<Optional<PgClusterSettingsRecord>> read() {
        return guarded(settingsRecord, () -> readStored(settingsRecord).map(found -> found.map(stored ->
            new PgClusterSettingsRecord(stored.revision(), servable(PgClusterSettings.fromJson(stored.value()))))));
    }

    @Override
    public Future<PgClusterSettingsRecord> create(PgClusterSettings settings) {
        return guarded(settingsRecord, () -> {
            PgClusterSettings checked = servable(settings);
            return write(settingsRecord, checked.toJson(), 0, "a record already exists")
                .compose(stored -> read())
                .map(found -> readBack(settingsRecord, found, PgClusterSettingsRecord::settings, checked));
        });
    }

    @Override
    public Future<PgClusterSettingsRecord> update(PgClusterSettingsRecord expected, PgClusterSettings settings) {
        return guarded(settingsRecord, () -> {
            Objects.requireNonNull(expected, "expected");
            PgClusterSettings checked = servable(settings);
            return write(settingsRecord, checked.toJson(), expected.revision(), changedSince(expected.revision()))
                .compose(stored -> read())
                .map(found -> advanced(settingsRecord,
                    readBack(settingsRecord, found, PgClusterSettingsRecord::settings, checked),
                    PgClusterSettingsRecord::revision, expected.revision()));
        });
    }

    @Override
    public Future<Optional<PgClusterParametersRecord>> readParameters() {
        return guarded(parametersRecord, () -> readStored(parametersRecord).map(found -> found.map(stored ->
            new PgClusterParametersRecord(stored.revision(), PgClusterParameters.fromJson(stored.value())))));
    }

    @Override
    public Future<PgClusterParametersRecord> createParameters(PgClusterParameters parameters) {
        return guarded(parametersRecord, () -> {
            Objects.requireNonNull(parameters, "parameters");
            return write(parametersRecord, parameters.toJson(), 0, "a record already exists")
                .compose(stored -> readParameters())
                .map(found -> readBack(parametersRecord, found, PgClusterParametersRecord::parameters, parameters));
        });
    }

    @Override
    public Future<PgClusterParametersRecord> updateParameters(PgClusterParametersRecord expected,
                                                              PgClusterParameters parameters) {
        return guarded(parametersRecord, () -> {
            Objects.requireNonNull(expected, "expected");
            Objects.requireNonNull(parameters, "parameters");
            return write(parametersRecord, parameters.toJson(), expected.revision(), changedSince(expected.revision()))
                .compose(stored -> readParameters())
                .map(found -> advanced(parametersRecord,
                    readBack(parametersRecord, found, PgClusterParametersRecord::parameters, parameters),
                    PgClusterParametersRecord::revision, expected.revision()));
        });
    }

    /** Closes the HTTP client. The records are left unchanged. */
    @Override
    public synchronized Future<Void> close() {
        if (!closed) {
            closed = true;
            client.close();
        }
        return Future.succeededFuture();
    }

    /** A consistent read of one record. Empty when Consul has no such key. */
    private Future<Optional<Stored>> readStored(Kind kind) {
        return request(HttpMethod.GET, "/v1/kv/" + kind.key() + "?consistent", null).map(response -> {
            requireAuthoritative(kind, response);
            if (response.statusCode() == 404) return Optional.<Stored>empty();
            JsonArray values = response.bodyAsJsonArray();
            if (values == null || values.size() != 1) throw failure("Invalid " + kind.name() + " read cardinality");
            return Optional.of(decode(kind, values.getJsonObject(0)));
        });
    }

    /** Writes with the compare-and-set index. Consul answers {@code true} only when it stored the value. */
    private Future<Void> write(Kind kind, JsonObject value, long index, String refusal) {
        return request(HttpMethod.PUT, "/v1/kv/" + kind.key() + "?cas=" + index, Buffer.buffer(value.encode()))
            .map(response -> {
                success(kind, response);
                String body = response.bodyAsString();
                if (!"true".equals(body == null ? null : body.strip())) {
                    throw failure("Consul did not store the " + kind.name() + ": " + refusal);
                }
                return null;
            });
    }

    private static String changedSince(long revision) {
        return "the record changed since revision " + revision + " or does not exist";
    }

    /**
     * The record read after a write must exist and hold exactly what was written. Anything else means another editor
     * wrote in between, or the write was lost, so the write is not reported as stored.
     */
    private static <R> R readBack(Kind kind, Optional<R> found, Function<R, Object> value, Object written) {
        R record = found.orElseThrow(() -> failure("The " + kind.name() + " were not found after they were stored"));
        if (!written.equals(value.apply(record))) {
            throw failure("The " + kind.name() + " read back differ from the " + kind.name() + " written");
        }
        return record;
    }

    /** An update must leave the record at a later revision than the one it replaced. */
    private static <R> R advanced(Kind kind, R written, ToLongFunction<R> revision, long expected) {
        if (revision.applyAsLong(written) <= expected) {
            throw failure("The " + kind.name() + " update did not advance the revision");
        }
        return written;
    }

    /** A refusal reports its status; a 200 or 404 must also come from a known leader and be unfiltered. */
    private static void requireAuthoritative(Kind kind, HttpResponse<Buffer> response) {
        if (response.statusCode() != 404) success(kind, response);
        if (!"true".equals(response.getHeader("X-Consul-KnownLeader"))) {
            throw failure("Consul read of the " + kind.name() + " has no known leader");
        }
        if ("true".equals(response.getHeader("X-Consul-Results-Filtered-By-ACLs"))) {
            throw failure("Consul read of the " + kind.name() + " was filtered by ACLs");
        }
    }

    private static Stored decode(Kind kind, JsonObject kv) {
        if (kv == null || !kind.key().equals(kv.getString("Key"))) throw failure("Unexpected " + kind.name() + " key");
        Object revision = kv.getValue("ModifyIndex");
        if (!(revision instanceof Long || revision instanceof Integer) || ((Number) revision).longValue() < 1) {
            throw failure("Invalid " + kind.name() + " revision");
        }
        String encoded = kv.getString("Value");
        if (encoded == null) throw failure("The " + kind.name() + " record has no value");
        JsonObject value = new JsonObject(new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8));
        return new Stored(((Number) revision).longValue(), value);
    }

    /** Consul serves a lease TTL only as a session TTL of whole seconds between 10 and 86 400. */
    private static PgClusterSettings servable(PgClusterSettings settings) {
        Duration ttl = Objects.requireNonNull(settings, "settings").leaseTtl();
        if (ttl.toSeconds() < 10 || ttl.toSeconds() > 86400 || ttl.getNano() != 0) {
            throw failure("Consul TTL must be whole seconds between 10 and 86400: " + ttl);
        }
        return settings;
    }

    /** Every failure leaves the port as {@link PgClusterConfigurationException}, including a synchronous throw. */
    private <T> Future<T> guarded(Kind kind, Operation<T> operation) {
        Future<T> result;
        try {
            result = operation.execute();
        } catch (RuntimeException rejected) {
            PgClusterConfigurationException rejection = wrap(kind, rejected);
            logger.error("Consul request rejected before sending", rejection);
            return Future.failedFuture(rejection);
        }
        return result.transform(outcome -> outcome.failed()
            ? Future.failedFuture(wrap(kind, outcome.cause())) : Future.succeededFuture(outcome.result()));
    }

    private Future<HttpResponse<Buffer>> request(HttpMethod method, String path, Buffer body) {
        var request = client.requestAbs(method, endpoint + path).putHeader("X-Consul-Token", token)
            .timeout(requestTimeoutMillis);
        return body == null ? request.send() : request.sendBuffer(body);
    }

    private static void success(Kind kind, HttpResponse<Buffer> response) {
        if (response.statusCode() != 200) {
            throw failure("Consul rejected the " + kind.name() + " request: HTTP " + response.statusCode());
        }
    }

    private static PgClusterConfigurationException wrap(Kind kind, Throwable cause) {
        return cause instanceof PgClusterConfigurationException known
            ? known : new PgClusterConfigurationException("Consul " + kind.name() + " operation failed", cause);
    }

    private static PgClusterConfigurationException failure(String message) {
        return new PgClusterConfigurationException(message);
    }
}
