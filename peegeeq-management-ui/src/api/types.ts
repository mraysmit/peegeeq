/**
 * TypeScript types for PeeGeeQ REST API
 * These types match the peegeeq-api Java DTOs
 */

// ============================================================================
// Database Setup Types
// ============================================================================

export type DatabaseSetupStatus = 'CREATING' | 'ACTIVE' | 'DESTROYING' | 'DESTROYED' | 'FAILED';

export interface ConnectionPoolConfig {
  minSize?: 0;
  maxSize: number;
  // Numeric durations are seconds. Strings use ISO 8601.
  maxLifetime?: number | string;
  connectionTimeout?: number | string;
  idleTimeout?: number | string;
}

export interface DatabaseConfig {
  host?: string;
  port?: number;
  databaseName: string;
  username: string;
  password: string;
  schema: string;
  sslEnabled?: boolean;
  templateDatabase?: string;
  encoding?: string;
  poolConfig?: ConnectionPoolConfig;
}

export type QueueConfigDto = ({ queueName: string } | { name: string }) & {
  implementationType?: 'native' | 'outbox';
  visibilityTimeoutSeconds?: number;
  maxRetries?: number;
  deadLetterEnabled?: boolean;
  batchSize?: number;
  pollingIntervalSeconds?: number;
  fifoEnabled?: boolean;
  deadLetterQueueName?: string;
};

export type EventStoreConfigDto = ({ eventStoreName: string } | { name: string }) & {
  tableName?: string;
  notificationPrefix?: string;
  queryLimit?: number;
  metricsEnabled?: boolean;
  biTemporalEnabled?: boolean;
  partitionStrategy?: string;
};

export interface DatabaseSetupRequest {
  setupId: string;
  databaseConfig: DatabaseConfig;
  queues?: QueueConfigDto[];
  eventStores?: EventStoreConfigDto[];
  persistBinding?: boolean;
  credentialRef?: string;
}

export interface DatabaseSetupResult {
  setupId: string;
  status: DatabaseSetupStatus;
  message: string;
  queueCount: number;
  eventStoreCount: number;
}

export interface SetupDetails {
  setupId: string;
  status: DatabaseSetupStatus;
  host?: string;
  port?: number;
  databaseName?: string;
  schema?: string;
  queueFactories: string[];
  eventStores: string[];
}

export interface SetupListResponse {
  setupIds: string[];
  count: number;
}

// ============================================================================
// Dead Letter Types
// ============================================================================

export interface DeadLetterMessageInfo {
  id: number;
  originalTable: string;
  originalId: number;
  topic: string;
  payload: string;
  originalCreatedAt: string; // ISO-8601 timestamp
  failedAt: string; // ISO-8601 timestamp
  failureReason: string;
  retryCount: number;
  headers?: Record<string, string>;
  correlationId?: string;
  messageGroup?: string;
}

export interface DeadLetterStatsInfo {
  totalMessages: number;
  uniqueTopics: number;
  uniqueTables: number;
  oldestFailure?: string; // ISO-8601 timestamp
  newestFailure?: string; // ISO-8601 timestamp
  averageRetryCount: number;
}

export type DeadLetterListResponse = DeadLetterMessageInfo[];

// ============================================================================
// Subscription Types
// ============================================================================

export type SubscriptionState = 'ACTIVE' | 'PAUSED' | 'CANCELLED' | 'DEAD';

export interface SubscriptionInfo {
  id?: number;
  topic: string;
  groupName: string;
  state: SubscriptionState;
  subscribedAt: string; // ISO-8601 timestamp
  lastActiveAt: string; // ISO-8601 timestamp
  startFromMessageId?: number;
  startFromTimestamp?: string; // ISO-8601 timestamp
  heartbeatIntervalSeconds: number;
  heartbeatTimeoutSeconds: number;
  lastHeartbeatAt?: string; // ISO-8601 timestamp
  backfillStatus: string;
  backfillCheckpointId?: number;
  backfillProcessedMessages?: number;
  backfillTotalMessages?: number;
  backfillStartedAt?: string; // ISO-8601 timestamp
  backfillCompletedAt?: string; // ISO-8601 timestamp
}

export type SubscriptionListResponse = SubscriptionInfo[];

// ============================================================================
// Health Types
// ============================================================================

export type ComponentHealthState = 'HEALTHY' | 'DEGRADED' | 'UNHEALTHY';

