# EquipOps API 契约（v14 全量设计 + 现行实现口径）

> 配套：[设计基线](design.md)、[领域数据模型](domain-model.md)、[领域枚举值](domain-enums.md)、[角色权限矩阵](permissions.md)、[SLA、通知与报表口径](operations-rules.md)、[测试策略](testing.md)、[AI 辅助诊断](ai-assistant.md)、[充分性裁判](ai-sufficiency-judge.md)。
> 一期后端：Java（Spring Boot 4.2.1）+ 独立 Python Agent 服务。**当前实现状态（2026-12-27，精简版重构）**：机器契约与实现以 `openapi/equipops-v1.yaml` 的 **45 个 operation**（20 读 + 25 写；增补 `POST /api/auth/logout`、`GET /api/reports/sla`）为准（20 个 JSON 请求体路由：19 POST + 1 PUT；含 `/api/work-orders/{id}/advice`、`/api/agent-runs/{id}`），Flyway 迁移至 **V13**（V10 新增 `agent_run`，V11 增加 `sufficiency_judge` 列，V12 新增 `user_session`，V13 为 `safety_permit` 增加 `valid_from/valid_until` 与成对 CHECK，共 28 张表）。登录认证为 **MySQL 服务端会话 + HttpOnly Cookie + Header-only CSRF**（详见 [会话认证设计](session-auth-design.md)），不再签发 JWT。精简版已实现：安全许可当班有效（`valid_from/valid_until`）、暂停/在修期间可重提审批、复工闸门 `expected_pause_id` + `conditions_unchanged=true`、建单写 `due_response_at/due_resolve_at`、接单/首提即时判定、每分钟 SLA 扫描与 `GET /api/reports/sla`。本文保留 v14 全量产品设计作为规则参考，但**未出现在 OpenAPI 中的接口/表/通知/其他报表/复核队列均为后续阶段，未实现**：设备履历、转单、附件、更正、通知中心、MTTR/停机/故障排行/备件消耗/工作台快照报表、`agent_review`、`overdue` 过滤等。
> 阅读约定：§4 表格中未实现的接口行已标注“后续未实现”；实现接口说明里的“通知 XX”是 v14 设计措辞，当前通知中心未实现，实际只写 `audit_log`；第三阶段与 v14 的差异（权限优先重放、暂停/完成不回放全文、无 `agent_review`、`display_reason`/`context_summary`/`snapshot_stale`、`CONTEXT_OVERFLOW`、原告警码默认不外发、`sufficiency_judge` 仅审计视图返回、`part_suggestions` 受固定备件目录约束）以 [ai-assistant.md](ai-assistant.md)、[ai-sufficiency-judge.md](ai-sufficiency-judge.md) 与 OpenAPI 为准。

## 1. 通用约定

- 前缀：`/api`；JSON UTF-8；**时间**：入参一律带偏移 ISO-8601（如 `2026-12-18T17:00:00+08:00`），服务端转 UTC 存储；响应时间一律 ISO-8601 UTC（`2026-12-18T09:00:00Z`）。**数值**：所有 decimal（数量/金额/工时）在 JSON 中用十进制字符串表示，拒绝科学计数法；`id` 一期保证 < 2^53，可用 JSON number。
- 认证：除登录、登出、告警接收与恢复（`X-Alarm-Key`）、健康检查外，所有接口要求有效服务端会话 Cookie（`equipops_session`；生产为 `__Host-equipops_session`）。业务写接口还必须携带 `X-XSRF-TOKEN` Header（值来自 CSRF Cookie `XSRF-TOKEN`；生产为 `__Host-XSRF-TOKEN`）与 `X-EquipOps-Actor-Id: <页面预期用户 ID>`；会话、CSRF、身份一致性与状态码矩阵见 §2.1 与 [会话认证设计](session-auth-design.md) §4。JS/存储中不保存认证凭证。
- 角色权限见 [角色权限矩阵](permissions.md)；角色不允许 → 403；资源不存在或不在数据范围 → 404（不暴露是否存在）。
- 分页：`page`（从 1 开始）、`size`（默认 20，最大 100）；列表按 `created_at desc` 排序；返回 `{items, page, size, total}`。
- ID 与参数校验：路径 ID 必须为正整数，格式错误或非正数 → 400 `VALIDATION_ERROR`；正数但不存在或越界 → 404 `NOT_FOUND`；非法分页 → 400。`GET /api/equipment`、`/api/equipment/{id}`、`/api/work-orders/{id}`、`/api/work-orders/{id}/safety-permits`、`/api/agent-runs/{id}` 已在 OpenAPI 声明 400，并由 `contract-check` 强制校验。
- 报表区间：`GET /api/reports/sla` 的 `from`、`to` 必填，带时区偏移 ISO-8601，按上海时区解释为 `[from, to)`，区间 ≤ 366 天，非法（缺失/格式错/倒置/超长）→ 400 `VALIDATION_ERROR`。
- 统一错误体：
```json
{ "code": "INVALID_TRANSITION", "message": "工单当前状态不允许该操作", "details": {}, "trace_id": "..." }
```
- HTTP 状态码：未登录/会话过期/吊销/禁用 401；登录凭据错误 401；无权限或 CSRF/身份一致性校验失败 403（`details.reason=CSRF_INVALID` 或 `ACTOR_MISMATCH`，不新增错误码）；不存在/越界 404；参数校验 400；状态/并发/幂等/版本冲突 409；媒体类型不兼容 406/415；账号锁定/登录限流 429；成功 200，创建 201，登出 204。
- 严格请求体：所有 JSON 请求体在 DTO 绑定前经统一严格解析（任意层级重复键拒绝、禁止标量强转、未知字段拒绝、拒绝孤立 UTF-16 代理字符；缺失必填/显式 `null` 按 OpenAPI required/nullable 判定）；外部告警同样在绑定 DTO 前校验原始 JSON，禁止重复键后值覆盖。**无请求体接口**（`POST /api/auth/logout`、`POST /api/work-orders/{id}/accept`、`/submit-acceptance`、`/close`、`POST /api/reservations/{id}/release`）只接受空 body：在过滤器（MVC 参数绑定与 multipart 解析之前）直接检查原始请求流——已知 `Content-Length > 0` 直接 400，长度未知/chunked 读取原始流判断是否零字节；确认空体后包装请求使下游看到真正空体（并同时屏蔽 `Content-Type`：`getContentType()`/`getHeader("Content-Type")` 为 `null`、`getHeaders("Content-Type")` 为空枚举，避免 `multipart/form-data` 无 boundary、非法 `Content-Type` 或非法 charset 被下游解析为 415/500），其幂等请求体固定为 `null`。无论缺失 `Content-Type`、`text/plain`、`application/json`、表单（含解析为空参数集合的 `&`/`=`）、合法/非法 multipart、非法 `Content-Type` 或 chunked 非空，任何非空原始字节在 claim 前返回 400 `VALIDATION_ERROR`，不产生幂等记录或业务副作用（第三轮 P3-01、第四轮 P1-03、第五轮 P2-04）。
- 媒体类型（2026-12-20 审计硬化，2026-12-21 第三轮 P1-01、第四轮 P1-01/P2-01、第五轮 P2-01/P2-02 补充）：`/api/**` 仅返回 `application/json`；过滤范围与路由使用与 MVC 一致的应用相对 `RequestPath`（去除 context path、逐段解码）并用 `PathPattern` 匹配，非根 context-path 与合法百分号编码路径段（如编码的 id 或动作段）同样受检。在 Spring Security 认证之后、进入 Controller/幂等执行器之前完成协商——在 Spring 归一化之前对每个原始 `Accept` 头做 RFC 9110 严格语法校验：q 值必须是无引号 qvalue token，拒绝引号包裹（`q=" 1 "`、`q="1"`、`q="0.5"`）、引号内空白、反斜杠/转义 q、非法精度/数值与裸 `*`（通配只能是 `type/*` 或 `*/*`）；随后逐个头值解析后在内部合并（不拼接逗号，跨头未闭合引号仍非法），按 RFC 9110 媒体范围优先级（精确 `application/json` > `application/*` > `*/*`）确定质量值；任一非法范围或非法头值（包括与合法 JSON 范围混合的非法范围）、重复 q、带非 q 媒体参数的范围（不匹配纯 `application/json` 表示，不能覆盖普通 JSON 的 `q=0`）、超过 50 个媒体范围（与 MVC `sortBySpecificity` 一致），以及 `application/json;q=0, */*;q=1` 均 → 406 `NOT_ACCEPTABLE`（精确 `q=0` 压过通配符）；JSON 请求体接口（含 `PUT /api/work-orders/{id}/repair-record` 与 `POST /api/integrations/alarms/recovery`，过滤器登记的方法与路径与 OpenAPI 全部 20 个 JSON 请求体 operation（19 POST + 1 PUT）逐项一致）`Content-Type` 非 JSON → 415 `UNSUPPORTED_MEDIA_TYPE`（无 body 五接口不走 415，按上条返回 400）；协商通过后下游 `Accept` 固定为 `application/json`，且所有成功 JSON 响应显式声明 `application/json`（`JsonContentTypeAdvice`），避免事务提交后才由 MVC 产生 406；失败均为统一 JSON 错误体且不 claim 幂等键、不写业务数据；认证失败仍优先返回 401。

### 1.1 Java HTTP/API 错误码清单（响应体 `code`，仅列实际使用）
`AUTH_INVALID_CREDENTIALS`(401)、`AUTH_ACCOUNT_LOCKED`(429)、`AUTH_RATE_LIMITED`(429：按用户名+IP 限流超限，带 `Retry-After`)、`FORBIDDEN`(403)、`NOT_FOUND`(404)、`METHOD_NOT_ALLOWED`(405：请求方法不被支持)、`NOT_ACCEPTABLE`(406：`Accept` 不兼容 `application/json`)、`UNSUPPORTED_MEDIA_TYPE`(415：请求 `Content-Type` 非 JSON)、`VALIDATION_ERROR`(400)、`EVENT_TIME_OUT_OF_RANGE`(400：`occurred_at` 不在 `[now-24h, now+5min]`)、`FAULT_TYPE_UNKNOWN`(400)、`FAULT_TYPE_AMBIGUOUS`(400)、`IDEMPOTENCY_KEY_REQUIRED`(400)、`IDEMPOTENCY_KEY_CONFLICT`(409)、`IDEMPOTENCY_IN_PROGRESS`(409：幂等记录处理中或事务锁重试耗尽)、`IDEMPOTENCY_OWNER_LOST`(409)、`INVALID_TRANSITION`(409)、`SAFETY_PERMIT_NOT_RELEASED`(409)、`PERMIT_VERSION_CONFLICT`(409)、`INSUFFICIENT_STOCK`(409)、`RESERVATION_EXCEEDED`(409)、`RETURN_EXCEEDED`(409)、`ACTIVE_RESERVATION_ON_CLOSE`(409)、`CONTINUE_CONDITION_NOT_MET`(409)、`SOURCE_EVENT_CONFLICT`(409)、`STOCK_LIMIT_EXCEEDED`(409：库存累计数量超出 `DECIMAL(20,2)` 上限 `999999999999999999.99`)、`INTERNAL_ERROR`(500：未预期服务器错误)。共 27 个第一阶段错误码。`ATTACHMENT_OWNER_MISMATCH`、`ATTACHMENT_NOT_AVAILABLE`、`REVIEW_VERSION_CONFLICT` 属附件/Agent 后置阶段，第一阶段不返回也不纳入 OpenAPI 枚举。

