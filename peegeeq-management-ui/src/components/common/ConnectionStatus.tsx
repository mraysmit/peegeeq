import { useState, useEffect, useRef } from 'react'
import { Badge, message, Tooltip } from 'antd'
import { getBackendConfig, getVersionedApiUrl, getWebSocketUrl } from '../../services/configService'

interface ConnectionStatusProps {
    className?: string
}

const ConnectionStatus = ({ className }: ConnectionStatusProps) => {
    const [isRestConnected, setIsRestConnected] = useState(false)
    const [isWsConnected, setIsWsConnected] = useState(false)
    const [isSseConnected, setIsSseConnected] = useState(false)
    const [lastPing, setLastPing] = useState<Date | null>(null)
    const [currentUrl, setCurrentUrl] = useState<string>('')
    const wsInstance = useRef<WebSocket | null>(null)

    // Check REST API connection status
    const checkRestConnection = async () => {
        try {
            // Get fresh config every time
            const config = getBackendConfig()
            const url = getVersionedApiUrl('health', config.apiUrl)

            console.log(`[ConnectionStatus] Checking REST connection to: ${url}`)
            setCurrentUrl(url)

            const response = await fetch(url, {
                method: 'GET',
                signal: AbortSignal.timeout(5000) // 5 second timeout
            })

            if (response.ok) {
                console.log(`[ConnectionStatus] REST Connected to: ${url}`)
                setIsRestConnected(true)
                setLastPing(new Date())
            } else {
                console.log(`[ConnectionStatus] REST Failed to connect to: ${url} - Status: ${response.status}`)
                setIsRestConnected(false)
            }
        } catch (error) {
            console.log(`[ConnectionStatus] REST Error connecting to: ${currentUrl}`, error)
            setIsRestConnected(false)
        }
    }

    // Check WebSocket connection status
    const checkWsConnection = () => {
        try {
            wsInstance.current?.close()
            wsInstance.current = null
            setIsWsConnected(false)
            const wsUrl = getWebSocketUrl('health')

            console.log(`[ConnectionStatus] Checking WebSocket connection to: ${wsUrl}`)

            const ws = new WebSocket(wsUrl)
            wsInstance.current = ws

            ws.onopen = () => {
                if (wsInstance.current !== ws) return
                console.log(`[ConnectionStatus] WebSocket Connected to: ${wsUrl}`)
                setIsWsConnected(true)
                // Close immediately after confirming connection
                ws.close()
            }

            ws.onerror = (error) => {
                if (wsInstance.current !== ws) return
                console.log(`[ConnectionStatus] WebSocket Error:`, error)
                setIsWsConnected(false)
            }

            ws.onclose = () => {
                if (wsInstance.current === ws) wsInstance.current = null
            }
        } catch (error) {
            console.log(`[ConnectionStatus] WebSocket Error:`, error)
            setIsWsConnected(false)
        }
    }

    // Check SSE connection status
    const checkSseConnection = () => {
        try {
            const config = getBackendConfig()
            const sseUrl = getVersionedApiUrl('sse/health', config.apiUrl)

            console.log(`[ConnectionStatus] Checking SSE connection to: ${sseUrl}`)

            const eventSource = new EventSource(sseUrl)
            const timeout: ReturnType<typeof setTimeout> = setTimeout(() => {
                eventSource.close()
                console.log(`[ConnectionStatus] SSE connection timeout`)
                setIsSseConnected(false)
            }, 5000)

            eventSource.onmessage = () => {
                clearTimeout(timeout)
                console.log(`[ConnectionStatus] SSE Connected to: ${sseUrl}`)
                setIsSseConnected(true)
                eventSource.close()
            }

            eventSource.onerror = (error) => {
                clearTimeout(timeout)
                console.log(`[ConnectionStatus] SSE Error:`, error)
                setIsSseConnected(false)
                eventSource.close()
            }
        } catch (error) {
            console.log(`[ConnectionStatus] SSE Error:`, error)
            setIsSseConnected(false)
        }
    }

    useEffect(() => {
        const refreshRest = () => {
            checkRestConnection().catch(error => {
                message.error(error instanceof Error ? error.message : 'REST connection check failed')
            })
        }

        // Listen for config changes (when config is saved in Settings)
        const handleConfigChange = () => {
            refreshRest()
            checkWsConnection()
            checkSseConnection()
        }
        handleConfigChange()
        const interval = setInterval(refreshRest, 10000)
        window.addEventListener('peegeeq-config-changed', handleConfigChange)

        return () => {
            clearInterval(interval)
            window.removeEventListener('peegeeq-config-changed', handleConfigChange)
            wsInstance.current?.close()
            wsInstance.current = null
        }
    }, []) // Empty deps is OK now - functions always get fresh config

    const getStatusText = () => {
        const restStatus = isRestConnected ? 'REST ✓' : 'REST ✗'
        const wsStatus = isWsConnected ? 'WS ✓' : 'WS ✗'
        const sseStatus = isSseConnected ? 'SSE ✓' : 'SSE ✗'
        const pingInfo = lastPing ? `\nLast ping: ${lastPing.toLocaleTimeString()}` : ''
        return `${restStatus} ${wsStatus} ${sseStatus}${pingInfo}`
    }

    const getOverallStatus = () => {
        if (isRestConnected && isWsConnected && isSseConnected) return 'success'
        if (isRestConnected) return 'warning' // REST works but WS/SSE don't
        return 'error'
    }

    const getOverallText = () => {
        const restIcon = isRestConnected ? '✓' : '✗'
        const wsIcon = isWsConnected ? '✓' : '✗'
        const sseIcon = isSseConnected ? '✓' : '✗'

        if (isRestConnected && isWsConnected && isSseConnected) {
            return `Online (REST ${restIcon} WS ${wsIcon} SSE ${sseIcon})`
        }
        if (isRestConnected) {
            return `Partial (REST ${restIcon} WS ${wsIcon} SSE ${sseIcon})`
        }
        return `Offline (REST ${restIcon} WS ${wsIcon} SSE ${sseIcon})`
    }

    return (
        <Tooltip title={<div style={{ whiteSpace: 'pre-line' }}>{getStatusText()}</div>}>
            <div
                data-testid="connection-status"
                className={className}
                style={{
                    display: 'flex',
                    alignItems: 'center',
                    gap: '6px',
                    fontSize: '13px',
                    color: '#595959'
                }}
            >
                <Badge status={getOverallStatus()} />
                <span>{getOverallText()}</span>
            </div>
        </Tooltip>
    )
}

export default ConnectionStatus
