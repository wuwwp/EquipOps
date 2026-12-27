# EquipOps Web 认证与会话安全设计（服务端会话 + CSRF + WebSocket 鉴权）

- 状态：**已实施并验收（2026-12-26）**，作为当前实现与验收基线
- 适用范围：EquipOps 同源 Web/H5 SPA；不包含原生 App/PDA、企业 SSO、离线同步、Redis/多实例会话
- 依据：已归档方案 `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md`（v3，0 阻断 / 3 高 / 5 中 / 2 低已销项）
- 代码基线：改造前提交 `73b0edc`；Spring Boot 4.2.1 / Spring Security 7.2.1；Flyway V0–V11（27 张表）
- 实施状态：会话认证、WebSocket 握手改造与全量 E2E 已落地（2026-12-26）；现行运行时代码、OpenAPI、权限矩阵与本文一致，历史方案与评审记录见上述归档路径。

## 1. 结论与设计原因

**保留同源单体的定位，把浏览器认证从「无状态 JWT」改为「MySQL 服务端会话 + 随机 opaque 会话 ID + HttpOnly Cookie」，CSRF、SecurityContext、授权与错误入口继续由 Spring Security 负责，WebSocket 改为 Cookie/Origin/权限握手鉴权。**

设计原因：

- 改造前 JWT 30 分钟自包含且无服务端状态：禁用账号、重置密码、调岗、降权、角色变更最长 30 分钟内不生效，服务端无主动吊销和登出能力；`sessionStorage` 中的 token 可被 XSS 直接读取复制。
- EquipOps 是同源单体，Nginx 同时提供 SPA、`/api`、`/ws`，无跨域和多实例会话需求；用 MySQL 持久化会话即可获得即时吊销、双重过期与审计能力，不引入 Redis、OIDC/SSO 等当前不需要的组件。
- 自研范围严格限定为会话生成、存储、验证、过期与吊销；CSRF、SecurityContext、授权、`@PreAuthorize`、错误入口均复用 Spring Security，避免自定义重造安全框架。
- HttpOnly Cookie 降低 XSS 直接复制凭证的风险，但不阻止 XSS 以当前会话身份发请求，因此仍需 CSRF 防护与 CSP 收紧。

## 2. 设计目标与非目标

### 2.1 目标

1. 浏览器只通过 HttpOnly Cookie 持有随机会话 ID；JS、`localStorage`、`sessionStorage` 不保存认证凭证。
2. 每次请求以 `user_session JOIN user` 读取当前会话与用户当前 `role/workshop/enabled/display_name`，权限变更下一请求生效。
3. 主动登出、账号安全变更吊销、过期清理、WebSocket 关闭与重连复核形成闭环。
4. Cookie 模式具备 Spring Security Header-only CSRF 防护；机器告警、健康检查、Prometheus 不受会话或 CSRF 拦截。
5. 业务 API 路径、JSON 请求体、幂等语义、权限码、数据范围策略、错误信封和 `authz_denied` 日志字段保持不变。
6. 契约冻结（2026-12-26 会话认证改造时点）：44 operations（19 读 + 25 写）/ 20 JSON 请求体 / 37 权限码 / 40 业务权限 operation / 160 权限矩阵 / 21 幂等业务写 / 2 机器接口 / 23 强制 CSRF 写（21 业务写 + login + logout）/ 5 无请求体写 / 21 业务写身份一致性 Header / 27 错误码。**v10 精简重构后（2026-12-27）当前口径**：45 operations（新增 `GET /api/reports/sla`，20 读 + 25 写）、38 权限码、41 业务权限 Handler、164 权限矩阵；其余不变，见 [api.md](api.md)、[permissions.md](permissions.md)。

### 2.2 非目标

- 不接 SSO/LDAP/OIDC/Keycloak/Spring Authorization Server，不做原生 App/PDA，不做 Redis 或多实例会话。
- 不重写业务 RBAC、`WorkOrderAccessPolicy`、`WorkOrderScopeSql` 与 AI 权限策略。
- 不改变告警摘要全厂可见边界；不向告警广播增加维修记录原文、报修描述、人员信息、AI 诊断内容等新字段。
- 不做并发登录数量限制、设备指纹、IP 绑定、MFA。
- 不新增数据库触发器或会话版本列；直接绕过受控入口改库不在同事务吊销保证范围内。