export interface HealthStatusInfo {
  component: string;
  state: ComponentHealthState;
  message?: string;
  details?: Record<string, unknown>;
  timestamp: string; // ISO-8601 timestamp
}

export interface OverallHealthInfo {
  status: 'UP' | 'DOWN';
  components: Record<string, HealthStatusInfo>;
  timestamp: string; // ISO-8601 timestamp
}

// ============================================================================
// Bi-Temporal Event Types
// ============================================================================

export type EventQuerySortOrder =
  | 'VALID_TIME_ASC'
  | 'VALID_TIME_DESC'
  | 'TRANSACTION_TIME_ASC'
  | 'TRANSACTION_TIME_DESC'
  | 'VERSION_ASC'
  | 'VERSION_DESC';

/** The REST query includes both supplied endpoints. */
export interface TemporalRange {
  start?: string; // ISO-8601 timestamp
  end?: string; // ISO-8601 timestamp
}

export interface EventQuery {
  eventType?: string;
  aggregateId?: string;
  correlationId?: string;
  causationId?: string;
  validTimeRange?: TemporalRange;
  transactionTimeRange?: TemporalRange;
  asOfTransactionTime?: string;
  limit?: number;
  offset?: number;
  sortOrder?: EventQuerySortOrder;
  includeCorrections?: boolean;
  minVersion?: number;
  maxVersion?: number;
  /** Keyset cursor: the previous page's last event. Stable under concurrent appends.
   *  The server accepts ISO-8601 timestamps or decimal epoch seconds. */
  afterTransactionTime?: string | number;
  afterEventId?: string;
}

export interface BiTemporalEvent<T = unknown> {
  eventId: string;
  eventType: string;
  payload: T;
  validTime: string; // ISO-8601 timestamp
  transactionTime: string; // ISO-8601 timestamp
  version: number;
  headers?: Record<string, string>;
  correlationId?: string | null;
  causationId?: string | null;
  aggregateId?: string | null;
}

export interface EventQueryResult<T = unknown> {
  events: BiTemporalEvent<T>[];
  eventCount: number;
  totalCount: number;
  limit: number;
  offset: number;
  hasMore: boolean;
}

export interface AggregateInfo {
  aggregateId: string;
  eventCount: number;
  firstEventTime?: string; // ISO-8601 timestamp, may be null
  lastEventTime?: string;  // ISO-8601 timestamp, may be null
  eventTypes: string[];
}

export interface AggregateListResult {
  aggregates: AggregateInfo[];
  count: number;
  totalCount: number;
  truncated: boolean;
  limit: number;
  offset: number;
}

export interface AppendEventRequest<T = unknown> {
  eventType: string;
  payload: T;
  validTime?: string; // ISO-8601 timestamp, defaults to now
  headers?: Record<string, string>;
  correlationId?: string;
  causationId?: string;
  aggregateId?: string;
}

export interface CorrectionRequest<T = unknown> {
  correctedPayload: T;
  correctionReason: string;
  eventType?: string;
  validTime?: string;
  headers?: Record<string, string>;
  correlationId?: string;
}

interface EventWriteResponse {
  setupId: string;
  eventStoreName: string;
  message: string;
  version: number;
  transactionTime: string;
}

export interface EventStoredResponse extends EventWriteResponse {
  eventId: string;
  eventType: string;
}

export interface CorrectionAppendedResponse extends EventWriteResponse {
  originalEventId: string;
  correctionEventId: string;
  correctionReason: string;
}

// ============================================================================
// API Response Types
// ============================================================================

export interface ApiError {
  error: string;
  message: string;
  statusCode: number;
  timestamp: string;
  path?: string;
}

export interface ApiResponse<T> {
  data?: T;
  error?: ApiError;
  success: boolean;
}

// ============================================================================
// Consumer Group Types
// ============================================================================

export interface ConsumerGroupInfo {
  groupName: string;
  queueName: string;
  memberCount: number;
  consumerIds: string[];
  lastActivity: number;
  stats?: ConsumerGroupStats;
}

export interface ConsumerGroupMemberInfo {
  consumerId: string;
  groupName: string;
  topic: string;
}

export interface ConsumerGroupStats {
  messagesProcessed: number;
  messagesFiltered: number;
  messagesFailed: number;
  averageProcessingTimeMs?: number;
}

// ============================================================================
// Webhook Types
// ============================================================================

export interface WebhookSubscriptionRequest {
  webhookUrl: string;
  headers?: Record<string, string>;
  filters?: Record<string, string>;
}