### 1.2 Agent 响应体 `error_code` 与 `display_reason` 清单
`MODEL_TIMEOUT`、`MODEL_RATE_LIMITED`、`MODEL_5XX`、`MODEL_BAD_REQUEST`、`MODEL_UNPARSEABLE`、`MODEL_OUTPUT_UNSAFE`（Python/Java 结构化输出校验命中危险操作模式：丢弃全部 AI 建议、保留 `local_excerpts`，按失败受控降级并写审计）、`LICENSE_ALLOWLIST_GATE_FAILED`（Python 调用模型前 allowlist 门禁失败，未调用模型）、`LICENSE_VALIDATION_FAILED`（Java 响应后 allowlist/摘录校验失败）、`OUTPUT_UNVERIFIED`（Python 生成引用时摘录不是 chunk 原文子串或 `excerpt_hash` 自检失败）、`CONTEXT_OVERFLOW`（预算裁剪后无父块可发，不调用模型）、`JUDGE_INVALID`（充分性裁判 JSON/schema/quote 校验失败 fail-closed，不调用生成）、`INDEX_UNAVAILABLE`。模型调用异常可记录 `PYTHON_TIMEOUT`/`PYTHON_UNAVAILABLE` 等审计码；公开响应只通过 `display_reason` 受控枚举表达，前端不展示原始 `error_code`。`agent_run.display_reason` 的数据库 check 约束固定为 9 个值：`OK`、`REVIEW_REQUIRED`、`NO_EVIDENCE`、`EVIDENCE_CONFLICT`、`MODEL_NOT_CONFIGURED`、`MODEL_FAILED`、`SERVICE_UNAVAILABLE`、`VALIDATION_FAILED`、`STALE_SNAPSHOT`；`JUDGE_INVALID` 属 `error_code`，对外按 `MODEL_FAILED` 展示；`INDEX_UNAVAILABLE` 对外按 `SERVICE_UNAVAILABLE`。

## 2. 登录与 Cookie 会话（服务端会话 + CSRF）

- 账号存 `user` 表，密码只存 BCrypt 哈希；用户名 `^[a-z0-9_]{3,32}$` 小写规范化，密码 ≥8 位且含字母和数字；演示账号由 `scripts/seed` 读取环境变量 `DEMO_PASSWORD` 初始化。
- 登录限流按用户名+IP（10 次/分，超限返回 429 `AUTH_RATE_LIMITED` + `Retry-After`），失败计数用行锁/原子自增；安全基线详见 [角色权限矩阵](permissions.md) §3。
- `POST /api/auth/login` 必须携带有效 `X-XSRF-TOKEN` Header 与 JSON `{username, password}`；校验用户名/密码：成功清零 `failed_login_count`、创建服务端会话；失败累加 `failed_login_count`，不区分“用户不存在/密码错”，统一 401 `AUTH_INVALID_CREDENTIALS`。**锁定边界（冻结）**：第 1–4 次失败返回 401；**第 5 次失败仍返回 401**（本次凭据错误）并在同一事务设置 `locked_until = now + 15 分钟`；从**第 6 次请求起**（含锁定期间任意密码）返回 429 `AUTH_ACCOUNT_LOCKED` + `Retry-After`（剩余秒数）；锁定到期后下一次请求视为新一轮（计数清零），成功登录清零计数。
- **服务端会话**：`SessionIdGenerator` 用 `SecureRandom` 生成 32 字节随机值，base64url 无 padding（43 字符）作为原始 session id，仅写入 HttpOnly Cookie，不落库、不写日志；`user_session.session_hash = SHA-256(raw)`（64 位小写 hex，唯一索引）。每次请求通过 `user_session JOIN user` 校验未吊销、未过期、`user.enabled=1`，并读取数据库当前 `role/workshop/display_name`，因此调岗/降权下一请求生效。原始值泄露不可从数据库还原；哈希使用 SHA-256 而非 BCrypt，支持按哈希索引且避免每请求高成本。
- **登录事务与响应**：事务内生成 session → 写 `user_session` → 更新 `user.last_login_at` → 若请求携带可解析旧会话则吊销旧会话；提交后才写 `Set-Cookie` 并轮换 CSRF Cookie。成功响应 `200`、`Cache-Control: no-store`，body 仅 `{user:{id, username, display_name, role, workshop}}`（**不再返回 `access_token/token_type/expires_in`**）；失败或回滚不提前写 Cookie。带过期会话 Cookie 仍有有效 CSRF 时可正常登录并覆盖 Cookie。
- **过期与续期**：空闲 30 分钟（`SESSION_IDLE_TIMEOUT`）、绝对 12 小时（`SESSION_ABSOLUTE_TIMEOUT`）；非被动请求按条件 SQL 滑动续期（距上次续期 ≥60 秒才更新 `last_seen_at/idle_expires_at`），带上限 `least(now+30m, expires_at)`；请求带 `X-EquipOps-Passive: 1` 时跳过续期（大屏告警刷新、自动历史加载、重连 `/me` 复核等被动读取）。
- **登出**：`POST /api/auth/logout` 无请求体，`permitAll` 但强制 CSRF；非空 body 在吊销前返回 400。有有效会话则吊销（`revoke_reason=logout`）并在事务提交后关闭该会话全部 WS；无/过期会话也返回 204；清除会话 Cookie 与 CSRF Cookie。不新增 `auth:logout` 权限码。
- **账号安全吊销**：禁用账号、密码重置、新增任何权限或扩大敏感数据范围、权限集合互有增减的角色转换 → 同事务吊销该用户全部会话；纯降权或同级车间调整不强制登出，下一请求按数据库当前权限生效；连续登录失败锁定不吊销已有会话。`DatabaseSeeder` 仅在角色/车间/启用状态实际变化时吊销，重复 seed 不踢用户。`SessionCleanupJob` 每小时分批删除过期或已吊销超过 7 天的会话（单批 500，失败不影响主流程）。
- **CSRF 与身份一致性**：`CookieCsrfTokenRepository` + Header-only `CsrfTokenRequestHandler`，只接受 `X-XSRF-TOKEN` Header（禁止 query/form 参数回退）；23 个写接口（21 业务写 + login + logout）强制 CSRF；登录后轮换 CSRF 并使旧 Header 立即失效；业务写缺/错 CSRF → 403 `FORBIDDEN`、`details.reason=CSRF_INVALID`（不写 `authz_denied`）；21 个业务写还必须携带 `X-EquipOps-Actor-Id`，缺失/非正整数 → 400 既有校验错误（不进入 controller/幂等 claim），与当前会话主体不一致 → 403 `FORBIDDEN`、`details.reason=ACTOR_MISMATCH`（不执行业务）。匿名请求优先返回 401；`CSRF_INVALID`/`ACTOR_MISMATCH` 复用既有错误体 `details`，不新增错误码（保持 27）。
- **Cookie 配置**：

| 项 | 生产 | 演示/开发（显式 `demo`/`dev` profile） |
|---|---|---|
| 会话 Cookie | `__Host-equipops_session`：`HttpOnly; Secure; SameSite=Lax; Path=/`，无 `Domain`、不设 `Max-Age` | `equipops_session`：`HttpOnly; SameSite=Lax; Path=/`，允许 `Secure=false` |
| CSRF Cookie | `__Host-XSRF-TOKEN`：JS 可读；`Secure; SameSite=Lax; Path=/`，无 `Domain` | `XSRF-TOKEN`：JS 可读；`SameSite=Lax; Path=/`，允许 `Secure=false` |
| 请求 Header | `X-XSRF-TOKEN`；业务写另带 `X-EquipOps-Actor-Id` | 同左 |

  生产 profile 默认 `SESSION_COOKIE_SECURE=true` 并校验 `__Host-` 约束（Secure、Path=/、无 Domain），配置错误启动失败；只有显式 `demo`/`dev` profile 可关闭 Secure。OpenAPI 安全方案为 `cookieAuth`（`apiKey in cookie`），机器接口保留 `alarmKey`。
- **WebSocket 握手**：`/ws/telemetry` 不再接受 `?token=`；要求有效会话 Cookie + 精确匹配 `WS_ALLOWED_ORIGINS` 白名单的 `Origin` + 当前角色具备 `telemetry:read`，否则分别返回 401/403/403（携带遗留 `?token=` 直接 400）。建立连接后先以 `PENDING` 注册、复核会话与权限后转 `ACTIVE` 并发送首帧 `snapshot`；60 秒按 session hash 复核，会话失效/吊销/禁用关闭码 `4401`、权限丢失 `4403`、数据库异常 `1011`；应用内吊销通过 `afterCommit` 即时关闭该会话全部 WS。
- 演示账号角色（用户名仅为示例，实际由 seed 脚本创建）：操作工、维修工、维修主管、备件员各 1 个。

| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/auth/login` | 公开（强制 CSRF） | 否（不在幂等范围） | body `{username, password}` → `200 {user:{id, username, display_name, role, workshop}}` + `Set-Cookie` 会话与轮换后的 CSRF Cookie；缺/错 CSRF 403 `CSRF_INVALID` |
| POST | `/api/auth/logout` | 公开（强制 CSRF） | 否（不在幂等范围） | 无 body；有效会话则吊销并关闭其 WS，无/过期会话也返回 204；清会话与 CSRF Cookie；缺/错 CSRF 403 `CSRF_INVALID` 且不吊销任何会话 |
| GET | `/api/auth/me` | 已登录 | — | 当前用户信息（每次读取数据库当前角色/车间）；未登录 401 且确保下发/保留 CSRF Cookie，不轮换已有 CSRF token |

<!-- index:skip -->
### 2. 登录与 JWT（本地登录 + 自签 JWT）

历史标题兼容锚点（仅用于既有 Context Pack 锚点）：该标题原先描述本地登录 + 自签 JWT；现行认证已改为 MySQL 服务端会话 Cookie + Header-only CSRF，登录、锁定与限流规则见本节正文与 [session-auth-design.md](session-auth-design.md)。

## 3. 幂等规则（全写操作，租约 + fencing）

- **要求 `Idempotency-Key` 的接口**：除以下例外外的全部 POST/PUT/PATCH/DELETE：
  - `POST /api/auth/login`（无业务副作用，有登录限流与 CSRF）；
  - `POST /api/auth/logout`（无 body，仅吊销会话/清 Cookie，强制 CSRF）；
  - `POST /api/integrations/alarms` 与 `POST /api/integrations/alarms/recovery`（以 `(source_type, source_event_id)` 天然幂等，复用告警密钥/限流/整事务锁重试）；
  - `POST /api/notifications/{id}/read`、`POST /api/notifications/read-all`（后续设计；当前通知接口未实现）
- 请求头 `Idempotency-Key`：`[A-Za-z0-9_-]{8,64}`；缺失/格式错 → 400 `IDEMPOTENCY_KEY_REQUIRED`。
- 作用域：`(actor_id, endpoint, Idempotency-Key)`；endpoint = `METHOD + 路由模板`（如 `POST /api/work-orders/{id}/accept`）。MySQL 中 `idempotency_record.endpoint`、`idempotency_key`、`owner_token` 由 `V2__idempotency_ascii_binary.sql` 改为 `ascii` + `ascii_bin` 排序规则，按字节大小写敏感比较（例如 `Report-0101` 与 `report-0101` 为不同作用域）；内存实现保持同一语义。
  - JSON 请求：`request_hash = sha256(method + path + 规范化 query + 规范化 JSON body)`（各段按固定顺序用 `\n` 连接）。其中 `path` 是**实际请求路径**（含具体资源 id、不含 query 串）；幂等作用域的 `endpoint` 仍是 `METHOD + 路由模板`。所有哈希统一 64 位**小写**十六进制 `[0-9a-f]{64}`，输入按 UTF-8 无 BOM 编码。
  - **规范化 JSON（`request_hash` 与 `equipment_event.payload_hash` 共用同一实现）**：UTF-8 无 BOM；对象键按 Unicode 码点升序递归排序；无多余空白；整数十进制无前导零；小数去尾随零、整数值写整数形式（`1.0`→`1`）；不使用指数表示；禁止超出列精度；禁止 `-0`（`-0`/`-0.0` 归一为 `0`）；字符串按 RFC 8259 最小转义；数组保序、`null` 保留，未提供的字段不补。**规范化 query**：按 key 升序（同名 key 保留原顺序）以 `k=v` 用 `&` 连接，value 按 RFC 3986 百分号编码（空格为 `%20`，UTF-8）。**哈希输入字节汇总**：`payload_hash = sha256(规范化 JSON(payload))`；`text_hash = sha256(切片文本规范化后 UTF-8)`；`file_hash/file_sha256 = sha256(原始文件字节流)`；`excerpt_hash = sha256(规范化 excerpt 的 UTF-8)`；`prompt_hash = sha256(prompt 规范化消息 JSON 的 UTF-8)`；`response_hash = sha256(模型原始响应体 UTF-8)`。编码前须发布 canonicalization 规范与 ≥20 组跨语言 golden vectors（[设计基线](design.md) §9 放行门）。
  - **multipart 附件上传（v14 后续设计，当前未实现；现行 45 operations 无附件路径）**：`request_hash = sha256(method + path + owner_type + owner_id + file_sha256 + mime_type + size_bytes)`（原始文件名不参与哈希；`file_sha256` 为上传字节的 SHA-256）。流程：
    1. 字节先写入**随机临时文件**（随机上传实例名，不复用 `tmp/{request_hash}.part`；fsync），流式计算 `file_sha256`/size/MIME，再计算 `request_hash`；
    2. 以 `(actor_id, endpoint, Idempotency-Key)` 插入 `processing` 记录占位（已存在按幂等规则回放/409）；**占位先于附件落定/占位**；占位成功后把临时文件重命名为含幂等记录 id 与随机上传实例的临时路径（`tmp/{idempotency_record_id}-{upload_instance}.part`）；
    3. 业务事务内校验 `owner_type` 上传角色/归属与 `owner_token` fencing，插入 `attachment` 行（`storage_status='pending'`、`temp_key`、`storage_key`、`stored_at=null`），同事务写幂等 `completed`；
    4. 提交后移动临时文件到最终随机路径，成功则更新 `storage_status='stored'`、`stored_at`、`temp_key=null`；任一步失败由对账任务重试；
    5. **对账任务**每 1 分钟及启动时扫描 `pending` 行并覆盖五态：`pending`（均未就位）→重试；`temp-only`（仅临时文件存在）→完成移动置 `stored`；`final-only`（仅最终文件存在）→校验大小/`sha256` 与行一致后置 `stored`、`stored_at`、`temp_key=null`；`both`（两者均存在）→校验后清理临时文件并置 `stored`；`neither`（两者均不存在）→置 `missing`、写 `audit_log(action='attachment.missing')`、告警日志；每小时清理未被 `attachment` 引用且超过 24 小时的临时/最终文件；
    6. 同 key 重放先查附件状态：`stored` 才回放原成功响应；`pending` 先尝试补偿；`missing`/补偿失败 → 409 `ATTACHMENT_NOT_AVAILABLE`（不把成功响应当作可用文件回放，客户端可换新 key 重传）；
    7. 下载时 `storage_status != 'stored'` 或最终文件缺失 → 409 `ATTACHMENT_NOT_AVAILABLE` 并触发补偿/告警。
- 行为：
  - 首次请求：插入 `processing` 记录（`owner_token` 随机 128 位、`lease_expires_at = now + 5 分钟`）→ 执行业务 → 业务事务提交时**同一事务**内把记录改为 `completed` 并写响应状态码/body；同 key 同 hash 后续请求直接回放原响应，并带响应头 `Idempotent-Replay: true`。`REPLAY` 返回已保存结果前执行当前权限/数据范围校验钩子，防止调岗/降权后旧幂等键回放敏感内容（不改变幂等键作用域）。**例外**：安全许可审批在 claim 前可能对最新版已决定项返回 400（不增加 claim）；AI 建议旧键回放须核对原运行绑定与当前快照，不一致或无法确认时返回 409 `INVALID_TRANSITION`，不回放正文、不带成功回放头（见 §4.5）。
  - 同 key 不同 hash → 409 `IDEMPOTENCY_KEY_CONFLICT`。
  - 同 key 并发且首个仍在租约内 → 409 `IDEMPOTENCY_IN_PROGRESS`。
  - 租约到期后允许接管（条件更新替换 `owner_token`）；原请求即使仍在执行，在提交业务事务时因为 `owner_token` 不匹配而**整体回滚**并返回 409 `IDEMPOTENCY_OWNER_LOST`（fencing），不会双写；接管后的新请求正常完成。租约默认 5 分钟，必须**大于 `/advice` 最坏预算**（Java 外层超时 120 秒）并留余量。
  - 失败清理：请求以 4xx/5xx 结束时，删除语句必须是 `delete from idempotency_record where actor_id=? and endpoint=? and idempotency_key=? and state='processing' and owner_token=:my_token`；仅当 `state='processing' and owner_token=:my_token` 成立才删除，影响 0 行则**不删除**并返回 409 `IDEMPOTENCY_OWNER_LOST`；被接管后的旧请求不得删除新所有者的记录；删除成功后允许同 key 重试。占位与失败清理 SQL 遇 MySQL 1213/1205 锁错误分别有界重试最多 2 次（共 3 次尝试）；占位重试耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS` 并记录诊断日志。清理 SQL 重试耗尽时不删除记录、保留 `processing` 状态与当前 `owner_token`，由租约到期接管或过期清理兜底，并向调用方返回原业务错误/响应（不掩盖原错误，同时记录清理 `outcome` 诊断日志）。
  - 整事务锁重试（第二轮审计 F-10，第三轮 P1-02 补充）：所有 `@Transactional` 幂等写路径与外部告警 `POST /api/integrations/alarms` 共用 `TransactionLockRetry`：捕获 MySQL 1213/1205 后整体回滚并以同一业务参数最多重试 2 次（共 3 次尝试）；重试耗尽统一返回 409 `IDEMPOTENCY_IN_PROGRESS`（不新增错误码），不返回 500。发料/退库/释放的首次无锁预占快照在静态校验完成后、进入可能阻塞的幂等 claim 之前固化，属于单次逻辑命令并在 1213/1205 整事务重试间复用（不每轮重读）；已完成成功键仍由 claim 优先重放（重放响应不受后续进度影响）；每轮重试仍重新获取 `work_order → spare_part → reservation` 锁并用首次快照比对，不引入跨请求共享状态，owner token fencing 与整事务回滚保持不变。快照状态区分“尚未读取”“已读取但预占不存在”“已读取且存在”：claim 前 capture 对不存在预占只记录缺失状态而不提前返回 404，获得幂等执行权后才在业务事务中转为 404 `NOT_FOUND`（新键无残留幂等记录），因此已完成成功键的不同请求哈希冲突仍优先返回 409 `IDEMPOTENCY_KEY_CONFLICT`、成功键原请求精确重放（第五轮 P2-03）。
  - 无 body 接口：`logout`/`accept`/`submit-acceptance`/`close`/`release` 的幂等请求体固定为 `null`（`logout` 不在幂等范围）；同 key 同空体重放，任何非空原始字节（无论 Content-Type；含表单/multipart/chunked 原始流非空）在过滤器/MVC 绑定前 400 且不占用 key；真正零字节（含 chunked 零字节）下游视为空体。
  - 保留 24 小时（过期后同 key 视为新请求）。
- 涉及库存的写操作（`receive`、`issue`、`return`、`release`、预占）必须同时满足幂等、行锁顺序与数据库条件原子更新，三者缺一不可（见 §6）。
- 安全许可的提交/审批在幂等之外还要求 body 带 `expected_version`（见 4.4）；`/start` 要求 `expected_permit_version`，`/continue-repair` 要求 `expected_permit_version`、`expected_pause_id`、`conditions_unchanged=true`。

## 4. 接口清单

图例：谁 = 允许角色（own = 仅当前负责维修工；scope = 按数据范围）。所有带“幂等”= 要求 `Idempotency-Key`。

