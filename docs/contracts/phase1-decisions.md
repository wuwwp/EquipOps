# 第一阶段核心契约冻结决策（#01~#05）

> 状态：已冻结（2026-12-19）；2026-12-27 仅同步与现行实现冲突的 `work_order.paused` / `resumed` / `cancelled` 审计字段与取消不自动退库语义，其余决策保持第一阶段冻结口径。适用于第一阶段核心闭环实现与门一/门二/门四资产。
> 基线：`docs/domain-model.md` v14、`docs/api.md` v14、`docs/testing.md` v14、`docs/archive/research/core-architecture.md`。
> 历史口径说明：本文记录第一阶段冻结时点（36 operations / 20 个幂等写 / 无状态 JWT）的决策与审计过程；其中 JWT、`JWT_SECRET`、20 个幂等写等计数属于历史基线，不代表现行实现。现行认证（服务端会话 Cookie + Header-only CSRF + Actor 一致性）、45 operations / 21 个业务幂等写 / 23 个 CSRF 写 / 38 权限码 / 41 业务权限 Handler（2026-12-27 v10 精简重构后）以 [api.md](../api.md)、[permissions.md](../permissions.md)、[session-auth-design.md](../session-auth-design.md) 与 `openapi/equipops-v1.yaml` 为准；日志禁止项中的“JWT”扩展为“原始会话 ID/令牌/密钥”。

## 1. `equipment_type` 建模方式（#01）

采用**独立引用表**：

- 表 `equipment_type(code varchar(32) primary key, name varchar(64) not null)`。
- 种子：`air_compressor` / `空压机`。
- `equipment.equipment_type`、`fault_type.equipment_type`、`work_order.equipment_type` 均设外键引用 `equipment_type.code`，`on update restrict on delete restrict`。
- 上述三列不再重复使用列级 check 枚举。

理由：`domain-model.md` §3 已引用 `equipment_type.code` 约束；引用表统一校验并避免三处重复枚举，后续增加设备类型无需改三张表。

## 2. 规范化 JSON 边界规则（#02）

| 边界 | 冻结规则 | 示例 |
|---|---|---|
| JSON 重复对象键 | 拒绝，按非法输入处理；不得后值覆盖 | `{"a":1,"a":2}` 拒绝；`{"a":1,"b":2}` 接受 |
| 输入开头 UTF-8 BOM | 拒绝，不自动剥离；要求 UTF-8 无 BOM | 字节 `EF BB BF {"a":1}` 拒绝；字符串内部的 U+FEFF 作为普通字符保留 |
| query 空值 | 统一规范化为显式 `key=`；裸 `key` 与 `key=` 等价 | `?b=&a=1&flag` → `a=1&b=&flag=` |

补充冻结：

- 规范化 query 的 key 按 Unicode 码点升序；同名 key 保持原出现顺序。
- key 与 value 均按 RFC 3986 百分号编码（UTF-8，空格为 `%20`，十六进制大写，`A-Za-z0-9-._~` 不编码）。
- 上述规则必须写入 `docs/contracts/canonicalization.md` 并纳入 golden vectors。

## 3. 审计 action 命名与 before/after 结构（#03）

### 3.1 通用约定

- `action` 统一 `domain.action`，小写 snake_case；JSON 字段 snake_case。
- 工单生命周期及工单关联的库存动作：`object_type="work_order"`，`object_id=work_order_id`。
- `spare_part.received`：`object_type="spare_part"`，`object_id=part_id`。
- `auth.login_failed`：`object_type="user"`，用户存在时 `object_id=user.id`，不存在时为 `null`。
- 成功动作审计与业务同事务；`work_order.transition_rejected` 在业务事务回滚后用独立短事务写入。
- `before`/`after` 仅记录结构化业务字段；自由文本字段各截断至 500 字符，发生截断时记录 `truncated_fields`。
- 禁止记录：密码/密码哈希、JWT、`owner_token`、`X-Alarm-Key`、`X-Internal-Token`、任意密钥、附件内容、完整 prompt。

### 3.2 action 与字段集合

库存前后值字段集合固定为：`{on_hand_quantity, reserved_quantity, available_quantity, issued_quantity, returned_quantity}`。

