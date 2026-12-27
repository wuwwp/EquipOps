# 渐进式文档披露协议

<!-- doc-meta
summary: AI 读取文档的三层入口、锚点读取法、Context Pack 预算规则与升级停止条件。
tags: guide, progressive-disclosure, context-pack, reading-protocol
-->

> 目标：在能完成任务的前提下，用尽可能少的高信号上下文，减少 token 占用与上下文污染；文档是事实来源，但只在需要的小节读取。

## 1. 三层渐进披露

1. **第一层：根 [AGENTS.md](../../AGENTS.md)** — 常驻硬规则与任务路由表；路径级补充规则在 `backend/AGENTS.md`、`frontend/AGENTS.md`、`agent/AGENTS.md`、`docs/AGENTS.md`，只在进入对应目录时读取。
2. **第二层：任务 Playbook（`docs/playbooks/*.md`）** — 每个任务类型一个入口，包含适用任务、`## Context Pack` 和验证步骤。
3. **第三层：现行参考文档的精确锚点** — 只读 `path#Heading`；需要查索引时运行 `node tooling/docs/find.mjs "关键词"`，读它返回的 `path#Heading`。全局状态与基线只读 [docs/status.md](../../docs/status.md)。

不要先通读 `README.md`、`docs/` 或 `docs/INDEX.md` 全文；`docs/INDEX.md` 给人看，`docs/index.json` 给脚本读，AI 用 `find.mjs` 检索。

## 2. 读取一个锚点

1. 在目标文件中用 Grep 搜索标题原文（例如 `^### 4.2 工单`），定位标题所在行。
2. 用 Read 的 `offset`/`limit` 从标题行读到下一个同级或更高级标题之前；标题锚点是稳定标识，行号只是快照。
3. 单个被引用的 H2/H3/H4 锚点（按标题到下一个同级或更高级标题计算）≤ 12,000 字节；优先引用不含子标题的叶子小节，H2 导航标题若包含巨大子树不要直接引用。超过就拆分或搜索更小的 H3/H4，不要把整个大文件塞进上下文。
4. 单次最多并行 3 个读取请求；证据足够就停。

## 3. Context Pack 预算与校验

- 每个 Playbook 必须有 `## Context Pack`，统一分为 `### 必读`、`### 按需`、`### 明确不读` 三类。
- 每个必读/按需 bullet 至少包含一个反引号包裹的 `path#Heading`，标题必须与现行文档现有标题逐字一致；不得引用 `docs/archive/`、`docs/INDEX.md`、`.scratch/` 或 `index:skip` 占位锚点。
- 预算：必读小节合计 ≤ 12,000 字节；必读 + 按需去重引用 ≤ 10 个且合计 ≤ 36,000 字节；单个引用小节 ≤ 12,000 字节。
- 禁止用“见全文”、裸行号或模糊指代作为唯一指针；明确不读的条目用普通文字列出即可。
- 校验：`node tooling/context-check/check.mjs`（改动文件/标题/元数据后先 `node tooling/docs/build-index.mjs`，再 `check-links.mjs` 与工具测试，见 [docs-governance.md](../playbooks/docs-governance.md)）。

## 4. 证据不足时的升级

- 先看“按需”小节的触发条件是否命中；未命中不要预读。
- 仍不足才升级：先用 `find.mjs` 检索相邻/相关主题，再读单个锚点；只有锚点仍不够才扩大到相邻小节，最后才考虑整个文件。
- “明确不读”的文档/章节本次不读，除非用户明确要求；归档只用于历史追溯，不作为现状依据。
- 发现文档与代码/契约不一致：以代码、OpenAPI、迁移和真实测试结果为准，修正文档；基线数字只改 `docs/status.md`。

## 5. 代码探索与提交

- 先用 Grep/Glob 定位文件、符号或测试，再用 Read 读对应行段；不要凭空通读大文件。
- 修改前确认调用链与相关测试位置，不碰与本任务无关的代码；架构性/共享策略修复优先于局部补丁。
- `.scratch/` 是未跟踪草稿区，不提交；提交必须显式列出路径，禁止 `git add .`。