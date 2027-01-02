package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.api.lifecycle.CloseSteps;
import dev.mars.peegeeq.failover.consul.ConsulClusterConfiguration;
import dev.mars.peegeeq.failover.consul.ConsulLeaseCoordinator;
import dev.mars.peegeeq.failover.consul.ConsulMemberPositions;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.TrustOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Owns the local controls, coordinator clients and the listeners of one supervisor. */
public final class PgNodeRuntime implements PgOperatorActions {
    static final Duration BUDGET = Duration.ofSeconds(20);
    private static final Logger logger = LoggerFactory.getLogger(PgNodeRuntime.class);
    private static final Set<String> COMMAND = Set.of("nodeId", "generation", "revision");
    private static final Set<String> REJOIN = Set.of("nodeId", "generation", "revision", "allowRebuild");
    private final Vertx vertx;
    private final PgNodeConfig config;
    private final Map<String, PgWriterEndpoint> members;
    private final Map<String, PgBootstrapPeers.Endpoint> endpoints;
    private final Path state;
    private final PgLocalStateStore store;
    private final PgProcessControl process;
    private final PgSqlConfigurationControl configuration;
    private final PgHbaAdmissionGate gate;
    private final PgSqlDurabilityControl durability;
    private final PgSqlPromotionControl promotion;
    private final PgDeviceWatchdog watchdog;
    private final PgWriterObservation observation;
    private final Function<PgNodeConfig, PgLeaseCoordinator> leases;
    private final PgLeaseCoordinator reader;
    private final PgPrimaryElector observer;
    private final PgFailoverMode mode;
    private PgStandbyLoop polling;
    private final PgMemberPositions positions;
    private final PgClusterConfiguration records;
    private final PgFailoverMonitor standby;
    private PgOperatorServer server;
    private volatile PgSupervisorLoop writer;
    private Future<?> active;
    private Future<Void> closing;

    PgNodeRuntime(Vertx vertx, PgNodeConfig config, Map<String, PgWriterEndpoint> members,
            Map<String, PgBootstrapPeers.Endpoint> endpoints, Path state, String data, List<String> prefix,
            PgCommandRunner runner, PgProcessControl process,
            PgLocalStateStore store, URI consul, String agent, String token, PgFailoverMode mode) {
        this.mode = mode;
        this.vertx = vertx;
        this.config = config;
        this.members = members;
        this.endpoints = endpoints;
        this.state = state;
        this.process = process;
        this.store = store;
        configuration = new PgSqlConfigurationControl(vertx, runner, prefix, "pg_ctl", "psql", data, BUDGET);
        gate = new PgHbaAdmissionGate(vertx, runner, prefix, "pg_ctl", "psql", data,
            data + "/pg_hba.open.conf", data + "/pg_hba.closed.conf", BUDGET);
        durability = new PgSqlDurabilityControl(vertx, runner, prefix, "pg_ctl", "psql", data, BUDGET);
        promotion = new PgSqlPromotionControl(vertx, runner, prefix, "pg_ctl", "psql", data, BUDGET);
        watchdog = new PgDeviceWatchdog(vertx, Path.of("/dev/watchdog"), Path.of("/sys/class/watchdog/watchdog0/timeout"));
        leases = effective -> new ConsulLeaseCoordinator(vertx, effective, consul, agent, token);
        reader = leases.apply(config);
        positions = new ConsulMemberPositions(vertx, config, consul, agent, token);
        records = new ConsulClusterConfiguration(vertx, config, consul, token);
        observer = new PgPrimaryElector(config, reader);
        observation = new PgWriterObservation(config, mode, runner, prefix, durability, store, observer);
        standby = controls().config(config).elector(observer).store(store).build();
    }

    private PgFailoverMonitor.Builder controls() {
        return PgFailoverMonitor.builder().process(process).gate(gate).configuration(configuration)
            .promotion(promotion).durability(durability).watchdog(watchdog).positions(positions);
    }

    Future<PgNodeRuntime> listen(String host, int read, int edit, KeyCertOptions identity,
                                TrustOptions operators, String token) {
        return Future.succeededFuture().compose(ignored -> {
            var status = PgStatusServer.builder().vertx(vertx).config(config).listen("127.0.0.1", 0)
                .process(process).configuration(configuration).store(store).lease(reader)
                .positions(positions).clusterConfiguration(records).build();
            return PgOperatorServer.listen(vertx, host, read, edit, identity, operators, token, status, records, this);
        }).map(bound -> {
            server = bound;
            return this;
        }).compose(Future::succeededFuture, failure -> closeAfter(Future.failedFuture(failure)).mapEmpty());
    }

    public int readPort() { return server.readPort(); }
    public int editPort() { return server.editPort(); }

    @Override
    public synchronized Future<JsonObject> writerStatus() {
        PgSupervisorLoop loop = writer;
        if (loop == null || !eligible(loop, loop.serving())) return Future.failedFuture(new PgOperatorServer.Conflict());
        return observation.read(loop.serving(), record -> eligible(loop, record));
    }

