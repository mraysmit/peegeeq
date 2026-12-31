package dev.mars.peegeeq.pgqueue;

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

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.peegeeq.api.database.DatabaseService;
import dev.mars.peegeeq.api.database.MetricsProvider;
import dev.mars.peegeeq.api.database.NoOpMetricsProvider;
import dev.mars.peegeeq.api.tracing.TraceContextUtil;
import dev.mars.peegeeq.api.tracing.TraceCtx;
import dev.mars.peegeeq.api.messaging.Message;
import dev.mars.peegeeq.api.messaging.MessageHandler;
import dev.mars.peegeeq.api.messaging.MessageConsumer;
import dev.mars.peegeeq.api.messaging.ConsumerGroupMember;
import dev.mars.peegeeq.api.messaging.ConsumerGroupStats;
import dev.mars.peegeeq.api.messaging.ConsumerMemberStats;
import dev.mars.peegeeq.api.messaging.DeliveryOutcome;
import dev.mars.peegeeq.api.messaging.SubscriptionOptions;
import dev.mars.peegeeq.api.subscription.SubscriptionService;
import dev.mars.peegeeq.api.subscription.SubscriptionStore;
import dev.mars.peegeeq.db.config.PeeGeeQConfiguration;
import dev.mars.peegeeq.db.connection.PgConnectionManager;
import dev.mars.peegeeq.db.consumer.PartitionedConsumerEngine;
import io.vertx.core.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * Native PostgreSQL implementation of a consumer group.
 * Provides load balancing and message filtering across multiple consumers.
 * 
 * @param <T> The type of message payload
 * 
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-14
 * @version 1.0
 */
public class PgNativeConsumerGroup<T> implements dev.mars.peegeeq.api.messaging.ConsumerGroup<T> {
    
    private static final Logger logger = LoggerFactory.getLogger(PgNativeConsumerGroup.class);

    /**
     * Lifecycle states for the consumer group. Transitions:
     * <pre>
     *   NEW  STARTING  ACTIVE  STOPPING  NEW (restartable)
     *   Any state  CLOSED (terminal)
     * </pre>
     */
    enum State { NEW, STARTING, ACTIVE, STOPPING, CLOSED }
    
    private final String groupName;
    private final String topic;
    private final Class<T> payloadType;
    private final VertxPoolAdapter poolAdapter;
    private final ObjectMapper objectMapper;
    private final MetricsProvider metrics;
    private final PeeGeeQConfiguration configuration;
    private final DatabaseService databaseService;
    private final BiFunction<Long, OffsetDateTime, NativeGroupConsumer<T>> referenceCountingConsumerFactory;
    private final Instant createdAt;

    private final Map<String, PgNativeConsumerGroupMember<T>> members = new ConcurrentHashMap<>();
    private final AtomicReference<State> state = new AtomicReference<>(State.NEW);
    private final AtomicLong totalMessagesProcessed = new AtomicLong(0);
    private final AtomicLong totalMessagesFailed = new AtomicLong(0);
    private final AtomicLong totalMessagesFiltered = new AtomicLong(0);

    private volatile Predicate<Message<T>> groupFilter;
    private volatile MessageConsumer<T> underlyingConsumer;
    private volatile boolean startedWithSubscription;

    // Partitioned consumption (OFFSET_WATERMARK mode)
    private final PgConnectionManager connectionManager;
    private final String connectionServiceId;
    private volatile PartitionedConsumerEngine<T> partitionedEngine;
    private volatile Future<Void> startFuture;
    private Future<Void> stopFuture;
    private Future<Void> closeFuture;

    @FunctionalInterface
    private interface DuplicateExceptionFactory {
        RuntimeException create();
    }

    private record NativeQueueStartPosition(Long minimumMessageId, OffsetDateTime minimumCreatedAt) {
        private static NativeQueueStartPosition allAvailable() {
            return new NativeQueueStartPosition(null, null);
        }
    }

