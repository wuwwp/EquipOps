# EquipOps 领域数据模型（v4）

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
| `in_progress` | 维修中 | 安全许可放行且开始维修；首次进入时创建 `cycle_no=1` |
| `paused` | 暂停 | 一期仅 `waiting_parts`（等备件）；可从已接单或维修中进入 |
| `pending_acceptance` | 待验收 | 维修工提交验收；维修周期在此结束 |
| `returned` | 退回返工 | 验收不通过 |
| `pending_close` | 待关单 | 操作工验收通过，等主管关单 |
| `completed` | 已完成 | 主管关单；不可修改（修正走 `work_order_correction`） |
| `cancelled` | 已取消 | 待派单/已派单/已接单可取消；暂停且尚未开始任何维修周期也可取消 |

开放工单集合：`pending_dispatch, assigned, accepted, in_progress, paused, pending_acceptance, returned, pending_close`；`completed, cancelled` 不算开放。
`assigned` 也可由“转单批准”从 `accepted` 退回产生（新维修工重新接单）。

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
- 无活跃停机且无未完成工单 → `running`。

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
`dedup_review_reason`：`over_300s`（超过 300 秒）、`content_conflict`（事件内容与原工单故障现象/严重度冲突）。

### 备件预占状态 `spare_part_reservation.status`
`active`（预占中）、`partially_issued`（部分发料，剩余仍预占）、`issued`（已全部发料）、`released`（未发料部分已释放）、`returned`（发料后已全部退回）。
状态转换：`active → partially_issued → issued`；`active/partially_issued → released`；`issued/partially_issued → returned`（部分退回时保留原状态并累加 `returned_quantity`）。剩余预占 = `quantity - issued_quantity - released_quantity`。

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
`work_order_dispatched`、`work_order_accepted`、`transfer_requested`、`transfer_reviewed`、`safety_approval_required`、`safety_approval_result`、`work_order_paused`、`work_order_continued`、`acceptance_submitted`、`acceptance_passed`、`acceptance_rejected`、`work_order_closed`、`work_order_cancelled`、`sla_80pct`、`sla_overdue`、`ai_review_required`、`ai_review_result`。渠道一期只有 `in_app`（站内）。

### 幂等记录状态 `idempotency_record.state`
`processing`（处理中）、`completed`（已完成）。

### AI 依据标签 `agent_run.evidence_label`
`sufficient`（依据充分）、`limited`（依据有限）、`manual_review_required`（需要人工复核）、`no_evidence`（未找到相关依据）。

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
`id`、`equipment_id`、`source_type`（alarm/telemetry/manual_report）、`source_event_id`（UUID v4）、`event_type`（alarm/telemetry/report）、`occurred_at`、`payload`（json，原始正文：温度、振动、电流、报警码、是否停机、原始故障文本等）、`payload_hash`（`char(64)`，规范化 JSON 的 sha256）、`received_at`、`created_at`。
- 唯一约束 `(source_type, source_event_id)`。
- `source_event_id` 要求：一期模拟器与服务端生成 UUID v4；外部来源必须保证同一 `source_type` 内不复用；同 ID 不同 `payload_hash` 返回 409 `SOURCE_EVENT_CONFLICT`。
- Agent 读取 `payload` 时只取字段白名单（`temperature_c`、`discharge_pressure_mpa`、`vibration_mm_s`、`current_a`、`alarm_code`、`is_downtime`、`raw_fault_text`），并写审计。

### 2.2 工单与维修

