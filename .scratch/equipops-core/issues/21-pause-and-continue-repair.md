# 21: 暂停与恢复维修

**What to build:** 暂停与恢复维修纵向切片：`POST /api/work-orders/{id}/pause`（维修工 own 或维修主管）允许 `accepted`/`in_progress → paused`，`reason` 仅 `waiting_parts`、`note` 可选 ≤200 字；从 `accepted` 暂停时要求最新安全许可为 `RELEASE`（否则 409 `SAFETY_PERMIT_NOT_RELEASED`）；写 `work_order_pause` 行、工单暂停快照（`paused_from_status`/`pause_reason`/`pause_note`/`pause_started_at`）、状态历史与审计，并联动设备状态。`POST /api/work-orders/{id}/continue-repair`（维修工 own 或维修主管）处理 `paused → in_progress`，必须带 `expected_permit_version`，校验最新许可版本一致且 `RELEASE`（分别 409 `PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`），且自本次 `pause_started_at` 以来该工单有 `issue` 流水（否则 409 `CONTINUE_CONDITION_NOT_MET`）；闭合打开的暂停区间并计算 `duration_seconds`，无维修周期时创建 `cycle_no=1`、有周期时累加 `pause_seconds`，不新建周期；补货不自动恢复；时间戳按 #4 决策更新。

**Blocked by:** #18 开工、返工、维修记录与设备状态; #20 发料、退库与释放; #4 决定暂停/恢复时间戳字段更新语义

**Status:** ready-for-agent

- [ ] `accepted → paused`（须最新 `RELEASE`）与 `in_progress → paused` 均正确写暂停区间、工单快照、历史与审计
- [ ] 非法 `reason`/超长 `note`/重复暂停/错误角色返回正确 400/409/403/404
- [ ] `continue-repair` 版本与 `RELEASE` 校验、无 `issue` 流水 409 `CONTINUE_CONDITION_NOT_MET`、补货不自动恢复均通过测试
- [ ] 无周期恢复创建 `cycle_no=1`；有周期恢复累加 `pause_seconds` 且不新建周期；暂停区间闭合与 `duration_seconds` 正确（§6.1）
- [ ] E2E-02 暂停—补货—预占—发料—恢复路径通过；设备状态联动与 #4 时间戳语义正确
- [ ] 幂等、权限与并发测试通过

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
- `docs/data-license.md`、`docs/contracts/canonicalization.md`、`docs/archive/pre-coding-audit.md`、`docs/research/core-architecture.md` — 与暂停/恢复实现无关。
- `docs/design.md` 的 AI 助手与放行门章节 — 后置能力，本单不读。
