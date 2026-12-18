# EquipOps 领域数据模型（v6）

> 本文是 EquipOps 一期数据模型基线，配套：[设计基线](design.md)、[API 契约](api.md)、[角色权限矩阵](permissions.md)、[SLA、通知与报表口径](operations-rules.md)、[测试设计](testing.md)。
> 时间统一存 UTC，界面显示本地时间；金额 `decimal(14,2)`；工时 `decimal(6,2)`；数量整数或 `decimal(12,2)`；时间列用 `datetime(3)`；主键 `bigint` 自增；字符集 `utf8mb4`；引擎 `InnoDB`。
> SQL 关键字一律小写（`select`/`insert`/`create table` 等）。

## 1. 枚举值

### 工单状态 `work_order.status`
| 值 | 中文 | 说明 |
|---|---|---|
| `pending_dispatch` | 待派单 | 工单刚创建 |
| `assigned` | 已派单 | 主管已派给维修工 |
| `accepted` | 已接单 | 维修工已接单；安全许可在此阶段评估 |
| `in_progress` | 维修中 | 安全许可放行且开始维修；该周期进入时创建周期记录 |
| `paused` | 暂停 | 一期仅 `waiting_parts`（等备件）；可从已接单或维修中进入 |
| `pending_acceptance` | 待验收 | 维修工提交验收；维修周期在此结束 |
| `returned` | 退回返工 | 验收不通过；安全许可重置 |
| `pending_close` | 待关单 | 操作工验收通过，等主管关单；仍属开放工单（去重），但**不属于停机活跃工单** |
| `completed` | 已完成 | 主管关单；不可修改（修正走 `work_order_correction`） |
| `cancelled` | 已取消 | 仅待派单、已派单、已接单，或暂停且尚未开始任何维修周期；另可由主管合并（`merged_into_work_order_id`）取消 |

开放工单集合（去重规则用）：`pending_dispatch, assigned, accepted, in_progress, paused, pending_acceptance, returned, pending_close`；`completed, cancelled` 不算开放。
`assigned` 也可由“转单批准”从 `accepted` 退回产生（新维修工重新接单）。
**停机活跃工单集合**：关联工单中状态不在 `pending_close`、`completed`、`cancelled` 的工单（即 `pending_close` 不再计入停机活跃工单；进入 `pending_close` 即视为维修/验收结束，停机可结束）。

### 暂停原因 `work_order.pause_reason`
一期只有 `waiting_parts`（等备件）。`other`、`waiting_window` 放二期（停机窗口未批在安全许可里体现为待审批，不进入暂停）。

### 工单来源 `work_order.source_type`
`alarm`（模拟告警）、`manual_report`（扫码/H5 手工报修、维修主管电脑端代报修）；二期：`inspection`、`maintenance_plan`。

### 设备来源 `equipment_event.source_type`
一期：`alarm`、`telemetry`、`manual_report`。

### 优先级 `work_order.priority`
`urgent`（紧急）、`high`（高）、`medium`（中）、`low`（低）。

### 设备关键等级 `equipment.criticality` / 工单 SLA 等级 `work_order.sla_class`
`A`、`B`、`C`。`sla_class` 创建工单时从 `equipment.criticality` 复制快照。

### 设备状态 `equipment.status`
`running`（运行）、`down`（停机待修）、`maintenance`（维修中）、`retired`（报废，二期；一期仅种子字段）。
一期转换规则（事件驱动，见 2.1）：
- 创建活跃停机记录 → `down`；
- 设备有活跃停机且任一关联工单处于 `in_progress` → `maintenance`；
- 工单离开 `in_progress`（暂停/待验收/退回返工等）后，若该设备没有其他 `in_progress` 工单：有活跃停机 → `down`，无活跃停机（工单未停机）→ `running`；
- 停机结束 → `running`；
- 无活跃停机且无停机活跃工单（状态不在 `pending_close`/`completed`/`cancelled`）→ `running`。

### 安全许可结果 `safety_permit.result`
`HOLD`（阻断）、`APPROVAL_REQUIRED`（待审批）、`RELEASE`（放行）。

### 安全许可检查项 `safety_permit_check.check_code`
完整检查（A/B 类）：
- 阻断项 `blocking`：`loto`（上锁挂牌）、`energy_isolation`（能源隔离验证）、`technician_qualified`（维修工资质）、`work_instruction_approved`（批准版作业指导书）、`key_equipment_permit`（关键设备安全作业许可）；
- 审批项 `approval`：`shutdown_window`（停机窗口）、`emergency_work_escalation`（紧急作业升级）。

简化检查（C 类）：只有 `loto`（阻断项）。

检查项状态 `safety_permit_check.status`：`pending`（未提交/待审批）、`satisfied`（阻断项已满足）、`failed`（阻断项不满足）、`approved`（审批项已批准）、`rejected`（审批项已拒绝）。

### 安全许可风险等级 `safety_permit.risk_level`
`simplified`（C 类简化检查）、`full`（A/B 类完整检查）。

### 转单状态 `work_order_transfer.status`
`pending`（待审批）、`approved`（已批准）、`rejected`（已拒绝）。

### 疑似重复裁决
`work_order_source_event.dedup_review_status`：`none`（自动并入，无需裁决）、`pending`（疑似重复，待主管查看）、`resolved_merged`（主管确认并入原单）、`resolved_separate`（主管判定为不同问题；记录意见，仍需原单完成/取消后才可另建新单）。
`dedup_review_reason`：`over_300s`（超过 300 秒）、`content_conflict`（调用方明确给出的标准 `fault_type_code` 与原开放工单相同而因此并入，但事件原始文本/原始码命中另一个故障类型的别名，内容自相矛盾）。
- 自由文本映射不唯一（同时命中多个故障类型且调用方未给 `fault_type_code`）时，**不并入任何工单**：返回 400 `FAULT_TYPE_AMBIGUOUS`（带候选 code），不建单、不写来源事件。

