import { randomUUID } from 'node:crypto'
import { test, expect } from '@playwright/test'
import {
  apiLogin,
  apiRequest,
  createManualWorkOrderViaApi,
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

const SCAN_TOKEN = process.env.E2E_SCAN_TOKEN || ''
const SCAN_TOKEN_OPEN = process.env.E2E_SCAN_TOKEN_OPEN || ''

test.beforeAll(() => {
  requireDemoPassword()
})

test('设备台账：列表、关键词/状态筛选、扫码弹窗校验与无效令牌错误态', async ({ browser }) => {
  const context = await newDesktopContext(browser)
  const page = await context.newPage()
  try {
    await login(page, 'supervisor1', '/dashboard')
    const health = watchPageHealth(page)
    await page.goto('/equipment')
    await expect(page.locator('h1.page-title')).toContainText('设备台账')
    await expect(page.locator('.panel-meta').filter({ hasText: '共 12 台设备' })).toBeVisible()
    await expect(page.locator('table.eq-table tbody tr')).toHaveCount(12)
    expectNoPageIssues(health)

    const keyword = page.getByPlaceholder('搜索资产编号 / 名称 / 类型 / 位置')
    await keyword.fill('CP-01-003')
    await expect(page.locator('table.eq-table tbody tr')).toHaveCount(1)
    await expect(page.locator('table.eq-table tbody tr').first()).toContainText('CP-01-003')
    await keyword.fill('')

    await pickSelectOption(page, page.locator('.filter-row .el-select'), '运行')
    await expect(page.locator('table.eq-table tbody tr').first()).toBeVisible()
    const runningRows = page.locator('table.eq-table tbody tr')
    const runningCount = await runningRows.count()
    expect(runningCount).toBeGreaterThan(0)
    expect(runningCount).toBeLessThanOrEqual(12)

    // 扫码查询弹窗：空令牌提示、无效令牌进入错误态
    await page.getByRole('button', { name: '扫码查询', exact: true }).click()
    const dialog = page.locator('.el-dialog:visible')
    await expect(dialog).toContainText('扫码查询')
    await dialog.getByRole('button', { name: '查询', exact: true }).click()
    await waitForElMessage(page, '请输入设备二维码令牌')
    await expect(dialog).toBeVisible()
    await dialog.getByPlaceholder('设备二维码令牌').fill('invalid-token-e2e')
    await dialog.getByRole('button', { name: '查询', exact: true }).click()
    await page.waitForURL((url) => url.pathname === '/scan/invalid-token-e2e')
    await expect(page.locator('.scan-error-title')).toHaveText('无法读取该设备二维码')
    await expect(page.getByPlaceholder('重新输入设备二维码令牌')).toBeVisible()
    await expect(page.getByRole('button', { name: '重新查询', exact: true })).toBeVisible()
    await page.locator('.scan-back').click()
    await page.waitForURL((url) => url.pathname === '/dashboard')

    // 设备详情（主管）：档案 8 项、关联工单表、模拟告警入口、查看全部工单带筛选参数
    await page.goto('/equipment/3')
    await expect(page.locator('h1.page-title')).not.toBeEmpty()
    await expect(page.locator('.detail-grid > div')).toHaveCount(8)
    await expect(page.locator('.detail-grid')).toContainText('CP-01-003')
    await expect(page.getByRole('heading', { name: '关联工单' })).toBeVisible()
    await expect(page.getByRole('button', { name: '模拟告警', exact: true })).toBeVisible()
    await page.getByRole('button', { name: '查看全部工单', exact: true }).click()
    await page.waitForURL((url) => url.pathname === '/work-orders' && url.searchParams.get('equipment_id') === '3')
    await expect(page.locator('h1.page-title')).toContainText('工单管理')
  } finally {
    await context.close()
  }
})

test('扫码成功页（主管）：有效令牌解析、设备详情入口、返回工作区', async ({ browser }) => {
  test.skip(!SCAN_TOKEN, '需通过 E2E_SCAN_TOKEN 提供有效设备二维码令牌')
  const context = await newDesktopContext(browser)
  const page = await context.newPage()
  try {
    await login(page, 'supervisor1', '/dashboard')
    await page.goto(`/scan/${SCAN_TOKEN}`)
    await expect(page.locator('.scan-asset')).toHaveText('CP-01-001')
    await expect(page.locator('.scan-hero h1')).not.toBeEmpty()
    await expect(page.locator('.scan-hero')).toContainText('关键度：')
    await expect(page.getByRole('heading', { name: '未关闭工单' })).toBeVisible()
    await expect(page.getByRole('button', { name: '查看设备详情', exact: true })).toBeVisible()
    await page.getByRole('button', { name: '查看设备详情', exact: true }).click()
    await page.waitForURL((url) => url.pathname === '/equipment/1')
    await expect(page.locator('.detail-grid')).toContainText('CP-01-001')
    await page.goto(`/scan/${SCAN_TOKEN}`)
    await page.locator('.scan-back').click()
    await page.waitForURL((url) => url.pathname === '/dashboard')
  } finally {
    await context.close()
  }
})

test('设备详情：主管模拟告警建单、冲突事件进入待复核队列并完成两种裁决', async ({ browser, request }) => {
  const supervisor = await apiLogin(request, 'supervisor1')
  const runTag = `E2E-ALARM-${Date.now()}`

  // API 预置第二组待复核事件（内容冲突：显式故障=overheat，原始文本含“噪声”）
  const separateFirst = await triggerAlarmViaApi(request, supervisor.token, 4, {
    fault_type_code: 'overheat',
    raw_fault_text: `${runTag} 首次告警`,
  })
  const separateConflict = await triggerAlarmViaApi(request, supervisor.token, 4, {
    fault_type_code: 'overheat',
    raw_fault_text: `${runTag} 内容冲突 噪声`,
  })
  expect(separateFirst.work_order_id).toBeGreaterThan(0)
  expect(separateConflict.dedup_review_status).toBe('pending')

  const context = await newDesktopContext(browser)
  const page = await context.newPage()
  try {
    await login(page, 'supervisor1', '/dashboard')
    await page.goto('/equipment/6')
    await expect(page.locator('.detail-grid')).toContainText('CP-02-002')

    // 模拟告警弹窗：空提交校验 + 第一次正常告警创建/关联工单
    await page.getByRole('button', { name: '模拟告警', exact: true }).click()
    let dialog = page.locator('.el-dialog:visible')
    await expect(dialog).toContainText('创建模拟告警')
    await dialog.getByRole('button', { name: '发送模拟告警', exact: true }).click()
    await expect(dialog.locator('.error-banner[role="alert"]')).toContainText('请至少填写故障类型、告警编码或原始故障文本之一')
    await pickSelectOption(
      page,
      dialog.locator('.form-row').filter({ hasText: '故障类型' }).locator('.el-select'),
      '排气温度高',
    )
    await dialog.getByPlaceholder('模拟设备侧上报的原始故障描述').fill(`${runTag} 首次告警`)
    await dialog.getByRole('button', { name: '发送模拟告警', exact: true }).click()
    await page.waitForURL((url) => /^\/work-orders\/\d+$/.test(url.pathname))
    const workOrderId = Number(new URL(page.url()).pathname.split('/').pop())
    await expect(page.locator('.title-line h1')).toHaveText(/^WO-/)
    const orderNo = (await page.locator('.title-line h1').innerText()).trim()
    await expect(page.locator('.title-line')).toContainText('待派单')
    await expect(page.locator('.source-card').first()).toBeVisible()

    // 第二次同故障告警但原始文本包含其他故障别名 → 进入疑似重复复核队列
    await page.goto('/equipment/6')
    await page.getByRole('button', { name: '模拟告警', exact: true }).click()
    dialog = page.locator('.el-dialog:visible')
    await expect(dialog).toContainText('创建模拟告警')
    await pickSelectOption(
      page,
      dialog.locator('.form-row').filter({ hasText: '故障类型' }).locator('.el-select'),
      '排气温度高',
    )
    await dialog.getByPlaceholder('模拟设备侧上报的原始故障描述').fill(`${runTag} 冲突 振动异常`)
    await dialog.getByRole('button', { name: '发送模拟告警', exact: true }).click()
    await waitForElMessage(page, `模拟告警已处理：工单 ${orderNo}`)
    await expect(dialog).toHaveCount(0)
    await expect(page.locator('.title-line')).toContainText(orderNo)

    // 大屏“来源事件 / 告警入口”展示待复核摘要并跳转工单页队列
    await page.goto('/dashboard')
    await expect(page.locator('.event-row').first()).toBeVisible()
    const queueLink = page.getByRole('button', { name: /前往工单页处理复核队列/ })
    await expect(queueLink).toBeVisible()
    await queueLink.click()
    await page.waitForURL((url) => url.pathname === '/work-orders')
    await expect(page.locator('.dedup-panel')).toBeVisible()

    // 裁决 1：并入选原工单（缺意见校验 → 提交成功）
    const mergeRow = page.locator('.dedup-row').filter({ hasText: `${runTag} 冲突 振动异常` })
    await expect(mergeRow).toBeVisible()
    await mergeRow.getByRole('button', { name: '并入原工单', exact: true }).click()
    await expect(mergeRow.locator('.row-error')).toContainText('请填写复核意见后再提交')
    await mergeRow.getByPlaceholder(/填写复核意见/).fill('E2E 合并复核意见')
    await mergeRow.getByRole('button', { name: '并入原工单', exact: true }).click()
    await expect(mergeRow).toHaveCount(0)
    await waitForElMessage(page, '已确认并入原工单')

    // 裁决 2：判定为不同问题
    const separateRow = page.locator('.dedup-row').filter({ hasText: `${runTag} 内容冲突 噪声` })
    await expect(separateRow).toBeVisible()
    await separateRow.getByPlaceholder(/填写复核意见/).fill('E2E 判定独立问题')
    await separateRow.getByRole('button', { name: '判定为不同问题', exact: true }).click()
    await expect(separateRow).toHaveCount(0)
    await waitForElMessage(page, '已判定为不同问题')

    // 原工单详情可看到已复核来源事件与复核意见
    await page.goto(`/work-orders/${workOrderId}`)
    await expect(
      page.locator('.source-card').filter({ hasText: runTag }).filter({ hasText: 'E2E 合并复核意见' }),
    ).toBeVisible()
  } finally {
    await context.close()
  }
})

test('扫码页移动端角色：操作工报修预填、维修工处理未关闭工单', async ({ browser, request }) => {
  test.skip(!SCAN_TOKEN_OPEN, '需通过 E2E_SCAN_TOKEN_OPEN 提供含未关闭工单设备的有效二维码令牌')
  const supervisorApi = await apiLogin(request, 'supervisor1')
  const created = await createManualWorkOrderViaApi(request, supervisorApi.token, {
    equipment_id: 4,
    fault_type_code: 'noise',
    description: `E2E-SCAN-${Date.now()} 扫码页未关闭工单验证`,
  })
  const technicianApi = await apiLogin(request, 'technician1')
  if (created.status === 'pending_dispatch') {
    await apiRequest(
      request,
      'POST',
      `/api/work-orders/${created.work_order_id}/dispatch`,
      supervisorApi.token,
      { technician_id: technicianApi.user.id },
      randomUUID(),
    )
  }

  {
    const context = await newMobileContext(browser)
    const page = await context.newPage()
    try {
      await login(page, 'operator1', '/m/home')
      await page.goto(`/scan/${SCAN_TOKEN_OPEN}`)
      await expect(page.locator('.scan-asset')).toHaveText('CP-01-004')
      await expect(page.locator('.scan-order').filter({ hasText: created.order_no })).toBeVisible()
      await expect(page.getByRole('button', { name: '为这台设备报修', exact: true })).toBeVisible()
      await page.getByRole('button', { name: '为这台设备报修', exact: true }).click()
      await page.waitForURL((url) => url.pathname === '/m/report' && url.searchParams.get('equipment_id') === '4')
      await expect(page.locator('.equipment-preview')).toContainText('CP-01-004')
      await page.locator('.mobile-dock').getByRole('button', { name: '返回', exact: true }).click()
      await page.waitForURL((url) => url.pathname === `/scan/${SCAN_TOKEN_OPEN}`)
      await page.locator('.scan-back').click()
      await page.waitForURL((url) => url.pathname === '/m/home')
    } finally {
      await context.close()
    }
  }

  {
    const context = await newMobileContext(browser)
    const page = await context.newPage()
    try {
      await login(page, 'technician1', '/m/home')
      await page.goto(`/scan/${SCAN_TOKEN_OPEN}`)
      await expect(page.locator('.scan-asset')).toHaveText('CP-01-004')
      await expect(page.locator('.scan-order').filter({ hasText: created.order_no })).toBeVisible()
      await page.getByRole('button', { name: '处理未关闭工单', exact: true }).click()
      await page.waitForURL((url) => /^\/m\/work-orders\/\d+$/.test(url.pathname))
      await expect(page.locator('.detail-hero')).toBeVisible()
    } finally {
      await context.close()
    }
  }
})

test('设备详情（备件员视图）：隐藏模拟告警与故障/优先级列，仅保留库存相关工单信息', async ({ browser }) => {
  const context = await newDesktopContext(browser)
  const page = await context.newPage()
  try {
    await login(page, 'storekeeper1', '/spare-parts')
    const health = watchPageHealth(page)
    await page.goto('/equipment/3')
    await expect(page.locator('.detail-grid')).toContainText('CP-01-003')
    await expect(page.getByRole('button', { name: '模拟告警', exact: true })).toHaveCount(0)
    const headers = page.locator('section.panel').filter({ hasText: '关联工单' }).locator('thead th')
    await expect(headers).toHaveCount(4)
    const headerTexts = (await headers.allTextContents()).join('|')
    expect(headerTexts).not.toContain('故障')
    expect(headerTexts).not.toContain('优先级')
    expectNoPageIssues(health)
  } finally {
    await context.close()
  }
})