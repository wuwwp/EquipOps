import { test, expect } from '@playwright/test'

const GRAFANA_URL = (process.env.GRAFANA_E2E_URL || '').replace(/\/$/, '')
const GRAFANA_PASSWORD = process.env.GRAFANA_ADMIN_PASSWORD || ''

test.describe('可观测性 UI（Grafana）', () => {
  test.skip(!GRAFANA_URL || !GRAFANA_PASSWORD, '未配置 GRAFANA_E2E_URL / GRAFANA_ADMIN_PASSWORD，跳过真实 Grafana UI 验证')

  const dashboards = [
    {
      uid: 'equipops-overview',
      title: 'EquipOps Overview',
      panelCount: 13,
      titles: ['抓取目标状态', '后端 5xx 比例', 'Agent 诊断失败比例', '裁判校验失败（10m）', 'Agent 就绪状态'],
    },
    {
      uid: 'equipops-ai',
      title: 'EquipOps AI Diagnostics',
      panelCount: 11,
      titles: ['诊断成功比例', '诊断失败比例', '模型降级比例', '裁判拦截次数（1h）', '充分性裁判结果分布'],
    },
  ]

  test('登录后两个看板完整渲染且无前端或请求错误', async ({ page }) => {
    const consoleErrors: string[] = []
    const pageErrors: string[] = []
    const failedResponses: string[] = []
    page.on('console', (msg) => { if (msg.type() === 'error') consoleErrors.push(msg.text()) })
    page.on('pageerror', (err) => pageErrors.push(String(err)))
    page.on('response', (res) => { if (res.status() >= 400) failedResponses.push(`${res.status()} ${res.url()}`) })

    await page.goto(`${GRAFANA_URL}/login`, { waitUntil: 'domcontentloaded' })
    await page.locator('input[name="user"]').fill('admin')
    await page.locator('input[name="password"]').fill(GRAFANA_PASSWORD)
    await page.locator('button[type="submit"]').click()
    await expect(page).not.toHaveURL(/\/login(?:\?|$)/, { timeout: 30_000 })

    for (const dashboard of dashboards) {
      await page.goto(`${GRAFANA_URL}/d/${dashboard.uid}?orgId=1&from=now-1h&to=now`, { waitUntil: 'domcontentloaded' })
      await expect(page).toHaveTitle(new RegExp(dashboard.title), { timeout: 30_000 })
      await expect(page.locator('.react-grid-item')).toHaveCount(dashboard.panelCount, { timeout: 30_000 })
      await expect(page.locator('body')).toContainText(dashboard.titles[0], { timeout: 30_000 })

      await page.mouse.move(900, 500)
      for (let i = 0; i < 6; i += 1) {
        await page.mouse.wheel(0, 900)
        await page.waitForTimeout(250)
      }

      const bodyText = await page.locator('body').innerText()
      for (const title of dashboard.titles) {
        expect(bodyText).toContain(title)
      }
      await expect(page.locator('[data-testid="data-testid Panel status error"], .panel-info-corner--error')).toHaveCount(0)
      expect(bodyText).not.toMatch(/Panel plugin not found|Datasource .* not found/i)

      if (dashboard.uid === 'equipops-ai') {
        const successPanel = page.locator('.react-grid-item').filter({ hasText: '诊断成功比例' }).first()
        await expect(successPanel).toContainText(/无请求|100%/)
      }
    }

    expect(consoleErrors).toEqual([])
    expect(pageErrors).toEqual([])
    expect(failedResponses).toEqual([])
  })
})