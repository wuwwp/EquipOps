# EquipOps 领域数据模型（v14）

> 本文是 EquipOps 一期数据模型基线，配套：[设计基线](design.md)、[API 契约](api.md)、[角色权限矩阵](permissions.md)、[SLA、通知与报表口径](operations-rules.md)、[测试设计](testing.md)。**第一阶段落地范围（2026-12-20）**：`V1__core_schema.sql` 已落地 24 张核心表（workshop、equipment_type、fault_type、`user`、equipment、qr_token、equipment_event、work_order、work_order_source_event、work_order_status_history、work_order_pause、repair_cycle、repair_record、acceptance_record、work_order_no_seq、safety_permit、safety_permit_check、spare_part、spare_part_reservation、stock_movement、downtime、downtime_work_order、idempotency_record、audit_log），`V2__idempotency_ascii_binary.sql` 将幂等作用域列改为 ASCII 二进制排序规则，`V3__phase1_second_audit_fixes.sql` 为 `work_order_pause` 增加发料基线 `issue_baseline_movement_id` 并扩容 `spare_part` 累计数量列（`DECIMAL(20,2)`）后重建 `available_quantity`，`V4__phase1_third_audit_pause_baseline.sql` 按可靠审计证据重建历史暂停发料基线（证据不足时保守回退），`V5__phase1_third_audit_status_history_interval.sql` 清理负区间并增加 `entered_at <= left_at` 检查约束，`V6__phase1_third_audit_downtime_interval.sql` 校正旧版未来开始时间/负区间停机；第二阶段当前步骤新增 `V7__phase2_pause_parts.sql`（`work_order_pause_part` 与 `stock_movement(work_order_id, part_id, id)` 索引）与 `V8__phase2_alarm_episode.sql`（`alarm_episode` 并扩展 `equipment_event` 告警周期/恢复字段），累计 26 张表；**第三阶段注记（2026-12-24 更新）**：`V10__agent_run.sql` 新增 `agent_run`（只读 AI 运行记录：快照/状态/展示原因/许可校验/模型与 usage/落库输出/审计 hash 等），`V11__agent_run_sufficiency_judge.sql` 为 `agent_run` 增加 `sufficiency_judge json null`（裁判诊断白名单，仅审计视图返回），累计 **27 张表**（V11 只加列不加表）；MVP 不建 `agent_review`/`agent_review_history`/`notification` 等表，`rag_*` 仍在 Python SQLite。状态/证据标签/展示原因枚举以 [ai-assistant.md](ai-assistant.md) 与 OpenAPI 为准。本文其余后置表不在当前阶段建表。
> 时间统一存 UTC，界面显示本地时间；金额 `decimal(14,2)`；工时 `decimal(6,2)`；单笔库存请求/流水/预占数量 `decimal(12,2)`，`spare_part` 累计库存列 V3 起 `decimal(20,2)`（生成列 `available_quantity` 同步）；时间列用 `datetime(3)`；主键 `bigint` 自增；字符集 `utf8mb4`；引擎 `InnoDB`。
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
| `pending_close` | 待关单 | 操作工验收通过，等主管关单；进入即释放 `active_dedup_key`（**不属于开放工单**，后续同设备同故障报修/告警新建工单），也**不属于停机活跃工单** |
| `completed` | 已完成 | 主管关单；不可修改（修正走 `work_order_correction`） |
| `cancelled` | 已取消 | 仅待派单、已派单、已接单，或暂停且尚未开始任何维修周期；**只由主管 `/cancel` 产生** |

开放工单集合（去重规则用）：`pending_dispatch, assigned, accepted, in_progress, paused, pending_acceptance, returned`；`pending_close, completed, cancelled` 不算开放。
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
一期转换规则（事件驱动，见 2.1；第二轮审计 R-02 冻结）：
- 设备状态只按“当前活跃停机关联的 `in_progress` 工单”经 `EquipmentStatusRules` 重算：有活跃停机且存在关联 `in_progress` → `maintenance`；有活跃停机但无关联 `in_progress` → `down`；无活跃停机 → `running`。
- 创建停机关联的工单若已处于 `in_progress`，关联后立即重算为 `maintenance`（不无条件写 `down`）；工单离开 `in_progress` 时仅当其关联当前活跃停机才重算；未关联停机的 `in_progress` 工单开工/暂停/提交验收/取消不改变 `equipment.status`。
- 停机结束时设备重算为 `running`（无活跃停机）；`retired` 为终态，永不被任何停机/工单联动覆盖。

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
`work_order_source_event.dedup_review_status`：`none`（自动并入，无需裁决）、`pending`（疑似重复，待主管查看）、`resolved_merged`（主管确认并入原单）、`resolved_separate`（经核实不属于原工单故障/非重复；`review_comment` 必填，**不自动建单也不迁移来源事件**，来源事件仍挂原工单作追溯；界面/契约/审计文案：“判定为不同问题 ≠ 自动建单，需按正确 `fault_type_code` 由报修人重新报修；不同 code 可立即新建，同 code 仍须等原单进入 `pending_close`/完成/取消后新建”）。
`dedup_review_reason`：`over_300s`（`occurred_at` 不在 `[work_order.created_at, work_order.created_at + 300s]` 窗口内：超过 300 秒或早于创建时间）、`content_conflict`（调用方明确给出的标准 `fault_type_code` 与原开放工单相同而因此并入，但事件原始文本/原始码命中另一个故障类型的别名，内容自相矛盾）。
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
`primary`（创建停机的工单）、`linked`（后续关联工单；原 `primary` 被取消时改为 `linked` 以释放唯一 `primary` 槽位）。

### 附件存储状态 `attachment.storage_status`
`pending`（元数据已提交、文件尚未移动到最终路径）、`stored`（文件已落盘并校验）、`missing`（对账确认文件缺失，已告警）。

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
- **evidence_label 与复核原因唯一映射（冻结）**：
  - 模型结构化输出 `evidence_conflict=true` → `evidence_label=manual_review_required`、复核 `evidence_conflict`；`limited` → 复核 `low_evidence`；`no_evidence` → 复核 `no_evidence`；模型自评 `manual_review_required`（非冲突、非剔除）→ 复核 `low_evidence`；`sufficient` 且无冲突 → 不建复核；
  - 输入剔除（部分/整体）→ 复核 `input_redaction`（覆盖 evidence_conflict/tool_failure/low/no）；
  - 模型失败 → 本地有结果 `degraded` / 本地无结果或检索失败 `failed`，复核 `tool_failure`；
  - 模型路无 external 候选片段（不调用模型）→ 本地有结果 `degraded`、`evidence_label=manual_review_required`、复核 `no_evidence`；本地无结果 `failed`、`evidence_label=manual_review_required`、复核 `no_evidence`；本地检索失败 `failed`、`evidence_label=manual_review_required`、复核 `tool_failure`；
  - 许可门禁或 Java 二次校验失败 → 复核 `license_violation`（最高优先级）。

### AI 复核原因 `agent_review.reason`
`low_evidence`（依据有限）、`no_evidence`（无依据）、`evidence_conflict`（证据冲突：模型结构化输出 `evidence_conflict=true`，表示所引片段相互矛盾）、`tool_failure`（模型/检索失败）、`input_redaction`（用户输入含仅本地内容被剔除）、`license_violation`（Java 二次许可校验失败：响应含未在 allowlist 的 chunk、元数据缺失或哈希/版本不匹配）。同一运行的复核原因优先级：`license_violation` > `input_redaction` > `tool_failure` > `evidence_conflict` > `no_evidence`/`low_evidence`（只建一条复核记录）。每次创建 `agent_review` 都发一条 `ai_review_required` 通知给维修主管（不设 dedup_key，由触发它的幂等业务请求保证不重复）。

### AI 复核状态 `agent_review.status`
`pending`（待复核）、`approved`（认可）、`rejected`（驳回）、`needs_more_evidence`（要求补证据）。

### SLA 结果 `work_order.response_sla_result` / `resolve_sla_result`
`pending`（未结束）、`met`（按时达成）、`breached`（超时）。

### 许可三态 `rag_document.license_status` / `license_tag`
`license_status`：`confirmed` / `review_required` / `local_only`；`license_tag`：`external_ok` / `local_only`。
合法组合：`external_ok` 必须 `confirmed`；`local_only` 不可 `external_ok`（数据库 check 约束 + 应用校验）。

## 2. 表与字段

### 2.1 用户与设备

#### workshop（车间，受控词表）
`code`（主键，规范 code，如 `workshop_1`）、`name`。种子初始化 3 个车间；`user.workshop` 与 `equipment.workshop` 均作为规范 code 外键 `→ workshop.code`（禁止字符串相等隐式匹配），报表/数据范围/通知按该外键关联。

#### user（用户）
`id`、`username`（唯一；规范化为小写，满足 `^[a-z0-9_]{3,32}$`）、`password_hash`（BCrypt；密码 ≥8 位且同时含字母和数字）、`display_name`、`role`（单值枚举）、`workshop`（规范 code，`FK → workshop.code`；操作工必填，其他可空）、`enabled`、`failed_login_count`、`locked_until`、`last_login_at`、`created_at`、`updated_at`。
- 一期一个账号一个角色，不做多角色绑定表。
- 演示账号由 `scripts/seed` 读取环境变量 `DEMO_PASSWORD` 后用 BCrypt 哈希入库；仓库不放明文密码。
- 操作工数据范围 = `user.workshop` 对应车间设备 + 自己报的工单（不再单设操作工设备范围表）。
- 登录失败计数用行锁/原子自增更新（`failed_login_count = failed_login_count + 1`），按用户名+IP 限流（10 次/分，超限 429 + `Retry-After`）。

#### equipment（设备）
`id`、`asset_code`（唯一）、`name`、`equipment_type`（受控值，一期固定 `air_compressor`，显示“空压机”；`FK → equipment_type.code`，#01 决策不重复建列级 check/枚举约束）、`workshop`（规范 code，`FK → workshop.code`）、`location`、`criticality`（A/B/C）、`status`（running/down/maintenance/retired）、`qr_token_id`、`commissioned_on`、`created_at`、`updated_at`。
- `status` 按 1 节“设备状态”规则在各业务事件里同事务更新并写审计。

#### qr_token（二维码）
`id`、`equipment_id`、`token`（随机、唯一、≥128 位 base64url、不含设备编号）、`status`（active/revoked）、`created_at`、`revoked_at`，以及生成列 `active_equipment_id`（`case when status = 'active' then equipment_id else null end`）+ 唯一索引（每台设备最多一个 active token）。
- 换码：同一事务把旧 token 置 `revoked`（写 `revoked_at`）并插入新 active token、更新 `equipment.qr_token_id`；旧 token 扫码 404。

