# EquipOps Web 认证改造方案：JWT → 服务端会话 Cookie（实施修订稿 v3）

> **归档快照（2026-12-26）**：会话认证改造已按本方案完成并验收；本文仅保留方案与评审追溯，不作为当前实现依据。现行设计见 [session-auth-design.md](../../session-auth-design.md)。

- 日期：2026-12-26
- 原始状态：**仅方案，不实施**；v3 按第二轮评审销项（0 阻断 / 3 高 / 5 中 / 2 低）完成小范围修订，架构决策已冻结
- 范围：EquipOps 当前同源 Web/H5 应用；不包含原生 App/PDA、企业 SSO、离线同步
- 代码基线：`D:\AIProject\EquipOps`，提交 `73b0edc`；Spring Boot 4.2.1 / Spring Security 7.2.1；Flyway V0–V11（27 张表）
- 改造前基线：OpenAPI 43 operations / 20 JSON 请求体；37 权限码 / 40 受业务权限控制 operation；160 权限矩阵；21 幂等业务写；后端 77 测试类 716 用例；前端 Vitest 27、Playwright 7 spec / 25 用例

## 0. 结论摘要与已冻结决策

**保留服务端会话方案：MySQL `user_session` + 随机 opaque 会话 ID + HttpOnly Cookie + Spring Security CSRF + WebSocket Cookie/Origin 鉴权。**

v3 的关键修订：

1. **WS 注册状态机**：先注册为 `PENDING`（禁止发送任何帧）→ 复查会话/权限 → 注册表锁内转 `ACTIVE` 并发送首帧；吊销在锁内关闭 PENDING/ACTIVE 全部连接。
2. **跨标签页身份一致性**：21 个业务写接口新增 `X-EquipOps-Actor-Id` 请求头，后端与真实认证主体比较；只作一致性条件，不参与认证/授权；不一致返回 403 `details.reason=ACTOR_MISMATCH`，不新增错误码。
3. **CSRF Header-only**：不使用 `SpaCsrfTokenRequestHandler` 的请求参数回退；只接受 `X-XSRF-TOKEN` Header；登录成功在事务提交后显式轮换 CSRF，旧 Header 立即失效。
4. **401 匿名判断**：CSRF 拒绝处理器显式处理 `Authentication == null`/未认证/匿名，受保护请求优先 401；`RestAccessDeniedHandler` 只负责业务权限拒绝，不处理 CSRF；`RestErrorWriter` 支持受控 `details`。
5. **被动请求全链路**：大屏告警刷新、snapshot 触发历史加载、selectedEquipmentId 自动加载、WS 重连 `/me` 及后续分页全部标记 `X-EquipOps-Passive: 1`，不续期。
6. **回滚停机边界**：回滚前停止新登录/WS 握手并等待在途登录事务 → 全量吊销 → 关闭 WS → 保持生产 TLS 入口 → 恢复旧 JWT 应用 + 全新 JWT 密钥。
7. **迁移清单全量化**：补齐内部登录结果、配置绑定、认证单测、直连 Bearer 的集成测试、前端路由/布局/接口与 Playwright 调用方、现行文档。

三个原复审确认项已按 GPT 结论冻结：

- **直接改库边界**：不加 DB 触发器/版本列；以受控事务维护入口保证同事务吊销。绕过入口直改数据库不保证重新启用后旧会话永久失效；独立进程吊销的 WS 关闭最多 60 秒复核生效。
- **告警广播范围**：维持现有告警摘要全厂可见（四角色均有 `telemetry:read`，含 `work_order_id`/`order_no`）；本次不扩大广播字段，不把 WS 认证改造表述为工单范围隔离。在 `docs/permissions.md` 明确“告警摘要全厂可见，工单详情仍按范围授权”。
- **Cookie 名称**：生产 `__Host-equipops_session` + `__Host-XSRF-TOKEN` + Header `X-XSRF-TOKEN`；演示 `equipops_session` + `XSRF-TOKEN` + 同 Header；前端从部署配置读取名称，**不得用 Vite production 模式推断 HTTPS**（VM HTTP 演示也使用生产构建产物）。

安全收益表述保持收紧：HttpOnly Cookie 降低 XSS 直接复制凭证风险，但不阻止 XSS 以当前会话身份发请求。

## 1. 现状与问题

- HS256 JWT，30 分钟 TTL，claims 含 `role/username/workshop`；无 `jti`、无服务端吊销、无 refresh。
- 前端将 JWT 存 `sessionStorage['equipops.token']`，Axios 附加 `Authorization: Bearer`；`DashboardPage.vue` 等直接引用 `auth.token`。
- `AuthService.currentUser(Jwt)` 只查存在性取 `displayName`，权限继续信任 JWT claim；禁用/改角色/改车间最长 30 分钟不生效。
- WebSocket 使用 `/ws/telemetry?token=<JWT>`；`setAllowedOriginPatterns("*")`；长连接不随 token 过期/吊销关闭；前端无限退避重连。
- 当前关闭 CSRF；机器告警接口通过 `X-Alarm-Key` 独立认证；前端/API 都在同源 Nginx 下。
- 应用未启用 `@EnableScheduling`；`RestErrorWriter` 当前 `details` 固定为空；`RestAccessDeniedHandler` 对所有拒绝记录 `PERMISSION_DENIED`。

## 2. 目标与非目标

### 2.1 目标

1. 浏览器只通过 HttpOnly Cookie 持有随机会话 ID，JS/localStorage/sessionStorage 不保存认证凭证。
2. 每次请求从 `user_session JOIN user` 读取当前会话和用户当前 `role/workshop/enabled`。
3. 主动登出、服务端吊销、过期清理、WebSocket 关闭闭环。
4. Cookie 模式具备 Spring Security SPA CSRF Header-only 防护；机器接口/监控接口不被拦截；WS Origin/会话/权限闭环。
5. 业务 API 路径、JSON 请求体、幂等语义、权限码、范围策略、错误信封、`authz_denied` 日志字段不变。
6. 契约冻结：**44 operations / 20 JSON 请求体 / 37 权限码 / 40 业务权限 operation / 160 权限矩阵 / 21 幂等业务写 / 2 机器接口 / 23 CSRF 写接口 / 5 无请求体写接口 / 27 错误码**；另新增 21 个业务写接口的 `X-EquipOps-Actor-Id` Header，不改变 operation 与 body 数量。

