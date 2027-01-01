/**
 * Test setup configuration for PeeGeeQ Management UI (Vitest only)
 * 
 * This file configures the testing environment with necessary polyfills
 * and global test utilities for Vitest unit tests.
 * 
 * Note: Playwright E2E tests use their own setup in global-setup-testcontainers.ts
 * 
 * IMPORTANT: This project has a strict NO MOCKS policy. All tests must use real implementations.
 */

import { afterEach, expect } from 'vitest'
import { act, cleanup, waitFor } from '@testing-library/react'

afterEach(async () => {
  cleanup()
  // Ant Design renders static messages in a separate React root. Calling destroy
  // when no message exists can create that root during teardown.
  if (document.querySelector('.ant-message')) {
    const { message } = await import('antd')
    await act(async () => { message.destroy() })
    await waitFor(() => expect(document.querySelector('.ant-message')).toBeNull())
  }
})

// Mock window.matchMedia (browser API polyfill for jsdom)
Object.defineProperty(window, 'matchMedia', {
  writable: true,
  value: (query: string) => ({
    matches: false,
    media: query,
    onchange: null,
    addListener: () => {},
    removeListener: () => {},
    addEventListener: () => {},
    removeEventListener: () => {},
    dispatchEvent: () => {},
  }),
})

// Mock ResizeObserver (browser API polyfill for jsdom)
global.ResizeObserver = class ResizeObserver {
  observe() {}
  unobserve() {}
  disconnect() {}
}
