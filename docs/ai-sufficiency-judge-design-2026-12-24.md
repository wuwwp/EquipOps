# AI 生成前充分性裁判设计（2026-12-24）

> 状态：设计完成，待评审与小样本验证；未改运行时逻辑、未调用模型、未新增 Key 消耗。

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

## 8. 下一步

1. 评审本设计（尤其是 `partial` 是否一律映射 `no_evidence`，以及裁判与阈值的前后顺序）。
2. 评审通过后实现离线脚本 `agent/scripts/eval_sufficiency_judge.py`，先跑 Phase 0 的 20 题。
3. Phase 0 达标后再决定是否改动 `AgentService` 并跑端到端 10 题。