### 2.2 非目标

- 不接 SSO/LDAP/OIDC/Keycloak/Spring Authorization Server；不做原生 App/PDA；不做 Redis/多实例会话。
- 不重写业务 RBAC、`WorkOrderAccessPolicy`、`WorkOrderScopeSql`、AI 权限策略。
- 不改变告警摘要全厂可见边界；不加入维修记录原文、报修描述、人员信息、AI 诊断内容等新字段。
- 不做并发登录数量限制、设备指纹、IP 绑定、MFA；列入后续迭代。

## 3. 冻结原则与关键前提

1. **同源单体**：Nginx 同时提供 SPA、`/api`、`/ws`；不引入 CORS。
2. **唯一会话来源**：Servlet 层保持 `STATELESS`、禁用 request cache，不创建/接受 `HttpSession`；验收断言无 `JSESSIONID`。
3. **Spring Security 负责**：CSRF、SecurityContext、授权入口、方法安全、`@PreAuthorize`、权限拒绝处理；自研只做会话解析/存储/吊销与少量业务一致性拦截。
4. **无效会话不提前终止**：`SessionAuthenticationFilter` 只解析/保留匿名，不写响应、不清 Cookie。
5. **HTTPS 是生产上线前置条件**：生产默认 Secure + `__Host-`；无 HTTPS 仅限显式非生产 profile；同一主机不得混跑生产/演示 Cookie。
6. **变更路径承诺**：账号安全属性变更经受控事务维护入口/维护脚本与吊销同事务；独立 seed 进程或维护 SQL 只能同事务吊销数据库会话，其 WS 关闭由 60 秒复核兜底；应用内事务通过 `afterCommit` 即时通知 Hub。
7. **时间与续期**：空闲 30 分钟、绝对 12 小时；滑动续期 60 秒节流；自动刷新/WS/重连/自动历史加载不续期；一次浏览器一个会话 Cookie，允许同用户多设备登录。

## 4. 选型合理性与自研范围

| 方案 | 即时权限变更 | 单会话吊销 | 浏览器凭证保护 | 当前适配度 |
|---|---|---|---|---|
| 现有 JWT | 弱 | 不支持 | 弱 | 低 |
| JWT + Refresh + token_version | 需每请求查状态 | 需额外机制 | 取决于存储 | 一般 |
| JWT 放 HttpOnly Cookie | 仍需实时复核 | 需额外机制 | 较好 | 一般 |
| Spring Session JDBC | 需刷新当前权限 | 支持 | 好 | 高（但难以直接满足哈希/双重过期/节流） |
| **自定义 MySQL 会话** | 支持 | 支持 | 好 | **高（推荐）** |
| 单实例内存 HttpSession | 需刷新权限 | 重启全失效 | 好 | 有条件，不选 |
| OIDC/Keycloak | 仍需业务权限复核 | 需集成 | 好 | 当前偏重 |

**结论**：继续 MySQL 服务端会话；自研范围限定为会话生成、存储、验证、过期/吊销。CSRF、SecurityContext、授权与错误入口继续依托 Spring Security。Spring Session JDBC 作为不推荐备选，其同样支持按主体查询与清理，只是额外定制哈希/双重过期/节流。

**简化点**：
- 前端优先使用 Axios 自带同源 XSRF 支持（当前 1.22.0），配置 `xsrfCookieName='__Host-XSRF-TOKEN'`（演示 `XSRF-TOKEN`）/`xsrfHeaderName='X-XSRF-TOKEN'`；仅在多标签页身份与被动标记等业务逻辑上做薄封装。
- 保持 `/api/auth/me` 作为 CSRF 初始化入口，不新增 `/api/auth/csrf`。

## 5. 认证过滤链、状态码矩阵与 CSRF

### 5.1 过滤器/职责顺序

`SessionAuthenticationFilter`（OncePerRequestFilter，放在 `SecurityContextHolderFilter` 之后、`CsrfFilter` 之前，只注册一次）：

1. 精确跳过：两个机器接口 `POST /api/integrations/alarms`、`POST /api/integrations/alarms/recovery`；`GET /actuator/health`、`GET /actuator/prometheus`。其余请求读取会话 Cookie。
2. 无 Cookie/格式错误 → 匿名；有 Cookie → 哈希查 `user_session JOIN user`，校验未吊销、未过期、`user.enabled=1`。
3. 有效 → 构造 `SessionUserPrincipal(userId, username, displayName, role, workshop)`，authorities = `ROLE_*` + `RolePermissions.permissions(role)`，写入当前请求 SecurityContext。
4. 无效/过期/吊销/禁用 → **只保留匿名，不直接 401，不清 Cookie**。
5. 数据库异常 → 不降级为匿名/成功；通过过滤器层统一错误写出器（复用/扩展 `RestErrorWriter`）输出既有 500 错误信封，不依赖 MVC `@ControllerAdvice`。
6. 保留 `STATELESS`、禁用 request cache；任何响应不出现 `JSESSIONID`。

**CSRF 实现要求**：
- 使用 `CookieCsrfTokenRepository` + 自定义 `CsrfTokenRequestHandler`：**只从 `X-XSRF-TOKEN` Header 解析原始 Token**，Header 缺失直接返回无 Token，不回退请求参数；保留 deferred token 的生成/保存能力用于主动加载。
- 不直接使用 `SpaCsrfTokenRequestHandler` 的默认参数回退；不复刻框架校验逻辑，只覆盖 token 解析入口。
- 主动加载 CSRF Cookie 仅用于会进入认证/登录流程的响应；机器接口、actuator、WS 握手跳过 CSRF Cookie 生成，不产生无意义 `Set-Cookie`。
- 首访 401 带 Cookie、Cookie 原始 token 放 Header 可通过、缺/错 Header 在进入业务前 403；测试验证参数 token 不能通过。

### 5.2 认证/CSRF 状态矩阵（冻结）

