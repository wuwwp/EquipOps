# Playbook：安全、认证与权限

<!-- doc-meta
summary: 修改认证、CSRF、会话、WebSocket 鉴权、权限码、数据范围或拒绝日志前的最小上下文。
tags: playbook, security, auth, permissions, csrf, session
-->

## 适用任务

权限矩阵/数据范围、Handler 权限注解、会话 Cookie/CSRF、业务写 Actor 一致性、WebSocket 鉴权、登录限流与认证拒绝日志。

## Context Pack

### 必读

- `docs/session-auth-design.md#1. 结论与设计原因`
- `docs/session-auth-design.md#4. 认证过滤链、CSRF 与状态码矩阵`
- `docs/permissions.md#4. 幂等约定（全写操作）`
- `docs/permissions.md#5. 数据范围`

### 按需

- `docs/permissions.md#2. 权限矩阵`
- `docs/permissions.md#3. 认证与 HTTP 状态码`
- `docs/session-auth-design.md#3. 会话数据模型与生命周期`
- `docs/session-auth-design.md#5. Cookie、HTTPS 与配置`
- `docs/session-auth-design.md#7. WebSocket 鉴权、注册状态机与关闭码`
- `docs/session-auth-design.md#8. 前端认证生命周期`

### 明确不读

- `docs/archive/` 历史权限重构设计、审计与迁移报告。
- `docs/ai-evaluation.md`、`docs/ai-assistant.md`（AI 领域）。
- `.env` 与真实演示凭据；需要时只在 VM 读取，不写回文档。

## 执行要点

- 权限边界在后端共享过滤链与 `@Permission`/Handler 方法安全，前端显隐不是安全边界；新增/修改权限码必须同步 `RolePermissions`、Handler、OpenAPI 扩展与契约测试。
- 认证写操作必须走服务端会话 Cookie + Header-only CSRF + `X-EquipOps-Actor-Id` 身份一致；不要重新引入 JWT/`localStorage` token 或静态角色头。
- 数据范围按角色/车间/归属谓词在查询层落实；拒绝日志保留内部原因与去重，响应继续脱敏。
- 任何绕过闸门或放松断言的改动都视为阻断项；涉及同一资源多用户/跨角色写时补反向验收测试。

## 验证

```powershell
node tooling/contract-check/check.mjs
Push-Location backend
.\mvnw.cmd -q -Dtest=PermissionRegistryContractTest test
.\mvnw.cmd -q -Dtest=<会话/权限/WebSocket 测试类> test
Pop-Location
Push-Location frontend
npm run test
Pop-Location
```

- 涉及认证过滤链、MySQL 会话/锁或全角色组合时在 `user-center-vm` 跑后端全量与相关 E2E；文档改动跑 [docs-governance.md](docs-governance.md) 的检查命令。