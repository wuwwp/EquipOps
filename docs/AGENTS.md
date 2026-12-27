# docs/AGENTS.md

<!-- doc-meta
summary: docs/ 目录的元数据、索引、锚点、归档与校验规则入口。
tags: agents, docs, governance
owner: EquipOps 维护者
reviewed: 2026-12-27
-->

先读根 [AGENTS.md](../AGENTS.md) 与 [docs/playbooks/docs-governance.md](playbooks/docs-governance.md)。

- 现行文档与归档分离；归档不得当现行规范引用。`.scratch/` 历史 Context Pack 是未跟踪草稿，不提交、不进入校验。
- 新增/修改非归档文档：H1 后必须添加 doc-meta 注释块（summary 与 tags；长期维护文档补 owner 与 reviewed 日期，脚本仅强制校验 summary/tags）；一个主题只保留一个事实源（全局状态/基线只改 `docs/status.md`）；不保留历史兼容占位标题，不写“见全文”。
- 被引用小节超过 12,000 字节要拆分或改写；playbook 遵守 `docs/playbooks/docs-governance.md` 的必读/按需预算。
- 改完运行：`node tooling/docs/build-index.mjs` → `node tooling/docs/check-links.mjs` → `node tooling/context-check/check.mjs` → `node tooling/docs/tools.test.mjs`（按需要）→ `node tooling/contract-check/check.mjs`。
- 归档文件登记到 `docs/archive/README.md`；不要删除历史归档或改写其原始结论。