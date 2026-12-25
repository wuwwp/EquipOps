import { test, expect } from '@playwright/test'
import {
  DEMO_PASSWORD,
  expectNoPageIssues,
  login,
  newDesktopContext,
  newMobileContext,
  requireDemoPassword,
  watchPageHealth,
} from './helpers'

test.beforeAll(() => {
  requireDemoPassword()
})

test('登录页：校验、演示账号填充、错误凭证、未登录重定向与登录后回跳、退出', async ({ browser }) => {
  const context = await browser.newContext({ viewport: { width: 1280, height: 900 } })
  const page = await context.newPage()
  try {
    // 未登录访问受保护路由 → 带 redirect 参数回登录页
    await page.goto('/m/work-orders?status=pending_dispatch')
    await expect(page).toHaveURL(/\/login\?redirect=/)
    expect(new URL(page.url()).searchParams.get('redirect')).toBe('/m/work-orders?status=pending_dispatch')
    await expect(page.locator('.login-card')).toBeVisible()
    await expect(page.getByRole('button', { name: '进入工作台', exact: true })).toBeVisible()
    await expect(page.locator('.demo-account')).toHaveCount(4)
    await expect(page.locator('.demo-account').filter({ hasText: 'operator1' })).toContainText('操作工')

    // 前端校验：用户名格式、密码长度
    await page.getByRole('button', { name: '进入工作台', exact: true }).click()
    await expect(page.locator('.login-error[role="alert"]')).toContainText('用户名需为 3–32 位小写字母、数字或下划线')
    await page.locator('#login-username').fill('no_such_user')
    await page.locator('#login-password').fill('short')
    await page.getByRole('button', { name: '进入工作台', exact: true }).click()
    await expect(page.locator('.login-error[role="alert"]')).toContainText('密码至少 8 位')

    // 演示账号按钮只填用户名、不填密码
    await page.locator('.demo-account').filter({ hasText: 'operator1' }).click()
    await expect(page.locator('#login-username')).toHaveValue('operator1')
    await expect(page.locator('#login-password')).toHaveValue('')

    // 不存在的账号走真实后端错误（不对真实账号输错密码，避免触发登录限流）
    await page.locator('#login-username').fill('no_such_user')
    await page.locator('#login-password').fill(DEMO_PASSWORD)
    await page.getByRole('button', { name: '进入工作台', exact: true }).click()
    await expect(page.locator('.login-error[role="alert"]')).not.toBeEmpty()

    // 重新登录并回到原目标路由（含 query）
    await page.locator('#login-username').fill('operator1')
    await page.locator('#login-password').fill(DEMO_PASSWORD)
    await page.getByRole('button', { name: '进入工作台', exact: true }).click()
    await page.waitForURL((url) => url.pathname === '/m/work-orders' && url.searchParams.get('status') === 'pending_dispatch')
    await expect(page.locator('.mobile-shell')).toBeVisible()
    await expect(page.locator('.mobile-topbar')).toContainText('演示操作工')

    // 已登录访问 /login 会跳回角色首页
    await page.goto('/login')
    await page.waitForURL((url) => url.pathname === '/m/home')
    await expect(page.locator('.home-hero')).toBeVisible()

    // 退出后回到登录页，再访问受保护页继续被拦截
    await page.locator('.mobile-topbar-link').click()
    await page.waitForURL((url) => url.pathname === '/login')
    await page.goto('/m/home')
    await page.waitForURL(/\/login\?redirect=/)
  } finally {
    await context.close()
  }
})