### 4.1 扫码、设备与告警
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| GET | `/api/scan/{token}` | 已登录 | — | 根据二维码 token 返回设备基础信息 + 当前活跃停机 + 该设备开放工单摘要；token 无效/撤销 404 |
| GET | `/api/equipment` | 全部 | — | 设备列表（本厂公开设备台账，四个已登录角色均可见，不按车间裁剪；分页） |
| GET | `/api/equipment/{id}` | 全部 | — | 设备档案 |
| GET | `/api/equipment/{id}/telemetry` | 已登录 | — | 设备遥测历史（第二阶段）：`?limit=60`（默认 60，1–200，非法 400 `VALIDATION_ERROR`；设备不存在 404）；返回最近 `limit` 条按 `occurred_at asc, id asc` 排序，字段 `equipment_id/asset_code/limit/items[{source_event_id,occurred_at,received_at,temperature_c,discharge_pressure_mpa,vibration_mm_s,current_a,run_status}]` |
| GET | `/api/telemetry/latest` | 已登录 | — | 全部设备最新遥测快照（第二阶段）：返回 `server_time/stale_after_seconds/items[]`，item 含 `equipment_id/asset_code/equipment_name/equipment_status/online/last_seen_at/occurred_at/temperature_c/discharge_pressure_mpa/vibration_mm_s/current_a/run_status/active_alarm_count/simulated`；`online` 按服务端 `received_at` 在 `equipops.telemetry.stale-after`（默认 30s）内判定；无遥测指标为 null、`online=false` |
| WS | `/ws/telemetry` | 已登录且具备 `telemetry:read` | — | 实时推送（第二阶段，非 `/api/**`、不进 OpenAPI path）：握手凭有效会话 Cookie + 精确匹配白名单的 `Origin`；无/过期会话 401，Origin 缺失/不匹配 403，缺 `telemetry:read` 403，携带遗留 `?token=` 400 且拒绝升级；连接后先发 `snapshot`，随后推送 `telemetry` 与 `alarm` 文本 JSON 帧；关闭码 `4401`/`4403`/`1011`；协议与字段见 [工业数据接入与实时推送](industrial-iot.md) §4 |
| GET | `/api/equipment/{id}/history` | 全部 | — | **第二阶段后置，当前未实现**。设备履历：停机记录、已完成工单摘要、备件更换。设备公开档案/停机记录各角色可见；已完成工单摘要按查看者的工单数据范围裁剪（操作工本车间设备+自己报的、维修工被指派给自己的+自己报的、主管全部、备件员仅领用关联）；备件更换汇总不含价格 |
| GET | `/api/fault-types` | 已登录 | — | 启用的标准故障类型列表 `{code, name, default_priority, equipment_type}`（人工报修下拉；不返回 aliases） |
| GET | `/api/users` | 维修主管 | — | 用户列表，仅支持 `?role=technician`（启用的维修工：id、display_name、workshop、enabled），供派单/转单选择；缺省或传入其他 role 值 → 400 `VALIDATION_ERROR` |
| GET | `/api/source-events` | 维修主管 | — | 疑似重复裁决队列：`?dedup_review_status=pending`（默认 pending）；返回 `event_row_id`（`work_order_source_event.id`）、work_order_id、source_type、event_time、来源原始码/文本摘要、`dedup_review_reason`；不支持的参数值 → 400 `VALIDATION_ERROR` |
| POST | `/api/equipment/{id}/simulated-alarms` | 维修主管 | 是 | 后台手动触发模拟告警，body 同 4.2 告警（`source_event_id` 由服务端生成 UUID） |
| POST | `/api/integrations/alarms` | 本机脚本（`X-Alarm-Key`） | 天然幂等 | 模拟告警接收：公网默认关闭；来源限制 + 限流；`source_event_id` 必填 UUID；同 ID 同 hash → 200 原结果；同 ID 不同 hash → 409 `SOURCE_EVENT_CONFLICT`；整事务 1213/1205 最多重试 2 次，耗尽 409 `IDEMPOTENCY_IN_PROGRESS`。响应在 `work_order_id/order_no/status/source_event_id/merged/duplicate/dedup_review_status/dedup_review_reason` 基础上包含 `alarm_episode_id`（当前活跃/新建周期 id）与 `aggregated`（周期内重复告警被聚合为 true；`content_conflict`、重建工单、重新挂接等 false） |
| POST | `/api/integrations/alarms/recovery` | 本机脚本（`X-Alarm-Key`） | 天然幂等 | 告警恢复：body `{equipment_code, fault_type_code, source_event_id, occurred_at}`（必填；UUID/故障类型/事件时间窗校验，同 ID 不同 payload 409 `SOURCE_EVENT_CONFLICT`）；锁设备后锁活跃周期：命中则写 recovery `equipment_event`、周期置 `recovered` 并写 `alarm.recovered` 审计，响应 `{equipment_code, fault_type_code, episode_id, status:"recovered", recovered_at, recovered:true, duplicate:false}`，**不关工单、不改设备/停机**；无活跃周期 `episode_id/status/recovered_at` 为 null、`recovered=false`、仅落 orphan recovery 事件不写审计；同 ID 重放 `duplicate=true` 且返回该事件关联周期的当前状态 |
| GET | `/api/alarm-episodes` | 维修主管 | — | 告警周期列表：`?status=active|recovered&equipment_id=&page=&size=`（默认 20，最大 100；非法 status/equipment_id/分页 → 400 `VALIDATION_ERROR`）；按 `started_at desc, id desc` 分页；item 字段 `id/equipment_id/asset_code/fault_type_code/fault_type_name/work_order_id/order_no/status/started_at/last_seen_at/recovered_at/occurrence_count/window_started_at/window_count` |

告警请求体字段：`equipment_code`、`source_event_id`、`occurred_at`（必填，带偏移 ISO-8601；合法窗口 `[now-24h, now+5min]`，越界 400 `EVENT_TIME_OUT_OF_RANGE` 且不落库）、`alarm_code`（原始设备码，如 `E057`）、`fault_type_code`（标准故障类型 code，可空）、`raw_fault_text`、`temperature_c`、`vibration_mm_s`、`current_a`、`is_downtime`、`priority`（可空）、`title`（可空）。
- **持续告警周期（第二阶段）**：同设备同 `fault_type_code` 同时最多一个 `active` 周期；首条告警按原建单/并入规则处理并写 `alarm.episode_started` 审计，返回 `alarm_episode_id`、`aggregated=false`。周期内重复告警不新建工单、不逐条写来源事件（仅写一条 `equipment_event(aggregated=1)`，返回 `aggregated=true`）；`content_conflict` 仍写 `pending` 来源事件并写 `work_order.merged`（`aggregated=false`）。聚合窗口默认 5 分钟（配置 `equipops.alarm.aggregation-window`，滚动窗口）：窗口满后到达的首条告警写一条 `dedup_review_status=none` 的汇总来源事件并写 `alarm.window_aggregated` 审计，同时把周期 `window_started_at` 重置为该时间、`window_count=1`。原工单关闭/取消后持续告警重新建单并更新周期 `work_order_id`（重置窗口）；若仍有其他开放工单则重新挂接并写来源事件/合并审计（`aggregated=false`）。
- **告警建单默认值**：`reporter_id = null`（系统告警，无个人报修人）；`title = 请求 title ?? "{asset_code} {fault_type.name}告警"`；`priority = 请求 priority ?? fault_type.default_priority`；`is_downtime` 取请求值；`source_fault_code = alarm_code`。通知里的“报修人”按 [SLA、通知与报表口径](operations-rules.md) 2.1 告警建单规则取设备所属车间操作工。
- 标准故障类型解析：优先用请求的 `fault_type_code`；未给时由 `alarm_code` 在 `fault_type.aliases` 中查，查不到再用 `raw_fault_text` 的唯一别名映射；映射不到 → 400 `FAULT_TYPE_UNKNOWN`，命中多个 → 400 `FAULT_TYPE_AMBIGUOUS`（带候选 code），**两种情况都不落库、不建单**。
- 处理顺序（同一事务）：校验 `occurred_at` 窗口 → 解析故障类型 → 落 `equipment_event`（`payload` 保存原始码/原始文本/数值；`source_fault_code = alarm_code`）→ 按唯一规则并入/创建工单 → 停机关联 → 写审计/通知。
- 停机关联规则：先锁设备行；若已有活跃停机 → 不论本次 `is_downtime` 是否勾选，一律关联为 `linked`（若 `occurred_at` 早于 `started_at` 且不早于 `now-24h`，则把 `started_at` 回拨为该更早时间；最大回拨 24h，更早事件已被窗口拒绝）；若无活跃停机且 `is_downtime=true`（或告警标记停机类）→ 新建停机，本工单为 `primary`；否则不建停机。新停机/回拨的有效开始时间 = `min(occurred_at, 锁后 now)`，绝不写入未来 `started_at`（R-01）。

