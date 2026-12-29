package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import io.vertx.core.Future;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A PostgreSQL image whose entry point does not start PostgreSQL. The supervisor under test owns
 * the process. Commands run inside the container as the {@code postgres} user, through the
 * production command runner and the Docker command line.
 */
public final class PgSupervisedContainer implements AutoCloseable {
    public static final String PG_CTL = "pg_ctl";
    /** What creating a data directory may take. A contract test asserts it. */
    public static final Duration PROVISIONING_BUDGET = Duration.ofSeconds(30);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(30);
    /**
     * The cluster that {@link #newDataDirectory} creates once per container and copies for each test (plan §9.39). No test
     * starts or writes it, so every copy is the same untouched cluster.
     */
    private static final String INITDB_TEMPLATE = "/var/lib/postgresql/template-initdb";
    /** Set only after the template was created; a failed creation is repeated by the next call. */
    private volatile boolean initdbTemplateCreated;
    private final GenericContainer<?> container = new GenericContainer<>(PostgreSQLTestConstants.POSTGRES_IMAGE)
        .withCreateContainerCmdModifier(command -> command.withEntrypoint("tail", "-f", "/dev/null"));
    private volatile String lastDataDirectory;
    private volatile Duration lastProvisioning;

    public PgSupervisedContainer() {
    }

    /**
     * A node on a shared network, reachable from the other nodes under its node identity. The
     * container is ready before PostgreSQL runs, because only the supervisor starts it.
     */
    public PgSupervisedContainer(Network network, String alias) {
        container.withNetwork(network).withNetworkAliases(alias).withExposedPorts(5432)
            .waitingFor(Wait.forSuccessfulCommand("test -d /var/lib/postgresql"));
    }

    /** The host on which the node's PostgreSQL port is published, for a client outside the Docker network. */
    public String host() {
        return container.getHost();
    }

    /** The published port of the node's PostgreSQL port. PostgreSQL itself is started only by the supervisor. */
    public int mappedPort() {
        return container.getMappedPort(5432);
    }

    GenericContainer<?> container() {
        return container;
    }

    public void start() {
        container.start();
    }

    @Override
    public void close() {
        container.stop();
    }

    /** Prefix that runs a command in the container as the PostgreSQL operating-system user. */
    public List<String> prefix() {
        return List.of("docker", "exec", "-u", "postgres", container.getContainerId());
    }

    public String logFile(String dataDirectory) {
        return dataDirectory + ".log";
    }

    /**
     * Creates a new, stopped database cluster and returns its data directory. A server that an earlier
     * test left running holds the port of this one, because vertx-junit5 does not await an asynchronous
     * teardown after a failed test. It is stopped first. The cluster is a copy of a template that
     * {@code initdb} creates once per container, because an {@code initdb} for every test is slow and gives
     * the same cluster (plan §9.39).
     */
    public Future<String> newDataDirectory(PgCommandRunner runner) {
        long started = System.nanoTime();
        String dataDirectory = "/var/lib/postgresql/" + UUID.randomUUID();
        Future<Void> previous = lastDataDirectory == null ? Future.succeededFuture()
            : forceStop(runner, lastDataDirectory);
        return previous.compose(ignored -> initdbTemplate(runner))
            .compose(ignored -> exec(runner, "cp", "-a", INITDB_TEMPLATE, dataDirectory)).map(result -> {
                if (result.exitCode() != 0) throw new AssertionError("Copying the template cluster failed: " + result.output());
                lastDataDirectory = dataDirectory;
                lastProvisioning = Duration.ofNanos(System.nanoTime() - started);
                return dataDirectory;
            });
    }

    /** Creates the template once. A partial template of a failed attempt is removed first. */
    private Future<Void> initdbTemplate(PgCommandRunner runner) {
        if (initdbTemplateCreated) return Future.succeededFuture();
        return exec(runner, "sh", "-c", "rm -rf " + INITDB_TEMPLATE + " && initdb -D " + INITDB_TEMPLATE).map(result -> {
            if (result.exitCode() != 0) throw new AssertionError("initdb of the template failed: " + result.output());
            initdbTemplateCreated = true;
            return null;
        });
    }

    /** How long the last {@link #newDataDirectory} took, including the stop of an earlier server. */
    public Duration lastProvisioningDuration() {
        return lastProvisioning;
    }