#### equipment_event（设备事件 / 遥测原始内容）
`id`、`equipment_id`、`alarm_episode_id`（V8，可空，关联告警周期）、`result_work_order_id`（V8，可空，该事件对应的结果工单）、`source_type`（alarm/telemetry/manual_report）、`source_event_id`（UUID v4）、`event_type`（alarm/telemetry/report/recovery）、`aggregated`（V8，0/1，周期内重复告警仅留原始事件、未逐条写来源事件时为 1）、`occurred_at`（存 UTC；入参为带偏移 ISO-8601）、`payload`（json，原始正文：告警含温度、振动、电流、报警码、是否停机、原始故障文本等；人工报修含 description、fault_type_code、is_downtime、reporter_id；恢复含 equipment_code/fault_type_code/occurred_at）、`payload_hash`（`char(64)`，按 [API 契约](api.md) §3 规范化 JSON 的 sha256，64 位小写十六进制）、`received_at`、`created_at`。
- **事件时间窗口（冻结）**：告警 `occurred_at` 必填，人工报修缺省 `now`；入参必须带偏移（如 `+08:00`），服务端转 UTC 存储；合法窗口 `[now-24h, now+5min]`，越界返回 400 `EVENT_TIME_OUT_OF_RANGE` 且不落库（不写本表/来源事件/工单/停机）。三种受理入口在取得设备行锁以及并入已有开放工单时的 `work_order` 行锁后再确定最终 `now` 并重新校验窗口，人工报修缺省 `occurred_at` 使用最终 `now`，校验通过后才写来源事件/停机/审计（第四轮 P2-03）。`active_dedup_key` 唯一键冲突回查已有开放工单的分支在重新锁定 `work_order` 后以最终锁后时间复核窗口，并把已写入的本表 `occurred_at`（缺省时间时）/`received_at`/`created_at` 同步为该最终时间，再写来源事件、停机/关联与合并审计，保证整次受理只使用一套锁后时间（第五轮 P3-01）。
- 唯一约束 `(source_type, source_event_id)`。
- `source_event_id` 要求：一期模拟器与服务端生成 UUID v4；外部来源必须保证同一 `source_type` 内不复用；同 ID 不同 `payload_hash` 返回 409 `SOURCE_EVENT_CONFLICT`。
- **人工报修落库**：`POST /api/work-orders` 每次成功创建或并入时，由服务端生成 `source_event_id`（UUID v4），在同一事务原子写入 `equipment_event`（`source_type=manual_report`、`event_type=report`、`occurred_at=请求的 occurred_at ?? 最终 now`、`payload={equipment_id, fault_type_code, description, is_downtime, reporter_id}`、`payload_hash`）与 `work_order_source_event` 及工单（新建或并入）。响应返回该 `source_event_id`。
- Agent 读取 `payload` 时只取字段白名单（`temperature_c`、`discharge_pressure_mpa`、`vibration_mm_s`、`current_a`、`alarm_code`、`is_downtime`、`raw_fault_text`），并写审计。
- V8 约束：`event_type` check 扩为 `alarm/telemetry/report/recovery`；`aggregated` check `in (0,1)`；`alarm_episode_id`/`result_work_order_id` 外键到 `alarm_episode(id)`/`work_order(id)`（restrict），并建 `alarm_episode_id` 索引。
- V9 约束（第二阶段工业接入）：`V9__phase2_telemetry_index.sql` 为 `equipment_event` 增加复合索引 `(equipment_id, source_type, event_type, occurred_at, id)`，用于最新遥测与历史曲线查询；telemetry 事件复用本表（`source_type='telemetry'`、`event_type='telemetry'`、`payload` 规范化字段见 [工业数据接入与实时推送](industrial-iot.md)），不新增表。`source_type='alarm'` 的阈值告警/恢复事件仍由 `IntakeService`/`AlarmEpisodeService` 写入并挂接周期。

#### alarm_episode（持续告警周期，V8）
`id`、`equipment_id`、`fault_type_code`、`work_order_id`（当前关联工单，持续告警重建单时更新）、`status`（active/recovered）、`active_key`（存储生成列：`status='active'` 时 `concat(equipment_id, ':', fault_type_code)`，否则 null）+ 唯一索引（同设备同故障同时最多一个活跃周期）、`started_at`、`last_seen_at`、`recovered_at`、`window_started_at`、`window_count`（当前聚合窗口内已计入事件数）、`occurrence_count`（周期累计告警次数）、`recovery_event_id`（恢复事件的 `source_event_id`，可空）、`created_at`、`updated_at`。
- 约束：`status in ('active','recovered')`、`window_count >= 1`、`occurrence_count >= 1`；外键 `equipment_id`/`fault_type_code`/`work_order_id` 均 restrict；索引 `(equipment_id, status)`、`(work_order_id)`。
- 首次告警建周期：`started_at=last_seen_at=window_started_at=now`、`window_count=occurrence_count=1`，写 `alarm.episode_started` 审计；周期内重复告警更新 `last_seen_at`、`occurrence_count+1`、窗口计数；窗口满（`now >= window_started_at + aggregation-window`，默认 `PT5M`）后首条告警写一条 `dedup_review_status=none` 的汇总来源事件、写 `alarm.window_aggregated` 审计并重置窗口为 `now/1`；`content_conflict` 不聚合（仍写 `pending` 来源事件与 `work_order.merged`）。
- 原工单关闭/取消后持续告警重建工单并回写 `work_order_id`、重置窗口（`window_started_at=now, window_count=1`）；若仍存在其他开放工单则重新挂接并写来源事件与合并审计（`aggregated=false`）。
- 恢复：`POST /api/integrations/alarms/recovery` 锁设备后锁活跃周期，命中时插入 `equipment_event(event_type='recovery', alarm_episode_id, result_work_order_id)`、更新 `status='recovered'`/`recovered_at`/`recovery_event_id`/`updated_at`、写 `alarm.recovered` 审计（actor 为空，`object_type='alarm_episode'`）；不修改 `work_order`/`equipment`/`downtime`。无活跃周期时不写审计，仅落 `alarm_episode_id=null` 的 orphan recovery 事件。相同 `source_event_id` 重放按 payload 哈希比对，相同返回 `duplicate=true` 并读取其关联周期当前状态，不同 409 `SOURCE_EVENT_CONFLICT`。

### 2.2 工单与维修

#### work_order（工单）
`id`、`order_no`（唯一，`WO-yyyyMMdd-序号`，序号至少 4 位零填充；由 `work_order_no_seq` 在建单事务内行锁自增生成，日界线 Asia/Shanghai，不补号）、`equipment_id`、`equipment_type`（规范值 `air_compressor`）、`sla_class`（创建时从 `equipment.criticality` 复制快照）、`source_type`、`fault_type_code`（标准故障类型代码，如 `overheat`，`FK → fault_type.code`）、`source_fault_code`（原始设备/告警码，如 `E057`，可空）、`priority`、`status`、`title`、`description`、`is_downtime`、`reporter_id`（人工报修=当前登录用户 id；告警建单可为空）、`assigned_to`、`assigned_by`、`assigned_at`、`accepted_at`（首次接单时间；转单后新维修工再次接单不覆盖）、`start_repair_at`（最近一次进入维修中）、`submit_acceptance_at`（最近一次提交验收）、`first_submitted_at`（首次进入待验收）、`accepted_acceptance_at`（操作工验收时间）、`closed_at`、`closed_by`、`due_response_at`、`due_resolve_at`、`response_sla_result`、`resolve_sla_result`、`dedup_key`（`equipment_id + ":" + fault_type_code`）、`active_dedup_key`（生成列，唯一索引）、`paused_from_status`（`accepted`/`in_progress`）、`pause_reason`、`pause_note`（最近一次暂停备注，可空，≤200 字）、`pause_started_at`、`pause_ended_at`、`cancel_reason`、`created_at`、`updated_at`。
- **建单默认值（冻结）**：
  - 告警建单：`reporter_id=null`（系统告警，无个人报修人）；`title = 请求 title ?? "{asset_code} {fault_type.name}告警"`；`priority = 请求 priority ?? fault_type.default_priority`；`is_downtime` 取请求值；`source_fault_code = alarm_code`。
  - 人工报修：`reporter_id = 当前登录用户 id`；`title = 请求 title ?? "{asset_code} {fault_type.name}"`；`priority = 请求 priority ?? fault_type.default_priority`；`is_downtime` 取请求值（默认 false）；`source_fault_code = null`。
  - 优先级由请求或 `fault_type.default_priority` 唯一决定；通知里的“报修人”在 `reporter_id` 为空时按 [SLA、通知与报表口径](operations-rules.md) 2.1 的告警建单规则取设备所属车间操作工。
- `active_dedup_key` 生成列：`case when status in ('pending_dispatch','assigned','accepted','in_progress','paused','pending_acceptance','returned') then dedup_key else null end`，唯一索引；MySQL 8.4 用生成列，无 `stored` 关键字（默认虚拟列）。
- 已完成修正不再放本表字段，改由 `work_order_correction` 表承载。
- `due_response_at = created_at + 响应时限`；`due_resolve_at = created_at + 解决时限`（均为创建时冻结的**未计停表基线截止**，仅作展示参考）；是否 80%/超时一律按 `elapsed(now)` 动态判定（扣除 `work_order_pause` 暂停区间，见 [SLA、通知与报表口径](operations-rules.md)）。

#### fault_type（故障类型标准表）
`code`（主键，如 `overheat`、`low_pressure`、`noise`、`oil_leak`、`vibration`、`other`）、`name`（如“排气温度高”）、`aliases`（json：E057、高温、排气温度高等）、`equipment_type`（一期固定 `air_compressor`）、`default_priority`（默认优先级：`urgent`/`high`/`medium`/`low`，种子数据示例：overheat=urgent、low_pressure=high、oil_leak=high、noise=medium、vibration=medium、other=medium）、`active`。`dedup_key` 必须用 `code` 不能直接用自由文本；`work_order.fault_type_code` 以 `FK → fault_type.code` 约束。

