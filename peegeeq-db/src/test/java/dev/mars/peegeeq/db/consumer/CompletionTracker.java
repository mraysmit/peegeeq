package dev.mars.peegeeq.db.consumer;

import dev.mars.peegeeq.api.tracing.TraceCtx;
import dev.mars.peegeeq.api.tracing.TraceContextUtil;
import dev.mars.peegeeq.db.connection.PgConnectionManager;
import io.vertx.core.Future;
import io.vertx.sqlclient.Tuple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * TEST FIXTURE: drives message completion for consumer groups in Reference Counting mode.
 *
 * <p>Relocated from src/main 2026-08-09 (metrics-stack review backlog): no production code
 * ever constructed this class — the REFERENCE_COUNTING write path has no production writer —
 * but six integration/performance suites use it to drive completions while testing the
 * components that READ completion state (fetcher, retry, cleanup). Its
 * {@code peegeeq.completions.total} meter was deleted with the move. If a production
 * consumer ever writes reference-counted completions, that implementation belongs in
 * src/main with its own tests; do not promote this fixture silently.
 *
 * <p>The completion protocol:
 * <ul>
 *   <li>Updating the outbox_consumer_groups tracking row status to COMPLETED</li>
 *   <li>Incrementing the outbox.completed_consumer_groups counter</li>
 *   <li>Marking the message as eligible for cleanup when all groups complete</li>
 * </ul>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-11-12
 * @version 1.0
 */
public class CompletionTracker {
    private static final Logger logger = LoggerFactory.getLogger(CompletionTracker.class);

    private final PgConnectionManager connectionManager;
    private final String serviceId;

    /**
     * Creates a new CompletionTracker.
     *
     * @param connectionManager The connection manager for database operations
     * @param serviceId The service ID for connection tracking
     */
    public CompletionTracker(PgConnectionManager connectionManager, String serviceId) {
        this.connectionManager = connectionManager;
        this.serviceId = serviceId;
    }

    /**
     * Marks a message as completed for the specified consumer group.
     * 
     * <p>This method performs the following operations atomically:
     * <ol>
     *   <li>Creates or updates the tracking row in outbox_consumer_groups to COMPLETED</li>
     *   <li>Increments the completed_consumer_groups counter in outbox table</li>
     *   <li>Updates the message status to COMPLETED if all groups have finished</li>
     * </ol>
     * </p>
     * 
     * <p><strong>Concurrency:</strong> Uses INSERT ... ON CONFLICT to handle concurrent
     * completion attempts safely.</p>
     *
     * @param messageId The message ID to mark as completed
     * @param groupName The consumer group name
     * @param topic The topic name (for logging and validation)
     * @return Future that completes when the operation is done
     */
    public Future<Void> markCompleted(Long messageId, String groupName, String topic) {
        return markCompleted(messageId, groupName, topic, null);
    }

