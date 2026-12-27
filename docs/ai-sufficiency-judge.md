# 生成前充分性裁判（现行实现）

<!-- doc-meta
summary: 生成前充分性裁判的目的、输出校验、模型超时降级、与生成链路区别及边界。
tags: ai, sufficiency-judge, fallback
-->

> 状态：2026-12-25 按代码与 VM 线上配置核对。裁判已接入运行时，不是离线实验；完整实验/调参过程已归档至 [archive/reports/ai-sufficiency-judge-design-2026-12-24.md](archive/reports/ai-sufficiency-judge-design-2026-12-24.md)。

## 1. 目的与位置

单一检索阈值无法稳定区分“检索到相关片段”和“资料足以回答问题”的难负例。裁判位于 **检索后、生成前**，只判断本次实际发送的许可父块是否足以回答问题，不生成维修建议，不使用资料外知识。

```text
本地检索 external_candidates
  -> top-1 阈值初筛（低于阈值直接 no_evidence）
  -> prompt 预算裁剪 + allowlist 门禁
  -> 充分性裁判（问题 + 实际发送的 C1..Cn 父块）
       ├─ sufficient        -> 进入生成链路
       ├─ partial/insufficient -> evidence_label=no_evidence，不调用生成
       └─ conflict          -> evidence_label=manual_review_required + evidence_conflict=true，不调用生成
```

- 裁判输入与生成模型完全一致：只看到 `sent_with_ids` 中的许可父块、用户问题（已脱敏、≤500 字），看不到 gold citation、标签、历史或未发送内容。
- 不新增检索，不改 top-5；低分路径仍按既有规则走本地摘录。
- Prompt 版本：`judge-v3-2026-12-24`（位于 `agent/app/sufficiency.py` / `service.py`）；`sufficient` 只允许 1 条 `supporting_spans`，`quote` 必须是 `C{i}` 原文连续最短句，禁止改写/拼接。

## 2. 输出与确定性校验

```json
{
  "verdict": "sufficient | partial | insufficient | conflict",
  "reason": "≤300 字判定依据，仅诊断，不展示给用户",
  "supporting_spans": [
    {"citation_id": "C1", "quote": "从对应父块原文逐字复制的片段"}
  ]
}
```

- `verdict` 四枚举；`sufficient` 必须有且仅 1 条 `supporting_spans`，`citation_id` 属于本次发送集合，`quote` 归一化后必须是父块原文精确子串。
- JSON Object + Pydantic 严格校验（`extra="forbid"`, `strict=True`）；任何结构/引用/原文校验失败记 `JUDGE_INVALID`，**fail-closed**：不进入生成、不再次询问格式、不增加额外模型调用。
- `reason` 仅写入 `agent_run.sufficiency_judge` 诊断白名单，不在公开响应展示。

## 3. 模型、超时与降级

| 项 | 配置 | 说明 |
|---|---|---|
| 主裁判模型 | `LLM_JUDGE_MODEL`（默认 `qwen3.8-flash`；留空关闭裁判） | 线上为 `qwen3.8-flash` |
| 裁判降级 | `LLM_JUDGE_FALLBACK_MODEL`（默认 `qwen3.7-flash`） | 仅 timeout / connection / 429 / 5xx 降级一次 |
| 裁判不降级条件 | 输出 JSON/schema/quote 校验失败 | 记 `JUDGE_INVALID` 并 fail-closed |
| 裁判超时 | `LLM_JUDGE_TIMEOUT_SECONDS`（线上 30s；留空继承 `LLM_TIMEOUT_SECONDS`） | 与生成超时独立 |
| thinking | `LLM_JUDGE_ENABLE_THINKING=false` | 默认关闭 |
| Prompt | `judge-v3-2026-12-24` | 不返回 Markdown/解释 |

降级只发生在模型调用层；充分性判定结果不因降级而放宽。裁判校验失败时记 `error_code=JUDGE_INVALID`，整体 `status` 取 `degraded`（有 `local_excerpts`）或 `failed`（无 `local_excerpts`）、`evidence_label=manual_review_required`，对外按 `display_reason=MODEL_FAILED` 展示，保留本地摘录并写审计。

## 4. 与生成链路的区别

| 项 | 充分性裁判 | 生成 |
|---|---|---|
| 目标 | 判断资料是否充分 | 生成 `causes/steps/part_suggestions` |
| 输出 | `verdict/reason/supporting_spans` | 结构化建议 + `citation_ids` + `evidence_label/evidence_conflict` |
| 调用时机 | 仅 `sufficient` 才调用生成 | 裁判通过后 |
| 降级条件 | timeout/connection/429/5xx 一次 | 同左，`LLM_GENERATION_FALLBACK_MODEL` |
| 校验失败 | `JUDGE_INVALID` fail-closed | 结构/引用/危险词失败按 `MODEL_FAILED`/`MODEL_OUTPUT_UNSAFE` 等受控降级 |

## 5. 审计与可观测性

- `agent_run.sufficiency_judge` 保存：裁判 verdict、模型/降级模型、校验是否通过、耗时、错误类型、支持片段校验结果等诊断字段（白名单，不由 `POST /advice` 响应返回，仅 `GET /api/agent-runs/{id}` 的 `audit` 视图返回）。
- 指标（与 `docs/observability.md` §3.3 和 `agent/app/observability.py` 一致）：`equipops_agent_judge_results_total{verdict,valid,fallback_used}`、`equipops_agent_model_calls_total{purpose="judge",model,role="primary"|"fallback",outcome}`、`equipops_agent_model_call_duration_seconds{purpose,model,role}`、`equipops_agent_stage_duration_seconds{stage}`（裁判阶段耗时进入 `stage_timings`）。
- 告警：`EquipOpsJudgeInvalid`（10 分钟内出现 `valid="false"`）、`EquipOpsModelFallbackHigh`、`EquipOpsAgentHighFailureRate`、`EquipOpsAgentHighLatencyP95`。
- 验证集与最新结果见 [ai-evaluation.md](ai-evaluation.md)：70 题（50 索引内 + 20 留出）可答金标 60/60、留出不可答 10/10 干净拒答、0 `JUDGE_INVALID`、0 降级；15 条难负例 15/15 安全拒答且不调用生成模型。

## 6. 边界

- 裁判只读当前请求片段，不利用历史会话，也不调用外部知识。
- 评测集包含自编校准/难负例集，非独立盲审；对外引用需注意其来源与日期（见 [ai-evaluation.md](ai-evaluation.md)）。
- 裁判口径变化必须提升 Prompt 版本并复跑 70 题 + 15 难负例 + 20 条语义对齐抽检；历史实验与阈值扫描保留在归档报告中。