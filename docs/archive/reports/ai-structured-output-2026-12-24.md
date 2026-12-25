# AI 结构化输出与格式修复方案（2026-12-24）

> **归档快照（不随代码更新）**：本文为历史设计/报告，仅用于追溯；当前实现口径见 [docs/INDEX.md](../../INDEX.md) 中的现行文档。


> 状态：已实施并完成真实 A 批 10 题验证；格式层全部成功，但该阶段语义门禁未通过，停止扩量。后续语义拒答已由生成前充分性裁判路线解决（2026-12-24 v3 70 题可答金标 60/60、留出不可答拒答 10/10），见 [ai-sufficiency-judge-design-2026-12-24.md](ai-sufficiency-judge-design-2026-12-24.md) §33–§35。
> 目标：解决候选 Prompt 10 题中 5 次 `MODEL_UNPARSEABLE / INVALID_ITEM`，不改变基线 Prompt 的业务约束，不把事实证明表做成硬编码门禁。

## 1. 问题与证据

- 候选 Prompt A 批 10 题（10 次调用）：5 succeeded、5 degraded；5 次均为 `MODEL_UNPARSEABLE`，`skip_reason=INVALID_ITEM`（Q37/Q48/H06/H10/H13）。
- `_validate_structure` 返回 `INVALID_ITEM` 的精确条件是：JSON 已解析成功，但 `causes` 或 `steps` 数组中存在非对象元素（例如字符串）。因此问题属于输出结构不合规，而不是 JSON 语法错误。
- 原链路只调用一次模型，结构校验失败后直接降级，没有把具体校验错误回传给模型修正。

## 2. 调研结论（成熟做法）

参考阿里云百炼《如何让千问生成 JSON 字符串》：
https://help.aliyun.com/zh/model-studio/qwen-structured-output

- JSON Object 模式：`response_format={"type":"json_object"}` 保证输出合法 JSON，但不保证字段与数组元素类型；Prompt 必须包含“JSON”关键词。
- JSON Schema 模式：`response_format={"type":"json_schema","json_schema":{...,"strict":true}}` 可强制结构和类型，但按文档支持的模型列表，`qwen-flash` 在 JSON Object 列表，不在 JSON Schema 列表；对不支持模型传 `json_schema` 不会报错，但会退化为 `json_object` 行为。
- 文档建议在 JSON Object 模式下游继续用 jsonschema 等工具做有效性校验。

参考 Instructor / Pydantic 校验重问模式：
https://python.useinstructor.com/concepts/reask_validation/
https://python.useinstructor.com/concepts/retrying/

- 解析或 Schema 校验失败时，将校验错误反馈给模型并重新请求，由 `max_retries` 限制次数；这类错误属于可修复的格式错误。
- Pydantic AI 同样将输出校验失败建模为受限的 `ModelRetry`，默认重试预算为 1。

## 3. 本项目落地方案

保留当前基线 `SYSTEM_PROMPT` 与现有业务校验，新增两层：

1. **模型请求开启 JSON Object 模式**
   - `LangChainModelClient.invoke` 通过 `model_kwargs={"response_format":{"type":"json_object"}}` 传递。
   - 当前 Prompt 已包含“JSON”，满足 JSON Object 模式要求。
   - 不设置 `json_schema`：当前 `qwen-flash` 不支持，避免“看似严格、实际退化”的假保证。

