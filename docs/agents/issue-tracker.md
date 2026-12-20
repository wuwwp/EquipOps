# Issue tracker：本地 Markdown

本仓库的 issue 与 spec 以 markdown 文件形式存放在 `.scratch/` 下。

## 约定

- 每个功能一个目录：`.scratch/<feature-slug>/`
- spec 为 `.scratch/<feature-slug>/spec.md`
- 实现类工单每个一个文件：`.scratch/<feature-slug>/issues/<NN>-<slug>.md`，从 `01` 开始编号，不合并成单个 tickets 文件
- 分诊状态记作每个 issue 文件顶部的 `Status:` 行（角色字符串见 `triage-labels.md`）
- 评论与讨论历史追加到文件底部的 `## Comments` 标题下
- 实现类工单必须包含 `## Context Pack`，引用格式为反引号包裹的 `path#Heading`

## 技能要求“发布到 issue tracker”时

在 `.scratch/<feature-slug>/` 下创建新文件（目录不存在则创建）。

## 技能要求“获取对应工单”时

读取被引用路径的文件。用户通常会直接给出路径或 issue 编号。

## Wayfinding 操作

供 `/wayfinder` 使用。**map** 是一个文件，每个工单对应一个**子**文件。

- **Map**：`.scratch/<effort>/map.md`（Notes / Decisions-so-far / Fog 正文）。
- **子工单**：`.scratch/<effort>/issues/NN-<slug>.md`，从 `01` 开始编号，正文写问题。`Type:` 行记录工单类型（`research`/`prototype`/`grilling`/`task`）；`Status:` 行记录 `claimed`/`resolved`。
- **阻塞**：顶部附近的 `Blocked by: NN, NN` 行。当它列出的每个文件都为 `resolved` 时，工单解除阻塞。
- **Frontier**：扫描 `.scratch/<effort>/issues/` 中处于打开、未阻塞、未认领状态的工单；编号最小者胜出。
- **认领**：把状态设为 `Status: claimed` 并在开始任何工作前保存。
- **解决**：在 `## Answer` 标题下追加答案，设置 `Status: resolved`，然后把一条上下文指针（要点 + 链接）追加到 `map.md` 的 Decisions-so-far 中。