    // Single canonical constructor. The earlier telescoping overloads (6-, 7-, 8-arg) were
    // removed: production builds groups only through this full form (PgNativeQueueFactory),
    // and the short overloads existed only to let tests pass null for configuration /
    // databaseService / connectionManager — the optional-via-null pattern that PeeGeeQ
    // has eliminated (a null configuration now fails fast when the group starts).
    public PgNativeConsumerGroup(String groupName, String topic, Class<T> payloadType,
                                VertxPoolAdapter poolAdapter, ObjectMapper objectMapper,
                                MetricsProvider metrics, PeeGeeQConfiguration configuration,
                                DatabaseService databaseService,
                                PgConnectionManager connectionManager, String connectionServiceId) {
        this(groupName, topic, payloadType, poolAdapter, objectMapper, metrics, configuration,
                databaseService, connectionManager, connectionServiceId,
                (minimumMessageId, minimumCreatedAt) -> new PgNativeQueueConsumer<>(
                        poolAdapter, objectMapper, topic, payloadType,
                        metrics != null ? metrics : NoOpMetricsProvider.INSTANCE,
                        configuration, minimumMessageId, minimumCreatedAt));
    }

    PgNativeConsumerGroup(String groupName, String topic, Class<T> payloadType,
                          VertxPoolAdapter poolAdapter, ObjectMapper objectMapper,
                          MetricsProvider metrics, PeeGeeQConfiguration configuration,
                          DatabaseService databaseService,
                          PgConnectionManager connectionManager, String connectionServiceId,
                          BiFunction<Long, OffsetDateTime, NativeGroupConsumer<T>> referenceCountingConsumerFactory) {
        this.groupName = groupName;
        this.topic = topic;
        this.payloadType = payloadType;
        this.poolAdapter = poolAdapter;
        this.objectMapper = objectMapper;
        this.metrics = metrics != null ? metrics : NoOpMetricsProvider.INSTANCE;
        this.configuration = configuration;
        this.databaseService = databaseService;
        this.connectionManager = connectionManager;
        this.connectionServiceId = connectionServiceId;
        this.referenceCountingConsumerFactory = Objects.requireNonNull(
                referenceCountingConsumerFactory, "referenceCountingConsumerFactory");
        this.createdAt = Instant.now();

        logger.info("Created consumer group '{}' for topic '{}' with configuration: {}, partitioned: {}",
            groupName, topic, configuration != null ? "enabled" : "disabled",
            connectionManager != null ? "enabled" : "disabled");
    }

    // -- Package-private accessors for testing --

    State getState() {
        return state.getAcquire();
    }
    
    @Override
    public String getGroupName() {
        return groupName;
    }
    
    @Override
    public String getTopic() {
        return topic;
    }
    
    @Override
    public ConsumerGroupMember<T> addConsumer(String consumerId, MessageHandler<T> handler) {
        return addConsumer(consumerId, handler, null);
    }
    
    @Override
    public ConsumerGroupMember<T> addConsumer(String consumerId, MessageHandler<T> handler, 
                                             Predicate<Message<T>> messageFilter) {
        return registerConsumer(consumerId, handler, messageFilter,
            () -> new IllegalArgumentException(
                "Consumer with ID '" + consumerId + "' already exists in group"));
    }

    private ConsumerGroupMember<T> registerConsumer(
            String consumerId,
            MessageHandler<T> handler,
            Predicate<Message<T>> messageFilter,
            DuplicateExceptionFactory duplicateException) {
        if (state.getAcquire() == State.CLOSED) {
            throw new IllegalStateException("Consumer group is closed");
        }
        
        PgNativeConsumerGroupMember<T> member = new PgNativeConsumerGroupMember<>(
            consumerId, groupName, topic, handler, messageFilter, this
        );
        
        PgNativeConsumerGroupMember<T> existing = members.putIfAbsent(consumerId, member);
        if (existing != null) {
            throw duplicateException.create();
        }
        
        // If the group is already active, start the new member
        if (state.getAcquire() == State.ACTIVE) {
            member.start();
        }
        
        logger.info("Added consumer '{}' to group '{}' for topic '{}'", consumerId, groupName, topic);
        return member;
    }
    
    @Override
    public boolean removeConsumer(String consumerId) {
        PgNativeConsumerGroupMember<T> member = members.remove(consumerId);
        if (member != null) {
            member.stop();
            member.close();
            logger.info("Removed consumer '{}' from group '{}' for topic '{}'", consumerId, groupName, topic);
            return true;
        }
        return false;
    }
    
    @Override
    public Set<String> getConsumerIds() {
        return new HashSet<>(members.keySet());
    }
    
    @Override
    public int getActiveConsumerCount() {
        return (int) members.values().stream()
            .filter(PgNativeConsumerGroupMember::isActive)
            .count();
    }
    
