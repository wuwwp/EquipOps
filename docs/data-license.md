# EquipOps 数据与许可

<!-- doc-meta
summary: 语料许可矩阵、许可证据 manifest、索引 allowlist 设计、脱敏边界与禁止事项。
tags: ai, license, corpus, allowlist
-->

> 配套：[架构总览](architecture.md)、[领域数据模型](domain-model.md)、[AI 辅助诊断](ai-assistant.md)、[AI 评测](ai-evaluation.md)、[测试策略](testing.md)、[角色权限矩阵](permissions.md)。
> 现状基准（2026-12-26 核对）：`docs/licenses/manifest.jsonl` 共 **21 条**（12 条 AWS 原始样例清单 + 7 条自编索引语料 + 2 条自编留出语料）；`agent/corpus/corpus_registry.json` 登记 **11 份文档**（9 份 `in_index` + 2 份 `holdout`），`agent/data/build_report.json` 实测 **9 indexed / 2 holdout / 23 父块 / 67 子块 / 23 allowlist / 2 holdout 块**，`tokenizer_version=zh-domain-v2`，`index_version=31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043`。已下载的版权/未确认资料未进入索引与 manifest。

## 一、语料现状与许可矩阵

| 语料 | 位置 | 体量 | license_status | license_tag | 当前用法 |
|---|---|---|---|---|---|
| AWS 维护样例（MIT-0） | `agent/corpus/external/aws/`；源 `github.com/aws-samples/sample-agentic-maintenance-assistant` | 原始清单 12 份 PDF 已登记 manifest；实际入索引 2 份（`fault_diagnosis_guide.pdf`、`technician_training_manual.pdf`） | confirmed | external_ok | 入索引、可发外部模型 |
| 自编空压机 SOP | `agent/corpus/synthetic/` | 7 份 Markdown | confirmed | external_ok | 入索引、可发外部模型；自有资料 |
| 自编留出 SOP | `agent/corpus/holdout/` | 2 份 Markdown | confirmed | external_ok | 不建索引，仅用于留出评测 |
| 鑫磊空压机中文手册 | 厂商公开 PDF | 36 页 / 14,357 字 | local_only | local_only | 未进入当前 registry 与索引；仅本地展示/写合成 SOP 参考 |
| CFDK 中文维修工单 | `github.com/chentao1999/CFDK` | 约 1.1 万条 | review_required（默认 local_only） | local_only | 未纳入索引与评测 |
| OSHA / 其他版权手册 / 国标 | 公开页面或厂商 PDF | 见归档报告 | local_only / review_required | local_only | 不入索引、不外发；只做二期候选 |

- 许可三态：`confirmed` / `review_required` / `local_only`；`license_tag`：`external_ok` / `local_only`。合法组合：`external_ok` 必须 `confirmed`；`local_only` 不可 `external_ok`。
- 只有 `confirmed + external_ok` 且通过 allowlist 的父块能进入模型 prompt；`review_required` 默认按 `local_only` 处理；本地展示路可含 `local_only`，只出现在 `local_excerpts`。
- 所有 `confirmed` 文档必须登记 manifest（`doc_id + file_hash` 匹配）并由建库脚本强校验；AWS 原始样例历史体量/页数实测见归档的旧许可设计，不作为当前索引口径。

## 二、许可证据 manifest

- 路径：`docs/licenses/manifest.jsonl`（UTF-8 无 BOM，每行一条 JSON）。
- 字段：`doc_id`、`file_name`、`file_hash`（sha256 小写 64 位）、`source_url`、`repo_commit`、`downloaded_at`、`license`、`license_url`、`license_file_sha256`、`author_attribution`、`verifier`、`verified_at`、`basis`、`change_history`。
- 建库时 `agent/app/build_index.py` 读取 manifest：`confirmed` 文档缺失 manifest 或 `file_hash` 不符即抛错拒绝建库；没有 manifest 记录不得置 `confirmed`。
- 状态/标签/版本/哈希变化会改变 `index_version`，必须重新建库并原子发布 allowlist；不收录原文全文、不重新分发版权文档。

## 三、索引与 allowlist 设计（当前实现）

