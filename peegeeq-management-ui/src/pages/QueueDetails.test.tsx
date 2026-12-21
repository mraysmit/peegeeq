import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
import { message, Modal } from 'antd'
import QueueDetails from './QueueDetails'
import { getBackendConfig, resetBackendConfig, saveBackendConfig } from '../services/configService'
import { HttpTestServer } from '../tests/fixtures/httpTestServer'

const details = {
  name: 'orders', setup: 'sales', status: 'active', durability: 'durable',
  messages: 1, consumers: 0, messageRate: 1, consumerRate: 0,
}
const orders = '/api/v1/queues/sales/orders'
const receipt = { queueName: 'orders', setupId: 'sales', purgedCount: 1 }

const renderQueue = (identifier = 'sales-orders') => {
  render(
    <MemoryRouter initialEntries={[`/queues-old/${identifier}`]}>
      <Link to="/queues-old/sales-returns">Switch queue</Link>
      <Routes>
        <Route path="/queues-old/:queueName" element={<QueueDetails />} />
      </Routes>
    </MemoryRouter>,
  )
}

describe('Legacy queue actions', () => {
  const computedStyle = window.getComputedStyle
  let server: HttpTestServer
  let returnsStatus: number
  let ordersDetails: unknown
  let purgeResponse: unknown
  let purgeStatus: number

  beforeEach(async () => {
    localStorage.clear()
    // jsdom implements element styles but not the scrollbar pseudo-element queried by Ant Design.
    window.getComputedStyle = element => computedStyle.call(window, element)
    server = new HttpTestServer()
    saveBackendConfig({ apiUrl: await server.start() })
    returnsStatus = 200
    ordersDetails = details
    purgeResponse = receipt
    purgeStatus = 200
    server.setResponder((request, response) => {
      response.setHeader('Content-Type', 'application/json')
      if (request.url === orders) {
        response.end(JSON.stringify(ordersDetails))
      } else if (request.url === '/api/v1/queues/sales/returns') {
        response.statusCode = returnsStatus
        response.end(JSON.stringify({ ...details, name: 'returns' }))
      } else if (request.url.endsWith('/consumers')) {
        response.end(JSON.stringify({ consumers: [] }))
      } else if (request.url.endsWith('/bindings')) {
        response.end(JSON.stringify({ bindings: [] }))
      } else if (request.url === orders + '/purge' && request.method === 'POST') {
        response.statusCode = purgeStatus
        response.end(JSON.stringify(purgeResponse))
      } else {
        response.statusCode = 404
        response.end('{}')
      }
    })
  })

  afterEach(async () => {
    cleanup()
    Modal.destroyAll()
    message.destroy()
    window.getComputedStyle = computedStyle
    resetBackendConfig()
    await server.stop()
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  })

  const posts = () => server.requests.filter(request => request.method === 'POST').map(request => request.url)

  async function openConfirmation() {
    const user = userEvent.setup()
    renderQueue()
    await screen.findByText('Queue: orders')
    await user.click(screen.getByText('Actions'))
    await user.click(await screen.findByText('Purge Queue'))
    return { user, dialog: await screen.findByRole('dialog') }
  }

  it('confirms both coordinates and sends a single purge to the displayed queue', async () => {
    const { user, dialog } = await openConfirmation()
    expect(dialog.textContent).toContain('sales/orders')
    await user.click(within(dialog).getByRole('button', { name: 'Purge' }))
    expect(await screen.findByText('Queue purged successfully')).toBeTruthy()
    await waitFor(() => expect(server.requests.filter(r => r.url === orders)).toHaveLength(2))
    expect(posts()).toEqual([orders + '/purge'])
  })

  it.each(['sales-orders-west', 'sales-west-orders', 'sales-', '-orders', 'sales-..', 'sales-a%2Fb'])(
    'refuses to guess coordinates for %s', async identifier => {
      renderQueue(identifier)
      expect(await screen.findByText('Invalid queue link')).toBeTruthy()
      expect(screen.queryByText('Actions')).toBeNull()
      expect(server.requests).toEqual([])
    },
  )

  it('clears the previous queue and its actions when navigation fails', async () => {
    const user = userEvent.setup()
    returnsStatus = 503
    renderQueue()
    await screen.findByText('Queue: orders')
    await user.click(screen.getByText('Switch queue'))
    await screen.findByText('Failed to load queue details')
    expect(screen.queryByText('Queue: orders')).toBeNull()
    expect(screen.queryByText('Actions')).toBeNull()
    expect(posts()).toEqual([])
  })

  it('withdraws an open confirmation on navigation', async () => {
    const { user } = await openConfirmation()
    await user.click(screen.getByText('Switch queue'))
    await screen.findByText('Queue: returns')
    expect(screen.queryByRole('dialog')).toBeNull()
    expect(posts()).toEqual([])
  })

  it('rejects confirmation if the configured backend changes', async () => {
    const { user, dialog } = await openConfirmation()
    saveBackendConfig({ apiUrl: getBackendConfig().apiUrl + '/changed' })
    await user.click(within(dialog).getByRole('button', { name: 'Purge' }))
    await screen.findByText('Backend changed. Reopen the queue before continuing.')
    expect(posts()).toEqual([])
  })

  it.each([null, { ...details, name: 'returns' }, { ...details, setup: 'other' }])(
    'withholds actions for missing or mismatched details %j', async data => {
      ordersDetails = data
      renderQueue()
      await screen.findByText('Failed to load queue details')
      expect(screen.queryByText('Actions')).toBeNull()
      expect(posts()).toEqual([])
    },
  )

  it.each([[503, null], [200, null], [200, { ...receipt, setupId: 'other' }]] as const)(
    'reports an unsuccessful or unconfirmed purge with status %i and body %j', async (status, body) => {
      purgeStatus = status
      purgeResponse = body
      const { user, dialog } = await openConfirmation()
      await user.click(within(dialog).getByRole('button', { name: 'Purge' }))
      await screen.findByText('Failed to purge queue')
      expect(screen.queryByText('Queue purged successfully')).toBeNull()
      expect(posts()).toEqual([orders + '/purge'])
    },
  )
})
