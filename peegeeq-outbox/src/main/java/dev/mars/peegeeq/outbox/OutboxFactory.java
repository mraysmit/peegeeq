package dev.mars.peegeeq.outbox;

/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import dev.mars.peegeeq.api.messaging.MessageProducer;
import dev.mars.peegeeq.api.messaging.QueueBrowser;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.api.messaging.QueueStats;
import dev.mars.peegeeq.api.messaging.MessageConsumer;
import dev.mars.peegeeq.api.messaging.ConsumerGroup;
import dev.mars.peegeeq.api.database.DatabaseService;
import dev.mars.peegeeq.api.database.MetricsProvider;
import dev.mars.peegeeq.api.database.NoOpMetricsProvider;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.db.connection.PgConnectionManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.cloudevents.jackson.JsonFormat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Factory for creating outbox pattern message producers and consumers.
 * Uses the outbox pattern to ensure reliable message delivery through database
 * transactions.
 *
 * <p>
 * This implementation follows the QueueFactory interface pattern
 * and works with the DatabaseService interface.
 *
 * <p>
 * This class is part of the PeeGeeQ message queue system, providing
 * production-ready PostgreSQL-based message queuing capabilities.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-13
 * @version 1.0
 */
public class OutboxFactory implements QueueFactory {
    private static final Logger logger = LoggerFactory.getLogger(OutboxFactory.class);

    // DatabaseService interface support
    private final DatabaseService databaseService;

    // Configuration support
    private final PeeGeeQConfiguration configuration;

    // Client ID for pool lookup - null means use default pool
    private final String clientId;

    // Optional partitioned-consumption support (OFFSET_WATERMARK). When non-null,
    // consumer groups created by this factory will route OFFSET_WATERMARK topics
    // through PartitionedConsumerEngine. Mirrors PgNativeQueueFactory.
    private final PgConnectionManager connectionManager;
    private final String connectionServiceId;

    // Common fields
    private final ObjectMapper objectMapper;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private io.vertx.core.Future<Void> closeFuture;

    // Track created consumers and producers for proper cleanup
    private final Set<AutoCloseable> createdResources = ConcurrentHashMap.newKeySet();
    private final Set<ConsumerGroup<?>> createdConsumerGroups = ConcurrentHashMap.newKeySet();

    // Constructor using DatabaseService interface
    public OutboxFactory(DatabaseService databaseService) {
        this(databaseService, createDefaultObjectMapper(), null, null);
    }

    public OutboxFactory(DatabaseService databaseService, ObjectMapper objectMapper) {
        this(databaseService, objectMapper, null, null);
    }

    public OutboxFactory(DatabaseService databaseService, PeeGeeQConfiguration configuration) {
        this(databaseService, createDefaultObjectMapper(), configuration, null);
    }

    public OutboxFactory(DatabaseService databaseService, ObjectMapper objectMapper,
            PeeGeeQConfiguration configuration) {
        this(databaseService, objectMapper, configuration, null);
    }

    public OutboxFactory(DatabaseService databaseService, ObjectMapper objectMapper, PeeGeeQConfiguration configuration,
            String clientId) {
        this(databaseService, objectMapper, configuration, clientId, null, null);
    }

    /**
     * Constructor with partitioned-consumption support. When {@code connectionManager}
     * and {@code connectionServiceId} are non-null, consumer groups created by this
     * factory detect OFFSET_WATERMARK topics on start and route them through
     * {@link dev.mars.peegeeq.db.consumer.PartitionedConsumerEngine}. Mirrors the
     * corresponding native factory constructor.
     */
    public OutboxFactory(DatabaseService databaseService, ObjectMapper objectMapper, PeeGeeQConfiguration configuration,
            String clientId, PgConnectionManager connectionManager, String connectionServiceId) {
        this.databaseService = databaseService;
        // The configuration is required: PeeGeeQ has no default schema. When not passed
        // explicitly, it is resolved from the DatabaseService (the manager's own
        // explicit configuration) — never from ambient state.
        PeeGeeQConfiguration resolved = configuration;
        if (resolved == null
                && databaseService instanceof dev.mars.peegeeq.db.provider.PgDatabaseService pgDbService) {
            resolved = pgDbService.getPeeGeeQConfiguration();
        }
        if (resolved == null) {
            throw new IllegalStateException(
                "OutboxFactory requires a PeeGeeQConfiguration — none was passed and the "
                + "DatabaseService provides none (PeeGeeQ has no default schema)");
        }
        this.configuration = resolved;
        this.clientId = clientId; // null means use default pool
        this.connectionManager = connectionManager;
        this.connectionServiceId = connectionServiceId;
        this.objectMapper = objectMapper != null ? objectMapper : createDefaultObjectMapper();
        logger.info("Initialized OutboxFactory with configuration from {} (clientId: {}, partitioned: {})",
                configuration != null ? "explicit argument" : "DatabaseService",
                clientId != null ? clientId : "default",
                connectionManager != null ? "enabled" : "disabled");

        // Register a close hook with the manager if available (explicit
        // lifecycle, no reflection)
        if (this.databaseService instanceof dev.mars.peegeeq.api.lifecycle.LifecycleHookRegistrar registrar) {
            registrar.registerCloseHook(new dev.mars.peegeeq.api.lifecycle.PeeGeeQCloseHook() {
                @Override
                public String name() {
                    return "outbox";
                }

                @Override
                public io.vertx.core.Future<Void> closeReactive() {
                    return closeTrackedResourcesAsync();
                }
            });
            logger.debug("Registered outbox close hook with PeeGeeQManager");
        }
    }

