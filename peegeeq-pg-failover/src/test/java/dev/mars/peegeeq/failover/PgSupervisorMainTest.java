package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.FileSystemException;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class PgSupervisorMainTest {
    @TempDir Path directory;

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