| action | before | after |
|---|---|---|
| `auth.login_failed` | `{}` | `{username, reason, failed_login_count, locked_until}` |
| `alarm.auth_failed` | `{}` | `{reason}`（`object_type="integration"`、`object_id=null`、`actor_id/actor_role=null`；`reason` 仅 `missing_key`/`invalid_key`/`rate_limited`，不记录任何密钥） |
| `work_order.created` | `null` | `{order_no, status, equipment_id, fault_type_code, source_type, reporter_id, priority, is_downtime, downtime_id, downtime_role}` |
| `work_order.merged` | `{work_order_id, status}` | `{order_no, source_event_id, source_type, dedup_review_status, dedup_review_reason}` |
| `work_order.dedup_reviewed` | `{dedup_review_status:"pending"}` | `{dedup_review_status, review_comment}` |
| `work_order.dispatched` | `{status, assigned_to}` | `{status:"assigned", assigned_to, assigned_by, assigned_at}` |
| `work_order.accepted` | `{status, accepted_at}` | `{status:"accepted", accepted_at}` |
| `work_order.safety_confirmed` | `{permit_version, permit_result}` | `{permit_version, permit_result, risk_level, checks:[{check_code, decision}]}` |
| `work_order.safety_reviewed` | `{permit_version, permit_result}` | `{permit_version, permit_result, decisions:[{check_code, decision}], review_comment}` |
| `work_order.start_rejected` | `{status}` | `{attempted_action:"start", expected_from:"accepted/returned", to_status:null, error_code:<原错误码>, expected_permit_version, latest_permit_version, permit_result}`（`object_type="work_order"`、`object_id=work_order_id`；无许可时 `permit_result=null`；仅在许可闸门返回 `SAFETY_PERMIT_NOT_RELEASED`/`PERMIT_VERSION_CONFLICT` 时于业务事务回滚后独立写入） |
| `work_order.started` | `{status}` | `{status:"in_progress", repair_cycle_id, cycle_no, is_rework, permit_version, start_repair_at}` |
| `work_order.paused` | `{status}` | `{status:"paused", paused_from_status, pause_reason, pause_note, pause_started_at, pause_id, parts:[{part_id, part_code, part_name, unit, required_quantity}]}` |
| `work_order.resumed` | `{status:"paused"}` | `{status:"in_progress", pause_id, confirmed_by, conditions_unchanged:true, permit_version, pause_ended_at, cycle_no, pause_seconds, start_repair_at}`，有缺料明细时附 `parts_fulfilled:[{part_id, part_code, required_quantity, issued_quantity}]` |
| `work_order.repair_record_saved` | `null` 或旧记录字段 | `{repair_record_id, repair_cycle_id, cycle_no, cause, measures, test_result, labor_hours}` |
| `work_order.submitted_for_acceptance` | `{status:"in_progress"}` | `{status:"pending_acceptance", repair_cycle_id, submit_acceptance_at, first_submitted_at}` |
| `work_order.acceptance_passed` | `{status:"pending_acceptance"}` | `{status:"pending_close", acceptance_record_id, result:"passed", comment, accepted_acceptance_at, downtime_ended, equipment_status}` |
| `work_order.acceptance_rejected` | `{status:"pending_acceptance"}` | `{status:"returned", acceptance_record_id, result:"rejected", comment, rework_reason, new_permit_version, accepted_acceptance_at, equipment_status}` |
| `work_order.closed` | `{status:"pending_close"}` | `{status:"completed", closed_at, closed_by}` |
| `work_order.cancelled` | `{status}` | `{status:"cancelled", cancel_reason, pause_closed, released_reservation_ids, pending_returns:[{reservation_id, part_id, part_code, part_name, unit, quantity}], downtime_result, equipment_status}` |
| `work_order.transition_rejected` | `{status}` | `{attempted_action, expected_from, to_status:null, error_code:"INVALID_TRANSITION"}` |
| `spare_part.received` | `null` 或库存前值 | `{part_id, quantity, note, movement_id, on_hand_quantity, reserved_quantity, available_quantity, issued_quantity, returned_quantity}` |
| `spare_part.reserved` | 库存前值 | 库存后值 + `{part_id, reservation_id, quantity, reservation_status:"active"}` |
| `spare_part.issued` | 库存前值 + 预占前值 | 库存后值 + `{part_id, reservation_id, quantity, movement_id, reservation_status, reservation_issued_quantity, reservation_returned_quantity, reservation_released_quantity}` |
| `spare_part.returned` | 库存前值 + 预占前值 | 库存后值 + `{part_id, reservation_id, quantity, movement_id, reservation_status, reservation_issued_quantity, reservation_returned_quantity, reservation_released_quantity}` |
| `spare_part.released` | 库存前值 + 预占前值 | 库存后值 + `{part_id, reservation_id, quantity, reservation_released_quantity, reservation_status:"released"}` |

库存前后值固定为 `{on_hand_quantity, reserved_quantity, available_quantity, issued_quantity, returned_quantity}`；预占侧字段（2026-12-21 第二轮审计 F-07 冻结）统一加 `reservation_` 前缀（`reservation_issued_quantity`、`reservation_returned_quantity`、`reservation_released_quantity`、`reservation_status`），不得覆盖同名库存累计字段。

取消工单闭环（第二阶段起）：同事务只对仍有剩余预占的预占写 `spare_part.released` 审计（不写 `spare_part.returned`/自动 `return` 流水），并写一条 `work_order.cancelled` 汇总（after 含 `released_reservation_ids` 与 `pending_returns`，不含 `auto_returned`）；已发未退数量由备件员通过正常退库/待退库任务核销。

## 4. 时间戳更新语义（#04）

