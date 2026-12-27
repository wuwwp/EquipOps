# Playbook：测试与全量验收

<!-- doc-meta
summary: 选择测试层级、准备干净库 E2E、执行后端/Python/前端/契约与文档质量门时的最小上下文。
tags: playbook, testing, verification, e2e, mysql, quality-gate
-->

## 适用任务

编写/修改测试、提交前质量门、真实 MySQL 全量回归、Playwright E2E、跨层验收或复核基线数字。

## Context Pack

### 必读

- `docs/testing.md#1. 测试分层与当前基线`
- `docs/testing.md#2. Playwright 全项目 E2E（干净库基准）`
- `docs/testing.md#3. 本地与 VM 运行命令`

### 按需

- `docs/testing.md#4. 测试数据与隔离原则`
- `docs/testing.md#5. 质量门与边界`
- `docs/status.md#4. 验证口径与复跑入口`

### 明确不读

- `docs/archive/` 历史验收日志与测试设计。
- `.scratch/equipops-*` 历史验收报告与固定夹具对比记录（除非追溯证据）。
- 业务领域、AI 评测与部署细节；需要时跳对应 Playbook，不整读。

## 执行要点

- 测试层级：后端单测/HTTP 集成 + 真实 MySQL 8.4 集成（Testcontainers，VM 有 Docker）；Python 单测不调用真实模型；前端 Vitest + build；Playwright 干净库 E2E；文档工具与契约检查。
- Windows 本机无 Docker/MySQL 时 MySQL 集成用例会 skip，不能把本机结果当成真实 MySQL 验证；涉及 MySQL 语义/Flyway/锁/并发必须在 `user-center-vm` 跑全量。
- Playwright 全量前在 VM 运行 `docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d` 重建干净库，按 `docs/testing.md` §2 设置 E2E 环境变量与本机 SSH 隧道；覆盖监控 UI 与真实 AI 诊断的用例需监控栈与模型已配置。
- 提交前质量门：后端受影响测试（MySQL 改动加 VM 全量）、Python、前端单测 + build、受影响/全量 Playwright、`contract-check`、文档 `build-index` → `check-links` → `context-check` → 文档工具测试。
- 基线数字（用例数、通过/skip 数、最近提交）只读 [status.md](../status.md)；发现过时只改 `docs/status.md`。不得为了通过而跳过测试、放宽断言或绕过契约/幂等/校验门。

## 验证

```powershell
# 仓库根目录：文档与契约
node tooling/docs/build-index.mjs
node tooling/docs/check-links.mjs
node --test tooling/docs/tools.test.mjs
node tooling/context-check/check.mjs
node tooling/contract-check/check.mjs

Push-Location backend
.\mvnw.cmd -q test
Pop-Location
Push-Location agent
.\.venv\Scripts\python.exe -m unittest discover -s tests
Pop-Location
Push-Location frontend
npm run test
npm run build
Pop-Location
```

- VM 全量后端：`cd /tmp/equipops-wp/backend && JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn test`（复制当前改动后）；E2E 隧道/环境变量按 [deployment.md](../deployment.md) §10 与 [testing.md](../testing.md) §2–§3 执行；验收结果与证据同步回 [status.md](../status.md)。