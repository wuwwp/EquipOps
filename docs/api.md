# EquipOps API 契约（v1）

> 配套：[设计基线](design.md)、[领域数据模型](domain-model.md)、[角色权限矩阵](permissions.md)、[SLA、通知与报表口径](operations-rules.md)、[测试设计](testing.md)。
> 一期后端：Java（Spring Boot 4.2.1）+ 独立 Python Agent 服务。所有业务接口在 Java；Python 只暴露内部 `/advise`。

## 1. 通用约定

- 前缀：`/api`；JSON UTF-8；时间一律 ISO-8601 UTC（`2026-12-18T09:00:00Z`）；数量整数（允许小数数量的备件用字符串小数或数字，统一 `decimal`）。
- 认证：除登录、模拟告警接收（`X-Alarm-Key`）、健康检查外，所有接口要求 `Authorization: Bearer <JWT>`。
- 角色权限见 [角色权限矩阵](permissions.md)；角色不允许 → 403；资源不存在或不在数据范围 → 404（不暴露是否存在）。
- 分页：`page`（从 1 开始）、`size`（默认 20，最大 100）；返回 `{items, page, size, total}`。
- 统一错误体：
```json
{ "code": "INVALID_TRANSITION", "message": "工单当前状态不允许该操作", "details": {}, "trace_id": "..." }
```
- HTTP 状态码：未登录/token 无效 401；无权限 403；不存在/越界 404；参数校验 400；状态/并发/幂等冲突 409；登录失败限流 429；成功 200，创建 201。

### 1.1 错误码清单（主要）
`AUTH_INVALID_CREDENTIALS`(401)、`AUTH_ACCOUNT_LOCKED`(429)、`FORBIDDEN`(403)、`NOT_FOUND`(404)、`VALIDATION_ERROR`(400)、`IDEMPOTENCY_KEY_REQUIRED`(400)、`IDEMPOTENCY_KEY_CONFLICT`(409)、`IDEMPOTENCY_IN_PROGRESS`(409)、`INVALID_TRANSITION`(409)、`VERSION_CONFLICT`(409)、`PERMIT_VERSION_CONFLICT`(409)、`INSUFFICIENT_STOCK`(409)、`RESERVATION_EXCEEDED`(409)、`ACTIVE_RESERVATION_ON_CLOSE`(409)、`CONTINUE_CONDITION_NOT_MET`(409)、`SOURCE_EVENT_CONFLICT`(409)、`ALREADY_ACCEPTED`(409)、`WORK_ORDER_NOT_OPEN`(409)。

## 2. 登录与 JWT（本地登录 + 自签 JWT）

- 账号存 `user` 表，密码只存 BCrypt 哈希；演示账号由 `scripts/seed` 读取环境变量 `DEMO_PASSWORD` 初始化。
- `POST /api/auth/login` 校验用户名/密码：成功清零 `failed_login_count`、生成 JWT；失败累加，连续 5 次失败锁定 15 分钟，锁定期返回 429 `AUTH_ACCOUNT_LOCKED` + `Retry-After`；不区分“用户不存在/密码错”，统一 401 `AUTH_INVALID_CREDENTIALS`。
- JWT 由 Java 用 Nimbus `JwtEncoder` 签发，HS256；Spring Security OAuth2 Resource Server 用 Nimbus `JwtDecoder` 校验，不手写过滤器。
  - 密钥：环境变量 `JWT_SECRET`（≥ 32 字节）；轮换时把新密钥放 `JWT_SECRET`、旧密钥放 `JWT_SECRET_PREVIOUS`（仅验签，可选），旧 token 自然过期（30 分钟）后移除旧密钥。
  - claims：`iss=equipops`、`aud=equipops-api`、`sub=user id`、`username`、`role`、`workshop`（可空）、`iat`、`exp`（30 分钟）。
  - 无 refresh token；无服务端登出（客户端丢弃 token）；重新登录获取新 token。
- 演示账号角色（用户名仅为示例，实际由 seed 脚本创建）：操作工、维修工、维修主管、备件员各 1 个。

| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/auth/login` | 公开 | 否（不在幂等范围） | body `{username, password}` → `{access_token, token_type:"Bearer", expires_in:1800, user:{id, username, display_name, role, workshop}}` |
| GET | `/api/auth/me` | 已登录 | — | 当前用户信息 |

## 3. 幂等规则（全写操作）

- **要求 `Idempotency-Key` 的接口**：除以下例外外的全部 POST/PUT/PATCH/DELETE：
  - `POST /api/auth/login`（无业务副作用，有登录限流）；
  - `POST /api/integrations/alarms`（以 `(source_type, source_event_id)` 天然幂等）；
  - `POST /api/notifications/{id}/read`、`POST /api/notifications/read-all`（天然幂等）。
- 请求头 `Idempotency-Key`：`[A-Za-z0-9_-]{8,64}`；缺失/格式错 → 400 `IDEMPOTENCY_KEY_REQUIRED`。
- 作用域：`(actor_id, endpoint, Idempotency-Key)`；endpoint = `METHOD + 路由模板`（如 `POST /api/work-orders/{id}/accept`）；`request_hash = sha256(method + path + 规范化 query + 规范化 JSON body)`。
- 行为：
  - 首次请求：写入 `processing` 记录 → 执行业务 → 2xx 时写 `completed` + 响应状态码/body；同 key 同 hash 后续请求直接回放原响应，并带响应头 `Idempotent-Replay: true`。
  - 同 key 不同 hash → 409 `IDEMPOTENCY_KEY_CONFLICT`。
  - 同 key 并发且首个仍在处理中 → 409 `IDEMPOTENCY_IN_PROGRESS`；`processing` 超过 60 秒视为失效可重新占用。
  - 请求以 4xx/5xx 结束时删除幂等记录，允许同 key 重试。
  - 保留 24 小时（过期后同 key 视为新请求）。
- 涉及库存的写操作（`receive`、`issue`、`return`、`release`、预占）必须同时满足幂等与数据库条件原子更新，二者缺一不可。
- 安全许可的提交/审批在幂等之外还要求 body 带 `expected_version`（见 4.4）。

## 4. 接口清单

图例：谁 = 允许角色（own = 仅当前负责维修工；scope = 按数据范围）。所有带“幂等”= 要求 `Idempotency-Key`。

### 4.1 扫码与设备
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| GET | `/api/scan/{token}` | 已登录 | — | 根据二维码 token 返回设备基础信息 + 当前活跃停机 + 该设备开放工单摘要；token 无效/撤销 404 |
| GET | `/api/equipment` | 全部 | — | 设备列表（按角色过滤范围；操作工/维修工可看本厂设备基础信息） |
| GET | `/api/equipment/{id}` | 全部 | — | 设备档案 |
| GET | `/api/equipment/{id}/history` | 全部 | — | 设备履历：停机记录、已完成工单摘要、备件更换 |
| POST | `/api/equipment/{id}/simulated-alarms` | 维修主管 | 是 | 后台手动触发模拟告警，body 同 4.2 告警（`source_event_id` 由服务端生成 UUID） |
| POST | `/api/integrations/alarms` | 本机脚本（`X-Alarm-Key`） | 天然幂等 | 模拟告警接收：公网默认关闭；来源限制 + 限流；`source_event_id` 必填 UUID；同 ID 同 hash → 200 原结果；同 ID 不同 hash → 409 `SOURCE_EVENT_CONFLICT` |

告警请求体字段：`equipment_code`、`source_event_id`、`occurred_at`、`alarm_code`（如 `E057`）、`fault_type_code`（可空，服务端可映射）、`raw_fault_text`、`temperature_c`、`vibration_mm_s`、`current_a`、`is_downtime`。
处理：落 `equipment_event` → 映射标准 `fault_type.code` → 按唯一规则并入/创建工单 → 如 `is_downtime=true` 创建/关联停机 → 写审计。

### 4.2 工单
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/work-orders` | 操作工、维修工、维修主管 | 是 | 人工报修创建：`{equipment_id, fault_type_code, description, is_downtime, occurred_at?}`；操作工限本车间设备；返回 201 新建 / 200 并入或重复来源事件（`duplicate`/`merged` 标记 + `work_order_id`） |
| GET | `/api/work-orders` | 按数据范围 | — | 过滤：`status`、`equipment_id`、`assigned_to`、`sla_class`、`overdue`、`page/size` |
| GET | `/api/work-orders/{id}` | 按数据范围 | — | 详情：状态时间线、来源事件（含疑似重复）、安全许可版本、维修记录、验收记录、附件、备件预占、AI 运行、通知摘要 |
| POST | `/api/work-orders/{id}/dispatch` | 维修主管 | 是 | `{technician_id}`；`pending_dispatch → assigned`；通知维修工 |
| POST | `/api/work-orders/{id}/accept` | 维修工 own | 是 | `assigned → accepted`；写 `accepted_at`（仅首次）、判定响应 SLA；通知主管；条件更新防并发接单 |
| POST | `/api/work-orders/{id}/transfers` | 维修工 own | 是 | `{reason, to_technician_id?}`；仅 `assigned`/`accepted`；同工单最多一条 pending |
| POST | `/api/work-orders/{id}/transfers/{transfer_id}/review` | 维修主管 | 是 | `{decision: "approved"|"rejected", to_technician_id?, comment}`；批准后改派、状态回 `assigned`、安全许可新建重置版本 |
| POST | `/api/work-orders/{id}/safety-confirmations` | 维修工 own（当前负责人） | 是 | `{expected_version, checks:[{check_code, satisfied, evidence}]}`；生成新许可版本；通知主管（若待审批） |
| POST | `/api/work-orders/{id}/safety-permits/review` | 维修主管 | 是 | `{expected_version, decisions:[{check_code, decision:"approve"|"reject", comment}]}`；生成新许可版本；通知维修工 |
| GET | `/api/work-orders/{id}/safety-permits` | 按数据范围 | — | 许可版本历史 + 每版检查项（提交人/审批人/时间） |
| POST | `/api/work-orders/{id}/start` | 维修工 own | 是 | `accepted → in_progress`；要求最新安全许可 `RELEASE`；创建 `repair_cycle(cycle_no=1)`；设备置 `maintenance`（有活跃停机时） |
| POST | `/api/work-orders/{id}/pause` | 维修工 own、维修主管 | 是 | `{reason:"waiting_parts", note?}`；`accepted/in_progress → paused`；写 `work_order_pause` + 工单暂停快照；通知备件员+主管 |
| POST | `/api/work-orders/{id}/continue-repair` | 维修工 own、维修主管 | 是 | `paused → in_progress`；校验：最新许可 `RELEASE` 且自本次 `pause_started_at` 以来该工单有 `issue` 流水；无周期则建 `cycle_no=1`，有周期则累加 `pause_seconds`；不满足 → 409 `CONTINUE_CONDITION_NOT_MET`；通知报修人+主管 |
| PUT | `/api/work-orders/{id}/repair-record` | 维修工 own | 是 | `{cause, measures, test_result, labor_hours}`；仅 `in_progress` 且当前维修周期未提交验收；upsert 当前周期记录 |
| POST | `/api/work-orders/{id}/attachments` | 操作工（报修照片）、维修工 own、维修主管 | 是 | `multipart`：`file`、`owner_type`（report/repair_record/acceptance_record）、`owner_id`；jpeg/png/webp ≤5MB，每条 ≤5 张；返回 `{id, file_name, mime_type, size_bytes}` |
| GET | `/api/attachments/{id}` | 按工单数据范围 | — | 下载/预览附件；越界 404 |
| POST | `/api/work-orders/{id}/submit-acceptance` | 维修工 own | 是 | `in_progress → pending_acceptance`；要求当前周期 `repair_record` 完整；结束维修周期；写 `first_submitted_at`（首次）、判定解决 SLA；通知报修人 |
| POST | `/api/work-orders/{id}/acceptance` | 操作工（本车间/自己报的） | 是 | `{result:"passed"|"rejected", comment, rework_reason?}`；passed → `pending_close`（无其他未完成工单则结束停机、设备 `running`）；rejected → `returned`（`rework_reason` 必填）；通知主管/维修工 |
| POST | `/api/work-orders/{id}/close` | 维修主管 | 是 | `pending_close → completed`；存在 `active/partially_issued` 预占 → 409 `ACTIVE_RESERVATION_ON_CLOSE`；通知维修工+报修人 |
| POST | `/api/work-orders/{id}/cancel` | 维修主管 | 是 | `{reason}`；仅 `pending_dispatch`/`assigned`/`accepted`/`paused`（且无任何维修周期）；释放预占、关联停机处理、`active_dedup_key` 释放、通知 |
| POST | `/api/work-orders/{id}/corrections` | 维修主管 | 是 | 仅 `completed`：`{reason, changes}`；追加 `work_order_correction`，不改原记录 |
| POST | `/api/source-events/{event_row_id}/dedup-review` | 维修主管 | 是 | `{decision:"resolved_merged"|"resolved_separate", comment}`；仅 `pending` 状态可裁决；记录裁决人/时间/意见 + 审计 |