| 路径 | `start_repair_at` | `pause_*` / 暂停区间 | `submit_acceptance_at` | `first_submitted_at` | `accepted_acceptance_at` |
|---|---|---|---|---|---|
| `accepted → in_progress`（`/start`） | 写 now | 不动 | 不动 | 不动 | 不动；创建周期 1 |
| `accepted → paused` | 不写 | `pause_started_at=now`，`pause_ended_at=null`，快照覆盖；不建周期 | 不动 | 不动 | 不动 |
| `accepted → paused → continue-repair` | 写 now | 闭合区间：`pause_ended_at=now`、写 `duration_seconds`；保留快照；创建周期 1，`pause_seconds=0` | 不动 | 不动 | 不动 |
| `in_progress → paused` | 保留原值 | 新开暂停区间：`pause_started_at=now`、`pause_ended_at=null`、快照覆盖 | 不动 | 不动 | 不动 |
| `in_progress → paused → continue-repair` | 覆盖写 now | 闭合区间；保留快照；同一周期累加 `pause_seconds += duration_seconds` | 不动 | 不动 | 不动 |
| `in_progress → pending_acceptance` | 保留 | 不动 | 覆盖写 now | 仅首次为 now，之后保留原值 | 不动；周期 `ended_at=now` |
| `pending_acceptance → returned`（rejected） | 保留 | 不动 | 保留 | 保留 | 覆盖写 now；生成新许可版本 `HOLD` |
| `pending_acceptance → pending_close`（passed） | 保留 | 不动 | 保留 | 保留 | 覆盖写 now |
| `returned → in_progress`（返工 `/start`） | 覆盖写 now | 不动 | 保留 | 保留 | 保留；创建 `cycle_no=max+1, is_rework=true, started_at=now, pause_seconds=0` |
| `paused → cancelled` | 保留 | 闭合区间：`pause_ended_at=now`、写 `duration_seconds`；保留最近一次暂停快照 | 保留 | 保留 | 保留 |
| 非暂停状态 → cancelled | 保留 | 不动 | 保留 | 保留 | 保留 |

补充冻结：

- `pause_started_at`、`pause_ended_at`、`paused_from_status`、`pause_reason`、`pause_note` 为“最近一次暂停”快照：恢复/取消后不清空；再次暂停时覆盖并重新将 `pause_ended_at` 置空。
- `first_submitted_at` 永不覆盖；解决 SLA 只认该字段。
- `submit_acceptance_at`、`accepted_acceptance_at` 每次对应操作覆盖为最近一次时间。
- 所有写路径的操作时间 `now` 必须在取得相关行锁之后读取，状态历史、暂停区间、验收/取消/停机时间使用同一锁后时钟；区间时长必须非负（第二轮审计 F-03/R-01，见 §7）。

## 5. 第一阶段工单投影 DTO（#05）

列表 `GET /api/work-orders` 只返回角色裁剪后的基础块；详情 `GET /api/work-orders/{id}` 返回基础块 + 角色可见子块。

| 内容块 | 维修主管 | 操作工（scope） | 维修工（own 或自己报的） | 备件员（领用关联） |
|---|---|---|---|---|
| 基础块 | 全部基础字段 | 全部基础字段 | 全部基础字段 | 子集：`id, order_no, equipment_id, equipment_asset_code, status, fault_type_code, assigned_to, created_at, updated_at` |
| 来源事件 | 全量 | 摘要：`source_type, event_time` | 全量 | 不下发 |
| 安全许可 | 全部版本、检查项、证据、审批人/时间/意见 | 仅当前版本摘要：`version, result, evaluated_at` | 全部版本、检查项、证据、审批人/时间；不含 `review_comment` | 不下发 |
| 维修记录 | 全部周期 + 维修记录 | 不下发 | 全部周期 + 维修记录 | 不下发 |
| 验收记录 | 全部 | 全部 | 全部 | 不下发 |
| 备件预占 | 完整预占、流水、单价/币种 | 仅预占摘要：`id, part_code, name, unit, quantity, issued_quantity, returned_quantity, released_quantity, status` | 完整预占与流水，不含 `unit_price/currency` | 完整预占与流水，含 `unit_price/currency` |

基础块全员字段（备件员除外）：

`id, order_no, equipment_id, equipment_asset_code, equipment_name, workshop, equipment_type, status, fault_type_code, fault_type_name, priority, title, description, is_downtime, reporter_id, assigned_to, assigned_by, assigned_at, accepted_at, start_repair_at, submit_acceptance_at, first_submitted_at, accepted_acceptance_at, closed_at, closed_by, cancel_reason, sla_class, created_at, updated_at`

第一阶段统一不下发：附件、转单、AI 运行/复核、通知摘要、审计原文、`active_dedup_key`、`dedup_key`、密码哈希、token/密钥、幂等记录、SLA 计算字段（`due_response_at`、`due_resolve_at`、`response_sla_result`、`resolve_sla_result`）及 `overdue` 过滤。

状态码口径：

- 未登录/token 无效：401。
- 已登录但接口整体不允许该角色：403（如非主管访问 `/api/audit-logs`、备件员访问 `/api/work-orders/{id}/safety-permits`）。
- 工单不存在、超出数据范围、备件员工单没有预占/流水关联、子资源所属工单不可见：统一 404 `NOT_FOUND`。
- 详情/子资源中因角色不可见的字段块直接不下发，不返回 403。

## 6. 第一轮独立审计硬化决策（2026-12-20）

来源：提交 `def4c0c` 的第一轮独立只读审计（幂等与请求预校验，10 项：P1 5 / P2 4 / P3 1），不改变既有业务规则。

