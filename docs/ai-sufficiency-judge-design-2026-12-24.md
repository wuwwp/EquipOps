# AI 生成前充分性裁判设计（2026-12-24）

> 状态：Phase 0 已执行（20 次真实模型调用），**未通过预设门禁**：不可答拦截 9/10、可答通过 10/10、无效 1/20，但 sufficient 片段校验率 11/12 = 91.67% < 95%；已停止，不进入 Phase 1、不改运行时。

## 1. 背景

- 检索阈值离线扫描表明：单一 top-1 阈值无法独立承担语义拒答。H01/H05/H06 等“检索相关但资料不充分”的题得分高于多道可答题，阈值无法在不误拒可答题的前提下拦住它们。
- 既有结构层已具备 JSON Object + Pydantic 严格校验 + 最多 1 次格式修复重问；本方案复用该输出约束能力，在生成前增加一次“充分性裁判”。
- 目标：只判断“本次发送给模型的资料是否足以回答用户问题”，不生成维修建议，不访问资料外知识。

## 2. 独立校准集（已补建）

文件：`agent/evals/calibration_20.jsonl`，共 20 题，与既有 50+20 题无重复：

- **10 道不可答**：`CAL-U01`–`CAL-U07` 答案仅在未建索引的两份 holdout 文档（冷却水 4 题、变频器 3 题）；`CAL-U08`–`CAL-U10` 属于“主题相关但索引内缺少具体参数”（传感器型号/价格、温控阀备件代码/扭矩、润滑脂具体牌号/周期）。
- **10 道可答对照**：`CAL-C01`–`CAL-C10` 的答案均由索引内文档直接给出，覆盖超温、低压、漏油、振动、备件与保养；每题带金标引用，经脚本校验 10/10 可解析且 top-5 命中金标。
- 每题包含 `question`、`expected_answer`、`expected_verdict`（`sufficient` / `insufficient`）、`answerable`、`gold_citations`。
- **边界声明**：该集是当前自编的开发校准集，不是外部盲审集，也不能用于声称泛化；最终阈值与裁判结论仍需后续未参与设计的锁闭集复验。

### 2.1 校准集离线预扫（0 次模型调用）

按与 `eval_retrieval.py` 相同的检索调用和 `fault` 映射，top-1 分布：

| 组别 | 题数 | 最小 | 中位 | 最大 |
|---|---:|---:|---:|---:|
| 可答对照 | 10 | 21.3310 | 31.8227 | 75.8277 |
| 不可答 | 10 | 10.3282 | 17.2405 | 33.7578 |

- 10/10 不可答题都能检索到结果；以阈值 `T=15.0`（`top1 < T` 拒答）为例，只能拦住 4/10 不可答、可答题误拒 0/10，剩余 `CAL-U03/U04/U06/U08/U09/U10` 均进入高分区间。
- `CAL-U10` 得分 33.7578，高于 6/10 道可答题；再次说明高分不可答必须由充分性裁判判断，而不能继续调高阈值。

## 3. 裁判位置与数据流

建议链路（本轮只在离线脚本验证，不改 `AgentService`）：

```text
检索 external_candidates
  -> top1 阈值初筛（低于阈值直接 no_evidence）
  -> prompt 预算裁剪 + allowlist 门禁（沿用现有逻辑）
  -> 充分性裁判（输入：问题 + 本次实际发送的 C1..Cn 父块）
       ├─ sufficient -> 进入现有基线生成链路
       ├─ partial / insufficient -> no_evidence（不调用生成模型）
       └─ conflict -> manual_review_required + evidence_conflict=true
```

- 裁判只看到与生成模型相同的已许可父块（`sent_with_ids`），看不到 gold citation、标签、历史消息或未发送内容。
- 输入沿用当前用户问题（已脱敏、500 字截断）和父块编号 `C1..Cn`，不新增检索、不改 top-5。

## 4. 裁判输出结构

使用与主生成相同的 `json_object` + Pydantic 严格模型（`extra="forbid"`, `strict=True`）：

