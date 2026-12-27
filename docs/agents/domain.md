# Domain Docs

<!-- doc-meta
summary: 本仓库领域文档入口、术语与 ADR 文件缺失时的规则、以及术语统一和冲突标注方式。
tags: guide, domain, glossary, adr, terminology
-->

> 工程技能探索代码库时如何消费本仓库的领域文档。

## 1. 当前文档入口与单一事实源

- 本仓库尚未建立根目录 `GLOSSARY.md`、`GLOSSARY-MAP.md` 与 `docs/adr/`；领域术语、设计与契约统一以现行 docs 为准：用 `node tooling/docs/find.mjs "关键词"` 找 `path#Heading`，核心入口是 [docs/architecture.md](../../docs/architecture.md)、[docs/domain-model.md](../../docs/domain-model.md)、[docs/design.md](../../docs/design.md)、[docs/permissions.md](../../docs/permissions.md)、[docs/api.md](../../docs/api.md) 与 `openapi/equipops-v1.yaml`。
- 全局状态、契约与测试基线以 [docs/status.md](../../docs/status.md) 为唯一事实源；`docs/archive/` 仅历史归档，不作为现状依据。
- 不要编造不存在的术语表或 ADR，也不要擅自新建；确需新增时先按 [docs-governance.md](../playbooks/docs-governance.md) 更新文档体系并在 `docs/archive/README.md`/索引中登记。

## 2. 文件存在时的读取顺序

- 若将来存在仓库根目录 `GLOSSARY.md`，先读它；存在 `GLOSSARY-MAP.md` 时按它指向的上下文逐份阅读相关术语表。
- 若将来存在 `docs/adr/`，阅读与即将工作的领域相关的 ADR；多上下文仓库还要检查 `src/<context>/docs/adr/` 中的上下文级决策。
- 当前没有这些文件时，按第 1 节的入口与 [AGENTS.md](../../AGENTS.md) 路由到对应 Playbook 阅读。

## 3. 使用术语与标注冲突

- 输出提到领域概念（issue 标题、重构提案、假设、测试名）时使用现行文档/领域模型中定义的术语，不要漂移成文档明确避免的同义词；概念缺失时记下来并先确认，不要自行发明。
- 与已有决定/文档矛盾时显式指出，不要静默覆盖，例如指出冲突的文档锚点与代码事实，再同步修正或归档旧口径。