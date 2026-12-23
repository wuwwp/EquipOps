import axios from 'axios'
import type { ErrorResponse } from '@/api/types'
import { ERROR_CODE_LABELS } from '@/utils/labels'
import { getStoredToken } from '@/utils/session'

export interface IdempotencyOptions {
  idempotencyKey?: string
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

export function setUnauthorizedHandler(handler: (() => void) | null): void {
  unauthorizedHandler = handler
}

export const http = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL || '',
  timeout: 20000,
  headers: {
    Accept: 'application/json',
  },
})

http.interceptors.request.use((config) => {
  const token = getStoredToken()
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

http.interceptors.response.use(
  (response) => response,
  (error: unknown) => {
    if (axios.isAxiosError(error)) {
      const status = error.response?.status
      const url = error.config?.url || ''
      if (status === 401 && !url.endsWith('/api/auth/login')) {
        unauthorizedHandler?.()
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