    @Override
    public synchronized Future<Void> start() {
        if (!state.compareAndSet(State.NEW, State.STARTING)) {
            State current = state.getAcquire();
            if (current == State.CLOSED) {
                return Future.failedFuture(new IllegalStateException("Consumer group is closed"));
            }
            if (current == State.ACTIVE) {
                return Future.succeededFuture();
            }
            if (current == State.STARTING) {
                return startFuture;
            }
            return Future.failedFuture(new IllegalStateException("Cannot start consumer group in state: " + current));
        }

        startFuture = startInternal(NativeQueueStartPosition.allAvailable())
                .onFailure(err -> {
                    String msg = err.getMessage();
                    if (msg != null && msg.contains("Consumer group closed during startup")) {
                        logger.debug("Consumer group '{}' startup aborted - closed before startup completed", groupName);
                    } else {
                        logger.error("Failed to start consumer group '{}': {}", groupName, msg);
                    }
                    state.compareAndSet(State.STARTING, State.NEW);
                });
        return startFuture;
    }

    /**
     * Starts the partitioned consumption engine for OFFSET_WATERMARK topics.
     * The engine handles join, fetch, dispatch, and commit internally.
     *
     * @return future completing when the engine is started and members are active
     */
    private Future<Void> startPartitioned() {
        String instanceId = groupName + "-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        PartitionedConsumerEngine<T> engine = new PartitionedConsumerEngine<>(
                poolAdapter.getVertx(), connectionManager, connectionServiceId,
                topic, groupName, instanceId, payloadType, objectMapper
        );
        partitionedEngine = engine;

        // Collect the first member's handler (or the distributeMessage handler)
        MessageHandler<T> handler = message -> partitionedResult(distributeMessage(message));

