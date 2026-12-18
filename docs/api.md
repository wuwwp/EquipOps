# EquipOps API 契约（v3）

> 配套：[设计基线](design.md)、[领域数据模型](domain-model.md)、[角色权限矩阵](permissions.md)、[SLA、通知与报表口径](operations-rules.md)、[测试设计](testing.md)。
> 一期后端：Java（Spring Boot 4.2.1）+ 独立 Python Agent 服务。所有业务接口在 Java；Python 只暴露内部 `/advise`。

## 1. 通用约定

- 前缀：`/api`；JSON UTF-8；时间一律 ISO-8601 UTC（`2026-12-18T09:00:00Z`）；数量用 `decimal`（整数数量也可传 JSON 数字，服务端统一按 decimal 处理，必须 > 0）。
- 认证：除登录、模拟告警接收（`X-Alarm-Key`）、健康检查外，所有接口要求 `Authorization: Bearer <JWT>`。
- 角色权限见 [角色权限矩阵](permissions.md)；角色不允许 → 403；资源不存在或不在数据范围 → 404（不暴露是否存在）。
- 分页：`page`（从 1 开始）、`size`（默认 20，最大 100）；返回 `{items, page, size, total}`。
- 统一错误体：
```json
{ "code": "INVALID_TRANSITION", "message": "工单当前状态不允许该操作", "details": {}, "trace_id": "..." }
```
- HTTP 状态码：未登录/token 无效 401；无权限 403；不存在/越界 404；参数校验 400；状态/并发/幂等/版本冲突 409；登录失败限流 429；成功 200，创建 201。

### 1.1 错误码清单（主要）
`AUTH_INVALID_CREDENTIALS`(401)、`AUTH_ACCOUNT_LOCKED`(429)、`FORBIDDEN`(403)、`NOT_FOUND`(404)、`VALIDATION_ERROR`(400)、`FAULT_TYPE_UNKNOWN`(400)、`FAULT_TYPE_AMBIGUOUS`(400)、`ATTACHMENT_OWNER_MISMATCH`(400)、`IDEMPOTENCY_KEY_REQUIRED`(400)、`IDEMPOTENCY_KEY_CONFLICT`(409)、`IDEMPOTENCY_IN_PROGRESS`(409)、`IDEMPOTENCY_OWNER_LOST`(409)、`INVALID_TRANSITION`(409)、`SAFETY_PERMIT_NOT_RELEASED`(409)、`VERSION_CONFLICT`(409)、`PERMIT_VERSION_CONFLICT`(409)、`INSUFFICIENT_STOCK`(409)、`RESERVATION_EXCEEDED`(409)、`RETURN_EXCEEDED`(409)、`ACTIVE_RESERVATION_ON_CLOSE`(409)、`CONTINUE_CONDITION_NOT_MET`(409)、`SOURCE_EVENT_CONFLICT`(409)、`ALREADY_ACCEPTED`(409)、`WORK_ORDER_NOT_OPEN`(409)。

## 2. 登录与 JWT（本地登录 + 自签 JWT）

- 账号存 `user` 表，密码只存 BCrypt 哈希；演示账号由 `scripts/seed` 读取环境变量 `DEMO_PASSWORD` 初始化。
- `POST /api/auth/login` 校验用户名/密码：成功清零 `failed_login_count`、生成 JWT；失败累加，连续 5 次失败锁定 15 分钟，锁定期返回 429 `AUTH_ACCOUNT_LOCKED` + `Retry-After`；不区分“用户不存在/密码错”，统一 401 `AUTH_INVALID_CREDENTIALS`。
- JWT 由 Java 用 Nimbus `JwtEncoder` 签发，HS256；Spring Security OAuth2 Resource Server 用 Nimbus `JwtDecoder` 校验，不手写过滤器。
  - 密钥：环境变量 `JWT_SECRET`（≥ 32 字节，Base64 或原文按配置约定）；轮换时把新密钥放 `JWT_SECRET`、旧密钥放 `JWT_SECRET_PREVIOUS`（仅验签，可选），旧 token 自然过期（30 分钟）后移除旧密钥。
  - claims：`iss=equipops`、`aud=equipops-api`、`sub=user id`、`username`、`role`、`workshop`（可空）、`iat`、`exp`（30 分钟）。
  - **校验要求**：Resource Server 必须同时校验签名、`exp`（时钟偏移容忍 60 秒）、`iss=equipops`、`aud=equipops-api`；`iss`/`aud` 不匹配、过期、篡改、未知签名一律 401；`role` 映射为 `ROLE_<大写>`。
  - 轮换期间：新 token 用 `JWT_SECRET` 签发；旧 token 用 `JWT_SECRET_PREVIOUS` 仍可验签到过期；移除旧密钥后旧 token 返回 401。
  - 无 refresh token；无服务端登出（客户端丢弃 token）；重新登录获取新 token。