#### work_order_source_event（工单来源事件，一对多）
`id`、`work_order_id`、`equipment_event_id`（唯一，关联原始事件）、`source_type`、`source_event_id`、`event_type`、`event_time`、`payload_hash`、`dedup_review_status`、`dedup_review_reason`、`reviewed_by`、`reviewed_at`、`review_comment`、`created_at`。
- 唯一约束 `(source_type, source_event_id)`。
- 同一来源事件重复到达：只保留一行；返回原工单（200，`duplicate=true`）；同 ID 不同 `payload_hash` → 409。
- 一张工单可关联多个不同来源事件。
- 自动并入窗口：仅当 `work_order.created_at <= occurred_at <= work_order.created_at + 300s` 才自动并入，`dedup_review_status=none`。
- 超出窗口（`occurred_at > created_at + 300s` **或早于 `created_at`**）：仍并入原工单，`dedup_review_status=pending`、`dedup_review_reason=over_300s`。
- 内容冲突：仅当调用方明确给出 `fault_type_code`（标准码）且与原开放工单相同、按唯一规则并入时，事件原始文本/原始码又命中其他故障类型别名 → 仍并入该唯一对应原工单，`dedup_review_status=pending`、`dedup_review_reason=content_conflict`。映射不唯一且未给标准码直接 400 `FAULT_TYPE_AMBIGUOUS`，不并入任何工单。
- 同一设备可同时存在多个不同 `fault_type_code` 的开放工单（各自独立去重键）；并入目标只由标准 `fault_type_code` 唯一确定。
- 人工报修（新建或并入）同样写入 `equipment_event(source_type=manual_report)` 与 `work_order_source_event`（`source_event_id` 服务端生成 UUID v4）。
- 主管裁决（`POST /api/source-events/{event_row_id}/dedup-review`）：请求体含 `decision`（`resolved_merged` / `resolved_separate`）与**必填** `comment`；同事务记录 `reviewed_by`、`reviewed_at`、`review_comment` 并写审计。
  - `resolved_merged`：确认并入原工单，不改变工单归属（来源事件裁决结果，不存在工单间合并接口）。
  - `resolved_separate`（经核实不属于原工单故障/非重复）：**判定为不同问题 ≠ 自动建单**；不自动创建新工单，也不迁移来源事件，来源事件仍挂原工单作追溯。需按正确 `fault_type_code` 由报修人重新报修：不同 code 可立即新建，同 code 仍须等原单进入 `pending_close`/完成/取消后新建（界面/契约/审计文案一致）。

#### work_order_status_history（状态历史/区间）
`id`、`work_order_id`、`from_status`、`to_status`、`operator_id`、`reason`、`entered_at`、`left_at`。
- **`left_at` 约定**：当前状态对应行为 `null`；每次状态迁移时同一事务把旧当前行写入 `left_at=迁移时间`，并插入新当前行（`left_at=null`）。区间统计用 `[entered_at, left_at)`（`left_at` 为空按当前时间/永不结束）。关闭当前行 SQL 必须带 `entered_at <= now` 并断言恰好更新 1 行，否则抛错回滚整个状态迁移事务；V5 迁移先将存量 `left_at < entered_at` 修正为 `left_at = entered_at`，并新增数据库约束 `chk_wo_status_history_non_negative check (left_at is null or left_at >= entered_at)`（第三轮 P2-02）。

#### work_order_pause（暂停区间）
`id`、`work_order_id`、`paused_from_status`（accepted/in_progress）、`reason`（`waiting_parts`）、`note`（`varchar(200)`，可空；来自 `/pause` 请求的 `note`）、`issue_baseline_movement_id`（V3；暂停时该工单最大 `issue` 流水 ID，无流水为 0，历史数据回填暂停开始前最新 issue 流水 id）、`started_at`、`ended_at`、`duration_seconds`、`created_at`。
- 每次进入暂停写一行；`/pause` 在 `work_order` 行锁内按 `part_id` 升序锁备件后写 `work_order_pause_part` 明细，并查询该工单当前最大 `issue` 流水 ID 写入 `issue_baseline_movement_id`；有明细时正常恢复要求逐项满足缺料数量（按该工单该备件 `issue` 流水 `id > 基线` 累加），无明细的历史暂停沿用“当前最大 `issue` 流水 ID 严格大于基线”（不再用 `created_at >= started_at` 比较），不满足 409 `CONTINUE_CONDITION_NOT_MET`（有明细时 details 为 `{pause_id, missing_parts:[{part_id, part_code, required_quantity, issued_quantity, shortage}]}`）。V4 迁移用审计证据重建历史基线：优先匹配 `audit_log(action='work_order.paused')` 的 `after.pause_id`、`audit_log(action='spare_part.issued')` 的 `after.movement_id` 并按 `audit_log.id` 顺序取暂停审计前最大 issue 流水 ID；仅在暂停审计唯一且该工单所有 issue 流水审计唯一时视为可靠；`pause_id`/`movement_id` 必须是 JSON 整数（`json_type='INTEGER'`）且在 `[1, 9223372036854775807]`，JSON null、字符串（含数字前缀如 `"1001abc"`）、浮点、负数与超范围值不参与匹配且不触发严格模式转换错误（第四轮 P2-02）；无法可靠还原的暂停保守回退为该工单当前最大 issue 流水 ID（无则 0），开放暂停必须等待新的更大 ID 发料才可恢复，不静默放行（第三轮 P1-03）。V7 给 `stock_movement(work_order_id, part_id, id)` 加索引支撑按工单+备件统计基线后发料。
- 正常恢复、**取消**时都要闭合当前打开的暂停区间：补 `ended_at`（=操作时间）、`duration_seconds`，更新工单 `pause_ended_at`（=操作时间）；所有操作时间在取得行锁后读取，区间由 `TimeIntervals` 校验非负；取消仅限无任何维修周期的工单，不涉及 `repair_cycle.pause_seconds`。`/pause` 请求的 `note` 超过 200 字 → 400；保存到本表 `note`、工单 `pause_note` 并写入 `audit_log` after（含 `parts`）。
- **取消后的快照语义（冻结）**：**不清空**工单暂停快照；`paused_from_status`/`pause_reason`/`pause_note`/`pause_started_at` 保留最近一次值，`pause_ended_at` 更新为操作时间（非空），表示最近一次暂停已闭合。当前是否处于暂停只由 `work_order.status = 'paused'` 判断；不存在“打开的暂停区间”（`work_order_pause.ended_at is null`）与 `status='paused'` 不一致的提交状态。
- SLA 扣除和 `repair_cycle.pause_seconds` 都从这里计算。
- 工单表上的 `paused_from_status/pause_note/pause_started_at/pause_ended_at/pause_reason` 只保留“最近一次暂停”快照（取消后仍保留，不清空）。

#### work_order_pause_part（暂停缺料明细，V7）
`id`、`pause_id`、`part_id`、`required_quantity`（`decimal(20,2)`）、`created_at`。唯一 `(pause_id, part_id)`；外键 `pause_id → work_order_pause(id)`、`part_id → spare_part(id)` 均 restrict；check `required_quantity > 0`；索引 `part_id`。
- `/pause` 请求 `parts` 必填 1–20 项、`part_id` 不重复、每项数量 >0 且最多两位小数（单笔在应用层按 `DECIMAL(12,2)` 上限 `9999999999.99` 校验），不存在备件 400；事务内按 `part_id` 升序锁备件后写明细。
- 暂停响应 `parts` 返回 `part_id/part_code/part_name/unit/required_quantity`；工单详情 `pause.parts` 实时计算 `issued_quantity`（该工单该备件 `issue` 流水 `id > 基线` 之和）与 `satisfied = issued_quantity >= required_quantity`，不落“已满足”列，避免与流水不一致。
- 恢复：逐项比较明细，缺料 409 `CONTINUE_CONDITION_NOT_MET`（details `{pause_id, missing_parts[...]}`），全部满足才闭合暂停并写 `work_order.resumed` 审计，after 含 `parts_fulfilled:[{part_id, part_code, required_quantity, issued_quantity}]`。
- 取消：当前打开暂停闭合、明细保留作历史；不开新的删除或状态字段。

#### repair_cycle（维修周期，方案 B）
`id`、`work_order_id`、`cycle_no`、`started_at`（**该周期**进入维修中的时间；返工周期为自己重新开工的时间，不是工单首次开工时间）、`ended_at`（该周期进入待验收的时间）、`pause_seconds`（累加，暂停→恢复时累加）、`is_rework`、`created_at`。唯一约束 `(work_order_id, cycle_no)`。
规则：一个周期代表一次完整维修尝试；**暂停不结束周期**，`pause_seconds` 累加，恢复后继续同一周期；**周期只以进入“待验收”结束**（`ended_at` = 该次进入 `pending_acceptance` 的时间；不存在其他结束原因，取消仅允许无周期的工单）；从“已接单→暂停”首次恢复进入“维修中”创建 `cycle_no=1`；返工重新进入“维修中”创建新周期 `is_rework=true`。

#### repair_record（维修记录）
`id`、`work_order_id`、`repair_cycle_id`（唯一）、`cause`（故障原因，text，必填）、`measures`（维修措施，text，必填）、`test_result`（测试结果，text，必填）、`labor_hours`（`decimal(6,2)`，≥0，必填）、`submitted_by`、`submitted_at`、`created_at`、`updated_at`。
- 一个维修周期一条记录；维修工在 `in_progress` 时填写/修改；提交验收前必填完整；返工新周期重新填写。
- 提交验收时把当时内容复制进验收快照？不需要，验收记录引用 `repair_cycle_id`，提交后本周期维修记录不可再改。

#### acceptance_record（验收记录）
`id`、`work_order_id`、`repair_cycle_id`（唯一约束：每个维修周期最多一条验收记录）、`result`（passed/rejected）、`comment`（验收意见）、`rework_reason`（仅 rejected 必填）、`accepted_by`（操作工）、`accepted_at`、`created_at`。
- 每次提交验收只允许一条验收结论；`rejected` 记录返工原因。
- **验收附件（v13 冻结：验收后上传）**：`POST /api/work-orders/{id}/acceptance` **不接收附件**；`acceptance_record` 类附件只在验收记录生成后（`passed` → 工单进入 `pending_close` 后，或 `rejected` → 进入 `returned` 后）由操作工通过附件上传接口上传，归属本次 `acceptance_record.id`；附件幂等、失败补偿、重复提交与缺失语义沿用通用附件规则。
- `rejected` 写入时同事务生成新的安全许可版本（version+1，检查项全部重置为未确认、`result=HOLD`），返工重新开工前必须重新提交安全确认（A/B 类还需主管重新批准审批项）。

#### attachment（附件）
`id`、`work_order_id`、`owner_type`（`report`/`repair_record`/`acceptance_record`）、`owner_id`、`file_name`（原文件名，仅展示）、`storage_status`（`pending`/`stored`/`missing`）、`temp_key`（临时文件相对路径，可空）、`storage_key`（最终随机文件名，不对外暴露路径）、`mime_type`、`size_bytes`、`sha256`、`uploaded_by`、`created_at`、`stored_at`（可空）。
- `owner_type=report` 时 `owner_id` 固定等于 `work_order_id`（报修单没有独立记录表）；`repair_record` / `acceptance_record` 时 `owner_id` 为对应记录 id，且该记录必须属于同一工单；服务端校验归属，不匹配 400 `ATTACHMENT_OWNER_MISMATCH`。
- **上传/下载权限矩阵**（与 [角色权限矩阵](permissions.md) 一致）：
  | `owner_type` | 上传角色 | 下载角色 |
  |---|---|---|
  | `report` | 操作工（仅自己报的工单）、维修工（仅被指派给自己或自己报的工单）、维修主管（全部） | 操作工（本车间设备 + 自己报的工单）、维修工（被指派给自己的工单或自己报的工单）、维修主管（全部） |
  | `repair_record` | 仅当前负责维修工（`in_progress` 且当前周期） | 同上（维修工 own 或自己报的工单 / 操作工范围 / 主管） |
  | `acceptance_record` | 操作工（本车间设备 + 自己报的工单；仅在验收记录生成后，`passed→pending_close` 或 `rejected→returned`） | 同上 |
  - 备件员不能上传或下载任何附件（403/404）；越权下载 404。