### 4.2 工单
> 说明：当前实现范围为 OpenAPI 已列出的 45 个 operation；下表中 `transfers`、`attachments`、`corrections` 为**后续未实现**设计，实现接口描述中的“通知 XX”当前只写审计、不发送通知。取消工单只释放剩余预占、不自动退库，已发未退由待退库任务核销（见 §4.3）。
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/work-orders` | 操作工、维修工、维修主管 | 是 | 人工报修创建：`{equipment_id, fault_type_code, description, is_downtime, occurred_at?, priority?, title?}`；`fault_type_code` 必填（标准 code，来自下拉列表）；`description` ≤ 500 字符；`occurred_at` 缺省 `now`，带偏移 ISO-8601，合法窗口 `[now-24h, now+5min]`，越界 400 `EVENT_TIME_OUT_OF_RANGE` 且不落库；操作工限本车间设备；服务端生成 `source_event_id`（UUID），同一事务写 `equipment_event(manual_report)` + `work_order_source_event` + 工单（新建或并入），`reporter_id=当前用户`，`title`/`priority` 默认 `"{asset_code} {fault_type.name}"` / `fault_type.default_priority`；返回 201 新建 / 200 并入或重复来源事件（`duplicate`/`merged` 标记 + `work_order_id` + `source_event_id`） |
| GET | `/api/work-orders` | 按数据范围 | — | 过滤：`status`、`equipment_id`、`assigned_to`、`fault_type_code`、`sla_class`、`page/size`（第一阶段不下发 `overdue`；未知参数拒绝 400 `VALIDATION_ERROR`） |
| GET | `/api/work-orders/{id}` | 按数据范围 | — | 详情：第一阶段按 [phase1-decisions §5](contracts/phase1-decisions.md) 的角色投影返回基础块与来源事件/安全许可/维修记录/验收记录/备件预占的可见子集；维修工/主管额外返回 `pause`（当前打开暂停块 `{pause_id, reason, note, started_at, parts:[{part_id, part_code, part_name, unit, required_quantity, issued_quantity, satisfied}]}`，无打开暂停或已恢复/取消后为 `null`）；附件、转单、AI 运行、通知摘要等后置不下发（完整 v14 投影见 §4.7） |
| POST | `/api/work-orders/{id}/dispatch` | 维修主管 | 是 | `{technician_id}`；`pending_dispatch → assigned`；通知维修工 |
| POST | `/api/work-orders/{id}/accept` | 维修工 own | 是 | 无 body（仅空体，非空 400）；`assigned → accepted`；写 `accepted_at`（仅首次）、判定响应 SLA；通知主管；条件更新防并发接单 |
| POST | `/api/work-orders/{id}/transfers` | 维修工 own | 是 | **（后续未实现）** `{reason, to_technician_id?}`；仅 `assigned`/`accepted`；数据库唯一约束保证同工单最多一条 pending；若给出 `to_technician_id` 必须是启用状态的维修工且 ≠ 原负责维修工，否则 400 `VALIDATION_ERROR` |
| GET | `/api/work-orders/{id}/transfers` | 维修主管（全部）；维修工（仅返回自己发起的与涉及自己的记录；工单不在其数据范围或记录与其无关 → 404） | — | **（后续未实现）** 该工单转单申请列表（id、from/to、reason、status、审批信息），供主管取 `transfer_id` |
| GET | `/api/transfers` | 维修主管 | — | **（后续未实现）** 转单待审批队列：`?status=pending`（缺省默认 `pending`），跨工单返回待审批申请与 `transfer_id`；仅不支持的 status 值 → 400 `VALIDATION_ERROR` |
| POST | `/api/work-orders/{id}/transfers/{transfer_id}/review` | 维修主管 | 是 | **（后续未实现）** `{decision: "approved"|"rejected", to_technician_id?, comment}`；最终接手人必须是启用维修工且 ≠ 原负责维修工，审批后接手人仍为空 → 400 `VALIDATION_ERROR`；批准后改派、状态回 `assigned`、安全许可新建重置版本（HOLD）；**预占不随转单转移**：遗留预占保留在原工单（仍绑定工单），新负责维修工可见并可基于既有预占继续申请发料（`issue` 仍按原规则只校验预占/库存条件），主管可释放剩余预占 |
| POST | `/api/work-orders/{id}/safety-confirmations` | 维修工 own（当前负责人） | 是 | 仅 `accepted`/`returned`/`paused`/`in_progress`；`{expected_version, checks:[{check_code, satisfied, evidence}]}`；`checks` 必须严格等于该设备等级标准阻断项集合（A/B 5 项，C 1 项 `loto`），未知/审批项/重复/缺失 → 400 `VALIDATION_ERROR`；阻断项 `submitted_by` 必须等于当前受派人；锁工单行后生成新许可版本（`RELEASE` 写 `valid_from=now`、`valid_until=当前班次结束`）；暂停/在修期间重提不改变工单状态、不结束暂停、不清缺料 |
| POST | `/api/work-orders/{id}/safety-permits/review` | 维修主管 | 是 | 仅 `accepted`/`returned`/`paused`/`in_progress`；`{expected_version, decisions:[{check_code, decision:"approve"|"reject", comment}]}`；`decisions` 必须非空、仅针对最新版本待审批项、不得含阻断项/未知/重复 code，否则 400 `VALIDATION_ERROR`；若放行需要但阻断项或审批项跨班，则 409 `INVALID_TRANSITION` 并提示重新确认；全满足生成 `RELEASE` 并写当班有效期 |
| GET | `/api/work-orders/{id}/safety-permits` | 按数据范围 | — | 许可版本历史 + 每版检查项（提交人/审批人/时间）；完整/维修工视图含 `valid_from`、`valid_until`（仅 `RELEASE` 非空，旧票为空） |
| POST | `/api/work-orders/{id}/start` | 维修工 own | 是 | **开工/返工重新开工**：`accepted → in_progress`（创建 `repair_cycle(cycle_no=1, is_rework=false)`）或 `returned → in_progress`（创建 `cycle_no = 当前最大+1, is_rework=true`）；body `{expected_permit_version}`；锁工单行后以同一操作时刻校验最新许可版本一致、`RELEASE`、`valid_from <= now < valid_until`、按当前 `sla_class` 标准集合的阻断项均由当前 `assigned_to` 于评估班次提交且审批项于评估班次审批，否则 409 `PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`；仅当工单关联活跃停机时将设备重算为 `maintenance`（`retired` 不变） |
| POST | `/api/work-orders/{id}/pause` | 维修工 own、维修主管 | 是 | `{reason:"waiting_parts", note?, parts:[{part_id, quantity}]}`：`note` 可选 ≤200 字；`parts` 必填 1–20 项且 `part_id` 不重复，每项 `quantity` 为十进制字符串 >0、≤`9999999999.99`、最多两位小数，备件不存在 400；`accepted/in_progress → paused`；**从 `accepted` 进入时必须最新安全许可为 `RELEASE`**，否则 409 `SAFETY_PERMIT_NOT_RELEASED`；锁工单行后按 `part_id` 升序锁备件，写 `work_order_pause`（含 `note` 与 `issue_baseline_movement_id`=当时最大 `issue` 流水 ID）+ `work_order_pause_part` + 工单快照 `pause_note/pause_reason/paused_from_status/pause_started_at`，`note` 与 `parts` 进审计 after；响应在工单信封上新增 `parts`（`part_id/part_code/part_name/unit/required_quantity`）；通知备件员+主管；未关联停机不改变设备状态 |
| POST | `/api/work-orders/{id}/continue-repair` | 维修工 own、维修主管 | 是 | `paused → in_progress`；body `{expected_permit_version, expected_pause_id, conditions_unchanged:true}`；缺/非法 `expected_pause_id` 或缺失/false `conditions_unchanged` 在 claim 前 400 `VALIDATION_ERROR` 且不写幂等记录；锁工单行后以同一时刻校验最新许可版本一致、`RELEASE`、当班有效且人员/检查依据满足（否则 409 `PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`）；打开暂停编号与 `expected_pause_id` 不一致（新幂等键）→ 409 `INVALID_TRANSITION`，不闭合暂停；同键同体重放返回首次缓存 200、不重复执行；有缺料明细时按暂停基线逐项核对已发数量，不足 → 409 `CONTINUE_CONDITION_NOT_MET`；全部满足闭合暂停并续/建周期；审计 `work_order.resumed` after 记 `pause_id`、`conditions_unchanged:true`、`confirmed_by`、`permit_version`；无周期建 `cycle_no=1`，有周期累加 `pause_seconds`；未关联停机不改设备状态 |
| PUT | `/api/work-orders/{id}/repair-record` | 维修工 own | 是 | `{cause, measures, test_result, labor_hours}`；仅 `in_progress` 且当前维修周期未提交验收；upsert 当前周期记录；媒体过滤器按 `PUT` 登记并在 claim 前对非 JSON `Content-Type` 返回 415（第五轮 P2-02） |
| POST | `/api/work-orders/{id}/attachments` | 按 `owner_type` 矩阵（见 §4.7）：`report`→操作工（仅自己报的）、维修工（被指派给自己的或自己报的）、维修主管；`repair_record`→仅当前负责维修工（`in_progress` 当前周期）；`acceptance_record`→操作工（本车间设备/自己报的；仅在验收记录生成后，`passed→pending_close` 或 `rejected→returned`） | 是 | **（后续未实现）** `multipart`：`file`、`owner_type`（`report`/`repair_record`/`acceptance_record`）、`owner_id`；`owner_type=report` 时 `owner_id` 必须等于工单 id；`repair_record`/`acceptance_record` 时 `owner_id` 必须是对应记录且属于本工单（否则 400 `ATTACHMENT_OWNER_MISMATCH`）；jpeg/png/webp ≤5MB；每个归属对象 ≤5 张（上传事务先锁 `work_order` 行后计数，计数含 `pending`+`stored`、不含 `missing`，超过返回 409）；临时文件路径含幂等记录 id/随机上传实例，先占位再落盘（详见 §3）；`storage_status=pending` 提交后落盘；成功上传写 `audit_log(action='attachment.uploaded')`；返回 `{id, file_name, mime_type, size_bytes, storage_status}` |
| GET | `/api/attachments/{id}` | 操作工（本车间 + 自己报的）、维修工（own 或自己报的工单）、维修主管；备件员不可 | — | **（后续未实现）** 下载/预览附件；越界 404；`storage_status != stored` 或文件缺失 → 409 `ATTACHMENT_NOT_AVAILABLE`；成功下载写 `audit_log(action='attachment.downloaded')`（读取接口，不需要幂等键） |
| POST | `/api/work-orders/{id}/submit-acceptance` | 维修工 own | 是 | 无 body（仅空体，非空 400）；`in_progress → pending_acceptance`；要求当前周期 `repair_record` 完整；结束维修周期；写 `first_submitted_at`（首次）、判定解决 SLA；通知报修人 |
| POST | `/api/work-orders/{id}/acceptance` | 操作工（本车间/自己报的） | 是 | `{result:"passed"|"rejected", comment, rework_reason?}`；**不接收附件**；passed → `pending_close`（**释放 `active_dedup_key`，不再属开放工单**；当前工单确实关联活跃停机时：无其他停机活跃工单即结束停机、`ended_at`=本时间、设备重算为 `running`（`retired` 不变），未关联活跃停机时 `equipment.status` 与 `updated_at` 均不变；`pending_close` 不算停机活跃工单；不改 `primary`/`linked`；之后同设备同故障的新报修/告警新建工单）；rejected → `returned`（`rework_reason` 必填）并同事务生成新安全许可版本（检查项重置、`HOLD`）；通知主管/维修工。`acceptance_record` 附件只在验收记录生成后（passed→`pending_close` 后或 rejected→`returned` 后）由操作工通过附件接口上传，归属本次 `acceptance_record.id` |
| POST | `/api/work-orders/{id}/close` | 维修主管 | 是 | 无 body（仅空体，非空 400）；`pending_close → completed`；锁工单行；仅存在 `active`/`partially_issued` 预占（未发剩余预占）→ 409 `ACTIVE_RESERVATION_ON_CLOSE`；`issued`/`released` 中已发未退部分视为已消耗，关单不强制退库、也不自动退库（仍允许自愿退库）；通知维修工+报修人 |
| POST | `/api/work-orders/{id}/cancel` | 维修主管 | 是 | `{reason}`；仅 `pending_dispatch`/`assigned`/`accepted`/`paused`（且无任何维修周期）；**`cancelled` 只由本接口产生**；锁顺序：先无锁读工单取 `equipment_id`，**无条件先锁 `equipment`**，再按 `work_order` → `spare_part`（id 升序）→ `spare_part_reservation`（id 升序）→ 打开的暂停 → 活跃停机加锁（候选预占查询仅锁预占行 `FOR UPDATE OF r`），取得全部相关锁后再统一取 `now`，锁后复核工单状态与停机关联；**同一事务**：①若当前 `paused`，闭合打开的 `work_order_pause`（`ended_at`=操作时间、`duration_seconds`），更新工单 `pause_ended_at`=操作时间并**保留最近一次暂停快照**（不清空 `paused_from_status`/`pause_reason`/`pause_note`/`pause_started_at`）；②对该工单**全部**预占只释放剩余预占（`active`/`partially_issued` → `released`），**不再自动退库**：已发未退的 `issued_quantity - returned_quantity` 保留在预占与库存中形成待退库任务（响应 `pending_returns` 列出 `reservation_id/part_id/part_code/part_name/unit/quantity`，`released_reservation_ids` 列出本次释放剩余预占的 id；审计 after 记 `pending_returns`，不写 `spare_part.returned`/自动 `return` 流水）；③关联停机重算/结束（若取消的是 `primary`，先把原 `primary` 行改 `linked`，再把最早活跃 `linked` 提升为 `primary`；无活跃工单则停机结束；设备状态只按当前活跃停机关联的 `in_progress` 工单重算，不改 `retired`）、`active_dedup_key` 释放、写审计、通知 |
| POST | `/api/work-orders/{id}/corrections` | 维修主管 | 是 | **（后续未实现）** 仅 `completed`：`{reason, changes}`；追加 `work_order_correction`，不改原记录 |
| POST | `/api/source-events/{event_row_id}/dedup-review` | 维修主管 | 是 | body `{decision:"resolved_merged"|"resolved_separate", comment}`，`comment` 必填（≤500 字，缺失/空 → 400 `VALIDATION_ERROR`）；仅 `pending` 状态可裁决；记录裁决人/时间/意见 + 审计。`resolved_merged`=确认并入原单；`resolved_separate`=经核实不属于原工单故障/非重复：判定为不同问题 ≠ 自动建单，不自动建单也不迁移来源事件（来源事件仍挂原工单作追溯），需按正确 `fault_type_code` 由报修人重新报修；不同 code 可立即新建，同 code 仍须等原单进入 `pending_close`/完成/取消后新建 |

说明：
- 报修创建：如果 `description` 同时命中其他故障类型别名而 `fault_type_code` 明确指向已有开放工单（或原本就命中同 code 开放工单）→ 并入该唯一开放工单并标记 `content_conflict`（pending）；若调用方未给 `fault_type_code`（仅告警或自由文本）且映射不唯一 → 400 `FAULT_TYPE_AMBIGUOUS`，不建单、不写来源事件。
- 报修创建遇到同设备同 `fault_type_code` 开放工单：不新建，写 `equipment_event` + `work_order_source_event`，返回 200 `{merged:true, work_order_id, order_no, dedup_review_status}`；并发创建首个 201、其余 200（`active_dedup_key` 唯一键捕获后查回原单）。
- 重复来源事件：同 `(source_type, source_event_id)` 同 hash → 200 `{duplicate:true, work_order_id}`；不同 hash → 409 `SOURCE_EVENT_CONFLICT`。
- `start`/`continue-repair` 都先锁 `work_order` 行，再读最新安全许可，以同一操作时刻 `now` 校验版本、有效期与当前班次检查项/人员，杜绝“读到旧 RELEASE 后被并发改成 HOLD 或已过班次仍开工”。

### 4.3 备件
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| GET | `/api/spare-parts` | 备件员、维修主管（完整）；维修工（仅目录字段：id、part_code、name、unit、available_quantity） | — | 库存列表（现有/预占/可用/已发料/已退库/安全库存） |
| GET | `/api/spare-parts/{id}/movements` | 备件员、维修主管 | — | 库存流水 |
| GET | `/api/spare-parts/return-tasks` | 备件员、维修主管 | — | 待退库任务（仅已取消工单的已发未退预占）：`?page=&size=`（默认 20，最大 100，越界 400 `VALIDATION_ERROR`）；按 `cancelled_at(work_order.updated_at) desc, reservation_id asc` 分页；item 字段 `reservation_id/work_order_id/order_no/cancelled_at/part_id/part_code/part_name/unit/issued_quantity/returned_quantity/pending_return_quantity`；不建任务表，退库核销后自动消失 |
| POST | `/api/spare-parts/{id}/receive` | 备件员 | 是 | `{quantity, note?}`；`quantity > 0` 且单笔 ≤ `9999999999.99`；锁备件行，`on_hand += quantity`；累计超 `999999999999999999.99` → 409 `STOCK_LIMIT_EXCEEDED`；写流水+审计；不自动恢复暂停 |
| POST | `/api/work-orders/{id}/reservations` | 维修工 own | 是 | `{part_id, quantity}`；`quantity > 0`；仅工单状态 `accepted`/`in_progress`/`paused`/`returned` 可预占（其他状态 → 409 `INVALID_TRANSITION`）；锁工单+备件行；先检查目标 `reserved_quantity` 累计上限（超限 → 409 `STOCK_LIMIT_EXCEEDED`），再检查可用库存（不足 → 409 `INSUFFICIENT_STOCK`，不写预占）；成功 201 预占 |
| GET | `/api/work-orders/{id}/reservations` | 操作工（本车间设备 + 自己报的，只读）、维修工（own 或自己报的工单）、维修主管、备件员 | — | 该工单预占及发料/退回/释放情况 |
| POST | `/api/reservations/{id}/issue` | 备件员 | 是 | `{quantity}`；`quantity > 0`；锁工单→备件→预占；单次逻辑命令在静态校验后、幂等 claim 前固化首次无锁读预占快照（1213/1205 整事务重试间复用；已完成成功键优先重放，成功键不同请求哈希冲突仍 409 `IDEMPOTENCY_KEY_CONFLICT`；预占不存在在 claim 前仅记录缺失、获得执行权后才 404 且无残留幂等记录）、每轮锁后快照变化 → 409 `RESERVATION_EXCEEDED`；条件原子更新；支持部分发料；超出剩余或库存不足 → 409 `RESERVATION_EXCEEDED`/`INSUFFICIENT_STOCK`；累计超限 → 409 `STOCK_LIMIT_EXCEEDED` |
| POST | `/api/reservations/{id}/return` | 备件员 | 是 | `{quantity}`；`quantity > 0`；仅状态 `issued`/`partially_issued`/`released` 且 `issued_quantity > 0`；`quantity <= issued_quantity - returned_quantity` 且备件 `returned_quantity + quantity <= issued_quantity`（否则 409 `RETURN_EXCEEDED`）；首次快照在静态校验后、claim 前固化、跨整事务重试复用、锁后快照变化 → 409 `RETURN_EXCEEDED`；预占不存在同样仅在获得幂等执行权后 404（成功键冲突 409 优先）；累计超限 → 409 `STOCK_LIMIT_EXCEEDED`；全部已发料退回后预占状态 `returned`，否则保持原状态；`on_hand += qty`、`returned += qty`、预占 `returned_quantity += qty` |
| POST | `/api/reservations/{id}/release` | 维修主管 | 是 | 无 body（仅空体，非空 400）；锁工单→备件→预占（全局顺序）；仅 `active`/`partially_issued`；首次快照在静态校验后、claim 前固化、跨整事务重试复用、锁后快照变化 → 409 `INVALID_TRANSITION`；预占不存在同样仅在获得幂等执行权后 404（成功键冲突 409 优先）；释放剩余预占（`reserved -= 剩余`、`released_quantity += 剩余`、`released`）；已发料不退，走退库（`released → returned` 路径）；取消工单只释放剩余，不自动退库，已发未退转由 `/api/spare-parts/return-tasks` 跟踪 |

### 4.4 安全许可版本示例
`POST /api/work-orders/{id}/safety-confirmations`（`accepted`/`returned`/`paused`/`in_progress`）：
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
- **初始版本语义（冻结）**：无许可记录时 `latest_version=0`（不落库 version=0 行，等价于尚无许可/HOLD）；首次确认必须 `expected_version=0`，服务端按设备等级生成检查项（A/B → full 5 阻断 + 2 审批；C → simplified 仅 loto）并生成 `version=1`，不复制上一版本。有记录时最新版本 = `max(version)`。
- `expected_version` 必须是当前 `latest_version`（无记录为 0）；不一致 409 `PERMIT_VERSION_CONFLICT`；主管审批要求 `latest_version >= 1`。
- 维修工重新提交安全确认时审批项重置为 `pending`；主管只改被决策的审批项。转单批准、验收不通过时若 `latest=0` 生成 `version=1`，否则 `latest+1`，检查项按设备等级生成后全部 `pending`、`result=HOLD`。
- C 类设备（`criticality=C`）：提交只接受 `loto` 一项；返回版本 `risk_level="simplified"`，满足即 `RELEASE`，无需主管审批。
- `start` 示例 body：`{"expected_permit_version": 2}`；`continue-repair` 示例 body：`{"expected_permit_version": 2, "expected_pause_id": 12, "conditions_unchanged": true}`。版本不一致 409 `PERMIT_VERSION_CONFLICT`；版本一致但结果非 `RELEASE`、旧票缺有效期、已过有效期、人员或检查依据不满足 409 `SAFETY_PERMIT_NOT_RELEASED`；`continue-repair` 新键携带非当前暂停编号 409 `INVALID_TRANSITION`。
- `accepted` 状态下未放行就 `pause` → 409 `SAFETY_PERMIT_NOT_RELEASED`。

### 4.5 AI 助手

> **第三阶段当前实现（2026-12-26）**：只实现 `POST /api/work-orders/{id}/advice` 与 `GET /api/agent-runs/{id}`（OpenAPI `createWorkOrderAdvice`/`getAgentRun`）；**不实现** `agent_review` 复核队列、重开、版本并发和通知接口，表中相关行标“后续未实现”。**P0 已完成、P1 已完成、P2 已完成、P3 已完成、P4 已完成、P5 已完成**：`getRun` 的 `requested_by` 全文资格、从 `agent_run.output` 读取 `causes`/`steps`、`advise` 旧键回放绑定原运行与当前快照（不一致 409 `INVALID_TRANSITION`）已在代码落地并有单元测试与 VM 真实 MySQL 集成测试覆盖（`AgentAdviceMySqlIntegrationTest` 5/5，含相似历史三层与三视图字段白名单）；P1 权限码注册、38 个权限码与 41 个业务权限 operation 扩展完成；P2 41 个业务权限 Handler 使用单一 `hasAuthority('权限码')` 并通过严格契约与 164 格 HTTP 权限矩阵（82 允许/82 拒绝）；P3 读取范围/投影收口并采用精确车间编码匹配；P4 写操作归属收口，同角色跨用户与报修人只读跨用户写拒绝测试通过；P5 完成 AI 越界访问内部 reason 标记与脱敏 `authz_denied` 日志、会话认证状态矩阵与安全边界验证；当前认证为服务端会话 Cookie + Header-only CSRF + WebSocket Cookie/Origin 鉴权（无 JWT）。
> - `POST` 仅当前被指派维修工本人且工单 `in_progress` 可调用；要求 `Idempotency-Key`；body 可选 `{query}`（≤500 字）；权限/当前状态校验先于同键回放，暂停/完成/转派后不回放完整正文（409 `INVALID_TRANSITION`，数据范围外 404）。已完成旧键回放须从缓存 `agent_run_id` 绑定原运行并核对当前快照（`work_order_id`、`requested_by`、`request_hash`、`idempotency_record_id`、原 `snapshot_stale=false`、状态历史/周期/许可版本）；不一致、原运行缺失或无法确认时 409 `INVALID_TRANSITION`，不回正文、无成功回放头、不重新调用模型，保留原 completed 记录；超过 24 小时按新请求处理。首次调用过程中快照失效仍返回 HTTP 200、`snapshot_stale=true`、`display_reason=STALE_SNAPSHOT`、正文数组清空。
> - 响应字段以 `AgentAdviceResponse` 为准：`agent_run_id`、`status`、`evidence_label`、`evidence_conflict`、`display_reason`、`input_redacted`、`redacted_fields`、`context_summary`、`snapshot_stale`、`causes`、`steps`、`part_suggestions`、`citations`、`local_excerpts`、`review_required`；失败/降级 HTTP 200 仍完成幂等记录。`review_required` 仅前端提示，不创建复核任务。
> - 90 秒端到端预算由 Java 入口计算，向 Python 传 `budget_ms` 并预留 `JAVA_FINISH_RESERVE_MS`（默认 10s）；模型调用异常（timeout/connection/429/5xx）由 Python 降级一次 `LLM_GENERATION_FALLBACK_MODEL`（线上 `qwen3.7-flash`）；充分性裁判 `JUDGE_INVALID` fail-closed。
> - AI 阶段新增表为 `agent_run`（V10；V11 增加 `sufficiency_judge json null` 裁判诊断列），会话阶段新增 `user_session`（V12）；原始 `alarm_code`/`source_fault_code` 默认不外发，只传标准 `fault_type_code` 与白名单字段；人员/联系方式等经 Java `ai-redact-v1` 脱敏写入 `redacted_fields`，当前未启用输入防泄漏第三层增强。
> - `GET /api/agent-runs/{id}`：维修主管返回 `view=audit`（含白名单化的 `sufficiency_judge` 诊断，不含密钥/完整 Prompt/原始响应/裁判自由文本 `reason`；`usage`/`stage_timings`/`model_citation_stats` 的受控字段边界见设计文档）；发起人本人（`requested_by`）+ 当前被指派 + `in_progress` + 快照一致时返回 `view=full`，非发起人即使当前被指派且快照匹配、或发起人仍有查看资格但暂停/完成/快照不一致时返回 `view=summary`（仅摘要，不含正文数组），失去工单查看资格/不可见 404；操作工、备件员 403。

| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/work-orders/{id}/advice` | 维修工 own（仅 `in_progress`） | 是 | 第三阶段已实现；请求体可选 `{query?}`（≤500 字）；返回 `{agent_run_id, status, evidence_label, evidence_conflict, display_reason, input_redacted, redacted_fields, context_summary, snapshot_stale, causes, steps, part_suggestions, citations, local_excerpts, review_required}`；幂等/权限/预算/状态与快照回放规则以 [ai-assistant.md](ai-assistant.md) §2、§5 与本文 §3、§4.5 为准 |
| GET | `/api/agent-reviews` | 维修主管 | — | **MVP 未实现（后续阶段）**：复核队列 |
| POST | `/api/agent-reviews/{id}/review` | 维修主管 | 是 | **MVP 未实现（后续阶段）**：主管复核决策 |
| POST | `/api/agent-reviews/{id}/reopen` | 维修工 own | 是 | **MVP 未实现（后续阶段）**：补证据重开 |
| GET | `/api/agent-runs/{id}` | 发起该运行记录的维修工本人、维修主管 | — | 第三阶段已实现：主管 `view=audit`；维修工须 `requested_by` 为本人且当前被指派、`in_progress`、快照一致才 `view=full`，非发起人或暂停/完成/快照过期时仍有查看资格为 `view=summary`；无查看资格/数据范围外 404；操作工、备件员 403 |

