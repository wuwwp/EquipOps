# EquipOps：SLA 与报表口径（v15 精简实现，2026-12-27）

<!-- doc-meta
summary: 安全许可班次有效期、精简 SLA 时限与判定口径、报表口径与后续未实现报表参考。
tags: sla, safety-permit, operations, reports
-->

> **实现状态**：精简版 SLA 结果已落地：建单写 `due_response_at` / `due_resolve_at`，接单/首次提交验收即时判定，每分钟扫描超时；已实现 `GET /api/reports/sla`（仅维修主管）。站内通知中心、80% 提醒、其他报表（MTTR、停机、故障排行、备件消耗、工作台快照）**未实现**，本文 2 与 3.2–3.7 仅保留后续口径参考。
> 配套：[设计基线](design.md)、[领域数据模型](domain-model.md)、[API 契约](api.md)、[角色权限矩阵](permissions.md)。

## 1. 许可班次与精简 SLA

### 1.1 安全许可有效期（精简版）
- 配置项：`equipops.permit.shift-starts`，默认按升序 `00:00、08:00、16:00`（Asia/Shanghai），三段固定班次；启动时校验恰好 3 项、严格递增互异。最后一段从前一日 16:00 到次日 00:00；数据库时间统一存 UTC。
- 放行结果（`RELEASE`）写入 `safety_permit.valid_from = 放行时刻`、`valid_until = 当前班次结束`，有效区间 `[valid_from, valid_until)`；任一为空或非 `RELEASE` 均不得施工。旧放行不回填，空值在开工/复工闸门拒绝。
- 许可放行必须满足：必需阻断项（按 `sla_class` 标准集合构造）全部满足，`submitted_by` 等于工单当前 `assigned_to`，且阻断项 `submitted_at`、必需审批项 `reviewed_at` 都与放行评估时刻在同一班次实例（含日期）；跨班未完成审批不能沿用，需维修工重新确认，A/B 再重新审批。
- 暂停期间（`paused`）和在修期间（`in_progress`）允许重新确认、提交与审批安全许可并生成新版本，不改变工单状态、不结束暂停、不清缺料、不改发料基线；已暂停工单复工仍需重新提交并通过当班有效许可闸门。
- 开工/返工/复工使用同一操作时刻 `t` 验证：版本一致、`RELEASE`、`valid_from <= t < valid_until`，且必需检查项人员与班次仍满足要求。

### 1.2 等级与时限（默认值冻结）
| 等级 `sla_class` | 响应时限（创建 → 首次接单） | 修复时限（创建 → 首次提交验收） |
|---|---:|---:|
| A | 30 分钟 | 240 分钟（4 小时） |
| B | 60 分钟 | 480 分钟（8 小时） |
| C | 240 分钟 | 1440 分钟（24 小时） |

- 配置项：`equipops.sla.response-a/b/c`、`equipops.sla.resolve-a/b/c`（Duration，默认值同上）。
- `sla_class` 建单时从 `equipment.criticality` 快照。建单同一时刻使用同一 `created_at` 写入 `due_response_at = created_at + 响应时限`、`due_resolve_at = created_at + 修复时限`；调参只影响新单，不修改已有或合并的工单。
- 目标时长取 `due_* - created_at`。

### 1.3 计时、暂停与判定
- 响应结束点：首次 `accepted_at`；响应不扣暂停。修复结束点：首次 `first_submitted_at`；修复扣全量暂停（返工不重置结束点与结果）。
- 修复已用时间 `elapsed(t) = t - created_at - Σ(全部暂停区间与 [created_at, t) 的重叠时长)`；未结束暂停截到 `t`。
- 判定：`elapsed <= 目标时长` → `met`；`elapsed > 目标时长` → `breached`；在此之前为 `pending`。
- 接单/首次提交验收时在原事务内只判仍为 `pending` 的对应结果一次；终值 `met`/`breached` 之后不可改。
- 每分钟扫描任务（Spring Scheduling，可注入 `Clock`）：先预选命中的工单 ID，再逐单开短事务锁工单行，锁内读取最新状态、结束点、结果与全部暂停，使用同一时刻 `t` 重算；仅当对应结束点尚未发生且严格超时，才对 `pending` 条件写 `breached`；等于目标截止时点仍保持 `pending`，重复扫描更新数为 0。单张工单处理异常时记录工单号并回滚该单，不中断本轮其余候选（2026-12-27 复审修复）。
- 旧数据 `due_*` 为空：扫描跳过并保持 `pending`，不报错、不补算，也不计入报表有效数。
- 取消工单在报表查询时按当前 `status <> 'cancelled'` 排除；`pending` 不计入有效样本。

## 2. 通知（后续设计，当前未实现）
- 当前精简版不发站内通知、不做 80% 提醒，仅写 `audit_log`（如 `work_order.resumed`）。v14 通知接收人、事件通知与定时升级表仅作后续设计参考，不属于当前实现范围。

## 3. 报表口径

### 3.1 已实现：`GET /api/reports/sla?from=&to=`
- 仅维修主管可访问（权限码 `report:sla:read`）。`from`、`to` 必填、带时区偏移的 ISO-8601 日期时间，按上海时区解释区间 `[from, to)`；倒置或超过 366 天 → 400 `VALIDATION_ERROR`。
- 响应回显 `from`、`to`（Asia/Shanghai 偏移格式）、`timezone: "Asia/Shanghai"` 与 `definition`；返回 `response` 与 `resolve` 各含 `{breachedCount, validCount, overdueRate}`。
- 统计范围：`created_at` 落在 `[from, to)`、查询时 `status <> 'cancelled'`、且对应 `due_*` 非空的工单；有效样本仅含 `met` + `breached`（`pending` 不进分母）。
- `overdueRate = breachedCount / validCount`，为 0–1 小数、最多 4 位；`validCount = 0` 时返回 `null`（有样本且零超时返回 `0`）。界面名称固定为「响应超时率」「首次提交验收超时率」。
- **当前主数据快照口径（非历史时点复原）**：历史区间按查询时当前 `status` 过滤；区间后取消的工单不再计入，属于已声明限制，`definition` 与界面均明示。

### 3.2 后续未实现报表（v14 口径参考）
- 通用有效工单：查询时 `status <> 'cancelled'`；被取消工单不计入 MTTR、故障排行、SLA 超时率。
- MTTR：数据源 `repair_cycle`，`ended_at` 落在区间内；单周期时长 `(ended_at - started_at - pause_seconds) / 60` 最小 0；无周期返回 `null`。
- 停机时长/停机率：`downtime` 与区间重叠时长求和；停机次数按 `started_at` 落在区间计数；停机率 = 停机总时长 ÷（在册台数 × 区间小时数）× 100%。
- 故障排行：`work_order.created_at` 落在区间，按 `fault_type_code` 分组降序、同次数按代码升序。
- 备件消耗：`stock_movement` 区间内 `issue` 减 `return` 净消耗；关单不自动退库，已发料视为已消耗。
- 报表统一返回 `from`、`to`、时区与 `definition` 口径说明字段，便于核对。