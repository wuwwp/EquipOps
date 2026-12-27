# EquipOps 设计基线

> **文档性质**：v14 全量产品设计基线，含未实现的后置能力（转单/附件/更正/通知/其他 SLA 报表/主管 AI 复核队列/真实 PLC）；当前实现范围、端口与边界以 [架构总览](architecture.md)、[API 契约](api.md) 与 [文档索引](INDEX.md) 为准，未在 OpenAPI/V1–V13 迁移中的章节均为后续设计。

> **v10 精简重构注记（2026-12-27）**：WP1–WP5 已完成：四个核心仓储由 JdbcTemplate 迁移为 MyBatis-Plus 3.5.19 + Mapper XML；当前机器契约 **45 operations**（20 读 + 25 写；23 Cookie 写 / 21 幂等写 / 38 权限码 / 27 错误码），迁移至 **V13**（V13 仅加 `safety_permit.valid_from/valid_until` 与成对 CHECK，仍为 **28 张表**）；安全许可绑定上海班次有效期、暂停/在修可重提审批、复工 `expected_pause_id` 防误恢复、简化 SLA（建单写 `due_*`、接单/首提即时判定、每分钟扫描、修复扣暂停）与 `GET /api/reports/sla` 已实现。通知中心、80% 提醒、MTTR/停机/故障排行/备件消耗等其他报表、附件、转单、更正、设备履历、真实 PLC/SCADA 等仍为后续设计；现行规则以 [operations-rules.md](operations-rules.md)、[api.md](api.md)、[permissions.md](permissions.md) 与 [testing.md](testing.md) 为准。本文保留 v14 全量产品设计基线，未实现能力见 [README 当前状态](../README.md)。
>
> **第三阶段只读 AI MVP 历史注记（2026-12-24）**：已按 [ai-assistant.md](ai-assistant.md) 落地只读 AI 辅助诊断（`agent_run` V10、`agent_run.sufficiency_judge` V11、Python `/advise`、Java 编排、前端只读卡片、Compose `agent`/`rag-index` 服务）；最终 v3 70 题可答金标 60/60、留出不可答干净拒答 10/10。MVP 不实现 `agent_review` 主管复核队列/通知/重开/版本并发，`review_required` 仅页面提示；权限优先重放与快照一致性以 ai-assistant.md 为准。
>
> **权限体系重构历史注记（2026-12-26）**：P0–P5 已完成并验收（当时 37 权限码、40 业务权限 Handler；v10 加入 SLA 报表后现为 38 权限码、41 业务权限 Handler 单一权限门禁、共享工单 Scope/角色投影、写操作归属、内部拒绝原因与脱敏 `authz_denied` 日志）；现行可执行权限与测试基线以 [permissions.md](permissions.md)、[api.md](api.md)、[testing.md](testing.md) 与代码为准，冻结设计与实施证据见 [授权重构归档](archive/design/authorization-design-v4-2026-12-26.md)。
>
> **会话认证改造注记（2026-12-26）**：浏览器认证已由无状态 JWT 切换为 **MySQL 服务端会话（`user_session`，V12）+ HttpOnly Cookie + Header-only CSRF**；新增 `POST /api/auth/logout`、21 个业务写 `X-EquipOps-Actor-Id` 身份一致性校验；WebSocket 改 Cookie + 精确 `Origin` 白名单 + `telemetry:read` 握手鉴权与 PENDING→ACTIVE 注册/60 秒复核。登录不再返回 `access_token/token_type/expires_in`。设计基线见 [session-auth-design.md](session-auth-design.md)；本文中旧 JWT/`JWT_SECRET`/`?token=` 描述均以该设计与现行代码为准。
>
> 更新：2026-12-27

## 1. 范围

- 一个制造工厂、3 个车间（`workshop(code, name)` 受控词表，种子 3 个车间；`user.workshop`/`equipment.workshop` 为规范 code 外键）；一期只做 **空压机** 一种设备（10~20 台），`equipment_type` 规范值固定为 `air_compressor`（显示“空压机”）。
- 4 个角色：**操作工、维修工、维修主管、备件员**；一个账号一个角色；一期不做管理员角色。
- 工单来源：人工报修（操作工/维修工在手机 H5 扫码或手工填写，维修主管可在电脑端代报修）和模拟传感器告警。不接真实 PLC/SCADA；告警模拟器发出与真实网关相同格式的 JSON 消息。
- 一期不做：电机、齿轮泵、保养计划、点检、多租户 SaaS、订阅计费、采购、ERP/MES 对接、原生 App、多 Agent 编排、关单生成知识草稿。

## 2. 角色与职责

| 角色 | 端 | 主要动作 |
|---|---|---|
| 操作工 | 手机 H5 | 扫码报修（拍照）、验收通过/不通过 |
| 维修工 | 手机 H5 | 接单、安全确认、开始/暂停/恢复维修、维修记录、申请备件、提交验收 |
| 维修主管 | 电脑端 | 派单、转单审批、疑似重复裁决、安全许可审批、AI 复核、关单、取消、更正、看报表、代报修 |
| 备件员 | 电脑端 | 库存、确认发料、退库、补货入库、看库存流水 |

一期所有安全审批由维修主管完成。权限由后端校验，不能只靠前端隐藏按钮。

## 3. 工单状态机

```text
待派单 → 已派单 → 已接单 → 维修中 → 待验收 → 待关单 → 已完成

已接单   → 暂停 → 维修中      （安全许可已放行；暂停前没有维修周期；恢复时创建第 1 个周期）
维修中   → 暂停 → 维修中      （继续同一维修周期，暂停秒数累加，不新建周期）
待验收   → 退回返工 → 维修中  （安全许可自动重置；重新确认放行后重新开工，新周期 is_rework = true）
已派单 / 已接单 → 转单批准 → 已派单（新维修工重新接单；安全许可重置为新版本）
待派单 / 已派单 / 已接单 / 暂停（尚未开始任何维修周期） → 取消（仅主管 `/cancel`） → 已取消
```

关键定义：

- **安全许可**是独立结果对象，不是工单状态：`阻断(HOLD)`、`待审批(APPROVAL_REQUIRED)`、`放行(RELEASE)`；每次提交或审批都生成新版本并逐项记录提交人/审批人/时间。`已接单`、`退回返工`、`暂停`、`维修中` 状态可以提交安全确认或主管审批（其他状态 → 409 `INVALID_TRANSITION`；暂停/维修中重提不改变工单状态、不结束暂停）。
- **开始维修 / 重新开工**：`已接单 → 维修中` 创建第 1 个维修周期；`退回返工 → 维修中` 创建新周期（`cycle_no+1`、`is_rework = true`）。请求必须带当前许可版本号；事务内锁定工单行后校验最新许可版本一致且为 `RELEASE`。
- **维修周期**代表一次完整维修尝试：从第一次进入“维修中”到“待验收”。暂停不结束周期，已有周期恢复时累加 `pause_seconds`（`accepted` 首次暂停后首次恢复新建周期按现行实现为 0，该次暂停秒数不回填，属已记录的低优先级偏差，见 [领域数据模型](domain-model.md) §2.2）；返工创建新周期（`is_rework = true`）。`MTTR = 平均(ended_at - started_at - pause_seconds)`。
- **暂停原因**一期只有 `waiting_parts`（等备件）；`other` 与停机窗口类暂停放二期。**从已接单进入暂停前必须已经是最新 `RELEASE`**，未放行不能暂停。暂停请求可带 `note`（≤200 字）和必填 `parts`（1–20 项且 `part_id` 不重复；每项 `quantity` 为十进制字符串、>0、≤`9999999999.99`、最多两位小数；备件不存在 400），保存到 `work_order_pause.note`、`work_order_pause_part`（`required_quantity`）与工单 `pause_note` 并进审计；响应 `parts` 返回 `part_id/part_code/part_name/unit/required_quantity`。暂停在工单行锁内按 `part_id` 升序锁备件后记录发料基线 `issue_baseline_movement_id`（该工单当时最大 `issue` 流水 ID，无流水为 0；V3 迁移对历史暂停回填），恢复条件以流水 ID 比较，不再依赖时间戳比较。
- **取消暂停中的工单**（仅无任何维修周期的 `paused`）：同一事务闭合打开的 `work_order_pause`（`ended_at`=操作时间、`duration_seconds`），更新工单 `pause_ended_at`；因取消仅限无维修周期，不涉及 `repair_cycle.pause_seconds`；`work_order_pause_part` 保留为历史明细。
- **恢复维修**（暂停 → 维修中）要求：带当前许可版本号、`expected_pause_id`（必须等于当前唯一打开暂停 ID）与 `conditions_unchanged=true`，且最新安全许可 `RELEASE`、位于当班有效期 `[valid_from, valid_until)` 内、人员/检查依据满足；缺/非法 `expected_pause_id` 或 `conditions_unchanged` 缺失/false 在 claim 前 400 `VALIDATION_ERROR`，新幂等键携带非当前暂停 ID → 409 `INVALID_TRANSITION`（同键同体重放按幂等返回原 200、不重复执行）；有缺料明细的暂停按暂停基线逐项统计该工单该备件的 `issue` 流水（`stock_movement.id > issue_baseline_movement_id`）并累加数量，每项均须 `issued_quantity >= required_quantity`，不足任一项返回 409 `CONTINUE_CONDITION_NOT_MET`，details 为 `{pause_id, missing_parts:[{part_id, part_code, required_quantity, issued_quantity, shortage}]}`；全部满足才恢复，审计 after 记录 `pause_id`、`confirmed_by`、`conditions_unchanged:true`、`permit_version` 与 `parts_fulfilled`（含各备件 `required_quantity/issued_quantity`）；无明细的历史暂停沿用“当前最大 `issue` 流水 ID 严格大于基线”规则。补货入库不会自动恢复。工单详情对维修工/主管返回当前打开的 `pause` 块（无打开暂停为 `null`，恢复/取消后不再返回），含缺料明细及逐项 `issued_quantity`、`satisfied`；该明细由流水实时计算，避免再存一份“已满足”状态造成漂移。
- **验收不通过**（`pending_acceptance → returned`）时同事务生成新的安全许可版本（全部未确认、`HOLD`）；返工重新开工前必须重新提交安全确认（A/B 类还需主管重新批准）。
- **SLA 等级**在创建工单时从 `equipment.criticality` 复制快照；修改工单优先级不重算截止时间。简化 SLA 建单写 `due_response_at/due_resolve_at`：响应 SLA 为创建 → 首次已接单（不扣暂停），解决 SLA 为创建 → 首次提交验收（扣首次提交前全部暂停）；接单/首次提交即时判定终值，未结束时由每分钟扫描在已用时长严格超过目标后置 `breached`；返工不重置解决 SLA；`pending_close` 不参与定时 SLA 检查；旧数据空 `due_*` 跳过。`GET /api/reports/sla` 仅汇总响应/首次提交验收超时率，详见 [operations-rules.md](operations-rules.md)。
- **转单**只在已派单/已接单阶段可申请（数据库唯一约束保证同工单最多一条待审批申请），主管批准后改派新维修工、状态回到已派单、安全许可重置；进入维修中后不支持转单。

