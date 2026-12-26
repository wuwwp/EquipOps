import { test, expect } from '@playwright/test'
import {
  apiLogin,
  createInProgressWorkOrderViaApi,
  expectNoPageIssues,
  login,
  newDesktopContext,
  newMobileContext,
  pickSelectOption,
  requireDemoPassword,
  triggerAlarmViaApi,
  waitForElMessage,
  watchPageHealth,
} from './helpers'

test.beforeAll(() => {
  requireDemoPassword()
})

test('工单管理（主管）：列表、新建报修校验与创建、五类筛选、复核队列入口', async ({ browser }) => {
  const context = await newDesktopContext(browser)
  const page = await context.newPage()
  try {
    await login(page, 'supervisor1', '/dashboard')
    const health = watchPageHealth(page)
    await page.goto('/work-orders')
    await expect(page.locator('h1.page-title')).toHaveText('工单管理')
    await expect(page.locator('.dedup-panel .panel-title')).toHaveText('疑似重复待复核')
    await expect(page.getByRole('button', { name: '新建报修', exact: true })).toBeVisible()
    expectNoPageIssues(health)

    await page.getByRole('button', { name: '新建报修', exact: true }).click()
    const dialog = page.locator('.el-dialog:visible')
    await expect(dialog).toContainText('新建报修工单')
    await dialog.getByRole('button', { name: '提交报修', exact: true }).click()
    await expect(dialog.locator('.error-banner[role="alert"]')).toHaveText('请选择设备')
    await pickSelectOption(page, dialog.locator('.form-row').filter({ has: page.locator('label').filter({ hasText: /^设备$/ }) }).locator('.el-select'), 'CP-01-003')
    await dialog.getByRole('button', { name: '提交报修', exact: true }).click()
    await expect(dialog.locator('.error-banner[role="alert"]')).toHaveText('请选择故障类型')
    await pickSelectOption(page, dialog.locator('.form-row').filter({ has: page.locator('label').filter({ hasText: /^故障类型$/ }) }).locator('.el-select'), '振动异常')
    await dialog.getByRole('button', { name: '提交报修', exact: true }).click()
    await expect(dialog.locator('.error-banner[role="alert"]')).toHaveText('请填写故障描述')
    const desc = `E2E-DESKTOP-${Date.now()} 设备振动异常，需检查联轴器与地脚螺栓`
    await dialog.getByPlaceholder('描述现场现象、异常声音、报警显示等信息').fill(desc)
    await dialog.getByRole('button', { name: '提交报修', exact: true }).click()
    await page.waitForURL((url) => /^\/work-orders\/\d+$/.test(url.pathname))
    await expect(page.locator('.title-line h1.page-title')).toHaveText(/^WO-/)
    const orderNo = (await page.locator('.title-line h1.page-title').innerText()).trim()
    await expect(page.locator('.title-line')).toContainText('待派单')
    await expect(page.locator('.wo-desc')).toContainText('设备振动异常，需检查联轴器与地脚螺栓')
    // 待派单状态主管操作区可用
    await expect(page.locator('.action-panel .panel-title')).toHaveText('主管操作')
    await expect(page.locator('.action-panel')).toContainText('确认派单')

    await page.goto('/work-orders')
    await expect(page.locator('.eq-table tbody tr').filter({ hasText: orderNo })).toBeVisible()
    await expect(page.locator('.panel-meta').filter({ hasText: /共 \d+ 条工单/ })).toBeVisible()

    await pickSelectOption(page, page.locator('.filter-row .el-select').nth(0), '待派单')
    await expect(page.locator('.eq-table tbody tr').filter({ hasText: orderNo })).toBeVisible()
    await pickSelectOption(page, page.locator('.filter-row .el-select').nth(1), 'CP-01-003')
    await expect(page.locator('.eq-table tbody tr').filter({ hasText: orderNo })).toBeVisible()
    await pickSelectOption(page, page.locator('.filter-row .el-select').nth(2), '振动异常')
    await expect(page.locator('.eq-table tbody tr').filter({ hasText: orderNo })).toBeVisible()
    await pickSelectOption(page, page.locator('.filter-row .el-select').nth(3), '演示维修工')
    await expect(page.locator('.eq-table tbody tr').filter({ hasText: orderNo })).toHaveCount(0)
    await page.getByRole('button', { name: '清空筛选', exact: true }).click()
    await expect(page.locator('.eq-table tbody tr').filter({ hasText: orderNo })).toBeVisible()
    await pickSelectOption(page, page.locator('.filter-row .el-select').nth(4), 'B 级')
    await expect(page.locator('.eq-table tbody tr').filter({ hasText: orderNo })).toBeVisible()

    await page.getByRole('button', { name: '清空筛选', exact: true }).click()
    await expect(page.locator('.eq-table tbody tr').filter({ hasText: orderNo })).toBeVisible()
    expectNoPageIssues(health)
  } finally {
    await context.close()
  }
})

