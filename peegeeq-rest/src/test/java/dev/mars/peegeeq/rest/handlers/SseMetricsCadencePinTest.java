package dev.mars.peegeeq.rest.handlers;

import dev.mars.peegeeq.rest.config.RestServerConfig;
import dev.mars.peegeeq.rest.support.ControllableSetupService;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.vertx.TestCleanup;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the /sse/metrics cadence contract (metrics-stack remediation step 6, 2026-08-09):
 * <b>jitter is a one-off PHASE offset, never an addition to the period.</b>
 *
 * <p>The defect this locks out: the stream computed
 * {@code intervalMs = interval * 1000 + jitter} and passed THAT as the {@code setPeriodic}
 * period, so a random jitter draw permanently slowed every connection — measured live at
 * 0.52 Hz against a 1 Hz request. The fix passes jitter as {@code setPeriodic}'s initial
 * delay and keeps the period at exactly what the client asked for.
 *
 * <p><b>Why this pin is deterministic where a naive one is flaky:</b> the handler is
 * constructed directly with {@code jitterMs = 5000} — five times the requested 1 s interval.
 * Gaps BETWEEN periodic events are then ~1 s under the fix and ~6 s under the period bug, so
 * a 3.5 s threshold sits wide of both and cannot be crossed by scheduler noise. The first
 * event (the immediate initial send) and the first periodic gap (which legitimately carries
 * the phase offset) are excluded from the assertion.
 *
 * <p>Classification: CORE — {@link ControllableSetupService#defaults()} reports zero setups,
 * so the collection is JVM-only; no database, no containers.
 */
@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class SseMetricsCadencePinTest {

    private static final Logger logger = LoggerFactory.getLogger(SseMetricsCadencePinTest.class);

    /** Wide of both worlds: fixed ~1000 ms, period-bug ~6000 ms. */
    private static final long MAX_PERIODIC_GAP_MS = 3_500;
    private static final int EVENTS_NEEDED = 4; // initial + 3 periodic → 2 pure-period gaps

    @Test
    void jitterOffsetsThePhaseNotThePeriod(Vertx vertx, VertxTestContext testContext) {
        RestServerConfig.MonitoringConfig config = new RestServerConfig.MonitoringConfig(
            1000,   // maxConnections
            10,     // maxConnectionsPerIp
            1,      // defaultIntervalSeconds
            1,      // minIntervalSeconds
            60,     // maxIntervalSeconds
            300_000, // idleTimeoutMs
            5_000,  // cacheTtlMs
            5_000   // jitterMs — 5x the interval, so a period-added jitter CANNOT hide
        );
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SystemMonitoringHandler handler = new SystemMonitoringHandler(
            ControllableSetupService.defaults(), vertx, config, registry);

        Router router = Router.router(vertx);
        router.get("/sse/metrics").handler(handler::handleSSEMetrics);
        HttpServer server = vertx.createHttpServer().requestHandler(router);
        HttpClient client = vertx.createHttpClient();
        Future.succeededFuture()
            .compose(v -> server.listen(0))
            .compose(listening -> client.request(HttpMethod.GET, listening.actualPort(), "localhost",
                "/sse/metrics?interval=1"))
            .compose(HttpClientRequest::send)
            .compose(this::readMetricsTimes)
            .timeout(25, TimeUnit.SECONDS)
            .transform(TestCleanup.cleanup(
                client::close,
                () -> {
                    handler.close();
                    return Future.succeededFuture();
                },
                server::close,
                () -> {
                    registry.close();
                    return Future.succeededFuture();
                }))
            .onSuccess(times -> testContext.verify(() -> {
                // Exclude the initial send and first periodic tick, which includes the phase offset.
                for (int i = 2; i < EVENTS_NEEDED; i++) {
                    long gapMs = (times.get(i) - times.get(i - 1)) / 1_000_000L;
                    logger.info("periodic gap {}: {} ms", i - 1, gapMs);
                    assertTrue(gapMs <= MAX_PERIODIC_GAP_MS,
                        "Periodic gap of " + gapMs + " ms against a requested 1000 ms interval."
                            + " Jitter must apply only to the initial delay.");
                }
                testContext.completeNow();
            }))
            .onFailure(testContext::failNow);
    }

    private Future<List<Long>> readMetricsTimes(HttpClientResponse response) {
        assertEquals(200, response.statusCode());
        assertEquals("text/event-stream", response.getHeader("Content-Type"));
        Promise<List<Long>> received = Promise.promise();
        List<Long> times = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        response.exceptionHandler(received::tryFail);
        response.endHandler(v -> received.tryFail(new AssertionError("Stream ended before four metrics events")));
        response.handler(chunk -> {
            buffer.append(chunk.toString());
            int end;
            while ((end = buffer.indexOf("\n\n")) != -1) {
                String frame = buffer.substring(0, end);
                buffer.delete(0, end + 2);
                if (frame.startsWith("event: metrics\n")) {
                    times.add(System.nanoTime());
                    if (times.size() == EVENTS_NEEDED) {
                        received.tryComplete(List.copyOf(times));
                        return;
                    }
                }
            }
        });
        return received.future();
    }
}