| 请求场景 | 预期结果 |
|---|---|
| `GET /api/auth/me` 无会话 | 401；响应确保下发/保留 CSRF Cookie |
| `GET /api/auth/me` 过期会话 | 401；CSRF 初始化仍可用；不要求清会话 Cookie |
| `POST /api/auth/login` 带过期 Cookie + 有效 Header CSRF | 正常校验用户名密码；成功则创建新会话、覆盖旧 Cookie、提交后轮换 CSRF |
| `POST /api/auth/login` 缺/错 CSRF | 403 `FORBIDDEN`，`details.reason=CSRF_INVALID` |
| `POST /api/auth/logout` 有效 CSRF + 有效/无/过期会话 | 204；有效会话则吊销；清会话 Cookie 与 CSRF Cookie |
| `POST /api/auth/logout` 缺/错 CSRF | 403 `CSRF_INVALID`；不吊销任何会话 |
| 受保护接口无/过期/吊销/禁用会话 | 401，使用既有 401 错误码与信封 |
| 受保护写请求同时无会话 + 缺 CSRF | **401**（匿名优先于 CSRF） |
| 有效会话业务写缺/错 CSRF | 403 `FORBIDDEN` + `details.reason=CSRF_INVALID` |
| 业务写 `X-EquipOps-Actor-Id` 缺失/非法 | 400，既有请求校验错误码；不进入 controller/幂等 claim |
| 业务写 `X-EquipOps-Actor-Id` 与当前认证主体不一致 | 403 `FORBIDDEN` + `details.reason=ACTOR_MISMATCH`；不执行业务 |
| 有效会话 + 有效 CSRF + 缺权限 | 403 + 既有 `authz_denied` 日志 |
| 有效会话 + 越界资源 | 404 既有信封，内部 `OUT_OF_SCOPE` |
| 机器接口两路径 | 不解析用户会话、不校验/生成 CSRF；仅 `X-Alarm-Key` + 限流/审计 |
| 健康检查/Prometheus | `permitAll`，不查会话、不生成 CSRF Cookie、不创建 Servlet Session |

实现要点：
- CSRF 拒绝处理器显式判断：`authentication == null || !authentication.isAuthenticated() || trustResolver.isAnonymous(authentication)`；受保护非公开路径 → 委托 `RestAuthenticationEntryPoint` 401；login/logout → 403；已认证 → 403 `FORBIDDEN` + `details.reason=CSRF_INVALID`。不能只调用 `isAnonymous(null)`。
- CSRF 异常由独立拒绝处理器处理，绝不进入 `RestAccessDeniedHandler` 的 `PERMISSION_DENIED` 分支，不写 `authz_denied`；可写独立 `csrf_rejected` 安全日志（不含 Cookie/token）。
- `RestAccessDeniedHandler` 只处理业务权限拒绝；扩展 `RestErrorWriter` 支持受控 `details` 字段，默认仍为空对象。
- 普通 401 不 `Set-Cookie` 清会话 Cookie；仅主动 logout 和登录覆盖写 Cookie。
- 不新增错误码；`CSRF_INVALID`、`ACTOR_MISMATCH` 放在既有 `details.reason`。

### 5.3 机器接口与监控接口精确豁免

- 仅 `POST /api/integrations/alarms` 与 `POST /api/integrations/alarms/recovery`：跳过会话过滤与 CSRF；继续 `permitAll`，由 `X-Alarm-Key` 认证、限流、审计；不得扩大到 `simulated-alarms`。
- `GET /actuator/health`、`GET /actuator/prometheus`：会话过滤与 CSRF 生成均跳过，Compose 健康检查不受 Cookie 影响。
- 集成测试断言：机器/监控请求不查询会话、不产生 CSRF Cookie、不创建 Servlet Session。

### 5.4 CSRF 生命周期

1. **首访**：SPA 启动调用 `GET /api/auth/me`；未登录 401 + CSRF Cookie；前端等待初始化完成后允许登录。
2. **登录**：`POST /api/auth/login` 必须带 `X-XSRF-TOKEN`；登录事务成功提交后，显式删除旧 CSRF 并生成/保存新 Token 到 Cookie，返回响应；旧 Header 立即不再匹配新 Cookie。登录失败不改变 CSRF Cookie，不提前写 Cookie。
3. **业务写**：21 个业务写 + login + logout 共 23 个写接口强制 `X-XSRF-TOKEN` Header；不接受参数替代；读请求不要求。
4. **登出**：校验 CSRF 后吊销当前会话；响应清会话 Cookie 与 CSRF Cookie；下次登录前重新调用 `/me` 获取新 CSRF。
5. **CSRF 失效**：前端收到 403 `CSRF_INVALID` 时重新初始化 `/me` 并提示用户重试；不自动重放业务写。
6. **`/me` 语义**：已有有效 CSRF Cookie 时 `/me` 通常返回原 Token；只有 Cookie 缺失/被删除时才生成新 Token。因此登录后轮换由登录响应显式完成，不能只依赖再调一次 `/me`。

## 6. Cookie、HTTPS 与配置

| 项 | 生产 | 本地/VM 演示（显式非生产 profile） |
|---|---|---|
| 会话 Cookie 名称 | `__Host-equipops_session` | `equipops_session` |
| CSRF Cookie 名称 | `__Host-XSRF-TOKEN` | `XSRF-TOKEN` |
| 会话 Cookie 属性 | `HttpOnly; Secure; SameSite=Lax; Path=/`，无 Domain，不设 Max-Age | `HttpOnly; SameSite=Lax; Path=/`，`Secure=false` 仅 demo profile |
| CSRF Cookie 属性 | JS 可读；`Secure; SameSite=Lax; Path=/`，无 Domain | JS 可读；`SameSite=Lax; Path=/`，`Secure=false` |
| CSRF Header | `X-XSRF-TOKEN` | `X-XSRF-TOKEN` |
| 身份一致性 Header | `X-EquipOps-Actor-Id` | 同左 |