    private synchronized boolean eligible(PgSupervisorLoop loop, PgControlRecord record) {
        return closing == null && active == null && writer == loop && loop.ownsServing(record)
            && (config.watchdogMode() != PgWatchdogMode.REQUIRED || watchdog.active());
    }

    @Override
    public synchronized Future<JsonObject> execute(String path, JsonObject request) {
        if (closing != null || active != null) return Future.failedFuture(new PgOperatorServer.Conflict());
        boolean rejoin = "/rejoin".equals(path);
        if (!request.fieldNames().equals(rejoin ? REJOIN : COMMAND)
                || !config.nodeId().equals(request.getValue("nodeId"))
                || rejoin && !Boolean.TRUE.equals(request.getValue("allowRebuild"))) {
            return Future.failedFuture(new IllegalArgumentException("Invalid command"));
        }
        long generation = PgOperatorServer.revision(request, "generation");
        long revision = PgOperatorServer.revision(request, "revision");
        return track(observer.read().compose(found -> {
            if (found.map(PgControlRecord::generation).orElse(0L) != generation
                    || found.map(PgControlRecord::revision).orElse(0L) != revision) throw new PgOperatorServer.Conflict();
            if (found.isEmpty() || "/bootstrap".equals(path)) {
                return initialize(path, found.orElse(null)).map(new JsonObject().put("completed", true));
            }
            PgControlRecord observed = found.orElseThrow();
            if ("/apply".equals(path)) return applyParameters(observed);
            if ("/standby".equals(path)) return returnAsStandby(observed).map(new JsonObject().put("completed", true));
            return command(path, observed).map(new JsonObject()
                .put("/restart".equals(path) ? "scheduled" : "completed", true));
        }));
    }

    private <T> Future<T> track(Future<T> work) {
        active = work;
        return work.andThen(ignored -> {
            synchronized (this) {
                active = null;
            }
        });
    }

    private Future<Void> initialize(String path, PgControlRecord observed) {
        Path request = state.resolve("bootstrap-request.json");
        PgSupervisorLoop loop = writer;
        if (loop != null) {
            if (!"/bootstrap".equals(path) || observed == null) throw new PgOperatorServer.Conflict();
            return loop.verifyBootstrap(observed, store, request);
        }
        if (observed != null && observed.leaseHolder() != null) throw new PgOperatorServer.Conflict();
        return requireStopped().compose(stopped -> {
            if (!"/bootstrap".equals(path) && !"/standby".equals(path)) throw new PgOperatorServer.Conflict();
            return store.hasLocalHistory().compose(found -> {
                if (found != (observed != null)) throw new PgOperatorServer.Conflict();
                if ("/standby".equals(path)) return standby.startStandby().map(ignored -> startPolling());
                return PgBootstrapPeers.verify(vertx, config, endpoints).compose(ignored ->
                    PgSupervisorLoop.bootstrap(vertx, config, records, leases.apply(config), store,
                        controls(), request, mode, observed)).map(this::watch);
            });
        });
    }

    private Future<Void> requireStopped() {
        return process.status().map(status -> {
            if (status != PgProcessState.STOPPED) throw new PgOperatorServer.Conflict();
            return null;
        });
    }

    /**
     * Starts a standby again after its supervisor ended and its PostgreSQL was stopped. Whether the lease is owned does
     * not matter: a standby needs no lease. A node that last ran writable is refused, because its history can differ
     * from the writer's; it has to re-join. So is a quarantined node.
     */
    private Future<Void> returnAsStandby(PgControlRecord observed) {
        if (writer != null || !PgStandbyLoop.canReturn(config, observed)) throw new PgOperatorServer.Conflict();
        return requireStopped().compose(ignored -> store.quarantine()).compose(quarantine -> {
            if (quarantine.isPresent()) throw new PgOperatorServer.Conflict();
            return process.inspect();
        }).compose(data -> {
            if (data.isEmpty() || data.orElseThrow().ranAsWriter()) throw new PgOperatorServer.Conflict();
            return standby.startStandby();
        }).map(ignored -> startPolling());
    }

    private synchronized Void startPolling() {
        if (mode == PgFailoverMode.AUTOMATIC && polling == null && closing == null) {
            polling = new PgStandbyLoop(vertx, config.loopInterval(), this::observe);
        }
        return null;
    }

    private synchronized Future<Void> observe() {
        if (closing != null || active != null || writer != null) return Future.succeededFuture();
        return track(observer.read().compose(found -> {
            if (found.isEmpty()) return Future.succeededFuture();
            var record = found.orElseThrow();
            var action = PgStandbyLoop.action(config, record);
            if (action == PgStandbyLoop.Action.WAIT) return Future.succeededFuture();
            return store.quarantine().compose(quarantine -> {
                if (quarantine.isPresent()) return Future.succeededFuture();
                return process.status().compose(status -> status == PgProcessState.RUNNING
                    ? participate(record, action) : Future.succeededFuture());
            });
        }));
    }

