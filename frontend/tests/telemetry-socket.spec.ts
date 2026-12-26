import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createTelemetrySocket, type TelemetrySocketStatus } from '@/api/realtime/telemetrySocket'

const mocks = vi.hoisted(() => ({
  getCurrentUser: vi.fn(),
  notifyUnauthorized: vi.fn(),
}))

vi.mock('@/api/endpoints', () => ({
  getCurrentUser: mocks.getCurrentUser,
}))

vi.mock('@/api/client', () => ({
  notifyUnauthorized: mocks.notifyUnauthorized,
}))

class FakeWebSocket {
  static instances: FakeWebSocket[] = []

  readonly url: string
  closed = false
  onopen: (() => void) | null = null
  onmessage: ((event: { data: string }) => void) | null = null
  onerror: (() => void) | null = null
  onclose: ((event: { code: number }) => void) | null = null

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

  drop(code = 1006): void {
    this.onclose?.({ code })
  }
}

async function flushPromises(): Promise<void> {
  await Promise.resolve()
  await Promise.resolve()
  await Promise.resolve()
}

describe('telemetrySocket 实时连接管理', () => {
  beforeEach(() => {
    FakeWebSocket.instances = []
    mocks.getCurrentUser.mockReset()
    mocks.getCurrentUser.mockResolvedValue({ id: 1 })
    mocks.notifyUnauthorized.mockReset()
    vi.useFakeTimers()
    vi.stubGlobal('WebSocket', FakeWebSocket)
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('使用同源 ws 地址且不带任何 query 凭证，并分发 snapshot/telemetry/alarm 帧', () => {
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

    socket.connect()
    expect(FakeWebSocket.instances).toHaveLength(1)
    const ws = FakeWebSocket.instances[0]
    const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws'
    expect(ws.url).toBe(`${scheme}://${window.location.host}/ws/telemetry`)
    expect(ws.url).not.toContain('token')
    expect(ws.url).not.toContain('?')
    expect(statuses).toEqual(['connecting'])
    expect(mocks.getCurrentUser).not.toHaveBeenCalled()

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

  it('异常断开先以 passive /me 复核，再按 1s→2s→4s 指数退避重连，成功后退避归零', async () => {
    const statuses: TelemetrySocketStatus[] = []
    const socket = createTelemetrySocket({ onStatus: (status) => statuses.push(status) })

    socket.connect()
    FakeWebSocket.instances[0].open()
    FakeWebSocket.instances[0].drop()
    await flushPromises()
    expect(mocks.getCurrentUser).toHaveBeenCalledWith({ passive: true })
    expect(socket.status).toBe('reconnecting')
    expect(FakeWebSocket.instances).toHaveLength(1)

    await vi.advanceTimersByTimeAsync(999)
    expect(FakeWebSocket.instances).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(1)
    expect(FakeWebSocket.instances).toHaveLength(2)

    // 第二次失败：退避 2s
    FakeWebSocket.instances[1].drop()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(1999)
    expect(FakeWebSocket.instances).toHaveLength(2)
    await vi.advanceTimersByTimeAsync(1)
    expect(FakeWebSocket.instances).toHaveLength(3)

    // 第三次连接成功后退避归零，下一次断线重新从 1s 开始
    FakeWebSocket.instances[2].open()
    expect(socket.status).toBe('connected')
    FakeWebSocket.instances[2].drop()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(1000)
    expect(FakeWebSocket.instances).toHaveLength(4)
    expect(statuses).toContain('connecting')
    expect(statuses).toContain('connected')
    expect(statuses.filter((status) => status === 'reconnecting')).toHaveLength(2)

    socket.close()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(FakeWebSocket.instances).toHaveLength(4)
  })

  it('收到 4401 不重连并触发本地失效；收到 4403 不重连且不当作会话失效', async () => {
    const socket = createTelemetrySocket({ onStatus: () => undefined })
    socket.connect()
    FakeWebSocket.instances[0].drop(4401)
    await flushPromises()
    expect(socket.status).toBe('disconnected')
    expect(mocks.notifyUnauthorized).toHaveBeenCalledTimes(1)
    expect(mocks.getCurrentUser).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(FakeWebSocket.instances).toHaveLength(1)

    mocks.notifyUnauthorized.mockReset()
    socket.connect()
    FakeWebSocket.instances[1].drop(4403)
    await flushPromises()
    expect(socket.status).toBe('disconnected')
    expect(mocks.notifyUnauthorized).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(FakeWebSocket.instances).toHaveLength(2)
  })

  it('异常断开后 passive /me 返回 401：停止重连并通知本地失效', async () => {
    mocks.getCurrentUser.mockRejectedValue({ response: { status: 401 } })
    const socket = createTelemetrySocket({ onStatus: () => undefined })
    socket.connect()
    FakeWebSocket.instances[0].drop()
    await flushPromises()
    expect(socket.status).toBe('disconnected')
    expect(mocks.notifyUnauthorized).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(30_000)
    expect(FakeWebSocket.instances).toHaveLength(1)
  })

  it('可重试断线采用有限退避：最多 5 次重连后停止', async () => {
    const socket = createTelemetrySocket({ onStatus: () => undefined })
    socket.connect()
    const delays = [1000, 2000, 4000, 8000, 10000]
    for (const delay of delays) {
      FakeWebSocket.instances[FakeWebSocket.instances.length - 1].drop()
      await flushPromises()
      await vi.advanceTimersByTimeAsync(delay)
    }
    expect(FakeWebSocket.instances).toHaveLength(6)
    FakeWebSocket.instances[5].drop()
    await flushPromises()
    expect(socket.status).toBe('disconnected')
    await vi.advanceTimersByTimeAsync(30_000)
    expect(FakeWebSocket.instances).toHaveLength(6)
  })

  it('复核 /me 期间主动 close 或切换身份，不再建立旧连接', async () => {
    let resolveMe: (value: unknown) => void = () => undefined
    mocks.getCurrentUser.mockImplementation(
      () => new Promise((resolve) => { resolveMe = resolve }),
    )
    const socket = createTelemetrySocket({ onStatus: () => undefined })
    socket.connect()
    FakeWebSocket.instances[0].drop()
    await flushPromises()
    expect(mocks.getCurrentUser).toHaveBeenCalledTimes(1)
    socket.close()
    resolveMe({ id: 1 })
    await flushPromises()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(FakeWebSocket.instances).toHaveLength(1)
  })
})