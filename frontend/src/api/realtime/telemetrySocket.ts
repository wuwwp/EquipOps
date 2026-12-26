import { getCurrentUser } from '@/api/endpoints'
import { notifyUnauthorized } from '@/api/client'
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
  connect(): void
  close(): void
  readonly status: TelemetrySocketStatus
}

const BACKOFF_SECONDS = [1, 2, 4, 8, 10]
const MAX_RECONNECT_ATTEMPTS = BACKOFF_SECONDS.length
const CLOSE_SESSION_INVALID = 4401
const CLOSE_PERMISSION_REVOKED = 4403

function httpStatusOf(error: unknown): number | undefined {
  return (error as { response?: { status?: number } } | null | undefined)?.response?.status
}

/**
 * Same-origin WebSocket feed for /ws/telemetry.
 * Credentials are carried only by the HttpOnly session Cookie; no query token is used.
 * Abnormal disconnects first recheck the session with a passive /me request,
 * then reconnect with bounded exponential backoff 1→2→4→8→10s.
 */
export function createTelemetrySocket(handlers: TelemetrySocketHandlers = {}): TelemetrySocket {
  let socket: WebSocket | null = null
  let status: TelemetrySocketStatus = 'disconnected'
  let attempt = 0
  let retired = false
  let generation = 0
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

  function buildUrl(): string {
    const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws'
    return `${scheme}://${window.location.host}/ws/telemetry`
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

  function scheduleReconnect(closeCode: number, currentGeneration: number): void {
    if (retired || currentGeneration !== generation) return
    if (closeCode === CLOSE_SESSION_INVALID) {
      retired = true
      setStatus('disconnected')
      notifyUnauthorized()
      return
    }
    if (closeCode === CLOSE_PERMISSION_REVOKED) {
      retired = true
      setStatus('disconnected')
      return
    }
    if (attempt >= MAX_RECONNECT_ATTEMPTS) {
      setStatus('disconnected')
      return
    }
    setStatus('reconnecting')
    void (async () => {
      try {
        await getCurrentUser({ passive: true })
      } catch (error) {
        if (retired || currentGeneration !== generation) return
        if (httpStatusOf(error) === 401) {
          retired = true
          setStatus('disconnected')
          notifyUnauthorized()
          return
        }
        // 可重试错误（网络/5xx）：继续按有限退避重连
      }
      if (retired || currentGeneration !== generation) return
      const delay = BACKOFF_SECONDS[Math.min(attempt, BACKOFF_SECONDS.length - 1)]
      attempt += 1
      reconnectTimer = window.setTimeout(() => {
        reconnectTimer = undefined
        if (retired || currentGeneration !== generation) return
        open(currentGeneration)
      }, delay * 1000)
    })()
  }

  function open(currentGeneration: number): void {
    if (retired || currentGeneration !== generation) return
    clearReconnectTimer()
    const current = new WebSocket(buildUrl())
    socket = current
    current.onopen = () => {
      if (socket !== current || currentGeneration !== generation) return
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
    current.onclose = (event) => {
      if (socket !== current) return
      socket = null
      if (retired || currentGeneration !== generation) {
        setStatus('disconnected')
        return
      }
      scheduleReconnect(event?.code ?? 1006, currentGeneration)
    }
  }

  function connect(): void {
    closeInternal()
    generation += 1
    retired = false
    attempt = 0
    const currentGeneration = generation
    setStatus('connecting')
    open(currentGeneration)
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
    generation += 1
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