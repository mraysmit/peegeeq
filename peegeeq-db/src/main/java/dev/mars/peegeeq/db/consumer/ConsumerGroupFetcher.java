package dev.mars.peegeeq.db.consumer;

import dev.mars.peegeeq.api.tracing.TraceCtx;
import dev.mars.peegeeq.api.tracing.TraceContextUtil;
import dev.mars.peegeeq.db.connection.PgConnectionManager;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * Fetches messages for a specific consumer group using FOR UPDATE SKIP LOCKED
 * for concurrent consumer safety.
 * 
 * <p>This service implements the consumer group message fetching logic for the
 * Reference Counting completion tracking mode. It queries messages where the
 * consumer group has not yet processed the message (no row in outbox_consumer_groups,
 * or row is retry-eligible).</p>
 * 
 * <p><strong>Key Behaviors:</strong></p>
 * <ul>
 *   <li>Fetches only messages where this group can still claim delivery</li>
 *   <li>Uses FOR UPDATE SKIP LOCKED for concurrent consumer safety</li>
 *   <li>Returns messages in created_at ASC order (FIFO)</li>
 *   <li>Supports configurable batch size</li>
 * </ul>
 * 
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-11-12
 * @version 1.0
 */
public class ConsumerGroupFetcher {
    private static final Logger logger = LoggerFactory.getLogger(ConsumerGroupFetcher.class);

    private final PgConnectionManager connectionManager;
    private final String serviceId;

    /**
     * Creates a new ConsumerGroupFetcher.
     *
     * @param connectionManager The connection manager for database operations
     * @param serviceId The service ID for connection tracking
     */
    public ConsumerGroupFetcher(PgConnectionManager connectionManager, String serviceId) {
        this.connectionManager = connectionManager;
        this.serviceId = serviceId;
    }

    /**
     * Fetches a batch of messages for the specified consumer group.
     * 
     * <p>This method queries the outbox table for messages that:
     * <ul>
     *   <li>Match the specified topic</li>
     *   <li>Belong to an active subscription for this group</li>
     *   <li>Have status = 'PENDING'</li>
    *   <li>Either have no tracking row for this group, or a retryable tracking row</li>
     * </ul>
     * </p>
     * 
     * <p>The query uses FOR UPDATE SKIP LOCKED to ensure that concurrent consumers
     * within the same group don't fetch the same messages.</p>
     *
     * @param topic The topic to fetch messages from
     * @param groupName The consumer group name
     * @param batchSize Maximum number of messages to fetch
     * @return Future containing list of fetched messages
     */
    public Future<List<OutboxMessage>> fetchMessages(String topic, String groupName, int batchSize) {
        return fetchMessages(topic, groupName, batchSize, null);
    }

