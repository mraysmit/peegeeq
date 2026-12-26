package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.lifecycle.CloseSteps;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.core.net.PfxOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Starts one supervisor from a local deployment file. */
public final class PgSupervisorMain {
    private static final Logger logger = LoggerFactory.getLogger(PgSupervisorMain.class);
    private static final Set<String> FIELDS = Set.of("clusterId", "incarnation", "nodeId", "members",
        "dataDirectory", "stateDirectory", "passfile", "consul", "consulNode", "consulTokenFile",
        "watchdog", "host", "readPort", "editPort", "readTokenFile", "keyStore", "keyPasswordFile",
        "operatorTrust", "timing");

    private PgSupervisorMain() {}

    public static void main(String[] args) {
        if (args.length != 1) throw new IllegalArgumentException("Supply the path to deployment.json");
        Path file = Path.of(args[0]);
        Vertx vertx = Vertx.vertx();
        start(vertx, file, List.of())
            .onSuccess(node -> logger.info("Supervisor ready. Status port {}, operator port {}",
                node.readPort(), node.editPort()))
            .onFailure(failure -> CloseSteps.after(Future.failedFuture(failure), logger)
                .then("Vert.x", vertx::close).result().onFailure(cause -> {
                    logger.error("Supervisor startup failed", cause);
                    System.exit(1);
                }));
    }

    static Future<PgNodeRuntime> start(Vertx vertx, Path file, List<String> prefix) {
        return start(vertx, file, prefix, new LocalCommandRunner(vertx));
    }

    static Future<PgNodeRuntime> start(Vertx vertx, Path file, List<String> prefix, PgCommandRunner runner) {
        return vertx.fileSystem().readFile(file.toString()).map(buffer -> buffer.toJsonObject())
            .compose(Future::succeededFuture, failure -> Future.failedFuture(failure instanceof DecodeException
                ? new IllegalArgumentException("Invalid deployment JSON", failure) : failure))
            .compose(json -> load(vertx, json, prefix, runner));
    }

    private static Future<PgNodeRuntime> load(Vertx vertx, JsonObject json, List<String> prefix,
                                               PgCommandRunner runner) {
        if (json == null || !json.fieldNames().containsAll(FIELDS)
                || json.size() != FIELDS.size() + (json.containsKey("mode") ? 1 : 0)
                || !(json.getValue("members") instanceof JsonObject members)
                || !(json.getValue("timing") instanceof JsonObject timing)) {
            throw new IllegalArgumentException("Invalid deployment fields");
        }
        PgFailoverMode mode = switch (json.containsKey("mode") ? value(json, "mode") : "manual") {
            case "automatic" -> PgFailoverMode.AUTOMATIC;
            case "manual" -> PgFailoverMode.MANUAL;
            default -> throw new IllegalArgumentException("Invalid failover mode");
        };
        var peers = new LinkedHashMap<String, PgWriterEndpoint>();
        var endpoints = new LinkedHashMap<String, PgBootstrapPeers.Endpoint>();
        var tags = new LinkedHashMap<String, PgMemberTags>();
        for (String id : members.fieldNames()) {
            if (!(members.getValue(id) instanceof JsonObject peer)
                    || !Set.of("host", "port", "noFailover", "noSync", "noLoadBalance", "cloneFrom", "status")
                        .containsAll(peer.fieldNames())) throw new IllegalArgumentException("Invalid member");
            if (peer.containsKey("status")) {
                if (id.equals(value(json, "nodeId")) || !(peer.getValue("status") instanceof JsonObject remote)
                        || !remote.fieldNames().equals(Set.of("host", "port", "tokenFile", "trustFile"))) {
                    throw new IllegalArgumentException("Invalid peer status configuration");
                }
                endpoints.put(id, new PgBootstrapPeers.Endpoint(value(remote, "host"), port(remote, "port"),
                    Path.of(value(remote, "tokenFile")), Path.of(value(remote, "trustFile"))));
            }
            peers.put(id, new PgWriterEndpoint(value(peer, "host"), port(peer, "port"), value(json, "passfile")));
            tags.put(id, new PgMemberTags(flag(peer, "noFailover"), flag(peer, "noSync"), flag(peer, "noLoadBalance"),
                peer.containsKey("cloneFrom") ? value(peer, "cloneFrom") : null));
        }
        var settings = PgClusterSettings.fromJson(timing);
        var config = new PgNodeConfig(value(json, "clusterId"), value(json, "incarnation"), value(json, "nodeId"),
            List.copyOf(peers.keySet()), settings.leaseTtl(), settings.loopInterval(), settings.requestTimeout(),
            settings.stopTimeout(), PgWatchdogMode.fromProperty(value(json, "watchdog")), tags);
        Path state = Path.of(value(json, "stateDirectory"));
        String data = value(json, "dataDirectory");
        URI consul = URI.create(value(json, "consul"));
        String agent = value(json, "consulNode");
        // The supervisor stores state on the host. PostgreSQL under docker exec uses a Unix path even on Windows.
        boolean container = prefix.size() >= 2 && "docker".equals(prefix.get(0)) && "exec".equals(prefix.get(1));
        boolean absoluteData = container ? data.startsWith("/") : Path.of(data).isAbsolute();
        if (!state.isAbsolute() || !absoluteData || state.normalize().startsWith(Path.of(data).normalize())
                || consul.getHost() == null || !Set.of("http", "https").contains(consul.getScheme())
                || consul.getUserInfo() != null || consul.getQuery() != null || consul.getFragment() != null) {
            throw new IllegalArgumentException("Invalid directories or Consul address");
        }
        String host = value(json, "host");
        int read = port(json, "readPort");
        int edit = port(json, "editPort");
        var identity = new PfxOptions().setPath(value(json, "keyStore"));
        var trust = new PemTrustOptions().addCertPath(value(json, "operatorTrust"));
        var process = new PgCtlProcessControl(runner, prefix, "pg_ctl", data, data + ".log", PgNodeRuntime.BUDGET);
        return secret(vertx, json, "keyPasswordFile").compose(password -> {
            identity.setPassword(password);
            return secret(vertx, json, "readTokenFile");
        }).compose(bearer -> secret(vertx, json, "consulTokenFile").compose(token ->
            openStore(vertx, state, config.nodeId(), process).compose(store -> new PgNodeRuntime(vertx, config,
                Map.copyOf(peers), Map.copyOf(endpoints), state, data, prefix, runner,
                process, store, consul, agent, token, mode).listen(host, read, edit, identity, trust, bearer))));
    }

