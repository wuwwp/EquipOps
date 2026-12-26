import axios from 'axios'
import type { ErrorResponse } from '@/api/types'
import { ERROR_CODE_LABELS } from '@/utils/labels'

declare module 'axios' {
  export interface AxiosRequestConfig {
    /** 页面初始化时捕获的预期登录用户 ID，用于业务写身份一致性 Header。 */
    expectedActorId?: number | null
    /** 被动刷新请求：不续期服务端空闲会话。 */
    passive?: boolean
  }
}

export interface IdempotencyOptions {
  idempotencyKey?: string
  expectedActorId?: number | null
}

export class ApiClientError extends Error {
  status?: number
  code?: string
  details?: unknown
  traceId?: string
  retryAfter?: number

  constructor(params: {
    message: string
    status?: number
    code?: string
    details?: unknown
    traceId?: string
    retryAfter?: number
  }) {
    super(params.message)
    this.name = 'ApiClientError'
    this.status = params.status
    this.code = params.code
    this.details = params.details
    this.traceId = params.traceId
    this.retryAfter = params.retryAfter
  }
}

export function isApiClientError(error: unknown): error is ApiClientError {
  return error instanceof ApiClientError
}

let unauthorizedHandler: (() => void) | null = null
let csrfInvalidHandler: (() => void) | null = null
let actorIdProvider: (() => number | null) | null = null

export function setUnauthorizedHandler(handler: (() => void) | null): void {
  unauthorizedHandler = handler
}

export function setCsrfInvalidHandler(handler: (() => void) | null): void {
  csrfInvalidHandler = handler
}

export function setActorIdProvider(provider: (() => number | null) | null): void {
  actorIdProvider = provider
}

/** 供 WebSocket 握手/复核判定登录失效后触发统一的本地失效处理。 */
export function notifyUnauthorized(): void {
  unauthorizedHandler?.()
}

const XSRF_COOKIE_NAME = import.meta.env.VITE_XSRF_COOKIE_NAME || 'XSRF-TOKEN'
const XSRF_HEADER_NAME = import.meta.env.VITE_XSRF_HEADER_NAME || 'X-XSRF-TOKEN'
export const ACTOR_HEADER_NAME = 'X-EquipOps-Actor-Id'
export const PASSIVE_HEADER_NAME = 'X-EquipOps-Passive'

export const http = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL || '',
  timeout: 20000,
  withCredentials: true,
  withXSRFToken: true,
  xsrfCookieName: XSRF_COOKIE_NAME,
  xsrfHeaderName: XSRF_HEADER_NAME,
  headers: {
    Accept: 'application/json',
  },
})

function requestPath(url: string | undefined): string {
  return (url || '').split('?')[0] || ''
}

function isStateChangingMethod(method: string | undefined): boolean {
  const normalized = (method || 'get').toUpperCase()
  return normalized === 'POST' || normalized === 'PUT' || normalized === 'PATCH' || normalized === 'DELETE'
}

function isAuthOrMachinePath(path: string): boolean {
  return (
    path.endsWith('/api/auth/login') ||
    path.endsWith('/api/auth/logout') ||
    path.endsWith('/api/integrations/alarms') ||
    path.endsWith('/api/integrations/alarms/recovery')
  )
}

function isBusinessWrite(url: string | undefined, method: string | undefined): boolean {
  return isStateChangingMethod(method) && !isAuthOrMachinePath(requestPath(url))
}

function setHeader(config: { headers?: unknown }, name: string, value: string): void {
  const headers = config.headers as
    | { set?: (key: string, value: string) => void; get?: (key: string) => unknown }
    | Record<string, unknown>
    | undefined
  if (headers && typeof (headers as { set?: unknown }).set === 'function') {
    ;(headers as { set: (key: string, value: string) => void }).set(name, value)
  } else if (headers && typeof headers === 'object') {
    ;(headers as Record<string, unknown>)[name] = value
  }
}