- 演示账号角色（用户名仅为示例，实际由 seed 脚本创建）：操作工、维修工、维修主管、备件员各 1 个。

| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/auth/login` | 公开 | 否（不在幂等范围） | body `{username, password}` → `{access_token, token_type:"Bearer", expires_in:1800, user:{id, username, display_name, role, workshop}}` |
| GET | `/api/auth/me` | 已登录 | — | 当前用户信息 |

## 3. 幂等规则（全写操作，租约 + fencing）

- **要求 `Idempotency-Key` 的接口**：除以下例外外的全部 POST/PUT/PATCH/DELETE：
  - `POST /api/auth/login`（无业务副作用，有登录限流）；
  - `POST /api/integrations/alarms`（以 `(source_type, source_event_id)` 天然幂等）；
  - `POST /api/notifications/{id}/read`、`POST /api/notifications/read-all`（天然幂等）。
- 请求头 `Idempotency-Key`：`[A-Za-z0-9_-]{8,64}`；缺失/格式错 → 400 `IDEMPOTENCY_KEY_REQUIRED`。
- 作用域：`(actor_id, endpoint, Idempotency-Key)`；endpoint = `METHOD + 路由模板`（如 `POST /api/work-orders/{id}/accept`）。
  - JSON 请求：`request_hash = sha256(method + path + 规范化 query + 规范化 JSON body)`（各段按固定顺序用 `\n` 连接）。
  - **multipart 附件上传**：`request_hash = sha256(method + path + owner_type + owner_id + file_sha256 + mime_type + size_bytes)`（原始文件名不参与哈希；`file_sha256` 为上传字节的 SHA-256）。文件先写临时目录 `tmp/{request_hash}.part`；业务事务内校验归属与 `owner_token` fencing，插入 `attachment` 行并写幂等 `completed` 同一事务提交；提交成功后把临时文件移到最终随机路径；事务失败或 `IDEMPOTENCY_OWNER_LOST` 时删除临时/已移动文件；后台每小时清理未被 `attachment` 引用且超过 24 小时的临时/最终文件。
- 行为：
  - 首次请求：插入 `processing` 记录（`owner_token` 随机 128 位、`lease_expires_at = now + 5 分钟`）→ 执行业务 → 业务事务提交时**同一事务**内把记录改为 `completed` 并写响应状态码/body；同 key 同 hash 后续请求直接回放原响应，并带响应头 `Idempotent-Replay: true`。
  - 同 key 不同 hash → 409 `IDEMPOTENCY_KEY_CONFLICT`。
  - 同 key 并发且首个仍在租约内 → 409 `IDEMPOTENCY_IN_PROGRESS`。
  - 租约到期后允许接管（条件更新替换 `owner_token`）；原请求即使仍在执行，在提交业务事务时因为 `owner_token` 不匹配而**整体回滚**并返回 409 `IDEMPOTENCY_OWNER_LOST`（fencing），不会双写；接管后的新请求正常完成。租约默认 5 分钟（大于 AI 调用最大超时 30 秒）。
  - 请求以 4xx/5xx 结束时删除幂等记录，允许同 key 重试。
  - 保留 24 小时（过期后同 key 视为新请求）。
- 涉及库存的写操作（`receive`、`issue`、`return`、`release`、预占）必须同时满足幂等、行锁顺序与数据库条件原子更新，三者缺一不可（见 §6）。
- 安全许可的提交/审批在幂等之外还要求 body 带 `expected_version`（见 4.4）；`/start`、`/continue-repair` 要求 `expected_permit_version`。

## 4. 接口清单

图例：谁 = 允许角色（own = 仅当前负责维修工；scope = 按数据范围）。所有带“幂等”= 要求 `Idempotency-Key`。

### 4.1 扫码、设备与告警
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| GET | `/api/scan/{token}` | 已登录 | — | 根据二维码 token 返回设备基础信息 + 当前活跃停机 + 该设备开放工单摘要；token 无效/撤销 404 |
| GET | `/api/equipment` | 全部 | — | 设备列表（按角色过滤范围；操作工/维修工可看本厂设备基础信息） |
| GET | `/api/equipment/{id}` | 全部 | — | 设备档案 |
| GET | `/api/equipment/{id}/history` | 全部 | — | 设备履历：停机记录、已完成工单摘要、备件更换 |
| POST | `/api/equipment/{id}/simulated-alarms` | 维修主管 | 是 | 后台手动触发模拟告警，body 同 4.2 告警（`source_event_id` 由服务端生成 UUID） |
| POST | `/api/integrations/alarms` | 本机脚本（`X-Alarm-Key`） | 天然幂等 | 模拟告警接收：公网默认关闭；来源限制 + 限流；`source_event_id` 必填 UUID；同 ID 同 hash → 200 原结果；同 ID 不同 hash → 409 `SOURCE_EVENT_CONFLICT` |

告警请求体字段：`equipment_code`、`source_event_id`、`occurred_at`、`alarm_code`（原始设备码，如 `E057`）、`fault_type_code`（标准故障类型 code，可空）、`raw_fault_text`、`temperature_c`、`vibration_mm_s`、`current_a`、`is_downtime`、`priority`（可空）、`title`（可空）。
- **告警建单默认值**：`reporter_id = null`（系统告警，无个人报修人）；`title = 请求 title ?? "{asset_code} {fault_type.name}告警"`；`priority = 请求 priority ?? fault_type.default_priority`；`is_downtime` 取请求值；`source_fault_code = alarm_code`。通知里的“报修人”按 [SLA、通知与报表口径](operations-rules.md) 2.1 告警建单规则取设备所属车间操作工。
- 标准故障类型解析：优先用请求的 `fault_type_code`；未给时由 `alarm_code` 在 `fault_type.aliases` 中查，查不到再用 `raw_fault_text` 的唯一别名映射；映射不到 → 400 `FAULT_TYPE_UNKNOWN`，命中多个 → 400 `FAULT_TYPE_AMBIGUOUS`（带候选 code），**两种情况都不落库、不建单**。
- 处理顺序（同一事务）：解析故障类型 → 落 `equipment_event`（`payload` 保存原始码/原始文本/数值；`source_fault_code = alarm_code`）→ 按唯一规则并入/创建工单 → 停机关联 → 写审计/通知。
- 停机关联规则：先锁设备行；若已有活跃停机 → 不论本次 `is_downtime` 是否勾选，一律关联为 `linked`（若 `occurred_at` 早于 `started_at` 则提前 `started_at`）；若无活跃停机且 `is_downtime=true`（或告警标记停机类）→ 新建停机，本工单为 `primary`；否则不建停机。

### 4.2 工单
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/work-orders` | 操作工、维修工、维修主管 | 是 | 人工报修创建：`{equipment_id, fault_type_code, description, is_downtime, occurred_at?, priority?, title?}`；`fault_type_code` 必填（标准 code，来自下拉列表）；`description` ≤ 500 字符；操作工限本车间设备；服务端生成 `source_event_id`（UUID），同一事务写 `equipment_event(manual_report)` + `work_order_source_event` + 工单（新建或并入），`reporter_id=当前用户`，`title`/`priority` 默认 `"{asset_code} {fault_type.name}"` / `fault_type.default_priority`；返回 201 新建 / 200 并入或重复来源事件（`duplicate`/`merged` 标记 + `work_order_id` + `source_event_id`） |
| GET | `/api/work-orders` | 按数据范围 | — | 过滤：`status`、`equipment_id`、`assigned_to`、`fault_type_code`、`sla_class`、`overdue`、`page/size` |
| GET | `/api/work-orders/{id}` | 按数据范围 | — | 详情：状态时间线、来源事件（含疑似重复）、安全许可版本、维修记录、验收记录、附件、备件预占、AI 运行、通知摘要 |
| POST | `/api/work-orders/{id}/dispatch` | 维修主管 | 是 | `{technician_id}`；`pending_dispatch → assigned`；通知维修工 |
| POST | `/api/work-orders/{id}/accept` | 维修工 own | 是 | `assigned → accepted`；写 `accepted_at`（仅首次）、判定响应 SLA；通知主管；条件更新防并发接单 |
| POST | `/api/work-orders/{id}/transfers` | 维修工 own | 是 | `{reason, to_technician_id?}`；仅 `assigned`/`accepted`；数据库唯一约束保证同工单最多一条 pending |
| POST | `/api/work-orders/{id}/transfers/{transfer_id}/review` | 维修主管 | 是 | `{decision: "approved"|"rejected", to_technician_id?, comment}`；批准后改派、状态回 `assigned`、安全许可新建重置版本（HOLD） |
| POST | `/api/work-orders/{id}/safety-confirmations` | 维修工 own（当前负责人） | 是 | 仅 `accepted`/`returned`；`{expected_version, checks:[{check_code, satisfied, evidence}]}`；锁工单行；生成新许可版本；通知主管（若待审批） |
| POST | `/api/work-orders/{id}/safety-permits/review` | 维修主管 | 是 | 仅 `accepted`/`returned`；`{expected_version, decisions:[{check_code, decision:"approve"|"reject", comment}]}`；锁工单行；生成新许可版本；通知维修工 |
| GET | `/api/work-orders/{id}/safety-permits` | 按数据范围 | — | 许可版本历史 + 每版检查项（提交人/审批人/时间） |
| POST | `/api/work-orders/{id}/start` | 维修工 own | 是 | **开工/返工重新开工**：`accepted → in_progress`（创建 `repair_cycle(cycle_no=1, is_rework=false)`）或 `returned → in_progress`（创建 `cycle_no = 当前最大+1, is_rework=true`）；body `{expected_permit_version}`；锁工单行后校验最新许可版本一致且 `RELEASE`（否则 409 `PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`）；有活跃停机则设备置 `maintenance` |
| POST | `/api/work-orders/{id}/pause` | 维修工 own、维修主管 | 是 | `{reason:"waiting_parts", note?}`；`accepted/in_progress → paused`；**从 `accepted` 进入时必须最新安全许可为 `RELEASE`**，否则 409 `SAFETY_PERMIT_NOT_RELEASED`；写 `work_order_pause` + 工单暂停快照；通知备件员+主管 |
| POST | `/api/work-orders/{id}/continue-repair` | 维修工 own、维修主管 | 是 | `paused → in_progress`；body `{expected_permit_version}`；锁工单行后校验：最新许可版本一致且 `RELEASE`（否则 409 `PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`）、且自本次 `pause_started_at` 以来该工单有 `issue` 流水（否则 409 `CONTINUE_CONDITION_NOT_MET`）；无周期则建 `cycle_no=1`，有周期则累加 `pause_seconds`；通知报修人+主管 |
| PUT | `/api/work-orders/{id}/repair-record` | 维修工 own | 是 | `{cause, measures, test_result, labor_hours}`；仅 `in_progress` 且当前维修周期未提交验收；upsert 当前周期记录 |
| POST | `/api/work-orders/{id}/attachments` | 操作工（报修照片）、维修工 own、维修主管 | 是 | `multipart`：`file`、`owner_type`（`report`/`repair_record`/`acceptance_record`）、`owner_id`；`owner_type=report` 时 `owner_id` 必须等于工单 id；`repair_record`/`acceptance_record` 时 `owner_id` 必须是对应记录且属于本工单（否则 400 `ATTACHMENT_OWNER_MISMATCH`）；jpeg/png/webp ≤5MB，每个归属对象 ≤5 张；返回 `{id, file_name, mime_type, size_bytes}` |
| GET | `/api/attachments/{id}` | 按工单数据范围 | — | 下载/预览附件；越界 404（读取接口，不需要幂等键） |
| POST | `/api/work-orders/{id}/submit-acceptance` | 维修工 own | 是 | `in_progress → pending_acceptance`；要求当前周期 `repair_record` 完整；结束维修周期；写 `first_submitted_at`（首次）、判定解决 SLA；通知报修人 |
| POST | `/api/work-orders/{id}/acceptance` | 操作工（本车间/自己报的） | 是 | `{result:"passed"|"rejected", comment, rework_reason?}`；passed → `pending_close`（无其他停机活跃工单即结束停机、`ended_at`=本时间、设备 `running`；`pending_close` 不算停机活跃工单）；rejected → `returned`（`rework_reason` 必填）并同事务生成新安全许可版本（检查项重置、`HOLD`）；通知主管/维修工 |
| POST | `/api/work-orders/{id}/close` | 维修主管 | 是 | `pending_close → completed`；锁工单行；存在 `active/partially_issued` 预占 → 409 `ACTIVE_RESERVATION_ON_CLOSE`；通知维修工+报修人 |
| POST | `/api/work-orders/{id}/cancel` | 维修主管 | 是 | `{reason}`；仅 `pending_dispatch`/`assigned`/`accepted`/`paused`（且无任何维修周期）；锁设备（关联停机时）→工单→备件→预占；**同一事务**：释放活跃预占剩余 + 对已发料未退数量自动生成 `return` 流水并更新备件/预占（最终预占 `returned`，未发料则 `released`）、关联停机重算/结束、`active_dedup_key` 释放、通知 |
| POST | `/api/work-orders/{id}/merge` | 维修主管 | 是 | `{target_work_order_id, reason}`；合并重复工单：源工单须为开放状态且非 `completed`/`cancelled`，目标工单须开放、同一设备、不能是自己；锁设备→两张工单（按 id 升序）→备件→预占；同一事务：源工单 `cancelled` + `cancel_reason=重复合并` + `merged_into_work_order_id=target`，源工单未完成 `repair_cycle` 以 `end_reason=merged` 结束，来源事件改挂目标工单，预占按 `/cancel` 相同规则释放并自动退库，停机关联置 `merged` 并把目标工单关联到该停机、重算 primary/停机结束，`active_dedup_key` 释放，通知源工单负责人与报修人；返回目标工单摘要 |
| POST | `/api/work-orders/{id}/corrections` | 维修主管 | 是 | 仅 `completed`：`{reason, changes}`；追加 `work_order_correction`，不改原记录 |
| POST | `/api/source-events/{event_row_id}/dedup-review` | 维修主管 | 是 | `{decision:"resolved_merged"|"resolved_separate", comment}`；仅 `pending` 状态可裁决；记录裁决人/时间/意见 + 审计 |

