import { describe, expect, it } from 'vitest'
import { ApiClientError, normalizeApiError } from '@/api/client'

function makeAxiosError(options: {
  status?: number
  data?: unknown
  headers?: Record<string, string>
  noResponse?: boolean
}): unknown {
  return {
    isAxiosError: true,
    toJSON: () => ({}),
    config: { url: '/api/test' },
    response:
      options.noResponse || !options.status
        ? undefined
        : {
            status: options.status,
            statusText: '',
            data: options.data,
            headers: options.headers ?? {},
            config: { url: '/api/test' },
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

  it('普通 Error 与 ApiClientError 原样处理', () => {
    expect(normalizeApiError(new Error('本地错误')).message).toBe('本地错误')
    const existing = new ApiClientError({ message: '已有错误', status: 400 })
    expect(normalizeApiError(existing)).toBe(existing)
    expect(normalizeApiError('unknown').message).toBe('请求失败，请稍后重试')
  })
})