test('工单管理（备件员视图）：隐藏新建报修、复核队列与优先级/维修工列', async ({ browser }) => {
  const context = await newDesktopContext(browser)
  const page = await context.newPage()
  try {
    await login(page, 'storekeeper1', '/spare-parts')
    const health = watchPageHealth(page)
    await page.goto('/work-orders')
    await expect(page.locator('h1.page-title')).toHaveText('工单管理')
    await expect(page.getByRole('button', { name: '新建报修', exact: true })).toHaveCount(0)
    await expect(page.locator('.dedup-panel')).toHaveCount(0)
    const headers = page.locator('.eq-table thead th')
    await expect(headers).toHaveCount(5)
    const headerText = (await headers.allTextContents()).join('|')
    expect(headerText).not.toContain('优先级')
    expect(headerText).not.toContain('维修工')
    // 若存在备件关联工单，可点击“查看”进入详情；空列表时也验证空态文案
    const rows = page.locator('.eq-table tbody tr')
    const firstText = await rows.first().innerText()
    if (firstText.includes('没有符合条件的工单')) {
      await expect(rows.first()).toContainText('没有符合条件的工单')
    } else {
      await rows.first().getByRole('button', { name: '查看', exact: true }).click()
      await page.waitForURL((url) => /^\/work-orders\/\d+$/.test(url.pathname))
      await expect(page.locator('.detail, .page')).toBeVisible()
    }
    expectNoPageIssues(health)
  } finally {
    await context.close()
  }
})