## 3. 会话数据模型与生命周期

### 3.1 V12 `user_session`

| 列 | 类型 | 说明 |
|---|---|---|
| `id` | `bigint` 主键自增 | 内部主键 |
| `session_hash` | `char(64) ascii_bin` 唯一 | 原始 session id 的 SHA-256 小写 hex |
| `user_id` | `bigint` 外键 → `user(id)` | `on delete cascade on update restrict` |
| `created_at` | `datetime(3)` | 创建时间 |
| `last_seen_at` | `datetime(3)` | 最近活跃时间 |
| `idle_expires_at` | `datetime(3)` | 空闲过期时间（滑动） |
| `expires_at` | `datetime(3)` | 绝对过期时间（12 小时） |
| `revoked_at` | `datetime(3)` | 吊销时间 |
| `revoke_reason` | `varchar(32)` | 吊销原因码 |

- 索引：`user_id`、`expires_at`、`revoked_at`；检查约束 `last_seen_at >= created_at AND idle_expires_at >= last_seen_at AND idle_expires_at <= expires_at AND expires_at > created_at`。
- 原始 session id：`SecureRandom` 32 字节 → base64url 无 padding（43 字符）；只写入 Cookie，不落库、不写日志。
- 哈希：`SHA-256(raw)` 64 位小写 hex；不使用 BCrypt，避免每次请求的高成本与无法按哈希索引。
- 不存角色/车间：每次请求从 `user` 读取当前值。
- 表数 27 → 28；不保留 JWT 相关表或字段。

### 3.2 过期与续期

- 空闲 30 分钟、绝对 12 小时。
- 续期使用单条原子条件 SQL：
  - `set last_seen_at = now, idle_expires_at = least(now + 30m, expires_at)`
  - `where session_hash = ? and revoked_at is null and expires_at > now and idle_expires_at > now and last_seen_at <= now - 60s`
- 更新 0 行不判定当前请求失效（可能是并发请求已续期）；本次有效性以初始查询为准，下一请求再核对。最多约 60 秒空闲误差。
- 被动请求携带 `X-EquipOps-Passive: 1` 时跳过续期；覆盖大屏告警触发的 `scheduleSummaryRefresh` 全链路、snapshot 触发 `applyLatestSnapshot → loadHistory`、`selectedEquipmentId` 自动变化触发的 history、WS 断线重连后的 `/me` 复核与后续分页。
- 清理任务：显式启用 `@EnableScheduling`；分批删除 `expires_at < now - 7d` 或 `revoked_at < now - 7d` 的记录；单批上限可配置，任务失败不影响主流程。

### 3.3 吊销与账号变更

| 变更 | 行为 |
|---|---|
| 主动登出 | 吊销当前会话并关闭该会话 WS、清 Cookie |
| 禁用账号 | 同事务吊销该用户全部会话；重新启用后必须重新登录 |
| 密码重置 | 同事务吊销全部会话 |
| 新增任何权限或扩大敏感数据范围 | 同事务吊销全部会话 |
| 权限集合互有增减的角色转换 | 按提权处理：同事务吊销全部会话 |
| 纯降权或同级车间调整 | 下一请求按数据库当前权限/车间生效，不强制登出；前端经 `/me` 同步 |
| 连续登录失败锁定 | 只阻止登录，不吊销已有正常会话 |

- 四角色权限集合不是简单高低等级，必须比较权限集合与数据范围变化，不能只比较角色名称。
- 当前无用户管理写接口；提供受控事务维护服务/维护 SQL，把更新 `user` 与吊销其会话放在同一事务。
- `DatabaseSeeder` 仅在检测到实际安全属性变化（角色/车间/启用状态）时吊销；重复 seed 不踢用户。
- 应用内事务通过 `afterCommit` 通知 WS Hub 即时关闭连接；独立 seed/维护 SQL 进程只能写数据库吊销，其 WS 关闭由 60 秒复核兜底。
- 幂等回放：`IdempotentCommandExecutor` 在 `REPLAY` 返回已保存结果前执行当前权限/范围校验钩子，防止调岗/降权后旧幂等键回放敏感内容；不改变幂等键作用域。

