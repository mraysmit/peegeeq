package dev.mars.peegeeq.failover.consul;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.test.containers.TestContainerImages;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Three Consul servers with default-deny ACLs. Each test class owns its quorum. */
public final class ConsulQuorumFixture implements AutoCloseable {
    static final String ADMIN_TOKEN = "00000000-0000-0000-0000-000000000001";
    private final List<GenericContainer<?>> servers = new ArrayList<>();
    private Network network;

    public void start() {
        network = Network.newNetwork();
        for (int i = 1; i <= 3; i++) {
            var server = new GenericContainer<>(TestContainerImages.CONSUL_IMAGE).withNetwork(network)
                .withNetworkAliases("consul-" + i).withExposedPorts(8500)
                .withEnv("CONSUL_BIND_INTERFACE", "eth0")
                .withEnv("CONSUL_LOCAL_CONFIG", new JsonObject().put("log_level", "warn")
                    .put("acl", new JsonObject().put("enabled", true).put("default_policy", "deny")
                        .put("tokens", new JsonObject().put("initial_management", ADMIN_TOKEN))).encode())
                .withCommand("agent", "-server", "-bootstrap-expect=3", "-node=consul-" + i,
                    "-client=0.0.0.0", "-retry-join=consul-1", "-retry-join=consul-2", "-retry-join=consul-3")
                .waitingFor(Wait.forHttp("/v1/status/leader").forPort(8500)
                    .withStartupTimeout(Duration.ofSeconds(60)));
            servers.add(server);
            server.start();
        }
    }

    @Override public void close() {
        for (var server : servers.reversed()) server.stop();
        servers.clear();
        if (network != null) network.close();
    }

    GenericContainer<?> server(int index) {
        return servers.get(index);
    }

    public URI endpoint(int index) {
        var server = servers.get(index);
        return URI.create("http://" + server.getHost() + ":" + server.getMappedPort(8500));
    }

    public Future<String> token(WebClient admin, String rules) {
        String name = "pg-" + UUID.randomUUID();
        return admin.putAbs(endpoint(0) + "/v1/acl/policy").putHeader("X-Consul-Token", ADMIN_TOKEN).timeout(3000)
            .sendJsonObject(new JsonObject().put("Name", name).put("Rules", rules))
            .compose(response -> {
                assertEquals(200, response.statusCode());
                String id = response.bodyAsJsonObject().getString("ID");
                return admin.putAbs(endpoint(0) + "/v1/acl/token").putHeader("X-Consul-Token", ADMIN_TOKEN).timeout(3000)
                    .sendJsonObject(new JsonObject().put("Description", name)
                        .put("Policies", new JsonArray().add(new JsonObject().put("ID", id))));
            }).map(response -> {
                assertEquals(200, response.statusCode());
                return response.bodyAsJsonObject().getString("SecretID");
            });
    }

    public Future<Void> ready(Vertx vertx, WebClient admin) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        return waitForLeader(vertx, admin, deadline)
            .compose(ignored -> waitForRegisteredServers(vertx, admin, deadline));
    }

    private Future<Void> waitForLeader(Vertx vertx, WebClient admin, long deadline) {
        return AsyncLoop.repeatWhile(() -> admin.getAbs(endpoint(0) + "/v1/status/leader").putHeader("X-Consul-Token", ADMIN_TOKEN)
            .timeout(1000).send().compose(response -> {
                if (response.statusCode() == 200 && response.bodyAsString().length() > 2) return Future.succeededFuture(false);
                if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError("Consul quorum has no leader"));
                return vertx.timer(100).map(true);
            }));
    }

    /**
     * A new leader is visible before it has bootstrapped ACLs and registered the servers in the
     * catalog. Until then the management token gets HTTP 403 and session creation gets HTTP 500.
     */
    private Future<Void> waitForRegisteredServers(Vertx vertx, WebClient admin, long deadline) {
        return AsyncLoop.repeatWhile(() -> admin.getAbs(endpoint(0) + "/v1/catalog/nodes").putHeader("X-Consul-Token", ADMIN_TOKEN)
            .timeout(1000).send().compose(response -> {
                if (response.statusCode() == 200 && response.bodyAsJsonArray().stream()
                        .map(node -> ((JsonObject) node).getString("Node")).toList()
                        .containsAll(List.of("consul-1", "consul-2", "consul-3"))) return Future.succeededFuture(false);
                if (System.nanoTime() >= deadline) {
                    return Future.failedFuture(new AssertionError("Consul servers are not registered: HTTP "
                        + response.statusCode() + " " + response.bodyAsString()));
                }
                return vertx.timer(100).map(true);
            }));
    }
}
