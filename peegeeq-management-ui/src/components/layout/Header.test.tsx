import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, useLocation } from 'react-router-dom'
import Header from './Header'
import Settings from '../../pages/Settings'
import { getBackendConfig, saveBackendConfig } from '../../services/configService'
import { createSystemMonitoringService } from '../../services/websocketService'
import { useManagementStore } from '../../stores/managementStore'

class BrowserWebSocketFake {
  static urls: string[] = []
  static failure: 'constructor' | 'connection' | null = null
  onopen: (() => void) | null = null
  onerror: ((event: Event) => void) | null = null
  onclose: (() => void) | null = null

  constructor(readonly url: string) {
    BrowserWebSocketFake.urls.push(url)
    if (BrowserWebSocketFake.failure === 'constructor') throw new Error('WebSocket unavailable')
    queueMicrotask(() => {
      if (BrowserWebSocketFake.failure === 'connection') this.onerror?.(new Event('error'))
      else this.onopen?.()
    })
  }

  close(): void {
    this.onclose?.()
  }
}

class BrowserEventSourceFake {
  onmessage: ((event: MessageEvent<string>) => void) | null = null
  onerror: ((event: Event) => void) | null = null

  constructor(readonly url: string) {
    queueMicrotask(() => this.onmessage?.(new MessageEvent('message', { data: '{"status":"UP"}' })))
  }

  close(): void {}
}

const LocationProbe = () => {
  const location = useLocation()
  return <output data-testid="current-route">{location.pathname}</output>
}

const originalFetch = globalThis.fetch
const originalWebSocket = globalThis.WebSocket
const originalEventSource = globalThis.EventSource

describe('Header', () => {
  beforeEach(() => {
    localStorage.clear()
    BrowserWebSocketFake.urls = []
    BrowserWebSocketFake.failure = null
    useManagementStore.setState({ notifications: [], unreadCount: 0 })
    globalThis.fetch = async () => new Response('{"status":"UP"}', {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    })
    globalThis.WebSocket = BrowserWebSocketFake as unknown as typeof WebSocket
    globalThis.EventSource = BrowserEventSourceFake as unknown as typeof EventSource
  })

  afterEach(() => {
    globalThis.fetch = originalFetch
    globalThis.WebSocket = originalWebSocket
    if (originalEventSource) globalThis.EventSource = originalEventSource
    else delete (globalThis as { EventSource?: typeof EventSource }).EventSource
  })

  it('uses the selected WebSocket endpoint for the settings check, header and monitoring', async () => {
    const user = userEvent.setup()
    render(<MemoryRouter><Header /><Settings /></MemoryRouter>)
    await waitFor(() => expect(screen.getByTestId('connection-status').textContent).toContain('Online'))
    const input = screen.getByTestId('ws-url-input') as HTMLInputElement
    expect(input.value).toBe('ws://127.0.0.1:8088')
    fireEvent.change(input, { target: { value: 'wss://events.example.com/proxy/ws/' } })
    await user.click(screen.getByTestId('ping-ws-btn'))
    expect((await screen.findByTestId('ping-ws-result')).textContent).toContain('WebSocket connected')
    expect(BrowserWebSocketFake.urls.at(-1)).toBe('wss://events.example.com/proxy/ws/health')
    expect(getBackendConfig().wsUrl).toBeUndefined()
    await user.click(screen.getByTestId('save-settings-btn'))
    await waitFor(() => expect(BrowserWebSocketFake.urls).toEqual([
      'ws://127.0.0.1:8088/ws/health',
      'wss://events.example.com/proxy/ws/health',
      'wss://events.example.com/proxy/ws/health',
    ]))
    const monitoring = createSystemMonitoringService()
    try {
      expect(BrowserWebSocketFake.urls.at(-1)).toBe('wss://events.example.com/proxy/ws/monitoring')
    } finally {
      monitoring.disconnect()
    }
    await user.click(screen.getByTestId('reset-settings-btn'))
    expect(input.value).toBe('ws://127.0.0.1:8088')
    expect(BrowserWebSocketFake.urls.at(-1)).toBe('ws://127.0.0.1:8088/ws/health')
  })

  it('follows an API URL edit without persisting a derived WebSocket override', async () => {
    const user = userEvent.setup()
    render(<Settings />)
    fireEvent.change(screen.getByTestId('api-url-input'), { target: { value: 'https://api.example.com' } })
    expect((screen.getByTestId('ws-url-input') as HTMLInputElement).value).toBe('wss://api.example.com')
    await user.click(screen.getByTestId('save-settings-btn'))
    await waitFor(() => expect(getBackendConfig()).toEqual({ apiUrl: 'https://api.example.com' }))
  })

  it.each(['constructor', 'connection'] as const)('reports a WebSocket %s failure for the saved host', async (failure) => {
    BrowserWebSocketFake.failure = failure
    saveBackendConfig({ apiUrl: 'https://api.example.com', wsUrl: 'wss://events.example.com' })
    render(<MemoryRouter><Header /></MemoryRouter>)
    await waitFor(() => expect(screen.getByTestId('connection-status').textContent).toContain('REST ✓ WS ✗ SSE ✓'))
    expect(BrowserWebSocketFake.urls).toEqual(['wss://events.example.com/ws/health'])
  })

  it.each([
    ['/', 'Overview'],
    ['/message-browser', 'Message Browser'],
    ['/queues/setup-a/orders', 'Queue Details'],
    ['/unrecognised', 'PeeGeeQ Management'],
  ])('resolves the page title for %s', async (path, title) => {
    render(
      <MemoryRouter initialEntries={[path]}>
        <Header />
      </MemoryRouter>,
    )

    expect(screen.getByTestId('page-title').textContent).toBe(title)
    await waitFor(() => {
      expect(screen.getByTestId('connection-status').textContent).toContain('Online')
    })
  })

  it('marks notifications read when opening the drawer and clears them', async () => {
    const user = userEvent.setup()
    useManagementStore.getState().addNotification({
      resource: 'orders',
      action: 'queue created',
      description: 'Orders queue was created',
    })

    render(
      <MemoryRouter>
        <Header />
      </MemoryRouter>,
    )

    expect(useManagementStore.getState().unreadCount).toBe(1)
    await user.click(screen.getByTestId('notifications-btn'))

    expect(await screen.findByText('Orders queue was created')).toBeTruthy()
    expect(useManagementStore.getState().unreadCount).toBe(0)

    await user.click(screen.getByRole('button', { name: /Clear/ }))

    expect(await screen.findByText('No notifications')).toBeTruthy()
    expect(useManagementStore.getState().notifications).toEqual([])
  })

  it('navigates to settings from the user menu', async () => {
    const user = userEvent.setup()
    render(
      <MemoryRouter initialEntries={['/overview']}>
        <Header />
        <LocationProbe />
      </MemoryRouter>,
    )

    await user.click(screen.getByTestId('user-menu-btn'))
    await user.click(await screen.findByText('Settings'))

    expect(screen.getByTestId('current-route').textContent).toBe('/settings')
  })
})
