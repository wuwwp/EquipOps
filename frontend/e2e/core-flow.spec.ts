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
    await expect(supervisorPage.getByTestId('telemetry-panel')).toContainText('模拟设备遥测（MQTT）')
  } finally {
    await operatorContext.close()
    await technicianContext.close()
    await supervisorContext.close()
    await storekeeperContext.close()
  }
})

test('暂停缺料明细、继续维修缺料提示、取消不退库与备件页待退库任务', async ({ browser }) => {
  const operatorContext = await mobileContext(browser)
  const technicianContext = await mobileContext(browser)
  const supervisorContext = await browser.newContext({ viewport: { width: 1440, height: 900 } })
  const storekeeperContext = await browser.newContext({ viewport: { width: 1440, height: 900 } })

  const operatorPage = await operatorContext.newPage()
  const technicianPage = await technicianContext.newPage()
  const supervisorPage = await supervisorContext.newPage()
  const storekeeperPage = await storekeeperContext.newPage()

  const runTag = `E2E-PHASE2-${Date.now()}`

  try {
    // 1. 操作工报修 → 主管派单 → 维修工接单并提交安全确认 → 主管放行
    await login(operatorPage, 'operator1', '/m/home')
    await operatorPage.goto('/m/report')
    await pickSelectOption(
      operatorPage,
      operatorPage.locator('.mobile-field').filter({ has: operatorPage.locator('label[for="report-equipment"]') }).locator('.el-select'),
      'CP-01-002',
    )
    await pickSelectOption(
      operatorPage,
      operatorPage.locator('.mobile-field').filter({ has: operatorPage.locator('label[for="report-fault"]') }).locator('.el-select'),
      '振动异常',
    )
    await operatorPage.locator('.mobile-field').filter({ has: operatorPage.locator('label[for="report-desc"]') }).locator('textarea').fill(`${runTag} 暂停缺料与待退库 UI 验收。`)
    await operatorPage.getByRole('button', { name: '提交报修', exact: true }).click()
    await operatorPage.waitForURL('**/m/work-orders/*')
    const workOrderId = Number(operatorPage.url().split('/').pop())
    const orderNo = (await operatorPage.locator('.detail-hero .order-no').innerText()).trim()

    await login(supervisorPage, 'supervisor1', '/dashboard')
    await supervisorPage.goto(`/work-orders/${workOrderId}`)
    await pickSelectOption(supervisorPage, supervisorPage.locator('.inline-form .el-select').first(), '演示维修工')
    await supervisorPage.getByRole('button', { name: '确认派单', exact: true }).click()
    await expect(supervisorPage.locator('.title-line')).toContainText('已派单')

    await login(technicianPage, 'technician1', '/m/home')
    await technicianPage.goto(`/m/work-orders/${workOrderId}`)
    await technicianPage.locator('.mobile-dock').getByRole('button', { name: '确认接单', exact: true }).click()
    await confirmMessageBox(technicianPage, '确认接单')
    const safetyRows = technicianPage.locator('.safety-row')
    const safetyCount = await safetyRows.count()
    expect(safetyCount).toBeGreaterThan(0)
    for (let index = 0; index < safetyCount; index += 1) {
      const row = safetyRows.nth(index)
      await row.locator('.el-checkbox').click()
      await row.locator('input.el-input__inner').fill(`${runTag} 安全确认凭证-${index + 1}`)
    }
    await technicianPage.locator('.mobile-dock').getByRole('button', { name: '提交安全确认', exact: true }).click()
    await expect(technicianPage.getByText(/等待维修主管审批|安全许可已放行/).first()).toBeVisible()

    await supervisorPage.reload()
    const approvalItems = supervisorPage.locator('.approval-item')
    const approvalCount = await approvalItems.count()
    if (approvalCount > 0) {
      for (let index = 0; index < approvalCount; index += 1) {
        await approvalItems.nth(index).locator('.el-radio').filter({ hasText: '批准' }).click()
      }
      await supervisorPage.getByRole('button', { name: '提交安全审批', exact: true }).click()
      await expect(supervisorPage.getByText('已放行').first()).toBeVisible()
    }

    // 2. 备件员先补足空气滤芯与空压机油库存
    await login(storekeeperPage, 'storekeeper1', '/spare-parts')
    const inventoryPanel = storekeeperPage.locator('.panel').filter({ hasText: '库存台账' })
    for (const replenish of [
      { part: '空气滤芯', quantity: '2' },
      { part: '空压机油', quantity: '5' },
    ]) {
      const partRow = inventoryPanel.locator('.el-table__body tr').filter({ hasText: replenish.part }).first()
      await partRow.getByRole('button', { name: '补货', exact: true }).click()
      const receiveDialog = storekeeperPage.locator('.el-dialog:visible')
      await expect(receiveDialog).toBeVisible()
      await receiveDialog.locator('input').first().fill(replenish.quantity)
      await receiveDialog.getByRole('button', { name: '确认入库', exact: true }).click()
      await expect(receiveDialog).toHaveCount(0)
    }

    // 3. 维修工在已接单阶段申请两项备件预占，再暂停并填写缺料明细（空气滤芯 x1）
    await technicianPage.reload()
    await expect(technicianPage.locator('.reserve-form')).toBeVisible()
    const reservePartSelect = technicianPage
      .locator('.mobile-field')
      .filter({ has: technicianPage.locator('label[for="reserve-part"]') })
      .locator('.el-select')
    const reserveQtyInput = technicianPage
      .locator('.mobile-field')
      .filter({ has: technicianPage.locator('label[for="reserve-qty"]') })
      .locator('input')
    await pickSelectOption(technicianPage, reservePartSelect, 'SP-OIL-001')
    await reserveQtyInput.fill('1')
    await technicianPage.getByRole('button', { name: '申请预占', exact: true }).click()
    await expect(technicianPage.locator('.reserve-card').filter({ hasText: '空压机油' })).toBeVisible()
    await pickSelectOption(technicianPage, reservePartSelect, 'SP-FILTER-001')
    await reserveQtyInput.fill('1')
    await technicianPage.getByRole('button', { name: '申请预占', exact: true }).click()
    await expect(technicianPage.locator('.reserve-card').filter({ hasText: '空气滤芯' })).toBeVisible()

    await technicianPage.locator('.mobile-dock').getByRole('button', { name: '暂停等备件', exact: true }).click()
    const pauseDialog = technicianPage.locator('.el-dialog:visible')
    await expect(pauseDialog).toContainText('暂停等备件')
    await pickSelectOption(technicianPage, pauseDialog.locator('.pause-part-edit .el-select'), 'SP-FILTER-001')
    await pauseDialog.locator('.pause-part-edit .el-input input').fill('1')
    await pauseDialog.getByRole('button', { name: '确认暂停', exact: true }).click()
    await expect(pauseDialog).toHaveCount(0)
    await expect(technicianPage.locator('.detail-hero')).toContainText('暂停等备件')
    await expect(technicianPage.locator('.pause-parts')).toContainText('SP-FILTER-001')
    await expect(technicianPage.locator('.pause-parts')).toContainText('缺料')

    // 4. 备件员只发空压机油：继续维修返回缺料明细（空气滤芯）
    await storekeeperPage.goto(`/work-orders/${workOrderId}`)
    const oilCard = storekeeperPage.locator('.reserve-card').filter({ hasText: '空压机油' })
    await expect(oilCard).toBeVisible()
    await oilCard.getByRole('button', { name: '发料', exact: true }).click()
    const issueDialog = storekeeperPage.locator('.el-dialog:visible')
    await expect(issueDialog).toBeVisible()
    await issueDialog.getByRole('button', { name: '确认发料', exact: true }).click()
    await expect(issueDialog).toHaveCount(0)
    await expect(oilCard).toContainText('已发料')

    await technicianPage.reload()
    await technicianPage.locator('.mobile-dock').getByRole('button', { name: '继续维修', exact: true }).click()
    const resumeConfirm = technicianPage.locator('.el-message-box:visible')
    await expect(resumeConfirm).toContainText('恢复维修确认')
    await resumeConfirm.getByRole('button', { name: '确认恢复', exact: true }).click()
    await expect(technicianPage.locator('.mobile-error[role="alert"]')).toContainText('仍缺备件：SP-FILTER-001')

    // 4. 备件员再发空气滤芯（不具备恢复操作时主流程只验证取消）：主管取消，已发两项不自动退库
    await storekeeperPage.reload()
    const filterCard = storekeeperPage.locator('.reserve-card').filter({ hasText: '空气滤芯' })
    await expect(filterCard).toBeVisible()
    await filterCard.getByRole('button', { name: '发料', exact: true }).click()
    const issueFilterDialog = storekeeperPage.locator('.el-dialog:visible')
    await expect(issueFilterDialog).toBeVisible()
    await issueFilterDialog.getByRole('button', { name: '确认发料', exact: true }).click()
    await expect(issueFilterDialog).toHaveCount(0)
    await expect(filterCard).toContainText('已发料')

    await supervisorPage.goto(`/work-orders/${workOrderId}`)
    await supervisorPage.getByRole('button', { name: '取消工单', exact: true }).click()
    const cancelDialog = supervisorPage.locator('.el-dialog:visible')
    await expect(cancelDialog).toBeVisible()
    await cancelDialog.locator('textarea').fill('E2E 验证取消后已发备件待退库')
    await cancelDialog.getByRole('button', { name: '确认取消', exact: true }).click()
    await expect(cancelDialog).toHaveCount(0)
    await expect(supervisorPage.getByText(/工单已取消，2 项已发备件待退库/)).toBeVisible()
    await expect(supervisorPage.locator('.title-line')).toContainText('已取消')

    // 5. 备件页待退库任务列出两项待退数量，可跳转工单详情退库核销
    await storekeeperPage.goto('/spare-parts')
    const returnPanel = storekeeperPage.locator('.panel').filter({ hasText: '待退库任务' })
    const taskRows = returnPanel.locator('.el-table__body tr').filter({ hasText: orderNo })
    await expect(taskRows).toHaveCount(2)
    await expect(taskRows.filter({ hasText: '空压机油' }).locator('td').nth(5)).toHaveText('1')
    await expect(taskRows.filter({ hasText: '空气滤芯' }).locator('td').nth(5)).toHaveText('1')
    await taskRows.filter({ hasText: '空压机油' }).getByRole('button', { name: '去工单处理', exact: true }).click()
    await expect(storekeeperPage).toHaveURL(new RegExp(`/work-orders/${workOrderId}$`))
    const oilCardAfterCancel = storekeeperPage.locator('.reserve-card').filter({ hasText: '空压机油' })
    await oilCardAfterCancel.getByRole('button', { name: '退库', exact: true }).click()
    const returnDialog = storekeeperPage.locator('.el-dialog:visible')
    await expect(returnDialog).toBeVisible()
    await returnDialog.getByRole('button', { name: '确认退库', exact: true }).click()
    await expect(returnDialog).toHaveCount(0)
    await expect(oilCardAfterCancel).toContainText('已退库')

    await storekeeperPage.goto('/spare-parts')
    const taskRowsAfterReturn = storekeeperPage
      .locator('.panel')
      .filter({ hasText: '待退库任务' })
      .locator('.el-table__body tr')
      .filter({ hasText: orderNo })
    await expect(taskRowsAfterReturn).toHaveCount(1)
    await expect(taskRowsAfterReturn.first()).toContainText('空气滤芯')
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
    const inventoryPanel = page.locator('.panel').filter({ hasText: '库存台账' })
    await expect(inventoryPanel.locator('.el-table__body')).toContainText('空压机油')
    await expect(inventoryPanel.locator('.el-table__body')).toContainText('空气滤芯')

    const row = inventoryPanel.locator('.el-table__body tr').filter({ hasText: '空压机油' }).first()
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