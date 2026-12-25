# EquipOps：SLA、通知与报表口径（v14，冻结）

> **整篇为后续设计（当前未实现）**：当前只建单时快照 `sla_class`，不计算 SLA 结果、不发通知、不建通知/报表接口与表。以下口径仅用于后续实现与验收。

> 配套：[设计基线](design.md)、[领域数据模型](domain-model.md)、[API 契约](api.md)。
> 本文冻结一期可验收的 SLA 具体值、通知策略与报表统计口径；对应功能实现后，测试断言以本文为准。**第一阶段范围注记（2026-12-22）**：本文是 v14 全量产品基线，SLA、通知与报表均属后续阶段，不在第一阶段实现范围；第一阶段只保留建单时 `sla_class` 快照，不计算响应/解决时限与结果、不发送通知、不提供报表接口。**第三阶段注记（2026-12-23）**：只读 AI MVP 不发送通知、不建复核队列、不实现 SLA/报表；`review_required` 仅前端提示。其余仍以后置为准。第一阶段已实现范围以 `openapi/equipops-v1.yaml` 与 `docs/archive/research/core-architecture.md` §1 为准。

## 1. SLA

### 1.1 等级与时限（一期基线，可配置但默认值冻结）
| 等级 `sla_class` | 响应时限（创建 → 首次已接单） | 解决时限（创建 → 首次待验收） |
|---|---:|---:|
| A | 30 分钟 | 240 分钟（4 小时） |
| B | 60 分钟（1 小时） | 480 分钟（8 小时） |
| C | 240 分钟（4 小时） | 1440 分钟（24 小时） |

- 配置项：`equipops.sla.response-minutes.A/B/C`、`equipops.sla.resolve-minutes.A/B/C`；默认值同上，测试使用默认值。
- `sla_class` 在创建工单时从 `equipment.criticality` 复制快照；修改优先级或设备关键等级不重算 `due_response_at` / `due_resolve_at`。
- `due_response_at = created_at + 响应时限`；`due_resolve_at = created_at + 解决时限`。两者是创建时冻结的**未计停表基线**，仅作展示参考；80% 提醒、超时判定与结果一律按 1.2 的 `elapsed(now)` 动态计算（等价于动态截止时间 = 基线 + 已发生的暂停时长）。

### 1.2 计时与停表
- 响应 SLA 结束点：首次 `accepted_at`（转单后新维修工再次接单不覆盖首次时间）。
- 解决 SLA 结束点：首次进入 `pending_acceptance` 的时间 `first_submitted_at`。验收退回返工不重置解决 SLA，也不新增解决时限。
- 暂停停表：`paused` 区间（`work_order_pause` 表中 `started_at` 到 `ended_at`）不计入响应/解决已用时间；由于暂停只可能发生在 `accepted` 之后，实际影响的是解决 SLA 的未结束部分。仍在暂停中的工单按 `now` 作为区间结束估算已用时间。
- 已用时间 `elapsed(now) = now - created_at - Σ(暂停区间与 [created_at, now] 的重叠时长)`。
- 结果判定：
  - 响应：`accepted_at` 写入时，按 `elapsed(accepted_at)` 与响应时限比较：`<=` → `met`，`>` → `breached`；在此之前为 `pending`。
  - 解决：`first_submitted_at` 写入时按 `elapsed(first_submitted_at)` 比较，规则同上。
  - 定时任务发现 `pending` 且 `elapsed(now) > 时限` 时，把结果置为 `breached`；之后即使完成也保持 `breached`。

### 1.3 定时任务
- 每分钟执行一次（Spring Scheduling，单实例；可注入 `Clock` 供测试快进）。
- 对每个开放工单（`pending_dispatch`…`returned`；`pending_close`/`completed`/`cancelled` 不再检查，其中 `pending_close` 的响应/解决 SLA 都已结束）检查未结束的 SLA（响应：尚未 `accepted`；解决：尚未首次 `pending_acceptance`）：
  - 已用时间 ≥ 时限 × 80% 且 < 时限 → 发一次 80% 提醒；
  - 已用时间 > 时限 → 发一次超时通知 + 置 `breached` + 写审计 `sla.escalated`。