说明：
- `start` 与 `continue-repair` 前都重新读取最新安全许可；不满足 409 `INVALID_TRANSITION` 或 `CONTINUE_CONDITION_NOT_MET`。
- 报修创建遇到同设备同故障开放工单：不新建，写 `equipment_event` + `work_order_source_event`，返回 200 `{merged:true, work_order_id, order_no, dedup_review_status}`；并发创建首个 201、其余 200（`active_dedup_key` 唯一键捕获后查回原单）。
- 重复来源事件：同 `(source_type, source_event_id)` 同 hash → 200 `{duplicate:true, work_order_id}`；不同 hash → 409 `SOURCE_EVENT_CONFLICT`。

### 4.3 备件
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| GET | `/api/spare-parts` | 备件员、维修主管（完整）；维修工（仅可供选择的目录字段：id、part_code、name、unit、available_quantity） | — | 库存列表（现有/预占/可用/已发料/已退库/安全库存） |
| GET | `/api/spare-parts/{id}/movements` | 备件员、维修主管 | — | 库存流水 |
| POST | `/api/spare-parts/{id}/receive` | 备件员 | 是 | `{quantity, note?}`；`on_hand += quantity`；写流水+审计；不自动恢复暂停 |
| POST | `/api/work-orders/{id}/reservations` | 维修工 own | 是 | `{part_id, quantity}`；可用不足 → 409 `INSUFFICIENT_STOCK`（不写预占）；成功 201 预占 |
| GET | `/api/work-orders/{id}/reservations` | 维修工 own、维修主管、备件员 | — | 该工单预占及发料/退回/释放情况 |
| POST | `/api/reservations/{id}/issue` | 备件员 | 是 | `{quantity}`；条件原子更新；支持部分发料；超出剩余或库存不足 → 409 `RESERVATION_EXCEEDED`/`INSUFFICIENT_STOCK` |
| POST | `/api/reservations/{id}/return` | 备件员 | 是 | `{quantity}`；`on_hand += qty`、`returned += qty`、预占 `returned_quantity += qty` |
| POST | `/api/reservations/{id}/release` | 维修主管 | 是 | 释放剩余预占（`reserved -= 剩余`、`released_quantity += 剩余`、`released`）；已发料不退，走退库 |