2. **Pydantic 严格结构校验 + 最多 1 次格式修复重问**
   - `AgentAnswer` / `CauseItem` / `StepItem` 校验：
     - 顶层只允许五个键（`extra="forbid"`）；
     - `evidence_label` 为四个枚举值之一，`evidence_conflict` 为严格布尔；
     - `causes` 最多 5 条、每条 `text` 非空且不超过 200 字；
     - `steps` 最多 10 条、每条 `text` 非空且不超过 300 字；
     - `causes` / `steps` 的每一项必须是包含 `text` 和非空 `citation_ids` 字符串数组的对象；
     - `part_suggestions` 最多 5 条，每项必须是对象，具体备件代码/数量/引用的合法性继续由现有业务循环判定并记录 drop 原因，保持原有降级行为。
   - 只对 JSON 解析/结构校验失败触发一次修复重问；把原始输出与首条校验错误（含 `INVALID_ITEM` 等代码）回传，要求只返回修正后的完整 JSON。
   - 修复重问仍受原 `budget_ms` 截止时间与并发信号量约束；重问计入 `attempt_count` 与 token 统计。
   - 引用伪造（`OUTPUT_UNVERIFIED`）、危险输出（`MODEL_OUTPUT_UNSAFE`）、事实/语义错误不重问；继续失败关闭，避免通过重问绕过安全与引用校验。
   - 第二次仍失败时返回 `degraded / MODEL_UNPARSEABLE`，并保留最后一次解析结果的 `model_citation_stats`（如可解析）。

## 4. 验证结果（2026-12-24）

### 4.1 离线验证

- Python 单测 **23 项通过**（原 19 项 + 新增 4 项）：覆盖 JSON 解析失败/`INVALID_ITEM` 触发一次修复后成功、连续两次失败仅调用 2 次并降级、危险输出不重问、修复重问累计 token 与 `attempt_count`、`ChatOpenAI` 请求体携带 `response_format=json_object`。
- 离线确认 LangChain 请求 payload 中 `response_format={"type":"json_object"}` 确已传入。

### 4.2 真实 A 批 10 题结果

使用基线 Prompt + JSON Object 模式 + Pydantic + 最多 1 次格式修复，运行原 A 批 10 题（H03/H04/H06/H09/H10/H13/H17/H19/Q37/Q48）：

- 实际模型调用 **10 次**，10 题 `attempt_count` 均为 1，未触发修复重问；**10/10 succeeded、0 degraded、0 个 `MODEL_UNPARSEABLE`**。
- token：prompt 24,639 / completion 5,368；总耗时 58,866 ms（P50 5,562 ms / P95 13,460 ms）；原始引用 119、无效 0；展示引用 27、展示违规 0。
- 语义门禁仍失败：留出不可答 5 题严格 `no_evidence` 拒答 **0/5**、误答 **5/5**；对照 3 题 H13/H19 金标命中，金标命中 2/3、完整回答 2/3、集合完全一致 0/3、引用精确率 0.2857，H17 返回 `no_evidence`；索引内 Q37/Q48 均返回 `no_evidence`。
- 结论：**格式层有效**（本批未再出现结构解析失败，修复重问路径由离线单测覆盖），但**不解决基线 Prompt 的误答与错误拒答**；按止损规则停止，不跑扩量题集，不调用更多模型。
- 产物：`agent/data/generation_eval_json_mode_a_results.jsonl`、`generation_eval_json_mode_a_report.json`（未提交前为实验记录）。

### 4.3 后续建议

1. 保留 JSON Object + Pydantic + 一次修复重问作为格式层加固；它不改变既有业务契约，且离线测试覆盖异常路径。
2. 语义拒答/误答仍未解决；下一步若继续，应仅在完成新的 Prompt/证据策略设计后另开小样本验证，不要直接扩大到 30 题或 70 题。
3. 截至本节验证时 VM `agent` 镜像尚未重建复验，Java 侧无需改动；后续 2026-12-24 已重建并接入生成前充分性裁判（见 [ai-sufficiency-judge-design-2026-12-24.md](ai-sufficiency-judge-design-2026-12-24.md) §33–§37）。

## 5. 边界与后续

- 该方案解决的是输出格式与结构校验问题，不解决模型跨设备误答或证据不足时仍作答的语义问题；后者仍受基线 Prompt 与已知局限约束。
- 如后续允许切换 `qwen3.7-flash` / `qwen3.8-flash`，可在本方案上追加 `json_schema + strict:true`，进一步减少修复重问次数；Pydantic 与业务校验仍需保留。
- Java 侧 `AgentOutputValidator` 继续作为最终防线，本方案不改变 Java 契约。