### 故障类型字段命名（统一）
- `fault_type.code`：标准故障类型代码（如 `overheat`）。
- `work_order.fault_type_code`：标准故障类型代码；去重键 `dedup_key = equipment_id + ":" + fault_type_code`、报表分组、接口过滤都用它。
- `work_order.source_fault_code`：原始设备/告警故障码（如 `E057`，可空），只用于展示和追溯。
- 告警请求里的 `alarm_code` 是原始设备码：写入 `equipment_event.payload.alarm_code` 并快照到 `work_order.source_fault_code`；`fault_type_code` 必须由请求显式给出或由 `alarm_code`/`raw_fault_text` 在 `fault_type.aliases` 中唯一映射得出；映射不到 → 400 `FAULT_TYPE_UNKNOWN`；映射不唯一 → 400 `FAULT_TYPE_AMBIGUOUS`；两种情况都不落库、不建单。

### 备件预占状态 `spare_part_reservation.status`
`active`（预占中）、`partially_issued`（部分发料，剩余仍预占）、`issued`（已全部发料）、`released`（未发料部分已释放；若发过料则仍有已发料待退）、`returned`（已发料部分已全部退回）。
状态转换：`active → partially_issued → issued`；`active/partially_issued → released`；`issued/partially_issued/released（仅 issued_quantity>0）→ returned`（全部已发料退回后置 `returned`；部分退回时保持原状态并累加 `returned_quantity`）。剩余预占 = `quantity - issued_quantity - released_quantity`。
约束：`quantity > 0`（写入时校验）、`issued_quantity + released_quantity <= quantity`、`returned_quantity <= issued_quantity`、各数量字段 ≥ 0。

### 停机状态 `downtime.status`
`active`（进行中）、`ended`（已结束）。

### 停机关联类型 `downtime_work_order.relation_type`
`primary`（创建停机的工单）、`linked`（后续关联工单）、`merged`（被取消/合并的工单）。

### 库存流水类型 `stock_movement.type`
一期：`receive`（补货入库）、`issue`（发料）、`return`（退库）；二期：`adjust`（盘点调整）。

### 角色 `user.role`
一期：`operator`、`technician`、`supervisor`、`storekeeper`；二期：`production_manager`、`admin`。一期一个账号只有一个角色。

### 验收结果 `acceptance_record.result`
`passed`（通过）、`rejected`（不通过）。

### 通知类型 `notification.type`
`work_order_dispatched`、`work_order_accepted`、`transfer_requested`、`transfer_reviewed`、`safety_approval_required`、`safety_approval_result`、`work_order_paused`、`work_order_continued`、`acceptance_submitted`、`acceptance_passed`、`acceptance_rejected`、`work_order_closed`、`work_order_cancelled`、`work_order_merged`、`sla_80pct`、`sla_overdue`、`ai_review_required`、`ai_review_result`。渠道一期只有 `in_app`（站内）。

### 幂等记录状态 `idempotency_record.state`
`processing`（处理中）、`completed`（已完成）。

### AI 依据标签 `agent_run.evidence_label`
`sufficient`（依据充分）、`limited`（依据有限）、`manual_review_required`（需要人工复核）、`no_evidence`（未找到相关依据）。

### AI 运行状态 `agent_run.status`（唯一映射）
- `succeeded`：模型调用成功且输出可解析（依据标签可以是 `sufficient`/`limited`/`manual_review_required`/`no_evidence`；若输入被剔除部分 `local_only` 重叠内容但仍可调用模型，则证据标签固定为 `manual_review_required` 并建复核）。
- `degraded`：模型调用失败（超时/429/500/参数错误/输出不可解析），或输入被**整体剔除**而无法调用模型，但本地手册检索有结果：返回 `local_excerpts`、`evidence_label=manual_review_required`、无 AI 建议、`review_required=true`。
- `failed`：模型调用失败且本地手册检索无结果或失败，或输入被整体剔除且本地检索无结果：无任何输出，`evidence_label=manual_review_required`、`review_required=true`。
- 输入剔除的四种组合：{部分剔除，整体剔除} × {本地检索有结果，无结果}：
  1. 部分剔除 + 本地有结果 + 模型成功 → `succeeded`、`input_redacted=true`、`manual_review_required`、复核 `input_redaction`；
  2. 部分剔除 + 模型失败（无论本地有无结果）→ 按模型失败分支：本地有结果 `degraded` / 无结果 `failed`、`input_redacted=true`，复核原因仍记 `input_redaction`（优先于 `tool_failure`）；
  3. 整体剔除 + 本地有结果 → `degraded`、`input_redacted=true`、`manual_review_required`、复核 `input_redaction`；
  4. 整体剔除 + 本地无结果 → `failed`、`input_redacted=true`、`manual_review_required`、复核 `input_redaction`。
  以上任一产生复核的情况都写 `agent_review` 并发 `ai_review_required` 通知给维修主管。

### AI 复核原因 `agent_review.reason`
`low_evidence`（依据有限）、`no_evidence`（无依据）、`evidence_conflict`（证据冲突）、`tool_failure`（模型/检索失败）、`input_redaction`（用户输入含仅本地内容被剔除）。同一运行的复核原因优先级：`input_redaction` > `tool_failure` > `evidence_conflict` > `no_evidence`/`low_evidence`（只建一条复核记录）。每次创建 `agent_review` 都发一条 `ai_review_required` 通知给维修主管（不设 dedup_key，由触发它的幂等业务请求保证不重复）。

### AI 复核状态 `agent_review.status`
`pending`（待复核）、`approved`（认可）、`rejected`（驳回）、`needs_more_evidence`（要求补证据）。

### SLA 结果 `work_order.response_sla_result` / `resolve_sla_result`
`pending`（未结束）、`met`（按时达成）、`breached`（超时）。

### 许可三态 `rag_document.license_status` / `license_tag`
`license_status`：`confirmed` / `review_required` / `local_only`；`license_tag`：`external_ok` / `local_only`。
合法组合：`external_ok` 必须 `confirmed`；`local_only` 不可 `external_ok`（数据库 check 约束 + 应用校验）。

