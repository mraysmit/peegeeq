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
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpRequest;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import java.net.SocketException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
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
    private PgSidecarProcess sidecar;
    private volatile Promise<String> renewalDuringOutage;
    private Duration leaseTtl = Duration.ofSeconds(60);
    private final Map<String, HttpServer> proxies = new HashMap<>();
    private final Map<String, HeldAnswerCommandRunner> held = new HashMap<>();
    private final Promise<Long> competingRevision = Promise.promise();
    private final Promise<Void> acquired = Promise.promise();
    private final Promise<Void> rejected = Promise.promise();
    private volatile String disconnected;
    private boolean rejectUnlock;
    private volatile int updatesUntilFailure;
    private boolean loseReply;
    private boolean loseStandby;
    private boolean crashChild;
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
                () -> sidecar == null ? Future.succeededFuture() : sidecar.close(),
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

    /** S19. Only the checked listener depends on the sidecar. The protocol listener observes the same writer. */
    @Test void writerSidecarDeathWithdrawsOnlyItsRoute(Vertx vertx, VertxTestContext context) {
        automatic = true;
        leaseTtl = Duration.ofSeconds(15);
        proxy(vertx, context, WRITER).compose(ignored -> provision(vertx, MEMBERS))
            .compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> NODES.node(WRITER).sql(runner, "create role haproxy_check login"))
            .compose(created -> {
                assertEquals(0, created.exitCode(), created.output());
                sidecar = new PgSidecarProcess(vertx, NODES.node(WRITER), stats, directory.resolve("sidecar.log"));
                return sidecar.start();
            }).compose(ignored -> {
                registerPool("checked", sidecar.proxy());
                return writeThrough("checked", 2);
            }).compose(ignored -> current(SECOND)).compose(original -> {
                assertTrue(original.getBoolean("owned"));
                assertEquals(1L, original.getLong("generation"));
                assertEquals(WRITER, original.getJsonObject("intent").getString("writerNodeId"));
                assertEquals("SERVING", original.getJsonObject("intent").getString("phase"));
                return writerStartedAt().compose(before -> sidecar.crash()
                    .compose(ignored -> sidecar.awaitRoute(false))
                    .compose(ignored -> verifyWriterRenewal(original))
                    .compose(ignored -> verifyTransactionRefused("checked"))
                    .compose(ignored -> write(3))
                    .compose(ignored -> verifyStandby(SECOND))
                    .compose(ignored -> verifyStandby(THIRD))
                    .compose(ignored -> current(THIRD)).compose(during -> {
                        assertEquals(original, during);
                        return sidecar.restart();
                    }).compose(ignored -> writeThrough("checked", 4))
                    .compose(ignored -> writerStartedAt()).compose(after -> {
                        assertEquals(before, after);
                        return current(SECOND);
                    }).map(after -> {
                        assertEquals(original, after);
                        return null;
                    }));
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> verifyWriterRenewal(JsonObject original) {
        renewalDuringOutage = Promise.promise();
        String lock = consulEndpoint(SECOND) + "/v1/kv/peegeeq/pg/routed/" + incarnation + "/primary-lock?consistent";
        return renewalDuringOutage.future().timeout(leaseTtl.toMillis(), TimeUnit.MILLISECONDS)
            .compose(session -> stats.getAbs(lock).timeout(5000).send().map(reply -> {
                assertEquals(200, reply.statusCode());
                var record = reply.bodyAsJsonArray().getJsonObject(0);
                assertNotNull(session);
                assertEquals(session, record.getString("Session"));
                assertEquals(original.getLong("revision"), record.getLong("ModifyIndex"));
                return null;
            }));
    }

    /** S57. PostgreSQL cannot answer a health check while frozen. The supervisor can still renew. */
    @Test void frozenDatabaseLosesItsRouteButKeepsItsLease(Vertx vertx, VertxTestContext context) {
        automatic = true;
        leaseTtl = Duration.ofSeconds(15);
        var database = NODES.node(WRITER).container();
        proxy(vertx, context, WRITER).compose(ignored -> provision(vertx, MEMBERS))
            .compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> current(SECOND)).compose(original -> writerStartedAt().compose(before ->
                pauseContainer(vertx, database)
                    .compose(ignored -> waitForRoute(vertx, null))
                    .compose(ignored -> verifyWriterRenewal(original))
                    .compose(ignored -> current(THIRD)).compose(during -> {
                        assertEquals(original, during);
                        return routes();
                    }).map(up -> {
                        assertTrue(up.isEmpty(), up.toString());
                        return null;
                    }).transform(TestCleanup.cleanup(() -> resumeContainer(vertx, database)))
                    .compose(ignored -> waitForRoute(vertx, WRITER))
                    .compose(ignored -> write(2)).compose(ignored -> writerStartedAt()).compose(after -> {
                        assertEquals(before, after);
                        return current(SECOND);
                    }).map(after -> {
                        assertEquals(original, after);
                        return null;
                    })))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /** S58. Both writer processes are lost. No supervisor can ask the former node to stop or release. */
    @Test void unreachableWriterIsReplacedBeforeItsHostReturns(Vertx vertx, VertxTestContext context) {
        automatic = true;
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, WRITER);
        var database = NODES.node(WRITER).container();
        provision(vertx, MEMBERS).compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> current(SECOND)).compose(original -> {
                assertTrue(original.getBoolean("owned"));
                assertEquals(1L, original.getLong("generation"));
                Promise<Void> inserted = Promise.promise();
                Promise<Void> finish = Promise.promise();
                var transaction = manager.withTransaction("writer", connection -> connection
                    .query("insert into routed_probe.writes values (99)").execute().compose(rows -> {
                        assertEquals(1, rows.rowCount());
                        inserted.complete();
                        return finish.future();
                    })).onFailure(inserted::tryFail);
                return inserted.future().timeout(10, TimeUnit.SECONDS)
                    .compose(ignored -> child.crash())
                    .compose(ignored -> NODES.node(WRITER).forceStop(runner, NODES.dataDirectory()))
                    .compose(ignored -> NODES.control(runner, WRITER).status()).compose(status -> {
                        assertEquals(PgProcessState.STOPPED, status);
                        return pauseContainer(vertx, database);
                    }).compose(ignored -> waitForRoute(vertx, null))
                    .compose(ignored -> current(THIRD)).compose(during -> {
                        assertEquals(original, during, "The supervisor must not have released the lease");
                        return verifyTransactionRefused();
                    }).compose(ignored -> awaitSuccessor(vertx, original.getJsonObject("intent")))
                    .compose(ignored -> waitForRoute(vertx, SECOND))
                    .compose(ignored -> verifyServing(SECOND))
                    .compose(ignored -> verifyStandby(THIRD))
                    .compose(ignored -> verifyReplacement(2))
                    .compose(ignored -> {
                        finish.complete();
                        return transaction.transform(attempt -> {
                            assertInstanceOf(Exception.class, attempt.cause(), "The old transaction was acknowledged");
                            return Future.<Void>succeededFuture();
                        });
                    })
                    .transform(TestCleanup.cleanup(() -> {
                        finish.tryFail("Interrupted during writer loss");
                        return Future.succeededFuture();
                    }))
                    .transform(TestCleanup.cleanup(() -> resumeContainer(vertx, database)));
            }).compose(ignored -> startSupervisor(vertx, WRITER))
            .compose(ignored -> verifyClosed(WRITER))
            .compose(ignored -> current(SECOND)).compose(serving ->
                refused(WRITER, "/standby", request(WRITER, "/standby", serving), 409)
                    .compose(ignored -> verifyClosed(WRITER))
                    .compose(ignored -> command(WRITER, "/rejoin", serving))
                    .compose(ignored -> command(SECOND, "/restore", serving)))
            .compose(ignored -> verifyStandby(WRITER, "CLOSED"))
            .compose(ignored -> waitForRoute(vertx, SECOND))
            .compose(ignored -> write(3))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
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
    @ValueSource(strings = {"before:pg_ctl stop", "after:pg_ctl stop"})
    void interruptedRevocationKeepsTheStopPending(String point, Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, WRITER, point);
        provision(vertx, MEMBERS).compose(ignored -> current(SECOND)).compose(record -> {
            assertTrue(record.getBoolean("owned"));
            return lostReply(vertx, "/switchover", record).compose(ignored -> current(SECOND)).compose(after -> {
                    assertEquals(record, after);
                    return checkStopEvidence(vertx, record);
                }).compose(ignored -> awaitUnowned(vertx, record.getJsonObject("intent")));
        }).compose(released -> {
            if (point.startsWith("before:")) return verifyUnprotected(vertx, released);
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
        return stopAfterRefusedStart(vertx, WRITER).compose(ignored -> reopenStopped(vertx, released));
    }

    /** A new supervisor refuses the PostgreSQL that an ended one left running. The operator then stops it. */
    private Future<Void> stopAfterRefusedStart(Vertx vertx, String id) {
        return startSupervisor(vertx, id).transform(attempt -> {
            assertTrue(attempt.failed(), "Supervisor accepted a running PostgreSQL");
            assertInstanceOf(IllegalStateException.class, attempt.cause());
            assertEquals("PostgreSQL is already running", attempt.cause().getMessage());
            return NODES.control(runner, id).stop(Duration.ofSeconds(8));
        });
    }

    private Future<Void> startSupervisor(Vertx vertx, String id) {
        var file = directory.resolve(id).resolve("deployment.json");
        return PgSupervisorMain.start(vertx, file, NODES.node(id).prefix()).map(runtime -> {
            nodes.put(id, runtime);
            return null;
        });
    }

    private Future<Void> reopenStopped(Vertx vertx, JsonObject released) {
        return waitForRoute(vertx, null).compose(ignored -> startSupervisor(vertx, WRITER))
            .compose(ignored -> verifyClosed(WRITER)).compose(ignored -> refused(WRITER, "/bootstrap", new JsonObject().put("nodeId", WRITER)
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

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgMemberPositionException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-3",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgMemberPositionException.class)
    // One failed renewal, then one failure per standby every 3.5 seconds: a 3 second timeout and the 0.5 second loop.
    // The lease of 15 seconds and the 30 second limit for the quorum to return allow 14 of them on each standby.
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgPrimaryElector",
        message = "Coordinator operation failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class, minOccurrences = 3, maxOccurrences = 29)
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
    void standbyTakesOverWithoutOperatorCommandsAfterTheMajorityReturns(Vertx vertx, VertxTestContext context) {
        automatic = true;
        sharedAgent = true;
        leaseTtl = Duration.ofSeconds(15);
        // Only a standby that publishes its position runs a query with this condition.
        for (String id : STANDBYS) {
            held.put(id, new HeldAnswerCommandRunner(new LocalCommandRunner(vertx), "flushed_lsn is not null"));
        }
        provision(vertx, MEMBERS).compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> current(WRITER)).compose(original -> {
                assertTrue(original.getBoolean("owned"));
                assertEquals(1L, original.getLong("generation"));
                assertEquals(WRITER, original.getJsonObject("intent").getString("writerNodeId"));
                // Both standbys have read an owned record and have not published yet when the majority is lost.
                return Future.all(held.get(SECOND).hold(), held.get(THIRD).hold()).timeout(10, TimeUnit.SECONDS)
                    .compose(ignored -> pauseServer(vertx, SECOND)).compose(ignored -> pauseServer(vertx, THIRD))
                    .compose(ignored -> {
                        long expiry = System.nanoTime() + leaseTtl.toNanos();
                        return releasePositions().compose(released -> awaitStopped(vertx, WRITER, 10))
                            .compose(stopped -> verifyClosed(WRITER))
                            .compose(closed -> waitForRoute(vertx, null))
                            .compose(closed -> verifyTransactionRefused())
                            .compose(refused -> unavailableControl())
                            .compose(unknown -> verifyExclusionUntil(vertx, expiry));
                    })
                    .transform(TestCleanup.cleanup(this::releasePositions,
                        () -> resumeServer(vertx, THIRD), () -> resumeServer(vertx, SECOND)))
                    .compose(ignored -> awaitQuorum(vertx))
                    .compose(ignored -> awaitSuccessor(vertx, original.getJsonObject("intent")));
            }).compose(ignored -> waitForRoute(vertx, SECOND))
            .compose(ignored -> verifyReplacement(2)).compose(ignored -> verifyServing(SECOND))
            .compose(ignored -> verifyStandby(THIRD)).compose(ignored -> verifyClosed(WRITER))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> releasePositions() {
        held.values().forEach(HeldAnswerCommandRunner::release);
        return Future.succeededFuture();
    }

    /** Every local estimate of the lease ends at the expiry. Elapsed time alone must not admit a writer. */
    private Future<Void> verifyExclusionUntil(Vertx vertx, long expiry) {
        return AsyncLoop.repeatWhile(() -> routes().compose(up -> {
            assertEquals(List.of(), up);
            return verifyStandby(SECOND);
        }).compose(ignored -> verifyStandby(THIRD)).compose(ignored -> System.nanoTime() >= expiry
            ? Future.succeededFuture(false) : vertx.timer(250).map(true)));
    }

    /**
     * Waits for the next serving generation. The unowned revision before it can fall between two reads, so it is
     * not required. The route is read before the record: a routed writer has already published the record that is
     * read next.
     */
    private Future<Void> awaitSuccessor(Vertx vertx, JsonObject intent) {
        return awaitSuccessor(vertx, intent, 1L, SECOND);
    }

    private Future<Void> awaitSuccessor(Vertx vertx, JsonObject intent, long generation, String target) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        return AsyncLoop.repeatWhile(() -> routes().compose(up -> current(THIRD).compose(record -> {
            var observed = record.getJsonObject("intent");
            boolean serving = false;
            if (record.getLong("generation") == generation) {
                assertEquals(intent, observed);
            } else {
                assertEquals(generation + 1, record.getLong("generation"));
                assertTrue(record.getBoolean("owned"));
                assertEquals(target, observed.getString("writerNodeId"));
                serving = "SERVING".equals(observed.getString("phase"));
            }
            assertTrue(up.isEmpty() || serving && up.equals(List.of(target)), up + " " + record.encode());
            if (serving) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(record.encode()));
            return vertx.timer(250).map(true);
        })));
    }

    private Future<Void> verifyServing(String id) {
        return supervisorRead(id, "/node")
            .timeout(5000).send().map(reply -> {
                assertEquals(200, reply.statusCode(), reply.bodyAsString());
                var node = reply.bodyAsJsonObject();
                assertEquals("running", node.getString("state"));
                assertEquals("primary", node.getString("postgresRole"));
                var grant = node.getJsonObject("grant");
                assertEquals("OPEN", grant.getString("state"));
                assertEquals("AUTOMATIC", grant.getString("mode"));
                assertEquals(2L, grant.getLong("generation"));
                return null;
            });
    }

    private Future<Void> unavailableControl() {
        return supervisorRead(WRITER, "/cluster")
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
        return verifyStandby(id, null);
    }

    /** A running standby. A former writer keeps its closed grant; a node that never served has none. */
    private Future<Void> verifyStandby(String id, String grantState) {
        return supervisorRead(id, "/node")
            .timeout(5000).send().map(reply -> {
                assertEquals(200, reply.statusCode(), reply.bodyAsString());
                var node = reply.bodyAsJsonObject();
                assertEquals("running", node.getString("state"));
                assertEquals("standby", node.getString("postgresRole"));
                var grant = node.getJsonObject("grant");
                assertEquals(grantState, grant == null ? null : grant.getString("state"));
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
        return pauseContainer(vertx, SERVERS.get(id));
    }

    private Future<Void> pauseContainer(Vertx vertx, GenericContainer<?> server) {
        return vertx.executeBlocking(() -> {
            var docker = server.getDockerClient();
            String container = server.getContainerId();
            docker.pauseContainerCmd(container).exec();
            assertTrue(docker.inspectContainerCmd(container).exec().getState().getPaused());
            return null;
        });
    }

    private Future<Void> resumeServer(Vertx vertx, String id) {
        return resumeContainer(vertx, SERVERS.get(id));
    }

    private Future<Void> resumeContainer(Vertx vertx, GenericContainer<?> server) {
        return vertx.executeBlocking(() -> {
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
                disconnected = WRITER;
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

    /** Both takeovers and the remaining standby's follow are automatic. Rejoin and restore are operator commands. */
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
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Demoting local PostgreSQL on node pg-node-2: Lease renewal failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgRenewalLoop",
        message = "Renewal loop ended on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor ended on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void acknowledgedWritesSurviveTwoAutomaticTakeovers(Vertx vertx, VertxTestContext context) {
        automatic = true;
        leaseTtl = Duration.ofSeconds(15);
        proxy(vertx, context, WRITER).compose(ignored -> proxy(vertx, context, SECOND))
            .compose(ignored -> provision(vertx, MEMBERS))
            .compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> commitUnderPolicy(vertx, WRITER, 1, new PgDurabilityPolicy(1, List.of(SECOND, THIRD)), 2))
            .compose(ignored -> loseWriter(vertx, WRITER, SECOND, 1))
            .compose(ignored -> commitUnderPolicy(vertx, SECOND, 2, new PgDurabilityPolicy(2, List.of(THIRD)), 3))
            .compose(ignored -> restoreCoverage(WRITER, SECOND))
            .compose(ignored -> commitUnderPolicy(vertx, SECOND, 2, new PgDurabilityPolicy(3, List.of(WRITER, THIRD)), 4))
            .compose(ignored -> loseWriter(vertx, SECOND, WRITER, 2))
            .compose(ignored -> commitUnderPolicy(vertx, WRITER, 3, new PgDurabilityPolicy(4, List.of(THIRD)), 5))
            .compose(ignored -> restoreCoverage(SECOND, WRITER))
            .compose(ignored -> commitUnderPolicy(vertx, WRITER, 3, new PgDurabilityPolicy(5, List.of(SECOND, THIRD)), 6))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> loseWriter(Vertx vertx, String former, String target, long generation) {
        return current(THIRD).compose(original -> {
            assertTrue(original.getBoolean("owned"));
            assertEquals(generation, original.getLong("generation"));
            assertEquals(former, original.getJsonObject("intent").getString("writerNodeId"));
            disconnected = former;
            return awaitStopped(vertx, former, 10).compose(ignored -> {
                disconnected = null;
                return verifyClosed(former);
            }).compose(ignored -> waitForRoute(vertx, null))
                .compose(ignored -> current(THIRD)).compose(during -> {
                    assertEquals(original, during, "The writer must stop before lease expiry");
                    return verifyTransactionRefused();
                }).compose(ignored -> awaitSuccessor(vertx, original.getJsonObject("intent"), generation, target))
                .compose(ignored -> verifyClosed(former))
                .compose(ignored -> verifyStandby(THIRD));
        });
    }

    private Future<Void> restoreCoverage(String former, String writer) {
        return current(THIRD).compose(serving -> {
            assertEquals(former, serving.getJsonObject("intent").getString("previousWriterNodeId"));
            return command(former, "/rejoin", serving).compose(ignored -> command(writer, "/restore", serving));
        }).compose(ignored -> verifyStandby(former, "CLOSED"));
    }

    private Future<Void> commitUnderPolicy(Vertx vertx, String writer, long generation, PgDurabilityPolicy policy,
                                           int number) {
        var control = new PgSqlDurabilityControl(vertx, runner, NODES.node(writer).prefix(),
            "pg_ctl", "psql", NODES.dataDirectory(), Duration.ofSeconds(5));
        return waitForRoute(vertx, writer).compose(ignored -> current(THIRD)).compose(record -> {
            assertTrue(record.getBoolean("owned"));
            assertEquals(generation, record.getLong("generation"));
            var intent = record.getJsonObject("intent");
            assertEquals("SERVING", intent.getString("phase"));
            assertEquals(writer, intent.getString("writerNodeId"));
            assertFalse(intent.containsKey("pendingDurabilityPolicy"));
            assertEquals(policy, PgDurabilityPolicy.fromJson(intent.getJsonObject("durabilityPolicy")));
            var grant = new PgWriterGrant(PgFailoverMode.AUTOMATIC, generation, intent.getString("operationId"),
                policy.revision(), writer, PgGrantState.OPEN);
            return supervisorRead(writer, "/node")
                .timeout(5000).send().map(reply -> {
                    assertEquals(200, reply.statusCode(), reply.bodyAsString());
                    var node = reply.bodyAsJsonObject();
                    assertEquals("OFF", node.getString("watchdogMode"));
                    assertEquals("running", node.getString("state"));
                    assertEquals("primary", node.getString("postgresRole"));
                    assertEquals(grant, PgWriterGrant.fromJson(node.getJsonObject("grant")));
                    return null;
                });
        }).compose(ignored -> manager.withTransaction("writer", connection -> connection
            .preparedQuery("insert into routed_probe.writes values ($1)").execute(Tuple.of(number))
            .compose(inserted -> connection.query("select pg_current_wal_insert_lsn()::text, "
                + "current_setting('synchronous_standby_names'), pg_is_in_recovery()").execute())
            .map(rows -> {
                var row = rows.iterator().next();
                assertEquals(policy.synchronousStandbyNames(), row.getString(1));
                assertFalse(row.getBoolean(2));
                return PgLsn.parse(row.getString(0));
            }))).compose(lsn -> control.peers().compose(peers -> {
                Future<Void> replayed = Future.succeededFuture();
                for (String id : policy.requiredStandbyNodeIds()) {
                    var named = peers.stream().filter(peer -> id.equals(peer.applicationName())).toList();
                    assertEquals(1, named.size(), peers.toString());
                    var peer = named.get(0);
                    assertEquals(id, peer.role());
                    assertEquals("streaming", peer.state());
                    assertEquals("quorum", peer.syncState());
                    assertTrue(peer.flushLsn().reached(lsn), peer + " before " + lsn);
                    replayed = replayed.compose(ignored -> awaitRows(vertx, id, number));
                }
                return replayed;
            })).compose(ignored -> verifyWrites("writer", number));
    }

    private Future<Void> awaitRows(Vertx vertx, String id, int number) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        String query = "select pg_is_in_recovery(), array_agg(id order by id) = array(select generate_series(1,"
            + number + ")) from routed_probe.writes";
        return AsyncLoop.repeatWhile(() -> NODES.node(id).sql(runner, query).compose(result -> {
            assertEquals(0, result.exitCode(), result.output());
            String row = result.output().strip();
            assertTrue(row.startsWith("t|"), id + " is not a standby: " + row);
            if ("t|t".equals(row)) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(id + " missing rows through " + number));
            return vertx.timer(100).map(true);
        }));
    }

    private Future<Void> verifyClosed(String id) {
        return supervisorRead(id, "/node")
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
            if (id.equals(disconnected)) {
                request.response().setStatusCode(503).end().onFailure(context::failNow);
                return;
            }
            request.body().compose(body -> {
                boolean interrupt = updatesUntilFailure > 0 && "/v1/txn".equals(request.path())
                    && "check-session".equals(new JsonArray(body).getJsonObject(0).getJsonObject("KV").getString("Verb"))
                    && --updatesUntilFailure == 0;
                if (interrupt && !loseReply && !loseStandby && !crashChild) {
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
                // Only a race test routes both standbys through a proxy.
                Long revision = proxies.containsKey(THIRD) ? acquisitionRevision(id, request.path(), body) : null;
                // Count only requests that began after HAProxy withdrew the sidecar route.
                var renewal = WRITER.equals(id) && request.path().startsWith("/v1/session/renew/")
                    ? renewalDuringOutage : null;
                return beforeAcquisition(id, revision).compose(ignored ->
                    stats.requestAbs(request.method(), consulEndpoint(id) + request.uri())
                        .putHeader("X-Consul-Token", tls.token).timeout(2000).sendBuffer(body)).compose(reply -> {
                    if (renewal != null && reply.statusCode() == 200) {
                        renewal.tryComplete(reply.bodyAsJsonArray().getJsonObject(0).getString("ID"));
                    }
                    if (interrupt) {
                        assertEquals(200, reply.statusCode());
                        // The transaction is committed. Its supervisor ends before it receives the answer.
                        if (crashChild) return child.crash();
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
        return AsyncLoop.repeatWhile(() -> supervisorRead(WRITER, "/cluster").timeout(5000).send().compose(reply -> {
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
            .compose(ignored -> verifyWriter(THIRD, "B"))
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
        message = "Takeover acquisition failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgSupervisorLoop",
        message = "Supervisor takeover failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLeaseProtocolException.class)
    void aPairWithoutAnotherStandbyCannotResumeWrites(Vertx vertx, VertxTestContext context) {
        provision(vertx, List.of(WRITER, SECOND)).compose(ignored -> current(WRITER))
            .compose(record -> command(WRITER, "/switchover", record))
            .compose(ignored -> awaitReceiverLoss(vertx))
            .compose(ignored -> current(SECOND)).compose(record -> refused(SECOND, "/takeover",
                new JsonObject().put("nodeId", SECOND).put("generation", record.getLong("generation"))
                    .put("revision", record.getLong("revision")), 409)
                // No standby could cover the new writer, so nothing changes: the standby keeps its data and its role.
                .compose(ignored -> current(SECOND)).map(after -> {
                    assertEquals(record, after);
                    return null;
                }))
            .compose(ignored -> NODES.node(SECOND).sql(runner, "select pg_is_in_recovery()")).compose(recovery -> {
                assertEquals("t", recovery.output().strip(), recovery.output());
                return waitForRoute(vertx, null);
            }).compose(ignored -> verifyTransactionRefused())
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /** Each step of a takeover, with the control record and the PostgreSQL role that an interruption there leaves. */
    private enum Interruption {
        BEFORE_PROMOTION("before:pg_ctl promote", 0, "WITHDRAWN", false, false, true),
        AFTER_PROMOTION("after:pg_ctl promote", 0, "WITHDRAWN", false, false, false),
        BEFORE_CHECKPOINT("before:-c checkpoint", 0, "WITHDRAWN", false, false, false),
        AFTER_CHECKPOINT("after:-c checkpoint", 0, "WITHDRAWN", false, false, false),
        BEFORE_INSTALLATION("before:alter system set synchronous_standby_names", 0, "WITHDRAWN", false, true, false),
        AFTER_INSTALLATION("after:alter system set synchronous_standby_names", 0, "WITHDRAWN", false, true, false),
        AFTER_CONFIRMATION("external", 2, "WITHDRAWN", true, false, false),
        AFTER_PUBLICATION("external", 3, "SERVING", true, false, false),
        BEFORE_ADMISSION("before:pg_hba.open.conf /", 0, "SERVING", true, false, false),
        AFTER_ADMISSION_FILE("after:pg_hba.open.conf /", 0, "SERVING", true, false, false);

        private final String point;
        private final int lostUpdate;
        private final String phase;
        private final boolean confirmed;
        private final boolean pending;
        private final boolean recovering;

        /** {@code lostUpdate} counts the updates of the control record; the supervisor ends when that one is written. */
        Interruption(String point, int lostUpdate, String phase, boolean confirmed, boolean pending, boolean recovering) {
            this.point = point;
            this.lostUpdate = lostUpdate;
            this.phase = phase;
            this.confirmed = confirmed;
            this.pending = pending;
            this.recovering = recovering;
        }
    }

    /**
     * The new writer's supervisor ends during its takeover. Its node still holds every acknowledged commit, and no other
     * node can finish the takeover, so the operator resumes it there: the same operation in a new generation.
     */
    @ParameterizedTest
    @EnumSource(Interruption.class)
    void anInterruptedTakeoverResumesOnItsOwnNode(Interruption fault, Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        updatesUntilFailure = fault.lostUpdate;
        crashChild = true;
        child = new PgSupervisorProcess(vertx, directory, SECOND, fault.point);
        (fault.lostUpdate == 0 ? Future.<Void>succeededFuture() : proxy(vertx, context, SECOND))
            .compose(ignored -> provision(vertx, MEMBERS)).compose(ignored -> current(WRITER))
            .compose(record -> command(WRITER, "/switchover", record)).compose(ignored -> current(THIRD))
            .compose(released -> interruptTakeover(vertx, released)).compose(record -> {
                assertEquals(0, updatesUntilFailure);
                assertTrue(record.getBoolean("owned"));
                assertEquals(2L, record.getLong("generation"));
                var intent = record.getJsonObject("intent");
                assertEquals(SECOND, intent.getString("writerNodeId"));
                assertEquals(WRITER, intent.getString("previousWriterNodeId"));
                assertEquals(fault.phase, intent.getString("phase"));
                assertEquals(fault.confirmed ? List.of(THIRD) : STANDBYS, required(intent, "durabilityPolicy"));
                assertEquals(fault.pending, intent.containsKey("pendingDurabilityPolicy"));
                return NODES.node(SECOND).sql(runner, "select pg_is_in_recovery()").compose(role -> {
                    assertEquals(fault.recovering ? "t" : "f", role.output().strip());
                    return checkInterruptedPromotion(vertx, intent, fault);
                }).compose(ignored -> waitForRoute(vertx, null))
                    .compose(ignored -> verifyTransactionRefused())
                    .compose(ignored -> stopAfterRefusedStart(vertx, SECOND))
                    .compose(ignored -> startSupervisor(vertx, SECOND))
                    .compose(ignored -> refused(SECOND, "/takeover", request(SECOND, "/takeover", record), 409))
                    .compose(ignored -> awaitUnowned(vertx, THIRD, 2L, intent))
                    .compose(lapsed -> waitForRoute(vertx, null).compose(ignored -> fault.confirmed
                        ? command(SECOND, "/takeover", lapsed).<Void>mapEmpty()
                        : takeOverAndFollow(vertx, SECOND, THIRD, lapsed)))
                    .compose(ignored -> verifyResumed(intent, fault.confirmed ? 3L : 2L))
                    .compose(ignored -> checkInterruptedPromotion(vertx, intent, fault))
                    .compose(ignored -> checkReceipt(vertx, intent, 3, PgFailoverMonitor.PROMOTE, PgActionResult.COMPLETED))
                    .compose(ignored -> checkReceipt(vertx, intent, 3, PgFailoverMonitor.CHECKPOINT_AFTER_PROMOTE,
                        PgActionResult.COMPLETED));
            }).compose(ignored -> waitForRoute(vertx, SECOND)).compose(ignored -> write(2))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /** A new generation must leave the interrupted generation's evidence unchanged. */
    private Future<Void> checkInterruptedPromotion(Vertx vertx, JsonObject intent, Interruption fault) {
        if (fault == Interruption.BEFORE_PROMOTION || fault == Interruption.AFTER_PROMOTION) {
            return checkReceipt(vertx, intent, 2, PgFailoverMonitor.PROMOTE, PgActionResult.PENDING);
        }
        var checkpoint = fault == Interruption.BEFORE_CHECKPOINT || fault == Interruption.AFTER_CHECKPOINT
            ? PgActionResult.PENDING : PgActionResult.COMPLETED;
        return checkReceipt(vertx, intent, 2, PgFailoverMonitor.PROMOTE, PgActionResult.COMPLETED)
            .compose(ignored -> checkReceipt(vertx, intent, 2, PgFailoverMonitor.CHECKPOINT_AFTER_PROMOTE, checkpoint));
    }

    private Future<Void> checkReceipt(Vertx vertx, JsonObject intent, long generation, String action,
                                      PgActionResult expected) {
        String operation = intent.getString("operationId");
        var file = directory.resolve(SECOND).resolve("receipts")
            .resolve(generation + "+" + operation + "+" + action + "+" + SECOND + ".json");
        return vertx.fileSystem().readFile(file.toString()).map(buffer -> {
            assertEquals(new PgActionReceipt(generation, operation, action, SECOND, new JsonObject(), expected,
                new JsonObject()), PgActionReceipt.fromJson(buffer.toJsonObject()));
            return null;
        });
    }

    /** The takeover of {@code intent} was finished in generation 3 under the same operation. */
    private Future<Void> verifyResumed(JsonObject intent, long policyRevision) {
        return current(THIRD).map(serving -> {
            assertEquals(3L, serving.getLong("generation"));
            assertTrue(serving.getBoolean("owned"));
            var resumed = serving.getJsonObject("intent");
            assertEquals("SERVING", resumed.getString("phase"));
            assertEquals(SECOND, resumed.getString("writerNodeId"));
            assertEquals(WRITER, resumed.getString("previousWriterNodeId"));
            assertEquals(intent.getString("operationId"), resumed.getString("operationId"));
            assertEquals(List.of(THIRD), required(resumed, "durabilityPolicy"));
            assertEquals(policyRevision, resumed.getJsonObject("durabilityPolicy").getLong("revision"));
            return null;
        });
    }

    private static List<?> required(JsonObject intent, String policy) {
        return intent.getJsonObject(policy).getJsonArray("requiredStandbyNodeIds").getList();
    }

    /** Commands the takeover that is interrupted, and points the peer at the new writer as an operator does. */
    private Future<JsonObject> interruptTakeover(Vertx vertx, JsonObject released) {
        var attempt = lostReply(vertx, "/takeover", released);
        var followed = AsyncLoop.repeatWhile(() -> current(THIRD).compose(next -> {
            if (attempt.isComplete()) return Future.succeededFuture(false);
            var intent = next.getJsonObject("intent");
            if (SECOND.equals(intent.getString("writerNodeId")) && intent.containsKey("pendingDurabilityPolicy")) {
                return command(THIRD, "/follow", next).map(false);
            }
            return vertx.timer(100).map(true);
        }));
        return Future.join(followed, attempt).compose(ignored -> current(THIRD));
    }

    /** After the takeover only one covered standby remains, so no other node can replace a writer that lost its supervisor. */
    @Test void aWriterThatServedAloneWithOnePeerResumesOnItsOwnNode(Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, SECOND);
        provision(vertx, MEMBERS).compose(ignored -> current(WRITER))
            .compose(record -> command(WRITER, "/switchover", record)).compose(ignored -> current(THIRD))
            .compose(released -> takeOverAndFollow(vertx, SECOND, THIRD, released))
            .compose(ignored -> waitForRoute(vertx, SECOND)).compose(ignored -> write(2))
            .compose(ignored -> current(THIRD)).compose(serving -> child.crash()
                .compose(ignored -> awaitUnowned(vertx, THIRD, 2L, serving.getJsonObject("intent")))
                // Without a watchdog PostgreSQL still accepts writes. They must survive the resumed takeover.
                .compose(lapsed -> write(3).compose(ignored -> stopAfterRefusedStart(vertx, SECOND))
                    .compose(ignored -> waitForRoute(vertx, null))
                    .compose(ignored -> startSupervisor(vertx, SECOND))
                    .compose(ignored -> command(SECOND, "/takeover", lapsed)))
                .compose(ignored -> verifyResumed(serving.getJsonObject("intent"), 3L)))
            .compose(ignored -> waitForRoute(vertx, SECOND)).compose(ignored -> write(4))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /** Automatic supervision does not decide what an interrupted takeover left behind. The operator does. */
    @Test void anInterruptedAutomaticTakeoverWaitsForTheOperator(Vertx vertx, VertxTestContext context) {
        automatic = true;
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, SECOND, "after:pg_ctl promote");
        provision(vertx, MEMBERS).compose(ignored -> awaitPositions(vertx))
            .compose(ignored -> verifyWriter(WRITER, "A"))
            .compose(ignored -> current(WRITER))
            .compose(record -> command(WRITER, "/switchover", record))
            .compose(ignored -> child.verifyInterruption()).compose(ignored -> current(THIRD)).compose(record -> {
                assertEquals(2L, record.getLong("generation"));
                var intent = record.getJsonObject("intent");
                assertEquals("WITHDRAWN", intent.getString("phase"));
                return awaitUnowned(vertx, THIRD, 2L, intent)
                    .compose(lapsed -> stopAfterRefusedStart(vertx, SECOND)
                        .compose(ignored -> startSupervisor(vertx, SECOND))
                        .compose(ignored -> verifyUnchanged(vertx, lapsed, 5))
                        // A server that someone started outside the supervisor is not adopted.
                        .compose(ignored -> NODES.control(runner, SECOND).startInRecovery())
                        .compose(ignored -> refused(SECOND, "/takeover", request(SECOND, "/takeover", lapsed), 409))
                        .compose(ignored -> NODES.control(runner, SECOND).stop(Duration.ofSeconds(8)))
                        .compose(ignored -> verifyUnchanged(vertx, lapsed, 0))
                        .compose(ignored -> supervisorRead(SECOND, "/writer").timeout(5000).send())
                        .map(reply -> {
                            assertEquals(503, reply.statusCode());
                            assertFalse(reply.bodyAsJsonObject().containsKey("nodeId"));
                            return null;
                        })
                        .compose(ignored -> command(SECOND, "/takeover", lapsed)))
                    .compose(ignored -> verifyResumed(intent, 2L));
            }).compose(ignored -> waitForRoute(vertx, SECOND)).compose(ignored -> write(2))
            .compose(ignored -> verifyStandby(THIRD))
            .compose(ignored -> verifyWriter(SECOND, "A"))
            .compose(ignored -> restoreCoverage(WRITER, SECOND))
            .compose(ignored -> commitUnderPolicy(vertx, SECOND, 3, new PgDurabilityPolicy(3, List.of(WRITER, THIRD)), 3))
            .compose(ignored -> verifyWriter(SECOND, "A"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> verifyWriter(String id, String profile) {
        return current(id).compose(record -> {
            assertTrue(record.getBoolean("owned"));
            var intent = record.getJsonObject("intent");
            assertEquals("SERVING", intent.getString("phase"));
            assertEquals(id, intent.getString("writerNodeId"));
            return supervisorRead(id, "/writer").timeout(5000).send().map(reply -> {
                assertEquals(200, reply.statusCode(), id + " profile " + profile + " " + reply.bodyAsString());
                var writer = reply.bodyAsJsonObject();
                assertEquals(profile, writer.getString("profile"));
                assertEquals("routed", writer.getString("clusterId"));
                assertEquals(incarnation, writer.getString("incarnation"));
                assertEquals(id, writer.getString("nodeId"));
                assertEquals(record.getLong("generation"), writer.getJsonObject("generation").getLong("generation"));
                assertEquals(intent.getString("operationId"), writer.getString("operationId"));
                assertEquals(intent.getJsonObject("durabilityPolicy").getLong("revision"), writer.getLong("policyRevision"));
                return null;
            });
        });
    }

    private Future<Void> verifyUnchanged(Vertx vertx, JsonObject record, int seconds) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        return AsyncLoop.repeatWhile(() -> routes().compose(up -> {
            assertEquals(List.of(), up);
            return current(THIRD);
        }).compose(observed -> {
            assertEquals(record, observed);
            return System.nanoTime() >= end ? Future.succeededFuture(false) : vertx.timer(250).map(true);
        }));
    }

    /**
     * The peer's supervisor ends before the peer follows the new writer. The takeover fails for lack of coverage. The
     * operator returns the peer as a standby and resumes the takeover.
     */
    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgFailoverMonitor",
        message = "Local supervision operation failed on node pg-node-2",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgDurabilityException.class)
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
    void aTakeoverWithoutItsPeerResumesWhenThePeerReturns(Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, THIRD, "before:alter system set primary_conninfo");
        provision(vertx, MEMBERS).compose(ignored -> current(WRITER))
            .compose(record -> command(WRITER, "/switchover", record)).compose(ignored -> current(SECOND))
            .compose(released -> {
                var takeover = client.post(editPort(SECOND), HOST, "/takeover").timeout(90000)
                    .sendJsonObject(request(SECOND, "/takeover", released));
                var lost = awaitPendingTakeover(vertx).compose(next -> lostReply(vertx, "/follow", next));
                return Future.join(lost, takeover).map(ignored -> takeover.result());
            }).compose(reply -> {
                assertEquals(503, reply.statusCode(), reply.bodyAsString());
                return NODES.control(runner, SECOND).status();
            }).compose(status -> {
                assertEquals(PgProcessState.STOPPED, status);
                return current(SECOND);
            }).compose(record -> {
                var intent = record.getJsonObject("intent");
                assertEquals("WITHDRAWN", intent.getString("phase"));
                assertEquals(STANDBYS, required(intent, "durabilityPolicy"));
                return stopAfterRefusedStart(vertx, THIRD).compose(ignored -> startSupervisor(vertx, THIRD))
                    .compose(ignored -> awaitUnowned(vertx, SECOND, 2L, intent))
                    // The former writer has to re-join, and the interrupted writer has to resume its takeover.
                    .compose(lapsed -> refused(WRITER, "/standby", request(WRITER, "/standby", lapsed), 409)
                        .compose(ignored -> refused(SECOND, "/standby", request(SECOND, "/standby", lapsed), 409))
                        .compose(ignored -> command(THIRD, "/standby", lapsed))
                        .compose(ignored -> verifyStandby(THIRD))
                        .compose(ignored -> refused(THIRD, "/standby", request(THIRD, "/standby", lapsed), 409))
                        .compose(ignored -> takeOverAndFollow(vertx, SECOND, THIRD, lapsed)))
                    .compose(ignored -> verifyResumed(intent, 2L));
            }).compose(ignored -> waitForRoute(vertx, SECOND)).compose(ignored -> write(2))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<JsonObject> awaitPendingTakeover(Vertx vertx) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        return AsyncLoop.repeatWhile(() -> current(SECOND).compose(next -> {
            var intent = next.getJsonObject("intent");
            if (SECOND.equals(intent.getString("writerNodeId")) && intent.containsKey("pendingDurabilityPolicy")) {
                return Future.succeededFuture(false);
            }
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(next.encode()));
            return vertx.timer(100).map(true);
        })).compose(ignored -> current(SECOND));
    }

    /** The peer follows, and its supervisor ends before the follow is confirmed. The writer serves; the peer returns. */
    @Test void aPeerWithoutASupervisorReturnsUnderTheServingWriter(Vertx vertx, VertxTestContext context) {
        child = new PgSupervisorProcess(vertx, directory, THIRD, "after:select r.status");
        provision(vertx, MEMBERS).compose(ignored -> current(WRITER))
            .compose(record -> command(WRITER, "/switchover", record)).compose(ignored -> current(SECOND))
            .compose(released -> {
                var takeover = command(SECOND, "/takeover", released);
                var lost = awaitPendingTakeover(vertx).compose(next -> lostReply(vertx, "/follow", next));
                return Future.join(lost, takeover);
            }).compose(ignored -> waitForRoute(vertx, SECOND)).compose(ignored -> write(2))
            .compose(ignored -> stopAfterRefusedStart(vertx, THIRD))
            .compose(ignored -> startSupervisor(vertx, THIRD))
            .compose(ignored -> current(SECOND)).compose(serving -> {
                assertEquals("SERVING", serving.getJsonObject("intent").getString("phase"));
                assertTrue(serving.getBoolean("owned"));
                return command(THIRD, "/standby", serving).compose(ignored -> write(3))
                    .compose(ignored -> verifyStandby(THIRD)).compose(ignored -> current(SECOND)).map(after -> {
                        assertEquals(serving, after);
                        return null;
                    });
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /** A node that ran writable outside its supervisor can hold other data, and a quarantined node waits for the operator. */
    @Test void aNodeWhoseDataCanDifferDoesNotReturnAsAStandby(Vertx vertx, VertxTestContext context) {
        provision(vertx, MEMBERS).compose(ignored -> current(WRITER)).compose(serving ->
            stopNode(THIRD).compose(ignored -> writeOutsideSupervision(THIRD, false))
                .compose(ignored -> refusedReturn(vertx, THIRD, serving))
                .compose(ignored -> stopNode(SECOND))
                .compose(ignored -> PgLocalStateStore.open(vertx, directory.resolve(SECOND), SECOND))
                .compose(store -> store.quarantine("operator reconciliation"))
                .compose(ignored -> refusedReturn(vertx, SECOND, serving)))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> refusedReturn(Vertx vertx, String id, JsonObject record) {
        return startSupervisor(vertx, id)
            .compose(ignored -> refused(id, "/standby", request(id, "/standby", record), 409))
            .compose(ignored -> NODES.control(runner, id).status()).map(status -> {
                assertEquals(PgProcessState.STOPPED, status);
                return null;
            });
    }

    private Future<Void> stopNode(String id) {
        return nodes.remove(id).close().compose(ignored -> NODES.control(runner, id).stop(Duration.ofSeconds(8)));
    }

    /** Every node was stopped. The standbys return, one of them takes over, and the former writer re-joins. */
    @Test void aStoppedClusterServesAgain(Vertx vertx, VertxTestContext context) {
        provision(vertx, MEMBERS).compose(ignored -> current(SECOND)).compose(serving ->
            stopNode(WRITER).compose(ignored -> stopNode(SECOND)).compose(ignored -> stopNode(THIRD))
                .compose(ignored -> startSupervisor(vertx, WRITER)).compose(ignored -> startSupervisor(vertx, SECOND))
                .compose(ignored -> startSupervisor(vertx, THIRD))
                .compose(ignored -> awaitUnowned(vertx, serving.getJsonObject("intent"))))
            .compose(released -> command(SECOND, "/standby", released)
                .compose(ignored -> command(THIRD, "/standby", released))
                .compose(ignored -> takeOverAndFollow(vertx, SECOND, THIRD, released)))
            .compose(ignored -> current(SECOND)).compose(serving -> command(WRITER, "/rejoin", serving)
                .compose(ignored -> command(SECOND, "/restore", serving)))
            .compose(ignored -> waitForRoute(vertx, SECOND)).compose(ignored -> write(2))
            .compose(ignored -> verifyStandby(WRITER, "CLOSED")).compose(ignored -> verifyStandby(THIRD))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /**
     * The former writer's supervisor ends during its re-join. The node stays quarantined, its data directory can never
     * start writable, the writer keeps serving, and a repeated re-join restores the node.
     */
    @ParameterizedTest
    @ValueSource(strings = {"before:pg_rewind", "after:pg_rewind", "before:pg_basebackup", "after:pg_basebackup"})
    void anInterruptedRejoinIsRepeated(String point, Vertx vertx, VertxTestContext context) {
        child = new PgSupervisorProcess(vertx, directory, WRITER, point);
        provision(vertx, MEMBERS).compose(ignored -> current(SECOND))
            .compose(record -> command(WRITER, "/switchover", record)).compose(ignored -> current(SECOND))
            .compose(released -> takeOverAndFollow(vertx, SECOND, THIRD, released))
            .compose(ignored -> writeOutsideSupervision(WRITER, point.endsWith("pg_basebackup")))
            .compose(ignored -> current(SECOND)).compose(serving -> lostReply(vertx, "/rejoin", serving)
                .compose(ignored -> vertx.fileSystem().readFile(
                    directory.resolve(WRITER).resolve("quarantine.json").toString()))
                .compose(quarantine -> {
                    assertEquals(PgFailoverMonitor.REJOIN_QUARANTINE, quarantine.toJsonObject().getString("reason"));
                    String data = NODES.dataDirectory();
                    return inNode(WRITER, "test ! -e " + data + " || test -e " + data + "/standby.signal");
                }).compose(ignored -> waitForRoute(vertx, SECOND)).compose(ignored -> write(2))
                .compose(ignored -> startSupervisor(vertx, WRITER))
                .compose(ignored -> command(WRITER, "/rejoin", serving))
                .compose(ignored -> command(SECOND, "/restore", serving)))
            .compose(ignored -> current(SECOND)).compose(restored -> {
                assertEquals(List.of(WRITER, THIRD), required(restored.getJsonObject("intent"), "durabilityPolicy"));
                return waitForRoute(vertx, SECOND);
            }).compose(ignored -> write(3)).compose(ignored -> verifyStandby(WRITER, "CLOSED"))
            .compose(ignored -> NODES.node(WRITER).sql(runner, "select to_regclass('diverged') is null"))
            .compose(diverged -> {
                assertEquals("t", diverged.output().strip(), "The node kept the table that only it had written");
                return inNode(WRITER, "! ls -d " + NODES.dataDirectory() + ".rejoin-*");
            })
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /**
     * The stopped node runs writable once and writes a table that no other node has. {@code withoutWal} then removes the
     * WAL that a rewind needs, so that a re-join has to rebuild the node.
     */
    private Future<Void> writeOutsideSupervision(String id, boolean withoutWal) {
        String data = NODES.dataDirectory();
        return inNode(id, "rm " + data + "/standby.signal && pg_ctl start -D " + data + " -w -l " + data + ".log"
            + " && PGOPTIONS=-csynchronous_commit=local psql -X -c 'create table diverged (id int)'"
            + " && touch " + data + "/standby.signal && pg_ctl stop -D " + data + " -w -m fast"
            + (withoutWal ? " && rm " + data + "/pg_wal/0*" : ""));
    }

    /** Only an interrupted re-join explains a missing data directory. Any other loss of it refuses the start. */
    @Test void aMissingDataDirectoryWithoutAnInterruptedRejoinRefusesTheStart(Vertx vertx, VertxTestContext context) {
        prepare(vertx, MEMBERS).compose(ignored -> stopNode(THIRD))
            .compose(ignored -> inNode(THIRD, "rm -rf " + NODES.dataDirectory()))
            .compose(ignored -> refusedStart(vertx, "pg_ctl status exit 4"))
            .compose(ignored -> PgLocalStateStore.open(vertx, directory.resolve(THIRD), THIRD))
            .compose(store -> store.quarantine("operator reconciliation"))
            .compose(ignored -> refusedStart(vertx, "pg_ctl status exit 4"))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> refusedStart(Vertx vertx, String reason) {
        return startSupervisor(vertx, THIRD).transform(attempt -> {
            assertTrue(attempt.failed(), "The supervisor started without a data directory");
            assertInstanceOf(PgProcessControlException.class, attempt.cause());
            assertTrue(attempt.cause().getMessage().startsWith(reason), attempt.cause().getMessage());
            return Future.<Void>succeededFuture();
        });
    }

    private Future<Void> inNode(String id, String script) {
        return NODES.node(id).exec(runner, "sh", "-c", script).map(result -> {
            assertEquals(0, result.exitCode(), id + " " + script + " " + result.output());
            return null;
        });
    }

    /**
     * The writer's supervisor ends while it restores synchronous coverage of both peers. The resumed writer serves with
     * the last confirmed policy, the restore is repeated, and a further failover works.
     */
    @ParameterizedTest
    @ValueSource(strings = {"before:ANY 2", "after:ANY 2"})
    void anInterruptedRestoreResumesWithTheConfirmedPolicy(String point, Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, SECOND, point);
        provision(vertx, MEMBERS).compose(ignored -> current(WRITER))
            .compose(record -> command(WRITER, "/switchover", record)).compose(ignored -> current(THIRD))
            .compose(released -> takeOverAndFollow(vertx, SECOND, THIRD, released))
            .compose(ignored -> current(THIRD)).compose(serving -> command(WRITER, "/rejoin", serving)
                .compose(ignored -> lostReply(vertx, "/restore", serving)))
            .compose(ignored -> current(THIRD)).compose(record -> {
                assertTrue(record.getBoolean("owned"));
                var intent = record.getJsonObject("intent");
                assertEquals("WITHDRAWN", intent.getString("phase"));
                assertEquals(List.of(THIRD), required(intent, "durabilityPolicy"));
                assertEquals(List.of(WRITER, THIRD), required(intent, "pendingDurabilityPolicy"));
                return waitForRoute(vertx, null).compose(ignored -> verifyTransactionRefused())
                    .compose(ignored -> stopAfterRefusedStart(vertx, SECOND))
                    .compose(ignored -> startSupervisor(vertx, SECOND))
                    .compose(ignored -> awaitUnowned(vertx, THIRD, 2L, intent))
                    .compose(lapsed -> command(SECOND, "/takeover", lapsed))
                    .compose(ignored -> verifyResumed(intent, 4L));
            }).compose(ignored -> waitForRoute(vertx, SECOND)).compose(ignored -> write(2))
            .compose(ignored -> current(THIRD)).compose(serving -> command(SECOND, "/restore", serving))
            .compose(ignored -> current(THIRD)).compose(restored -> {
                assertEquals(List.of(WRITER, THIRD), required(restored.getJsonObject("intent"), "durabilityPolicy"));
                return waitForRoute(vertx, SECOND);
            }).compose(ignored -> write(3)).compose(ignored -> move(vertx, SECOND, THIRD, WRITER, 4))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    /** The writer's supervisor ends between the stop and the start of a restart. A standby takes over as usual. */
    @Test void anInterruptedRestartIsReplacedByATakeover(Vertx vertx, VertxTestContext context) {
        leaseTtl = Duration.ofSeconds(15);
        child = new PgSupervisorProcess(vertx, directory, WRITER, "after:pg_ctl stop");
        String schedule = directory.resolve(WRITER).resolve("scheduled-restart.json").toString();
        provision(vertx, MEMBERS).compose(ignored -> current(SECOND))
            .compose(record -> command(WRITER, "/restart", record).compose(ignored -> child.verifyInterruption())
                .compose(ignored -> waitForRoute(vertx, null))
                .compose(ignored -> startSupervisor(vertx, WRITER)).compose(ignored -> verifyClosed(WRITER))
                .compose(ignored -> awaitUnowned(vertx, record.getJsonObject("intent"))))
            .compose(released -> takeOverAndFollow(vertx, SECOND, THIRD, released))
            .compose(ignored -> current(SECOND)).compose(serving -> command(WRITER, "/rejoin", serving)
                .compose(ignored -> command(SECOND, "/restore", serving)))
            .compose(ignored -> vertx.fileSystem().exists(schedule)).compose(left -> {
                assertTrue(left, "The interrupted restart left no schedule");
                return move(vertx, SECOND, WRITER, THIRD, 2);
            })
            // The old schedule must not restart the node when it serves again.
            .compose(ignored -> writerStartedAt()).compose(before -> awaitAbsent(vertx, schedule)
                .compose(ignored -> writerStartedAt()).map(after -> {
                    assertEquals(before, after);
                    return null;
                }))
            .compose(ignored -> write(3))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> awaitAbsent(Vertx vertx, String file) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        return AsyncLoop.repeatWhile(() -> vertx.fileSystem().exists(file).compose(exists -> {
            if (!exists) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(file + " still exists"));
            return vertx.timer(100).map(true);
        }));
    }

    private Future<Void> verifyTransactionRefused() {
        return verifyTransactionRefused("writer");
    }

    private Future<Void> verifyTransactionRefused(String service) {
        return manager.withTransaction(service, connection ->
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
        return awaitUnowned(vertx, SECOND, 1L, intent);
    }

    /** Waits for the expiry. The intent must stay as the last owner left it. */
    private Future<JsonObject> awaitUnowned(Vertx vertx, String reader, long generation, JsonObject intent) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        return AsyncLoop.repeatWhile(() -> current(reader).compose(record -> {
            assertEquals(generation, record.getLong("generation"));
            assertEquals(intent, record.getJsonObject("intent"));
            if (!record.getBoolean("owned")) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError(record.encode()));
            return vertx.timer(250).map(true);
        })).compose(ignored -> current(reader));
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
            }).compose(ignored -> {
                Future<Void> configured = Future.succeededFuture();
                for (String id : membership) {
                    String include = WRITER.equals(id) ? "include_if_exists \\047peegeeq-cluster.conf\\047\\n" : "";
                    configured = configured.compose(v -> inNode(id, "printf '" + include + "peegeeq.node_id = \\047"
                        + id + "\\047\\n' >> " + NODES.dataDirectory() + "/postgresql.conf"));
                }
                return configured;
            })
            .compose(ignored -> start(vertx, SECOND, membership))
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
                registerPool("writer", PROXY);
                return write(1);
            });
    }

    private void registerPool(String service, GenericContainer<?> proxy) {
        var pool = new PgPoolConfig.Builder().maxSize(2).shared(false)
            .connectionTimeout(Duration.ofSeconds(3)).idleTimeout(Duration.ofSeconds(2)).build();
        var address = new PgConnectionConfig.Builder().host(proxy.getHost()).port(proxy.getMappedPort(5400))
            .database("postgres").username("postgres").password("postgres").schema("routed_probe").build();
        manager.getOrCreateReactivePool(service, address, pool);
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
                PgCommandRunner commands = held.containsKey(id) ? held.get(id) : new LocalCommandRunner(vertx);
                return PgSupervisorMain.start(vertx, file, prefix, commands).map(runtime -> {
                    nodes.put(id, runtime);
                    return null;
                });
            });
    }

    private int readPort(String id) {
        return nodes.containsKey(id) ? nodes.get(id).readPort() : child.readPort(id);
    }

    /** A stopped child must not leave idle status connections in the test client's pool. */
    private HttpRequest<Buffer> supervisorRead(String id, String path) {
        var get = client.get(readPort(id), HOST, path).bearerTokenAuthentication(readTokens.get(id));
        if (child != null && id.equals(child.nodeId())) get.putHeader("Connection", "close");
        return get;
    }

    private int editPort(String id) {
        return nodes.containsKey(id) ? nodes.get(id).editPort() : child.editPort(id);
    }

    private Future<Void> refused(String id, String path, JsonObject body, int expected) {
        var post = client.post(editPort(id), HOST, path).timeout(5000);
        if (child != null && id.equals(child.nodeId())) post.putHeader("Connection", "close");
        return post.sendJsonObject(body).map(reply -> {
            assertEquals(expected, reply.statusCode(), id + path + " " + reply.bodyAsString());
            return null;
        });
    }

    private Future<JsonObject> current(String id) {
        return supervisorRead(id, "/cluster")
            .timeout(5000).send().map(reply -> {
                assertEquals(200, reply.statusCode(), reply.bodyAsString());
                return reply.bodyAsJsonObject().getJsonObject("control");
            });
    }

    private Future<JsonObject> command(String id, String path, JsonObject observed) {
        var post = client.post(editPort(id), HOST, path).timeout(100000);
        if (child != null && id.equals(child.nodeId())) post.putHeader("Connection", "close");
        return post.sendJsonObject(request(id, path, observed))
            .map(reply -> {
                assertEquals(200, reply.statusCode(), id + path + " " + reply.bodyAsString());
                return reply.bodyAsJsonObject();
            });
    }

    private static JsonObject request(String id, String path, JsonObject observed) {
        JsonObject body = new JsonObject().put("nodeId", id)
            .put("generation", observed == null ? 0L : observed.getLong("generation"))
            .put("revision", observed == null ? 0L : observed.getLong("revision"));
        return "/rejoin".equals(path) ? body.put("allowRebuild", true) : body;
    }

    /** Only this command loses its connection. Windows can report a reset separately from the failed request. */
    private Future<Void> lostReply(Vertx vertx, String path, JsonObject observed) {
        String id = child.nodeId();
        var disconnects = new ConcurrentLinkedQueue<Throwable>();
        var options = new HttpClientOptions().setSsl(true).setVerifyHost(true)
            .setTrustOptions(tls.trust("server")).setKeyCertOptions(tls.identity("operator"));
        var http = vertx.httpClientBuilder().with(options)
            .withConnectHandler(connection -> connection.exceptionHandler(disconnects::add)).build();
        return Future.<Void>succeededFuture().compose(ignored -> WebClient.wrap(http).post(editPort(id), HOST, path)
            .timeout(90000).sendJsonObject(request(id, path, observed)))
            .transform(reply -> {
                assertTrue(reply.failed(), id + path + " returned an HTTP response");
                assertInstanceOf(Exception.class, reply.cause());
                assertFalse(reply.cause() instanceof java.util.concurrent.TimeoutException);
                return child.verifyInterruption();
            }).transform(TestCleanup.cleanup(http::close)).map(ignored -> {
                for (Throwable error : disconnects) assertInstanceOf(SocketException.class, error);
                return null;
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
        return AsyncLoop.repeatWhile(() -> routes().compose(up -> {
            if (expected == null ? up.isEmpty() : up.equals(List.of(expected))) return Future.succeededFuture(false);
            if (System.nanoTime() >= deadline) return Future.failedFuture(new AssertionError("Up nodes " + up));
            return vertx.timer(100).map(true);
        }));
    }

    /** The nodes that HAProxy routes writes to. There is never more than one. */
    private Future<List<String>> routes() {
        return stats.get(PROXY.getMappedPort(8404), PROXY.getHost(), "/stats;csv").timeout(3000).send().map(reply -> {
            assertEquals(200, reply.statusCode());
            var up = reply.bodyAsString().lines().filter(line -> line.startsWith("writer,pg-node-"))
                .map(line -> line.split(",")).filter(fields -> "UP".equals(fields[17]))
                .map(fields -> fields[1]).toList();
            assertTrue(up.size() <= 1, up.toString());
            return up;
        });
    }

    private Future<Void> write(int number) {
        return writeThrough("writer", number);
    }

    private Future<Void> writeThrough(String service, int number) {
        return manager.withTransaction(service, connection -> connection
                .preparedQuery("insert into routed_probe.writes values ($1)").execute(Tuple.of(number)))
            .compose(ignored -> verifyWrites(service, number));
    }

    private Future<Void> verifyWrites(String service, int number) {
        return manager.withConnection(service, connection ->
                connection.query("select id from routed_probe.writes order by id").execute())
            .map(rows -> {
                assertEquals(number, rows.size());
                int expected = 1;
                for (var row : rows) assertEquals(expected++, row.getInteger(0));
                return null;
            });
    }
}
