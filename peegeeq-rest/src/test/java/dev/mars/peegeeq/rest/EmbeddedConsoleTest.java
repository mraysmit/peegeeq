package dev.mars.peegeeq.rest;

import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.rest.support.ControllableSetupService;
import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class EmbeddedConsoleTest {
    private String deploymentId;
    private WebClient client;

    @AfterEach
    void tearDown(Vertx vertx, VertxTestContext context) {
        if (client != null) client.close();
        (deploymentId == null ? Future.<Void>succeededFuture() : vertx.undeploy(deploymentId))
            .onSuccess(v -> context.completeNow())
            .onFailure(context::failNow);
    }

    @Test
    void consoleServesAllLinkedAssets(Vertx vertx, VertxTestContext context) {
        var config = new RestServerConfig(0, RestServerConfig.MonitoringConfig.defaults(), List.of("*"));
        var server = new PeeGeeQRestServer(config, ControllableSetupService.defaults());
        client = WebClient.create(vertx);
        vertx.deployVerticle(server)
            .compose(id -> {
                deploymentId = id;
                return client.get(server.actualPort(), "127.0.0.1", "/ui/").send();
            })
            .compose(page -> {
                assertEquals(200, page.statusCode());
                var paths = Pattern.compile("(?:src|href)=\"([^\"]+)\"")
                    .matcher(page.bodyAsString()).results().map(match -> match.group(1)).toList();
                assertTrue(paths.stream().anyMatch(path -> path.endsWith(".js")), page.bodyAsString());
                assertTrue(paths.stream().anyMatch(path -> path.endsWith(".css")), page.bodyAsString());
                return Future.all(paths.stream().map(path -> {
                    assertTrue(path.startsWith("/ui/"), path);
                    return client.get(server.actualPort(), "127.0.0.1", path).send()
                        .map(asset -> {
                            assertEquals(200, asset.statusCode(), path);
                            assertFalse(asset.getHeader("content-type").contains("text/html"), path);
                            assertTrue(asset.body().length() > 0, path);
                            return path;
                        });
                }).toList());
            })
            .onSuccess(v -> context.completeNow())
            .onFailure(context::failNow);
    }
}