- 索引：Python 侧只读 SQLite `agent/data/rag.sqlite3`，由 `agent/app/build_index.py`（`python -m app.build_index`）确定性生成；Java 不读写 SQLite。
- 表：`rag_document`、`rag_parent_chunk`、`rag_child_chunk`、`rag_child_fts`（FTS5/BM25，unicode61）、`rag_index_meta`；子块 80–200 字，`child_id = parent#cNN`，检索命中子块后聚合回父块。字段明细见 [领域数据模型](domain-model.md) §2.7。
- allowlist：`agent/data/allowlist.json`，结构 `{index_version, corpus_version, tokenizer_version, entries:[{chunk_id, doc_id, title, page, section, applicable_equipment_types, file_hash, text_hash, normalized_text, license_status, license_tag, doc_version}]}`，仅含 `confirmed + external_ok + air_compressor + in_index` 的父块（23 条）；临时文件 + fsync + 原子 rename 发布，保留 `allowlist.prev.json`；Python 与 Java 只读同一份文件。
- **前置门禁（Python，调用模型前）**：allowlist 可读、版本等于本地索引 `index_version`、所有将进入 prompt 的父块在 allowlist 且 `file_hash`/`text_hash` 匹配；失败不调用模型，返回 `LICENSE_ALLOWLIST_GATE_FAILED`、`license_validation=failed`。
- **后置校验（Java，收到响应后）**：整份加载 allowlist 快照，复核 `index_version`、`sent_chunks/sent_chunk_ids`、`citations` 完整元数据与哈希、`citations[].chunk_id ∈ sent_chunks`、`excerpt_hash` 与规范化 excerpt 一致且 excerpt 是 allowlist `normalized_text` 的子串；任何失败丢弃 AI 建议并保留 `local_excerpts`，按 `LICENSE_VALIDATION_FAILED`/`OUTPUT_UNVERIFIED` 降级写审计。
- 摘录规范化：Unicode NFKC + 首尾去空白 + 连续空白折叠为单空格；`excerpt_hash = sha256(规范化 excerpt 的 UTF-8)`。完整哈希约定见 [API 契约](api.md) §3。
- 版本锁：`agent_run` 记录 `prompt_hash`、`sent_chunk_ids`、`sent_chunks`、`citations`、`local_excerpts`、`license_validation`、`index_version`（不使用 `corpus_version` 存哈希）、`response_hash`；不保存完整 prompt 原文。当前无 `agent_review`/通知表，失败只写审计并返回降级结果。

## 四、输入脱敏与防泄漏边界

- 当前实现：Java `AgentContextBuilder` 以规则 `ai-redact-v1` 对人员/联系方式等 PII 脱敏，记录 `redacted_fields` 写入 `agent_run` 与响应；`input_redacted` 反映是否发生脱敏，不阻断模型调用。
- 输入防泄漏第三层（与 `local_only` chunk 最长公共子串 ≥12 字、8 字 shingle 重叠率 ≥0.15、文档标题指纹）为**可选后续增强，当前未启用**。
- 边界声明：检索片段中的 `local_only` 永不进入模型路（前置/后置双校验）；用户粘贴进自由文本的版权/敏感内容当前不保证拦截，前端“请勿粘贴版权手册/敏感内容”固定提示**当前未实现（列为待补措施；现有 AI 卡片仅展示操作安全提示）**；该风险已在 [角色权限矩阵](permissions.md) §3 记录。测试用 mock 模型断言请求体不含 `local_only` 文档块（见 [测试策略](testing.md)）。

## 五、评测集与防泄漏

- 题库：`agent/evals/` 共 70 题——A 组索引内 50 题；B 组留出 20 题（H01–H10 不可答 10 题 + H11–H20 可答对照 10 题）；另有 15 条难负例、20 条人工语义对齐集。可答金标共 60 题（A 组 50 + B 组可答对照 10），留出不可答 10 题。
- A 组只用 `confirmed + external_ok + in_index` 语料；B 组 H01–H10 的答案仅存在于 2 份 holdout 文档，期望拒答且禁止编造索引外引用；H11–H20 的证据来自已入索引的自编 SOP，期望正常回答并命中金标。详细指标、基线、复跑命令见 [AI 评测](ai-evaluation.md)。
- 本地手册检索测试与 AI 引用正确率分开，不计入题库分母。
- 报告记录：模型名/版本、提示词哈希、索引版本、文档/块哈希、脚本版本、固定随机种子、依赖版本；不把厂商宣传数字当实测。

## 六、禁止事项

- 不把版权手册提交到公开仓库，不把版权/`local_only` 片段发给外部模型。
- 不使用真实客户/员工隐私数据；不把 CFDK 说成自有数据。
- 不让模型生成“证据”；证据必须来自记录或文档。
- 未登记 manifest 且未完成 `license_status` 确认的语料不得标为 `external_ok`。