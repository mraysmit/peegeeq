/**
 * PeeGeeQ REST API Client
 * Main client class for interacting with the PeeGeeQ REST API
 */

import {
    SETUP_ENDPOINTS,
    DEAD_LETTER_ENDPOINTS,
    SUBSCRIPTION_ENDPOINTS,
    HEALTH_ENDPOINTS,
    EVENT_STORE_ENDPOINTS,
    CONSUMER_GROUP_ENDPOINTS,
    QUEUE_ENDPOINTS,
    WEBHOOK_ENDPOINTS,
} from './endpoints';
import { getVersionedApiUrl } from '../services/configService';

import type {
    DatabaseSetupRequest,
    DatabaseSetupResult,
    SetupDetails,
    SetupListResponse,
    DeadLetterMessageInfo,
    DeadLetterStatsInfo,
    DeadLetterListResponse,
    SubscriptionInfo,
    SubscriptionListResponse,
    OverallHealthInfo,
    HealthStatusInfo,
    BiTemporalEvent,
    EventQuery,
    EventQueryResult,
    AppendEventRequest,
    CorrectionRequest,
    CorrectionAppendedResponse,
    EventStoredResponse,
    ApiError,
    ConsumerGroupInfo,
    ConsumerGroupMemberInfo,
    ConsumerGroupStats,
    WebhookSubscriptionRequest,
    WebhookSubscriptionInfo,
    QueueMessage,
    SendMessageRequest,
    SendMessageResult,
    SubscriptionOptionsRequest,
    SubscriptionOptionsInfo,
    QueueDetails,
    QueueStats,
    QueueConsumerInfo,
    QueueBindingInfo,
    PurgeQueueResult,
    SetupStatusInfo,
    QueueListResponse,
    EventStoreListResponse,
    QueueConfigDto,
    EventStoreConfigDto,
    AggregateListResult,
} from './types';

// ============================================================================
// Client Configuration
// ============================================================================

export interface PeeGeeQClientConfig {
    baseUrl?: string;
    timeout?: number;
    retryAttempts?: number;
    retryDelayMs?: number;
    headers?: Record<string, string>;
}

const DEFAULT_CONFIG: Required<PeeGeeQClientConfig> = {
    baseUrl: '',
    timeout: 30000,
    retryAttempts: 3,
    retryDelayMs: 1000,
    headers: {
        'Content-Type': 'application/json',
    },
};

// ============================================================================
// Error Classes
// ============================================================================

export class PeeGeeQApiError extends Error {
    constructor(
        public readonly statusCode: number,
        public readonly apiError: ApiError,
        public readonly response?: Response
    ) {
        super(apiError.message || apiError.error || `API Error: ${statusCode}`);
        this.name = 'PeeGeeQApiError';
    }
}

export class PeeGeeQNetworkError extends Error {
    constructor(
        message: string,
        public readonly cause?: Error
    ) {
        super(message);
        this.name = 'PeeGeeQNetworkError';
    }
}

// ============================================================================
// Main Client Class
// ============================================================================

interface EventRecord<T> {
    eventId: string;
    eventType: string;
    eventData: T;
    metadata?: Record<string, string>;
    validTime: string | number;
    transactionTime: string | number;
    version: number;
    correlationId?: string | null;
    causationId?: string | null;
    aggregateId?: string | null;
}

// Preserve PostgreSQL microseconds when the cursor is copied from the last event on a page.
function eventInstant(value: string | number): string {
    if (typeof value === 'string') return value;
    if (!Number.isFinite(value)) throw new TypeError('Invalid event timestamp');
    const micros = Math.round(value * 1_000_000);
    const millis = Math.floor(micros / 1000);
    const remainder = micros - millis * 1000;
    const iso = new Date(millis).toISOString();
    return remainder === 0 ? iso : iso.slice(0, -1) + String(remainder).padStart(3, '0') + 'Z';
}

