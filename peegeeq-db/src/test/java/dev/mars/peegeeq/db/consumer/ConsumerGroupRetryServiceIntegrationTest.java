package dev.mars.peegeeq.db.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.peegeeq.db.setup.SqlTemplateProcessor;
import dev.mars.peegeeq.api.messaging.SubscriptionOptions;
import dev.mars.peegeeq.api.subscription.SubscriptionStore;
import dev.mars.peegeeq.db.BaseIntegrationTest;
import dev.mars.peegeeq.db.config.PgConnectionConfig;
import dev.mars.peegeeq.db.config.PgPoolConfig;
import dev.mars.peegeeq.db.connection.PgConnectionManager;
import dev.mars.peegeeq.db.deadletter.DeadLetterQueueManager;
import dev.mars.peegeeq.db.recovery.StuckMessageRecoveryManager;
import dev.mars.peegeeq.db.subscription.SubscriptionManager;
import dev.mars.peegeeq.db.subscription.TopicConfig;
import dev.mars.peegeeq.db.subscription.TopicConfigService;
import dev.mars.peegeeq.db.subscription.TopicSemantics;
import dev.mars.peegeeq.test.categories.TestCategories;
import dev.mars.peegeeq.test.logging.ExpectedErrorLog;
import io.vertx.core.Future;
import io.vertx.pgclient.PgException;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxTestContext;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for ConsumerGroupRetryService.
 *
 * <p>Tests the automated retry and dead-letter-queue processing for consumer
 * group fanout, covering:</p>
 * <ul>
 *   <li>Retry: FAILED rows with retry_count below max_retries are reset to PENDING</li>
 *   <li>DLQ: FAILED rows with retry_count at or above max_retries are moved to dead_letter_queue</li>
 *   <li>Edge cases: already completed, already dead-lettered, mixed states, no failures</li>
 * </ul>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-12-01
 * @version 1.0
 */
@Tag(TestCategories.INTEGRATION)
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(value = "consumer-group-retry-database", mode = ResourceAccessMode.READ_WRITE)
@ResourceLock(value = "dead-letter-queue-database", mode = ResourceAccessMode.READ_WRITE)
public class ConsumerGroupRetryServiceIntegrationTest extends BaseIntegrationTest {

    private static final Logger logger = LoggerFactory.getLogger(ConsumerGroupRetryServiceIntegrationTest.class);

    private PgConnectionManager connectionManager;
    private Pool reactivePool;
    private CompletionTracker tracker;
    private TopicConfigService topicConfigService;
    private SubscriptionManager subscriptionManager;
    private ConsumerGroupRetryService retryService;
    private DeadLetterQueueManager deadLetterQueueManager;
    private PgConnectionConfig connectionConfig;

