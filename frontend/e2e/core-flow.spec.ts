import { test, expect, type Browser, type Page } from '@playwright/test'

const DEMO_PASSWORD = process.env.E2E_DEMO_PASSWORD || ''

test.beforeAll(() => {
  if (!DEMO_PASSWORD) {
    throw new Error('请通过 E2E_DEMO_PASSWORD 提供演示账号密码（与后端 DEMO_PASSWORD 一致）')
  }
})

function mobileContext(browser: Browser) {
  return browser.newContext({ viewport: { width: 390, height: 844 } })
}

async function login(page: Page, username: string, expectedPath: string): Promise<void> {
  await page.goto('/login')
  await page.locator('#login-username').fill(username)
  await page.locator('#login-password').fill(DEMO_PASSWORD)
  await page.getByRole('button', { name: '进入工作台', exact: true }).click()
  await page.waitForURL(`**${expectedPath}`)
}

async function pickSelectOption(page: Page, selectLocator: ReturnType<Page['locator']>, optionText: string): Promise<void> {
  await selectLocator.click()
  const option = page.locator('.el-select-dropdown:visible .el-select-dropdown__item').filter({ hasText: optionText }).first()
  await expect(option).toBeVisible()
  await option.click()
}

async function confirmMessageBox(page: Page, buttonText: string): Promise<void> {
  const box = page.locator('.el-message-box:visible')
  await expect(box).toBeVisible()
  await box.getByRole('button', { name: buttonText, exact: true }).click()
  await expect(box).toHaveCount(0)
}

