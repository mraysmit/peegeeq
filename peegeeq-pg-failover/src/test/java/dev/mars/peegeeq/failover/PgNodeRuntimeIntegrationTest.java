package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.db.config.PgConnectionConfig;
import dev.mars.peegeeq.db.config.PgPoolConfig;
import dev.mars.peegeeq.db.connection.PgConnectionManager;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.containers.TestContainerImages;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static dev.mars.peegeeq.failover.PgReplicationFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/** Three independently addressed supervisors and one stable PostgreSQL endpoint. */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Isolated
@Timeout(value = 420, unit = TimeUnit.SECONDS)
@io.vertx.junit5.Timeout(value = 420, timeUnit = TimeUnit.SECONDS)
class PgNodeRuntimeIntegrationTest {
    private static final String SECOND = "pg-node-2";
    private static final String THIRD = "pg-node-3";
    private static final String HOST = "127.0.0.1";
    private static final PgReplicationFixture NODES = new PgReplicationFixture();
    private static final Network NETWORK = Network.newNetwork();
    private static final Map<String, GenericContainer<?>> SERVERS = new HashMap<>();
    private static final GenericContainer<?> PROXY = new GenericContainer<>(TestContainerImages.HAPROXY_IMAGE);
    private final Map<String, PgNodeRuntime> nodes = new HashMap<>();
    private final Map<String, String> readTokens = new HashMap<>();
    private final String incarnation = "inc-" + UUID.randomUUID();
    @TempDir Path directory;
    private PgCommandRunner runner;
    private PgTlsFixture tls;
    private WebClient client;
    private WebClient stats;
    private PgConnectionManager manager;
    private boolean automatic;
    private boolean sharedAgent;
    private PgSupervisorProcess child;
    private Duration leaseTtl = Duration.ofSeconds(60);
    private final Map<String, HttpServer> proxies = new HashMap<>();
    private final Promise<Long> competingRevision = Promise.promise();
    private final Promise<Void> acquired = Promise.promise();
    private final Promise<Void> rejected = Promise.promise();
    private volatile boolean disconnected;
    private boolean rejectUnlock;
    private volatile int updatesUntilFailure;
    private boolean loseReply;
    private boolean loseStandby;
    private volatile JsonObject resumedIntent;
    private volatile boolean unlockSeen;

    @BeforeAll static void startContainers() {
        for (String id : MEMBERS) {
            String agent = agentName(id);
            var server = new GenericContainer<>(TestContainerImages.CONSUL_IMAGE).withNetwork(NETWORK)
                .withNetworkAliases(agent).withExposedPorts(8500)
                .withEnv("CONSUL_BIND_INTERFACE", "eth0")
                .withCommand("agent", "-server", "-bootstrap-expect=3", "-node=" + agent, "-log-level=warn",
                    "-client=0.0.0.0", "-retry-join=consul-1", "-retry-join=consul-2", "-retry-join=consul-3")
                .waitingFor(Wait.forHttp("/v1/status/leader").forPort(8500));
            SERVERS.put(id, server);
            server.start();
        }
        NODES.start();
        StringBuilder config = new StringBuilder("""
            defaults
                mode tcp
                timeout connect 2s
                timeout client 60s
                timeout server 60s
            listen health
                bind *:8404
                mode http
                stats enable
                stats uri /stats
            listen writer
                bind *:5400
                option pgsql-check user postgres
            """);
        Testcontainers.exposeHostPorts(MEMBERS.stream().mapToInt(id -> NODES.node(id).mappedPort()).toArray());
        for (String id : MEMBERS) {
            config.append("    server ").append(id).append(" host.testcontainers.internal:")
                .append(NODES.node(id).mappedPort()).append(" check inter 300ms fall 1 rise 1\n");
        }
        PROXY.withAccessToHost(true).withExposedPorts(5400, 8404)
            .withCopyToContainer(Transferable.of(config.toString()), "/usr/local/etc/haproxy/haproxy.cfg")
            .waitingFor(Wait.forHttp("/stats").forPort(8404)).start();
    }

    @AfterAll static void stopContainers() {
        PROXY.stop();
        NODES.close();
        for (var server : SERVERS.values()) server.stop();
        SERVERS.clear();
        NETWORK.close();
    }