- 允许 `image/jpeg`、`image/png`、`image/webp`；单文件 ≤ 5MB；每个归属对象 ≤ 5 张（上传事务先锁 `work_order` 行后计数，计数含 `pending`+`stored`、不含 `missing`，超过返回 409）；服务端用 Apache Tika 校验真实类型与图片内容。
- 文件存服务器本地目录（路径由 `ATTACHMENT_STORAGE_PATH` 环境变量配置，不进公开仓库）。
- **上传审计**：每次成功上传写 `audit_log(action='attachment.uploaded')`，after 含 `attachment_id`、`work_order_id`、`owner_type`、`owner_id`、`sha256`、`size_bytes`、`mime_type`；下载写 `audit_log(action='attachment.downloaded')`（attachment_id、actor、时间）。
- **multipart 上传事务与崩溃补偿（v13）**：
  1. 文件先写入**随机临时文件**（随机上传实例名，不复用 `tmp/{request_hash}.part`；fsync），流式计算 `sha256`/`size`/MIME，再按最终 `request_hash` 规范化计算；
  2. 以 `(actor_id, endpoint, Idempotency-Key)` 插入 `processing` 记录占位；**占位必须先于附件落定/占位**（已存在按幂等规则回放/409）；占位成功后把临时文件重命名为含幂等记录 id 与随机上传实例的临时路径 `tmp/{idempotency_record_id}-{upload_instance}.part`，供失败清理与对账定位；
  3. 业务事务内校验归属与 `owner_token` fencing，插入 `attachment` 行（`storage_status='pending'`、`temp_key`、`storage_key`、`stored_at=null`），同事务写幂等 `completed`；
  4. 事务提交后把临时文件移动/重命名到最终路径 `storage_key`，成功后再更新 `storage_status='stored'`、`stored_at=now`、`temp_key=null`；任一步失败由补偿任务重试；
  5. **对账任务**（每 1 分钟及启动时）对 `storage_status='pending'` 的行覆盖五种状态：①`pending`（行存在、临时/最终均未就位）→ 重试；②`temp-only`（仅临时文件存在）→ 完成移动并置 `stored`；③`final-only`（仅最终文件存在）→ 校验大小/`sha256` 与行一致后置 `stored`、`stored_at=now`、`temp_key=null`，校验不符转 ④/缺失处理；④`both`（临时与最终均在）→ 校验后清理临时文件并置 `stored`；⑤`neither`（两者均不存在）→ 置 `missing`、写 `audit_log(action='attachment.missing')`、记录告警日志；后台每小时清理未被 `attachment` 引用且超过 24 小时的临时/最终文件；
  6. **下载**：`storage_status != 'stored'` 或最终文件不存在 → 409 `ATTACHMENT_NOT_AVAILABLE`（同时尝试触发补偿；若最终文件缺失标记 `missing` 并告警）；
  7. **同 key 重放**：先看 `attachment.storage_status`：`stored` 才回放原成功响应；`pending` 先尝试补偿（临时文件存在则完成移动）；`missing` 或补偿失败 → 409 `ATTACHMENT_NOT_AVAILABLE`，不得把成功响应当作可用文件回放；客户端可换新 key 重新上传。

#### work_order_transfer（转单申请与审批）
`id`、`work_order_id`、`from_technician_id`、`to_technician_id`（建议接手人，可空，主管审批时可指定/修改）、`reason`、`status`（pending/approved/rejected）、`requested_by`、`requested_at`、`reviewed_by`、`reviewed_at`、`review_comment`、`created_at`，以及生成列 `active_pending_work_order_id`（`case when status = 'pending' then work_order_id else null end`）+ 唯一索引（数据库保证同一工单最多一条 pending 转单申请）。
- 仅 `assigned` / `accepted` 可申请转单。
- 请求校验（v13）：转单申请的 `to_technician_id`（若给出）与审批的最终接手人必须是启用状态的维修工且 ≠ 原负责维修工；审批后接手人仍为空 → 400 `VALIDATION_ERROR`。
- 批准：`assigned_to = 新维修工`、`assigned_at = 审批时间`、`assigned_by = 主管`、状态回 `assigned`（新维修工重新接单）；安全许可生成新版本（version+1，检查项清空为未确认、`result=HOLD`），新维修工必须重新提交安全确认；`accepted_at` 不覆盖（响应 SLA 以首次接单为准）。**预占不随转单转移**：遗留预占保留在原工单、不随转单转移；新负责维修工可见并可基于既有预占继续申请发料（`issue` 仍只校验预占/库存条件，不因工单处于 `assigned` 而拒绝），主管可释放剩余预占；`assigned` 状态不允许新建预占。
- 已进入 `in_progress` 后不支持转单（二期）。

#### work_order_correction（更正记录）
`id`、`work_order_id`（仅 completed 工单）、`corrected_by`（主管）、`reason`、`changes`（json：字段 before/after，允许更正 `description`、`fault_type_code`、维修记录文本等）、`created_at`。只追加，不改原记录。

### 2.3 安全许可

#### safety_permit（安全许可版本快照）
`id`、`work_order_id`、`version`（每次评估递增，不覆盖历史；**数据库只存 >=1 的行，不存 version=0 行**）、`risk_level`（simplified/full）、`result`（HOLD/APPROVAL_REQUIRED/RELEASE）、`evaluated_at`、`created_by`、`created_at`。唯一 `(work_order_id, version)`；最新版本（version 最大）为当前结果。
- **初始版本语义（冻结）**：无任何 `safety_permit` 记录时，当前版本号 = 0（等价于“尚无许可，结果为 HOLD”，不是一条落库记录）。`latest_version = 有记录 ? max(version) : 0`。首次提交安全确认必须用 `expected_version=0`，生成 `version=1`；此时**按设备等级生成检查项**（`criticality=A/B` → `risk_level=full`，5 阻断项 + 2 审批项；`criticality=C` → `risk_level=simplified`，仅 `loto`），不复制上一版本。
- **有上一版本时**：提交确认 / 主管审批复制上一版本检查项并生成 `version=latest+1`；转单批准、验收退回时生成 `version=latest+1`（若 `latest=0` 则生成 `version=1`），检查项按设备等级生成后全部置 `pending`、`result=HOLD`。
- 版本 0 仅作为应用层“尚无许可”的初始期望值；任何 `safety-permit` 查询返回 `latest_version` 与行列表（无行时 `latest_version=0`）。

#### safety_permit_check（检查项，逐项记录提交人与审批人）
`id`、`permit_id`、`check_code`、`check_type`（blocking/approval）、`required`（0/1）、`status`（pending/satisfied/failed/approved/rejected）、`evidence`（text，可空）、`submitted_by`、`submitted_at`、`reviewed_by`、`reviewed_at`、`review_comment`、`created_at`、`updated_at`。唯一 `(permit_id, check_code)`。
规则：
- A/B 类 `risk_level=full`：检查项为 5 个阻断项 + 2 个审批项；C 类 `simplified`：只有 `loto` 一个阻断项。
- 允许提交安全确认/主管审批的工单状态只有 `accepted` 与 `returned`；其他状态（含 `in_progress`、`paused`、`pending_acceptance` 等）→ 409 `INVALID_TRANSITION`。
- 维修工提交安全确认（请求带 `expected_version`，并锁定工单行）：`checks` 必须**严格等于**该设备等级要求的检查项集合（A/B 类 5 个阻断项，C 类仅 `loto` 1 项），未知/重复/缺失检查项 → 400 `VALIDATION_ERROR`；该集合完整性按工单 `sla_class` 在 claim 前无锁预检，且仅在工单存在且当前维修工为受派人时执行（不存在/越界统一由锁内路径 404，不暴露存在性或等级，第四轮 P2-04），锁后权威复核（第三轮 P2-06）；与最新版本不一致 → 409 `PERMIT_VERSION_CONFLICT`；一致则创建新版本（`expected_version=0` 时为 `version=1`，检查项**按设备等级生成**，不复制；否则 `version=latest+1`，复制上一版本检查项），写入各阻断项提交结果（`satisfied`/`failed`）与证据，**审批项重置为 `pending` 并清空审批人/时间**；重新评估：任一阻断项未满足 → `HOLD`；否则存在审批项未批准 → `APPROVAL_REQUIRED`；否则 `RELEASE`。
- 主管审批（请求带 `expected_version`，可对多个审批项一次决策，并锁定工单行）：`decisions` 必须非空、仅针对最新版本待审批（`pending`）项，不得包含阻断项、未知或重复 `check_code`，否则 400 `VALIDATION_ERROR`；最新版本中已批准/已拒绝项的重复决策在 claim 前无锁预检返回 400，锁内仍权威复核（第三轮 P2-06）；C 类设备（`risk_level=simplified`，无审批项）调用审批 → 409 `INVALID_TRANSITION`；版本不一致或 `latest_version=0`（无许可记录）→ 409 `PERMIT_VERSION_CONFLICT`；一致则创建新版本：复制后把对应审批项改 `approved`（记录 `reviewed_by`、`reviewed_at`、`review_comment`）或 `rejected`（记录原因）；重新评估全部检查项：任一阻断项未满足 → `HOLD`；存在审批项为 `pending`/`rejected` → `APPROVAL_REQUIRED`；全部 `approved` → `RELEASE`。
- **开工与恢复的并发一致**：`/start`（已接单/返工）与 `/continue-repair`（暂停恢复）请求体必须带 `expected_permit_version`；服务端在同一事务内锁定 `work_order` 行、读取最新许可版本，版本不一致 → 409 `PERMIT_VERSION_CONFLICT`，结果不是 `RELEASE` → 409 `SAFETY_PERMIT_NOT_RELEASED`。安全确认/审批提交同样先锁 `work_order` 行，因此“许可变为 HOLD”与“开工/恢复”互斥串行，不会出现用旧放行版本开工。
- 验收不通过（`pending_acceptance → returned`）时，同事务生成新许可版本（version+1，检查项全部重置为 `pending`，`result=HOLD`），维修工必须重新提交安全确认后才能重新开工。
- 转单批准与验收不通过时生成新版本：`latest=0` 生成 `version=1`，否则 `version=latest+1`；检查项按当前设备等级生成（若已有版本可复制结构）后全部重置为 `pending`，`result=HOLD`。