- 当前只读 AI 语义（以 [ai-assistant.md](ai-assistant.md)、[ai-sufficiency-judge.md](ai-sufficiency-judge.md) 与 OpenAPI 为准）：
  - `causes` ≤5 条（每条 ≤200 字、≥1 个有效 `citation_id`）、`steps` ≤10 条（≤300 字、≥1 个有效 `citation_id`）、`part_suggestions` ≤5 项（`part_code` 必须存在于请求附带的固定备件目录，数量正数、≥1 个有效引用；无效项丢弃并写 `part_suggestion_drops` 审计）；缺引用/悬空引用/格式错误按 `MODEL_UNPARSEABLE` 降级。
  - Python 与 Java 双端做危险操作模式过滤（带电拆装/作业、强制启停、绕过安全许可、拆安全联锁等，跳过否定/后果描述语境）；命中丢弃全部 AI 建议、保留 `local_excerpts`、`error_code=MODEL_OUTPUT_UNSAFE`，按失败受控降级并写审计（不建复核队列）。
  - `local_excerpts` 来自本地检索（可含 `local_only`，不发给模型）；`citations` 只能来自 `confirmed + external_ok` 且带完整元数据/摘录哈希；Python 返回 `sent_chunks` 与 `sent_chunk_ids` 供 Java 按 allowlist 二次核对。
  - Python 调用模型前强制 allowlist 门禁（allowlist 缺失/版本不符/chunk 未许可或哈希不符 → 不调用模型，`LICENSE_ALLOWLIST_GATE_FAILED`）；Java 收到响应后二次校验 allowlist、`citations ⊆ sent_chunks`、摘录原文子串与 `excerpt_hash`，失败按 `LICENSE_VALIDATION_FAILED`/`OUTPUT_UNVERIFIED` 降级并写审计。
  - 生成前充分性裁判：仅 `sufficient` 进入生成；`partial/insufficient` 返回 `no_evidence`、`conflict` 返回 `manual_review_required + evidence_conflict=true`；裁判 JSON/schema/quote 校验失败记 `error_code=JUDGE_INVALID` 并 fail-closed（不降级、不生成，对外 `display_reason=MODEL_FAILED`）；裁判诊断仅审计视图返回。
  - 模型异常降级：生成与裁判各自仅在 timeout/connection/429/5xx 时降级一次到 fallback 模型；结构/引用/危险词校验失败不触发模型降级。
  - 输入防泄漏第三层（与 `local_only` 最长公共子串/shingle/标题指纹）为可选后续增强，当前未启用；当前 `input_redacted` 来自 Java PII 规则脱敏。无 `agent_review`/通知写入；`review_required` 仅前端提示。
  - 失败/降级仍返回 HTTP 200 并完成幂等记录，字段见 `AgentAdviceResponse`；公开响应不暴露原始 `error_code` 或裁判自由文本。

