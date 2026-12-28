package dev.mars.peegeeq.db.setup;

import java.util.concurrent.CompletionException;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import dev.mars.peegeeq.test.categories.TestCategories;
import org.junit.jupiter.api.Tag;

import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
@Tag(TestCategories.CORE)
class PeeGeeQDatabaseSetupServiceLifecycleTest {

    @Test
    void closeShouldCloseSetupWorkerExecutor(Vertx vertx, VertxTestContext ctx) {
        vertx.runOnContext(ignored -> {
            PeeGeeQDatabaseSetupService service = new PeeGeeQDatabaseSetupService();
            WorkerExecutor worker = service.setupWorkerExecutor();

            worker.executeBlocking(() -> "ok", false)
                    .compose(ok -> service.close())
                    .onSuccess(v -> Future.succeededFuture()
                            .compose(closed -> worker.executeBlocking(() -> "after-close", false))
                            .onComplete(ctx.failing(error -> ctx.verify(() -> {
                                Throwable cause = error instanceof CompletionException && error.getCause() != null
                                        ? error.getCause() : error;
                                if (cause instanceof IllegalStateException) {
                                    assertTrue(cause.getMessage() != null && cause.getMessage().contains("close"),
                                            () -> "Unexpected worker failure: " + cause);
                                } else {
                                    assertInstanceOf(RejectedExecutionException.class, cause);
                                }
                                ctx.completeNow();
                            }))))
                    .onFailure(ctx::failNow);
        });
    }

    /** The caller on the service's own Vert.x must receive the close result before that Vert.x shuts down. */
    @Test
    void closeShouldCompleteForCallerOnItsOwnVertx(VertxTestContext ctx) {
        assertNull(Vertx.currentContext(), "The service must create its own Vert.x");
        PeeGeeQDatabaseSetupService service = new PeeGeeQDatabaseSetupService();
        Promise<Void> listenersReady = Promise.promise();

        // A fast close can terminate the caller's event loop between the two listener registrations.
        service.setupWorkerExecutor().executeBlocking(() -> Vertx.currentContext().owner(), false)
                .compose(owner -> listenersReady.future().map(owner))
                .compose(owner -> service.close().map(owner))
                .onSuccess(owner -> ctx.verify(() -> {
                    assertSame(owner, Vertx.currentContext().owner());
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
        listenersReady.complete();
    }

    @Test
    void closeShouldNotCloseExternalVertx(Vertx vertx, VertxTestContext ctx) {
        vertx.runOnContext(v -> {
            PeeGeeQDatabaseSetupService service = new PeeGeeQDatabaseSetupService();

            service.close()
                    .compose(closed -> {
                        Promise<Void> stillUsable = Promise.promise();
                        vertx.runOnContext(c -> stillUsable.complete(null));
                        return stillUsable.future();
                    })
                    .onSuccess(v2 -> ctx.completeNow())
                    .onFailure(ctx::failNow);
        });
    }
}
