import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createTelemetrySocket, type TelemetrySocketStatus } from '@/api/realtime/telemetrySocket'

class FakeWebSocket {
  static instances: FakeWebSocket[] = []

  readonly url: string
  closed = false
  onopen: (() => void) | null = null
  onmessage: ((event: { data: string }) => void) | null = null
  onerror: (() => void) | null = null
  onclose: (() => void) | null = null

  constructor(url: string) {
    this.url = url
    FakeWebSocket.instances.push(this)
  }

  close(): void {
    this.closed = true
  }

  open(): void {
    this.onopen?.()
  }

  emit(data: unknown): void {
    this.onmessage?.({ data: JSON.stringify(data) })
  }

  drop(): void {
    this.onclose?.()
  }
}

describe('telemetrySocket 实时连接管理', () => {
  beforeEach(() => {
    FakeWebSocket.instances = []
    vi.useFakeTimers()
    vi.stubGlobal('WebSocket', FakeWebSocket)
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('使用同源 ws 地址与 token 连接，并分发 snapshot/telemetry/alarm 帧', () => {
    const statuses: TelemetrySocketStatus[] = []
    const snapshots: unknown[] = []
    const telemetry: unknown[] = []
    const alarms: unknown[] = []
    const socket = createTelemetrySocket({
      onStatus: (status) => statuses.push(status),
      onSnapshot: (frame) => snapshots.push(frame.data),
      onTelemetry: (frame) => telemetry.push(frame.data),
      onAlarm: (frame) => alarms.push(frame.data),
    })

    socket.connect('jwt-token-123')
    expect(FakeWebSocket.instances).toHaveLength(1)
    const ws = FakeWebSocket.instances[0]
    expect(ws.url).toContain('/ws/telemetry?token=jwt-token-123')
    expect(ws.url.startsWith('ws://')).toBe(true)
    expect(statuses).toEqual(['connecting'])

    ws.open()
    expect(statuses).toEqual(['connecting', 'connected'])
    expect(socket.status).toBe('connected')

    ws.emit({ type: 'snapshot', sent_at: '2026-12-23T08:00:00Z', data: { items: [] } })
    ws.emit({ type: 'telemetry', sent_at: '2026-12-23T08:00:02Z', data: { equipment_id: 100 } })
    ws.emit({ type: 'alarm', sent_at: '2026-12-23T08:00:03Z', data: { action: 'triggered' } })
    ws.emit({ type: 'unknown', sent_at: '2026-12-23T08:00:04Z', data: {} })
    ws.onmessage?.({ data: 'not-json' })

    expect(snapshots).toHaveLength(1)
    expect(telemetry).toHaveLength(1)
    expect(alarms).toHaveLength(1)

    socket.close()
    expect(socket.status).toBe('disconnected')
    expect(ws.closed).toBe(true)
  })

  it('断线后按 1s→2s→4s 指数退避重连，重连成功后退避归零', () => {
    const statuses: TelemetrySocketStatus[] = []
    const socket = createTelemetrySocket({ onStatus: (status) => statuses.push(status) })

    socket.connect('token-a')
    FakeWebSocket.instances[0].open()
    FakeWebSocket.instances[0].drop()
    expect(socket.status).toBe('reconnecting')
    expect(FakeWebSocket.instances).toHaveLength(1)

    vi.advanceTimersByTime(999)
    expect(FakeWebSocket.instances).toHaveLength(1)
    vi.advanceTimersByTime(1)
    expect(FakeWebSocket.instances).toHaveLength(2)

    // 第二次失败：退避 2s
    FakeWebSocket.instances[1].drop()
    vi.advanceTimersByTime(1999)
    expect(FakeWebSocket.instances).toHaveLength(2)
    vi.advanceTimersByTime(1)
    expect(FakeWebSocket.instances).toHaveLength(3)

    // 第三次连接成功后退避归零，下一次断线重新从 1s 开始
    FakeWebSocket.instances[2].open()
    expect(socket.status).toBe('connected')
    FakeWebSocket.instances[2].drop()
    vi.advanceTimersByTime(1000)
    expect(FakeWebSocket.instances).toHaveLength(4)
    expect(statuses).toContain('connecting')
    expect(statuses).toContain('connected')
    expect(statuses.filter((status) => status === 'reconnecting')).toHaveLength(2)

    socket.close()
    vi.advanceTimersByTime(30_000)
    expect(FakeWebSocket.instances).toHaveLength(4)
  })

  it('没有 token 时保持 disconnected 且不建立连接', () => {
    const statuses: TelemetrySocketStatus[] = []
    const socket = createTelemetrySocket({ onStatus: (status) => statuses.push(status) })
    socket.connect(null)
    expect(FakeWebSocket.instances).toHaveLength(0)
    expect(socket.status).toBe('disconnected')
    expect(statuses).not.toContain('connecting')
  })
})