package dev.mars.peegeeq.api.messaging;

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

import io.vertx.core.Future;

import java.util.Set;
import java.util.function.Predicate;

/**
 * Interface for managing a group of consumers that work together to process messages.
 * Consumer groups provide load balancing, message filtering, and coordinated message processing.
 * 
 * @param <T> The type of message payload
 * 
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-14
 * @version 1.0
 */
public interface ConsumerGroup<T> {
    
    /**
     * Gets the name of this consumer group.
     * 
     * @return The consumer group name
     */
    String getGroupName();
    
    /**
     * Gets the topic this consumer group is subscribed to.
     * 
     * @return The topic name
     */
    String getTopic();
    
    /**
     * Adds a consumer to this group with the specified consumer ID.
     * 
     * @param consumerId The unique identifier for this consumer within the group
     * @param handler The message handler for processing messages
     * @return A consumer group member instance
     */
    ConsumerGroupMember<T> addConsumer(String consumerId, MessageHandler<T> handler);
    
    /**
     * Adds a consumer to this group with message filtering.
     * 
     * @param consumerId The unique identifier for this consumer within the group
     * @param handler The message handler for processing messages
     * @param messageFilter A predicate to filter messages for this consumer
     * @return A consumer group member instance
     */
    ConsumerGroupMember<T> addConsumer(String consumerId, MessageHandler<T> handler, Predicate<Message<T>> messageFilter);
    
    /**
     * Removes a consumer from this group.
     * 
     * @param consumerId The consumer ID to remove
     * @return true if the consumer was removed, false if it wasn't found
     */
    boolean removeConsumer(String consumerId);
    
    /**
     * Gets all consumer IDs in this group.
     * 
     * @return A set of consumer IDs
     */
    Set<String> getConsumerIds();
    
    /**
     * Gets the number of active consumers in this group.
     * 
     * @return The number of active consumers
     */
    int getActiveConsumerCount();
    
    /**
     * Starts the consumer group. All added consumers will begin processing messages.
     * <p>
     * This method starts the consumer group without subscription management.
     * For late-joining consumer scenarios, use {@link #start(Object)} with SubscriptionOptions,
     * or manage subscriptions separately via SubscriptionManager.
     * </p>
     *
     * @return a Future that completes when the consumer group is fully active
     *         (LISTEN connection registered, all members started). Callers MUST
     *         observe this future before sending messages to guarantee delivery
     *         via LISTEN/NOTIFY rather than the slower polling backstop.
     */
    Future<Void> start();
    
    /**
     * Starts the consumer group with subscription options.
     * <p>
     * This method enables late-joining consumer patterns by accepting subscription configuration.
     * </p>
     * <p>
     * <strong>Note:</strong> The underlying implementation handles subscription creation at the
     * database layer before starting message consumption. This is a convenience method that
     * combines subscription management with consumer group startup.
     * </p>
     * <p>
     * <strong>Usage Example:</strong>
     * <pre>{@code
     * // Late-joining consumer - backfill all historical messages
     * SubscriptionOptions options = SubscriptionOptions.builder()
     *     .startPosition(StartPosition.FROM_BEGINNING)
     *     .build();
     * consumerGroup.start(options);
     * }</pre>
     * </p>
     * 
     * @param subscriptionOptions The subscription configuration options
     * @return a Future that completes when subscription is created and the group is started
     * @throws IllegalArgumentException if subscriptionOptions is null
     * @throws IllegalStateException if the consumer group is closed or already active
     * @since 1.1.0
     */
    Future<Void> start(SubscriptionOptions subscriptionOptions);
    
    /**
     * Stops the consumer group. All consumers will stop processing messages.
     *
     * @return a Future that completes when the group has been stopped
     */
    Future<Void> stop();