    /**
     * Marks a message as completed for the specified consumer group, using a child span
     * derived from the parent trace for fan-out trace propagation.
     *
     * @param messageId The message ID to mark as completed
     * @param groupName The consumer group name
     * @param topic The topic name (for logging and validation)
     * @param parentTrace The parent trace context from the processing span, or null for a root trace
     * @return Future that completes when the operation is done
     */
    public Future<Void> markCompleted(Long messageId, String groupName, String topic, TraceCtx parentTrace) {
        TraceCtx trace = parentTrace != null
                ? parentTrace.childSpan("consumer-group:" + groupName + "/complete")
                : TraceCtx.createNew();
        try (var scope = TraceContextUtil.mdcScope(trace)) {
            TraceContextUtil.setMDC(TraceContextUtil.MDC_TOPIC, topic);
            TraceContextUtil.setMDC(TraceContextUtil.MDC_CONSUMER_GROUP, groupName);
            TraceContextUtil.setMDC(TraceContextUtil.MDC_MESSAGE_ID, String.valueOf(messageId));
            logger.debug("Marking message {} as completed for group '{}' on topic '{}'",
                    messageId, groupName, topic);
        }

        return connectionManager.withTransaction(serviceId, connection -> {
            String validateSql = """
                SELECT 1
                FROM outbox o
                JOIN outbox_topic_subscriptions s
                  ON s.topic = o.topic
                 AND s.group_name = $2
                 AND s.subscription_status = 'ACTIVE'
                WHERE o.id = $1
                  AND o.topic = $3
                LIMIT 1
                """;

            Tuple validateParams = Tuple.of(messageId, groupName, topic);

            return connection.preparedQuery(validateSql)
                    .execute(validateParams)
                    .compose(validateResult -> {
                        if (validateResult.size() == 0) {
                            String message = String.format(
                                    "Cannot mark completed: no ACTIVE subscription for topic='%s' and group='%s' (messageId=%d)",
                                    topic, groupName, messageId);
                            try (var innerScope = TraceContextUtil.mdcScope(trace)) {
                                logger.warn(message);
                            }
                            return Future.failedFuture(new IllegalArgumentException(message));
                        }

            // Step 1: Insert or update tracking row to COMPLETED
            String insertTrackingSql = """
                INSERT INTO outbox_consumer_groups (message_id, group_name, status, processed_at)
                VALUES ($1, $2, 'COMPLETED', $3)
                ON CONFLICT (message_id, group_name)
                DO UPDATE SET
                    status = 'COMPLETED',
                    processed_at = $3
                WHERE outbox_consumer_groups.status != 'COMPLETED'
                """;

            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            Tuple trackingParams = Tuple.of(messageId, groupName, now);

                        return connection.preparedQuery(insertTrackingSql)
                                .execute(trackingParams)
                                .compose(trackingResult -> {
                                    int rowsAffected = trackingResult.rowCount();
                                    if (rowsAffected == 0) {
                                        try (var innerScope = TraceContextUtil.mdcScope(trace)) {
                                            logger.debug("Message {} already completed for group '{}' (idempotent)",
                                                    messageId, groupName);
                                        }
                                        return Future.succeededFuture((Void) null);
                                    }

                                    // Step 2: Increment completed_consumer_groups counter
                                    String updateCounterSql = """
                                        UPDATE outbox
                                        SET completed_consumer_groups = completed_consumer_groups + 1,
                                            status = CASE
                                                WHEN completed_consumer_groups + 1 >= required_consumer_groups
                                                THEN 'COMPLETED'
                                                ELSE status
                                            END,
                                            processed_at = CASE
                                                WHEN completed_consumer_groups + 1 >= required_consumer_groups
                                                THEN $2
                                                ELSE processed_at
                                            END
                                        WHERE id = $1
                                          AND completed_consumer_groups < required_consumer_groups
                                        RETURNING id, completed_consumer_groups, required_consumer_groups, status
                                        """;

                                    Tuple counterParams = Tuple.of(messageId, now);

                                    return connection.preparedQuery(updateCounterSql)
                                            .execute(counterParams)
                                            .map(counterResult -> {
                                                if (counterResult.size() > 0) {
                                                    var row = counterResult.iterator().next();
                                                    int completed = row.getInteger("completed_consumer_groups");
                                                    int required = row.getInteger("required_consumer_groups");
                                                    String status = row.getString("status");

                                                    try (var innerScope = TraceContextUtil.mdcScope(trace)) {
                                                        logger.debug("Message {} completion: {}/{} groups completed, status={}",
                                                                messageId, completed, required, status);

                                                        if (status.equals("COMPLETED")) {
                                                            logger.info("Message {} fully completed - all {} groups finished",
                                                                    messageId, required);
                                                        }
                                                    }
                                                } else {
                                                    try (var innerScope = TraceContextUtil.mdcScope(trace)) {
                                                        logger.debug("Message {} counter already at max (idempotent)", messageId);
                                                    }
                                                }
                                                return null;
                                            });
                                });
                    });
        }).mapEmpty();
    }

