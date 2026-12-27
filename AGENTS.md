# AGENTS.md

> 本文件只放**常驻硬规则与任务路由**；细节都在任务对应的 playbook 和现行参考文档里。先选路由，再按 `path#Heading` 读最小充分小节，不要整读 `docs/`。

## 环境选择硬规则（先看）

- 需要真实 MySQL、Docker、全量集成回归、演示栈或前端 E2E 时，使用项目完整环境 VM：`ssh user-center-vm`（`192.168.216.128`，用户 `wwp`，仓库 `/home/wwp/equipops-ai`，Compose 项目 `equipops-ai`）。
- 不要用代理环境列表里的 Linux 云主机 `vm` 代替它；它不是项目的完整运行环境。
- 本机 Windows 无 Docker/MySQL；纯编译和单元测试可在本机跑，涉及真实 MySQL 的测试走 `user-center-vm`。VM 工具路径、演示栈、账号与隧道见 [docs/deployment.md](docs/deployment.md) 的运行环境章节。

## 任务路由表（先读对应 Playbook）

| 任务类型 | 先读入口 |
|---|---|
| 系统总览、组件与代码地图 | [docs/playbooks/overview.md](docs/playbooks/overview.md) |
| 工单状态机、业务规则、领域模型 | [docs/playbooks/backend-domain.md](docs/playbooks/backend-domain.md) |
| 新增/修改 HTTP 接口与契约 | [docs/playbooks/backend-api.md](docs/playbooks/backend-api.md) |
| 权限码、认证、CSRF、数据范围 | [docs/playbooks/security-auth.md](docs/playbooks/security-auth.md) |
| 备件库存、预占、并发与待退库 | [docs/playbooks/spare-parts.md](docs/playbooks/spare-parts.md) |
| 只读 AI、充分性裁判、评测、许可 | [docs/playbooks/ai-assistant.md](docs/playbooks/ai-assistant.md) |
| 前端页面、组件与 E2E | [docs/playbooks/frontend.md](docs/playbooks/frontend.md) |
| 可观测性、指标、告警、看板 | [docs/playbooks/observability.md](docs/playbooks/observability.md) |
| 部署、VM 演示栈、排障 | [docs/playbooks/deployment-vm.md](docs/playbooks/deployment-vm.md) |
| 测试、全量验收与质量门 | [docs/playbooks/testing-verification.md](docs/playbooks/testing-verification.md) |
| 文档体系、索引、锚点与归档 | [docs/playbooks/docs-governance.md](docs/playbooks/docs-governance.md) |

## Agent 文档规则

- **渐进式阅读协议**：[docs/agents/progressive-disclosure.md](docs/agents/progressive-disclosure.md)。三层顺序：本入口路由 → 对应 playbook → playbook 的“必读/按需/明确不读”。
- **文档先行与同变更回写**：任何会改动代码、接口、配置、部署、测试或文档的任务，第一次修改文件前先按变更规模落盘设计基线/ADR（重大）或轻量计划（普通）；小修可免独立文档，但收口前必须判断并回写受影响现行文档，确实不需要时记录 `no-docs-needed` 理由。任务完成前随同一变更更新受影响的现行文档与 `docs/status.md`，并运行下方校验命令。
- **查文档不整读索引**：用 `node tooling/docs/find.mjs "关键词"` 查 `path#Heading`；`--list` 列出全部现行文档；`docs/INDEX.md` 只给人看，`docs/index.json` 只给脚本读。
- **读小节**：Grep 精确匹配标题行，再 Read 的 `offset`/`limit`；禁用整篇 Read 大文档。证据足够就停，不为“看全”继续读。
- **现行 vs 历史**：`docs/archive/` 仅历史追溯，不作为现状依据；`docs/status.md` 是全局状态、基线和测试计数的**唯一事实源**，其他文档只链接不复制。
- **Issue tracker / triage / domain**：见 [docs/agents/issue-tracker.md](docs/agents/issue-tracker.md)、[docs/agents/triage-labels.md](docs/agents/triage-labels.md)、[docs/agents/domain.md](docs/agents/domain.md)。`.scratch/` 是未跟踪草稿区，不提交；提交必须显式列路径，禁止 `git add .`。
- **路径级规则**：进入 `backend/`、`frontend/`、`agent/`、`docs/` 工作时先读该目录下的 `AGENTS.md`。

## 工程硬约束

- 修改前用 Grep/Glob 定位调用链与测试位置；不碰无关代码。架构性/共享策略修复优先于局部补丁。
- 后端改动必须同步迁移、OpenAPI、权限、幂等与真实 MySQL 测试；不得只改一处口径。
- 可观测性改动遵循“配置即代码、横切适配层埋点、低基数标签、不泄敏”，并同步 `docs/observability.md`、测试与看板/告警；详细规则以 [docs/observability.md](docs/observability.md) 与 [docs/playbooks/observability.md](docs/playbooks/observability.md) 为准。
- 历史设计、已完成实施方案、一次性报告归档到 `docs/archive/`，归档后从现行文档移除并更新链接；新增归档在 [docs/archive/README.md](docs/archive/README.md) 登记。

## 文档与验证命令（仓库根目录）

```powershell
# 增删改文档标题、元数据或文件后
node tooling/docs/build-index.mjs
node tooling/docs/check-links.mjs
node tooling/context-check/check.mjs
node --test tooling/docs/tools.test.mjs

# 契约检查
node tooling/contract-check/check.mjs
```

- `build-index.mjs --check` 可只校验索引不过期；`context-check` 同时校验元数据、索引新鲜度、锚点、Playbook 预算与无历史占位锚点。
- 当前实现边界、基线数字与最近验证证据统一看 [docs/status.md](docs/status.md)；不要在其他文档里另写一套基线。