## 4. 认证过滤链、CSRF 与状态码矩阵

### 4.1 过滤器职责与顺序

- Servlet 层保持 `SessionCreationPolicy.STATELESS`，禁用 request cache，不创建、不接受 `HttpSession`；验收断言响应与请求链路无 `JSESSIONID`。
- `SessionAuthenticationFilter`：放在 `SecurityContextHolderFilter` 之后、`CsrfFilter` 之前，只注册一次。
  1. 精确跳过两个机器接口 `POST /api/integrations/alarms`、`POST /api/integrations/alarms/recovery`，以及 `GET /actuator/health`、`GET /actuator/prometheus`。
  2. 无 Cookie 或格式非法 → 保持匿名；有 Cookie → SHA-256 后查 `user_session JOIN user`，校验未吊销、未过期（空闲与绝对）、`user.enabled = 1`。
  3. 有效 → 构造 `SessionUserPrincipal`，授权 = `ROLE_*` + 当前角色权限码，写入 `SecurityContext`；非被动请求执行条件续期。
  4. 无效/过期/吊销/禁用 → 只保留匿名，不写响应、不清 Cookie。
  5. 数据库等异常 → 不降级为匿名或放行，由过滤器层统一错误写出器输出既有 500 错误信封（不依赖 MVC `@ControllerAdvice`）。
- `RestAuthenticationEntryPoint` 负责统一 401 信封；`RestAccessDeniedHandler` 只负责已认证后的业务权限拒绝并记录 `authz_denied`，不处理 CSRF。
- `RestErrorWriter` 支持受控 `details` 对象；默认仍为 `{}`。

### 4.2 CSRF 实现

- `CookieCsrfTokenRepository` + 自定义 `CsrfTokenRequestHandler`：**Header-only**，只从 `X-XSRF-TOKEN` 读取原始 token，禁止请求参数回退；不使用 `SpaCsrfTokenRequestHandler` 默认参数回退；保留 deferred token 的生成与保存能力。
- 主动加载 CSRF Cookie 只发生在会进入认证/登录流程的响应；机器接口、actuator、WS 握手不生成 CSRF Cookie。
- 首访 `GET /api/auth/me` 未登录返回 401 并确保下发 CSRF Cookie。
- 登录提交必须携带有效 CSRF；登录事务提交后显式删除旧 CSRF 并生成/保存新 token 与 Cookie，旧 Header 立即失效。
- 业务写：21 个业务写 + login + logout 共 23 个写接口强制 `X-XSRF-TOKEN` Header。
- 登出校验 CSRF 后吊销会话并清会话 Cookie 与 CSRF Cookie。
- `/me` 已有 CSRF Cookie 时返回原 token，不负责轮换。
- CSRF 拒绝处理器独立于 `RestAccessDeniedHandler`，显式判断 `authentication == null || !authentication.isAuthenticated() || trustResolver.isAnonymous(authentication)`：
  - 受保护非公开路径且匿名 → 委托 401（匿名优先于 CSRF）；
  - login/logout → 403 `FORBIDDEN` + `details.reason = CSRF_INVALID`；
  - 已认证且 CSRF 失败 → 403 `FORBIDDEN` + `details.reason = CSRF_INVALID`；
  - 不写 `authz_denied` 日志。

### 4.3 状态码矩阵（冻结）