#### work_order（工单）
`id`、`order_no`（唯一，`WO-yyyyMMdd-序号`）、`equipment_id`、`equipment_type`、`sla_class`（创建时从 `equipment.criticality` 复制快照）、`source_type`、`fault_type`（标准 code）、`fault_code`、`priority`、`status`、`title`、`description`、`is_downtime`、`reporter_id`、`assigned_to`、`assigned_by`、`assigned_at`、`accepted_at`（首次接单时间；转单后新维修工再次接单不覆盖）、`start_repair_at`（最近一次进入维修中）、`submit_acceptance_at`（最近一次提交验收）、`first_submitted_at`（首次进入待验收）、`accepted_acceptance_at`（操作工验收时间）、`closed_at`、`closed_by`、`due_response_at`、`due_resolve_at`、`response_sla_result`、`resolve_sla_result`、`dedup_key`（`equipment_id + ":" + fault_type`）、`active_dedup_key`（生成列，唯一索引）、`paused_from_status`（`accepted`/`in_progress`）、`pause_reason`、`pause_started_at`、`pause_ended_at`、`merged_into_work_order_id`、`cancel_reason`、`created_at`、`updated_at`。
- `active_dedup_key` 生成列：`case when status in ('pending_dispatch','assigned','accepted','in_progress','paused','pending_acceptance','returned','pending_close') then dedup_key else null end`，唯一索引；MySQL 8.4 用生成列，无 `stored` 关键字（默认虚拟列）。
- 已完成修正不再放本表字段，改由 `work_order_correction` 表承载。
- `due_response_at = created_at + 响应时限`；`due_resolve_at = created_at + 解决时限`；暂停区间不计入（见 [SLA、通知与报表口径](operations-rules.md)）。

#### fault_type（故障类型标准表）
`code`（唯一，如 `overheat`、`low_pressure`、`noise`、`oil_leak`、`vibration`、`other`）、`name`（如“排气温度高”）、`aliases`（json：E057、高温、排气温度高等）、`equipment_type`、`active`。`dedup_key` 必须用 `code`，不能直接用自由文本。

#### work_order_source_event（工单来源事件，一对多）
`id`、`work_order_id`、`equipment_event_id`（唯一，关联原始事件）、`source_type`、`source_event_id`、`event_type`、`event_time`、`payload_hash`、`dedup_review_status`、`dedup_review_reason`、`reviewed_by`、`reviewed_at`、`review_comment`、`created_at`。
- 唯一约束 `(source_type, source_event_id)`。
- 同一来源事件重复到达：只保留一行；返回原工单（200，`duplicate=true`）；同 ID 不同 `payload_hash` → 409。
- 一张工单可关联多个不同来源事件。
- 300 秒内（`event_time - work_order.created_at <= 300s`）自动并入：`dedup_review_status=none`。
- 超过 300 秒：仍并入原工单，`dedup_review_status=pending`、`dedup_review_reason=over_300s`。
- 内容冲突（事件内容与原工单故障现象/严重度冲突，或自由文本故障类型映射不唯一）：仍并入原工单，`dedup_review_status=pending`、`dedup_review_reason=content_conflict`。
- 主管裁决（`POST /api/source-events/{id}/dedup-review`）：`resolved_merged` 或 `resolved_separate` + 记录 `reviewed_by`、`reviewed_at`、`review_comment` + 审计；一期无论哪种裁决，新工单仍须等原单完成/取消后才可创建。

#### work_order_status_history（状态历史/区间）
`id`、`work_order_id`、`from_status`、`to_status`、`operator_id`、`reason`、`entered_at`、`left_at`。

#### work_order_pause（暂停区间）
`id`、`work_order_id`、`paused_from_status`（accepted/in_progress）、`reason`（`waiting_parts`）、`started_at`、`ended_at`、`duration_seconds`、`created_at`。
- 每次进入暂停写一行；恢复时补 `ended_at` 和 `duration_seconds`。SLA 扣除和 `repair_cycle.pause_seconds` 都从这里计算。
- 工单表上的 `paused_from_status/pause_started_at/pause_ended_at/pause_reason` 只保留“最近一次暂停”快照。