## 4. 业务规则

### 4.1 重复工单

- 故障类型字段统一：`fault_type_code` 是标准故障类型代码（如 `overheat`），用于去重、统计、过滤；`source_fault_code` 是原始设备/告警码（如 `E057`，告警请求字段 `alarm_code`），只用于展示追溯。
- 同一 `设备 + fault_type_code` 只允许存在一个**开放工单**；同一设备可同时有不同 `fault_type_code` 的开放工单。
- 原工单仍开放时，同设备同故障的新报修/告警只能**并入原工单**（写入来源事件），不能建第二张。
- 只有原工单进入 `pending_close`（验收通过即释放去重键 `active_dedup_key`）、完成或取消后，才允许为同设备同故障创建新工单；不同故障类型代码可直接新建。
- 故障类型解析：人工报修必须选择标准故障类型；告警可显式给 `fault_type_code` 或由 `alarm_code`/原始文本唯一映射；映射未知 → 400 `FAULT_TYPE_UNKNOWN`，映射不唯一 → 400 `FAULT_TYPE_AMBIGUOUS`（带候选 code），两种情况不落库、不建单、不写来源事件。
- **事件时间窗口最终取时（第三轮 P2-03、第四轮 P2-03）**：人工报修、外部告警、模拟告警在取得设备行锁以及并入已有开放工单时的工单行锁后，再确定最终操作时间 `now` 并重新校验 `[now-24h, now+5min]`；人工报修缺省 `occurred_at` 统一采用最终 `now`；校验通过后才写来源事件、停机与审计；等待导致超窗返回 400 `EVENT_TIME_OUT_OF_RANGE` 且无任何业务副作用。
- 建单默认值（冻结）：告警 `reporter_id=null`、`title="{asset_code} {fault_type.name}告警"`（请求可覆盖）、`priority=请求 priority ?? fault_type.default_priority`、`source_fault_code=alarm_code`；人工报修 `reporter_id=当前用户`、`title="{asset_code} {fault_type.name}"`、`priority=请求 priority ?? fault_type.default_priority`。通知里的“报修人”为后续通知设计（当前未实现通知，仅写审计；v14 口径为 `reporter_id` 为空时取设备所属车间的启用操作工账号，无则回退维修主管）。人工报修每次由服务端生成 UUID `source_event_id`，同一事务写 `equipment_event(manual_report)` + `work_order_source_event` + 工单。
- **事件时间（冻结）**：`occurred_at` 用带偏移 ISO-8601（如 `2026-12-17T17:00:00+08:00`），服务端转 UTC 存储；告警必填，人工报修缺省 `now`；合法窗口 `[now-24h, now+5min]`，越界返回 400 `EVENT_TIME_OUT_OF_RANGE` 且不落库（不写 `equipment_event`/来源事件/工单/停机）。
- 自动并入仅当 `work_order.created_at <= occurred_at <= work_order.created_at + 300s`；超过 300 秒或早于原工单创建时间（`over_300s`）或内容冲突（`content_conflict`）时仍并入原工单，但标记 `dedup_review_status=pending` 待主管裁决。
- 主管裁决（`POST /api/source-events/{event_row_id}/dedup-review`）：`resolved_merged`（确认并入）或 `resolved_separate`（经核实不属于原工单故障/非重复；`review_comment` 必填）。**`resolved_separate` 不自动建单也不迁移来源事件**（来源事件仍挂原工单作追溯）。界面/契约/审计文案统一为：“判定为不同问题 ≠ 自动建单，需按正确 `fault_type_code` 由报修人重新报修；不同 code 可立即新建，同 code 仍须等原单进入 `pending_close`/完成/取消后新建。”
- MySQL 用 `active_dedup_key` 生成列（开放状态为 dedup_key，其他为 `NULL`）+ 唯一索引保证唯一；并发创建首个请求 201，其余 200 返回原工单。
- 来源事件一对多，唯一约束 `(source_type, source_event_id)`；`source_event_id` 一期统一 UUID；同一事件重复到达 → 200 `duplicate=true` + 原工单；同事件 ID 但内容哈希不同 → 409。事件原始 payload 存在 `equipment_event` 表供 Agent 只读白名单字段。
- **持续告警周期与聚合（第二阶段，V8）**：同一 `设备 + fault_type_code` 同时最多一个 `active` 告警周期（`alarm_episode.active_key` 生成列唯一），同一周期持续关联同一工单并累计 `occurrence_count`、`last_seen_at`。HTTP 告警首次进入周期时按原建单/并入规则处理并写 `alarm.episode_started` 审计；周期内重复告警不新建工单、不逐条写 `work_order_source_event`（每次仅落一条 `equipment_event`，`aggregated=1`，response `aggregated=true`、返回 `alarm_episode_id`），但 `content_conflict` 仍写 `pending` 来源事件并写 `work_order.merged`（`aggregated=false`）。聚合窗口由 `equipops.alarm.aggregation-window` 配置、默认 5 分钟滚动（`window_started_at` 起算）：窗口满后到达的首条告警才写一条 `dedup_review_status=none` 的汇总来源事件并写 `alarm.window_aggregated` 审计，同时把 `window_started_at` 重置为该时间、`window_count=1`；窗口内其余事件仅保留 `equipment_event` 行。原工单关闭/取消后持续告警会重新建单并回写 `alarm_episode.work_order_id`（重置窗口）；若同设备同故障仍有其他开放工单，则重新挂接该工单、写来源事件与合并审计（`aggregated=false`）。周期用于避免重复建单和逐条来源事件堆积，同时保留每条原始告警在 `equipment_event` 中可追溯。
- **告警恢复（第二阶段）**：`POST /api/integrations/alarms/recovery`（`X-Alarm-Key`，与告警接收入口共用密钥、限流与整事务锁重试；`source_event_id` 天然幂等）请求 `{equipment_code, fault_type_code, source_event_id, occurred_at}`。合法时间窗与故障类型校验后锁设备、锁该设备+故障类型的活跃周期：命中则写一条 `recovery` 类型 `equipment_event`（带 `alarm_episode_id` 与原工单 `result_work_order_id`）、更新周期 `status=recovered`/`recovered_at`/`recovery_event_id` 并写 `alarm.recovered` 审计，返回 `recovered=true`；**不关闭工单、不改设备状态、不结束停机**。无活跃周期时 `recovered=false`、不写审计，仅插入 orphan recovery 事件（`alarm_episode_id=null`）以便上游重试/追溯。相同 `source_event_id` 重放：payload 哈希一致返回 `duplicate=true` 且 `recovered/status/recovered_at/episode_id` 反映该事件关联周期的当前状态（无关联周期则为 null/false）；payload 不一致返回 409 `SOURCE_EVENT_CONFLICT`。