| 场景 | 结果 |
|---|---|
| `GET /api/auth/me` 无会话/过期会话 | 401；响应确保下发或保留 CSRF Cookie |
| `POST /api/auth/login` 缺/错 CSRF | 403 `FORBIDDEN`，`details.reason=CSRF_INVALID` |
| `POST /api/auth/login` 带过期会话 Cookie + 有效 CSRF | 正常校验凭证；成功后创建新会话并覆盖 Cookie，提交后轮换 CSRF |
| `POST /api/auth/logout` 有效 CSRF + 有效/无/过期会话 | 204；有有效会话则吊销，清会话 Cookie 与 CSRF Cookie |
| `POST /api/auth/logout` 缺/错 CSRF | 403 `CSRF_INVALID`，不吊销任何会话 |
| 受保护接口无/过期/吊销/禁用会话 | 401 既有信封 |
| 受保护写同时无会话 + 缺 CSRF | 401（匿名优先） |
| 有效会话业务写缺/错 CSRF | 403 `FORBIDDEN` + `details.reason=CSRF_INVALID` |
| 业务写缺/非法 `X-EquipOps-Actor-Id` | 400 既有校验错误；不进入 controller/幂等 claim |
| 业务写 `X-EquipOps-Actor-Id` 与认证主体不一致 | 403 `FORBIDDEN` + `details.reason=ACTOR_MISMATCH`；不执行业务 |
| 有效会话 + 有效 CSRF + 缺权限 | 403 + 既有 `authz_denied` 日志 |
| 有效会话 + 越界资源 | 404 既有信封（内部 `OUT_OF_SCOPE`） |
| 机器接口两路径 | 不解析用户会话，不校验/生成 CSRF；仅 `X-Alarm-Key` + 限流/审计 |
| 健康检查/Prometheus | `permitAll`，不查会话、不生成 CSRF Cookie、不创建 Servlet Session |

`CSRF_INVALID` 与 `ACTOR_MISMATCH` 只使用既有错误体的 `details.reason`，不新增错误码（保持 27）。

### 4.4 机器接口与监控接口

- 仅 `POST /api/integrations/alarms`、`POST /api/integrations/alarms/recovery` 豁免会话与 CSRF，继续 `permitAll` + `X-Alarm-Key` 认证、限流、审计；不得扩大到 `simulated-alarms`。
- 仅 `GET /actuator/health`、`GET /actuator/prometheus` 豁免会话与 CSRF 生成，不影响 Compose 健康检查。

## 5. Cookie、HTTPS 与配置

| 项 | 生产 | 演示/开发（显式非生产 profile） |
|---|---|---|
| 会话 Cookie 名 | `__Host-equipops_session` | `equipops_session` |
| CSRF Cookie 名 | `__Host-XSRF-TOKEN` | `XSRF-TOKEN` |
| 会话 Cookie 属性 | `HttpOnly; Secure; SameSite=Lax; Path=/`，无 `Domain`，不设 `Max-Age` | `HttpOnly; SameSite=Lax; Path=/`，允许 `Secure=false` |
| CSRF Cookie 属性 | JS 可读；`Secure; SameSite=Lax; Path=/`，无 `Domain` | JS 可读；`SameSite=Lax; Path=/`，允许 `Secure=false` |
| CSRF Header | `X-XSRF-TOKEN` | 同左 |
| 身份一致性 Header | `X-EquipOps-Actor-Id` | 同左 |

- 生产 profile 默认要求 `Secure=true` 且满足 `__Host-` 约束（Secure、Path=/、无 Domain）；配置错误启动失败。只有显式 `demo`/`dev` profile 可关闭 Secure。
- 同一主机不混跑生产与演示 Cookie；Cookie 不按端口隔离。
- 前端从显式部署配置读取 Cookie 名与安全模式，不使用 Vite production 模式推断 HTTPS（VM HTTP 演示也使用生产构建产物）。
- TLS 终止在 Nginx；代理保留 `Set-Cookie`、`Cookie`、`Origin`、`X-XSRF-TOKEN`、`X-EquipOps-Actor-Id`、`Upgrade/Connection` 与外部 host/port。
- 生产 CSP `connect-src` 收紧到实际 `wss://<host>`。

## 6. 登录、登出与多标签页身份一致性

### 6.1 登录

