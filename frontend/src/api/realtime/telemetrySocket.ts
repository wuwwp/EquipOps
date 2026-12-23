import { getStoredToken } from '@/utils/session'
import type {
  TelemetryAlarmPush,
  TelemetryItem,
  TelemetryLatestResponse,
} from '@/api/types'

export type TelemetrySocketStatus = 'connecting' | 'connected' | 'reconnecting' | 'disconnected'

export interface TelemetryFrame<T = unknown> {
  type: string
  sent_at: string
  data: T
}

export interface TelemetrySocketHandlers {
  onStatus?: (status: TelemetrySocketStatus) => void
  onSnapshot?: (frame: TelemetryFrame<TelemetryLatestResponse>) => void
  onTelemetry?: (frame: TelemetryFrame<TelemetryItem>) => void
  onAlarm?: (frame: TelemetryFrame<TelemetryAlarmPush>) => void
}

export interface TelemetrySocket {
  connect(token?: string | null): void
  close(): void
  readonly status: TelemetrySocketStatus
}

const BACKOFF_SECONDS = [1, 2, 4, 8, 10]

/**
 * Same-origin WebSocket feed for /ws/telemetry.
 * Uses ws/wss according to page protocol, authenticates with the session JWT as
 * a query parameter, and reconnects with exponential backoff 1→2→4→8→10s.
 */
export function createTelemetrySocket(handlers: TelemetrySocketHandlers = {}): TelemetrySocket {
  let socket: WebSocket | null = null
  let status: TelemetrySocketStatus = 'disconnected'
  let attempt = 0
  let retired = false
  let reconnectTimer: number | undefined

  function setStatus(next: TelemetrySocketStatus): void {
    if (status === next) return
    status = next
    handlers.onStatus?.(next)
  }

  function clearReconnectTimer(): void {
    if (reconnectTimer !== undefined) {
      window.clearTimeout(reconnectTimer)
      reconnectTimer = undefined
    }
  }

  function buildUrl(token: string): string {
    const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws'
    return `${scheme}://${window.location.host}/ws/telemetry?token=${encodeURIComponent(token)}`
  }

  function dispatch(raw: string): void {
    let frame: TelemetryFrame
    try {
      const parsed: unknown = JSON.parse(raw)
      if (
        typeof parsed !== 'object' ||
        parsed === null ||
        typeof (parsed as { type?: unknown }).type !== 'string' ||
        !('data' in parsed)
      ) {
        return
      }
      frame = parsed as TelemetryFrame
    } catch {
      return
    }
    if (frame.type === 'snapshot') {
      handlers.onSnapshot?.(frame as TelemetryFrame<TelemetryLatestResponse>)
    } else if (frame.type === 'telemetry') {
      handlers.onTelemetry?.(frame as TelemetryFrame<TelemetryItem>)
    } else if (frame.type === 'alarm') {
      handlers.onAlarm?.(frame as TelemetryFrame<TelemetryAlarmPush>)
    }
  }

  function open(token: string): void {
    if (retired) return
    clearReconnectTimer()
    const current = new WebSocket(buildUrl(token))
    socket = current
    current.onopen = () => {
      if (socket !== current) return
      attempt = 0
      setStatus('connected')
    }
    current.onmessage = (event) => {
      if (socket !== current) return
      if (typeof event.data === 'string') dispatch(event.data)
    }
    current.onerror = () => {
      // onclose follows and owns reconnect scheduling
      if (socket === current) {
        try {
          current.close()
        } catch {
          // ignore
        }
      }
    }
    current.onclose = () => {
      if (socket !== current) return
      socket = null
      if (retired) {
        setStatus('disconnected')
        return
      }
      const delay = BACKOFF_SECONDS[Math.min(attempt, BACKOFF_SECONDS.length - 1)]
      attempt += 1
      setStatus('reconnecting')
      reconnectTimer = window.setTimeout(() => {
        reconnectTimer = undefined
        if (!retired) open(token)
      }, delay * 1000)
    }
  }

  function connect(token?: string | null): void {
    const effectiveToken = token ?? getStoredToken()
    closeInternal()
    retired = false
    attempt = 0
    if (!effectiveToken) {
      setStatus('disconnected')
      return
    }
    setStatus('connecting')
    open(effectiveToken)
  }

  function closeInternal(): void {
    clearReconnectTimer()
    const current = socket
    socket = null
    if (current) {
      current.onopen = null
      current.onmessage = null
      current.onerror = null
      current.onclose = null
      try {
        current.close()
      } catch {
        // ignore
      }
    }
  }

  function close(): void {
    retired = true
    closeInternal()
    setStatus('disconnected')
  }

  return {
    connect,
    close,
    get status() {
      return status
    },
  }
}