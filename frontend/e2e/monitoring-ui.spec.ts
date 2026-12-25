import { test, expect, type Page } from '@playwright/test'
import { watchPageHealth, expectNoPageIssues, type PageIssues } from './helpers'

const GRAFANA_URL = (process.env.GRAFANA_E2E_URL || '').replace(/\/+$/, '')
const GRAFANA_PASSWORD = process.env.GRAFANA_ADMIN_PASSWORD || ''
const PROMETHEUS_URL = (process.env.PROMETHEUS_E2E_URL || '').replace(/\/+$/, '')
const ALERTMANAGER_URL = (process.env.ALERTMANAGER_E2E_URL || '').replace(/\/+$/, '')

async function gotoAndExpect(page: Page, url: string, patterns: Array<string | RegExp>, waitMs = 800): Promise<void> {
  const response = await page.goto(url, { waitUntil: 'domcontentloaded' })
  if (response) {
    expect(response.status(), `打开 ${url} 的 HTTP 状态`).toBeLessThan(400)
  }
  await page.waitForLoadState('domcontentloaded')
  await page.waitForTimeout(waitMs)
  for (const pattern of patterns) {
    if (typeof pattern === 'string') {
      await expect(page.locator('body'), `${url} 应包含文本 ${pattern}`).toContainText(pattern)
    } else {
      await expect(page.locator('body').filter({ hasText: pattern }), `${url} 应匹配 ${pattern}`).toBeVisible()
    }
  }
}

test.describe('Prometheus Web UI', () => {
  test.skip(!PROMETHEUS_URL, '需通过 PROMETHEUS_E2E_URL 指向可访问的 Prometheus UI')

  test('Graph 查询执行与全部状态/告警/规则/配置页面可访问且无运行期错误', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } })
    const page = await context.newPage()
    const health: PageIssues = watchPageHealth(page, {
      // 前端内置的旧版缓存库会输出一条上游 console.error（不影响功能）
      ignoreConsole: [/LRU_CACHE_UNBOUNDED/, /TTL caching without ttl\.set\(/],
    })
    try {
      await gotoAndExpect(page, `${PROMETHEUS_URL}/graph`, ['Prometheus'])
      const expression = page.locator('.cm-content').first()
      await expect(expression).toBeVisible()
      await expression.click()
      await page.keyboard.type('up')
      await page.getByRole('button', { name: /Execute/i }).click()
      await expect(page.locator('body')).toContainText('up', { timeout: 15000 })
      await expect(page.locator('body')).not.toContainText('Error executing query')

      await gotoAndExpect(page, `${PROMETHEUS_URL}/targets`, [/Targets/i, 'equipops-backend', 'equipops-agent', 'UP'])
      await gotoAndExpect(page, `${PROMETHEUS_URL}/rules`, ['EquipOpsTargetDown', 'EquipOpsBackendHigh5xxRate', 'EquipOpsJudgeInvalid', 'EquipOpsAgentIndexNotReady'])
      await gotoAndExpect(page, `${PROMETHEUS_URL}/alerts`, [/Alerts/i, 'EquipOpsTargetDown'])
      await gotoAndExpect(page, `${PROMETHEUS_URL}/service-discovery`, [/Service Discovery/i, 'equipops-backend', 'equipops-agent'])
      await gotoAndExpect(page, `${PROMETHEUS_URL}/status`, [/Runtime Information/i, 'Prometheus'])
      await gotoAndExpect(page, `${PROMETHEUS_URL}/tsdb-status`, [/TSDB Status/i, 'Head Stats'])
      await gotoAndExpect(page, `${PROMETHEUS_URL}/flags`, [/Command-Line Flags/i])
      await gotoAndExpect(page, `${PROMETHEUS_URL}/config`, [/Configuration/i, 'equipops-backend', 'alertmanager:9093'])
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  })
})

test.describe('Alertmanager Web UI', () => {
  test.skip(!ALERTMANAGER_URL, '需通过 ALERTMANAGER_E2E_URL 指向可访问的 Alertmanager UI')

  test('Alerts/Silences/Status/Settings/New Silence 页面可访问，配置为 record-only 且无页面异常', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } })
    const page = await context.newPage()
    // Alertmanager 内置 UI 的缓存库会输出一条上游 console.error（不影响功能），仅忽略这一已知噪声
    const health: PageIssues = watchPageHealth(page, {
      ignoreConsole: [/LRU_CACHE_UNBOUNDED/, /TTL caching without ttl\.set\(/],
    })
    try {
      await gotoAndExpect(page, `${ALERTMANAGER_URL}/#/alerts`, [/Alertmanager/i, /Alerts/i, 'No alert groups found'])
      await gotoAndExpect(page, `${ALERTMANAGER_URL}/#/silences`, [/Silences/i])
      await gotoAndExpect(page, `${ALERTMANAGER_URL}/#/status`, [/Status/i, 'record-only'])
      await gotoAndExpect(page, `${ALERTMANAGER_URL}/#/settings`, [/Settings/i])
      await gotoAndExpect(page, `${ALERTMANAGER_URL}/#/silences/new`, [/New Silence/i])
      // 告警列表过滤区可用
      await page.goto(`${ALERTMANAGER_URL}/#/alerts`, { waitUntil: 'domcontentloaded' })
      await page.waitForTimeout(600)
      await expect(page.locator('input[type="text"], input:not([type])').first()).toBeVisible()
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  })
})

