# EquipOps API 契约（v14）

> 配套：[设计基线](design.md)、[领域数据模型](domain-model.md)、[角色权限矩阵](permissions.md)、[SLA、通知与报表口径](operations-rules.md)、[测试设计](testing.md)。
> 一期后端：Java（Spring Boot 4.2.1）+ 独立 Python Agent 服务。所有业务接口在 Java；Python 只暴露内部 `/advise`。**当前实现状态（2026-12-24 更新，含第三阶段只读 AI MVP 与生成前充分性裁判）**：Java 核心闭环、第二阶段业务修正、工业数据接入/实时推送与第三阶段只读 AI 辅助诊断已按 [ai-assistant.md](ai-assistant.md) 实现并与 OpenAPI 同步。机器契约与实现为 `openapi/equipops-v1.yaml` 的 **43 个 operation**（含 `/api/work-orders/{id}/advice` 与 `/api/agent-runs/{id}`；**20 个 JSON 请求体路由：19 POST + 1 PUT**），迁移至 **V11**（V10 新增 `agent_run`，V11 为 `agent_run` 增加 `sufficiency_judge`，共 27 张表）。本文保留 v14 全量设计清单；未出现在 OpenAPI 中的接口（设备履历、转单、附件、更正、通知标记、报表、主管 AI 复核队列 `agent_review`、转单队列读取等）及通知写入、SLA 计算、`overdue` 过滤仍属后续阶段。第三阶段与 v14 的差异（权限优先重放、暂停/完成不回放全文、无 `agent_review`、`display_reason`/`context_summary`/`snapshot_stale`、`CONTEXT_OVERFLOW`、原告警码默认不外发、`sufficiency_judge` 仅审计视图返回）以 [ai-assistant.md](ai-assistant.md) 与 OpenAPI 为准。

## 1. 通用约定

- 前缀：`/api`；JSON UTF-8；**时间**：入参一律带偏移 ISO-8601（如 `2026-12-18T17:00:00+08:00`），服务端转 UTC 存储；响应时间一律 ISO-8601 UTC（`2026-12-18T09:00:00Z`）。**数值**：所有 decimal（数量/金额/工时）在 JSON 中用十进制字符串表示，拒绝科学计数法；`id` 一期保证 < 2^53，可用 JSON number。
- 认证：除登录、告警接收与恢复（`X-Alarm-Key`）、健康检查外，所有接口要求 `Authorization: Bearer <JWT>`。
- 角色权限见 [角色权限矩阵](permissions.md)；角色不允许 → 403；资源不存在或不在数据范围 → 404（不暴露是否存在）。
- 分页：`page`（从 1 开始）、`size`（默认 20，最大 100）；列表默认按 `created_at desc` 排序；返回 `{items, page, size, total}`。
- 报表区间：`from`、`to` 必填，区间 ≤ 366 天，非法（缺失/格式错/倒置/超长）→ 400 `VALIDATION_ERROR`。
- 统一错误体：
```json
{ "code": "INVALID_TRANSITION", "message": "工单当前状态不允许该操作", "details": {}, "trace_id": "..." }
```
- HTTP 状态码：未登录/token 无效 401；无权限 403；不存在/越界 404；参数校验 400；状态/并发/幂等/版本冲突 409；媒体类型不兼容 406/415；登录失败或限流 429；成功 200，创建 201。
- 严格请求体：所有 JSON 请求体在 DTO 绑定前经统一严格解析（任意层级重复键拒绝、禁止标量强转、未知字段拒绝、拒绝孤立 UTF-16 代理字符；缺失必填/显式 `null` 按 OpenAPI required/nullable 判定）；外部告警同样在绑定 DTO 前校验原始 JSON，禁止重复键后值覆盖。**无请求体接口**（`POST /api/work-orders/{id}/accept`、`/submit-acceptance`、`/close`、`POST /api/reservations/{id}/release`）只接受空 body：在过滤器（MVC 参数绑定与 multipart 解析之前）直接检查原始请求流——已知 `Content-Length > 0` 直接 400，长度未知/chunked 读取原始流判断是否零字节；确认空体后包装请求使下游看到真正空体（并同时屏蔽 `Content-Type`：`getContentType()`/`getHeader("Content-Type")` 为 `null`、`getHeaders("Content-Type")` 为空枚举，避免 `multipart/form-data` 无 boundary、非法 `Content-Type` 或非法 charset 被下游解析为 415/500），其幂等请求体固定为 `null`。无论缺失 `Content-Type`、`text/plain`、`application/json`、表单（含解析为空参数集合的 `&`/`=`）、合法/非法 multipart、非法 `Content-Type` 或 chunked 非空，任何非空原始字节在 claim 前返回 400 `VALIDATION_ERROR`，不产生幂等记录或业务副作用（第三轮 P3-01、第四轮 P1-03、第五轮 P2-04）。
- 媒体类型（2026-12-20 审计硬化，2026-12-21 第三轮 P1-01、第四轮 P1-01/P2-01、第五轮 P2-01/P2-02 补充）：`/api/**` 仅返回 `application/json`；过滤范围与路由使用与 MVC 一致的应用相对 `RequestPath`（去除 context path、逐段解码）并用 `PathPattern` 匹配，非根 context-path 与合法百分号编码路径段（如编码的 id 或动作段）同样受检。在 Spring Security 认证之后、进入 Controller/幂等执行器之前完成协商——在 Spring 归一化之前对每个原始 `Accept` 头做 RFC 9110 严格语法校验：q 值必须是无引号 qvalue token，拒绝引号包裹（`q=" 1 "`、`q="1"`、`q="0.5"`）、引号内空白、反斜杠/转义 q、非法精度/数值与裸 `*`（通配只能是 `type/*` 或 `*/*`）；随后逐个头值解析后在内部合并（不拼接逗号，跨头未闭合引号仍非法），按 RFC 9110 媒体范围优先级（精确 `application/json` > `application/*` > `*/*`）确定质量值；任一非法范围或非法头值（包括与合法 JSON 范围混合的非法范围）、重复 q、带非 q 媒体参数的范围（不匹配纯 `application/json` 表示，不能覆盖普通 JSON 的 `q=0`）、超过 50 个媒体范围（与 MVC `sortBySpecificity` 一致），以及 `application/json;q=0, */*;q=1` 均 → 406 `NOT_ACCEPTABLE`（精确 `q=0` 压过通配符）；JSON 请求体接口（含 `PUT /api/work-orders/{id}/repair-record` 与 `POST /api/integrations/alarms/recovery`，过滤器登记的方法与路径与 OpenAPI 全部 20 个 JSON 请求体 operation（19 POST + 1 PUT）逐项一致）`Content-Type` 非 JSON → 415 `UNSUPPORTED_MEDIA_TYPE`（无 body 四接口不走 415，按上条返回 400）；协商通过后下游 `Accept` 固定为 `application/json`，且所有成功 JSON 响应显式声明 `application/json`（`JsonContentTypeAdvice`），避免事务提交后才由 MVC 产生 406；失败均为统一 JSON 错误体且不 claim 幂等键、不写业务数据；认证失败仍优先返回 401。

### 1.1 Java HTTP/API 错误码清单（响应体 `code`，仅列实际使用）
`AUTH_INVALID_CREDENTIALS`(401)、`AUTH_ACCOUNT_LOCKED`(429)、`AUTH_RATE_LIMITED`(429：按用户名+IP 限流超限，带 `Retry-After`)、`FORBIDDEN`(403)、`NOT_FOUND`(404)、`METHOD_NOT_ALLOWED`(405：请求方法不被支持)、`NOT_ACCEPTABLE`(406：`Accept` 不兼容 `application/json`)、`UNSUPPORTED_MEDIA_TYPE`(415：请求 `Content-Type` 非 JSON)、`VALIDATION_ERROR`(400)、`EVENT_TIME_OUT_OF_RANGE`(400：`occurred_at` 不在 `[now-24h, now+5min]`)、`FAULT_TYPE_UNKNOWN`(400)、`FAULT_TYPE_AMBIGUOUS`(400)、`IDEMPOTENCY_KEY_REQUIRED`(400)、`IDEMPOTENCY_KEY_CONFLICT`(409)、`IDEMPOTENCY_IN_PROGRESS`(409：幂等记录处理中或事务锁重试耗尽)、`IDEMPOTENCY_OWNER_LOST`(409)、`INVALID_TRANSITION`(409)、`SAFETY_PERMIT_NOT_RELEASED`(409)、`PERMIT_VERSION_CONFLICT`(409)、`INSUFFICIENT_STOCK`(409)、`RESERVATION_EXCEEDED`(409)、`RETURN_EXCEEDED`(409)、`ACTIVE_RESERVATION_ON_CLOSE`(409)、`CONTINUE_CONDITION_NOT_MET`(409)、`SOURCE_EVENT_CONFLICT`(409)、`STOCK_LIMIT_EXCEEDED`(409：库存累计数量超出 `DECIMAL(20,2)` 上限 `999999999999999999.99`)、`INTERNAL_ERROR`(500：未预期服务器错误)。共 27 个第一阶段错误码。`ATTACHMENT_OWNER_MISMATCH`、`ATTACHMENT_NOT_AVAILABLE`、`REVIEW_VERSION_CONFLICT` 属附件/Agent 后置阶段，第一阶段不返回也不纳入 OpenAPI 枚举。