#### repair_cycle（维修周期，方案 B）
`id`、`work_order_id`、`cycle_no`、`started_at`（首次进入维修中）、`ended_at`（进入待验收）、`end_reason`（`pending_acceptance`）、`pause_seconds`（累加）、`is_rework`、`created_at`。唯一约束 `(work_order_id, cycle_no)`。
规则：一个周期代表一次完整维修尝试；**暂停不结束周期**，`pause_seconds` 累加，恢复后继续同一周期；只有进入“待验收”才结束周期；从“已接单→暂停”首次恢复进入“维修中”创建 `cycle_no=1`；返工重新进入“维修中”创建新周期 `is_rework=true`。

#### repair_record（维修记录）
`id`、`work_order_id`、`repair_cycle_id`（唯一）、`cause`（故障原因，text，必填）、`measures`（维修措施，text，必填）、`test_result`（测试结果，text，必填）、`labor_hours`（`decimal(6,2)`，≥0，必填）、`submitted_by`、`submitted_at`、`created_at`、`updated_at`。
- 一个维修周期一条记录；维修工在 `in_progress` 时填写/修改；提交验收前必填完整；返工新周期重新填写。
- 提交验收时把当时内容复制进验收快照？不需要，验收记录引用 `repair_cycle_id`，提交后本周期维修记录不可再改。

#### acceptance_record（验收记录）
`id`、`work_order_id`、`repair_cycle_id`、`result`（passed/rejected）、`comment`（验收意见）、`rework_reason`（仅 rejected 必填）、`accepted_by`（操作工）、`accepted_at`、`created_at`。
- 每次提交验收只允许一条验收结论；`rejected` 记录返工原因。

#### attachment（附件）
`id`、`work_order_id`、`owner_type`（`report`/`repair_record`/`acceptance_record`）、`owner_id`（对应记录的 id）、`file_name`（原文件名，仅展示）、`storage_key`（服务器本地随机文件名，不对外暴露路径）、`mime_type`、`size_bytes`、`sha256`、`uploaded_by`、`created_at`。
- 允许 `image/jpeg`、`image/png`、`image/webp`；单文件 ≤ 5MB；每条记录 ≤ 5 张；服务端用 Apache Tika 校验真实类型与图片内容。
- 文件存 `UPLOAD_DIR`（不进公开仓库）；只能通过带登录鉴权的下载接口访问，按工单数据范围校验，越界 404。

#### work_order_transfer（转单申请与审批）
`id`、`work_order_id`、`from_technician_id`、`to_technician_id`（建议接手人，可空，主管审批时可指定/修改）、`reason`、`status`（pending/approved/rejected）、`requested_by`、`requested_at`、`reviewed_by`、`reviewed_at`、`review_comment`、`created_at`。
- 仅 `assigned` / `accepted` 可申请转单；同一工单同一时间最多一条 `pending`。
- 批准：`assigned_to = 新维修工`、`assigned_at = 审批时间`、`assigned_by = 主管`、状态回 `assigned`（新维修工重新接单）；安全许可生成新版本（version+1，检查项清空为未确认、`result=HOLD`），新维修工必须重新提交安全确认；`accepted_at` 不覆盖（响应 SLA 以首次接单为准）。
- 已进入 `in_progress` 后不支持转单（二期）。

#### work_order_correction（更正记录）
`id`、`work_order_id`（仅 completed 工单）、`corrected_by`（主管）、`reason`、`changes`（json：字段 before/after，允许更正 `description`、`fault_type`、维修记录文本等）、`created_at`。只追加，不改原记录。

### 2.3 安全许可

#### safety_permit（安全许可版本快照）
`id`、`work_order_id`、`version`（每次评估递增，不覆盖历史）、`risk_level`（simplified/full）、`result`（HOLD/APPROVAL_REQUIRED/RELEASE）、`evaluated_at`、`created_by`、`created_at`。唯一 `(work_order_id, version)`；最新版本（version 最大）为当前结果。