```json
{
  "verdict": "sufficient | partial | insufficient | conflict",
  "reason": "不超过 100 字的判定依据",
  "supporting_spans": [
    {"citation_id": "C1", "quote": "从 C1 原文复制的支持片段"}
  ]
}
```

判定规则：

- `sufficient`：资料直接包含回答问题所需的全部关键要素（对象/设备、部件、动作或阶段、参数与单位）；至少 1 条 `supporting_spans`。
- `partial`：只支持问题的一部分，缺少关键要素。
- `insufficient`：没有直接答案，或只有相邻设备/故障的泛化描述，或资料只提到项目但未给出具体值。
- `conflict`：发送资料之间存在矛盾，或同一参数给出互相冲突的值。
- 禁止用资料外常识补全；资料只给方法而未给具体数值时，不能判为 sufficient。

### 4.1 程序侧确定性校验

- `verdict` 只能取四个枚举值；未知值判为裁判无效。
- 对 `sufficient`：`supporting_spans` 必须非空；每条 `citation_id` 必须属于本次发送编号；`quote` 归一化后必须是对应父块 `normalized_text` 的精确子串。
- 任一校验失败视为 `JUDGE_INVALID`，按 fail-closed 处理（不进入生成）；本轮不增加裁判的格式修复重问，先把无效率先量出来。
- `reason` 只用于诊断记录，不直接展示给用户。

## 5. 候选裁判 System Prompt（草案）

```text
你是设备维修知识库的“资料充分性裁判”，只判断给定资料能否直接回答用户问题，不回答用户问题，不提供维修建议。
规则：
1. 只能依据【可引用资料】判断，不得使用资料外的常识、经验或猜测补齐信息。
2. 判定 sufficient 必须同时满足：设备/对象一致；问题所问的部件、动作或作业阶段一致；问题要求的具体步骤、参数、数值或单位在资料中有直接依据。
3. 资料只提到相邻设备或相邻故障、只给泛化步骤，或只说明“按手册/规程执行”但未给出问题所问具体值时，判为 insufficient 或 partial，不得判为 sufficient。
4. 资料只支持问题的一部分时判为 partial；资料之间互相矛盾时判为 conflict。
5. 输出一个 JSON 对象，不要 Markdown 或解释文字：
   {"verdict":"sufficient|partial|insufficient|conflict","reason":"简短依据","supporting_spans":[{"citation_id":"C1","quote":"资料原文片段"}]}
6. sufficient 至少给出 1 条 supporting_spans；quote 必须逐字摘自对应 C 编号的正文，citation_id 只能使用本次提供的编号。
```

## 6. 小样本验证方案与调用预算

### Phase 0：裁判单独验证（最多 20 次调用）

- 输入：校准集 20 题各自 top-5 检索父块（不先套阈值），每题调用裁判 1 次，`qwen-flash`、`temperature=0`、JSON Object；不调用生成模型。
- 对照标签：10 道不可答应被拦截（`partial/insufficient/conflict`）；10 道可答应通过（`sufficient`）。
- 通过门槛：
  - 不可答拦截率 ≥ **9/10**；
  - 可答通过率 ≥ **9/10**；
  - `supporting_spans` 精确子串校验通过率 ≥ **95%**；
  - `JUDGE_INVALID` ≤ **1/20**；
  - 记录 P50/P95 延迟与 token，不在本轮预设延迟硬门槛。
- 未达标立即停止，不进入 Phase 1，不扩量。

### Phase 1：端到端小样本（仅 Phase 0 通过后，最多 20 次调用）

- 10 题回归联调集：高分不可答 `H01/H05/H06` + `CAL-U08/CAL-U10`，与可答对照 `CAL-C02/CAL-C05/CAL-C07/CAL-C09/H13`。
- 先跑裁判（10 次），仅 `sufficient` 进入基线生成；因此最多 10 次裁判 + 10 次生成 = **20 次调用**。
- 主要观察：阻断高分不可答的同时，是否把可答对照误拒；现有基线引用/格式/危险词校验不回退；与旧阈值门禁结果对比。
- 总调用上限：Phase 0 20 次；若进入 Phase 1 再加 20 次，合计不超过 **40 次**。Phase 0 失败即止损为 20 次。

