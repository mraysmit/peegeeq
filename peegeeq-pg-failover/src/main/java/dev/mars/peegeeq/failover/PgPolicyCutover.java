package dev.mars.peegeeq.failover;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

/**
 * The serving sequence on a writer whose control record holds withdrawn intent:
 * ensure a replication slot for every other member, install the pending policy, confirm it, prepare the
 * grant for its revision, publish {@code SERVING} intent, recheck coverage and activate the matching grant.
 * A resumed first policy can already be confirmed. Reinstall it without removing that confirmation.
 * Bootstrap, takeover and re-join run this sequence. The slot step comes first, so an unbounded slot retention
 * is refused before a policy is installed (plan §9.24, contract 5). A failure at any step stops the
 * sequence; admission stays closed and the control record stays as the failed step left it. The caller
 * logs the failure.
 */
final class PgPolicyCutover {
    enum Failure { OTHER, PUBLICATION, COVERAGE }

    private final PgPrimaryElector elector;
    private final PgFailoverMonitor monitor;
    private volatile Failure failure = Failure.OTHER;

    PgPolicyCutover(PgPrimaryElector elector, PgFailoverMonitor monitor) {
        this.elector = elector;
        this.monitor = monitor;
    }

    static Future<PgControlRecord> serve(PgPrimaryElector elector, PgFailoverMonitor monitor, PgControlRecord held,
                                         PgFailoverMode mode) {
        return new PgPolicyCutover(elector, monitor).serve(held, mode);
    }

    Future<PgControlRecord> serve(PgControlRecord held, PgFailoverMode mode) {
        return monitor.ensureMemberSlots(held)
            .compose(ignored -> monitor.installPendingPolicy(held))
            .compose(ignored -> elector.update(held, confirmedIntent(held.intent())))
            .compose(confirmed -> publishAndActivate(confirmed, mode));
    }

    Future<PgControlRecord> resumeConfirmed(PgControlRecord held, PgFailoverMode mode) {
        return monitor.ensureMemberSlots(held)
            .compose(ignored -> monitor.reinstallFirstPolicy(held))
            .compose(ignored -> publishAndActivate(held, mode));
    }

    Failure failure() {
        return failure;
    }

    private Future<PgControlRecord> publishAndActivate(PgControlRecord confirmed, PgFailoverMode mode) {
        return monitor.prepareWriter(confirmed, mode)
            .compose(prepared -> elector.update(confirmed, servingIntent(confirmed.intent()))
                // Capture only failures before the first attempt to open the grant.
                .andThen(result -> failure = result.failed() ? Failure.PUBLICATION : Failure.OTHER)
                .compose(serving -> monitor.confirmServingCoverage(serving)
                    .andThen(result -> failure = result.failed() ? Failure.COVERAGE : Failure.OTHER)
                    .compose(covered -> monitor.activateWriter(serving, prepared)).map(open -> serving)));
    }

    /** The pending policy becomes the confirmed policy. The phase stays withdrawn. */
    private static JsonObject confirmedIntent(JsonObject intent) {
        JsonObject pending = (JsonObject) intent.remove("pendingDurabilityPolicy");
        return intent.put("durabilityPolicy", pending);
    }

    private static JsonObject servingIntent(JsonObject intent) {
        return intent.put("phase", "SERVING");
    }
}
