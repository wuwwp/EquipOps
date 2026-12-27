# EquipOps 领域枚举值（v14 / 现行）

<!-- doc-meta
summary: 领域枚举值清单与状态取值说明。
tags: domain, enums, reference
-->

> 从 [domain-model.md](domain-model.md) §1 拆出；表结构与字段见 [domain-model.md](domain-model.md)，版本与迁移基线见该文开头。

## 1. 枚举值

### 工单状态 work_order.status
| 值 | 中文 | 说明 |
|---|---|---|
| `pending_dispatch` | 待派单 | 工单刚创建 |
| `assigned` | 已派单 | 主管已派给维修工 |
| `accepted` | 已接单 | 维修工已接单；安全许可在此阶段提交确认/审批（`returned`、`paused`、`in_progress` 也允许重新确认/审批） |
| `in_progress` | 维修中 | 安全许可放行且开始维修；该周期进入时创建周期记录 |
| `paused` | 暂停 | 一期仅 `waiting_parts`（等备件）；可从已接单或维修中进入 |
| `pending_acceptance` | 待验收 | 维修工提交验收；维修周期在此结束 |
| `returned` | 退回返工 | 验收不通过；安全许可重置 |
| `pending_close` | 待关单 | 操作工验收通过，等主管关单；进入即释放 `active_dedup_key`（**不属于开放工单**，后续同设备同故障报修/告警新建工单），也**不属于停机活跃工单** |
| `completed` | 已完成 | 主管关单；当前不可修改（已完成工单更正 `work_order_correction` 为后续未实现设计） |
| `cancelled` | 已取消 | 仅待派单、已派单、已接单，或暂停且尚未开始任何维修周期；**只由主管 `/cancel` 产生** |

开放工单集合（去重规则用）：`pending_dispatch, assigned, accepted, in_progress, paused, pending_acceptance, returned`；`pending_close, completed, cancelled` 不算开放。
`assigned` 也可由“转单批准”从 `accepted` 退回产生（转单为后续未实现设计；当前无转单接口，仅保留状态转换语义）。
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
一期转换规则（事件驱动，见 [domain-model.md](domain-model.md) §2.1；第二轮审计 R-02 冻结）：
- 设备状态只按“当前活跃停机关联的 `in_progress` 工单”经 `EquipmentStatusRules` 重算：有活跃停机且存在关联 `in_progress` → `maintenance`；有活跃停机但无关联 `in_progress` → `down`；无活跃停机 → `running`。
- 创建停机关联的工单若已处于 `in_progress`，关联后立即重算为 `maintenance`（不无条件写 `down`）；工单离开 `in_progress` 时仅当其关联当前活跃停机才重算；未关联停机的 `in_progress` 工单开工/暂停/提交验收/取消不改变 `equipment.status`。
- 停机结束时设备重算为 `running`（无活跃停机）；`retired` 为终态，永不被任何停机/工单联动覆盖。

### 安全许可结果 `safety_permit.result`
`HOLD`（阻断）、`APPROVAL_REQUIRED`（待审批）、`RELEASE`（放行）。精简有效期：仅 `RELEASE` 版本写入 `valid_from=放行时刻`、`valid_until=当前上海班次结束`，开工/恢复闸门按半开区间 `[valid_from, valid_until)` 判定；`HOLD`/`APPROVAL_REQUIRED` 为双空；V13 前旧双空票保留但不可开工/恢复。

### 安全许可检查项 `safety_permit_check.check_code`
完整检查（A/B 类）：
- 阻断项 `blocking`：`loto`（上锁挂牌）、`energy_isolation`（能源隔离验证）、`technician_qualified`（维修工资质）、`work_instruction_approved`（批准版作业指导书）、`key_equipment_permit`（关键设备安全作业许可）；
- 审批项 `approval`：`shutdown_window`（停机窗口）、`emergency_work_escalation`（紧急作业升级）。

简化检查（C 类）：只有 `loto`（阻断项）。

检查项状态 `safety_permit_check.status`：`pending`（未提交/待审批）、`satisfied`（阻断项已满足）、`failed`（阻断项不满足）、`approved`（审批项已批准）、`rejected`（审批项已拒绝）。

### 安全许可风险等级 `safety_permit.risk_level`
`simplified`（C 类简化检查）、`full`（A/B 类完整检查）。

### 转单状态 `work_order_transfer.status`（后续未实现）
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

### 备件预占状态 spare_part_reservation.status
`active`（预占中）、`partially_issued`（部分发料，剩余仍预占）、`issued`（已全部发料）、`released`（未发料部分已释放；若发过料则仍有已发料待退）、`returned`（已发料部分已全部退回）。
状态转换：`active → partially_issued → issued`；`active/partially_issued → released`；`issued/partially_issued/released（仅 issued_quantity>0）→ returned`（全部已发料退回后置 `returned`；部分退回时保持原状态并累加 `returned_quantity`）。剩余预占 = `quantity - issued_quantity - released_quantity`。
约束：`quantity > 0`（写入时校验）、`issued_quantity + released_quantity <= quantity`、`returned_quantity <= issued_quantity`、各数量字段 ≥ 0。