- **统一严格 JSON 请求解析**：所有 JSON 请求入口（含登录、人工报修、模拟/外部告警、来源事件裁决、安全许可、派发/接单/进度/维修记录/验收/关单/取消、库存预占/发料/退库/释放/入库）在 DTO 绑定前做严格原始 JSON 解析并拒绝任意层级重复键；禁止标量强转（如 `100.75`→整数、`"100"`→整数、数字→字符串、字符串→布尔）；未知字段拒绝，缺失必填/显式 `null`（非 OpenAPI nullable）分别拒绝；外部告警在原始 JSON 上先完成重复键检查再绑定 DTO 与构造 payload，禁止重复键后值覆盖。
- **规范化与 query 硬化**：拒绝字符串、对象键、文本与 query 解码结果中的孤立 UTF-16 代理字符（错误类别 `INVALID_ENCODING`，不得替换为 `?`），合法成对代理保留；规范化/哈希统一严格 UTF-8 `REPORT`；query 百分号解码仅接受 ASCII `[0-9A-Fa-f]`，拒绝全角数字；新增 12 组独立固定硬化向量（`hardening-vectors.jsonl`）及对应黄金测试；测试中的请求哈希期望值改为独立硬编码期望或固定向量，不用生产 `HashService` 自验。
- **媒体类型前置协商**：`/api/**` 在 Spring Security 之后（`@Order(-90)`）、进入 Controller 与幂等执行器之前完成协商；`Accept` 与 `application/json` 不兼容 → 406 `NOT_ACCEPTABLE`，带 JSON 请求体的接口 `Content-Type` 非 JSON → 415 `UNSUPPORTED_MEDIA_TYPE`；失败均输出统一 JSON 错误体，不 claim 幂等键、不写业务数据/审计，后续同键合法 JSON 重试正常执行；非法 JSON + 不兼容 Accept 返回确定的 406（非空体/500）；认证优先于媒体协商（未登录的受保护接口仍 401）。OpenAPI 外部告警补 404，并为各操作补充通用 405/406/415/500 响应定义；错误码枚举新增 `NOT_ACCEPTABLE`、`UNSUPPORTED_MEDIA_TYPE`（24→26），`tooling/contract-check` 同步。
- **幂等键大小写敏感（V2 迁移）**：新增 `V2__idempotency_ascii_binary.sql`，不修改已执行基线 `V1__core_schema.sql`；`idempotency_record.endpoint`、`idempotency_key`、`owner_token` 改为 `ascii` 字符集 + `ascii_bin` 排序规则，长度、非空与 `(actor_id, endpoint, idempotency_key)` 唯一索引不变；`Report-0101` 与 `report-0101` 为不同作用域，大小写不同的 `owner_token` 不能完成或清理对方记录；内存实现与 MySQL 行为一致。
- **幂等 claim 前静态校验**：全部 20 个幂等写接口在构造幂等请求与 claim 之前完成正整数路径 ID、路径参数及请求体静态格式/范围/十进制精度校验（复用 Service 校验函数）；新键非法请求 400 且不产生幂等记录，复用已完成成功键再发非法路径 ID/静态请求同样 400，不返回 409 冲突或回放旧响应。
- **幂等执行器与事务配置**：`store.claim` 与带 `owner_token` 条件的失败清理对 MySQL 1213/1205 锁错误各做有界重试（最多重试 2 次、共 3 次尝试）；claim 耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS` 并记录诊断日志；清理删除影响 0 行仍按冻结口径返回 409 `IDEMPOTENCY_OWNER_LOST`（不掩盖为原业务错误）；清理 SQL 在锁错误重试耗尽时不删除记录、保留原 `processing`/`owner_token` 供租约接管或过期清理兜底，并向调用方返回原业务异常/失败结果，同时记录 `outcome` 日志。删除生产 `IdempotencyConfig` 无事务管理器直接执行回退：生产配置缺少 `PlatformTransactionManager` 时启动/创建 bean 失败并给出明确信息，内存 HTTP 测试显式注入 `TestTransactionRunner` 等测试执行器。

## 7. 第二轮独立审计决策（2026-12-21，基于 `d4cf14b`）

来源：提交 `d4cf14b` 的第二轮独立只读审计（状态机/取消/库存/停机切片，11 项：P1 3 / P2 7 / P3 1）及 R-01/R-02/R-03 口径冻结。修复不改变第一阶段对外 operation 数量（36 个）与幂等写接口数量（20 个），错误码 26→27。

- **F-01 暂停恢复发料判定**：`work_order_pause` 新增 `issue_baseline_movement_id`（V3 迁移，回填同工单在暂停开始前最新 `stock_movement.id`；无流水为 0）；暂停在工单行锁内记录当时最新 issue 流水 ID；恢复时比较该工单当前最大 `issue` 流水 ID 是否严格大于基线，不再用 `created_at >= pause_started_at` 的毫秒时间比较。
- **F-02 / R-02 设备状态重算（口径冻结）**：设备状态只根据“活跃停机关联的 `in_progress` 工单”重算：活跃停机且存在关联 `in_progress` → `maintenance`；有活跃停机但无关联 `in_progress` → `down`；无活跃停机 → `running`；`retired` 永不被覆盖。新建停机关联的工单若已在 `in_progress`，关联后立即重算（不再无条件写 `down`）；工单离开 `in_progress` 时仅当其关联活跃停机才重算；未关联停机的 `in_progress` 工单开工/暂停/提交验收/取消不影响 `equipment.status`。停机/工单关联与状态重算统一经 `EquipmentStatusRules` 执行。
- **F-03 锁后取时与时间顺序**：所有写路径（工单进度/验收/取消、许可提交审批、库存入库/预占/发料/退库/释放、建单/告警受理、来源事件处理、登录失败/锁定等）在取得相关行锁后再读取 `clock.instant()`；状态历史、暂停区间、验收/取消/停机时间共用该次操作时间；以 `TimeIntervals` 校验区间非负，不再用 `Math.max(0, ...)` 掩盖负区间。
- **F-04 预占操作并发快照校验**：发料/退库/释放操作在加锁前读取预占快照（状态、`issued_quantity`、`returned_quantity`、`released_quantity`），加锁后若快照已变化则以对应的 409 冲突错误（发料 `RESERVATION_EXCEEDED`、退库 `RETURN_EXCEEDED`、释放 `INVALID_TRANSITION`）失败；同一预占并发部分发料只允许一个成功且只产生一条 `issue` 流水。
- **F-05 取消锁定 SQL 与锁顺序**：取消工单选择开放预占时改为只对预占行加锁（`... FOR UPDATE OF r`），不再联表锁定 `returned` 等未参与取消的预占所关联的 `spare_part`；候选仍按备件 id 升序先锁备件，再按预占 id 升序锁预占，避免反向锁顺序与死锁；备件行锁标记不再被预占快照覆盖。
- **F-06 库存累计列扩容与上限**：新增 `V3__phase1_second_audit_fixes.sql`，将 `spare_part.on_hand_quantity/reserved_quantity/issued_quantity/returned_quantity` 扩为 `DECIMAL(20,2)` 并重建生成列 `available_quantity`；单笔请求上限、流水/预占 `quantity` 仍为 `DECIMAL(12,2)`（最大 `9999999999.99`）；新增累计上限 `MAX_CUMULATIVE_QUANTITY=999999999999999999.99`，行锁内校验目标库存/累计值，超限返回 409 新错误码 `STOCK_LIMIT_EXCEEDED`；错误码总数 26→27，同步 OpenAPI、contract-check 与测试。
- **F-07 库存/预占审计字段去重**：库存审计字段固定为 `on_hand_quantity`、`reserved_quantity`、`available_quantity`、`issued_quantity`、`returned_quantity`；预占侧字段统一为 `reservation_issued_quantity`、`reservation_returned_quantity`、`reservation_released_quantity`（及 `reservation_status`），两者不再互相覆盖；§3.2 已同步。
- **F-08 安全许可静态校验精确化**：安全确认仅接受设备等级要求的阻断项集合，未知 `check_code` 与审批项不得作为确认项；主管审批仅接受最新版本待审批项，未知项与非审批/阻断项拒绝；请求体静态校验在 claim 前完成，复用已完成成功键提交非法 code 也返回 400 `VALIDATION_ERROR`。
- **F-09 无请求体接口严格空体**：`/api/work-orders/{id}/accept`、`/submit-acceptance`、`/close`、`/api/reservations/{id}/release` 只接受空请求体；任何非空原始 body（非法 JSON、重复键、未知字段、合法但不同的 JSON、空白串等）在 claim 前返回 400 `VALIDATION_ERROR`，不产生幂等记录或副作用；这 4 个接口的幂等请求体固定为 `null`，同键同空体重放、不同键正常执行。
- **F-10 告警外部接口整事务锁重试**：抽取共享 `TransactionLockRetry`（捕获 MySQL 1213/1205，整事务回滚后最多重试 2 次、共 3 次尝试），外部告警 `POST /api/integrations/alarms` 复用该策略；重试耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS`（不新增错误码），不再直接 500。
- **F-11 跨表回滚真实 MySQL 测试**：新增 3 个真实 MySQL 故障注入测试：取消自动退库后停机主工单提升失败、验收拒绝写新许可后幂等完成所有权丢失、开工建周期后幂等所有权丢失；断言业务表、预占/流水、许可/周期/审计跨表整体回滚。
- **R-01 停机开始时间非负口径**：停机有效开始时间 = `min(occurred_at, 加锁后的操作时间 now)`；创建停机与活跃停机回拨均使用该值，禁止写入未来 `started_at`，保留 `[now-24h, ...]` 下限校验，立即取消/验收不会形成负区间。
- **R-03 契约外决策记录**：`primary` 仅在原 `primary` 工单被取消时提升/改派，验收通过不改变 `primary`/`linked` 关系；预占/流水不保存价格或币种快照，报表/响应中的价格与币种读取 `spare_part` 主表当前值。

