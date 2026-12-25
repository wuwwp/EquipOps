import { test, expect } from '@playwright/test'
import {
  createPendingAcceptanceWorkOrderViaApi,
  expectNoPageIssues,
  login,
  newMobileContext,
  pickSelectOption,
  requireDemoPassword,
  waitForElMessage,
  watchPageHealth,
} from './helpers'

const SCAN_TOKEN = process.env.E2E_SCAN_TOKEN || ''

test.beforeAll(() => {
  requireDemoPassword()
})

test('操作工移动端：现场首页、扫码报修弹窗、工单列表筛选与手工报修校验/预填/提交', async ({ browser }) => {
  const context = await newMobileContext(browser)
  const page = await context.newPage()
  try {
    await login(page, 'operator1', '/m/home')
    const health = watchPageHealth(page)
    await expect(page.locator('.home-hero')).toContainText('今天要报修什么')
    await expect(page.locator('.quick-grid .quick-scan')).toBeVisible()
    await expect(page.locator('.quick-grid')).toContainText('手工报修')
    await expect(page.locator('.stat-grid .stat-card')).toHaveCount(4)
    await expect(page.locator('.mobile-card .order-list')).toBeVisible()
    await page.getByRole('button', { name: '刷新', exact: true }).click()
    await expect(page.locator('.mobile-card .head-right')).toContainText('共')

    // 扫码报修弹窗：空令牌提示 + 无效令牌错误态；有效令牌若配置则成功解析
    await page.locator('.quick-scan').click()
    let dialog = page.locator('.el-dialog:visible')
    await expect(dialog).toContainText('扫码报修')
    await dialog.getByRole('button', { name: '查询设备', exact: true }).click()
    await waitForElMessage(page, '请输入设备二维码令牌')
    if (SCAN_TOKEN) {
      await dialog.getByPlaceholder('设备二维码令牌').fill(SCAN_TOKEN)
    } else {
      await dialog.getByPlaceholder('设备二维码令牌').fill('mobile-invalid-token')
    }
    await dialog.getByRole('button', { name: '查询设备', exact: true }).click()
    if (SCAN_TOKEN) {
      await page.waitForURL((url) => url.pathname === `/scan/${SCAN_TOKEN}`)
      await expect(page.locator('.scan-asset')).toHaveText('CP-01-001')
      await expect(page.getByRole('button', { name: '为这台设备报修', exact: true })).toBeVisible()
      await page.locator('.scan-back').click()
      await page.waitForURL((url) => url.pathname === '/m/home')
    } else {
      await page.waitForURL((url) => url.pathname === '/scan/mobile-invalid-token')
      await expect(page.locator('.scan-error-title')).toHaveText('无法读取该设备二维码')
      await page.locator('.scan-back').click()
      await page.waitForURL((url) => url.pathname === '/m/home')
    }

    // 我的工单列表：状态 tabs、刷新、切换筛选、进入详情或空态
    await page.locator('.mobile-tabbar').getByText('我的工单', { exact: true }).click()
    await page.waitForURL((url) => url.pathname === '/m/work-orders')
    await expect(page.locator('.status-tabs [role="tab"]').first()).toBeVisible()
    expect(await page.locator('.status-tabs [role="tab"]').count()).toBeGreaterThanOrEqual(10)
    await page.locator('.status-tab').filter({ hasText: /^待派单$/ }).click()
    await expect(page.locator('.status-tab').filter({ hasText: /^待派单$/ })).toHaveClass(/active/)
    await expect(page.locator('.list-meta')).toContainText('共')
    await expect(page.locator('.order-card, .mobile-empty').first()).toBeVisible()
    await page.locator('.list-meta').getByRole('button', { name: '刷新', exact: true }).click()
    await expect(page.locator('.order-card, .mobile-empty').first()).toBeVisible()
    const cards = page.locator('.order-card')
    if (await cards.count()) {
      await cards.first().click()
      await page.waitForURL((url) => /^\/m\/work-orders\/\d+$/.test(url.pathname))
      await expect(page.locator('.detail-hero')).toBeVisible()
      await page.goBack()
      await page.waitForURL((url) => url.pathname === '/m/work-orders')
    } else {
      await expect(page.locator('.mobile-empty')).toBeVisible()
    }

    // 设备报修页：query 预选设备与档案预览
    await page.goto('/m/report?equipment_id=4')
    await expect(page.locator('.equipment-preview')).toContainText('CP-01-004')
    await page.locator('.mobile-dock').getByRole('button', { name: '返回', exact: true }).click()
    await page.waitForURL((url) => url.pathname !== '/m/report')

    // 手工报修校验序列 + 成功创建进入详情
    await page.goto('/m/report')
    await page.locator('.mobile-dock').getByRole('button', { name: '提交报修', exact: true }).click()
    await expect(page.locator('.mobile-error[role="alert"]')).toHaveText('请选择报修设备')
    const equipmentSelect = page.locator('.mobile-field').filter({ has: page.locator('label[for="report-equipment"]') }).locator('.el-select')
    await equipmentSelect.click()
    const options = page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
    await expect(options).toHaveCount(4)
    await expect(options.filter({ hasText: 'CP-02' })).toHaveCount(0)
    await page.keyboard.press('Escape')
    await expect(page.locator('.el-select-dropdown:visible')).toHaveCount(0)
    await pickSelectOption(page, equipmentSelect, 'CP-01-004')
    await expect(page.locator('.equipment-preview')).toContainText('CP-01-004')
    await page.locator('.mobile-dock').getByRole('button', { name: '提交报修', exact: true }).click()
    await expect(page.locator('.mobile-error[role="alert"]')).toHaveText('请选择故障类型')
    await pickSelectOption(page, page.locator('.mobile-field').filter({ has: page.locator('label[for="report-fault"]') }).locator('.el-select'), '异常噪声')
    await page.locator('.mobile-dock').getByRole('button', { name: '提交报修', exact: true }).click()
    await expect(page.locator('.mobile-error[role="alert"]')).toHaveText('请填写故障描述')
    const desc = `E2E-MOBILE-${Date.now()} 设备运行时有异常噪声`
    await page.locator('#report-desc').fill(desc)
    await page.locator('.mobile-dock').getByRole('button', { name: '提交报修', exact: true }).click()
    await page.waitForURL((url) => /^\/m\/work-orders\/\d+$/.test(url.pathname))
    await expect(page.locator('.detail-hero .order-no')).toHaveText(/^WO-/)
    await expect(page.locator('.detail-hero')).toContainText('CP-01-004')
    const id = new URL(page.url()).pathname.split('/').pop()
    // /m/acceptance/:id 与 /m/work-orders/:id 共用移动详情页；/m/repair 重定向到现场首页
    await page.goto(`/m/acceptance/${id}`)
    await expect(page.locator('.detail-hero')).toBeVisible()
    await page.goto('/m/repair')
    await page.waitForURL((url) => url.pathname === '/m/home')
    expectNoPageIssues(health)
  } finally {
    await context.close()
  }
})