- 浏览器可能恢复上次会话，服务端过期时间始终是安全边界。
- 启动校验：生产 profile 若 `secure=false`、Cookie 名 `__Host-` 但未 Secure、Path/Domain 不符 → 启动失败；只有 `demo/dev` profile 可显式关闭 Secure。
- 同一主机不要混跑生产/演示；Cookie 不按端口隔离。
- 前端从显式部署配置（构建/运行时配置）读取 Cookie 名称与安全模式，**不得用 `import.meta.env.PROD` 推断 HTTPS**：VM HTTP 演示同样使用生产构建。
- TLS 终止在 Nginx；验证代理保留 `Set-Cookie`、`Cookie`、`Origin`、`X-XSRF-TOKEN`、`X-EquipOps-Actor-Id`、`Upgrade/Connection`；WS 保留外部 host/port。
- 生产 CSP `connect-src` 收紧到实际 `wss://<host>`。

## 7. 会话数据模型与生命周期

### 7.1 V12 `user_session`（Flyway）

```sql
create table user_session (
    id bigint not null auto_increment,
    session_hash char(64) character set ascii collate ascii_bin not null,
    user_id bigint not null,
    created_at datetime(3) not null,
    last_seen_at datetime(3) not null,
    idle_expires_at datetime(3) not null,
    expires_at datetime(3) not null,
    revoked_at datetime(3) null,
    revoke_reason varchar(32) null,
    primary key (id),
    unique key uk_user_session_hash (session_hash),
    key idx_user_session_user (user_id),
    key idx_user_session_expiry (expires_at),
    key idx_user_session_revoked (revoked_at),
    constraint fk_user_session_user foreign key (user_id)
        references `user` (id) on delete cascade on update restrict,
    constraint chk_user_session_times check (
        last_seen_at >= created_at
        and idle_expires_at >= last_seen_at
        and idle_expires_at <= expires_at
        and expires_at > created_at
    )
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;
```

- session id：`SecureRandom` 32 字节 → base64url 无 padding（43 字符）；只存 Cookie，不落库、不进日志。
- `session_hash = SHA-256(raw)` 64 位小写十六进制（`char(64) ascii_bin` 唯一索引）；不用 BCrypt。
- 不存角色/车间，每次 JOIN `user` 取当前值。
- 表 27 → 28；`CoreDatabaseIntegrationTest` 增加 V12 与约束验证。

### 7.2 原子续期与被动请求

- 条件 SQL：
  - `set last_seen_at=now, idle_expires_at=least(now+30m, expires_at)`
  - `where session_hash=? and revoked_at is null and expires_at>now and idle_expires_at>now and last_seen_at <= now-60s`
- 更新 0 行不判定当前请求失效（可能并发已续期）；本次有效性以初始 SELECT 为准，下一请求再核对；最多存在单请求级并发窗口。
- 明确最多约 60 秒空闲误差并写入验收。
- **被动请求全链路不续期**：统一请求封装支持 `passive: true`，发送 `X-EquipOps-Passive: 1`，服务端跳过 touch。覆盖：
  - 大屏告警触发的 `scheduleSummaryRefresh()` 及其设备列表、工单列表、主管来源事件请求；
  - WS 收到 snapshot 后的 `applyLatestSnapshot → loadHistory`；
  - `selectedEquipmentId` 自动变化触发的 history 加载；
  - WS 异常重连及握手失败后的 `/api/auth/me` 复核；
  - 上述链路的后续分页/补充请求。
- 验收：持续告警、自动重连、自动加载历史数据且无人操作时，会话仍按空闲 30 分钟失效并关闭 WS。

### 7.3 清理任务

- 显式启用 `@EnableScheduling`（专用配置类）；清理任务分批删除 `expires_at < now-7d` 或 `revoked_at < now-7d`，避免长事务。
- 测试覆盖：任务实际执行、重复执行安全、批次上限、失败不影响主流程。

### 7.4 吊销与账号变更语义（冻结）

| 变更 | 行为 |
|---|---|
| 主动登出 | 吊销当前会话；关闭该会话 WS；清 Cookie |
| 禁用账号 | 同事务吊销全部会话；下一请求 401；重新启用后必须重新登录 |
| 重新启用账号 | 不恢复旧会话 |
| 密码重置 | 同事务吊销全部会话 |
| 新增任何权限或扩大敏感数据范围 | 强制重新登录：同事务吊销全部会话 |
| 权限集合互有增减的角色转换 | 按提权处理：同事务吊销全部会话 |
| 纯降权或同级车间调整 | 下一请求按当前数据库权限/车间生效；不强制登出；前端经 `/me` 同步 |
| 连续登录失败锁定 | 只阻止登录，不吊销/踢出已有正常会话 |

- 四个角色权限集合不是简单高低等级，必须按权限集合差异与数据范围变化判断，不能仅按角色名字比较。
- 当前无用户管理写接口：提供受控事务维护服务/维护 SQL，将更新 `user` 与 `revokeAllForUser` 放在同一事务；`DatabaseSeeder` 仅在检测到实际安全属性变化时执行对应吊销，重复 seed 不踢用户。
- **WS 通知边界**：应用内事务通过 `afterCommit` 即时关闭连接；独立 seed 容器/维护 SQL 进程只能写数据库吊销，其 WS 关闭由 60 秒复核兜底。

### 7.5 权限即时生效与幂等回放

- 每次请求从 `user` 现算权限与 `WorkOrderScope`，覆盖全部 Controller。
- 调岗验收按 `WorkOrderAccessPolicy` 区分：仅依赖原车间授权的数据 404；本人报修按现有规则仍可见；新车间按新身份授权。
- 幂等回放：`IdempotentCommandExecutor` 的 `REPLAY` 在返回已保存结果前增加当前权限/范围校验钩子（参考 `AgentAdviceService` 先例），避免调岗/降权后旧幂等键回放无权内容；不改变幂等键作用域。

## 8. 登录、登出与身份一致性

### 8.1 登录

- 保持严格 JSON、限流、5 次失败锁定 15 分钟、BCrypt、`enabled` 检查。
- 事务内：生成 session → 插入 `user_session` → 更新 `user.last_login_at` → 若请求带可解析旧会话则吊销旧会话 → 提交事务。
- **事务提交后**才写 `Set-Cookie` 新会话 + 轮换 CSRF Cookie；返回 `{ "user": UserProfile }`，不返回 token 字段；`Cache-Control: no-store`。避免失败/回滚响应提前下发 Cookie。