### 2.4 备件

#### spare_part（备件）
`id`、`part_code`（唯一）、`name`、`specification`、`unit`、`warehouse`、`on_hand_quantity`、`reserved_quantity`、`available_quantity`（生成列 = `on_hand_quantity - reserved_quantity`）、`issued_quantity`、`returned_quantity`、`safety_stock`、`currency`、`unit_price`、`created_at`、`updated_at`。V3 起 `on_hand_quantity/reserved_quantity/available_quantity/issued_quantity/returned_quantity` 均为 `DECIMAL(20,2)`（累计上限 `999999999999999999.99`），单笔请求与流水/预占 `quantity` 仍为 `DECIMAL(12,2)`（单笔上限 `9999999999.99`）；行锁内校验目标累计值，超限返回 409 `STOCK_LIMIT_EXCEEDED`。
约束：`on_hand_quantity >= 0`、`reserved_quantity >= 0`、`available_quantity >= 0`、`issued_quantity >= 0`、`returned_quantity >= 0`、`returned_quantity <= issued_quantity`。价格/币种不做预占/流水快照，相关接口与报表读取本表当前 `unit_price`/`currency`（R-03）。
不变量（任何事务提交后必须成立）：
- `available_quantity = on_hand_quantity - reserved_quantity`
- `reserved_quantity = Σ(quantity - issued_quantity - released_quantity)`（对所有 `active` / `partially_issued` 预占；`released` 预占剩余预占为 0 不计）
- `on_hand_quantity` 只通过 `receive`（+）、`issue`（−）、`return`（+）变化；`issued_quantity = Σ(issue 流水)`；`returned_quantity = Σ(return 流水)`。

#### spare_part_reservation（预占）
`id`、`work_order_id`、`part_id`、`quantity`、`issued_quantity`、`released_quantity`、`returned_quantity`、`status`、`created_by`、`created_at`、`updated_at`。剩余预占 = `quantity - issued_quantity - released_quantity`。
- 预占仅允许工单状态 `accepted`/`in_progress`/`paused`/`returned`（其他状态 → 409 `INVALID_TRANSITION`）；预占失败（可用不足）不写记录（返回 409），工单由维修工/主管显式暂停（`waiting_parts`）前须安全许可已放行；补货后重新发起预占。转单批准后预占不随转单转移，遗留预占保留在原工单（仍绑定工单）；新负责维修工可见并可基于既有预占继续申请发料，主管可释放剩余。
- 所有库存写操作数量必须 > 0（≤0 返回 400），单笔 ≤ `9999999999.99`（超 `DECIMAL(12,2)` 范围 400 `VALIDATION_ERROR`）。
- 发料条件原子更新：`qty <= quantity - issued_quantity - released_quantity` 且 `qty <= on_hand_quantity`；发料后 `issued_quantity + released_quantity <= quantity`。
- 退库条件原子更新：预占状态 ∈ (`issued`, `partially_issued`, `released`) 且 `issued_quantity > 0` 且 `qty <= issued_quantity - returned_quantity`，同时备件 `returned_quantity + qty <= issued_quantity`；成功后若 `returned_quantity == issued_quantity` 置 `returned`，否则保持原状态。超额退库返回 409 `RETURN_EXCEEDED`。
- 释放条件原子更新：状态 ∈ (`active`, `partially_issued`)；释放量 = 剩余预占 `quantity - issued_quantity - released_quantity`；成功后 `released_quantity += 剩余`、`reserved_quantity -= 剩余`、状态 `released`；`issued_quantity > 0` 时仍可由备件员对已发料部分退库（`released → returned` 路径）。
- **快照并发校验（F-04，第三轮 P1-02、第四轮 P1-02）**：发料/退库/释放在静态请求校验完成后、进入可能阻塞的幂等 claim 之前固化首次无锁预占快照（`status`、`issued_quantity`、`returned_quantity`、`released_quantity`），该首次快照属于单次逻辑命令（请求内 `ReservationSnapshotHolder`）并在 1213/1205 整事务重试间复用而不重读；已完成成功键仍由 claim 优先重放（响应不受后续进度影响）；每轮重试仍重新获取 `work_order → spare_part → reservation` 锁并比对首次快照，变化则 409（发料 `RESERVATION_EXCEEDED`、退库 `RETURN_EXCEEDED`、释放 `INVALID_TRANSITION`）；同一预占并发部分发料只允许一次成功且仅生成一条 `issue` 流水；顺序两次部分发料均成功；无跨请求共享状态，owner token fencing 与整事务回滚保持。快照容器区分“尚未读取”“已读取但预占不存在”“已读取且存在”：claim 前 capture 对不存在预占只记录缺失状态而不提前 404，获得幂等执行权后才在业务事务中返回 404 `NOT_FOUND` 并清理幂等记录；已完成成功键的不同请求哈希仍优先返回 409 `IDEMPOTENCY_KEY_CONFLICT`，成功键同哈希精确重放（第五轮 P2-03）。
- **累计上限（F-06，第三轮 P3-02）**：入库/预占/发料/退库在持有备件行锁后计算目标累计值，任一项超过 `999999999999999999.99` 返回 409 `STOCK_LIMIT_EXCEEDED` 并整体回滚；预占先检查目标 `reserved_quantity` 累计上限，再检查可用库存（合法最大库存再 +0.01 返回 `STOCK_LIMIT_EXCEEDED`，普通不足仍 `INSUFFICIENT_STOCK`）；错误码总数 27。
- **审计字段（F-07）**：库存前后值固定 5 字段 `{on_hand_quantity, reserved_quantity, available_quantity, issued_quantity, returned_quantity}`；预占侧独立为 `reservation_issued_quantity`、`reservation_returned_quantity`、`reservation_released_quantity`、`reservation_status`（见 [冻结决策](contracts/phase1-decisions.md) §3.2）。
- 数据库 check 约束：`quantity > 0`、`issued_quantity + released_quantity <= quantity`、`returned_quantity <= issued_quantity`。

#### stock_movement（库存流水）
`id`、`part_id`、`work_order_id`、`reservation_id`、`type`（receive/issue/return）、`quantity`、`operator_id`、`note`、`created_at`。
- `receive`：`on_hand_quantity += quantity`；写审计；不自动恢复暂停工单。**期初库存也通过 `receive` 流水建立**（seed 脚本以备注“期初库存”调用正常入库），不引入 `opening_balance` 类型，因此 `on_hand = Σreceive - Σissue + Σreturn` 恒成立。
- `issue`：`on_hand -= qty`，`reserved -= qty`，`issued += qty`，预占 `issued_quantity += qty`（部分发料 `partially_issued`，全部发料 `issued`）。
- `return`：`on_hand += qty`，`returned += qty`，预占 `returned_quantity += qty`；预占全部已发料退回后状态 `returned`。

#### 待退库任务（return-tasks，派生查询，不建表）
- 取消工单不再自动生成 `return` 流水；已发未退部分继续保留在 `spare_part_reservation(issued_quantity, returned_quantity)` 与 `spare_part` 当前库存中。
- `GET /api/spare-parts/return-tasks` 实时查询：`work_order.status='cancelled'` 且 `spare_part_reservation.issued_quantity - returned_quantity > 0`，关联 `spare_part` 输出 `reservation_id/work_order_id/order_no/cancelled_at(work_order.updated_at)/part_id/part_code/part_name/unit/issued_quantity/returned_quantity/pending_return_quantity`，按 `work_order.updated_at desc, reservation_id asc` 分页。
- 不建独立任务表：任务与预占天然同源，备件员部分退库后剩余量自动减少，全部退回后预占变 `returned` 并自动离开列表，不存在任务状态与预占/流水双写漂移。
- 取消响应 `pending_returns` 与取消审计 `after.pending_returns` 记录同一组未退数量快照（`reservation_id/part_id/part_code/part_name/unit/quantity`），供请求当下展示；后续进度以实时列表与预占行为准。

#### 备件锁顺序与并发规则（与 [API 契约](api.md) §6 一致）
- **条件前缀加锁顺序（唯一）**：
  - 涉及设备/停机的路径（建单/告警处理、告警恢复、`/start`、`/continue-repair`、`/pause`、`/submit-acceptance`、`/acceptance` 的 passed 分支、`/cancel` 等**一切会写 `equipment.status` 或停机关联的迁移**；`/cancel` 无条件先锁设备）：`equipment → 活跃告警周期（告警路径存在时）→ work_order（多张按 id 升序）→ spare_part（按 id 升序）→ spare_part_reservation（按 id 升序）`；
  - 不涉及设备的库存路径（预占、发料、退库、释放、关单）：`work_order → spare_part（按 id 升序）→ spare_part_reservation（按 id 升序）`；
  - `receive` 只锁对应 `spare_part` 行；安全许可提交/审批及不写 `equipment`/`downtime` 的纯工单迁移只锁 `work_order` 行；
  - 需要锁预占但尚未知 `part_id` 时，先无锁读取候选预占的 `part_id` 集合，按上述顺序锁备件行后再锁预占行并复核状态；`/cancel` 选择开放预占的加锁 SQL 仅锁预占行（`... FOR UPDATE OF r`），不锁 `returned` 等不参与取消的预占所关联的 `spare_part`，且不得用预占快照覆盖备件锁标记。
- 所有写路径必须在同一事务内按此顺序加锁，防止死锁；所有操作时间 `now` 必须在取得行锁后再读取（F-03）；`/cancel` 在取得备件、预占、打开暂停与活跃停机全部锁后再统一取 `now`（第三轮 P2-01）；事件受理在设备行锁与开放工单行锁后再确定最终 `now` 并复核事件窗口（第四轮 P2-03）。
- 加锁后仍必须使用条件原子更新，作为第二道保护：
  - 入库：锁备件行并校验累计上限，`update spare_part set on_hand_quantity = on_hand_quantity + :qty, ... where id = :id`（行锁串行化，不同幂等键并发入库累加正确）。
  - 预占：锁工单 + 备件行后先检查目标 `reserved_quantity` 累计上限，再检查 `available_quantity >= :qty`，`update spare_part set reserved_quantity = reserved_quantity + :qty where id = :id and available_quantity >= :qty`（第三轮 P3-02）。
  - 发料：锁工单 + 备件 + 预占行后复核锁前快照未变化、检查累计上限；`update spare_part_reservation set issued_quantity = issued_quantity + :qty ... where id = :id and status in ('active','partially_issued') and quantity - issued_quantity - released_quantity >= :qty` 且备件 `where id = :id and on_hand_quantity >= :qty`。
  - 退库：同锁顺序并复核快照，按上节条件更新预占与备件 `returned_quantity = returned_quantity + :qty where id = :id and returned_quantity + :qty <= issued_quantity`。
  - 释放/取消释放：按条件前缀顺序（`/cancel` 先锁 `equipment`，其后 `work_order → spare_part → spare_part_reservation`），条件 `status in ('active','partially_issued')` 且剩余值一致；发料/退库/释放锁后快照变化直接 409；并发发料/释放只有一个成功，另一个 409。
  - 关单：锁工单行后仅查询是否存在 `active`/`partially_issued` 预占（仍有未发剩余预占）→ 409 `ACTIVE_RESERVATION_ON_CLOSE`；`issued`/`released` 状态中已发未退部分**视为已消耗**，关单不强制退库、也不自动退库（仍允许自愿发起退库）；预占创建/发料/释放/退库都先锁工单行，因此与关单串行。报表/界面注明“关单不自动退库，已发料视为已消耗”。
  - 告警受理/恢复：先锁 `equipment`，再锁活跃告警周期（`alarm_episode ... for update`，存在时），告警受理随后锁同设备同故障开放工单；恢复只更新周期与写 recovery 事件，不锁/不改工单或设备状态。