### 1.2 Agent 响应体 `error_code` 清单（非 HTTP 错误码，写入 `agent_run.error_code`）
`MODEL_TIMEOUT`、`MODEL_RATE_LIMITED`、`MODEL_5XX`、`MODEL_BAD_REQUEST`、`MODEL_UNPARSEABLE`、`MODEL_OUTPUT_UNSAFE`（Java 结构化输出校验命中危险操作词表：丢弃全部 AI 建议、保留 `local_excerpts`，按 `tool_failure` 复核并写审计）、`LICENSE_ALLOWLIST_GATE_FAILED`（Python 调用模型前 allowlist 门禁失败，未调用模型）、`LICENSE_VALIDATION_FAILED`（Java 响应后 allowlist/摘录校验失败）、`OUTPUT_UNVERIFIED`（Python 生成引用时摘录不是 chunk 原文子串或 `excerpt_hash` 自检失败）、`CONTEXT_OVERFLOW`（第三阶段 MVP：模型路预算裁剪后无父块可发，不调用模型）。第三阶段实现中模型失败还可能记录 `PYTHON_TIMEOUT`/`PYTHON_UNAVAILABLE` 等服务不可用审计码，但公开响应只通过 `display_reason` 受控枚举表达，前端不展示原始 `error_code`。

## 2. 登录与 JWT（本地登录 + 自签 JWT）

- 账号存 `user` 表，密码只存 BCrypt 哈希；用户名 `^[a-z0-9_]{3,32}$` 小写规范化，密码 ≥8 位且含字母和数字；演示账号由 `scripts/seed` 读取环境变量 `DEMO_PASSWORD` 初始化。
- 登录限流按用户名+IP（10 次/分，超限返回 429 `AUTH_RATE_LIMITED` + `Retry-After`），失败计数用行锁/原子自增；安全基线详见 [角色权限矩阵](permissions.md) §3。
- `POST /api/auth/login` 校验用户名/密码：成功清零 `failed_login_count`、生成 JWT；失败累加 `failed_login_count`，不区分“用户不存在/密码错”，统一 401 `AUTH_INVALID_CREDENTIALS`。**锁定边界（冻结）**：第 1–4 次失败返回 401；**第 5 次失败仍返回 401**（本次凭据错误）并在同一事务设置 `locked_until = now + 15 分钟`；从**第 6 次请求起**（含锁定期间任意密码）返回 429 `AUTH_ACCOUNT_LOCKED` + `Retry-After`（剩余秒数）；锁定到期后下一次请求视为新一轮（计数清零），成功登录清零计数。
- JWT 由 Java 用 Nimbus `JwtEncoder` 签发，HS256；Spring Security OAuth2 Resource Server 用 Nimbus `JwtDecoder` 校验，不手写过滤器。
  - 密钥：环境变量 `JWT_SECRET`（≥ 32 字节，Base64 或原文按配置约定）；轮换时把新密钥放 `JWT_SECRET`、旧密钥放 `JWT_SECRET_PREVIOUS`（仅验签，可选），旧 token 自然过期（30 分钟）后移除旧密钥。
  - claims：`iss=equipops`、`aud=equipops-api`、`sub=user id`、`username`、**`role`（单值、小写角色枚举：`operator`/`technician`/`supervisor`/`storekeeper`）**、`workshop`（可空）、`iat`、`exp`（30 分钟）。**不使用 `roles` 复数 claim。**
  - **校验要求**：Resource Server 必须同时校验签名、`exp`（时钟偏移容忍 60 秒）、`iss=equipops`、`aud=equipops-api`；`iss`/`aud` 不匹配、过期、篡改、未知签名一律 401；`role` 经 `JwtAuthenticationConverter` 映射为 `ROLE_<大写>`（如 `supervisor` → `ROLE_SUPERVISOR`），只接受这四个值。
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
  - `POST /api/integrations/alarms` 与 `POST /api/integrations/alarms/recovery`（以 `(source_type, source_event_id)` 天然幂等，复用告警密钥/限流/整事务锁重试）；
  - `POST /api/notifications/{id}/read`、`POST /api/notifications/read-all`（天然幂等）。
- 请求头 `Idempotency-Key`：`[A-Za-z0-9_-]{8,64}`；缺失/格式错 → 400 `IDEMPOTENCY_KEY_REQUIRED`。
- 作用域：`(actor_id, endpoint, Idempotency-Key)`；endpoint = `METHOD + 路由模板`（如 `POST /api/work-orders/{id}/accept`）。MySQL 中 `idempotency_record.endpoint`、`idempotency_key`、`owner_token` 由 `V2__idempotency_ascii_binary.sql` 改为 `ascii` + `ascii_bin` 排序规则，按字节大小写敏感比较（例如 `Report-0101` 与 `report-0101` 为不同作用域）；内存实现保持同一语义。
  - JSON 请求：`request_hash = sha256(method + path + 规范化 query + 规范化 JSON body)`（各段按固定顺序用 `\n` 连接）。其中 `path` 是**实际请求路径**（含具体资源 id、不含 query 串）；幂等作用域的 `endpoint` 仍是 `METHOD + 路由模板`。所有哈希统一 64 位**小写**十六进制 `[0-9a-f]{64}`，输入按 UTF-8 无 BOM 编码。
  - **规范化 JSON（`request_hash` 与 `equipment_event.payload_hash` 共用同一实现）**：UTF-8 无 BOM；对象键按 Unicode 码点升序递归排序；无多余空白；整数十进制无前导零；小数去尾随零、整数值写整数形式（`1.0`→`1`）；不使用指数表示；禁止超出列精度；禁止 `-0`（`-0`/`-0.0` 归一为 `0`）；字符串按 RFC 8259 最小转义；数组保序、`null` 保留，未提供的字段不补。**规范化 query**：按 key 升序（同名 key 保留原顺序）以 `k=v` 用 `&` 连接，value 按 RFC 3986 百分号编码（空格为 `%20`，UTF-8）。**哈希输入字节汇总**：`payload_hash = sha256(规范化 JSON(payload))`；`text_hash = sha256(切片文本规范化后 UTF-8)`；`file_hash/file_sha256 = sha256(原始文件字节流)`；`excerpt_hash = sha256(规范化 excerpt 的 UTF-8)`；`prompt_hash = sha256(prompt 规范化消息 JSON 的 UTF-8)`；`response_hash = sha256(模型原始响应体 UTF-8)`。编码前须发布 canonicalization 规范与 ≥20 组跨语言 golden vectors（[设计基线](design.md) §9 放行门）。
  - **multipart 附件上传**：`request_hash = sha256(method + path + owner_type + owner_id + file_sha256 + mime_type + size_bytes)`（原始文件名不参与哈希；`file_sha256` 为上传字节的 SHA-256）。流程：
    1. 字节先写入**随机临时文件**（随机上传实例名，不复用 `tmp/{request_hash}.part`；fsync），流式计算 `file_sha256`/size/MIME，再计算 `request_hash`；
    2. 以 `(actor_id, endpoint, Idempotency-Key)` 插入 `processing` 记录占位（已存在按幂等规则回放/409）；**占位先于附件落定/占位**；占位成功后把临时文件重命名为含幂等记录 id 与随机上传实例的临时路径（`tmp/{idempotency_record_id}-{upload_instance}.part`）；
    3. 业务事务内校验 `owner_type` 上传角色/归属与 `owner_token` fencing，插入 `attachment` 行（`storage_status='pending'`、`temp_key`、`storage_key`、`stored_at=null`），同事务写幂等 `completed`；
    4. 提交后移动临时文件到最终随机路径，成功则更新 `storage_status='stored'`、`stored_at`、`temp_key=null`；任一步失败由对账任务重试；
    5. **对账任务**每 1 分钟及启动时扫描 `pending` 行并覆盖五态：`pending`（均未就位）→重试；`temp-only`（仅临时文件存在）→完成移动置 `stored`；`final-only`（仅最终文件存在）→校验大小/`sha256` 与行一致后置 `stored`、`stored_at`、`temp_key=null`；`both`（两者均存在）→校验后清理临时文件并置 `stored`；`neither`（两者均不存在）→置 `missing`、写 `audit_log(action='attachment.missing')`、告警日志；每小时清理未被 `attachment` 引用且超过 24 小时的临时/最终文件；
    6. 同 key 重放先查附件状态：`stored` 才回放原成功响应；`pending` 先尝试补偿；`missing`/补偿失败 → 409 `ATTACHMENT_NOT_AVAILABLE`（不把成功响应当作可用文件回放，客户端可换新 key 重传）；
    7. 下载时 `storage_status != 'stored'` 或最终文件缺失 → 409 `ATTACHMENT_NOT_AVAILABLE` 并触发补偿/告警。
