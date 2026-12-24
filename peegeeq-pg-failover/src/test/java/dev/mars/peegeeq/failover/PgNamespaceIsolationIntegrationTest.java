package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.failover.consul.ConsulClusterConfiguration;
import dev.mars.peegeeq.failover.consul.ConsulLeaseCoordinator;
import dev.mars.peegeeq.failover.consul.ConsulMemberPositions;
import dev.mars.peegeeq.failover.consul.ConsulQuorumFixture;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static dev.mars.peegeeq.failover.PgReplicationFixture.*;
import static dev.mars.peegeeq.failover.PgSupervisedContainer.PG_CTL;
import static org.junit.jupiter.api.Assertions.*;

/** S37. Both clusters use the same PostgreSQL member names and the same Consul quorum. */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Isolated
@Timeout(value = 420, unit = TimeUnit.SECONDS)
@io.vertx.junit5.Timeout(value = 420, timeUnit = TimeUnit.SECONDS)
class PgNamespaceIsolationIntegrationTest {
    private static final ConsulQuorumFixture QUORUM = new ConsulQuorumFixture();
    private static final PgReplicationFixture FIRST = new PgReplicationFixture();
    private static final PgReplicationFixture SECOND = new PgReplicationFixture();
    private static final Duration BUDGET = Duration.ofSeconds(20);
    @TempDir Path directory;
    private Vertx vertx;
    private PgCommandRunner runner;
    private WebClient client;
    private Cluster first;
    private Cluster second;

    @BeforeAll static void startContainers() {
        QUORUM.start();
        FIRST.start();
        SECOND.start();
    }

    @AfterAll static void stopContainers() {
        SECOND.close();
        FIRST.close();
        QUORUM.close();
    }