    private Future<Void> participate(PgControlRecord record, PgStandbyLoop.Action action) {
        return switch (action) {
            case PUBLISH -> standby.publishAvailablePosition();
            case TAKEOVER -> standby.takeoverCandidacy(record).compose(rank -> rank.preferred()
                ? PgSupervisorLoop.takeOver(vertx, config, records, leases, store, controls(), record,
                    PgFailoverMode.AUTOMATIC).map(this::watch)
                : Future.succeededFuture());
            case FOLLOW -> store.receipt(record.generation(), record.intent().getString("operationId"),
                PgFailoverMonitor.FOLLOW_WRITER, config.nodeId()).compose(found -> {
                    if (found.filter(receipt -> receipt.result() == PgActionResult.COMPLETED).isPresent()) {
                        return Future.succeededFuture();
                    }
                    return command("/follow", record).mapEmpty();
                });
            case WAIT -> Future.succeededFuture();
        };
    }

    private Void watch(PgSupervisorLoop loop) {
        writer = loop;
        loop.completion().onComplete(ignored -> {
            synchronized (this) {
                if (writer == loop) writer = null;
            }
        });
        return null;
    }

    private Future<?> command(String path, PgControlRecord observed) {
        PgSupervisorLoop loop = writer;
        if (loop != null) {
            if (!loop.serving().equals(observed)) throw new PgOperatorServer.Conflict();
            return switch (path) {
                case "/switchover" -> loop.stop();
                case "/restart" -> loop.scheduleRestart(PgRestartRequest.now(), Instant.now());
                case "/restore" -> loop.restore(store);
                default -> throw new PgOperatorServer.Conflict();
            };
        }
        if (observed.leaseHolder() == null) {
            if (!"/takeover".equals(path)) throw new PgOperatorServer.Conflict();
            // This node's own interrupted takeover resumes from a stopped server. Any other promotes a running standby.
            boolean resumed = config.nodeId().equals(observed.intent().getString("writerNodeId"));
            return (resumed ? requireStopped() : Future.<Void>succeededFuture()).compose(ignored ->
                PgSupervisorLoop.takeOver(vertx, config, records, leases, store, controls(), observed,
                    PgFailoverMode.MANUAL, mode)).map(this::watch);
        }
        JsonObject intent = observed.intent();
        String primary = intent.getString("writerNodeId");
        PgWriterEndpoint source = members.get(primary);
        if (source == null || config.nodeId().equals(primary)) throw new PgOperatorServer.Conflict();
        if ("/follow".equals(path) && intent.containsKey("pendingDurabilityPolicy")
                && intent.getJsonObject("pendingDurabilityPolicy").getJsonArray("requiredStandbyNodeIds")
                    .contains(config.nodeId())) {
            return standby.followWriter(observed, source);
        }
        if ("/rejoin".equals(path) && "SERVING".equals(intent.getString("phase"))
                && config.nodeId().equals(intent.getString("previousWriterNodeId"))
                && !intent.getJsonObject("durabilityPolicy").getJsonArray("requiredStandbyNodeIds")
                    .contains(config.nodeId())) {
            return standby.rejoin(observed, source, Duration.ofSeconds(60)).map(ignored -> startPolling());
        }
        throw new PgOperatorServer.Conflict();
    }

    private Future<JsonObject> applyParameters(PgControlRecord observed) {
        PgSupervisorLoop loop = writer;
        if (observed.leaseHolder() == null || !"SERVING".equals(observed.intent().getString("phase"))
                || (loop == null ? config.nodeId().equals(observed.intent().getString("writerNodeId"))
                    : !loop.serving().equals(observed))) throw new PgOperatorServer.Conflict();
        return records.readParameters().compose(found -> {
            var record = found.orElseThrow(PgOperatorServer.Conflict::new);
            return (loop == null ? standby.applyParameters(record.parameters()) : loop.apply(record.parameters()))
                .map(applied -> new JsonObject().put("revision", record.revision()).put("changed", applied.changed())
                    .put("pendingRestart", new JsonArray(applied.pendingRestart())));
        });
    }

    public synchronized Future<Void> close() {
        if (closing == null) closing = closeAfter(active == null ? Future.succeededFuture() : active.mapEmpty());
        return closing;
    }

    private Future<Void> closeAfter(Future<Void> work) {
        return CloseSteps.after(work, logger)
            .then("standby", () -> polling == null ? Future.succeededFuture() : polling.stop())
            .then("listeners", () -> server == null ? Future.succeededFuture() : server.stop())
            .then("writer", () -> {
                PgSupervisorLoop loop = writer;
                return loop == null ? Future.succeededFuture() : loop.stop().mapEmpty();
            }).then("positions", positions::close).then("configuration", records::close)
            .then("control", observer::close).result();
    }
}
