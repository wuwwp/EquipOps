# frontend/AGENTS.md

先读根 [AGENTS.md](../AGENTS.md)，并读 [docs/playbooks/frontend.md](../docs/playbooks/frontend.md)。

- API 类型只能由 `npm run gen:api` 从 `contracts/openapi.yaml` 生成；手写 adapter 放 `src/api/adapters.ts`，不得手改生成文件。
- 认证走 HttpOnly Cookie + `credentials: 'include'`，读 `GET /api/auth/csrf` 后由 `apiClient` 自动注入 `X-XSRF-TOKEN`；不要新增 `localStorage` 角色或 token。
- 日期/时间默认按北京时间（`Asia/Shanghai`）处理；不要把浏览器本地时区直接拼成 `+08:00`。
- 权限只驱动界面显隐，不作为安全边界；不改后端契约口径来迁就前端。
- 改动后至少跑 `npm test -- --run`、`npm run build`；影响路由/认证/E2E 时按 [docs/playbooks/testing-verification.md](../docs/playbooks/testing-verification.md) 跑 Playwright。
- 文档/锚点/索引改动按 [docs/playbooks/docs-governance.md](../docs/playbooks/docs-governance.md)；基线数字只改 `docs/status.md`。