### 4.2 安全许可闸门

- **完整检查（A/B 类）**：5 个阻断项（上锁挂牌、能源隔离验证、维修工资质、批准版作业指导书、关键设备安全作业许可）+ 2 个审批项（停机窗口、紧急作业升级，由维修主管逐项批准/拒绝）。
- **简化检查（C 类，冻结）**：只有“是否断电挂牌”一项，满足即放行，不需要审批；不引入其他判定条件。
- 判定：任一阻断项未满足 → `HOLD`；阻断项全过但有审批项待批/被拒 → `APPROVAL_REQUIRED`；阻断全过且审批项全部批准 → `RELEASE`。
- 维修工重新提交安全确认会生成新版本并把审批项重置为待审批；主管每次批准/拒绝也生成新版本并重新评估全部检查项；提交与审批请求都必须带当前最新版本号（`expected_version`），不一致返回 409。
- **claim 前预检（第三轮 P2-06、第四轮 P2-04）**：安全确认在 claim 前按工单 `sla_class` 校验阻断项集合完整性（A/B 五项完整集合、C 仅 `loto`，不得含审批项），且仅在工单存在且当前维修工为受派人时执行，不存在/越界工单统一由锁内路径返回 404（不暴露存在性或等级）；主管审批对最新版本中已批准/已拒绝项的重复决策在 claim 前 400；无锁预检只用于快速拒绝，锁内校验为最终权威，已完成成功键仍精确重放；OpenAPI 输入枚举拆分为 `SafetyBlockingCheckCode` 与 `SafetyApprovalCheckCode`。
- 开始维修/重新开工/恢复维修请求必须带 `expected_permit_version`（恢复维修另带 `expected_pause_id` 与 `conditions_unchanged=true`）；服务端锁定工单行后比对版本并校验 `RELEASE`、当班有效期与人员/检查依据，版本不一致 409 `PERMIT_VERSION_CONFLICT`，非放行/过期/人员或依据不满足 409 `SAFETY_PERMIT_NOT_RELEASED`；许可更新与开工/恢复互斥串行。
- 验收不通过（退回返工）、转单批准时，同事务生成新许可版本（检查项全部重置、`HOLD`）。
- 备件未到位**不算**安全许可待审批，而是让工单进入 `暂停`（`waiting_parts`）；但已接单状态暂停前必须已经是最新 `RELEASE`。
- 每个检查项分别记录证据、提交人、提交时间、审批人、审批时间、审批意见；全部写审计。

### 4.3 备件

- 字段：`on_hand_quantity`、`reserved_quantity`、`available_quantity = on_hand - reserved`、`issued_quantity`、`returned_quantity`（V3 起累计列均为 `DECIMAL(20,2)`，累计上限 `999999999999999999.99`）；预占表记录 `released_quantity`；剩余预占 = `quantity - issued_quantity - released_quantity`；约束 `returned_quantity <= issued_quantity`（备件与预占）。单笔请求、流水与预占 `quantity` 仍为 `DECIMAL(12,2)`（最大 `9999999999.99`）；行锁内校验目标库存/累计值，超累计上限返回 409 `STOCK_LIMIT_EXCEEDED`。
- 所有库存写操作数量必须 > 0，否则 400。
- 预占不扣现有库存；`available >= 数量` 时原子增加 `reserved`；可用不足返回 409 且不写预占记录。预占先检查目标 `reserved_quantity` 是否超过累计上限，再检查可用库存（合法最大库存值再 +0.01 返回 409 `STOCK_LIMIT_EXCEEDED`，普通不足仍 409 `INSUFFICIENT_STOCK`，第三轮 P3-02）。
- 发料是条件原子更新：发料数量 ≤ 预占剩余且 ≤ `on_hand_quantity`；两个请求同时发同一预占：一个成功、一个 409；支持部分发料。发料/退库/释放在静态校验完成后、幂等 claim 之前固化首次无锁预占快照，加锁后快照变化则 409，确保同一预占并发部分发料只成功一次且只生成一条 `issue` 流水；首次预占快照属于单次逻辑命令，在 1213/1205 整事务重试间复用，已完成成功键仍由 claim 优先重放（第三轮 P1-02、第四轮 P1-02）。
- 补货入库（`receive`）增加 `on_hand`，写库存流水和审计；**不会自动继续暂停的工单**，补货后需重新预占 → 发料 → 维修工/主管显式点“恢复维修”。
- 退库：备件员操作；只能退已发料且未退过的数量（`qty <= issued_quantity - returned_quantity` 且备件累计 `returned_quantity + qty <= issued_quantity`，超额 409 `RETURN_EXCEEDED`）；全部已发料退回后预占状态 `returned`，部分退回保持原状态；支持 `released → returned`（部分发料后释放剩余，再退回已发料部分）。
- 释放与取消：主管释放剩余预占。**取消工单不再自动退库**：取消在同一事务只释放该工单全部预占的剩余部分（`active`/`partially_issued` → `released`），已发未退数量保留在预占与库存中，形成“待退库任务”，由备件员按实物通过正常退库接口核销（支持部分退，全部退回后预占变 `returned`）。取消响应返回 `released_reservation_ids` 与 `pending_returns`（每项 `reservation_id/part_id/part_code/part_name/unit/quantity`），审计 after 记录 `pending_returns` 而非 `auto_returned`。待退库任务不建独立表，`GET /api/spare-parts/return-tasks` 按 `work_order.status='cancelled'` 且 `issued_quantity - returned_quantity > 0` 实时派生（`cancelled_at` 取 `work_order.updated_at`，按 `updated_at desc, reservation_id asc` 分页），退完即自动从列表消失，避免任务表与预占双写不一致。这样取消不替备件员做实物退库动作，账面不会先于实物回库，也保留已领用消耗的区分。`primary` 状态只在原 `primary` 工单被取消时改派/提升，验收通过不改变 `primary`/`linked` 关系；预占/流水不保存价格或币种快照，查询时读取 `spare_part` 主表当前值与币种。
- 暂停缺料明细：暂停请求 `parts` 落 `work_order_pause_part`，按备件+数量记录“等什么”；恢复维修按暂停基线后的发料流水逐项满足，避免“只要发过任何备件就能恢复”的旧规则掩盖仍缺其他备件的情况（详见 §3 与 [领域数据模型](domain-model.md) 2.2）。
- **并发与加锁（条件前缀，所有路径一致）**：凡会写 `equipment.status` 或停机关联的迁移（建单/告警处理、`/start`、`/continue-repair`、`/pause`、`/submit-acceptance`、`/acceptance` 的 passed 分支、`/cancel`、告警恢复）一律 `设备 → 活跃告警周期（告警路径存在时） → 工单（多张 id 升序） → 备件（id 升序） → 预占（id 升序）`；其中 `/cancel` 无条件先锁设备（无锁读工单取 `equipment_id` 后先锁，再锁工单并复核状态与停机关联），锁定阶段还获取打开的暂停与活跃停机锁后统一取 `now`（第三轮 P2-01）；`/pause` 额外按 `part_id` 升序锁缺料明细涉及的备件行；不涉及设备的库存路径 `工单 → 备件（id 升序） → 预占（id 升序）`；`receive` 只锁备件行；释放/取消也必须先锁备件再锁预占（先无锁读候选预占的 part_id 集合，锁备件后再锁预占并复核）；取消选择预占时加锁 SQL 仅锁预占行（`FOR UPDATE OF r`），不锁已 `returned` 等不参与取消的预占所关联的备件行；告警受理/恢复同样先锁设备、再锁活跃告警周期（存在时）与工单，再加数据库条件原子更新；并发入库、发料、退库、释放、取消、关单时不会丢数量、超发、重复释放或死锁。
- 库存不能为负；不能直接改库存；期初库存由种子脚本通过正常 `receive` 流水建立，因此任何事务提交后满足库存不变量（可用 = 现有 − 预占；预占 = 所有未结束预占剩余之和；现有 = Σreceive − Σissue + Σreturn；退回累计 ≤ 发料累计）。**关单与已发料：**关单只阻止仍有 `active`/`partially_issued` 预占（还有未发剩余预占）的工单，返回 409；`issued`/`released` 中已发未退部分视为已消耗，关单不要求退库也不自动退库，仍允许备件员自愿退库；报表与界面注明“已发料未退视为已消耗，不自动退库”。
- 附件：`owner_type`（`report`/`repair_record`/`acceptance_record`）有明确的上传/下载权限矩阵（见 [角色权限矩阵](permissions.md)），备件员不可上传/下载任何附件；上传/下载/缺失写审计；multipart 幂等哈希 = `sha256(method + path + owner_type + owner_id + file_sha256 + mime_type + size_bytes)`。附件行带 `storage_status`（`pending`/`stored`/`missing`）、`temp_key`/`storage_key`/`stored_at`：文件先写入随机临时文件（随机上传实例名）并流式算哈希，幂等记录占位后重命名/落定为含幂等记录 id 与随机上传实例的临时路径（如 `tmp/{idempotency_record_id}-{upload_instance}.part`，不再直接用 `request_hash` 命名）；事务内写元数据（`pending`）+ 幂等 fencing，提交后移动到最终路径并置 `stored`；对账任务（每分钟及启动时）覆盖 `pending` 扫描入口与 `temp-only`/`final-only`/`both`/`neither` 四类文件组合：`temp-only` 补移置 `stored`；`final-only` 校验大小与 `sha256` 一致后补记 `stored`，不一致置 `missing`；`both` 校验最终文件后保留 final、删 temp、置 `stored`，失败置 `missing`；`neither` 置 `missing`、写 `audit_log(action='attachment.missing')` 并告警；下载/同 key 重放遇 `missing` 返回 409 `ATTACHMENT_NOT_AVAILABLE`，不把成功响应当作可用文件回放；每小时清理未被引用且超过 24 小时的文件。