## 8. 第三轮独立审计决策（2026-12-21，基于 `709406e`）

来源：提交 `709406e` 的第三轮独立只读审计（11 项：P1 3 / P2 6 / P3 2）。不改变冻结口径 R-01/R-02/R-03，不修改 V1/V2/V3 迁移；历史数据修复新增 V4/V5/V6 迁移；对外 operation 数量（36）与幂等写接口数量（20）不变，错误码仍为 27 个。

- **P1-01 媒体协商合并解析与 JSON 输出**：`ApiMediaTypeFilter` 合并解析全部 `Accept` 头（`getHeaders`，非单个 `getHeader`），按 RFC 9110 媒体范围优先级（精确 `application/json` > `application/*` > `*/*`）确定质量值；非法媒体范围/非法 q 值、`application/json;q=0, */*;q=1`、重复头中任一非法值均 406 `NOT_ACCEPTABLE`；q=0 的精确范围压过通配符。协商通过后在下游请求包装中把 `Accept` 固定为 `application/json`，保证 `/api/**` 写响应明确以 `application/json` 输出，不会在事务提交后才由 MVC 产生 406。
- **P1-02 整事务重试复用首次预占快照**：发料/退库/释放的首次无锁预占快照属于单次逻辑命令（请求内 `ReservationSnapshotHolder`，无跨请求共享状态），在 MySQL 1213/1205 整事务回滚重试间复用而不每轮重读；每轮重试仍重新获取 `work_order → spare_part → reservation` 锁并与首次快照比对，保持 owner token fencing 与整事务回滚。并发同预占操作只允许一个成功，顺序两次部分发料仍均成功。
- **P1-03 暂停基线审计证据重建（V4）**：新增 `V4__phase1_third_audit_pause_baseline.sql`，不再依赖 `started_at`/`created_at` 时间比较：优先使用 `audit_log` 中 `work_order.paused` 的 `after.pause_id`、`spare_part.issued` 的 `after.movement_id` 及 `audit_log.id` 顺序重建历史 `work_order_pause.issue_baseline_movement_id`。可靠条件为暂停审计行唯一且该工单全部 `issue` 流水各匹配唯一一条审计行；不依赖时间戳可正确处理锁等待导致的时间倒序与同毫秒暂停后发料。无法可靠还原时（含开放暂停）保守回退为该工单当前最大 `issue` 流水 ID（无流水为 0），开放暂停必须等待新的更大 ID 发料才能恢复，不得静默放行。
- **P2-01 取消锁阶段与锁后取时**：`/cancel` 拆分锁定阶段与执行阶段，锁顺序保持 `设备 → work_order → spare_part（id 升序）→ spare_part_reservation（id 升序）→ 打开的暂停 → 活跃停机`，取得全部相关备件/预占/停机锁后再统一读取 `now`；取消闭包通过 prepare/execute 两段使用同一锁后时间。
- **P2-02 状态历史负区间约束（V5）**：关闭状态历史 SQL 增加 `entered_at <= now` 条件并断言恰好更新 1 行，否则抛错回滚整个状态迁移事务；`V5__phase1_third_audit_status_history_interval.sql` 先将存量 `left_at < entered_at` 修正为 `left_at = entered_at`，再增加 `chk_wo_status_history_non_negative` 约束（`left_at is null or left_at >= entered_at`）；同毫秒零时长区间合法。
- **P2-03 事件窗口锁后复核**：人工报修、外部告警、模拟告警在取得设备行锁后用最终操作时间 `now` 重新校验事件窗口 `[now-24h, now+5min]`；人工报修缺省 `occurred_at` 统一采用锁后最终 `now`；等待后超窗返回 400 `EVENT_TIME_OUT_OF_RANGE`，不写业务表/来源事件/停机/审计/幂等记录（失败清理）。
- **P2-04 旧版未来停机升级（V6）**：新增 `V6__phase1_third_audit_downtime_interval.sql`，将 `started_at > created_at` 的存量未来停机校正为 `started_at = created_at`，对已结束异常区间校正 `ended_at = greatest(ended_at, started_at)`；不改写 `equipment_event` / `work_order_source_event` 中来源事件的 `occurred_at`。升级后立即取消或验收通过可正常结束停机且区间非负。
- **P2-05 验收设备状态边界（R-02 补充）**：验收通过仅在当前工单确实关联该设备活跃停机时才重算 `equipment.status`；未关联时 `equipment.status` 与 `updated_at` 均保持不变（`down`/`maintenance`/`running`/`retired` 四态均如此）。
- **P2-06 安全许可 claim 前预检与输入枚举拆分**：安全确认在 claim 前按工单 `sla_class` 校验阻断项集合完整性（A/B 五项完整集合，C 仅 `loto`，且不含审批项）；主管审批在 claim 前对 `latest.version == expected_version` 且 `risk_level=full` 的最新版本中已批准/已拒绝项重复审批返回 400 `VALIDATION_ERROR`，保留原成功请求的精确幂等重放（版本已变化时跳过无锁预检）与锁内权威复核。OpenAPI 将输入枚举拆分为 `SafetyBlockingCheckCode`（5 个阻断项）与 `SafetyApprovalCheckCode`（2 个审批项），`PermitCheckCode` 仍用于输出/历史；无锁预检仅作快速拒绝，锁内校验为最终权威。
- **P3-01 无 body 接口原始空体**：`accept`/`submit-acceptance`/`close`/`release` 四个接口在媒体过滤器中跳过 415 Content-Type 校验，在 Controller 中按原始字节判空：无论缺失 Content-Type、`text/plain` 或 `application/json`，任何非空字节（含空白字节）在 claim 前返回 400 `VALIDATION_ERROR`，不产生幂等记录/业务副作用；合法空体幂等请求体保持 `null`。JSON-body 接口的 415 规则不变。
- **P3-02 库存累计上限判定顺序**：预占先校验目标 `reserved_quantity` 是否超过累计上限，再检查可用库存：合法最大库存值下再增加 0.01 返回 409 `STOCK_LIMIT_EXCEEDED`；普通库存不足仍返回 409 `INSUFFICIENT_STOCK`；测试夹具全部替换为 `DECIMAL(20,2)` 合法值。