test('核心闭环：报修 → 派单 → 接单 → 安全许可 → 开工 → 备件发料 → 维修记录 → 验收 → 关单', async ({ browser }) => {
  const operatorContext = await mobileContext(browser)
  const technicianContext = await mobileContext(browser)
  const supervisorContext = await browser.newContext({ viewport: { width: 1440, height: 900 } })
  const storekeeperContext = await browser.newContext({ viewport: { width: 1440, height: 900 } })

  const operatorPage = await operatorContext.newPage()
  const technicianPage = await technicianContext.newPage()
  const supervisorPage = await supervisorContext.newPage()
  const storekeeperPage = await storekeeperContext.newPage()

  const runTag = `E2E-${Date.now()}`

  try {
    // 1. 操作工移动端提交人工报修
    await login(operatorPage, 'operator1', '/m/home')
    await operatorPage.goto('/m/report')
    await pickSelectOption(
      operatorPage,
      operatorPage.locator('.mobile-field').filter({ has: operatorPage.locator('label[for="report-equipment"]') }).locator('.el-select'),
      'CP-01-001',
    )
    await pickSelectOption(
      operatorPage,
      operatorPage.locator('.mobile-field').filter({ has: operatorPage.locator('label[for="report-fault"]') }).locator('.el-select'),
      '排气温度高',
    )
    await operatorPage.locator('.mobile-field').filter({ has: operatorPage.locator('label[for="report-desc"]') }).locator('textarea').fill(`${runTag} 空压机排气温度持续偏高，现场报修。`)
    await operatorPage.locator('.downtime-row .el-switch').click()
    await operatorPage.getByRole('button', { name: '提交报修', exact: true }).click()
    await operatorPage.waitForURL('**/m/work-orders/*')
    const workOrderId = Number(operatorPage.url().split('/').pop())
    expect(workOrderId).toBeGreaterThan(0)
    const orderNo = (await operatorPage.locator('.detail-hero .order-no').innerText()).trim()
    expect(orderNo).toMatch(/^WO-/)
    await expect(operatorPage.locator('.detail-hero')).toContainText('待派单')

    // 2. 主管派单
    await login(supervisorPage, 'supervisor1', '/dashboard')
    await supervisorPage.goto(`/work-orders/${workOrderId}`)
    await expect(supervisorPage.locator('.title-line')).toContainText(orderNo)
    await expect(supervisorPage.locator('.action-block').filter({ hasText: '派单' }).first()).toBeVisible()
    await pickSelectOption(supervisorPage, supervisorPage.locator('.inline-form .el-select').first(), '演示维修工')
    await supervisorPage.getByRole('button', { name: '确认派单', exact: true }).click()
    await expect(supervisorPage.locator('.title-line')).toContainText('已派单')

    // 3. 维修工接单并提交 A 类工单五项安全阻断确认
    await login(technicianPage, 'technician1', '/m/home')
    await technicianPage.goto(`/m/work-orders/${workOrderId}`)
    await technicianPage.locator('.mobile-dock').getByRole('button', { name: '确认接单', exact: true }).click()
    await confirmMessageBox(technicianPage, '确认接单')
    await expect(technicianPage.locator('.detail-hero')).toContainText('已接单')
    await expect(technicianPage.locator('.safety-row')).toHaveCount(5)
    const safetyRows = technicianPage.locator('.safety-row')
    for (let index = 0; index < 5; index += 1) {
      const row = safetyRows.nth(index)
      await row.locator('.el-checkbox').click()
      await row.locator('input.el-input__inner').fill(`${runTag} 安全确认凭证-${index + 1}`)
    }
    await technicianPage.locator('.mobile-dock').getByRole('button', { name: '提交安全确认', exact: true }).click()
    await expect(technicianPage.locator('.guide-inline.wait')).toContainText('等待维修主管审批')

    // 4. 主管审批两个审批项，许可放行
    await supervisorPage.reload()
    await expect(supervisorPage.getByText('安全许可审批', { exact: true })).toBeVisible()
    const approvalItems = supervisorPage.locator('.approval-item')
    await expect(approvalItems).toHaveCount(2)
    for (let index = 0; index < 2; index += 1) {
      await approvalItems.nth(index).locator('.el-radio').filter({ hasText: '批准' }).click()
    }
    await supervisorPage.getByRole('button', { name: '提交安全审批', exact: true }).click()
    await expect(supervisorPage.getByText('安全许可审批', { exact: true })).toHaveCount(0)
    await expect(supervisorPage.getByText('已放行').first()).toBeVisible()

    // 5. 维修工开工并申请备件预占
    await technicianPage.reload()
    await technicianPage.locator('.mobile-dock').getByRole('button', { name: '开始维修', exact: true }).click()
    await expect(technicianPage.locator('.detail-hero')).toContainText('维修中')
    await expect(technicianPage.locator('.reserve-form')).toBeVisible()
    await pickSelectOption(
      technicianPage,
      technicianPage.locator('.mobile-field').filter({ has: technicianPage.locator('label[for="reserve-part"]') }).locator('.el-select'),
      'SP-OIL-001',
    )
    await technicianPage.locator('.mobile-field').filter({ has: technicianPage.locator('label[for="reserve-qty"]') }).locator('input').fill('1')
    await technicianPage.getByRole('button', { name: '申请预占', exact: true }).click()
    await expect(technicianPage.getByText('空压机油').first()).toBeVisible()

    // 6. 备件员在工单详情发料
    await login(storekeeperPage, 'storekeeper1', '/spare-parts')
    await storekeeperPage.goto(`/work-orders/${workOrderId}`)
    await expect(storekeeperPage.locator('.reserve-card').filter({ hasText: '空压机油' })).toBeVisible()
    await storekeeperPage.locator('.reserve-card').filter({ hasText: '空压机油' }).getByRole('button', { name: '发料', exact: true }).click()
    const issueDialog = storekeeperPage.locator('.el-dialog:visible')
    await expect(issueDialog).toBeVisible()
    await issueDialog.getByRole('button', { name: '确认发料', exact: true }).click()
    await expect(issueDialog).toHaveCount(0)
    await expect(storekeeperPage.locator('.reserve-card').filter({ hasText: '空压机油' })).toContainText('已发料')

    // 7. 维修工填写维修记录并提交验收
    await technicianPage.reload()
    await expect(technicianPage.locator('.detail-hero')).toContainText('维修中')
    await technicianPage.locator('.mobile-field').filter({ has: technicianPage.locator('label[for="repair-cause"]') }).locator('textarea').fill('冷却器散热不良导致排气温度高')
    await technicianPage.locator('.mobile-field').filter({ has: technicianPage.locator('label[for="repair-measures"]') }).locator('textarea').fill('清理冷却器并更换空压机油，复测温度正常')
    await technicianPage.locator('.mobile-field').filter({ has: technicianPage.locator('label[for="repair-test"]') }).locator('textarea').fill('空载试运行 30 分钟，排气温度稳定在 82℃')
    await technicianPage.locator('.mobile-field').filter({ has: technicianPage.locator('label[for="repair-labor"]') }).locator('input').fill('1.5')
    await technicianPage.getByRole('button', { name: '保存维修记录', exact: true }).click()
    await expect(technicianPage.getByText('当前周期记录已保存。', { exact: true })).toBeVisible()
    const submitAcceptanceButton = technicianPage.locator('.mobile-dock').getByRole('button', { name: '提交验收', exact: true })
    await expect(submitAcceptanceButton).toBeEnabled()
    await submitAcceptanceButton.click()
    await confirmMessageBox(technicianPage, '提交验收')
    await expect(technicianPage.locator('.detail-hero')).toContainText('待验收')

    // 8. 操作工验收通过
    await operatorPage.reload()
    await operatorPage.locator('.mobile-dock').getByRole('button', { name: '验收通过', exact: true }).click()
    const acceptanceDialog = operatorPage.locator('.el-dialog:visible')
    await expect(acceptanceDialog).toBeVisible()
    await acceptanceDialog.locator('textarea').fill('现场确认维修完成，设备试运行正常')
    await acceptanceDialog.getByRole('button', { name: '确认通过', exact: true }).click()
    await expect(acceptanceDialog).toHaveCount(0)
    await expect(operatorPage.locator('.detail-hero')).toContainText('待关单')

    // 9. 主管关单
    await supervisorPage.reload()
    await supervisorPage.getByRole('button', { name: '确认关单', exact: true }).click()
    await confirmMessageBox(supervisorPage, '确认关单')
    await expect(supervisorPage.locator('.title-line')).toContainText('已完成')

    // 10. 主管查看审计、分析与大屏均能加载真实数据
    await supervisorPage.goto('/audit-logs')
    await expect(supervisorPage.locator('h1.page-title')).toContainText('审计日志')
    await expect(supervisorPage.locator('table.eq-table tbody tr').first()).toBeVisible()
    await supervisorPage.goto('/analytics')
    await expect(supervisorPage.locator('h1.page-title')).toContainText('运维分析')
    await expect(supervisorPage.locator('canvas').first()).toBeVisible()
    await supervisorPage.goto('/dashboard')
    await expect(supervisorPage.locator('h1.page-title')).toContainText('工厂设备监控大屏')
    await expect(supervisorPage.getByText('实时遥测待接入', { exact: true })).toBeVisible()
  } finally {
    await operatorContext.close()
    await technicianContext.close()
    await supervisorContext.close()
    await storekeeperContext.close()
  }
})