test('备件管理：库存筛选、补货入库校验与成功、流水弹窗、待退库与主管只读视图', async ({ browser }) => {
  {
    const context = await newDesktopContext(browser)
    const page = await context.newPage()
    try {
      await login(page, 'storekeeper1', '/spare-parts')
      const health = watchPageHealth(page)
      await expect(page.locator('h1.page-title')).toHaveText('备件管理')
      await expect(page.locator('.sp-stats .sp-stat')).toHaveCount(3)
      await expect(page.locator('.sp-stats')).toContainText('备件种类')
      await expect(page.locator('.sp-hint')).toContainText('前往工单管理')
      await expect(page.getByRole('heading', { name: '库存台账' })).toBeVisible()
      await expect(page.getByRole('heading', { name: '待退库任务' })).toBeVisible()

      const keyword = page.getByPlaceholder('搜索备件编码 / 名称 / 规格 / 仓库')
      const inventoryTable = page.locator('.panel').filter({ hasText: '库存台账' }).locator('.el-table__body-wrapper')
      await keyword.fill('SP-FILTER-001')
      await expect(inventoryTable.locator('tbody tr')).toHaveCount(1)
      await expect(inventoryTable.locator('tbody tr')).toContainText('SP-FILTER-001')
      await keyword.fill('')
      const lowStockCount = Number(
        await page.locator('.sp-stats .sp-stat').filter({ hasText: '低于安全库存' }).locator('strong').innerText(),
      )
      await page.getByText('仅看低于安全库存', { exact: true }).click()
      if (lowStockCount > 0) {
        await expect(inventoryTable.locator('tbody tr').first()).toContainText('低库存')
      } else {
        await expect(inventoryTable).toContainText('暂无匹配的备件')
      }
      await page.getByText('仅看低于安全库存', { exact: true }).click()

      await keyword.fill('SP-FILTER-001')
      const partRow = inventoryTable.locator('tbody tr').filter({ hasText: 'SP-FILTER-001' })
      await partRow.getByRole('button', { name: '补货', exact: true }).click()
      const receiveDialog = page.locator('.el-dialog:visible')
      await expect(receiveDialog).toContainText('补货入库')
      await receiveDialog.getByRole('button', { name: '确认入库', exact: true }).click()
      await expect(receiveDialog.locator('.dialog-error')).toHaveText('入库数量必须为大于 0 的数字（最多两位小数）')
      await receiveDialog.getByPlaceholder('大于 0，最多两位小数').fill('0')
      await receiveDialog.getByRole('button', { name: '确认入库', exact: true }).click()
      await expect(receiveDialog.locator('.dialog-error')).toHaveText('入库数量必须为大于 0 的数字（最多两位小数）')
      const note = `E2E 补货 ${Date.now()}`
      await receiveDialog.getByPlaceholder('大于 0，最多两位小数').fill('2')
      await receiveDialog.getByPlaceholder('例如采购入库单号或说明').fill(note)
      await receiveDialog.getByRole('button', { name: '确认入库', exact: true }).click()
      await expect(receiveDialog).toHaveCount(0)
      await waitForElMessage(page, /补货/)

      await keyword.fill('SP-FILTER-001')
      const updatedRow = inventoryTable.locator('tbody tr').filter({ hasText: 'SP-FILTER-001' })
      await updatedRow.getByRole('button', { name: '流水', exact: true }).click()
      const movementDialog = page.locator('.el-dialog:visible')
      await expect(movementDialog).toContainText('库存流水 ·')
      await expect(movementDialog).toContainText(note)
      await movementDialog.locator('.el-dialog__headerbtn').click()
      await expect(movementDialog).toHaveCount(0)
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  }
  {
    const context = await newDesktopContext(browser)
    const page = await context.newPage()
    try {
      await login(page, 'supervisor1', '/dashboard')
      const health = watchPageHealth(page)
      await page.goto('/spare-parts')
      await expect(page.locator('h1.page-title')).toHaveText('备件管理')
      await expect(page.getByRole('button', { name: '补货', exact: true })).toHaveCount(0)
      await expect(page.getByRole('button', { name: '流水', exact: true }).first()).toBeVisible()
      await expect(page.getByRole('heading', { name: '待退库任务' })).toBeVisible()
      await expect(page.locator('.sp-stats .sp-stat')).toHaveCount(3)
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  }
})

test('运维分析与审计日志：图表、待接入指标、日志过滤校验、详情快照与空态', async ({ browser }) => {
  const context = await newDesktopContext(browser)
  const page = await context.newPage()
  try {
    await login(page, 'supervisor1', '/dashboard')
    const health = watchPageHealth(page)
    await page.goto('/analytics')
    await expect(page.locator('h1.page-title')).toHaveText('运维分析')
    await expect(page.locator('.summary-strip .summary-card')).toHaveCount(6)
    await expect(page.locator('.summary-strip .summary-card').nth(4)).toContainText('响应超时率')
    await expect(page.locator('.summary-strip .summary-card').nth(5)).toContainText('首次提交验收超时率')
    await expect(page.locator('.analytics-grid > section.panel')).toHaveCount(4)
    await expect(page.locator('.analytics-grid canvas')).toHaveCount(3)
    await expect(page.locator('section.panel').filter({ hasText: 'SLA 超时率' })).toContainText('创建时间区间 [from, to)')
    await expect(page.locator('.spare-summary .spare-stat')).toHaveCount(3)
    await expect(page.locator('.pending-grid .pending-item')).toHaveCount(4)
    await expect(page.locator('.pending-grid .pending-item').first()).toContainText('待接入')
    const updatedBefore = await page.locator('.loaded-at').innerText()
    await page.waitForTimeout(1100)
    await page.getByRole('button', { name: '刷新数据', exact: true }).click()
    await expect(page.locator('.loaded-at')).not.toHaveText(updatedBefore)
    await expect(page.locator('.summary-strip .summary-card strong').first()).not.toHaveText('—')
    expectNoPageIssues(health)

    await page.goto('/audit-logs')
    await expect(page.locator('h1.page-title')).toHaveText('审计日志')
    await expect(page.locator('.eq-table tbody tr').first()).toBeVisible()
    await page.getByPlaceholder('对象类型，如 work_order').fill('work_order')
    await page.getByRole('button', { name: '查询', exact: true }).click()
    await expect(page.locator('.eq-table tbody tr').first()).toContainText('work_order')
    await page.getByPlaceholder('对象 ID').fill('abc')
    await page.getByRole('button', { name: '查询', exact: true }).click()
    await expect(page.locator('.error-banner[role="alert"]')).toContainText('对象 ID 必须为正整数')
    await page.getByRole('button', { name: '清空', exact: true }).click()
    await expect(page.locator('.error-banner')).toHaveCount(0)
    await expect(page.locator('.eq-table tbody tr').first()).toBeVisible()

    await page.locator('.eq-table tbody tr').first().getByRole('button', { name: '查看', exact: true }).click()
    const detailDialog = page.locator('.el-dialog:visible')
    await expect(detailDialog).toContainText('审计记录详情')
    await expect(detailDialog.locator('.audit-meta > div')).toHaveCount(6)
    await expect(detailDialog.locator('.snapshot')).toHaveCount(2)
    await detailDialog.locator('.el-dialog__headerbtn').click()
    await expect(detailDialog).toHaveCount(0)

    await page.getByPlaceholder('对象类型，如 work_order').fill('no_such_object_e2e')
    await page.getByRole('button', { name: '查询', exact: true }).click()
    await expect(page.locator('.eq-table tbody tr').first()).toContainText('没有符合条件的审计日志')
    expectNoPageIssues(health)
  } finally {
    await context.close()
  }
})

test('工单详情（维修中）：主管只读面板、维修工 AI 诊断卡真实调用与结果展示', async ({ browser, request }) => {
  const { workOrderId } = await createInProgressWorkOrderViaApi(
    request, 1, `E2E-AI-${Date.now()} 排气温度高，油滤刚更换，现场油位偏低`,
  )

  // 维修工移动端：工单详情 + AI 辅助诊断真实调用
  {
    const context = await newMobileContext(browser)
    const page = await context.newPage()
    try {
      await login(page, 'technician1', '/m/home')
      await page.goto(`/m/work-orders/${workOrderId}`)
      await expect(page.locator('.detail-hero')).toContainText('维修中')
      await expect(page.locator('.mobile-dock')).toContainText('暂停等备件')
      const card = page.locator('.agent-card')
      await expect(card).toBeVisible()
      await expect(card.locator('.agent-title')).toHaveText('AI 辅助诊断')
      await page.locator('#agent-query').fill('E2E 补充：排气温度高，刚更换油滤')
      await expect(card.locator('.agent-count')).toHaveText(/\/ 500/)
      await card.getByRole('button', { name: '发起 AI 诊断', exact: true }).click()
      await expect(card.locator('.agent-banner .agent-chip').first()).toContainText('依据：', { timeout: 60000 })
      await expect(card.locator('.agent-status-row')).toContainText('运行状态：succeeded', { timeout: 60000 })
      await expect(card.locator('.agent-error')).toHaveCount(0)
      await expect(card).toContainText('本次诊断上下文')
      await expect(card).toContainText('手册原文（本地检索）')
      await expect(card).toContainText('AI 建议（仅基于可外发语料的参考建议）')
      await expect(card).toContainText('运行 #')
      // 清空结果可恢复初始按钮
      await card.getByRole('button', { name: '清空本次结果', exact: true }).click()
      await expect(card.getByRole('button', { name: '发起 AI 诊断', exact: true })).toBeVisible()
    } finally {
      await context.close()
    }
  }

  // 主管桌面端：操作区与所有只读历史面板、查看设备跳转
  {
    const context = await newDesktopContext(browser)
    const page = await context.newPage()
    try {
      await login(page, 'supervisor1', '/dashboard')
      const health = watchPageHealth(page)
      await page.goto(`/work-orders/${workOrderId}`)
      await expect(page.locator('.title-line h1.page-title')).toHaveText(/^WO-/)
      await expect(page.locator('.title-line')).toContainText('维修中')
      await expect(page.locator('.action-panel')).toHaveCount(0)
      for (const title of ['安全许可', '维修记录', '验收记录', '备件预占', '处理时间线', '来源事件']) {
        await expect(page.locator('.panel-title').filter({ hasText: title }).first()).toBeVisible()
      }
      await expect(page.locator('.agent-card')).toHaveCount(0)
      await expect(page.locator('.wo-hero')).toContainText('CP-01-001')
      await page.getByRole('button', { name: '查看设备', exact: true }).click()
      await page.waitForURL((url) => url.pathname === '/equipment/1')
      await page.goBack()
      await page.waitForURL((url) => url.pathname === `/work-orders/${workOrderId}`)
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  }
})

test('监控大屏：主管与备件员视图、WebSocket 实时连接、指标卡/遥测/车间分布/侧栏面板', async ({ browser, request }) => {
  // 预置一组内容冲突的设备告警（进入疑似重复待复核队列），验证主管大屏“来源事件”列表渲染（备件员不展示）
  const supervisorApi = await apiLogin(request, 'supervisor1')
  const dashTag = `E2E-DASH-${Date.now()}`
  await triggerAlarmViaApi(request, supervisorApi, 9, {
    fault_type_code: 'overheat',
    raw_fault_text: `${dashTag} 首次告警`,
  })
  const dashConflict = await triggerAlarmViaApi(request, supervisorApi, 9, {
    fault_type_code: 'overheat',
    raw_fault_text: `${dashTag} 内容冲突 噪声`,
  })
  expect(dashConflict.dedup_review_status).toBe('pending')
  for (const username of ['supervisor1', 'storekeeper1']) {
    const context = await newDesktopContext(browser)
    const page = await context.newPage()
    try {
      await login(page, username, username === 'supervisor1' ? '/dashboard' : '/spare-parts')
      const health = watchPageHealth(page)
      await page.goto('/dashboard')
      await expect(page.locator('h1.page-title')).toHaveText('工厂设备监控大屏')
      await expect(page.locator('.dash-control [data-testid="telemetry-connection"]')).toHaveAttribute('data-status', 'connected', { timeout: 20000 })
      await expect(page.locator('.dash-metrics .metric-card')).toHaveCount(7)
      const panel = page.locator('[data-testid="telemetry-panel"]')
      await expect(panel).toContainText('实时遥测 · 模拟空压机')
      await expect(panel).toContainText('模拟设备遥测（MQTT）')
      await expect(panel.locator('.telemetry-tile')).toHaveCount(4)
      await expect(panel.locator('.telemetry-status-row')).toBeVisible()
      await panel.locator('.metric-switch-btn').nth(1).click()
      await expect(panel.locator('.metric-switch-btn').nth(1)).toHaveAttribute('data-active', 'true')
      await expect(page.locator('.workshop-block').first()).toBeVisible()
      await expect(page.getByRole('heading', { name: '车间设备分布' })).toBeVisible()
      await expect(page.getByRole('heading', { name: '实时告警流' })).toBeVisible()
      await expect(page.getByRole('heading', { name: '设备状态总览' })).toBeVisible()
      await expect(page.getByRole('heading', { name: '开放工单摘要' })).toBeVisible()
      if (username === 'supervisor1') {
        await expect(page.locator('.event-row').first()).toBeVisible()
      } else {
        await expect(page.locator('.event-row')).toHaveCount(0)
      }
      await page.getByRole('button', { name: '刷新数据', exact: true }).click()
      await expect(page.locator('.dash-metrics .metric-card')).toHaveCount(7)
      await page.locator('.equipment-card').first().click()
      await page.waitForURL((url) => /^\/equipment\/\d+$/.test(url.pathname))
      expectNoPageIssues(health)
    } finally {
      await context.close()
    }
  }
})