function readEvent<T>(event: EventRecord<T>): BiTemporalEvent<T> {
    if (event?.eventData == null) throw new TypeError('Missing eventData in event response');
    return {
        eventId: event.eventId,
        eventType: event.eventType,
        payload: event.eventData,
        headers: event.metadata,
        validTime: eventInstant(event.validTime),
        transactionTime: eventInstant(event.transactionTime),
        version: event.version,
        correlationId: event.correlationId,
        causationId: event.causationId,
        aggregateId: event.aggregateId,
    };
}

function readList<T>(items: T[], field: string): T[] {
    if (!Array.isArray(items)) throw new TypeError(`Expected an array in ${field}`);
    return items;
}

export class PeeGeeQClient {
    private readonly config: Required<PeeGeeQClientConfig>;

    constructor(config: PeeGeeQClientConfig = {}) {
        this.config = { ...DEFAULT_CONFIG, ...config };
    }

    // --------------------------------------------------------------------------
    // HTTP Helper Methods
    // --------------------------------------------------------------------------

    private async request<T>(
        method: string,
        path: string,
        body?: unknown,
        queryParams?: Record<string, string | number | boolean | undefined>
    ): Promise<T> {
        const urlString = getVersionedApiUrl(path, this.config.baseUrl);
        const url = new URL(urlString);

        if (queryParams) {
            Object.entries(queryParams).forEach(([key, value]) => {
                if (value !== undefined) {
                    url.searchParams.append(key, String(value));
                }
            });
        }

        const controller = new AbortController();
        const timeoutId = setTimeout(() => controller.abort(), this.config.timeout);

        try {
            const send = () => {
                return fetch(url.toString(), {
                    method,
                    redirect: method === 'GET' ? 'follow' : 'manual',
                    headers: this.config.headers,
                    body: body ? JSON.stringify(body) : undefined,
                    signal: controller.signal,
                });
            };
            const response = method === 'GET' ? await this.executeWithRetry(send) : await send();

            clearTimeout(timeoutId);

            if (!response.ok) {
                const errorBody = await response.json().catch(() => ({
                    error: 'Unknown Error',
                    message: response.statusText,
                    statusCode: response.status,
                    timestamp: new Date().toISOString(),
                }));
                throw new PeeGeeQApiError(response.status, errorBody as ApiError, response);
            }

            // Handle 204 No Content
            if (response.status === 204) {
                return undefined as T;
            }

            return response.json() as Promise<T>;
        } catch (error) {
            clearTimeout(timeoutId);
            if (error instanceof PeeGeeQApiError) {
                throw error;
            }
            if (error instanceof Error && error.name === 'AbortError') {
                throw new PeeGeeQNetworkError('Request timeout', error);
            }
            throw new PeeGeeQNetworkError('Network error', error instanceof Error ? error : undefined);
        }
    }

    private async executeWithRetry(fn: () => Promise<Response>): Promise<Response> {
        let lastError: Error | undefined;

        for (let attempt = 0; attempt < this.config.retryAttempts; attempt++) {
            try {
                const response = await fn();
                // Don't retry on client errors (4xx)
                if (response.status >= 400 && response.status < 500) {
                    return response;
                }
                // Retry on server errors (5xx)
                if (response.status >= 500 && attempt + 1 < this.config.retryAttempts) {
                    lastError = new Error(`Server error: ${response.status}`);
                    await this.delay(this.config.retryDelayMs * Math.pow(2, attempt));
                    continue;
                }
                return response;
            } catch (error) {
                lastError = error instanceof Error ? error : new Error(String(error));
                if (attempt < this.config.retryAttempts - 1) {
                    await this.delay(this.config.retryDelayMs * Math.pow(2, attempt));
                }
            }
        }

        throw lastError || new Error('Request failed after retries');
    }

    private delay(ms: number): Promise<void> {
        return new Promise((resolve) => setTimeout(resolve, ms));
    }

    // --------------------------------------------------------------------------
    // Setup Operations
    // --------------------------------------------------------------------------

    async createSetup(request: DatabaseSetupRequest): Promise<DatabaseSetupResult> {
        return this.request<DatabaseSetupResult>('POST', SETUP_ENDPOINTS.CREATE, request);
    }

    async listSetups(): Promise<SetupListResponse> {
        return this.request<SetupListResponse>('GET', SETUP_ENDPOINTS.LIST);
    }

