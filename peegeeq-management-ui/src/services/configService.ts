import { API_PREFIX } from './apiConstants'

/**
 * Configuration service for managing backend connection settings
 */

const CONFIG_STORAGE_KEY = 'peegeeq_backend_config'

export interface BackendConfig {
    apiUrl: string
    wsUrl?: string
}

export const resolveApiBaseUrl = (mode: string, override?: string): string =>
    override || (mode === 'embedded' ? window.location.origin : 'http://127.0.0.1:8088')

export const API_BASE_URL = resolveApiBaseUrl(import.meta.env.MODE, import.meta.env.VITE_API_URL)

const DEFAULT_CONFIG: BackendConfig = {
    apiUrl: API_BASE_URL
}

/**
 * Get the current backend configuration
 */
export const getBackendConfig = (): BackendConfig => {
    try {
        const stored = localStorage.getItem(CONFIG_STORAGE_KEY)
        if (stored) {
            const config = JSON.parse(stored) as BackendConfig | null
            if (typeof config?.apiUrl !== 'string' || !config.apiUrl.trim()) {
                throw new Error('Missing API URL in saved configuration')
            }
            if (config.wsUrl && (typeof config.wsUrl !== 'string' || !validWebSocketBase(config.wsUrl.trim()))) {
                console.error('Invalid saved WebSocket URL. Using the saved API host.')
                return { apiUrl: config.apiUrl }
            }
            return config
        }
    } catch (error) {
        console.error('Failed to load backend config:', error)
    }
    return DEFAULT_CONFIG
}

/**
 * Save backend configuration
 */
export const saveBackendConfig = (config: BackendConfig): void => {
    try {
        localStorage.setItem(CONFIG_STORAGE_KEY, JSON.stringify(config))
    } catch (error) {
        console.error('Failed to save backend config:', error)
        throw error
    }
}

/**
 * Test REST API connection
 */
export const testRestConnection = async (apiUrl: string): Promise<{ success: boolean; message: string }> => {
    try {
        const response = await fetch(getVersionedApiUrl('/health', apiUrl), {
            method: 'GET',
            headers: {
                'Accept': 'application/json'
            },
            signal: AbortSignal.timeout(5000)
        })

        if (response.ok) {
            const data = await response.json()
            return {
                success: true,
                message: `REST API connected (${data.status || 'UP'})`
            }
        } else {
            return {
                success: false,
                message: `Server returned status ${response.status}`
            }
        }
    } catch (error) {
        return {
            success: false,
            message: error instanceof Error ? error.message : 'Connection failed'
        }
    }
}

/**
 * Test WebSocket connection
 */
export const testWebSocketConnection = async (wsUrl: string): Promise<{ success: boolean; message: string }> => {
    return new Promise((resolve) => {
        try {
            const ws = new WebSocket(wsUrl)
            const timeout = setTimeout(() => {
                ws.close()
                resolve({
                    success: false,
                    message: 'WebSocket connection timeout'
                })
            }, 5000)

            ws.onopen = () => {
                clearTimeout(timeout)
                ws.close()
                resolve({
                    success: true,
                    message: 'WebSocket connected'
                })
            }

            ws.onerror = () => {
                clearTimeout(timeout)
                resolve({
                    success: false,
                    message: 'WebSocket connection failed'
                })
            }
        } catch (error) {
            resolve({
                success: false,
                message: error instanceof Error ? error.message : 'WebSocket error'
            })
        }
    })
}

/**
 * Test SSE connection
 */
export const testSSEConnection = async (apiUrl: string): Promise<{ success: boolean; message: string }> => {
    return new Promise((resolve) => {
        try {
            const eventSource = new EventSource(getVersionedApiUrl('/sse/health', apiUrl))
            const timeout = setTimeout(() => {
                eventSource.close()
                resolve({
                    success: false,
                    message: 'SSE connection timeout'
                })
            }, 5000)

            eventSource.onmessage = (event) => {
                clearTimeout(timeout)
                eventSource.close()
                try {
                    const data = JSON.parse(event.data)
                    resolve({
                        success: true,
                        message: `SSE connected (${data.status || 'UP'})`
                    })
                } catch (error) {
                    resolve({
                        success: false,
                        message: error instanceof Error ? error.message : 'Invalid SSE health response'
                    })
                }
            }

            eventSource.onerror = () => {
                clearTimeout(timeout)
                eventSource.close()
                resolve({
                    success: false,
                    message: 'SSE connection failed'
                })
            }
        } catch (error) {
            resolve({
                success: false,
                message: error instanceof Error ? error.message : 'SSE error'
            })
        }
    })
}

/**
 * Test connection to backend (legacy - tests REST only)
 */
export const testBackendConnection = async (apiUrl: string): Promise<{ success: boolean; message: string }> => {
    return testRestConnection(apiUrl)
}

/**
 * Get the full API URL for an endpoint
 */
export const getApiUrl = (endpoint: string, baseUrl?: string): string => {
    const effectiveBaseUrl = (baseUrl || getBackendConfig().apiUrl).replace(/\/$/, '') // Remove trailing slash
    if (!endpoint || endpoint === '/') {
        return effectiveBaseUrl
    }
    const path = endpoint.startsWith('/') ? endpoint : `/${endpoint}`
    return `${effectiveBaseUrl}${path}`
}

export const deriveWebSocketBase = (apiUrl: string): string => apiUrl.replace(/^http/i, 'ws')

const validWebSocketBase = (base: string): boolean =>
    /^wss?:\/\//i.test(base) && URL.canParse(base) && !/[?#]/.test(base)

/** Accept a WebSocket origin or a proxied base path ending in /ws. */
export const getWebSocketUrl = (endpoint: 'health' | 'monitoring', config = getBackendConfig()): string => {
    const base = config.wsUrl?.trim() || deriveWebSocketBase(config.apiUrl)
    if (!validWebSocketBase(base)) {
        throw new Error('Enter a valid ws:// or wss:// WebSocket URL without a query or fragment')
    }
    const url = new URL(base)
    const path = url.pathname.replace(/\/+$/, '')
    url.pathname = `${path}${path.endsWith('/ws') ? '' : '/ws'}/${endpoint}`
    return url.toString()
}

/**
 * Get a versioned API URL (enforces /api/v1 prefix)
 */
export const getVersionedApiUrl = (endpoint: string, baseUrl?: string): string => {
    const cleanEndpoint = endpoint.startsWith('/') ? endpoint : `/${endpoint}`

    // If the endpoint already has the prefix, don't duplicate it
    if (cleanEndpoint.startsWith(API_PREFIX)) {
        return getApiUrl(cleanEndpoint, baseUrl)
    }

    return getApiUrl(`${API_PREFIX}${cleanEndpoint}`, baseUrl)
}

/**
 * Reset configuration to defaults
 */
export const resetBackendConfig = (): void => {
    try {
        localStorage.removeItem(CONFIG_STORAGE_KEY)
    } catch (error) {
        console.error('Failed to reset backend config:', error)
    }
}