    /**
     * Creates a message producer for the specified topic.
     *
     * @param topic       The topic to produce messages to
     * @param payloadType The type of message payload
     * @return A message producer instance
     */
    @Override
    public synchronized <T> MessageProducer<T> createProducer(String topic, Class<T> payloadType) {
        checkNotClosed();
        logger.info("Creating outbox producer for topic: {}", topic);

        if (topic == null || topic.trim().isEmpty()) {
            throw new IllegalArgumentException("Topic cannot be null or empty");
        }
        if (payloadType == null) {
            throw new IllegalArgumentException("Payload type cannot be null");
        }

        MetricsProvider metrics = getMetrics();

        if (databaseService == null) {
            throw new IllegalStateException("DatabaseService is null");
        }

        MessageProducer<T> producer = new OutboxProducer<>(databaseService, objectMapper, topic, payloadType, metrics,
                clientId);

        // Track the producer for cleanup
        createdResources.add(producer);
        return producer;
    }

    /**
     * Creates a message consumer for the specified topic.
     *
     * @param topic       The topic to consume messages from
     * @param payloadType The type of message payload
     * @return A message consumer instance
     */
    @Override
    public synchronized <T> MessageConsumer<T> createConsumer(String topic, Class<T> payloadType) {
        checkNotClosed();
        logger.info("Creating outbox consumer for topic: {}", topic);
        logger.info("OutboxFactory state - databaseService: {}, configuration: {}",
                databaseService != null ? "present" : "null",
                configuration != null ? "present" : "null");

        if (topic == null || topic.trim().isEmpty()) {
            throw new IllegalArgumentException("Topic cannot be null or empty");
        }
        if (payloadType == null) {
            throw new IllegalArgumentException("Payload type cannot be null");
        }

        if (databaseService == null) {
            throw new IllegalStateException("DatabaseService is null");
        }

        MetricsProvider metrics = getMetrics();
        logger.info("Using DatabaseService for outbox consumer on topic: {}", topic);
        MessageConsumer<T> consumer = new OutboxConsumer<>(databaseService, objectMapper, topic, payloadType, metrics,
                configuration, clientId);

        // Track the consumer for cleanup
        createdResources.add(consumer);
        return consumer;
    }

    /**
     * Creates a message consumer for the specified topic with custom configuration.
     * This method allows specifying consumer behavior such as polling interval,
     * batch size, etc.
     *
     * @param topic          The topic to consume messages from
     * @param payloadType    The type of message payload
     * @param consumerConfig The consumer configuration specifying operational
     *                       settings
     * @return A message consumer instance configured according to the provided
     *         settings
     */
    @Override
    public synchronized <T> MessageConsumer<T> createConsumer(String topic, Class<T> payloadType, Object consumerConfig) {
        checkNotClosed();

        // Validate that consumerConfig is the expected type
        if (consumerConfig != null && !(consumerConfig instanceof OutboxConsumerConfig)) {
            throw new IllegalArgumentException("consumerConfig must be an instance of OutboxConsumerConfig, got: " +
                    consumerConfig.getClass().getSimpleName());
        }

        OutboxConsumerConfig config = (OutboxConsumerConfig) consumerConfig;
        logger.info("Creating outbox consumer for topic: {} with consumer config: {}",
                topic, config != null ? config : "default");

        if (topic == null || topic.trim().isEmpty()) {
            throw new IllegalArgumentException("Topic cannot be null or empty");
        }
        if (payloadType == null) {
            throw new IllegalArgumentException("Payload type cannot be null");
        }

        if (databaseService == null) {
            throw new IllegalStateException("DatabaseService is null");
        }

        MetricsProvider metrics = getMetrics();
        logger.info("Using DatabaseService for outbox consumer on topic: {}", topic);
        MessageConsumer<T> consumer = new OutboxConsumer<>(databaseService, objectMapper, topic, payloadType, metrics,
                configuration, clientId, config);

        // Track the consumer for cleanup
        createdResources.add(consumer);
        return consumer;
    }