- 保留严格 JSON、限流、5 次失败锁 15 分钟、BCrypt、`enabled` 检查。
- 事务内：生成 session → 写 `user_session` → 更新 `user.last_login_at` → 若请求携带可解析旧会话则吊销旧会话 → 提交。
- 事务提交后才写 `Set-Cookie` 新会话与轮换后的 CSRF Cookie；返回 `{ "user": UserProfile }`，不再返回 `access_token/token_type/expires_in`；响应带 `Cache-Control: no-store`。
- 登录失败或回滚不提前写 Cookie。

### 6.2 登出

- 新增 `POST /api/auth/logout`：`permitAll` + 强制 CSRF，无请求体。
- `ApiMediaTypeFilter` 无请求体写接口 4 → 5；非空体在进入吊销前返回 400。
- 有有效会话则吊销并 `afterCommit` 关闭 WS；无/过期会话也返回 204；清会话 Cookie 与 CSRF Cookie。
- 不新增 `auth:logout` 权限码；会话认证改造时点权限码保持 37、受业务权限控制的 operation 保持 40（v10 加入 SLA 报表后现为 38 权限码 / 41 业务权限 Handler，见本文开头口径注记与 [permissions.md](permissions.md)）。

### 6.3 业务写身份一致性

- 21 个业务写接口必须携带 `X-EquipOps-Actor-Id: <页面预期用户 ID>`；该 Header 不参与认证或授权，只作为执行一致性条件。
- 统一拦截器在 controller 与幂等 claim/replay 之前校验：缺失/非正整数 → 400 既有校验错误且不占幂等键；与 `SessionUserPrincipal.userId` 不等 → 403 `FORBIDDEN` + `details.reason=ACTOR_MISMATCH`，不执行业务。
- 前端敏感页面/表单向请求封装传页面捕获的 `expectedActorId`；其他业务写默认使用 store 当前 `user.id`。页面持有 A 身份而 Cookie 已是 B 时，请求携带 A 被服务端拒绝。
- `authEpoch` 在登录、登出、切号、本地失效时递增；登录/登出串行化；窗口 `focus`/`visibilitychange` 调用 `/me` 复核身份并更新状态。
- `BroadcastChannel('equipops.auth')` 广播登录/登出/身份变化；其延迟只影响本地 UI，不能造成跨账号误提交。

## 7. WebSocket 鉴权、注册状态机与关闭码

### 7.1 握手阶段（HTTP 状态）

| 场景 | 响应 |
|---|---|
| 无有效会话 Cookie / 过期 / 吊销 / 禁用 | HTTP 401 |
| Origin 缺失 / `null` / 非法 / 多值 / 不匹配 | HTTP 403 |
| 账号缺少 `telemetry:read` | HTTP 403 |
| 携带遗留 `?token=`（即使 Cookie 有效） | HTTP 400，拒绝升级 |
| 有效 Cookie + 精确 Origin + 权限 | 101 升级成功 |

- `/ws/**` 要求已认证，不再 `permitAll`。
- Origin 精确匹配显式配置的 `scheme://host[:port]` 白名单；生产禁止通配符，不从未验证的 `Host`/`Forwarded` 动态生成。
- 握手不生成 CSRF Cookie。
- 广播维持全厂可见的现有字段（含 `work_order_id`/`order_no`），不扩大字段；`docs/permissions.md` 明确“告警摘要全厂可见，工单详情按范围授权”。

### 7.2 注册状态机

1. `afterConnectionEstablished`：创建连接并以 `PENDING` 状态加入注册表（按 session hash 索引）；PENDING 禁止发送任何帧，不加入广播集合。
2. 注册后复查会话有效性与 `telemetry:read`。
3. 在注册表锁内确认连接未被吊销/关闭后转 `ACTIVE`，在锁内/激活后发送首帧快照。
4. 吊销事务提交后 `afterCommit` 调用 Hub：在锁内把该 session hash 的 PENDING 与 ACTIVE 连接全部标记 `CLOSED`/移除并关闭。
5. 广播与发送只面向 ACTIVE 集合，并在锁内检查状态后发送。

### 7.3 已建立连接与复核