#### safety_permit_check（检查项，逐项记录提交人与审批人）
`id`、`permit_id`、`check_code`、`check_type`（blocking/approval）、`required`（0/1）、`status`（pending/satisfied/failed/approved/rejected）、`evidence`（text，可空）、`submitted_by`、`submitted_at`、`reviewed_by`、`reviewed_at`、`review_comment`、`created_at`、`updated_at`。唯一 `(permit_id, check_code)`。
规则：
- A/B 类 `risk_level=full`：检查项为 5 个阻断项 + 2 个审批项；C 类 `simplified`：只有 `loto` 一个阻断项。
- 维修工提交安全确认（请求带 `expected_version`）：与最新版本不一致 → 409 `PERMIT_VERSION_CONFLICT`；一致则创建新版本：复制上一版本检查项，写入各阻断项提交结果（`satisfied`/`failed`）与证据，**审批项重置为 `pending` 并清空审批人/时间**；重新评估：任一阻断项未满足 → `HOLD`；否则存在审批项未批准 → `APPROVAL_REQUIRED`；否则 `RELEASE`。
- 主管审批（请求带 `expected_version`，可对多个审批项一次决策）：版本不一致 → 409；一致则创建新版本：复制后把对应审批项改 `approved`（记录 `reviewed_by`、`reviewed_at`、`review_comment`）或 `rejected`（记录原因）；重新评估全部检查项：任一阻断项未满足 → `HOLD`；存在审批项为 `pending`/`rejected` → `APPROVAL_REQUIRED`；全部 `approved` → `RELEASE`。
- 只有最新版本 `RELEASE` 才能进入 `in_progress`（开工/恢复维修时校验），且每次开工/恢复都重新读取最新版本。
- 转单批准时生成新版本（检查项全部重置为 `pending`，`result=HOLD`）。

### 2.4 备件

#### spare_part（备件）
`id`、`part_code`（唯一）、`name`、`specification`、`unit`、`warehouse`、`on_hand_quantity`、`reserved_quantity`、`available_quantity`（生成列 = `on_hand_quantity - reserved_quantity`）、`issued_quantity`、`returned_quantity`、`safety_stock`、`currency`、`unit_price`、`created_at`、`updated_at`。
约束：`on_hand_quantity >= 0`、`reserved_quantity >= 0`、`available_quantity >= 0`、`issued_quantity >= 0`、`returned_quantity >= 0`。
不变量（任何事务提交后必须成立）：
- `available_quantity = on_hand_quantity - reserved_quantity`
- `reserved_quantity = Σ(quantity - issued_quantity - released_quantity)`（对所有 `active` / `partially_issued` 预占）
- `on_hand_quantity` 只通过 `receive`（+）、`issue`（−）、`return`（+）变化；`issued_quantity = Σ(issue 流水)`；`returned_quantity = Σ(return 流水)`。

#### spare_part_reservation（预占）
`id`、`work_order_id`、`part_id`、`quantity`、`issued_quantity`、`released_quantity`、`returned_quantity`、`status`、`created_by`、`created_at`、`updated_at`。剩余预占 = `quantity - issued_quantity - released_quantity`。
- 预占失败（可用不足）不写记录（返回 409），工单由维修工/主管显式暂停（`waiting_parts`）；补货后重新发起预占。
- 发料不得使 `issued_quantity + released_quantity > quantity`，且 `qty <= on_hand_quantity`。

#### stock_movement（库存流水）
`id`、`part_id`、`work_order_id`、`reservation_id`、`type`（receive/issue/return）、`quantity`、`operator_id`、`note`、`created_at`。
- `receive`：`on_hand_quantity += quantity`；写审计；不自动恢复暂停工单。
- `issue`：`on_hand -= qty`，`reserved -= qty`，`issued += qty`，预占 `issued_quantity += qty`（部分发料 `partially_issued`，全部发料 `issued`）。
- `return`：`on_hand += qty`，`returned += qty`，预占 `returned_quantity += qty`。

