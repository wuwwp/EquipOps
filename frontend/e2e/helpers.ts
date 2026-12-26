import { randomUUID } from 'node:crypto'
import { request as playwrightRequest } from 'playwright'
import { expect, test, type APIRequestContext, type Browser, type BrowserContext, type Page } from '@playwright/test'

export const DEMO_PASSWORD = process.env.E2E_DEMO_PASSWORD || ''

const API_BASE_URL = process.env.E2E_BASE_URL || 'http://127.0.0.1:5173'
const CSRF_COOKIE_NAME =
  process.env.VITE_XSRF_COOKIE_NAME || process.env.E2E_XSRF_COOKIE_NAME || 'XSRF-TOKEN'
const CSRF_HEADER_NAME =
  process.env.VITE_XSRF_HEADER_NAME || process.env.E2E_XSRF_HEADER_NAME || 'X-XSRF-TOKEN'

export function requireDemoPassword(): void {
  if (!DEMO_PASSWORD) {
    throw new Error('请通过 E2E_DEMO_PASSWORD 提供演示账号密码（与后端 DEMO_PASSWORD 一致）')
  }
}

export async function newDesktopContext(browser: Browser): Promise<BrowserContext> {
  return browser.newContext({ viewport: { width: 1440, height: 900 } })
}

export async function newMobileContext(browser: Browser): Promise<BrowserContext> {
  return browser.newContext({ viewport: { width: 390, height: 844 } })
}

export async function login(
  page: Page,
  username: string,
  expected?: string | ((url: URL) => boolean),
): Promise<void> {
  await page.goto('/login')
  await page.locator('#login-username').fill(username)
  await page.locator('#login-password').fill(DEMO_PASSWORD)
  await page.getByRole('button', { name: '进入工作台', exact: true }).click()
  if (expected) {
    if (typeof expected === 'string') {
      await page.waitForURL((url) => url.pathname === expected)
    } else {
      await page.waitForURL(expected)
    }
  }
}

export async function pickSelectOption(
  page: Page,
  selectLocator: ReturnType<Page['locator']>,
  optionText: string,
): Promise<void> {
  await selectLocator.click()
  const option = page.locator('.el-select-dropdown:visible .el-select-dropdown__item').filter({ hasText: optionText }).first()
  await expect(option).toBeVisible()
  await option.click()
}

export async function confirmMessageBox(page: Page, buttonText: string): Promise<void> {
  const box = page.locator('.el-message-box:visible')
  await expect(box).toBeVisible()
  await box.getByRole('button', { name: buttonText, exact: true }).click()
  await expect(box).toHaveCount(0)
}

export async function waitForElMessage(page: Page, text: string | RegExp): Promise<void> {
  const message = page.locator('.el-message').filter({ hasText: text }).first()
  await expect(message).toBeVisible({ timeout: 10000 })
}

export interface PageIssues {
  consoleErrors: string[]
  pageErrors: string[]
  failedResponses: string[]
}

/**
 * 监听页面运行期错误。正常路径页面必须最终为空；预期 4xx 的负向用例不要使用本监听。
 */
export function watchPageHealth(page: Page, options?: { ignoreConsole?: RegExp[]; ignoreResponse?: RegExp[] }): PageIssues {
  const issues: PageIssues = { consoleErrors: [], pageErrors: [], failedResponses: [] }
  const ignoreConsole = options?.ignoreConsole ?? []
  const ignoreResponse = options?.ignoreResponse ?? []
  page.on('console', (message) => {
    if (message.type() !== 'error') return
    const text = message.text()
    if (ignoreConsole.some((pattern) => pattern.test(text))) return
    if (text.startsWith('Failed to load resource: the server responded with a status of 4')) return
    issues.consoleErrors.push(text)
  })
  page.on('pageerror', (error) => issues.pageErrors.push(error.message))
  page.on('response', (response) => {
    const status = response.status()
    if (status < 400) return
    const url = new URL(response.url())
    if (url.pathname === '/favicon.ico') return
    const text = `${status} ${url.pathname}`
    if (ignoreResponse.some((pattern) => pattern.test(text))) return
    issues.failedResponses.push(text)
  })
  return issues
}

export function expectNoPageIssues(issues: PageIssues): void {
  expect(issues.pageErrors, '页面未捕获异常').toEqual([])
  expect(issues.consoleErrors, '控制台错误').toEqual([])
  expect(issues.failedResponses, '失败的网络响应').toEqual([])
}

export interface ApiUser {
  id: number
  role: string
  display_name: string
  username?: string
  workshop?: string | null
  enabled?: boolean
}

