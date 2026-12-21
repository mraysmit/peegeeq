package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The supervisor's read-only status endpoints (plan §9.36): what this supervisor sees, for an operator or a monitoring
 * system on the node, without a shell. Patroni serves the same facts from its agent; here they come from the ports and
 * the store the supervisor uses (OD-79).
 *
 * <p>Every answer is read live from the source that owns each fact. Nothing is stored and nothing is cached. A source
 * that fails, or does not answer within the request deadline (the node's request timeout), makes the answer 503 and
 * names the source, so that an operator never reads an old or partial answer as the current state. No route changes
 * state. The server binds a loopback address only, because the endpoints have no authentication and show the node's
 * grant, quarantine, and settings (OD-80).
 */
public final class PgStatusServer {
    private static final Logger logger = LoggerFactory.getLogger(PgStatusServer.class);
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "::1");
    private static final Set<String> ROUTES = Set.of("/node", "/cluster", "/history", "/metrics");
    /** Prometheus text exposition format 0.0.4. */
    private static final String METRICS_TYPE = "text/plain; version=0.0.4; charset=utf-8";
    private final Vertx vertx;
    private final PgNodeConfig config;
    private final String host;
    private final int port;
    private final PgProcessControl process;
    private final PgConfigurationControl configuration;
    private final PgLocalStateStore store;
    private final PgLeaseCoordinator lease;
    private final PgMemberPositions positions;
    private final PgClusterConfiguration clusterConfiguration;
    private HttpServer server;

    /** A status answer that could not be given; each entry names a source and its failure. */
    private static final class Unavailable extends RuntimeException {
        private final JsonArray failed;

        private Unavailable(JsonArray failed) {
            super("Status sources failed: " + failed.encode());
            this.failed = failed;
        }
    }

    private PgStatusServer(Builder builder) {
        this.vertx = builder.vertx;
        this.config = builder.config;
        this.host = builder.host;
        this.port = builder.port;
        this.process = builder.process;
        this.configuration = builder.configuration;
        this.store = builder.store;
        this.lease = builder.lease;
        this.positions = builder.positions;
        this.clusterConfiguration = builder.clusterConfiguration;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Binds the loopback address and port. Fails when the bind fails or the server already runs. */
    public synchronized Future<Void> start() {
        if (server != null) return Future.failedFuture(new IllegalStateException("The status server already runs"));
        return vertx.createHttpServer().requestHandler(this::handle).listen(port, host).map(bound -> {
            synchronized (this) {
                server = bound;
            }
            return null;
        });
    }

    /** Closes the server. Fails when the close fails. A server that does not run has nothing to close. */
    public synchronized Future<Void> stop() {
        if (server == null) return Future.succeededFuture();
        HttpServer running = server;
        server = null;
        return running.close();
    }

    /** The bound port; with port 0 the system chose it. */
    public synchronized int actualPort() {
        if (server == null) throw new IllegalStateException("The status server does not run");
        return server.actualPort();
    }

    /** Shared by the local listener and the authenticated read listener. */
    void handle(HttpServerRequest request) {
        String path = request.path();
        if (!ROUTES.contains(path)) {
            respond(request, 404, new JsonObject().put("error", "No such status endpoint: " + path));
            return;
        }
        if (request.method() != HttpMethod.GET) {
            request.response().putHeader("Allow", "GET");
            respond(request, 405, new JsonObject().put("error", "Status endpoints answer GET only"));
            return;
        }
        if ("/metrics".equals(path)) {
            withinDeadline(metricsText())
                .onSuccess(text -> request.response().setStatusCode(200).putHeader("Content-Type", METRICS_TYPE)
                    .putHeader("Cache-Control", "no-store").end(text)
                    .onFailure(cause -> logger.warn("Status response could not be sent: {}", path, cause)))
                .onFailure(cause -> unavailable(request, path, cause));
            return;
        }
        Future<JsonObject> answer = switch (path) {
            case "/cluster" -> clusterStatus();
            case "/history" -> historyStatus();
            default -> nodeStatus();
        };
        withinDeadline(answer)
            .onSuccess(body -> respond(request, 200, body))
            .onFailure(cause -> unavailable(request, path, cause));
    }

    /**
     * 503 with each failed source named. An operator who cannot read the node's state is a fault that must be visible,
     * also when no monitor reads the 503, so it is logged once at ERROR.
     */
    private static void unavailable(HttpServerRequest request, String path, Throwable cause) {
        JsonArray failed = cause instanceof Unavailable known ? known.failed
            : new JsonArray().add(failure("server", cause));
        logger.error("Status request failed: {} {}", path, failed.encode());
        respond(request, 503, new JsonObject().put("failed", failed));
    }

    /**
     * The node and cluster status as Prometheus gauges, each with the labels {@code cluster}, {@code incarnation}, and
     * {@code node}. Both answers are read; a failed source fails the scrape, so that a scraper never reads zeros that it
     * would take for a stopped node.
     */
    private Future<String> metricsText() {
        Future<JsonObject> node = nodeStatus();
        Future<JsonObject> cluster = clusterStatus();
        return Future.join(node, cluster).transform(ignored -> {
            JsonArray failed = new JsonArray();
            for (Future<JsonObject> part : java.util.List.of(node, cluster)) {
                if (part.failed()) {
                    if (part.cause() instanceof Unavailable known) failed.addAll(known.failed);
                    else failed.add(failure("server", part.cause()));
                }
            }
            if (!failed.isEmpty()) return Future.failedFuture(new Unavailable(failed));
            return Future.succeededFuture(metrics(node.result(), cluster.result()));
        });
    }

    private String metrics(JsonObject node, JsonObject cluster) {
        String labels = "{cluster=\"" + config.clusterId() + "\",incarnation=\"" + config.incarnation() + "\",node=\""
            + config.nodeId() + "\"}";
        boolean running = "running".equals(node.getString("state"));
        String role = node.getString("postgresRole");
        JsonObject grant = node.getJsonObject("grant");
        JsonObject control = cluster.getJsonObject("control");
        StringBuilder out = new StringBuilder();
        gauge(out, labels, "peegeeq_pg_postgres_running", "1 if PostgreSQL runs on this node, 0 otherwise.",
            running ? "1" : "0");
        gauge(out, labels, "peegeeq_pg_primary", "1 if PostgreSQL runs writable on this node, 0 otherwise. A writable "
            + "server is not proof that this node holds the writer lease.", "primary".equals(role) ? "1" : "0");
        gauge(out, labels, "peegeeq_pg_standby", "1 if PostgreSQL runs in recovery on this node, 0 otherwise.",
            "standby".equals(role) ? "1" : "0");
        gauge(out, labels, "peegeeq_pg_postmaster_start_time_seconds",
            "Epoch seconds when PostgreSQL started on this node, 0 when it does not run.", running
                ? String.format(java.util.Locale.ROOT, "%.6f", node.getLong("postmasterStartMicros") / 1_000_000.0)
                : "0");
        gauge(out, labels, "peegeeq_pg_server_version",
            "PostgreSQL's server_version_num on this node, 0 when it does not run.",
            running ? String.valueOf(node.getInteger("serverVersion")) : "0");
        gauge(out, labels, "peegeeq_pg_pending_restart",
            "1 if a parameter changed in a file waits for a restart on this node, 0 otherwise.",
            running && !node.getJsonArray("pendingRestart").isEmpty() ? "1" : "0");
        gauge(out, labels, "peegeeq_pg_quarantined", "1 if this node is quarantined, 0 otherwise.",
            node.getValue("quarantine") != null ? "1" : "0");
        gauge(out, labels, "peegeeq_pg_writer_grant_open",
            "1 if this node's writer grant is open, so that it admits application writes, 0 otherwise.",
            grant != null && "OPEN".equals(grant.getString("state")) ? "1" : "0");
        gauge(out, labels, "peegeeq_pg_cluster_unlocked",
            "1 if no lease holds the cluster's control record, so that no node may serve as writer, 0 otherwise.",
            control == null || !control.getBoolean("owned") ? "1" : "0");
        gauge(out, labels, "peegeeq_pg_lease_generation",
            "The generation of the cluster's control record, which rises with each acquisition, 0 when there is none.",
            control == null ? "0" : String.valueOf(control.getLong("generation")));
        return out.toString();
    }

    private static void gauge(StringBuilder out, String labels, String name, String help, String value) {
        out.append("# HELP ").append(name).append(' ').append(help).append('\n')
            .append("# TYPE ").append(name).append(" gauge\n")
            .append(name).append(labels).append(' ').append(value).append('\n');
    }

    /**
     * This node as its supervisor sees it: identity, tags, watchdog mode, process state, and, while PostgreSQL runs, its
     * role and settings; and the stored grant, quarantine, and scheduled restart. Every source is read, so that every
     * failed one is named.
     */
    private Future<JsonObject> nodeStatus() {
        Future<PgProcessState> state = process.status();
        Future<Optional<PgServerSettings>> settings = state.transform(observed ->
            observed.succeeded() && observed.result() == PgProcessState.RUNNING
                ? configuration.settings().map(Optional::of) : Future.succeededFuture(Optional.empty()));
        Future<Optional<PgWriterGrant>> grant = store.grant();
        Future<Optional<PgQuarantine>> quarantine = store.quarantine();
        Future<Optional<PgScheduledRestart>> scheduled = store.scheduledRestart();
        Future<Boolean> history = store.hasLocalHistory();
        return Future.join(state, settings, grant, quarantine, scheduled, history).transform(ignored -> {
            JsonArray failed = new JsonArray();
            addFailure(failed, "process", state);
            addFailure(failed, "settings", settings);
            addFailure(failed, "grant", grant);
            addFailure(failed, "quarantine", quarantine);
            addFailure(failed, "scheduledRestart", scheduled);
            addFailure(failed, "hasLocalHistory", history);
            if (!failed.isEmpty()) return Future.failedFuture(new Unavailable(failed));
            PgMemberTags tags = config.tagsOf(config.nodeId());
            JsonObject node = new JsonObject()
                .put("clusterId", config.clusterId())
                .put("incarnation", config.incarnation())
                .put("nodeId", config.nodeId())
                .put("memberNodeIds", new JsonArray(config.memberNodeIds()))
                .put("hasLocalHistory", history.result())
                .put("state", state.result() == PgProcessState.RUNNING ? "running" : "stopped")
                .put("watchdogMode", config.watchdogMode().name())
                .put("tags", tagsJson(tags))
                .put("grant", grant.result().map(PgWriterGrant::toJson).orElse(null))
                .put("quarantine", quarantine.result().map(found -> new JsonObject().put("reason", found.reason()))
                    .orElse(null))
                .put("scheduledRestart", scheduled.result().map(PgScheduledRestart::toJson).orElse(null));
            settings.result().ifPresent(running -> node
                .put("postgresRole", running.inRecovery() ? "standby" : "primary")
                .put("postmasterStartMicros", running.postmasterStartMicros())
                .put("serverVersion", running.serverVersion())
                .put("pendingRestart", new JsonArray(new ArrayList<>(running.pendingRestart()))));
            return Future.succeededFuture(node);
        });
    }

    /**
     * The cluster as the coordinator holds it: each member with its tags and its published WAL position; the control
     * record with its writer, phase, policies, generation, and revision, and whether a lease holds it; and the cluster
     * settings and parameters records. A record that does not exist is reported as absent. The lease holder's session
     * identifier is not shown: it names a coordinator session, which is not needed to read the state. Every source is
     * read, so that every failed one is named.
     */
    private Future<JsonObject> clusterStatus() {
        Future<Optional<PgControlRecord>> control = lease.read();
        Future<java.util.Map<String, PgMemberPosition>> published = positions.read();
        Future<Optional<PgClusterSettingsRecord>> settings = clusterConfiguration.read();
        Future<Optional<PgClusterParametersRecord>> parameters = clusterConfiguration.readParameters();
        return Future.join(control, published, settings, parameters).transform(ignored -> {
            JsonArray failed = new JsonArray();
            addFailure(failed, "control", control);
            addFailure(failed, "positions", published);
            addFailure(failed, "clusterSettings", settings);
            addFailure(failed, "clusterParameters", parameters);
            if (!failed.isEmpty()) return Future.failedFuture(new Unavailable(failed));
            JsonArray members = new JsonArray();
            for (String member : config.memberNodeIds()) {
                PgMemberPosition position = published.result().get(member);
                members.add(new JsonObject().put("nodeId", member).put("tags", tagsJson(config.tagsOf(member)))
                    .put("position", position == null ? null
                        : new JsonObject().put("timeline", position.timeline()).put("lsn", position.lsn().toString())));
            }
            JsonObject cluster = new JsonObject()
                .put("clusterId", config.clusterId())
                .put("incarnation", config.incarnation())
                .put("members", members)
                .put("control", control.result().map(record -> new JsonObject().put("name", record.controlName())
                    .put("generation", record.generation()).put("revision", record.revision())
                    .put("owned", record.leaseHolder() != null).put("intent", record.intent())).orElse(null))
                .put("clusterSettings", settings.result().map(record -> new JsonObject()
                    .put("revision", record.revision()).put("values", record.settings().toJson())).orElse(null))
                .put("clusterParameters", parameters.result().map(record -> new JsonObject()
                    .put("revision", record.revision())
                    .put("values", new JsonObject(new java.util.LinkedHashMap<>(record.parameters().parameters()))))
                    .orElse(null));
            return Future.succeededFuture(cluster);
        });
    }

    /**
     * The timeline history of the local server's data, oldest switch first (OD-82): each promotion this data went
     * through, with the timeline it ended, the WAL position where the next began, and PostgreSQL's reason. Needs a running
     * server; a stopped one is a failed source.
     */
    private Future<JsonObject> historyStatus() {
        return configuration.timelineHistory().transform(outcome -> {
            if (outcome.failed()) {
                return Future.failedFuture(new Unavailable(new JsonArray().add(failure("history", outcome.cause()))));
            }
            JsonArray history = new JsonArray();
            outcome.result().forEach(entry -> history.add(new JsonObject().put("timeline", entry.timeline())
                .put("switchPosition", entry.switchPosition().toString()).put("reason", entry.reason())));
            return Future.succeededFuture(new JsonObject().put("history", history));
        });
    }

    private static JsonObject tagsJson(PgMemberTags tags) {
        return new JsonObject().put("noFailover", tags.noFailover()).put("noSync", tags.noSync())
            .put("noLoadBalance", tags.noLoadBalance()).put("cloneFrom", tags.cloneFrom());
    }

    /**
     * The answer, or a failure that names the deadline when it does not come within the node's request timeout. The
     * sources keep their own timeouts; this bounds the whole answer.
     */
    private <T> Future<T> withinDeadline(Future<T> answer) {
        long millis = config.requestTimeout().toMillis();
        Promise<T> settled = Promise.promise();
        long timer = vertx.setTimer(millis, id -> settled.tryFail(new Unavailable(new JsonArray()
            .add(new JsonObject().put("source", "deadline").put("error", "No answer within " + millis + " ms")))));
        answer.onSuccess(body -> {
            vertx.cancelTimer(timer);
            settled.tryComplete(body);
        }).onFailure(cause -> {
            vertx.cancelTimer(timer);
            settled.tryFail(cause);
        });
        return settled.future();
    }

    private static void addFailure(JsonArray failed, String source, Future<?> outcome) {
        if (outcome.failed()) failed.add(failure(source, outcome.cause()));
    }

    private static JsonObject failure(String source, Throwable cause) {
        return new JsonObject().put("source", source)
            .put("error", cause.getMessage() == null ? cause.toString() : cause.getMessage());
    }

    private static void respond(HttpServerRequest request, int status, JsonObject body) {
        request.response().setStatusCode(status).putHeader("Content-Type", "application/json")
            .putHeader("Cache-Control", "no-store").end(body.encode())
            // The client may have gone; the answer was decided, and only its delivery failed.
            .onFailure(cause -> logger.warn("Status response could not be sent: {}", request.path(), cause));
    }

    /** Every source is required; {@link #build()} names a missing one. */
    public static final class Builder {
        private Vertx vertx;
        private PgNodeConfig config;
        private String host;
        private int port;
        private PgProcessControl process;
        private PgConfigurationControl configuration;
        private PgLocalStateStore store;
        private PgLeaseCoordinator lease;
        private PgMemberPositions positions;
        private PgClusterConfiguration clusterConfiguration;

        private Builder() {
        }

        public Builder lease(PgLeaseCoordinator lease) { this.lease = lease; return this; }
        public Builder positions(PgMemberPositions positions) { this.positions = positions; return this; }
        public Builder clusterConfiguration(PgClusterConfiguration clusterConfiguration) {
            this.clusterConfiguration = clusterConfiguration;
            return this;
        }

        public Builder vertx(Vertx vertx) { this.vertx = vertx; return this; }
        public Builder config(PgNodeConfig config) { this.config = config; return this; }
        /** A loopback address only (OD-80); port 0 lets the system choose. */
        public Builder listen(String host, int port) { this.host = host; this.port = port; return this; }
        public Builder process(PgProcessControl process) { this.process = process; return this; }
        public Builder configuration(PgConfigurationControl configuration) {
            this.configuration = configuration;
            return this;
        }
        public Builder store(PgLocalStateStore store) { this.store = store; return this; }

        public PgStatusServer build() {
            Objects.requireNonNull(vertx, "vertx");
            Objects.requireNonNull(config, "config");
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(process, "process");
            Objects.requireNonNull(configuration, "configuration");
            Objects.requireNonNull(store, "store");
            Objects.requireNonNull(lease, "lease");
            Objects.requireNonNull(positions, "positions");
            Objects.requireNonNull(clusterConfiguration, "clusterConfiguration");
            if (!LOOPBACK.contains(host)) {
                throw new IllegalArgumentException("The status server has no authentication, so it binds a loopback "
                    + "address only: " + host);
            }
            if (port < 0 || port > 65535) throw new IllegalArgumentException("Invalid status port: " + port);
            return new PgStatusServer(this);
        }
    }
}