## 2. 表与字段

### 2.1 用户与设备

#### user（用户）
`id`、`username`（唯一）、`password_hash`（BCrypt）、`display_name`、`role`（单值枚举）、`workshop`（操作工所属车间；操作工必填，其他可空）、`enabled`、`failed_login_count`、`locked_until`、`last_login_at`、`created_at`、`updated_at`。
- 一期一个账号一个角色，不做多角色绑定表。
- 演示账号由 `scripts/seed` 读取环境变量 `DEMO_PASSWORD` 后用 BCrypt 哈希入库；仓库不放明文密码。
- 操作工数据范围 = `user.workshop` 对应车间设备 + 自己报的工单（不再单设操作工设备范围表）。

#### equipment（设备）
`id`、`asset_code`（唯一）、`name`、`equipment_type`（一期=空压机）、`workshop`、`location`、`criticality`（A/B/C）、`status`（running/down/maintenance/retired）、`qr_token_id`、`commissioned_on`、`created_at`、`updated_at`。
- `status` 按 1 节“设备状态”规则在各业务事件里同事务更新并写审计。

#### qr_token（二维码）
`id`、`equipment_id`、`token`（随机、唯一、≥128 位 base64url、不含设备编号）、`status`（active/revoked）、`created_at`、`revoked_at`。

#### equipment_event（设备事件 / 遥测原始内容）
`id`、`equipment_id`、`source_type`（alarm/telemetry/manual_report）、`source_event_id`（UUID v4）、`event_type`（alarm/telemetry/report）、`occurred_at`、`payload`（json，原始正文：告警含温度、振动、电流、报警码、是否停机、原始故障文本等；人工报修含 description、fault_type_code、is_downtime、reporter_id）、`payload_hash`（`char(64)`，规范化 JSON 的 sha256）、`received_at`、`created_at`。
- 唯一约束 `(source_type, source_event_id)`。
- `source_event_id` 要求：一期模拟器与服务端生成 UUID v4；外部来源必须保证同一 `source_type` 内不复用；同 ID 不同 `payload_hash` 返回 409 `SOURCE_EVENT_CONFLICT`。
- **人工报修落库**：`POST /api/work-orders` 每次成功创建或并入时，由服务端生成 `source_event_id`（UUID v4），在同一事务原子写入 `equipment_event`（`source_type=manual_report`、`event_type=report`、`occurred_at=请求的 occurred_at ?? now`、`payload={equipment_id, fault_type_code, description, is_downtime, reporter_id}`、`payload_hash`）与 `work_order_source_event` 及工单（新建或并入）。响应返回该 `source_event_id`。
- Agent 读取 `payload` 时只取字段白名单（`temperature_c`、`discharge_pressure_mpa`、`vibration_mm_s`、`current_a`、`alarm_code`、`is_downtime`、`raw_fault_text`），并写审计。

### 2.2 工单与维修

#### work_order（工单）
`id`、`order_no`（唯一，`WO-yyyyMMdd-序号`）、`equipment_id`、`equipment_type`、`sla_class`（创建时从 `equipment.criticality` 复制快照）、`source_type`、`fault_type_code`（标准故障类型代码，如 `overheat`）、`source_fault_code`（原始设备/告警码，如 `E057`，可空）、`priority`、`status`、`title`、`description`、`is_downtime`、`reporter_id`（人工报修=当前登录用户 id；告警建单可为空）、`assigned_to`、`assigned_by`、`assigned_at`、`accepted_at`（首次接单时间；转单后新维修工再次接单不覆盖）、`start_repair_at`（最近一次进入维修中）、`submit_acceptance_at`（最近一次提交验收）、`first_submitted_at`（首次进入待验收）、`accepted_acceptance_at`（操作工验收时间）、`closed_at`、`closed_by`、`due_response_at`、`due_resolve_at`、`response_sla_result`、`resolve_sla_result`、`dedup_key`（`equipment_id + ":" + fault_type_code`）、`active_dedup_key`（生成列，唯一索引）、`paused_from_status`（`accepted`/`in_progress`）、`pause_reason`、`pause_started_at`、`pause_ended_at`、`merged_into_work_order_id`、`cancel_reason`、`created_at`、`updated_at`。
- **建单默认值（冻结）**：
  - 告警建单：`reporter_id=null`（系统告警，无个人报修人）；`title = 请求 title ?? "{asset_code} {fault_type.name}告警"`；`priority = 请求 priority ?? fault_type.default_priority`；`is_downtime` 取请求值；`source_fault_code = alarm_code`。
  - 人工报修：`reporter_id = 当前登录用户 id`；`title = 请求 title ?? "{asset_code} {fault_type.name}"`；`priority = 请求 priority ?? fault_type.default_priority`；`is_downtime` 取请求值（默认 false）；`source_fault_code = null`。
  - 优先级由请求或 `fault_type.default_priority` 唯一决定；通知里的“报修人”在 `reporter_id` 为空时按 [SLA、通知与报表口径](operations-rules.md) 2.1 的告警建单规则取设备所属车间操作工。
- `active_dedup_key` 生成列：`case when status in ('pending_dispatch','assigned','accepted','in_progress','paused','pending_acceptance','returned','pending_close') then dedup_key else null end`，唯一索引；MySQL 8.4 用生成列，无 `stored` 关键字（默认虚拟列）。
- 已完成修正不再放本表字段，改由 `work_order_correction` 表承载。
- `due_response_at = created_at + 响应时限`；`due_resolve_at = created_at + 解决时限`；暂停区间不计入（见 [SLA、通知与报表口径](operations-rules.md)）。