/** 每个角色独立 APIRequestContext（独立 Cookie 罐），避免多角色前置步骤相互覆盖会话 Cookie。 */
export interface ApiSession {
  username: string
  user: ApiUser
  actorId: number
  context: APIRequestContext
}

const apiSessionCache = new Map<string, ApiSession>()

test.afterAll(async () => {
  const sessions = [...apiSessionCache.values()]
  apiSessionCache.clear()
  await Promise.all(sessions.map((session) => session.context.dispose().catch(() => undefined)))
})

async function readCsrfCookie(context: APIRequestContext): Promise<string> {
  const cookies = await context.cookies(API_BASE_URL)
  const cookie = cookies.find((item) => item.name === CSRF_COOKIE_NAME)
  if (!cookie) {
    throw new Error(`未找到 CSRF Cookie ${CSRF_COOKIE_NAME}，请确认先通过 GET /api/auth/me 初始化 CSRF Cookie`)
  }
  return cookie.value
}

export async function apiLogin(_request: APIRequestContext, username: string): Promise<ApiSession> {
  requireDemoPassword()
  // 后端登录限流：同一用户名 + IP 每 60 秒最多 10 次。测试进程内按用户名复用独立 Cookie 会话。
  const cached = apiSessionCache.get(username)
  if (cached) return cached

  const context = await playwrightRequest.newContext({ baseURL: API_BASE_URL })
  try {
    // 未登录 GET /api/auth/me 返回 401，同时由后端下发 CSRF Cookie，供随后带 Header 的登录 POST 使用。
    await context.get('/api/auth/me')
    const csrf = await readCsrfCookie(context)
    const response = await context.post('/api/auth/login', {
      headers: { [CSRF_HEADER_NAME]: csrf },
      data: { username, password: DEMO_PASSWORD },
    })
    const text = await response.text()
    expect(response.ok(), `API 登录 ${username} 失败: ${response.status()} ${text.slice(0, 300)}`).toBeTruthy()
    const payload = JSON.parse(text) as { user: ApiUser }
    const session: ApiSession = {
      username,
      user: payload.user,
      actorId: payload.user.id,
      context,
    }
    apiSessionCache.set(username, session)
    return session
  } catch (error) {
    await context.dispose().catch(() => undefined)
    throw error
  }
}

export async function apiRequest<T>(
  _request: APIRequestContext,
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  session: ApiSession,
  data?: unknown,
  idempotencyKey?: string,
): Promise<T> {
  const headers: Record<string, string> = {}
  if (method !== 'GET') {
    if (!path.startsWith('/api/auth/')) {
      headers['X-EquipOps-Actor-Id'] = String(session.actorId)
    }
    headers[CSRF_HEADER_NAME] = await readCsrfCookie(session.context)
  }
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey
  const response = await session.context.fetch(path, { method, headers, data: data as never })
  const text = await response.text()
  if (!response.ok()) {
    throw new Error(`${method} ${path} 失败: HTTP ${response.status()} ${text.slice(0, 300)}`)
  }
  return text ? (JSON.parse(text) as T) : (undefined as T)
}

export interface IntakeResultLike {
  work_order_id: number
  order_no: string
  status: string
  merged: boolean
  duplicate: boolean
  dedup_review_status?: string
}

export async function createManualWorkOrderViaApi(
  request: APIRequestContext,
  session: ApiSession,
  payload: { equipment_id: number; fault_type_code: string; description: string; is_downtime?: boolean },
): Promise<IntakeResultLike> {
  return apiRequest<IntakeResultLike>(request, 'POST', '/api/work-orders', session, payload, randomUUID())
}

export async function triggerAlarmViaApi(
  request: APIRequestContext,
  session: ApiSession,
  equipmentId: number,
  payload: Record<string, unknown>,
): Promise<IntakeResultLike> {
  return apiRequest<IntakeResultLike>(
    request,
    'POST',
    `/api/equipment/${equipmentId}/simulated-alarms`,
    session,
    { occurred_at: new Date().toISOString(), is_downtime: false, ...payload },
    randomUUID(),
  )
}

export interface WorkOrderDetailLike {
  id: number
  order_no: string
  status: string
  sla_class?: string
  version?: number
  safety_permits?: Array<{ id: number; version: number; result: string }>
}

/**
 * 通过真实业务接口把一个新工单推进到维修中（已接单、安全许可已放行、已开工），
 * 供详情/AI 建议卡等只读与后续交互用例复用，避免重复执行冗长的多角色 UI 前置步骤。
 * 若同一设备已有开放工单（重复检测返回既有工单），会按当前状态续推到目标状态。
 */
