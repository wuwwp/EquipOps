# 11: 登录/JWT/权限基础

**What to build:** 登录与认证授权纵向切片：`POST /api/auth/login` 与 `GET /api/auth/me` 端到端可用。账号密码使用 BCrypt 校验；失败计数用行锁/原子自增，实现第 1–4 次失败 401、第 5 次失败仍 401 并锁 15 分钟、第 6 次起 429 `AUTH_ACCOUNT_LOCKED` + `Retry-After`；按用户名+IP 限流 10 次/分，超限 429 `AUTH_RATE_LIMITED`；登录成功后签发 HS256 JWT（`iss=equipops`、`aud=equipops-api`、`sub`、`username`、单数 `role`、`workshop`、`iat`、`exp=30min`），Resource Server 校验签名、`exp`（60 秒偏移）、`iss`、`aud`、`role` 映射为 `ROLE_<大写>`，支持 `JWT_SECRET_PREVIOUS` 轮换过渡。统一错误体与认证/授权基础（401/403/404 约定、`trace_id`、脱敏审计）就位。

**Blocked by:** #3 决定审计 action 命名与 before/after 结构; #6 后端最小工程骨架; #7 核心 DDL 迁移与基础种子; #9 OpenAPI 3.1 契约冻结与契约校验基线

**Status:** ready-for-agent

- [ ] 登录成功/失败/锁定第 5 与第 6 次边界、锁定到期、成功清零计数均通过测试
- [ ] 用户名+IP 限流在固定时钟下可测试，超限返回 429 + `Retry-After`
- [ ] JWT 使用单数 `role` claim（无 `roles` 复数），`iss`/`aud`/`exp`/签名错误/篡改/过期一律 401
- [ ] `role` 仅接受四个合法值并映射为 `ROLE_<大写>`；`workshop` 等 claim 正确
- [ ] 密钥轮换：旧密钥签发 token 在配置上一密钥期间有效，移除后 401
- [ ] 登录失败等审计按 #3 决策落库并脱敏；不含密码哈希、JWT 或密钥
- [ ] 公开接口与认证接口符合 OpenAPI 3.1 契约；不含任何业务写接口