### 8.2 登出 `POST /api/auth/logout`

- `permitAll` + 强制 CSRF；无请求体（`ApiMediaTypeFilter` 无请求体写接口 4→5；非空体在吊销前返回 400）。
- 有有效会话则吊销当前会话、通过 `afterCommit` 关闭 WS；无/过期会话也 204；清会话 Cookie 与 CSRF Cookie。
- 不新增 `auth:logout` 权限码；权限码保持 37、业务权限 operation 保持 40。

### 8.3 业务写身份一致性 Header

- 21 个业务写接口必须携带 `X-EquipOps-Actor-Id:<页面预期用户ID>`；该 Header **不参与认证/授权**，只作执行一致性条件。
- 统一拦截器在 controller 和幂等 claim/replay 之前校验：缺失/非正整数 → 400 既有校验错误；与当前 `SessionUserPrincipal.userId` 不等 → 403 `FORBIDDEN` + `details.reason=ACTOR_MISMATCH`；不执行业务、不占用幂等键。
- 前端敏感页面/表单向请求封装传入页面初始化时捕获的 `expectedActorId`；其他业务写默认传当前 store user.id。若其他标签页切号导致 Cookie 已是 B 而本页仍持 A，请求携带 A 被后端拒绝。
- 多标签页补充：`authEpoch` 在登录/登出/切号/本地失效时递增；登录/登出串行化避免并发；`visibilitychange`/窗口重新获得焦点时调用 `/me` 复核身份并更新状态；BroadcastChannel 消息延迟仅影响本地 UI，不再能造成跨账号误提交。

## 9. WebSocket 认证、注册状态机与关闭码

### 9.1 握手阶段（HTTP 状态）

| 场景 | 响应 |
|---|---|
| 握手无有效会话 Cookie / 过期 / 吊销 / 禁用 | HTTP 401 |
| 握手 Origin 非法/缺失/`null`/多值/不匹配 | HTTP 403 |
| 握手账号缺少 `telemetry:read` | HTTP 403 |
| 握手携带遗留 `?token=`（即使 Cookie 有效） | HTTP 400 或 403（统一选 400，拒绝升级） |
| 有效 Cookie + 精确 Origin + 权限 | 101 升级成功 |

- Origin 精确匹配配置的 `scheme://host[:port]`，生产禁止通配符，不从未经验证的 Host/Forwarded 动态生成白名单。
- 握手不再 CSRF Cookie 生成；`/ws/**` 要求已认证（不再 permitAll）。

### 9.2 注册状态机（消除 H-01 竞态）

1. `afterConnectionEstablished`：创建连接并以 `PENDING` 状态加入注册表（按 session hash 索引），**PENDING 状态禁止发送任何帧**，也不加入广播集合。
2. 注册后重新校验会话有效性与 `telemetry:read`。
3. 在注册表锁内检查连接未被吊销/关闭，将状态转 `ACTIVE`；仍在锁内/激活后发送首次快照。PENDING 期间收到吊销通知 → 标记 CLOSED 并关闭，后续复查直接返回。
4. 吊销事务提交后 `afterCommit` 调用 Hub：在注册表锁内把该 session hash 的 PENDING 与 ACTIVE 连接全部标 CLOSED/移除，并关闭连接。
5. 广播/发送路径只向 ACTIVE 集合且在锁内状态检查后发送；并发测试用可控 latch 覆盖“吊销发生在注册前、复查前后、首次快照前”，断言失效连接不会收到任何帧。

### 9.3 已建立连接与复核

- 每 60 秒按 session hash 去重复核（无连接不查询）：会话过期/吊销/禁用/权限丢失则关闭；数据库不可用关闭为 `1011`，不继续广播。
- 已建立连接关闭码：`4401` 会话失效/吊销/禁用；`4403` 权限失效（如不再有 `telemetry:read`）；`1011` 后端数据库等异常。
- 承诺：应用内主动吊销即时关闭；独立 seed/直接改库最多一个 60 秒复核周期生效。
- 前端重连：异常断开（握手失败浏览器多为 1006）先带 `X-EquipOps-Passive: 1` 调 `/me` 复核；401 不再重连并跳登录；可重试错误有限次数退避；收到 4401/4403 不重试。
- 告警广播：维持全厂可见现有字段（`work_order_id`/`order_no` 等）；不扩大字段；在 `docs/permissions.md` 补边界说明：告警摘要全厂可见，工单详情独立范围授权。

## 10. 前端认证生命周期与迁移

- `utils/session.ts`：移除 token 的 sessionStorage 读写；启动一次性清理旧 `equipops.token`，保留扫码业务 QR Token（不整体清 sessionStorage）。
- `stores/auth.ts`：
  - 删除 `token`；状态 `user`、`initialized`、递增 `authEpoch`。
  - `ensureInitialized()` 始终调用 `GET /api/auth/me`（并发去重）；成功写 user，401 保持未登录；失败也标记 initialized。
  - 拆分 `invalidateLocal()` 与 `logoutServer()`：401 回调只本地失效，不递归登出；主动登出等待 `POST /api/auth/logout`（带 CSRF），失败提示“服务端会话可能仍有效”，再清本地并跳转；登录/登出请求串行化，避免并发。
  - 所有异步响应写入前比对 `authEpoch`，忽略旧身份迟到响应；登录、登出、切号、本地失效均递增 epoch。
- 多标签页与身份一致性：
  - `BroadcastChannel('equipops.auth')` 广播登录/登出/身份变化；其他标签页清 user、关闭 WS、丢弃缓存/表单并重新引导登录。
  - 业务写请求带 `X-EquipOps-Actor-Id`（页面捕获的 expectedActorId）；服务端拒绝不一致，BroadcastChannel 延迟也不再能跨账号误提交。
  - 窗口 `visibilitychange`/focus 重新激活时调用 `/me` 复核；`scan` 等原有 QR Token 保留。