#### fault_type（故障类型标准表）
`code`（唯一，如 `overheat`、`low_pressure`、`noise`、`oil_leak`、`vibration`、`other`）、`name`（如“排气温度高”）、`aliases`（json：E057、高温、排气温度高等）、`equipment_type`、`default_priority`（默认优先级：`urgent`/`high`/`medium`/`low`，种子数据示例：overheat=urgent、low_pressure=high、oil_leak=high、noise=medium、vibration=medium、other=medium）、`active`。`dedup_key` 必须用 `code`，不能直接用自由文本。

#### work_order_source_event（工单来源事件，一对多）
`id`、`work_order_id`、`equipment_event_id`（唯一，关联原始事件）、`source_type`、`source_event_id`、`event_type`、`event_time`、`payload_hash`、`dedup_review_status`、`dedup_review_reason`、`reviewed_by`、`reviewed_at`、`review_comment`、`created_at`。
- 唯一约束 `(source_type, source_event_id)`。
- 同一来源事件重复到达：只保留一行；返回原工单（200，`duplicate=true`）；同 ID 不同 `payload_hash` → 409。
- 一张工单可关联多个不同来源事件。
- 300 秒内（`event_time - work_order.created_at <= 300s`）自动并入：`dedup_review_status=none`。
- 超过 300 秒：仍并入原工单，`dedup_review_status=pending`、`dedup_review_reason=over_300s`。
- 内容冲突：仅当调用方明确给出 `fault_type_code`（标准码）且与原开放工单相同、按唯一规则并入时，事件原始文本/原始码又命中其他故障类型别名 → 仍并入该唯一对应原工单，`dedup_review_status=pending`、`dedup_review_reason=content_conflict`。映射不唯一且未给标准码直接 400 `FAULT_TYPE_AMBIGUOUS`，不并入任何工单。
- 同一设备可同时存在多个不同 `fault_type_code` 的开放工单（各自独立去重键）；并入目标只由标准 `fault_type_code` 唯一确定。
- 人工报修（新建或并入）同样写入 `equipment_event(source_type=manual_report)` 与 `work_order_source_event`（`source_event_id` 服务端生成 UUID v4）。
- 合并（`POST /api/work-orders/{id}/merge`）：被合并工单的所有 `work_order_source_event` 行在同一事务改为指向目标工单（`work_order_id=target`），来源事件本身不删除。
- 主管裁决（`POST /api/source-events/{id}/dedup-review`）：`resolved_merged` 或 `resolved_separate` + 记录 `reviewed_by`、`reviewed_at`、`review_comment` + 审计；一期无论哪种裁决，新工单仍须等原单完成/取消后才可创建。

#### work_order_status_history（状态历史/区间）
`id`、`work_order_id`、`from_status`、`to_status`、`operator_id`、`reason`、`entered_at`、`left_at`。

#### work_order_pause（暂停区间）
`id`、`work_order_id`、`paused_from_status`（accepted/in_progress）、`reason`（`waiting_parts`）、`started_at`、`ended_at`、`duration_seconds`、`created_at`。
- 每次进入暂停写一行；恢复时补 `ended_at` 和 `duration_seconds`。SLA 扣除和 `repair_cycle.pause_seconds` 都从这里计算。
- 工单表上的 `paused_from_status/pause_started_at/pause_ended_at/pause_reason` 只保留“最近一次暂停”快照。

#### repair_cycle（维修周期，方案 B）
`id`、`work_order_id`、`cycle_no`、`started_at`（**该周期**进入维修中的时间；返工周期为自己重新开工的时间，不是工单首次开工时间）、`ended_at`（该周期进入待验收的时间；被合并取消时=合并时间）、`end_reason`（`pending_acceptance` / `merged`）、`pause_seconds`（累加）、`is_rework`、`created_at`。唯一约束 `(work_order_id, cycle_no)`。
规则：一个周期代表一次完整维修尝试；**暂停不结束周期**，`pause_seconds` 累加，恢复后继续同一周期；进入“待验收”结束周期（`end_reason=pending_acceptance`）；被合并取消时未完成周期以 `end_reason=merged`、`ended_at=合并时间` 结束；从“已接单→暂停”首次恢复进入“维修中”创建 `cycle_no=1`；返工重新进入“维修中”创建新周期 `is_rework=true`。

#### repair_record（维修记录）
`id`、`work_order_id`、`repair_cycle_id`（唯一）、`cause`（故障原因，text，必填）、`measures`（维修措施，text，必填）、`test_result`（测试结果，text，必填）、`labor_hours`（`decimal(6,2)`，≥0，必填）、`submitted_by`、`submitted_at`、`created_at`、`updated_at`。
- 一个维修周期一条记录；维修工在 `in_progress` 时填写/修改；提交验收前必填完整；返工新周期重新填写。
- 提交验收时把当时内容复制进验收快照？不需要，验收记录引用 `repair_cycle_id`，提交后本周期维修记录不可再改。

#### acceptance_record（验收记录）
`id`、`work_order_id`、`repair_cycle_id`（唯一约束：每个维修周期最多一条验收记录）、`result`（passed/rejected）、`comment`（验收意见）、`rework_reason`（仅 rejected 必填）、`accepted_by`（操作工）、`accepted_at`、`created_at`。
- 每次提交验收只允许一条验收结论；`rejected` 记录返工原因。
- `rejected` 写入时同事务生成新的安全许可版本（version+1，检查项全部重置为未确认、`result=HOLD`），返工重新开工前必须重新提交安全确认（A/B 类还需主管重新批准审批项）。