#### 备件流程规则（与 [API 契约](api.md) 一致）
- 预占：`available >= qty` 时原子 `reserved += qty`；不扣现有。
- 发料条件原子更新：`qty <= quantity - issued_quantity - released_quantity` 且 `qty <= on_hand_quantity`；两个并发请求只成功一个，另一个 409。
- 恢复暂停工单：状态 `paused`、原因 `waiting_parts`、最新安全许可 `RELEASE`、且自最近一次 `pause_started_at` 以来该工单至少有一条 `issue` 流水；否则 409 `CONTINUE_CONDITION_NOT_MET`。
- 取消/合并工单：释放活跃预占（`reserved -= 剩余`，`released_quantity += 剩余`，状态 `released`）；已发料走退库。
- 关单：存在 `active`/`partially_issued` 预占 → 409 `ACTIVE_RESERVATION_ON_CLOSE`。

### 2.5 停机

#### downtime（停机）
`id`、`equipment_id`、`started_at`、`ended_at`、`reason`、`source`（alarm/report/manual）、`status`、`created_at`。约束：同一设备同一时间最多一条 `active`（应用事务 + 条件更新保证）。

#### downtime_work_order（停机-工单关联）
`id`、`downtime_id`、`work_order_id`、`relation_type`（primary/linked/merged）、`created_at`。唯一 `(downtime_id, work_order_id)`。
- 创建停机的那张工单为 `primary`；之后关联到同一停机的不同故障工单为 `linked`。
- 若 `primary` 工单被取消/合并，则把最早创建（`work_order.created_at`, `id`）的仍活跃 `linked` 工单提升为 `primary`；若没有活跃工单，停机在该事件时间结束（`ended_at` = 取消/合并时间）。
- 结束：关联到该停机的所有活跃工单都结束时，停机结束；统计按 `downtime` 记录算一次。

### 2.6 通知 / 幂等 / 审计

#### notification（通知及升级记录）
`id`、`recipient_id`、`recipient_role`、`type`、`title`、`body`、`object_type`、`object_id`、`channel`（一期固定 `in_app`）、`dedup_key`（唯一，可空；定时类通知必填）、`read_at`、`created_at`。
- 定时任务通知（80% 提醒、超时）用 `dedup_key` 唯一约束保证只发一次：`sla:{work_order_id}:{response|resolve}:80`、`sla:{work_order_id}:{response|resolve}:overdue`。
- 超时升级记录 = `notification(type=sla_overdue)` + `audit_log(action='sla.escalated')`，不单独建表。
- 通知对象与触发点见 [SLA、通知与报表口径](operations-rules.md)。

#### idempotency_record（幂等记录）
`id`、`actor_id`、`endpoint`（`METHOD path` 模板）、`idempotency_key`、`request_hash`（sha256：method + path + 规范化 query + 规范化 body）、`state`（processing/completed）、`response_status`、`response_body`（json）、`resource_id`、`created_at`、`completed_at`、`expires_at`。唯一 `(actor_id, endpoint, idempotency_key)`；保留 24 小时。
- 只缓存 2xx 响应；请求处理失败（4xx/5xx）删除记录，允许同 key 重试。
- `processing` 状态超过 60 秒视为失效，可被同 key 重新占用；处理中同 key 并发请求返回 409 `IDEMPOTENCY_IN_PROGRESS`。
- 相同 key + 相同 `request_hash`：回放第一次响应（状态码/body 相同，响应头 `Idempotent-Replay: true`）。
- 相同 key + 不同 `request_hash`：409 `IDEMPOTENCY_KEY_CONFLICT`。

#### audit_log（审计）
`id`、`actor_id`、`actor_role`、`action`、`object_type`、`object_id`、`before`（json）、`after`（json）、`trace_id`、`ip`、`created_at`。