- 行为：
  - 首次请求：插入 `processing` 记录（`owner_token` 随机 128 位、`lease_expires_at = now + 5 分钟`）→ 执行业务 → 业务事务提交时**同一事务**内把记录改为 `completed` 并写响应状态码/body；同 key 同 hash 后续请求直接回放原响应，并带响应头 `Idempotent-Replay: true`。
  - 同 key 不同 hash → 409 `IDEMPOTENCY_KEY_CONFLICT`。
  - 同 key 并发且首个仍在租约内 → 409 `IDEMPOTENCY_IN_PROGRESS`。
  - 租约到期后允许接管（条件更新替换 `owner_token`）；原请求即使仍在执行，在提交业务事务时因为 `owner_token` 不匹配而**整体回滚**并返回 409 `IDEMPOTENCY_OWNER_LOST`（fencing），不会双写；接管后的新请求正常完成。租约默认 5 分钟，必须**大于 `/advice` 最坏预算**（Java 外层超时 120 秒）并留余量。
  - 失败清理：请求以 4xx/5xx 结束时，删除语句必须是 `delete from idempotency_record where actor_id=? and endpoint=? and idempotency_key=? and state='processing' and owner_token=:my_token`；仅当 `state='processing' and owner_token=:my_token` 成立才删除，影响 0 行则**不删除**并返回 409 `IDEMPOTENCY_OWNER_LOST`；被接管后的旧请求不得删除新所有者的记录；删除成功后允许同 key 重试。占位与失败清理 SQL 遇 MySQL 1213/1205 锁错误分别有界重试最多 2 次（共 3 次尝试）；占位重试耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS` 并记录诊断日志。清理 SQL 重试耗尽时不删除记录、保留 `processing` 状态与当前 `owner_token`，由租约到期接管或过期清理兜底，并向调用方返回原业务错误/响应（不掩盖原错误，同时记录清理 `outcome` 诊断日志）。
  - 整事务锁重试（第二轮审计 F-10，第三轮 P1-02 补充）：所有 `@Transactional` 幂等写路径与外部告警 `POST /api/integrations/alarms` 共用 `TransactionLockRetry`：捕获 MySQL 1213/1205 后整体回滚并以同一业务参数最多重试 2 次（共 3 次尝试）；重试耗尽统一返回 409 `IDEMPOTENCY_IN_PROGRESS`（不新增错误码），不返回 500。发料/退库/释放的首次无锁预占快照在静态校验完成后、进入可能阻塞的幂等 claim 之前固化，属于单次逻辑命令并在 1213/1205 整事务重试间复用（不每轮重读）；已完成成功键仍由 claim 优先重放（重放响应不受后续进度影响）；每轮重试仍重新获取 `work_order → spare_part → reservation` 锁并用首次快照比对，不引入跨请求共享状态，owner token fencing 与整事务回滚保持不变。快照状态区分“尚未读取”“已读取但预占不存在”“已读取且存在”：claim 前 capture 对不存在预占只记录缺失状态而不提前返回 404，获得幂等执行权后才在业务事务中转为 404 `NOT_FOUND`（新键无残留幂等记录），因此已完成成功键的不同请求哈希冲突仍优先返回 409 `IDEMPOTENCY_KEY_CONFLICT`、成功键原请求精确重放（第五轮 P2-03）。
  - 无 body 接口：`accept`/`submit-acceptance`/`close`/`release` 的幂等请求体固定为 `null`；同 key 同空体重放，任何非空原始字节（无论 Content-Type；含表单/multipart/chunked 原始流非空）在过滤器/MVC 绑定前 400 且不占用 key；真正零字节（含 chunked 零字节）下游视为空体。
  - 保留 24 小时（过期后同 key 视为新请求）。
- 涉及库存的写操作（`receive`、`issue`、`return`、`release`、预占）必须同时满足幂等、行锁顺序与数据库条件原子更新，三者缺一不可（见 §6）。
- 安全许可的提交/审批在幂等之外还要求 body 带 `expected_version`（见 4.4）；`/start`、`/continue-repair` 要求 `expected_permit_version`。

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
| WS | `/ws/telemetry?token=<JWT>` | 已登录 | — | 实时推送（第二阶段，非 `/api/**`、不进 OpenAPI path）：握手校验 JWT 失败 401；连接后先发 `snapshot`，随后推送 `telemetry` 与 `alarm` 文本 JSON 帧；协议与字段见 [工业数据接入与实时推送](industrial-iot.md) §4 |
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
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/work-orders` | 操作工、维修工、维修主管 | 是 | 人工报修创建：`{equipment_id, fault_type_code, description, is_downtime, occurred_at?, priority?, title?}`；`fault_type_code` 必填（标准 code，来自下拉列表）；`description` ≤ 500 字符；`occurred_at` 缺省 `now`，带偏移 ISO-8601，合法窗口 `[now-24h, now+5min]`，越界 400 `EVENT_TIME_OUT_OF_RANGE` 且不落库；操作工限本车间设备；服务端生成 `source_event_id`（UUID），同一事务写 `equipment_event(manual_report)` + `work_order_source_event` + 工单（新建或并入），`reporter_id=当前用户`，`title`/`priority` 默认 `"{asset_code} {fault_type.name}"` / `fault_type.default_priority`；返回 201 新建 / 200 并入或重复来源事件（`duplicate`/`merged` 标记 + `work_order_id` + `source_event_id`） |
| GET | `/api/work-orders` | 按数据范围 | — | 过滤：`status`、`equipment_id`、`assigned_to`、`fault_type_code`、`sla_class`、`page/size`（第一阶段不下发 `overdue`；未知参数拒绝 400 `VALIDATION_ERROR`） |
| GET | `/api/work-orders/{id}` | 按数据范围 | — | 详情：第一阶段按 [phase1-decisions §5](contracts/phase1-decisions.md) 的角色投影返回基础块与来源事件/安全许可/维修记录/验收记录/备件预占的可见子集；维修工/主管额外返回 `pause`（当前打开暂停块 `{pause_id, reason, note, started_at, parts:[{part_id, part_code, part_name, unit, required_quantity, issued_quantity, satisfied}]}`，无打开暂停或已恢复/取消后为 `null`）；附件、转单、AI 运行、通知摘要等后置不下发（完整 v14 投影见 §4.7） |
| POST | `/api/work-orders/{id}/dispatch` | 维修主管 | 是 | `{technician_id}`；`pending_dispatch → assigned`；通知维修工 |
| POST | `/api/work-orders/{id}/accept` | 维修工 own | 是 | 无 body（仅空体，非空 400）；`assigned → accepted`；写 `accepted_at`（仅首次）、判定响应 SLA；通知主管；条件更新防并发接单 |
| POST | `/api/work-orders/{id}/transfers` | 维修工 own | 是 | `{reason, to_technician_id?}`；仅 `assigned`/`accepted`；数据库唯一约束保证同工单最多一条 pending；若给出 `to_technician_id` 必须是启用状态的维修工且 ≠ 原负责维修工，否则 400 `VALIDATION_ERROR` |
| GET | `/api/work-orders/{id}/transfers` | 维修主管（全部）；维修工（仅返回自己发起的与涉及自己的记录；工单不在其数据范围或记录与其无关 → 404） | — | 该工单转单申请列表（id、from/to、reason、status、审批信息），供主管取 `transfer_id` |
| GET | `/api/transfers` | 维修主管 | — | 转单待审批队列：`?status=pending`（缺省默认 `pending`），跨工单返回待审批申请与 `transfer_id`；仅不支持的 status 值 → 400 `VALIDATION_ERROR` |
| POST | `/api/work-orders/{id}/transfers/{transfer_id}/review` | 维修主管 | 是 | `{decision: "approved"|"rejected", to_technician_id?, comment}`；最终接手人必须是启用维修工且 ≠ 原负责维修工，审批后接手人仍为空 → 400 `VALIDATION_ERROR`；批准后改派、状态回 `assigned`、安全许可新建重置版本（HOLD）；**预占不随转单转移**：遗留预占保留在原工单（仍绑定工单），新负责维修工可见并可基于既有预占继续申请发料（`issue` 仍按原规则只校验预占/库存条件），主管可释放剩余预占 |
| POST | `/api/work-orders/{id}/safety-confirmations` | 维修工 own（当前负责人） | 是 | 仅 `accepted`/`returned`；`{expected_version, checks:[{check_code, satisfied, evidence}]}`；`checks` 必须严格等于该设备等级要求的检查项集合（A/B 5 项，C 1 项 `loto`），未知/审批项/重复/缺失 → 400 `VALIDATION_ERROR`；静态与按设备等级的阻断项集合完整性校验在 claim 前完成（仅当工单存在且当前维修工为受派人时执行等级集合校验，不存在/越界统一由锁内路径 404；复用已完成成功键提交非法集合同样 400，不增 claim）；锁工单行后再次权威校验；生成新许可版本；通知主管（若待审批） |
| POST | `/api/work-orders/{id}/safety-permits/review` | 维修主管 | 是 | 仅 `accepted`/`returned`；`{expected_version, decisions:[{check_code, decision:"approve"|"reject", comment}]}`；`decisions` 必须非空、仅针对最新版本待审批项、不得含阻断项/未知/重复 code，否则 400 `VALIDATION_ERROR`；静态校验及最新版本已批准/已拒绝项重复决策在 claim 前 400（版本不一致时仍由锁内返回 409 冲突，已完成成功键原请求精确重放）；C 类设备（无审批项）调用 → 409 `INVALID_TRANSITION`；锁工单行后权威复核；生成新许可版本；通知维修工 |
| GET | `/api/work-orders/{id}/safety-permits` | 按数据范围 | — | 许可版本历史 + 每版检查项（提交人/审批人/时间） |
| POST | `/api/work-orders/{id}/start` | 维修工 own | 是 | **开工/返工重新开工**：`accepted → in_progress`（创建 `repair_cycle(cycle_no=1, is_rework=false)`）或 `returned → in_progress`（创建 `cycle_no = 当前最大+1, is_rework=true`）；body `{expected_permit_version}`；锁工单行后校验最新许可版本一致且 `RELEASE`（否则 409 `PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`）；仅当工单关联活跃停机时将设备重算为 `maintenance`（`retired` 不变） |
| POST | `/api/work-orders/{id}/pause` | 维修工 own、维修主管 | 是 | `{reason:"waiting_parts", note?, parts:[{part_id, quantity}]}`：`note` 可选 ≤200 字；`parts` 必填 1–20 项且 `part_id` 不重复，每项 `quantity` 为十进制字符串 >0、≤`9999999999.99`、最多两位小数，备件不存在 400；`accepted/in_progress → paused`；**从 `accepted` 进入时必须最新安全许可为 `RELEASE`**，否则 409 `SAFETY_PERMIT_NOT_RELEASED`；锁工单行后按 `part_id` 升序锁备件，写 `work_order_pause`（含 `note` 与 `issue_baseline_movement_id`=当时最大 `issue` 流水 ID）+ `work_order_pause_part` + 工单快照 `pause_note/pause_reason/paused_from_status/pause_started_at`，`note` 与 `parts` 进审计 after；响应在工单信封上新增 `parts`（`part_id/part_code/part_name/unit/required_quantity`）；通知备件员+主管；未关联停机不改变设备状态 |
| POST | `/api/work-orders/{id}/continue-repair` | 维修工 own、维修主管 | 是 | `paused → in_progress`；body `{expected_permit_version}`；锁工单行后校验：最新许可版本一致且 `RELEASE`（否则 409 `PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`）；有缺料明细时按暂停基线逐项统计该工单该备件的 `issue` 流水（`stock_movement.id > issue_baseline_movement_id`），任一项 `issued_quantity < required_quantity` → 409 `CONTINUE_CONDITION_NOT_MET`，details `{pause_id, missing_parts:[{part_id, part_code, required_quantity, issued_quantity, shortage}]}`；全部满足或历史无明细暂停满足“最大 issue 流水 ID 严格大于基线”才恢复；无周期则建 `cycle_no=1`，有周期则累加 `pause_seconds`；审计 `work_order.resumed` after 在有明细时增加 `parts_fulfilled:[{part_id, part_code, required_quantity, issued_quantity}]`；通知报修人+主管；未关联停机不改变设备状态 |
| PUT | `/api/work-orders/{id}/repair-record` | 维修工 own | 是 | `{cause, measures, test_result, labor_hours}`；仅 `in_progress` 且当前维修周期未提交验收；upsert 当前周期记录；媒体过滤器按 `PUT` 登记并在 claim 前对非 JSON `Content-Type` 返回 415（第五轮 P2-02） |
| POST | `/api/work-orders/{id}/attachments` | 按 `owner_type` 矩阵（见 §4.7）：`report`→操作工（仅自己报的）、维修工（被指派给自己的或自己报的）、维修主管；`repair_record`→仅当前负责维修工（`in_progress` 当前周期）；`acceptance_record`→操作工（本车间设备/自己报的；仅在验收记录生成后，`passed→pending_close` 或 `rejected→returned`） | 是 | `multipart`：`file`、`owner_type`（`report`/`repair_record`/`acceptance_record`）、`owner_id`；`owner_type=report` 时 `owner_id` 必须等于工单 id；`repair_record`/`acceptance_record` 时 `owner_id` 必须是对应记录且属于本工单（否则 400 `ATTACHMENT_OWNER_MISMATCH`）；jpeg/png/webp ≤5MB；每个归属对象 ≤5 张（上传事务先锁 `work_order` 行后计数，计数含 `pending`+`stored`、不含 `missing`，超过返回 409）；临时文件路径含幂等记录 id/随机上传实例，先占位再落盘（详见 §3）；`storage_status=pending` 提交后落盘；成功上传写 `audit_log(action='attachment.uploaded')`；返回 `{id, file_name, mime_type, size_bytes, storage_status}` |
| GET | `/api/attachments/{id}` | 操作工（本车间 + 自己报的）、维修工（own 或自己报的工单）、维修主管；备件员不可 | — | 下载/预览附件；越界 404；`storage_status != stored` 或文件缺失 → 409 `ATTACHMENT_NOT_AVAILABLE`；成功下载写 `audit_log(action='attachment.downloaded')`（读取接口，不需要幂等键） |
| POST | `/api/work-orders/{id}/submit-acceptance` | 维修工 own | 是 | 无 body（仅空体，非空 400）；`in_progress → pending_acceptance`；要求当前周期 `repair_record` 完整；结束维修周期；写 `first_submitted_at`（首次）、判定解决 SLA；通知报修人 |
| POST | `/api/work-orders/{id}/acceptance` | 操作工（本车间/自己报的） | 是 | `{result:"passed"|"rejected", comment, rework_reason?}`；**不接收附件**；passed → `pending_close`（**释放 `active_dedup_key`，不再属开放工单**；当前工单确实关联活跃停机时：无其他停机活跃工单即结束停机、`ended_at`=本时间、设备重算为 `running`（`retired` 不变），未关联活跃停机时 `equipment.status` 与 `updated_at` 均不变；`pending_close` 不算停机活跃工单；不改 `primary`/`linked`；之后同设备同故障的新报修/告警新建工单）；rejected → `returned`（`rework_reason` 必填）并同事务生成新安全许可版本（检查项重置、`HOLD`）；通知主管/维修工。`acceptance_record` 附件只在验收记录生成后（passed→`pending_close` 后或 rejected→`returned` 后）由操作工通过附件接口上传，归属本次 `acceptance_record.id` |
| POST | `/api/work-orders/{id}/close` | 维修主管 | 是 | 无 body（仅空体，非空 400）；`pending_close → completed`；锁工单行；仅存在 `active`/`partially_issued` 预占（未发剩余预占）→ 409 `ACTIVE_RESERVATION_ON_CLOSE`；`issued`/`released` 中已发未退部分视为已消耗，关单不强制退库、也不自动退库（仍允许自愿退库）；通知维修工+报修人 |
| POST | `/api/work-orders/{id}/cancel` | 维修主管 | 是 | `{reason}`；仅 `pending_dispatch`/`assigned`/`accepted`/`paused`（且无任何维修周期）；**`cancelled` 只由本接口产生**；锁顺序：先无锁读工单取 `equipment_id`，**无条件先锁 `equipment`**，再按 `work_order` → `spare_part`（id 升序）→ `spare_part_reservation`（id 升序）→ 打开的暂停 → 活跃停机加锁（候选预占查询仅锁预占行 `FOR UPDATE OF r`），取得全部相关锁后再统一取 `now`，锁后复核工单状态与停机关联；**同一事务**：①若当前 `paused`，闭合打开的 `work_order_pause`（`ended_at`=操作时间、`duration_seconds`），更新工单 `pause_ended_at`=操作时间并**保留最近一次暂停快照**（不清空 `paused_from_status`/`pause_reason`/`pause_note`/`pause_started_at`）；②对该工单**全部**预占只释放剩余预占（`active`/`partially_issued` → `released`），**不再自动退库**：已发未退的 `issued_quantity - returned_quantity` 保留在预占与库存中形成待退库任务（响应 `pending_returns` 列出 `reservation_id/part_id/part_code/part_name/unit/quantity`，`released_reservation_ids` 列出本次释放剩余预占的 id；审计 after 记 `pending_returns`，不写 `spare_part.returned`/自动 `return` 流水）；③关联停机重算/结束（若取消的是 `primary`，先把原 `primary` 行改 `linked`，再把最早活跃 `linked` 提升为 `primary`；无活跃工单则停机结束；设备状态只按当前活跃停机关联的 `in_progress` 工单重算，不改 `retired`）、`active_dedup_key` 释放、写审计、通知 |
| POST | `/api/work-orders/{id}/corrections` | 维修主管 | 是 | 仅 `completed`：`{reason, changes}`；追加 `work_order_correction`，不改原记录 |
| POST | `/api/source-events/{event_row_id}/dedup-review` | 维修主管 | 是 | body `{decision:"resolved_merged"|"resolved_separate", comment}`，`comment` 必填（≤500 字，缺失/空 → 400 `VALIDATION_ERROR`）；仅 `pending` 状态可裁决；记录裁决人/时间/意见 + 审计。`resolved_merged`=确认并入原单；`resolved_separate`=经核实不属于原工单故障/非重复：判定为不同问题 ≠ 自动建单，不自动建单也不迁移来源事件（来源事件仍挂原工单作追溯），需按正确 `fault_type_code` 由报修人重新报修；不同 code 可立即新建，同 code 仍须等原单进入 `pending_close`/完成/取消后新建 |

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
| GET | `/api/spare-parts/return-tasks` | 备件员、维修主管 | — | 待退库任务（仅已取消工单的已发未退预占）：`?page=&size=`（默认 20，最大 100，越界 400 `VALIDATION_ERROR`）；按 `cancelled_at(work_order.updated_at) desc, reservation_id asc` 分页；item 字段 `reservation_id/work_order_id/order_no/cancelled_at/part_id/part_code/part_name/unit/issued_quantity/returned_quantity/pending_return_quantity`；不建任务表，退库核销后自动消失 |
| POST | `/api/spare-parts/{id}/receive` | 备件员 | 是 | `{quantity, note?}`；`quantity > 0` 且单笔 ≤ `9999999999.99`；锁备件行，`on_hand += quantity`；累计超 `999999999999999999.99` → 409 `STOCK_LIMIT_EXCEEDED`；写流水+审计；不自动恢复暂停 |
| POST | `/api/work-orders/{id}/reservations` | 维修工 own | 是 | `{part_id, quantity}`；`quantity > 0`；仅工单状态 `accepted`/`in_progress`/`paused`/`returned` 可预占（其他状态 → 409 `INVALID_TRANSITION`）；锁工单+备件行；先检查目标 `reserved_quantity` 累计上限（超限 → 409 `STOCK_LIMIT_EXCEEDED`），再检查可用库存（不足 → 409 `INSUFFICIENT_STOCK`，不写预占）；成功 201 预占 |
| GET | `/api/work-orders/{id}/reservations` | 操作工（本车间设备 + 自己报的，只读）、维修工（own 或自己报的工单）、维修主管、备件员 | — | 该工单预占及发料/退回/释放情况 |
| POST | `/api/reservations/{id}/issue` | 备件员 | 是 | `{quantity}`；`quantity > 0`；锁工单→备件→预占；单次逻辑命令在静态校验后、幂等 claim 前固化首次无锁读预占快照（1213/1205 整事务重试间复用；已完成成功键优先重放，成功键不同请求哈希冲突仍 409 `IDEMPOTENCY_KEY_CONFLICT`；预占不存在在 claim 前仅记录缺失、获得执行权后才 404 且无残留幂等记录）、每轮锁后快照变化 → 409 `RESERVATION_EXCEEDED`；条件原子更新；支持部分发料；超出剩余或库存不足 → 409 `RESERVATION_EXCEEDED`/`INSUFFICIENT_STOCK`；累计超限 → 409 `STOCK_LIMIT_EXCEEDED` |
| POST | `/api/reservations/{id}/return` | 备件员 | 是 | `{quantity}`；`quantity > 0`；仅状态 `issued`/`partially_issued`/`released` 且 `issued_quantity > 0`；`quantity <= issued_quantity - returned_quantity` 且备件 `returned_quantity + quantity <= issued_quantity`（否则 409 `RETURN_EXCEEDED`）；首次快照在静态校验后、claim 前固化、跨整事务重试复用、锁后快照变化 → 409 `RETURN_EXCEEDED`；预占不存在同样仅在获得幂等执行权后 404（成功键冲突 409 优先）；累计超限 → 409 `STOCK_LIMIT_EXCEEDED`；全部已发料退回后预占状态 `returned`，否则保持原状态；`on_hand += qty`、`returned += qty`、预占 `returned_quantity += qty` |
| POST | `/api/reservations/{id}/release` | 维修主管 | 是 | 无 body（仅空体，非空 400）；锁工单→备件→预占（全局顺序）；仅 `active`/`partially_issued`；首次快照在静态校验后、claim 前固化、跨整事务重试复用、锁后快照变化 → 409 `INVALID_TRANSITION`；预占不存在同样仅在获得幂等执行权后 404（成功键冲突 409 优先）；释放剩余预占（`reserved -= 剩余`、`released_quantity += 剩余`、`released`）；已发料不退，走退库（`released → returned` 路径）；取消工单只释放剩余，不自动退库，已发未退转由 `/api/spare-parts/return-tasks` 跟踪 |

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
- **初始版本语义（冻结）**：无许可记录时 `latest_version=0`（不落库 version=0 行，等价于尚无许可/HOLD）；首次确认必须 `expected_version=0`，服务端按设备等级生成检查项（A/B → full 5 阻断 + 2 审批；C → simplified 仅 loto）并生成 `version=1`，不复制上一版本。有记录时最新版本 = `max(version)`。
- `expected_version` 必须是当前 `latest_version`（无记录为 0）；不一致 409 `PERMIT_VERSION_CONFLICT`；主管审批要求 `latest_version >= 1`。
- 维修工重新提交安全确认时审批项重置为 `pending`；主管只改被决策的审批项。转单批准、验收不通过时若 `latest=0` 生成 `version=1`，否则 `latest+1`，检查项按设备等级生成后全部 `pending`、`result=HOLD`。
- C 类设备（`criticality=C`）：提交只接受 `loto` 一项；返回版本 `risk_level="simplified"`，满足即 `RELEASE`，无需主管审批。
- `start` / `continue-repair` 示例 body：`{"expected_permit_version": 2}`；版本不一致 409 `PERMIT_VERSION_CONFLICT`，版本一致但结果非 `RELEASE` 409 `SAFETY_PERMIT_NOT_RELEASED`。
- `accepted` 状态下未放行就 `pause` → 409 `SAFETY_PERMIT_NOT_RELEASED`。

### 4.5 AI 助手

> **第三阶段 MVP 当前实现（2026-12-23）**：只实现 `POST /api/work-orders/{id}/advice` 与 `GET /api/agent-runs/{id}`（`openapi/equipops-v1.yaml` 的 `createWorkOrderAdvice`/`getAgentRun`）；**MVP 不实现** `agent_review` 复核队列、重开、版本并发和通知接口，以下 v14 设计中相关行与通知/复核描述暂不落地。MVP 事实：
> - `POST` 仅当前被指派维修工本人且工单 `in_progress` 可调用；要求 `Idempotency-Key`；body 可选 `{query}`（≤500 字）；权限/当前状态校验先于同键回放，暂停/完成/转派后不回放完整正文（409 `INVALID_TRANSITION`，数据范围外 404）。
> - 请求响应新增 `display_reason`（`OK|REVIEW_REQUIRED|NO_EVIDENCE|EVIDENCE_CONFLICT|VALIDATION_FAILED|MODEL_NOT_CONFIGURED|MODEL_FAILED|SERVICE_UNAVAILABLE|STALE_SNAPSHOT`）、`context_summary`、`snapshot_stale`；失败/降级 HTTP 200 仍完成幂等记录。
> - 90 秒端到端预算由 Java 入口计算，向 Python 传 `budget_ms` 并预留 `JAVA_FINISH_RESERVE_MS`（默认 10s）；模型重试仅由 Python 在预算内执行。
> - `agent_run` 是唯一新增表（V10；V11 增加 `sufficiency_judge json null` 裁判诊断列）；原始 `alarm_code`/`source_fault_code` 默认不外发，只传标准 `fault_type_code` 与白名单字段；人员/联系方式等经 `ai-redact-v1` 脱敏。
> - `GET /api/agent-runs/{id}`：维修主管返回 `view=audit` 完整落库结果（含轨迹与白名单化的 `sufficiency_judge` 裁判诊断，不含密钥/完整 Prompt/原始响应/裁判自由文本 `reason`）；发起维修工仅当前被指派、`in_progress` 且快照一致时返回 `view=full`，其他仍有权查看时返回 `view=summary` 只读摘要，否则 404。

| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/work-orders/{id}/advice` | 维修工 own（仅 `in_progress`） | 是 | 第三阶段已实现；请求体可选 `{query?}`（≤500 字）；返回 `{agent_run_id, status, evidence_label, evidence_conflict, display_reason, input_redacted, redacted_fields, context_summary, snapshot_stale, causes, steps, part_suggestions, citations, local_excerpts, review_required}`；幂等/权限/预算/状态映射以 [ai-assistant.md](ai-assistant.md) §6–§7 为准 |
| GET | `/api/agent-reviews` | 维修主管 | — | **MVP 未实现（后续阶段）**：复核队列 |
| POST | `/api/agent-reviews/{id}/review` | 维修主管 | 是 | **MVP 未实现（后续阶段）**：主管复核决策 |
| POST | `/api/agent-reviews/{id}/reopen` | 维修工 own | 是 | **MVP 未实现（后续阶段）**：补证据重开 |
| GET | `/api/agent-runs/{id}` | 维修工本人、维修主管 | — | 第三阶段已实现：主管 `view=audit`；维修工按当前权限/快照返回 `full` 或 `summary`（暂停/完成/转派/快照过期后不提供历史全文）；数据范围外 404 |

- `agent_run`、`agent_review` 存 MySQL；`rag_*` 只在 Python 侧 SQLite。`agent_review.agent_run_id` 保留为首次运行，`latest_agent_run_id` 为当前复核依据的最新运行（重开时更新）。
- **AI 输出 schema（冻结，v14）**：`citations[]` 每项带 `citation_id`；`causes` ≤5 条、每条 `{text, citation_ids[]}`（`text` ≤200 字，至少 1 个有效 `citation_id` 且必须指向本次 `citations` 中经 allowlist 校验通过的项）；`steps` ≤10 条、每条 `{text, citation_ids[]}`（≤300 字，至少 1 个有效 `citation_id`）；`part_suggestions` ≤5 项、每项 `{part_code, quantity, note?, citation_ids[]}`，`part_code` 必须存在于请求 parts 清单、数量为正数、至少 1 个有效 `citation_id`，否则丢弃该项并写审计；`causes`/`steps` 缺引用、悬空 `citation_id` 或格式不符、超限/类型错误/缺字段 → 模型输出解析失败（`MODEL_UNPARSEABLE`），按 `tool_failure` 映射。不在当前目录的 `part_suggestions` 项丢弃并写审计。
- **危险操作指令审核（v14）**：Java 在结构化输出校验阶段对 `causes[].text`、`steps[].text`、`part_suggestions[].note` 做内置危险操作词表匹配（至少覆盖：短接/旁路联锁、屏蔽/解除保护、带电拆装、强制启停、绕过安全许可等；词表可配置）；任一命中 → 丢弃全部 AI 建议（保留本地 `local_excerpts`），`error_code=MODEL_OUTPUT_UNSAFE`，本地有结果 `status=degraded` / 无结果 `status=failed`，`evidence_label=manual_review_required`，建复核 `tool_failure`，并写审计（复核原因仍只记一条、优先级按下方映射）。
- **`local_excerpts` 与 DB 同名字段一致**：来自本地 FTS（可含 `local_only`，只在本系统展示，不发给模型）；`citations` 只能来自 `confirmed + external_ok` 且每条带 `citation_id` + `doc_id/title/page/section/chunk_id/text_hash/file_hash/license_status/license_tag/excerpt/excerpt_hash`；Python 同时返回 `sent_chunks`（发送给模型的每个 chunk 的同类元数据 `{chunk_id, doc_id, title, page, section, file_hash, text_hash}`，与 `sent_chunk_ids` 一致），落库便于核查。
- **摘录完整性（冻结）**：规范化规则 = Unicode NFKC、首尾去空白、连续空白（含换行/制表）折叠为单个空格；`excerpt_hash = sha256(规范化 excerpt 的 UTF-8 字节)`，64 位小写十六进制。Python 只从对应 allowlisted chunk 原文切出摘录并自检规范化摘录是 chunk 规范化文本的子串，否则返回 `status=failed`、`error_code=OUTPUT_UNVERIFIED`；Java 重算规范化 excerpt 的 sha256 并与 `excerpt_hash` 比较，不一致/缺失 → 按下方失败处理。
- **Python 模型调用前强制 allowlist 门禁**：Python 在调用外部模型前加载同一只读 allowlist 快照，校验 allowlist 版本 == 本地 `rag_index_meta.index_version`，且每个将要进入 prompt 的 chunk 都在 allowlist、`file_hash`/`text_hash` 匹配；allowlist 缺失/不可读、版本不符或任一 chunk 不合规 → **不得调用模型**，返回 `status=failed`、`error_code=LICENSE_ALLOWLIST_GATE_FAILED`、`citations=[]`、`evidence_label=manual_review_required`；Java 记 `license_validation=failed`、建 `agent_review(reason=license_violation)` 并通知主管。
- **Java 二次许可校验（fail closed）**：Java 启动加载只读 allowlist 文件（`RAG_ALLOWLIST_FILE`，由 Python 建库脚本按“临时文件 + fsync + 原子 rename、保留上一版”发布；含 confirmed+external_ok 的 `{chunk_id, doc_id, title, page, section, file_hash, text_hash, normalized_text}` 与 `index_version`，其中 `index_version` 纳入文档 `version/file_hash/license_status/license_tag` 与 chunk `chunk_id/text_hash/page/section/title`，许可状态变化必导致版本变化），并在文件变更时**整份重新加载**（不在请求中半读），单请求使用同一不可变快照；校验 `index_version == allowlist.index_version`、`sent_chunks`/`sent_chunk_ids` 全部在 allowlist 且哈希与元数据（含 `title/page/section`）匹配、每条 `citations` 元数据完整（含 `title/page/section`）且在 allowlist、`citations[].chunk_id` 必须属于本次 `sent_chunks`（否则视为夹带未发送内容，fail closed）、`excerpt_hash` 与规范化 excerpt 一致且规范化 excerpt 是 allowlist 对应 chunk `normalized_text` 的子串；`local_excerpts` 中 `license_tag=local_only` 或 `license_status<>'confirmed'` 的 chunk 不得出现在 `sent_chunk_ids`/`sent_chunks`（confirmed+external_ok 的 chunk 允许同时出现在本地展示与发送列表）。任一不满足 → 丢弃输出，`status=failed`、`license_validation=failed`、`error_code=LICENSE_VALIDATION_FAILED`（或 `LICENSE_ALLOWLIST_GATE_FAILED`/`OUTPUT_UNVERIFIED` 原样保留）、清空 `citations`、建 `agent_review(reason=license_violation)` 并发 `ai_review_required`；allowlist 缺失/不可读同样全部 fail closed。
- 输入防泄漏（**可选增强，不计入一期验收门槛，见设计基线 §11**；未实现时 `input_redacted` 恒为 false、不产生 `input_redaction` 复核）：Java 给每个自由文本字段带来源标签（`source=user_input|alarm_feed|history`）并限长（`description`/`query`/`raw_fault_text` ≤500 字、历史摘要每条 ≤200 字最多 5 条）传给 Python；Python 规范化后做多层检测（与 `local_only` chunk 最长公共子串 ≥12 字、8 字 shingle 重叠率 ≥0.15、local_only 文档标题指纹），**任一命中整字段剔除**，回传 `input_redacted=true`、`redacted_fields`、`redaction_methods`；Java 落库并建 `agent_review(reason=input_redaction)`。**边界声明**：检索片段中的 `local_only` 永不进入模型路；用户粘贴进自由文本的内容在一期不启用该增强时不保证拦截，前端固定提示“请勿粘贴版权手册/敏感内容”。
- 状态唯一映射（输入剔除四种组合全部覆盖）：
  - 部分剔除 + 剩余症状文本可调用模型：模型成功 → `succeeded`、`input_redacted=true`、`evidence_label=manual_review_required`；模型失败 → 本地检索有结果 `degraded` / 无结果 `failed`；两种都建 `agent_review(reason=input_redaction)`。
  - 整体剔除（无可发送症状文本）：不调用模型；本地检索有结果 → `degraded`（返回 `local_excerpts`、无 AI 建议、`evidence_label=manual_review_required`、`review_required=true`）；本地检索无结果或失败 → `failed`（无任何输出、`evidence_label=manual_review_required`、`review_required=true`）；两种都建 `agent_review(reason=input_redaction)`。
  - 未发生输入剔除时：模型成功 → `succeeded`；模型失败但本地检索有结果 → `degraded`（复核 `tool_failure`）；模型失败且本地检索无结果/失败 → `failed`（复核 `tool_failure`）。
  - 复核原因优先级：`license_violation` > `input_redaction` > `tool_failure` > `evidence_conflict` > `no_evidence`/`low_evidence`（同一运行只建一条复核）。
  - **evidence_label / 分支 → 复核原因唯一映射（冻结）**：模型结构化输出 `evidence_conflict=true` → `evidence_label=manual_review_required`、复核 `evidence_conflict`；`limited` → 复核 `low_evidence`；`no_evidence` → 复核 `no_evidence`；模型自评 `manual_review_required`（非冲突、非剔除）→ 复核 `low_evidence`；`sufficient` 且无冲突 → 不建复核；输入剔除（部分/整体）→ 复核 `input_redaction`；模型失败 → `tool_failure`（含缺 `citation_id`/悬空 `citation_id` 导致的 `MODEL_UNPARSEABLE`，以及危险词命中导致的 `MODEL_OUTPUT_UNSAFE`：丢弃全部 AI 建议、保留 `local_excerpts`、本地有结果 `degraded`/无结果 `failed`、`evidence_label=manual_review_required`、写审计）；模型路无 external 候选片段（不调用模型）→ 本地有结果：`degraded`、`evidence_label=manual_review_required`、复核 `no_evidence`；本地无结果：`failed`、`evidence_label=manual_review_required`、复核 `no_evidence`；本地检索失败：`failed`、`evidence_label=manual_review_required`、复核 `tool_failure`；许可门禁或二次校验失败 → `license_violation`。
  - **通知（冻结）**：只要创建了 `agent_review`（无论 `low_evidence`/`no_evidence`/`evidence_conflict`/`tool_failure`/`input_redaction`），都发一条 `ai_review_required` 通知给维修主管（接收人与 [SLA、通知与报表口径](operations-rules.md) 2.1 一致；不设 dedup_key，由触发它的幂等请求保证不重复）。
  - 以上所有失败/降级返回 HTTP 200（响应体体现 `status`、`evidence_label`、`review_required`）。

### 4.6 通知与报表
| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| GET | `/api/notifications` | 已登录（仅自己） | — | `?unread=true`，按时间倒序 |
| POST | `/api/notifications/{id}/read` | 本人 | 天然幂等 | 标记已读 |
| POST | `/api/notifications/read-all` | 本人 | 天然幂等 | 全部已读 |
| GET | `/api/reports/dashboard` | 维修主管 | — | 工作台实时快照（见口径 3.7）；“当前超时工单数”统计 `status not in ('completed','cancelled')` 且已超时未达成的工单 |
| GET | `/api/reports/summary?from=&to=` | 维修主管 | — | 一次返回 MTTR、停机、故障排行、备件消耗、SLA 达成率；`from`/`to` 必填且区间 ≤366 天，非法 400 `VALIDATION_ERROR` |
| GET | `/api/reports/sla?from=&to=` | 维修主管 | — | SLA 达成率明细；`from`/`to` 必填且区间 ≤366 天 |
| GET | `/api/reports/spare-consumption?from=&to=` | 维修主管、备件员 | — | 备件净消耗；`from`/`to` 必填且区间 ≤366 天 |
| GET | `/api/audit-logs` | 维修主管 | — | 审计查询：`object_type`、`object_id`、`actor_id`、`action`、`from`、`to`、`page/size`，按 `created_at` 倒序；对应工单详情投影中的“主管审计页” |

报表口径以 [SLA、通知与报表口径](operations-rules.md) 为准，统一采用**当前主数据快照口径（非历史时点复原）**：历史区间报表按查询时当前 `work_order.status`/设备在册状态过滤；返回体带 `from`、`to`、`timezone`、`definition` 字段，其中 `definition` 明示该口径及“区间后取消/报废会改变历史结果”的已声明限制。

### 4.7 工单详情与附件按角色投影（DTO，冻结）
`GET /api/work-orders/{id}` 与列表接口按角色返回裁剪后的字段，越权字段不下发（不是前端隐藏）；无数据范围 404。**第一阶段字段精确集合以 [phase1-decisions §5](contracts/phase1-decisions.md) 与 `openapi/equipops-v1.yaml` 为准**；下表为 v14 全量产品设计，其中附件、转单、AI 运行/复核、通知摘要、审计原文等后置块第一阶段均不下发。

| 内容块 | 维修主管 | 操作工（scope） | 维修工（own 或自己报的） | 备件员（领用关联） |
|---|---|---|---|---|
| 基础字段（编号/设备/状态/故障类型/描述/优先级/时间线） | ✓ | ✓ | ✓ | ✓（仅编号/设备/状态/故障类型/负责人/时间） |
| 来源事件（含疑似重复原因/裁决） | ✓ | 只读摘要（事件时间/来源，不含裁决意见） | ✓（不含其他角色审计） | — |
| 转单申请与审批记录 | ✓（全部） | — | ✓（自己发起的与涉及自己的） | — |
| 安全许可版本与检查项 | ✓（含证据/审批人/意见） | 仅当前结果摘要（result、version、evaluated_at） | ✓（全部版本、检查项、证据、审批人/时间） | — |
| 维修记录（原因/措施/测试结果/工时） | ✓ | —（不可见全文） | ✓ | — |
| 验收记录（结果/意见/返工原因/验收人/时间） | ✓ | ✓ | ✓ | — |
| 附件列表与下载 | ✓ 全部 | ✓ 范围内全部（`report`/`repair_record`/`acceptance_record`） | ✓ own 工单全部 | —（不可见/不可下载） |
| 备件预占/发料/退库 | ✓（含价格） | 只读预占摘要（不含单价） | ✓ own 工单（不含单价/成本） | ✓（完整库存/流水相关字段） |
| AI 运行/复核内容 | ✓ | — | ✓ own 工单 | — |
| 通知摘要 | ✓ | — | — | — |
| 审计日志原文 | ✓（主管审计页） | — | — | — |

- 附件 `owner_type` 上传/下载角色见 §4.2 上传接口与 §4.7 上表：`report` 上传=操作工（自己报的）/维修工（own 或自己报的）/维修主管；`repair_record` 上传=仅当前负责维修工（`in_progress` 当前周期）；`acceptance_record` 上传=操作工（本车间/自己报的，仅在验收记录生成后：passed→`pending_close` 后或 rejected→`returned` 后）；备件员不能上传或下载任何附件；下载越权 404。维修工对自己报的他人工单只读查看 + 可上传/下载 `report` 报修附件，不可接单/操作。
- 附件上传成功写 `audit_log(action='attachment.uploaded')`，下载成功写 `attachment.downloaded`；缺失文件对账写 `attachment.missing`。
- **子资源同样套用本表投影**：`GET /api/work-orders/{id}/safety-permits`、`GET /api/work-orders/{id}/reservations`、`GET /api/work-orders/{id}/transfers`、`GET /api/attachments/{id}` 等子资源接口按本表裁剪字段——操作工在 `/safety-permits` 只得到当前结果摘要（result/version/evaluated_at），不得看到证据、审批意见或历史版本明细；操作工在 `/reservations` 只得到预占摘要（不含单价）；越权字段一律不下发。维修工仅对 own 工单或被指派给自己后可操作，自己报的他人工单只读。

## 5. Python Agent 内部接口（仅 Docker 内网，不对公网暴露）

- `GET /health` → `{"status":"ok"}`（保持内网无鉴权）。
- `POST /advise`：
  - **服务认证**：要求请求头 `X-Internal-Token`，值等于环境变量 `AGENT_INTERNAL_TOKEN`（≥32 字节、不入库）；Python 用常数时间比较，缺失/错误返回 401；Java 调用失败（含 401/不可达/超时/坏 JSON）按 `tool_failure` 映射。
  - 请求：`{work_order:{id, fault_type_code, description, description_source:"user_input", sla_class}, equipment:{asset_code, equipment_type, workshop}, events:[{occurred_at, alarm_code, source_fault_code, raw_fault_text, raw_fault_text_source:"alarm_feed", temperature_c, ...白名单}], history:[{fault_type_code, cause_summary, cause_source:"history", measures_summary, test_result_summary}], parts:[{part_code, name, available_quantity}], query, query_source:"user_input"}`
  - 处理：
    1. 自由文本长度校验/截断（description/query/raw_fault_text ≤500 字，历史摘要每条 ≤200 字最多 5 条），按来源标签视为不可信；
    2. 输入防泄漏（多层，任一命中整字段剔除；**可选增强，不计入一期验收门槛，见设计基线 §11**）：规范化后与所有 `local_only` chunk 最长公共子串 ≥12 字、8 字 shingle 重叠率 ≥0.15、命中 local_only 文档标题指纹；记入 `redacted_fields`、`redaction_methods`；若剔除后没有可发送的症状文本 → 不调用模型；
    3. SQLite FTS5 检索两路：本地展示路（可含 `local_only` 的 `local_excerpts`）；模型路（仅 `confirmed + external_ok` 且通过前置 allowlist 门禁的片段）；
    4. **调用模型前强制 allowlist 门禁**：加载只读 allowlist，校验版本 == 本地索引 `index_version`，校验每个将进入 prompt 的 chunk 在 allowlist 且 `file_hash`/`text_hash` 匹配；失败或 allowlist 不可读 → 不调用模型，返回 `status=failed`、`error_code=LICENSE_ALLOWLIST_GATE_FAILED`；无可用外部片段也不调用模型；
    5. 一次 `ChatOpenAI` 调用（温度 0，超时 30 秒，重试策略见[测试设计](testing.md)）→ 结构化输出（v14 schema：`citations[]` 每项带 `citation_id`；`causes` ≤5 条每条 `{text, citation_ids[]}` 且 `text` ≤200 字、每条至少 1 个有效 `citation_id`；`steps` ≤10 条每条 `{text, citation_ids[]}` 且 ≤300 字、至少 1 个有效 `citation_id`；`part_suggestions` ≤5 项每项 `{part_code, quantity, note?, citation_ids[]}`，`part_code` 必须在请求 parts 清单、数量为正数、至少 1 个有效 `citation_id` 否则丢弃该项并写审计；`citation_ids` 必须指向本次 `citations` 中经 allowlist 校验通过的项，缺引用/悬空 `citation_id`/格式不符、超限、类型错误、缺字段 → 解析失败 `MODEL_UNPARSEABLE`，按 `tool_failure` 映射）；
    6. 生成引用时校验规范化 excerpt 是对应 chunk 原文子串并计算 `excerpt_hash`（64 位小写十六进制）；失败返回 `status=failed`、`error_code=OUTPUT_UNVERIFIED`。
  - 响应：`{status, evidence_label, evidence_conflict, input_redacted, redacted_fields[], redaction_methods[], causes[{text, citation_ids[]}], steps[{text, citation_ids[]}], part_suggestions[{part_code, quantity, note?, citation_ids[]}], citations[{citation_id, doc_id, title, page, section, chunk_id, text_hash, file_hash, license_status, license_tag, excerpt, excerpt_hash}], local_excerpts[{doc_id, title, page, section, chunk_id, excerpt, license_status, license_tag, file_hash, text_hash}], model:{name, version}, temperature, index_version, prompt_hash, sent_chunk_ids[], sent_chunks[{chunk_id, doc_id, title, page, section, file_hash, text_hash, license_status, license_tag}], error_code}`（`evidence_conflict` 为布尔值：模型判定所引片段相互矛盾时为 true，Java 据此走复核原因 `evidence_conflict`）
  - 响应不得缺少 `sent_chunks`/`citations` 元数据（含 `citation_id` 与 `title/page/section`）；Java 按 allowlist 二次校验（见 §4.5）。
  - **危险操作指令审核由 Java 在结构化输出校验阶段执行（v14）**：对 `causes[].text`、`steps[].text`、`part_suggestions[].note` 做内置危险操作词表匹配（至少覆盖：短接/旁路联锁、屏蔽/解除保护、带电拆装、强制启停、绕过安全许可等；词表可配置）；任一命中 → 丢弃全部 AI 建议（保留本地 `local_excerpts`），`error_code=MODEL_OUTPUT_UNSAFE`，本地有结果 `status=degraded` / 无结果 `status=failed`，`evidence_label=manual_review_required`，建复核 `tool_failure`，写审计。
  - **不保存完整 prompt 原文**；`agent_run` 使用 `index_version`（哈希），`corpus_version` 只是 `rag_index_meta` 的人工标签，不用于校验。
  - 失败映射（Python 与 Java 一致，四种输入剔除组合见 4.5）：
    - 模型调用失败（超时/429/500/参数错误/输出解析失败含 `MODEL_UNPARSEABLE`/401）且本地检索有结果 → `status="degraded"`, `evidence_label="manual_review_required"`；
    - 模型调用失败且本地检索无结果或失败 → `status="failed"`, `evidence_label="manual_review_required"`；
    - 模型路无 external 候选（不调用模型）：本地有结果 → `status="degraded"`；本地无结果 → `status="failed"`；均 `evidence_label="manual_review_required"`；
    - 输入被**整体剔除**：不调用模型；本地检索有结果 → `status="degraded"`，本地无结果 → `status="failed"`；均 `input_redacted=true`、`evidence_label="manual_review_required"`；
    - 输入被**部分剔除**且剩余症状文本可调用模型 → 调用模型，成功时 `status="succeeded"` 但 `evidence_label="manual_review_required"`；模型失败时按前两条（本地有结果 `degraded` / 无结果 `failed`）；所有 input_redacted 情况均建 `agent_review(reason=input_redaction)` 并触发 `ai_review_required` 通知维修主管。
  - 安全校验：`sent_chunk_ids` 与 `citations` 中不得出现 `local_only` 文档的 chunk；`local_excerpts` 不得进入模型请求；`local_excerpts` 中 `license_tag=local_only` 或 `license_status<>'confirmed'` 的 chunk 不得出现在 `sent_chunk_ids`/`sent_chunks`（confirmed+external_ok 的 chunk 允许同时出现在两处）。Java 侧按 allowlist 校验任何元数据缺失/哈希不符/版本不符/不在 allowlist/摘录不是对应 chunk `normalized_text` 子串，违反则丢弃输出、`status=failed`、`agent_review(reason=license_violation)` 并通知主管；Java 结构化输出校验（引用绑定 `citation_ids ⊆ citations`、`citations ⊆ sent_chunks` 经 allowlist 通过、危险词表）任一失败按 `MODEL_UNPARSEABLE`（`tool_failure`）或 `MODEL_OUTPUT_UNSAFE` 处理（丢弃 AI 建议、保留本地摘录、`manual_review_required`、建 `tool_failure` 复核并写审计）。

## 6. 事务与并发约定（实现约束）

- **全局加锁顺序（条件前缀，所有路径唯一）**：
  - 涉及设备/停机的路径（建单/告警处理、`/start`、`/continue-repair`、`/pause`、`/submit-acceptance`、`/acceptance` 的 passed 分支、`/cancel` 等**一切会写 `equipment.status` 或停机关联的迁移**；`/cancel` 无条件先锁设备）：`equipment` 行 → `work_order` 行（多张按 `id` 升序）→ `spare_part` 行（按 `id` 升序）→ `spare_part_reservation` 行（按 `id` 升序）。
  - 不涉及设备的库存路径（预占、发料、退库、释放、关单）：`work_order` 行 → `spare_part` 行（按 `id` 升序）→ `spare_part_reservation` 行（按 `id` 升序）。
  - `receive` 只锁 `spare_part` 行；安全许可提交/审批及不写 `equipment`/`downtime` 的纯工单迁移只锁 `work_order` 行。
  - 需要锁预占但尚未知 `part_id` 时，先无锁读取候选预占的 `part_id` 集合，锁备件行后再锁预占行并复核状态；释放、取消、发料、退库、预占、关单全部遵守同一条件前缀顺序。
- 状态迁移用条件更新：`update work_order set status = ? where id = ? and status = ?`；影响行数 0 → 409（或按唯一键判断为幂等回放）。关闭状态历史使用 `where work_order_id=? and left_at is null and entered_at <= ?` 并断言恰好更新 1 行，否则抛错回滚整个事务；`work_order_status_history.left_at` 受数据库约束 `left_at is null or left_at >= entered_at`（V5，第三轮 P2-02）。
- 创建工单：事务内先锁 `equipment` 行 → 插入 `work_order`（`active_dedup_key` 唯一索引）——捕获 `DuplicateKeyException` 后查回开放工单并追加来源事件，返回 200；人工报修同事务写 `equipment_event(manual_report)` 与 `work_order_source_event`。
- 取消（`/cancel`）：先无锁读工单取 `equipment_id` → **无条件锁 `equipment` 行** → 锁 `work_order` → 备件（id 升序）→ 预占（id 升序，选择开放预占的加锁 SQL 仅锁预占行 `FOR UPDATE OF r`，不锁不参与取消的已退预占对应备件）→ 打开的暂停 → 活跃停机；取得全部相关锁后再统一读取 `now`（锁定阶段/执行阶段拆分，第三轮 P2-01）→ 锁后复核工单状态与停机关联并按当前活跃停机关联的 `in_progress` 工单重算设备状态（`retired` 不变）；同一事务闭合打开暂停区间（若 `paused`）、改状态为 `cancelled`、对全部预占释放剩余并自动退库、重算 primary/停机结束（`primary` 被取消时先把原 `primary` 行改 `linked` 再提升最早活跃 `linked`；无活跃工单则停机结束）、释放 `active_dedup_key`。
- 停机：`downtime.active_equipment_id` 生成列唯一索引 + 设备行锁保证每设备一条活跃停机；`downtime_work_order.active_primary_downtime_id` 唯一索引保证每停机一条 primary；并发以先拿到设备行锁者为准；活跃工单集合为空（全部达到 `pending_close`/`completed`/`cancelled`）时停机结束；新停机/回拨 `started_at = min(occurred_at, 锁后 now)`，禁止未来时间（R-01）；`V6` 校正存量 `started_at > created_at` 与 `ended_at < started_at` 的异常停机，保留来源事件 `occurred_at`（第三轮 P2-04）；`primary` 仅在取消时提升，验收通过不改关联关系（R-03）；验收通过仅在当前工单关联活跃停机时重算设备状态（第三轮 P2-05）。
- 安全许可：提交/审批/开工/恢复都先锁 `work_order` 行；许可版本用 `(work_order_id, version)` 唯一 + 期望版本校验；许可状态从 `RELEASE` 变 `HOLD` 与开工/恢复互斥；确认/审批的 `check_code` 静态集合校验按设备等级的阻断项完整性（A/B 五项、C 仅 `loto`、不得含审批项）及最新版本已决项重复审批校验在 claim 前执行（无锁预检，锁内为最终权威，第三轮 P2-06）；确认的等级集合预检传入当前 actor，仅当工单存在且当前维修工为受派人时执行，不存在/越界统一由锁内路径 404（第四轮 P2-04）。
- 库存：按条件前缀锁顺序加锁 + 条件原子更新（见 [领域数据模型](domain-model.md) 2.4 的 SQL 条件）；事务内校验不变量；发料/退库/释放的首次无锁预占快照在静态校验后、幂等 claim 前固化，属于单次逻辑命令并在 1213/1205 整事务重试间复用（每轮仍重新加锁并用首次快照比对；已完成成功键优先重放），锁后若预占快照变化直接 409（第三轮 P1-02、第四轮 P1-02）；累计列 `DECIMAL(20,2)` 超上限返回 409 `STOCK_LIMIT_EXCEEDED`（预占先判累计上限再判可用库存）；并发失败返回 409。
- 关单：锁工单行后检查是否存在 `active/partially_issued` 预占；预占创建、发料、释放、退库都先锁工单行，因此与关单串行。
- **取消的暂停与库存闭包**：若工单 `paused`（仅无任何维修周期可取消），同事务闭合打开的 `work_order_pause`（`ended_at`=操作时间、`duration_seconds`=区间秒数，更新工单 `pause_ended_at`；无打开周期，不涉及 `repair_cycle.pause_seconds`）；对**全部**预占（`active`/`partially_issued`/`issued`/`released`）先释放剩余预占，再对 `issued_quantity - returned_quantity` 自动写 `stock_movement(type=return)` 并更新备件与预占；最终 `returned`（有发料）或 `released`（无发料），无活跃预占且无未退发料残留。
- 幂等：`processing` 记录租约 5 分钟 + `owner_token` fencing；业务事务提交时校验 `owner_token` 并写 `completed`，失败整体回滚（`IDEMPOTENCY_OWNER_LOST`）；无 body 接口的幂等请求体为 `null`，非空 body 在 claim 前 400。
- 数据库隔离级别 `READ COMMITTED`（MySQL 8.4）。
- **死锁/锁等待超时重试（第二轮 F-10 统一）**：所有 `@Transactional` 幂等写路径与外部告警接口共用 `TransactionLockRetry`：捕获 MySQL 死锁/锁等待超时（1213/1205）后整事务回滚并重试**最多 2 次（共 3 次尝试）**，业务写入、幂等完成态与审计同事务提交/回滚；重试耗尽统一返回 409 `IDEMPOTENCY_IN_PROGRESS`（不新增错误码），不返回 500。
- **写路径取时（F-03，第三轮补充）**：所有写路径在取得相关行锁后再读取 `now`；`/cancel` 取得全部相关备件/预占/暂停/停机锁后统一取 `now`（第三轮 P2-01）；人工报修/外部告警/模拟告警在取得设备行锁以及并入已有开放工单时的 `work_order` 行锁后再确定最终 `now` 并重新校验事件窗口，人工报修缺省 `occurred_at` 使用最终 `now`，校验通过后才写来源事件/停机/审计（第四轮 P2-03）；状态历史、暂停区间、验收/取消/停机时间使用同一锁后时钟；时长/区间经 `TimeIntervals` 校验非负，不使用 `Math.max(0, ...)` 掩盖负区间；关闭状态历史额外要求 `entered_at <= now` 且恰好更新 1 行。
- 建单生成 `order_no`：建单事务内 `work_order_no_seq(biz_date CHAR(8) PK, last_seq INT)` 行锁自增，`biz_date` 按 Asia/Shanghai 日界线，`WO-yyyyMMdd-序号`，不补号。
- 二维码换码：同事务撤销旧 token（`revoked` + `revoked_at`）并插入新 active token、更新 `equipment.qr_token_id`；`qr_token.active_equipment_id` 生成列唯一索引保证每设备最多一个 active token。
- 安全许可/工单状态/库存/审批/裁决/通知/AI 调用都在 `audit_log` 留痕；`trace_id` 贯穿请求日志与审计；审计与日志脱敏（不记 `password_hash`/token/密钥/完整附件内容）。
