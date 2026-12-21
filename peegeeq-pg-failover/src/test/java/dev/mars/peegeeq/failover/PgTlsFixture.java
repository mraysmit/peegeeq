package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.core.net.PfxOptions;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Short-lived identities with separate trust for the server and the operator. */
final class PgTlsFixture {
    private final Path directory;
    private final String password = UUID.randomUUID().toString();
    final String token = UUID.randomUUID().toString();

    PgTlsFixture(Path directory) {
        this.directory = directory;
    }

    Future<Void> create(PgCommandRunner runner) {
        return issue(runner, "server").compose(ignored -> issue(runner, "operator"));
    }

    Future<Void> writeSecrets(Vertx vertx) {
        return vertx.fileSystem().writeFile(directory.resolve("password").toString(),
                io.vertx.core.buffer.Buffer.buffer(password))
            .compose(ignored -> vertx.fileSystem().writeFile(directory.resolve("token").toString(),
                io.vertx.core.buffer.Buffer.buffer(token)));
    }

    PfxOptions identity(String name) {
        return new PfxOptions().setPath(file(name, ".p12")).setPassword(password);
    }

    PemTrustOptions trust(String name) {
        return new PemTrustOptions().addCertPath(file(name, ".pem"));
    }

    WebClient client(Vertx vertx, String name) {
        var options = new WebClientOptions().setSsl(true).setVerifyHost(true).setTrustOptions(trust("server"));
        if (name != null) options.setKeyCertOptions(identity(name));
        return WebClient.create(vertx, options);
    }

    private String file(String name, String extension) {
        return directory.resolve(name + extension).toString();
    }

    private Future<Void> issue(PgCommandRunner runner, String name) {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        String path = file(name, ".p12");
        return runner.run(List.of(keytool, "-genkeypair", "-alias", name, "-dname", "CN=" + name,
                "-ext", "SAN=ip:127.0.0.1", "-keyalg", "EC", "-validity", "2", "-storetype", "PKCS12",
                "-keystore", path, "-storepass", password), Duration.ofSeconds(20))
            .compose(result -> {
                assertEquals(0, result.exitCode(), result.output());
                return runner.run(List.of(keytool, "-exportcert", "-alias", name, "-rfc", "-file", file(name, ".pem"),
                    "-keystore", path, "-storepass", password), Duration.ofSeconds(20));
            }).map(result -> {
                assertEquals(0, result.exitCode(), result.output());
                return null;
            });
    }
}
