# Playbook：文档治理与渐进披露

<!-- doc-meta
summary: 新增/删除/修改/合并/拆分/归档文档、重建索引、校验锚点与 Context Pack 预算、按写作检查清单写文档或执行语义审计时读本文。
tags: playbook, docs, governance, index, progressive-disclosure, archive, semantic-audit, writing-checklist
owner: EquipOps 维护者
reviewed: 2026-12-27
-->

## 适用任务

文档增删改与合并拆分、归档历史内容、更新 `AGENTS.md`/README/Playbook、重建索引/检索、处理文档校验失败。

## Context Pack

### 必读

- `docs/agents/progressive-disclosure.md#1. 三层渐进披露`
- `docs/agents/progressive-disclosure.md#3. Context Pack 预算与校验`
- `docs/agents/issue-tracker.md#1. 现行规则`
- `docs/agents/domain.md#1. 当前文档入口与单一事实源`

### 按需

- `docs/agents/progressive-disclosure.md#4. 证据不足时的升级`
- `docs/agents/progressive-disclosure.md#5. 代码探索与提交`
- `docs/agents/issue-tracker.md#3. Wayfinding 操作`
- `docs/agents/domain.md#3. 使用术语与标注冲突`

### 明确不读

- `docs/archive/` 归档正文（仅在用户要求追溯历史时读；不要修改其原始结论）。
- `.scratch/` 历史 Context Pack（未跟踪草稿，不纳入校验）。
- AI 评测、前端页面、业务领域等非文档主题。

## 执行要点

- **三层结构**：根 `AGENTS.md` 只放硬规则 + 路由，路径级 `AGENTS.md` 只放目录专属补充规则；`docs/playbooks/*.md` 放任务协议与 Context Pack；现行参考文档放事实。不要再把运行手册塞回 `AGENTS.md`。
- **单一事实源**：全局状态/契约与测试基线只写 `docs/status.md`；其他文档引用链接，不复制数字。
- **元数据**：非归档文档（含 `docs/agents/`、`docs/playbooks/`、`docs/AGENTS.md`；仓库根与 `docs/` 之外的路径级 `AGENTS.md` 不要求）H1 后必须写：
  `<!-- doc-meta` / `summary: ...` / `tags: tag1, tag2` / `-->`；归档与 `docs/archive/README.md` 豁免。长期维护的现行文档补 `owner`（个人项目可写项目维护者）与 `reviewed: YYYY-MM-DD`；脚本只强制校验 `summary` 与 `tags`，`owner`/`reviewed` 由语义审计核验，`reviewed` 必须来自实际复核，不能只改日期。存量文档在下一次实质修改或审计时补齐，不做无复核依据的批量改日期。
- **无历史占位**：现行文档不得保留 index:skip 兼容占位标记；旧标题/旧路径通过归档说明或普通说明处理，不伪造现行标题。
- **拆分阈值**：被引用的 H2/H3/H4 锚点小节（按读到下一个同级或更高级标题计算）≤ 12,000 字节，优先引用叶子小节；超过就拆分文档或用导航移出。每个 Playbook 必读 ≤ 12,000B、必读+按需去重引用 ≤ 10 个且 ≤ 36,000B；每个必读/按需 bullet 至少 1 个 `path#Heading`，禁止“见全文”或裸行号作唯一指针。
- **归档**：历史设计/审计/验收移到 `docs/archive/` 对应子目录，补归档头与 `docs/archive/README.md` 登记；现行文档移除历史主体并留归档链接；归档内相对链接需按新位置修正。
- **工具**：`find.mjs` 查文档，`INDEX.md` 仅人读/`index.json` 仅脚本读；`.scratch/` 不提交；提交显式 `git add` 路径。

## 语义审计

`context-check` 只校验结构，不能发现过期、重复或互相矛盾的内容。以下情况必须做一次语义审计：

