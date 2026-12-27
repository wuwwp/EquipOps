# Playbook：前端开发与 E2E

<!-- doc-meta
summary: 修改 Vue 前端页面、路由/状态、API 适配或 Playwright E2E 前的最小上下文。
tags: playbook, frontend, vue, e2e, playwright
-->

## 适用任务

桌面端/移动 H5 页面、角色路由与菜单、API 适配层、认证生命周期、实时大屏、前端单测与 Playwright E2E。

## Context Pack

### 必读

- `docs/frontend-design.md#2. 技术栈与工程结构`
- `docs/frontend-design.md#5. 接口接入与通用约定`
- `docs/frontend-design.md#7. 权限、数据范围与安全`
- `docs/session-auth-design.md#8. 前端认证生命周期`

### 按需

- `docs/frontend-pages.md#1. 页面设计`
- `docs/frontend-design.md#3. 角色、布局与路由`
- `docs/frontend-design.md#6. 组件与状态设计`
- `docs/frontend-design.md#8. 测试与验收`
- `docs/industrial-iot.md#4. WebSocket 实时推送协议`

### 明确不读

- `docs/archive/` 历史前端方案与验收截图记录。
- Agent 内部实现、数据许可与部署配置（除非任务跨域）。
- `.scratch/` 未跟踪草稿。

## 执行要点

- 契约类型只通过 `npm run gen:api` 生成；手写适配集中在 `frontend/src/api/adapters.ts`；不要手改生成类型。
- 认证使用 HttpOnly Cookie + `credentials: 'include'`，CSRF token 从 `GET /api/auth/csrf` 读取后由 `apiClient` 自动加 `X-XSRF-TOKEN`；不要恢复 `localStorage` 角色或手工 Authorization。
- 登录后以 `GET /api/auth/me` 及其返回的 `actions` 驱动菜单/按钮；界面权限不作为安全边界。
- 日期区间按 `Asia/Shanghai` 墙钟处理，禁止用浏览器本地时区拼固定 `+08:00`（例如分析页 SLA 区间）。
- 页面改动同步 `docs/frontend-design.md` / `docs/frontend-pages.md` 的现行描述；基线数字只链接 [status.md](../status.md)。

## 验证

```powershell
Push-Location frontend
npm run test
npm run build
# 路由/认证/页面流程改动：在 VM 干净栈上跑受影响的 spec，页面级改动跑全量
npx playwright test --reporter=list
Pop-Location
```

- E2E 环境变量、干净库重置与隧道命令见 [testing.md](../testing.md) §2–§3 与 [deployment.md](../deployment.md) §10；文档改动跑 [docs-governance.md](docs-governance.md) 的检查命令。