### 4.4 安全许可版本示例
`POST /api/work-orders/{id}/safety-confirmations`：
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
- C 类设备（`criticality=C`）：提交只接受 `loto` 一项；返回版本 `risk_level="simplified"`，满足即 `RELEASE`，无需主管审批。

### 4.5 AI 助手
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/work-orders/{id}/advice` | 维修工 own | 是 | 仅 `in_progress`；Java 组装只读上下文（设备、工单、`equipment_event.payload` 白名单字段、历史已完成工单摘要、备件目录可用数量）调用 Python `/advise`；存 `agent_run`，低依据等建 `agent_review`；返回：`{agent_run_id, evidence_label, causes, steps, part_suggestions, citations, manual_excerpts, review_required}` |
| GET | `/api/agent-reviews` | 维修主管 | — | 复核队列（默认 `status=pending`） |
| POST | `/api/agent-reviews/{id}/review` | 维修主管 | 是 | `{decision:"approved"|"rejected"|"needs_more_evidence", comment}`；通知发起维修工 |
| GET | `/api/agent-runs/{id}` | 维修工 own、维修主管 | — | 单次 AI 运行详情（引用、依据标签、模型/语料版本） |

`manual_excerpts` 来自本地 FTS（可含 `local_only`，只在本系统展示）；`citations` 只能来自 `confirmed + external_ok`；`sent_chunk_ids` 落库便于核查。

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
  - 请求：`{work_order:{id, fault_type, description, sla_class}, equipment:{asset_code, equipment_type, workshop}, events:[{occurred_at, alarm_code, temperature_c, ...白名单}], history:[{fault_type, cause, measures, test_result}], parts:[{part_code, name, available_quantity}], query}`
  - 处理：SQLite FTS5 检索（先本地路取包含 local_only 的展示片段；再取 confirmed+external_ok 片段构造 prompt）→ 一次 `ChatOpenAI` 调用（温度 0，超时与重试策略见[测试设计](testing.md)）→ 结构化输出。
  - 响应：`{evidence_label, causes[], steps[], part_suggestions[], citations[{doc_id, title, page, section, chunk_id, text_hash, excerpt}], manual_excerpts[{doc_id, title, page, section, chunk_id, excerpt, license_tag}], model:{name, version}, temperature, corpus_version, prompt_hash, sent_chunk_ids[], degraded:false}`
  - 模型/检索失败：返回 `degraded:true` + `evidence_label:"manual_review_required"` + 错误码；Java 建 `agent_review(reason=tool_failure)`。
  - 安全校验（Java 侧也校验）：`sent_chunk_ids` 与 `citations` 中不得出现 `local_only` 文档的 chunk；`manual_excerpts` 不得进入模型请求。

## 6. 事务与并发约定（实现约束）

- 状态迁移用条件更新：`update work_order set status = ? where id = ? and status = ?`；影响行数 0 → 409（或按唯一键判断为幂等回放）。
- 创建工单：同事务插入 `work_order`（`active_dedup_key` 唯一索引）——捕获 `DuplicateKeyException` 后查回开放工单并追加来源事件，返回 200。
- 库存：条件更新 + `select ... for update`/原子表达式，事务内校验不变量；并发失败返回 409。
- 数据库隔离级别 `READ COMMITTED`（MySQL 8.4）。
- 安全许可/工单状态/库存/审批/裁决/通知/AI 调用都在 `audit_log` 留痕；`trace_id` 贯穿请求日志与审计。