function getHeader(config: { headers?: unknown }, name: string): unknown {
  const headers = config.headers as
    | { get?: (key: string) => unknown }
    | Record<string, unknown>
    | undefined
  if (!headers || typeof headers !== 'object') return undefined
  if (typeof (headers as { get?: unknown }).get === 'function') {
    return (headers as { get: (key: string) => unknown }).get(name)
  }
  return (headers as Record<string, unknown>)[name]
}

http.interceptors.request.use((config) => {
  if (config.passive) {
    setHeader(config, PASSIVE_HEADER_NAME, '1')
  }
  if (isBusinessWrite(config.url, config.method)) {
    const expected = config.expectedActorId ?? actorIdProvider?.() ?? null
    if (expected !== null && expected !== undefined && Number.isInteger(expected) && expected > 0
      && getHeader(config, ACTOR_HEADER_NAME) === undefined) {
      setHeader(config, ACTOR_HEADER_NAME, String(expected))
    }
  }
  return config
})

http.interceptors.response.use(
  (response) => response,
  (error: unknown) => {
    if (axios.isAxiosError(error)) {
      const status = error.response?.status
      const path = requestPath(error.config?.url)
      if (status === 401 && !path.endsWith('/api/auth/login') && !path.endsWith('/api/auth/me')) {
        unauthorizedHandler?.()
      }
      if (status === 403) {
        const details = (error.response?.data as { details?: { reason?: unknown } } | undefined)?.details
        if (details?.reason === 'CSRF_INVALID') {
          csrfInvalidHandler?.()
        }
      }
    }
    return Promise.reject(error)
  },
)

function readRetryAfter(value: unknown): number | undefined {
  if (typeof value === 'number' && Number.isFinite(value)) return value
  if (typeof value !== 'string') return undefined
  const parsed = Number(value)
  return Number.isFinite(parsed) ? parsed : undefined
}

export function normalizeApiError(error: unknown): ApiClientError {
  if (error instanceof ApiClientError) return error
  if (axios.isAxiosError(error)) {
    const status = error.response?.status
    const payload = error.response?.data as Partial<ErrorResponse> | undefined
    const headers = error.response?.headers as Record<string, unknown> | undefined
    const retryAfter = readRetryAfter(headers?.['retry-after'] ?? headers?.['Retry-After'])
    if (payload && typeof payload === 'object' && typeof payload.code === 'string') {
      const reason =
        payload.details && typeof payload.details === 'object'
          ? (payload.details as { reason?: unknown }).reason
          : undefined
      if (status === 403 && reason === 'CSRF_INVALID') {
        return new ApiClientError({
          status,
          code: payload.code,
          message: '页面安全令牌已更新，请重试本次操作',
          details: payload.details,
          traceId: typeof payload.trace_id === 'string' ? payload.trace_id : undefined,
          retryAfter,
        })
      }
      const mapped = ERROR_CODE_LABELS[payload.code as keyof typeof ERROR_CODE_LABELS]
      return new ApiClientError({
        status,
        code: payload.code,
        message: payload.message || mapped || '请求失败',
        details: payload.details,
        traceId: typeof payload.trace_id === 'string' ? payload.trace_id : undefined,
        retryAfter,
      })
    }
    if (!error.response) {
      return new ApiClientError({
        message: '无法连接后端服务，请确认后端已启动或检查网络配置',
      })
    }
    if (status === 401) {
      return new ApiClientError({ status, message: '登录状态已失效，请重新登录' })
    }
    if (status === 403) {
      return new ApiClientError({ status, message: '当前账号无权执行该操作' })
    }
    if (status === 404) {
      return new ApiClientError({ status, message: '记录不存在或不在可见范围内' })
    }
    return new ApiClientError({
      status,
      message: `请求失败（HTTP ${status ?? '未知'}）`,
      retryAfter,
    })
  }
  if (error instanceof Error) {
    return new ApiClientError({ message: error.message || '请求失败' })
  }
  return new ApiClientError({ message: '请求失败，请稍后重试' })
}

export function apiErrorMessage(error: unknown): string {
  return normalizeApiError(error).message
}