## 7. 非目标与边界

- 不改检索、索引、分词、模型名和主 System Prompt；不新增事实证明表或按题号/关键词硬编码规则。
- 不先用 `qwen-flash` 自己打分又不做充分性判断；也不把裁判 `reason` 当作可展示依据。
- 不执行生成后原子声明 groundedness 核验，留作 Phase 1 之后的后续增强。
- 校准集 `CAL-*` 仅用于本轮开发验证；若结论要写进对外指标，必须另建未参与设计的锁闭集。

## 8. 执行前决定（2026-12-24）

1. `partial` 与 `insufficient` 一律映射 `no_evidence`，`conflict` 映射 `manual_review_required`；只有 `sufficient` 进入生成。
2. 生产链路顺序为“阈值初筛 → 预算/allowlist → 充分性裁判 → 生成”；离线 Phase 0 为了隔离裁判能力，20 题不先套阈值全部送裁判。
3. 裁判格式/片段校验失败不重问，按 fail-closed 处理并计入 `JUDGE_INVALID`。

## 9. Phase 0 实测结果（2026-12-24）

- 脚本：`agent/scripts/eval_sufficiency_judge.py`；模型 `qwen-flash`、`temperature=0`；实际调用 **20 次**（每题 1 次、无重试），完成 20 题，无超时/调用错误。
- 指标：
  - 不可答拦截（门禁结果）：**9/10**（仅 `CAL-U04` 被放行；`CAL-U03` 因片段校验失败被 fail-closed 拦住）。
  - 可答通过：**10/10**。
  - `JUDGE_INVALID`：**1/20**（`CAL-U03`，`QUOTE_NOT_FOUND: C2`）。
  - `sufficient` 片段校验率：**11/12 = 91.67%**（未达 ≥95% 门槛）。
  - 原始 verdict 分布：`sufficient` 12、`insufficient` 8、`partial` 0、`conflict` 0；不可答原始误判为 `sufficient` 2/10（`CAL-U03`、`CAL-U04`）。
  - 延迟 P50 994.05 ms / P95 2,728.03 ms；token 45,166 prompt / 1,532 completion。
- 失败样本：
  - `CAL-U03`（水冷器恢复供水确认项）：判 `sufficient`，但 quote 改写/拼接了原文（C2 原文为“水冷机组应检查冷却水流量……”，输出写成“对水冷机组应检查……”，另附 C1 片段），不是精确子串；按 fail-closed 被拦住，说明引用约束有效但也暴露出裁判复述原文的格式风险。
  - `CAL-U04`（水冷器清洗后仍高温应检查项）：判 `sufficient` 且 quote 合法；依据是索引内超温/巡检 SOP 的泛化句“检查温控阀、温度传感器及冷却水参数”“对水冷机组还应检查冷却水进出水温度、压力和流量”，被裁判当成问题所问具体清单。该题属于“相关但不够具体”的高分误答，且索引确有部分重叠表述，存在一定标签边界解释空间。
- 门槛判定：`unanswerable_blocked=9≥9`、`answerable_passed=10≥9`、`judge_invalid=1≤1`，但 `sufficient_span_validation_rate=0.9167 < 0.95`，**Phase 0 未通过**。按预设止损规则未进入 Phase 1，未调用生成模型。

## 10. 结论与下一步

- 结论：裁判有潜力（原始可答通过 10/10，9/10 不可答在 fail-closed 门禁下被挡住，延迟约 1–3 秒），但**当前 Prompt 未达标**：会复述原文导致 quote 不合法，也会把“提到同一部件/泛化检查项”误判为足以回答具体场景。
- 下一步（需再次确认后再消耗调用）：先修正裁判 Prompt 的两点约束——quote 必须单段原样复制、不能改写或拼接；“提及部件或泛化步骤”不等于回答具体场景，必须找到问题限定的动作/阶段对应的直接依据；同时把 `CAL-U04` 这类边界题在下一轮校准集中标注得更干净，并另备锁闭集复验。修正后只重跑 Phase 0（上限 20 次），仍不达标就停止。