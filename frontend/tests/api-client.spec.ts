import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AxiosError, type AxiosAdapter, type InternalAxiosRequestConfig } from 'axios'
import {
  ACTOR_HEADER_NAME,
  ApiClientError,
  http,
  normalizeApiError,
  PASSIVE_HEADER_NAME,
  setActorIdProvider,
  setCsrfInvalidHandler,
  setUnauthorizedHandler,
} from '@/api/client'

function makeAxiosError(options: {
  status?: number
  data?: unknown
  headers?: Record<string, string>
  noResponse?: boolean
  config?: Partial<InternalAxiosRequestConfig>
}): unknown {
  return {
    isAxiosError: true,
    toJSON: () => ({}),
    config: { url: '/api/test', ...options.config },
    response:
      options.noResponse || !options.status
        ? undefined
        : {
            status: options.status,
            statusText: '',
            data: options.data,
            headers: options.headers ?? {},
            config: { url: '/api/test', ...options.config },
          },
  }
}

describe('normalizeApiError 错误体解析', () => {
  it('解析标准错误体并读取 Retry-After', () => {
    const error = normalizeApiError(
      makeAxiosError({
        status: 429,
        data: {
          code: 'AUTH_RATE_LIMITED',
          message: '请求过于频繁',
          details: { retry_after: 30 },
          trace_id: 'trace-123',
        },
        headers: { 'retry-after': '30' },
      }),
    )
    expect(error).toBeInstanceOf(ApiClientError)
    expect(error.status).toBe(429)
    expect(error.code).toBe('AUTH_RATE_LIMITED')
    expect(error.message).toBe('请求过于频繁')
    expect(error.traceId).toBe('trace-123')
    expect(error.retryAfter).toBe(30)
    expect(error.details).toEqual({ retry_after: 30 })
  })

  it('错误体缺少 message 时使用错误码映射文案', () => {
    const error = normalizeApiError(
      makeAxiosError({
        status: 409,
        data: { code: 'ACTIVE_RESERVATION_ON_CLOSE', message: '' },
      }),
    )
    expect(error.code).toBe('ACTIVE_RESERVATION_ON_CLOSE')
    expect(error.message).toBe('仍有活跃预占，需先完成或释放后才能关单')
  })

  it('网络不可达时不带状态码', () => {
    const error = normalizeApiError(makeAxiosError({ noResponse: true }))
    expect(error.status).toBeUndefined()
    expect(error.message).toContain('无法连接后端服务')
  })

  it('无错误体时按 HTTP 状态码给出兜底文案', () => {
    expect(normalizeApiError(makeAxiosError({ status: 401 })).message).toBe('登录状态已失效，请重新登录')
    expect(normalizeApiError(makeAxiosError({ status: 403 })).message).toBe('当前账号无权执行该操作')
    expect(normalizeApiError(makeAxiosError({ status: 404 })).message).toBe('记录不存在或不在可见范围内')
    expect(normalizeApiError(makeAxiosError({ status: 500 })).message).toBe('请求失败（HTTP 500）')
  })

  it('CSRF_INVALID 403 映射为可重试提示', () => {
    const error = normalizeApiError(
      makeAxiosError({
        status: 403,
        data: {
          code: 'FORBIDDEN',
          message: '请求被拒绝',
          details: { reason: 'CSRF_INVALID' },
        },
      }),
    )
    expect(error.status).toBe(403)
    expect(error.message).toBe('页面安全令牌已更新，请重试本次操作')
  })

  it('普通 Error 与 ApiClientError 原样处理', () => {
    expect(normalizeApiError(new Error('本地错误')).message).toBe('本地错误')
    const existing = new ApiClientError({ message: '已有错误', status: 400 })
    expect(normalizeApiError(existing)).toBe(existing)
    expect(normalizeApiError('unknown').message).toBe('请求失败，请稍后重试')
  })
})