## 9. 第四轮独立审计决策（2026-12-21，基于 `d712c76`）

来源：提交 `d712c76` 的第四轮独立只读审计（9 项：P1 3 / P2 4 / P3 2）。不改变冻结口径 R-01/R-02/R-03，不修改 V1/V2/V3 迁移；V4 尚未推送发布，直接修正其异常审计 ID 处理（不新增 V7）；对外 operation 数量（36）、幂等写接口数量（20）与错误码（27）不变。

- **P1-01 媒体过滤路径语义与 MVC 一致 + JSON 输出**：`ApiMediaTypeFilter` 改用 `ServletRequestPathUtils.parse` 得到的应用相对 `RequestPath`（去除 context path、逐段解码）与 `PathPattern` 匹配 `/api/**`、JSON 请求体路由与无 body 路由，非根 context-path 及合法百分号编码路径段与 MVC 路由语义一致；媒体过滤、无 body 路由判断与 MVC 路由统一。所有成功 JSON 响应由 `JsonContentTypeAdvice` 显式设置 `application/json`（并继续在协商通过后把下游 `Accept` 固定为 `application/json`），不出现事务提交后才由 MVC 产生 406；不兼容 `Accept` → 406、非 JSON `Content-Type` → 415 均在 claim 前且无业务/审计/幂等变化。
- **P1-02 首次预占快照前置到 claim 之前**：发料/退库/释放完成静态请求校验后、进入可能阻塞的幂等 claim 之前固化首次无锁预占快照（`InventoryService.captureReservationSnapshot`，读取锁错误有界重试）；已完成成功键仍由幂等 claim 优先重放（重放响应不受后续进度影响）；业务事务每轮重试仍重新加锁并与同一快照比对，不引入跨请求共享状态。并发（含阻塞在 claim/1205/1213 重试、业务锁阶段注入 1205/1213）同一预占只允许一个成功且只产生一条流水/一条成功审计；退库/释放与发料/释放交错同样冲突；顺序两次部分发料仍均成功。
- **P1-03 无 body 接口原始流判空前置到过滤器**：`accept`/`submit-acceptance`/`close`/`release` 四个接口在过滤器（MVC 参数绑定与 multipart 解析之前）检查原始请求流：已知 `Content-Length > 0` 直接 400 `VALIDATION_ERROR`；长度未知/chunked 读取原始流判断是否存在字节；确认空体后包装请求使下游看到真正空体（长度 0、空流、移除 chunked 标记），幂等请求体保持 `null`。覆盖表单（含解析为空参数集合的 `&`/`=`）、合法 multipart 与空文件 part、非法 multipart/Content-Type、chunked 非空与真正零字节体；非空一律 400 且零 claim、无业务/审计变化。
- **P2-01 Accept 逐头严格解析与完整合法性**：逐个头值调用 `MediaType.parseMediaTypes` 后再合并（不再逗号拼接，跨头未闭合引号无法绕过）；检查重复 q、非法 q（RFC 9110 0..1 且最多三位小数）、带非 q 媒体参数的范围不匹配纯 `application/json` 表示（不能覆盖普通 JSON 的 `q=0` 或单独通过）、与 MVC 一致的超过 50 个媒体范围限制；保留精确 `q=0` 压过通配符；所有失败路径 406 且零 claim、零业务副作用。
- **P2-02 V4 异常审计 ID 严格校验**：V4 在未发布前直接修正：`pause_id`/`movement_id` 必须是 JSON 整数（`json_type = 'INTEGER'`）且在 `[1, 9223372036854775807]`；拒绝 JSON null、字符串（含 `"1001abc"` 这类带数字前缀）、浮点、负数与超范围值，非法值不参与匹配、不触发 MySQL 8.4 严格模式转换错误，统一进入最大 issue 流水 ID 的保守回退。`PauseBaselineMigrationUpgradeTest` 拆分覆盖仅缺暂停审计、仅缺发料审计、重复暂停审计、重复发料审计、各异常 ID 类型、V3→最新与 V2→最新升级；开放暂停回退后在新的更大 ID 发料前 `/continue-repair` 返回 409 `CONTINUE_CONDITION_NOT_MET`，新发料后才可恢复。
- **P2-03 事件窗口最终取时**：人工报修、外部告警、模拟告警在取得设备行锁以及并入已有开放工单时的 `work_order` 行锁后，再确定最终操作时间 `now` 并重新校验事件窗口 `[now-24h, now+5min]`；人工报修缺省 `occurred_at` 使用最终 `now`；校验通过后才写来源事件、停机与审计；保持 `equipment → work_order` 锁顺序；等待导致超窗返回 400 `EVENT_TIME_OUT_OF_RANGE`，所有业务表与幂等记录无变化。
- **P2-04 安全许可预检数据范围**：`validateConfirmationRequest` 传入当前 actor，仅当工单存在且当前维修工为受派人（`assigned_to` 匹配）时才按 `sla_class` 校验阻断项集合；不存在或范围外工单不因响应差异暴露存在性或 A/B/C 等级，统一由既有锁内路径返回 404（无业务/许可/审计副作用）；保留本人错误集合 claim 前 400、已完成成功键精确重放与锁内最终复核。
- **P3-01 V6 结束时间校正独立验证**：真实 MySQL 升级测试新增“仅 `ended_at < started_at`（`started_at` 正常）”与“第一次校正后仍 `ended_at < started_at`”的历史停机记录，断言升级后 `ended_at` 精确等于校正后的 `started_at`，独立验证 V6 第二条校正 SQL 且区间非负。
- **P3-02 安全许可预检测试矩阵补齐**：C 类非法/多余检查项与已拒绝审批项重复审批分别使用新键和已完成成功键，断言 400、claim 次数不增加、原成功记录/许可版本/审计不变，且原请求仍精确幂等重放。

