package dev.mars.peegeeq.db.consumer;

import dev.mars.peegeeq.db.connection.PgConnectionManager;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fetches messages per-partition in offset order for OFFSET_WATERMARK
 * completion tracking mode.
 *
 * <p>Key responsibilities:</p>
 * <ul>
 *   <li>Fetches messages with id > committed_offset for a specific partition</li>
 *   <li>Respects batch size limits</li>
 *   <li>Stops before the first locked row or unresolved insert</li>
 *   <li>Sets pending_offset after fetch for crash recovery tracking</li>
 *   <li>Rejects stale-generation fetches (generation fencing)</li>
 * </ul>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-04-12
 * @version 1.0
 */
public class PartitionedFetcher {

    private static final Logger logger = LoggerFactory.getLogger(PartitionedFetcher.class);

    private final PgConnectionManager connectionManager;
    private final String serviceId;

    private record FetchRange(long committed, long upper) {}
    private record SequenceSample(String source, long upper, Set<String> writers, long settled) {}

    // All partitions in this schema share a sequence. Keep one observation so
    // overlapping writers cannot starve a completed range on every poll.
    private final AtomicReference<SequenceSample> observation = new AtomicReference<>();

    public PartitionedFetcher(PgConnectionManager connectionManager, String serviceId) {
        this.connectionManager = Objects.requireNonNull(connectionManager, "connectionManager cannot be null");
        this.serviceId = Objects.requireNonNull(serviceId, "serviceId cannot be null");
    }

    /**
     * Fetches a batch of messages for a specific partition, starting after the
     * committed offset. Only the ordered prefix can advance the offset.
     *
     * @param topic The topic name
     * @param groupName The consumer group name
     * @param partitionKey The partition key (message_group or '__default__')
     * @param batchSize Maximum number of messages to return
     * @param generation The current rebalance generation for fencing
     * @return Future containing the fetched messages in id order
     */
    public Future<List<OutboxMessage>> fetch(String topic, String groupName,
                                              String partitionKey, int batchSize,
                                              int generation) {
        return connectionManager.withTransaction(serviceId, conn ->
                getFetchRange(conn, topic, groupName, partitionKey, generation)
                        .compose(range -> {
                            if (range == null) {
                                // Generation mismatch or no offset row fenced
                                logger.debug("Fetch fenced: topic={}, group={}, partition={}, gen={}",
                                        topic, groupName, partitionKey, generation);
                                return Future.succeededFuture(List.<OutboxMessage>of());
                            }
                            if (range.upper() <= range.committed()) {
                                return Future.succeededFuture(List.<OutboxMessage>of());
                            }
                            return fetchMessages(conn, topic, partitionKey, range, batchSize)
                                    .compose(messages -> {
                                        if (messages.isEmpty()) {
                                            return Future.succeededFuture(messages);
                                        }
                                        long lastId = messages.get(messages.size() - 1).getId();
                                        return setPendingOffset(conn, topic, groupName, partitionKey, lastId, generation)
                                                .map(v -> messages);
                                    });
                        })
        );
    }

    /**
     * BIGSERIAL assigns IDs before commit. The statement snapshot fixes an upper
     * bound before pg_locks is read. A transaction that allocated an earlier ID
     * still holds its sequence lock or has finished. A separate READ COMMITTED
     * statement below sees the commits that finished during this observation.
     */
    private Future<FetchRange> getFetchRange(SqlConnection conn, String topic, String groupName,
                                              String partitionKey, int generation) {
        String sql = """
            SELECT p.committed_offset, (SELECT max(id) FROM outbox) AS upper_id,
                   current_setting('transaction_isolation') AS isolation_level,
                   s.seqcache = 1 AND s.seqincrement = 1 AND NOT s.seqcycle AS ordered_ids,
                   concat_ws('/', pg_postmaster_start_time(), d.oid, s.seqrelid) AS source,
                   ARRAY(
                       SELECT CASE WHEN l.pid IS NULL THEN 'prepared' ELSE l.virtualtransaction END
                       FROM pg_catalog.pg_locks l
                       WHERE l.database = d.oid AND l.relation = s.seqrelid
                         AND l.locktype = 'relation' AND l.mode = 'RowExclusiveLock' AND l.granted
                   ) AS writers
            FROM outbox_partition_offsets p
            JOIN pg_catalog.pg_database d ON d.datname = current_database()
            LEFT JOIN pg_catalog.pg_sequence s
                ON s.seqrelid = pg_get_serial_sequence('outbox', 'id')::regclass
            WHERE p.topic = $1 AND p.group_name = $2 AND p.partition_key = $3 AND p.generation = $4
            FOR UPDATE OF p SKIP LOCKED
            """;
        // Read before sending the query. A concurrent poll can only publish a
        // newer observation, never supply a later bound to this lock snapshot.
        SequenceSample previous = observation.getAcquire();
        return conn.preparedQuery(sql)
                .execute(Tuple.of(topic, groupName, partitionKey, generation))
                .map(rows -> {
                    if (rows.size() == 0) {
                        return null;
                    }
                    Row row = rows.iterator().next();
                    if (!Boolean.TRUE.equals(row.getBoolean("ordered_ids"))
                            || !"read committed".equals(row.getString("isolation_level"))) {
                        throw new IllegalStateException(
                                "Partitioned fetch requires READ COMMITTED and an ascending outbox ID sequence with CACHE 1");
                    }
                    Long upper = row.getLong("upper_id");
                    long settled = settledUpper(previous, row.getString("source"), upper == null ? 0 : upper,
                            Set.copyOf(List.of(row.getArrayOfStrings("writers"))));
                    return new FetchRange(row.getLong("committed_offset"), settled);
                });
    }