    /**
     * Fetches a batch of messages for the specified consumer group, optionally
     * deriving a child span from a parent trace.
     *
     * @param topic The topic to fetch messages from
     * @param groupName The consumer group name
     * @param batchSize Maximum number of messages to fetch
     * @param parentTrace Optional parent trace context; if non-null a child span is created
     * @return Future containing list of fetched messages
     */
    public Future<List<OutboxMessage>> fetchMessages(String topic, String groupName, int batchSize,
                                                     TraceCtx parentTrace) {
        TraceCtx trace = parentTrace != null
                ? parentTrace.childSpan("consumer-group:" + groupName + "/fetch")
                : TraceCtx.createNew();
        try (var scope = TraceContextUtil.mdcScope(trace)) {
            TraceContextUtil.setMDC(TraceContextUtil.MDC_TOPIC, topic);
            TraceContextUtil.setMDC(TraceContextUtil.MDC_CONSUMER_GROUP, groupName);
            logger.debug("Fetching messages for topic='{}', group='{}', batchSize={}", topic, groupName, batchSize);
        }

        return connectionManager.withTransaction(serviceId, connection -> {
            // A shared subscription lock permits concurrent claims on distinct messages.
            // Skip a subscription whose state is changing until the next fetch.
            String sql = """
                WITH candidates AS (
                    SELECT o.id, o.topic, o.payload, o.headers, o.correlation_id, o.message_group,
                           o.created_at, o.required_consumer_groups, o.completed_consumer_groups
                    FROM outbox o
                    INNER JOIN outbox_topic_subscriptions s
                        ON s.topic = o.topic AND s.group_name = $2
                    WHERE o.topic = $1
                      AND s.subscription_status = 'ACTIVE'
                      AND o.status = 'PENDING'
                      AND (s.start_from_message_id IS NULL OR o.id >= s.start_from_message_id)
                      AND (s.start_from_timestamp IS NULL OR o.created_at >= s.start_from_timestamp)
                      AND NOT EXISTS (
                          SELECT 1
                          FROM outbox_consumer_groups cg
                          WHERE cg.message_id = o.id
                            AND cg.group_name = $2
                            AND (cg.status IN ('PROCESSING', 'COMPLETED', 'DEAD_LETTER')
                                 OR (cg.status = 'FAILED' AND cg.retry_count >= o.max_retries))
                      )
                    ORDER BY o.created_at ASC
                    LIMIT $3
                    FOR UPDATE OF o SKIP LOCKED
                    FOR SHARE OF s SKIP LOCKED
                ),
                claims AS (
                    INSERT INTO outbox_consumer_groups (message_id, group_name, status, processed_at)
                    SELECT c.id, $2, 'PROCESSING', $4
                    FROM candidates c
                    ON CONFLICT (message_id, group_name)
                    DO UPDATE SET
                        status = 'PROCESSING',
                        processed_at = $4,
                        error_message = NULL
                    WHERE outbox_consumer_groups.status = 'PENDING'
                       OR (outbox_consumer_groups.status = 'FAILED'
                           AND outbox_consumer_groups.retry_count < (SELECT max_retries FROM outbox
                               WHERE id = EXCLUDED.message_id))
                    RETURNING message_id
                )
                SELECT c.id, c.topic, c.payload, c.headers, c.correlation_id, c.message_group,
                       c.created_at, c.required_consumer_groups, c.completed_consumer_groups
                FROM candidates c
                INNER JOIN claims cl ON cl.message_id = c.id
                ORDER BY c.created_at ASC
                """;

            Tuple params = Tuple.of(topic, groupName, batchSize, OffsetDateTime.now(ZoneOffset.UTC));

            return connection.preparedQuery(sql)
                    .execute(params)
                    .map(rows -> {
                        List<OutboxMessage> messages = new ArrayList<>();
                        for (Row row : rows) {
                            messages.add(mapRowToOutboxMessage(row));
                        }
                        try (var scope = TraceContextUtil.mdcScope(trace)) {
                            logger.debug("Fetched {} messages for topic='{}', group='{}'",
                                    messages.size(), topic, groupName);
                        }
                        return messages;
                    });
        });
    }

    /**
     * Maps a database row to an OutboxMessage object.
     *
     * @param row The database row
     * @return The mapped OutboxMessage
     */
    private OutboxMessage mapRowToOutboxMessage(Row row) {
        // Read OffsetDateTime from database and convert to Instant
        OffsetDateTime createdAtOdt = row.getOffsetDateTime("created_at");

        // Parse JSONB fields - use getJsonObject() for JSONB columns
        JsonObject payload = row.getJsonObject("payload");
        JsonObject headers = row.getJsonObject("headers");

        return OutboxMessage.builder()
                .id(row.getLong("id"))
                .topic(row.getString("topic"))
                .payload(payload)
                .headers(headers)
                .correlationId(row.getString("correlation_id"))
                .messageGroup(row.getString("message_group"))
                .createdAt(createdAtOdt != null ? createdAtOdt.toInstant() : null)
                .requiredConsumerGroups(row.getInteger("required_consumer_groups"))
                .completedConsumerGroups(row.getInteger("completed_consumer_groups"))
                .build();
    }
}