    async getSetup(setupId: string): Promise<SetupDetails> {
        return this.request<SetupDetails>('GET', SETUP_ENDPOINTS.GET(setupId));
    }

    async deleteSetup(setupId: string): Promise<void> {
        return this.request<void>('DELETE', SETUP_ENDPOINTS.DELETE(setupId));
    }

    async getSetupStatus(setupId: string): Promise<SetupStatusInfo> {
        return this.request<SetupStatusInfo>('GET', SETUP_ENDPOINTS.STATUS(setupId));
    }

    async addQueue(setupId: string, queueConfig: QueueConfigDto): Promise<void> {
        return this.request<void>('POST', SETUP_ENDPOINTS.ADD_QUEUE(setupId), queueConfig);
    }

    async addEventStore(setupId: string, eventStoreConfig: EventStoreConfigDto): Promise<void> {
        return this.request<void>('POST', SETUP_ENDPOINTS.ADD_EVENT_STORE(setupId), eventStoreConfig);
    }

    async listSetupQueues(setupId: string): Promise<QueueListResponse> {
        return this.request<QueueListResponse>('GET', SETUP_ENDPOINTS.LIST_QUEUES(setupId));
    }

    async listSetupEventStores(setupId: string): Promise<EventStoreListResponse> {
        return this.request<EventStoreListResponse>('GET', SETUP_ENDPOINTS.LIST_EVENT_STORES(setupId));
    }

    // --------------------------------------------------------------------------
    // Dead Letter Operations
    // --------------------------------------------------------------------------

    async listDeadLetters(
        setupId: string,
        options?: { page?: number; pageSize?: number; topic?: string }
    ): Promise<DeadLetterListResponse> {
        return this.request<DeadLetterListResponse>('GET', DEAD_LETTER_ENDPOINTS.LIST(setupId), undefined, {
            limit: options?.pageSize,
            offset: options?.page === undefined ? undefined : (options.page - 1) * (options.pageSize ?? 50),
            topic: options?.topic,
        });
    }

    async getDeadLetter(setupId: string, messageId: number): Promise<DeadLetterMessageInfo> {
        return this.request<DeadLetterMessageInfo>('GET', DEAD_LETTER_ENDPOINTS.GET(setupId, messageId));
    }

    async reprocessDeadLetter(setupId: string, messageId: number): Promise<void> {
        return this.request<void>('POST', DEAD_LETTER_ENDPOINTS.REPROCESS(setupId, messageId));
    }

    async deleteDeadLetter(setupId: string, messageId: number): Promise<void> {
        return this.request<void>('DELETE', DEAD_LETTER_ENDPOINTS.DELETE(setupId, messageId));
    }

    async cleanupDeadLetters(setupId: string, olderThanDays?: number): Promise<{ success: boolean; messagesDeleted: number; retentionDays: number }> {
        return this.request<{ success: boolean; messagesDeleted: number; retentionDays: number }>(
            'POST',
            DEAD_LETTER_ENDPOINTS.CLEANUP(setupId),
            undefined,
            { retentionDays: olderThanDays }
        );
    }

    async getDeadLetterStats(setupId: string): Promise<DeadLetterStatsInfo> {
        return this.request<DeadLetterStatsInfo>('GET', DEAD_LETTER_ENDPOINTS.STATS(setupId));
    }

    // --------------------------------------------------------------------------
    // Subscription Operations
    // --------------------------------------------------------------------------

    async listSubscriptions(setupId: string, topic: string): Promise<SubscriptionListResponse> {
        return this.request<SubscriptionListResponse>('GET', SUBSCRIPTION_ENDPOINTS.LIST(setupId, topic));
    }

    async getSubscription(setupId: string, topic: string, groupName: string): Promise<SubscriptionInfo> {
        return this.request<SubscriptionInfo>('GET', SUBSCRIPTION_ENDPOINTS.GET(setupId, topic, groupName));
    }