    /**
     * Creates a consumer group for the specified topic.
     *
     * @param groupName   The name of the consumer group
     * @param topic       The topic to consume messages from
     * @param payloadType The type of message payload
     * @return A consumer group instance
     */
    @Override
    public synchronized <T> ConsumerGroup<T> createConsumerGroup(String groupName, String topic, Class<T> payloadType) {
        checkNotClosed();
        logger.info("Creating outbox consumer group '{}' for topic: {}", groupName, topic);

        if (groupName == null || groupName.trim().isEmpty()) {
            throw new IllegalArgumentException("Group name cannot be null or empty");
        }
        if (topic == null || topic.trim().isEmpty()) {
            throw new IllegalArgumentException("Topic cannot be null or empty");
        }
        if (payloadType == null) {
            throw new IllegalArgumentException("Payload type cannot be null");
        }

        if (databaseService == null) {
            throw new IllegalStateException("DatabaseService is null");
        }

        MetricsProvider metrics = getMetrics();
        ConsumerGroup<T> consumerGroup = new OutboxConsumerGroup<>(groupName, topic, payloadType,
                databaseService, objectMapper, metrics, configuration, clientId,
                connectionManager, connectionServiceId);

        // Track the consumer group for cleanup
        createdConsumerGroups.add(consumerGroup);
        return consumerGroup;
    }

    @Override
    public <T> io.vertx.core.Future<QueueBrowser<T>> createBrowser(String topic, Class<T> payloadType) {
        try {
            checkNotClosed();
        } catch (IllegalStateException e) {
            return io.vertx.core.Future.failedFuture(e);
        }
        logger.debug("Creating browser for topic: {}", topic);

        if (topic == null || topic.trim().isEmpty()) {
            return io.vertx.core.Future.failedFuture(new IllegalArgumentException("Topic cannot be null or empty"));
        }
        if (payloadType == null) {
            return io.vertx.core.Future.failedFuture(new IllegalArgumentException("Payload type cannot be null"));
        }

        return getPool().compose(pool -> {
            if (pool == null) {
                return io.vertx.core.Future.failedFuture(new IllegalStateException("Pool not available for browser creation"));
            }
            String schema = configuration.getDatabaseConfig().getSchema();
            // Pass Vertx so the browser's tail() (live non-destructive poll-observe) can schedule
            // its periodic poll — same Vertx source OutboxConsumer uses.
            synchronized (this) {
                // The factory can close while the pool request is pending.
                checkNotClosed();
                OutboxQueueBrowser<T> browser = new OutboxQueueBrowser<>(
                        topic, payloadType, pool, objectMapper, schema, databaseService.getVertx(),
                        createdResources::remove);
                createdResources.add(browser);
                return io.vertx.core.Future.succeededFuture(browser);
            }
        });
    }

    @Override
    public String getImplementationType() {
        return "outbox";
    }

    @Override
    public dev.mars.peegeeq.api.subscription.SubscriptionStore getSubscriptionStore() {
        return dev.mars.peegeeq.api.subscription.SubscriptionStore.OUTBOX;
    }

    @Override
    public io.vertx.core.Future<Boolean> isHealthy() {
        if (closed.getAcquire()) {
            return io.vertx.core.Future.succeededFuture(false);
        }

        if (databaseService != null) {
            // Truly async health check via ConnectionProvider
            return databaseService.getConnectionProvider()
                    .isHealthy()
                    .transform(ar -> {
                        if (ar.failed()) {
                            logger.warn("Async health check failed for outbox queue factory", ar.cause());
                            return io.vertx.core.Future.succeededFuture(false);
                        }
                        return io.vertx.core.Future.succeededFuture(ar.result());
                    });
        }
        return io.vertx.core.Future.succeededFuture(false);
    }