    public Future<PgCommandResult> exec(PgCommandRunner runner, String... command) {
        List<String> full = new ArrayList<>(prefix());
        full.addAll(List.of(command));
        return runner.run(full, COMMAND_TIMEOUT);
    }

    /** Runs one SQL statement through the local socket. A non-zero exit is returned, not thrown. */
    public Future<PgCommandResult> sql(PgCommandRunner runner, String statement) {
        return exec(runner, "psql", "-X", "-tA", "-c", statement);
    }

    public String openHba(String dataDirectory) {
        return dataDirectory + "/pg_hba.open.conf";
    }

    public String closedHba(String dataDirectory) {
        return dataDirectory + "/pg_hba.closed.conf";
    }

    /**
     * Writes the two admission files a deployment provisions. Both keep the local socket for the
     * supervisor. The open file admits application connections over TCP; the closed file rejects them.
     */
    public Future<Void> provisionAdmission(PgCommandRunner runner, String dataDirectory) {
        return write(runner, openHba(dataDirectory), "local all all trust\\nhost all all 127.0.0.1/32 trust\\n")
            .compose(ignored -> write(runner, closedHba(dataDirectory),
                "local all all trust\\nhost all all all reject\\n"));
    }

    /** Runs one statement over TCP, the route an application uses. */
    public Future<PgCommandResult> applicationSql(PgCommandRunner runner, String statement) {
        return exec(runner, "psql", "-X", "-tA", "-h", "127.0.0.1", "-c", statement);
    }

    /** Writes a file in the container from a {@code printf} format string. */
    public Future<Void> write(PgCommandRunner runner, String file, String printfFormat) {
        return exec(runner, "sh", "-c", "printf '" + printfFormat + "' > " + file).map(result -> {
            if (result.exitCode() != 0) throw new AssertionError("Could not write " + file + ": " + result.output());
            return null;
        });
    }

    /**
     * Leaves the data directory stopped, with 150 for {@code max_connections} in its control file and 100 in its
     * configuration files: a writable run with 150, then the setting removed again (plan §9.35, check 10). A standby
     * whose files give a lower value than its control file aborts recovery at start (check 8). Each step is checked;
     * the last one reads both values back.
     */
    public Future<Void> raiseControlFileMaxConnections(PgCommandRunner runner, PgProcessControl process,
                                                       String dataDirectory, Duration stopBudget) {
        return process.startPrimary()
            .compose(ignored -> sql(runner, "alter system set max_connections = 150"))
            .compose(altered -> {
                if (altered.exitCode() != 0) throw new AssertionError("ALTER SYSTEM failed: " + altered.output());
                return process.stop(stopBudget);
            })
            .compose(ignored -> process.startPrimary())
            .compose(ignored -> process.stop(stopBudget))
            .compose(ignored -> exec(runner, "sed", "-i", "/max_connections/d", dataDirectory + "/postgresql.auto.conf"))
            .compose(removed -> {
                if (removed.exitCode() != 0) throw new AssertionError("The setting was not removed: " + removed.output());
                return exec(runner, "sh", "-c", "env LC_ALL=C pg_controldata -D " + dataDirectory
                    + " | grep 'max_connections setting'; postgres -D " + dataDirectory + " -C max_connections");
            })
            .map(observed -> {
                String[] lines = observed.output().strip().split("\n");
                if (observed.exitCode() != 0 || lines.length != 2 || !lines[0].strip().endsWith(" 150")
                        || !"100".equals(lines[1].strip())) {
                    throw new AssertionError("Expected 150 in the control file and 100 in the files: "
                        + observed.output());
                }
                return null;
            });
    }

    /**
     * Stops whatever server uses this data directory. Exit 0 is stopped now; exit 1 is not running. A status of 3 is
     * stopped; 4 is a data directory that does not exist, which a test of a rebuild can leave, and runs no server.
     */
    public Future<Void> forceStop(PgCommandRunner runner, String dataDirectory) {
        return exec(runner, PG_CTL, "stop", "-D", dataDirectory, "-m", "immediate", "-w", "-t", "20")
            .compose(stopped -> exec(runner, PG_CTL, "status", "-D", dataDirectory))
            .map(status -> {
                if (status.exitCode() != 3 && status.exitCode() != 4) {
                    throw new AssertionError("PostgreSQL is not stopped: " + status.output());
                }
                return null;
            });
    }
}