- 定时通知用 `notification.dedup_key` 唯一约束保证幂等：
  - `sla:{work_order_id}:{response|resolve}:80`
  - `sla:{work_order_id}:{response|resolve}:overdue`
- 每次运行重算，重复运行不会重复发通知。

## 2. 通知（一期：仅站内 `in_app`）

- 渠道：数据库 `notification` 表；前端进入页面/刷新/轮询（如 30 秒）拉取未读；不做 SSE、邮件、短信、App 推送。
- 通知在业务事务提交后写入（同事务写 `notification` 行即可；站内无外发，不需要 outbox）。
- **“报修人”接收人规则（冻结）**：取 `work_order.reporter_id`；当 `reporter_id` 为空（告警建单）时，改为通知该设备所属车间的全部启用操作工账号（`user.role='operator' and user.workshop=equipment.workshop and enabled=1`，按 `user.id` 升序）；若不存在此类账号，回退通知维修主管。人工报修/主管代报修的 `reporter_id` 为当时登录用户。

### 2.1 事件通知（实时，每条业务事件一次）
| 触发 | 接收人 | 类型 |
|---|---|---|
| 主管派单 | 被派维修工 | `work_order_dispatched` |
| 维修工接单 | 维修主管 | `work_order_accepted` |
| 维修工申请转单 | 维修主管 | `transfer_requested` |
| 主管审批转单 | 申请人（原维修工） | `transfer_reviewed` |
| 安全许可进入 `APPROVAL_REQUIRED`（维修工提交确认后） | 维修主管 | `safety_approval_required` |
| 主管审批安全许可（批准/拒绝） | 负责维修工 | `safety_approval_result` |
| 工单进入暂停（waiting_parts） | 备件员 + 维修主管 | `work_order_paused` |
| 工单恢复维修 | 报修人 + 维修主管 | `work_order_continued` |
| 维修工提交验收 | 操作工（报修人） | `acceptance_submitted` |
| 操作工验收通过 | 维修主管 | `acceptance_passed` |
| 操作工验收不通过（退回返工） | 负责维修工 | `acceptance_rejected` |
| 主管关单 | 负责维修工 + 报修人 | `work_order_closed` |
| 主管取消工单 | 报修人（按“报修人接收人规则”）；若已指派（`assigned`/`accepted`/`paused`）则通知负责维修工 | `work_order_cancelled` |
| AI 建议进入复核队列：低依据（`low_evidence`）、无依据（`no_evidence`）、证据冲突（`evidence_conflict`）、模型/检索失败（`tool_failure`）、输入含仅本地内容被剔除（`input_redaction`）、Java 二次许可校验失败（`license_violation`）——任何 `agent_review` 创建时 | 维修主管 | `ai_review_required` |
| 维修工补证据后重开 AI 复核（`needs_more_evidence → pending`） | 维修主管 | `ai_review_required` |
| 主管完成 AI 复核（approved/rejected/needs_more_evidence） | 发起 AI 建议的维修工 | `ai_review_result` |

> 注：主管审批安全许可的结果同时体现在工单详情；`safety_approval_result` 只发给负责维修工。

### 2.2 定时/升级通知
| 触发 | 接收人 | 类型 |
|---|---|---|
| 响应/解决 SLA 到 80% | 当前责任人：`pending_dispatch` → 维修主管；`assigned` → 被派维修工 + 维修主管；`accepted`/`in_progress`/`paused` → 负责维修工（`accepted` 起响应 SLA 已结束，只剩解决 SLA；`paused` 停表）。`pending_acceptance`/`returned`/`pending_close` 时响应与解决 SLA 均已判定，不再发送定时 SLA 通知 | `sla_80pct` |
| 响应/解决 SLA 超时 | 维修主管 | `sla_overdue`（同时写审计 `sla.escalated`） |

### 2.3 幂等
- 定时通知：`dedup_key` 唯一，重复运行不重发。
- 事件通知：由触发它的业务写接口的 `Idempotency-Key` 保证不重复触发；业务状态迁移失败/重复回放不会再次写通知。
- AI 复核通知：一次 `agent_review` 记录对应一条 `ai_review_required` 通知（不设 dedup_key，由触发请求的幂等记录保证不重复）。