        return engine.start(handler)
                .compose(v -> {
                    // CAS: only transition if still STARTING (close() may have set CLOSED)
                    if (!state.compareAndSet(State.STARTING, State.ACTIVE)) {
                        logger.warn("Consumer group '{}' was closed during startup, aborting", groupName);
                        IllegalStateException startupAbort =
                                new IllegalStateException("Consumer group closed during startup");
                        return engine.stop()
                                .onFailure(stopErr ->
                                    logger.warn("Failed to stop engine during startup abort: {}", stopErr.getMessage()))
                                .compose(v2 -> Future.<Void>failedFuture(startupAbort), stopErr -> {
                                    startupAbort.addSuppressed(stopErr);
                                    return Future.<Void>failedFuture(startupAbort);
                                });
                    }
                    // Start all existing members only after engine is ready
                    members.values().forEach(PgNativeConsumerGroupMember::start);
                    logger.info("Consumer group '{}' started in OFFSET_WATERMARK mode with {} members",
                            groupName, members.size());
                    return Future.<Void>succeededFuture();
                })
                .onFailure(err -> {
                    String msg = err.getMessage();
                    if (msg != null && msg.contains("Consumer group closed during startup")) {
                        logger.debug("Partitioned engine startup aborted for group '{}' - closed before startup completed", groupName);
                    } else {
                        logger.error("Failed to start partitioned engine for group '{}': {}", groupName, msg);
                    }
                    if (partitionedEngine == engine) {
                        partitionedEngine = null;
                    }
                    state.compareAndSet(State.STARTING, State.NEW);
                });
    }

    /**
     * Core startup logic. Assumes state is already STARTING.
     * Detects topic mode, starts the appropriate engine, and sets state to ACTIVE on success
     * or resets to NEW on failure.
     *
     * @return future completing when the consumer group is fully started
     */
    private Future<Void> startInternal(NativeQueueStartPosition startPosition) {
        logger.info("Starting consumer group '{}' for topic '{}'", groupName, topic);

        if (connectionManager != null) {
            return PartitionedConsumerEngine.isOffsetWatermarkTopic(connectionManager, connectionServiceId, topic)
                    .onFailure(err -> logger.error(
                            "Failed to detect completion-tracking mode for topic '{}': {}",
                            topic, err.getMessage(), err))
                    .compose(isOffsetWatermark -> {
                        if (isOffsetWatermark) {
                            return startPartitioned();
                        } else {
                            return startReferenceCounting(startPosition);
                        }
                    });
        } else {
            return startReferenceCounting(startPosition);
        }
    }

    /**
     * Starts in reference-counting mode. The group becomes active after recovery.
     */
    private Future<Void> startReferenceCounting(NativeQueueStartPosition startPosition) {
        try {
            return startReferenceCountingInternal(startPosition)
                    .onFailure(err -> {
                        boolean reset = state.compareAndSet(State.STARTING, State.NEW);
                        if (!reset) {
                            reset = state.compareAndSet(State.ACTIVE, State.NEW);
                        }
                        if (reset) {
                            members.values().forEach(PgNativeConsumerGroupMember::stop);
                            if (underlyingConsumer != null) {
                                underlyingConsumer.close();
                                underlyingConsumer = null;
                            }
                        }
                    });
        } catch (Exception e) {
            state.compareAndSet(State.STARTING, State.NEW);
            return Future.failedFuture(e);
        }
    }

    /**
     * Original start path for REFERENCE_COUNTING topics.
     */
    private Future<Void> startReferenceCountingInternal(NativeQueueStartPosition startPosition) {
        // Create the underlying consumer that will receive all messages
        // The configuration is required: the consumer's LISTEN channel derives from
        // the configured schema — PeeGeeQ has no default schema.
        NativeGroupConsumer<T> consumer = referenceCountingConsumerFactory.apply(
                startPosition.minimumMessageId(), startPosition.minimumCreatedAt());
        underlyingConsumer = consumer;

        // An acknowledged LISTEN can deliver its recovery batch before subscribeGroup completes.
        // Activate members for that batch while keeping the group in STARTING until it settles.
        return consumer.subscribeGroup(groupName, message -> {
                    if (state.getAcquire() == State.STARTING) {
                        members.values().forEach(PgNativeConsumerGroupMember::start);
                    }
                    if (state.getAcquire() == State.CLOSED) {
                        return Future.succeededFuture(DeliveryOutcome.UNAVAILABLE);
                    }
                    return distributeMessage(message);
                })
                .compose(v -> {
                    if (!state.compareAndSet(State.STARTING, State.ACTIVE)) {
                        consumer.close();
                        if (underlyingConsumer == consumer) {
                            underlyingConsumer = null;
                        }
                        return Future.<Void>failedFuture(
                            new IllegalStateException("Consumer group closed during startup"));
                    }
                    members.values().forEach(PgNativeConsumerGroupMember::start);
                    logger.info(
                        "Consumer group '{}' started in REFERENCE_COUNTING mode with {} members",
                        groupName, members.size());
                    return Future.<Void>succeededFuture();
                })
                .onFailure(err -> {
                    State current = state.getAcquire();
                    if (current == State.CLOSED || current == State.STOPPING) {
                        logger.debug("Consumer group subscription aborted for group '{}' topic '{}' - consumer closed",
                                groupName, topic);
                    } else {
                        logger.error("Failed to subscribe consumer group '{}' for topic '{}': {}",
                                groupName, topic, err.getMessage(), err);
                    }
                });
    }
    
    @Override
    public synchronized Future<Void> start(SubscriptionOptions subscriptionOptions) {
        if (subscriptionOptions == null) {
            throw new IllegalArgumentException("subscriptionOptions cannot be null");
        }

        State current = state.getAcquire();
        if (current == State.CLOSED) {
            return Future.failedFuture(
                    new IllegalStateException("Consumer group '" + groupName + "' has been closed"));
        }
        if (current == State.ACTIVE) {
            return Future.succeededFuture();
        }
        if (current == State.STARTING) {
            return startFuture;
        }

        if (!state.compareAndSet(State.NEW, State.STARTING)) {
            // Lost CAS race another thread is starting or state changed
            return Future.failedFuture(
                    new IllegalStateException("Consumer group state changed concurrently"));
        }

        logger.info("Starting consumer group '{}' for topic '{}' with subscription options: {}",
                   groupName, topic, subscriptionOptions);

        startFuture = startWithSubscription(subscriptionOptions)
                .onFailure(err -> state.compareAndSet(State.STARTING, State.NEW));
        return startFuture;
    }

    /**
     * Creates the subscription or makes it active, then starts from the stored start bound.
     *
     * <p>The subscription service resolves the start position. It reads {@code queue_messages},
     * the table of the {@link SubscriptionStore#NATIVE} store, and only when this start creates
     * the subscription. An existing subscription keeps its stored start bound.</p>
     */
    private Future<Void> startWithSubscription(SubscriptionOptions subscriptionOptions) {
        try {
            if (databaseService == null) {
                logger.warn("DatabaseService is null - cannot create subscription. " +
                        "Subscription must be created manually via SubscriptionManager before starting.");
                return resolveNativeQueueStartPosition(subscriptionOptions).compose(this::startInternal);
            }

            logger.debug("Creating subscription for group '{}' on topic '{}' with options: {}",
                    groupName, topic, subscriptionOptions);
            SubscriptionService subscriptionService = databaseService.getSubscriptionService();
            return subscriptionService.subscribe(topic, groupName, SubscriptionStore.NATIVE, subscriptionOptions)
                    .compose(v -> subscriptionService.getSubscription(topic, groupName))
                    .compose(subscription -> {
                        if (subscription == null) {
                            return Future.<Void>failedFuture(new IllegalStateException(
                                    "Subscription not found after subscribe: topic='" + topic
                                            + "', group='" + groupName + "'"));
                        }
                        // The stored start bound is authoritative. The first subscription
                        // created it, and this start does not replace it.
                        NativeQueueStartPosition storedPosition = new NativeQueueStartPosition(
                                subscription.startFromMessageId(),
                                subscription.startFromTimestamp() == null
                                        ? null
                                        : subscription.startFromTimestamp().atOffset(ZoneOffset.UTC));
                        logger.info("Subscription ready for group '{}' on topic '{}' "
                                        + "(status={}, start_from_message_id={}, start_from_timestamp={})",
                                groupName, topic, subscription.state(),
                                subscription.startFromMessageId(), subscription.startFromTimestamp());
                        startedWithSubscription = true;
                        return startInternal(storedPosition);
                    });
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }

    /**
     * Returns the start position of a start that has no subscription service.
     *
     * <p>FROM_NOW names a message id that only the subscription service resolves. A start
     * without a subscription service fails for FROM_NOW.</p>
     */
    private Future<NativeQueueStartPosition> resolveNativeQueueStartPosition(
            SubscriptionOptions subscriptionOptions) {
        try {
            return switch (subscriptionOptions.getStartPosition()) {
                case FROM_NOW -> Future.failedFuture(new IllegalStateException(
                        "FROM_NOW needs the subscription service to resolve the start position: topic='"
                                + topic + "', group='" + groupName + "'"));
                case FROM_BEGINNING -> Future.succeededFuture(
                        new NativeQueueStartPosition(1L, null));
                case FROM_MESSAGE_ID -> Future.succeededFuture(
                        new NativeQueueStartPosition(subscriptionOptions.getStartFromMessageId(), null));
                case FROM_TIMESTAMP -> Future.succeededFuture(
                        new NativeQueueStartPosition(null,
                            subscriptionOptions.getStartFromTimestamp().atOffset(ZoneOffset.UTC)));
            };
        } catch (Exception e) {
            return Future.failedFuture(e);
        }
    }
    
    @Override
    public synchronized Future<Void> stop() {
        if (state.getAcquire() == State.STOPPING && stopFuture != null) {
            return stopFuture;
        }
        if (!state.compareAndSet(State.ACTIVE, State.STOPPING)) {
            // Not active nothing to stop
            return Future.succeededFuture();
        }
        stopFuture = stopInternal()
                .onFailure(err -> logger.error("Failed to stop consumer group '{}': {}",
                        groupName, err.getMessage()));
        return stopFuture;
    }

    @Override
    public synchronized Future<Void> stopGracefully() {
        if (state.getAcquire() == State.STOPPING && stopFuture != null) {
            return stopFuture;
        }
        if (!state.compareAndSet(State.ACTIVE, State.STOPPING)) {
            // Not active nothing to stop
            return Future.succeededFuture();
        }

        if (startedWithSubscription && databaseService != null) {
            logger.info("Gracefully stopping consumer group '{}': stopping subscription for topic '{}'",
                    groupName, topic);
            stopFuture = databaseService.getSubscriptionService()
                    .stopGroup(topic, groupName)
                    .onFailure(err ->
                        logger.warn("Failed to stop subscription for group '{}' on topic '{}': {}",
                                groupName, topic, err.getMessage()))
                    .compose(v -> stopInternal(), this::stopAfterSubscriptionStopFailure);
            return stopFuture;
        }

        stopFuture = stopInternal();
        return stopFuture;
    }

    private Future<Void> stopAfterSubscriptionStopFailure(Throwable subscriptionStopFailure) {
        return stopInternal()
                .compose(v -> Future.failedFuture(subscriptionStopFailure), stopFailure -> {
                    subscriptionStopFailure.addSuppressed(stopFailure);
                    return Future.failedFuture(subscriptionStopFailure);
                });
    }

    /**
     * Internal stop logic assumes state is already STOPPING.
     * Transitions state to NEW on completion (or failure).
     *
     * @return a future that completes when the partitioned engine leave-group finishes
     *         (or succeeds immediately for reference-counting mode)
     */
    private Future<Void> stopInternal() {
        try {
            logger.info("Stopping consumer group '{}' for topic '{}'", groupName, topic);

            // Stop all members
            members.values().forEach(PgNativeConsumerGroupMember::stop);

            // Capture and stop the partitioned engine if active
            Future<Void> engineStop;
            if (partitionedEngine != null) {
                // A failed leave keeps this instance's partitions assigned until a rebalance, so
                // their messages wait: ERROR, as in OutboxConsumerGroup. andThen logs before the
                // returned Future completes.
                engineStop = partitionedEngine.stop()
                        .andThen(outcome -> {
                            if (outcome.failed()) {
                                logger.error("Error stopping partitioned engine for group '{}': {}",
                                        groupName, outcome.cause().getMessage(), outcome.cause());
                            }
                        });
                partitionedEngine = null;
            } else {
                engineStop = Future.succeededFuture();
            }

            Future<Void> consumerStop = closeUnderlyingConsumerAsync(
                    "Error closing native consumer for group '{}' during stop: {}", groupName);

            startedWithSubscription = false;

            return Future.join(consumerStop, engineStop).map(ignored -> (Void) null).eventually(() -> {
                state.compareAndSet(State.STOPPING, State.NEW);
                logger.info("Consumer group '{}' stopped", groupName);
                return Future.<Void>succeededFuture();
            });
        } catch (Exception e) {
            state.compareAndSet(State.STOPPING, State.NEW);
            return Future.failedFuture(e);
        }
    }

    private Future<Void> closeUnderlyingConsumerAsync(String logMessage, String logGroupName) {
        MessageConsumer<T> consumer = underlyingConsumer;
        if (consumer == null) {
            return Future.succeededFuture();
        }
        underlyingConsumer = null;

        if (consumer instanceof PgNativeQueueConsumer<?> nativeConsumer) {
            return nativeConsumer.closeAsync()
                    .onFailure(err -> logger.error(
                            logMessage, logGroupName, err.getMessage(), err));
        }

        try {
            consumer.unsubscribe();
            consumer.close();
            return Future.succeededFuture();
        } catch (Exception err) {
            logger.error(logMessage, logGroupName, err.getMessage(), err);
            return Future.failedFuture(err);
        }
    }
    
    @Override
    public boolean isActive() {
        return state.getAcquire() == State.ACTIVE;
    }

    @Override
    public boolean isClosed() {
        return state.getAcquire() == State.CLOSED;
    }
    
    @Override
    public ConsumerGroupStats getStats() {
        Map<String, ConsumerMemberStats> memberStats = new HashMap<>();
        Instant lastActiveAt = createdAt;
        
        for (PgNativeConsumerGroupMember<T> member : members.values()) {
            ConsumerMemberStats stats = member.getStats();
            memberStats.put(member.getConsumerId(), stats);
            
            if (stats.getLastActiveAt() != null && stats.getLastActiveAt().isAfter(lastActiveAt)) {
                lastActiveAt = stats.getLastActiveAt();
            }
        }
        
        // Calculate aggregate statistics
        long totalProcessed = members.values().stream()
            .mapToLong(PgNativeConsumerGroupMember::getProcessedMessageCount)
            .sum();
        
        long totalFailed = members.values().stream()
            .mapToLong(PgNativeConsumerGroupMember::getFailedMessageCount)
            .sum();
        
        double avgProcessingTime = members.values().stream()
            .mapToDouble(member -> member.getStats().getAverageProcessingTimeMs())
            .average()
            .orElse(0.0);
        
        // Calculate messages per second (rough estimate)
        double messagesPerSecond = members.values().stream()
            .mapToDouble(member -> member.getStats().getMessagesPerSecond())
            .sum();
        
        return new ConsumerGroupStats(
            groupName, topic, getActiveConsumerCount(), members.size(),
            totalProcessed, totalFailed, totalMessagesFiltered.getAcquire(),
            avgProcessingTime, messagesPerSecond, createdAt, lastActiveAt, memberStats
        );
    }
    
    @Override
    public ConsumerGroupMember<T> setMessageHandler(MessageHandler<T> handler) {
        if (handler == null) {
            throw new IllegalArgumentException("handler cannot be null");
        }
        
        String defaultConsumerId = groupName + "-default-consumer";
        logger.info("Setting default message handler for consumer group '{}'", groupName);
        return registerConsumer(defaultConsumerId, handler, null,
            () -> new IllegalStateException(
                "A message handler has already been set for this consumer group. " +
                "Use addConsumer() for multiple consumers."
            ));
    }
    
    @Override
    public void setGroupFilter(Predicate<Message<T>> groupFilter) {
        this.groupFilter = groupFilter;
        logger.info("Set group filter for consumer group '{}'", groupName);
    }
    
    @Override
    public Predicate<Message<T>> getGroupFilter() {
        return groupFilter;
    }
    
    @Override
    public synchronized Future<Void> close() {
        if (closeFuture != null) {
            return closeFuture;
        }

        State prev = state.getAndSet(State.CLOSED);
        if (prev == State.CLOSED) {
            return Future.succeededFuture(); // already closed
        }

        logger.info("Closing consumer group '{}' for topic '{}'", groupName, topic);

        Future<Void> resourceClose;
        if (prev == State.STOPPING && stopFuture != null) {
            resourceClose = stopFuture;
        } else if (prev == State.STARTING && startFuture != null) {
            // A startup continuation can materialize its consumer/engine after close()
            // changes the state to CLOSED. Wait for that continuation to observe CLOSED
            // and abort, then perform a final resource sweep before reporting close.
            resourceClose = startFuture.transform(ignored -> closeStartedResourcesAsync());
        } else if (prev == State.ACTIVE) {
            resourceClose = closeStartedResourcesAsync();
        } else {
            resourceClose = Future.succeededFuture();
        }

        closeFuture = resourceClose.eventually(() -> {
            members.values().forEach(PgNativeConsumerGroupMember::close);
            members.clear();
            logger.info("Consumer group '{}' closed", groupName);
            return Future.succeededFuture();
        });
        return closeFuture;
    }

    private Future<Void> closeStartedResourcesAsync() {
        members.values().forEach(PgNativeConsumerGroupMember::stop);

        PartitionedConsumerEngine<T> engineToStop = partitionedEngine;
        partitionedEngine = null;
        Future<Void> engineStop = engineToStop == null
                ? Future.succeededFuture()
                : engineToStop.stop()
                        .onFailure(err -> logger.warn(
                                "Error stopping partitioned engine for group '{}': {}",
                                groupName, err.getMessage()));

        Future<Void> consumerClose = closeUnderlyingConsumerAsync(
                "Error closing native consumer for group '{}' during close: {}", groupName);
        return Future.join(consumerClose, engineStop).map(ignored -> (Void) null);
    }
    
    /**
     * Maps a delivery outcome to the result the partitioned engine commits on.
     *
     * <p>COMPLETED and REJECTED are terminal for the group, so the engine moves the offset past
     * the message. UNAVAILABLE is not: the offset must not move, so the result fails and the
     * engine delivers the message again. A failed outcome stays failed.</p>
     */
    static Future<Void> partitionedResult(Future<DeliveryOutcome> outcome) {
        return outcome.compose(result -> result == DeliveryOutcome.UNAVAILABLE
                ? Future.<Void>failedFuture(new IllegalStateException(
                        "No active member of the consumer group accepted the message; the offset does not move"))
                : Future.<Void>succeededFuture());
    }

    /**
     * Dispatches one delivery of a message to this group and returns its outcome.
     *
     * <p>The outcome follows the delivery outcome contract
     * ({@code docs-design/consumer-groups/PEEGEEQ_DELIVERY_OUTCOME_REDESIGN_PROPOSAL.md}):</p>
     * <ul>
     *   <li>the group filter refuses the message: {@link DeliveryOutcome#REJECTED};</li>
     *   <li>no active member accepts it, or the selected member left before dispatch:
     *       {@link DeliveryOutcome#UNAVAILABLE};</li>
     *   <li>the handler succeeds: {@link DeliveryOutcome#COMPLETED};</li>
     *   <li>the handler fails, the group filter throws, or a member filter throws and no other
     *       member accepts the message: a failed Future.</li>
     * </ul>
     * <p>Each predicate is evaluated once. A member whose filter throws is not eligible for this
     * delivery. Creates a child span from the message's trace context for fan-out visibility.</p>
     */
    Future<DeliveryOutcome> distributeMessage(Message<T> message) {
        // Create a child span from the message's traceparent for fan-out trace propagation.
        // The underlying PgNativeQueueConsumer already sets MDC from headers; here we
        // derive a per-group child span so that parallel group deliveries form a span tree.
        Map<String, String> headers = message.getHeaders();
        String traceparent = headers != null ? headers.get("traceparent") : null;
        TraceCtx parentTrace = TraceCtx.parseOrCreate(traceparent);
        TraceCtx groupTrace = parentTrace.childSpan("consumer-group:" + groupName + "/process");
        TraceContextUtil.mdcScope(groupTrace);
        TraceContextUtil.setMDC(TraceContextUtil.MDC_CONSUMER_GROUP, groupName);
        TraceContextUtil.setMDC(TraceContextUtil.MDC_TOPIC, topic);
        TraceContextUtil.setMDC(TraceContextUtil.MDC_MESSAGE_ID, message.getId());

        Future<DeliveryOutcome> outcome;
        try {
            outcome = dispatch(message);
        } catch (RuntimeException unexpected) {
            outcome = Future.failedFuture(unexpected);
        }
        return outcome.eventually(() -> {
            TraceContextUtil.clearTraceMDC();
            return Future.succeededFuture();
        });
    }

    private Future<DeliveryOutcome> dispatch(Message<T> message) {
        Predicate<Message<T>> filter = groupFilter;
        if (filter != null) {
            boolean accepted;
            try {
                accepted = filter.test(message);
            } catch (RuntimeException filterFailure) {
                totalMessagesFailed.incrementAndGet();
                logger.warn("Group filter of consumer group '{}' failed for message {}: {}",
                        groupName, message.getId(), filterFailure.getMessage());
                return Future.failedFuture(filterFailure);
            }
            if (!accepted) {
                totalMessagesFiltered.incrementAndGet();
                logger.debug("Message {} refused by the group filter of consumer group '{}'",
                        message.getId(), groupName);
                return Future.succeededFuture(DeliveryOutcome.REJECTED);
            }
        }

        // Evaluate each active member's filter once.
        List<PgNativeConsumerGroupMember<T>> eligibleConsumers = new ArrayList<>();
        RuntimeException memberFilterFailure = null;
        for (PgNativeConsumerGroupMember<T> member : members.values()) {
            if (!member.isActive()) {
                continue;
            }
            try {
                if (member.acceptsMessage(message)) {
                    eligibleConsumers.add(member);
                }
            } catch (RuntimeException filterFailure) {
                logger.warn("Message filter of consumer '{}' in group '{}' failed for message {}: {}",
                        member.getConsumerId(), groupName, message.getId(), filterFailure.getMessage());
                if (memberFilterFailure == null) {
                    memberFilterFailure = filterFailure;
                } else {
                    memberFilterFailure.addSuppressed(filterFailure);
                }
            }
        }

        if (eligibleConsumers.isEmpty()) {
            if (memberFilterFailure != null) {
                totalMessagesFailed.incrementAndGet();
                return Future.failedFuture(memberFilterFailure);
            }
            totalMessagesFiltered.incrementAndGet();
            logger.debug("Message {} has no eligible consumers in group '{}'; it is kept", message.getId(), groupName);
            return Future.succeededFuture(DeliveryOutcome.UNAVAILABLE);
        }

        // Simple round-robin load balancing
        PgNativeConsumerGroupMember<T> selectedConsumer = selectConsumer(eligibleConsumers, message);
        if (!selectedConsumer.isActive()) {
            totalMessagesFiltered.incrementAndGet();
            logger.debug("Consumer '{}' left group '{}' before message {} was dispatched; it is kept",
                    selectedConsumer.getConsumerId(), groupName, message.getId());
            return Future.succeededFuture(DeliveryOutcome.UNAVAILABLE);
        }

        logger.debug("Distributing message {} to consumer '{}' in group '{}'",
            message.getId(), selectedConsumer.getConsumerId(), groupName);

        return selectedConsumer.processMessage(message)
            .onSuccess(result -> totalMessagesProcessed.incrementAndGet())
            .onFailure(error -> totalMessagesFailed.incrementAndGet())
            .map(result -> DeliveryOutcome.COMPLETED);
    }
    
    /**
     * Selects a consumer from the eligible consumers using load balancing strategy.
     * Currently implements simple round-robin based on message ID hash.
     */
    private PgNativeConsumerGroupMember<T> selectConsumer(List<PgNativeConsumerGroupMember<T>> eligibleConsumers, 
                                                          Message<T> message) {
        // Use floorMod to safely handle Integer.MIN_VALUE hash edge case.
        int index = selectConsumerIndex(message.getId().hashCode(), eligibleConsumers.size());
        return eligibleConsumers.get(index);
    }

    static int selectConsumerIndex(int messageIdHash, int consumerCount) {
        return Math.floorMod(messageIdHash, consumerCount);
    }
}