    @Override
    public io.vertx.core.Future<QueueStats> getStats(String topic) {
        if (closed.getAcquire()) {
            return io.vertx.core.Future.failedFuture(new IllegalStateException("Factory is closed"));
        }
        logger.debug("Getting stats async for topic: {}", topic);

        String sql = """
                SELECT
                    COUNT(*) as total,
                    COUNT(*) FILTER (WHERE status = 'PENDING') as pending,
                    COUNT(*) FILTER (WHERE status = 'COMPLETED') as processed,
                    COUNT(*) FILTER (WHERE status = 'PROCESSING') as in_flight,
                    COUNT(*) FILTER (WHERE status = 'DEAD_LETTER') as dead_lettered,
                    MIN(created_at) as first_message,
                    MAX(created_at) as last_message
                FROM %s
                WHERE topic = $1
                """.formatted(qualifyTable("outbox"));

        return getPool()
                .compose(pool -> {
                    if (pool == null) {
                        logger.warn("Pool not available for async stats query");
                        return io.vertx.core.Future.succeededFuture(
                                dev.mars.peegeeq.api.messaging.QueueStats.basic(topic, 0, 0, 0));
                    }
                    return pool.preparedQuery(sql)
                            .execute(io.vertx.sqlclient.Tuple.of(topic))
                            .map(result -> {
                                if (result.rowCount() == 0) {
                                    return dev.mars.peegeeq.api.messaging.QueueStats.basic(topic, 0, 0, 0);
                                }

                                var row = result.iterator().next();
                                long total = row.getLong("total");
                                long pending = row.getLong("pending");
                                long processed = row.getLong("processed");
                                long inFlight = row.getLong("in_flight");
                                long deadLettered = row.getLong("dead_lettered");
                                java.time.Instant firstMessage = row.getLocalDateTime("first_message") != null
                                        ? row.getLocalDateTime("first_message").toInstant(java.time.ZoneOffset.UTC)
                                        : null;
                                java.time.Instant lastMessage = row.getLocalDateTime("last_message") != null
                                        ? row.getLocalDateTime("last_message").toInstant(java.time.ZoneOffset.UTC)
                                        : null;

                                double messagesPerSecond = 0.0;
                                if (firstMessage != null && lastMessage != null && total > 1) {
                                    long durationSeconds = java.time.Duration.between(firstMessage, lastMessage)
                                            .getSeconds();
                                    if (durationSeconds > 0) {
                                        messagesPerSecond = (double) total / durationSeconds;
                                    }
                                }

                                // App-side distributions (telemetry G1/G2) — the
                                // per-topic histograms the outbox consumer feeds
                                // at ack (processing) and claim (delivery). Null
                                // when this instance has processed/claimed
                                // nothing; the previously hardcoded 0.0 average
                                // is real when samples exist.
                                var processingPercentiles =
                                        getMetrics().getProcessingTimePercentiles(topic);
                                var deliveryPercentiles =
                                        getMetrics().getDeliveryLatencyPercentiles(topic);
                                double avgProcessingTimeMs =
                                        processingPercentiles != null ? processingPercentiles.meanMs() : 0.0;

                                return new dev.mars.peegeeq.api.messaging.QueueStats(
                                        topic, total, pending, processed, inFlight, deadLettered,
                                        messagesPerSecond, avgProcessingTimeMs, firstMessage, lastMessage,
                                        processingPercentiles, deliveryPercentiles);
                            });
                })
                .onFailure(err ->
                    logger.warn("Failed to get async stats for topic {}: {}", topic, err.getMessage()));
    }

    @Override
    public io.vertx.core.Future<Long> countMessages(String topic) {
        if (closed.getAcquire()) {
            return io.vertx.core.Future.failedFuture(new IllegalStateException("Factory is closed"));
        }

        String sql = "SELECT COUNT(*) AS total FROM %s WHERE topic = $1"
                .formatted(qualifyTable("outbox"));

        return getPool()
                .compose(pool -> {
                    if (pool == null) {
                        return io.vertx.core.Future.failedFuture(
                                new IllegalStateException("Pool not available for message count"));
                    }
                    return pool.preparedQuery(sql)
                            .execute(io.vertx.sqlclient.Tuple.of(topic))
                            .map(result -> result.iterator().hasNext() ? result.iterator().next().getLong("total") : 0L);
                });
    }