说明：
- 报修创建：如果 `description` 同时命中其他故障类型别名而 `fault_type_code` 明确指向已有开放工单（或原本就命中同 code 开放工单）→ 并入该唯一开放工单并标记 `content_conflict`（pending）；若调用方未给 `fault_type_code`（仅告警或自由文本）且映射不唯一 → 400 `FAULT_TYPE_AMBIGUOUS`，不建单、不写来源事件。
- 报修创建遇到同设备同 `fault_type_code` 开放工单：不新建，写 `equipment_event` + `work_order_source_event`，返回 200 `{merged:true, work_order_id, order_no, dedup_review_status}`；并发创建首个 201、其余 200（`active_dedup_key` 唯一键捕获后查回原单）。
- 重复来源事件：同 `(source_type, source_event_id)` 同 hash → 200 `{duplicate:true, work_order_id}`；不同 hash → 409 `SOURCE_EVENT_CONFLICT`。
- `start`/`continue-repair` 都先锁 `work_order` 行，再读最新安全许可并与 `expected_permit_version` 比较，杜绝“读到旧 RELEASE 后被并发改成 HOLD 仍开工”。

### 4.3 备件
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| GET | `/api/spare-parts` | 备件员、维修主管（完整）；维修工（仅目录字段：id、part_code、name、unit、available_quantity） | — | 库存列表（现有/预占/可用/已发料/已退库/安全库存） |
| GET | `/api/spare-parts/{id}/movements` | 备件员、维修主管 | — | 库存流水 |
| POST | `/api/spare-parts/{id}/receive` | 备件员 | 是 | `{quantity, note?}`；`quantity > 0`；锁备件行，`on_hand += quantity`；写流水+审计；不自动恢复暂停 |
| POST | `/api/work-orders/{id}/reservations` | 维修工 own | 是 | `{part_id, quantity}`；`quantity > 0`；锁工单+备件行；可用不足 → 409 `INSUFFICIENT_STOCK`（不写预占）；成功 201 预占 |
| GET | `/api/work-orders/{id}/reservations` | 操作工（本车间设备 + 自己报的，只读）、维修工 own、维修主管、备件员 | — | 该工单预占及发料/退回/释放情况 |
| POST | `/api/reservations/{id}/issue` | 备件员 | 是 | `{quantity}`；`quantity > 0`；锁工单→备件→预占；条件原子更新；支持部分发料；超出剩余或库存不足 → 409 `RESERVATION_EXCEEDED`/`INSUFFICIENT_STOCK` |
| POST | `/api/reservations/{id}/return` | 备件员 | 是 | `{quantity}`；`quantity > 0`；仅状态 `issued`/`partially_issued`/`released` 且 `issued_quantity > 0`；`quantity <= issued_quantity - returned_quantity` 且备件 `returned_quantity + quantity <= issued_quantity`（否则 409 `RETURN_EXCEEDED`）；全部已发料退回后预占状态 `returned`，否则保持原状态；`on_hand += qty`、`returned += qty`、预占 `returned_quantity += qty` |
| POST | `/api/reservations/{id}/release` | 维修主管 | 是 | 锁工单→备件→预占（全局顺序）；仅 `active`/`partially_issued`；释放剩余预占（`reserved -= 剩余`、`released_quantity += 剩余`、`released`）；已发料不退，走退库（`released → returned` 路径） |