#### attachment（附件）
`id`、`work_order_id`、`owner_type`（`report`/`repair_record`/`acceptance_record`）、`owner_id`、`file_name`（原文件名，仅展示）、`storage_key`（服务器本地随机文件名，不对外暴露路径）、`mime_type`、`size_bytes`、`sha256`、`uploaded_by`、`created_at`。
- `owner_type=report` 时 `owner_id` 固定等于 `work_order_id`（报修单没有独立记录表）；`repair_record` / `acceptance_record` 时 `owner_id` 为对应记录 id，且该记录必须属于同一工单；服务端校验归属，不匹配 400。
- 允许 `image/jpeg`、`image/png`、`image/webp`；单文件 ≤ 5MB；每个归属对象 ≤ 5 张；服务端用 Apache Tika 校验真实类型与图片内容。
- 文件存服务器本地目录（路径由环境变量配置，不进公开仓库）；只能通过带登录鉴权的下载接口访问，按工单数据范围校验，越界 404。
- **multipart 上传事务**：文件先写临时目录 `tmp/{request_hash}.part` 并计算 sha256；在业务事务内校验归属与 `owner_token` fencing 后插入 `attachment` 行、写幂等 `completed`（同一事务）；事务提交成功后才把临时文件移到最终随机路径并更新为已落盘；事务失败或 `IDEMPOTENCY_OWNER_LOST` 时删除临时/已移动文件；后台每小时清理 `tmp` 与最终目录中未被 `attachment` 引用且超过 24 小时的文件。

#### work_order_transfer（转单申请与审批）
`id`、`work_order_id`、`from_technician_id`、`to_technician_id`（建议接手人，可空，主管审批时可指定/修改）、`reason`、`status`（pending/approved/rejected）、`requested_by`、`requested_at`、`reviewed_by`、`reviewed_at`、`review_comment`、`created_at`，以及生成列 `active_pending_work_order_id`（`case when status = 'pending' then work_order_id else null end`）+ 唯一索引（数据库保证同一工单最多一条 pending 转单申请）。
- 仅 `assigned` / `accepted` 可申请转单。
- 批准：`assigned_to = 新维修工`、`assigned_at = 审批时间`、`assigned_by = 主管`、状态回 `assigned`（新维修工重新接单）；安全许可生成新版本（version+1，检查项清空为未确认、`result=HOLD`），新维修工必须重新提交安全确认；`accepted_at` 不覆盖（响应 SLA 以首次接单为准）。
- 已进入 `in_progress` 后不支持转单（二期）。

#### work_order_correction（更正记录）
`id`、`work_order_id`（仅 completed 工单）、`corrected_by`（主管）、`reason`、`changes`（json：字段 before/after，允许更正 `description`、`fault_type_code`、维修记录文本等）、`created_at`。只追加，不改原记录。

### 2.3 安全许可

#### safety_permit（安全许可版本快照）
`id`、`work_order_id`、`version`（每次评估递增，不覆盖历史）、`risk_level`（simplified/full）、`result`（HOLD/APPROVAL_REQUIRED/RELEASE）、`evaluated_at`、`created_by`、`created_at`。唯一 `(work_order_id, version)`；最新版本（version 最大）为当前结果。

#### safety_permit_check（检查项，逐项记录提交人与审批人）
`id`、`permit_id`、`check_code`、`check_type`（blocking/approval）、`required`（0/1）、`status`（pending/satisfied/failed/approved/rejected）、`evidence`（text，可空）、`submitted_by`、`submitted_at`、`reviewed_by`、`reviewed_at`、`review_comment`、`created_at`、`updated_at`。唯一 `(permit_id, check_code)`。
规则：
- A/B 类 `risk_level=full`：检查项为 5 个阻断项 + 2 个审批项；C 类 `simplified`：只有 `loto` 一个阻断项。
- 允许提交安全确认/主管审批的工单状态只有 `accepted` 与 `returned`；其他状态（含 `in_progress`、`paused`、`pending_acceptance` 等）→ 409 `INVALID_TRANSITION`。
- 维修工提交安全确认（请求带 `expected_version`，并锁定工单行）：与最新版本不一致 → 409 `PERMIT_VERSION_CONFLICT`；一致则创建新版本：复制上一版本检查项，写入各阻断项提交结果（`satisfied`/`failed`）与证据，**审批项重置为 `pending` 并清空审批人/时间**；重新评估：任一阻断项未满足 → `HOLD`；否则存在审批项未批准 → `APPROVAL_REQUIRED`；否则 `RELEASE`。
- 主管审批（请求带 `expected_version`，可对多个审批项一次决策，并锁定工单行）：版本不一致 → 409；一致则创建新版本：复制后把对应审批项改 `approved`（记录 `reviewed_by`、`reviewed_at`、`review_comment`）或 `rejected`（记录原因）；重新评估全部检查项：任一阻断项未满足 → `HOLD`；存在审批项为 `pending`/`rejected` → `APPROVAL_REQUIRED`；全部 `approved` → `RELEASE`。
- **开工与恢复的并发一致**：`/start`（已接单/返工）与 `/continue-repair`（暂停恢复）请求体必须带 `expected_permit_version`；服务端在同一事务内锁定 `work_order` 行、读取最新许可版本，版本不一致 → 409 `PERMIT_VERSION_CONFLICT`，结果不是 `RELEASE` → 409 `SAFETY_PERMIT_NOT_RELEASED`。安全确认/审批提交同样先锁 `work_order` 行，因此“许可变为 HOLD”与“开工/恢复”互斥串行，不会出现用旧放行版本开工。
- 验收不通过（`pending_acceptance → returned`）时，同事务生成新许可版本（version+1，检查项全部重置为 `pending`，`result=HOLD`），维修工必须重新提交安全确认后才能重新开工。
- 转单批准时生成新版本（检查项全部重置为 `pending`，`result=HOLD`）。

### 2.4 备件

#### spare_part（备件）
`id`、`part_code`（唯一）、`name`、`specification`、`unit`、`warehouse`、`on_hand_quantity`、`reserved_quantity`、`available_quantity`（生成列 = `on_hand_quantity - reserved_quantity`）、`issued_quantity`、`returned_quantity`、`safety_stock`、`currency`、`unit_price`、`created_at`、`updated_at`。
约束：`on_hand_quantity >= 0`、`reserved_quantity >= 0`、`available_quantity >= 0`、`issued_quantity >= 0`、`returned_quantity >= 0`、`returned_quantity <= issued_quantity`。
不变量（任何事务提交后必须成立）：
- `available_quantity = on_hand_quantity - reserved_quantity`
- `reserved_quantity = Σ(quantity - issued_quantity - released_quantity)`（对所有 `active` / `partially_issued` 预占；`released` 预占剩余预占为 0 不计）
- `on_hand_quantity` 只通过 `receive`（+）、`issue`（−）、`return`（+）变化；`issued_quantity = Σ(issue 流水)`；`returned_quantity = Σ(return 流水)`。