    private long settledUpper(SequenceSample previous, String source, long upper, Set<String> writers) {
        boolean sameSource = previous != null && previous.source().equals(source);
        long settled;
        if (writers.isEmpty()) {
            settled = upper;
        } else if (writers.contains("prepared")
                || (sameSource && !Collections.disjoint(previous.writers(), writers))) {
            // A prepared transaction can change its virtual transaction ID.
            // Keep the old observation until every earlier writer has finished.
            return sameSource ? Math.min(previous.settled(), upper) : 0;
        } else {
            // New writers allocated IDs after the earlier snapshot. Its upper
            // bound is now safe for every partition, including subsequent polls.
            settled = sameSource ? Math.min(previous.upper(), upper) : 0;
        }
        observation.compareAndSet(previous, new SequenceSample(source, upper, writers, settled));
        return settled;
    }

    private Future<List<OutboxMessage>> fetchMessages(SqlConnection conn, String topic,
                                                       String partitionKey, FetchRange range,
                                                       int batchSize) {
        // Keep the ordered candidate IDs even when the lock attempt skips a row.
        // Otherwise the last ID in the batch can silently acknowledge a gap.
        boolean isDefault = "__default__".equals(partitionKey);
        String sql = """
            WITH batch AS MATERIALIZED (
                SELECT id FROM outbox
                WHERE topic = $1 AND id > $2 AND id <= $3
                  AND status IN ('PENDING', 'PROCESSING') AND %s
                ORDER BY id LIMIT $4
            ), locked AS (
                SELECT o.id, o.topic, o.payload, o.headers, o.correlation_id,
                       o.message_group, o.created_at, o.required_consumer_groups,
                       o.completed_consumer_groups
                FROM batch b JOIN outbox o ON o.id = b.id
                WHERE o.topic = $1 AND o.status IN ('PENDING', 'PROCESSING') AND %s
                ORDER BY o.id FOR UPDATE OF o SKIP LOCKED
            )
            SELECT l.* FROM batch b LEFT JOIN locked l ON l.id = b.id ORDER BY b.id
            """.formatted(isDefault ? "message_group IS NULL" : "message_group = $5",
                          isDefault ? "o.message_group IS NULL" : "o.message_group = $5");
        Tuple params = Tuple.of(topic, range.committed(), range.upper(), batchSize);
        if (!isDefault) {
            params.addString(partitionKey);
        }
        return conn.preparedQuery(sql).execute(params).map(rows -> {
            List<OutboxMessage> messages = new ArrayList<>();
            for (Row row : rows) {
                if (row.getLong("id") == null) {
                    break;
                }
                messages.add(mapRow(row));
            }
            return messages;
        });
    }

    /**
     * Sets the pending_offset for a partition after a successful fetch.
     */
    private Future<Void> setPendingOffset(SqlConnection conn, String topic, String groupName,
                                           String partitionKey, long lastFetchedId, int generation) {
        String sql = """
            UPDATE outbox_partition_offsets
            SET pending_offset = $4, pending_since = $5
            WHERE topic = $1 AND group_name = $2 AND partition_key = $3 AND generation = $6
            """;
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return conn.preparedQuery(sql)
                .execute(Tuple.of(topic, groupName, partitionKey, lastFetchedId, now, generation))
                .map(rows -> (Void) null);
    }

    private OutboxMessage mapRow(Row row) {
        return OutboxMessage.builder()
                .id(row.getLong("id"))
                .topic(row.getString("topic"))
                .payload(row.get(JsonObject.class, row.getColumnIndex("payload")))
                .headers(row.get(JsonObject.class, row.getColumnIndex("headers")))
                .correlationId(row.getString("correlation_id"))
                .messageGroup(row.getString("message_group"))
                .createdAt(row.getOffsetDateTime("created_at") != null
                        ? row.getOffsetDateTime("created_at").toInstant() : null)
                .requiredConsumerGroups(row.getInteger("required_consumer_groups"))
                .completedConsumerGroups(row.getInteger("completed_consumer_groups"))
                .build();
    }
}