- `api/client.ts`：删除 Authorization；使用 Axios 内置 XSRF（Cookie/Header 名来自部署配置）；业务写统一注入 `X-EquipOps-Actor-Id`；401 排除 login/me；403 `CSRF_INVALID` 重新初始化并提示重试，不自动重放；支持 `passive: true` 注入 `X-EquipOps-Passive: 1`。
- `DashboardPage.vue`：移除 `auth.token` 直接使用和 watch；`telemetrySocket.connect()` 不传 token；告警 `scheduleSummaryRefresh()` 全链路 passive；snapshot 触发 history、selectedEquipmentId 自动 history、分页、重连 `/me` 均 passive；身份变化/登出关闭 WS。
- `telemetrySocket.ts`：同源 WS URL 无 query 凭证；有限重连 + `/me` 复核（passive）；`telemetry-socket.spec.ts` 改断言无 token。
- 类型与配置：`npm run gen:api`；Cookie 名/安全模式显式部署配置，不用 Vite production 模式推断。
- Playwright/E2E（`e2e/helpers.ts` 及调用方）：每角色独立 `APIRequestContext`/Cookie 存储，缓存按用户名保存 Cookie+CSRF；角色复用避免触发每分钟 10 次登录限流；更新 `scan-and-equipment.spec.ts`、`desktop-operations.spec.ts` 等直接使用 `supervisorApi.token` 的调用方；页面用独立浏览器上下文/UI 登录；覆盖刷新保持、多标签页切号（含被动重连/延迟 BroadcastChannel）、登出、CSRF、WS 无 token。

## 11. 后端改动清单

### 11.1 退役/依赖

- 删除/退役：`JwtClaims`、`JwtKeyRing`、`JwtTokenService`、`RotatingJwtDecoder`、OAuth2 Resource Server 配置与依赖、`LoginResponse` token 字段、`TelemetryHandshakeInterceptor` 的 JWT/query token 逻辑。
- `identity/LoginOutcome.java`、`identity/LoginSuccess.java` 去掉 `JwtTokenService.IssuedToken` 依赖，改为返回用户/会话创建所需内部结果。
- 移除 OAuth2 Starter 时显式保留 `spring-boot-starter-security`；全仓扫描无 `JwtDecoder`/Nimbus 生产引用。
- `EquipOpsProperties.java`、`application.yml`：移除 JWT 绑定，增加 Cookie 名/Secure/SameSite、会话空闲/绝对时长、被动 Header 开关、WS Origin 白名单、环境 profile 校验配置。
- `JwtSecurityConfig` 改为 Cookie 安全链：保留 `STATELESS`、禁用表单/HTTP Basic/默认 logout/请求缓存；明确 `permitAll` 与 `authenticated()`；机器/监控接口跳过。

### 11.2 新增

- Flyway V12 `user_session`（28 表）。
- `SessionRepository`：create/findValid/touchConditional/revoke/revokeAllForUser/deleteExpiredBatch。
- `SessionIdGenerator` / `SessionHash` / `Clock`。
- `SessionUserPrincipal`。
- `SessionAuthenticationFilter` + 过滤器级错误写出（扩展 `RestErrorWriter` 支持受控 details）。
- CSRF：`CookieCsrfTokenRepository` + Header-only `CsrfTokenRequestHandler` + 主动加载 + 独立 `CsrfAccessDeniedHandler`（null/匿名判断、401/403 矩阵、不写 `authz_denied`）。
- `ActorConsistencyInterceptor`：21 个业务写校验 `X-EquipOps-Actor-Id`，先于 controller/幂等。
- `SessionCleanupJob`（`@EnableScheduling`）。
- `AuthController.logout`。
- WebSocket：Cookie/Origin/权限握手拦截器、PENDING→ACTIVE 注册状态机、`afterCommit` 关闭、60 秒去重复核任务、关闭码 4401/4403/1011。

### 11.3 修改

- `AuthService`、`LoginTransactionService`：登录事务提交后写 Cookie/轮换 CSRF；`currentUser` 从 principal 取；约 20 个 Controller 的 `@AuthenticationPrincipal Jwt` 替换为 `SessionUserPrincipal`。
- `RequiredPermissionInterceptor` / `AuthzDenialLogger`：适配 principal；logout 豁免单一权限；日志字段/脱敏不变。
- `RestAccessDeniedHandler`：只处理业务权限拒绝；不记录 `CSRF_INVALID`；`RestErrorWriter` details 扩展。
- `ApiMediaTypeFilter`：无请求体写接口 4→5（logout；非空体 400 且不吊销）。
- `DatabaseSeeder`/受控维护入口：按 §7.4 权限集合差异与实际安全属性变化决定是否吊销；重复 seed 不吊销；同事务写 `user` + `user_session`。
- `IdempotentCommandExecutor`：REPLAY 前当前权限/范围检查钩子。
- WebSocket：`TelemetryWebSocketConfig`/`TelemetryHandshakeInterceptor`/`TelemetryWebSocketHub` 接入新握手、状态机、复核与关闭。
- Nginx：TLS/HTTPS、WS 外部 host/port/Origin/Upgrade 转发、CSP `connect-src` 收紧、401 `Set-Cookie` 不缓存/不覆盖。

## 12. OpenAPI、契约、测试与文档迁移清单

### 12.1 契约数量复核（保持冻结）

| 项 | 现状 | 改后 | 交叉验证 |
|---|---:|---:|---|
| OpenAPI operations | 43 | **44** | 19 读 + 25 写 |
| JSON 请求体接口 | 20 | **20** | 25 写 = 20 JSON + 5 空体 |
| 权限码 | 37 | **37** | — |
| 受业务权限控制 operation | 40 | **40** | 40×4=160 矩阵（81 允许/79 拒绝） |
| 权限矩阵 | 160 | **160** | — |
| 幂等业务写接口 | 21 | **21** | — |
| 机器认证接口 | 2 | **2** | — |
| 强制 CSRF 写接口 | 0 | **23** | 25 写 − 2 机器写 |
| 无请求体写接口 | 4 | **5** | +logout |
| 身份一致性 Header 业务写 | 0 | **21** | 仅 21 个业务写 |
| 错误码 | 27 | **27** | 新增 `details.reason` 不改错误码 |

