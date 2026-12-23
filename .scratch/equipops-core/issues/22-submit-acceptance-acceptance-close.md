# 22: 提交验收、验收与关单

**What to build:** 提交验收、操作工验收与关单纵向切片：`POST /api/work-orders/{id}/submit-acceptance`（维修工 own）要求当前周期维修记录完整，结束当前维修周期（`ended_at`），时间戳按 #4 更新；`POST /api/work-orders/{id}/acceptance`（passed 分支进入 `pending_close` 并释放 `active_dedup_key`、无其他停机活跃工单时结束停机且设备回 `running`；rejected 分支必须填 `rework_reason`、进入 `returned` 并同事务生成新安全许可版本（检查项全部重置 `pending`、`HOLD`）；接口不接收附件）由操作工按本车间/自己报的范围执行；`POST /api/work-orders/{id}/close`（维修主管）`pending_close → completed`，仅存在 `active`/`partially_issued` 未发剩余预占时 409 `ACTIVE_RESERVATION_ON_CLOSE`，`issued`/`released` 已发未退视为已消耗、不自动退库。写 `acceptance_record`、状态历史与审计，接入幂等执行器。

**Blocked by:** #18 开工、返工、维修记录与设备状态; #19 备件目录、补货、预占与期初 receive seed; #20 发料、退库与释放; #4 决定暂停/恢复时间戳字段更新语义

**Status:** resolved

- [x] 提交验收要求维修记录完整并结束周期；非 `in_progress`/维修记录不完整/非本人被正确拒绝
- [x] `POST /api/work-orders/{id}/acceptance`（passed 分支）进入 `pending_close`、释放去重键、按规则结束停机并更新设备状态；不接收附件
- [x] rejected 必须填返工原因并进入 `returned`，同事务生成新许可版本 `HOLD`；返工后 `/start` 创建新周期（`is_rework=true, cycle_no+1`）
- [x] 关单校验活跃未发预占 409，`issued`/`released` 不强制退库；并发关单（C-12）唯一成功
- [x] E2E-01 正常闭环、E2E-03 返工闭环中本切片相关断言通过
- [x] 角色数据范围、幂等、状态历史与审计（按 #3）测试通过

## Context Pack

**必读**

- `docs/api.md#4.2 工单` — `submit-acceptance`、`acceptance`、`close` 端点与 passed/rejected 分支规则。
- `docs/design.md#4.4 停机与验收` — 验收通过结束停机并回 `running`、验收不通过重置许可为 `HOLD`。
- `docs/contracts/phase1-decisions.md#3.2 action 与字段集合` — 提交验收、验收通过/不通过、关单的审计前后字段。
- `docs/contracts/phase1-decisions.md#4. 时间戳更新语义（#04）` — 提交验收、验收与返工路径的周期和时间字段更新。
- `docs/permissions.md#2. 权限矩阵` — 维修工提交验收、操作工验收、维修主管关单的角色边界。
- `docs/permissions.md#5. 数据范围` — 操作工本车间/自己报的范围与越界 404 口径。
- `docs/testing.md#6.5 维修记录、验收、附件、更正` — 维修记录完整性、验收通过/不通过、不接收附件等用例。
- `docs/testing.md#5. 端到端场景（固定数据）` — E2E-01 正常闭环与 E2E-03 返工闭环的相关断言。

**按需**

- `docs/testing.md#4. 并发测试（唯一预期）` — 编写 C-12 并发关单测试时读。
- `docs/domain-model.md#2.2 工单与维修` — 核对 `acceptance_record`、`repair_cycle` 字段与唯一约束时读。

**明确不读**

- `docs/operations-rules.md` — SLA、通知、报表为后置口径，本单不涉及。
- `docs/data-license.md`、`docs/contracts/canonicalization.md`、`docs/archive/pre-coding-audit.md`、`docs/archive/research/core-architecture.md` — 与验收/关单实现无关。
- `docs/design.md` 的 AI 助手与放行门章节 — 后置能力，本单不读。

## Decision

- 提交验收、操作工验收、关单核心逻辑位于 `WorkOrderAcceptanceService`，HTTP 入口为 `WorkOrderAcceptanceController`，响应 `SubmitAcceptanceResponse` / `AcceptanceResponse` / `CloseWorkOrderResponse` 均落在 OpenAPI `WorkOrderActionResult` 内。三个端点统一走 `byte[] + IdempotencyKeys.requireValid + StrictRequestBody.decode + service 预校验 → IdempotentCommandExecutor`，非法状态迁移写 `work_order.transition_rejected`。
- `/submit-acceptance` 仅维修工 own；仅 `in_progress` 且当前周期 `repair_record` 完整；条件结束周期 `ended_at=now`，条件更新工单 `submit_acceptance_at=now`、`first_submitted_at=coalesce(原值,now)`，离开 `in_progress` 联动设备状态（有活跃停机且无其他 `in_progress` → `down`，仍有其他 `in_progress` → `maintenance`，无活跃停机 → `running`）；写状态历史与 `work_order.submitted_for_acceptance` 审计。
- `/acceptance` 仅操作工本车间设备或自己报的工单（否则 404）；passed 进入 `pending_close`（`active_dedup_key` 由生成列随状态释放，不再属开放工单）、写 `acceptance_record`、若无其他停机活跃工单（排除 `pending_close`/`completed`/`cancelled`）则结束停机 `ended_at=now` 且设备回 `running`（`retired` 不改设备）；rejected 要求非空 `rework_reason`，进入 `returned` 并同事务调用 `SafetyPermitService.resetToHold` 生成新版本许可（检查项全部重置 `pending`、`HOLD`）；审计字段按 §3.2，自由文本按 §3.1 截断至 500 码点并写 `truncated_fields`。
- `/close` 仅维修主管，锁工单行后检查是否存在 `active`/`partially_issued` 预占，存在返回 409 `ACTIVE_RESERVATION_ON_CLOSE`；`issued`/`released`/`returned` 不阻塞、不自动退库；条件更新 `completed` 写 `closed_at`/`closed_by`、状态历史与 `work_order.closed` 审计。
- 通知未落库：仓库尚无通知表与通知实现，本单按现有切片不实现通知。
- 外部 VM 真实 MySQL 8.4 全量测试：200 个测试，0 失败、0 错误、0 跳过；新增 `WorkOrderAcceptanceHttpIntegrationTest` 7 个与 `WorkOrderAcceptanceMySqlIntegrationTest` 3 个（含 E2E-01、E2E-03、非法参数、活动预占关单与 C-12 并发）全部通过。