    async pauseSubscription(setupId: string, topic: string, groupName: string): Promise<{ success: boolean; topic: string; groupName: string; action: string }> {
        return this.request<{ success: boolean; topic: string; groupName: string; action: string }>('POST', SUBSCRIPTION_ENDPOINTS.PAUSE(setupId, topic, groupName));
    }

    async resumeSubscription(setupId: string, topic: string, groupName: string): Promise<{ success: boolean; topic: string; groupName: string; action: string }> {
        return this.request<{ success: boolean; topic: string; groupName: string; action: string }>('POST', SUBSCRIPTION_ENDPOINTS.RESUME(setupId, topic, groupName));
    }

    async sendHeartbeat(setupId: string, topic: string, groupName: string): Promise<void> {
        return this.request<void>('POST', SUBSCRIPTION_ENDPOINTS.HEARTBEAT(setupId, topic, groupName));
    }

    async cancelSubscription(setupId: string, topic: string, groupName: string): Promise<void> {
        return this.request<void>('DELETE', SUBSCRIPTION_ENDPOINTS.CANCEL(setupId, topic, groupName));
    }

    // --------------------------------------------------------------------------
    // Health Operations
    // --------------------------------------------------------------------------

    async getOverallHealth(setupId: string): Promise<OverallHealthInfo> {
        return this.request<OverallHealthInfo>('GET', HEALTH_ENDPOINTS.OVERALL(setupId));
    }

    async getComponentsHealth(setupId: string): Promise<HealthStatusInfo[]> {
        return this.request<HealthStatusInfo[]>('GET', HEALTH_ENDPOINTS.COMPONENTS(setupId));
    }

    async getComponentHealth(setupId: string, componentName: string): Promise<HealthStatusInfo> {
        return this.request<HealthStatusInfo>('GET', HEALTH_ENDPOINTS.COMPONENT(setupId, componentName));
    }

    // --------------------------------------------------------------------------
    // Event Store Operations
    // --------------------------------------------------------------------------

    async listEventStores(setupId: string): Promise<string[]> {
        return (await this.listSetupEventStores(setupId)).eventStores;
    }

    async getEventStore(setupId: string, storeName: string): Promise<{ name: string; eventCount: number }> {
        const result = await this.request<{ stats: { totalEvents: number } }>(
            'GET', EVENT_STORE_ENDPOINTS.STATS(setupId, storeName)
        );
        return { name: storeName, eventCount: result.stats.totalEvents };
    }

    async appendEvent<T>(
        setupId: string,
        storeName: string,
        event: AppendEventRequest<T>
    ): Promise<EventStoredResponse> {
        const { headers, ...request } = event;
        const result = await this.request<EventStoredResponse>(
            'POST', EVENT_STORE_ENDPOINTS.APPEND(setupId, storeName), { ...request, metadata: headers }
        );
        if (!result?.eventId) throw new TypeError('Missing eventId in stored event response');
        return result;
    }

    async queryEvents<T>(setupId: string, storeName: string, query: EventQuery): Promise<EventQueryResult<T>> {
        const params: Record<string, string | number | boolean | undefined> = {
            eventType: query.eventType,
            aggregateId: query.aggregateId,
            correlationId: query.correlationId,
            causationId: query.causationId,
            asOfTransactionTime: query.asOfTransactionTime,
            limit: query.limit,
            offset: query.offset,
            sortOrder: query.sortOrder,
            includeCorrections: query.includeCorrections,
            minVersion: query.minVersion,
            maxVersion: query.maxVersion,
            afterTransactionTime: query.afterTransactionTime,
            afterEventId: query.afterEventId,
        };

        if (query.validTimeRange) {
            params.validTimeFrom = query.validTimeRange.start;
            params.validTimeTo = query.validTimeRange.end;
        }

        if (query.transactionTimeRange) {
            params.transactionTimeFrom = query.transactionTimeRange.start;
            params.transactionTimeTo = query.transactionTimeRange.end;
        }

        const page = await this.request<Omit<EventQueryResult<T>, 'events'> & { events: EventRecord<T>[] }>(
            'GET', EVENT_STORE_ENDPOINTS.QUERY(setupId, storeName), undefined, params
        );
        return { ...page, events: readList(page?.events, 'events').map(readEvent<T>) };
    }

