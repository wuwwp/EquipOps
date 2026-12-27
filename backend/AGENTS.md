# backend/AGENTS.md

先读根 [AGENTS.md](../AGENTS.md)；按任务从 [docs/playbooks/](../docs/playbooks/) 选入口，不整读大文档。

- 工单/领域规则：`docs/playbooks/backend-domain.md`；API/契约：`docs/playbooks/backend-api.md`；认证权限：`docs/playbooks/security-auth.md`；备件：`docs/playbooks/spare-parts.md`。
- 写代码前读最小锚点，写后按 [docs/playbooks/backend-domain.md](../docs/playbooks/backend-domain.md) 的验证表跑定向测试；涉及真实 MySQL / Flyway / 并发 / 锁须在 `user-center-vm` 或 Testcontainers 验证，禁止只凭 H2 或 mock 下结论。
- 共享策略/过滤链/并发顺序修复必须在共享层完成；不得降低断言、跳过测试或绕过契约/幂等/校验门。
- 改动同步：OpenAPI、Flyway 迁移、权限码与 Handler、幂等规则、契约测试与相关现行文档；基线数字只改 `docs/status.md`。
- 提交只显式 `git add` 改动路径；不提交 `.scratch/` 或构建产物。