    @BeforeEach
    public void setUp(VertxTestContext testContext) {

        connectionManager = new PgConnectionManager(manager.getVertx(), null);

        PostgreSQLContainer postgres = getPostgres();
        String schema = "retry_" + UUID.randomUUID().toString().replace("-", "");
        connectionConfig = new PgConnectionConfig.Builder()
                .host(postgres.getHost())
                .port(postgres.getFirstMappedPort())
                .database(postgres.getDatabaseName())
                .username(postgres.getUsername())
                .password(postgres.getPassword())
                .schema(schema)
                .build();

        PgPoolConfig poolConfig = new PgPoolConfig.Builder()
                .maxSize(1)
                .shared(false)
                .idleTimeout(Duration.ofSeconds(2))
                .connectionTimeout(Duration.ofSeconds(5))
                .build();

        reactivePool = connectionManager.getOrCreateReactivePool("peegeeq-main", connectionConfig, poolConfig);

        tracker = new CompletionTracker(connectionManager, "peegeeq-main");
        topicConfigService = new TopicConfigService(connectionManager, "peegeeq-main");
        subscriptionManager = new SubscriptionManager(connectionManager, "peegeeq-main");

        ObjectMapper objectMapper = new ObjectMapper();
        deadLetterQueueManager = new DeadLetterQueueManager(connectionManager, "peegeeq-main", objectMapper);
        retryService = new ConsumerGroupRetryService(connectionManager, deadLetterQueueManager, "peegeeq-main");

        SqlTemplateProcessor templates = new SqlTemplateProcessor();
        Map<String, String> parameters = Map.of("schema", schema);
        connectionManager.withTransaction("peegeeq-main", conn ->
                templates.applyTemplate(conn, "base/03-schemas.sql", parameters)
                        .compose(v -> templates.applyTemplate(conn, "base/04a-core-table-outbox.sql", parameters))
                        .compose(v -> templates.applyTemplate(conn, "base/04c-core-table-dead-letter.sql", parameters))
                        .compose(v -> templates.applyTemplate(conn, "base/08a-consumer-table-topics.sql", parameters))
                        .compose(v -> templates.applyTemplate(conn, "base/08b-consumer-table-subscriptions.sql", parameters))
                        .compose(v -> templates.applyTemplate(conn, "base/08c-consumer-table-groups.sql", parameters)))
                .onComplete(testContext.succeedingThenComplete());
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
    // Retry Tests
    // ========================================================================

    @Test
    public void testRetryResetsFailedToPending(VertxTestContext testContext) {

        String topic = "test-retry-reset-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";

        createTopicAndSubscribe(topic, groupName)
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "retry"), 3))
                .compose(messageId ->
                    // Fail the message once (retry_count will be 0 on insert, then ON CONFLICT increments)
                    tracker.markFailed(messageId, groupName, topic, "transient error")
                        .compose(v -> retryService.retryFailedMessages())
                        .compose(retriedCount -> {
                            assertEquals(1, retriedCount, "Should have retried at least 1 message");
                            return getTrackingRowStatus(messageId, groupName);
                        }))
                .onComplete(testContext.succeeding(status -> testContext.verify(() -> {
                    assertEquals("PENDING", status.getString("status"),
                            "Status should be reset to PENDING after retry");
                    assertNull(status.getString("error_message"),
                            "Error message should be cleared on retry");
                    testContext.completeNow();
                })));

    }

    @Test
    public void testRetryDoesNotResetWhenRetryCountExhausted(VertxTestContext testContext) {

        String topic = "test-retry-exhausted-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";

        createTopicAndSubscribe(topic, groupName)
                // max_retries=2: retry_count must reach 2 to be exhausted
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "exhausted"), 2))
                .compose(messageId ->
                    // markFailed #1: INSERT  retry_count=0
                    // markFailed #2: ON CONFLICT  retry_count=1
                    // markFailed #3: ON CONFLICT  retry_count=2 = max_retries  exhausted
                    tracker.markFailed(messageId, groupName, topic, "error 1")
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "error 2"))
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "error 3"))
                        .compose(v -> getTrackingRowStatus(messageId, groupName))
                        .compose(status -> {
                            logger.info("Before retry: status={}, retry_count={}", 
                                    status.getString("status"), status.getInteger("retry_count"));
                            assertEquals(2, status.getInteger("retry_count"),
                                    "retry_count should be 2 after 3 markFailed calls");
                            return retryService.retryFailedMessages();
                        })
                        .compose(retriedCount -> {
                            // This message should NOT have been retried
                            return getTrackingRowStatus(messageId, groupName);
                        }))
                .onComplete(testContext.succeeding(status -> testContext.verify(() -> {
                    assertEquals("FAILED", status.getString("status"),
                            "Status should stay FAILED when retry count exhausted");
                    testContext.completeNow();
                })));

    }

    @Test
    public void testRetryReturnsZeroWhenNoFailures(VertxTestContext testContext) {

        String topic = "test-retry-nofail-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";

        createTopicAndSubscribe(topic, groupName)
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "ok"), 3))
                .compose(messageId ->
                    // Mark as completed (not failed)
                    tracker.markCompleted(messageId, groupName, topic)
                        .compose(v -> retryService.retryFailedMessages()))
                .onComplete(testContext.succeeding(retriedCount -> testContext.verify(() -> {
                    assertEquals(0, retriedCount);
                    testContext.completeNow();
                })));

    }

    @Test
    public void testRetryDoesNotTouchCompletedMessages(VertxTestContext testContext) {

        String topic = "test-retry-completed-" + UUID.randomUUID().toString().substring(0, 8);
        String group1 = "group1";
        String group2 = "group2";

        TopicConfig topicConfig = TopicConfig.builder()
                .topic(topic)
                .semantics(TopicSemantics.PUB_SUB)
                .build();
        SubscriptionOptions subscriptionOptions = SubscriptionOptions.builder().build();

        topicConfigService.createTopic(topicConfig)
                .compose(v -> subscriptionManager.subscribe(topic, group1, SubscriptionStore.OUTBOX, subscriptionOptions))
                .compose(v -> subscriptionManager.subscribe(topic, group2, SubscriptionStore.OUTBOX, subscriptionOptions))
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "mixed"), 3))
                .compose(messageId ->
                    // group1 completes, group2 fails
                    tracker.markCompleted(messageId, group1, topic)
                        .compose(v -> tracker.markFailed(messageId, group2, topic, "transient error"))
                        .compose(v -> retryService.retryFailedMessages())
                        .compose(retriedCount -> {
                            assertEquals(1, retriedCount, "Should retry at least group2");
                            return getTrackingRowStatus(messageId, group1)
                                    .compose(g1Status -> getTrackingRowStatus(messageId, group2)
                                            .map(g2Status -> new JsonObject()
                                                    .put("group1", g1Status)
                                                    .put("group2", g2Status)));
                        }))
                .onComplete(testContext.succeeding(statuses -> testContext.verify(() -> {
                    JsonObject g1 = statuses.getJsonObject("group1");
                    JsonObject g2 = statuses.getJsonObject("group2");
                    assertEquals("COMPLETED", g1.getString("status"),
                            "group1 should remain COMPLETED");
                    assertEquals("PENDING", g2.getString("status"),
                            "group2 should be reset to PENDING");
                    testContext.completeNow();
                })));

    }

    @Test
    public void testRetryPreservesRetryCount(VertxTestContext testContext) {

        String topic = "test-retry-count-preserved-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";

        createTopicAndSubscribe(topic, groupName)
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "count"), 5))
                .compose(messageId ->
                    // Fail twice then retry retry_count should be preserved
                    tracker.markFailed(messageId, groupName, topic, "error 1")
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "error 2"))
                        .compose(v -> retryService.retryFailedMessages())
                        .compose(retriedCount -> {
                            assertEquals(1, retriedCount, "Should have retried");
                            return getTrackingRowStatus(messageId, groupName);
                        }))
                .onComplete(testContext.succeeding(status -> testContext.verify(() -> {
                    assertEquals("PENDING", status.getString("status"),
                            "Should be reset to PENDING");
                    assertEquals(1, status.getInteger("retry_count"),
                            "retry_count should be preserved (not reset)");
                    testContext.completeNow();
                })));

    }

    // ========================================================================
    // DLQ Tests
    // ========================================================================

    @Test
    public void testMoveExhaustedToDlq(VertxTestContext testContext) {

        String topic = "test-dlq-move-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";

        createTopicAndSubscribe(topic, groupName)
                // max_retries=2: after 3 markFailed calls, retry_count=2 = max_retries  exhausted
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "dlq"), 2))
                .compose(messageId ->
                    tracker.markFailed(messageId, groupName, topic, "error 1")
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "error 2"))
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "final error"))
                        .compose(v -> retryService.moveExhaustedToDlq())
                        .compose(dlqCount -> {
                            assertEquals(1, dlqCount, "Should move at least 1 message to DLQ");
                            return getTrackingRowStatus(messageId, groupName)
                                    .compose(trackingStatus -> getDlqEntryForTopic(topic)
                                            .map(dlqEntry -> new JsonObject()
                                                    .put("tracking", trackingStatus)
                                                    .put("dlq", dlqEntry)));
                        }))
                .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
                    JsonObject tracking = result.getJsonObject("tracking");
                    JsonObject dlq = result.getJsonObject("dlq");

                    assertEquals("DEAD_LETTER", tracking.getString("status"),
                            "Tracking row should be marked DEAD_LETTER");

                    assertEquals(topic, dlq.getString("topic"),
                            "DLQ entry should have correct topic");
                    assertEquals("outbox_consumer_groups", dlq.getString("original_table"),
                            "DLQ entry should reference outbox_consumer_groups");
                    assertTrue(dlq.getString("failure_reason").contains("final error"),
                            "DLQ failure_reason should include last error message");
                    testContext.completeNow();
                })));

    }

    @Test
    public void testDlqDoesNotMoveRetryEligible(VertxTestContext testContext) {

        String topic = "test-dlq-noeligible-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";

        createTopicAndSubscribe(topic, groupName)
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "eligible"), 5))
                .compose(messageId ->
                    // Fail once retry_count=0, well below max_retries=5
                    tracker.markFailed(messageId, groupName, topic, "transient error")
                        .compose(v -> retryService.moveExhaustedToDlq()))
                .onComplete(testContext.succeeding(dlqCount -> testContext.verify(() -> {
                    assertEquals(0, dlqCount, "Should NOT move retry-eligible message to DLQ");
                    testContext.completeNow();
                })));

    }

    @Test
    public void testDlqDoesNotMoveCompletedMessages(VertxTestContext testContext) {

        String topic = "test-dlq-completed-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";

        createTopicAndSubscribe(topic, groupName)
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "completed"), 3))
                .compose(messageId ->
                    tracker.markCompleted(messageId, groupName, topic)
                        .compose(v -> retryService.moveExhaustedToDlq()))
                .onComplete(testContext.succeeding(dlqCount -> testContext.verify(() -> {
                    assertEquals(0, dlqCount, "Should NOT move completed messages to DLQ");
                    testContext.completeNow();
                })));

    }

    @Test
    void exhaustedGroupCannotBlockOrClaimTheNextDelivery(VertxTestContext testContext) {
        String topic = "retry-head-" + UUID.randomUUID();
        String group = "group1";
        ConsumerGroupFetcher fetcher = new ConsumerGroupFetcher(connectionManager, "peegeeq-main");
        createTopicAndSubscribe(topic, group)
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("n", 1), 1))
                .compose(id -> tracker.markFailed(id, group, topic, "initial")
                        .compose(v -> tracker.markFailed(id, group, topic, "final")))
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("n", 2), 1))
                .compose(next -> fetcher.fetchMessages(topic, group, 1).map(messages -> {
                    assertEquals(1, messages.size());
                    assertEquals(next, messages.get(0).getId());
                    return next;
                }))
                .compose(next -> retryService.moveExhaustedToDlq())
                .onComplete(testContext.succeeding(count -> testContext.verify(() -> {
                    assertEquals(1, count);
                    testContext.completeNow();
                })));
    }

    @Test
    void replayRestoresOnlyTheSelectedGroupOnce(VertxTestContext testContext) {
        String topic = "replay-" + UUID.randomUUID();
        String first = "first";
        String second = "second";
        var fetcher = new ConsumerGroupFetcher(connectionManager, "peegeeq-main");
        connectionManager.getOrCreateReactivePool("retry-peer", connectionConfig,
                new PgPoolConfig.Builder().maxSize(1).shared(false).build());
        var peer = new DeadLetterQueueManager(connectionManager, "retry-peer", new ObjectMapper());
        topicConfigService.createTopic(TopicConfig.builder().topic(topic).semantics(TopicSemantics.PUB_SUB).build())
            .compose(v -> subscriptionManager.subscribe(topic, first, SubscriptionStore.OUTBOX, SubscriptionOptions.builder().build()))
            .compose(v -> subscriptionManager.subscribe(topic, second, SubscriptionStore.OUTBOX, SubscriptionOptions.builder().build()))
            .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "replay"), 1))
            .compose(id -> tracker.markFailed(id, first, topic, "initial")
                .compose(v -> tracker.markFailed(id, first, topic, "final"))
                .compose(v -> tracker.markFailed(id, second, topic, "initial"))
                .compose(v -> tracker.markFailed(id, second, topic, "final"))
                .compose(v -> retryService.moveExhaustedToDlq())
                .compose(count -> {
                    assertEquals(2, count);
                    return getTrackingRowStatus(id, second);
                })
                .compose(selected -> deadLetterQueueManager.getDeadLetterMessages(topic, 10, 0).compose(entries -> {
                    assertEquals(2, entries.size());
                    assertNotEquals(entries.get(0).originalId(), entries.get(1).originalId());
                    long target = entries.stream().filter(entry -> entry.originalId() == selected.getLong("id"))
                            .findFirst().orElseThrow().id();
                    return Future.join(deadLetterQueueManager.reprocessDeadLetterMessage(target, "manual"),
                            peer.reprocessDeadLetterMessage(target, "concurrent"));
                }))
                .compose(results -> {
                    assertNotEquals(results.<Boolean>resultAt(0), results.<Boolean>resultAt(1));
                    return getTrackingRowStatus(id, second);
                })
                .compose(restored -> {
                    assertEquals("PENDING", restored.getString("status"));
                    assertEquals(0, restored.getInteger("retry_count"));
                    assertNull(restored.getString("error_message"));
                    return getTrackingRowStatus(id, first);
                })
                .compose(untouched -> {
                    assertEquals("DEAD_LETTER", untouched.getString("status"));
                    return deadLetterQueueManager.getDeadLetterMessages(topic, 10, 0).map(entries -> {
                        assertEquals(1, entries.size());
                        assertEquals(untouched.getLong("id"), entries.get(0).originalId());
                        return id;
                    });
                })
                .compose(original -> fetcher.fetchMessages(topic, second, 10).map(messages -> {
                    assertEquals(1, messages.size());
                    assertEquals(original, messages.get(0).getId());
                    return original;
                })))
            .compose(id -> fetcher.fetchMessages(topic, first, 10))
            .onComplete(testContext.succeeding(messages -> testContext.verify(() -> {
                assertTrue(messages.isEmpty());
                testContext.completeNow();
            })));
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.db.deadletter.DeadLetterQueueManager",
        message = "Failed to reprocess dead letter message (reactive): 1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = IllegalStateException.class)
    void replayPreservesDeadLetterWhenSourceIsMissing(VertxTestContext testContext) {
        verifyRejectedReplay("DELETE FROM outbox WHERE id = $1", testContext);
    }

    @Test
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.db.deadletter.DeadLetterQueueManager",
        message = "Failed to reprocess dead letter message (reactive): 1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = IllegalStateException.class)
    void replayRejectsAnOlderMessageIdThatCollidesWithATrackingId(VertxTestContext testContext) {
        verifyRejectedReplay("""
            UPDATE dead_letter_queue SET original_id = $1,
                failure_reason = 'Consumer group ''other'' exhausted 1 retries for message 1: final'
            """, testContext);
    }

    @ParameterizedTest
    @ValueSource(strings = {"STOPPED", "PAUSED", "DEAD", "CANCELLED"})
    @ExpectedErrorLog(logger = "dev.mars.peegeeq.db.deadletter.DeadLetterQueueManager",
        message = "Failed to reprocess dead letter message (reactive): 1",
        throwable = ExpectedErrorLog.ThrowablePolicy.CAUSE_CHAIN_CONTAINS, throwableType = IllegalStateException.class)
    void inactiveSubscriptionPreservesDeadLetter(String state, VertxTestContext testContext) {
        verifyRejectedReplay("""
            UPDATE outbox_topic_subscriptions SET subscription_status = $2
            WHERE topic = (SELECT topic FROM outbox WHERE id = $1)
            """, id -> Tuple.of(id, state), testContext);
    }

    private void verifyRejectedReplay(String change, VertxTestContext testContext) {
        verifyRejectedReplay(change, id -> Tuple.of(id), testContext);
    }

    private void verifyRejectedReplay(String change, java.util.function.Function<Long, Tuple> params,
                                      VertxTestContext testContext) {
        String topic = "replay-rejected-" + UUID.randomUUID();
        String group = "selected";
        createTopicAndSubscribe(topic, group)
            .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "replay"), 1))
            .compose(id -> tracker.markFailed(id, group, topic, "initial")
                .compose(v -> tracker.markFailed(id, group, topic, "final"))
                .compose(v -> retryService.moveExhaustedToDlq())
                .compose(count -> {
                    assertEquals(1, count);
                    return connectionManager.withTransaction("peegeeq-main", conn ->
                            conn.preparedQuery(change).execute(params.apply(id)));
                })
                .compose(rows -> {
                    assertEquals(1, rows.rowCount());
                    return deadLetterQueueManager.getDeadLetterMessages(topic, 1, 0);
                })
                .compose(entries -> deadLetterQueueManager.reprocessDeadLetterMessage(entries.get(0).id(), "manual")
                    .transform(result -> {
                        assertTrue(result.failed());
                        assertInstanceOf(IllegalStateException.class, result.cause());
                        return getTrackingRowStatus(id, group);
                    })))
            .compose(tracking -> {
                assertEquals("DEAD_LETTER", tracking.getString("status"));
                return deadLetterQueueManager.getDeadLetterMessages(topic, 10, 0);
            })
            .onComplete(testContext.succeeding(entries -> testContext.verify(() -> {
                assertEquals(1, entries.size());
                testContext.completeNow();
            })));
    }

    @Test
    void recoveryUsesConfiguredSchemaOnAReusedConnection(VertxTestContext testContext) {
        String other = "other_" + UUID.randomUUID().toString().replace("-", "");
        String topic = "recovery-" + UUID.randomUUID();
        var templates = new SqlTemplateProcessor();
        var parameters = Map.of("schema", other);
        var recovery = new StuckMessageRecoveryManager(connectionManager, "peegeeq-main", Duration.ofMinutes(1), true);
        connectionManager.withTransaction("peegeeq-main", conn ->
                templates.applyTemplate(conn, "base/03-schemas.sql", parameters)
                    .compose(v -> templates.applyTemplate(conn, "base/04a-core-table-outbox.sql", parameters))
                    .compose(v -> templates.applyTemplate(conn, "base/04c-core-table-dead-letter.sql", parameters))
                    .compose(v -> conn.preparedQuery("""
                        INSERT INTO outbox (topic, payload, status, processed_at)
                        VALUES ($1, '{}', 'PROCESSING', now() - interval '1 hour')
                        """).execute(Tuple.of(topic))))
            .compose(v -> reactivePool.preparedQuery("SELECT set_config('search_path', $1, false)")
                    .execute(Tuple.of(other)))
            .compose(v -> recovery.recoverStuckMessages())
            .onComplete(testContext.succeeding(count -> testContext.verify(() -> {
                assertEquals(1, count);
                testContext.completeNow();
            })));
    }

    @Test
    void deadLettersUseConfiguredSchemaOnAReusedConnection(VertxTestContext testContext) {
        String other = "other_" + UUID.randomUUID().toString().replace("-", "");
        String topic = "dead-letter-" + UUID.randomUUID();
        var templates = new SqlTemplateProcessor();
        var parameters = Map.of("schema", other);
        connectionManager.withTransaction("peegeeq-main", conn ->
                templates.applyTemplate(conn, "base/03-schemas.sql", parameters)
                    .compose(v -> templates.applyTemplate(conn, "base/04c-core-table-dead-letter.sql", parameters)))
            .compose(v -> reactivePool.preparedQuery("SELECT set_config('search_path', $1, false)")
                    .execute(Tuple.of(other)))
            .compose(v -> deadLetterQueueManager.moveToDeadLetterQueue("outbox", 1, topic, new JsonObject(),
                    java.time.Instant.now(), "failure", 1, null, null, null))
            .compose(v -> getDlqEntryForTopic(topic))
            .compose(entry -> {
                assertNotNull(entry);
                return deadLetterQueueManager.getDeadLetterMessages(topic, 10, 0);
            })
            .compose(entries -> {
                assertEquals(1, entries.size());
                return deadLetterQueueManager.deleteDeadLetterMessage(entries.get(0).id(), "manual");
            })
            .compose(deleted -> {
                assertTrue(deleted);
                return getDlqEntryForTopic(topic);
            })
            .onComplete(testContext.succeeding(entry -> testContext.verify(() -> {
                assertNull(entry);
                testContext.completeNow();
            })));
    }

    @Test
    void concurrentScansMoveAnExhaustedGroupExactlyOnce(VertxTestContext testContext) {
        connectionManager.getOrCreateReactivePool("retry-peer", connectionConfig,
                new PgPoolConfig.Builder().maxSize(1).shared(false).build());
        var peer = new ConsumerGroupRetryService(connectionManager,
                new DeadLetterQueueManager(connectionManager, "retry-peer", new ObjectMapper()), "retry-peer");
        String topic = "retry-race-" + UUID.randomUUID();
        String group = "group1";
        createTopicAndSubscribe(topic, group)
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("n", 1), 1))
                .compose(id -> tracker.markFailed(id, group, topic, "initial")
                        .compose(v -> tracker.markFailed(id, group, topic, "final"))
                        .compose(v -> Future.join(retryService.moveExhaustedToDlq(), peer.moveExhaustedToDlq()))
                        .compose(scans -> {
                            assertEquals(1, scans.<Integer>resultAt(0) + scans.<Integer>resultAt(1));
                            return getTrackingRowStatus(id, group);
                        }))
                .compose(status -> {
                    assertEquals("DEAD_LETTER", status.getString("status"));
                    return connectionManager.withConnection("peegeeq-main", conn ->
                            conn.preparedQuery("SELECT COUNT(*) FROM dead_letter_queue WHERE topic = $1")
                                    .execute(Tuple.of(topic)));
                })
                .onComplete(testContext.succeeding(rows -> testContext.verify(() -> {
                    assertEquals(1L, rows.iterator().next().getLong(0));
                    testContext.completeNow();
                })));
    }

    @Test
    void rejectedDeadLetterInsertPreservesTheFailedGroup(VertxTestContext testContext) {
        String topic = "retry-rollback-" + UUID.randomUUID();
        String group = "group1";
        createTopicAndSubscribe(topic, group)
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("n", 1), 1))
                .compose(id -> tracker.markFailed(id, group, topic, "initial")
                        .compose(v -> tracker.markFailed(id, group, topic, "final"))
                        .compose(v -> connectionManager.withTransaction("peegeeq-main", conn ->
                                conn.preparedQuery("UPDATE outbox SET created_at = NULL WHERE id = $1")
                                        .execute(Tuple.of(id))))
                        .compose(v -> retryService.moveExhaustedToDlq().transform(result -> {
                            assertTrue(result.failed());
                            assertEquals("23502", assertInstanceOf(PgException.class, result.cause()).getSqlState());
                            return getTrackingRowStatus(id, group);
                        })))
                .compose(status -> {
                    assertEquals("FAILED", status.getString("status"));
                    return getDlqEntryForTopic(topic);
                })
                .onComplete(testContext.succeeding(entry -> testContext.verify(() -> {
                    assertNull(entry);
                    testContext.completeNow();
                })));
    }

    @Test
    public void testDlqDoesNotMoveSameMessageTwice(VertxTestContext testContext) {

        String topic = "test-dlq-idempotent-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";

        createTopicAndSubscribe(topic, groupName)
                // max_retries=2: after 3 markFailed calls, retry_count=2 = max_retries  exhausted
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "idempotent"), 2))
                .compose(messageId ->
                    tracker.markFailed(messageId, groupName, topic, "error 1")
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "error 2"))
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "error 3"))
                        // First DLQ pass
                        .compose(v -> retryService.moveExhaustedToDlq())
                        .compose(firstDlqCount -> {
                            assertEquals(1, firstDlqCount, "First pass should move at least 1");
                            // Second DLQ pass already DEAD_LETTER, should not be picked up
                            return retryService.moveExhaustedToDlq();
                        }))
                .onComplete(testContext.succeeding(secondDlqCount -> testContext.verify(() -> {
                    assertEquals(0, secondDlqCount,
                            "Second pass should move 0 (already DEAD_LETTER)");
                    testContext.completeNow();
                })));

    }

    // ========================================================================
    // Combined processFailedMessages Tests
    // ========================================================================

    @Test
    public void testProcessFailedMessagesRetryAndDlqTogether(VertxTestContext testContext) {

        String topic = "test-combined-" + UUID.randomUUID().toString().substring(0, 8);
        String retryGroup = "retry-group";
        String dlqGroup = "dlq-group";

        TopicConfig topicConfig = TopicConfig.builder()
                .topic(topic)
                .semantics(TopicSemantics.PUB_SUB)
                .build();
        SubscriptionOptions subscriptionOptions = SubscriptionOptions.builder().build();

        topicConfigService.createTopic(topicConfig)
                .compose(v -> subscriptionManager.subscribe(topic, retryGroup, SubscriptionStore.OUTBOX, subscriptionOptions))
                .compose(v -> subscriptionManager.subscribe(topic, dlqGroup, SubscriptionStore.OUTBOX, subscriptionOptions))
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "combined"), 3))
                .compose(messageId ->
                    // retryGroup fails once (retry_count=0, below max_retries=3)
                    tracker.markFailed(messageId, retryGroup, topic, "transient")
                        // dlqGroup fails 4 times: retry_count reaches 3 = max_retries  exhausted
                        .compose(v -> tracker.markFailed(messageId, dlqGroup, topic, "fail 1"))
                        .compose(v -> tracker.markFailed(messageId, dlqGroup, topic, "fail 2"))
                        .compose(v -> tracker.markFailed(messageId, dlqGroup, topic, "fail 3"))
                        .compose(v -> tracker.markFailed(messageId, dlqGroup, topic, "fail 4"))
                        .compose(v -> retryService.processFailedMessages())
                        .compose(result -> {
                            assertEquals(1, result.retriedCount(), "retryGroup should be retried");
                            assertEquals(1, result.dlqCount(), "dlqGroup should go to DLQ");
                            return getTrackingRowStatus(messageId, retryGroup)
                                    .compose(retryStatus -> getTrackingRowStatus(messageId, dlqGroup)
                                            .map(dlqStatus -> new JsonObject()
                                                    .put("retry", retryStatus)
                                                    .put("dlq", dlqStatus)));
                        }))
                .onComplete(testContext.succeeding(statuses -> testContext.verify(() -> {
                    assertEquals("PENDING", statuses.getJsonObject("retry").getString("status"),
                            "retryGroup should be PENDING");
                    assertEquals("DEAD_LETTER", statuses.getJsonObject("dlq").getString("status"),
                            "dlqGroup should be DEAD_LETTER");
                    testContext.completeNow();
                })));

    }

    @Test
    public void testProcessFailedMessagesWithNoFailures(VertxTestContext testContext) {

        retryService.processFailedMessages()
                .onComplete(testContext.succeeding(result -> testContext.verify(() -> {
                    assertEquals(0, result.retriedCount());
                    assertEquals(0, result.dlqCount());
                    testContext.completeNow();
                })));

    }

    // ========================================================================
    // Edge Case Tests
    // ========================================================================

    @Test
    public void testMaxRetriesOfOneGoesDirectlyToDlq(VertxTestContext testContext) {

        String topic = "test-maxretries-one-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";

        createTopicAndSubscribe(topic, groupName)
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "one-retry"), 1))
                .compose(messageId ->
                    // markFailed #1: INSERT  retry_count=0
                    // markFailed #2: ON CONFLICT  retry_count=1 = max_retries=1  exhausted
                    tracker.markFailed(messageId, groupName, topic, "only error")
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "second error"))
                        .compose(v -> retryService.processFailedMessages())
                        .compose(result -> {
                            // retryGroup: retry_count=0 < max_retries=1: retriable... but wait
                            // Actually retry_count=1 = max_retries=1: exhausted!
                            // Both should go to DLQ
                            assertEquals(1, result.dlqCount(),
                                    "Should move to DLQ");
                            return getTrackingRowStatus(messageId, groupName);
                        }))
                .onComplete(testContext.succeeding(status -> testContext.verify(() -> {
                    assertEquals("DEAD_LETTER", status.getString("status"));
                    testContext.completeNow();
                })));

    }

    @Test
    public void testMultipleGroupsOnSameMessageMixedOutcomes(VertxTestContext testContext) {

        String topic = "test-multi-group-mixed-" + UUID.randomUUID().toString().substring(0, 8);
        String completedGroup = "completed-group";
        String retryGroup = "retry-group";
        String dlqGroup = "dlq-group";

        TopicConfig topicConfig = TopicConfig.builder()
                .topic(topic)
                .semantics(TopicSemantics.PUB_SUB)
                .build();
        SubscriptionOptions subscriptionOptions = SubscriptionOptions.builder().build();

        topicConfigService.createTopic(topicConfig)
                .compose(v -> subscriptionManager.subscribe(topic, completedGroup, SubscriptionStore.OUTBOX, subscriptionOptions))
                .compose(v -> subscriptionManager.subscribe(topic, retryGroup, SubscriptionStore.OUTBOX, subscriptionOptions))
                .compose(v -> subscriptionManager.subscribe(topic, dlqGroup, SubscriptionStore.OUTBOX, subscriptionOptions))
                .compose(v -> insertMessageWithMaxRetries(topic, new JsonObject().put("test", "mixed-groups"), 3))
                .compose(messageId ->
                    // completedGroup: COMPLETED
                    tracker.markCompleted(messageId, completedGroup, topic)
                        // retryGroup: FAILED once (retry_count=0, below max_retries=3)
                        .compose(v -> tracker.markFailed(messageId, retryGroup, topic, "retry me"))
                        // dlqGroup: FAILED 4 times  retry_count=3 = max_retries  exhausted
                        .compose(v -> tracker.markFailed(messageId, dlqGroup, topic, "dlq 1"))
                        .compose(v -> tracker.markFailed(messageId, dlqGroup, topic, "dlq 2"))
                        .compose(v -> tracker.markFailed(messageId, dlqGroup, topic, "dlq 3"))
                        .compose(v -> tracker.markFailed(messageId, dlqGroup, topic, "dlq 4"))
                        .compose(v -> retryService.processFailedMessages())
                        .compose(result -> {
                            assertEquals(1, result.retriedCount(), "retryGroup should be retried");
                            assertEquals(1, result.dlqCount(), "dlqGroup should go to DLQ");
                            return getTrackingRowStatus(messageId, completedGroup)
                                    .compose(cs -> getTrackingRowStatus(messageId, retryGroup)
                                    .compose(rs -> getTrackingRowStatus(messageId, dlqGroup)
                                    .map(ds -> new JsonObject()
                                            .put("completed", cs)
                                            .put("retry", rs)
                                            .put("dlq", ds))));
                        }))
                .onComplete(testContext.succeeding(statuses -> testContext.verify(() -> {
                    assertEquals("COMPLETED", statuses.getJsonObject("completed").getString("status"));
                    assertEquals("PENDING", statuses.getJsonObject("retry").getString("status"));
                    assertEquals("DEAD_LETTER", statuses.getJsonObject("dlq").getString("status"));
                    testContext.completeNow();
                })));

    }

    @Test
    public void testDlqEntryContainsOriginalMessageData(VertxTestContext testContext) {

        String topic = "test-dlq-data-" + UUID.randomUUID().toString().substring(0, 8);
        String groupName = "group1";
        String correlationId = "corr-" + UUID.randomUUID().toString().substring(0, 8);
        String messageGroup = "msg-group-" + UUID.randomUUID().toString().substring(0, 8);
        JsonObject payload = new JsonObject()
                .put("event", "trade.executed")
                .put("amount", 1500.00);

        createTopicAndSubscribe(topic, groupName)
                // max_retries=2: after 3 markFailed calls, retry_count=2 = max_retries  exhausted
                .compose(v -> insertMessageWithDetails(topic, payload, 2, correlationId, messageGroup))
                .compose(messageId ->
                    tracker.markFailed(messageId, groupName, topic, "error 1")
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "error 2"))
                        .compose(v -> tracker.markFailed(messageId, groupName, topic, "final error"))
                        .compose(v -> retryService.moveExhaustedToDlq())
                        .compose(dlqCount -> getDlqEntryForTopic(topic)))
                .onComplete(testContext.succeeding(dlq -> testContext.verify(() -> {
                    assertNotNull(dlq, "DLQ entry should exist");
                    assertEquals(topic, dlq.getString("topic"));
                    assertEquals(correlationId, dlq.getString("correlation_id"));
                    assertEquals(messageGroup, dlq.getString("message_group"));
                    assertTrue(dlq.getString("failure_reason").contains("final error"));
                    assertEquals(2, dlq.getInteger("retry_count"),
                            "DLQ retry_count should reflect exhausted retries");
                    testContext.completeNow();
                })));

    }

    // ========================================================================
    // Helper Methods
    // ========================================================================

    private Future<Void> createTopicAndSubscribe(String topic, String groupName) {
        TopicConfig topicConfig = TopicConfig.builder()
                .topic(topic)
                .semantics(TopicSemantics.QUEUE)
                .build();
        SubscriptionOptions subscriptionOptions = SubscriptionOptions.builder().build();

        return topicConfigService.createTopic(topicConfig)
                .compose(v -> subscriptionManager.subscribe(topic, groupName, SubscriptionStore.OUTBOX, subscriptionOptions));
    }

    private Future<Long> insertMessageWithMaxRetries(String topic, JsonObject payload, int maxRetries) {
        return connectionManager.withTransaction("peegeeq-main", connection -> {
            String sql = """
                INSERT INTO outbox (topic, payload, created_at, status, max_retries)
                VALUES ($1, $2::jsonb, $3, 'PENDING', $4)
                RETURNING id
                """;
            Tuple params = Tuple.of(topic, payload, OffsetDateTime.now(ZoneOffset.UTC), maxRetries);
            return connection.preparedQuery(sql).execute(params)
                    .map(rows -> rows.iterator().next().getLong("id"));
        });
    }

    private Future<Long> insertMessageWithDetails(String topic, JsonObject payload, int maxRetries,
                                                   String correlationId, String messageGroup) {
        return connectionManager.withTransaction("peegeeq-main", connection -> {
            String sql = """
                INSERT INTO outbox (topic, payload, created_at, status, max_retries, correlation_id, message_group)
                VALUES ($1, $2::jsonb, $3, 'PENDING', $4, $5, $6)
                RETURNING id
                """;
            Tuple params = Tuple.of(topic, payload, OffsetDateTime.now(ZoneOffset.UTC), maxRetries,
                    correlationId, messageGroup);
            return connection.preparedQuery(sql).execute(params)
                    .map(rows -> rows.iterator().next().getLong("id"));
        });
    }

    private Future<JsonObject> getTrackingRowStatus(Long messageId, String groupName) {
        return connectionManager.withConnection("peegeeq-main", connection -> {
            String sql = """
                SELECT id, status, error_message, retry_count
                FROM outbox_consumer_groups
                WHERE message_id = $1 AND group_name = $2
                """;
            return connection.preparedQuery(sql).execute(Tuple.of(messageId, groupName))
                    .map(rows -> {
                        Row row = rows.iterator().next();
                        return new JsonObject()
                                .put("id", row.getLong("id"))
                                .put("status", row.getString("status"))
                                .put("error_message", row.getString("error_message"))
                                .put("retry_count", row.getInteger("retry_count"));
                    });
        });
    }

    private Future<JsonObject> getDlqEntryForTopic(String topic) {
        return connectionManager.withConnection("peegeeq-main", connection -> {
            String sql = """
                SELECT original_table, original_id, topic, failure_reason, retry_count,
                       correlation_id, message_group
                FROM dead_letter_queue
                WHERE topic = $1
                ORDER BY failed_at DESC
                LIMIT 1
                """;
            return connection.preparedQuery(sql).execute(Tuple.of(topic))
                    .map(rows -> {
                        if (!rows.iterator().hasNext()) {
                            return null;
                        }
                        Row row = rows.iterator().next();
                        return new JsonObject()
                                .put("original_table", row.getString("original_table"))
                                .put("original_id", row.getLong("original_id"))
                                .put("topic", row.getString("topic"))
                                .put("failure_reason", row.getString("failure_reason"))
                                .put("retry_count", row.getInteger("retry_count"))
                                .put("correlation_id", row.getString("correlation_id"))
                                .put("message_group", row.getString("message_group"));
                    });
        });
    }
}
