package dev.mars.peegeeq.db.consumer;

import dev.mars.peegeeq.api.tracing.TraceCtx;
import dev.mars.peegeeq.api.tracing.TraceContextUtil;
import dev.mars.peegeeq.db.connection.PgConnectionManager;
import dev.mars.peegeeq.db.deadletter.DeadLetterQueueManager;
import io.vertx.core.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * Automates retry and dead-letter-queue processing for consumer group fanout.
 *
 * <p>This service periodically scans {@code outbox_consumer_groups} rows in FAILED
 * status and takes one of two actions:</p>
 * <ul>
 *   <li><strong>Retry</strong>: If {@code retry_count < outbox.max_retries}, reset
 *       the tracking row to PENDING so the consumer group can re-process it.</li>
 *   <li><strong>DLQ</strong>: If {@code retry_count >= outbox.max_retries}, move the
 *       message to the {@code dead_letter_queue} table and mark the tracking row
 *       as DEAD_LETTER.</li>
 * </ul>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-12-01
 * @version 1.0
 */
public class ConsumerGroupRetryService {

    private static final Logger logger = LoggerFactory.getLogger(ConsumerGroupRetryService.class);

    private final PgConnectionManager connectionManager;
    private final DeadLetterQueueManager deadLetterQueueManager;
    private final String serviceId;

    /**
     * Creates a new ConsumerGroupRetryService.
     *
     * @param connectionManager The connection manager for database operations
     * @param deadLetterQueueManager The dead letter queue manager for DLQ operations
     * @param serviceId The service ID for connection tracking
     */
    public ConsumerGroupRetryService(PgConnectionManager connectionManager,
                                     DeadLetterQueueManager deadLetterQueueManager,
                                     String serviceId) {
        this.connectionManager = Objects.requireNonNull(connectionManager, "connectionManager cannot be null");
        this.deadLetterQueueManager = Objects.requireNonNull(deadLetterQueueManager, "deadLetterQueueManager cannot be null");
        this.serviceId = Objects.requireNonNull(serviceId, "serviceId cannot be null");
    }

    /**
     * Result of a retry scan operation.
     */
    public record RetryResult(int retriedCount, int dlqCount) {}

    /**
     * Scans for FAILED consumer group tracking rows and retries those that
     * have not yet exhausted their retry budget.
     *
     * <p>Resets matching rows from FAILED to PENDING and clears error_message.</p>
     *
     * @return Future containing the number of rows retried
     */
    public Future<Integer> retryFailedMessages() {
        TraceCtx trace = TraceCtx.createNew();
        try (var scope = TraceContextUtil.mdcScope(trace)) {
            logger.debug("Starting retry scan for failed consumer group messages");
        }

        String sql = """
            UPDATE outbox_consumer_groups ocg
            SET status = 'PENDING', error_message = NULL
            FROM outbox o
            WHERE ocg.message_id = o.id
              AND ocg.status = 'FAILED'
              AND ocg.retry_count < o.max_retries
            """;

        return connectionManager.withTransaction(serviceId, connection ->
            connection.preparedQuery(sql).execute()
                .map(rows -> {
                    int count = rows.rowCount();
                    try (var innerScope = TraceContextUtil.mdcScope(trace)) {
                        if (count > 0) {
                            logger.info("Retried {} failed consumer group messages (reset to PENDING)", count);
                        } else {
                            logger.debug("No failed consumer group messages eligible for retry");
                        }
                    }
                    return count;
                })
        );
    }

    /**
     * Scans for FAILED consumer group tracking rows that have exhausted their
     * retry budget and moves them to the dead letter queue.
     *
     * The tracking update and dead-letter insert commit together on one connection.
     *
     * @return Future containing the number of rows moved to DLQ
     */
    public Future<Integer> moveExhaustedToDlq() {
        TraceCtx trace = TraceCtx.createNew();
        try (var scope = TraceContextUtil.mdcScope(trace)) {
            logger.debug("Starting DLQ scan for exhausted consumer group messages");
        }

        return connectionManager.withTransaction(serviceId, deadLetterQueueManager::moveExhaustedConsumerGroups)
                .onSuccess(count -> {
                    try (var scope = TraceContextUtil.mdcScope(trace)) {
                        logger.debug("Moved {} exhausted consumer groups to the dead letter queue", count);
                    }
                });
    }

    /**
     * Processes both retry and DLQ in a single scan pass.
     *
     * @return Future containing the combined result
     */
    public Future<RetryResult> processFailedMessages() {
        TraceCtx trace = TraceCtx.createNew();
        try (var scope = TraceContextUtil.mdcScope(trace)) {
            logger.debug("Starting combined retry/DLQ scan");
        }

        return retryFailedMessages()
                .compose(retriedCount -> moveExhaustedToDlq()
                        .map(dlqCount -> {
                            try (var innerScope = TraceContextUtil.mdcScope(trace)) {
                                logger.info("Retry/DLQ scan complete: retried={}, movedToDlq={}",
                                        retriedCount, dlqCount);
                            }
                            return new RetryResult(retriedCount, dlqCount);
                        }));
    }
}