### 4.6 通知与报表

> **现状（2026-12-27）**：`GET /api/reports/sla` 与既有 `/api/audit-logs` 已实现并进入 OpenAPI；通知中心、`/api/reports/dashboard`、`/api/reports/summary`、`/api/reports/spare-consumption` 仍未实现，仅保留 v14 产品口径供后续阶段参考。

| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| GET | `/api/notifications` | 已登录（仅自己） | — | `?unread=true`，按时间倒序 |
| POST | `/api/notifications/{id}/read` | 本人 | 天然幂等 | 标记已读 |
| POST | `/api/notifications/read-all` | 本人 | 天然幂等 | 全部已读 |
| GET | `/api/reports/dashboard` | 维修主管 | — | 工作台实时快照（见口径 3.7）；“当前超时工单数”统计 `status not in ('completed','cancelled')` 且已超时未达成的工单 |
| GET | `/api/reports/summary?from=&to=` | 维修主管 | — | 一次返回 MTTR、停机、故障排行、备件消耗、SLA 达成率；`from`/`to` 必填且区间 ≤366 天，非法 400 `VALIDATION_ERROR` |
| GET | `/api/reports/sla?from=&to=` | 维修主管 | — | **已实现**；仅统计创建时间在 `[from,to)`、查询时未取消且 `due_*` 非空的工单，返回 `from/to/timezone/definition` 与 `response`/`resolve` 的 `{breachedCount, validCount, overdueRate}`（0–1 小数最多 4 位，无有效样本 null）；`from`/`to` 必填带偏移 ISO-8601，按上海时区解释，区间 ≤366 天 |
| GET | `/api/reports/spare-consumption?from=&to=` | 维修主管、备件员 | — | 备件净消耗；`from`/`to` 必填且区间 ≤366 天 |
| GET | `/api/audit-logs` | 维修主管 | — | 审计查询：`object_type`、`object_id`、`actor_id`、`action`、`from`、`to`、`page/size`，按 `created_at` 倒序；对应工单详情投影中的“主管审计页” |

报表口径以 [SLA与运营规则](operations-rules.md) 为准：当前已实现的 `GET /api/reports/sla` 只统计 `due_*` 非空的工单，响应体带 `from`、`to`、`timezone`、`definition`，其中 `definition` 明示 `[from,to)`、查询时未取消、暂停扣除与终值不可改等口径，以及区间后取消会改变历史结果的已声明限制；其余后续报表仍统一按查询时当前主数据快照（非历史时点复原）口径设计。

### 4.7 工单详情与附件按角色投影（DTO，冻结）

> **现状提示**：当前工单详情只返回已实现数据（含 AI 诊断入口由前端独立调用）；表中的附件、转单、主管 AI 复核记录（`agent_review`）、通知摘要均为后续未实现字段，当前不下发。
`GET /api/work-orders/{id}` 与列表接口按角色返回裁剪后的字段，越权字段不下发（不是前端隐藏）；无数据范围 404。**第一阶段字段精确集合以 [phase1-decisions §5](contracts/phase1-decisions.md) 与 `openapi/equipops-v1.yaml` 为准**；下表为 v14 全量产品设计，其中附件、转单、AI 运行/复核、通知摘要、审计原文等后置块第一阶段均不下发。

| 内容块 | 维修主管 | 操作工（scope） | 维修工（own 或自己报的） | 备件员（领用关联） |
|---|---|---|---|---|
| 基础字段（编号/设备/状态/故障类型/描述/优先级/时间线） | ✓ | ✓ | ✓ | ✓（仅编号/设备/状态/故障类型/负责人/时间） |
| 来源事件（含疑似重复原因/裁决） | ✓ | 只读摘要（事件时间/来源，不含裁决意见） | ✓（不含其他角色审计） | — |
| 转单申请与审批记录（后续未实现） | 后续设计 | — | 后续设计 | — |
| 安全许可版本与检查项 | ✓（含证据/审批人/意见） | 仅当前结果摘要（result、version、evaluated_at） | ✓（全部版本、检查项、证据、审批人/时间） | — |
| 维修记录（原因/措施/测试结果/工时） | ✓ | —（不可见全文） | ✓ | — |
| 验收记录（结果/意见/返工原因/验收人/时间） | ✓ | ✓ | ✓ | — |
| 附件列表与下载（后续未实现） | 后续设计 | 后续设计 | 后续设计 | — |
| 备件预占/发料/退库 | ✓（含价格） | 只读预占摘要（不含单价） | ✓ own 工单（不含单价/成本） | ✓（完整库存/流水相关字段） |
| AI 运行（已实现）/复核内容（后续未实现） | ✓（仅运行；复核未实现） | — | ✓ own 工单（仅运行；复核未实现） | — |
| 通知摘要（后续未实现） | 后续设计 | — | — | — |
| 审计日志原文 | ✓（主管审计页） | — | — | — |

- **附件上传/对账（后续未实现，v14 设计保留）**：附件 `owner_type` 上传/下载角色见 §4.2 上传接口与 §4.7 上表：`report` 上传=操作工（自己报的）/维修工（own 或自己报的）/维修主管；`repair_record` 上传=仅当前负责维修工（`in_progress` 当前周期）；`acceptance_record` 上传=操作工（本车间/自己报的，仅在验收记录生成后：passed→`pending_close` 后或 rejected→`returned` 后）；备件员不能上传或下载任何附件；下载越权 404。维修工对自己报的他人工单只读查看 + 可上传/下载 `report` 报修附件，不可接单/操作。
- 附件上传成功写 `audit_log(action='attachment.uploaded')`，下载成功写 `attachment.downloaded`；缺失文件对账写 `attachment.missing`（均属后续未实现）。
- **子资源同样套用本表投影**：当前已实现子资源 `GET /api/work-orders/{id}/safety-permits`、`GET /api/work-orders/{id}/reservations` 等按角色裁剪字段——操作工在 `/safety-permits` 只得到当前结果摘要（result/version/evaluated_at），不得看到证据、审批意见或历史版本明细；操作工在 `/reservations` 只得到预占摘要（不含单价）；越权字段一律不下发。维修工仅对 own 工单或被指派给自己后可操作，自己报的他人工单只读。`transfers`/`attachments` 属后续未实现接口，不在当前投影范围。

## 5. Python Agent 内部接口（仅 Docker 内网，不对公网暴露）