### 4.4 停机与验收

- 报修勾选“是否停机=是”或停机类告警时创建停机记录，开始时间取合法事件窗口内最早的故障/告警时间，但有效开始时间 = `min(occurred_at, 锁后操作时间 now)`，禁止写入未来 `started_at`；`downtime.started_at` 只允许被合法窗口 `[now-24h, now+5min]` 内更早的事件回拨（最大回拨 24 小时），窗口外事件直接 400 不落库。事件窗口在取得设备行锁以及并入已有开放工单时的工单行锁后用最终操作时间复核（第三轮 P2-03、第四轮 P2-03）；`V6__phase1_third_audit_downtime_interval.sql` 校正存量未来 `started_at`（`started_at = created_at`）及已结束负区间（`ended_at = greatest(ended_at, started_at)`），保留来源事件 `occurred_at`（第三轮 P2-04）。
- 同一设备只有一条活跃停机记录（`downtime.active_equipment_id` 生成列唯一索引 + 设备行锁）；创建停机的工单为 `primary`（`downtime_work_order.active_primary_downtime_id` 唯一索引保证每停机唯一 primary），同设备其他工单为 `linked`；只要设备已有活跃停机，新工单无论自身是否勾选停机都关联为 `linked`，开始时间取最早；`primary` 被取消时，在设备行锁内先把已取消的原 `primary` 行改为 `linked`，再把最早创建的仍活跃 `linked` 工单提升为 `primary`；没有活跃工单时停机结束（原 `primary` 行保持 `primary`）；验收通过（`pending_close`）只结束停机并释放去重键，不改 `primary`/`linked` 关系。
- **停机结束条件（冻结）**：停机活跃工单 = 关联工单中状态不在 `pending_close`/`completed`/`cancelled` 的工单；活跃集合为空时停机结束（`ended_at` = 最后一个活跃工单进入 `pending_close` 的时间或取消时间），设备置 `running`。操作工验收通过进入 `pending_close` 即结束停机并释放 `active_dedup_key`（不再属开放工单），不等主管关单；之后同设备同故障的新报修/告警新建工单。`pending_close` 不阻塞停机结束。
- 设备状态（第二轮审计 R-02 冻结）：只按“当前活跃停机关联的 `in_progress` 工单”重算——有活跃停机且存在关联 `in_progress` → `maintenance`；有活跃停机但无关联 `in_progress` → `down`；无活跃停机 → `running`；`retired` 永不被覆盖。新关联工单若已 `in_progress`，关联后立即重算（不无条件写 `down`）；未关联停机的工单开工/暂停/提交验收/取消不改变设备状态；验收通过仅在当前工单确实关联活跃停机时重算设备状态，未关联时 `equipment.status` 与 `updated_at` 均不变（第三轮 P2-05）。
- 维修工在“维修中”填写维修记录（故障原因、维修措施、测试结果、工时），可上传照片/完成证据（jpg/png/webp，≤5MB，每个归属对象最多 5 张）；提交验收前必填完整。报修照片归属工单本身（`owner_type=report` 时 `owner_id` 等于工单 id），维修/验收附件挂对应记录并校验归属。**验收附件（v13 冻结）**：`POST /api/work-orders/{id}/acceptance` 不接收附件；`acceptance_record` 附件只在验收记录生成后（passed→`pending_close` 后或 rejected→`returned` 后）由操作工（本车间/自己报的）上传，归属本次 `acceptance_record.id`；附件幂等、失败补偿、重复提交与缺失语义沿用现有附件规则。
- 工单详情按角色投影字段：主管全量；维修工看自己工单的安全许可/维修记录/验收/附件/AI；操作工看范围内工单的进度/验收/附件/许可结果摘要（无 AI、无维修记录全文）；备件员只看工单摘要与备件领用关联（无维修记录全文、安全许可细节、AI、附件、通知）。
- 操作工验收通过 → 待关单；不通过 → 退回返工（必须填返工原因），并同事务重置安全许可为新版本（未确认、`HOLD`）。
- 维修主管审核完成证据后关单。已完成工单不可修改；修正通过只追加的更正记录完成。

### 4.5 幂等、并发与认证

