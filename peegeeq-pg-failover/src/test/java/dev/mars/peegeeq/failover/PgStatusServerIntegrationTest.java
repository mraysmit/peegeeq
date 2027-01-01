package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.async.AsyncLoop;
import dev.mars.peegeeq.failover.consul.ConsulClusterConfiguration;
import dev.mars.peegeeq.failover.consul.ConsulLeaseCoordinator;
import dev.mars.peegeeq.failover.consul.ConsulMemberPositions;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.containers.TestContainerImages;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.containers.wait.strategy.Wait;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The supervisor's read-only status endpoints (plan §9.36) against a real PostgreSQL that only the test starts and
 * stops, a real node-local store, and a real Consul server. ST1: the server and {@code /node}. ST2: {@code /cluster}.
 */
@Tag(TestCategories.INTEGRATION)
@ExtendWith(VertxExtension.class)
@Isolated
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@io.vertx.junit5.Timeout(value = 120, timeUnit = TimeUnit.SECONDS)
class PgStatusServerIntegrationTest {
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(20);
    private static final PgSupervisedContainer POSTGRES = new PgSupervisedContainer();
    private static final String NODE = "pg-node-1";
    private static final List<String> MEMBERS = List.of(NODE, "pg-node-2", "pg-node-3");
    private static final String ADMIN_TOKEN = "00000000-0000-0000-0000-000000000001";
    private static final String CONSUL_NODE = "consul-1";
    private static final GenericContainer<?> CONSUL = new GenericContainer<>(TestContainerImages.CONSUL_IMAGE)
        .withExposedPorts(8500)
        .withEnv("CONSUL_LOCAL_CONFIG", new JsonObject().put("log_level", "warn")
            .put("acl", new JsonObject().put("enabled", true).put("default_policy", "deny")
                .put("tokens", new JsonObject().put("initial_management", ADMIN_TOKEN))).encode())
        .withCommand("agent", "-server", "-bootstrap-expect=1", "-node=" + CONSUL_NODE, "-client=0.0.0.0")
        .waitingFor(Wait.forHttp("/v1/status/leader").forPort(8500).withStartupTimeout(Duration.ofSeconds(60)));
    @TempDir Path stateDirectory;
    private Vertx vertx;
    private PgCommandRunner runner;
    private String dataDirectory;
    private String incarnation;
    /** This node's configuration; its request timeout, 2 s, is each status request's deadline. */
    private PgNodeConfig config;
    private PgProcessControl process;
    private PgLocalStateStore store;
    private PgLeaseCoordinator lease;
    private PgMemberPositions positions;
    private PgClusterConfiguration clusterConfiguration;
    private PgStatusServer server;
    private WebClient client;
    private PgOperatorServer remote;
    private WebClient reader;
    private WebClient operator;
    private WebClient stranger;
    private GenericContainer<?> prometheus;

    @BeforeAll static void startContainers() {
        POSTGRES.start();
        CONSUL.start();
    }

    @AfterAll static void stopContainers() {
        CONSUL.stop();
        POSTGRES.close();
    }

    @BeforeEach void setUp(Vertx vertx, VertxTestContext context) {
        this.vertx = vertx;
        runner = new LocalCommandRunner(vertx);
        client = WebClient.create(vertx);
        incarnation = "inc-" + UUID.randomUUID();
        config = nodeConfig(NODE);
        lease = new ConsulLeaseCoordinator(vertx, config, consul(), CONSUL_NODE, ADMIN_TOKEN);
        positions = new ConsulMemberPositions(vertx, config, consul(), CONSUL_NODE, ADMIN_TOKEN);
        clusterConfiguration = new ConsulClusterConfiguration(vertx, config, consul(), ADMIN_TOKEN);
        POSTGRES.newDataDirectory(runner).compose(created -> {
            dataDirectory = created;
            process = new PgCtlProcessControl(runner, POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, created,
                POSTGRES.logFile(created), COMMAND_TIMEOUT);
            return PgLocalStateStore.open(vertx, stateDirectory, NODE);
        }).onSuccess(opened -> {
            store = opened;
            context.completeNow();
        }).onFailure(context::failNow);
    }