#### spare_part_reservation（预占）
`id`、`work_order_id`、`part_id`、`quantity`、`issued_quantity`、`released_quantity`、`returned_quantity`、`status`、`created_by`、`created_at`、`updated_at`。剩余预占 = `quantity - issued_quantity - released_quantity`。
- 预占失败（可用不足）不写记录（返回 409），工单由维修工/主管显式暂停（`waiting_parts`）前须安全许可已放行；补货后重新发起预占。
- 所有库存写操作数量必须 > 0（≤0 返回 400）。
- 发料条件原子更新：`qty <= quantity - issued_quantity - released_quantity` 且 `qty <= on_hand_quantity`；发料后 `issued_quantity + released_quantity <= quantity`。
- 退库条件原子更新：预占状态 ∈ (`issued`, `partially_issued`, `released`) 且 `issued_quantity > 0` 且 `qty <= issued_quantity - returned_quantity`，同时备件 `returned_quantity + qty <= issued_quantity`；成功后若 `returned_quantity == issued_quantity` 置 `returned`，否则保持原状态。超额退库返回 409 `RETURN_EXCEEDED`。
- 释放条件原子更新：状态 ∈ (`active`, `partially_issued`)；释放量 = 剩余预占 `quantity - issued_quantity - released_quantity`；成功后 `released_quantity += 剩余`、`reserved_quantity -= 剩余`、状态 `released`；`issued_quantity > 0` 时仍可由备件员对已发料部分退库（`released → returned` 路径）。
- 数据库 check 约束：`quantity > 0`、`issued_quantity + released_quantity <= quantity`、`returned_quantity <= issued_quantity`。

#### stock_movement（库存流水）
`id`、`part_id`、`work_order_id`、`reservation_id`、`type`（receive/issue/return）、`quantity`、`operator_id`、`note`、`created_at`。
- `receive`：`on_hand_quantity += quantity`；写审计；不自动恢复暂停工单。
- `issue`：`on_hand -= qty`，`reserved -= qty`，`issued += qty`，预占 `issued_quantity += qty`（部分发料 `partially_issued`，全部发料 `issued`）。
- `return`：`on_hand += qty`，`returned += qty`，预占 `returned_quantity += qty`；预占全部已发料退回后状态 `returned`。

#### 备件锁顺序与并发规则（与 [API 契约](api.md) §6 一致）
- 统一加锁顺序：`work_order` 行（涉及工单时）→ `spare_part` 行（多个按 `id` 升序）→ `spare_part_reservation` 行（多个按 `id` 升序）；`receive` 只锁对应 `spare_part` 行。所有写路径必须在同一事务内按此顺序加锁，防止死锁。
- 加锁后仍必须使用条件原子更新，作为第二道保护：
  - 入库：`update spare_part set on_hand_quantity = on_hand_quantity + :qty, ... where id = :id`（行锁串行化，不同幂等键并发入库累加正确）。
  - 预占：锁工单 + 备件行后检查 `available_quantity >= :qty`，`update spare_part set reserved_quantity = reserved_quantity + :qty where id = :id and available_quantity >= :qty`。
  - 发料：锁工单 + 备件 + 预占行后 `update spare_part_reservation set issued_quantity = issued_quantity + :qty ... where id = :id and status in ('active','partially_issued') and quantity - issued_quantity - released_quantity >= :qty` 且备件 `where id = :id and on_hand_quantity >= :qty`。
  - 退库：同锁顺序，按上节条件更新预占与备件 `returned_quantity = returned_quantity + :qty where id = :id and returned_quantity + :qty <= issued_quantity`。
  - 释放/取消/合并释放：**必须先锁工单，再锁备件行（按 id 升序），最后锁预占行（按 id 升序）**——先无锁读取目标预占的 `part_id` 集合，锁备件行后再锁预占行并复核状态；条件 `status in ('active','partially_issued')` 且剩余值一致；并发发料/释放只有一个成功，另一个 409。
  - 关单：锁工单行后查询存在 `active/partially_issued` 预占 → 409 `ACTIVE_RESERVATION_ON_CLOSE`；预占创建/发料/释放/退库都先锁工单行，因此与关单串行。
- 恢复暂停工单：状态 `paused`、原因 `waiting_parts`、最新安全许可 `RELEASE`（并带 `expected_permit_version` 校验）、且自最近一次 `pause_started_at` 以来该工单至少有一条 `issue` 流水；否则 409 `CONTINUE_CONDITION_NOT_MET`。
- **取消/合并工单的库存闭环（同一事务）**：按全局锁顺序加锁后，对该工单每条 `active`/`partially_issued` 预占：①释放剩余预占（`part.reserved -= 剩余`、`released_quantity += 剩余`）；②对已发料未退数量 `issued_quantity - returned_quantity` 自动生成一条 `stock_movement(type=return)` 并更新备件（`on_hand += 该数量`、`returned_quantity += 该数量`）与预占 `returned_quantity += 该数量`；最终若 `issued_quantity > 0` 预占状态 `returned`，否则 `released`。写审计。之后无 `active/partially_issued` 预占残留，可直接关单语义（无残留预占）。

### 2.5 停机