- 版本收口前至少执行一次；
- 重构文档体系、批量增删改或归档文档后；
- 修改全局基线、契约数量、测试命令或重要业务规则后；
- 发现两个现行文档对同一事实说法不一致时。

检查清单：

- 根 `AGENTS.md` 与路径级 `AGENTS.md` 是否仍只放常驻规则/路由，有无膨胀或与 Playbook 重复。
- 同一基线、契约数量、状态是否只写在 `docs/status.md`，其他文档只链接；测试命令以 `docs/testing.md` 为准、文档校验命令以本 Playbook 为准、部署命令以 `docs/deployment.md` 为准。
- 日期、命令、路径、权限码/错误码数量、环境说明是否与代码、OpenAPI、迁移及真实测试结果一致。
- 长期维护的现行文档是否有明确 `owner`，`reviewed` 是否反映实际复核；过期或废弃文档是否已更新、废弃或归档。
- 各 Playbook 的必读/按需分级是否仍覆盖任务所需，有无过期或互相矛盾的规则。
- 归档文档是否只作历史追溯，未被现行文档当作现状依据。

审计发现的问题应同步修正，并在当次提交说明或 `docs/archive/reports/` 归档报告中记录结论；归档报告按 `docs/archive/README.md` 规则登记。

## 写作检查清单

新增或修改现行文档前，逐项确认：

- **定位**：一篇文章只讲一个主题，明确是现行规范、后续设计/设计基线还是历史归档；开头写清用途、适用范围与结论，不把背景铺陈当正文。
- **分层**：按“执行要点·三层结构”放置内容；同一规则只保留一个权威位置，其他文档只链接或指明来源，不复制规则和数字。多层 `AGENTS.md` 规则冲突时以最近者为准，并显式消除矛盾。
- **元数据**：非归档文档在 H1 后写 `doc-meta` 的 `summary` 与 `tags`（仓库根及 `docs/` 之外的路径级 `AGENTS.md`、归档与 `docs/archive/README.md` 豁免），让检索能按主题命中；长期维护的现行文档补 `owner` 与 `reviewed` 日期（个人项目 `owner` 可写项目维护者，`reviewed` 必须来自实际复核）；标题用稳定、具体的主题名，优先拆成叶子小节。
- **单一事实源**：全局状态、基线、契约数量只写 `docs/status.md`；测试命令以 `docs/testing.md` 为准，文档校验命令以本 Playbook 为准，部署命令以 `docs/deployment.md` 为准。
- **可执行**：写准确命令、路径、状态条件、错误码与验证步骤；只写代码里不易看出的约束、决策和坑，不重复抄代码或通用语言知识。
- **讲清边界**：写明适用与不适用、未实现能力；不把后续设计、计划或历史报告写成现状；归档只作历史追溯。
- **控制规模**：按“执行要点·拆分阈值”控制在 12,000 字节与引用上限内；Playbook 必读/按需条目使用 `path#Heading`，明确不读用普通文字；不把“最小充分上下文”当作结论或指标名，不承诺 token 数或任务正确率，用可复现的必读文档字节数作代理指标。
- **验证收口**：改完运行本 Playbook 的“验证”命令；结构校验通过不等于语义正确，仍需按“语义审计”检查过期、重复与冲突；改规则后用干净上下文抽 1 个代表性任务，记录是否按新规则执行、是否漏读关键事实，结论写入当次提交说明或 `docs/archive/reports/` 归档报告。

## 验证

```powershell
# 顺序：先重建索引，再检查链接、工具回归、Context Pack 与契约
node tooling/docs/build-index.mjs
node tooling/docs/check-links.mjs
node --test tooling/docs/tools.test.mjs
node tooling/context-check/check.mjs
node tooling/contract-check/check.mjs
git diff --check
```

- 只校验索引是否过期可运行 `node tooling/docs/build-index.mjs --check`。
- 提交前用 `git status --short` 确认没有把 `.scratch/` 或生成缓存加进暂存区；文档检查通过后再按需跑业务测试。