test('角色首页与导航：操作工/维修工移动端、主管/备件员桌面端', async ({ browser }) => {
  const cases: Array<{ username: string; home: string; viewport: 'mobile' | 'desktop' }> = [
    { username: 'operator1', home: '/m/home', viewport: 'mobile' },
    { username: 'technician1', home: '/m/home', viewport: 'mobile' },
    { username: 'supervisor1', home: '/dashboard', viewport: 'desktop' },
    { username: 'storekeeper1', home: '/spare-parts', viewport: 'desktop' },
  ]
  for (const item of cases) {
    const context = item.viewport === 'mobile' ? await newMobileContext(browser) : await newDesktopContext(browser)
    const page = await context.newPage()
    try {
      await login(page, item.username, item.home)
      if (item.viewport === 'mobile') {
        await expect(page.locator('.mobile-shell')).toBeVisible()
        await expect(page.locator('.mobile-tabbar')).toBeVisible()
        if (item.username === 'operator1') {
          await expect(page.locator('.mobile-tabbar')).toContainText('现场首页')
          await expect(page.locator('.mobile-tabbar')).toContainText('设备报修')
          await expect(page.locator('.mobile-tabbar')).toContainText('我的工单')
          await expect(page.locator('.home-hero')).toContainText('今天要报修什么')
        } else {
          await expect(page.locator('.mobile-tabbar')).toContainText('维修台')
          await expect(page.locator('.mobile-tabbar')).toContainText('我的工单')
          await expect(page.locator('.home-hero')).toContainText('准备处理哪张工单')
          await expect(page.locator('.tech-banner')).toBeVisible()
        }
      } else {
        await expect(page.locator('.desktop-shell')).toBeVisible()
        const nav = page.locator('nav[aria-label="主导航"]')
        await expect(nav).toBeVisible()
        if (item.username === 'supervisor1') {
          for (const label of ['监控大屏', '设备台账', '工单管理', '备件管理', '运维分析', '审计日志']) {
            await expect(nav).toContainText(label)
          }
          await expect(nav.locator('a.nav-item')).toHaveCount(6)
          await expect(page.locator('.desktop-topbar')).toContainText('演示维修主管')
        } else {
          for (const label of ['监控大屏', '设备台账', '工单管理', '备件管理']) {
            await expect(nav).toContainText(label)
          }
          await expect(nav.locator('a.nav-item')).toHaveCount(4)
          await expect(nav).not.toContainText('运维分析')
          await expect(nav).not.toContainText('审计日志')
          await expect(page.locator('.desktop-topbar')).toContainText('演示备件员')
        }
        // 桌面布局主导航逐项点击可到达
        const expectedTitles: Array<[string, string]> = [['工单管理', '工单管理'], ['设备台账', '设备台账']]
        if (item.username === 'supervisor1') {
          expectedTitles.push(['运维分析', '运维分析'], ['审计日志', '审计日志'], ['监控大屏', '工厂设备监控大屏'], ['备件管理', '备件管理'])
        } else {
          expectedTitles.push(['备件管理', '备件管理'], ['监控大屏', '工厂设备监控大屏'])
        }
        for (const [navLabel, title] of expectedTitles) {
          await nav.locator('a.nav-item').filter({ hasText: navLabel }).click()
          await page.waitForURL((url) => url.pathname !== '/login')
          await expect(page.locator('h1.page-title').first()).toContainText(title)
        }
        // 桌面退出
        await page.locator('.desktop-topbar').getByRole('button', { name: '退出', exact: true }).click()
        await page.waitForURL((url) => url.pathname === '/login')
      }
    } finally {
      await context.close()
    }
  }
})

test('角色权限守卫：越权访问进入 403 页并可一键返回所属工作区', async ({ browser }) => {
  const deniedCases: Array<{ username: string; home: string; viewport: 'mobile' | 'desktop'; path: string; clickBack?: boolean }> = [
    { username: 'operator1', home: '/m/home', viewport: 'mobile', path: '/analytics', clickBack: true },
    { username: 'technician1', home: '/m/home', viewport: 'mobile', path: '/spare-parts' },
    { username: 'storekeeper1', home: '/spare-parts', viewport: 'desktop', path: '/audit-logs', clickBack: true },
    { username: 'supervisor1', home: '/dashboard', viewport: 'desktop', path: '/m/home', clickBack: true },
  ]
  for (const item of deniedCases) {
    const context = item.viewport === 'mobile' ? await newMobileContext(browser) : await newDesktopContext(browser)
    const page = await context.newPage()
    try {
      await login(page, item.username, item.home)
      await page.goto(item.path)
      await page.waitForURL((url) => url.pathname === '/forbidden')
      await expect(page.locator('.result-code')).toHaveText('403')
      await expect(page.getByRole('heading', { name: '当前账号无权访问这个页面' })).toBeVisible()
      if (item.clickBack) {
        await page.getByRole('button', { name: '返回我的工作区', exact: true }).click()
        await page.waitForURL((url) => url.pathname === item.home)
        await expect(page).not.toHaveURL(/\/forbidden/)
      }
    } finally {
      await context.close()
    }
  }
})

test('404 页面：未登录与已登录返回目标正确', async ({ browser }) => {
  {
    const context = await browser.newContext({ viewport: { width: 1280, height: 900 } })
    const page = await context.newPage()
    try {
      await page.goto('/this-route-does-not-exist-e2e')
      await expect(page.locator('.result-code')).toHaveText('404')
      await expect(page.getByRole('heading', { name: '页面走失了' })).toBeVisible()
      await page.getByRole('button', { name: '返回工作区', exact: true }).click()
      await page.waitForURL((url) => url.pathname === '/login')
    } finally {
      await context.close()
    }
  }
  {
    const context = await newDesktopContext(browser)
    const page = await context.newPage()
    try {
      await login(page, 'supervisor1', '/dashboard')
      await page.goto('/unknown-desktop-e2e')
      const health = watchPageHealth(page)
      await expect(page.locator('.result-code')).toHaveText('404')
      await page.getByRole('button', { name: '返回工作区', exact: true }).click()
      await page.waitForURL((url) => url.pathname === '/dashboard')
      await expect(page.locator('.desktop-shell')).toBeVisible()
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  }
})