OpenAPI 具体变更：
- `bearerAuth` → `cookieAuth`（`apiKey in cookie`，生产名 `__Host-equipops_session`；demo 名在说明中写明）；机器接口保留 `alarmKey`。
- `POST /api/auth/login`：`security: []`，增加 403 响应（CSRF），必填 `X-XSRF-TOKEN` Header。
- `POST /api/auth/logout`：`security: []`，响应 204、400、403，以及仓库要求的公共错误 405/406/415/500；必填 `X-XSRF-TOKEN` Header。
- 21 个业务写接口：必填 `X-XSRF-TOKEN` 与 `X-EquipOps-Actor-Id` Header；响应 schema 去掉 token 字段；说明 `details.reason=CSRF_INVALID`/`ACTOR_MISMATCH`，不新增错误码。
- Cookie 名称生产/演示差异写入 description。

### 12.2 必须同步的代码/测试/文档

**契约与后端测试**
- `tooling/contract-check/check.mjs`：43→44、cookieAuth、公开/机器接口、logout 豁免、23 CSRF 写、21 Actor Header、权限/幂等豁免。
- `OpenApiContractConsistencyTest`：43→44、20/27 保持、公共错误响应、login 403、logout 契约。
- `PermissionRegistryContractTest`：43→44，保留 40×4=160。
- `AuthorizationMatrixFixture`：logout 认证生命周期豁免。
- `ApiMediaTypeFilter` 相关测试：4→5 空体写接口；非空体 400 在吊销前。
- `HttpTestSupport`、`InMemoryHttpTestSupport`、`MySqlTestSupport`：会话/用户/CSRF/Actor 夹具与每用例会话清理。
- `JwtSecurityTest`、`AuthServiceTest`、`ApplicationContextSmokeTest`：移除 JWT/Nimbus/密钥断言，改新认证配置与启动校验覆盖。
- `AuthHttpIntegrationTest`：反转禁用/调岗旧 JWT 断言；更新“登录无 Set-Cookie”已过时断言；新增 Cookie/CSRF/Actor 验证。
- `AuthMySqlIntegrationTest`：移除读取 `access_token`，改 Cookie 会话断言。
- `CoreDatabaseIntegrationTest`：27→28、V12 约束。
- `PermissionGateHttpIntegrationTest`：401/403 矩阵；已认证写必须带有效 CSRF/Actor，避免假阳性。
- 直接构造 Bearer 的集成测试：`ApiMediaPathIntegrationTest`、`ApiMediaContextPathIntegrationTest`、`NoBodyEndpointsHttpIntegrationTest`、`ManualReportHttpIntegrationTest`、`AlarmIntakeHttpIntegrationTest`、`WorkOrderProgressHttpIntegrationTest`。
- `TelemetryHttpIntegrationTest`：WS 客户端改 Cookie/Origin，覆盖 `?token=` 拒绝、握手 HTTP 401/403、关闭码 4401/4403。

**前端/E2E**
- `frontend/src/utils/session.ts`、`stores/auth.ts`、`api/client.ts`、`api/endpoints.ts`、`router/index.ts`、`main.ts`、两个 Layout、`api/realtime/telemetrySocket.ts`、`api/schema.d.ts`/types、`DashboardPage.vue`、`telemetry-socket.spec.ts`。
- `frontend/e2e/helpers.ts`、`scan-and-equipment.spec.ts`、`desktop-operations.spec.ts` 等直接使用 `supervisorApi.token` 的调用方。

**文档/部署**
- `README.md`、`docs/permissions.md`（补告警摘要全厂可见 + 工单详情独立授权）、`docs/api.md`、`docs/architecture.md`、`docs/design.md`、`docs/testing.md`、`docs/observability.md`、`docs/deployment.md`、`docs/frontend-design.md`、`docs/frontend-pages.md`、`docs/industrial-iot.md`、`docs/domain-model.md`、`docs/INDEX.md`。
- `.env.example`、`compose.yaml`、`scripts/compose-up.sh`、Nginx/TLS 配置。
- 实施完成后全仓扫描生产认证路径与测试中的遗留 JWT/Bearer 使用；**保留**用于历史数据脱敏、日志安全测试的 JWT/Bearer 样例，避免机械删除有效安全测试。

## 13. 测试与验收

### 13.1 后端

- 会话：生成/格式/哈希、原始值不落库不入日志、空闲/绝对过期、并发条件续期、被动请求不续期、清理批次/重复执行/失败隔离。
- 状态矩阵：§5.2 每行；`Authentication == null` 时受保护写缺 CSRF 仍 401；`CSRF_INVALID` 403；CSRF 参数不可替代 Header；登录前后 Token 不同/旧 Header 失效；无 `JSESSIONID`；过滤器 DB 异常 500 信封；`RestErrorWriter` details。
- 机器/监控：两告警路径、health、prometheus 不查会话、不生成 CSRF Cookie、不创建 Servlet Session；带无效 Cookie 不影响；`simulated-alarms` 仍要求用户权限+CSRF+Actor。
- Actor 一致性：21 业务写缺/非法 Actor 400，不占幂等键；不匹配 403 `ACTOR_MISMATCH`，不执行业务；匹配正常。
- 权限/吊销：禁用、启用、密码重置、新增权限/扩大范围、混合角色转换、纯降权、同级车间调整；登录失败锁定不踢会话；调岗后原车间 404/本人报修可见/新车间授权；幂等 REPLAY 当前权限检查；重复 seed 不吊销，安全属性变化同事务吊销；独立 seed 吊销后 WS 60 秒内关闭。
- WebSocket：握手 HTTP 401/403/400 与成功 101；Origin 必填/精确/拒绝 null/多值；`telemetry:read`；PENDING→ACTIVE 并发测试（吊销发生在注册前、复查前后、首帧前，断言无首帧）；`afterCommit` 即时关闭；60 秒去重复核；DB 异常 1011；已连接 4401/4403。
- 全量：现有 716 用例适配后业务覆盖全部保留并新增认证安全用例；VM 真实 MySQL 全量；不只比较用例总数。

### 13.2 前端/E2E/部署

