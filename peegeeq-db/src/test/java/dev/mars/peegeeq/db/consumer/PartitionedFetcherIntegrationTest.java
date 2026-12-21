package dev.mars.peegeeq.db.consumer;

import dev.mars.peegeeq.test.PostgreSQLTestConstants;
import dev.mars.peegeeq.db.BaseIntegrationTest;
import dev.mars.peegeeq.db.config.PgConnectionConfig;
import dev.mars.peegeeq.db.config.PgPoolConfig;
import dev.mars.peegeeq.db.connection.PgConnectionManager;
import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgException;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link PartitionedFetcher}.
 *
 * <p>Tests message fetching per-partition in offset order, batch limiting,
 * generation fencing, ordered delivery under contention, pending offset tracking,
 * and crash recovery semantics against a real PostgreSQL instance.</p>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-04-12
 * @version 1.0
 */
@Tag(TestCategories.INTEGRATION)
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(value = "partitioned-fetcher-database", mode = ResourceAccessMode.READ_WRITE)
public class PartitionedFetcherIntegrationTest extends BaseIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(PartitionedFetcherIntegrationTest.class);

    private PgConnectionManager connectionManager;
    private PartitionedFetcher fetcher;
    private PartitionedOffsetManager offsetManager;

    @BeforeEach
    public void setUp(VertxTestContext testContext) {
        // super.setUpBaseIntegration(); // Removed: JUnit 5 automatically executes @BeforeEach from superclasses

        connectionManager = new PgConnectionManager(manager.getVertx(), null);

        PostgreSQLContainer postgres = getPostgres();
        PgConnectionConfig connectionConfig = new PgConnectionConfig.Builder()
                .host(postgres.getHost())
                .port(postgres.getFirstMappedPort())
                .database(postgres.getDatabaseName())
                .username(postgres.getUsername())
                .password(postgres.getPassword())
                .schema(PostgreSQLTestConstants.TEST_SCHEMA)
                .build();

        PgPoolConfig poolConfig = new PgPoolConfig.Builder()
                .maxSize(3)
                .shared(false)
                .idleTimeout(Duration.ofSeconds(2))
                .connectionTimeout(Duration.ofSeconds(5))
                .build();

        connectionManager.getOrCreateReactivePool("peegeeq-main", connectionConfig, poolConfig);

        fetcher = new PartitionedFetcher(connectionManager, "peegeeq-main");
        offsetManager = new PartitionedOffsetManager(connectionManager, "peegeeq-main");

        testContext.completeNow();
    }

    @AfterEach
    void tearDown(VertxTestContext testContext) {
        if (connectionManager != null) {
            connectionManager.close().onSuccess(v -> testContext.completeNow()).onFailure(testContext::failNow);
        } else {
            testContext.completeNow();
        }
    }

    // ========================================================================
    // Test 3.1: Fetch Returns Messages in ID Order
    // 10 messages inserted  fetch returns ids in ascending order.
    // ========================================================================

    @Test
    public void testFetch_returnsMessagesInIdOrder(VertxTestContext testContext) {
        logger.info("=== TEST: testFetch_returnsMessagesInIdOrder STARTED ===");

        String topic = "test-order-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                // Insert 10 messages sequentially to guarantee id ordering
                .compose(v -> insertMessages(topic, partition, 10))
                // Initialize offset at 0 for this partition
                .compose(ids -> {
                    return offsetManager.initializeOffset(topic, groupName, partition, generation)
                            .map(o -> ids);
                })
                .compose(ids -> fetcher.fetch(topic, groupName, partition, 100, generation)
                        .map(messages -> {
                            assertEquals(10, messages.size(), "Must return all 10 messages");
                            // Verify ascending id order
                            List<Long> fetchedIds = messages.stream()
                                    .map(OutboxMessage::getId)
                                    .collect(Collectors.toList());
                            for (int i = 1; i < fetchedIds.size(); i++) {
                                assertTrue(fetchedIds.get(i) > fetchedIds.get(i - 1),
                                        "IDs must be strictly ascending: " + fetchedIds);
                            }
                            return (Void) null;
                        }))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetch_returnsMessagesInIdOrder COMPLETED ===");
    }

    // ========================================================================
    // Test 3.2: Fetch Starts After Committed Offset
    // Offset committed at id 5  fetch returns only messages with id > 5.
    // ========================================================================

    @Test
    public void testFetch_startsAfterCommittedOffset(VertxTestContext testContext) {
        logger.info("=== TEST: testFetch_startsAfterCommittedOffset STARTED ===");

        String topic = "test-offset-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, partition, 10))
                .compose(ids -> {
                    // Initialize offset then commit at the 5th message id
                    long fifthId = ids.get(4);
                    return offsetManager.initializeOffset(topic, groupName, partition, generation)
                            .compose(o -> offsetManager.commitOffset(topic, groupName, partition, fifthId, generation))
                            .map(committed -> ids);
                })
                .compose(ids -> {
                    long fifthId = ids.get(4);
                    return fetcher.fetch(topic, groupName, partition, 100, generation)
                            .map(messages -> {
                                assertEquals(5, messages.size(), "Must return 5 messages after offset");
                                // All returned message ids must be > fifthId
                                for (OutboxMessage msg : messages) {
                                    assertTrue(msg.getId() > fifthId,
                                            "Message id " + msg.getId() + " must be > committed offset " + fifthId);
                                }
                                return (Void) null;
                            });
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetch_startsAfterCommittedOffset COMPLETED ===");
    }

    // ========================================================================
    // Test 3.3: Fetch Respects Batch Size
    // 20 messages, batchSize=5  returns exactly 5.
    // ========================================================================

    @Test
    public void testFetch_respectsBatchSize(VertxTestContext testContext) {
        logger.info("=== TEST: testFetch_respectsBatchSize STARTED ===");

        String topic = "test-batch-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, partition, 20))
                .compose(ids -> offsetManager.initializeOffset(topic, groupName, partition, generation))
                .compose(o -> fetcher.fetch(topic, groupName, partition, 5, generation))
                .map(messages -> {
                    assertEquals(5, messages.size(), "Must return exactly 5 messages");
                    return (Void) null;
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetch_respectsBatchSize COMPLETED ===");
    }

    // ========================================================================
    // Test 3.4: Fetch Only Matching Partition
    // Messages in partition A and B  fetch(A) returns only A's messages.
    // ========================================================================

    @Test
    public void testFetch_onlyMatchingPartition(VertxTestContext testContext) {
        logger.info("=== TEST: testFetch_onlyMatchingPartition STARTED ===");

        String topic = "test-partition-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, "part-A", 5))
                .compose(aIds -> insertMessages(topic, "part-B", 5).map(bIds -> aIds))
                .compose(aIds -> {
                    return offsetManager.initializeOffset(topic, groupName, "part-A", generation)
                            .compose(o -> offsetManager.initializeOffset(topic, groupName, "part-B", generation))
                            .map(o -> aIds);
                })
                .compose(aIds -> fetcher.fetch(topic, groupName, "part-A", 100, generation)
                        .map(messages -> {
                            assertEquals(5, messages.size(), "Must return only part-A messages");
                            for (OutboxMessage msg : messages) {
                                assertEquals("part-A", msg.getMessageGroup(),
                                        "All messages must belong to part-A");
                            }
                            return (Void) null;
                        }))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetch_onlyMatchingPartition COMPLETED ===");
    }

    // ========================================================================
    // Test 3.5: Fetch NULL Message Group Uses __default__ Partition
    // Messages with NULL message_group  fetchable via '__default__' partition.
    // ========================================================================

    @Test
    public void testFetch_nullMessageGroup_usesDefault(VertxTestContext testContext) {
        logger.info("=== TEST: testFetch_nullMessageGroup_usesDefault STARTED ===");

        String topic = "test-null-grp-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessagesNullGroup(topic, 3))
                .compose(ids -> offsetManager.initializeOffset(topic, groupName, "__default__", generation)
                        .map(o -> ids))
                .compose(ids -> fetcher.fetch(topic, groupName, "__default__", 100, generation)
                        .map(messages -> {
                            assertEquals(3, messages.size(), "Must return 3 null-group messages");
                            for (OutboxMessage msg : messages) {
                                assertNull(msg.getMessageGroup(),
                                        "message_group must be null for __default__ partition");
                            }
                            return (Void) null;
                        }))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetch_nullMessageGroup_usesDefault COMPLETED ===");
    }

    // ========================================================================
    // Test 3.6: Fetch Sets Pending Offset
    // After fetch, pending_offset = last fetched message id.
    // ========================================================================

    @Test
    public void testFetch_setsPendingOffset(VertxTestContext testContext) {
        logger.info("=== TEST: testFetch_setsPendingOffset STARTED ===");

        String topic = "test-pending-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, partition, 5))
                .compose(ids -> offsetManager.initializeOffset(topic, groupName, partition, generation)
                        .map(o -> ids))
                .compose(ids -> fetcher.fetch(topic, groupName, partition, 3, generation)
                        .map(messages -> {
                            long lastFetchedId = messages.get(messages.size() - 1).getId();
                            return lastFetchedId;
                        }))
                .compose(lastFetchedId -> offsetManager.getOffset(topic, groupName, partition)
                        .map(opt -> {
                            assertTrue(opt.isPresent(), "Offset row must exist");
                            PartitionOffset offset = opt.orElseThrow();
                            assertNotNull(offset.pendingOffset(), "pending_offset must be set");
                            assertEquals(lastFetchedId, offset.pendingOffset(),
                                    "pending_offset must equal last fetched id");
                            assertNotNull(offset.pendingSince(), "pending_since must be set");
                            return (Void) null;
                        }))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetch_setsPendingOffset COMPLETED ===");
    }

    // ========================================================================
    // Test 3.7: Fetch Rejects Stale Generation
    // Fetch with old generation  empty result (fenced).
    // ========================================================================

    @Test
    public void testFetch_rejectsStaleGeneration(VertxTestContext testContext) {
        logger.info("=== TEST: testFetch_rejectsStaleGeneration STARTED ===");

        String topic = "test-stale-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, partition, 5))
                // Initialize at generation 2
                .compose(ids -> offsetManager.initializeOffset(topic, groupName, partition, 2))
                // Bump to generation 3 (simulates rebalance)
                .compose(o -> offsetManager.bumpGeneration(topic, groupName, partition))
                // Fetch with stale generation 2
                .compose(newGen -> fetcher.fetch(topic, groupName, partition, 100, 2))
                .map(messages -> {
                    assertTrue(messages.isEmpty(),
                            "Fetch with stale generation must return empty, but got " + messages.size());
                    return (Void) null;
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetch_rejectsStaleGeneration COMPLETED ===");
    }

    // ========================================================================
    // A skip in the middle of a batch must not allow a commit past the lock.
    // ========================================================================

    @Test
    void lockedFirstRowDefersTheBatch(VertxTestContext testContext) {
        verifyLockedRow(testContext, "part-A", 0);
    }

    @Test
    void lockedMiddleRowAllowsOnlyTheEarlierDefaultPartitionRows(VertxTestContext testContext) {
        verifyLockedRow(testContext, "__default__", 2);
    }

    private void verifyLockedRow(VertxTestContext testContext, String partition, int lockedIndex) {
        String topic = "test-lock-" + UUID.randomUUID();
        String group = "billing";
        createTopic(topic)
                .compose(v -> createSubscription(topic, group))
                .compose(v -> offsetManager.initializeOffset(topic, group, partition, 1))
                .compose(v -> "__default__".equals(partition)
                        ? insertMessagesNullGroup(topic, 5) : insertMessages(topic, partition, 5))
                .compose(ids -> connectionManager.withTransaction("peegeeq-main", conn ->
                        conn.preparedQuery("SELECT id FROM outbox WHERE topic = $1 AND id = $2 FOR UPDATE")
                                .execute(Tuple.of(topic, ids.get(lockedIndex)))
                                .compose(rows -> {
                                    assertEquals(1, rows.size());
                                    return fetcher.fetch(topic, group, partition, 5, 1);
                                })
                                .compose(batch -> {
                                    assertEquals(ids.subList(0, lockedIndex), messageIds(batch));
                                    return offsetManager.getOffset(topic, group, partition);
                                })
                                .compose(state -> {
                                    PartitionOffset offset = state.orElseThrow();
                                    assertEquals(0L, offset.committedOffset());
                                    if (lockedIndex == 0) {
                                        assertNull(offset.pendingOffset());
                                        return Future.succeededFuture(ids);
                                    }
                                    long last = ids.get(lockedIndex - 1);
                                    assertEquals(last, offset.pendingOffset());
                                    return offsetManager.commitOffset(topic, group, partition, last, 1)
                                            .map(committed -> {
                                                assertTrue(committed);
                                                return ids;
                                            });
                                })))
                .compose(ids -> fetcher.fetch(topic, group, partition, 5, 1)
                        .map(batch -> {
                            assertEquals(ids.subList(lockedIndex, ids.size()), messageIds(batch));
                            return (Void) null;
                        }))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    private List<Long> messageIds(List<OutboxMessage> messages) {
        return messages.stream().map(OutboxMessage::getId).toList();
    }

    // ========================================================================
    // Test 3.9: Fetch Empty Partition Returns Empty List
    // No pending messages  returns empty list, no error.
    // ========================================================================

    @Test
    public void testFetch_emptyPartition_returnsEmptyList(VertxTestContext testContext) {
        logger.info("=== TEST: testFetch_emptyPartition_returnsEmptyList STARTED ===");

        String topic = "test-empty-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                // No messages inserted
                .compose(v -> offsetManager.initializeOffset(topic, groupName, partition, generation))
                .compose(o -> fetcher.fetch(topic, groupName, partition, 100, generation))
                .map(messages -> {
                    assertNotNull(messages, "Result must not be null");
                    assertTrue(messages.isEmpty(), "Must return empty list for empty partition");
                    return (Void) null;
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetch_emptyPartition_returnsEmptyList COMPLETED ===");
    }

    // ========================================================================
    // Test 3.10: Fetch Only PENDING/PROCESSING Status
    // COMPLETED/FAILED messages are skipped.
    // ========================================================================

    @Test
    public void testFetch_onlyPendingAndProcessingStatus(VertxTestContext testContext) {
        logger.info("=== TEST: testFetch_onlyPendingAndProcessingStatus STARTED ===");

        String topic = "test-status-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                // Insert messages with various statuses
                .compose(v -> insertOutboxMessageWithStatus(topic, partition, "PENDING"))
                .compose(id1 -> insertOutboxMessageWithStatus(topic, partition, "PROCESSING").map(id2 -> id1))
                .compose(id1 -> insertOutboxMessageWithStatus(topic, partition, "COMPLETED"))
                .compose(id3 -> insertOutboxMessageWithStatus(topic, partition, "FAILED"))
                .compose(id4 -> insertOutboxMessageWithStatus(topic, partition, "DEAD_LETTER"))
                .compose(id5 -> offsetManager.initializeOffset(topic, groupName, partition, generation))
                .compose(o -> fetcher.fetch(topic, groupName, partition, 100, generation))
                .map(messages -> {
                    assertEquals(2, messages.size(),
                            "Must return only PENDING and PROCESSING messages, but got " + messages.size());
                    return (Void) null;
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetch_onlyPendingAndProcessingStatus COMPLETED ===");
    }

    // ========================================================================
    // Test 3.11: Sequential Delivery Within Partition
    // Fetch batch, commit, fetch next  no gaps, no reordering.
    // ========================================================================

    @Test
    public void testSequentialDelivery_withinPartition(VertxTestContext testContext) {
        logger.info("=== TEST: testSequentialDelivery_withinPartition STARTED ===");

        String topic = "test-seq-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, partition, 10))
                .compose(allIds -> offsetManager.initializeOffset(topic, groupName, partition, generation)
                        .map(o -> allIds))
                .compose(allIds -> {
                    // Fetch first batch of 4
                    return fetcher.fetch(topic, groupName, partition, 4, generation)
                            .compose(batch1 -> {
                                assertEquals(4, batch1.size(), "First batch must have 4");
                                long lastId1 = batch1.get(batch1.size() - 1).getId();
                                // Commit offset at last id
                                return offsetManager.commitOffset(topic, groupName, partition, lastId1, generation)
                                        .compose(committed -> {
                                            assertTrue(committed, "Commit must succeed");
                                            // Fetch second batch of 4
                                            return fetcher.fetch(topic, groupName, partition, 4, generation);
                                        })
                                        .map(batch2 -> {
                                            assertEquals(4, batch2.size(), "Second batch must have 4");
                                            // First id of batch2 must be > last id of batch1
                                            long firstId2 = batch2.get(0).getId();
                                            assertTrue(firstId2 > lastId1,
                                                    "Batch 2 first id " + firstId2 + " must be > batch 1 last id " + lastId1);

                                            // Verify no gap: batch2 starts exactly where batch1 left off
                                            // (all ids in allIds must be covered sequentially)
                                            List<Long> batch1Ids = batch1.stream()
                                                    .map(OutboxMessage::getId).collect(Collectors.toList());
                                            List<Long> batch2Ids = batch2.stream()
                                                    .map(OutboxMessage::getId).collect(Collectors.toList());

                                            // Batch1 last + Batch2 first should be consecutive in allIds
                                            int batch1LastIdx = allIds.indexOf(lastId1);
                                            assertEquals(allIds.get(batch1LastIdx + 1), firstId2,
                                                    "No gap between batches");

                                            return (Void) null;
                                        });
                            });
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testSequentialDelivery_withinPartition COMPLETED ===");
    }

    // ========================================================================
    // Test 3.12: Crash Recovery At-Least-Once Delivery
    // Consumer A fetches batch (pending_offset set), crashes (no commit).
    // New consumer B takes partition after rebalance. B fetches from
    // committed_offset (not pending), getting the same messages.
    // ========================================================================

    @Test
    public void testCrashRecovery_atLeastOnceDelivery(VertxTestContext testContext) {
        logger.info("=== TEST: testCrashRecovery_atLeastOnceDelivery STARTED ===");

        String topic = "test-crash-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int gen1 = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, partition, 10))
                .compose(ids -> offsetManager.initializeOffset(topic, groupName, partition, gen1).map(o -> ids))
                .compose(ids -> {
                    // Consumer A fetches batch (sets pending_offset)
                    return fetcher.fetch(topic, groupName, partition, 10, gen1)
                            .map(batch -> {
                                assertEquals(10, batch.size(), "A must fetch all 10 messages");
                                return ids;
                            });
                })
                // A crashes no commit happens. Rebalance bumps generation.
                .compose(ids -> offsetManager.bumpGeneration(topic, groupName, partition))
                .compose(newGenOpt -> {
                    assertTrue(newGenOpt.isPresent(), "Generation must bump");
                    int gen2 = newGenOpt.orElseThrow();
                    // Consumer B fetches with new generation
                    return fetcher.fetch(topic, groupName, partition, 10, gen2);
                })
                .map(batchB -> {
                    // B must get all 10 messages (committed_offset still 0)
                    assertEquals(10, batchB.size(),
                            "B must re-fetch all 10 messages after crash (committed_offset=0)");
                    return (Void) null;
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testCrashRecovery_atLeastOnceDelivery COMPLETED ===");
    }

    // ========================================================================
    // Test 3.13: Rebalance During Inflight Batch Old Owner Fenced
    // Consumer A fetches batch with gen=1, sets pending. Rebalance bumps gen
    // to 2. A tries to commit with gen=1  rejected. B fetches from
    // committed_offset  gets same messages.
    // ========================================================================

    @Test
    public void testRebalanceDuringInflightBatch_oldOwnerFenced(VertxTestContext testContext) {
        logger.info("=== TEST: testRebalanceDuringInflightBatch_oldOwnerFenced STARTED ===");

        String topic = "test-inflight-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int gen1 = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, partition, 10))
                .compose(ids -> offsetManager.initializeOffset(topic, groupName, partition, gen1).map(o -> ids))
                // Consumer A fetches batch with gen=1
                .compose(ids -> fetcher.fetch(topic, groupName, partition, 5, gen1)
                        .map(batchA -> {
                            assertEquals(5, batchA.size(), "A fetches 5 messages");
                            return batchA.get(batchA.size() - 1).getId();
                        }))
                // Rebalance bumps generation (partition reassigned to B)
                .compose(lastIdA -> offsetManager.bumpGeneration(topic, groupName, partition)
                        .map(newGenOpt -> {
                            assertTrue(newGenOpt.isPresent(), "Generation must bump");
                            return new long[]{lastIdA, newGenOpt.orElseThrow()};
                        }))
                .compose(pair -> {
                    long lastIdA = pair[0];
                    int gen2 = (int) pair[1];

                    // A tries to commit with stale gen=1  REJECTED
                    return offsetManager.commitOffset(topic, groupName, partition, lastIdA, gen1)
                            .compose(committed -> {
                                assertFalse(committed, "Stale commit with gen=1 must be rejected");

                                // B fetches with gen=2  starts from committed_offset=0
                                return fetcher.fetch(topic, groupName, partition, 10, gen2);
                            })
                            .map(batchB -> {
                                // B gets all 10 messages (committed_offset=0, pending cleared by bumpGeneration)
                                assertEquals(10, batchB.size(),
                                        "B must get all messages from committed_offset=0");
                                return (Void) null;
                            });
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testRebalanceDuringInflightBatch_oldOwnerFenced COMPLETED ===");
    }

    // ========================================================================
    // Test 3.14: No Gap No Skip Across Multiple Fetch-Commit Cycles
    // 100 messages, fetch in batches of 10, commit after each. Every message
    // delivered exactly once, strictly ascending, no gaps between batches.
    // ========================================================================

    @Test
    public void testNoGapNoSkip_acrossMultipleFetchCommitCycles(VertxTestContext testContext) {
        logger.info("=== TEST: testNoGapNoSkip_acrossMultipleFetchCommitCycles STARTED ===");

        String topic = "test-nogap-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int generation = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, partition, 100))
                .compose(allIds -> offsetManager.initializeOffset(topic, groupName, partition, generation)
                        .map(o -> allIds))
                .compose(allIds -> {
                    // Fetch-commit loop: 10 batches of 10
                    List<Long> allDelivered = new ArrayList<>();
                    Future<Void> chain = Future.succeededFuture();

                    for (int batch = 0; batch < 10; batch++) {
                        chain = chain.compose(v ->
                                fetcher.fetch(topic, groupName, partition, 10, generation)
                                        .compose(messages -> {
                                            assertFalse(messages.isEmpty(), "Batch must not be empty");
                                            for (OutboxMessage msg : messages) {
                                                allDelivered.add(msg.getId());
                                            }
                                            long lastId = messages.get(messages.size() - 1).getId();
                                            return offsetManager.commitOffset(topic, groupName, partition, lastId, generation)
                                                    .map(committed -> {
                                                        assertTrue(committed, "Commit must succeed");
                                                        return (Void) null;
                                                    });
                                        })
                        );
                    }

                    return chain.map(v -> {
                        // Verify: all 100 messages delivered exactly once
                        assertEquals(100, allDelivered.size(), "Must have delivered exactly 100 messages");

                        // Strictly ascending order
                        for (int i = 1; i < allDelivered.size(); i++) {
                            assertTrue(allDelivered.get(i) > allDelivered.get(i - 1),
                                    "IDs must be strictly ascending at index " + i + ": "
                                            + allDelivered.get(i - 1) + " -> " + allDelivered.get(i));
                        }

                        // No duplicates
                        Set<Long> uniqueIds = new HashSet<>(allDelivered);
                        assertEquals(100, uniqueIds.size(), "No duplicates allowed");

                        // All original IDs delivered
                        assertEquals(new HashSet<>(allIds), uniqueIds, "All original IDs must be delivered");

                        return (Void) null;
                    });
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testNoGapNoSkip_acrossMultipleFetchCommitCycles COMPLETED ===");
    }

    // ========================================================================
    // An earlier sequence value may still belong to an uncommitted transaction.
    // ========================================================================

    @Test
    void lateCommitIsDeliveredInOrderToBothGroups(VertxTestContext testContext) {
        verifyConcurrentInserts(testContext, "part-A", false);
    }

    @Test
    void rollbackLeavesAGapThatDoesNotBlockTheDefaultPartition(VertxTestContext testContext) {
        verifyConcurrentInserts(testContext, "__default__", true);
    }

    private void verifyConcurrentInserts(VertxTestContext testContext, String partition, boolean rollback) {
        String topic = "test-commit-" + UUID.randomUUID();
        String key = "__default__".equals(partition) ? null : partition;
        String first = "billing";
        String second = "shipping";
        String insert = """
                INSERT INTO outbox (topic, payload, message_group)
                VALUES ($1, '{}'::jsonb, $2) RETURNING id
                """;
        createTopic(topic)
                .compose(v -> createSubscription(topic, first))
                .compose(v -> createSubscription(topic, second))
                .compose(v -> offsetManager.initializeOffset(topic, first, partition, 1))
                .compose(v -> offsetManager.initializeOffset(topic, second, partition, 1))
                .compose(v -> connectionManager.withTransaction("peegeeq-main", writer ->
                        writer.query("SAVEPOINT before_insert").execute()
                                .compose(x -> writer.preparedQuery(insert).execute(Tuple.of(topic, key)))
                                .compose(rows -> {
                                    long earlier = rows.iterator().next().getLong("id");
                                    return insertOutboxMessage(topic, key).map(later -> List.of(earlier, later));
                                })
                                .compose(ids -> fetcher.fetch(topic, first, partition, 10, 1)
                                        .compose(batch -> {
                                            assertTrue(batch.isEmpty(), "Cannot commit past the earlier insert");
                                            return fetcher.fetch(topic, first, partition, 10, 1);
                                        })
                                        .compose(batch -> {
                                            assertTrue(batch.isEmpty(), "A second poll must still respect the writer");
                                            return offsetManager.getOffset(topic, first, partition);
                                        })
                                        .compose(state -> {
                                            assertEquals(0L, state.orElseThrow().committedOffset());
                                            assertNull(state.orElseThrow().pendingOffset());
                                            return rollback
                                                    ? writer.query("ROLLBACK TO SAVEPOINT before_insert").execute()
                                                            .map(List.of(ids.get(1)))
                                                    : Future.succeededFuture(ids);
                                        }))))
                // A newer writer must not starve delivery of the previous range.
                .compose(ids -> connectionManager.withTransaction("peegeeq-main", writer ->
                        writer.preparedQuery(insert).execute(Tuple.of(topic, key))
                                .compose(rows -> {
                                    assertTrue(rows.iterator().next().getLong("id") > ids.get(ids.size() - 1));
                                    return fetcher.fetch(topic, first, partition, 10, 1);
                                })
                                .compose(batch -> {
                                    assertEquals(ids, messageIds(batch));
                                    return offsetManager.commitOffset(topic, first, partition, ids.get(ids.size() - 1), 1);
                                })
                                .compose(committed -> {
                                    assertTrue(committed);
                                    return fetcher.fetch(topic, second, partition, 10, 1);
                                })
                                .map(batch -> {
                                    assertEquals(ids, messageIds(batch), "Both groups can read the settled range");
                                    return ids;
                                })))
                .compose(ids -> fetcher.fetch(topic, second, partition, 10, 1)
                        .compose(batch -> {
                            assertEquals(ids.size() + 1, batch.size());
                            assertEquals(ids, messageIds(batch).subList(0, ids.size()));
                            long last = batch.get(batch.size() - 1).getId();
                            return fetcher.fetch(topic, first, partition, 10, 1).map(rest -> {
                                assertEquals(List.of(last), messageIds(rest));
                                return (Void) null;
                            });
                        }))
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
    }

    @Test
    void rejectedBatchQueryLeavesBothOffsetsUnchanged(VertxTestContext testContext) {
        String topic = "test-rejected-" + UUID.randomUUID();
        createTopic(topic)
                .compose(v -> createSubscription(topic, "billing"))
                .compose(v -> offsetManager.initializeOffset(topic, "billing", "A", 1))
                .compose(v -> insertOutboxMessage(topic, "A"))
                .compose(id -> fetcher.fetch(topic, "billing", "A", -1, 1)
                        .transform(result -> {
                            PgException error = assertInstanceOf(PgException.class, result.cause());
                            assertEquals("2201W", error.getSqlState());
                            return offsetManager.getOffset(topic, "billing", "A");
                        }))
                .onSuccess(state -> testContext.verify(() -> {
                    assertEquals(0L, state.orElseThrow().committedOffset());
                    assertNull(state.orElseThrow().pendingOffset());
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    void missingPoolFailsTheFetch(VertxTestContext testContext) {
        new PartitionedFetcher(connectionManager, "missing-pool").fetch("topic", "group", "A", 5, 1)
                .onSuccess(batch -> testContext.failNow("Expected the missing pool to fail the fetch"))
                .onFailure(error -> testContext.verify(() -> {
                    assertInstanceOf(IllegalStateException.class, error);
                    testContext.completeNow();
                }));
    }

    // ========================================================================
    // Test 3.16: Fetch After Generation Bump Ignores Stale Pending
    // Consumer A fetches with gen=1, pending_offset=50. Generation bumped
    // to 2 (pending cleared). Consumer B fetches with gen=2  starts from
    // committed_offset (not stale pending_offset=50).
    // ========================================================================

    @Test
    public void testFetchAfterGenerationBump_ignoresStaleInFlightBatch(VertxTestContext testContext) {
        logger.info("=== TEST: testFetchAfterGenerationBump_ignoresStaleInFlightBatch STARTED ===");

        String topic = "test-stale-pending-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String partition = "part-A";
        int gen1 = 1;

        createTopic(topic)
                .compose(v -> createSubscription(topic, groupName))
                .compose(v -> insertMessages(topic, partition, 20))
                .compose(ids -> {
                    return offsetManager.initializeOffset(topic, groupName, partition, gen1)
                            // Commit offset to id 5 (so B won't start from 0)
                            .compose(o -> offsetManager.commitOffset(topic, groupName, partition, ids.get(4), gen1))
                            .map(committed -> ids);
                })
                // Consumer A fetches a batch (this sets pending_offset to some value)
                .compose(ids -> fetcher.fetch(topic, groupName, partition, 10, gen1)
                        .map(batchA -> {
                            // A got messages after committed offset (ids[4])
                            assertFalse(batchA.isEmpty(), "A must fetch messages");
                            return ids;
                        }))
                // Verify pending_offset is set
                .compose(ids -> offsetManager.getOffset(topic, groupName, partition)
                        .map(opt -> {
                            assertTrue(opt.isPresent());
                            assertNotNull(opt.orElseThrow().pendingOffset(),
                                    "pending_offset must be set after A's fetch");
                            return ids;
                        }))
                // Rebalance: bump generation (clears pending)
                .compose(ids -> offsetManager.bumpGeneration(topic, groupName, partition)
                        .map(newGenOpt -> {
                            assertTrue(newGenOpt.isPresent());
                            return new Object[]{ids, newGenOpt.orElseThrow()};
                        }))
                .compose(pair -> {
                    @SuppressWarnings("unchecked")
                    List<Long> ids = (List<Long>) pair[0];
                    int gen2 = (int) pair[1];

                    // Verify pending was cleared
                    return offsetManager.getOffset(topic, groupName, partition)
                            .compose(opt -> {
                                assertTrue(opt.isPresent());
                                assertNull(opt.orElseThrow().pendingOffset(),
                                        "pending_offset must be cleared by bumpGeneration");
                                assertEquals(ids.get(4).longValue(), opt.orElseThrow().committedOffset(),
                                        "committed_offset must remain at 5th message id");

                                // Consumer B fetches with gen=2 must start from committed offset
                                return fetcher.fetch(topic, groupName, partition, 20, gen2);
                            })
                            .map(batchB -> {
                                // B should get 15 messages (ids[5] through ids[19])
                                assertEquals(15, batchB.size(),
                                        "B must get messages starting from committed_offset, not stale pending");
                                // First message must be after committed offset
                                assertTrue(batchB.get(0).getId() > ids.get(4),
                                        "B's first message must be after committed_offset");
                                return (Void) null;
                            });
                })
                .onSuccess(v -> testContext.completeNow())
                .onFailure(testContext::failNow);
        logger.info("=== TEST: testFetchAfterGenerationBump_ignoresStaleInFlightBatch COMPLETED ===");
    }

    // ========================================================================
    // Helper: Insert N messages for a partition, return list of generated ids
    // ========================================================================

    private Future<List<Long>> insertMessages(String topic, String messageGroup, int count) {
        Future<List<Long>> result = Future.succeededFuture(new ArrayList<>());
        for (int i = 0; i < count; i++) {
            result = result.compose(ids -> insertOutboxMessage(topic, messageGroup)
                    .map(id -> {
                        ids.add(id);
                        return ids;
                    }));
        }
        return result;
    }

    // ========================================================================
    // Helper: Insert N messages with NULL message_group, return ids
    // ========================================================================

    private Future<List<Long>> insertMessagesNullGroup(String topic, int count) {
        Future<List<Long>> result = Future.succeededFuture(new ArrayList<>());
        for (int i = 0; i < count; i++) {
            result = result.compose(ids -> insertOutboxMessageNullGroup(topic)
                    .map(id -> {
                        ids.add(id);
                        return ids;
                    }));
        }
        return result;
    }

    // ========================================================================
    // Helper: Insert single outbox message
    // ========================================================================

    private Future<Long> insertOutboxMessage(String topic, String messageGroup) {
        String sql = """
            INSERT INTO outbox (topic, payload, status, message_group, created_at)
            VALUES ($1, $2, 'PENDING', $3, $4)
            RETURNING id
            """;
        JsonObject payload = new JsonObject().put("test", "data");
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return connectionManager.withTransaction("peegeeq-main", connection ->
                connection.preparedQuery(sql)
                        .execute(Tuple.of(topic, payload, messageGroup, now))
                        .map(rows -> rows.iterator().next().getLong("id"))
        );
    }

    // ========================================================================
    // Helper: Insert single outbox message with NULL message_group
    // ========================================================================

    private Future<Long> insertOutboxMessageNullGroup(String topic) {
        String sql = """
            INSERT INTO outbox (topic, payload, status, message_group, created_at)
            VALUES ($1, $2, 'PENDING', NULL, $3)
            RETURNING id
            """;
        JsonObject payload = new JsonObject().put("test", "null-group");
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return connectionManager.withTransaction("peegeeq-main", connection ->
                connection.preparedQuery(sql)
                        .execute(Tuple.of(topic, payload, now))
                        .map(rows -> rows.iterator().next().getLong("id"))
        );
    }

    // ========================================================================
    // Helper: Insert outbox message with specific status
    // ========================================================================

    private Future<Long> insertOutboxMessageWithStatus(String topic, String messageGroup, String status) {
        String sql = """
            INSERT INTO outbox (topic, payload, status, message_group, created_at)
            VALUES ($1, $2, $3, $4, $5)
            RETURNING id
            """;
        JsonObject payload = new JsonObject().put("test", "data");
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return connectionManager.withTransaction("peegeeq-main", connection ->
                connection.preparedQuery(sql)
                        .execute(Tuple.of(topic, payload, status, messageGroup, now))
                        .map(rows -> rows.iterator().next().getLong("id"))
        );
    }

    // ========================================================================
    // Helper: Create topic
    // ========================================================================

    private Future<Void> createTopic(String topic) {
        String sql = """
            INSERT INTO outbox_topics (topic, semantics, completion_tracking_mode)
            VALUES ($1, 'PUB_SUB', 'OFFSET_WATERMARK')
            ON CONFLICT (topic) DO NOTHING
            """;
        return connectionManager.withTransaction("peegeeq-main", connection ->
                connection.preparedQuery(sql)
                        .execute(Tuple.of(topic))
                        .map(rows -> (Void) null)
        );
    }

    // ========================================================================
    // Helper: Create subscription
    // ========================================================================

    private Future<Void> createSubscription(String topic, String groupName) {
        String sql = """
            INSERT INTO outbox_topic_subscriptions (topic, group_name, subscription_status)
            VALUES ($1, $2, 'ACTIVE')
            ON CONFLICT (topic, group_name) DO NOTHING
            """;
        return connectionManager.withTransaction("peegeeq-main", connection ->
                connection.preparedQuery(sql)
                        .execute(Tuple.of(topic, groupName))
                        .map(rows -> (Void) null)
        );
    }

}
