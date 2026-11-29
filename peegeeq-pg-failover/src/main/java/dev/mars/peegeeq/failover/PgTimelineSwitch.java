package dev.mars.peegeeq.failover;

import java.util.Objects;

/**
 * One line of PostgreSQL's timeline history: the timeline that ended, the WAL position where the next one began, and
 * the reason PostgreSQL recorded (plan §9.36, OD-82). A promotion ends a timeline, so the history shows every
 * promotion this cluster's data went through. Observed live from the history files, never stored.
 */
public record PgTimelineSwitch(long timeline, PgLsn switchPosition, String reason) {
    public PgTimelineSwitch {
        if (timeline < 1) throw new IllegalArgumentException("A timeline is at least 1");
        Objects.requireNonNull(switchPosition, "switchPosition");
        Objects.requireNonNull(reason, "reason");
    }
}