#### downtime（停机）
`id`、`equipment_id`、`started_at`、`ended_at`、`reason`、`source`（`alarm`/`manual_report`；二期 `manual`）、`status`、`created_at`，以及生成列 `active_equipment_id`（`case when status = 'active' then equipment_id else null end`）+ 唯一索引。
- 同一设备同时最多一条 `active` 停机由数据库唯一索引 + 设备行锁保证。
- **停机结束条件（冻结）**：停机活跃工单 = 关联工单中状态不在 `pending_close`、`completed`、`cancelled` 的工单。当活跃工单集合为空时，停机结束，`ended_at` = 最后一个活跃工单进入 `pending_close` 的时间或取消/合并时间；随后设备状态置 `running`。即操作工验收通过（进入 `pending_close`）即结束停机，不等主管关单；多工单时最后一个活跃工单离开活跃集合才结束。
- 并发/关联流程：任何建单/关联/取消/合并事务先 `select ... from equipment where id = ? for update` 锁设备行，再查活跃停机：无活跃停机且本次来源标记停机（`is_downtime=true` 或告警标记停机类）→ 新建 `downtime`（`started_at = occurred_at`，`primary` = 本工单）；已有活跃停机 → 无论新工单自身 `is_downtime` 是否勾选，一律关联为 `linked`（若新事件 `occurred_at` 早于 `started_at`，把 `started_at` 更新为更早时间）。

#### downtime_work_order（停机-工单关联）
`id`、`downtime_id`、`work_order_id`、`relation_type`（primary/linked/merged）、`created_at`。唯一 `(downtime_id, work_order_id)`；同一 `downtime_id` 最多一条 `primary`（生成列 `active_primary_downtime_id = case when relation_type='primary' then downtime_id else null end` + 唯一索引）。
- 创建停机的那张工单为 `primary`；之后关联到同一停机的不同故障工单为 `linked`；并发时以先拿到设备行锁并创建停机的工单为 `primary`。
- 若 `primary` 工单被取消/合并，则在设备行锁内把最早创建（`work_order.created_at`, `id`）的仍活跃 `linked` 工单提升为 `primary`；若没有活跃工单，停机在该事件时间结束（`ended_at` = 取消/合并时间）。
- 结束：关联到该停机的活跃工单（状态不在 `pending_close`/`completed`/`cancelled`）为空时停机结束（见上）；统计按 `downtime` 记录算一次。

### 2.6 通知 / 幂等 / 审计

#### notification（通知及升级记录）
`id`、`recipient_id`、`recipient_role`、`type`、`title`、`body`、`object_type`、`object_id`、`channel`（一期固定 `in_app`）、`dedup_key`（唯一，可空；定时类通知必填）、`read_at`、`created_at`。
- 定时任务通知（80% 提醒、超时）用 `dedup_key` 唯一约束保证只发一次：`sla:{work_order_id}:{response|resolve}:80`、`sla:{work_order_id}:{response|resolve}:overdue`。
- 超时升级记录 = `notification(type=sla_overdue)` + `audit_log(action='sla.escalated')`，不单独建表。
- 通知对象与触发点见 [SLA、通知与报表口径](operations-rules.md)。

#### idempotency_record（幂等记录）
`id`、`actor_id`、`endpoint`（`METHOD path` 模板）、`idempotency_key`、`request_hash`（JSON 请求：`sha256(method + path + 规范化 query + 规范化 JSON body)`；multipart 请求：`sha256(method + path + owner_type + owner_id + file_sha256 + mime_type + size_bytes)`，按字段顺序用 `\n` 连接、不包含原始文件名）、`state`（processing/completed）、`owner_token`（每次请求生成的随机 128 位令牌）、`lease_expires_at`（processing 租约到期时间，默认创建后 5 分钟）、`response_status`、`response_body`（json）、`resource_id`、`created_at`、`completed_at`、`expires_at`。唯一 `(actor_id, endpoint, idempotency_key)`；保留 24 小时。
- 只缓存 2xx 响应；请求正常失败（4xx/5xx）删除记录，允许同 key 重试。
- 处理中同 key 并发请求（未过租约）返回 409 `IDEMPOTENCY_IN_PROGRESS`。
- 租约到期后允许接管：条件更新 `update idempotency_record set owner_token = :new, lease_expires_at = now() + 5min where actor_id=? and endpoint=? and idempotency_key=? and state='processing' and lease_expires_at < now()`；**Fencing**：业务事务提交时必须在同一事务内执行 `update idempotency_record set state='completed', response_status=?, response_body=?, completed_at=now() where actor_id=? and endpoint=? and idempotency_key=? and state='processing' and owner_token=:my_token`，影响行数 != 1 → 整个业务事务回滚（旧请求即使晚到也无法落业务副作用）；被接管后的旧请求返回 409 `IDEMPOTENCY_OWNER_LOST`。客户端超时重试应使用相同 key；若拿到 `IDEMPOTENCY_IN_PROGRESS` 可稍后重试。
- 相同 key + 相同 `request_hash`：回放第一次响应（状态码/body 相同，响应头 `Idempotent-Replay: true`）。
- 相同 key + 不同 `request_hash`：409 `IDEMPOTENCY_KEY_CONFLICT`。
- 外部调用（如 AI 建议）不持有数据库事务：先以 processing 记录占位，调用返回后再开启业务事务写 `agent_run`/复核/通知/审计并用上面的 owning-token 完成幂等记录（校验失败回滚）。

#### audit_log（审计）
`id`、`actor_id`、`actor_role`、`action`、`object_type`、`object_id`、`before`（json）、`after`（json）、`trace_id`、`ip`、`created_at`。

### 2.7 AI / Agent（`agent_run`/`agent_review` 存 MySQL；`rag_*` 存 SQLite）

> 数据库归属：`agent_run`、`agent_review` 与工单/用户/通知/审计同在 MySQL（同库事务，不跨库）；`rag_document`、`rag_chunk`、`rag_chunk_fts`、`rag_index_meta` 只在 Python 侧 SQLite 索引文件中，由建库脚本生成，Java 不读写 SQLite。

