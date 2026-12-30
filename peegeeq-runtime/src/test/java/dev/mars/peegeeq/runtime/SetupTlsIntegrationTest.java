package dev.mars.peegeeq.runtime;

import dev.mars.peegeeq.api.database.ConnectionPoolConfig;
import dev.mars.peegeeq.api.database.DatabaseConfig;
import dev.mars.peegeeq.api.setup.DatabaseSetupRequest;
import dev.mars.peegeeq.bitemporal.BiTemporalEventStoreFactory;
import dev.mars.peegeeq.db.PeeGeeQManager;
import dev.mars.peegeeq.db.setup.PeeGeeQDatabaseSetupService;
import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.vertx.core.Future;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.images.builder.Transferable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.INTEGRATION)
@Testcontainers
class SetupTlsIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = PostgreSQLTestConstants.createStandardContainer();
    private PeeGeeQManager active;

    @Test
    void createReloadAndDropRequireEncryptedConnections(@TempDir Path temp) throws Exception {
        var path = temp.resolve("tls.p12");
        var password = UUID.randomUUID().toString();
        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        var generator = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "server",
                "-keyalg", "RSA", "-ext", "SAN=DNS:localhost,IP:127.0.0.1", "-dname", "CN=localhost", "-validity", "1", "-storetype", "PKCS12",
                "-keystore", path.toString(), "-storepass:env", "STORE_PASSWORD");
        generator.environment().put("STORE_PASSWORD", password);
        runProcess(generator, temp.resolve("keytool.log"), Duration.ofSeconds(30));
        var keys = KeyStore.getInstance(path.toFile(), password.toCharArray());
        postgres.copyFileToContainer(pem("CERTIFICATE", keys.getCertificate("server").getEncoded()), "/tmp/server.crt");
        postgres.copyFileToContainer(pem("PRIVATE KEY", keys.getKey("server", password.toCharArray()).getEncoded()),
                "/tmp/server.key");
        var setup = postgres.execInContainer("sh", "-ec", """
                cd "$PGDATA"
                mv /tmp/server.crt /tmp/server.key .
                chown postgres:postgres server.crt server.key
                chmod 600 server.key
                echo 'ssl = on' >> postgresql.conf
                sed -i '1i hostnossl all all all reject' pg_hba.conf
                su-exec postgres pg_ctl reload
                """);
        assertEquals(0, setup.getExitCode(), setup.getStderr());

        // Keep the temporary trust anchor private to this probe. Other tests share the parent JVM.
        var trust = KeyStore.getInstance("JKS");
        trust.load(null, null);
        trust.setCertificateEntry("server", keys.getCertificate("server"));
        var store = temp.resolve("trust.jks");
        try (var out = Files.newOutputStream(store)) {
            trust.store(out, password.toCharArray());
        }
        var probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djavax.net.ssl.trustStore=" + store, "-Djavax.net.ssl.trustStoreType=JKS",
                "-cp", System.getProperty("java.class.path"), SetupTlsIntegrationTest.class.getName());
        probe.environment().put("PGHOST", postgres.getHost());
        probe.environment().put("PGPORT", postgres.getFirstMappedPort().toString());
        probe.environment().put("PGUSER", postgres.getUsername());
        probe.environment().put("PGPASSWORD", postgres.getPassword());
        probe.environment().put("PGDATABASE", postgres.getDatabaseName());
        runProcess(probe, temp.resolve("probe.log"), Duration.ofSeconds(60));
    }

    private static void runProcess(ProcessBuilder builder, Path log, Duration timeout) throws Exception {
        builder.redirectErrorStream(true).redirectOutput(log.toFile());
        try (var process = builder.start()) {
            if (!process.waitFor(timeout)) {
                process.destroyForcibly();
                fail("Process timed out. " + Files.readString(log));
            }
            assertEquals(0, process.exitValue(), Files.readString(log));
        }
    }

    public static void main(String[] args) throws Throwable {
        var finished = new CountDownLatch(1);
        var probe = new SetupTlsIntegrationTest().checkSetup();
        probe.onSuccess(v -> finished.countDown()).onFailure(error -> finished.countDown());
        assertTrue(finished.await(45, TimeUnit.SECONDS), "TLS setup timed out");
        if (probe.failed()) throw probe.cause();
    }

    private static Transferable pem(String type, byte[] bytes) {
        var data = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(bytes);
        return Transferable.of("-----BEGIN " + type + "-----\n" + data + "\n-----END " + type + "-----\n", 0600);
    }

    private DatabaseConfig database(String name) {
        return new DatabaseConfig.Builder().host(System.getenv("PGHOST")).port(Integer.parseInt(System.getenv("PGPORT")))
                .username(System.getenv("PGUSER")).password(System.getenv("PGPASSWORD")).sslEnabled(true)
                .schema("tls_setup").databaseName(name)
                .poolConfig(new ConnectionPoolConfig(0, 1, null, Duration.ofSeconds(2), null)).build();
    }

    private PeeGeeQDatabaseSetupService service() {
        return new PeeGeeQDatabaseSetupService(manager -> {
            active = manager;
            return new BiTemporalEventStoreFactory(manager.getVertx(), manager);
        }, database(System.getenv("PGDATABASE")), ref -> Future.succeededFuture(System.getenv("PGPASSWORD")));
    }

    private Future<Void> checkSetup() {
        var writer = service();
        var reader = service();
        var request = new DatabaseSetupRequest("secure", database("secure_db"), List.of(), List.of(),
                Map.of(), true, "test-ref");
        return writer.createCompleteSetup(request)
                .compose(created -> verifySession())
                .transform(TestCleanup.cleanup(writer::close))
                .compose(v -> reader.reloadPersistedSetups())
                .compose(report -> {
                    assertEquals(List.of("secure"), report.getReconnectedSetupIds(), report.getSkippedSetups().toString());
                    return verifySession();
                })
                .compose(v -> reader.dropSetupDatabase("secure", "secure_db"))
                .transform(TestCleanup.cleanup(reader::close));
    }

    private Future<Void> verifySession() {
        assertEquals(1, active.getClientFactory().getPoolConfig(null).getMaxSize());
        return active.getPool().query("SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()").execute()
                .map(rows -> {
                    assertTrue(rows.iterator().next().getBoolean("ssl"));
                    assertEquals(1, active.getPool().size());
                    return null;
                });
    }
}