    @AfterEach void tearDown(VertxTestContext context) {
        TestCleanup.run(
                () -> {
                    if (stranger != null) stranger.close();
                    if (operator != null) operator.close();
                    if (reader != null) reader.close();
                    return Future.succeededFuture();
                },
                () -> remote == null ? Future.succeededFuture() : remote.stop(),
                () -> prometheus == null ? Future.succeededFuture() : vertx.executeBlocking(() -> {
                    prometheus.stop();
                    return null;
                }),
                () -> server == null ? Future.succeededFuture() : server.stop(),
                () -> {
                    client.close();
                    return Future.succeededFuture();
                },
                () -> lease.close(),
                () -> positions.close(),
                () -> clusterConfiguration.close(),
                () -> POSTGRES.forceStop(runner, dataDirectory))
            .onSuccess(ignored -> {
                server = null;
                context.completeNow();
            })
            .onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- /node

    @Test void aStoppedNodeIsReportedStoppedWithItsIdentityTagsAndQuarantine(VertxTestContext context) {
        store.quarantine("a test quarantine").compose(ignored -> started(defaultServer()))
            .compose(ignored -> get("/node"))
            .onSuccess(response -> context.verify(() -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                assertEquals("no-store", response.getHeader("Cache-Control"));
                JsonObject node = response.bodyAsJsonObject();
                assertEquals("status-tests", node.getString("clusterId"));
                assertEquals(incarnation, node.getString("incarnation"));
                assertEquals(NODE, node.getString("nodeId"));
                assertEquals("stopped", node.getString("state"));
                assertFalse(node.containsKey("postgresRole"), "A stopped server has no role: " + node);
                assertEquals("OFF", node.getString("watchdogMode"));
                assertEquals(Boolean.TRUE, node.getJsonObject("tags").getBoolean("noFailover"));
                assertEquals("a test quarantine", node.getJsonObject("quarantine").getString("reason"));
                assertNull(node.getValue("grant"), "No grant was stored: " + node);
                assertNull(node.getValue("scheduledRestart"), "No restart was scheduled: " + node);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aRunningWriterIsReportedWithItsServerSettings(VertxTestContext context) {
        process.startPrimary().compose(ignored -> sql("select (extract(epoch from pg_postmaster_start_time()) "
                + "* 1000000)::bigint || '|' || current_setting('server_version_num')"))
            .compose(expected -> started(defaultServer()).compose(ignored -> get("/node")).map(response -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                JsonObject node = response.bodyAsJsonObject();
                String[] parts = expected.split("\\|");
                assertEquals("running", node.getString("state"));
                assertEquals("primary", node.getString("postgresRole"));
                assertEquals(Long.parseLong(parts[0]), node.getLong("postmasterStartMicros"));
                assertEquals(Integer.parseInt(parts[1]), node.getInteger("serverVersion"));
                assertEquals(new JsonArray(), node.getJsonArray("pendingRestart"));
                return null;
            })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void aStandbyIsReportedInItsStandbyRole(VertxTestContext context) {
        process.startInRecovery().compose(ignored -> started(defaultServer())).compose(ignored -> get("/node"))
            .onSuccess(response -> context.verify(() -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                assertEquals("standby", response.bodyAsJsonObject().getString("postgresRole"));
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aStoredGrantAndAScheduledRestartAreReported(VertxTestContext context) {
        String operation = UUID.randomUUID().toString();
        var restart = new PgScheduledRestart(NODE, new PgRestartRequest(UUID.randomUUID().toString(), true,
            Optional.empty(), OptionalInt.empty()), Instant.parse("2026-12-01T03:00:00Z"), 1_000_000L);
        store.prepare(PgFailoverMode.MANUAL, 7, operation, 3)
            .compose(ignored -> store.scheduleRestart(restart))
            .compose(ignored -> started(defaultServer())).compose(ignored -> get("/node"))
            .onSuccess(response -> context.verify(() -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                JsonObject node = response.bodyAsJsonObject();
                JsonObject grant = node.getJsonObject("grant");
                assertEquals("PREPARED", grant.getString("state"));
                assertEquals(7L, grant.getLong("generation"));
                assertEquals(operation, grant.getString("operationId"));
                assertEquals(3L, grant.getLong("policyRevision"));
                assertEquals("2026-12-01T03:00:00Z", node.getJsonObject("scheduledRestart").getString("due"));
                assertNull(node.getValue("quarantine"), "No quarantine was stored: " + node);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- /node: a source that fails

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgStatusServer",
        message = "Status request failed: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aProcessControlThatFailsAnswers503AndNamesTheSource(VertxTestContext context) {
        var broken = new PgCtlProcessControl(runner, POSTGRES.prefix(), "/nonexistent/pg_ctl", dataDirectory,
            POSTGRES.logFile(dataDirectory), COMMAND_TIMEOUT);
        started(server(broken, configuration(runner, "psql"), store)).compose(ignored -> get("/node"))
            .onSuccess(response -> context.verify(() -> {
                assertUnavailable(response, "process");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgStatusServer",
        message = "Status request failed: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aSettingsObservationThatFailsOnARunningServerAnswers503(VertxTestContext context) {
        // psql runs as echo: it exits 0 and its output is not a settings observation.
        process.startPrimary().compose(ignored -> started(server(process, configuration(runner, "echo"), store)))
            .compose(ignored -> get("/node"))
            .onSuccess(response -> context.verify(() -> {
                assertUnavailable(response, "settings");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgLocalStateStore",
        message = "Node-local storage failed",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS,
        throwableType = PgLocalStateException.class,
        minOccurrences = 3,
        maxOccurrences = 3)
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgStatusServer",
        message = "Status request failed: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aStoreThatCannotBeReadAnswers503AndNamesTheSource(VertxTestContext context) {
        // A directory where a record file belongs cannot be read as a file. Each of the three store reads must be named.
        vertx.fileSystem().mkdirs(stateDirectory.resolve("grant.json").toString())
            .compose(ignored -> vertx.fileSystem().mkdirs(stateDirectory.resolve("quarantine.json").toString()))
            .compose(ignored -> vertx.fileSystem().mkdirs(stateDirectory.resolve("scheduled-restart.json").toString()))
            .compose(ignored -> started(defaultServer())).compose(ignored -> get("/node"))
            .onSuccess(response -> context.verify(() -> {
                assertUnavailable(response, "grant");
                assertUnavailable(response, "quarantine");
                assertUnavailable(response, "scheduledRestart");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgStatusServer",
        message = "Status request failed: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aSourceThatNeverAnswersEndsTheRequestWithinItsDeadline(VertxTestContext context) {
        var hanging = new PgCtlProcessControl(new NeverAnsweringCommandRunner(runner, "status"), POSTGRES.prefix(),
            PgSupervisedContainer.PG_CTL, dataDirectory, POSTGRES.logFile(dataDirectory), COMMAND_TIMEOUT);
        long started = System.nanoTime();
        started(server(hanging, configuration(runner, "psql"), store)).compose(ignored -> get("/node"))
            .onSuccess(response -> context.verify(() -> {
                assertUnavailable(response, "deadline");
                assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10),
                    "The request outlived its 2-second deadline by far");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- server

    @Test void anUnknownPathIs404AndAnotherMethodIs405(VertxTestContext context) {
        started(defaultServer()).compose(ignored -> get("/nope")).compose(unknown -> {
            assertEquals(404, unknown.statusCode());
            return client.request(HttpMethod.POST, server.actualPort(), "127.0.0.1", "/node").timeout(5000).send();
        }).onSuccess(post -> context.verify(() -> {
            assertEquals(405, post.statusCode());
            assertEquals("GET", post.getHeader("Allow"));
            context.completeNow();
        })).onFailure(context::failNow);
    }

    @Test void aListenAddressThatIsNotLoopbackIsRefused() {
        for (String host : List.of("0.0.0.0", "192.168.1.10", "example.test", "")) {
            assertThrows(IllegalArgumentException.class, () -> complete().listen(host, 0).build(), host);
        }
    }

    @Test void aMissingSourceIsRefusedByName() {
        assertEquals("process", assertThrows(NullPointerException.class,
            () -> complete().process(null).build()).getMessage());
        assertEquals("lease", assertThrows(NullPointerException.class,
            () -> complete().lease(null).build()).getMessage());
        assertEquals("positions", assertThrows(NullPointerException.class,
            () -> complete().positions(null).build()).getMessage());
        assertEquals("clusterConfiguration", assertThrows(NullPointerException.class,
            () -> complete().clusterConfiguration(null).build()).getMessage());
    }

    // ---------------------------------------------------------------- /cluster

    @Test void aClusterWithNoRecordsReportsItsMembersAndAbsentRecords(VertxTestContext context) {
        started(defaultServer()).compose(ignored -> get("/cluster"))
            .onSuccess(response -> context.verify(() -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                assertEquals("no-store", response.getHeader("Cache-Control"));
                JsonObject cluster = response.bodyAsJsonObject();
                assertEquals("status-tests", cluster.getString("clusterId"));
                assertEquals(incarnation, cluster.getString("incarnation"));
                JsonArray members = cluster.getJsonArray("members");
                assertEquals(MEMBERS, members.stream().map(member -> ((JsonObject) member).getString("nodeId")).toList());
                assertEquals(Boolean.TRUE, members.getJsonObject(0).getJsonObject("tags").getBoolean("noFailover"));
                members.forEach(member -> assertNull(((JsonObject) member).getValue("position"),
                    "No member published a position: " + member));
                assertNull(cluster.getValue("control"), "No control record exists: " + cluster);
                assertNull(cluster.getValue("clusterSettings"), "No settings record exists: " + cluster);
                assertNull(cluster.getValue("clusterParameters"), "No parameters record exists: " + cluster);
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aClusterReportsItsControlRecordPositionsAndBothClusterRecords(VertxTestContext context) {
        String operation = UUID.randomUUID().toString();
        JsonObject intent = new JsonObject().put("writerNodeId", NODE).put("phase", "SERVING")
            .put("operationId", operation).put("durabilityPolicy", new JsonObject().put("revision", 1)
                .put("requiredStandbyNodeIds", new JsonArray().add("pg-node-2").add("pg-node-3")));
        var other = new ConsulMemberPositions(vertx, nodeConfig("pg-node-2"), consul(), CONSUL_NODE, ADMIN_TOKEN);
        var parameters = new PgClusterParameters(Map.of("work_mem", "8MB"));
        lease.acquireInitial(intent)
            .compose(held -> other.publish(new PgMemberPosition("pg-node-2", 3, PgLsn.parse("0/3000060")))
                .transform(published -> other.close().compose(closed -> published.succeeded()
                    ? Future.<Void>succeededFuture() : Future.<Void>failedFuture(published.cause())))
                .compose(ignored -> clusterConfiguration.create(config.clusterSettings()))
                .compose(ignored -> clusterConfiguration.createParameters(parameters))
                .compose(ignored -> started(defaultServer()))
                .compose(ignored -> get("/cluster"))
                .map(response -> {
                    assertEquals(200, response.statusCode(), response.bodyAsString());
                    JsonObject cluster = response.bodyAsJsonObject();
                    JsonObject control = cluster.getJsonObject("control");
                    assertEquals(config.controlName(), control.getString("name"));
                    assertEquals(held.generation(), control.getLong("generation"));
                    assertEquals(held.revision(), control.getLong("revision"));
                    assertEquals(Boolean.TRUE, control.getBoolean("owned"));
                    assertFalse(control.containsKey("leaseHolder"), "The lease holder's session is not shown");
                    assertEquals(intent, control.getJsonObject("intent"));
                    JsonObject position = cluster.getJsonArray("members").getJsonObject(1).getJsonObject("position");
                    assertEquals(3L, position.getLong("timeline"));
                    assertEquals("0/3000060", position.getString("lsn"));
                    assertEquals(config.clusterSettings().toJson(),
                        cluster.getJsonObject("clusterSettings").getJsonObject("values"));
                    assertTrue(cluster.getJsonObject("clusterSettings").getLong("revision") > 0);
                    assertEquals(new JsonObject().put("work_mem", "8MB"),
                        cluster.getJsonObject("clusterParameters").getJsonObject("values"));
                    return null;
                }))
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgStatusServer",
        message = "Status request failed: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aCoordinatorThatCannotBeReachedAnswers503NamingEachClusterSource(VertxTestContext context) {
        URI nowhere = URI.create("http://127.0.0.1:1");
        var unreachableLease = new ConsulLeaseCoordinator(vertx, config, nowhere, CONSUL_NODE, ADMIN_TOKEN);
        var unreachablePositions = new ConsulMemberPositions(vertx, config, nowhere, CONSUL_NODE, ADMIN_TOKEN);
        var unreachableRecords = new ConsulClusterConfiguration(vertx, config, nowhere, ADMIN_TOKEN);
        started(complete().lease(unreachableLease).positions(unreachablePositions)
                .clusterConfiguration(unreachableRecords).build())
            .compose(ignored -> get("/cluster"))
            .transform(TestCleanup.cleanup(unreachableLease::close, unreachablePositions::close,
                unreachableRecords::close))
            .onSuccess(response -> context.verify(() -> {
                assertUnavailable(response, "control");
                assertUnavailable(response, "positions");
                assertUnavailable(response, "clusterSettings");
                assertUnavailable(response, "clusterParameters");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- /history

    @Test void aPromotedNodeReportsItsTimelineHistory(VertxTestContext context) {
        process.startInRecovery()
            .compose(ignored -> POSTGRES.exec(runner, PgSupervisedContainer.PG_CTL, "promote", "-D", dataDirectory, "-w"))
            .compose(promoted -> {
                assertEquals(0, promoted.exitCode(), promoted.output());
                return started(defaultServer());
            })
            .compose(ignored -> get("/history"))
            .onSuccess(response -> context.verify(() -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                assertEquals("no-store", response.getHeader("Cache-Control"));
                JsonArray history = response.bodyAsJsonObject().getJsonArray("history");
                assertEquals(1, history.size(), "One promotion ended one timeline: " + history);
                JsonObject first = history.getJsonObject(0);
                assertEquals(1L, first.getLong("timeline"));
                assertTrue(first.getString("switchPosition").matches("[0-9A-F]+/[0-9A-F]+"), first.encode());
                assertFalse(first.getString("reason").isBlank(), first.encode());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgStatusServer",
        message = "Status request failed: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE,
        minOccurrences = 1,
        maxOccurrences = 1)
    void aStoppedNodeAnswers503ForItsHistory(VertxTestContext context) {
        started(defaultServer()).compose(ignored -> get("/history"))
            .onSuccess(response -> context.verify(() -> {
                assertUnavailable(response, "history");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    // ---------------------------------------------------------------- /metrics

    @Test void aStoppedQuarantinedNodeOfAnUnclaimedClusterHasItsMetrics(VertxTestContext context) {
        store.quarantine("a test quarantine").compose(ignored -> started(defaultServer()))
            .compose(ignored -> get("/metrics"))
            .onSuccess(response -> context.verify(() -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                assertEquals("text/plain; version=0.0.4; charset=utf-8", response.getHeader("Content-Type"));
                assertEquals("no-store", response.getHeader("Cache-Control"));
                String body = response.bodyAsString();
                assertTrue(body.contains("# TYPE peegeeq_pg_postgres_running gauge\n"), body);
                assertTrue(body.contains("# HELP peegeeq_pg_postgres_running "), body);
                assertEquals("0", metric(body, "peegeeq_pg_postgres_running"));
                assertEquals("0", metric(body, "peegeeq_pg_primary"));
                assertEquals("0", metric(body, "peegeeq_pg_standby"));
                assertEquals("0", metric(body, "peegeeq_pg_postmaster_start_time_seconds"));
                assertEquals("0", metric(body, "peegeeq_pg_pending_restart"));
                assertEquals("1", metric(body, "peegeeq_pg_quarantined"));
                assertEquals("0", metric(body, "peegeeq_pg_writer_grant_open"));
                assertEquals("1", metric(body, "peegeeq_pg_cluster_unlocked"));
                assertEquals("0", metric(body, "peegeeq_pg_lease_generation"));
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aRunningWriterOfAnOwnedRecordHasItsMetrics(VertxTestContext context) {
        // An open grant, and a parameter that waits for a restart, so that each of their gauges reads 1.
        String operation = UUID.randomUUID().toString();
        JsonObject intent = new JsonObject().put("writerNodeId", NODE).put("phase", "SERVING")
            .put("operationId", operation);
        process.startPrimary()
            .compose(ignored -> sql("alter system set max_connections = 150"))
            .compose(ignored -> configuration(runner, "psql").reload())
            .compose(ignored -> store.prepare(PgFailoverMode.MANUAL, 1, operation, 1)).compose(store::activate)
            .compose(ignored -> lease.acquireInitial(intent))
            .compose(held -> started(defaultServer()).compose(ignored -> get("/metrics")).map(response -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                String body = response.bodyAsString();
                assertEquals("1", metric(body, "peegeeq_pg_postgres_running"));
                assertEquals("1", metric(body, "peegeeq_pg_primary"));
                assertEquals("0", metric(body, "peegeeq_pg_standby"));
                assertTrue(Double.parseDouble(metric(body, "peegeeq_pg_postmaster_start_time_seconds")) > 1.7e9, body);
                assertTrue(Integer.parseInt(metric(body, "peegeeq_pg_server_version")) >= 150000, body);
                assertEquals("0", metric(body, "peegeeq_pg_quarantined"));
                assertEquals("1", metric(body, "peegeeq_pg_writer_grant_open"));
                assertEquals("1", metric(body, "peegeeq_pg_pending_restart"));
                assertEquals("0", metric(body, "peegeeq_pg_cluster_unlocked"));
                assertEquals(String.valueOf(held.generation()), metric(body, "peegeeq_pg_lease_generation"));
                return null;
            })).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void prometheusScrapesEveryWriterGauge(VertxTestContext context) {
        String operation = UUID.randomUUID().toString();
        JsonObject intent = new JsonObject().put("writerNodeId", NODE).put("phase", "SERVING")
            .put("operationId", operation);
        process.startPrimary()
            .compose(ignored -> sql("alter system set max_connections = 150"))
            .compose(ignored -> configuration(runner, "psql").reload())
            .compose(ignored -> store.prepare(PgFailoverMode.MANUAL, 1, operation, 1)).compose(store::activate)
            .compose(ignored -> started(defaultServer()))
            .compose(ignored -> startPrometheus())
            .compose(ignored -> lease.acquireInitial(intent))
            .compose(held -> awaitWriterScrape(held.generation()))
            .compose(ignored -> vertx.executeBlocking(() -> prometheus.execInContainer("sh", "-ec",
                "wget -qO /tmp/metrics http://host.testcontainers.internal:" + server.actualPort()
                    + "/metrics && promtool check metrics < /tmp/metrics")))
            .onSuccess(checked -> context.verify(() -> {
                assertEquals(0, checked.getExitCode(), checked.getStderr() + checked.getStdout());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    private Future<Void> startPrometheus() {
        return vertx.executeBlocking(() -> {
            Testcontainers.exposeHostPorts(server.actualPort());
            String config = """
                global:
                  scrape_interval: 1s
                  scrape_timeout: 1s
                scrape_configs:
                  - job_name: peegeeq
                    static_configs:
                      - targets: ['host.testcontainers.internal:%d']
                """.formatted(server.actualPort());
            prometheus = new GenericContainer<>(TestContainerImages.PROMETHEUS_IMAGE)
                .withAccessToHost(true)
                .withExposedPorts(9090)
                .withCopyToContainer(Transferable.of(config), "/etc/prometheus/prometheus.yml")
                .waitingFor(Wait.forHttp("/-/ready").forPort(9090).withStartupTimeout(Duration.ofSeconds(60)));
            prometheus.start();
            return null;
        });
    }

    private Future<JsonObject> prometheusApi(String path) {
        return client.get(prometheus.getMappedPort(9090), prometheus.getHost(), path).timeout(5000).send()
            .map(response -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                JsonObject body = response.bodyAsJsonObject();
                assertEquals("success", body.getString("status"), body.encode());
                return body.getJsonObject("data");
            });
    }

    private Future<Void> awaitWriterScrape(long generation) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        return AsyncLoop.repeatWhile(() -> prometheusApi("/api/v1/targets").compose(data -> {
            JsonArray targets = data.getJsonArray("activeTargets");
            assertTrue(targets.size() <= 1, targets.encode());
            if (targets.isEmpty() || !"up".equals(targets.getJsonObject(0).getString("health"))) {
                return retryScrape(deadline, targets.encode());
            }
            assertEquals("", targets.getJsonObject(0).getString("lastError"));
            String query = java.net.URLEncoder.encode("{__name__=~\"peegeeq_pg_.+\"}", java.nio.charset.StandardCharsets.UTF_8);
            return prometheusApi("/api/v1/query?query=" + query)
                .compose(result -> verifyWriterScrape(result.getJsonArray("result"), generation, deadline));
        }));
    }

    private Future<Boolean> verifyWriterScrape(JsonArray samples, long generation, long deadline) {
        Map<String, String> values = new HashMap<>();
        for (Object item : samples) {
            JsonObject sample = (JsonObject) item;
            JsonObject labels = sample.getJsonObject("metric");
            assertEquals("peegeeq", labels.getString("job"));
            assertEquals("status-tests", labels.getString("cluster"));
            assertEquals(incarnation, labels.getString("incarnation"));
            assertEquals(NODE, labels.getString("node"));
            assertNull(values.put(labels.getString("__name__"), sample.getJsonArray("value").getString(1)),
                "Duplicate series " + labels);
        }
        // The first scrape can precede acquisition. Wait for this writer's generation.
        if (!String.valueOf(generation).equals(values.get("peegeeq_pg_lease_generation"))) {
            return retryScrape(deadline, samples.encode());
        }
        assertTrue(Double.parseDouble(values.remove("peegeeq_pg_postmaster_start_time_seconds")) > 1.7e9);
        assertTrue(Integer.parseInt(values.remove("peegeeq_pg_server_version")) >= 150000);
        assertEquals(Map.of("peegeeq_pg_postgres_running", "1", "peegeeq_pg_primary", "1",
            "peegeeq_pg_standby", "0", "peegeeq_pg_pending_restart", "1", "peegeeq_pg_quarantined", "0",
            "peegeeq_pg_writer_grant_open", "1", "peegeeq_pg_cluster_unlocked", "0",
            "peegeeq_pg_lease_generation", String.valueOf(generation)), values);
        return Future.succeededFuture(false);
    }

    private Future<Boolean> retryScrape(long deadline, String observed) {
        if (System.nanoTime() >= deadline) {
            return Future.failedFuture(new AssertionError("Prometheus did not scrape the writer: " + observed));
        }
        return vertx.timer(250).map(true);
    }

    @Test void aStandbyHasStandbyMetrics(VertxTestContext context) {
        process.startInRecovery().compose(ignored -> started(defaultServer())).compose(ignored -> get("/metrics"))
            .onSuccess(response -> context.verify(() -> {
                assertEquals(200, response.statusCode(), response.bodyAsString());
                String body = response.bodyAsString();
                assertEquals("1", metric(body, "peegeeq_pg_postgres_running"));
                assertEquals("0", metric(body, "peegeeq_pg_primary"));
                assertEquals("1", metric(body, "peegeeq_pg_standby"));
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "dev.mars.peegeeq.failover.PgStatusServer",
        message = "Status request failed: ",
        messageMatch = ExpectedErrorLog.MessageMatch.PREFIX,
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE,
        minOccurrences = 1,
        maxOccurrences = 1)
    void metricsWithAFailedSourceAnswer503AndNameTheSource(VertxTestContext context) {
        // A scraper must see a failed scrape, not zeros it would read as a stopped node.
        var broken = new PgCtlProcessControl(runner, POSTGRES.prefix(), "/nonexistent/pg_ctl", dataDirectory,
            POSTGRES.logFile(dataDirectory), COMMAND_TIMEOUT);
        started(server(broken, configuration(runner, "psql"), store)).compose(ignored -> get("/metrics"))
            .onSuccess(response -> context.verify(() -> {
                assertUnavailable(response, "process");
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void aPortInUseFailsTheStartAndAStoppedServerAnswersNothing(VertxTestContext context) {
        started(defaultServer()).compose(ignored -> {
            int port = server.actualPort();
            var second = complete().listen("127.0.0.1", port).build();
            return second.start().transform(start -> {
                assertTrue(start.failed(), "A second server started on a port in use");
                return server.stop().map(port);
            });
        }).compose(port -> {
            server = null;
            return client.get(port, "127.0.0.1", "/node").timeout(5000).send().transform(request -> {
                assertTrue(request.failed(), "A stopped server answered a request");
                return Future.<Void>succeededFuture();
            });
        }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test
    @ExpectedErrorLog(
        logger = "io.vertx.core.net.impl.ConnectionBase",
        message = "javax.net.ssl.SSLHandshakeException: (certificate_required) Received fatal alert: certificate_required",
        throwable = ExpectedErrorLog.ThrowablePolicy.NONE,
        minOccurrences = 2, maxOccurrences = 2)
    void remoteReadsRequireOneBearerAndEditsRequireAnOperatorCertificate(VertxTestContext context) {
        var tls = new PgTlsFixture(stateDirectory);
        var body = new JsonObject().put("kind", "parameters").put("revision", 0)
            .put("values", new JsonObject().put("work_mem", "8MB"));
        String host = "127.0.0.1";
        openRemote(tls, (path, input) -> Future.failedFuture(new AssertionError("Unexpected node operation")))
            .compose(ignored -> reader.get(remote.readPort(), host, "/cluster").timeout(5000).send())
            .compose(missing -> {
                assertEquals(401, missing.statusCode());
                return reader.get(remote.readPort(), host, "/node").putHeader("Authorization", "Bearer wrong").send();
            }).compose(wrong -> {
                assertEquals(401, wrong.statusCode());
                var duplicate = reader.get(remote.readPort(), host, "/node");
                duplicate.headers().add("Authorization", "Bearer " + tls.token).add("Authorization", "Bearer wrong");
                return duplicate.send();
            }).compose(duplicate -> {
                assertEquals(401, duplicate.statusCode());
                return reader.get(remote.readPort(), host, "/cluster").bearerTokenAuthentication(tls.token).send();
            }).compose(read -> {
                assertEquals(200, read.statusCode(), read.bodyAsString());
                assertEquals(incarnation, read.bodyAsJsonObject().getString("incarnation"));
                return reader.patch(remote.readPort(), host, "/config").bearerTokenAuthentication(tls.token)
                    .sendJsonObject(body);
            }).compose(edit -> {
                assertEquals(404, edit.statusCode());
                return reader.patch(remote.editPort(), host, "/config").timeout(5000)
                    .bearerTokenAuthentication(tls.token).sendJsonObject(body).transform(refused -> {
                        assertTrue(refused.failed(), "A bearer token completed the mutual TLS handshake");
                        return stranger.patch(remote.editPort(), host, "/config").timeout(5000).sendJsonObject(body)
                            .transform(untrusted -> {
                                assertTrue(untrusted.failed(), "An untrusted client completed the mutual TLS handshake");
                                return clusterConfiguration.readParameters();
                            });
                    });
            }).compose(before -> {
                assertTrue(before.isEmpty());
                return patch(body);
            }).compose(created -> {
                assertEquals(200, created.statusCode(), created.bodyAsString());
                long revision = created.bodyAsJsonObject().getLong("revision");
                assertTrue(revision > 0);
                return patch(body.copy().put("revision", revision).put("values", new JsonObject().put("work_mem", "16MB")))
                    .compose(updated -> {
                        assertEquals(200, updated.statusCode());
                        assertTrue(updated.bodyAsJsonObject().getLong("revision") > revision);
                        return patch(body.copy().put("revision", revision));
                    });
            }).compose(stale -> {
                assertEquals(409, stale.statusCode());
                return clusterConfiguration.readParameters();
            }).compose(found -> {
                assertEquals(Map.of("work_mem", "16MB"), found.orElseThrow().parameters().parameters());
                return patch(new JsonObject().put("kind", "settings").put("revision", 0)
                    .put("values", config.clusterSettings().toJson()));
            }).compose(created -> {
                assertEquals(200, created.statusCode(), created.bodyAsString());
                return clusterConfiguration.read();
            }).onSuccess(found -> context.verify(() -> {
                assertEquals(config.clusterSettings(), found.orElseThrow().settings());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void writerStatusRequiresAuthenticationAndNeverReusesAnEarlierAnswer(VertxTestContext context) {
        var tls = new PgTlsFixture(stateDirectory);
        var answer = new JsonObject().put("nodeId", NODE);
        var actions = new PgOperatorActions() {
            int calls;
            public Future<JsonObject> execute(String path, JsonObject body) {
                return Future.failedFuture(new AssertionError("A read attempted an edit"));
            }
            public Future<JsonObject> writerStatus() {
                return switch (++calls) {
                    case 1 -> Future.succeededFuture(answer);
                    case 2 -> throw new IllegalStateException("unavailable");
                    case 3 -> Future.failedFuture(new IllegalStateException("unavailable"));
                    case 4 -> null;
                    case 5 -> Future.succeededFuture(null);
                    case 6 -> io.vertx.core.Promise.<JsonObject>promise().future();
                    default -> Future.succeededFuture(answer);
                };
            }
        };
        openRemote(tls, actions)
            .compose(ignored -> reader.get(remote.readPort(), "127.0.0.1", "/writer").send())
            .compose(unauthorized -> {
                assertEquals(401, unauthorized.statusCode());
                return reader.post(remote.readPort(), "127.0.0.1", "/writer")
                    .bearerTokenAuthentication(tls.token).send();
            }).compose(post -> {
                assertEquals(405, post.statusCode());
                Future<Void> reads = Future.succeededFuture();
                for (int expected : List.of(200, 503, 503, 503, 503, 503, 200)) {
                    reads = reads.compose(ignored -> reader.get(remote.readPort(), "127.0.0.1", "/writer")
                        .timeout(5000).bearerTokenAuthentication(tls.token).send().map(reply -> {
                            assertEquals(expected, reply.statusCode(), reply.bodyAsString());
                            assertEquals("no-store", reply.getHeader("Cache-Control"));
                            if (expected == 200) assertEquals(answer, reply.bodyAsJsonObject());
                            else assertFalse(reply.bodyAsJsonObject().containsKey("nodeId"));
                            return null;
                        }));
                }
                return reads;
            }).onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    @Test void remoteEditsRejectBadInputAndSurfaceFailedCommands(VertxTestContext context) {
        var tls = new PgTlsFixture(stateDirectory);
        openRemote(tls, (path, body) -> {
            assertEquals("/restart", path);
            return switch (body.getString("mode")) {
                case "throw" -> throw new IllegalStateException("rejected");
                case "failed" -> Future.failedFuture(new IllegalStateException("failed"));
                case "null" -> null;
                case "empty" -> Future.succeededFuture(null);
                default -> Future.succeededFuture(new JsonObject().put("scheduled", true));
            };
        }).compose(ignored -> patch(new JsonObject().put("kind", "parameters").put("revision", 0)
            .put("values", new JsonObject().put("port", "5433"))))
            .compose(invalid -> {
                assertEquals(400, invalid.statusCode());
                return patch(new JsonObject().put("excess", "x".repeat(65537)));
            }).compose(large -> {
                assertEquals(413, large.statusCode());
                return operator.patch(remote.editPort(), "127.0.0.1", "/config")
                    .putHeader("Content-Type", "application/json").sendBuffer(Buffer.buffer("{"));
            }).compose(malformed -> {
                assertEquals(400, malformed.statusCode());
                Future<Void> attempts = Future.succeededFuture();
                for (String mode : List.of("throw", "failed", "null", "empty", "success")) {
                    attempts = attempts.compose(ignored -> operator.post(remote.editPort(), "127.0.0.1", "/restart")
                        .sendJsonObject(new JsonObject().put("mode", mode)).map(reply -> {
                            if ("success".equals(mode)) {
                                assertEquals(200, reply.statusCode());
                                assertTrue(reply.bodyAsJsonObject().getBoolean("scheduled"));
                            } else assertEquals(503, reply.statusCode(), mode);
                            return null;
                        }));
                }
                return attempts;
            }).compose(ignored -> clusterConfiguration.readParameters())
            .onSuccess(found -> context.verify(() -> {
                assertTrue(found.isEmpty());
                context.completeNow();
            })).onFailure(context::failNow);
    }

    @Test void failedEditBindClosesTheReadListener(VertxTestContext context) {
        var tls = new PgTlsFixture(stateDirectory);
        String host = "127.0.0.1";
        tls.create(runner).compose(ignored -> vertx.createNetServer()
            .connectHandler(socket -> socket.close().onFailure(context::failNow)).listen(0, host))
            .compose(occupied -> {
                var options = new HttpServerOptions().setSsl(true).setKeyCertOptions(tls.identity("server"));
                var reads = vertx.createHttpServer(options).requestHandler(request -> context.failNow("Unexpected read"));
                var edits = vertx.createHttpServer(new HttpServerOptions(options)
                        .setTrustOptions(tls.trust("operator")).setClientAuth(ClientAuth.REQUIRED))
                    .requestHandler(request -> context.failNow("Unexpected edit"));
                // Let the OS assign the read port. Only the edit port is occupied.
                return PgOperatorServer.bind(reads, edits, host, 0, occupied.actualPort())
                    .transform(bound -> {
                        if (bound.succeeded()) remote = bound.result();
                        assertTrue(bound.failed());
                        assertInstanceOf(java.net.BindException.class, bound.cause());
                        int readPort = reads.actualPort();
                        assertTrue(readPort > 0, "The read listener must bind before the edit failure");
                        assertNotEquals(occupied.actualPort(), readPort);
                        return verifyReadPortReleased(host, readPort, context);
                    }).transform(TestCleanup.cleanup(occupied::close));
            })
            .onSuccess(ignored -> context.completeNow()).onFailure(context::failNow);
    }

    private Future<Void> verifyReadPortReleased(String host, int port, VertxTestContext context) {
        // NIO can release the address after the channel close callback, during selector deregistration.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        return AsyncLoop.repeatWhile(() -> {
            var probe = vertx.createNetServer().connectHandler(socket -> socket.close().onFailure(context::failNow));
            return probe.listen(port, host).transform(bound -> {
                if (bound.succeeded()) {
                    assertEquals(port, bound.result().actualPort());
                    return Future.succeededFuture(false);
                }
                if (bound.cause() instanceof java.net.BindException && System.nanoTime() < deadline) {
                    return vertx.timer(20).map(true);
                }
                return Future.<Boolean>failedFuture(bound.cause());
            }).transform(TestCleanup.cleanup(probe::close));
        });
    }

    private Future<HttpResponse<Buffer>> patch(JsonObject body) {
        return operator.patch(remote.editPort(), "127.0.0.1", "/config").timeout(5000).sendJsonObject(body);
    }

    private Future<Void> openRemote(PgTlsFixture tls, PgOperatorActions actions) {
        return tls.create(runner).compose(ignored -> PgOperatorServer.listen(vertx, "127.0.0.1", 0, 0,
            tls.identity("server"), tls.trust("operator"), tls.token, defaultServer(), clusterConfiguration, actions))
            .map(opened -> {
                remote = opened;
                reader = tls.client(vertx, null);
                operator = tls.client(vertx, "operator");
                stranger = tls.client(vertx, "server");
                return null;
            });
    }

    // ---------------------------------------------------------------- helpers

    private PgStatusServer defaultServer() {
        return server(process, configuration(runner, "psql"), store);
    }

    private PgStatusServer server(PgProcessControl processControl, PgConfigurationControl configurationControl,
                                  PgLocalStateStore localStore) {
        return complete().process(processControl).configuration(configurationControl).store(localStore).build();
    }

    /** A builder with every source of this test set; a case replaces the one it tests. */
    private PgStatusServer.Builder complete() {
        return PgStatusServer.builder().vertx(vertx).config(config).listen("127.0.0.1", 0).process(process)
            .configuration(configuration(runner, "psql")).store(store).lease(lease).positions(positions)
            .clusterConfiguration(clusterConfiguration);
    }

    /** The configuration of a member of this test's incarnation. */
    private PgNodeConfig nodeConfig(String nodeId) {
        return new PgNodeConfig("status-tests", incarnation, nodeId, MEMBERS, Duration.ofSeconds(20),
            Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(5), PgWatchdogMode.OFF,
            Map.of(NODE, new PgMemberTags(true, false, false, null)));
    }

    private static URI consul() {
        return URI.create("http://" + CONSUL.getHost() + ":" + CONSUL.getMappedPort(8500));
    }

    private Future<Void> started(PgStatusServer created) {
        server = created;
        return created.start();
    }

    private PgConfigurationControl configuration(PgCommandRunner commands, String psql) {
        return new PgSqlConfigurationControl(vertx, commands, POSTGRES.prefix(), PgSupervisedContainer.PG_CTL, psql,
            dataDirectory, COMMAND_TIMEOUT);
    }

    private Future<HttpResponse<Buffer>> get(String path) {
        return client.get(server.actualPort(), "127.0.0.1", path).timeout(10_000).send();
    }

    private Future<String> sql(String statement) {
        return POSTGRES.sql(runner, statement).map(result -> {
            assertEquals(0, result.exitCode(), result.output());
            return result.output().strip();
        });
    }

    /**
     * The value of the one sample of a metric, which must carry this test's cluster, incarnation, and node labels. Fails
     * when the metric is absent or has another label set.
     */
    private String metric(String body, String name) {
        String prefix = name + "{cluster=\"status-tests\",incarnation=\"" + incarnation + "\",node=\"" + NODE + "\"} ";
        List<String> samples = body.lines().filter(line -> line.startsWith(name + "{")).toList();
        assertEquals(1, samples.size(), "Expected one sample of " + name + ": " + body);
        assertTrue(samples.get(0).startsWith(prefix), "Unexpected labels: " + samples.get(0));
        return samples.get(0).substring(prefix.length()).strip();
    }

    /** 503, not cached, and a failure entry that names the source. */
    private static void assertUnavailable(HttpResponse<Buffer> response, String source) {
        assertEquals(503, response.statusCode(), response.bodyAsString());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        JsonArray failed = response.bodyAsJsonObject().getJsonArray("failed");
        assertTrue(failed.stream().anyMatch(entry -> source.equals(((JsonObject) entry).getString("source"))),
            "The failure does not name the source " + source + ": " + response.bodyAsString());
    }
}