    /**
     * Gracefully stops the whole consumer group for a planned outage.
     * <p>
     * If this group was started with {@link #start(SubscriptionOptions)}, the subscription
     * status is set to STOPPED in the database before local resources are stopped. The
     * status belongs to the group, not to this instance. The start position and the
     * committed offsets are kept, and no cleanup runs. A later
     * {@link #start(SubscriptionOptions)} makes the subscription ACTIVE again.
     * </p>
     * <p>
     * If the status cannot be stored, local resources are still stopped and the returned
     * Future fails with the cause.
     * </p>
     * <p>
     * If the group was started without subscription options, this behaves identically to {@link #stop()}.
     * </p>
     *
     * @return a Future that completes when the group has been fully stopped
     * @since 1.2.0
     */
    default Future<Void> stopGracefully() {
        return stop();
    }
    
    /**
     * Checks if the consumer group is currently active.
     * 
     * @return true if the group is active, false otherwise
     */
    boolean isActive();

    /**
     * Returns true when the group has entered its terminal state, even if cleanup failed.
     * Callers must still observe the result of {@link #close()}. A group that permits a
     * retry after failed cleanup keeps the default result.
     */
    default boolean isClosed() {
        return false;
    }
    
    /**
     * Gets statistics for this consumer group.
     * 
     * @return Consumer group statistics
     */
    ConsumerGroupStats getStats();
    
    /**
     * Sets a message handler for this consumer group.
     * <p>
     * This is a convenience method for simple single-consumer group scenarios.
     * It creates a default consumer internally and sets the provided handler.
     * For multiple consumers with different handlers, use {@link #addConsumer(String, MessageHandler)} instead.
     * </p>
     * <p>
     * <strong>Usage Example:</strong>
     * <pre>{@code
     * ConsumerGroup<OrderEvent> emailService = queueFactory.createConsumerGroup(
     *     "email-service", "orders.events", OrderEvent.class);
     * 
     * emailService.setMessageHandler(message -> {
     *     logger.info("Processing order: {}", message.getPayload().orderId());
     *     sendEmail(message.getPayload());
     *     return Future.succeededFuture();
     * });
     * 
     * emailService.start();
     * }</pre>
     * </p>
     * 
     * @param handler The message handler for processing messages
     * @return A consumer group member instance representing the default consumer
     * @throws IllegalStateException if the consumer group is closed or if a handler has already been set
     * @since 1.1.0
     */
    ConsumerGroupMember<T> setMessageHandler(MessageHandler<T> handler);
    
    /**
     * Sets a global message filter for the entire consumer group.
     * Messages that don't pass this filter won't be delivered to any consumer in the group.
     * 
     * @param groupFilter The group-level message filter
     */
    void setGroupFilter(Predicate<Message<T>> groupFilter);
    
    /**
     * Gets the current group-level message filter.
     * 
     * @return The group filter, or null if no filter is set
     */
    Predicate<Message<T>> getGroupFilter();
    
    /**
     * Gets the maximum number of members allowed in this consumer group.
     * <p>
     * TODO: To be implemented in peegeeq-native and peegeeq-outbox.
     * Implementations should override this method to enforce the configured limit.
     * </p>
     *
     * @return the maximum number of members; default is 10
     */
    default int getMaxMembers() {
        return 10;
    }

    /**
     * Gets the load balancing strategy for distributing messages across members.
     * <p>
     * TODO: To be implemented in peegeeq-native and peegeeq-outbox.
     * Implementations should override this method to reflect the configured strategy.
     * </p>
     *
     * @return the load balancing strategy; default is {@link LoadBalancingStrategy#ROUND_ROBIN}
     */
    default LoadBalancingStrategy getLoadBalancingStrategy() {
        return LoadBalancingStrategy.ROUND_ROBIN;
    }

    /**
     * Gets the session timeout in milliseconds after which an inactive member is considered dead.
     * <p>
     * TODO: To be implemented in peegeeq-native and peegeeq-outbox.
     * Implementations should override this method to reflect the configured timeout.
     * </p>
     *
     * @return the session timeout in milliseconds; default is 30000
     */
    default long getSessionTimeout() {
        return 30000L;
    }

    /**
     * Closes the consumer group and releases all resources.
     *
     * @return a Future that completes when the consumer group is fully closed
     */
    Future<Void> close();
}