    /**
     * Opens the local state of a node whose PostgreSQL is stopped. The status is read first, because opening closes a
     * stored grant. A rebuild that was interrupted leaves no data directory; its quarantine proves that, and the
     * supervisor starts so that the operator can repeat the re-join. Without it a missing directory is refused.
     */
    private static Future<PgLocalStateStore> openStore(Vertx vertx, Path state, String nodeId, PgProcessControl process) {
        return process.status().transform(observed -> {
            if (observed.succeeded()) {
                if (observed.result() != PgProcessState.STOPPED) {
                    throw new IllegalStateException("PostgreSQL is already running");
                }
                return PgLocalStateStore.open(vertx, state, nodeId);
            }
            return process.inspect().compose(data -> data.isPresent()
                ? Future.<PgLocalStateStore>failedFuture(observed.cause())
                : PgLocalStateStore.open(vertx, state, nodeId).compose(store -> store.quarantine().compose(quarantine ->
                    quarantine.filter(found -> PgFailoverMonitor.REJOIN_QUARANTINE.equals(found.reason())).isPresent()
                        ? Future.succeededFuture(store) : Future.failedFuture(observed.cause()))));
        });
    }

    private static Future<String> secret(Vertx vertx, JsonObject json, String key) {
        return vertx.fileSystem().readFile(value(json, key)).map(buffer -> {
            String secret = buffer.toString().strip();
            if (secret.isEmpty()) throw new IllegalArgumentException("Empty " + key);
            return secret;
        });
    }

    private static String value(JsonObject json, String key) {
        if (json.getValue(key) instanceof String text && !text.isBlank()) return text;
        throw new IllegalArgumentException("Invalid " + key);
    }

    private static boolean flag(JsonObject json, String key) {
        if (!json.containsKey(key)) return false;
        if (json.getValue(key) instanceof Boolean flag) return flag;
        throw new IllegalArgumentException("Invalid " + key);
    }

    private static int port(JsonObject json, String key) {
        if (json.getValue(key) instanceof Integer number && number >= 0 && number <= 65535) return number;
        throw new IllegalArgumentException("Invalid " + key);
    }
}