test('备件员：库存台账加载、补货入库与库存流水', async ({ browser }) => {
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 } })
  const page = await context.newPage()
  try {
    await login(page, 'storekeeper1', '/spare-parts')
    await expect(page.locator('h1.page-title')).toContainText('备件管理')
    await expect(page.locator('.el-table__body')).toContainText('空压机油')
    await expect(page.locator('.el-table__body')).toContainText('空气滤芯')

    const row = page.locator('.el-table__body tr').filter({ hasText: '空压机油' }).first()
    await row.getByRole('button', { name: '补货', exact: true }).click()
    const receiveDialog = page.locator('.el-dialog:visible')
    await expect(receiveDialog).toBeVisible()
    await receiveDialog.locator('input').first().fill('1')
    await receiveDialog.locator('textarea').fill('E2E 补货入库')
    await receiveDialog.getByRole('button', { name: '确认入库', exact: true }).click()
    await expect(receiveDialog).toHaveCount(0)
    await expect(page.getByText(/已补货入库/)).toBeVisible()

    await row.getByRole('button', { name: '流水', exact: true }).click()
    const movementDialog = page.locator('.el-dialog:visible')
    await expect(movementDialog).toContainText('库存流水 · 空压机油')
    await expect(movementDialog.locator('.el-table__body')).toContainText('E2E 补货入库')
  } finally {
    await context.close()
  }
})