- 恢复暂停工单：状态 `paused`、原因 `waiting_parts`、最新安全许可 `RELEASE`（并带 `expected_permit_version` 校验）、且满足本工单打开的 `work_order_pause_part` 全部数量（按该工单该备件 `issue` 流水 `id > issue_baseline_movement_id` 累加）；无明细历史暂停回退为“当前最大 `issue` 流水 ID 严格大于 `issue_baseline_movement_id`”；否则 409 `CONTINUE_CONDITION_NOT_MET`。
- **取消工单的库存闭包（同一事务，覆盖全部预占状态）**：按条件前缀锁顺序加锁后，对该工单**所有**预占行（状态 ∈ `active`/`partially_issued`/`issued`/`released`）执行：
  ① 若仍有剩余预占（`quantity - issued_quantity - released_quantity > 0`）：释放剩余（`part.reserved -= 剩余`、`released_quantity += 剩余`、状态 `released`），取消响应 `released_reservation_ids` 列出这些预占 id；
  ② 已发料未退数量 `issued_quantity - returned_quantity > 0`：**不再自动生成 `return` 流水、不更新库存/预占已退数量**，而是作为 `pending_returns` 反映在取消响应与审计 after 中，并由 `GET /api/spare-parts/return-tasks` 实时列出等待备件员按实物退库；
  ③ 最终状态：`issued_quantity = 0` 的预占为 `released`；有已发料的保持原状态（`issued`/`released`/释放后的 `partially_issued`）直到备件员退库核销，退完后为 `returned`。取消后该工单不存在 `active`/`partially_issued` 预占，但可存在已发未退待退库记录；不写 `spare_part.returned` 流水与审计。

### 2.5 停机

#### downtime（停机）
`id`、`equipment_id`、`started_at`、`ended_at`、`reason`、`source`（`alarm`/`manual_report`；二期 `manual`）、`status`、`created_at`，以及生成列 `active_equipment_id`（`case when status = 'active' then equipment_id else null end`）+ 唯一索引。
- 同一设备同时最多一条 `active` 停机由数据库唯一索引 + 设备行锁保证。
- **有效开始时间（R-01）**：新建停机或回拨时，`started_at = min(occurred_at, 锁后操作时间 now)`；不得写入未来时间，仍保留 `[now-24h, now+5min]` 事件窗口校验与最大 24h 回拨限制（事件窗口在取得设备行锁以及并入已有开放工单时的工单行锁后用最终操作时间复核，第三轮 P2-03、第四轮 P2-03）。V6 迁移校正存量 `started_at > created_at` 为 `started_at = created_at`，并将已结束异常区间校正为 `ended_at = greatest(ended_at, started_at)`，保留来源事件 `occurred_at`（第三轮 P2-04）。
- **停机结束条件（冻结）**：停机活跃工单 = 关联工单中状态不在 `pending_close`、`completed`、`cancelled` 的工单。当活跃工单集合为空时，停机结束，`ended_at` = 最后一个活跃工单进入 `pending_close` 的时间或取消时间；随后设备按 R-02 重算（无活跃停机 → `running`，`retired` 不变）。即操作工验收通过（进入 `pending_close`）即结束停机，不等主管关单；多工单时最后一个活跃工单离开活跃集合才结束。
- 并发/关联流程：建单/告警处理先 `select ... from equipment where id = ? for update` 锁设备行，再查活跃停机：无活跃停机且本次来源标记停机（`is_downtime=true` 或告警标记停机类）→ 新建 `downtime`（`started_at = min(occurred_at, now)`，`primary` = 本工单，若工单已 `in_progress` 设备重算为 `maintenance`）；已有活跃停机 → 无论新工单自身 `is_downtime` 是否勾选，一律关联为 `linked`；**回拨规则（v13 冻结，R-01 校正）**：仅当 `occurred_at` 不早于 `now-24h` 且早于当前 `started_at` 时把 `started_at` 回拨为 `min(occurred_at, now)`（最大回拨 24h）；早于 `now-24h` 的事件已被事件时间窗口拒绝（400 `EVENT_TIME_OUT_OF_RANGE`），不会进入此流程。取消：先从工单无锁读取 `equipment_id`，**无条件** `select ... from equipment where id = ? for update` 锁设备行，再按条件前缀锁 `work_order → spare_part → spare_part_reservation`（候选预占仅锁预占行 `FOR UPDATE OF r`），锁后复核工单状态与 `downtime_work_order` 关联（不因当前是否有关联停机而跳过设备锁），并只按当前活跃停机关联的 `in_progress` 工单重算设备状态。

#### downtime_work_order（停机-工单关联）
`id`、`downtime_id`、`work_order_id`、`relation_type`（primary/linked）、`created_at`。唯一 `(downtime_id, work_order_id)`；同一 `downtime_id` 最多一条 `primary`（生成列 `active_primary_downtime_id = case when relation_type='primary' then downtime_id else null end` + 唯一索引）。
- 创建停机的那张工单为 `primary`；之后关联到同一停机的不同故障工单为 `linked`；并发时以先拿到设备行锁并创建停机的工单为 `primary`。
- 验收通过（`pending_close`）只结束停机并释放 `active_dedup_key`，不改 `primary`/`linked` 关系；`primary` 仅在原 `primary` 工单被取消时提升/改派（R-03 冻结）。
- 若 `primary` 工单被取消：在设备行锁内，先把已取消的原 `primary` 行改为 `linked`（释放 `active_primary_downtime_id` 唯一槽位），再把最早创建（`work_order.created_at`, `id`）的仍活跃 `linked` 工单提升为 `primary`；若没有活跃工单，停机在该事件时间结束（`ended_at` = 取消时间），原 `primary` 行保持 `primary`。
- `ended` 停机为终态，任何取消不得修改已结束停机的关联或复活停机；任一开放工单（`pending_dispatch`…`returned`）若有关联停机，其停机必为 `active`。
- 结束：关联到该停机的活跃工单（状态不在 `pending_close`/`completed`/`cancelled`）为空时停机结束（见上）；统计按 `downtime` 记录算一次。

### 2.6 通知 / 幂等 / 审计

#### notification（通知及升级记录）
`id`、`recipient_id`、`recipient_role`、`type`、`title`、`body`、`object_type`、`object_id`、`channel`（一期固定 `in_app`）、`dedup_key`（唯一，可空；定时类通知必填）、`read_at`、`created_at`。
- 定时任务通知（80% 提醒、超时）用 `dedup_key` 唯一约束保证只发一次：`sla:{work_order_id}:{response|resolve}:80`、`sla:{work_order_id}:{response|resolve}:overdue`。
- 超时升级记录 = `notification(type=sla_overdue)` + `audit_log(action='sla.escalated')`，不单独建表。
- 通知对象与触发点见 [SLA、通知与报表口径](operations-rules.md)。