describe('api/client 请求与响应拦截器', () => {
  const originalAdapter = http.defaults.adapter
  let captured: InternalAxiosRequestConfig[] = []
  let adapterImpl: AxiosAdapter

  beforeEach(() => {
    captured = []
    adapterImpl = async (config) => {
      captured.push(config)
      return { data: { ok: true }, status: 200, statusText: 'OK', headers: {}, config }
    }
    http.defaults.adapter = adapterImpl
    setActorIdProvider(null)
    setUnauthorizedHandler(null)
    setCsrfInvalidHandler(null)
  })

  afterEach(() => {
    http.defaults.adapter = originalAdapter
    setActorIdProvider(null)
    setUnauthorizedHandler(null)
    setCsrfInvalidHandler(null)
  })

  it('使用 Cookie/XSRF 配置且不再注入 Authorization 头', async () => {
    expect(http.defaults.withCredentials).toBe(true)
    expect(http.defaults.withXSRFToken).toBe(true)
    expect(http.defaults.xsrfCookieName).toBe('XSRF-TOKEN')
    expect(http.defaults.xsrfHeaderName).toBe('X-XSRF-TOKEN')
    await http.get('/api/auth/me')
    const headers = captured[0].headers
    expect(headers.get('Authorization')).toBeUndefined()
  })

  it('业务写注入当前用户 Actor 与显式 expectedActorId，认证/机器接口不注入', async () => {
    setActorIdProvider(() => 7)
    await http.post('/api/work-orders', {}, { headers: { 'Idempotency-Key': 'k1' } })
    expect(captured[0].headers.get(ACTOR_HEADER_NAME)).toBe('7')

    await http.post('/api/work-orders', {}, {
      expectedActorId: 9,
      headers: { 'Idempotency-Key': 'k2', [ACTOR_HEADER_NAME]: '9' },
    })
    expect(captured[1].headers.get(ACTOR_HEADER_NAME)).toBe('9')

    await http.post('/api/auth/login', { username: 'operator1', password: 'x' })
    expect(captured[2].headers.get(ACTOR_HEADER_NAME)).toBeUndefined()

    await http.post('/api/auth/logout')
    expect(captured[3].headers.get(ACTOR_HEADER_NAME)).toBeUndefined()

    await http.post('/api/integrations/alarms', {})
    expect(captured[4].headers.get(ACTOR_HEADER_NAME)).toBeUndefined()

    await http.get('/api/work-orders')
    expect(captured[5].headers.get(ACTOR_HEADER_NAME)).toBeUndefined()
  })

  it('passive 请求注入 X-EquipOps-Passive: 1，普通请求不注入', async () => {
    await http.get('/api/telemetry/latest', { passive: true })
    expect(captured[0].headers.get(PASSIVE_HEADER_NAME)).toBe('1')
    await http.get('/api/telemetry/latest')
    expect(captured[1].headers.get(PASSIVE_HEADER_NAME)).toBeUndefined()
  })

  it('401 回调排除 login/me，其余接口触发失效处理', async () => {
    const handler = vi.fn()
    setUnauthorizedHandler(handler)
    http.defaults.adapter = async (config) => {
      throw new AxiosError('Unauthorized', 'ERR_BAD_REQUEST', config, null, {
        status: 401,
        statusText: '',
        headers: {},
        data: { code: 'UNAUTHORIZED', message: '未登录' },
        config,
      })
    }
    await expect(http.post('/api/auth/login', {})).rejects.toBeTruthy()
    await expect(http.get('/api/auth/me')).rejects.toBeTruthy()
    expect(handler).not.toHaveBeenCalled()
    await expect(http.get('/api/work-orders')).rejects.toBeTruthy()
    expect(handler).toHaveBeenCalledTimes(1)
  })

  it('403 CSRF_INVALID 通知重新初始化且不自动重放业务写', async () => {
    const csrfHandler = vi.fn()
    setCsrfInvalidHandler(csrfHandler)
    let calls = 0
    http.defaults.adapter = async (config) => {
      calls += 1
      throw new AxiosError('Forbidden', 'ERR_BAD_REQUEST', config, null, {
        status: 403,
        statusText: '',
        headers: {},
        data: { code: 'FORBIDDEN', message: '请求被拒绝', details: { reason: 'CSRF_INVALID' } },
        config,
      })
    }
    await expect(http.post('/api/work-orders', {})).rejects.toBeTruthy()
    expect(csrfHandler).toHaveBeenCalledTimes(1)
    expect(calls).toBe(1)
  })
})