    @Override
    public io.vertx.core.Future<Integer> purgeMessages(String topic) {
        if (closed.getAcquire()) {
            return io.vertx.core.Future.failedFuture(new IllegalStateException("Factory is closed"));
        }

        logger.info("Purging outbox queue messages for topic: {}", topic);

        String sql = "DELETE FROM %s WHERE topic = $1"
                .formatted(qualifyTable("outbox"));

        return getPool()
                .compose(pool -> {
                    if (pool == null) {
                        return io.vertx.core.Future.failedFuture(
                                new IllegalStateException("Pool not available for message purge"));
                    }
                    return pool.preparedQuery(sql)
                            .execute(io.vertx.sqlclient.Tuple.of(topic))
                            .map(result -> result.rowCount());
                });
    }

    private io.vertx.core.Future<io.vertx.sqlclient.Pool> getPool() {
        if (databaseService != null) {
            return databaseService.getConnectionProvider().getReactivePool(clientId);
        }
        return io.vertx.core.Future.succeededFuture(null);
    }

    /**
     * Awaits shutdown of all tracked consumers, consumer groups and browsers.
     * Idempotent safe to call from both the close hook and explicit close().
     */
    private synchronized io.vertx.core.Future<Void> closeTrackedResourcesAsync() {
        if (closeFuture != null) {
            return closeFuture;
        }
        closed.set(true);

        logger.info("Closing {} tracked resources", createdResources.size() + createdConsumerGroups.size());

        java.util.List<io.vertx.core.Future<Void>> asyncCloses = new java.util.ArrayList<>();
        for (ConsumerGroup<?> group : createdConsumerGroups) {
            asyncCloses.add(group.close()
                .onFailure(e -> logger.error("Error closing consumer group", e)));
        }
        createdConsumerGroups.clear();
        for (AutoCloseable resource : createdResources) {
            if (resource instanceof OutboxConsumer<?> consumer) {
                asyncCloses.add(consumer.closeAsync()
                        .onFailure(e -> logger.error("Error closing outbox consumer", e)));
            } else if (resource instanceof OutboxQueueBrowser<?> browser) {
                asyncCloses.add(browser.closeAsync()
                        .onFailure(e -> logger.error("Error closing outbox browser", e)));
            } else {
                try {
                    resource.close();
                    logger.debug("Closed resource: {}", resource.getClass().getSimpleName());
                } catch (Exception e) {
                    logger.error("Error closing resource {}",
                            resource.getClass().getSimpleName(), e);
                    asyncCloses.add(io.vertx.core.Future.failedFuture(e));
                }
            }
        }
        createdResources.clear();

        if (asyncCloses.isEmpty()) {
            logger.info("OutboxFactory closed successfully");
            closeFuture = io.vertx.core.Future.succeededFuture();
            return closeFuture;
        }

        closeFuture = io.vertx.core.Future.join(asyncCloses)
            .<Void>mapEmpty()
            .onSuccess(v -> logger.info("OutboxFactory closed successfully"))
            .onFailure(error -> logger.error("OutboxFactory close failed", error));
        return closeFuture;
    }

    @Override
    public io.vertx.core.Future<Void> close() {
        return closeTrackedResourcesAsync();
    }

    /**
     * Legacy close method for backward compatibility.
     */
    public void closeLegacy() {
        close().onFailure(e -> logger.error("Error during legacy close", e));
    }

    private MetricsProvider getMetrics() {
        // Get metrics from DatabaseService
        if (databaseService != null) {
            return databaseService.getMetricsProvider();
        }
        return NoOpMetricsProvider.INSTANCE;
    }

    private void checkNotClosed() {
        if (closed.getAcquire()) {
            throw new IllegalStateException("Queue factory is closed");
        }
    }

    long trackedBrowserCount() {
        return createdResources.stream().filter(OutboxQueueBrowser.class::isInstance).count();
    }

    /**
     * Gets the ObjectMapper used by this factory.
     *
     * @return The ObjectMapper instance
     */
    public ObjectMapper getObjectMapper() {
        return objectMapper;
    }

    /**
     * Creates a default ObjectMapper with JSR310 support for Java 8 time types and
     * CloudEvents support.
     */
    private static ObjectMapper createDefaultObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.registerModule(JsonFormat.getCloudEventJacksonModule());
        return mapper;
    }

    /**
     * Quotes a SQL identifier (e.g. schema name) using double-quote escaping
     * per the SQL standard. This prevents SQL injection and ensures reserved words
     * like "order" or "select" are treated as identifiers, not keywords.
     */
    static String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /**
     * Returns a fully-qualified table reference when a schema name is configured,
     * or an unqualified table name when schema is null (relies on connection search_path).
     */
    private String qualifyTable(String tableName) {
        String schema = configuration.getDatabaseConfig().getSchema();
        return schema != null ? quoteIdentifier(schema) + "." + tableName : tableName;
    }
}