- 每 60 秒按 session hash 去重复核（无连接不查库）；会话过期/吊销/禁用/权限丢失则关闭；数据库不可用关闭 `1011`。
- 关闭码：`4401` 会话失效/吊销/禁用；`4403` 权限失效；`1011` 数据库等异常。
- 应用内吊销即时关闭；独立 seed/维护 SQL 的 WS 关闭最多 60 秒复核生效。
- 前端异常断开（浏览器多为 1006）先带 `X-EquipOps-Passive: 1` 调 `/me` 复核；401 不再重连并跳登录；可重试错误有限退避；收到 `4401`/`4403` 不重试。

## 8. 前端认证生命周期

- `utils/session.ts`：移除 token 的 `sessionStorage` 读写；启动一次性清理旧 `equipops.token`，保留扫码业务 QR Token。
- `stores/auth.ts`：
  - 删除 `token`；状态为 `user`、`initialized` 与递增的 `authEpoch`。
  - `ensureInitialized()` 始终调用 `GET /api/auth/me`（并发去重）；成功写 `user`，401 保持未登录，失败也标记初始化完成。
  - 拆分 `invalidateLocal()` 与 `logoutServer()`：401 回调只本地失效，不递归登出；主动登出等待 `POST /api/auth/logout`（带 CSRF），失败提示后清本地并跳转；登录/登出串行化。
  - 异步响应写入前比对 `authEpoch`，忽略旧身份迟到响应。
- `api/client.ts`：删除 `Authorization`；使用 Axios 内置同源 XSRF（Cookie/Header 名来自显式部署配置）；业务写统一注入 `X-EquipOps-Actor-Id`；401 排除 login/me；403 `CSRF_INVALID` 时重新初始化 `/me` 并提示重试，不自动重放业务写；支持 `passive: true` 注入 `X-EquipOps-Passive: 1`。
- 路由与布局：按 `initialized`/`user` 判断登录态，不再依赖 token；主动登出调用服务端；窗口重新获得焦点/可见时调用 `/me` 复核。
- 大屏：`telemetrySocket.connect()` 不传 token；告警刷新、snapshot 历史加载、`selectedEquipmentId` 自动历史加载、分页与重连 `/me` 均带 passive 标记；身份变化或登出关闭 WS。
- `telemetrySocket.ts`：同源 WS URL 无 query 凭证；有限重连并先 passive `/me` 复核。

## 9. 后端与契约改动清单

### 9.1 新增

- Flyway V12 `user_session`（28 表）。
- 会话组件：`SessionUserPrincipal`、`SessionRepository`、`SessionService`、`SessionIdGenerator`/`SessionHash`、`SessionAuthenticationFilter`。
- CSRF：`CookieCsrfTokenRepository` 配置 + Header-only `CsrfTokenRequestHandler` + 主动加载 + 独立 `CsrfAccessDeniedHandler`。
- `ActorConsistencyInterceptor`：21 个业务写校验 `X-EquipOps-Actor-Id`。
- `SessionCleanupJob`（`@EnableScheduling`）。
- `AuthController.logout` 与受控的账号安全变更/吊销服务。
- WebSocket：Cookie/Origin/权限握手拦截器、PENDING→ACTIVE 注册状态机、`afterCommit` 关闭、60 秒复核任务。

### 9.2 修改与退役

