import { describe, it, expect, beforeEach } from 'vitest'
import {
    getBackendConfig,
    saveBackendConfig,
    getApiUrl,
    getVersionedApiUrl,
    getWebSocketUrl,
    resolveApiBaseUrl,
    resetBackendConfig,
    BackendConfig
} from './configService'

describe('configService', () => {
    beforeEach(() => {
        localStorage.clear()
    })

    it('uses the page origin for an embedded console unless overridden', () => {
        expect(resolveApiBaseUrl('embedded')).toBe(window.location.origin)
        expect(resolveApiBaseUrl('embedded', 'https://api.example.com')).toBe('https://api.example.com')
        expect(resolveApiBaseUrl('development')).toBe('http://127.0.0.1:8088')
    })

    describe('getWebSocketUrl', () => {
        it('derives a secure WebSocket address from the current API when the override is absent or empty', () => {
            saveBackendConfig({ apiUrl: 'https://api.example.com/gateway/' })
            expect(getWebSocketUrl('health')).toBe('wss://api.example.com/gateway/ws/health')
            expect(getWebSocketUrl('monitoring', { apiUrl: 'http://api.example.com/', wsUrl: '' }))
                .toBe('ws://api.example.com/ws/monitoring')
        })

        it('accepts a separate origin or a WebSocket base ending in /ws/', () => {
            const apiUrl = 'https://api.example.com'
            saveBackendConfig({ apiUrl, wsUrl: 'wss://events.example.com/' })
            expect(getWebSocketUrl('monitoring')).toBe('wss://events.example.com/ws/monitoring')
            expect(getWebSocketUrl('health', { apiUrl, wsUrl: 'wss://other.example.com/proxy/ws/' }))
                .toBe('wss://other.example.com/proxy/ws/health')
            expect(getVersionedApiUrl('health')).toBe('https://api.example.com/api/v1/health')
            expect(getWebSocketUrl('health', { apiUrl, wsUrl: 'ws://ws' })).toBe('ws://ws/ws/health')
        })

        it.each(['https://api.example.com', 'ws://', 'ws://bad host', 'ws://events.example.com/#fragment'])(
            'rejects an invalid WebSocket override %s', (wsUrl) => {
                expect(() => getWebSocketUrl('health', { apiUrl: 'https://api.example.com', wsUrl }))
                    .toThrow(/WebSocket URL/)
            })
    })

    describe('getBackendConfig', () => {
        it('should return default config when nothing is stored', () => {
            const config = getBackendConfig()
            expect(config).toEqual({
                apiUrl: 'http://127.0.0.1:8088'
            })
        })

        it('should return stored config when available', () => {
            const customConfig: BackendConfig = {
                apiUrl: 'https://api.example.com',
                wsUrl: 'wss://api.example.com/ws'
            }
            localStorage.setItem('peegeeq_backend_config', JSON.stringify(customConfig))

            const config = getBackendConfig()
            expect(config).toEqual(customConfig)
        })

        it('should return default config when stored data is invalid', () => {
            localStorage.setItem('peegeeq_backend_config', 'invalid json')

            const config = getBackendConfig()
            expect(config).toEqual({
                apiUrl: 'http://127.0.0.1:8088'
            })
        })

        it('keeps the saved API when a legacy WebSocket value is invalid', () => {
            localStorage.setItem('peegeeq_backend_config', JSON.stringify({
                apiUrl: 'https://api.example.com', wsUrl: 'https://events.example.com'
            }))
            expect(getWebSocketUrl('monitoring')).toBe('wss://api.example.com/ws/monitoring')
        })

        it('falls back to the configured default when storage contains null', () => {
            localStorage.setItem('peegeeq_backend_config', 'null')
            expect(getWebSocketUrl('health')).toBe('ws://127.0.0.1:8088/ws/health')
        })
    })

    describe('saveBackendConfig', () => {
        it('should save config to localStorage', () => {
            const config: BackendConfig = {
                apiUrl: 'https://api.example.com',
                wsUrl: 'wss://api.example.com/ws'
            }

            saveBackendConfig(config)

            const stored = localStorage.getItem('peegeeq_backend_config')
            expect(stored).toBe(JSON.stringify(config))
        })
    })

    describe('getApiUrl', () => {
        it('should construct URL with default config', () => {
            const url = getApiUrl('/api/v1/health')
            expect(url).toBe('http://127.0.0.1:8088/api/v1/health')
        })

        it('should construct URL with custom config', () => {
            saveBackendConfig({
                apiUrl: 'https://api.example.com'
            })

            const url = getApiUrl('/api/v1/health')
            expect(url).toBe('https://api.example.com/api/v1/health')
        })

        it('should handle endpoint without leading slash', () => {
            const url = getApiUrl('api/v1/health')
            expect(url).toBe('http://127.0.0.1:8088/api/v1/health')
        })

        it('should handle apiUrl with trailing slash', () => {
            saveBackendConfig({
                apiUrl: 'https://api.example.com/'
            })

            const url = getApiUrl('/api/v1/health')
            expect(url).toBe('https://api.example.com/api/v1/health')
        })
    })

    describe('getVersionedApiUrl', () => {
        it('should construct URL with default version (v1)', () => {
            const url = getVersionedApiUrl('health')
            expect(url).toBe('http://127.0.0.1:8088/api/v1/health')
        })

        it('should construct URL with custom baseUrl', () => {
            const url = getVersionedApiUrl('health', 'https://api.test.com')
            expect(url).toBe('https://api.test.com/api/v1/health')
        })

        it('should handle endpoint with leading slash', () => {
            const url = getVersionedApiUrl('/health')
            expect(url).toBe('http://127.0.0.1:8088/api/v1/health')
        })

        it('should handle management endpoints', () => {
            const url = getVersionedApiUrl('management/overview')
            expect(url).toBe('http://127.0.0.1:8088/api/v1/management/overview')
        })
    })

    describe('resetBackendConfig', () => {
        it('should remove config from localStorage', () => {
            saveBackendConfig({
                apiUrl: 'https://api.example.com'
            })

            resetBackendConfig()

            const stored = localStorage.getItem('peegeeq_backend_config')
            expect(stored).toBeNull()
        })
    })

    // NOTE: testBackendConnection tests removed - these require network calls
    // and are better tested in E2E tests with real backend server.
    // See src/tests/e2e/system-integration.spec.ts for backend connectivity tests.
})