### 4.4 安全许可版本示例
`POST /api/work-orders/{id}/safety-confirmations`（仅 `accepted`/`returned`）：
```json
{
  "expected_version": 0,
  "checks": [
    {"check_code": "loto", "satisfied": true, "evidence": "已断电挂牌并拍照"},
    {"check_code": "energy_isolation", "satisfied": true, "evidence": "压力表归零"},
    {"check_code": "technician_qualified", "satisfied": true, "evidence": "资质有效 2026-12"},
    {"check_code": "work_instruction_approved", "satisfied": true, "evidence": "WI-CP-001 v3"},
    {"check_code": "key_equipment_permit", "satisfied": true, "evidence": "作业票已签"}
  ]
}
```
返回新版本（`version=1`, `result="APPROVAL_REQUIRED"`, 每项检查状态/提交人/时间）。主管调用 `safety-permits/review`（`expected_version: 1`，对 `shutdown_window`、`emergency_work_escalation` 分别 approve/reject）→ 新版本 `version=2`，全部批准时 `result="RELEASE"`。
- `expected_version` 必须是当前最新版本号（首个确认用 0）；不一致 409 `PERMIT_VERSION_CONFLICT`。
- 维修工重新提交安全确认时审批项重置为 `pending`；主管只改被决策的审批项。
- C 类设备（`criticality=C`）：提交只接受 `loto` 一项；返回版本 `risk_level="simplified"`，满足即 `RELEASE`，无需主管审批。
- `start` / `continue-repair` 示例 body：`{"expected_permit_version": 2}`；版本不一致 409 `PERMIT_VERSION_CONFLICT`，版本一致但结果非 `RELEASE` 409 `SAFETY_PERMIT_NOT_RELEASED`。
- `accepted` 状态下未放行就 `pause` → 409 `SAFETY_PERMIT_NOT_RELEASED`。