- **幂等**：除登录、模拟告警接收（来源事件天然幂等）、通知已读外，所有业务写接口都要求 `Idempotency-Key`，作用域 `(操作人, 接口, key)`，保留 24 小时。幂等记录带 5 分钟租约与请求所有者令牌：同 key 同请求体 → 回放第一次响应（`Idempotent-Replay: true`），不重复生效；同 key 不同请求体 → 409；租约内同 key 并发 → 409 `IDEMPOTENCY_IN_PROGRESS`；租约到期可接管，旧请求晚到提交时因令牌不匹配整体回滚并返回 409 `IDEMPOTENCY_OWNER_LOST`（不会双写）；只缓存成功响应；失败清理删除必须带 `state='processing' and owner_token=:my_token`，影响 0 行不删除并返回 409 `IDEMPOTENCY_OWNER_LOST`。2026-12-20 第一轮审计硬化补充：`V2__idempotency_ascii_binary.sql` 将 `endpoint`/`idempotency_key`/`owner_token` 改为 `ascii` + `ascii_bin`（大小写敏感）；全部 JSON 请求统一严格解析（拒绝任意层级重复键、标量强转与孤立 UTF-16 代理字符，区分缺失/必填/null）；20 个幂等写接口（审计当时计数；现行为 21 个业务幂等写）在 claim 前完成正整数路径 ID 与静态请求体校验；`/api/**` 在 Spring Security 之后、Controller/幂等执行器之前完成媒体类型协商（406 `NOT_ACCEPTABLE` / 415 `UNSUPPORTED_MEDIA_TYPE`）；占位与失败清理 SQL 对 MySQL 1213/1205 最多重试 2 次（共 3 次尝试），占位耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS`，清理 SQL 重试耗尽保留原 `processing` 记录并返回原业务错误/响应，生产配置缺少事务管理器时启动失败（无 Direct 回退）。2026-12-21 第二轮审计硬化补充：`accept`/`submit-acceptance`/`close`/`release` 只接受空 body（非空原始 body 在 claim 前 400 `VALIDATION_ERROR`，幂等请求体 `null`）；安全确认/审批在 claim 前拒绝未知 `check_code`、审批项/阻断项错位；全部事务写路径（工单/许可/库存/停机/建单与告警）共享 `TransactionLockRetry` 整事务重试 1213/1205（最多重试 2 次、共 3 次），耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS`；`now` 统一在取得行锁后读取（`TimeIntervals` 拒绝负区间）；库存累计列 `DECIMAL(20,2)` 超限返回 409 `STOCK_LIMIT_EXCEEDED`（错误码 27 个）。2026-12-21 第三轮审计硬化补充：`Accept` 合并全部请求头并按 RFC 9110 媒体范围优先级判定（精确 `q=0` 压过通配符，非法头/值 406），通过协商后写响应固定 `application/json`（不会提交后才 406）；发料/退库/释放首次预占快照在 1213/1205 整事务重试间复用；状态历史关闭加 `entered_at <= now` 且必须恰更新 1 行，V5 加非负约束；事件窗口在锁后用最终操作时间复核；安全许可阻断项集合与已决项重复审批在 claim 前校验；无 body 接口任何非空原始字节无论 Content-Type 均 400；`/cancel` 全部锁后再取 `now`；预占先判累计上限再判可用库存；V4 以审计证据重建暂停基线并在证据不足时保守回退。2026-12-21 第四轮审计硬化补充：媒体过滤改用应用相对 `RequestPath` + `PathPattern`（兼容非根 context-path 与合法百分号编码路径段），逐头严格解析 `Accept`（重复/非法 q、带非 JSON 媒体参数的范围、超过 50 个范围均 406）并显式确保成功响应 `application/json`；四个无 body 接口在过滤器按原始请求流前置判空（表单/multipart/chunked 非空一律 400 `VALIDATION_ERROR`，空体包装为空流且幂等请求体保持 `null`）；发料/退库/释放首次预占快照在静态校验后、claim 前固化；事件窗口在设备→工单全部行锁后用最终时间复核；许可确认 claim 前等级校验仅限本人受派工单；V4 审计 ID 按严格 JSON 整数与范围校验，非法证据不参与匹配并保守回退。2026-12-21 第五轮审计硬化补充：`Accept` 原始头在 Spring 归一化前做 RFC 9110 严格语法校验（q 必须为无引号 qvalue token，拒绝引号/转义/非法精度与裸 `*`，任一非法范围 406 零副作用）；`PUT /api/work-orders/{id}/repair-record` 与非根 context-path/编码 ID 的 415 前置检查纳入过滤器并与 OpenAPI 全部 18 个 JSON 请求体路由自动比对一致（当时计数；现行为 20 个 JSON 请求体路由）；发料/退库/释放预占快照区分未读取/缺失/存在，缺失不提前 404 而由获权后的业务事务返回 404，幂等冲突 409 与成功键重放保持优先；无 body 接口确认零字节后同时屏蔽 `Content-Type`（避免 multipart/非法 charset 被下游解析为 415/500）；建单唯一键冲突回查分支把 `equipment_event` 时间与合并写入统一为最终锁后时间。
- 安全许可提交/审批额外带 `expected_version`；开始/重新开工/恢复维修带 `expected_permit_version`；恢复维修另带 `expected_pause_id` 与 `conditions_unchanged=true`；版本冲突或未放行返回 409。
- 状态/并发冲突（已被别人接单、库存不足、超额退库、关单仍有预占、恢复条件不满足）返回 409。
- 登录与会话：本地账号 + BCrypt 密码哈希；连续 5 次失败锁 15 分钟；`POST /api/auth/login` 强制 Header-only CSRF，成功后生成 32 字节随机 session id（base64url 43 字符），仅写入 HttpOnly `SameSite=Lax` Cookie（生产 `__Host-equipops_session` + `Secure`），数据库 `user_session` 只存 SHA-256 哈希；每次请求 `user_session JOIN user` 校验未吊销、未过期、启用状态并读取数据库当前 `role/workshop`，因此禁用/重置密码/提权同事务吊销后下一请求即 401。空闲 30 分钟 / 绝对 12 小时，非被动请求条件续期，`X-EquipOps-Passive: 1` 不续期；`POST /api/auth/logout` 吊销当前会话并清 Cookie；`SessionCleanupJob` 清理过期/已吊销超 7 天记录；不引入 refresh token/Redis。演示账号由种子脚本读取环境变量初始化。详见 [会话认证设计](session-auth-design.md)。

### 4.6 SLA、通知与报表（冻结）

- **现行精简 SLA（已实现，详见 [SLA、通知与报表口径](operations-rules.md) §1、§3）**：A 类 30 分钟响应 / 240 分钟修复，B 类 60 / 480 分钟，C 类 240 / 1440 分钟；建单写 `due_*` 冻结，响应为创建 → 首次接单（不扣暂停），修复为创建 → 首次提交验收（扣首次提交前全部暂停）；接单/首次提交即时判定终值，每分钟扫描严格超时后置 `breached`；终值不改，旧数据空 `due_*` 跳过且不进报表；已实现 `GET /api/reports/sla`（响应超时率、首次提交验收超时率）。
- **后续设计（当前未实现，仅保留 v14 口径参考）**：80% 提醒、站内通知中心与超时升级（`notification` 表未建，当前只写审计）；MTTR、停机时长/停机率、故障排行、备件消耗、工作台快照等其他报表（口径见 [SLA、通知与报表口径](operations-rules.md) §3.2）；通知接收人按事件固定（如安全待审批 → 维修主管，暂停等备件 → 备件员 + 维修主管，验收通过 → 维修主管，关单 → 维修工 + 报修人）。
- 报表口径以 [SLA、通知与报表口径](operations-rules.md) 为准：所有区间报表统一采用**当前主数据快照口径（非历史时点复原）**，历史区间按查询时当前 `work_order.status` / 设备在册状态过滤，区间后取消/报废会改变历史结果（已声明限制，响应 `definition` 与界面明示）。

### 4.7 工业数据接入与实时告警（第二阶段）

- 模拟空压机通过 MQTT 周期上报运行参数（topic `equipops/telemetry/{device_code}`，严格 JSON，字段与边界见 [工业数据接入与实时推送](industrial-iot.md)）；后端按 `(source_type=telemetry, source_event_id)` + payload 哈希去重后落 `equipment_event(telemetry)`，在单事务内按可配置演示阈值判定：超阈值复用 `IntakeService` 告警周期聚合/建单流程；指标回到恢复阈值且存在活跃周期时写 recovery 事件、置周期 `recovered` 并写 `alarm.recovered` 审计（无活跃周期不写 orphan 事件；恢复不自动关单/不改设备与停机状态）。
- WebSocket `/ws/telemetry` 改为握手阶段校验有效会话 Cookie + 精确 `Origin` 白名单（`WS_ALLOWED_ORIGINS`）+ `telemetry:read` 权限，拒绝遗留 `?token=`（400）；连接以 PENDING→ACTIVE 注册，首帧 `snapshot` 后再推送遥测与告警事件，每 60 秒按会话哈希复核，关闭码 `4401`/`4403`/`1011`；只读查询 `GET /api/telemetry/latest`、`GET /api/equipment/{id}/telemetry`；模拟数据明确标注。MQTT 默认关闭（`MQTT_ENABLED=false`），仅本地/内网演示，不引入 Redis/外部消息队列，WebSocket 为单实例内存会话。

## 5. AI 助手边界

> 现行实现边界：只读 AI 诊断、充分性裁判、输出校验、输入脱敏标记已落地（见 [ai-assistant.md](ai-assistant.md)、[ai-sufficiency-judge.md](ai-sufficiency-judge.md)）。本节中“建 `agent_review` / 复核原因落库 / 复核队列 / `reopen` / 通知”等为 v14 后续设计，当前未建 `agent_review`、`agent_review_history` 表与接口，也不发送通知；涉及复核的语义仅保留作后续设计约束。

