# Issue tracker：本地 Markdown

<!-- doc-meta
summary: 本地 .scratch Markdown 工单/spec 的目录约定、Context Pack 要求与 Wayfinding 操作。
tags: guide, issue-tracker, scratch, triage, wayfinding
-->

> 本仓库的 issue 与 spec 以 Markdown 文件存于 `.scratch/`。它是**未跟踪草稿区**：不进入版本库、不纳入 `context-check` 校验、不作为现行规范。历史 `.scratch/` 文件（含旧 Context Pack 与验收报告）只做追溯。

## 1. 现行规则

- 每个功能一个目录：`.scratch/<feature-slug>/`；spec 为 `.scratch/<feature-slug>/spec.md`。
- 实现类工单每个一个文件：`.scratch/<feature-slug>/issues/<NN>-<slug>.md`，从 `01` 开始编号，不合并成单个 tickets 文件。
- 分诊状态记作每个 issue 文件顶部的 `Status:` 行（角色字符串见 [triage-labels.md](triage-labels.md)）；评论与讨论历史追加到文件底部 `## Comments` 下。
- 实现类工单必须包含 `## Context Pack`（必读 / 按需 / 明确不读），引用格式为反引号包裹的 `path#Heading`；遵守 [progressive-disclosure.md](progressive-disclosure.md) 的预算与规则。
- 需要正式可追踪的现行文档/决策时不要只留在 `.scratch/`：应写入 `docs/` 并按 [docs-governance.md](../playbooks/docs-governance.md) 加元数据与索引。

## 2. 技能发布与读取

- 技能要求“发布到 issue tracker”：在 `.scratch/<feature-slug>/` 下创建新文件（目录不存在则创建）。
- 技能要求“获取对应工单”：读取被引用路径的文件；用户通常直接给路径或 issue 编号。
- 不要提交 `.scratch/` 任何文件；提交时显式 `git add` 改动路径，禁止 `git add .`。

## 3. Wayfinding 操作

供 `/wayfinder` 使用。**Map** 是一个文件，每个工单对应一个**子**文件。

- **Map**：`.scratch/<effort>/map.md`（Notes / Decisions-so-far / Fog 正文）。
- **子工单**：`.scratch/<effort>/issues/NN-<slug>.md`，从 `01` 开始编号，正文写问题；`Type:` 行记录 `research`/`prototype`/`grilling`/`task`，`Status:` 行记录 `claimed`/`resolved`。
- **阻塞**：顶部附近 `Blocked by: NN, NN` 行；所列每个文件都为 `resolved` 时解除阻塞。
- **Frontier**：扫描 `issues/` 中打开、未阻塞、未认领的工单；编号最小者胜出。
- **认领**：把状态设为 `Status: claimed` 并在开始任何工作前保存。
- **解决**：在 `## Answer` 下追加答案，设置 `Status: resolved`，再把一条上下文指针（要点 + 链接）追加到 `map.md` 的 Decisions-so-far。

## 4. 历史草稿说明

- 既有 `.scratch/equipops-full-refactor/` 等目录是 v10 重构期间的历史草稿与验收证据，未跟踪、不进入文档索引和校验；现行状态统一看 [docs/status.md](../../docs/status.md)，历史归档看 [docs/archive/README.md](../../docs/archive/README.md)。