    async getEvent<T>(setupId: string, storeName: string, eventId: string): Promise<BiTemporalEvent<T>> {
        const result = await this.request<{ event: EventRecord<T> }>(
            'GET', EVENT_STORE_ENDPOINTS.GET_EVENT(setupId, storeName, eventId)
        );
        return readEvent(result?.event);
    }

    async getEventVersions<T>(setupId: string, storeName: string, eventId: string): Promise<BiTemporalEvent<T>[]> {
        const result = await this.request<{ versions: EventRecord<T>[] }>(
            'GET', EVENT_STORE_ENDPOINTS.VERSIONS(setupId, storeName, eventId)
        );
        return readList(result?.versions, 'versions').map(readEvent<T>);
    }

    async correctEvent<T>(
        setupId: string,
        storeName: string,
        eventId: string,
        correction: CorrectionRequest<T>
    ): Promise<CorrectionAppendedResponse> {
        const result = await this.request<CorrectionAppendedResponse>(
            'POST', EVENT_STORE_ENDPOINTS.CORRECT(setupId, storeName, eventId), {
                eventData: correction.correctedPayload,
                correctionReason: correction.correctionReason,
                eventType: correction.eventType,
                validFrom: correction.validTime,
                metadata: correction.headers,
                correlationId: correction.correlationId,
            }
        );
        if (!result?.correctionEventId) throw new TypeError('Missing correctionEventId in correction response');
        return result;
    }

    async getUniqueAggregates(
        setupId: string,
        storeName: string,
        eventType?: string,
        limit = 1000,
        offset = 0
    ): Promise<AggregateListResult> {
        const params: Record<string, string | number | boolean | undefined> = { limit, offset };
        if (eventType) params.eventType = eventType;
        return this.request<AggregateListResult>(
            'GET',
            EVENT_STORE_ENDPOINTS.AGGREGATES(setupId, storeName),
            undefined,
            params
        );
    }

    // --------------------------------------------------------------------------
    // Consumer Group Operations
    // --------------------------------------------------------------------------

    async listConsumerGroups(setupId: string, queueName: string): Promise<ConsumerGroupInfo[]> {
        const result = await this.request<{ groups: ConsumerGroupInfo[] }>(
            'GET', CONSUMER_GROUP_ENDPOINTS.LIST(setupId, queueName)
        );
        return result.groups;
    }

    async getConsumerGroup(setupId: string, queueName: string, groupName: string): Promise<ConsumerGroupInfo & { members: ConsumerGroupMemberInfo[] }> {
        return this.request<ConsumerGroupInfo & { members: ConsumerGroupMemberInfo[] }>('GET', CONSUMER_GROUP_ENDPOINTS.GET(setupId, queueName, groupName));
    }

    async getConsumerGroupMembers(
        setupId: string,
        queueName: string,
        groupName: string
    ): Promise<ConsumerGroupMemberInfo[]> {
        return (await this.getConsumerGroup(setupId, queueName, groupName)).members;
    }

    async getConsumerGroupStats(setupId: string, queueName: string, groupName: string): Promise<ConsumerGroupStats | undefined> {
        return (await this.getConsumerGroup(setupId, queueName, groupName)).stats;
    }

    // --------------------------------------------------------------------------
    // Queue Message Operations
    // --------------------------------------------------------------------------

    async sendMessage<T>(
        setupId: string,
        queueName: string,
        message: SendMessageRequest<T>
    ): Promise<SendMessageResult> {
        return this.request<SendMessageResult>('POST', QUEUE_ENDPOINTS.PUBLISH(setupId, queueName), message);
    }

    async getMessages<T>(
        setupId: string,
        queueName: string,
        options?: { count?: number; offset?: number }
    ): Promise<QueueMessage<T>[]> {
        const result = await this.request<{ messages: QueueMessage<T>[] }>(
            'GET', QUEUE_ENDPOINTS.MESSAGES(setupId, queueName), undefined, options
        );
        return result.messages;
    }

    // --------------------------------------------------------------------------
    // Queue Management Operations
    // --------------------------------------------------------------------------