- 只在“维修中”出现；单次编排（Java 组装只读上下文 + Python 本地检索 + 一次模型调用），Python 不直连业务数据库、无写接口。**服务认证**：Python `/advise` 要求请求头 `X-Internal-Token`，值为环境变量 `AGENT_INTERNAL_TOKEN`（≥32 字节、不入库）共享密钥；Python 常数时间比较，缺失/错误返回 401；`/health` 保持内网无鉴权；Java 调用失败（含 401/不可达/超时）按 `tool_failure` 语义做受控降级/failed 映射（当前不创建复核任务）。
- 数据库归属：当前仅 `agent_run` 落 MySQL（`agent_review`、`agent_review_history` 为后续未实现设计，当前未建表）；SQLite 侧表为 `rag_document`、`rag_parent_chunk`、`rag_child_chunk`、`rag_child_fts`、`rag_index_meta`，与只读 allowlist 由建库脚本在 Python 侧生成（Java 只读 allowlist，不读 SQLite）。
- 检索：持久化 SQLite FTS5 / BM25，通过文档表 JOIN 按 `equipment_type = 'air_compressor'` 过滤；一期不做向量库、RRF、重排。
- 输出：可能原因、维修步骤、备件建议、引用（文档 ID、标题、页码、章节、原文片段、文本哈希）和依据标签：`依据充分`、`依据有限`、`需要人工复核`、`未找到相关依据`；没有引用不显示百分比。模型结构化输出 `evidence_conflict=true`（所引片段相互矛盾）时 `依据标签=需要人工复核`、复核原因 `evidence_conflict`；模型自评 `需要人工复核`（非冲突、非剔除）记 `low_evidence`；复核原因唯一映射表见 [API 契约](api.md) §4.5。
- **AI 输出 schema 与渲染约束（冻结，v14）**：`citations[]` 每项增加 `citation_id`；`causes` ≤5 条、每条 `{text, citation_ids[]}`（`text` ≤200 字，每条至少 1 个有效 `citation_id` 且必须指向本次 `citations` 中经 allowlist 校验通过的项）；`steps` ≤10 条、每条 `{text, citation_ids[]}`（`text` ≤300 字，至少 1 个有效 `citation_id`）；`part_suggestions` ≤5 项、每项 `{part_code, quantity, note?, citation_ids[]}`，`part_code` 必须存在于请求 parts 清单、数量为正数、至少 1 个有效 `citation_id`，否则**丢弃该项并写审计**；`causes/steps` 缺引用或悬空 `citation_id`、格式不符、超限、类型错误、缺字段，以及 `part_suggestions` 结构/类型/超限不合规，均视为模型输出解析失败（`MODEL_UNPARSEABLE`），按 `tool_failure` 映射。**危险操作指令审核**：Java 在结构化输出校验阶段对 `causes[].text`、`steps[].text`、`part_suggestions[].note` 做内置危险操作词表匹配（至少覆盖：短接/旁路联锁、屏蔽/解除保护、带电拆装、强制启停、绕过安全许可等；词表可配置）；任一命中 → 丢弃全部 AI 建议（保留本地 `local_excerpts`），`error_code=MODEL_OUTPUT_UNSAFE`，本地有结果 `status=degraded` / 无结果 `status=failed`，`evidence_label=manual_review_required`，建复核 `tool_failure`，并写审计。不在当前目录的 `part_suggestions` 项丢弃并写审计。前端纯文本渲染（禁用 HTML/Markdown），界面固定展示“仅供参考、非操作指令，以手册原文与安全许可为准”。
- 失败状态唯一映射：`succeeded`（模型成功且可解析，依据标签四选一）/ `degraded`（模型失败但本地检索有结果，返回手册原文、无 AI 建议、`manual_review_required`）/ `failed`（模型失败且本地检索无结果或失败，无输出、`manual_review_required`）；后两者建复核 `tool_failure`（模型路无 external 候选片段而不调用模型的 degraded/failed 分支复核原因见 [API 契约](api.md) §4.5 映射表）。
- 输入剔除四组合：部分剔除 + 模型成功 → `succeeded` 但固定 `manual_review_required` 并建复核 `input_redaction`；部分剔除 + 模型失败 → 本地有结果 `degraded` / 无结果 `failed`，复核 `input_redaction`；整体剔除 + 本地有结果 → `degraded`（不调用模型），复核 `input_redaction`；整体剔除 + 本地无结果 → `failed`，复核 `input_redaction`。**复核原因优先级（含许可失败）：`license_violation` > `input_redaction` > `tool_failure` > `evidence_conflict` > `no_evidence`/`low_evidence`**；任何 `agent_review` 创建都发 `ai_review_required` 通知维修主管。
- 低依据/无依据/证据冲突/工具失败/输入剔除/许可校验失败进入维修主管复核队列并通知主管；主管可认可/驳回/要求补证据（`needs_more_evidence`）。复核单有状态和 `version`：只有 `pending` 且 `expected_version` 匹配才能决策（并发第二人 409 `REVIEW_VERSION_CONFLICT`）；`needs_more_evidence` 时发起维修工本人可调用 `reopen` 补证据重开回 `pending` 并通知主管：body 必须带 `new_agent_run_id`（同一工单、创建时间晚于当前 latest、且不等于当前 latest，否则 400），重开时 `latest_agent_run_id=new_agent_run_id`、`version+1`，`agent_review_history` 记录 `agent_run_id`（补证据流程：改维修记录/新 query → 新 `/advice` 生成新 `agent_run` → `reopen` 绑定新 run）；`approved`/`rejected` 为终态；每次决策/重开写入 `agent_review_history`；决策结果通知维修工 `ai_review_result`。
- 页面永久分成两块：**【手册原文（本地检索）】** 与 **【AI 建议（仅基于可外发语料的参考建议）】**。
- AI 助手不改工单状态、不关单、不动库存、不控制设备、不编造证据；后端再次校验发送片段与引用不含仅本地文档。
- 输入防泄漏（分层保守策略；**第十轮降级为可选增强，不计入一期验收门槛**）：自由文本（工单描述、原始故障文本、提问 ≤500 字，历史摘要每条 ≤200 字最多 5 条）带来源标签（`user_input`/`alarm_feed`/`history`）并视为不可信；Python 规范化后做三层检测——与 `local_only` chunk 最长公共子串 ≥12 字、8 字 shingle 重叠率 ≥0.15、local_only 文档标题指纹——任一命中**整字段剔除**，返回 `input_redacted=true`、`redacted_fields`、`redaction_methods`，建 `agent_review(reason=input_redaction)`；整段无可发送症状文本则不调用模型，按 `degraded`/`failed` 处理。**边界声明（v13）**：检索片段中的 `local_only` 永不进入模型路；用户粘贴进自由文本的内容在一期不启用该增强时不保证拦截（未实现时 `input_redacted` 恒为 false）；前端固定提示“请勿粘贴版权手册/敏感内容”当前未实现，列为待补措施（当前仅 AI 卡片有通用免责声明）。
- **双重许可校验（fail closed）**：Python 建库同时生成只读 allowlist（仅 confirmed+external_ok chunk 的 `chunk_id/doc_id/title/page/section/file_hash/text_hash/normalized_text` + `index_version`；`normalized_text` 为按摘录规范化规则处理的 chunk 原文，external_ok 内容本可外发，不增加暴露），同时挂给 Python 和 Java。`index_version` 计算纳入文档 `version/file_hash/license_status/license_tag` 与 chunk `chunk_id/text_hash/page/section/title`（按 `doc_id`/`chunk_id` 升序规范化拼接后 SHA-256 小写十六进制，详见 [领域数据模型](domain-model.md) 2.7），许可状态变化必导致版本变化。allowlist 生成采用临时文件 + fsync + 原子 rename，并保留上一版文件。
  - **Python 前置门禁（调用模型前）**：每次请求加载/校验 allowlist 快照，校验 allowlist 可读、`allowlist.index_version == rag_index_meta.index_version`、每个将进入 prompt 的 chunk 在 allowlist 且 `file_hash`/`text_hash` 匹配；失败**不调用外部模型**，返回 `status=failed`、`error_code=LICENSE_ALLOWLIST_GATE_FAILED`、`citations=[]`、`manual_review_required`；Java 记 `license_validation=failed`、建复核 `license_violation` 并通知主管。
  - **Java 响应后二次校验**：Java 启动加载 allowlist，并在文件变更时整份重新加载（不在请求中半读），单请求使用同一不可变快照；校验响应 `index_version`、`sent_chunks`/`sent_chunk_ids`、每条 `citations` 元数据（`doc_id/title/page/section/chunk_id/file_hash/text_hash/license_status/license_tag`）与哈希均命中 allowlist、`citations[].chunk_id ∈ sent_chunks`、`excerpt_hash` 与规范化 excerpt 一致且规范化 excerpt 是 allowlist 对应 chunk `normalized_text` 的子串；`local_excerpts` 中 `license_tag=local_only` 或 `license_status<>'confirmed'` 的 chunk 不得出现在 `sent_chunk_ids`/`sent_chunks`（confirmed+external_ok 的 chunk 允许同时出现在本地展示与发送列表）；任一缺失/不符 → 丢弃输出、`status=failed`、`license_validation=failed`、清空 `citations`、建 `agent_review(reason=license_violation)` + `ai_review_required` 通知；allowlist 不可读同样全部失败。
  - **摘录完整性**：规范化 = Unicode NFKC + 首尾去空白 + 连续空白折叠为单空格；`excerpt_hash = sha256(规范化 excerpt 的 UTF-8 字节)`（64 位小写十六进制）；Python 自检摘录是 chunk 原文规范化文本的子串，否则 `OUTPUT_UNVERIFIED`；Java 用 allowlist 的 `normalized_text` 复验子串并重算 `excerpt_hash`。
- 命名统一：数据库与 API 均使用 `local_excerpts`；API/Python 响应/allowlist/`agent_run` 的版本字段统一为 `index_version`（`corpus_version` 仅是 `rag_index_meta` 的人工标签，不用于校验）。
- 许可控制：文档带 `license_status`（`confirmed` / `review_required` / `local_only`）和 `license_tag`（`external_ok` / `local_only`）；只有 `confirmed + external_ok` 的检索片段才能进模型 prompt。版权手册/local_only 检索片段只本地检索/展示，不进入模型请求；用户自行粘贴进自由文本的内容在一期未启用输入防泄漏增强时不保证拦截，当前由操作规范与人工复核兜底（前端固定版权提示当前未实现，列为待补措施）。`review_required` 在核对前默认按 `local_only` 处理。
- 版本锁：文档有文件哈希、片段有文本哈希、索引有 `index_version`；每次运行记录 `index_version`、提示词哈希、实际发送片段元数据、引用摘录哈希、是否剔除输入、模型名/版本、温度 0、响应哈希。

