package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.FileSystemException;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgSupervisorMainTest {
    @TempDir Path directory;

    /** A valid deployment reaches the missing password file. Invalid paths must fail before any secrets are read. */
    @ParameterizedTest
    @ValueSource(strings = {"local", "container", "relativeData", "relativeContainerData", "relativeState",
        "sameDirectory", "nestedState"})
    void validatesDirectoriesBeforeLoadingSecrets(String scenario, Vertx vertx, VertxTestContext context) {
        Path file = directory.resolve("node.json");
        Path data = directory.resolve("data");
        boolean container = scenario.equals("container") || scenario.equals("relativeContainerData");
        String dataPath = switch (scenario) {
            case "container" -> "/var/lib/postgresql/data";
            case "relativeData", "relativeContainerData" -> "data";
            default -> data.toString();
        };
        Path state = switch (scenario) {
            case "relativeState" -> Path.of("state");
            case "sameDirectory" -> data;
            case "nestedState" -> directory.resolve("other/../data/state");
            default -> directory.resolve("state");
        };
        var members = new JsonObject().put("first", new JsonObject().put("host", "first").put("port", 5432))
            .put("second", new JsonObject().put("host", "second").put("port", 5432));
        var deployment = new JsonObject().put("clusterId", "cluster").put("incarnation", "inc")
            .put("nodeId", "first").put("members", members).put("dataDirectory", dataPath)
            .put("stateDirectory", state.toString()).put("passfile", "/postgres/passfile")
            .put("consul", "http://localhost:8500").put("consulNode", "consul-1").put("consulTokenFile", "token")
            .put("watchdog", "off").put("host", "127.0.0.1").put("readPort", 0).put("editPort", 0)
            .put("readTokenFile", "read-token").put("keyStore", "server.p12").put("operatorTrust", "operator.pem")
            .put("keyPasswordFile", directory.resolve("missing").toString())
            .put("timing", new PgClusterSettings(Duration.ofSeconds(15), Duration.ofMillis(500),
                Duration.ofSeconds(3), Duration.ofSeconds(8)).toJson());
        List<String> prefix = container ? List.of("docker", "exec", "postgres") : List.of();
        vertx.fileSystem().writeFile(file.toString(), deployment.toBuffer())
            .compose(ignored -> PgSupervisorMain.start(vertx, file, prefix))
            .onComplete(context.failing(failure -> context.verify(() -> {
                if (scenario.equals("local") || scenario.equals("container")) {
                    assertInstanceOf(FileSystemException.class, failure);
                } else {
                    assertInstanceOf(IllegalArgumentException.class, failure);
                }
                context.completeNow();
            })));
    }

    @Test void missingFileFailsStartup(Vertx vertx, VertxTestContext context) {
        PgSupervisorMain.start(vertx, directory.resolve("absent.json"), List.of())
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(FileSystemException.class, failure);
                context.completeNow();
            })));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{}", "{\"clusterId\":\"test\",\"unknown\":true}"})
    void invalidDeploymentCannotStart(String text, Vertx vertx, VertxTestContext context) {
        Path file = directory.resolve("node.json");
        vertx.fileSystem().writeFile(file.toString(), Buffer.buffer(text))
            .compose(ignored -> PgSupervisorMain.start(vertx, file, List.of()))
            .onComplete(context.failing(failure -> context.verify(() -> {
                assertInstanceOf(IllegalArgumentException.class, failure);
                context.completeNow();
            })));
    }
}