## 3. 报表口径（一期）

统计区间 `[from, to)`，**`from`、`to` 必填**，区间 ≤ 366 天；缺失/格式错/倒置/超长 → 400 `VALIDATION_ERROR`；时区按工厂本地时区（Asia/Shanghai）解释后转 UTC 查询。

### 3.0 统一口径名称（v13，冻结）
**当前主数据快照口径（非历史时点复原）**：历史区间报表按查询时当前 `work_order.status` / 设备在册状态过滤（例如区间后取消的工单不再计入历史区间的有效工单，区间后报废的设备不再计入在册台数）；区间后取消/报废会改变历史结果，属于**已声明限制**。所有报表响应 `definition` 字段与界面均明示该口径。

### 3.1 工单统计范围（通用）
- **有效工单**：指定统计范围内，查询时 `status` 不为 `cancelled` 的工单。
- 被取消工单不计入 MTTR、故障排行、SLA 达成率。
- 所有报表返回所用 `from`/`to`、时区与 `definition` 口径说明字段（含“当前主数据快照口径（非历史时点复原）”及变动限制），便于核对。

### 3.2 MTTR（平均维修时间）
- 数据源：`repair_cycle`。
- 范围：`ended_at` 落在 `[from, to)` 的周期，且所属工单有效。
- 单周期时长（分钟）= `(ended_at - started_at - pause_seconds) / 60`，最小 0。
- `MTTR = 所有周期时长之和 ÷ 周期数`；返工周期（`is_rework=true`）分别计入；无周期时返回 `null`，界面显示“暂无数据”。
- 报表同时返回周期数。

### 3.3 停机时长与停机率
- 数据源：`downtime`。
- 停机总时长（分钟）= 每条停机记录与 `[from, to)` 的重叠时长（`min(ended_at 或 now, to) - max(started_at, from)`，负值记 0）之和；同一设备同时最多一条活跃停机，不会重复。
- 停机次数 = `started_at` 落在 `[from, to)` 的停机记录数。
- **停机率（日历口径）** = 停机总时长 ÷（在册空压机台数 × 区间小时数）× 100%，保留 1 位小数；在册台数 = 统计时 `status != 'retired'` 的空压机数。

### 3.4 故障排行
- 数据源：`work_order`。
- 范围：`created_at` 落在 `[from, to)` 的有效工单，按 `fault_type_code`（标准故障类型代码）分组计数；
- 按次数降序、同次数按 `fault_type_code` 升序；返回故障类型中文名（`fault_type.name`）。

### 3.5 备件消耗
- 数据源：`stock_movement`。
- 范围：`created_at` 落在 `[from, to)` 的 `issue` / `return` 流水。
- 净消耗 = Σ`issue`.quantity − Σ`return`.quantity，按备件分组；同时返回 issue、return 原始数量；无消耗不展示。
- **关单与退回口径**：关单只阻止 `active`/`partially_issued`（还有未发剩余预占）；`issued`/`released` 中已发未退部分**视为已消耗**，关单不强制退库、**不自动退库**（仍允许自愿退库）；报表/界面注明“关单不自动退库，已发料视为已消耗”。

### 3.6 SLA 达成率
- 数据源：`work_order.response_sla_result` / `resolve_sla_result`。
- 范围：统计区间内创建（`created_at` 落在 `[from, to)`）的有效工单。
- 响应达成率 = `response_sla_result='met'` 的工单数 ÷（`met` + `breached`）；`pending` 不计入分母。
- 解决达成率同理。
- 分母为 0 时返回 `null`，界面显示“暂无数据”。

### 3.7 工作台（实时快照，非区间报表）
- 今日待派单数、维修中数、待验收数、待关单数、当前超时工单数（`status` 不为 `completed`/`cancelled`，且 `response_sla_result='breached'` 或 `resolve_sla_result='breached'`）、当前未结束停机数、当日 MTTR（按 3.2 以今天 `[00:00, now]` 计算）。
- 工作台与所有区间报表均采用**当前主数据快照口径（非历史时点复原）**。