## 6. 测试与验收计划

- **规则测试（第一阶段核心闭环已执行并验收通过；完整产品后置项待执行）**：第一阶段已覆盖状态迁移（含返工重新开工与许可重置、暂停许可闸门）、维修周期、开始/恢复条件与许可版本竞态（C-13 固定 `PERMIT_VERSION_CONFLICT`）、安全许可初始 `latest_version=0`、并发接单（C-01 同一被派维修工并发 1 成功 9 个 409；C-01b 其他维修工 404）/预占/发料/创建/审批/关单/入库/退库/释放/停机/取消（C-19）/库存不变量与退库上限、取消只释放剩余预占与待退库及暂停快照保留、安全阻断/待审批/逐项审批/状态限制/版本冲突、重复/歧义拒绝/疑似重复裁决、验收返工、停机 primary 提升与终态约束/停机结束语义/设备状态、权限（401/403/404/409/400/429）、操作工查预占、人工报修事件落库、登录锁定第 5/6 次边界与 Cookie 会话/CSRF/身份一致性/WebSocket Cookie+Origin 状态矩阵、全部第一阶段写操作幂等（含租约接管 fencing、失败清理、UTF-8/类型预校验）、数据库唯一约束、第一轮独立审计硬化回归（严格 JSON 标量类型/重复键/孤立代理字符、媒体类型前置协商、claim 前静态校验、占位与清理锁错误有界重试、幂等键大小写敏感）、第二轮独立审计回归（F-01～F-11：暂停发料基线、设备状态规则、锁后取时、并发预占快照/取消锁 SQL、库存扩容上限与审计字段、许可静态校验、无 body 严格空体、告警整事务锁重试、真实 MySQL 跨表回滚故障注入、R-01/R-02 冻结口径）；精简 SLA/许可有效期/报表、只读 AI/RAG、可观测性、会话认证已另行落地并有测试；转单、附件、更正、通知中心、其他报表、AI 复核队列与 C-20 等仍属后续阶段。
- **端到端场景（5 个，第一阶段已执行通过）**：正常维修；已接单缺备件（预占失败 → 暂停 → 补货 → 重新预占 → 发料 → 恢复 → 首次进入维修中）；验收返工（重新安全确认与审批 → 新周期）；重复告警；LOTO 阻断 → 补齐 → 重新评估。另有单独测试覆盖 `待审批` 的批准/拒绝（A-01）。
- **金标工单（夹具已建；全量验收与通知断言随完整产品后置）**：10 个（第十轮裁剪：其余 10 个二期待补），带期望的最终状态、安全许可、库存、审计、通知；另有 50 条索引内 AI RAG 问题与留出集泛化评测（夹具在实现前编写）。第一阶段核心闭环验收覆盖 E2E-01~05、A-01、C-01~C-19 与哈希向量，详见验收报告。
- **AI RAG 评测（两组分开）**：A. 50 条索引内问题（约 80% 中文），只用索引内 `confirmed + external_ok` chunk，标准引用必须来自索引内；引用正确率 = 引用集合匹配的题数 ÷ 50，通过标准 ≥ 90%；低依据/无依据转人工 100%。B. 留出集泛化评测（观察项，**第十轮降级：单独报告，不作为一期验收门槛、不阻塞交付**）：从一期合成语料中留出 20% **不建索引**；固定 10 道不可答题（答案只在留出文档）+ 10 道可答对照题（答案在索引内）；指标为无依据识别率、有效回答覆盖率、拒答精确率（观察目标均 ≥ 90%，不可答题 0 编造索引外引用），不计入 50 题分母。另有单独的本机手册检索测试测 `local_only` 文档，不计入 AI 引用正确率。
- **防泄漏**：留出 20% 仅针对一期合成语料，留出文档不进入检索索引、不混入 50 题主指标；问题人工改写。
- **故障注入**：工具/模型超时、429、500、参数错误、无检索结果、备件不足、仅本地片段混入、用户输入粘贴仅本地内容被剔除（可选增强，实现时才测）。
- 评测报告记录：模型名/版本、提示词哈希、语料版本/索引版本、文档/块哈希、评测脚本版本、随机种子、依赖版本、Docker 镜像 digest。

## 7. 技术栈（一期）

- Java：Java 21 LTS、Spring Boot 4.2.1、`spring-boot-starter-webmvc`、MyBatis-Plus 3.5.19（已由 WP2–WP5 落地为四个核心仓储的 MyBatis-Plus Mapper + XML 实现，JdbcTemplate 仓储已移除）、`spring-boot-starter-security`（Spring Security 7.2.1：服务端会话 Cookie、Header-only CSRF、方法安全；JWT 类与 OAuth2 Resource Server 已退役）、MySQL 8.4 LTS、Flyway 12.11.0、springdoc-openapi 3.3.0（第一阶段用静态 `openapi/equipops-v1.yaml` 与契约校验）、Actuator + Micrometer、Paho MQTT v3 1.2.5、Testcontainers MySQL 2.0.5、Maven 3.9.16；Apache Tika 与 ZXing 属后续附件/条码能力，当前 `backend/pom.xml` 未引入。
- 前端：Vue 3.5.47 + Vite 7.3.8 + TypeScript + Element Plus 2.14.10（电脑端）+ Vant 4.10.2（H5）+ ECharts 6.1.0 + Axios 1.22.0。
- Python：Python 3.12 + FastAPI 0.168.3 + LangChain 1.7.0（单次编排）+ Uvicorn 0.58.0 + Pydantic 2.14.4 + SQLite FTS5；测试 pytest 9.2.0、httpx 0.29.0。
- 部署：Docker Compose（演示栈已落地，VM 实测 Docker 29.9.2 + Compose v5.6.1）+ Nginx 1.27 同源静态与 `/api`、`/ws` 反向代理、安全头与无查询串访问日志（演示 `frontend/nginx.conf` 为 HTTP 80，生产 TLS 入口示例见 `frontend/nginx.prod.conf.example`：TLS 1.2/1.3、HSTS、CSP `connect-src` 收紧到 `wss://<host>`、转发 Cookie/Origin/Upgrade）；MySQL 8.4、Mosquitto 2、`eclipse-temurin:21-jre-noble`、`node:22-alpine`、`maven:3.9-eclipse-temurin-21`、`python:3.12-alpine` 均为多阶段构建；目标 2C4G 部署并设置内存上限（Compose 常驻容器 `limits.memory` 合计 2560 MB，实测运行态约 704 MiB）；生产证书实际部署、MQTT 认证与 TLS、基础镜像 digest 固定及锁文件为后续加固项。
- 以上版本号中，已落地演示栈按上列 tag 消费；部署现状见 [部署设计](deployment.md)。基础镜像 digest 固定与正式项目锁文件仍属后续加固项，生产验收要求以 digest 固定。
- 一期明确不做：Redis、MQ、SSE、向量数据库、RRF/重排、工作流引擎、Spring AI、原生 App、多租户 SaaS（第一阶段冻结口径；第二阶段已追加 MQTT 与 WebSocket 实时大屏，见 [工业数据接入与实时推送](industrial-iot.md)）。

## 8. 许可与数据

- 演示数据全部为合成数据，不使用真实客户/员工数据。
- 可引入有公开许可的样例文档（如 MIT-0 维护样例）和 CC BY-SA 数据集，保留署名并遵守同协议。
- 版权设备手册不重新分发，仅本地参考使用；检索片段中的 `local_only` 内容不进入模型请求；用户粘贴进自由文本的内容在一期未启用输入防泄漏增强时不保证拦截；前端“请勿粘贴版权手册/敏感内容”固定提示当前未实现，列为待补措施。
- 第三方许可与署名记录在 `NOTICE`（仅为摘要）；另维护“许可证据 manifest（不重新分发原文）”：逐文件记录来源 URL/仓库提交号或下载日期、文件名、`file_hash`、许可证原文/链接、作者归属、核验人、核验日期、确认依据、变更历史；`confirmed` 必须关联 manifest 记录。详见 [数据与许可](data-license.md)。

## 9. 编码前放行门（v13 建立，v14 沿用）

> 原则：以下工程资产不在设计文档中凭空生成，也不代表已完成；必须在开始 E2E-01 业务编码前提交并验收。未通过前当前基线是“设计基线 v14”，不是“可编码基线”。每项交付物须注明验收责任人与验收结果。

