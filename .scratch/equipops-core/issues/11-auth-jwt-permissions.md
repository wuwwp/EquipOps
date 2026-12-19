# 11: 登录/JWT/权限基础

**What to build:** 登录与认证授权纵向切片：`POST /api/auth/login` 与 `GET /api/auth/me` 端到端可用。账号密码使用 BCrypt 校验；失败计数用行锁/原子自增，实现第 1–4 次失败 401、第 5 次失败仍 401 并锁 15 分钟、第 6 次起 429 `AUTH_ACCOUNT_LOCKED` + `Retry-After`；按用户名+IP 限流 10 次/分，超限 429 `AUTH_RATE_LIMITED`；登录成功后签发 HS256 JWT（`iss=equipops`、`aud=equipops-api`、`sub`、`username`、单数 `role`、`workshop`、`iat`、`exp=30min`），Resource Server 校验签名、`exp`（60 秒偏移）、`iss`、`aud`、`role` 映射为 `ROLE_<大写>`，支持 `JWT_SECRET_PREVIOUS` 轮换过渡。统一错误体与认证/授权基础（401/403/404 约定、`trace_id`、脱敏审计）就位。

**Blocked by:** #3 决定审计 action 命名与 before/after 结构; #6 后端最小工程骨架; #7 核心 DDL 迁移与基础种子; #9 OpenAPI 3.1 契约冻结与契约校验基线

**Status:** resolved

## Decision

已实现 `POST /api/auth/login` 与 `GET /api/auth/me`：BCrypt 校验、行锁失败计数与第 1–6 次锁定边界、用户名+IP 固定窗口限流、HS256 Nimbus JWT（单数 `role`、60 秒过期偏移、`iss`/`aud` 校验、`JWT_SECRET_PREVIOUS` 验签轮换）、401/403/404 统一错误体与 `trace_id`、安全响应头和 `auth.login_failed` 脱敏审计。`./mvnw -B -ntp test` 70 个测试通过（失败 0、错误 0、跳过 7 个 Docker/MySQL 相关测试）；`scripts/check-openapi` 非严格路由一致性通过。

未验证项（无 Docker，测试被 `@Testcontainers(disabledWithoutDocker = true)` 跳过，不能算通过）：`AuthMySqlIntegrationTest` 的 4 个真实 MySQL 测试（登录成功持久化与 `/api/auth/me`、空 `workshop`、第 5/6 次锁定与到期及 `audit_log` 落库脱敏、并发行锁计数），以及 #07 的 `CoreDatabaseIntegrationTest` 3 个 MySQL 测试（Flyway 迁移与 24 表、约束、种子幂等）。

真实 MySQL 8.4 Testcontainers 已在外部虚拟机验证通过，共 14 个：CoreDatabaseIntegrationTest 3、AuthMySqlIntegrationTest 4、CatalogMySqlIntegrationTest 3、IdempotencyMySqlIntegrationTest 4；本机无 Docker 跳过项不再列为未验证。

- [x] 登录成功/失败/锁定第 5 与第 6 次边界、锁定到期、成功清零计数均通过测试
- [x] 用户名+IP 限流在固定时钟下可测试，超限返回 429 + `Retry-After`
- [x] JWT 使用单数 `role` claim（无 `roles` 复数），`iss`/`aud`/`exp`/签名错误/篡改/过期一律 401
- [x] `role` 仅接受四个合法值并映射为 `ROLE_<大写>`；`workshop` 等 claim 正确
- [x] 密钥轮换：旧密钥签发 token 在配置上一密钥期间有效，移除后 401
- [x] 登录失败等审计按 #3 决策落库并脱敏；不含密码哈希、JWT 或密钥
- [x] 公开接口与认证接口符合 OpenAPI 3.1 契约；不含任何业务写接口