export interface WebhookSubscriptionInfo {
  subscriptionId: string;
  setupId: string;
  queueName: string;
  webhookUrl: string;
  status: 'ACTIVE' | 'PAUSED' | 'FAILED' | 'DELETED';
  createdAt: string;
  consecutiveFailures?: number;
  lastDeliveryAttempt?: string;
  lastSuccessfulDelivery?: string;
}

// ============================================================================
// Queue Message Types
// ============================================================================

export interface QueueMessage<T = string> {
  id: string;
  payload: T | null;
  headers: Record<string, string>;
  createdAt: string | null;
}

export interface SendMessageRequest<T = unknown> {
  payload: T;
  headers?: Record<string, string>;
  delaySeconds?: number;
  priority?: number;
  messageType?: string;
  correlationId?: string;
  messageGroup?: string;
}

export interface SendMessageResult {
  messageId: string;
  correlationId: string;
  setupId: string;
  queueName: string;
  timestamp: number;
  message: string;
  messageType: string;
  priority: number | null;
  delaySeconds: number | null;
  messageGroup?: string;
  customHeadersCount?: number;
}

// ============================================================================
// Subscription Options Types
// ============================================================================

export interface SubscriptionOptionsRequest {
  startPosition?: string;
  startFromMessageId?: number;
  startFromTimestamp?: string;
  heartbeatIntervalSeconds?: number;
  heartbeatTimeoutSeconds?: number;
}

export interface SubscriptionOptionsInfo {
  setupId: string;
  queueName: string;
  groupName: string;
  subscriptionOptions: SubscriptionOptionsRequest;
  status?: string;
  timestamp: number;
}

// ============================================================================
// Queue Statistics Types
// ============================================================================

export interface QueueDetails {
  name: string;
  setup: string;
  implementationType: string;
  status: 'active' | 'paused' | 'error';
  messages: number;
  consumers: number;
  messageRate: number;
  consumerRate: number;
  statistics: {
    totalMessages: number;
    activeConsumers: number;
    messagesPerSecond: number;
    avgProcessingTimeMs: number;
  };
  config: Omit<QueueConfigDto, 'name' | 'queueName' | 'implementationType' | 'deadLetterQueueName'> & {
    deadLetterQueueName: string | null;
  };
  durability: string;
  autoDelete: boolean;
  createdAt: number;
  lastActivity: string;
}

export interface QueueStats {
  queueName: string;
  setupId: string;
  implementationType: string;
  healthy: boolean;
  totalMessages: number;
  pendingMessages: number;
  processedMessages: number;
  inFlightMessages: number;
  deadLetteredMessages: number;
  messagesPerSecond: number;
  avgProcessingTimeMs: number;
  successRatePercent: number;
  timestamp: number;
  processingTimeP50Ms?: number;
  processingTimeP95Ms?: number;
  processingTimeP99Ms?: number;
  processingTimeSampleCount?: number;
  deliveryLatencyP50Ms?: number;
  deliveryLatencyP95Ms?: number;
  deliveryLatencyP99Ms?: number;
  deliveryLatencySampleCount?: number;
  firstMessageAt?: string;
  lastMessageAt?: string;
}

export interface QueueConsumerInfo {
  groupName: string;
  topic: string;
  status: 'active' | 'paused' | 'cancelled' | 'dead' | 'stopped' | 'unknown';
  subscribedAt: string | null;
  lastActiveAt: string | null;
  lastHeartbeatAt: string | null;
  heartbeatIntervalSeconds: number;
  heartbeatTimeoutSeconds: number;
  backfillStatus: string;
  backfillProcessedMessages: number | null;
  backfillTotalMessages: number | null;
}

export interface QueueBindingInfo {
  bindingId: string;
  routingKey?: string;
  exchange?: string;
  createdAt: number;
}

export interface PurgeQueueResult {
  queueName: string;
  setupId: string;
  purgedCount: number;
  message: string;
  timestamp: number;
}

export interface SetupStatusInfo {
  setupId: string;
  status: DatabaseSetupStatus;
  databaseConnected?: boolean;
  queueCount?: number;
  eventStoreCount?: number;
  lastHealthCheck?: string; // ISO-8601 timestamp
}

export interface QueueListResponse {
  queues: string[];
  count: number;
}

export interface EventStoreListResponse {
  eventStores: string[];
  count: number;
}