### 4.5 AI 助手
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/work-orders/{id}/advice` | 维修工 own | 是 | 仅 `in_progress`；请求体 `{query?}`（可选，≤500 字符；省略时用 `work_order.description` 作为检索问题；可选 query 参与幂等 request_hash，JSON body 规范化后计算）；Java 组装只读上下文（设备、工单 `description`、`equipment_event.payload` 白名单字段、历史已完成工单摘要、备件目录可用数量）调用 Python `/advise`；MySQL 事务写 `agent_run`（+必要时 `agent_review`、通知、审计）；返回：`{agent_run_id, status, evidence_label, input_redacted, redacted_fields, causes, steps, part_suggestions, citations, manual_excerpts, review_required}` |
| GET | `/api/agent-reviews` | 维修主管 | — | 复核队列（默认 `status=pending`） |
| POST | `/api/agent-reviews/{id}/review` | 维修主管 | 是 | `{decision:"approved"|"rejected"|"needs_more_evidence", comment}`；通知发起维修工 |
| GET | `/api/agent-runs/{id}` | 维修工 own、维修主管 | — | 单次 AI 运行详情（状态、引用、依据标签、是否剔除输入、模型/语料版本） |

- `agent_run`、`agent_review` 存 MySQL；`rag_*` 只在 Python 侧 SQLite。
- `manual_excerpts` 来自本地 FTS（可含 `local_only`，只在本系统展示）；`citations` 只能来自 `confirmed + external_ok`；`sent_chunk_ids` 落库便于核查。
- 输入防泄漏：Java 把自由文本（`description` ≤500 字、`raw_fault_text` ≤500 字、`query` ≤500 字、历史摘要每条 ≤200 字最多 5 条）传给 Python；Python 在构造 prompt 前与所有 `local_only` chunk 做 20 字符连续重叠检测，命中字段不进入模型上下文并回传 `input_redacted=true`、`redacted_fields`；Java 落库并建 `agent_review(reason=input_redaction)`。
- 状态唯一映射（输入剔除四种组合全部覆盖）：
  - 部分剔除 + 剩余症状文本可调用模型：模型成功 → `succeeded`、`input_redacted=true`、`evidence_label=manual_review_required`；模型失败 → 本地检索有结果 `degraded` / 无结果 `failed`；两种都建 `agent_review(reason=input_redaction)`。
  - 整体剔除（无可发送症状文本）：不调用模型；本地检索有结果 → `degraded`（返回 `manual_excerpts`、无 AI 建议、`evidence_label=manual_review_required`、`review_required=true`）；本地检索无结果或失败 → `failed`（无任何输出、`evidence_label=manual_review_required`、`review_required=true`）；两种都建 `agent_review(reason=input_redaction)`。
  - 未发生输入剔除时：模型成功 → `succeeded`；模型失败但本地检索有结果 → `degraded`（复核 `tool_failure`）；模型失败且本地检索无结果/失败 → `failed`（复核 `tool_failure`）。
  - 复核原因优先级：`input_redaction` > `tool_failure` > `evidence_conflict` > `no_evidence`/`low_evidence`（同一运行只建一条复核）。
  - **通知（冻结）**：只要创建了 `agent_review`（无论 `low_evidence`/`no_evidence`/`evidence_conflict`/`tool_failure`/`input_redaction`），都发一条 `ai_review_required` 通知给维修主管（接收人与 [SLA、通知与报表口径](operations-rules.md) 2.1 一致；不设 dedup_key，由触发它的幂等请求保证不重复）。
  - 以上所有失败/降级返回 HTTP 200（响应体体现 `status`、`evidence_label`、`review_required`）。

### 4.6 通知与报表
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| GET | `/api/notifications` | 已登录（仅自己） | — | `?unread=true`，按时间倒序 |
| POST | `/api/notifications/{id}/read` | 本人 | 天然幂等 | 标记已读 |
| POST | `/api/notifications/read-all` | 本人 | 天然幂等 | 全部已读 |
| GET | `/api/reports/dashboard` | 维修主管 | — | 工作台实时快照（见口径 3.7） |
| GET | `/api/reports/summary?from=&to=` | 维修主管 | — | 一次返回 MTTR、停机、故障排行、备件消耗、SLA 达成率 |
| GET | `/api/reports/sla?from=&to=` | 维修主管 | — | SLA 达成率明细 |
| GET | `/api/reports/spare-consumption?from=&to=` | 维修主管、备件员 | — | 备件净消耗 |

报表口径以 [SLA、通知与报表口径](operations-rules.md) 为准；返回体带 `from`、`to`、`timezone`、`definition` 字段。

## 5. Python Agent 内部接口（仅 Docker 内网，不对公网暴露）

- `GET /health` → `{"status":"ok"}`。
- `POST /advise`：
  - 请求：`{work_order:{id, fault_type_code, description, sla_class}, equipment:{asset_code, equipment_type, workshop}, events:[{occurred_at, alarm_code, source_fault_code, raw_fault_text, temperature_c, ...白名单}], history:[{fault_type_code, cause_summary, measures_summary, test_result_summary}], parts:[{part_code, name, available_quantity}], query}`
  - 处理：
    1. 自由文本长度校验/截断（description/query/raw_fault_text ≤500 字，历史摘要每条 ≤200 字最多 5 条）；
    2. 输入防泄漏：对每个自由文本字段与所有 `local_only` chunk 做规范化后 20 字符连续重叠检测，命中则从模型上下文剔除该字段并记入 `redacted_fields`；若剔除后没有可发送的症状文本 → 不调用模型；
    3. SQLite FTS5 检索两路：本地展示路（可含 `local_only` 的 `manual_excerpts`）；模型路（仅 `confirmed + external_ok` 片段进入 prompt）；
    4. 一次 `ChatOpenAI` 调用（温度 0，超时 30 秒，重试策略见[测试设计](testing.md)）→ 结构化输出。
  - 响应：`{status, evidence_label, input_redacted, redacted_fields[], causes[], steps[], part_suggestions[], citations[{doc_id, title, page, section, chunk_id, text_hash, excerpt}], manual_excerpts[{doc_id, title, page, section, chunk_id, excerpt, license_tag}], model:{name, version}, temperature, corpus_version, prompt_hash, sent_chunk_ids[], error_code}`
  - 失败映射（Python 与 Java 一致，四种输入剔除组合见 4.5）：
    - 模型调用失败（超时/429/500/参数错误/输出不可解析）且本地检索有结果 → `status="degraded"`, `evidence_label="manual_review_required"`；
    - 模型调用失败且本地检索无结果或失败 → `status="failed"`, `evidence_label="manual_review_required"`；
    - 输入被**整体剔除**：不调用模型；本地检索有结果 → `status="degraded"`，本地无结果 → `status="failed"`；均 `input_redacted=true`、`evidence_label="manual_review_required"`；
    - 输入被**部分剔除**且剩余症状文本可调用模型 → 调用模型，成功时 `status="succeeded"` 但 `evidence_label="manual_review_required"`；模型失败时按前两条（本地有结果 `degraded` / 无结果 `failed`）；所有 input_redacted 情况均建 `agent_review(reason=input_redaction)` 并触发 `ai_review_required` 通知维修主管。
  - 安全校验（Java 侧也校验）：`sent_chunk_ids` 与 `citations` 中不得出现 `local_only` 文档的 chunk；`manual_excerpts` 不得进入模型请求；违反则按 `failed`/`tool_failure` 处理并告警。

## 6. 事务与并发约定（实现约束）

- **全局加锁顺序（唯一，所有路径一致）**：`equipment` 行（建单/停机关联/取消/合并时）→ `work_order` 行（涉及多张按 `id` 升序）→ `spare_part` 行（多个按 `id` 升序）→ `spare_part_reservation` 行（多个按 `id` 升序）。**释放、取消、合并、发料、退库、预占、关单全部遵守同一顺序**；需要锁预占但尚未知 `part_id` 时，先无锁读取候选预占的 `part_id` 集合，锁备件行后再锁预占行并复核状态。
- 状态迁移用条件更新：`update work_order set status = ? where id = ? and status = ?`；影响行数 0 → 409（或按唯一键判断为幂等回放）。
- 创建工单：事务内先锁 `equipment` 行 → 插入 `work_order`（`active_dedup_key` 唯一索引）——捕获 `DuplicateKeyException` 后查回开放工单并追加来源事件，返回 200；人工报修同事务写 `equipment_event(manual_report)` 与 `work_order_source_event`。
- 合并（`/merge`）：锁 `equipment` → 源/目标两张 `work_order`（id 升序）→ 备件 → 预占；同一事务内改状态、迁移来源事件、结束未完成周期、释放并自动退库预占、更新停机关联与 primary、释放 `active_dedup_key`。
- 停机：`downtime.active_equipment_id` 生成列唯一索引 + 设备行锁保证每设备一条活跃停机；`downtime_work_order.active_primary_downtime_id` 唯一索引保证每停机一条 primary；并发以先拿到设备行锁者为准；活跃工单集合为空（全部达到 `pending_close`/`completed`/`cancelled`）时停机结束。
- 安全许可：提交/审批/开工/恢复都先锁 `work_order` 行；许可版本用 `(work_order_id, version)` 唯一 + 期望版本校验；许可状态从 `RELEASE` 变 `HOLD` 与开工/恢复互斥。
- 库存：按全局锁顺序加锁 + 条件原子更新（见 [领域数据模型](domain-model.md) 2.4 的 SQL 条件）；事务内校验不变量；并发失败返回 409；发料、退库、释放、取消、合并、关单全部遵守同一顺序。
- 关单：锁工单行后检查是否存在 `active/partially_issued` 预占；预占创建、发料、释放、退库都先锁工单行，因此与关单串行。
- **取消/合并的自动退库**：同一事务中先释放剩余预占（`reserved -= 剩余`、`released_quantity += 剩余`），再对 `issued_quantity - returned_quantity` 自动写 `stock_movement(type=return)` 并更新备件与预占；最终预占 `returned`（无发料则 `released`），不残留 `active/partially_issued`。
- 幂等：`processing` 记录租约 5 分钟 + `owner_token` fencing；业务事务提交时校验 `owner_token` 并写 `completed`，失败整体回滚（`IDEMPOTENCY_OWNER_LOST`）。
- 数据库隔离级别 `READ COMMITTED`（MySQL 8.4）。
- 安全许可/工单状态/库存/审批/裁决/通知/AI 调用都在 `audit_log` 留痕；`trace_id` 贯穿请求日志与审计。