### 停机状态 `downtime.status`
`active`（进行中）、`ended`（已结束）。

### 停机关联类型 `downtime_work_order.relation_type`
`primary`（创建停机的工单）、`linked`（后续关联工单；原 `primary` 被取消时改为 `linked` 以释放唯一 `primary` 槽位）。

### 附件存储状态 `attachment.storage_status`（后续未实现）
`pending`（元数据已提交、文件尚未移动到最终路径）、`stored`（文件已落盘并校验）、`missing`（对账确认文件缺失，已告警）。

### 库存流水类型 `stock_movement.type`
一期：`receive`（补货入库）、`issue`（发料）、`return`（退库）；二期：`adjust`（盘点调整）。

### 角色 `user.role`
一期：`operator`、`technician`、`supervisor`、`storekeeper`；二期：`production_manager`、`admin`。一期一个账号只有一个角色。

### 验收结果 `acceptance_record.result`
`passed`（通过）、`rejected`（不通过）。

### 通知类型（后续未实现）
`notification` 表当前未创建、通知中心未实现；v14 设计值（`work_order_dispatched`、`work_order_accepted`、`transfer_requested`、`transfer_reviewed`、`safety_approval_required`、`safety_approval_result`、`work_order_paused`、`work_order_continued`、`acceptance_submitted`、`acceptance_passed`、`acceptance_rejected`、`work_order_closed`、`work_order_cancelled`、`sla_80pct`、`sla_overdue`、`ai_review_required`、`ai_review_result`）仅保留为后续设计，当前实现只写 `audit_log`。

### 幂等记录状态 `idempotency_record.state`
`processing`（处理中）、`completed`（已完成）。

### AI 依据标签 `agent_run.evidence_label`
`sufficient`（依据充分）、`limited`（依据有限）、`manual_review_required`（需要人工复核）、`no_evidence`（未找到相关依据）。

### AI 展示原因 `agent_run.display_reason`（V10 check 约束，9 值）
`OK`、`REVIEW_REQUIRED`、`NO_EVIDENCE`、`EVIDENCE_CONFLICT`、`MODEL_NOT_CONFIGURED`、`MODEL_FAILED`、`SERVICE_UNAVAILABLE`、`VALIDATION_FAILED`、`STALE_SNAPSHOT`。与 `error_code` 区分：`JUDGE_INVALID`、`MODEL_UNPARSEABLE`、`MODEL_OUTPUT_UNSAFE` 等只写入 `error_code`，对外映射到上表枚举；`review_required=true` 表示“非 succeeded+OK”，仅前端提示，不创建复核任务。

### AI 运行状态 `agent_run.status`（当前实现）
- `succeeded`：模型调用成功且输出通过 Python/Java 双端校验（依据标签可为 `sufficient`/`limited`/`manual_review_required`/`no_evidence`；控制器另有显示规则：`evidence_conflict` → `manual_review_required+EVIDENCE_CONFLICT`；`limited/manual_review_required` → `REVIEW_REQUIRED`；`no_evidence` → `NO_EVIDENCE` 且清空建议）。
- `degraded`：模型异常或输出校验失败，但本地手册检索有摘录：返回 `local_excerpts`、`evidence_label=manual_review_required`、无 AI 建议、`review_required=true`。
- `failed`：模型失败/校验失败且本地无摘录，或检索索引不可用：无 AI 建议，`review_required=true`；具体 `display_reason` 按 `error_code/skip_reason` 映射。
- **不建 `agent_review`、不发通知**；输入脱敏（PII 规则 `ai-redact-v1`）写入 `input_redacted/redacted_fields`，不阻断生成。

### AI 复核原因（后续未实现）
`low_evidence`、`no_evidence`、`evidence_conflict`、`tool_failure`、`input_redaction`、`license_violation` 及 `agent_review.status`（`pending`/`approved`/`rejected`/`needs_more_evidence`）均为后续未建表设计，当前无 `agent_review` 表与接口。

### SLA 结果 `work_order.response_sla_result` / `resolve_sla_result`（简化实现已落地）
`pending`（未结束）、`met`（按时达成）、`breached`（超时）。建单写入 `due_response_at`/`due_resolve_at`；接单时判定响应结果，首次提交验收时判定修复结果；对应结束点尚未发生但已用时长严格超过目标时，由每分钟扫描兜底置 `breached`；判定后终值不改；响应计时不扣暂停，修复计时扣除首次提交前全部暂停区间；严格超时（已用时长 > 目标）才判 `breached`；旧数据空 `due_*` 跳过且不计入 SLA 报表。详见 [operations-rules.md](operations-rules.md) §1、§3。

### 许可三态 `rag_document.license_status` / `license_tag`
`license_status`：`confirmed` / `review_required` / `local_only`；`license_tag`：`external_ok` / `local_only`。
合法组合：`external_ok` 必须 `confirmed`；`local_only` 不可 `external_ok`（数据库 check 约束 + 应用校验）。