    @AfterEach void tearDown(VertxTestContext context) {
        TestCleanup.run(() -> second == null ? Future.succeededFuture() : second.close(),
                () -> first == null ? Future.succeededFuture() : first.close(),
                () -> {
                    if (client != null) client.close();
                    return Future.succeededFuture();
                })
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void clustersWithTheSameIncarnationAreIndependent(Vertx vertx, VertxTestContext context) {
        String incarnation = "inc-" + UUID.randomUUID();
        verifyIsolation(vertx, "orders", incarnation, "orders-east", incarnation)
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void incarnationsOfTheSameClusterAreIndependent(Vertx vertx, VertxTestContext context) {
        String incarnation = "inc-" + UUID.randomUUID();
        verifyIsolation(vertx, "orders", incarnation, "orders", incarnation + "-next")
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> verifyIsolation(Vertx vertx, String clusterA, String incarnationA,
                                         String clusterB, String incarnationB) {
        this.vertx = vertx;
        runner = new LocalCommandRunner(vertx);
        client = WebClient.create(vertx);
        first = new Cluster(FIRST, clusterA, incarnationA, "consul-1", 60);
        second = new Cluster(SECOND, clusterB, incarnationB, "consul-2", 70);
        return QUORUM.ready(vertx, client)
            .compose(ignored -> FIRST.provision(runner))
            .compose(ignored -> SECOND.provision(runner))
            .compose(ignored -> first.start("8MB"))
            .compose(ignored -> second.start("16MB"))
            .compose(ignored -> {
                assertNotEquals(first.loop.serving().leaseHolder(), second.loop.serving().leaseHolder());
                return first.write("create table namespace_probe (id int)");
            })
            .compose(ignored -> second.write("create table namespace_probe (id int)"))
            .compose(ignored -> second.write("select pg_switch_wal()"))
            .compose(ignored -> first.publish())
            .compose(ignored -> second.publish())
            .compose(ignored -> {
                assertNotEquals(first.position, second.position);
                return first.cannotControl(second);
            })
            .compose(ignored -> second.cannotControl(first))
            .compose(ignored -> first.verifyRecords())
            .compose(ignored -> second.verifyRecords())
            .compose(ignored -> first.stopWriter())
            .compose(ignored -> second.verifyRecords())
            .compose(ignored -> second.write("alter table namespace_probe add column after_release int"));
    }

    private final class Cluster {
        private final PgReplicationFixture nodes;
        private final PgNodeConfig config;
        private final String agent;
        private final Path state;
        private String token;
        private String tuningToken;
        private PgClusterConfiguration settings;
        private PgMemberPositions positions;
        private PgLeaseCoordinator observer;
        private PgSqlDurabilityControl durability;
        private PgSupervisorLoop loop;
        private PgClusterSettingsRecord timing;
        private PgClusterParametersRecord parameters;
        private PgMemberPosition position;

        Cluster(PgReplicationFixture nodes, String cluster, String incarnation, String agent, int ttl) {
            this.nodes = nodes;
            this.agent = agent;
            state = directory.resolve(agent);
            config = new PgNodeConfig(cluster, incarnation, WRITER, MEMBERS, Duration.ofSeconds(ttl),
                Duration.ofSeconds(2), Duration.ofSeconds(3), Duration.ofSeconds(8), PgWatchdogMode.OFF);
        }

        private String prefix() {
            return "peegeeq/pg/" + config.clusterId() + "/" + config.incarnation() + "/";
        }

        private Future<Void> start(String workMem) {
            String rules = """
                key "%1$sprimary-lock" { policy = "write" }
                key "%1$sconfig" { policy = "write" }
                key "%1$spostgresql" { policy = "read" }
                key_prefix "%1$smembers/" { policy = "read" }
                key "%1$smembers/%2$s" { policy = "write" }
                session "%3$s" { policy = "write" }
                """.formatted(prefix(), WRITER, agent);
            return QUORUM.token(client, rules).compose(scoped -> {
                token = scoped;
                settings = new ConsulClusterConfiguration(vertx, config, QUORUM.endpoint(0), token);
                positions = new ConsulMemberPositions(vertx, config, QUORUM.endpoint(0), agent, token);
                observer = new ConsulLeaseCoordinator(vertx, config, QUORUM.endpoint(0), agent, token);
                return QUORUM.token(client, "key \"" + prefix() + "postgresql\" { policy = \"write\" }");
            }).compose(editor -> {
                tuningToken = editor;
                var tuning = new ConsulClusterConfiguration(vertx, config, QUORUM.endpoint(0), editor);
                return tuning.createParameters(new PgClusterParameters(Map.of("work_mem", workMem)))
                    .transform(TestCleanup.cleanup(tuning::close));
            }).compose(created -> {
                parameters = created;
                return vertx.fileSystem().mkdirs(state.toString());
            }).compose(ignored -> bootstrap()).compose(started -> {
                loop = started;
                assertEquals("SERVING", loop.serving().intent().getString("phase"));
                assertNotNull(loop.serving().leaseHolder());
                return settings.read();
            }).map(read -> {
                timing = read.orElseThrow();
                assertEquals(config.clusterSettings(), timing.settings());
                return null;
            });
        }

        private Future<PgSupervisorLoop> bootstrap() {
            var writer = nodes.node(WRITER);
            var prefix = writer.prefix();
            String data = nodes.dataDirectory();
            durability = new PgSqlDurabilityControl(vertx, runner, prefix, PG_CTL, "psql", data, BUDGET);
            var controls = PgFailoverMonitor.builder().process(nodes.control(runner, WRITER))
                .gate(new PgHbaAdmissionGate(vertx, runner, prefix, PG_CTL, "psql", data,
                    writer.openHba(data), writer.closedHba(data), BUDGET))
                .watchdog(new PgDeviceWatchdog(vertx, state.resolve("no-watchdog"), state.resolve("no-timeout")))
                .durability(durability).positions(positions)
                .promotion(new PgSqlPromotionControl(vertx, runner, prefix, PG_CTL, "psql", data, BUDGET))
                .configuration(new PgSqlConfigurationControl(vertx, runner, prefix, PG_CTL, "psql", data, BUDGET));
            var request = new PgBootstrapRequest(config.clusterId(), config.incarnation(), MEMBERS, WRITER,
                UUID.randomUUID().toString(), STANDBYS);
            Path file = state.resolve("bootstrap-request.json");
            Future<Void> started = vertx.fileSystem().writeFile(file.toString(), request.toJson().toBuffer());
            for (String standby : STANDBYS) {
                started = started.compose(ignored -> nodes.control(runner, standby).startInRecovery());
            }
            return started.compose(ignored -> PgLocalStateStore.open(vertx, state, WRITER))
                .compose(store -> PgSupervisorLoop.bootstrap(vertx, config, settings,
                    new ConsulLeaseCoordinator(vertx, config, QUORUM.endpoint(0), agent, token),
                    store, controls, file, PgFailoverMode.MANUAL, null));
        }

        private Future<Void> write(String sql) {
            return nodes.node(WRITER).applicationSql(runner, sql).map(result -> {
                assertEquals(0, result.exitCode(), result.output());
                return null;
            });
        }

        private Future<Void> publish() {
            return durability.position(WRITER).compose(observed -> {
                position = observed;
                return positions.publish(observed);
            });
        }

        private Future<Void> verifyRecords() {
            return observer.read().compose(held -> {
                assertEquals(loop.serving(), held.orElseThrow());
                return positions.read();
            }).compose(found -> {
                assertEquals(Map.of(WRITER, position), found);
                return settings.read();
            }).compose(found -> {
                assertEquals(timing, found.orElseThrow());
                return settings.readParameters();
            }).map(found -> {
                assertEquals(parameters, found.orElseThrow());
                return null;
            });
        }

        private Future<Void> cannotControl(Cluster other) {
            Future<Void> checked = Future.succeededFuture();
            for (String suffix : List.of("primary-lock", "members/" + WRITER, "config", "postgresql")) {
                String path = "/v1/kv/" + other.prefix() + suffix;
                for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.PUT, HttpMethod.DELETE)) {
                    checked = checked.compose(ignored -> denied(token, method, path))
                        .compose(ignored -> denied(tuningToken, method, path));
                }
            }
            return checked.compose(ignored -> other.memberSession()).compose(member -> {
                String lease = other.loop.serving().leaseHolder();
                assertNotEquals(lease, member);
                return deniedSession(lease).compose(ignored -> deniedSession(member));
            });
        }

        private Future<String> memberSession() {
            return client.getAbs(QUORUM.endpoint(0) + "/v1/kv/" + prefix() + "members/" + WRITER + "?consistent")
                .putHeader("X-Consul-Token", token).timeout(3000).send().map(response -> {
                    assertEquals(200, response.statusCode());
                    String session = response.bodyAsJsonArray().getJsonObject(0).getString("Session");
                    assertNotNull(session);
                    return session;
                });
        }

        private Future<Void> deniedSession(String id) {
            return denied(token, HttpMethod.PUT, "/v1/session/renew/" + id)
                .compose(ignored -> denied(token, HttpMethod.PUT, "/v1/session/destroy/" + id));
        }

        private Future<Void> denied(String credential, HttpMethod method, String path) {
            return client.requestAbs(method, QUORUM.endpoint(0) + path).putHeader("X-Consul-Token", credential)
                .timeout(3000).send().map(response -> {
                    assertEquals(403, response.statusCode(), method + " " + path);
                    return null;
                });
        }

        private Future<Void> stopWriter() {
            return loop.stop().compose(released -> {
                assertNull(released.leaseHolder());
                return observer.read().map(found -> {
                    assertEquals(released, found.orElseThrow());
                    return null;
                });
            }).compose(ignored -> nodes.control(runner, WRITER).status()).map(status -> {
                assertEquals(PgProcessState.STOPPED, status);
                return null;
            });
        }

        private Future<Void> close() {
            return TestCleanup.run(() -> loop == null ? Future.succeededFuture() : loop.stop(),
                () -> nodes.forceStopAll(runner),
                () -> observer == null ? Future.succeededFuture() : observer.close(),
                () -> positions == null ? Future.succeededFuture() : positions.close(),
                () -> settings == null ? Future.succeededFuture() : settings.close());
        }
    }
}