- Vitest：无 Authorization、Header-only CSRF/内置 XSRF 配置、`authEpoch`、401 不递归 logout、主动登出等待/失败提示、旧 token 清理保留 QR Token、Actor Header、passive 标记、WS 无 token/有限重连。
- Playwright：独立角色 Cookie 存储；未登录/过期/登出后登录；刷新保持；多标签页切号 + 延迟 BroadcastChannel 下使用旧身份提交被后端 403 拒绝；真实代理下 401 带 CSRF、写 200、缺 CSRF 403；无用户操作时持续告警/自动重连/自动历史加载仍按 30 分钟空闲过期；`npm run gen:api` 同步。
- 部署/安全：真实 HTTPS/WSS 验证 `__Host-` + Secure + SameSite + HttpOnly；演示 HTTP profile 独立主机；Nginx/Compose（含 18080 端口）链路；CSP 收紧；无 `JSESSIONID`；回滚演练保持 HTTPS 连续且旧 JWT 被拒绝。

### 13.3 校验命令

`mvn test`（本机）→ Linux VM 真实 MySQL 全量 → Python 61 → 前端 Vitest/build → VM 栈 Playwright → `context-check`、`contract-check`、链接检查、Redocly lint、`docs/INDEX.md` 重建。

## 14. 上线、回滚与风险

### 14.1 发布单元与切换

- 发布单元：`compose.yaml`、`scripts/compose-up.sh`、`.env.example`、应用镜像、前端构建/镜像、Nginx/TLS 配置、文档/OpenAPI 一并切换；一次性切换，不做 JWT/Cookie 双轨。
- 部署后终止旧 WS 连接；旧前端不能继续旧认证协议；所有用户重新登录。
- 生产强制 HTTPS/WSS；demo/dev 显式非生产 profile 且独立主机；配置错误启动失败。
- 部署后清理运行时 `JWT_SECRET`、`JWT_SECRET_PREVIOUS`（不回填旧密钥）。

### 14.2 回滚（含停机边界）

1. **暂停认证写入与新 WS 握手**（维护模式/关闭登录入口），等待在途登录事务结束。
2. 全量吊销 `user_session`（受控事务入口）；关闭全部 WS。
3. **保持生产 TLS 入口**：旧版 `frontend/Dockerfile` 内置 HTTP-only `nginx.conf`、`compose.yaml` 只映射 80 端口；回滚不能直接覆盖生产 TLS 配置，应复用当前 HTTPS Nginx 入口/配置，仅恢复兼容旧 JWT 的应用与前端静态产物。
4. 恢复旧 JWT 后端时生成**全新** `JWT_SECRET`，清空 `JWT_SECRET_PREVIOUS`，防止切换前未过期旧 JWT 复活；恢复 JWT 启动脚本校验。
5. 保留 V12 表与 Flyway 历史，禁止删表；在真实 MySQL 环境演练：升级 → 回滚 → 再次升级，验证旧版应用面对 V12 的 Flyway 启动行为（必要时按 Flyway 规范处理 future migration）。
6. 再次升级前断言没有遗留有效会话；回滚后用户全部重新登录。

### 14.3 风险清单

| 风险 | 缓解 |
|---|---|
| CSRF 处理器顺序/匿名 null 导致 401/403 错位 | 冻结矩阵；显式 null 判断；集成测试 + E2E |
| 机器告警/监控被会话或 CSRF 拦截 | 精确跳过会话/CSRF；无 Set-Cookie 断言 |
| 跨标签页延迟广播导致旧页面以新身份提交 | 服务端 `X-EquipOps-Actor-Id` 一致性校验 + 前后端测试 |
| WS 注册/吊销竞态 | PENDING→ACTIVE 状态机 + 锁内吊销 + latch 并发测试 |
| 后台刷新/重连绕过空闲过期 | 全链路 Passive Header；验收 30 分钟空闲过期 |
| 直接改库/独立 seed 吊销不通知 WS | 同事务 DB 吊销；独立进程 60 秒复核；文档声明边界 |
| 回滚期间新会话继续签发或撤销 HTTPS | 暂停认证写入 → 全量吊销 → 保持 TLS 入口 → 新 JWT 密钥 |
| 旧 JWT 在回滚中复活 / Flyway 启动失败 | 新密钥、清 previous、保留 V12、真实回滚演练 |
| 会话表增长/写放大 | 条件续期 SQL、索引、分批清理、监控 |

## 15. 实施顺序（方案已冻结，按此执行）

1. V12 迁移、`SessionRepository`/哈希/时钟/条件续期/清理任务 + 单元测试。
2. 安全链：`STATELESS`、Session 过滤器、Header-only CSRF、状态矩阵、机器/监控精确豁免、`RestErrorWriter` details、过滤器 500 + 集成测试。
3. 登录/登出/me、Actor 一致性拦截器、受控吊销入口、幂等 REPLAY 当前权限检查、全部 Controller principal 适配 + 权限矩阵/日志测试。
4. WebSocket Cookie/Origin/权限、PENDING→ACTIVE 注册状态机、afterCommit 关闭、60 秒去重复核、前端有限重连。
5. 前端认证生命周期、多标签页/Actor/passive 全链路、大屏/WS、Playwright 多角色隔离、`npm run gen:api`。
6. 契约/文档/启动脚本/Nginx/TLS/CSP → 本机 + VM 真实 MySQL + 前端 + Playwright + 升级/回滚/再升级与 HTTPS 连续性演练。

## 16. 冻结决策（不再复审）

1. 直接改库边界：不加 DB 触发器/版本列；受控维护入口同事务吊销；独立进程 WS 关闭最多 60 秒复核。
2. 告警广播范围：维持全厂可见现有字段；不扩大字段；工单详情独立范围授权；在 `docs/permissions.md` 明确。
3. Cookie 命名：生产 `__Host-equipops_session` + `__Host-XSRF-TOKEN`；演示 `equipops_session` + `XSRF-TOKEN`；Header `X-XSRF-TOKEN`；前端按显式部署配置选择，不用 Vite production 模式推断 HTTPS。
4. 其余架构决策：MySQL 服务端会话、`STATELESS`、`/me` 初始化、logout 无权限码（37/40 不变）、23 个 CSRF 写接口、21 个 Actor Header 业务写、44 operations、60 秒 WS 复核承诺分层。