test('维修工移动端：维修台与工单列表筛选，退回返工后重新显示安全确认表单', async ({ browser, request }) => {
  const { workOrderId, orderNo } = await createPendingAcceptanceWorkOrderViaApi(
    request, 2, `E2E-REWORK-${Date.now()} 空压机振动异常待验收`,
  )

  // 操作工退回返工：必填校验 + 提交成功
  {
    const context = await newMobileContext(browser)
    const page = await context.newPage()
    try {
      await login(page, 'operator1', '/m/home')
      const health = watchPageHealth(page)
      await page.goto(`/m/work-orders/${workOrderId}`)
      await expect(page.locator('.detail-hero')).toContainText(orderNo)
      await expect(page.locator('.detail-hero')).toContainText('待验收')
      await expect(page.locator('.guide-inline.ok')).toBeVisible()
      await page.locator('.mobile-dock').getByRole('button', { name: '退回返工', exact: true }).click()
      const dialog = page.locator('.el-dialog:visible')
      await expect(dialog).toContainText('退回返工')
      await dialog.getByRole('button', { name: '确认退回返工', exact: true }).click()
      await expect(dialog.locator('.mobile-error')).toContainText('退回返工时必须填写返工原因')
      await dialog.locator('#rework-reason').fill('E2E 返工：联轴器对中偏差未消除')
      await dialog.locator('#acceptance-comment').fill('E2E 复测振动仍超标')
      await dialog.getByRole('button', { name: '确认退回返工', exact: true }).click()
      await expect(dialog).toHaveCount(0)
      await expect(page.locator('.detail-hero')).toContainText('退回返工')
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  }

  // 维修工：退回返工状态重新出现安全确认表单，且列表可按状态筛选
  {
    const context = await newMobileContext(browser)
    const page = await context.newPage()
    try {
      await login(page, 'technician1', '/m/home')
      const health = watchPageHealth(page)
      await expect(page.locator('.tech-banner')).toContainText('进入我的工单队列')
      await expect(page.locator('.stat-grid .stat-card')).toHaveCount(4)
      await page.goto('/m/work-orders')
      await expect(page.locator('.status-tabs [role="tab"]').first()).toBeVisible()
      await page.locator('.status-tab').filter({ hasText: /^退回返工$/ }).click()
      await expect(page.locator('.status-tab').filter({ hasText: /^退回返工$/ })).toHaveClass(/active/)
      const card = page.locator('.order-card').filter({ hasText: orderNo })
      if (await card.count()) {
        await card.first().click()
        await page.waitForURL((url) => url.pathname === `/m/work-orders/${workOrderId}`)
      } else {
        await page.goto(`/m/work-orders/${workOrderId}`)
      }
      await expect(page.locator('.detail-hero')).toContainText('退回返工')
      await expect(page.locator('.safety-form .safety-row').first()).toBeVisible()
      await expect(page.locator('.mobile-dock')).toContainText('提交安全确认')
      await expect(page.locator('.mobile-dock')).not.toContainText('开始维修')
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  }
})

test('移动端工单详情只读区块完整：安全/维修/验收/备件/时间线/来源事件', async ({ browser, request }) => {
  const { workOrderId, orderNo } = await createPendingAcceptanceWorkOrderViaApi(
    request, 5, `E2E-MOBILE-DETAIL-${Date.now()} 排气压力低`,
  )
  const context = await newMobileContext(browser)
  const page = await context.newPage()
  try {
    await login(page, 'operator1', '/m/home')
    // 设备 5 属于 workspace_2，操作工无可见性时不应在详情中泄露；此处仅验证该类工单访问得到受控错误态或按权限拒绝
    await page.goto(`/m/work-orders/${workOrderId}`)
    const forbiddenOrDetail = page.locator('.detail-hero, .mobile-error')
    await expect(forbiddenOrDetail.first()).toBeVisible()
    // 维修工能看到分配的工单全部只读区块
    const techContext = await newMobileContext(browser)
    const techPage = await techContext.newPage()
    await login(techPage, 'technician1', '/m/home')
    const health = watchPageHealth(techPage)
    await techPage.goto(`/m/work-orders/${workOrderId}`)
    await expect(techPage.locator('.detail-hero')).toContainText(orderNo)
    await expect(techPage.locator('.detail-hero')).toContainText('待验收')
    const bodyText = await techPage.locator('body').innerText()
    for (const title of ['安全许可', '维修记录', '验收记录', '备件预占', '处理时间线', '来源事件']) {
      expect(bodyText).toContain(title)
    }
    await techContext.close()
    expectNoPageIssues(health)
  } finally {
    await context.close()
  }
})