- `GET /health`（内网无鉴权）：返回 `status`（ok/degraded）、`model_configured`、`generation_fallback_configured`、`sufficiency_judge_configured`、`index_ready`、`index_version`、`allowlist_ready`、`index_error`。
- `GET /metrics`：Prometheus 文本指标（见 [observability.md](observability.md) §3.3）。
- `POST /advise`：
  - **服务认证**：要求 `X-Internal-Token` = `AGENT_INTERNAL_TOKEN`（≥32 字节，不入库）；Python 常数时间比较，缺失/错误 401。Java 调用失败（401/不可达/超时/坏 JSON）按服务不可用降级并写审计。
  - 请求（Pydantic `AdviceRequest`，`extra="ignore"`）：`{budget_ms, context_version, query, work_order, equipment, telemetry, events[], current_repair, history[], parts[]}`；`work_order`/`equipment`/`telemetry` 等为 Java 快照白名单字段，`query` 由 Java 脱敏并校验 ≤500 字。
  - 处理：
    1. 本地检索：SQLite FTS5/BM25，本地展示路（可含 `local_only`，返回 `local_excerpts`）与模型路（仅 `confirmed + external_ok`）分开；
    2. top-1 阈值初筛，低分直接 `no_evidence`；对模型路候选按预算裁剪父块；
    3. allowlist 前置门禁（版本、chunk 元数据、`file_hash/text_hash` 全部匹配）；失败不调用模型；
    4. 充分性裁判（`judge-v3-2026-12-24`，JSON Object + 严格校验，`sufficient` 且 quote 原文校验通过才继续；校验失败 `JUDGE_INVALID` fail-closed；模型调用异常可降级一次 `LLM_JUDGE_FALLBACK_MODEL`）；
    5. 生成（JSON Object + 严格 schema；模型异常可降级一次 `LLM_GENERATION_FALLBACK_MODEL`；关闭 thinking）；校验 `causes/steps/part_suggestions` 引用绑定、固定备件目录、危险词、引用摘录为 chunk 原文子串并计算 `excerpt_hash`；
    6. 输出字段：`status, evidence_label, evidence_conflict, causes, steps, part_suggestions, part_suggestion_drops, citations, local_excerpts, model{name,version}, temperature, index_version, prompt_hash, sent_chunk_ids, sent_chunks, error_code, skip_reason, license_validation, usage, attempt_count, stage_timings, raw_response_sha256, model_citation_stats, sufficiency_judge, context_version, input_redacted, redacted_fields, redaction_methods`。
  - 安全约束：`sent_chunk_ids`/`citations` 只能来自 `confirmed + external_ok` allowlist；`local_only` 不得进入 `sent_chunks`；不保存完整 prompt 原文（仅哈希）；`agent_run` 版本校验使用 `index_version`，`corpus_version` 仅为人工标签。
  - 失败映射：模型失败且本地有摘录 → `degraded/manual_review_required`；无本地摘录或检索失败 → `failed/manual_review_required`；无 external 候选 → 不调用模型；`local_excerpts` 始终可供展示。对外 HTTP 状态、`display_reason` 与落库字段以 OpenAPI/[ai-assistant.md](ai-assistant.md) 为准。

## 6. 事务与并发约定（实现约束）

- **全局加锁顺序（条件前缀，所有路径唯一）**：
  - 涉及设备/停机的路径（建单/告警处理、`/start`、`/continue-repair`、`/pause`、`/submit-acceptance`、`/acceptance` 的 passed 分支、`/cancel` 等**一切会写 `equipment.status` 或停机关联的迁移**；`/cancel` 无条件先锁设备）：`equipment` 行 → `work_order` 行（多张按 `id` 升序）→ `spare_part` 行（按 `id` 升序）→ `spare_part_reservation` 行（按 `id` 升序）。
  - 不涉及设备的库存路径（预占、发料、退库、释放、关单）：`work_order` 行 → `spare_part` 行（按 `id` 升序）→ `spare_part_reservation` 行（按 `id` 升序）。
  - `receive` 只锁 `spare_part` 行；安全许可提交/审批及不写 `equipment`/`downtime` 的纯工单迁移只锁 `work_order` 行。
  - 需要锁预占但尚未知 `part_id` 时，先无锁读取候选预占的 `part_id` 集合，锁备件行后再锁预占行并复核状态；释放、取消、发料、退库、预占、关单全部遵守同一条件前缀顺序。
- 状态迁移用条件更新：`update work_order set status = ? where id = ? and status = ?`；影响行数 0 → 409（或按唯一键判断为幂等回放）。关闭状态历史使用 `where work_order_id=? and left_at is null and entered_at <= ?` 并断言恰好更新 1 行，否则抛错回滚整个事务；`work_order_status_history.left_at` 受数据库约束 `left_at is null or left_at >= entered_at`（V5，第三轮 P2-02）。
- 创建工单：事务内先锁 `equipment` 行 → 插入 `work_order`（`active_dedup_key` 唯一索引）——捕获 `DuplicateKeyException` 后查回开放工单并追加来源事件，返回 200；人工报修同事务写 `equipment_event(manual_report)` 与 `work_order_source_event`。
- 取消（`/cancel`）：先无锁读工单取 `equipment_id` → **无条件锁 `equipment` 行** → 锁 `work_order` → 备件（id 升序）→ 预占（id 升序，选择开放预占的加锁 SQL 仅锁预占行 `FOR UPDATE OF r`，不锁不参与取消的已退预占对应备件）→ 打开的暂停 → 活跃停机；取得全部相关锁后再统一读取 `now`（锁定阶段/执行阶段拆分，第三轮 P2-01）→ 锁后复核工单状态与停机关联并按当前活跃停机关联的 `in_progress` 工单重算设备状态（`retired` 不变）；同一事务闭合打开暂停区间（若 `paused`）、改状态为 `cancelled`、对全部预占只释放剩余预占（已发未退保留形成待退库任务，不自动写退库流水）、重算 primary/停机结束（`primary` 被取消时先把原 `primary` 行改 `linked` 再提升最早活跃 `linked`；无活跃工单则停机结束）、释放 `active_dedup_key`。
- 停机：`downtime.active_equipment_id` 生成列唯一索引 + 设备行锁保证每设备一条活跃停机；`downtime_work_order.active_primary_downtime_id` 唯一索引保证每停机一条 primary；并发以先拿到设备行锁者为准；活跃工单集合为空（全部达到 `pending_close`/`completed`/`cancelled`）时停机结束；新停机/回拨 `started_at = min(occurred_at, 锁后 now)`，禁止未来时间（R-01）；`V6` 校正存量 `started_at > created_at` 与 `ended_at < started_at` 的异常停机，保留来源事件 `occurred_at`（第三轮 P2-04）；`primary` 仅在取消时提升，验收通过不改关联关系（R-03）；验收通过仅在当前工单关联活跃停机时重算设备状态（第三轮 P2-05）。
- 安全许可：提交/审批/开工/恢复都先锁 `work_order` 行；许可版本用 `(work_order_id, version)` 唯一 + 期望版本校验；许可状态从 `RELEASE` 变 `HOLD` 与开工/恢复互斥；确认/审批的 `check_code` 静态集合校验按设备等级的阻断项完整性（A/B 五项、C 仅 `loto`、不得含审批项）及最新版本已决项重复审批校验在 claim 前执行（无锁预检，锁内为最终权威，第三轮 P2-06）；确认的等级集合预检传入当前 actor，仅当工单存在且当前维修工为受派人时执行，不存在/越界统一由锁内路径 404（第四轮 P2-04）。
- 库存：按条件前缀锁顺序加锁 + 条件原子更新（见 [领域数据模型](domain-model.md) 2.4 的 SQL 条件）；事务内校验不变量；发料/退库/释放的首次无锁预占快照在静态校验后、幂等 claim 前固化，属于单次逻辑命令并在 1213/1205 整事务重试间复用（每轮仍重新加锁并用首次快照比对；已完成成功键优先重放），锁后若预占快照变化直接 409（第三轮 P1-02、第四轮 P1-02）；累计列 `DECIMAL(20,2)` 超上限返回 409 `STOCK_LIMIT_EXCEEDED`（预占先判累计上限再判可用库存）；并发失败返回 409。
- 关单：锁工单行后检查是否存在 `active/partially_issued` 预占；预占创建、发料、释放、退库都先锁工单行，因此与关单串行。
- **取消的暂停与库存闭包**：若工单 `paused`（仅无任何维修周期可取消），同事务闭合打开的 `work_order_pause` 并保留最近一次暂停快照；对全部预占**只释放剩余预占**（`active`/`partially_issued` → `released`），已发未退数量保留在预占与库存中形成待退库任务（响应 `pending_returns`，不写 `return` 流水、不自动退库）；由备件员通过 `GET /api/spare-parts/return-tasks` 与 `POST /api/reservations/{id}/return` 核销。
- 幂等：`processing` 记录租约 5 分钟 + `owner_token` fencing；业务事务提交时校验 `owner_token` 并写 `completed`，失败整体回滚（`IDEMPOTENCY_OWNER_LOST`）；无 body 接口的幂等请求体为 `null`，非空 body 在 claim 前 400。
- 数据库隔离级别 `READ COMMITTED`（MySQL 8.4）。
- **死锁/锁等待超时重试（第二轮 F-10 统一）**：所有 `@Transactional` 幂等写路径与外部告警接口共用 `TransactionLockRetry`：捕获 MySQL 死锁/锁等待超时（1213/1205）后整事务回滚并重试**最多 2 次（共 3 次尝试）**，业务写入、幂等完成态与审计同事务提交/回滚；重试耗尽统一返回 409 `IDEMPOTENCY_IN_PROGRESS`（不新增错误码），不返回 500。
- **写路径取时（F-03，第三轮补充）**：所有写路径在取得相关行锁后再读取 `now`；`/cancel` 取得全部相关备件/预占/暂停/停机锁后统一取 `now`（第三轮 P2-01）；人工报修/外部告警/模拟告警在取得设备行锁以及并入已有开放工单时的 `work_order` 行锁后再确定最终 `now` 并重新校验事件窗口，人工报修缺省 `occurred_at` 使用最终 `now`，校验通过后才写来源事件/停机/审计（第四轮 P2-03）；状态历史、暂停区间、验收/取消/停机时间使用同一锁后时钟；时长/区间经 `TimeIntervals` 校验非负，不使用 `Math.max(0, ...)` 掩盖负区间；关闭状态历史额外要求 `entered_at <= now` 且恰好更新 1 行。
- 建单生成 `order_no`：建单事务内 `work_order_no_seq(biz_date CHAR(8) PK, last_seq INT)` 行锁自增，`biz_date` 按 Asia/Shanghai 日界线，`WO-yyyyMMdd-序号`，不补号。
- 二维码换码：同事务撤销旧 token（`revoked` + `revoked_at`）并插入新 active token、更新 `equipment.qr_token_id`；`qr_token.active_equipment_id` 生成列唯一索引保证每设备最多一个 active token。
- 安全许可/工单状态/库存/审批/裁决/AI 调用都在 `audit_log` 留痕（通知为后续未实现）；`trace_id` 贯穿请求日志与审计；审计与日志脱敏（不记 `password_hash`/token/密钥/完整附件内容）。