- 退役 `JwtClaims`、`JwtKeyRing`、`JwtTokenService`、`RotatingJwtDecoder`、OAuth2 Resource Server 配置与依赖、`LoginResponse` 的 token 字段、`TelemetryHandshakeInterceptor` 的 JWT/query token 逻辑；保留 `spring-boot-starter-security` 与 `AuditLogSanitizer` 中用于脱敏/安全测试的 JWT/Bearer 规则。
- `EquipOpsProperties` / `application.yml`：移除 JWT 绑定，增加 Cookie 名与 Secure、会话时长、被动 Header、WS Origin 白名单、profile 校验配置。
- `AuthService`、`LoginTransactionService`、`LoginOutcome`、`LoginSuccess`：改为会话创建/吊销与 `SessionUserPrincipal`。
- 约 20 个 Controller 的 `@AuthenticationPrincipal Jwt` 替换为 `SessionUserPrincipal`。
- `RequiredPermissionInterceptor` / `AuthzDenialLogger`：适配 `SessionUserPrincipal`；日志字段与脱敏不变。
- `ApiMediaTypeFilter`：无请求体写接口 4 → 5（logout）。
- `DatabaseSeeder` / 受控维护入口：按 §3.3 判断吊销。
- `IdempotentCommandExecutor`：REPLAY 前当前权限/范围校验钩子。
- WebSocket：`TelemetryWebSocketConfig`、`TelemetryHandshakeInterceptor`、`TelemetryWebSocketHub`、`TelemetryWebSocketHandler`。
- Nginx：TLS/HTTPS、WS `Origin`/`Upgrade`/外部 host/port 转发、CSP `connect-src` 收紧、401 响应不缓存不覆盖 Cookie。

### 9.3 OpenAPI 契约

- `bearerAuth` → `cookieAuth`（`apiKey in cookie`，生产名 `__Host-equipops_session`，演示名在说明中写明）；机器接口保留 `alarmKey`。
- `POST /api/auth/login`：`security: []`，增加 403 响应，必填 `X-XSRF-TOKEN` Header。
- `POST /api/auth/logout`：`security: []`，响应 204/400/403 与公共 405/406/415/500，必填 `X-XSRF-TOKEN` Header。
- 21 个业务写接口：必填 `X-XSRF-TOKEN` 与 `X-EquipOps-Actor-Id` Header；说明 `details.reason=CSRF_INVALID`/`ACTOR_MISMATCH`。
- 登录响应 schema 移除 `access_token/token_type/expires_in`，仅保留 `user`。
- 数量冻结（2026-12-26 会话认证改造时点）：44 operations / 20 JSON 请求体 / 37 权限码 / 40 业务权限 operation / 160 权限矩阵 / 21 幂等业务写 / 2 机器接口 / 23 CSRF 写 / 5 无请求体写 / 27 错误码。**当前（v10，2026-12-27）**：45 operations（新增 `GET /api/reports/sla`）/ 38 权限码 / 41 业务权限 Handler / 164 权限矩阵，其余计数不变，见 [api.md](api.md)、[permissions.md](permissions.md)。

## 10. 测试、验收与上线回滚

### 10.1 验收重点

- 会话：生成格式、哈希落库、原始值不落库不入日志、空闲/绝对过期、条件续期、被动请求不续期、清理任务批次与重复执行。
- 状态矩阵：§4.3 每行；CSRF 参数不可替代 Header；登录前后 token 轮换且旧 Header 失效；无 `JSESSIONID`；过滤器 DB 异常 500 信封。
- 机器/监控：两告警路径与 health/prometheus 不查会话、不生成 CSRF Cookie、不创建 Servlet Session；带无效 Cookie 不影响。
- Actor 一致性：21 个业务写缺失/非法 400 且不占幂等键；不匹配 403 `ACTOR_MISMATCH`；匹配正常。
- 吊销/权限：禁用、启用、密码重置、提权/混合角色转换、纯降权、同级车间调整、连续失败锁定、调岗后的 404/本人报修/新车间授权、幂等 REPLAY 检查、重复 seed 不吊销。
- WebSocket：握手 401/403/400/101；Origin 必填精确匹配；`telemetry:read`；PENDING→ACTIVE 并发吊销无首帧；`afterCommit` 即时关闭；60 秒复核；DB 异常 1011；关闭码 4401/4403。
- 前端/E2E：无 Authorization、Header-only CSRF、`authEpoch`、401 不递归、主动登出等待/失败提示、旧 token 清理保留 QR Token、Actor/passive Header、WS 无 token 与有限重连、多标签页切号被服务端拒绝、空闲 30 分钟过期。

### 10.2 上线与回滚