#### agent_run（AI 输出与请求锁，MySQL）
`id`、`work_order_id`、`requested_by`、`status`（succeeded/degraded/failed）、`evidence_label`、`output`（json：causes/steps/part_suggestions）、`citations`（json：doc_id/page/section/chunk_id/text_hash）、`local_excerpts`（json：本地检索展示的手册片段，可含 local_only，不发给模型）、`prompt_hash`、`sent_chunk_ids`（json：实际发给模型的 chunk_id，只可能来自 confirmed+external_ok）、`input_redacted`（tinyint）、`redacted_fields`（json：被剔除的自由文本字段名）、`model_name`、`model_version`、`temperature`（0）、`corpus_version`（= 索引的 `index_version`）、`response_hash`、`duration_ms`、`error_code`、`created_at`。
- 不存完整 prompt 原文（避免日志留存手册片段/个人信息），只存哈希、发送的 chunk_id 列表和输出。
- Java 写入规则：调用 Python `/advise` 返回后，在一个 MySQL 事务里写 `agent_run` +（需要时）`agent_review` + `notification` + `audit_log`；失败不改变工单状态/库存。若该事务失败，按幂等记录租约规则重试，不会产生业务副作用（AI 建议本身只读）。

#### agent_review（主管复核队列，MySQL）
`id`、`work_order_id`、`agent_run_id`、`reason`（low_evidence/no_evidence/evidence_conflict/tool_failure/input_redaction）、`status`（pending/approved/rejected/needs_more_evidence）、`reviewed_by`、`reviewed_at`、`comment`、`created_at`。

#### rag_document / rag_chunk / rag_index_meta（RAG，SQLite 文件，仅 Python 读写）
- `rag_document`：`doc_id`（主键）、`title`、`doc_type`、`equipment_type`、`version`、`source_url`、`license_tag`（external_ok/local_only）、`license_status`（confirmed/review_required/local_only）、`acquired_at`、`file_hash`（sha256）、`confirmed_by`、`confirmed_at`。check 约束：`not (license_tag = 'external_ok' and license_status <> 'confirmed')`。
- `rag_chunk`：`chunk_id`（主键）、`doc_id`、`page`、`section`、`ordinal`、`text`、`text_hash`（sha256）。FTS5 虚表 `rag_chunk_fts` 存 `text`，与 `rag_chunk` 通过 `chunk_id` 关联。
- `rag_index_meta`：`index_version`（主键，= 全部文档 `file_hash` + chunk `text_hash` 排序后的 sha256）、`corpus_version`（人工可读标签，如 `2026-12-v1`）、`built_at`、`doc_count`、`chunk_count`。
- 检索：`select ... from rag_chunk join rag_document on ... where rag_document.equipment_type = ?`（先 FTS5 查 chunk 再 JOIN 过滤）。
- 本地展示路：所有许可状态中可本地检索的文档（含 local_only）；模型路：仅 `license_status='confirmed' and license_tag='external_ok'`。两路分开返回，模型请求体只能出现第二路的 chunk。
- **输入防泄漏（Python 侧）**：对 Java 传入的自由文本字段（`work_order.description`、`query`、原始故障文本 `raw_fault_text`、历史维修记录摘要）在构造 prompt 前规范化（去空白、转小写/全半角统一），与所有 `local_only` chunk 做 20 字符连续重叠检测；命中则该字段被剔除出模型上下文，返回 `input_redacted=true`、`redacted_fields`，不发送该字段；所有发送自由文本字段长度上限：`description`/`query`/`raw_fault_text` ≤ 500 字符，历史摘要每条 ≤ 200 字符、最多 5 条。若剔除后无可发送症状文本，不调用模型，按 `degraded`（本地检索有结果）或 `failed`（无结果）处理，`evidence_label=manual_review_required`。

#### knowledge_article（二期预留）
一期不使用；关单后自动生成知识草稿放二期。字段沿用早期草案，一期暂不建表。

## 3. 命名与约束约定

- 工单号：`WO-yyyyMMdd-序号`；设备编号：`CP-车间-序号`。
- MySQL 开放工单唯一：`active_dedup_key` 生成列 + 唯一索引；创建工单事务中插入，重复键则查询已有开放工单并返回；并发创建按 [测试设计](testing.md) C-04/C-06。
- 已完成/已取消不可物理删除；已完成修正用 `work_order_correction`。
- 库存更新必须原子条件更新；所有状态变化写 `work_order_status_history` 与 `audit_log`。
- **全局加锁顺序**：`equipment`（停机关联/建单时）→ `work_order` → `spare_part`（按 id 升序）→ `spare_part_reservation`（按 id 升序）；安全许可、状态迁移、库存操作、关单/取消都在同一事务内按此顺序，防止竞态和死锁。
- MySQL 唯一约束汇总：`work_order.active_dedup_key`（开放工单唯一）、`work_order_source_event(source_type, source_event_id)`、`equipment_event(source_type, source_event_id)`、`safety_permit(work_order_id, version)`、`repair_record(repair_cycle_id)`、`acceptance_record(repair_cycle_id)`、`work_order_transfer.active_pending_work_order_id`（每工单最多一条 pending 转单）、`downtime.active_equipment_id`（每设备最多一条活跃停机）、`downtime_work_order(downtime_id, work_order_id)`、`downtime_work_order.active_primary_downtime_id`（每停机最多一条 primary）、`idempotency_record(actor_id, endpoint, idempotency_key)`、`notification.dedup_key`、`spare_part.part_code`、`user.username`、`fault_type.code`。
- **幂等**：除 `POST /api/auth/login`、`POST /api/integrations/alarms`（以 `(source_type, source_event_id)` 天然幂等）、通知标记已读（天然幂等）外，**所有业务写接口**（POST/PUT/PATCH/DELETE）一律要求 `Idempotency-Key` 请求头，缺头返回 400 `IDEMPOTENCY_KEY_REQUIRED`。清单见 [API 契约](api.md) 第 3 节。
- 安全许可的提交/审批除幂等外还必须带 `expected_version` 做版本校验，不一致返回 409 `PERMIT_VERSION_CONFLICT`；`/start`、`/continue-repair` 必须带 `expected_permit_version`。