    async getQueueDetails(setupId: string, queueName: string): Promise<QueueDetails> {
        return this.request<QueueDetails>('GET', QUEUE_ENDPOINTS.GET(setupId, queueName));
    }

    async getQueueStats(setupId: string, queueName: string): Promise<QueueStats> {
        return this.request<QueueStats>('GET', QUEUE_ENDPOINTS.STATS(setupId, queueName));
    }

    async getQueueConsumers(setupId: string, queueName: string): Promise<QueueConsumerInfo[]> {
        const result = await this.request<{ consumers: QueueConsumerInfo[] }>(
            'GET', QUEUE_ENDPOINTS.CONSUMERS(setupId, queueName)
        );
        return readList(result?.consumers, 'consumers');
    }

    async getQueueBindings(setupId: string, queueName: string): Promise<QueueBindingInfo[]> {
        const result = await this.request<{ bindings: QueueBindingInfo[] }>(
            'GET', QUEUE_ENDPOINTS.BINDINGS(setupId, queueName)
        );
        return readList(result?.bindings, 'bindings');
    }

    async purgeQueue(setupId: string, queueName: string): Promise<PurgeQueueResult> {
        return this.request<PurgeQueueResult>('POST', QUEUE_ENDPOINTS.PURGE(setupId, queueName));
    }

    // --------------------------------------------------------------------------
    // Webhook Subscription Operations
    // --------------------------------------------------------------------------

    async createWebhookSubscription(
        setupId: string,
        queueName: string,
        request: WebhookSubscriptionRequest
    ): Promise<WebhookSubscriptionInfo> {
        return this.request<WebhookSubscriptionInfo>('POST', WEBHOOK_ENDPOINTS.CREATE(setupId, queueName), request);
    }

    async getWebhookSubscription(subscriptionId: string): Promise<WebhookSubscriptionInfo> {
        return this.request<WebhookSubscriptionInfo>('GET', WEBHOOK_ENDPOINTS.GET(subscriptionId));
    }

    async deleteWebhookSubscription(subscriptionId: string): Promise<void> {
        return this.request<void>('DELETE', WEBHOOK_ENDPOINTS.DELETE(subscriptionId));
    }

    // --------------------------------------------------------------------------
    // Subscription Options Operations
    // --------------------------------------------------------------------------

    async getSubscriptionOptions(
        setupId: string,
        topic: string,
        groupName: string
    ): Promise<SubscriptionOptionsInfo> {
        return this.request<SubscriptionOptionsInfo>(
            'GET',
            SUBSCRIPTION_ENDPOINTS.OPTIONS(setupId, topic, groupName)
        );
    }

    async updateSubscriptionOptions(
        setupId: string,
        topic: string,
        groupName: string,
        options: SubscriptionOptionsRequest
    ): Promise<SubscriptionOptionsInfo> {
        return this.request<SubscriptionOptionsInfo>(
            'POST',
            SUBSCRIPTION_ENDPOINTS.OPTIONS(setupId, topic, groupName),
            options
        );
    }

    // --------------------------------------------------------------------------
    // SSE Streaming
    // --------------------------------------------------------------------------

    streamEvents<T>(
        setupId: string,
        storeName: string,
        onEvent: (event: BiTemporalEvent<T>) => void,
        onError?: (error: Error) => void
    ): () => void {
        const url = getVersionedApiUrl(EVENT_STORE_ENDPOINTS.STREAM(setupId, storeName), this.config.baseUrl);
        const eventSource = new EventSource(url);

        eventSource.addEventListener('event', (event: MessageEvent<string>) => {
            try {
                const data = JSON.parse(event.data) as BiTemporalEvent<T>;
                onEvent(data);
            } catch (error) {
                if (!onError) throw error;
                onError(error instanceof Error ? error : new Error(String(error)));
            }
        });

        eventSource.onerror = () => {
            onError?.(new Error('SSE connection error'));
        };

        return () => {
            eventSource.close();
        };
    }
}

// ============================================================================
// Default Client Instance
// ============================================================================

export const peeGeeQClient = new PeeGeeQClient();

