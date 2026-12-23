# 21: 暂停与恢复维修

**What to build:** 暂停与恢复维修纵向切片：`POST /api/work-orders/{id}/pause`（维修工 own 或维修主管）允许 `accepted`/`in_progress → paused`，`reason` 仅 `waiting_parts`、`note` 可选 ≤200 字；从 `accepted` 暂停时要求最新安全许可为 `RELEASE`（否则 409 `SAFETY_PERMIT_NOT_RELEASED`）；写 `work_order_pause` 行、工单暂停快照（`paused_from_status`/`pause_reason`/`pause_note`/`pause_started_at`）、状态历史与审计，并联动设备状态。`POST /api/work-orders/{id}/continue-repair`（维修工 own 或维修主管）处理 `paused → in_progress`，必须带 `expected_permit_version`，校验最新许可版本一致且 `RELEASE`（分别 409 `PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`），且自本次 `pause_started_at` 以来该工单有 `issue` 流水（否则 409 `CONTINUE_CONDITION_NOT_MET`）；闭合打开的暂停区间并计算 `duration_seconds`，无维修周期时创建 `cycle_no=1`、有周期时累加 `pause_seconds`，不新建周期；补货不自动恢复；时间戳按 #4 决策更新。

**Blocked by:** #18 开工、返工、维修记录与设备状态; #20 发料、退库与释放; #4 决定暂停/恢复时间戳字段更新语义

**Status:** resolved

- [x] `accepted → paused`（须最新 `RELEASE`）与 `in_progress → paused` 均正确写暂停区间、工单快照、历史与审计
- [x] 非法 `reason`/超长 `note`/重复暂停/错误角色返回正确 400/409/403/404
- [x] `continue-repair` 版本与 `RELEASE` 校验、无 `issue` 流水 409 `CONTINUE_CONDITION_NOT_MET`、补货不自动恢复均通过测试
- [x] 无周期恢复创建 `cycle_no=1`；有周期恢复累加 `pause_seconds` 且不新建周期；暂停区间闭合与 `duration_seconds` 正确（§6.1）
- [x] E2E-02 暂停—补货—预占—发料—恢复路径通过；设备状态联动与 #4 时间戳语义正确
- [x] 幂等、权限与并发测试通过

## Context Pack

**必读**

- `docs/api.md#4.2 工单` — `/pause` 与 `/continue-repair` 的请求体、状态门槛、409 错误码与通知。
- `docs/design.md#3. 工单状态机` — `accepted`/`in_progress → paused → in_progress` 的暂停与周期语义。
- `docs/contracts/phase1-decisions.md#4. 时间戳更新语义（#04）` — 暂停、恢复路径的时间戳与暂停快照更新表。
- `docs/contracts/phase1-decisions.md#3.2 action 与字段集合` — `work_order.paused`、`work_order.resumed` 审计前后字段。
- `docs/permissions.md#2. 权限矩阵` — 维修工 own 与维修主管可暂停/恢复的角色边界。
- `docs/permissions.md#5. 数据范围` — 维修工 own 数据范围与越界 404 口径。
- `docs/testing.md#6.1 状态机、维修周期与返工` — 暂停/恢复周期创建、`pause_seconds` 与许可闸门用例。

**按需**

- `docs/api.md#6. 事务与并发约定（实现约束）` — 实现锁工单行、许可版本校验与设备状态联动时读。
- `docs/domain-model.md#2.2 工单与维修` — 核对 `work_order_pause`、`repair_cycle` 字段与暂停快照约束时读。
- `docs/testing.md#5. 端到端场景（固定数据）` — 运行 E2E-02 暂停—补货—预占—发料—恢复路径时读。

**明确不读**

- `docs/operations-rules.md` — SLA、通知、报表为后置口径，本单不涉及。
- `docs/data-license.md`、`docs/contracts/canonicalization.md`、`docs/archive/pre-coding-audit.md`、`docs/archive/research/core-architecture.md` — 与暂停/恢复实现无关。
- `docs/design.md` 的 AI 助手与放行门章节 — 后置能力，本单不读。

## Decision

- 暂停/恢复核心逻辑位于 `WorkOrderProgressService`，HTTP 入口为 `WorkOrderProgressController`，响应为 `PauseWorkOrderResponse` / `ContinueRepairResponse`（字段均落在 OpenAPI `WorkOrderActionResult` 内）。`/pause` 仅 `accepted`/`in_progress → paused`，`reason` 仅 `waiting_parts`、`note` 按 Unicode 码点 ≤200；从 `accepted` 暂停校验最新许可为 `RELEASE`，从 `in_progress` 暂停不校验许可。同事务写 `work_order_pause`、工单暂停快照、状态历史与 `work_order.paused` 审计；仅从 `in_progress` 暂停联动设备状态（有活跃停机且无其他 `in_progress` → `down`，仍有其他 `in_progress` → `maintenance`，无活跃停机 → `running`）。
- `/continue-repair` 必填整数 `expected_permit_version`，先校验最新许可版本一致与 `RELEASE`，再要求自本次 `pause_started_at` 起存在本工单 `issue` 流水；闭合暂停区间写 `duration_seconds`，无周期创建 `cycle_no=1`、`is_rework=false`、`pause_seconds=0`，已有未结束周期累加 `pause_seconds` 且不新建周期；按 #4 决策覆写 `start_repair_at`、写 `pause_ended_at` 并保留暂停快照；有活跃停机关联时设备置 `maintenance`，写状态历史与 `work_order.resumed` 审计。非法状态迁移写 `work_order.transition_rejected`，两接口均接入幂等执行器。
- 审查补正：`start`、`pause`、`continue-repair`、`repair-record` 四个 JSON 写端点统一改为 `byte[]` + `StrictRequestBody.decode` + service 预校验后再进入幂等执行器，避免同 key 重放绕过整数类型校验（如 `2.0`）及非法 UTF-8 字符串落库；补对应 HTTP 回归测试。MySQL 测试 `pauseAndContinueInProgressAccumulatePauseSecondsInMysql` 的期望值按测试自身 `T1=T0+5min`、`T2=T0+10min` 修正为 300 秒/累计 390 秒。
- 通知未落库：当前仓库尚无通知表与通知实现，本单按现有切片不实现“通知备件员+主管 / 报修人+主管”。
- 外部 VM 真实 MySQL 8.4 全量测试：190 个测试，0 失败、0 错误、0 跳过；`WorkOrderProgressHttpIntegrationTest` 8 个、`WorkOrderProgressMySqlIntegrationTest` 7 个（含 E2E-02、暂停/恢复累计与并发锁顺序 3 个新用例）全部通过。
