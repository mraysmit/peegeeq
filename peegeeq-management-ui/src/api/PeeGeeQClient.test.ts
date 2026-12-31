import { readFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { parse } from 'yaml'
import {
  PeeGeeQApiError,
  PeeGeeQClient,
  PeeGeeQNetworkError,
} from './PeeGeeQClient'
import { resetBackendConfig, saveBackendConfig, testSSEConnection } from '../services/configService'
import { HttpTestServer } from '../tests/fixtures/httpTestServer'

const router = readFileSync('../peegeeq-rest/src/main/java/dev/mars/peegeeq/rest/PeeGeeQRestServer.java', 'utf8')
const routes = [...router.matchAll(/^\s*router\.(get|put|post|delete|patch)\("([^"]+)"/gm)]
  .map(([, method, path]) => ({ method: method.toUpperCase(), parts: path.split('/') }))

function registered(method: string, path: string): boolean {
  const parts = path.split('?')[0].split('/')
  return routes.some(route => route.method === method && route.parts.length === parts.length &&
    route.parts.every((part, i) => part.startsWith(':') ? Boolean(parts[i]) : part === parts[i]))
}

it('publishes exactly the REST server methods and path templates', () => {
  const api = readFileSync('../peegeeq-openapi/src/main/resources/peegeeq-api.yaml', 'utf8')
  const declared: string[] = []
  let path = ''
  for (const [, route, method] of api.matchAll(/^  (\/\S+):\s*$|^    (get|put|post|delete|patch):\s*$/gm)) {
    if (route) path = route
    else declared.push(method.toUpperCase() + ' ' + path)
  }
  const registeredTemplates = routes.map(({ method, parts }) =>
    method + ' ' + parts.map(part => part.startsWith(':') ? '{' + part.slice(1) + '}' : part).join('/'))
  expect(registeredTemplates.length).toBeGreaterThan(0)
  expect(declared.sort()).toEqual(registeredTemplates.sort())
})

it('documents the event, correction and queue response contracts', () => {
  const api = parse(readFileSync('../peegeeq-openapi/src/main/resources/peegeeq-api.yaml', 'utf8'))
  const schemas = api.components.schemas
  const events = '/api/v1/eventstores/{setupId}/{eventStoreName}/events'
  expect(api.paths[events + '/{eventId}/corrections'].post.responses['201']
    .content['application/json'].schema.$ref).toBe('#/components/schemas/CorrectionAppendedResponse')
  expect(schemas.AppendCorrectionRequest.required.sort()).toEqual(['correctionReason', 'eventData'])
  expect(Object.keys(schemas.AppendCorrectionRequest.properties).sort()).toEqual([
    'correctionReason', 'correlationId', 'eventData', 'eventType', 'metadata', 'validFrom',
  ])
  expect(Object.keys(schemas.CorrectionAppendedResponse.properties)).toEqual(expect.arrayContaining([
    'originalEventId', 'correctionEventId', 'version', 'transactionTime', 'correctionReason',
  ]))
  expect(schemas.EventRecord.properties).toHaveProperty('eventData')
  expect(schemas.EventRecord.properties).not.toHaveProperty('payload')
  expect(schemas.EventRecord.properties).toHaveProperty('metadata')
  expect(schemas.EventQueryResponse.properties).toHaveProperty('totalCount')
  expect(schemas.EventQueryResponse.properties).toHaveProperty('hasMore')
  expect(schemas.EventStoreStatsResponse.properties).toHaveProperty('stats')
  expect(api.paths[events].get.parameters.map((p: { name: string }) => p.name)).toEqual(expect.arrayContaining([
    'aggregateId', 'validTimeFrom', 'validTimeTo', 'transactionTimeFrom', 'transactionTimeTo',
    'sortOrder', 'includeCorrections', 'minVersion', 'maxVersion', 'afterTransactionTime', 'afterEventId',
  ]))
  expect(schemas.QueueDetailsResponse.properties).toHaveProperty('statistics')
  expect(schemas.QueueStatsResponse.properties).toHaveProperty('deadLetteredMessages')
  expect(schemas.ConsumerListResponse.properties).toHaveProperty('consumerCount')
  expect(schemas.BindingListResponse.properties).toHaveProperty('bindingCount')
  expect(schemas.QueuePurgedResponse.properties).toHaveProperty('purgedCount')
})

const writeJson = (response: import('node:http').ServerResponse, value: unknown, status = 200): void => {
  response.statusCode = status
  response.setHeader('Content-Type', 'application/json')
  response.end(JSON.stringify(value))
}

describe('PeeGeeQClient', () => {
  let server: HttpTestServer
  let client: PeeGeeQClient
  const transportFetch = globalThis.fetch

  beforeEach(async () => {
    localStorage.clear()
    // Node's fetch rejects jsdom's cross-realm AbortSignal. Strip only that signal while
    // retaining native fetch so serialization and transport still cross a real HTTP socket.
    globalThis.fetch = (input, init) => transportFetch(input, { ...init, signal: undefined })
    server = new HttpTestServer()
    const baseUrl = await server.start()
    saveBackendConfig({ apiUrl: baseUrl })
    client = new PeeGeeQClient({ retryAttempts: 1, retryDelayMs: 0 })
  })

  afterEach(async () => {
    globalThis.fetch = transportFetch
    resetBackendConfig()
    await server.stop()
  })

  it('serializes a request and parses its JSON response over HTTP', async () => {
    const body = {
      setupId: 'alpha',
      databaseConfig: {
        databaseName: 'inventory_db', schema: 'inventory', username: 'test', password: '',
        poolConfig: { maxSize: 4, connectionTimeout: 'PT5S' },
      },
      queues: [{ name: 'orders', visibilityTimeoutSeconds: 20, pollingIntervalSeconds: 2 }],
    }
    const created = { setupId: 'alpha', status: 'ACTIVE', message: 'created', queueCount: 1, eventStoreCount: 0 }
    server.setResponder((_request, response) => writeJson(response, created, 201))

    const result = await client.createSetup(body)

    expect(result).toEqual(created)
    expect(server.requests).toHaveLength(1)
    expect(server.requests[0]).toMatchObject({
      method: 'POST',
      url: '/api/v1/setups',
      body: JSON.stringify(body),
    })
    expect(server.requests[0].headers['content-type']).toBe('application/json')
  })

  it('sends webhook headers and filters and reads delivery state over HTTP', async () => {
    const request = {
      webhookUrl: 'https://example.test/hook',
      headers: { 'X-Source': 'orders' },
      filters: { region: 'west' },
    }
    const created = {
      subscriptionId: 'sub-1', setupId: 'alpha', queueName: 'orders', webhookUrl: request.webhookUrl,
      status: 'ACTIVE', createdAt: '2026-12-30T12:00:00Z',
    }
    const detail = { ...created, consecutiveFailures: 1, lastDeliveryAttempt: '2026-12-30T12:00:05Z' }
    server.setResponder((req, response) => {
      if (req.method === 'POST') writeJson(response, created, 201)
      else if (req.method === 'GET') writeJson(response, detail)
      else {
        response.statusCode = 204
        response.end()
      }
    })
    const subscription = await client.createWebhookSubscription('alpha', 'orders', request)
    expect(subscription).toEqual(created)
    expect(await client.getWebhookSubscription(subscription.subscriptionId)).toEqual(detail)
    await client.deleteWebhookSubscription(subscription.subscriptionId)
    expect(server.requests.map(r => [r.method, r.url])).toEqual([
      ['POST', '/api/v1/setups/alpha/queues/orders/webhook-subscriptions'],
      ['GET', '/api/v1/webhook-subscriptions/sub-1'],
      ['DELETE', '/api/v1/webhook-subscriptions/sub-1'],
    ])
    expect(JSON.parse(server.requests[0].body)).toEqual(request)
  })

  it('uses the explicit HTTP backend even when another server is saved', async () => {
    const other = new HttpTestServer()
    try {
      const baseUrl = await other.start()
      const explicit = new PeeGeeQClient({ baseUrl: baseUrl + '/prefix/' })
      await explicit.listSetups()
      expect(other.requests.map(r => r.url)).toEqual(['/prefix/api/v1/setups'])
      expect(server.requests).toHaveLength(0)
    } finally {
      await other.stop()
    }
  })

  it.each(['lost response', '503', '307'])('sends a write once on %s', async failure => {
    server.setResponder((_request, response) => {
      if (failure === 'lost response') {
        response.destroy()
        return
      }
      if (failure === '307') response.setHeader('Location', '/second')
      writeJson(response, { message: 'failed' }, Number(failure))
    })
    client = new PeeGeeQClient({ retryAttempts: 3, retryDelayMs: 0 })
    await expect(client.sendMessage('alpha', 'orders', { payload: { id: 1 } })).rejects.toBeInstanceOf(
      failure === 'lost response' ? PeeGeeQNetworkError : PeeGeeQApiError)
    expect(server.requests).toHaveLength(1)
  })

  it('encodes event query fields and omits undefined values', async () => {
    const resultBody = { events: [], eventCount: 0, totalCount: 0, limit: 25, offset: 0, hasMore: false }
    server.setResponder((_request, response) => writeJson(response, resultBody))

    await client.queryEvents('alpha', 'orders', {
      eventType: 'OrderCreated',
      aggregateId: 'order/42',
      includeCorrections: true,
      limit: 25,
      validTimeRange: { start: '2026-01-01T00:00:00Z', end: '2026-01-31T00:00:00Z' },
      transactionTimeRange: { start: '2026-02-01T00:00:00Z', end: '2026-02-28T00:00:00Z' },
    })

    const url = new URL(server.requests[0].url, 'http://test.local')
    expect(url.pathname).toBe('/api/v1/eventstores/alpha/orders/events')
    expect(Object.fromEntries(url.searchParams)).toEqual({
      eventType: 'OrderCreated',
      aggregateId: 'order/42',
      includeCorrections: 'true',
      limit: '25',
      validTimeFrom: '2026-01-01T00:00:00Z',
      validTimeTo: '2026-01-31T00:00:00Z',
      transactionTimeFrom: '2026-02-01T00:00:00Z',
      transactionTimeTo: '2026-02-28T00:00:00Z',
    })
  })

  it('writes metadata and returns the stored event acknowledgment', async () => {
    const stored = {
      setupId: 'alpha', eventStoreName: 'orders', message: 'stored', eventType: 'OrderCreated',
      eventId: 'event-1', version: 1, transactionTime: '2026-01-02T03:04:05Z',
    }
    server.setResponder((_request, response) => writeJson(response, stored, 201))
    const result = await client.appendEvent('alpha', 'orders', {
      eventType: 'OrderCreated', payload: { price: 90 }, headers: { source: 'billing' },
      aggregateId: 'order-1', causationId: 'event-0', validTime: '2026-01-01T00:00:00Z',
    })
    expect(result).toEqual(stored)
    expect(JSON.parse(server.requests[0].body)).toEqual({
      eventType: 'OrderCreated', payload: { price: 90 }, metadata: { source: 'billing' },
      aggregateId: 'order-1', causationId: 'event-0', validTime: '2026-01-01T00:00:00Z',
    })
  })

  it('posts a correction using the event ID in the path and reads its acknowledgment', async () => {
    const corrected = {
      message: 'corrected', setupId: 'alpha', eventStoreName: 'orders',
      originalEventId: 'event-1', correctionEventId: 'event-2', correctionReason: 'Recount',
      transactionTime: '2026-01-02T03:04:05Z', version: 2,
    }
    server.setResponder((_request, response) => writeJson(response, corrected, 201))
    const result = await client.correctEvent('alpha', 'orders', 'event-1', {
      correctedPayload: { count: 6 }, correctionReason: 'Recount', validTime: '2026-01-01T00:00:00Z',
      correlationId: 'trace-1', headers: { ticket: 'ops-1' },
    })
    expect(result.correctionEventId).toBe('event-2')
    expect(result).toEqual(corrected)
    expect(server.requests[0].url).toBe('/api/v1/eventstores/alpha/orders/events/event-1/corrections')
    expect(JSON.parse(server.requests[0].body)).toEqual({
      eventData: { count: 6 }, correctionReason: 'Recount', validFrom: '2026-01-01T00:00:00Z',
      correlationId: 'trace-1', metadata: { ticket: 'ops-1' },
    })
  })

  it('propagates a rejected correction without sending a second write', async () => {
    server.setResponder((_request, response) => writeJson(response, { error: 'correctionReason is required' }, 400))
    await expect(client.correctEvent('alpha', 'orders', 'event-1', {
      correctedPayload: { count: 6 }, correctionReason: '',
    })).rejects.toMatchObject({ statusCode: 400, message: 'correctionReason is required' })
    expect(server.requests).toHaveLength(1)
  })

  it('maps query, detail and version records to the same UI event and preserves cursor precision', async () => {
    const wire = {
      eventId: 'event-1', eventType: 'Recount', eventData: { count: 6 }, metadata: { source: 'billing' },
      aggregateId: 'order-1', correlationId: 'trace-1', causationId: 'event-0', version: 2,
      validTime: '2026-01-01T00:00:00Z', validFrom: '2026-01-01T00:00:00Z', validTo: null,
      transactionTime: 1767225600.123456,
    }
    const event = {
      eventId: 'event-1', eventType: 'Recount', payload: { count: 6 }, headers: { source: 'billing' },
      aggregateId: 'order-1', correlationId: 'trace-1', causationId: 'event-0', version: 2,
      validTime: '2026-01-01T00:00:00Z', transactionTime: '2026-01-01T00:00:00.123456Z',
    }
    const page = { limit: 1, offset: 0, eventCount: 1, totalCount: 3, hasMore: true }
    server.setResponder((request, response) => {
      if (request.url.endsWith('/versions')) return writeJson(response, { versions: [wire] })
      if (request.url.endsWith('/event-1')) return writeJson(response, { event: wire })
      writeJson(response, { ...page, events: [wire] })
    })
    const result = await client.queryEvents('alpha', 'orders', { limit: 1 })
    expect(result).toEqual({ ...page, events: [event] })
    expect(await client.getEvent('alpha', 'orders', 'event-1')).toEqual(event)
    expect(await client.getEventVersions('alpha', 'orders', 'event-1')).toEqual([event])
    await client.queryEvents('alpha', 'orders', {
      afterTransactionTime: result.events[0].transactionTime, afterEventId: result.events[0].eventId,
    })
    expect(new URL(server.requests[3].url, 'http://test.local').searchParams.get('afterTransactionTime'))
      .toBe(event.transactionTime)
  })

  it('unwraps queue subscriptions and the empty bindings list', async () => {
    const consumers = [{
      groupName: 'workers', topic: 'orders', status: 'active', subscribedAt: '2026-01-01T00:00:00Z',
      lastActiveAt: null, lastHeartbeatAt: null, heartbeatIntervalSeconds: 10, heartbeatTimeoutSeconds: 30,
      backfillStatus: 'NONE', backfillProcessedMessages: null, backfillTotalMessages: null,
    }]
    server.setResponder((request, response) => writeJson(response, request.url.endsWith('/consumers')
      ? { consumerCount: 1, consumers } : { bindingCount: 0, bindings: [] }))
    expect(await client.getQueueConsumers('alpha', 'orders')).toEqual(consumers)
    expect(await client.getQueueBindings('alpha', 'orders')).toEqual([])
  })

  it('rejects missing event data and null response lists', async () => {
    server.setResponder((_request, response) => writeJson(response, {
      event: { eventId: 'event-1' }, events: null, versions: null, consumers: null, bindings: null,
    }))
    await expect(client.getEvent('alpha', 'orders', 'event-1')).rejects.toThrow('eventData')
    await expect(client.queryEvents('alpha', 'orders', {})).rejects.toThrow('events')
    await expect(client.getEventVersions('alpha', 'orders', 'event-1')).rejects.toThrow('versions')
    await expect(client.getQueueConsumers('alpha', 'orders')).rejects.toThrow('consumers')
    await expect(client.getQueueBindings('alpha', 'orders')).rejects.toThrow('bindings')
  })

  it('rejects malformed acknowledgments and empty event responses', async () => {
    server.setResponder((_request, response) => writeJson(response, null))
    await expect(client.appendEvent('alpha', 'orders', { eventType: 'OrderCreated', payload: {} }))
      .rejects.toThrow('eventId')
    await expect(client.correctEvent('alpha', 'orders', 'event-1', { correctedPayload: {}, correctionReason: 'Recount' }))
      .rejects.toThrow('correctionEventId')
    await expect(client.getEvent('alpha', 'orders', 'event-1')).rejects.toThrow('eventData')
  })

  it('returns undefined for a 204 response', async () => {
    server.setResponder((_request, response) => {
      response.statusCode = 204
      response.end()
    })

    await expect(client.deleteSetup('alpha')).resolves.toBeUndefined()
  })

  it('surfaces a structured 4xx response without retrying it', async () => {
    server.setResponder((_request, response) => {
      writeJson(response, {
        error: 'Bad Request',
        message: 'setup is invalid',
        statusCode: 400,
        timestamp: '2026-08-30T00:00:00Z',
      }, 400)
    })

    const error = await client.getSetup('bad').catch(value => value)

    expect(error).toBeInstanceOf(PeeGeeQApiError)
    expect(error).toMatchObject({ statusCode: 400, message: 'setup is invalid' })
    expect(server.requests).toHaveLength(1)
  })

  it('uses response metadata when an error body is not JSON', async () => {
    server.setResponder((_request, response) => {
      response.statusCode = 404
      response.statusMessage = 'Missing'
      response.setHeader('Content-Type', 'text/plain')
      response.end('not-json')
    })

    const error = await client.getSetup('missing').catch(value => value)

    expect(error).toBeInstanceOf(PeeGeeQApiError)
    expect(error).toMatchObject({ statusCode: 404, message: 'Missing' })
  })

  it('retries server failures and returns the first successful response', async () => {
    let attempts = 0
    client = new PeeGeeQClient({ retryAttempts: 3, retryDelayMs: 0 })
    server.setResponder((_request, response) => {
      attempts += 1
      if (attempts < 3) {
        writeJson(response, { message: 'temporary failure' }, 503)
        return
      }
      writeJson(response, { setupIds: ['recovered'], count: 1 })
    })

    await expect(client.listSetups()).resolves.toEqual({ setupIds: ['recovered'], count: 1 })
    expect(attempts).toBe(3)
  })

  it('wraps transport failures as PeeGeeQNetworkError', async () => {
    await server.stop()

    const error = await client.listSetups().catch(value => value)

    expect(error).toBeInstanceOf(PeeGeeQNetworkError)
    expect(error).toMatchObject({ message: 'Network error' })
    expect((error as PeeGeeQNetworkError).cause).toBeInstanceOf(Error)
  })

  it('routes the public operation families through their protocol endpoints', async () => {
    const members = [{ consumerId: 'c1', groupName: 'workers', topic: 'orders' }]
    const stats = { messagesProcessed: 4, messagesFailed: 0, messagesFiltered: 1 }
    server.setResponder((request, response) => {
      const path = request.url.split('?')[0]
      if (path.endsWith('/events/events')) return writeJson(response, {
        eventId: 'event-1', eventType: 'created', version: 1, transactionTime: '2026-01-01T00:00:00Z',
      }, 201)
      if (path.endsWith('/events/event-1')) return writeJson(response, { event: {
        eventId: 'event-1', eventType: 'created', eventData: {}, metadata: {}, version: 1,
        validTime: '2026-01-01T00:00:00Z', transactionTime: '2026-01-01T00:00:00Z',
      } })
      if (path.endsWith('/corrections')) return writeJson(response, {
        originalEventId: 'event-1', correctionEventId: 'event-2', correctionReason: 'Recount',
        version: 2, transactionTime: '2026-01-01T00:00:01Z',
      }, 201)
      if (path.endsWith('/versions')) return writeJson(response, { versions: [] })
      if (path.endsWith('/consumers')) return writeJson(response, { consumers: [] })
      if (path.endsWith('/bindings')) return writeJson(response, { bindings: [] })
      if (path.endsWith('/stats')) return writeJson(response, { stats: { totalEvents: 9 } })
      if (path.endsWith('/eventstores')) return writeJson(response, { eventStores: ['events'], count: 1 })
      if (path.endsWith('/consumer-groups/workers')) return writeJson(response, { members, stats })
      if (path.endsWith('/consumer-groups')) return writeJson(response, { groups: [{ groupName: 'workers' }] })
      if (path.endsWith('/messages')) return writeJson(response, { messages: [{ id: 'm1' }] })
      writeJson(response, {})
    })
    const operations: Array<() => Promise<unknown>> = [
      () => client.listSetups(),
      () => client.getSetupStatus('alpha'),
      () => client.addQueue('alpha', { name: 'orders' }),
      () => client.addEventStore('alpha', { name: 'events' }),
      () => client.listSetupQueues('alpha'),
      () => client.listSetupEventStores('alpha'),
      () => client.listDeadLetters('alpha', { page: 2, pageSize: 25, topic: 'orders' }),
      () => client.getDeadLetter('alpha', 7),
      () => client.reprocessDeadLetter('alpha', 7),
      () => client.deleteDeadLetter('alpha', 7),
      () => client.cleanupDeadLetters('alpha', 30),
      () => client.getDeadLetterStats('alpha'),
      () => client.listSubscriptions('alpha', 'orders'),
      () => client.getSubscription('alpha', 'orders', 'workers'),
      () => client.pauseSubscription('alpha', 'orders', 'workers'),
      () => client.resumeSubscription('alpha', 'orders', 'workers'),
      () => client.sendHeartbeat('alpha', 'orders', 'workers'),
      () => client.cancelSubscription('alpha', 'orders', 'workers'),
      () => client.getOverallHealth('alpha'),
      () => client.getComponentsHealth('alpha'),
      () => client.getComponentHealth('alpha', 'database'),
      () => expect(client.listEventStores('alpha')).resolves.toEqual(['events']),
      () => expect(client.getEventStore('alpha', 'events')).resolves.toEqual({ name: 'events', eventCount: 9 }),
      () => client.appendEvent('alpha', 'events', { eventType: 'created', payload: {} }),
      () => client.getEvent('alpha', 'events', 'event-1'),
      () => client.getEventVersions('alpha', 'events', 'event-1'),
      () => client.correctEvent('alpha', 'events', 'event-1', { correctedPayload: {}, correctionReason: 'Recount' }),
      () => client.getUniqueAggregates('alpha', 'events', 'Order', 20, 5),
      () => expect(client.listConsumerGroups('alpha', 'orders')).resolves.toEqual([{ groupName: 'workers' }]),
      () => client.getConsumerGroup('alpha', 'orders', 'workers'),
      () => expect(client.getConsumerGroupMembers('alpha', 'orders', 'workers')).resolves.toEqual(members),
      () => expect(client.getConsumerGroupStats('alpha', 'orders', 'workers')).resolves.toEqual(stats),
      () => client.sendMessage('alpha', 'orders', { payload: { id: 1 } }),
      () => expect(client.getMessages('alpha', 'orders', { count: 10 })).resolves.toEqual([{ id: 'm1' }]),
      () => client.getQueueDetails('alpha', 'orders'),
      () => client.getQueueStats('alpha', 'orders'),
      () => client.getQueueConsumers('alpha', 'orders'),
      () => client.getQueueBindings('alpha', 'orders'),
      () => client.purgeQueue('alpha', 'orders'),
      () => client.createWebhookSubscription('alpha', 'orders', { webhookUrl: 'https://example.test/hook' }),
      () => client.getWebhookSubscription('subscription-1'),
      () => client.deleteWebhookSubscription('subscription-1'),
      () => client.getSubscriptionOptions('alpha', 'orders', 'workers'),
      () => client.updateSubscriptionOptions('alpha', 'orders', 'workers', { heartbeatIntervalSeconds: 10 }),
    ]

    for (const operation of operations) {
      await operation()
    }

    expect(server.requests).toHaveLength(operations.length)
    expect(server.requests.filter(r => !registered(r.method, r.url)).map(r => r.method + ' ' + r.url)).toEqual([])
    expect(server.requests.map(request => `${request.method} ${request.url}`)).toEqual(expect.arrayContaining([
      'GET /api/v1/setups/alpha/status',
      'GET /api/v1/setups/alpha/deadletter/messages?limit=25&offset=25&topic=orders',
      'POST /api/v1/setups/alpha/subscriptions/orders/workers/pause',
      'GET /api/v1/eventstores/alpha/events/aggregates?limit=20&offset=5&eventType=Order',
      'POST /api/v1/setups/alpha/deadletter/cleanup?retentionDays=30',
      'DELETE /api/v1/webhook-subscriptions/subscription-1',
      'POST /api/v1/consumer-groups/alpha/orders/workers/subscription',
    ]))
  })
})

describe('PeeGeeQClient event streaming', () => {
  class BrowserEventSourceFake extends EventTarget {
    static instances: BrowserEventSourceFake[] = []

    onmessage: ((event: MessageEvent<string>) => void) | null = null
    onerror: (() => void) | null = null
    closed = false

    constructor(readonly url: string) {
      super()
      BrowserEventSourceFake.instances.push(this)
    }

    close(): void {
      this.closed = true
    }

    emit(data: string): void {
      this.onmessage?.(new MessageEvent('message', { data }))
    }

    fail(): void {
      this.onerror?.()
    }
  }

  const originalEventSource = globalThis.EventSource

  afterEach(() => {
    resetBackendConfig()
    BrowserEventSourceFake.instances = []
    if (originalEventSource) globalThis.EventSource = originalEventSource
    else delete (globalThis as { EventSource?: typeof EventSource }).EventSource
  })

  it('uses the current saved backend for each newly opened stream', () => {
    globalThis.EventSource = BrowserEventSourceFake as unknown as typeof EventSource
    const client = new PeeGeeQClient()
    for (const base of ['http://first.test', 'https://second.test/proxy']) {
      saveBackendConfig({ apiUrl: base + '/' })
      const close = client.streamEvents('alpha', 'orders', () => {})
      close()
      expect(BrowserEventSourceFake.instances.at(-1)?.url)
        .toBe(base + '/api/v1/eventstores/alpha/orders/events/stream')
    }
  })

  it('reports malformed SSE health data and closes the stream', async () => {
    globalThis.EventSource = BrowserEventSourceFake as unknown as typeof EventSource
    const result = testSSEConnection('https://backend.test')
    const source = BrowserEventSourceFake.instances[0]
    source.emit('invalid json')
    expect((await result).success).toBe(false)
    expect(source.closed).toBe(true)
  })

  it('delivers parsed events, reports stream errors, and closes cleanly', () => {
    globalThis.EventSource = BrowserEventSourceFake as unknown as typeof EventSource
    const client = new PeeGeeQClient({ baseUrl: 'http://stream.test' })
    const events: unknown[] = []
    const errors: Error[] = []

    const close = client.streamEvents('alpha', 'events', event => events.push(event), error => errors.push(error))
    const source = BrowserEventSourceFake.instances[0]

    expect(source.url).toBe('http://stream.test/api/v1/eventstores/alpha/events/events/stream')
    const event = {
      type: 'event', eventId: 'event-1', eventType: 'created', payload: { value: 42 },
      validTime: '2026-01-01T00:00:00Z', transactionTime: '2026-01-01T00:00:00Z', version: 1,
    }
    source.dispatchEvent(new MessageEvent('heartbeat', { data: '{}' }))
    source.dispatchEvent(new MessageEvent('event', { data: JSON.stringify(event) }))
    source.dispatchEvent(new MessageEvent('event', { data: '{invalid-json' }))
    source.fail()
    close()

    expect(events).toEqual([event])
    expect(errors).toHaveLength(2)
    expect(errors[0]).toBeInstanceOf(SyntaxError)
    expect(errors[1].message).toBe('SSE connection error')
    expect(source.closed).toBe(true)
  })
})
