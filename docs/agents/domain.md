# Domain Docs

工程技能探索代码库时如何消费本仓库的领域文档。

## 本仓库当前状态

- 尚未建立根目录 `GLOSSARY.md`、`GLOSSARY-MAP.md` 与 `docs/adr/`；本仓库是单上下文仓库，领域术语、设计与契约统一以 [docs/INDEX.md](../../docs/INDEX.md)、[docs/domain-model.md](../../docs/domain-model.md)、[docs/design.md](../../docs/design.md)、[docs/api.md](../../docs/api.md) 与 OpenAPI 为准。
- 缺失上述术语表/ADR 文件时，按 [AGENTS.md](../../AGENTS.md) 与 [progressive-disclosure.md](progressive-disclosure.md) 继续；不要编造不存在的术语表或 ADR，也不要擅自新建，确需新增时先同步 `docs/INDEX.md` 与 `AGENTS.md`。

## 文件存在时的读取顺序

- 存在仓库根目录 `GLOSSARY.md` 时先读它；存在 `GLOSSARY-MAP.md` 时按它指向的上下文逐份阅读相关术语表。
- 存在 `docs/adr/` 时阅读与即将工作的领域相关的 ADR；多上下文仓库还要检查 `src/<context>/docs/adr/` 中的上下文级决策。
- 当前没有这些文件时，按上一节的 `docs/` 入口阅读。

## 使用术语与标注冲突

- 存在 `GLOSSARY.md` 时，输出提到领域概念（issue 标题、重构提案、假设、测试名）使用其中定义的术语，不要漂移成术语表明确避免的同义词；概念缺失时记下来，按需走 `/domain-modeling`，不要自行发明。
- 与已有 ADR 矛盾时显式指出，不要静默覆盖，例如：`_Contradicts ADR-0007 ..._`。