### 2.7 AI / Agent（SQLite）

#### agent_run（AI 输出与请求锁）
`id`、`work_order_id`、`requested_by`、`status`（succeeded/degraded/failed）、`evidence_label`、`output`（json：causes/steps/part_suggestions）、`citations`（json：doc_id/page/section/chunk_id/text_hash）、`local_excerpts`（json：本地检索展示的手册片段，可含 local_only，不发给模型）、`prompt_hash`、`sent_chunk_ids`（json：实际发给模型的 chunk_id，只可能来自 confirmed+external_ok）、`model_name`、`model_version`、`temperature`（0）、`corpus_version`（= 索引的 `index_version`）、`response_hash`、`duration_ms`、`error_code`、`created_at`。
- 不存完整 prompt 原文（避免日志留存手册片段/个人信息），只存哈希、发送的 chunk_id 列表和输出。

#### agent_review（主管复核队列）
`id`、`work_order_id`、`agent_run_id`、`reason`（low_evidence/no_evidence/evidence_conflict/tool_failure）、`status`（pending/approved/rejected/needs_more_evidence）、`reviewed_by`、`reviewed_at`、`comment`、`created_at`。

#### rag_document / rag_chunk / rag_index_meta（RAG，SQLite 文件）
- `rag_document`：`doc_id`（主键）、`title`、`doc_type`、`equipment_type`、`version`、`source_url`、`license_tag`（external_ok/local_only）、`license_status`（confirmed/review_required/local_only）、`acquired_at`、`file_hash`（sha256）、`confirmed_by`、`confirmed_at`。check 约束：`not (license_tag = 'external_ok' and license_status <> 'confirmed')`。
- `rag_chunk`：`chunk_id`（主键）、`doc_id`、`page`、`section`、`ordinal`、`text`、`text_hash`（sha256）。FTS5 虚表 `rag_chunk_fts` 存 `text`，与 `rag_chunk` 通过 `chunk_id` 关联。
- `rag_index_meta`：`index_version`（主键，= 全部文档 `file_hash` + chunk `text_hash` 排序后的 sha256）、`corpus_version`（人工可读标签，如 `2026-12-v1`）、`built_at`、`doc_count`、`chunk_count`。
- 检索：`select ... from rag_chunk join rag_document on ... where rag_document.equipment_type = ?`（先 FTS5 查 chunk 再 JOIN 过滤）。
- 本地展示路：所有许可状态中可本地检索的文档（含 local_only）；模型路：仅 `license_status='confirmed' and license_tag='external_ok'`。两路分开返回，模型请求体只能出现第二路的 chunk。

#### knowledge_article（二期预留）
一期不使用；关单后自动生成知识草稿放二期。字段沿用早期草案，一期暂不建表。

## 3. 命名与约束约定

- 工单号：`WO-yyyyMMdd-序号`；设备编号：`CP-车间-序号`。
- MySQL 开放工单唯一：`active_dedup_key` 生成列 + 唯一索引；创建工单事务中插入，重复键则查询已有开放工单并返回；并发创建按 [测试设计](testing.md) C-04/C-06。
- 已完成/已取消不可物理删除；已完成修正用 `work_order_correction`。
- 库存更新必须原子条件更新；所有状态变化写 `work_order_status_history` 与 `audit_log`。
- **幂等**：除 `POST /api/auth/login`、`POST /api/integrations/alarms`（以 `(source_type, source_event_id)` 天然幂等）、通知标记已读（天然幂等）外，**所有业务写接口**（POST/PUT/PATCH/DELETE）一律要求 `Idempotency-Key` 请求头，缺头返回 400 `IDEMPOTENCY_KEY_REQUIRED`。清单见 [API 契约](api.md) 第 3 节。
- 安全许可的提交/审批除幂等外还必须带 `expected_version` 做版本校验，不一致返回 409 `PERMIT_VERSION_CONFLICT`。