export async function createInProgressWorkOrderViaApi(
  request: APIRequestContext,
  equipmentId: number,
  description: string,
): Promise<{ workOrderId: number; orderNo: string }> {
  const supervisor = await apiLogin(request, 'supervisor1')
  const technician = await apiLogin(request, 'technician1')
  const created = await createManualWorkOrderViaApi(request, supervisor, {
    equipment_id: equipmentId,
    fault_type_code: 'overheat',
    description,
  })
  const id = created.work_order_id
  const fetchDetail = () => apiRequest<WorkOrderDetailLike>(request, 'GET', `/api/work-orders/${id}`, supervisor)
  let detail = await fetchDetail()

  if (detail.status === 'pending_dispatch' || detail.status === 'pending') {
    await apiRequest(request, 'POST', `/api/work-orders/${id}/dispatch`, supervisor, {
      technician_id: technician.user.id,
    }, randomUUID())
    detail = await fetchDetail()
  }
  if (detail.status === 'assigned' || detail.status === 'pending_dispatch' || detail.status === 'pending') {
    await apiRequest(
      request, 'POST', `/api/work-orders/${id}/accept`, technician, undefined, randomUUID(),
    )
    detail = await fetchDetail()
  }
  if (detail.status === 'accepted') {
    const simplified = detail.sla_class === 'C'
    const checks = simplified
      ? [{ check_code: 'loto', satisfied: true, evidence: 'E2E 上锁挂牌完成' }]
      : [
        { check_code: 'loto', satisfied: true, evidence: 'E2E 上锁挂牌完成' },
        { check_code: 'energy_isolation', satisfied: true, evidence: 'E2E 能量隔离确认' },
        { check_code: 'technician_qualified', satisfied: true, evidence: 'E2E 维修工资质核验' },
        { check_code: 'work_instruction_approved', satisfied: true, evidence: 'E2E 作业票已审批' },
        { check_code: 'key_equipment_permit', satisfied: true, evidence: 'E2E 关键设备许可' },
      ]
    let latestPermit = detail.safety_permits?.at(-1)
    if (!latestPermit || (latestPermit.result !== 'RELEASE' && latestPermit.result !== 'APPROVAL_REQUIRED')) {
      await apiRequest(request, 'POST', `/api/work-orders/${id}/safety-confirmations`, technician, {
        expected_version: latestPermit?.version ?? 0,
        checks,
      }, randomUUID())
      detail = await fetchDetail()
      latestPermit = detail.safety_permits?.at(-1)
    }
    if (latestPermit?.result === 'APPROVAL_REQUIRED') {
      await apiRequest(request, 'POST', `/api/work-orders/${id}/safety-permits/review`, supervisor, {
        expected_version: latestPermit.version,
        decisions: [
          { check_code: 'shutdown_window', decision: 'approve', comment: 'E2E 同意停机窗口' },
          { check_code: 'emergency_work_escalation', decision: 'approve', comment: 'E2E 应急升级已确认' },
        ],
      }, randomUUID())
      detail = await fetchDetail()
      latestPermit = detail.safety_permits?.at(-1)
    }
    if (latestPermit?.result === 'RELEASE') {
      await apiRequest(request, 'POST', `/api/work-orders/${id}/start`, technician, {
        expected_permit_version: latestPermit.version,
      }, randomUUID())
    }
  }
  return { workOrderId: id, orderNo: created.order_no }
}

export async function createPendingAcceptanceWorkOrderViaApi(
  request: APIRequestContext,
  equipmentId: number,
  description: string,
): Promise<{ workOrderId: number; orderNo: string }> {
  const created = await createInProgressWorkOrderViaApi(request, equipmentId, description)
  const supervisor = await apiLogin(request, 'supervisor1')
  const technician = await apiLogin(request, 'technician1')
  const fetchDetail = () => apiRequest<WorkOrderDetailLike>(request, 'GET', `/api/work-orders/${created.workOrderId}`, supervisor)
  let detail = await fetchDetail()
  if (detail.status === 'in_progress') {
    await apiRequest(request, 'PUT', `/api/work-orders/${created.workOrderId}/repair-record`, technician, {
      cause: 'E2E 联轴器对中偏差',
      measures: '重新对中并紧固地脚螺栓',
      test_result: '空载试运行 10 分钟，振动值恢复正常',
      labor_hours: '1.50',
    }, randomUUID())
    await apiRequest(
      request, 'POST', `/api/work-orders/${created.workOrderId}/submit-acceptance`,
      technician, undefined, randomUUID(),
    )
  }
  return created
}