- 发布单元：`compose.yaml`、`scripts/compose-up.sh`、`.env.example`、应用镜像、前端构建/镜像、Nginx/TLS 配置、OpenAPI 与文档一次性切换，不做 JWT/Cookie 双轨。
- 部署后终止旧 WS、全员重新登录、清理运行时 `JWT_SECRET`/`JWT_SECRET_PREVIOUS`。
- 回滚顺序：暂停认证写入与新 WS 握手并等待在途登录事务 → 全量吊销 `user_session`、关闭全部 WS → 保持生产 HTTPS/TLS 入口（旧前端镜像内置 HTTP-only nginx、旧 compose 只映射 80，不能直接覆盖生产 TLS 入口）→ 恢复旧 JWT 应用/前端并使用全新 `JWT_SECRET`、清空 `JWT_SECRET_PREVIOUS` → 保留 V12 与 Flyway 历史禁止删表 → 真实 MySQL 演练升级→回滚→再升级，再次升级前断言无有效会话。
- 回滚后全员重新登录；旧 JWT 不得复活。
- **2026-12-26 真实 MySQL 8.4 演练结果（`equipops_drill`，VM 外部 MySQL 3307 + 实际旧/新后端 jar）**：
  - 升级：旧基线 `73b0edc` 迁移到 V11（27 张业务表 + Flyway 表）并 seed；旧 JWT 登录与 `/api/auth/me` 200 → 切换新后端自动应用 V12（`user_session`，28 张业务表 + Flyway 表）；新登录返回仅 `user`、`equipops_session` HttpOnly Cookie，`user_session.session_hash` 为 64 位 hex，Cookie 会话访问 `/api/auth/me` 200。
  - 回滚：停止新后端后执行 `UPDATE user_session SET revoked_at=UTC_TIMESTAMP(3), revoke_reason='rollback' WHERE revoked_at IS NULL`（有效会话 0）→ 旧基线以**全新 `JWT_SECRET`、清空 `JWT_SECRET_PREVIOUS`**、保留 V12/Flyway 历史启动成功（Flyway 校验 13 条已应用迁移通过，无需删表或额外 future-migration 参数），旧 JWT 登录与 `/me` 200；升级前旧 JWT 因密钥轮换 401，新会话 Cookie 在旧后端 401。
  - 再升级：停止旧后端，启动前断言有效会话 0 → 新后端启动成功（V12 up-to-date）；被吊销会话 Cookie 401、旧 JWT `Authorization: Bearer` 401，重新获取 CSRF 后登录 200 且 `/api/auth/me` 200。
- **2026-12-26 会话认证后全量 E2E 结果**：将当前代码部署到 VM Docker Compose 干净栈（`down -v` 后重建镜像并 `up -d`，9 常驻健康、`seed`/`rag-index` 退出 0、Flyway V12），由本地 Windows Playwright/Chrome 经 SSH 隧道（18080/13000/19090/19093）执行全量 7 spec / 25 tests：**25 passed (3.3m)**，无 skipped、无未执行，包含监控 UI 4 条与真实 AI 诊断 1 条。会话 Cookie + Header-only CSRF + Actor 一致性在 Nginx 同源、真实 MySQL、Agent/LLM 与监控三件套完整栈下验证通过。本次同时发现并修复 `scripts/compose-up.sh` 未指定 `-p equipops-ai` 导致脚本与文档命令项目名不一致的问题（脚本现固定使用 `COMPOSE_PROJECT=equipops-ai`）。

## 11. 关联文档

- 方案与评审记录（历史归档）：`docs/archive/plans/session-auth-refactor-plan-2026-12-26.md`
- API 契约：`docs/api.md`、`openapi/equipops-v1.yaml`
- 权限与范围：`docs/permissions.md`
- 架构与数据模型：`docs/architecture.md`、`docs/design.md`、`docs/domain-model.md`
- 前端：`docs/frontend-design.md`、`docs/frontend-pages.md`
- WebSocket/工业遥测：`docs/industrial-iot.md`
- 测试与可观测性：`docs/testing.md`、`docs/observability.md`
- 部署运维：`docs/deployment.md`、`README.md`