- **门一 契约与 DDL**：OpenAPI 3.1 作为**唯一机器契约**（路径/查询默认值/枚举/请求响应 schema/DTO/错误 details/幂等头以此为准，文档只补充业务规则并引用它）；可执行 MySQL DDL/迁移，覆盖字段类型、可空、默认值、长度、字符集/排序规则（默认 utf8mb4；第一阶段幂等作用域列按 V2 使用 ascii_bin）、外键与删除策略、唯一/普通/检查约束、生成列、约束失败错误映射、迁移顺序。
- **门二 规范化与哈希向量**：发布 canonicalization 规范（覆盖 `payload_hash`/`request_hash`/`text_hash`/`file_hash`/`excerpt_hash`/`prompt_hash`/`response_hash` 的输入字节与输出格式：64 位小写十六进制 `[0-9a-f]{64}`、UTF-8 无 BOM、十进制精确数字、数组保序、null 保留）与 **≥20 组跨语言 golden vectors**（Java/Python/脚本共用）。
- **门三 依赖与镜像**：提交 Maven BOM/wrapper、前端与 Python 锁文件、依赖兼容性矩阵、基础镜像 digest；未验证前版本一律表述为“目标版本”，移除“冻结栈”暗示。
- **门四 夹具与交付格式**：
  - 种子数据（`scripts/seed`）：3 个车间、设备 10~20 台、四角色演示账号（`DEMO_PASSWORD`）、故障类型、备件目录与期初库存（经 `receive` 流水）；
  - 10 个金标工单（JSONL/DB fixture，含期望状态/安全许可/库存/审计/通知）；
  - 50 条索引内 RAG 题 + 10 不可答 + 10 可答对照留出题（JSONL，含标准答案/标准引用/可接受片段）；
  - `local_only` 夹具、allowlist（含 `title/page/section` 与发布协议）、跨语言 hash vectors；
  - 验收责任：后端负责 DDL/OpenAPI/seed/hash vectors，前端负责契约类型与 Playwright，AI 负责人负责 RAG 题/local_only 夹具/allowlist，测试负责人负责金标与恢复演练；全部随实现前提交评审。
- **门五 部署与运行手册**：部署拓扑与配置矩阵、健康/就绪探针、迁移与回滚流程、备份加密与恢复演练（MySQL/附件/SQLite/allowlist 一致性快照）、日志与审计保留、磁盘满/数据库不可用/Agent 不可用/allowlist 损坏/附件目录故障处置。
- **门六 真实 2C4G 验证**：用真实 2C4G 环境完成启动、迁移、内存峰值、备份恢复、附件补偿与 Agent 不可用演练；同时确认拟纳入正式评测的数据集许可状态。
- 全部门通过后，才可在 README 标为可编码基线并进入 E2E-01 垂直切片。

## 10. 非功能需求与约束（一期，第十轮补充）

- **数据规模假设**：空压机 10~20 台、3 个车间；日工单 ≤ 50、日告警事件 ≤ 200、备件 SKU ≤ 200、单工单附件 ≤ 3 类 × 5 张；审计、库存流水、状态历史保留 ≥ 2 年。
- **性能预算**：普通列表/详情 P95 ≤ 500ms；`/api/work-orders/{id}/advice` P95 ≤ 20s、最坏预算 ≤ 90s（模型 30s × 重试 + 429 退避），Java→Python HTTP 外层超时 120s；在线并发 ≤ 20。
- **可用性与备份**：单实例部署（Docker Compose，2C4G，Compose 常驻容器内存上限合计 2560 MB，与 §7 同口径）；每日备份 MySQL、附件目录（后续实现）、SQLite 索引与 allowlist，RPO ≤ 24h、RTO ≤ 4h；维护窗口停机可接受；定时任务单实例执行。
- **安全**：验收/生产仅 HTTPS；密钥只经环境变量；附件目录不对外暴露路径；密码 ≥8 位含字母和数字、用户名 `^[a-z0-9_]{3,32}$` 小写规范化、登录限流按用户名+IP（10 次/分，超限 429 + `Retry-After`）、失败计数行锁/原子自增、仅同源 CORS、安全响应头（CSP `default-src 'self'`、`X-Content-Type-Options: nosniff`、`X-Frame-Options: DENY`、`Referrer-Policy`）、`/actuator/**` 不对外暴露（仅内网/本地及 health）、`X-Alarm-Key` 用 `ALARM_API_KEY`/`ALARM_API_KEY_PREVIOUS` 轮换 + 常数时间比较 + 限流审计、Python `/advise` 用 `AGENT_INTERNAL_TOKEN`；浏览器凭据使用 HttpOnly 会话 Cookie + Header-only CSRF（`X-XSRF-TOKEN`）+ 业务写 `X-EquipOps-Actor-Id` 身份一致性校验，生产 cookie 强制 `__Host-`/`Secure`；WebSocket 要求会话 Cookie + 精确 Origin 白名单；已知接受风险见 [角色权限矩阵](permissions.md) §3。
- **容量上限**：FTS 索引 ≤ 50MB，超限转二期评估。
- **浏览器支持与基础无障碍（一期）**：桌面端 Chrome/Edge 最近两个版本；H5 Chrome（Android）与 iOS Safari 最近两个版本；页面键盘可操作、表单控件有 label；前端纯文本渲染 AI 输出。

### 本地开发环境
- **开发拓扑**：宿主机（Windows）负责 IDE 编码与单元测试（`mvn test` / `pytest`）。
- 一台 2C4G Linux 虚拟机（或 WSL2）提供 Docker 引擎，运行 Docker Compose 栈（MySQL 8.4、Mosquitto 2、Java 后端、Nginx 前端、Python 模拟器、幂等 seed，见 [部署设计](deployment.md)）；第三阶段加入 Python Agent 容器。
- **集成测试与 E2E**：Testcontainers 使用带 Docker 的 VM 或外部真实 MySQL 8.4；当前全项目 Playwright 共 7 spec / 25 用例，实测基线见 [testing.md](testing.md)（v14 原计划的 5 个 E2E 场景已扩展到 25 用例）。
- 该 VM 同时兼作 2C4G 内存/验收基线：Compose 9 个常驻服务 `limits.memory` 合计 2560 MB（与 §7 同口径），记录启动后实际内存峰值。
- **共享卷**：只读 allowlist（`RAG_ALLOWLIST_FILE`）与附件目录以命名卷/只读挂载同时提供给 Java 与 Python，保证两侧读到同一份 allowlist。
- **配置**：开发用 `.env`（不入库，模板见 `.env.example`）提供 `SPRING_PROFILES_ACTIVE`、`SESSION_COOKIE_NAME`、`CSRF_COOKIE_NAME`、`SESSION_COOKIE_SECURE`、`WS_ALLOWED_ORIGINS`、`VITE_XSRF_COOKIE_NAME`、`VITE_XSRF_HEADER_NAME`、`DEMO_PASSWORD`、`RAG_ALLOWLIST_FILE`、`ATTACHMENT_STORAGE_PATH`、`AGENT_INTERNAL_TOKEN`、`ALARM_API_KEY`、可选 `ALARM_API_KEY_PREVIOUS` 与 MySQL 连接项；不再使用 `JWT_SECRET`/`JWT_SECRET_PREVIOUS`。演示数据由 `scripts/seed` 初始化。
- 开发态可用自签证书或本地 HTTP；验收/生产必须 HTTPS。
- **环境差异**：开发环境与验收环境的差异仅限 HTTPS 证书、镜像 tag（开发可不按 digest，验收按 digest 固定）、日志级别。

## 11. 第十轮范围裁剪（冻结）

- 金标工单由 20 个减为 10 个（其余 10 个二期待补）。
- 留出集泛化评测（10 不可答题 + 10 可答对照）保留为观察报告，不作为一期验收门槛、不阻塞交付。
- 输入防泄漏启发式（最长公共子串 / shingle / 标题指纹）降级为可选增强，不计入一期验收门槛；一期硬闭环 = 检索片段中的 `local_only` 永不进入模型路 + 双层 allowlist 校验 + 任何剔除/失败转人工复核。未实现该增强时 `input_redacted` 恒为 false、不产生 `input_redaction` 复核，且**用户粘贴进自由文本的内容不保证拦截**（权限文档 §3 已列为接受风险；前端固定提示“请勿粘贴版权手册/敏感内容”当前未实现，列为待补措施，当前依赖操作规范与人工复核）。
- 幂等租约接管 fencing 保留（实现仅一处条件更新；删除会重新引入旧请求晚到双写窗口）。
- 其余设计不变；§9 编码前放行门已全部通过，E2E-01 及后续垂直切片均已落地，本条保留为当轮范围裁剪记录。