## 10. 第五轮审计关闭确认修复决策（2026-12-21，基于 `f0f4a39`）

来源：第四轮修复关闭确认复审（4 项 P2 / 3 项 P3）。不改变冻结口径 R-01/R-02/R-03，不修改 V1/V2/V3/V4/V5/V6 迁移；对外 operation 数量（36）、幂等写接口数量（20）、JSON 请求体路由数量（18）与错误码（27）不变；不修改验收报告。

- **P2-01 Accept 原始语法严格校验**：`ApiMediaTypeFilter` 在 Spring `MediaType.parseMediaTypes` 归一化之前对每个原始 `Accept` 头执行 RFC 9110 严格语法校验：媒体范围 `type/subtype` 只允许 `*/*`、`type/*` 与具体类型，禁止裸 `*` 及其他通配形式；q 参数必须是无引号 qvalue token（`0` 或 `1` 最多三位小数），拒绝引号包裹（含引号内空白如 `q=" 1 "`、`q="1"`、`q="0.5"`）、反斜杠/转义 q、重复 q 与非法精度/数值；非 q 参数仍允许 token 或 quoted-string；保留逐头解析、非 q 参数范围不匹配纯 JSON、50 个媒体范围上限与精确 `q=0` 压过通配符规则。任一非法范围或非法头值（含与合法 JSON 范围混合）返回 406 `NOT_ACCEPTABLE`，零 claim、业务/审计/幂等无变化，同键改合法头重试真正执行。
- **P2-02 维修记录 PUT 路由与过滤器登记一致**：`ApiMediaTypeFilter` 的 JSON 请求体路由 `PUT /api/work-orders/{id}/repair-record` 由错误的 POST 改为 PUT，并把 `/api/source-events/{event_row_id}/dedup-review` 路径变量名与 OpenAPI 对齐；新增自动化一致性测试从 OpenAPI 提取全部带 `requestBody` 且 content 含 `application/json` 的 operation，与过滤器登记的方法+路径逐项比对（18/18）。根路径、非根 context-path 与合法编码 ID 的 `PUT /api/work-orders/{id}/repair-record` 在空体且 `Content-Type: text/plain`/非 JSON 时返回 415 `UNSUPPORTED_MEDIA_TYPE`、零 claim、业务/审计不变，同键合法 JSON 重试真正执行。
- **P2-03 预占快照缺失状态与幂等优先级**：`ReservationSnapshotHolder` 显式区分“尚未读取”“已读取但预占不存在”“已读取且存在”（`NOT_CAPTURED`/`MISSING`/`PRESENT`）；`InventoryService.captureReservationSnapshot` 在 claim 前读取预占，不存在时只记录缺失状态不再抛 404；`ReservationStockOperation` 获得幂等执行权后才把缺失快照转为 404 `NOT_FOUND`（失败清理删除 processing 记录，无残留），保持 claim 前读取与 1213/1205 重试复用首次快照。已完成成功键的不同请求哈希冲突仍由幂等执行器优先返回 409 `IDEMPOTENCY_KEY_CONFLICT`，成功键同哈希原请求精确重放；新键操作不存在正整数预占 ID 返回 404 且无残留幂等记录；issue/return/release 分别覆盖，原 C-03 并发、1205/1213 重试与顺序部分发料测试保持通过。
- **P2-04 无 body 接口零字节屏蔽 Content-Type**：`EmptyBodyRequestWrapper` 在确认原始请求为零字节后同时屏蔽 `Content-Type`：`getContentType()` 返回 `null`，`getHeader("Content-Type")` 返回 `null`，`getHeaders("Content-Type")` 返回空枚举，避免下游 multipart 解析或媒体类型/charset 解析把空体变成 415/500。四个无 body 接口交叉覆盖 `Content-Length: 0` 与 chunked 零字节 × `multipart/form-data`（无 boundary）、非法 `Content-Type`、非法 charset，均按合法空体 200 成功、幂等请求体哈希为 `null`、同键精确重放；原有非空表单/multipart/chunked 拒绝测试保持 400 零 claim。
- **P3-01 唯一键冲突回查分支单一最终时间**：`IntakeService` 在 `active_dedup_key` 唯一键冲突后重新锁定已有开放工单，以最终锁后 `now` 再校验事件窗口并统一用于来源事件、停机/关联与合并审计；同时把此前写入的 `equipment_event` 的 `occurred_at`（缺省时间场景改为最终 `now`；显式 `occurred_at` 保持不变）、`received_at`、`created_at` 同步为该最终时间（`IntakeRepository.updateEquipmentEventTimes`），使整次受理最终只使用一套锁后时间；保持 `equipment → work_order` 锁顺序、R-01 有效停机开始时间与事件窗口最终复核。`IntakeServiceTest` 在唯一键冲突模拟中推进时钟，断言设备事件、来源事件、停机/关联与审计/write 时间全部一致为最终时间，并补充真正并入已有开放工单时缺省 `occurred_at` 在工单锁等待后使用最终时间的用例。
- **P3-02 重复发料审计保守回退测试可区分**：`PauseBaselineMigrationUpgradeTest` 重复发料审计场景改为先插入暂停审计、再插入两条 `movement_id=2001` 的重复发料审计，使错误的“忽略重复直接正常重建”得到 0、正确的保守回退得到 2001；断言基线为 2001。
- **P3-03 文档区分真实 MySQL 与内存 HTTP/单元测试**：`docs/testing.md` §1/§6.15/§9/§10 明确：只有使用 `@Testcontainers` + `MySQLContainer("mysql:8.4")` 的 16 个测试类属于真实 MySQL 验证；`*HttpIntegrationTest` 使用 `@SpringBootTest(RANDOM_PORT)` + 内存仓储 + `TestTransactionRunner`，不属于真实 MySQL 验证，不得表述为 MySQL 实库通过；验收报告由验收方修订，本轮不修改。