test.describe('Grafana Web UI', () => {
  test.skip(!GRAFANA_URL || !GRAFANA_PASSWORD, '需通过 GRAFANA_E2E_URL 与 GRAFANA_ADMIN_PASSWORD 启用')

  async function loginGrafana(page: Page): Promise<void> {
    await page.goto(`${GRAFANA_URL}/login`, { waitUntil: 'domcontentloaded' })
    await page.locator('input[name="user"]').fill('admin')
    await page.locator('input[name="password"]').fill(GRAFANA_PASSWORD)
    await page.locator('button[type="submit"]').click()
    await page.waitForURL((url) => !url.pathname.startsWith('/login'), { timeout: 30000 })
  }

  test('首页、看板目录、Explore、Alerting、Connections/数据源与 Administration/Profile 页面可访问', async ({ browser }) => {
    const context = await browser.newContext({ viewport: { width: 1440, height: 900 } })
    const page = await context.newPage()
    const health = watchPageHealth(page, {
      // Grafana 内置前端会探测未启用的 Grafana OnCall 插件设置，404 属于上游行为
      ignoreResponse: [/^404 \/api\/plugins\/grafana-oncall-app\/settings$/],
    })
    try {
      await loginGrafana(page)
      const navChecks: Array<[string, Array<string | RegExp>]> = [
        ['/', [/Home|Welcome/i]],
        ['/dashboards', [/Dashboards/i, /EquipOps/i]],
        ['/explore', [/Explore/i, /Queries/i, /Select metric/i]],
        ['/alerting', [/Alerting/i]],
        ['/alerting/list', [/Alert rules|Alerting/i]],
        ['/alerting/contact-points', [/Contact points/i]],
        ['/alerting/notifications', [/Notification policies/i]],
        ['/alerting/silences', [/Silences/i]],
        ['/alerting/groups', [/Alert groups|Alerting/i]],
        ['/connections', [/Connections|Data sources/i]],
        ['/connections/datasources', [/Data sources/i, 'http://prometheus:9090', 'http://alertmanager:9093']],
        ['/admin', [/Administration|Organizations|Users/i]],
        ['/admin/users', [/Users/i]],
        ['/profile', [/Profile/i]],
      ]
      for (const [path, patterns] of navChecks) {
        await gotoAndExpect(page, `${GRAFANA_URL}${path}`, patterns, 900)
      }

      // 看板目录：进入 EquipOps 文件夹并打开两个项目看板
      await page.goto(`${GRAFANA_URL}/dashboards`, { waitUntil: 'domcontentloaded' })
      await page.waitForTimeout(800)
      const folder = page.getByRole('link', { name: /EquipOps/i }).first()
      await expect(folder).toBeVisible()
      await folder.click()
      await page.waitForLoadState('domcontentloaded')
      await page.waitForTimeout(800)
      await expect(page.locator('body')).toContainText('EquipOps Overview')
      await expect(page.locator('body')).toContainText('EquipOps AI Diagnostics')
      await page.getByRole('link', { name: /EquipOps Overview/i }).first().click()
      await page.waitForURL((url) => url.pathname.includes('/d/equipops-overview'))
      await expect(page.locator('.react-grid-item').first()).toBeVisible({ timeout: 15000 })

      // 数据源配置页：从列表点击进入并确认连接配置渲染
      await page.goto(`${GRAFANA_URL}/connections/datasources`, { waitUntil: 'domcontentloaded' })
      await page.waitForTimeout(800)
      await page.locator('a[href="/connections/datasources/edit/equipops-prometheus"]').click()
      await page.waitForURL('**/connections/datasources/edit/equipops-prometheus')
      await page.waitForTimeout(1000)
      await expect(page.locator('body')).toContainText('Provisioned data source')
      await expect(page.locator('body')).toContainText(/Prometheus server URL/i)
      await expect.poll(async () => page.locator('input').evaluateAll((inputs) => inputs.map((input) => (input as HTMLInputElement).value)))
        .toContain('http://prometheus:9090')
      await page.goto(`${GRAFANA_URL}/connections/datasources`, { waitUntil: 'domcontentloaded' })
      await page.waitForTimeout(800)
      await page.locator('a[href="/connections/datasources/edit/equipops-alertmanager"]').click()
      await page.waitForURL('**/connections/datasources/edit/equipops-alertmanager')
      await page.waitForTimeout(1000)
      await expect(page.locator('body')).toContainText(/Alertmanager/i)
      await expect(page.locator('body')).toContainText('Provisioned data source')
      await expect.poll(async () => page.locator('input').evaluateAll((inputs) => inputs.map((input) => (input as HTMLInputElement).value)))
        .toContain('http://alertmanager:9093')
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  })
})