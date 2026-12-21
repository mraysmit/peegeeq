package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Fresh evidence for first startup only. A successor never needs a reply from the former writer. */
final class PgBootstrapPeers {
    record Endpoint(String host, int port, Path tokenFile, Path trustFile) {
        Endpoint {
            if (host.isBlank() || port < 1 || port > 65535 || !tokenFile.isAbsolute() || !trustFile.isAbsolute()) {
                throw new IllegalArgumentException("Invalid bootstrap peer endpoint");
            }
        }
    }

    private PgBootstrapPeers() {}

    static Future<Void> verify(Vertx vertx, PgNodeConfig config, Map<String, Endpoint> endpoints) {
        var peers = new HashSet<>(config.memberNodeIds());
        peers.remove(config.nodeId());
        if (!peers.equals(endpoints.keySet())) return Future.failedFuture(new PgOperatorServer.Conflict());
        var checks = peers.stream().map(id -> inspect(vertx, config, id, endpoints.get(id))).toList();
        return Future.join(checks).mapEmpty();
    }

    private static Future<Void> inspect(Vertx vertx, PgNodeConfig config, String id, Endpoint peer) {
        long budget = config.requestTimeout().toMillis();
        return Future.succeededFuture().compose(ignored ->
            vertx.fileSystem().readFile(peer.tokenFile().toString())).compose(bytes -> {
                String token = bytes.toString().strip();
                if (!token.matches("[A-Za-z0-9._~+/-]+=*")) throw new IllegalArgumentException("Invalid peer token");
                return vertx.fileSystem().readFile(peer.trustFile().toString()).compose(pem -> {
                    var options = new WebClientOptions().setSsl(true).setVerifyHost(true).setFollowRedirects(false)
                        .setConnectTimeout(Math.toIntExact(budget)).setTrustOptions(new PemTrustOptions().addCertValue(pem));
                    var client = WebClient.create(vertx, options);
                    return Future.succeededFuture().compose(start -> client.get(peer.port(), peer.host(), "/node")
                        .bearerTokenAuthentication(token).timeout(budget).send())
                        .timeout(budget, TimeUnit.MILLISECONDS).andThen(done -> client.close());
                });
            }).map(reply -> {
                if (reply.statusCode() != 200 || reply.body() == null) {
                    throw new IllegalStateException("Missing status from " + id + " (HTTP " + reply.statusCode() + ")");
                }
                return new JsonObject(reply.body());
            }).compose(node -> {
                requireSafe(config, id, node);
                return Future.<Void>succeededFuture();
            }, failure -> Future.failedFuture(new IllegalStateException("Could not verify peer " + id, failure)));
    }

    static void requireSafe(PgNodeConfig config, String id, JsonObject node) {
        boolean stopped = "stopped".equals(node.getValue("state")) && !node.containsKey("postgresRole");
        boolean standby = "running".equals(node.getValue("state")) && "standby".equals(node.getValue("postgresRole"));
        if (!id.equals(node.getValue("nodeId")) || !config.clusterId().equals(node.getValue("clusterId"))
                || !config.incarnation().equals(node.getValue("incarnation"))
                || !(node.getValue("memberNodeIds") instanceof JsonArray members)
                || members.size() != config.memberNodeIds().size()
                || !members.getList().containsAll(config.memberNodeIds())
                || !(stopped || standby) || !Boolean.FALSE.equals(node.getValue("hasLocalHistory"))) {
            throw new PgOperatorServer.Conflict();
        }
        for (String field : Set.of("grant", "quarantine", "scheduledRestart")) {
            if (!node.containsKey(field) || node.getValue(field) != null) throw new PgOperatorServer.Conflict();
        }
    }
}