    /**
     * Marks a message as failed for the specified consumer group.
     * 
     * <p>This method updates the tracking row status to FAILED but does NOT
     * increment the completion counter. Failed messages can be retried.</p>
     *
     * @param messageId The message ID to mark as failed
     * @param groupName The consumer group name
     * @param topic The topic name (for logging)
     * @param errorMessage The error message describing the failure
     * @return Future that completes when the operation is done
     */
    public Future<Void> markFailed(Long messageId, String groupName, String topic, String errorMessage) {
        return markFailed(messageId, groupName, topic, errorMessage, null);
    }

    /**
     * Marks a message as failed for the specified consumer group, using a child span
     * derived from the parent trace for fan-out trace propagation.
     *
     * @param messageId The message ID to mark as failed
     * @param groupName The consumer group name
     * @param topic The topic name (for logging)
     * @param errorMessage The error message describing the failure
     * @param parentTrace The parent trace context from the processing span, or null for a root trace
     * @return Future that completes when the operation is done
     */
    public Future<Void> markFailed(Long messageId, String groupName, String topic, String errorMessage,
                                   TraceCtx parentTrace) {
        TraceCtx trace = parentTrace != null
                ? parentTrace.childSpan("consumer-group:" + groupName + "/failed")
                : TraceCtx.createNew();
        try (var scope = TraceContextUtil.mdcScope(trace)) {
            TraceContextUtil.setMDC(TraceContextUtil.MDC_TOPIC, topic);
            TraceContextUtil.setMDC(TraceContextUtil.MDC_CONSUMER_GROUP, groupName);
            TraceContextUtil.setMDC(TraceContextUtil.MDC_MESSAGE_ID, String.valueOf(messageId));
            logger.warn("Marking message {} as failed for group '{}' on topic '{}': {}",
                    messageId, groupName, topic, errorMessage);
        }

        return connectionManager.withTransaction(serviceId, connection -> {
                        String validateSql = """
                                SELECT 1
                                FROM outbox o
                                JOIN outbox_topic_subscriptions s
                                    ON s.topic = o.topic
                                 AND s.group_name = $2
                                 AND s.subscription_status = 'ACTIVE'
                                WHERE o.id = $1
                                    AND o.topic = $3
                                LIMIT 1
                                """;

            String sql = """
                INSERT INTO outbox_consumer_groups (message_id, group_name, status, processed_at, error_message)
                VALUES ($1, $2, 'FAILED', $3, $4)
                ON CONFLICT (message_id, group_name)
                DO UPDATE SET
                    status = 'FAILED',
                    processed_at = $3,
                    error_message = $4,
                    retry_count = outbox_consumer_groups.retry_count + 1
                WHERE outbox_consumer_groups.status != 'COMPLETED'
                """;

            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            Tuple validateParams = Tuple.of(messageId, groupName, topic);
            Tuple params = Tuple.of(messageId, groupName, now, errorMessage);

            return connection.preparedQuery(validateSql)
                    .execute(validateParams)
                    .compose(validateResult -> {
                        if (validateResult.size() == 0) {
                            String message = String.format(
                                    "Cannot mark failed: no ACTIVE subscription for topic='%s' and group='%s' (messageId=%d)",
                                    topic, groupName, messageId);
                            try (var innerScope = TraceContextUtil.mdcScope(trace)) {
                                logger.warn(message);
                            }
                            return Future.failedFuture(new IllegalArgumentException(message));
                        }

                        return connection.preparedQuery(sql)
                                .execute(params)
                                .map(result -> {
                                    if (result.rowCount() == 0) {
                                        try (var innerScope = TraceContextUtil.mdcScope(trace)) {
                                            logger.debug("Ignoring failed mark for message {} group '{}' because it is already COMPLETED",
                                                    messageId, groupName);
                                        }
                                        return null;
                                    }
                                    try (var innerScope = TraceContextUtil.mdcScope(trace)) {
                                        logger.debug("Marked message {} as failed for group '{}'", messageId, groupName);
                                    }
                                    return null;
                                });
                    });
        }).mapEmpty();
    }

}
