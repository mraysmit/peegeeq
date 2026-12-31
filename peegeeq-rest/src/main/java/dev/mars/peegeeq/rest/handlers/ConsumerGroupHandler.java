package dev.mars.peegeeq.rest.handlers;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.peegeeq.api.messaging.ConsumerGroup;
import dev.mars.peegeeq.api.messaging.ConsumerGroupMember;
import dev.mars.peegeeq.api.messaging.ConsumerGroupStats;
import dev.mars.peegeeq.api.messaging.LoadBalancingStrategy;
import dev.mars.peegeeq.api.messaging.Message;
import dev.mars.peegeeq.api.messaging.MessageFilter;
import dev.mars.peegeeq.api.messaging.MessageHandler;
import dev.mars.peegeeq.api.messaging.QueueFactory;
import dev.mars.peegeeq.api.messaging.StartPosition;
import dev.mars.peegeeq.api.messaging.SubscriptionOptions;
import dev.mars.peegeeq.api.setup.DatabaseSetupService;
import dev.mars.peegeeq.api.setup.DatabaseSetupStatus;
import dev.mars.peegeeq.api.subscription.SubscriptionBoundConflictException;
import dev.mars.peegeeq.api.subscription.SubscriptionInfo;
import dev.mars.peegeeq.api.subscription.SubscriptionService;
import dev.mars.peegeeq.api.subscription.SubscriptionSettingsUpdate;
import dev.mars.peegeeq.api.subscription.SubscriptionStateException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.HttpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Handler for Consumer Group Management API.
 *
 * Provides REST endpoints for creating, managing, and monitoring consumer groups
 * with load balancing and member coordination capabilities.
 *
 * <p>This handler integrates with the actual queue implementations via
 * {@link QueueFactory#createConsumerGroup(String, String, Class)} to create
 * real consumer groups backed by PostgreSQL (either native or outbox pattern).</p>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-07-19
 * @version 2.0
 */
public class ConsumerGroupHandler {

    private static final Logger logger = LoggerFactory.getLogger(ConsumerGroupHandler.class);

    private final DatabaseSetupService setupService;
    private final SubscriptionManagerFactory subscriptionManagerFactory;

    /**
     * Stores real ConsumerGroup instances created via QueueFactory.
     * Key format: "setupId:queueName:groupName"
     */
    private final Map<String, ConsumerGroup<Object>> consumerGroups = new ConcurrentHashMap<>();

    private final Set<String> closingGroups = ConcurrentHashMap.newKeySet();
    private final AtomicLong memberIdCounter = new AtomicLong(0);

    public ConsumerGroupHandler(DatabaseSetupService setupService, ObjectMapper objectMapper, SubscriptionManagerFactory subscriptionManagerFactory) {
        this.setupService = setupService;
        this.subscriptionManagerFactory = subscriptionManagerFactory;
    }

    /**
     * Creates a new consumer group.
     * POST /api/v1/queues/{setupId}/{queueName}/consumer-groups
     *
     * <p>This method creates a real consumer group via {@link QueueFactory#createConsumerGroup(String, String, Class)},
     * which is backed by PostgreSQL (either native or outbox pattern depending on the queue configuration).</p>
     *
     * <p>Optionally accepts subscriptionOptions in the request body to configure the consumer group's
     * subscription settings in a single call. If provided, the subscription is created via
     * SubscriptionService before the consumer group is created. If the subscription cannot be
     * created, the request fails and no consumer group is created.</p>
     *
     * <p>Optionally accepts groupFilter in the request body to filter messages at the group level.
     * The group filter is applied before messages are distributed to individual consumers.</p>
     */
    @SuppressWarnings("unchecked")
    public void createConsumerGroup(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");

        logger.info("Creating consumer group for queue {} in setup {}", queueName, setupId);

        final JsonObject requestBody;
        try {
            requestBody = ctx.body().asJsonObject();
        } catch (Exception e) {
            logger.error("Error processing create consumer group request: {}", e.getMessage(), e);
            sendError(ctx, 400, "Invalid request: " + e.getMessage());
            return;
        }

        final String groupName = requestBody.getString("groupName");
        if (groupName == null || groupName.trim().isEmpty()) {
            sendError(ctx, 400, "Consumer group name is required");
            return;
        }

        final String groupKey = createGroupKey(setupId, queueName, groupName);
        if (consumerGroups.containsKey(groupKey)) {
            sendError(ctx, 409, "Consumer group already exists: " + groupName);
            return;
        }

        final SubscriptionOptions finalSubscriptionOptions;
        final Predicate<Message<Object>> finalGroupFilter;
        try {
            finalSubscriptionOptions = requestBody.containsKey("subscriptionOptions")
                ? parseSubscriptionOptions(requestBody.getJsonObject("subscriptionOptions"))
                : null;
            finalGroupFilter = requestBody.containsKey("groupFilter")
                ? parseMessageFilter(requestBody.getJsonObject("groupFilter"))
                : null;
        } catch (Exception e) {
            sendError(ctx, 400, "Invalid request options: " + e.getMessage());
            return;
        }

        setupService.getSetupResult(setupId)
            .compose(setupResult -> {
                if (setupResult.getStatus() != DatabaseSetupStatus.ACTIVE) {
                    return Future.failedFuture(new ResponseException(404, "Setup not found or not active: " + setupId));
                }
                QueueFactory queueFactory = setupResult.getQueueFactories().get(queueName);
                if (queueFactory == null) {
                    return Future.failedFuture(new ResponseException(404, "Queue not found: " + queueName));
                }
                return Future.succeededFuture(queueFactory);
            })
            .compose(queueFactory -> {
                // The subscription is created first. A failed subscription fails the request,
                // and no consumer group is created.
                Future<Void> subscriptionCreated = Future.succeededFuture();
                if (finalSubscriptionOptions != null) {
                    // The subscription has the topic of the consumer group: the queue name. Its
                    // store is the store of the queue.
                    logger.info("Creating subscription for group '{}' on topic '{}' with options: {}",
                               groupName, queueName, finalSubscriptionOptions);
                    subscriptionCreated = QueueSubscriptionStore.of(queueFactory, setupId, queueName)
                        .compose(store -> subscriptionManagerFactory.getManager(setupId)
                            .subscribe(queueName, groupName, store, finalSubscriptionOptions))
                        .onSuccess(v -> logger.info("Subscription created for group '{}' on topic '{}'", groupName, queueName));
                }
                return subscriptionCreated.map(v -> {
                    ConsumerGroup<Object> realConsumerGroup = (ConsumerGroup<Object>)
                        queueFactory.createConsumerGroup(groupName, queueName, Object.class);
                    if (finalGroupFilter != null) {
                        realConsumerGroup.setGroupFilter(finalGroupFilter);
                        logger.info("Applied group filter to consumer group '{}'", groupName);
                    }
                    consumerGroups.put(groupKey, realConsumerGroup);
                    logger.info("Consumer group created via QueueFactory: {} for queue {} in setup {} (type: {})",
                               groupName, queueName, setupId, queueFactory.getImplementationType());
                    return new JsonObject()
                        .put("message", "Consumer group created successfully")
                        .put("groupName", groupName)
                        .put("setupId", setupId)
                        .put("queueName", queueName)
                        .put("groupId", groupKey)
                        .put("maxMembers", realConsumerGroup.getMaxMembers())
                        .put("loadBalancingStrategy", realConsumerGroup.getLoadBalancingStrategy().name())
                        .put("sessionTimeout", realConsumerGroup.getSessionTimeout())
                        .put("implementationType", queueFactory.getImplementationType())
                        .put("subscriptionConfigured", finalSubscriptionOptions != null)
                        .put("timestamp", System.currentTimeMillis());
                });
            })
            .onSuccess(response -> ctx.response()
                .setStatusCode(201)
                .putHeader("content-type", "application/json")
                .end(response.encode()).onFailure(ConsumerGroupHandler::reportWriteFailure))
            .onFailure(throwable -> {
                if (throwable instanceof ResponseException re) {
                    sendError(ctx, re.statusCode, re.getMessage());
                } else if (throwable instanceof SubscriptionStateException) {
                    // The existing subscription refuses the call, for example a CANCELLED one.
                    logger.warn("Consumer group {} not created: {}", groupName, throwable.getMessage());
                    sendError(ctx, 409, "Failed to create consumer group: " + throwable.getMessage());
                } else {
                    logger.error("Error creating consumer group {}: {}", groupName, throwable.getMessage(), throwable);
                    sendError(ctx, 503, "Failed to create consumer group: " + throwable.getMessage());
                }
            });
    }
    
    /**
     * Lists all consumer groups for a queue.
     * GET /api/v1/queues/{setupId}/{queueName}/consumer-groups
     *
     * <p>Returns information from real consumer groups created via QueueFactory.</p>
     */
    public void listConsumerGroups(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");

        logger.debug("Listing consumer groups for queue {} in setup {}", queueName, setupId);

        JsonArray groups = new JsonArray();
        String queuePrefix = setupId + ":" + queueName + ":";

        for (var entry : consumerGroups.entrySet()) {
            String groupKey = entry.getKey();
            if (!groupKey.startsWith(queuePrefix)) continue;
            ConsumerGroup<Object> realGroup = entry.getValue();

            ConsumerGroupStats stats;
            try {
                stats = realGroup.getStats();
            } catch (RuntimeException failure) {
                reportStatsFailure(ctx, groupKey, failure);
                return;
            }

            JsonObject groupInfo = new JsonObject()
                .put("groupName", realGroup.getGroupName())
                .put("groupId", groupKey)
                .put("setupId", setupId)
                .put("queueName", queueName)
                .put("topic", realGroup.getTopic())
                .put("memberCount", realGroup.getActiveConsumerCount())
                .put("consumerIds", new JsonArray(realGroup.getConsumerIds().stream().toList()))
                .put("isActive", realGroup.isActive())
                .put("maxMembers", realGroup.getMaxMembers())
                .put("loadBalancingStrategy", realGroup.getLoadBalancingStrategy().name())
                .put("sessionTimeout", realGroup.getSessionTimeout())
                .put("createdAt", stats != null && stats.getCreatedAt() != null ? stats.getCreatedAt().toEpochMilli() : 0L)
                .put("lastActivity", stats != null && stats.getLastActiveAt() != null ? stats.getLastActiveAt().toEpochMilli() : 0L);

            if (stats != null) {
                groupInfo.put("stats", new JsonObject()
                    .put("messagesProcessed", stats.getTotalMessagesProcessed())
                    .put("messagesFiltered", stats.getTotalMessagesFiltered())
                    .put("messagesFailed", stats.getTotalMessagesFailed()));
            }

            groups.add(groupInfo);
        }

        JsonObject response = new JsonObject()
            .put("message", "Consumer groups retrieved successfully")
            .put("setupId", setupId)
            .put("queueName", queueName)
            .put("groupCount", groups.size())
            .put("groups", groups)
            .put("timestamp", System.currentTimeMillis());

        ctx.response()
            .putHeader("content-type", "application/json")
            .end(response.encode()).onFailure(ConsumerGroupHandler::reportWriteFailure);
    }

    /**
     * Gets details of a specific consumer group.
     * GET /api/v1/queues/{setupId}/{queueName}/consumer-groups/{groupName}
     *
     * <p>Returns detailed information from the real consumer group created via QueueFactory,
     * including all consumer members and their states.</p>
     */
    public void getConsumerGroup(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");
        String groupName = ctx.pathParam("groupName");

        logger.debug("Getting consumer group {} for queue {} in setup {}", groupName, queueName, setupId);

        String groupKey = createGroupKey(setupId, queueName, groupName);
        ConsumerGroup<Object> realGroup = consumerGroups.get(groupKey);

        if (realGroup == null) {
            sendError(ctx, 404, "Consumer group not found: " + groupName);
            return;
        }

        // Build member information from real consumer group
        JsonArray members = new JsonArray();
        Set<String> consumerIds = realGroup.getConsumerIds();
        for (String consumerId : consumerIds) {
            JsonObject memberInfo = new JsonObject()
                .put("consumerId", consumerId)
                .put("groupName", realGroup.getGroupName())
                .put("topic", realGroup.getTopic());
            members.add(memberInfo);
        }

        ConsumerGroupStats stats;
        try {
            stats = realGroup.getStats();
        } catch (RuntimeException failure) {
            reportStatsFailure(ctx, groupKey, failure);
            return;
        }

        JsonObject response = new JsonObject()
            .put("message", "Consumer group retrieved successfully")
            .put("groupName", realGroup.getGroupName())
            .put("groupId", groupKey)
            .put("setupId", setupId)
            .put("queueName", queueName)
            .put("topic", realGroup.getTopic())
            .put("memberCount", realGroup.getActiveConsumerCount())
            .put("consumerIds", new JsonArray(consumerIds.stream().toList()))
            .put("isActive", realGroup.isActive())
            .put("maxMembers", realGroup.getMaxMembers())
            .put("loadBalancingStrategy", realGroup.getLoadBalancingStrategy().name())
            .put("sessionTimeout", realGroup.getSessionTimeout())
            .put("createdAt", stats != null && stats.getCreatedAt() != null ? stats.getCreatedAt().toEpochMilli() : 0L)
            .put("lastActivity", stats != null && stats.getLastActiveAt() != null ? stats.getLastActiveAt().toEpochMilli() : 0L)
            .put("members", members)
            .put("timestamp", System.currentTimeMillis());

        if (stats != null) {
            response.put("stats", new JsonObject()
                .put("messagesProcessed", stats.getTotalMessagesProcessed())
                .put("messagesFiltered", stats.getTotalMessagesFiltered())
                .put("messagesFailed", stats.getTotalMessagesFailed())
                .put("averageProcessingTimeMs", stats.getAverageProcessingTimeMs()));
        }

        ctx.response()
            .putHeader("content-type", "application/json")
            .end(response.encode()).onFailure(ConsumerGroupHandler::reportWriteFailure);
    }
    
    /**
     * Joins a consumer group by adding a consumer.
     * POST /api/v1/queues/{setupId}/{queueName}/consumer-groups/{groupName}/members
     *
     * <p>This method calls {@link ConsumerGroup#addConsumer(String, MessageHandler)} on the real
     * consumer group to add a new consumer member. The consumer is created with a placeholder
     * handler that logs messages (actual message processing is handled by the consumer group's
     * internal distribution mechanism).</p>
     *
     * <p>Optionally accepts a messageFilter in the request body to filter messages for this specific consumer.
     * The filter is a JSON object with the following structure:</p>
     * <pre>{@code
     * {
     *   "memberName": "my-consumer",
     *   "messageFilter": {
     *     "type": "header",           // Filter type: "header", "headerIn", "region", "priority", "and"
     *     "headerKey": "region",      // For "header" and "headerIn" types
     *     "headerValue": "US",        // For "header" type
     *     "allowedValues": ["US", "EU"], // For "headerIn" and "region" types
     *     "minPriority": "HIGH",      // For "priority" type
     *     "filters": [...]            // For "and" type (array of nested filters)
     *   }
     * }
     * }</pre>
     */
    public void joinConsumerGroup(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");
        String groupName = ctx.pathParam("groupName");

        logger.info("Member joining consumer group {} for queue {} in setup {}", groupName, queueName, setupId);

        try {
            JsonObject requestBody = ctx.body().asJsonObject();
            String memberName = requestBody.getString("memberName", "member-" + memberIdCounter.incrementAndGet());

            String groupKey = createGroupKey(setupId, queueName, groupName);
            ConsumerGroup<Object> realGroup = consumerGroups.get(groupKey);

            if (realGroup == null) {
                sendError(ctx, 404, "Consumer group not found: " + groupName);
                return;
            }

            if (realGroup.getActiveConsumerCount() >= realGroup.getMaxMembers()) {
                sendError(ctx, 409, "Consumer group is full (max " + realGroup.getMaxMembers() + " members)");
                return;
            }

            // Generate unique consumer ID
            String consumerId = memberName + "-" + memberIdCounter.incrementAndGet();

            // Create a placeholder message handler for REST API consumers
            // In a real scenario, the consumer would have its own handler for processing messages
            MessageHandler<Object> placeholderHandler = message -> {
                logger.debug("REST consumer {} received message: {}", consumerId, message.getId());
                return Future.succeededFuture();
            };

            // Parse message filter if provided
            Predicate<Message<Object>> messageFilter = null;
            if (requestBody.containsKey("messageFilter")) {
                try {
                    messageFilter = parseMessageFilter(requestBody.getJsonObject("messageFilter"));
                    logger.info("Parsed message filter for consumer {}: {}", consumerId, requestBody.getJsonObject("messageFilter").encode());
                } catch (Exception e) {
                    sendError(ctx, 400, "Invalid message filter: " + e.getMessage());
                    return;
                }
            }

            // Add consumer to the real consumer group via ConsumerGroup.addConsumer()
            ConsumerGroupMember<Object> member;
            if (messageFilter != null) {
                member = realGroup.addConsumer(consumerId, placeholderHandler, messageFilter);
            } else {
                member = realGroup.addConsumer(consumerId, placeholderHandler);
            }

            JsonObject response = new JsonObject()
                .put("message", "Successfully joined consumer group")
                .put("groupName", realGroup.getGroupName())
                .put("consumerId", consumerId)
                .put("memberName", memberName)
                .put("topic", realGroup.getTopic())
                .put("isActive", member.isActive())
                .put("joinedAt", member.getJoinedAt() != null ? member.getJoinedAt().toString() : null)
                .put("memberCount", realGroup.getActiveConsumerCount())
                .put("timestamp", System.currentTimeMillis());

            ctx.response()
                .setStatusCode(201)
                .putHeader("content-type", "application/json")
                .end(response.encode()).onFailure(ConsumerGroupHandler::reportWriteFailure);

            logger.info("Consumer {} joined consumer group {} via ConsumerGroup.addConsumer()", consumerId, groupName);

        } catch (IllegalArgumentException e) {
            logger.warn("Consumer already exists in group: {}", e.getMessage());
            sendError(ctx, 409, "Consumer already exists: " + e.getMessage());
        } catch (IllegalStateException e) {
            logger.warn("Consumer group is closed: {}", e.getMessage());
            sendError(ctx, 400, "Consumer group is closed: " + e.getMessage());
        } catch (Exception e) {
            logger.error("Error processing join consumer group request: {}", e.getMessage(), e);
            sendError(ctx, 400, "Invalid request: " + e.getMessage());
        }
    }

    /**
     * Leaves a consumer group by removing a consumer.
     * DELETE /api/v1/queues/{setupId}/{queueName}/consumer-groups/{groupName}/members/{memberId}
     *
     * <p>This method calls {@link ConsumerGroup#removeConsumer(String)} on the real consumer group
     * to remove the specified consumer member.</p>
     */
    public void leaveConsumerGroup(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");
        String groupName = ctx.pathParam("groupName");
        String consumerId = ctx.pathParam("memberId"); // memberId in URL maps to consumerId

        logger.info("Consumer {} leaving consumer group {} for queue {} in setup {}", consumerId, groupName, queueName, setupId);

        String groupKey = createGroupKey(setupId, queueName, groupName);
        ConsumerGroup<Object> realGroup = consumerGroups.get(groupKey);

        if (realGroup == null) {
            sendError(ctx, 404, "Consumer group not found: " + groupName);
            return;
        }

        // Remove consumer from the real consumer group via ConsumerGroup.removeConsumer()
        boolean removed = realGroup.removeConsumer(consumerId);

        if (!removed) {
            sendError(ctx, 404, "Consumer not found in consumer group: " + consumerId);
            return;
        }

        JsonObject response = new JsonObject()
            .put("message", "Successfully left consumer group")
            .put("groupName", realGroup.getGroupName())
            .put("consumerId", consumerId)
            .put("memberCount", realGroup.getActiveConsumerCount())
            .put("timestamp", System.currentTimeMillis());

        ctx.response()
            .putHeader("content-type", "application/json")
            .end(response.encode()).onFailure(ConsumerGroupHandler::reportWriteFailure);

        logger.info("Consumer {} left consumer group {} via ConsumerGroup.removeConsumer()", consumerId, groupName);
    }

    /**
     * Deletes a consumer group.
     * DELETE /api/v1/queues/{setupId}/{queueName}/consumer-groups/{groupName}
     *
     * <p>This method calls {@link ConsumerGroup#close()} on the real consumer group
     * to properly release all resources and stop all consumers.</p>
     */
    public void deleteConsumerGroup(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");
        String groupName = ctx.pathParam("groupName");

        logger.info("Deleting consumer group {} for queue {} in setup {}", groupName, queueName, setupId);

        String groupKey = createGroupKey(setupId, queueName, groupName);
        ConsumerGroup<Object> realGroup = consumerGroups.get(groupKey);

        if (realGroup == null) {
            sendError(ctx, 404, "Consumer group not found: " + groupName);
            return;
        }

        if (!closingGroups.add(groupKey)) {
            sendError(ctx, 409, "Consumer group is already closing");
            return;
        }
        Future.succeededFuture()
            .compose(v -> Objects.requireNonNull(realGroup.close(), "Missing group close future"))
            .transform(closed -> {
                // A terminal group cannot run cleanup again. Preserve the failed response even
                // when a new group can now be created under the same name.
                try {
                    if (closed.succeeded() || realGroup.isClosed()) {
                        consumerGroups.remove(groupKey, realGroup);
                    }
                } catch (RuntimeException stateFailure) {
                    logger.warn("Could not check the close state of {}", groupKey, stateFailure);
                    if (closed.succeeded()) return Future.<Void>failedFuture(stateFailure);
                    if (closed.cause() != stateFailure) closed.cause().addSuppressed(stateFailure);
                }
                return closed.succeeded() ? Future.<Void>succeededFuture() : Future.<Void>failedFuture(closed.cause());
            })
            .eventually(() -> {
                closingGroups.remove(groupKey);
                return Future.succeededFuture();
            })
            .onSuccess(v -> {
                logger.info("Consumer group {} closed successfully", groupName);
                JsonObject response = new JsonObject()
                    .put("message", "Consumer group deleted successfully")
                    .put("groupName", groupName)
                    .put("setupId", setupId)
                    .put("queueName", queueName)
                    .put("timestamp", System.currentTimeMillis());
                ctx.response()
                    .putHeader("content-type", "application/json")
                    .end(response.encode()).onFailure(ConsumerGroupHandler::reportWriteFailure);
                logger.info("Consumer group deleted: {}", groupName);
            })
            .onFailure(err -> {
                logger.warn("Failed to close consumer group {}", groupName, err);
                sendError(ctx, 503, "Failed to close consumer group");
            });
    }
    
    /**
     * Creates a unique key for a consumer group.
     */
    private String createGroupKey(String setupId, String queueName, String groupName) {
        return setupId + ":" + queueName + ":" + groupName;
    }
    
    private static void reportWriteFailure(Throwable failure) {
        logger.warn("Failed to send consumer group response", failure);
    }

    private void reportStatsFailure(RoutingContext ctx, String key, Throwable failure) {
        logger.warn("Could not get statistics for consumer group {}", key, failure);
        sendError(ctx, 503, "Consumer group statistics unavailable");
    }

    /**
     * Sends an error response.
     */
    private void sendError(RoutingContext ctx, int statusCode, String message) {
        JsonObject error = new JsonObject()
                .put("error", message)
                .put("timestamp", System.currentTimeMillis());
        
        ctx.response()
                .setStatusCode(statusCode)
                .putHeader("content-type", "application/json")
                .end(error.encode()).onFailure(ConsumerGroupHandler::reportWriteFailure);
    }
    
    /**
     * Gets statistics about all consumer groups.
     *
     * <p>Returns aggregate statistics from all real consumer groups.</p>
     */
    public JsonObject getStatistics() {
        int totalGroups = consumerGroups.size();
        int totalMembers = consumerGroups.values().stream()
            .mapToInt(ConsumerGroup::getActiveConsumerCount)
            .sum();

        long totalMessagesProcessed = 0;
        long totalMessagesFailed = 0;

        for (ConsumerGroup<Object> group : consumerGroups.values()) {
            ConsumerGroupStats stats = group.getStats();
            if (stats != null) {
                totalMessagesProcessed += stats.getTotalMessagesProcessed();
                totalMessagesFailed += stats.getTotalMessagesFailed();
            }
        }

        return new JsonObject()
            .put("totalGroups", totalGroups)
            .put("totalMembers", totalMembers)
            .put("totalMessagesProcessed", totalMessagesProcessed)
            .put("totalMessagesFailed", totalMessagesFailed)
            .put("timestamp", System.currentTimeMillis());
    }

    /**
     * Updates subscription options for a consumer group.
     * POST /api/v1/consumer-groups/:setupId/:queueName/:groupName/subscription
     *
     * <p>When the group has no subscription, the request creates it. Omitted fields take the
     * defaults.</p>
     *
     * <p>When the subscription exists, only the heartbeat settings that the request names are
     * changed. The lifecycle status is not changed. The stored start bound is not changed: an
     * omitted {@code startPosition} requests no change, a start position that names the stored
     * bound is accepted, and any other start position, including {@code FROM_NOW}, returns
     * HTTP 409.</p>
     *
     * <p>The response returns the options as stored after the call.</p>
     */
    public void updateSubscriptionOptions(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");
        String groupName = ctx.pathParam("groupName");

        logger.info("Updating subscription options for consumer group '{}' on queue '{}' in setup '{}'",
                   groupName, queueName, setupId);

        try {
            // Validate consumer group exists
            String key = createGroupKey(setupId, queueName, groupName);
            ConsumerGroup<Object> group = consumerGroups.get(key);
            if (group == null) {
                sendError(ctx, 404, "Consumer group not found: " + groupName);
                return;
            }

            JsonObject body = ctx.body().asJsonObject();
            if (body == null) {
                sendError(ctx, 400, "Request body is required");
                return;
            }

            // The fields that the request names. An omitted field is null and is not changed.
            SubscriptionSettingsUpdate update = parseSubscriptionSettingsUpdate(body);

            // The subscription has the topic of the consumer group: the queue name.
            String topic = queueName;

            // Get SubscriptionService for this setup
            SubscriptionService subscriptionService = subscriptionManagerFactory.getManager(setupId);

            subscriptionService.getSubscription(topic, groupName)
                .compose(existing -> {
                    if (existing == null) {
                        // The group has no subscription. The request creates it, and omitted
                        // fields take the defaults. The store is the store of the queue.
                        SubscriptionOptions creationOptions = parseSubscriptionOptions(body);
                        return QueueSubscriptionStore.of(setupService, setupId, queueName)
                            .compose(store -> subscriptionService.subscribe(topic, groupName, store, creationOptions))
                            .compose(v -> subscriptionService.getSubscription(topic, groupName));
                    }
                    // The subscription exists. A distinct settings update changes only the
                    // named heartbeat settings and keeps the status and the start bound.
                    return subscriptionService.updateSubscriptionSettings(topic, groupName, update);
                })
                .compose(persisted -> {
                    if (persisted == null) {
                        return Future.failedFuture(new IllegalStateException(
                            "Subscription not found after it was created: topic='" + topic
                                + "', group='" + groupName + "'"));
                    }
                    return Future.succeededFuture(persisted);
                })
                .map(persisted -> {
                    logger.info("Successfully updated subscription options for group '{}' on topic '{}'", groupName, topic);
                    return new JsonObject()
                        .put("setupId", setupId)
                        .put("queueName", queueName)
                        .put("groupName", groupName)
                        .put("subscriptionOptions", toJsonObject(subscriptionInfoToOptions(persisted)))
                        .put("message", "Subscription options updated successfully")
                        .put("timestamp", System.currentTimeMillis());
                })
                .onSuccess(response -> ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(response.encode()).onFailure(ConsumerGroupHandler::reportWriteFailure))
                .onFailure(throwable -> {
                    if (throwable instanceof ResponseException re) {
                        sendError(ctx, re.statusCode, re.getMessage());
                    } else if (throwable instanceof SubscriptionBoundConflictException
                            || throwable instanceof SubscriptionStateException) {
                        logger.warn("Subscription update refused for group '{}' on topic '{}': {}",
                                   groupName, topic, throwable.getMessage());
                        sendError(ctx, 409, throwable.getMessage());
                    } else if (throwable instanceof IllegalArgumentException) {
                        logger.warn("Invalid subscription options for group '{}' on topic '{}': {}",
                                   groupName, topic, throwable.getMessage());
                        sendError(ctx, 400, "Invalid subscription options: " + throwable.getMessage());
                    } else {
                        logger.error("Failed to update subscription options in database", throwable);
                        sendError(ctx, 503, "Failed to update subscription: " + throwable.getMessage());
                    }
                });

        } catch (IllegalArgumentException e) {
            logger.error("Invalid subscription options for consumer group '{}'", groupName, e);
            sendError(ctx, 400, "Invalid subscription options: " + e.getMessage());
        } catch (Exception e) {
            logger.error("Failed to update subscription options for consumer group '{}'", groupName, e);
            sendError(ctx, 503, "Internal server error: " + e.getMessage());
        }
    }

    /**
     * Gets subscription options for a consumer group.
     * GET /api/v1/consumer-groups/:setupId/:queueName/:groupName/subscription
     */
    public void getSubscriptionOptions(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");
        String groupName = ctx.pathParam("groupName");
        
        // The subscription has the topic of the consumer group: the queue name.
        String topic = queueName;

        // Get SubscriptionService for this setup
        SubscriptionService subscriptionService = subscriptionManagerFactory.getManager(setupId);

        // Fetch from SubscriptionService (database-backed)
        subscriptionService.getSubscription(topic, groupName)
            .compose(subscriptionInfo -> {
                if (subscriptionInfo == null) {
                    logger.debug("Subscription not found for group '{}' on topic '{}', returning defaults", groupName, topic);
                    return Future.succeededFuture(new JsonObject()
                        .put("setupId", setupId)
                        .put("queueName", queueName)
                        .put("groupName", groupName)
                        .put("status", "NOT_CONFIGURED")
                        .put("subscriptionOptions", toJsonObject(SubscriptionOptions.defaults()))
                        .put("timestamp", System.currentTimeMillis()));
                }
                SubscriptionOptions options = subscriptionInfoToOptions(subscriptionInfo);
                return Future.succeededFuture(new JsonObject()
                    .put("setupId", setupId)
                    .put("queueName", queueName)
                    .put("groupName", groupName)
                    .put("status", subscriptionInfo.state().name())
                    .put("subscriptionOptions", toJsonObject(options))
                    .put("lastHeartbeat", subscriptionInfo.lastHeartbeatAt() != null ? subscriptionInfo.lastHeartbeatAt().toString() : null)
                    .put("createdAt", subscriptionInfo.subscribedAt().toString())
                    .put("timestamp", System.currentTimeMillis()));
            })
            .onSuccess(response -> ctx.response()
                .setStatusCode(200)
                .putHeader("Content-Type", "application/json")
                .end(response.encode()).onFailure(ConsumerGroupHandler::reportWriteFailure))
            .onFailure(throwable -> {
                logger.error("Failed to get subscription options for group '{}' on topic '{}'", groupName, topic, throwable);
                sendError(ctx, 503, "Failed to get subscription options: " + throwable.getMessage());
            });
    }
    
    /**
     * Converts a SubscriptionInfo to SubscriptionOptions.
     */
    private SubscriptionOptions subscriptionInfoToOptions(SubscriptionInfo subscriptionInfo) {
        logger.debug("Converting SubscriptionInfo to SubscriptionOptions: startFromMessageId={}, startFromTimestamp={}",
                    subscriptionInfo.startFromMessageId(), subscriptionInfo.startFromTimestamp());

        SubscriptionOptions.Builder builder = SubscriptionOptions.builder()
            .heartbeatIntervalSeconds(subscriptionInfo.heartbeatIntervalSeconds())
            .heartbeatTimeoutSeconds(subscriptionInfo.heartbeatTimeoutSeconds());

        // Determine start position from subscription data
        if (subscriptionInfo.startFromMessageId() != null) {
            // Special case: start_from_message_id = 1 means FROM_BEGINNING
            if (subscriptionInfo.startFromMessageId() == 1L) {
                logger.debug("Detected FROM_BEGINNING (start_from_message_id=1)");
                builder.startPosition(StartPosition.FROM_BEGINNING);
            } else {
                logger.debug("Using FROM_MESSAGE_ID with id={}", subscriptionInfo.startFromMessageId());
                builder.startPosition(StartPosition.FROM_MESSAGE_ID)
                       .startFromMessageId(subscriptionInfo.startFromMessageId());
            }
        } else if (subscriptionInfo.startFromTimestamp() != null) {
            logger.debug("Using FROM_TIMESTAMP with timestamp={}", subscriptionInfo.startFromTimestamp());
            builder.startPosition(StartPosition.FROM_TIMESTAMP)
                   .startFromTimestamp(subscriptionInfo.startFromTimestamp());
        } else {
            // Default to FROM_NOW
            logger.debug("No start position specified, defaulting to FROM_NOW");
            builder.startPosition(StartPosition.FROM_NOW);
        }

        SubscriptionOptions options = builder.build();
        logger.debug("Converted to SubscriptionOptions with startPosition={}", options.getStartPosition());
        return options;
    }
    
    /**
     * Deletes a consumer group subscription configuration.
     * DELETE /api/v1/consumer-groups/:setupId/:queueName/:groupName/subscription
     */
    public void deleteSubscriptionOptions(RoutingContext ctx) {
        String setupId = ctx.pathParam("setupId");
        String queueName = ctx.pathParam("queueName");
        String groupName = ctx.pathParam("groupName");
        
        logger.info("Deleting subscription options for consumer group '{}' on queue '{}' in setup '{}'",
                   groupName, queueName, setupId);

        Future.succeededFuture()
            .map(v -> subscriptionManagerFactory.getManager(setupId))
            .compose(service -> Objects.requireNonNull(service.getSubscription(queueName, groupName),
                    "Missing subscription lookup future")
                .compose(info -> info == null ? Future.<Void>succeededFuture()
                    : Objects.requireNonNull(service.cancel(queueName, groupName), "Missing cancellation future")))
            .onSuccess(v -> ctx.response().setStatusCode(204).end().onFailure(ConsumerGroupHandler::reportWriteFailure))
            .onFailure(failure -> {
                if (failure instanceof HttpException http) {
                    ctx.fail(http);
                    return;
                }
                logger.warn("Failed to cancel subscription for group {} on queue {}", groupName, queueName, failure);
                sendError(ctx, 503, "Failed to cancel subscription");
            });
    }
    
    /**
     * Parses the fields that an update request names. A field that the request omits stays
     * null: the update does not change it and no default is applied.
     *
     * @throws IllegalArgumentException if the start position or a heartbeat value is invalid
     */
    private SubscriptionSettingsUpdate parseSubscriptionSettingsUpdate(JsonObject json) {
        StartPosition startPosition = null;
        Long startFromMessageId = null;
        Instant startFromTimestamp = null;

        String startPositionStr = json.getString("startPosition");
        if (startPositionStr != null) {
            try {
                startPosition = StartPosition.valueOf(startPositionStr);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid start position: " + startPositionStr);
            }

            switch (startPosition) {
                case FROM_MESSAGE_ID:
                    startFromMessageId = json.getLong("startFromMessageId");
                    break;
                case FROM_TIMESTAMP:
                    String timestampStr = json.getString("startFromTimestamp");
                    if (timestampStr != null) {
                        try {
                            startFromTimestamp = Instant.parse(timestampStr);
                        } catch (DateTimeParseException e) {
                            throw new IllegalArgumentException("Invalid startFromTimestamp: " + timestampStr, e);
                        }
                    }
                    break;
                default:
                    // FROM_NOW and FROM_BEGINNING don't need additional fields
                    break;
            }
        }

        return new SubscriptionSettingsUpdate(
            json.getInteger("heartbeatIntervalSeconds"),
            json.getInteger("heartbeatTimeoutSeconds"),
            startPosition,
            startFromMessageId,
            startFromTimestamp);
    }

    /**
     * Parses subscription options from JSON.
     */
    private SubscriptionOptions parseSubscriptionOptions(JsonObject json) {
        SubscriptionOptions.Builder builder = SubscriptionOptions.builder();
        
        // Parse start position
        String startPositionStr = json.getString("startPosition");
        if (startPositionStr != null) {
            try {
                StartPosition startPosition = StartPosition.valueOf(startPositionStr);
                builder.startPosition(startPosition);
                
                // Parse position-specific fields
                switch (startPosition) {
                    case FROM_MESSAGE_ID:
                        Long messageId = json.getLong("startFromMessageId");
                        if (messageId != null) {
                            builder.startFromMessageId(messageId);
                        }
                        break;
                    case FROM_TIMESTAMP:
                        String timestampStr = json.getString("startFromTimestamp");
                        if (timestampStr != null) {
                            Instant timestamp = Instant.parse(timestampStr);
                            builder.startFromTimestamp(timestamp);
                        }
                        break;
                    default:
                        // FROM_NOW and FROM_BEGINNING don't need additional fields
                        break;
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid start position: " + startPositionStr);
            }
        }
        
        // Parse heartbeat settings
        Integer heartbeatInterval = json.getInteger("heartbeatIntervalSeconds");
        if (heartbeatInterval != null) {
            builder.heartbeatIntervalSeconds(heartbeatInterval);
        }
        
        Integer heartbeatTimeout = json.getInteger("heartbeatTimeoutSeconds");
        if (heartbeatTimeout != null) {
            builder.heartbeatTimeoutSeconds(heartbeatTimeout);
        }
        
        return builder.build();
    }
    
    /**
     * Converts SubscriptionOptions to JSON.
     */
    private JsonObject toJsonObject(SubscriptionOptions options) {
        JsonObject json = new JsonObject()
            .put("startPosition", options.getStartPosition().name())
            .put("heartbeatIntervalSeconds", options.getHeartbeatIntervalSeconds())
            .put("heartbeatTimeoutSeconds", options.getHeartbeatTimeoutSeconds());

        if (options.getStartFromMessageId() != null) {
            json.put("startFromMessageId", options.getStartFromMessageId());
        }

        if (options.getStartFromTimestamp() != null) {
            json.put("startFromTimestamp", options.getStartFromTimestamp().toString());
        }

        return json;
    }

    /**
     * Parses a message filter from JSON.
     *
     * <p>Supported filter types:</p>
     * <ul>
     *   <li><b>header</b>: Filter by exact header value - requires "headerKey" and "headerValue"</li>
     *   <li><b>headerIn</b>: Filter by header value in set - requires "headerKey" and "allowedValues" (array)</li>
     *   <li><b>region</b>: Filter by region header - requires "allowedValues" (array)</li>
     *   <li><b>priority</b>: Filter by minimum priority - requires "minPriority" (HIGH, NORMAL, or LOW)</li>
     *   <li><b>and</b>: Combine multiple filters with AND logic - requires "filters" (array of filter objects)</li>
     * </ul>
     *
     * @param filterJson The JSON object representing the filter
     * @return A predicate that filters messages
     * @throws IllegalArgumentException if the filter JSON is invalid
     */
    private Predicate<Message<Object>> parseMessageFilter(JsonObject filterJson) {
        String type = filterJson.getString("type");
        if (type == null) {
            throw new IllegalArgumentException("Filter type is required");
        }

        return switch (type.toLowerCase()) {
            case "header" -> {
                String headerKey = filterJson.getString("headerKey");
                String headerValue = filterJson.getString("headerValue");
                if (headerKey == null || headerValue == null) {
                    throw new IllegalArgumentException("Filter type 'header' requires 'headerKey' and 'headerValue'");
                }
                yield MessageFilter.byHeader(headerKey, headerValue);
            }
            case "headerin" -> {
                String headerKey = filterJson.getString("headerKey");
                JsonArray allowedValuesArray = filterJson.getJsonArray("allowedValues");
                if (headerKey == null || allowedValuesArray == null) {
                    throw new IllegalArgumentException("Filter type 'headerIn' requires 'headerKey' and 'allowedValues'");
                }
                Set<String> allowedValues = new HashSet<>();
                for (int i = 0; i < allowedValuesArray.size(); i++) {
                    allowedValues.add(allowedValuesArray.getString(i));
                }
                yield MessageFilter.byHeaderIn(headerKey, allowedValues);
            }
            case "region" -> {
                JsonArray allowedRegionsArray = filterJson.getJsonArray("allowedValues");
                if (allowedRegionsArray == null) {
                    throw new IllegalArgumentException("Filter type 'region' requires 'allowedValues'");
                }
                Set<String> allowedRegions = new HashSet<>();
                for (int i = 0; i < allowedRegionsArray.size(); i++) {
                    allowedRegions.add(allowedRegionsArray.getString(i));
                }
                yield MessageFilter.byRegion(allowedRegions);
            }
            case "priority" -> {
                String minPriority = filterJson.getString("minPriority");
                if (minPriority == null) {
                    throw new IllegalArgumentException("Filter type 'priority' requires 'minPriority'");
                }
                yield MessageFilter.byPriority(minPriority);
            }
            case "and" -> {
                JsonArray filtersArray = filterJson.getJsonArray("filters");
                if (filtersArray == null || filtersArray.isEmpty()) {
                    throw new IllegalArgumentException("Filter type 'and' requires 'filters' array with at least one filter");
                }
                List<Predicate<Message<Object>>> filters = new ArrayList<>();
                for (int i = 0; i < filtersArray.size(); i++) {
                    JsonObject nestedFilter = filtersArray.getJsonObject(i);
                    filters.add(parseMessageFilter(nestedFilter));
                }
                yield MessageFilter.and(filters.toArray(new Predicate[0]));
            }
            default -> throw new IllegalArgumentException("Unknown filter type: " + type);
        };
    }


}