    @AfterEach void tearDown(VertxTestContext context) {
        TestCleanup.run(() -> manager == null ? Future.succeededFuture() : manager.close(),
                () -> child == null ? Future.succeededFuture() : child.close(),
                () -> close(THIRD), () -> close(SECOND), () -> close(WRITER),
                () -> closeProxy(THIRD), () -> closeProxy(SECOND), () -> closeProxy(WRITER),
                () -> NODES.forceStopAll(runner), () -> {
                    if (client != null) client.close();
                    if (stats != null) stats.close();
                    return Future.succeededFuture();
                }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> close(String id) {
        return nodes.containsKey(id) ? nodes.get(id).close() : Future.succeededFuture();
    }

    private Future<Void> closeProxy(String id) {
        return proxies.containsKey(id) ? proxies.get(id).close() : Future.succeededFuture();
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgPrimaryElector",
        message = "Coordinator operation failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgTakeover",
        message = "Takeover acquisition failed on node pg-node-3",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-3",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void twoEligibleSupervisorsRaceForOneRevisionAndTheLoserFollows(Vertx vertx, VertxTestContext context) {
        automatic = true;
        proxy(vertx, context, SECOND).compose(ignored -> proxy(vertx, context, THIRD))
            .compose(ignored -> provision(vertx, MEMBERS)).compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> current(WRITER)).compose(record -> command(WRITER, "/switchover", record))
            .compose(ignored -> rejected.future().timeout(10, TimeUnit.SECONDS))
            .compose(ignored -> waitForRoute(vertx, SECOND))
            .compose(ignored -> write(2)).compose(ignored -> current(THIRD))
            .onSuccess(record -> context.verify(() -> {
                assertTrue(record.getBoolean("owned"));
                assertEquals(2L, record.getLong("generation"));
                JsonObject intent = record.getJsonObject("intent");
                assertEquals(SECOND, intent.getString("writerNodeId"));
                assertEquals("SERVING", intent.getString("phase"));
                assertEquals(List.of(THIRD), intent.getJsonObject("durabilityPolicy")
                    .getJsonArray("requiredStandbyNodeIds").getList());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void standbyObserverDeathDoesNotTransferOwnership(Vertx vertx, VertxTestContext context) {
        automatic = true;
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, THIRD);
        provision(vertx, MEMBERS).compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> current(SECOND)).compose(record -> {
                assertTrue(record.getBoolean("owned"));
                assertEquals(WRITER, record.getJsonObject("intent").getString("writerNodeId"));
                return child.crash().compose(ignored -> awaitObserverExpiry(vertx, record))
                    .compose(ignored -> NODES.control(runner, THIRD).status()).compose(status -> {
                        assertEquals(PgProcessState.RUNNING, status);
                        return waitForRoute(vertx, WRITER);
                    }).compose(ignored -> write(2)).compose(ignored -> current(SECOND))
                    .map(after -> {
                        assertEquals(record, after);
                        return null;
                    });
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> awaitObserverExpiry(Vertx vertx, JsonObject original) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        return AsyncLoop.repeatWhile(() -> client.get(nodes.get(SECOND).readPort(), HOST, "/cluster")
            .bearerTokenAuthentication(readTokens.get(SECOND)).timeout(5000).send().compose(reply -> {
                assertEquals(200, reply.statusCode(), reply.bodyAsString());
                var cluster = reply.bodyAsJsonObject();
                assertEquals(original, cluster.getJsonObject("control"));
                var members = cluster.getJsonArray("members");
                assertEquals(THIRD, members.getJsonObject(2).getString("nodeId"));
                if (members.getJsonObject(2).getJsonObject("position") == null) {
                    assertNotNull(members.getJsonObject(1).getJsonObject("position"));
                    return Future.succeededFuture(false);
                }
                if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(members.encode()));
                return vertx.timer(250).map(true);
            }));
    }

    @Test void writerDeathWithoutWatchdogLeavesPostgresUnprotected(Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, WRITER);
        provision(vertx, MEMBERS).compose(ignored -> current(SECOND)).compose(record -> {
            assertTrue(record.getBoolean("owned"));
            return child.crash().compose(ignored -> awaitUnowned(vertx, record.getJsonObject("intent")));
        }).compose(released -> vertx.fileSystem().readFile(directory.resolve(WRITER).resolve("grant.json").toString())
            .compose(buffer -> {
                assertEquals(PgGrantState.OPEN, PgWriterGrant.fromJson(buffer.toJsonObject()).state());
                return verifyUnprotected(vertx, released);
            })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @ParameterizedTest
    @ValueSource(strings = {"beforeStop", "afterStop"})
    void interruptedRevocationKeepsTheStopPending(String point, Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, WRITER, point);
        provision(vertx, MEMBERS).compose(ignored -> current(SECOND)).compose(record -> {
            assertTrue(record.getBoolean("owned"));
            var body = new JsonObject().put("nodeId", WRITER).put("generation", record.getLong("generation"))
                .put("revision", record.getLong("revision"));
            return client.post(editPort(WRITER), HOST, "/switchover").timeout(15000).sendJsonObject(body)
                .transform(reply -> {
                    assertTrue(reply.failed(), "Switchover returned an HTTP response");
                    assertInstanceOf(Exception.class, reply.cause());
                    assertFalse(reply.cause() instanceof java.util.concurrent.TimeoutException);
                    return child.verifyInterruption();
                }).compose(ignored -> current(SECOND)).compose(after -> {
                    assertEquals(record, after);
                    return checkStopEvidence(vertx, record);
                }).compose(ignored -> awaitUnowned(vertx, record.getJsonObject("intent")));
        }).compose(released -> {
            if ("beforeStop".equals(point)) return verifyUnprotected(vertx, released);
            return NODES.control(runner, WRITER).status().compose(status -> {
                assertEquals(PgProcessState.STOPPED, status);
                return reopenStopped(vertx, released);
            });
        }).compose(ignored -> current(SECOND)).compose(record -> checkStopEvidence(vertx, record))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> checkStopEvidence(Vertx vertx, JsonObject record) {
        var state = directory.resolve(WRITER);
        String operation = record.getJsonObject("intent").getString("operationId");
        var stop = state.resolve("receipts").resolve("1+" + operation + "+stop-writer+" + WRITER + ".json");
        return vertx.fileSystem().readFile(state.resolve("grant.json").toString()).compose(buffer -> {
            assertEquals(new PgWriterGrant(PgFailoverMode.MANUAL, 1, operation, 1, WRITER, PgGrantState.CLOSED),
                PgWriterGrant.fromJson(buffer.toJsonObject()));
            return vertx.fileSystem().readFile(stop.toString());
        }).map(buffer -> {
            assertEquals(new PgActionReceipt(1, operation, PgFailoverMonitor.STOP_WRITER, WRITER,
                new JsonObject().put("reason", "Supervisor stopped"), PgActionResult.PENDING, new JsonObject()),
                PgActionReceipt.fromJson(buffer.toJsonObject()));
            return null;
        });
    }

    private Future<Void> verifyUnprotected(Vertx vertx, JsonObject released) {
        return NODES.control(runner, WRITER).status().compose(status -> {
            assertEquals(PgProcessState.RUNNING, status);
            return waitForRoute(vertx, WRITER);
        }).compose(ignored -> write(2)).compose(ignored -> restartAfterCrash(vertx, released));
    }

    private Future<Void> restartAfterCrash(Vertx vertx, JsonObject released) {
        var file = directory.resolve(WRITER).resolve("deployment.json");
        var prefix = NODES.node(WRITER).prefix();
        return PgSupervisorMain.start(vertx, file, prefix).transform(attempt -> {
            if (attempt.succeeded()) {
                nodes.put(WRITER, attempt.result());
                return Future.failedFuture(new AssertionError("Supervisor accepted a running writer"));
            }
            assertInstanceOf(IllegalStateException.class, attempt.cause());
            assertEquals("PostgreSQL is already running", attempt.cause().getMessage());
            return NODES.control(runner, WRITER).stop(Duration.ofSeconds(8));
        }).compose(ignored -> reopenStopped(vertx, released));
    }

    private Future<Void> reopenStopped(Vertx vertx, JsonObject released) {
        var file = directory.resolve(WRITER).resolve("deployment.json");
        return waitForRoute(vertx, null)
            .compose(ignored -> PgSupervisorMain.start(vertx, file, NODES.node(WRITER).prefix())).compose(runtime -> {
                nodes.put(WRITER, runtime);
                return verifyClosed(WRITER);
            }).compose(ignored -> refused(WRITER, "/bootstrap", new JsonObject().put("nodeId", WRITER)
                .put("generation", released.getLong("generation")).put("revision", released.getLong("revision")), 409))
            .compose(ignored -> verifyClosed(WRITER)).compose(ignored -> current(SECOND))
            .compose(after -> {
                assertEquals(released, after);
                return waitForRoute(vertx, null);
            }).compose(ignored -> verifyTransactionRefused());
    }

    @Test void oneLostConsulFollowerPreservesOwnershipAndAllowsSwitchover(Vertx vertx, VertxTestContext context) {
        automatic = true;
        sharedAgent = true;
        provision(vertx, MEMBERS).compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> current(WRITER)).compose(original -> {
                assertTrue(original.getBoolean("owned"));
                assertEquals(1L, original.getLong("generation"));
                assertEquals(WRITER, original.getJsonObject("intent").getString("writerNodeId"));
                return otherFollower().compose(id -> pauseServer(vertx, id)
                    .compose(ignored -> write(2))
                    .compose(ignored -> current(SECOND)).compose(observed -> {
                        assertEquals(original, observed);
                        return command(WRITER, "/switchover", observed);
                    }).compose(ignored -> verifyClosed(WRITER))
                    .compose(ignored -> waitForRoute(vertx, SECOND))
                    .compose(ignored -> verifyReplacement(3))
                    .transform(TestCleanup.cleanup(() -> resumeServer(vertx, id))));
            }).compose(ignored -> awaitQuorum(vertx))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgPrimaryElector",
        message = "Coordinator operation failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class, minOccurrences = 2, maxOccurrences = 2)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Demoting local PostgreSQL on node pg-node-1: Lease renewal failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgRenewalLoop",
        message = "Renewal loop ended on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor ended on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgStatusServer",
        message = "Status request failed: /cluster ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE)
    void minorityCannotKeepOrReplaceTheWriter(Vertx vertx, VertxTestContext context) {
        sharedAgent = true;
        leaseTtl = Duration.ofSeconds(15);
        provision(vertx, MEMBERS).compose(ignored -> current(WRITER)).compose(original -> {
            assertTrue(original.getBoolean("owned"));
            var body = new JsonObject().put("nodeId", SECOND).put("generation", original.getLong("generation"))
                .put("revision", original.getLong("revision"));
            return pauseServer(vertx, SECOND).compose(ignored -> pauseServer(vertx, THIRD))
                .compose(ignored -> awaitStopped(vertx, WRITER, 10))
                .compose(ignored -> verifyClosed(WRITER))
                .compose(ignored -> waitForRoute(vertx, null))
                .compose(ignored -> verifyTransactionRefused())
                .compose(ignored -> unavailableControl())
                .compose(ignored -> refused(SECOND, "/takeover", body, 409))
                .compose(ignored -> verifyStandby(SECOND))
                .compose(ignored -> verifyStandby(THIRD))
                .compose(ignored -> waitForRoute(vertx, null))
                .transform(TestCleanup.cleanup(() -> resumeServer(vertx, THIRD), () -> resumeServer(vertx, SECOND)))
                .compose(ignored -> awaitQuorum(vertx))
                .compose(ignored -> awaitUnowned(vertx, original.getJsonObject("intent")))
                .compose(released -> {
                    assertTrue(released.getLong("revision") > original.getLong("revision"));
                    return refused(SECOND, "/takeover", body, 409)
                        .compose(ignored -> takeOverAndFollow(vertx, SECOND, THIRD, released));
                });
        }).compose(ignored -> waitForRoute(vertx, SECOND))
            .compose(ignored -> verifyReplacement(2)).compose(ignored -> verifyClosed(WRITER))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> unavailableControl() {
        return client.get(readPort(WRITER), HOST, "/cluster").bearerTokenAuthentication(readTokens.get(WRITER))
            .timeout(5000).send().map(reply -> {
                assertEquals(503, reply.statusCode(), reply.bodyAsString());
                var body = reply.bodyAsJsonObject();
                assertFalse(body.containsKey("control"));
                assertTrue(body.getJsonArray("failed").stream().anyMatch(entry ->
                    List.of("control", "deadline").contains(((JsonObject) entry).getString("source"))),
                    reply.bodyAsString());
                return null;
            });
    }

    private Future<Void> verifyStandby(String id) {
        return client.get(readPort(id), HOST, "/node").bearerTokenAuthentication(readTokens.get(id))
            .timeout(5000).send().map(reply -> {
                assertEquals(200, reply.statusCode(), reply.bodyAsString());
                var node = reply.bodyAsJsonObject();
                assertEquals("running", node.getString("state"));
                assertEquals("standby", node.getString("postgresRole"));
                assertNull(node.getJsonObject("grant"));
                return null;
            });
    }

    private Future<Void> verifyReplacement(int number) {
        return current(THIRD).compose(record -> {
            assertEquals(2L, record.getLong("generation"));
            assertTrue(record.getBoolean("owned"));
            var intent = record.getJsonObject("intent");
            assertEquals("SERVING", intent.getString("phase"));
            assertEquals(SECOND, intent.getString("writerNodeId"));
            assertEquals(WRITER, intent.getString("previousWriterNodeId"));
            assertEquals(List.of(THIRD), intent.getJsonObject("durabilityPolicy")
                .getJsonArray("requiredStandbyNodeIds").getList());
            return write(number);
        });
    }

    private Future<String> otherFollower() {
        return stats.getAbs(consulEndpoint(WRITER) + "/v1/operator/raft/configuration").timeout(5000).send()
            .map(reply -> {
                assertEquals(200, reply.statusCode(), reply.bodyAsString());
                var servers = reply.bodyAsJsonObject().getJsonArray("Servers").stream()
                    .map(JsonObject.class::cast).toList();
                assertEquals(3, servers.size());
                assertTrue(servers.stream().allMatch(server -> server.getBoolean("Voter")));
                assertEquals(1, servers.stream().filter(server -> server.getBoolean("Leader")).count());
                return List.of(SECOND, THIRD).stream().filter(id -> servers.stream().anyMatch(server ->
                    agentName(id).equals(server.getString("Node")) && !server.getBoolean("Leader")))
                    .findFirst().orElseThrow();
            });
    }

    private Future<Void> pauseServer(Vertx vertx, String id) {
        return vertx.executeBlocking(() -> {
            var server = SERVERS.get(id);
            var docker = server.getDockerClient();
            String container = server.getContainerId();
            docker.pauseContainerCmd(container).exec();
            assertTrue(docker.inspectContainerCmd(container).exec().getState().getPaused());
            return null;
        });
    }

    private Future<Void> resumeServer(Vertx vertx, String id) {
        return vertx.executeBlocking(() -> {
            var server = SERVERS.get(id);
            var docker = server.getDockerClient();
            String container = server.getContainerId();
            if (docker.inspectContainerCmd(container).exec().getState().getPaused()) {
                docker.unpauseContainerCmd(container).exec();
            }
            assertFalse(docker.inspectContainerCmd(container).exec().getState().getPaused());
            return null;
        });
    }

    @Test void standbyInitiatesTakeoverAndPeerFollowsWithoutOperatorCommands(Vertx vertx, VertxTestContext context) {
        automatic = true;
        provision(vertx, MEMBERS).compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> current(WRITER)).compose(record -> command(WRITER, "/switchover", record))
            .compose(ignored -> waitForRoute(vertx, SECOND))
            .compose(ignored -> write(2)).compose(ignored -> current(SECOND))
            .onSuccess(record -> context.verify(() -> {
                assertTrue(record.getBoolean("owned"));
                assertEquals(2L, record.getLong("generation"));
                JsonObject intent = record.getJsonObject("intent");
                assertEquals(SECOND, intent.getString("writerNodeId"));
                assertEquals("SERVING", intent.getString("phase"));
                assertEquals(List.of(THIRD), intent.getJsonObject("durabilityPolicy")
                    .getJsonArray("requiredStandbyNodeIds").getList());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgPrimaryElector",
        message = "Coordinator operation failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Demoting local PostgreSQL on node pg-node-1: Lease renewal failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgRenewalLoop",
        message = "Renewal loop ended on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor ended on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void losingConsulStopsTheWriterBeforeAutomaticTakeover(Vertx vertx, VertxTestContext context) {
        automatic = true;
        leaseTtl = Duration.ofSeconds(15);
        proxy(vertx, context, WRITER).compose(ignored -> provision(vertx, MEMBERS)).compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> {
                disconnected = true;
                return awaitStopped(vertx, WRITER, 10);
            }).compose(ignored -> waitForRoute(vertx, null))
            .compose(ignored -> current(SECOND)).compose(record -> {
                assertTrue(record.getBoolean("owned"), "The old writer must stop before the lease expires");
                assertEquals(WRITER, record.getJsonObject("intent").getString("writerNodeId"));
                assertEquals(1L, record.getLong("generation"));
                return waitForRoute(vertx, SECOND);
            }).compose(ignored -> write(2)).compose(ignored -> current(SECOND))
            .onSuccess(record -> context.verify(() -> {
                assertTrue(record.getBoolean("owned"));
                assertEquals(2L, record.getLong("generation"));
                assertEquals(SECOND, record.getJsonObject("intent").getString("writerNodeId"));
                assertEquals("SERVING", record.getJsonObject("intent").getString("phase"));
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Revoking writer admission on node pg-node-2: Writer activation did not complete under ownership",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgTakeover",
        message = "Takeover cutover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    void publishedIntentCannotRouteToAFailedAdmission(Vertx vertx, VertxTestContext context) {
        automatic = true;
        leaseTtl = Duration.ofSeconds(15);
        provision(vertx, MEMBERS).compose(ignored -> awaitPositions(vertx)).compose(ignored -> {
            var target = NODES.node(SECOND);
            String open = target.openHba(NODES.dataDirectory());
            return target.exec(runner, "mv", open, open + ".unavailable");
        }).compose(moved -> {
            assertEquals(0, moved.exitCode(), moved.output());
            return current(WRITER);
        }).compose(record -> command(WRITER, "/switchover", record))
            .compose(ignored -> awaitStopped(vertx, SECOND, 25))
            .compose(ignored -> current(THIRD)).compose(record -> {
                assertEquals(2L, record.getLong("generation"));
                assertEquals(SECOND, record.getJsonObject("intent").getString("writerNodeId"));
                assertEquals("SERVING", record.getJsonObject("intent").getString("phase"));
                return verifyClosed(SECOND);
            }).compose(ignored -> waitForRoute(vertx, null))
            .compose(ignored -> verifyTransactionRefused())
            .compose(ignored -> awaitFailedWriterExpiry(vertx))
            .compose(ignored -> verifyClosed(SECOND))
            .compose(ignored -> waitForRoute(vertx, null))
            .compose(ignored -> verifyTransactionRefused())
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgPrimaryElector",
        message = "Coordinator operation failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor ended on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void anInterruptedReleaseLeavesTheRouteClosedUntilExpiry(Vertx vertx, VertxTestContext context) {
        automatic = true;
        rejectUnlock = true;
        leaseTtl = Duration.ofSeconds(15);
        proxy(vertx, context, WRITER).compose(ignored -> provision(vertx, MEMBERS))
            .compose(ignored -> awaitPositions(vertx)).compose(ignored -> current(WRITER))
            .compose(record -> refused(WRITER, "/switchover", new JsonObject().put("nodeId", WRITER)
                .put("generation", record.getLong("generation")).put("revision", record.getLong("revision")), 409))
            .compose(ignored -> {
                assertTrue(unlockSeen);
                return verifyClosed(WRITER);
            }).compose(ignored -> waitForRoute(vertx, null))
            .compose(ignored -> current(SECOND)).compose(record -> {
                assertTrue(record.getBoolean("owned"));
                assertEquals(1L, record.getLong("generation"));
                assertEquals(WRITER, record.getJsonObject("intent").getString("writerNodeId"));
                return waitForRoute(vertx, SECOND);
            }).compose(ignored -> write(2)).compose(ignored -> current(THIRD))
            .onSuccess(record -> context.verify(() -> {
                assertEquals(2L, record.getLong("generation"));
                assertTrue(record.getBoolean("owned"));
                assertEquals(SECOND, record.getJsonObject("intent").getString("writerNodeId"));
                context.completeNow();
            })).onFailure(context::failNow);
    }

    private Future<Void> awaitFailedWriterExpiry(Vertx vertx) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        return AsyncLoop.repeatWhile(() -> current(THIRD).compose(record -> {
            assertEquals(2L, record.getLong("generation"));
            assertEquals(SECOND, record.getJsonObject("intent").getString("writerNodeId"));
            if (!record.getBoolean("owned")) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(record.encode()));
            return vertx.timer(250).map(true);
        }));
    }

    private Future<Void> verifyClosed(String id) {
        return client.get(readPort(id), HOST, "/node").bearerTokenAuthentication(readTokens.get(id))
            .timeout(5000).send().map(reply -> {
                assertEquals(200, reply.statusCode(), reply.bodyAsString());
                var node = reply.bodyAsJsonObject();
                assertEquals("stopped", node.getString("state"));
                assertEquals("CLOSED", node.getJsonObject("grant").getString("state"));
                return null;
            });
    }

    private Future<Void> awaitStopped(Vertx vertx, String id, int seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        return AsyncLoop.repeatWhile(() -> NODES.control(runner, id).status().compose(status -> {
            if (status == PgProcessState.STOPPED) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(id + " still running"));
            return vertx.timer(100).map(true);
        }));
    }

    private static String agentName(String id) {
        return "consul-" + (MEMBERS.indexOf(id) + 1);
    }

    private static String consulEndpoint(String id) {
        var server = SERVERS.get(id);
        return "http://" + server.getHost() + ":" + server.getMappedPort(8500);
    }

    private Future<Void> awaitQuorum(Vertx vertx) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        return AsyncLoop.repeatWhile(() -> stats.getAbs(consulEndpoint(WRITER) + "/v1/catalog/nodes?consistent")
            .timeout(Math.max(1L, Math.min(5000L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))))
            .send().transform(attempt -> {
                if (attempt.failed()) {
                    // A consistent catalog read can time out during the election after a majority returns.
                    if (attempt.cause() instanceof java.util.concurrent.TimeoutException && System.nanoTime() < deadline) {
                        return vertx.timer(100).map(true);
                    }
                    return Future.failedFuture(attempt.cause());
                }
                var reply = attempt.result();
                if (reply.statusCode() == 200 && reply.bodyAsJsonArray().stream()
                        .map(node -> ((JsonObject) node).getString("Node")).toList()
                        .containsAll(List.of("consul-1", "consul-2", "consul-3"))) return Future.succeededFuture(false);
                if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(
                    "Incomplete Consul quorum, HTTP " + reply.statusCode() + " " + reply.bodyAsString()));
                return vertx.timer(100).map(true);
            }));
    }

    private Future<Void> proxy(Vertx vertx, VertxTestContext context, String id) {
        HttpServer proxy = vertx.createHttpServer().requestHandler(request -> {
            if (disconnected) {
                request.response().setStatusCode(503).end().onFailure(context::failNow);
                return;
            }
            request.body().compose(body -> {
                boolean interrupt = updatesUntilFailure > 0 && "/v1/txn".equals(request.path())
                    && "check-session".equals(new JsonArray(body).getJsonObject(0).getJsonObject("KV").getString("Verb"))
                    && --updatesUntilFailure == 0;
                if (interrupt && !loseReply && !loseStandby) {
                    return request.response().setStatusCode(503).end();
                }
                if (rejectUnlock && "/v1/txn".equals(request.path()) && new JsonArray(body).stream()
                        .anyMatch(op -> "unlock".equals(((JsonObject) op).getJsonObject("KV").getString("Verb")))) {
                    assertFalse(unlockSeen);
                    unlockSeen = true;
                    return request.response().setStatusCode(503).end();
                }
                if (WRITER.equals(id) && "/v1/txn".equals(request.path())) {
                    var operations = new JsonArray(body);
                    if ("check-index".equals(operations.getJsonObject(0).getJsonObject("KV").getString("Verb"))
                            && "lock".equals(operations.getJsonObject(1).getJsonObject("KV").getString("Verb"))) {
                        var value = operations.getJsonObject(1).getJsonObject("KV").getString("Value");
                        resumedIntent = new JsonObject(Buffer.buffer(Base64.getDecoder().decode(value)));
                    }
                }
                Long revision = acquisitionRevision(id, request.path(), body);
                return beforeAcquisition(id, revision).compose(ignored ->
                    stats.requestAbs(request.method(), consulEndpoint(id) + request.uri())
                        .putHeader("X-Consul-Token", tls.token).timeout(2000).sendBuffer(body)).compose(reply -> {
                    if (interrupt) {
                        assertEquals(200, reply.statusCode());
                        if (loseStandby) {
                            return NODES.node(THIRD).forceStop(runner, NODES.dataDirectory())
                                .compose(ignored -> request.response().setStatusCode(200).end(reply.body()));
                        }
                        return request.response().setStatusCode(503).end();
                    }
                    if (revision != null) {
                        assertEquals(SECOND.equals(id) ? 200 : 409, reply.statusCode());
                        if (SECOND.equals(id)) acquired.complete();
                        else rejected.complete();
                    }
                    for (String name : List.of("X-Consul-KnownLeader", "X-Consul-Results-Filtered-By-ACLs")) {
                        if (reply.getHeader(name) != null) request.response().putHeader(name, reply.getHeader(name));
                    }
                    var response = request.response().setStatusCode(reply.statusCode());
                    return reply.body() == null ? response.end() : response.end(reply.body());
                });
            }).onFailure(context::failNow);
        });
        proxies.put(id, proxy);
        return proxy.listen(0, HOST).mapEmpty();
    }

    private static Long acquisitionRevision(String id, String path, Buffer body) {
        if (WRITER.equals(id) || !"/v1/txn".equals(path)) return null;
        var ops = new JsonArray(body);
        var check = ops.getJsonObject(0).getJsonObject("KV");
        if (!"check-index".equals(check.getString("Verb"))
                || !"lock".equals(ops.getJsonObject(1).getJsonObject("KV").getString("Verb"))) return null;
        return check.getLong("Index");
    }

    private Future<Void> beforeAcquisition(String id, Long revision) {
        if (revision == null) return Future.succeededFuture();
        if (THIRD.equals(id)) {
            competingRevision.complete(revision);
            return acquired.future().timeout(2, TimeUnit.SECONDS);
        }
        return competingRevision.future().timeout(2, TimeUnit.SECONDS).map(other -> {
            assertEquals(revision, other);
            return null;
        });
    }

    private Future<Void> awaitPositions(Vertx vertx) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        return AsyncLoop.repeatWhile(() -> client.get(nodes.get(WRITER).readPort(), HOST, "/cluster")
            .bearerTokenAuthentication(readTokens.get(WRITER)).timeout(5000).send().compose(reply -> {
                assertEquals(200, reply.statusCode());
                var members = reply.bodyAsJsonObject().getJsonArray("members");
                if (members.getJsonObject(1).getJsonObject("position") != null
                        && members.getJsonObject(2).getJsonObject("position") != null) {
                    return Future.succeededFuture(false);
                }
                if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(members.encode()));
                return vertx.timer(100).map(true);
            }));
    }

    @Test void writesSurviveTwoOperatorTakeoversAndRejoins(Vertx vertx, VertxTestContext context) {
        provision(vertx, MEMBERS).compose(ignored -> applyAndRestart(vertx))
            .compose(ignored -> move(vertx, WRITER, SECOND, THIRD, 2))
            .compose(ignored -> move(vertx, SECOND, THIRD, WRITER, 3))
            .compose(ignored -> current(THIRD)).onSuccess(record -> context.verify(() -> {
                assertEquals(3L, record.getLong("generation"));
                assertEquals(THIRD, record.getJsonObject("intent").getString("writerNodeId"));
                assertEquals("SERVING", record.getJsonObject("intent").getString("phase"));
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgTakeover",
        message = "Takeover cutover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    void aPairWithoutAnotherStandbyCannotResumeWrites(Vertx vertx, VertxTestContext context) {
        provision(vertx, List.of(WRITER, SECOND)).compose(ignored -> current(WRITER))
            .compose(record -> command(WRITER, "/switchover", record))
            .compose(ignored -> awaitReceiverLoss(vertx))
            .compose(ignored -> current(SECOND)).compose(record -> refused(SECOND, "/takeover",
                new JsonObject().put("nodeId", SECOND).put("generation", record.getLong("generation"))
                    .put("revision", record.getLong("revision")), 503))
            .compose(ignored -> NODES.control(runner, SECOND).status()).compose(state -> {
                assertEquals(PgProcessState.STOPPED, state);
                return waitForRoute(vertx, null);
            }).compose(ignored -> current(SECOND)).compose(record -> {
                assertEquals("WITHDRAWN", record.getJsonObject("intent").getString("phase"));
                return verifyTransactionRefused();
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> verifyTransactionRefused() {
        return manager.withTransaction("writer", connection ->
            Future.failedFuture(new AssertionError("A transaction began without a covered writer")))
            .transform(attempt -> {
                assertTrue(attempt.failed());
                assertInstanceOf(Exception.class, attempt.cause());
                return Future.<Void>succeededFuture();
            });
    }

    private Future<Void> awaitReceiverLoss(Vertx vertx) {
        var control = new PgSqlDurabilityControl(vertx, runner, NODES.node(SECOND).prefix(),
            "pg_ctl", "psql", NODES.dataDirectory(), Duration.ofSeconds(5));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        return AsyncLoop.repeatWhile(() -> control.availablePosition(SECOND).compose(position -> {
            if (position.isEmpty()) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError("Receiver still active"));
            return vertx.timer(100).map(true);
        })).compose(ignored -> control.position(SECOND).transform(strict -> {
            assertTrue(strict.failed());
            assertInstanceOf(PgDurabilityException.class, strict.cause());
            return Future.succeededFuture();
        }));
    }

    @ParameterizedTest
    @ValueSource(strings = {"lostConfirmation", "rejectedPublication", "lostPublication", "rejectedConfirmation"})
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgPrimaryElector",
        message = "Coordinator operation failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgBootstrap",
        message = "Bootstrap admission failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void interruptedBootstrapResumesOnlyAfterExpiry(String fault, Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        boolean publication = fault.endsWith("Publication");
        boolean confirmed = !fault.equals("rejectedConfirmation");
        loseReply = fault.startsWith("lost");
        updatesUntilFailure = publication ? 2 : 1;
        proxy(vertx, context, WRITER).compose(ignored -> prepare(vertx, MEMBERS))
            .compose(ignored -> client.post(nodes.get(WRITER).editPort(), HOST, "/bootstrap").timeout(100000)
                .sendJsonObject(new JsonObject().put("nodeId", WRITER).put("generation", 0).put("revision", 0)))
            .compose(reply -> {
                assertEquals(409, reply.statusCode(), reply.bodyAsString());
                assertEquals(0, updatesUntilFailure);
                return NODES.control(runner, WRITER).status();
            }).compose(state -> {
                assertEquals(PgProcessState.STOPPED, state);
                return current(SECOND);
            }).compose(record -> {
                assertTrue(record.getBoolean("owned"));
                assertEquals(1L, record.getLong("generation"));
                var intent = record.getJsonObject("intent");
                assertEquals(fault.equals("lostPublication") ? "SERVING" : "WITHDRAWN", intent.getString("phase"));
                assertEquals(confirmed, intent.containsKey("durabilityPolicy"));
                assertEquals(!confirmed, intent.containsKey("pendingDurabilityPolicy"));
                var command = new JsonObject().put("nodeId", WRITER).put("generation", 1)
                    .put("revision", record.getLong("revision"));
                return (publication ? verifyClosed(WRITER) : Future.<Void>succeededFuture())
                    .compose(ignored -> refused(WRITER, "/bootstrap", command, 409))
                    .compose(ignored -> waitForRoute(vertx, null))
                    .compose(ignored -> awaitUnowned(vertx, intent))
                    .compose(released -> refused(WRITER, "/bootstrap", command, 409)
                        .compose(ignored -> command(WRITER, "/bootstrap", released)))
                    .compose(ignored -> current(THIRD)).compose(serving -> {
                        assertEquals(2L, serving.getLong("generation"));
                        assertTrue(serving.getBoolean("owned"));
                        assertEquals("SERVING", serving.getJsonObject("intent").getString("phase"));
                        assertEquals(intent.copy().put("phase", "WITHDRAWN"), resumedIntent);
                        assertEquals(intent.getString("operationId"), serving.getJsonObject("intent").getString("operationId"));
                        assertEquals(intent.getJsonObject(confirmed ? "durabilityPolicy" : "pendingDurabilityPolicy"),
                            serving.getJsonObject("intent").getJsonObject("durabilityPolicy"));
                        return openWriterPool(vertx);
                    });
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aLostOperatorReplyCanBeVerifiedWithoutRestartingTheWriter(Vertx vertx, VertxTestContext context) {
        prepare(vertx, MEMBERS)
            .compose(ignored -> client.post(nodes.get(WRITER).editPort(), HOST, "/bootstrap").timeout(100000)
                .sendJsonObject(new JsonObject().put("nodeId", WRITER).put("generation", 0).put("revision", 0))
                .mapEmpty())
            .compose(ignored -> openWriterPool(vertx))
            .compose(ignored -> current(SECOND)).compose(record -> {
                assertTrue(record.getBoolean("owned"));
                assertEquals("SERVING", record.getJsonObject("intent").getString("phase"));
                return writerStartedAt().compose(before ->
                    refused(WRITER, "/bootstrap", new JsonObject().put("nodeId", WRITER)
                        .put("generation", 0).put("revision", 0), 409)
                    .compose(ignored -> command(WRITER, "/bootstrap", record)).compose(result -> {
                        assertTrue(result.getBoolean("completed"));
                        return current(THIRD);
                    }).compose(after -> {
                        assertEquals(record, after);
                        return writerStartedAt();
                    }).compose(started -> {
                        assertEquals(before, started);
                        return write(2);
                    }));
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgBootstrapRequest",
        message = "Bootstrap request rejected",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgBootstrapException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    void liveVerificationNeedsOriginalEvidenceAndCurrentCoverage(Vertx vertx, VertxTestContext context) {
        var file = directory.resolve(WRITER).resolve("bootstrap-request.json").toString();
        var files = vertx.fileSystem();
        provision(vertx, MEMBERS).compose(ignored -> current(SECOND)).compose(record -> {
            var command = new JsonObject().put("nodeId", WRITER).put("generation", record.getLong("generation"))
                .put("revision", record.getLong("revision"));
            return files.readFile(file).compose(original -> {
                var changed = new JsonObject(original).put("operationId", UUID.randomUUID().toString());
                return files.writeFile(file, changed.toBuffer())
                    .compose(ignored -> refused(WRITER, "/bootstrap", command, 409))
                    .compose(ignored -> files.writeFile(file, Buffer.buffer("invalid")))
                    .compose(ignored -> refused(WRITER, "/bootstrap", command, 503))
                    .compose(ignored -> files.writeFile(file, original));
            }).compose(ignored -> NODES.node(THIRD).forceStop(runner, NODES.dataDirectory()))
                .compose(ignored -> client.post(nodes.get(WRITER).editPort(), HOST, "/bootstrap")
                    .timeout(100000).sendJsonObject(command)).compose(reply -> {
                    assertEquals(503, reply.statusCode(), reply.bodyAsString());
                    return NODES.control(runner, THIRD).startInRecovery();
                }).compose(ignored -> command(WRITER, "/bootstrap", record))
                .compose(ignored -> current(SECOND)).compose(after -> {
                    assertEquals(record, after);
                    return write(2);
                });
        }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Long> writerStartedAt() {
        return manager.withConnection("writer", connection -> connection.query(
            "select (extract(epoch from pg_postmaster_start_time()) * 1000000)::bigint")
            .execute()).map(rows -> rows.iterator().next().getLong(0));
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgBootstrap",
        message = "Bootstrap admission failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
    void coverageFailureBeforeActivationCanResumeAfterExpiry(Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        updatesUntilFailure = 2;
        loseStandby = true;
        proxy(vertx, context, WRITER).compose(ignored -> prepare(vertx, MEMBERS))
            .compose(ignored -> failedAdmission(vertx)).compose(released -> {
                assertEquals(0, updatesUntilFailure);
                return NODES.control(runner, THIRD).startInRecovery()
                    .compose(ignored -> command(WRITER, "/bootstrap", released))
                    .compose(ignored -> current(SECOND)).compose(serving -> {
                        assertEquals(2L, serving.getLong("generation"));
                        assertTrue(serving.getBoolean("owned"));
                        assertEquals(released.getJsonObject("intent"), serving.getJsonObject("intent"));
                        return openWriterPool(vertx).compose(ignored -> command(WRITER, "/bootstrap", serving))
                            .compose(verified -> {
                                assertTrue(verified.getBoolean("completed"));
                                return write(2);
                            });
                    });
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Revoking writer admission on node pg-node-1: Writer activation did not complete under ownership",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgBootstrap",
        message = "Bootstrap admission failed on node pg-node-1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgProcessControlException.class)
    void aFailedGateOpenCannotBeReplayedAfterExpiry(Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        var node = NODES.node(WRITER);
        prepare(vertx, MEMBERS).compose(ignored -> {
            String open = node.openHba(NODES.dataDirectory());
            return node.exec(runner, "mv", open, open + ".unavailable").compose(moved -> {
                assertEquals(0, moved.exitCode(), moved.output());
                return failedAdmission(vertx);
            }).compose(released -> node.exec(runner, "mv", open + ".unavailable", open).map(restored -> {
                assertEquals(0, restored.exitCode(), restored.output());
                return released;
            }));
        }).compose(released -> refused(WRITER, "/bootstrap", new JsonObject().put("nodeId", WRITER)
            .put("generation", released.getLong("generation")).put("revision", released.getLong("revision")), 409)
            .compose(ignored -> verifyClosed(WRITER))
            .compose(ignored -> waitForRoute(vertx, null))
            .compose(ignored -> current(SECOND)).map(after -> {
                assertEquals(released, after);
                return null;
            })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<JsonObject> failedAdmission(Vertx vertx) {
        return client.post(nodes.get(WRITER).editPort(), HOST, "/bootstrap").timeout(100000)
            .sendJsonObject(new JsonObject().put("nodeId", WRITER).put("generation", 0).put("revision", 0))
            .compose(reply -> {
                assertEquals(503, reply.statusCode(), reply.bodyAsString());
                return verifyClosed(WRITER);
            }).compose(ignored -> waitForRoute(vertx, null))
            .compose(ignored -> current(SECOND)).compose(record -> {
                var intent = record.getJsonObject("intent");
                assertEquals("SERVING", intent.getString("phase"));
                assertTrue(record.getBoolean("owned"));
                return awaitUnowned(vertx, intent);
            });
    }

    private Future<JsonObject> awaitUnowned(Vertx vertx, JsonObject intent) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        return AsyncLoop.repeatWhile(() -> current(SECOND).compose(record -> {
            assertEquals(1L, record.getLong("generation"));
            assertEquals(intent, record.getJsonObject("intent"));
            if (!record.getBoolean("owned")) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(record.encode()));
            return vertx.timer(250).map(true);
        })).compose(ignored -> current(SECOND));
    }

    @Test void priorPeerHistoryRefusesBootstrapBeforeCreatingControl(Vertx vertx, VertxTestContext context) {
        prepare(vertx, MEMBERS).compose(ignored -> vertx.fileSystem().mkdirs(
            directory.resolve(THIRD).resolve("receipts").toString()))
            .compose(ignored -> client.post(nodes.get(WRITER).editPort(), HOST, "/bootstrap").timeout(100000)
                .sendJsonObject(new JsonObject().put("nodeId", WRITER).put("generation", 0).put("revision", 0)))
            .compose(reply -> {
                assertEquals(409, reply.statusCode(), reply.bodyAsString());
                return NODES.control(runner, WRITER).status();
            }).compose(state -> {
                assertEquals(PgProcessState.STOPPED, state);
                return current(SECOND);
            }).onSuccess(record -> context.verify(() -> {
                assertNull(record);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    private Future<Void> prepare(Vertx vertx, List<String> membership) {
        runner = new LocalCommandRunner(vertx);
        tls = new PgTlsFixture(directory);
        stats = WebClient.create(vertx);
        return awaitQuorum(vertx).compose(ignored -> tls.create(runner))
            .compose(ignored -> tls.writeSecrets(vertx)).compose(ignored -> {
                client = tls.client(vertx, "operator");
                return NODES.provision(runner);
            }).compose(ignored -> NODES.node(WRITER).exec(runner, "sh", "-c",
            "printf 'include_if_exists \\047peegeeq-cluster.conf\\047\\n' >> " + NODES.dataDirectory() + "/postgresql.conf"))
            .compose(included -> {
                assertEquals(0, included.exitCode(), included.output());
                return start(vertx, SECOND, membership);
            })
            .compose(ignored -> membership.contains(THIRD) ? start(vertx, THIRD, membership)
                : Future.succeededFuture())
            .compose(ignored -> start(vertx, WRITER, membership))
            .compose(ignored -> command(SECOND, "/standby", null))
            .compose(ignored -> membership.contains(THIRD) ? command(THIRD, "/standby", null)
                : Future.succeededFuture())
            .mapEmpty();
    }

    private Future<Void> provision(Vertx vertx, List<String> membership) {
        return prepare(vertx, membership).compose(ignored -> command(WRITER, "/bootstrap", null))
            .compose(ignored -> current(WRITER))
            .compose(record -> {
                if (automatic) return Future.<Void>succeededFuture();
                JsonObject body = new JsonObject().put("nodeId", SECOND)
                    .put("generation", record.getLong("generation")).put("revision", record.getLong("revision"));
                return refused(WRITER, "/switchover", body, 400)
                    .compose(ignored -> refused(SECOND, "/takeover", body, 409))
                    .compose(ignored -> refused(SECOND, "/rejoin", body, 400))
                    .compose(ignored -> refused(WRITER, "/switchover",
                        body.put("nodeId", WRITER).put("revision", 0), 409));
            }).compose(ignored -> openWriterPool(vertx));
    }

    private Future<Void> openWriterPool(Vertx vertx) {
        return waitForRoute(vertx, WRITER)
            .compose(ignored -> NODES.node(WRITER).sql(runner,
                "create schema routed_probe; create table routed_probe.writes (id int primary key)"))
            .compose(created -> {
                assertEquals(0, created.exitCode(), created.output());
                manager = new PgConnectionManager(vertx);
                var pool = new PgPoolConfig.Builder().maxSize(2).shared(false)
                    .connectionTimeout(Duration.ofSeconds(3)).idleTimeout(Duration.ofSeconds(2)).build();
                var address = new PgConnectionConfig.Builder().host(PROXY.getHost()).port(PROXY.getMappedPort(5400))
                    .database("postgres").username("postgres").password("postgres").schema("routed_probe").build();
                manager.getOrCreateReactivePool("writer", address, pool);
                return write(1);
            });
    }

    private Future<Void> start(Vertx vertx, String id, List<String> membership) {
        Path state = directory.resolve(id);
        Path file = state.resolve("deployment.json");
        var members = new JsonObject();
        membership.forEach(member -> members.put(member, new JsonObject().put("host", member).put("port", 5432)));
        if (WRITER.equals(id)) {
            for (String peer : membership) {
                if (peer.equals(id)) continue;
                members.getJsonObject(peer).put("status", new JsonObject().put("host", HOST)
                    .put("port", readPort(peer))
                    .put("tokenFile", directory.resolve(peer).resolve("read-token").toString())
                    .put("trustFile", directory.resolve("server.pem").toString()));
            }
        }
        readTokens.put(id, UUID.randomUUID().toString());
        var deployment = new JsonObject().put("clusterId", "routed").put("incarnation", incarnation)
            .put("nodeId", id).put("members", members).put("dataDirectory", NODES.dataDirectory())
            .put("stateDirectory", state.toString()).put("passfile", NODES.passfile(id))
            .put("consul", proxies.containsKey(id) ? "http://" + HOST + ":" + proxies.get(id).actualPort()
                : consulEndpoint(sharedAgent ? WRITER : id))
            .put("consulNode", agentName(id)).put("consulTokenFile", directory.resolve("token").toString())
            .put("watchdog", "off").put("host", HOST).put("readPort", 0).put("editPort", 0)
            .put("readTokenFile", state.resolve("read-token").toString())
            .put("keyStore", directory.resolve("server.p12").toString())
            .put("keyPasswordFile", directory.resolve("password").toString())
            .put("operatorTrust", directory.resolve("operator.pem").toString())
            .put("timing", new PgClusterSettings(leaseTtl, Duration.ofMillis(500),
                Duration.ofSeconds(3), Duration.ofSeconds(8)).toJson());
        if (automatic) {
            deployment.put("mode", "automatic");
            if (!proxies.containsKey(THIRD)) members.getJsonObject(THIRD).put("noFailover", true);
        }
        var request = new PgBootstrapRequest("routed", incarnation, membership, WRITER,
            UUID.randomUUID().toString(), membership.stream().filter(member -> !WRITER.equals(member)).toList());
        return vertx.fileSystem().mkdirs(state.toString())
            .compose(ignored -> vertx.fileSystem().writeFile(state.resolve("read-token").toString(),
                Buffer.buffer(readTokens.get(id))))
            .compose(ignored -> vertx.fileSystem().writeFile(file.toString(), deployment.toBuffer()))
            .compose(ignored -> id.equals(WRITER) ? vertx.fileSystem()
                .writeFile(state.resolve("bootstrap-request.json").toString(), request.toJson().toBuffer())
                : Future.succeededFuture())
            .compose(ignored -> {
                var prefix = NODES.node(id).prefix();
                if (child != null && child.nodeId().equals(id)) return child.start(file, prefix);
                return PgSupervisorMain.start(vertx, file, prefix).map(runtime -> {
                    nodes.put(id, runtime);
                    return null;
                });
            });
    }

    private int readPort(String id) {
        return nodes.containsKey(id) ? nodes.get(id).readPort() : child.readPort(id);
    }

    private int editPort(String id) {
        return nodes.containsKey(id) ? nodes.get(id).editPort() : child.editPort(id);
    }

    private Future<Void> refused(String id, String path, JsonObject body, int expected) {
        return client.post(editPort(id), HOST, path).timeout(5000).sendJsonObject(body).map(reply -> {
            assertEquals(expected, reply.statusCode(), id + path + " " + reply.bodyAsString());
            return null;
        });
    }

    private Future<JsonObject> current(String id) {
        return client.get(readPort(id), HOST, "/cluster").bearerTokenAuthentication(readTokens.get(id))
            .timeout(5000).send().map(reply -> {
                assertEquals(200, reply.statusCode(), reply.bodyAsString());
                return reply.bodyAsJsonObject().getJsonObject("control");
            });
    }

    private Future<JsonObject> command(String id, String path, JsonObject observed) {
        JsonObject body = new JsonObject().put("nodeId", id)
            .put("generation", observed == null ? 0L : observed.getLong("generation"))
            .put("revision", observed == null ? 0L : observed.getLong("revision"));
        if ("/rejoin".equals(path)) body.put("allowRebuild", true);
        return client.post(editPort(id), HOST, path).timeout(100000).sendJsonObject(body).map(reply -> {
            assertEquals(200, reply.statusCode(), id + path + " " + reply.bodyAsString());
            return reply.bodyAsJsonObject();
        });
    }

    private Future<Void> applyAndRestart(Vertx vertx) {
        var body = new JsonObject().put("kind", "parameters").put("revision", 0)
            .put("values", new JsonObject().put("work_mem", "8MB"));
        return client.patch(nodes.get(WRITER).editPort(), HOST, "/config").timeout(5000).sendJsonObject(body)
            .compose(reply -> {
                assertEquals(200, reply.statusCode(), reply.bodyAsString());
                long revision = reply.bodyAsJsonObject().getLong("revision");
                return current(WRITER).compose(record -> command(WRITER, "/apply", record)).map(applied -> {
                    assertTrue(applied.getBoolean("changed"));
                    assertEquals(revision, applied.getLong("revision"));
                    assertTrue(applied.getJsonArray("pendingRestart").isEmpty());
                    return null;
                });
            }).compose(ignored -> postmaster()).compose(before -> current(WRITER)
                .compose(record -> command(WRITER, "/restart", record)).compose(response -> {
                    assertTrue(response.getBoolean("scheduled"));
                    return waitForRoute(vertx, null);
                }).compose(ignored -> waitForRoute(vertx, WRITER))
                .compose(ignored -> postmaster()).map(after -> {
                    assertTrue(after > before);
                    return null;
                }));
    }

    private Future<Long> postmaster() {
        return manager.withConnection("writer", connection -> connection.query(
            "select current_setting('work_mem'), (extract(epoch from pg_postmaster_start_time()) * 1000000)::bigint,"
            + " (select count(*) from pg_stat_replication where state='streaming' and sync_state='quorum')")
            .execute()).map(rows -> {
                var row = rows.iterator().next();
                assertEquals("8MB", row.getString(0));
                assertEquals(2L, row.getLong(2), "Both required standbys must be streaming at admission");
                return row.getLong(1);
            });
    }

    private Future<Void> takeOverAndFollow(Vertx vertx, String target, String follower, JsonObject record) {
        assertFalse(record.getBoolean("owned"));
        var takeover = command(target, "/takeover", record);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        var followed = AsyncLoop.repeatWhile(() -> current(follower).compose(next -> {
            if (takeover.failed()) return Future.failedFuture(takeover.cause());
            JsonObject intent = next.getJsonObject("intent");
            if (next.getBoolean("owned") && target.equals(intent.getString("writerNodeId"))
                    && intent.containsKey("pendingDurabilityPolicy")) {
                return command(follower, "/follow", next).map(false);
            }
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(next.encode()));
            return vertx.timer(100).map(true);
        }));
        return Future.join(followed, takeover).mapEmpty();
    }

    private Future<Void> move(Vertx vertx, String former, String target, String follower, int number) {
        return current(former).compose(record -> command(former, "/switchover", record))
            .compose(ignored -> NODES.control(runner, former).status()).compose(state -> {
                assertEquals(PgProcessState.STOPPED, state);
                return current(target);
            }).compose(record -> takeOverAndFollow(vertx, target, follower, record))
            .compose(ignored -> current(target)).compose(serving -> {
                assertEquals("SERVING", serving.getJsonObject("intent").getString("phase"));
                return command(former, "/rejoin", serving).compose(ignored -> command(target, "/restore", serving));
            }).compose(ignored -> current(target)).compose(restored -> {
                var required = restored.getJsonObject("intent").getJsonObject("durabilityPolicy")
                    .getJsonArray("requiredStandbyNodeIds");
                assertEquals(2, required.size());
                assertTrue(required.contains(former));
                assertTrue(required.contains(follower));
                return waitForRoute(vertx, target);
            }).compose(ignored -> write(number));
    }

    private Future<Void> waitForRoute(Vertx vertx, String expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(!proxies.containsKey(WRITER) ? 25 : 60);
        return AsyncLoop.repeatWhile(() -> stats.get(PROXY.getMappedPort(8404), PROXY.getHost(), "/stats;csv")
            .timeout(3000).send().compose(reply -> {
                assertEquals(200, reply.statusCode());
                var up = reply.bodyAsString().lines().filter(line -> line.startsWith("writer,pg-node-"))
                    .map(line -> line.split(",")).filter(fields -> "UP".equals(fields[17]))
                    .map(fields -> fields[1]).toList();
                assertTrue(up.size() <= 1, up.toString());
                if (expected == null ? up.isEmpty() : up.equals(List.of(expected))) return Future.succeededFuture(false);
                if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError("Up nodes " + up));
                return vertx.timer(100).map(true);
            }));
    }

    private Future<Void> write(int number) {
        return manager.withTransaction("writer", connection -> connection
                .preparedQuery("insert into routed_probe.writes values ($1)").execute(Tuple.of(number)))
            .compose(ignored -> manager.withConnection("writer", connection ->
                connection.query("select count(*) from routed_probe.writes").execute()))
            .map(rows -> {
                assertEquals((long) number, rows.iterator().next().getLong(0));
                return null;
            });
    }
}