#### idempotency_record（幂等记录）
`id`、`actor_id`、`endpoint`（`METHOD 路由模板`，用于作用域唯一键）、`idempotency_key`、`request_hash`（JSON 请求：`sha256(method + 实际请求路径（含具体资源 id、不含 query 串） + 规范化 query + 规范化 JSON body)`；multipart 请求：`sha256(method + 实际请求路径（含具体资源 id、不含 query 串） + owner_type + owner_id + file_sha256 + mime_type + size_bytes)`，按字段顺序用 `\n` 连接、不包含原始文件名；输出 64 位小写十六进制 `[0-9a-f]{64}`）、`state`（processing/completed）、`owner_token`（每次请求生成的随机 128 位令牌）、`lease_expires_at`（processing 租约到期时间，默认创建后 5 分钟；必须大于 `/advice` 最坏预算，Java 外层超时 120s）、`response_status`、`response_body`（json）、`resource_id`、`created_at`、`completed_at`、`expires_at`。唯一 `(actor_id, endpoint, idempotency_key)`；`endpoint`、`idempotency_key`、`owner_token` 自 `V2__idempotency_ascii_binary.sql` 起使用 `ascii` 字符集 + `ascii_bin` 排序规则（大小写敏感比较，长度与唯一索引不变）；保留 24 小时。所有哈希统一 64 位小写十六进制、UTF-8 无 BOM，输入字节与规范化见 §3 与 [API 契约](api.md) §3。
- 失败清理：请求以 4xx/5xx 结束时，仅当 `state='processing' and owner_token=:my_token` 时 `delete from idempotency_record where ... and state='processing' and owner_token=:my_token`；影响 0 行则不删除并返回 409 `IDEMPOTENCY_OWNER_LOST`，被接管后的旧请求不得删除新所有者的记录，允许同 key 重试。占位 SQL 与失败清理 SQL 对 MySQL 1213/1205 锁错误各有界重试最多 2 次（共 3 次尝试）；占位耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS`；清理 SQL 重试耗尽保留 `processing` 记录与当前 `owner_token`（供租约接管/过期清理），返回原业务错误/响应并记录诊断日志（不掩盖原错误）。
- 处理中同 key 并发请求（未过租约）返回 409 `IDEMPOTENCY_IN_PROGRESS`。
- 租约到期后允许接管：条件更新 `update idempotency_record set owner_token = :new, lease_expires_at = now() + 5min where actor_id=? and endpoint=? and idempotency_key=? and state='processing' and lease_expires_at < now()`；**Fencing**：业务事务提交时必须在同一事务内执行 `update idempotency_record set state='completed', response_status=?, response_body=?, completed_at=now() where actor_id=? and endpoint=? and idempotency_key=? and state='processing' and owner_token=:my_token`，影响行数 != 1 → 整个业务事务回滚（旧请求即使晚到也无法落业务副作用）；被接管后的旧请求返回 409 `IDEMPOTENCY_OWNER_LOST`。客户端超时重试应使用相同 key；若拿到 `IDEMPOTENCY_IN_PROGRESS` 可稍后重试。
- 相同 key + 相同 `request_hash`：回放第一次响应（状态码/body 相同，响应头 `Idempotent-Replay: true`）。
- 相同 key + 不同 `request_hash`：409 `IDEMPOTENCY_KEY_CONFLICT`。
- 外部调用（如 AI 建议）不持有数据库事务：先以 processing 记录占位，调用返回后再开启业务事务写 `agent_run`/复核/通知/审计并用上面的 owning-token 完成幂等记录（校验失败回滚）。

#### audit_log（审计）
`id`、`actor_id`、`actor_role`、`action`、`object_type`、`object_id`、`before`（json）、`after`（json）、`trace_id`、`ip`、`created_at`。
- **脱敏（v13）**：审计与日志均不得记录 `password_hash`、JWT/幂等 owner_token/`X-Internal-Token` 等 token、`JWT_SECRET`/`AGENT_INTERNAL_TOKEN`/`ALARM_API_KEY` 等密钥、完整附件内容；附件仅记 `attachment_id`/`sha256`/`size_bytes`/`mime_type`；自由文本按需截断且不记完整 prompt。

### 2.7 AI / Agent（`agent_run`/`agent_review` 存 MySQL；`rag_*` 存 SQLite）

> 数据库归属：`agent_run`、`agent_review` 与工单/用户/通知/审计同在 MySQL（同库事务，不跨库）；`rag_document`、`rag_chunk`、`rag_chunk_fts`、`rag_index_meta` 只在 Python 侧 SQLite 索引文件中，由建库脚本生成，Java 不读写 SQLite。

#### agent_run（AI 输出与请求锁，MySQL）
`id`、`work_order_id`、`requested_by`、`status`（succeeded/degraded/failed）、`evidence_label`、`output`（json：`causes`（`[{text, citation_ids[]}]`）/`steps`（`[{text, citation_ids[]}]`）/`part_suggestions`（`[{part_code, quantity, note?, citation_ids[]}]`）/`evidence_conflict`（boolean，模型判定所引依据相互矛盾时为 true））、`citations`（json：每条含 `citation_id` + `doc_id/title/page/section/chunk_id/text_hash/file_hash/license_status/license_tag/excerpt/excerpt_hash`）、`local_excerpts`（json：本地检索展示的手册片段，可含 local_only，不发给模型；API 响应字段同名 `local_excerpts`）、`sent_chunk_ids`（json：实际发给模型的 chunk_id，只可能来自 confirmed+external_ok）、`sent_chunks`（json：Python 返回的发送片段元数据 `{chunk_id, doc_id, title, page, section, license_status, license_tag, file_hash, text_hash}`，供 Java 与 allowlist 核对）、`input_redacted`（tinyint）、`redacted_fields`（json：被剔除的自由文本字段名）、`redaction_methods`（json：命中的检测方法列表，如 `substring12`/`shingle8_015`/`title_fingerprint`）、`license_validation`（`passed`/`failed`，Java 二次校验结果）、`model_name`、`model_version`、`temperature`（0）、`index_version`（= Python 索引的 `index_version`；**不使用 `corpus_version` 存哈希**）、`prompt_hash`/`response_hash`（输入字节与格式见 §3：`prompt_hash = sha256(prompt 规范化消息 JSON 的 UTF-8)`，`response_hash = sha256(模型原始响应体 UTF-8)`，均 64 位小写十六进制）、`duration_ms`、`error_code`、`sufficiency_judge`（json null，V11 裁判诊断白名单，仅审计视图返回）、`created_at`。
- **模型结构化输出 schema（冻结，v14）**：`citations[]` 每项带 `citation_id`；`causes` ≤5 条、每条 `{text, citation_ids[]}`（`text` ≤200 字，至少 1 个有效 `citation_id` 且必须指向本次 `citations` 中经 allowlist 校验通过的项）；`steps` ≤10 条、每条 `{text, citation_ids[]}`（`text` ≤300 字，至少 1 个有效 `citation_id`）；`part_suggestions` ≤5 项、每项 `{part_code, quantity, note?, citation_ids[]}`，`part_code` 必须存在于请求 parts 清单、数量为正数、至少 1 个有效 `citation_id`，否则丢弃该项并写审计；`causes`/`steps` 缺引用、悬空 `citation_id`（不指向本次有效 citations）或格式不符，以及超限/类型错误/缺字段 → `MODEL_UNPARSEABLE`，按 `tool_failure` 映射；不在当前目录的 `part_suggestions` 项丢弃并写审计。**危险操作指令审核（v14）**：Java 在结构化输出校验阶段对 `causes[].text`、`steps[].text`、`part_suggestions[].note` 做内置危险操作词表匹配（至少覆盖：短接/旁路联锁、屏蔽/解除保护、带电拆装、强制启停、绕过安全许可等；词表可配置）；任一命中 → 丢弃全部 AI 建议（保留本地 `local_excerpts`），`error_code=MODEL_OUTPUT_UNSAFE`，本地有结果 `status=degraded` / 无结果 `status=failed`，`evidence_label=manual_review_required`，建复核 `tool_failure`，并写审计。
- **服务认证**：Java 调用 Python `/advise` 须带请求头 `X-Internal-Token`（= 环境变量 `AGENT_INTERNAL_TOKEN`，≥32 字节，不入库）；Python 常数时间比较，缺失/错误 401；`/health` 保持内网无鉴权；Java 调用失败（含 401/不可达/超时/坏 JSON）按 `tool_failure` 映射。
- 不存完整 prompt 原文（避免日志留存手册片段/个人信息），只存哈希、发送的 chunk 元数据列表和输出。
- **摘录完整性**：规范化规则 = Unicode NFKC、首尾去空白、连续空白（含换行/制表）折叠为单个空格；`excerpt_hash = sha256(规范化 excerpt 的 UTF-8 字节)`，64 位小写十六进制。Python 生成引用时只从对应 allowlisted chunk 原文切出摘录并校验规范化摘录是该 chunk 规范化文本的子串，同时计算 `excerpt_hash`；Java 重算规范化 excerpt 的 sha256 并与 `excerpt_hash` 比较，不一致 → fail closed（视为许可/输出校验失败）。规范化摘录不是 chunk 原文子串或缺少 `excerpt_hash` → 同 fail closed。
- **Python 模型调用前强制 allowlist 门禁（前置门禁，必须）**：Python 与 Java 读取同一份只读 allowlist（路径由 `RAG_ALLOWLIST_FILE` 提供/共享卷），每次请求加载同一 allowlist 快照，在**调用外部模型之前**逐条校验将进入 prompt 的每个 chunk：存在 allowlist、`index_version` 与 allowlist 一致、`file_hash`/`text_hash` 匹配；同时校验 allowlist 版本等于本地索引 `rag_index_meta.index_version`。allowlist 缺失/不可读、版本不一致或任一 chunk 不在 allowlist/哈希不符 → **不得调用模型**，直接返回 `status=failed`、`error_code=LICENSE_ALLOWLIST_GATE_FAILED`、`evidence_label=manual_review_required`、`citations=[]`；Java 记 `license_validation=failed`、建 `agent_review(reason=license_violation)` 并通知主管。若本该进入模型路的候选 chunk 为空（无可用外部片段），也不调用模型，按 `degraded`（本地有摘录）/`failed`（无）处理。
- **Java 二次许可校验（响应后 fail closed，保留）**：Java 启动时加载 allowlist，并在文件变更时**整份重新加载**（不在请求中半读），单请求使用同一不可变快照；收到 `/advise` 响应后逐条校验：`index_version == allowlist.index_version`、`sent_chunks` 与 `sent_chunk_ids` 一致且每个 chunk 都在 allowlist、`text_hash`/`file_hash` 匹配、每条 `citations` 都带完整元数据（含 `title/page/section`）且命中 allowlist、`citations[].chunk_id ∈ sent_chunks`（否则视为夹带未发送内容，fail closed；含 `title/page/section` 在内的元数据不仅展示，均参与 allowlist 匹配校验）、`excerpt_hash` 与规范化 excerpt 一致且规范化 excerpt 是 allowlist 对应 chunk `normalized_text` 的子串；`local_excerpts` 中 `license_tag=local_only` 或 `license_status<>'confirmed'` 的 chunk 不得出现在 `sent_chunk_ids`/`sent_chunks`（confirmed+external_ok 的 chunk 允许同时出现在本地展示与发送列表）。任何缺失、版本不符或不在 allowlist → 丢弃 AI 输出，置 `status=failed`、`license_validation=failed`、`error_code=LICENSE_VALIDATION_FAILED`、清空 `citations`、建 `agent_review(reason=license_violation)` 并发 `ai_review_required` 通知主管。allowlist 缺失/不可读同样 fail closed（全部响应失败）。
- Java 写入规则：调用 Python `/advise` 返回并通过上述校验后，在一个 MySQL 事务里写 `agent_run` +（需要时）`agent_review` + `notification` + `audit_log`；失败不改变工单状态/库存。若该事务失败，按幂等记录租约规则重试，不会产生业务副作用（AI 建议本身只读）。

#### agent_review（主管复核队列，MySQL）
`id`、`work_order_id`、`agent_run_id`（首次触发的运行）、`latest_agent_run_id`（当前复核所依据的最新运行，初始= `agent_run_id`）、`reason`（枚举与应用校验：`low_evidence`/`no_evidence`/`evidence_conflict`/`tool_failure`/`input_redaction`/`license_violation`）、`status`（`pending`/`approved`/`rejected`/`needs_more_evidence`）、`version`（int，初始 1，每次状态变化 +1，用于并发校验）、`reviewed_by`、`reviewed_at`、`comment`、`created_at`、`updated_at`。
- 状态机：`pending → approved`（终态）；`pending → rejected`（终态）；`pending → needs_more_evidence`（待补证据）；`needs_more_evidence → pending`（维修工补证据后调用 `POST /api/agent-reviews/{id}/reopen`，`version+1`，通知主管 `ai_review_required`）；其余迁移 409 `INVALID_TRANSITION`；`approved`/`rejected` 为终态不可再操作。
- **补证据重开（v13 冻结）**：`reopen` body 为 `{expected_version, new_agent_run_id, note?}`；`new_agent_run_id` 必填且须属于同一工单、创建时间晚于当前 `latest_agent_run_id` 对应运行、且不等于当前 latest（否则 400 `VALIDATION_ERROR`）；成功后 `latest_agent_run_id = new_agent_run_id`、`version+1`、`agent_review_history.agent_run_id` 记录本次 `new_agent_run_id`。复核队列展示 `latest_agent_run_id` 对应运行结果。补证据流程：维修工修改维修记录/发起新 query → 新 `/advice` 生成新 `agent_run` → `reopen` 绑定新 run。
- 并发：主管复核 `POST /api/agent-reviews/{id}/review` 与维修工重开 `POST /api/agent-reviews/{id}/reopen` 都必须带 `expected_version`，条件更新 `where id=? and version=? and status=预期状态`；影响行数 0 → 409 `REVIEW_VERSION_CONFLICT`（并发第二人）或 `INVALID_TRANSITION`（状态不允许）。两个不同幂等 key 的主管并发复核同一版本只有一个成功（C-20）。

#### agent_review_history（复核历史，MySQL）
`id`、`review_id`、`from_status`、`to_status`、`actor_id`、`actor_role`、`agent_run_id`（本次动作依据/绑定的运行）、`comment`、`created_at`。每次 `review` 或 `reopen` 在同一事务追加一行；用于完整审计/回看，不修改历史行。

#### rag_document / rag_chunk / rag_index_meta / allowlist（RAG，SQLite 文件 + 只读 allowlist，仅 Python 建库生成）
- `rag_document`：`doc_id`（主键）、`title`、`doc_type`、`equipment_type`（规范值 `air_compressor`）、`version`、`source_url`、`license_tag`（external_ok/local_only）、`license_status`（confirmed/review_required/local_only）、`acquired_at`、`file_hash`（sha256 小写 64 位）、`confirmed_by`、`confirmed_at`。check 约束：`not (license_tag = 'external_ok' and license_status <> 'confirmed')`。
- `rag_chunk`：`chunk_id`（主键）、`doc_id`、`page`、`section`、`ordinal`、`text`、`text_hash`（sha256 小写 64 位）。FTS5 虚表 `rag_chunk_fts` 存 `text`，与 `rag_chunk` 通过 `chunk_id` 关联。
- `rag_index_meta`：`index_version`（主键，= 按 `doc_id` 升序取 `doc_id/version/file_hash/license_status/license_tag` 与按 `chunk_id` 升序取 `chunk_id/doc_id/text_hash/page/section/title` 规范化拼接后的 sha256，64 位小写十六进制；**任何文档许可状态/标签/版本/哈希或 chunk 文本/页码/章节/标题变化必导致版本变化**；API/allowlist/agent_run 版本校验统一用该字段）、`corpus_version`（仅作人工可读标签，如 `2026-12-v1`，**不用于版本校验**）、`built_at`、`doc_count`、`chunk_count`。
- **allowlist 文件**（如 `rag_allowlist.json`，由建库脚本采用临时文件 + fsync + 原子 rename 发布，保留上一版本文件，只读挂载给 Python 与 Java）：`{index_version, chunks:[{chunk_id, doc_id, title, page, section, file_hash, text_hash, normalized_text}]}`，只包含 `license_status='confirmed' and license_tag='external_ok'` 的 chunk；`normalized_text` 是该 chunk 按摘录规范化规则处理后的原文（external_ok 内容本就允许外发，放进 allowlist 不增加暴露），不包含 local_only 任何信息。Java 启动加载并在文件变更时整份重新加载、单请求使用同一快照，用其做响应二次校验（含 `title/page/section` 匹配、摘录子串复验与 `citations ⊆ sent_chunks`，见 agent_run）。
- 检索：`select ... from rag_chunk join rag_document on ... where rag_document.equipment_type = 'air_compressor'`（先 FTS5 查 chunk 再 JOIN 过滤）。
- 本地展示路：所有许可状态中可本地检索的文档（含 local_only）；模型路：仅 `license_status='confirmed' and license_tag='external_ok'`。两路分开返回，模型请求体只能出现第二路的 chunk。
- **输入防泄漏（Python 侧，分层保守策略；第十轮降级为可选增强，不计入一期验收门槛，见 [设计基线](design.md) §11）**：对 Java 传入的自由文本字段（`work_order.description`、`query`、原始故障文本 `raw_fault_text`、历史维修记录摘要）构造 prompt 前逐一打**来源标签** `source`（`user_input` / `alarm_feed` / `history`）并视为不可信，规范化（去空白、转小写/全半角统一、标点折叠）后做多层检测，**任一命中即剔除整个字段**（不做局部脱敏）：
  1. 与任一 `local_only` chunk 的最长公共子串 ≥ 12 个字符；
  2. 8 字符 shingle 重叠率 ≥ 0.15（字段 shingle 命中 `local_only` shingle 集合的比例）；
  3. 字段包含某 `local_only` 文档标题（规范化后 ≥ 8 字）或标题指纹。
  命中则剔除该字段、回传 `input_redacted=true`、`redacted_fields`、`redaction_methods`（命中的方法列表），不发送该字段。所有发送自由文本字段长度上限：`description`/`query`/`raw_fault_text` ≤ 500 字符，历史摘要每条 ≤ 200 字符、最多 5 条。若剔除后无可发送症状文本，不调用模型，按 `degraded`（本地检索有结果）或 `failed`（无结果）处理，`evidence_label=manual_review_required`。该启发式是纵深防御之一，不宣称能绝对识别一切改写/拼接内容；更强的强制闭环是：检索片段中的 `local_only` 永不进入模型检索路、Java allowlist 二次校验响应、全剔除不调用模型、任何剔除或校验失败转人工复核。未实现该可选增强时 `input_redacted` 恒为 false、不产生 `input_redaction` 复核；**用户粘贴进自由文本的内容在一期不启用该增强时不保证拦截**，前端固定提示“请勿粘贴版权手册/敏感内容”，该风险在 [角色权限矩阵](permissions.md) §3 列为接受风险。

#### knowledge_article（二期预留）
一期不使用；关单后自动生成知识草稿放二期。字段沿用早期草案，一期暂不建表。

## 3. 命名与约束约定

- **哈希与规范化（v13 冻结，与 [API 契约](api.md) §3 一致）**：所有哈希统一为 64 位**小写**十六进制 `[0-9a-f]{64}`，输入按 UTF-8 无 BOM 编码；规范化 JSON 数字只用十进制精确表示（禁止指数、禁止超出列精度、`-0`→`0`、小数去尾随零且整数值写整数形式）；数组保序、`null` 保留；时间入参带偏移 ISO-8601，服务端转 UTC。各哈希输入字节：`payload_hash = sha256(规范化 JSON(equipment_event.payload))`；`request_hash` 见 `idempotency_record`（按 `\n` 连接的规范串）；`text_hash = sha256(切片文本规范化后 UTF-8)`；`file_hash = sha256(原始文件字节流)`；`excerpt_hash = sha256(规范化 excerpt 的 UTF-8)`；`prompt_hash = sha256(prompt 规范化消息 JSON 的 UTF-8)`；`response_hash = sha256(模型原始响应体 UTF-8)`。编码前须发布 canonicalization 规范与 ≥20 组跨语言 golden vectors（[设计基线](design.md) §9 放行门）。
- **JSON 数值约定**：所有 decimal（数量/金额/工时）在 JSON 中用十进制字符串表示（拒绝科学计数法）；`id` 一期保证 < 2^53，可用 JSON number。
- 工单号：`WO-yyyyMMdd-序号`（序号至少 4 位零填充）；建单事务内由 `work_order_no_seq(biz_date CHAR(8) PK, last_seq INT)` 行锁自增生成，`biz_date` 按 Asia/Shanghai 日界线，取消/回滚消耗的序号**不补号**。设备编号：`CP-车间-序号`。
- MySQL 开放工单唯一：`active_dedup_key` 生成列 + 唯一索引；创建工单事务中插入，重复键则查询已有开放工单并返回；并发创建按 [测试设计](testing.md) C-04/C-06。
- 已完成/已取消不可物理删除；已完成修正用 `work_order_correction`。
- 库存更新必须原子条件更新；所有状态变化写 `work_order_status_history`（当前行 `left_at=null`，迁移时同事务写旧行 `left_at`）与 `audit_log`（脱敏规则见 2.6）。
- **全局加锁顺序（条件前缀，所有路径唯一）**：凡会写 `equipment.status` 或停机关联的路径（建单/告警处理、告警恢复、`/start`、`/continue-repair`、`/pause`、`/submit-acceptance`、`/acceptance` 的 passed 分支、`/cancel`）`equipment → 活跃告警周期（告警路径存在时）→ work_order（多张 id 升序）→ spare_part（id 升序）→ spare_part_reservation（id 升序）`，其中 `/cancel` 无条件先锁设备（先无锁读工单取 `equipment_id`，锁设备后再锁工单并复核状态与停机关联），选择开放预占的 SQL 仅锁预占行 `FOR UPDATE OF r`；不涉及设备的库存路径 `work_order → spare_part（id 升序）→ spare_part_reservation（id 升序）`；`receive` 只锁 `spare_part`；安全许可提交/审批及不写 `equipment`/`downtime` 的纯工单迁移只锁 `work_order`。同一事务按此顺序，防止竞态和死锁；所有 `now` 在取得相关行锁后读取。
- MySQL 唯一约束汇总：`work_order.active_dedup_key`（开放工单唯一）、`work_order_source_event(source_type, source_event_id)`、`equipment_event(source_type, source_event_id)`、`alarm_episode.active_key`（同设备同故障最多一个 active 周期）、`work_order_pause_part(pause_id, part_id)`、`safety_permit(work_order_id, version)`、`repair_record(repair_cycle_id)`、`acceptance_record(repair_cycle_id)`、`work_order_transfer.active_pending_work_order_id`（每工单最多一条 pending 转单）、`qr_token.active_equipment_id`（每设备最多一个 active token）、`downtime.active_equipment_id`（每设备最多一条活跃停机）、`downtime_work_order(downtime_id, work_order_id)`、`downtime_work_order.active_primary_downtime_id`（每停机最多一条 primary）、`idempotency_record(actor_id, endpoint, idempotency_key)`、`notification.dedup_key`、`spare_part.part_code`、`user.username`、`workshop.code`、`equipment_type.code`（固定规范值 `air_compressor`）、`fault_type.code`（`work_order.fault_type_code` FK 引用）、`work_order_no_seq.biz_date`、`work_order.order_no`。
- **幂等**：除 `POST /api/auth/login`、`POST /api/integrations/alarms` 与 `POST /api/integrations/alarms/recovery`（以 `(source_type, source_event_id)` 天然幂等）、通知标记已读（天然幂等）外，**所有业务写接口**（POST/PUT/PATCH/DELETE）一律要求 `Idempotency-Key` 请求头，缺头返回 400 `IDEMPOTENCY_KEY_REQUIRED`。清单见 [API 契约](api.md) 第 3 节。
- 安全许可的提交/审批除幂等外还必须带 `expected_version` 做版本校验，不一致返回 409 `PERMIT_VERSION_CONFLICT`；`/start`、`/continue-repair` 必须带 `expected_permit_version`。
