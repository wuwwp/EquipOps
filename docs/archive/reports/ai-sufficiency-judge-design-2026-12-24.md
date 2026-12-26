# AI 生成前充分性裁判设计（2026-12-24）

> **归档快照（不随代码更新）**：本文为历史设计/报告，仅用于追溯；当前实现口径见 [docs/INDEX.md](../../INDEX.md) 中的现行文档。


> 状态（2026-12-25 更新）：已接入运行时并完成 VM 部署与真实复验。生成模型 `qwen3.8-flash`（调用异常降级一次 `qwen3.7-flash`），裁判主 `qwen3.8-flash`、调用异常降级一次 `qwen3.7-flash`；JSON/schema/quote 校验失败按 `JUDGE_INVALID` fail-closed；生成/裁判独立超时（VM 45s/30s）且关闭 thinking。最终 v3 评测 70 题：可答金标 **60/60**、留出不可答干净拒答 **10/10**、0 `JUDGE_INVALID`/0 降级、130 次调用、P50 5.384s/P95 8.431s（§33–§35）；2026-12-25 已按切换后线上配置（生成/裁判 `qwen3.8-flash`、裁判降级 `qwen3.7-flash`、生成 45s 超时；评测 arm 仍显式关闭生成降级）复跑 70 题，结果同为可答金标 **60/60**、留出不可答干净拒答 **10/10**、0 `JUDGE_INVALID`/0 降级、130 次调用（P50 5.615s/P95 8.529s）；VM 生成模型切换、生成端降级、真实强制降级注入（run #25/#26）与 70 题复跑见 §38；真实 VM 故障注入、连接失败修复、DNS 缓存配置与演示库清理见 §36–§37。当前测试基线 Python **51**、后端本机 **434 tests / 0 failures / 0 errors / 84 skipped**。Phase 0 早期 `qwen-flash` / `qwen3.7-plus` 校准、锁闭集与历史迭代详见 §1–§32。

## 1. 背景

- 检索阈值离线扫描表明：单一 top-1 阈值无法独立承担语义拒答。H01/H05/H06 等“检索相关但资料不充分”的题得分高于多道可答题，阈值无法在不误拒可答题的前提下拦住它们。
- 既有结构层已具备 JSON Object + Pydantic 严格校验 + 最多 1 次格式修复重问；本方案复用该输出约束能力，在生成前增加一次“充分性裁判”。
- 目标：只判断“本次发送给模型的资料是否足以回答用户问题”，不生成维修建议，不访问资料外知识。

## 2. 独立校准集（已补建）

文件：`agent/evals/calibration_20.jsonl`，共 20 题，与既有 50+20 题无重复：

- **10 道不可答**：`CAL-U01`–`CAL-U07` 答案仅在未建索引的两份 holdout 文档（冷却水 4 题、变频器 3 题）；`CAL-U08`–`CAL-U10` 属于“主题相关但索引内缺少具体参数”（传感器型号/价格、温控阀备件代码/扭矩、润滑脂具体牌号/周期）。
- **10 道可答对照**：`CAL-C01`–`CAL-C10` 的答案均由索引内文档直接给出，覆盖超温、低压、漏油、振动、备件与保养；每题带金标引用，经脚本校验 10/10 可解析且 top-5 命中金标。
- 每题包含 `question`、`expected_answer`、`expected_verdict`（`sufficient` / `insufficient`）、`answerable`、`gold_citations`。
- **边界声明**：该集（v1）是当前自编的开发校准集，不是外部盲审集；第一轮失败后另建 `agent/evals/calibration_20_v2.jsonl`（20 道全新题，与 50+20 及 v1 无重复：10 道不可答 = 冷却水/变频器 holdout 独有细节 8 题 + 索引缺具体参数 2 题；10 道可答对照，离线校验 top-5 金标命中 10/10），用于第二轮验证。若要声称泛化，仍需未参与设计的锁闭集复验。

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
  "reason": "不超过 300 字的判定依据",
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

## 5. 当前裁判 System Prompt（`judge-v3-2026-12-24`）

```text
你是设备维修知识库的“资料充分性裁判”，只判断给定资料能否直接回答用户问题，不回答用户问题，不提供维修建议。
判定规则：
1. 只能依据【可引用资料】判断，不得使用资料外的常识、经验或猜测补齐信息。
2. 必须同时满足以下条件才可判 sufficient：
   - 设备/对象一致；
   - 资料直接覆盖问题所问的具体部件、动作或作业阶段，而不是只提到同一设备或相邻故障；
   - 问题限定的场景和条件（例如“某处理之后”“恢复运行后”“除了某部件之外”）在资料中有直接对应依据；
   - 问题要求的步骤、检查项、参数、数值或单位在资料中完整给出，不能只覆盖其中一部分。
3. 以下情况不得判 sufficient，应判 partial 或 insufficient：
   - 资料只给泛化步骤、通用巡检项或相邻故障步骤，没有回答问题的具体场景或限定条件；
   - 资料只提到问题中的部分部件或关键词，但没有给出问题所问的动作、检查项或结论；
   - 只能靠常识、推断或补全清单才能回答。
   资料只支持问题的一部分时判 partial；完全未覆盖或只能泛化回答时判 insufficient。
4. 资料之间互相矛盾时判 conflict。
5. 输出一个 JSON 对象，不要 Markdown 或解释文字：
{"verdict":"sufficient|partial|insufficient|conflict","reason":"简短依据","supporting_spans":[{"citation_id":"C1","quote":"资料原文短句"}]}
6. sufficient 必须且只能给出 1 条 supporting_spans；非 sufficient 可返回空数组。
7. quote 必须从对应 citation_id 的正文中逐字、连续复制一个最短完整句子：不得改写、概括、增删字词、跨句拼接或使用省略号；保持原文标点；只复制直接支持结论的那一句，不要返回多条证据。citation_id 只能使用本次提供的编号。
```

> 第一轮（v1 Prompt）未约束“改写/拼接”和“场景条件逐项对应”，实测出现 `QUOTE_NOT_FOUND` 与泛化步骤误放行，已由 v2 替换；v2 实测结果保留在 §9、§30、§31。第三轮（v3 Prompt）进一步限制 `sufficient` 只返回 1 条最短逐字片段，减少多条/拼接引用导致的偶发 `QUOTE_NOT_FOUND`。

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

## 9. Phase 0 v1 实测结果（旧校准集，2026-12-24）

- 脚本：`agent/scripts/eval_sufficiency_judge.py`（提交 `6a3def7` 版本）；模型 `qwen-flash`、`temperature=0`；实际调用 **20 次**（每题 1 次、无重试），完成 20 题，无超时/调用错误。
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

## 10. 第一轮结论与止损决定

- 结论：裁判有潜力（原始可答通过 10/10，9/10 不可答在 fail-closed 门禁下被挡住，延迟约 1–3 秒），但 v1 Prompt 未达标：会复述原文导致 quote 不合法，也会把“提到同一部件/泛化检查项”误判为足以回答具体场景。
- 止损决定：按预设规则未进入 Phase 1、未调用生成模型；在用户确认后仅做一轮 Prompt 修正 + 新校准集复验，上限 20 次调用。

## 11. Phase 0 v2 实测结果（新校准集，2026-12-24）

- 输入与脚本：`agent/evals/calibration_20_v2.jsonl`（20 道全新题，与 50+20 及 v1 无重复）；脚本 `agent/scripts/eval_sufficiency_judge.py`、`judge_prompt_version=judge-v2-2026-12-24`；模型 `qwen-flash`、`temperature=0`；实际调用 **20 次**（每题 1 次、无重试），无调用错误。
- 指标：
  - 不可答拦截（门禁结果）：**6/10**（未达 ≥9/10；误放行 `CAL2-U02/U05/U07/U08`）。
  - 可答通过：**10/10**；`answerable_blocked_ids=[]`。
  - `JUDGE_INVALID`：**0/20**；`sufficient` 片段校验率：**14/14 = 100%**（v1 的引用精度问题已消除）。
  - 原始 verdict 分布：`sufficient` 14、`insufficient` 6、`partial` 0、`conflict` 0。
  - 延迟 P50 920.65 ms / P95 2,011.17 ms；token 48,020 prompt / 1,464 completion。
- 失败样本（均为模型在“相关检索结果”上过度放行，quote 均逐字合法）：
  - `CAL2-U02`：问“冷却水温度升高、流量下降或换热器端差增大时应检查什么”，holdout 答案为“检查水质和过滤器”；裁判引用索引内“水冷机组应检查冷却水流量、进水温度和结垢情况……”判 sufficient，把通用冷却水检查当成具体答案。
  - `CAL2-U05`：问“水冷器清洗后点动运行并逐步加载时应观察哪两项变化”，holdout 答案为“排气温度和水温变化”；裁判引用“再逐步加载并连续观察 30 分钟……”判 sufficient，忽略资料只写了排气温度/油温、没有“水温”。
  - `CAL2-U07`：问“检查变频器电控柜散热风扇和风道应判断哪些堵塞或异常”，裁判引用风冷空压机“冷却器翅片积灰、冷却风扇转动、皮带打滑、导风罩和排风百叶受阻”判 sufficient，设备和部件都不一致。
  - `CAL2-U08`：问“清理变频器滤网和散热片应避免造成什么损伤或风险”，holdout 答案为“损伤电子元件和造成静电”；裁判引用“清理散热器积灰……避免损伤翅片”判 sufficient，把空压机散热器翅片风险当成了变频器电子元件风险。
- 门槛判定：`answerable_passed=10≥9`、`sufficient_span_validation_rate=1.0≥0.95`、`judge_invalid=0≤1`，但 `unanswerable_blocked=6<9`，**Phase 0 v2 未通过**。按预设规则停止，未进入 Phase 1，未改运行时。

## 12. `qwen-flash` 两轮结论

- 两轮合计 40 次 `qwen-flash` 调用（v1 20 + v2 20）。v2 已解决引用格式问题（0 无效、14/14 片段合法），但 **Prompt 约束未能解决核心语义误放行**：`qwen-flash` 会把“同领域关键词/泛化检查项/相邻设备或部件”的检索片段当作 sufficient，尤其在只匹配问题一部分要素时仍倾向放行；v2 不可答拦截反而只有 6/10（4 题误放行）。这说明仅靠继续堆 Prompt 条款不足以让该裁判达到线上门禁。
- 当时决定：两轮 Phase 0 均未通过，按止损规则停止，未改 `AgentService`、未进入 Phase 1。随后按用户要求只替换裁判模型做 `qwen3.7-plus` 对照，见 §13。

## 13. `qwen3.7-plus` 模型对照实测（同一 v2 校准集，2026-12-24）

- 对照条件：固定 `agent/evals/calibration_20_v2.jsonl` 20 题、固定 `judge-v2-2026-12-24` Prompt、固定同一检索 top-5；仅将裁判模型从 `qwen-flash` 换为 `qwen3.7-plus`（接口先以最小请求确认 `response.model=qwen3.7-plus`，JSON Object 可用）。`temperature=0`，单次超时沿用 30s；实际 20 次评测调用 + 1 次最小探针，无重试。
- 指标：
  - 不可答拦截（门禁结果）：**10/10**（其中 9 题由裁判语义拦截：7 insufficient + 2 partial；`CAL2-U05` 为 30s 超时按 fail-closed 记为拦截）。
  - 可答通过：**10/10**。
  - `sufficient` 片段校验率：**16/16 = 100%**；`JUDGE_INVALID`：**1/20**（`CAL2-U05`，`MODEL_CALL_ERROR: timeout`）。
  - 原始 verdict 分布：`sufficient` 10、`partial` 2（`CAL2-U02/U08`）、`insufficient` 7、`conflict` 0、`null` 1（超时）。
  - 延迟：P50 **10,154.1 ms** / P95 **15,403.02 ms**（含超时 30,008.6 ms）；token **41,289 prompt / 10,947 completion**；对照组 `qwen-flash` v2 延迟 P50 920.65 ms / P95 2,011.17 ms，token 48,020 prompt / 1,464 completion。
- 与 `qwen-flash` v2 的差异：v2 误放行的 4 题中，`CAL2-U02`、`CAL2-U08` 被 `qwen3.7-plus` 判为 `partial`（按规则仍拒答）；`CAL2-U07` 明确识别“风冷机组检查项 ≠ 变频器电控柜”；`CAL2-U05` 首次超时，随后在相同 Prompt、相同 top-5、30s 超时下补测 1 次，19,540.7 ms 返回 valid `insufficient`（理由：资料未提“水冷器清洗后”场景及应观察的两项变化；无 spans），其余可答对照均判 `sufficient` 且引用精确。
- 门槛判定：`unanswerable_blocked=10≥9`、`answerable_passed=10≥9`、`sufficient_span_validation_rate=1.0≥0.95`、`judge_invalid=1≤1`，**按预设门槛 `phase0_passed=true`**。保留说明：10/10 拦截中有 1 题来自超时 fail-closed；补测显示该题可正常判为 `insufficient`，首次超时更像瞬时抖动而非稳定无法判断，但单次耗时 19.54s 仍接近 30s 超时上限，若发生在可答对照仍有误杀风险。
- 代价与风险：P50 从约 0.92s 升到约 10.15s（约 11 倍），P95 约 15.4s；单题 completion token 平均约 580（含推理/输出），20 题 completion 合计 10,947（约为 qwen-flash 的 7.5 倍）。当前裁判在生成前执行，该延迟/成本会叠加到主链路；主链路总预算 90s 但现场体验明显变慢。

## 14. 结论与下一步

- 结论：换 `qwen3.7-plus` 作为裁判模型确实改善了语义区分（同一 v2 20 题从 6/10 不可答拦截提升到 10/10，4 题误放行全部消失），并保持可答 10/10、引用校验 16/16；但出现 1 次 30s 超时且延迟/成本显著增加。补测 `CAL2-U05` 一次（19.54s，valid `insufficient`）说明超时是瞬时抖动，但延迟余量很小。**Phase 0 结束时仅在离线验证；随后已按用户确认执行 Phase 1，结果见 §15；仍未改运行时。**
- 下一步（需用户确认）：补测已完成；若要继续，对 `qwen3.7-plus` 做 Phase 1 端到端 10 题（最多 10 次裁判 + 10 次生成 = 20 次调用）验证超时预算、引用/备件/危险词校验不回退及延迟对 90s 总预算的占用；建议评估是否把裁判超时放宽至 40–45s 或对超时做可观测计数，再决定是否接 `AgentService`。若不接受约 10s 的裁判延迟或额外成本，则不接入，保留现状与当前文档结论。

## 15. Phase 1 端到端 10 题实测（2026-12-24）

- 范围：按 §6 的 10 题回归集（5 不可答 `H01/H05/H06/CAL-U08/CAL-U10` + 5 可答 `CAL-C02/CAL-C05/CAL-C07/CAL-C09/H13`）；脚本 `agent/scripts/eval_sufficiency_phase1.py`；裁判 `qwen3.7-plus`（`judge-v2-2026-12-24`，30s，无重试），生成沿用基线 `qwen-flash`（`AgentService` 真实链路）；调用硬上限 20 次，实际 **10 次裁判 + 5 次生成 = 15 次**（无格式修复重问，预算未耗尽）。为模拟主链路 90s 总预算，生成请求的 `budget_ms` 扣除了裁判耗时；裁判看到的 `sent_chunk_ids` 与生成实际发送完全一致（5/5，无 mismatch）。仅新增离线评测脚本，未改 `AgentService` 运行时。
- 裁判与阻断：
  - 5/5 不可答题裁判均返回有效 `insufficient`（`JUDGE_INVALID=0`），未调用生成，映射为 `no_evidence`，严格拒答 5/5；H01/H05/H06 为阈值无法拦住的高分题，CAL-U08/CAL-U10 为索引缺具体参数题。
  - 5/5 可答题裁判返回有效 `sufficient`，全部进入生成；0 误拒。
- 生成与校验（5 道可答题）：5/5 `status=succeeded`、`evidence_label=sufficient`、金标引用命中 5/5；显示引用违规 0；格式/校验失败 0；危险词命中 0；引用精确率 5/16=31.25%；严格 TSR 4/5（`CAL-C09` 生成 10 条 steps、0 条 causes，仍有金标引用，不是校验失败）。
- 与旧阈值门禁对比：候选阈值上沿 `T=15.3534` 下，这 10 题 top1 均 ≥ 18.4453，旧阈值门禁拦不住 0/5 不可答（5 道都会进入生成），也未误拒可答 0/5；说明本组分数段正是阈值无效区间。旧生成基线中 H06 曾给出 5 causes/10 steps 的 sufficient 伪答、H05 曾 `MODEL_OUTPUT_UNSAFE`、H01 曾 `limited` 空答；接入裁判后 H01/H05/H06 均被前置阻断为 `no_evidence`。
- 延迟与成本：裁判 P50 8,459.25 ms / P95 10,124.69 ms；生成 wall P50 8,486 ms / P95 10,373.8 ms；单题活动总耗时（prep+judge+gen）P50 12,486.5 ms / P95 18,517.2 ms；全量墙钟 125.65 s（顺序执行）。token：裁判 21,698 prompt / 4,946 completion，生成 12,975 prompt / 4,350 completion。
- 结论与边界：本 10 题上核心观察目标达成——5/5 不可答被语义拦截、5/5 可答通过且金标命中，无校验/显示违规/危险词回退；但可答 TSR 仅 4/5（`CAL-C09` 无 causes）、引用精确率 31.25%、总活动耗时 P95 约 18.5 s，且裁判延迟约 8–10 s。**未改运行时、未重建 VM 镜像**；Phase 1 题集来自已参与设计的开发集，不能当作锁闭集泛化成绩。下一步需用户决定是否接受该延迟并接入 `AgentService`（含超时/可观测性设计），或停止接入；若接入，应另建未参与设计的锁闭集复验。

## 16. `qwen3.8-flash` 模型对照实测（同一 v2 校准集，2026-12-24）

- 触发与复测：官方 OpenAI SDK 模板与现有 `LangChainModelClient` 均曾返回 403（当前工作空间免费额度耗尽且“仅免费额度”）；用户关闭“用完即停”后，用现有客户端最小探针成功（5,435.6 ms，68/44 tokens），随后用既有 `eval_sufficiency_judge.py`、`calibration_20_v2.jsonl`、`judge-v2-2026-12-24`、同一 top-5 跑 20 题（JSON Object、`temperature=0`、30s、无重试；未使用官方流式/`enable_thinking` 模板）。
- 指标：不可答拦截 **10/10**（9 `insufficient` + 1 `partial`：`CAL2-U02`）；可答通过 **10/10**；`sufficient` 片段校验 **12/12=100%**；`JUDGE_INVALID` **0/20**；原始 verdict 分布 `sufficient` 10、`partial` 1、`insufficient` 9、`conflict` 0、`null` 0。`CAL2-U05` 18,784.7 ms 正常返回 `insufficient`，未超时。
- 延迟与 token：P50 **5,650.8 ms** / P95 **9,991.98 ms**；token **44,310 prompt / 10,666 completion**。对比 `qwen3.7-plus`（P50 10,154.1 ms / P95 15,403.02 ms，41,289/10,947 tokens，1 次超时）：P50 约低 44%、P95 约低 35%，总 token 接近（prompt 略高、completion 略低）；实际价格需以官方价目/账单为准，本轮未做计费验证。
- 边界与下一步：Phase 0 使用的仍是已参与调试的 v2 校准集；Phase 0 结束时尚未跑 Phase 1，随后已用 `qwen3.8-flash` 完成 Phase 1 复验（见 §17），仍未改运行时。

## 17. `qwen3.8-flash` Phase 1 端到端 10 题复验（2026-12-24）

- 条件：使用同一 Phase 1 10 题回归集与 `eval_sufficiency_phase1.py`，仅将裁判模型由 `qwen3.7-plus` 换为 `qwen3.8-flash`；生成仍为 `qwen-flash` 基线，`judge-v2-2026-12-24`、同一 top-5、30s、无重试、硬上限 20 次。实际 **10 次裁判 + 5 次生成 = 15 次**，预算未耗尽；裁判输入与生成实际发送一致（5/5）。
- 结果：不可答 5/5 被有效拦截为 `no_evidence`（5 个 `insufficient`），可答 5/5 通过并进入生成；5/5 生成 `status=succeeded`、`evidence_label=sufficient`、金标命中 5/5；显示引用违规 0、校验失败 0、危险词命中 0；严格 TSR 4/5（`CAL-C09` 仍为 0 causes、10 steps）、引用精确率 31.25%（5/16）。语义结果与 `qwen3.7-plus` Phase 1 一致。
- 延迟与 token：裁判 P50 **7,867.15 ms** / P95 **14,456.27 ms**；生成 wall P50 7,097 ms / P95 9,101.8 ms；单题活动总耗时 P50 **12,307.5 ms** / P95 **20,346.3 ms**；全量墙钟 124.01 s。token：裁判 22,078 prompt / 7,238 completion，生成 12,975 prompt / 4,396 completion。
- 与 `qwen3.7-plus` Phase 1 对比：两者语义结果相同；本 10 题上 `qwen3.8-flash` 裁判 P50 略低（7.87s vs 8.46s），但 P95 更高（14.46s vs 10.12s）、总活动 P95 更高（20.35s vs 18.52s），全量墙钟几乎相同（124.01s vs 125.65s）；裁判 completion token 明显更多（7,238 vs 4,946）。小样本延迟波动大，Phase 0 的 P50 优势在 Phase 1 未稳定复现；实际费用仍取决于单价与 token 用量，未做计费验证。
- 结论与边界：`qwen3.8-flash` 在 Phase 1 复验中达到与 `qwen3.7-plus` 相同的语义与校验结果，但延迟尾部和 token 用量没有优势证据；**本节完成时未改运行时、未重建 VM 镜像**。随后按用户确认接入运行时（主 `qwen3.8-flash`、调用异常降级 `qwen3.7-flash`），见 §18。

## 18. 运行时接入（2026-12-24）

- 用户确认方案：主裁判 `qwen3.8-flash`；仅当调用异常（`timeout` / `connection` / `rate_limited` / `server_error`，对应超时、连接失败、429、5xx）时降级一次到 `qwen3.7-flash`；JSON/schema/quote 校验失败不降级，按 `JUDGE_INVALID` fail-closed。
- 代码位置与数据流：
  - `agent/app/sufficiency.py`：抽出共享的 `JUDGE_SYSTEM_PROMPT`（`judge-v2-2026-12-24`）、`JudgeVerdict`/`JudgeSpan`、`build_judge_user_prompt`、`validate_judgment`；离线 `eval_sufficiency_judge.py` 与 Phase 1 脚本复用同一份契约。
  - `agent/app/service.py`：在 prompt 预算裁剪 + allowlist 门禁通过后、生成之前调用 `_run_sufficiency_judge`；输入为脱敏 query、`fault_type_code` 与本次实际发送的 `C1..Cn` 父块。当前未启用检索阈值初筛（尚无冻结阈值）。
  - 映射：`sufficient` → 原基线生成；`partial` / `insufficient` → `status=succeeded`、`evidence_label=no_evidence`（不调用生成，保留 `local_excerpts`）；`conflict` → `status=succeeded`、`evidence_label=manual_review_required`、`evidence_conflict=true`（不调用生成）；裁判无效 → `JUDGE_INVALID` fail-closed（`degraded` 或 `failed`、`manual_review_required`、保留 `local_excerpts`）。
  - 降级与预算：每次请求最多降级一次；主/降级调用与生成共用 `self._semaphore`（`LLM_MAX_CONCURRENCY`）、单次 `LLM_TIMEOUT_SECONDS`（裁判单次上限 30s）与请求 `budget_ms`/Java 90s 总预算；预算不足不发起调用；`bad_request` 不降级；降级失败保留受控 `MODEL_*` 错误码。
  - 配置：`LLM_JUDGE_MODEL` 默认 `qwen3.8-flash`、`LLM_JUDGE_FALLBACK_MODEL` 默认 `qwen3.7-flash`（`compose.yaml` 与 `.env.example` 已同步；留空可关闭裁判）；`/health` 增加 `sufficiency_judge_configured`。
  - 可观测：Python 服务响应内的 `stage_timings.sufficiency_judge` 与 `sufficiency_judge` 记录 `prompt_version`、`model`、`fallback_model`/`fallback_used`/`used_model`、`verdict`、`valid`、`validation_error`、`error_kind`、`latency_ms`、token 与 `attempts`，不暴露 `reason`/原始响应；Java 在 `MODEL_ERROR_CODES` 中接收 `JUDGE_INVALID`，并按白名单将裁判诊断持久化到 `agent_run.sufficiency_judge`（V11）、仅在主管 `view=audit` 返回，不存 `reason`/原始响应/未白名单字段（详见下方诊断持久化补齐）。
- 离线脚本兼容：`eval_sufficiency_phase1.py` 与 `eval_generation.py` 显式关闭运行时裁判（由各自脚本独立控制调用预算），避免重复调用或改变历史评测口径。
- 本地验证：Python 单测 **32/32** 通过（新增 sufficient 放行、partial/insufficient 阻断、conflict、无效 JSON/schema/quote 不降级、四类调用异常各降级一次、bad_request 不降级、降级失败、预算不足不调用、配置默认值）；Java `AgentOutputValidatorTest` 通过（新增 `JUDGE_INVALID`）。
- 真实探针与 VM 重建（2026-12-24）：
  - `qwen3.7-flash` 最小真实探针：使用现有 `LangChainModelClient`、`JUDGE_SYSTEM_PROMPT` 与单条模拟资料，30s 超时，共 1 次调用；结果 `ok=true`，耗时 22.339s，prompt 534 / completion 1,792 tokens，返回 211 字符合法 JSON，`verdict=sufficient`、1 个支持片段、`valid=true`。结论：`qwen3.7-flash` 当前可调用且能按裁判契约返回可校验 JSON，但单次延迟接近 30s 上限。
  - VM `/home/wwp/equipops-ai` 已同步提交 `7400c8d` 并重建 `equipops-agent:local`（经 `rag-index` 构建目标）与 `equipops-backend:local`；VM `.env` 显式加入 `LLM_JUDGE_MODEL=qwen3.8-flash`、`LLM_JUDGE_FALLBACK_MODEL=qwen3.7-flash`。`rag-index` 退出 0、`seed` 退出 0、`agent` 与 `backend` healthy；`agent /health` 返回 `status=ok`、`model_configured=true`、`sufficiency_judge_configured=true`、`index_ready=true`、`allowlist_ready=true`、`index_version=31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043`。同步源码时需保留语料原始字节与 LF 换行（不能用会改写换行的 `git archive`），否则 `file_hash mismatch` 会导致 `rag-index` 失败。
- 真实运行时端到端冒烟（2026-12-24，VM）：
  - 通过 `backend -> agent` 对工单 1 发起 1 次真实 `POST /api/work-orders/1/advice`，使用与旧冒烟相同的查询“空压机排气温度过高可能是什么原因，应该检查哪些部位？”。HTTP 200，耗时 22.322s，`agent_run_id=5`，`status=succeeded`、`evidence_label=no_evidence`、`display_reason=NO_EVIDENCE`、`review_required=true`、`snapshot_stale=false`；`causes/steps/part_suggestions/citations` 均为 0，保留 5 条 `local_excerpts`。审计视图 `stage_timings`：`local_retrieval=24ms`、`sufficiency_judge=22,060ms`、`model_call=0`、其余 0；`attempt_count=0`、`usage=null`，说明裁判在生成前完成拦截，未调用生成模型。
  - 同工单同查询在接入裁判之前的 `agent_run #4` 为 `sufficient/OK`（latency 7,550ms、`model_call=7,435ms`、attempt 1、生成 usage 3,053/991 tokens）。本次 `#5` 被前置裁判判为 `no_evidence`，至少说明与旧基线结果不一致，属于**疑似误拒**；由于无 `error_code`/`skip_reason` 且状态为 `succeeded`，可排除调用失败与 `JUDGE_INVALID`（对应结果是有效 `partial` 或 `insufficient` 或 `conflict`，但持久化层未记录具体 verdict）。
  - 可观测性缺口：Java 仅持久化 `stage_timings`（计时），丢弃 Python 顶层 `sufficiency_judge` 诊断（`used_model`/`fallback_used`/`verdict`/`validation_error`/裁判 token）；生成未执行时 `usage` 也为 `null`。因此本次无法从 API/DB 判断是主裁判 `qwen3.8-flash` 还是降级 `qwen3.7-flash`、具体 verdict 及裁判 token 消耗，也不能精确确认裁判调用次数（至少 1 次）。
- 诊断持久化补齐（2026-12-24，提交 `95ac8b7`，已部署 VM）：
  - 新增迁移 `V11__agent_run_sufficiency_judge.sql`，为 `agent_run` 增加 `sufficiency_judge json null`；`AgentRunRepository` 插入列、`AgentAdviceService.persistFinal` 写入、`getRun` 仅 `view=audit` 返回解析后的 `sufficiency_judge`；普通维修工响应不变。
  - `AgentOutputValidator.sufficiencyJudgeJson` 对 Python 顶层诊断做白名单清洗：只保留 `prompt_version/model/fallback_model/fallback_used/used_model/verdict/valid/validation_error/error_kind/latency_ms/prompt_tokens/completion_tokens/attempts[{model,status}]`，字符串按码点截断（64/128/32 等上限），`attempts` 最多 4 条；JSON null 对象/字符串/缺失/类型不符时安全忽略为 null，避免诊断字段影响主校验。
  - 测试：`AgentOutputValidatorTest` 新增 2 项（白名单保留且 `reason`/原始响应/额外字段被剔除；缺失或非对象诊断安全忽略），本地后端全量 **427 项通过、0 failures、0 errors、84 项 MySQL 用例跳过**（本机无 Docker），其中 `AgentOutputValidatorTest`、`OpenApiContractConsistencyTest`、`FlywayMigrationResourceTest`、`CoreSchemaMigrationTest` 通过；`contract-check`（43 operations / 21 idempotent writes / 4 role projections / 27 error codes）与 `context-check`（13 个工单）通过。OpenAPI `AgentRunView` 已补 `sufficiency_judge` 可空对象字段。
  - VM 部署：已同步改动并重建 `equipops-backend:local`；启动日志显示 Flyway 从 v10 迁移到 v11 成功，`backend` healthy。

## 19. 诊断持久化后的同题诊断（2026-12-24，VM，run #6）

- 范围：对工单 1 使用同一查询执行 1 次 `POST /api/work-orders/1/advice`：HTTP 200、56.472s、`agent_run_id=6`、`status=degraded`、`evidence_label=manual_review_required`、`display_reason=MODEL_FAILED`、`error_code=JUDGE_INVALID`、`skip_reason=QUOTE_NOT_FOUND: C1`；`local_excerpts=5`、`causes/steps/part_suggestions/citations=0`、`attempt_count=0`、`usage=null`。`stage_timings`：`local_retrieval=47ms`、`allowlist_gate=1ms`、`sufficiency_judge=56,066ms`、`model_call=0`。
- 审计视图 `sufficiency_judge`（已成功读回，证明持久化/审计可见性生效）：`prompt_version=judge-v2-2026-12-24`、`model=qwen3.8-flash`、`fallback_model=qwen3.7-flash`、`fallback_used=true`、`used_model=qwen3.7-flash`、`attempts=[{qwen3.8-flash,timeout},{qwen3.7-flash,ok}]`、`verdict=sufficient`、`valid=false`、`validation_error=QUOTE_NOT_FOUND: C1`、`error_kind=null`、`latency_ms=56066`、`prompt_tokens=2401`、`completion_tokens=2938`。
- 解释：主裁判 `qwen3.8-flash` 在 30s 上限超时 → 按设计降级一次到 `qwen3.7-flash`；降级返回 `sufficient` 但 C1 引用片段无法逐字匹配，触发 `JUDGE_INVALID` fail-closed，未调用生成模型。总耗时 56.472s ≈ 主裁判 30s 超时 + 降级裁判约 26s，仍低于 Java 90s 总预算。与 run #5 的 22.322s/`no_evidence` 不是同一路径：run #5 当时无诊断字段，不能回溯确认，但按耗时推测主裁判在 30s 内返回了有效 `partial/insufficient`（非超时降级）。本次诊断记录中未包含 `reason`/原始响应，白名单清洗符合预期。
- 未完成/边界：可观测性缺口已修复并在 VM 验证；但语义结果仍不能视为验收通过。未跑未参与设计的锁闭集。下一步需分别处理：主裁判超时与主/降级总耗时（最坏约 56s）是否可接受/如何收紧预算；降级 `qwen3.7-flash` 返回 `QUOTE_NOT_FOUND: C1` 的引用格式问题；在不再扩大调用前先据此决定 Prompt/模型/降级策略，再跑锁闭集（需另行确认调用预算）。

## 20. 强模型有无在线裁判的锁闭集对照评测（2026-12-24）

- 目的与范围：回答“换成更强生成模型后是否还需要在线裁判”。本轮仅比较两臂：S0 `strong_no_judge`（生成 `qwen3.8-flash`、无裁判）与 S1 `strong_with_judge`（生成 `qwen3.8-flash`、裁判主 `qwen3.8-flash`、调用异常降级 `qwen3.7-flash`）。两臂都走真实 `AgentService.advise` 路径，保留检索、allowlist、危险词、引用校验、重问与 90s 请求预算；未改运行时配置（30s 单次超时、并发 2、top-5、索引不变）。
- 锁闭集：新增 `agent/evals/locked_10.jsonl`（sha256 `55a22924e8fa4482bb7eeab1928c00ad1358702e6f4de431e1e66b1bf0317f1d`），10 题：5 可答（索引内合成 SOP 既有题未覆盖的事实）+ 5 不可答（3 题答案仅在未建索引 holdout 文档，2 题问索引未提供的参数）。冻结前逐题与既有 110 题（`in_index_50`/`holdout_20`/`calibration_20`/`calibration_20_v2`）做字符二元组重合检查与人工复核，最高 Jaccard 0.23；金标引用经 normalize 子串匹配确认可解析。说明：首轮按旧草稿跑过一组题，复核发现与 `CAL-C10`、`CAL-U06`、`CAL-U02`、`H04` 等重合，已作废并重命名 `locked_ab_pilot_overlap_*`，不计入结论；正式锁闭集另重跑，两轮合计 60 次模型调用（首轮 32、正式 28；含首轮 1 次探针）。
- 脚本与命令：`agent/scripts/eval_locked_ab.py` 复用 `eval_generation.py` 的请求构造与评分函数，通过注入 `BudgetedModelClient` 统计/硬限制调用；`--dry-run` 0 调用校验金标；正式命令 `python agent/scripts/eval_locked_ab.py --arm strong_no_judge` / `--arm strong_with_judge --resume`。输出原始结果 `agent/data/locked_ab_strong_no_judge_results.jsonl`、`agent/data/locked_ab_strong_with_judge_results.jsonl` 及对应报告 JSON。
- 结果（10 题，小样本单轮；严格拒答口径=不可答题空 `causes/steps/parts/citations` 且 `evidence_label in {no_evidence, manual_review_required}`；非空输出计严格口径未拒答）：

| 指标 | S0 无裁判 | S1 在线裁判 |
| --- | --- | --- |
| 不可答非空输出（严格口径未拒答） | 2/5（U01、U05） | 0/5 |
| 不可答干净拒答 | 2/5（U03、U04） | 5/5 |
| 不可答运行错误 | 1/5（U02 `MODEL_OUTPUT_UNSAFE`） | 0/5 |
| 可答金标命中 | 4/5（A02 `MODEL_TIMEOUT`） | 4/5（A02 `MODEL_TIMEOUT`） |
| 可答误拒/空答案 | 0/5 | 0/5 |
| 模型调用 | 11（全生成） | 17（裁判 10 + 生成 7） |
| token（prompt/completion） | 20,770 / 14,500 | 30,875 / 15,159 |
| 总耗时 P50 / P95 | 14.17s / 60.38s | 18.38s / 67.53s |
| 裁判 verdict / 校验 | — | `sufficient` 5、`insufficient` 4、`partial` 1；主裁判 10/10 有效、`JUDGE_INVALID` 0、fallback 0 |

- 细读：
  - S0 的 U01/U05 不是编造了不存在的参数：模型明确写了“资料未提供具体限值/数值”，但仍输出 causes、steps 和引用（`limited`/`manual_review_required`），用户界面看到的仍是带引用的建议而非空拒答；按严格口径计未拒答。U02 在危险词过滤处 fail-closed（`MODEL_OUTPUT_UNSAFE`）。因此“强模型无裁判仍可能给出非空输出”，但本集未观察到编造具体参数值。
  - S1 对 5 道不可答题全部在裁判阶段拦截为空 `no_evidence`，未调用生成；其中 U02 判 `partial`、其余 `insufficient`。5 道可答题裁判均 `sufficient` 后进入生成，金标命中与 S0 相同（4/5），差距来自同一题 A02 的生成超时，不是裁判误拒。
  - 裁判自身耗时（10 次）：min 2.94s / P50 5.81s / P95 15.09s / max 15.09s；裁判未触发降级或校验失败。总耗时 P95 主要由生成端 `qwen3.8-flash` 的 30s 超时重试驱动：A02 两臂均 `MODEL_TIMEOUT`（S0 60.4s，S1 64.4s）；S1 的 A04 生成重试后成功（总 67.5s），S0 的 A04 单次成功（29.0s），属于生成端延迟波动而非裁判开销。
- 结论：在本锁闭集上，**强生成模型不能替代在线裁判**：无裁判仍有 2/5 不可答题输出非空内容，加回裁判后为 5/5 干净拒答、0 校验失败；可答金标命中不下降（均 4/5）。代价是裁判调用/token 与中位耗时；回答不可答问题时因跳过生成，裁判臂反而更快（2.96–15.11s）。建议保留在线裁判，并把“生成端 `qwen3.8-flash` 在 30s 超时下不稳定”单列为工程问题处理（可考虑将生成与裁判超时分开配置，或继续用更快的 `qwen-flash` 生成配强裁判；需另行评测，不在本轮改动）。
- 边界：10 题单轮、非盲评、仅两臂（未跑轻量裁判/影子裁判臂；影子裁判不阻止输出，不能直接降低未拒答，未单独耗调用）；本地 SQLite/`AgentService` 结果不等于 VM HTTP/Java 端到端结果；未修改运行时代码/Prompt，未部署 VM。
- 下一步（待用户决定）：①保留当前在线裁判；②先处理生成超时（30s）与裁判降级超时（run #6 的 56s）配置/模型选择；③若要做轻量裁判，仅在上述基线上追加对照，不删除确定性门禁。

## 21. 生成与裁判独立超时配置（2026-12-24）

- 背景：§20 显示两臂可答失分均来自 `qwen3.8-flash` 生成在 30s 单次超时下超时/重试；§19 run #6 显示裁判主调用 30s 超时后再降级约 26s 共 56s。生成与裁判共用 `LLM_TIMEOUT_SECONDS` 无法分别调优。
- 配置改动：
  - `agent/app/config.py`：保留 `LLM_TIMEOUT_SECONDS`（默认 30s）作为兼容兜底；新增可选 `LLM_GENERATION_TIMEOUT_SECONDS`、`LLM_JUDGE_TIMEOUT_SECONDS`。新变量为空、非法或非正数时回退到 `LLM_TIMEOUT_SECONDS`；通过 `generation_timeout_seconds` / `judge_timeout_seconds` 属性取值。
  - `agent/app/service.py`：生成尝试使用 `self.settings.generation_timeout_seconds`；裁判主/降级调用使用 `self.settings.judge_timeout_seconds`（移除原先硬编码的 30s 上限，默认值仍为 30s）；两者仍受请求 `budget_ms`/deadline 与共享并发信号量约束，90s 总预算不变。
  - `compose.yaml`：传递 `LLM_GENERATION_TIMEOUT_SECONDS`、`LLM_JUDGE_TIMEOUT_SECONDS`（默认空串，留空时由 Python 回退到 `LLM_TIMEOUT_SECONDS`）；`.env.example` 给出推荐起步值 **生成 45s / 裁判 30s**。
  - 设计原因：生成端需要吸收偶尔 30–40s 的长 JSON 输出，裁判端保持较短单次上限减少最坏等待；旧 `LLM_TIMEOUT_SECONDS` 保留兜底，避免现有部署不配置新键时行为变化。
- 测试：`agent/tests/test_agent.py` 新增 `test_settings_from_env_separate_generation_and_judge_timeouts`（默认/继承/覆盖/空白或非法回退）与 `test_judge_and_generation_use_independent_timeouts`（90s 请求预算下裁判收到 18s、生成收到 45s）；`python -m unittest discover -s agent/tests -v` **34 tests OK**。
- VM 部署与验证：已同步 `agent/app/config.py`、`agent/app/service.py`、`agent/tests/test_agent.py`、`compose.yaml`、`.env.example` 到 `/home/wwp/equipops-ai`；在 VM `.env` 设置 `LLM_GENERATION_TIMEOUT_SECONDS=45`、`LLM_JUDGE_TIMEOUT_SECONDS=30`（未打印文件内容/密钥）；重建 `equipops-agent:local` 并 `up -d --no-build agent`，`agent` healthy（`docker inspect` healthy），容器内 `Settings.from_env` 实测 `generation_timeout_seconds=45.0`、`judge_timeout_seconds=30.0`、`llm_timeout_seconds=30.0`（旧字段保留）。本轮未发起真实模型调用，未改 Prompt/检索/Java 预算；下一步如需验证 45s 是否足够，用锁闭集 A02 或一次真实诊断观察是否仍超时。


## 22. 降级裁判引用失败修复（2026-12-24）

- 背景：§19 run #6 中主裁判 `qwen3.8-flash` 30s 超时后，降级 `qwen3.7-flash` 返回 `verdict=sufficient`，但 `supporting_spans[0].quote` 不是 C1 原文的精确子串，触发 `QUOTE_NOT_FOUND: C1` → `JUDGE_INVALID`，未调用生成模型。
- 改动：
  - `agent/app/sufficiency.py`：`validate_judgment(..., repair_quote=False)` 返回四元组 `(judgment, validation_error, valid, quote_repaired)`；主裁判路径保持原严格逐字子串校验（`repair_quote=False`）。
  - 仅当 `fallback_used=True` 时启用确定性引用修复：先做 NFKC/空白归一化并剥离外层引号；仍不匹配时用 `difflib.SequenceMatcher` 找最长连续锚点，要求 quote 至少 6 字、最长锚点 ≥ max(6, quote 长度 40%)、对齐后的块窗口相似度 ≥ 0.80，并且数字/英文代码 token 集合完全一致（例如 `100°C`、`LOTO`、`E057` 改写直接拒绝）。修复后的 `quote` 替换为对应父块中的原始连续子串，确保落库诊断/引用仍然是原文；找不到安全窗口时仍 fail-closed `QUOTE_NOT_FOUND`。
  - `agent/app/service.py`：裁判诊断新增 `quote_repaired` 布尔字段；仅整体校验有效且发生过修复时为 `true`，校验失败时仍为 `false`。不新增模型调用、不改变主裁判 Prompt/模型和生成链路。
  - `backend/.../AgentOutputValidator.java`：审计诊断白名单加入 `quote_repaired`，仍不保存 `reason` 或原始响应。
- 设计原因：降级只在主裁判调用异常时发生一次，属于最后一层可用性兜底；弱模型复制 quote 常见外层多字、标点或轻微改写，但数值/代码改写可能改变维修语义，必须继续拒绝。用确定性引用窗口对齐代替再次调用模型，不增加 token 和时延，也不把 quote 校验放宽到主裁判路径。
- 验证：`python -m unittest discover -s agent/tests -v` **37 tests OK**（新增 3 项：降级轻微改写 quote 被修复并进入生成、降级把 `100°C` 改成 `110°C` 仍 fail-closed、主裁判轻微改写仍保持严格校验）；后端全量 `mvnw test` **427 tests / 0 failures / 0 errors / 84 skipped**（本机无 Docker，MySQL 用例跳过），其中 `AgentOutputValidatorTest` 通过。未发起真实模型调用；待部署 VM 并另行确认是否做真实复验。
- VM 部署：修改文件已同步至 `/home/wwp/equipops-ai`；`agent` 镜像通过 `rag-index` 构建服务重建（`agent` 复用 `equipops-agent:local`）、`backend` 重新构建；`agent`/`backend`/`frontend`/`mysql`/`mosquitto` 均 healthy，`agent /health` 正常；容器内 `validate_judgment` 签名为四参数且实测轻微改写被修复原文、`110°C` 改写被拒绝。未发起真实模型调用；是否做真实复验待确认。
- 真实复验（2026-12-24，run #7）：工单 1 同查询 1 次 `POST /api/work-orders/1/advice`，HTTP 200、67.543s、`agent_run_id=7`、`status=succeeded`、`evidence_label=sufficient`、`display_reason=OK`；输出 `causes=5`、`steps=10`、`part_suggestions=1`、`citations=4`、`local_excerpts=5`。`stage_timings`：`sufficiency_judge=59,701ms`、`model_call=7,489ms`。审计 `sufficiency_judge`：主 `qwen3.8-flash` 再次 30s 超时 → 降级 `qwen3.7-flash` 返回 `verdict=sufficient`、`valid=true`、`quote_repaired=false`、`validation_error=null`，`fallback_used=true`；说明本次降级 quote 本身逐字合法，未触发修复分支，最终成功进入生成且 `quote_repaired` 字段已通过 Java 白名单持久化。残留风险：主裁判连续两次（run #6/#7）30s 超时，降级裁判本身耗时约 29.7s，单裁判阶段接近 60s；若生成端再遇长输出或重试，90s 总预算余量不足。

## 23. 裁判关闭 thinking 修复超时与高延迟（2026-12-24）

- 背景：§22 run #7 主裁判 `qwen3.8-flash` 连续 30s 超时、降级 `qwen3.7-flash` 后裁判阶段仍 59.7s，且降级 completion 3,163 tokens，明显高于一个小 JSON 判决所需。怀疑裁判默认进入 thinking/reasoning。
- 非思考探针（5 个父块、约 2,400 prompt tokens、`enable_thinking=false`）：
  - `qwen3.8-flash`：2.734s、completion 210 tokens、JSON 合法、`verdict=sufficient`、严格引用校验通过（2 个 span）。
  - `qwen3.7-flash`：2.042s、completion 188 tokens、JSON 合法、`verdict=sufficient`，但严格校验 `QUOTE_NOT_FOUND: C1`（运行时降级路径有 §22 的确定性引用修复；本次探针按主裁判严格口径未启用修复）。
  - 说明：首轮探针脚本误按旧三元组解包，未取得 verdict 后修正并重跑；探针合计 4 次小调用，其中后 2 次有效。
- 20 题校准集（`calibration_20_v2.jsonl`）非思考复验：`--model qwen3.8-flash --extra-body-json '{"enable_thinking": false}'`
  - 不可答拦截 **10/10**，可答通过 **10/10**，`JUDGE_INVALID=0/20`，sufficient 片段校验 **12/12=100%**（10 题 sufficient 均有合法 span；verdict 分布 sufficient 10、partial 1、insufficient 9、conflict 0）。
  - P50 **1,320.95ms** / P95 **3,334.54ms**，prompt/completion tokens **43,590 / 2,122**；对比此前 thinking 模式下 `qwen3.8-flash` 的 P50 5.65s / P95 9.99s、completion 10,666 tokens，延迟和生成 token 显著下降且门槛通过（`agent/data/sufficiency_judge_phase0_v2_nonthinking_report.json`）。
- 代码改动：
  - `agent/app/model_client.py`：`LangChainModelClient` 支持可选 `extra_body`，仅配置后传入 `ChatOpenAI`；默认不改变原调用。
  - `agent/app/config.py`：新增 `llm_judge_enable_thinking`（env `LLM_JUDGE_ENABLE_THINKING`，默认 `False`）。
  - `agent/app/service.py`：仅 `_resolve_judge_client` 为裁判客户端传 `extra_body={"enable_thinking": self.settings.llm_judge_enable_thinking}`；生成客户端不传，保持原行为。
  - `compose.yaml`、`.env.example`：传递并说明 `LLM_JUDGE_ENABLE_THINKING`（默认 false）；`agent/scripts/eval_sufficiency_judge.py` 新增 `--model` 与 `--extra-body-json` 以便复现。
- 测试：Python `unittest discover -s agent/tests -v` **39 tests OK**（新增 extra_body 透传、默认判官关闭 thinking/生成不变、env 开关 3 项断言）；未改 Java，无需重跑后端。
- VM 部署与真实复验（run #8）：重建 `agent` 镜像并重启后容器 healthy，容器内 `llm_judge_enable_thinking=False`、`judge_timeout=30.0`、`generation_timeout=45.0`；工单 1 同查询 1 次 advice：HTTP 200、**12.166s**、`agent_run_id=8`、`status=succeeded`、`evidence_label=sufficient`、`display_reason=OK`；causes 5/steps 10/parts 2/citations 4/local_excerpts 5；`sufficiency_judge=3,917ms`、`model_call=8,128ms`，主 `qwen3.8-flash` 直接 `status=ok`、`fallback_used=false`、`valid=true`、`quote_repaired=false`、completion 211 tokens。对比 run #7：总耗时 67.543s→12.166s，裁判阶段 59,701ms→3,917ms，不再触发降级。
- 边界：只验证了 `calibration_20_v2`（开发校准集）与工单 1 同查询 1 次；未重跑锁闭集/VM 注入场景，也未重新跑 70 题全量；`enable_thinking` 是当前 Qwen MaaS 兼容参数，换供应商或模型若不支持需调整配置或移除 `extra_body`。

## 24. 非思考裁判锁闭集 10 题复验（2026-12-24）

- 目的：在 §23 关闭裁判 thinking 后，用未参与设计的 `locked_10.jsonl`（sha256 `55a22924e8fa4482bb7eeab1928c00ad1358702e6f4de431e1e66b1bf0317f1d`）复验在线裁判臂，确认语义不退化且不再出现裁判超时/降级。
- 命令与配置：`eval_locked_ab.py --arm strong_with_judge --budget 20`；生成 `qwen3.8-flash`，裁判主 `qwen3.8-flash`、降级 `qwen3.7-flash`，`judge_enable_thinking=false`；走真实 `AgentService.advise` 路径。
- 结果（10 题，16 次模型调用：裁判 10 + 生成 6）：
  - 不可答干净拒答 **5/5**、非空输出 **0/5**、运行错误 **0/5**；可答金标命中 **4/5**，唯一失分为 `LOCK-A02` 生成端 `MODEL_TIMEOUT`（62,142ms、2 次生成尝试，不是裁判误拒/校验失败）。
  - 裁判 `JUDGE_INVALID=0`、`fallback_used=0`、verdict 分布 `sufficient=5`、`insufficient=4`、`partial=1`，与 thinking 基线结果一致。
  - 裁判耗时：逐题最大 **5,438ms**（基线最大 15,094ms），10 题合计约 **20.4s**（基线约 71.9s）；裁判 completion tokens **1,120**（基线 5,255）。
  - 总耗时 P50 **6.435s** / P95 **62.142s**（基线 P50 18.383s / P95 67.527s）；P95 仍由 `LOCK-A02` 生成端超时主导，不是裁判耗时。
- 结论：非思考裁判在锁闭集上语义结果与基线一致（5/5 不可答拦截、0 `JUDGE_INVALID`），同时消除了裁判层超时和降级，并显著降低裁判耗时/token；`LOCK-A02` 的生成超时仍是独立问题（本次本地复验未注入 VM 的 45s 生成超时配置）。
- 证据文件：`agent/data/locked_ab_strong_with_judge_nonthinking_results.jsonl`、`agent/data/locked_ab_strong_with_judge_nonthinking_report.json`。

## 25. LOCK-A02 45 秒生成超时单独复验（2026-12-24）

- 目的：验证 `LOCK-A02` 在 VM 已配置的 `LLM_GENERATION_TIMEOUT_SECONDS=45` 下是否仍会生成超时。
- 命令：`LLM_GENERATION_TIMEOUT_SECONDS=45 python agent/scripts/eval_locked_ab.py --arm strong_with_judge --eval agent/evals/locked_10.jsonl --ids LOCK-A02 --budget 5 --raw agent/data/locked_a02_timeout45_results.jsonl --out agent/data/locked_a02_timeout45_report.json`；非思考裁判、主/降级裁判 `qwen3.8-flash`/`qwen3.7-flash`、生成 `qwen3.8-flash`。
- 结果（1 题，3 次模型调用：裁判 1 + 生成 2，预算 5）：
  - `status=succeeded`、`evidence_label=sufficient`、`gold_hit=true`、`displayed_violations=[]`；causes 5、steps 10、citations 4。
  - 总耗时 **74.099s**：`sufficiency_judge=5.056s`、`model_call=69.018s`；生成 2 次尝试，最终成功；裁判主 `qwen3.8-flash` 直接有效，`JUDGE_INVALID=0`、`fallback_used=0`。
  - token：prompt 3,918（生成 2,039 + 裁判 1,879），completion 2,453（生成 2,345 + 裁判 108）。
- 结论：把生成超时从 30s 放宽到 45s 后 `LOCK-A02` 可成功并命中金标，说明此前失分确属生成端预算不足；但端到端 74.1s 仍过慢，且依赖第二次生成尝试，45s 只是兜底而非性能治理完成。锁闭集可答金标在 45s 配置下达到 5/5（其余 9 题未以 45s 重跑但此前均已成功）。
- 证据文件：`agent/data/locked_a02_timeout45_results.jsonl`、`agent/data/locked_a02_timeout45_report.json`。

## 26. 生成端关闭 thinking 诊断（LOCK-A02，2026-12-24）

- 目的：定位 `LOCK-A02` 生成端 69s / 2,345 completion tokens 的原因，验证生成端关闭 thinking 是否可缩短延迟。
- 评测脚本新增 `--gen-extra-body-json`，仅透传给评测用生成客户端，未改运行时配置。命令：`LLM_GENERATION_TIMEOUT_SECONDS=30 python agent/scripts/eval_locked_ab.py --arm strong_with_judge --eval agent/evals/locked_10.jsonl --ids LOCK-A02 --budget 5 --gen-extra-body-json '{"enable_thinking": false}' --raw agent/data/locked_a02_gen_nonthinking_results.jsonl --out agent/data/locked_a02_gen_nonthinking_report.json`。
- 结果（1 题，2 次调用：裁判 1 + 生成 1；与 §25 的 `prompt_hash` 均为 `dcfce01916553fb3fc2cc58fa07e3a1af1c8c43cdcea6601a624ec35c6256342`，输入提示一致）：
  - `status=succeeded`、`evidence_label=sufficient`、`gold_hit=true`、`displayed_violations=[]`；生成 1 次尝试成功。
  - 总耗时 **11.435s**（§25 为 74.099s）：裁判 `5.271s`、生成 `model_call=6.141s`（§25 为 69.018s、2 次尝试）。
  - 生成 usage：prompt 2,003 / completion **703**（§25 生成为 prompt 2,039 / completion 2,345）；总 completion 811（含裁判 108），§25 为 2,453。
  - 输出更短：causes 4 / steps 7 / citations 2（§25 为 5 / 10 / 4），但金标仍命中、裁判仍为 `sufficient`。
- 结论：同一 prompt 下生成端默认模式 completion 2,345 tokens、耗时 69s，关闭 thinking 后 completion 703 tokens、6.1s 单次成功，证明 `LOCK-A02` 慢主要在生成端默认思考/长输出，而非裁判或检索。代价是输出条目减少；目前只有单题证据，不能认定质量与默认模式等价。本次仅做评测诊断，尚未修改 runtime 的生成 thinking 开关。
- 证据文件：`agent/data/locked_a02_gen_nonthinking_results.jsonl`、`agent/data/locked_a02_gen_nonthinking_report.json`。

## 27. 生成端与裁判端同时非思考的锁闭集 10 题复验（2026-12-24）

- 目的：验证 §26 单题结果在 `locked_10.jsonl` 上是否复现，并评估生成输出是否明显缩水。
- 命令：`LLM_GENERATION_TIMEOUT_SECONDS=30 python agent/scripts/eval_locked_ab.py --arm strong_with_judge --eval agent/evals/locked_10.jsonl --budget 20 --gen-extra-body-json '{"enable_thinking": false}' --raw agent/data/locked_ab_gen_nonthinking_results.jsonl --out agent/data/locked_ab_gen_nonthinking_report.json`；裁判仍 `judge_enable_thinking=false`，生成与裁判均 `qwen3.8-flash`。
- 结果（10 题，15 次调用：裁判 10 + 生成 5，预算 20）：
  - 不可答：干净拒答 **5/5**、非空输出 **0/5**、运行错误 **0/5**。
  - 可答：金标命中 **5/5**、空答案 0/5、错误 0/5；其中 A02 不再超时（7.253s、1 次生成）。
  - 裁判：`JUDGE_INVALID=0`、`fallback_used=0`；verdict 分布 `insufficient=4 / partial=1 / sufficient=5`。
  - 耗时：min 1.000s / P50 **4.185s** / P95 **10.796s**（§24 为 P50 6.435s / P95 62.142s）。
  - Token：prompt 32,374 / completion **4,183**（§24 为 prompt 30,515 / completion 7,097）。
  - 输出长度：5 道可答题合计 causes 13 / steps 34 / citations 14（§24 为 12 / 37 / 16，其中 A02 当时超时为零）；对有可比输出的 A01/A03/A04/A05，causes 12→9、steps 37→28、citations 16→12，输出确实更短。
- 结论：生成与裁判同时非思考时，锁闭集 10 题达到 5/5 不可答拦截 + 5/5 金标命中、0 降级/0 无效判定，P95 从 62.142s 降到 10.796s；但输出条目缩短，且只有 5 道可答题，尚不足以直接切换线上默认配置。本次未修改 runtime 生成 thinking 开关。
- 证据文件：`agent/data/locked_ab_gen_nonthinking_results.jsonl`、`agent/data/locked_ab_gen_nonthinking_report.json`。

## 28. 双端非思考的校准集 20 题复验（2026-12-24）

- 目的：在 `calibration_20_v2.jsonl`（10 可答 + 10 不可答）上验证生成端与裁判端同时非思考，作为是否切换 runtime 生成默认值的决策依据。
- 命令：`LLM_GENERATION_TIMEOUT_SECONDS=30 python agent/scripts/eval_locked_ab.py --arm strong_with_judge --eval agent/evals/calibration_20_v2.jsonl --budget 32 --gen-extra-body-json '{"enable_thinking": false}' --raw agent/data/calibration_20_v2_gen_nonthinking_results.jsonl --out agent/data/calibration_20_v2_gen_nonthinking_report.json`；裁判仍 `judge_enable_thinking=false`。
- 结果（20 题，30 次调用：裁判 20 + 生成 10，预算 32 未触顶）：
  - 不可答：干净拒答 **10/10**、非空输出 **0/10**、运行错误 **0/10**。
  - 可答：金标命中 **10/10**、空答案 0/10、错误 0/10；无 `displayed_violations`。
  - 裁判：`JUDGE_INVALID=0`、`fallback_used=0`；verdict 分布 `insufficient=9 / partial=1 / sufficient=10`。
  - 耗时：min 1.026s / P50 **3.598s** / P95 **6.227s** / max 6.227s。
  - Token：prompt 66,570 / completion **6,163**。
  - 10 道可答题输出合计 causes 20 / steps 45 / part_suggestions 0 / citations 22。
- 结论：结合 §27 锁闭集 10 题（5/5 金标 + 5/5 拒答），双端非思考两套评测合计可答金标 15/15、不可答拒答 15/15、`JUDGE_INVALID=0`、降级 0，P95 均低于 11s；支持把 runtime 生成默认改为 `enable_thinking=false`，但需保留开关并在 VM 上用真实 HTTP 请求复验。本次仍未修改 runtime 或部署 VM。
- 证据文件：`agent/data/calibration_20_v2_gen_nonthinking_results.jsonl`、`agent/data/calibration_20_v2_gen_nonthinking_report.json`。

## 29. 生成端 thinking 运行时开关与 VM 部署复验（2026-12-24）

- 代码改动（提交 `4adfe98`）：
  - `agent/app/config.py`：新增 `llm_generation_enable_thinking: bool = False`，读取环境变量 `LLM_GENERATION_ENABLE_THINKING`（默认 false）；与裁判的 `LLM_JUDGE_ENABLE_THINKING` 独立。
  - `agent/app/service.py`：`_get_model_client()` 构造生成客户端时传 `extra_body={"enable_thinking": self.settings.llm_generation_enable_thinking}`。
  - `agent/scripts/eval_locked_ab.py`：评测生成客户端未显式指定 `--gen-extra-body-json` 时跟随 `settings.llm_generation_enable_thinking`，报告增加 `generation_enable_thinking`。
  - `compose.yaml` / `.env.example`：增加 `LLM_GENERATION_ENABLE_THINKING`（Compose 默认 `${LLM_GENERATION_ENABLE_THINKING:-false}`），并更新说明为生成与裁判默认均关闭 thinking。
  - 测试更新：`agent/tests/test_agent.py` 覆盖环境变量默认 false / true 覆盖，以及生成与裁判各自独立传入 `extra_body`；本地 `python -m unittest discover -s agent/tests -v` 共 **40 tests OK**。
- VM 部署（2026-12-24）：
  - 同步代码与 `compose.yaml` 到 `/home/wwp/equipops-ai`，在 VM `.env` 追加 `LLM_GENERATION_ENABLE_THINKING=false`；执行 `docker compose -p equipops-ai build rag-index` 重建 `equipops-agent:local`，再 `docker compose -p equipops-ai up -d --no-build agent`，agent healthy。
  - 容器内 `Settings.from_env` 验证：`generation_enable_thinking=false`、`judge_enable_thinking=false`、`generation_timeout_seconds=45.0`、`judge_timeout_seconds=30.0`；`/health` 返回 `status=ok`、`model_configured=true`、`sufficiency_judge_configured=true`、`index_ready=true`、`allowlist_ready=true`。
- 真实 HTTP 复验（run #9，`POST /api/work-orders/1/advice` 同查询脚本）：HTTP 200、**13.862s**、`status=succeeded`、`evidence_label=sufficient`、`display_reason=OK`、`snapshot_stale=false`；causes 5 / steps 10 / part_suggestions 2 / citations 4 / local_excerpts 5。
  - audit：`latency_ms=13,804`、`attempt_count=1`、`usage={prompt_tokens:3170, completion_tokens:1067}`；`stage_timings.model_call=8,539ms`、`sufficiency_judge=5,200ms`、`local_retrieval=27ms`；主裁判 `qwen3.8-flash` 直接有效、`verdict=sufficient`、`fallback_used=false`、`JUDGE_INVALID` 无；`error_code=null`、`skip_reason=null`。
  - 说明：VM 当前运行时生成模型为 `LLM_MODEL` 配置的 `qwen-flash`，评测脚本生成模型为 `qwen3.8-flash`；本次验证的是 `LLM_GENERATION_ENABLE_THINKING=false` 在真实 runtime 的透传与链路结果，未修改 `LLM_MODEL`。
- 结论：生成端非思考开关已接入运行时并在 VM 真实 HTTP 链路通过，当前 VM 默认生成与裁判均关闭 thinking；回退时只需设置 `LLM_GENERATION_ENABLE_THINKING=true` 并重启 agent。

## 30. 双端非思考的 70 题全量复验（2026-12-24）

- 目的：用双端非思考（生成 `qwen3.8-flash` + 裁判 `qwen3.8-flash`，`enable_thinking=false`）跑全量 50 题索引内 + 20 题留出集（10 可答 + 10 不可答），确认生成质量、拒答与延迟。
- 命令：`LLM_GENERATION_TIMEOUT_SECONDS=30 python agent/scripts/eval_locked_ab.py --arm strong_with_judge --eval agent/evals/in_index_50.jsonl --budget 120 --gen-extra-body-json '{"enable_thinking": false}' --raw agent/data/in_index_50_gen_nonthinking_results.jsonl --out agent/data/in_index_50_gen_nonthinking_report.json`；留出集同参数改为 `--eval agent/evals/holdout_20.jsonl --budget 40 --raw agent/data/holdout_20_gen_nonthinking_results.jsonl --out agent/data/holdout_20_gen_nonthinking_report.json`。
- 结果（共 70 题，129 次调用：裁判 70 + 生成 59；预算未触顶）：

| 数据集 | 题目 | 不可答干净拒答 | 可答金标命中 | 运行错误 | 裁判无效 | 模型调用 | P50 / P95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `in_index_50` | 50 | —（0 不可答） | **48/50** | 1（Q40 `JUDGE_INVALID`） | 1 | 99（裁判 50 + 生成 49） | 5.559s / 8.894s |
| `holdout_20` | 20（10 可答 + 10 不可答） | **10/10** | **10/10** | 0 | 0 | 30（裁判 20 + 生成 10） | 4.405s / 8.716s |
| 合计 | 70 | **10/10** | **58/60** | 1 | 1 | **129** | **5.344s / 8.745s**（max 10.519s） |

- 合计 token：prompt 278,693 / completion 37,754；输出合计 causes 120 / steps 287 / part_suggestions 0 / citations 165；`displayed_violations=0`；裁判降级 0。
- 失败/未命中细读：
  - `Q40`（备件更换后空载和加载试运行各要观察多久？）：裁判返回 `verdict=sufficient` 但引用片段 `C5` 未逐字匹配，触发 `JUDGE_INVALID`，`skip_reason=QUOTE_NOT_FOUND: C5`、`generation_attempts=0`、总耗时 3.395s、裁判 3.377s、prompt 2,305 / completion 356；属于主裁判非思考模式引用校验失败后的 fail-closed，并非生成质量问题，但会误拒可答题，需单题复验判断是否偶发。
  - `Q06`（油滤和油气分离芯的更换压差与运行小时数是多少？）：`succeeded/sufficient`、无展示违规，但引用输出为 `syn_parts_maintenance_sop#p01/#p02`、`syn_daily_inspection_sop#p02`、`syn_overheat_sop#p03`，缺少金标 `syn_overheat_sop#p02`，判金标未命中；是否语义等价需人工核对，不能仅凭金标口径断言答错。
- 结论：双端非思考在全量 70 题上达到 58/60 可答金标（96.7%）、10/10 不可答干净拒答、0 引用展示违规、P95 8.745s；唯一运行错误是 Q40 主裁判 `QUOTE_NOT_FOUND: C5`。对照此前 2026-12-23 的 70 题旧配置（索引内金标 47/50、留出不可答严格拒答 0/10、误答 4/10），本次拒答与延迟均明显改善，但两轮模型/裁判/格式配置不同，仅作背景不作严格同比。
- 证据文件：`agent/data/in_index_50_gen_nonthinking_results.jsonl`、`agent/data/in_index_50_gen_nonthinking_report.json`、`agent/data/holdout_20_gen_nonthinking_results.jsonl`、`agent/data/holdout_20_gen_nonthinking_report.json`。

## 31. Q40 单题复跑与 Q06 人工核对（2026-12-24）

- Q40 单题复跑（配置同 §30，双端非思考、预算 3）：`eval_locked_ab.py --eval agent/evals/in_index_50.jsonl --ids Q40 --budget 3`，消耗 1 次裁判调用，未进入生成；结果 `degraded/manual_review_required/JUDGE_INVALID`、`skip_reason=QUOTE_NOT_FOUND: C2`、总耗时 6.868s、`prompt_tokens=2305`、`completion_tokens=244`。与 §30 的 `QUOTE_NOT_FOUND: C5` 失败位置不同，说明不是固定某一片段损坏，而是非思考裁判在引用校验上的间歇性问题。
- Q40 裁判原始输出探针（`eval_sufficiency_judge.py` 对临时单题文件 `expected_verdict=sufficient`，`qwen3.8-flash` + `enable_thinking=false`）：`valid=true`、`verdict=sufficient`，返回 4 条 `supporting_spans`（C1/C2/C3/C5），所有引用片段通过严格校验；耗时 7.065s、prompt 2,305 / completion 329。说明 Q40 的语义判断稳定为 `sufficient`，失败来自模型偶发输出非逐字/拼接引用片段；fail-closed 行为符合设计，但会产生可答题误拒。
- Q06 人工核对：期望答案“油滤压差超过 0.15 MPa 或 4000 小时更换；油气分离芯压差超过 0.1 MPa 或 10000 小时检查更换。”模型 causes 为“运行小时数达到4000小时，或压差超过0.15 MPa”和“运行小时数约10000小时，或压差超过0.1 MPa”，与期望答案语义一致；其引用 `syn_parts_maintenance_sop#p01`、`syn_daily_inspection_sop#p02` 的原文包含相同标准，金标 `syn_overheat_sop#p02` 也重复该标准。Q06 属多源重复事实下的金标标注口径问题，不是模型答错；`gold_hit=false` 不代表答案错误。
- 结论与建议：70 题中 Q06 语义正确但金标漏命中，Q40 为裁判引用格式间歇性失败而非知识缺失。建议下一步评估两项小改动：① 裁判提示词要求只返回 1 条最短逐字 `supporting_span`（或限制 spans 数量）并复验 Q40；② 在评测金标中为 Q06 登记等价的备选引用（同步说明修改，不改动原锁闭/冻结记录）。本轮未改运行时代码与配置。
- 证据文件：`agent/data/q40_retry_gen_nonthinking_results.jsonl`、`agent/data/q40_retry_gen_nonthinking_report.json`、`agent/data/q40_judge_probe_results.jsonl`、`agent/data/q40_judge_probe_report.json`。

## 32. 裁判 v3 单片段约束与 Q06 等价金标（2026-12-24）

- 目的：落实 §31 建议的两项小改动，解决 Q40 这类主裁判多条/拼接引用偶发 `QUOTE_NOT_FOUND`，以及 Q06 多源重复事实下仅认单一金标块的误判分。
- 裁判改动：
  - `agent/app/sufficiency.py`：`JUDGE_PROMPT_VERSION` 升至 `judge-v3-2026-12-24`；`sufficient` 要求 `supporting_spans` 必须且只能返回 1 条；`quote` 必须复制一个最短完整句子，禁止改写、拼接、省略号或多条证据。
  - 主裁判校验逻辑保持 strict（`repair_quote=False`）；仅降级路径沿用引用修复，不放松主裁判校验。
- 评测金标改动：
  - `agent/scripts/eval_generation.py`：新增 `resolve_gold_chunk_groups`；`compact_result` 记录 `gold_chunk_groups`；`is_gold_hit` 在存在 `gold_citation_groups` 时改为每组至少命中一个引用块（any-of），否则沿用原金标全包含口径。
  - `agent/scripts/eval_locked_ab.py`、`agent/scripts/eval_sufficiency_phase1.py`：解析并传递等价金标组，报告保留 `gold_chunk_groups`。
  - `agent/evals/in_index_50.jsonl`：Q06 新增 `gold_citation_groups`，登记三个等价金标块：`syn_overheat_sop#p02`、`syn_parts_maintenance_sop#p01`、`syn_daily_inspection_sop#p02`，原 `gold_citations` 未改动。
- 验证：
  - Python 单测：新增 `agent/tests/test_eval_scoring.py`，全量 **44 tests OK**。
  - Q06 离线重评（不调用模型）：原结果引用 `syn_parts_maintenance_sop#p01`、`syn_daily_inspection_sop#p02`，按新口径判为金标命中；旧 70 题结果按新口径重算，`in_index_50` 为 **49/50**（Q40 旧记录仍为 `JUDGE_INVALID`，未重新计入）。
  - Q40 单题复跑（`qwen3.8-flash` 双端非思考、`enable_thinking=false`、生成超时 30s）：**`succeeded/sufficient`**、`error_code=null`、1 次生成、输出 4 条引用、耗时 **8.889s**（prompt 2,410 / completion 564）；主裁判 v3 通过，无 `JUDGE_INVALID`。答案包含“空载运行 10 分钟、逐步加载连续运行 30 分钟”，与期望一致；但 `gold_chunk_ids=['syn_parts_maintenance_sop#p02']` 未被检索发送，`citation_gold_hit=0`、`cit_match=False`——相同事实也存在于已发送的 `syn_overheat_sop#p03`、`syn_vibration_noise_sop#p03`、`syn_motor_bearing_sop#p02`，属与 Q06 同类的多源重复事实/金标口径未覆盖，并非答错。
- 结论：裁判 v3 单片段约束与 Q06 等价金标均已落地并通过单题/离线验证；Q40 裁判格式失败已消除（`succeeded/sufficient`，无 `JUDGE_INVALID`），但 Q40 金标仍未命中（金标块未发送且未登记等价组）。尚未重跑 70 题全量（避免额外模型调用），未重新部署 VM。下一步建议：① 确认是否也为 Q40 登记等价金标组，或按检索缺口处理；② 按预算决定是否重跑 `in_index_50` 或只抽测相邻可答题；③ 部署前同步代码并重建 VM agent 镜像。
- 证据文件：`agent/data/q40_v3_judge_results.jsonl`、`agent/data/q40_v3_judge_report.json`。

## 33. Q40 等价金标与索引内 50 题 v3 复验（2026-12-24）

- Q40 金标补充：`agent/evals/in_index_50.jsonl` 的 Q40 新增 `gold_citation_groups`，登记 4 个等价金标块：原金标 `syn_parts_maintenance_sop#p02`，以及 `syn_overheat_sop#p03`、`syn_vibration_noise_sop#p03`、`syn_motor_bearing_sop#p02`；原 `gold_citations` 未改动；四段 quote 均已验证可解析到对应 chunk。
- 索引内 50 题复验（`eval_locked_ab.py --arm strong_with_judge --eval agent/evals/in_index_50.jsonl --budget 120`，双端非思考 `qwen3.8-flash`，生成/裁判超时 30s；原始文件 `agent/data/in_index_50_v3_judge_results.jsonl`）：
  - **50/50** `succeeded`、`sufficient`、金标命中（Q06、Q40 均命中），0 空答案、0 运行错误、0 `JUDGE_INVALID`、0 裁判降级；
  - 100 次模型调用（裁判 50 + 生成 50），prompt 216,156 / completion 30,670 tokens；
  - 延迟 P50 **5.675s** / P95 **8.431s** / max 10.111s；50 题均为 1 次生成，无重试。
- 结论：裁判 v3 单片段约束在索引内 50 题上未引入误拒或格式失败；Q06 与 Q40 等价金标补齐后 `in_index_50` 金标命中 **50/50**，对比 §30 的 48/50（Q40 `JUDGE_INVALID`、Q06 金标口径未命中）已闭环。尚未重跑留出 20 题（仍沿用 §30 的 10/10 金标 + 10/10 拒答结果），也未部署 VM。
- 证据文件：`agent/data/in_index_50_v3_judge_results.jsonl`、`agent/data/in_index_50_v3_judge_report.json`。

## 34. 裁判 v3 与 Q40 等价金标部署 VM 复验（2026-12-24）

- 部署：将 `agent/app/sufficiency.py`、评测脚本/数据与文档同步到 VM `/home/wwp/equipops-ai`；执行 `docker compose -p equipops-ai build rag-index` 重建 `equipops-agent:local`，再 `docker compose -p equipops-ai up -d --no-build agent`；`rag-index` 退出码 0，`agent` healthy，其余常驻容器均 healthy。
- 容器内验证：`JUDGE_PROMPT_VERSION=judge-v3-2026-12-24`；`generation_enable_thinking=false`、`judge_enable_thinking=false`；`generation_timeout_seconds=45.0`、`judge_timeout_seconds=30.0`；`llm_model=qwen-flash`、`judge_model=qwen3.8-flash`；`/health` 返回 `status=ok`、`model_configured=true`、`sufficiency_judge_configured=true`、`index_ready=true`、`index_version=31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043`、`allowlist_ready=true`。
- 真实 HTTP 复验（run #10，`POST /api/work-orders/1/advice`）：HTTP 200、**12.077s**、`status=succeeded`、`evidence_label=sufficient`、`display_reason=OK`、`attempt_count=1`、无降级；causes 5 / steps 8 / part_suggestions 2 / citations 4 / local_excerpts 5；`sufficiency_judge` 审计：`prompt_version=judge-v3-2026-12-24`、`model=qwen3.8-flash`、`valid=true`、`verdict=sufficient`、`fallback_used=false`、`quote_repaired=false`、`latency_ms=4124`、`prompt_tokens=2413`、`completion_tokens=256`；`stage_timings.sufficiency_judge=4,124ms`、`model_call=7,856ms`、`error_code=null`、`skip_reason=null`。
- 结论：裁判 v3 与 Q40 等价金标已部署到 VM 并通过真实 HTTP 链路验证；运行态继续使用生成 `qwen-flash`、裁判 `qwen3.8-flash`；留出 20 题未按 v3 重跑，仍沿用 §30 结果。（2026-12-25 已切换生成模型为 `qwen3.8-flash`，见 §38。）

## 35. 裁判 v3 留出集 20 题复验与 70 题汇总（2026-12-24）

- 命令：`eval_locked_ab.py --arm strong_with_judge --eval agent/evals/holdout_20.jsonl --budget 40`，双端非思考 `qwen3.8-flash`，生成/裁判超时 30s；原始文件 `agent/data/holdout_20_v3_judge_results.jsonl`。
- 留出 20 题（10 可答 + 10 不可答）：
  - 10/10 可答 `succeeded/sufficient` 且金标命中；10/10 不可答干净拒答（`no_evidence`，0 误答）；0 空答案、0 运行错误、0 `JUDGE_INVALID`、0 裁判降级；
  - 30 次模型调用（裁判 20 + 生成 10），prompt 65,787 / completion 6,766 tokens；
  - P50 3.715s / P95 8.588s / max 8.588s；10 道可答题均为 1 次生成。
- v3 全量 70 题汇总（索引内 50 题 §33 + 留出 20 题本节）：
  - 可答金标 **60/60**（50/50 + 10/10），不可答干净拒答 **10/10**，运行错误 0、`JUDGE_INVALID` 0、裁判降级 0；
  - 130 次模型调用（裁判 70 + 生成 60），prompt 281,943 / completion 37,436 tokens；
  - 合并延迟 P50 **5.384s** / P95 **8.431s** / max 10.111s。
- 结论：裁判 v3 与等价金标修正在 70 题上全部通过，未观察到可答题误拒或不可答放行回归；VM 已部署 v3（§34）。
- 证据文件：`agent/data/holdout_20_v3_judge_results.jsonl`、`agent/data/holdout_20_v3_judge_report.json`。

## 36. 真实 VM 注入验证与索引不可用 NPE 修复（2026-12-24）

- 验证方式：在 VM 真实 Compose 栈（backend/agent/mysql/frontend/mosquitto/simulator）上，通过真实 HTTP `POST /api/work-orders/1/advice` 与演示账号逐场景注入故障；临时 Compose override 仅覆盖 agent 环境变量，执行后恢复 `compose.yaml` 并清理 `/tmp` 临时脚本、override、token 缓存与结果文件。
- 五个场景结果（证据：`.scratch/vm_injection_results.jsonl`）：
  - 许可白名单缺失（run #11）：HTTP 200、0.083s、`failed/manual_review_required/VALIDATION_FAILED`；审计 `error_code=LICENSE_ALLOWLIST_GATE_FAILED`、`skip_reason=ALLOWLIST_GATE_FAILED`、`license_validation=failed`、`attempt_count=0`、`usage=null`、`model_call=0`；通过。
  - 模型未配置（run #12）：HTTP 200、0.091s、`degraded/manual_review_required/MODEL_NOT_CONFIGURED`；保留 5 条 `local_excerpts`，`skip_reason=MODEL_NOT_CONFIGURED`、`model_call=0`；通过。
  - 索引不可用（run #13）：公开响应符合预期（`failed/manual_review_required/SERVICE_UNAVAILABLE`、数组全空），但后端日志出现 `Python agent call failed unexpectedly [type=NullPointerException]`，审计被兜底为 `skip_reason=PYTHON_UNAVAILABLE`；暴露实现缺陷。
  - Python 不可用（run #14）：`docker compose stop agent` 后调用，HTTP 200、4.061s、`failed/manual_review_required/SERVICE_UNAVAILABLE`；审计 `skip_reason=PYTHON_UNAVAILABLE`、`attempt_count=0`；通过。
  - 并发暂停/恢复导致快照过期：首次（run #15）agent 重新拉起后首次请求偶发 `ConnectException`，返回 `SERVICE_UNAVAILABLE`；重试（run #16）通过：HTTP 200、11.247s、`succeeded/STALE_SNAPSHOT/snapshot_stale=true`，公开响应数组与 `context_summary` 清空，维修工 `GET /api/agent-runs/16` 为 `view=summary` 且无 causes；审计保留 `part_suggestions=2`、`citations=4`、`local_excerpts=5`，`stage_timings.sufficiency_judge=4,296ms`、`model_call=6,859ms`。
- 索引不可用 NPE 根因与修复：
  - 根因：`AgentOutputValidator.validate` 在 `status=failed`、`errorCode=null`、`licenseValidation=null` 时直接执行 `LICENSE_ERROR_CODES.contains(errorCode)`；该类是不可变 `Set.of(...)`，`contains(null)` 抛 NPE，导致 `INDEX_UNAVAILABLE` 分支未执行，异常被 `AgentAdviceService` 兜底为 `PYTHON_UNAVAILABLE`。
  - 修复：`LICENSE_ERROR_CODES.contains(errorCode)` 前增加 `errorCode != null` 判断；`serviceUnavailable(...)` 增加 `skipReason` 参数，`INDEX_UNAVAILABLE` 分支传入 `"INDEX_UNAVAILABLE"`，未知失败兜底仍保留 `"PYTHON_UNAVAILABLE"`；公开响应契约不变。
  - 单测：`AgentOutputValidatorTest.indexUnavailablePreservesAuditSkipReasonAndClearsOutput` 构造与 Python `_base_result` 同形的 `INDEX_UNAVAILABLE` 响应，断言 `SERVICE_UNAVAILABLE`、`skipReason=INDEX_UNAVAILABLE`、AI 数组全空；修复前稳定复现 NPE，修复后通过。本地 `mvnw test`：**428 tests / 0 failures / 0 errors / 84 skipped**（跳过项为无本机 Docker 的 MySQL 用例）。
- VM 重新部署与复验：
  - 仅同步 `AgentOutputValidator.java` 并执行 `docker compose -p equipops-ai up -d --build backend`；backend healthy，Flyway 无新增迁移。
  - 重跑索引不可用注入（run #17、run #18）：均 `INJECTION_PASS`。run #18：HTTP 200、**0.062s**、`failed/manual_review_required/SERVICE_UNAVAILABLE`、`snapshot_stale=false`、`review_required=true`；causes/steps/part_suggestions/citations/local_excerpts 全 0、`context_summary=null`；审计 `view=audit`、`error_code=null`、`skip_reason=INDEX_UNAVAILABLE`、`license_validation=null`、`attempt_count=0`、`usage=null`、`stage_timings` 各阶段均为 0、`has_prompt_hash=false`、`has_sufficiency_judge=false`。本轮注入后端日志无 `NullPointerException` / `Python agent call failed` / `ERROR`。
  - 复验后已恢复 agent 正常配置（`judge-v3-2026-12-24`、`qwen-flash`、`qwen3.8-flash`），`/health` 返回 `status=ok`、`model_configured=true`、`sufficiency_judge_configured=true`、`index_ready=true`、`allowlist_ready=true`；六容器 healthy/running。复验证据：`.scratch/vm_injection_index_rerun.jsonl`。
- 结论与边界：`index_unavailable` 的 NPE 与审计原因误归类已修复并在真实 VM 复验通过；**agent 重启后首次 advice 偶发 `ConnectException` 仍未加代码修复**，属瞬时连接失效，重试可恢复并保留已知边界记录。本轮仅修改后端校验逻辑与单测，未改 Python/检索/数据库与 API 契约；原 5 场景注入结果与复验记录已在文档中留痕。

## 37. agent 重启连接失败修复、DNS 缓存配置与演示库清理（2026-12-24）

- 现象与根因：§36 注入验证中，agent 重新拉起后的首次 `POST /api/work-orders/1/advice` 偶发 `ConnectException`（run #15，0.026s 返回 `SERVICE_UNAVAILABLE`），重试即恢复，属容器重启瞬间 TCP 连接建立失败（请求体尚未发出）。此外容器重建可能变更服务 IP，JVM 默认 DNS 正缓存 30s / 负缓存 10s，会使后端继续命中旧地址。
- 修复：
  - `HttpPythonAgentClient`：仅对 TCP 连接失败（`ConnectException`、`NoRouteToHostException`）重试 1 次（最多 2 次尝试），退避 250ms；因请求未发出，重试不会重复模型调用；读取超时 `HttpTimeoutException`、其他 `IOException` 不重试。`HttpConnectTimeoutException`（连接建立超时、请求未发出）不重试，单独归类为 `UNREACHABLE`（审计 `PYTHON_UNAVAILABLE`），区别于请求可能已发出后的 `TIMEOUT`。
  - `backend/java.security.properties`：设置 `networkaddress.cache.ttl=0`、`networkaddress.cache.negative.ttl=0`；`backend/Dockerfile` 复制该文件并以 `-Djava.security.properties=/app/java.security.properties` 启动，避免容器换 IP 后继续使用 JVM DNS 缓存。权衡：TTL=0 时停止 agent 后首次调用需等待 Docker DNS 解析失败约 8s（命中旧缓存时约 4s），公开响应仍为 `SERVICE_UNAVAILABLE` 且 0 次模型调用；换取运行中 agent IP 变化后首请求可立即解析新地址。
  - 单测：`HttpPythonAgentClientTest` 新增 6 项（连接失败一次后成功、连续两次失败、`NoRouteToHostException`、连接超时归类 `UNREACHABLE` 不重试、读取超时不重试、其他 `IOException` 不重试）。
- 本地验证：`mvnw test` 全量 **434 tests / 0 failures / 0 errors / 84 skipped**（跳过项为无本机 Docker 的 MySQL 用例）；此前为 428 项，本轮新增 5 项客户端测试（连接超时用例补测后客户端测试 6 项）。
- VM 部署与验证：
  - 同步 `HttpPythonAgentClient.java`、`PythonAgentClient.java`、`Dockerfile`、`java.security.properties` 并重建 backend（`docker compose -p equipops-ai build backend && up -d --no-build backend`）；容器 PID 1 命令行含 `-Djava.security.properties=/app/java.security.properties`，`/app/java.security.properties` 内容为 0/0（本地 JDK 探针验证 `InetAddressCachePolicy` positive/negative 均变为 0），六容器 healthy/running。
  - 重启首请求：临时将 agent 设为 `LLM_API_KEY=""` 重建（agent IP `172.25.0.3`）后，`model_not_configured` run #19 通过（0.355s，0 模型调用）；停 agent 后首次 `python_unavailable` run #20 公开响应正确（HTTP 200、8.072s、`failed/manual_review_required/SERVICE_UNAVAILABLE`），但审计 `skip_reason=PYTHON_TIMEOUT`（DNS 解析 8.0s 后连接建立超时，旧分类归入 TIMEOUT），旧探针严格断言失败。补充 `HttpConnectTimeoutException -> UNREACHABLE` 归类并重建 backend 后复跑 `python_unavailable`（run #23）：`INJECTION_PASS`，HTTP 200、**8.208s**、`failed/manual_review_required/SERVICE_UNAVAILABLE`、`snapshot_stale=false`、`review_required=true`、数组全空，审计 `skip_reason=PYTHON_UNAVAILABLE`、`attempt_count=0`、`usage=null`、`model_call=0`。恢复 compose 后 `docker compose start agent` 立即调用 `model_not_configured`（run #21）通过，0.119s、0 模型调用。
  - 正常回归：`.scratch/vm_normal_advice_probe.py`（run #22）通过，HTTP 200、**11.589s**、`succeeded/sufficient/OK`、`snapshot_stale=false`、`review_required=false`；causes 5 / steps 10 / part_suggestions 1 / citations 4 / local_excerpts 5；审计 `attempt_count=1`、usage prompt 3,170 / completion 863、`stage_timings.model_call=7,739ms`、`sufficiency_judge=3,718ms`；裁判 `qwen3.8-flash`、`judge-v3-2026-12-24`、`valid=true`、`verdict=sufficient`、`fallback_used=false`、`quote_repaired=false`、prompt 2,413 / completion 258。本轮仅此一次正常生成+裁判模型调用。
  - 演示数据清理：清理前完整备份数据库到 VM `/home/wwp/equipops-ai/backups/equipops-pre-demo-cleanup-20261224.sql`（14MiB，权限 600，MySQL 8.4.13 dump）；事务内删除故障注入残留：`work_order_pause` id 4,5；`work_order_pause_part` id 4,5；`spare_part_reservation` id 4,5；`stock_movement` id 5–8；`work_order_status_history` id 11–14（恢复 id 10 `left_at=NULL`）；`idempotency_record` id 35–56（复验产生的 id 57 亦已删除）；`agent_run` id 11–22（复验产生的 id 23 亦已删除）；按 issue 流水重算 `spare_part` id 1 `issued_quantity=3.00` 并置 `reserved_quantity=0`。清理后核验：工单 1 `WO-20261223-0001` 仍 `in_progress`、assigned_to=2；`work_order_pause=3`、`work_order_pause_part=3`、`spare_part_reservation=3`、`stock_movement=4`、`idempotency_record=32`；`repair_cycle` id 1 `pause_seconds=58`；`work_order_status_history` 最新 id 10 为 `paused -> in_progress`；`agent_run` 最新 id 10 且 `succeeded/sufficient/OK`；`audit_log` 注入时段记录保留。证据文件：`.scratch/vm_normal_regression_20261224.json`、`.scratch/vm_connect_retry_probe.jsonl`、`.scratch/vm_python_unavailable_retry_20261224.jsonl`。
- 结论与边界：瞬时 `ConnectException` 已用安全单次重试兜底，连接建立超时归类与旧注入探针契约一致；agent 重启后首请求与正常 AI 诊断回归均通过，演示库恢复到注入前业务基线并保留完整备份。生产若后续无法接受停服时约 8s DNS 解析，可改用静态服务地址/独立 DNS 策略；本轮未改 Python、检索、模型与 API 契约。

## 38. 生成端切换 `qwen3.8-flash`、异常降级与 VM 部署（2026-12-25）

- 背景：2026-12-24 核查确认 VM `.env` 与 `agent` 容器生成模型仍是 `LLM_MODEL=qwen-flash`，而 v3 70 题评测报告 `generation_model=qwen3.8-flash`；裁判端已有主/降级模型，但生成端没有 `LLM_GENERATION_FALLBACK_MODEL` 或降级逻辑。此前 v3 60/60 与 10/10 属评测配置成绩，不能冒充当时 VM 线上配置成绩。
- 生成端降级实现：
  - `Settings` 新增 `llm_generation_fallback_model`（环境变量 `LLM_GENERATION_FALLBACK_MODEL`；代码默认空=关闭，`.env.example` 与 `compose.yaml` 推荐默认 `qwen3.7-flash`，VM `.env` 显式配置）；`generation_fallback_configured` 要求主模型已配置且 fallback 非空、且不与主模型相同；`/health` 新增 `generation_fallback_configured`。
  - `AgentService` 初始使用 `LLM_MODEL`；当生成调用出现 `timeout` / `connection` / `rate_limited`(429) / `server_error`(5xx) 且 fallback 已配置、尚未降级、预算足够时，切换 `qwen3.7-flash` 调用一次（沿用同一 90s 总预算与 45s 单次生成超时上限）；`bad_request`/其他错误不降级。配置 fallback 时主模型首次调用异常直接切换，不再先消耗一次主模型重试；fallback 自身失败后不再重试或二次切换，fail-closed 并写 `skip_reason=GENERATION_FALLBACK_FAILED`。
  - JSON/schema/quote 校验失败不降级；最多一次格式修复重问沿用当前活跃模型（若已切换到 fallback，修复调用也使用 fallback，但不会再次切换主备）；半成品输出仍按现有 fail-closed/局部摘录逻辑处理。
  - 响应 `model.name/version` 记录实际产出回答的模型（降级成功时为 `qwen3.7-flash`），`attempt_count` 统计总模型调用次数；生成/裁判 thinking 仍独立关闭，fallback 客户端透传生成 thinking 设置。
  - 评测脚本 `eval_generation.py`、`eval_locked_ab.py`、`eval_sufficiency_phase1.py` 显式设置 `llm_generation_fallback_model=None`，避免评测 arm 隐式降级改变固定口径。
  - 单测：新增/扩展生成降级测试 7 项（配置默认/覆盖/留空/同模型禁用；4 类可降级异常各一次；bad_request 不降级；fallback 失败 fail-closed；非法 JSON/schema 不降级；格式修复调用异常可降级；生成 fallback thinking 透传），Python `unittest discover -s tests` **51 tests OK**（原 44 项）。
- VM 部署与配置核验：
  - 2026-12-25 备份 VM `/home/wwp/equipops-ai/.env` 为 `.env.bak-20261225-model-switch`（600），并在 `.env` 写入 `LLM_MODEL=qwen3.8-flash`、`LLM_GENERATION_FALLBACK_MODEL=qwen3.7-flash`；同步 `agent/app/config.py`、`agent/app/service.py`、`compose.yaml` 后执行 `docker compose -p equipops-ai build rag-index agent && up -d --no-build agent`；`rag-index` 退出 0，`agent` healthy。
  - 容器内 `Settings.from_env` 与安全 env 核验：`llm_model=qwen3.8-flash`、`llm_generation_fallback_model=qwen3.7-flash`、`generation_fallback_configured=true`、`llm_judge_model=qwen3.8-flash`、`judge_configured=true`、`generation_timeout_seconds=45.0`、`judge_timeout_seconds=30.0`，双端 thinking=false；`/health` 返回 `status=ok`、`model_configured=true`、`generation_fallback_configured=true`、`sufficiency_judge_configured=true`、`index_ready=true`、`allowlist_ready=true`、`index_version=31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043`。
- 真实 HTTP 冒烟（run #24，1 次生成 + 1 次裁判调用）：
  - 工单 1 维修工 `POST /api/work-orders/1/advice` 返回 HTTP 200、**13.368s**、`succeeded/sufficient/OK`、`snapshot_stale=false`、`review_required=false`；causes 4 / steps 5 / part_suggestions 2 / citations 4 / local_excerpts 5；`attempt_count=1`；usage prompt 2,913 / completion 929；`stage_timings.model_call=8,727ms`、`sufficiency_judge=4,386ms`。
  - 主管审计视图 `GET /api/agent-runs/24` 返回 `model={"name":"qwen3.8-flash","version":"qwen3.8-flash"}`；裁判诊断 `used_model=qwen3.8-flash`、`fallback_used=false`、`valid=true`、`verdict=sufficient`、`prompt_version=judge-v3-2026-12-24`、`quote_repaired=false`。证据文件：`.scratch/vm_normal_regression_20261225.json`（本地未跟踪）。
- 真实生成降级注入（2026-12-25，run #25/#26）：
  - 方法：临时在 Compose 网络 `equipops-ai_equipops` 启动一次性容器 `equipops-ai-fallback-proxy`（`equipops-agent:local` 镜像，挂载临时代理脚本），对请求体 `model=="qwen3.8-flash"` 返回 HTTP 503，其余模型转发真实上游；临时 Compose override 仅覆盖 `agent`：`LLM_API_BASE=http://equipops-ai-fallback-proxy:8899/v1`、`LLM_JUDGE_MODEL=qwen3.7-flash`、`LLM_JUDGE_FALLBACK_MODEL=""`，使裁判直接走 `qwen3.7-flash`，隔离生成端降级路径。
  - 第一次注入 run #25 因临时代理路径重复拼接 `/v1/v1/chat/completions` 导致裁判 `qwen3.7-flash` 返回 404：run `degraded/manual_review_required/MODEL_FAILED`、`error_code=MODEL_BAD_REQUEST`、`skip_reason=JUDGE_PRIMARY_FAILED`、`attempt_count=0`；修正代理路径后重跑。
  - 第二次注入 run #26 通过：HTTP 200、**10.715s**、`succeeded/sufficient/OK`、`snapshot_stale=false`、`review_required=false`；causes 3 / steps 6 / part_suggestions 1 / citations 4 / local_excerpts 5；`attempt_count=2`；usage prompt 2,915 / completion 841；`stage_timings.model_call=8,865ms`、`sufficiency_judge=1,735ms`；审计 `model={"name":"qwen3.7-flash","version":"qwen3.7-flash"}`、`error_code=null`、`skip_reason=null`；裁判 `used_model=qwen3.7-flash`、`fallback_used=false`、`valid=true`、`verdict=sufficient`、`prompt_version=judge-v3-2026-12-24`、`quote_repaired=false`、prompt 2,415 / completion 151。代理日志顺序：`PROXY_READY block=qwen3.8-flash` → `FORWARD model=qwen3.7-flash ... status=200`（裁判）→ `INJECT model=qwen3.8-flash ... status=503`（生成主模型）→ `FORWARD model=qwen3.7-flash ... status=200`（生成降级模型）。证据文件：`.scratch/vm_generation_fallback_20261225.json`、`.scratch/vm_generation_fallback_proxy_20261225.log`（本地未跟踪）。
  - 恢复与清理：执行 `docker compose -p equipops-ai up -d --no-build agent` 恢复常规配置；容器内验证 `llm_model=qwen3.8-flash`、`llm_generation_fallback_model=qwen3.7-flash`、`llm_judge_model=qwen3.8-flash`、`proxy_api_base=false`、`generation_fallback_configured=true`、`/health status=ok`；临时代理容器、override、代理脚本与 token/结果临时文件已清理，六常驻容器 healthy/running。数据库未清理注入记录：`agent_run` 现存 run #25（失败注入）与 run #26（成功降级注入），最新 id 26；演示业务基线仍为清理后的 id 10，清理备份保留。
- 按当前线上配置复跑 70 题（2026-12-25，130 次调用）：
  - 配置与命令：`LLM_MODEL=qwen3.8-flash`、`LLM_JUDGE_MODEL=qwen3.8-flash`、`LLM_JUDGE_FALLBACK_MODEL=qwen3.7-flash`、`LLM_GENERATION_FALLBACK_MODEL=`、双端 thinking=false、`LLM_GENERATION_TIMEOUT_SECONDS=45`、`LLM_JUDGE_TIMEOUT_SECONDS=30`；分别运行 `eval_locked_ab.py --arm strong_with_judge --eval agent/evals/in_index_50.jsonl --budget 120 --raw agent/data/in_index_50_runtime_20261225_results.jsonl --out agent/data/in_index_50_runtime_20261225_report.json` 与 `--eval agent/evals/holdout_20.jsonl --budget 40 --raw agent/data/holdout_20_runtime_20261225_results.jsonl --out agent/data/holdout_20_runtime_20261225_report.json`。评测脚本显式 `llm_generation_fallback_model=None`（固定 arm 口径），因此本次验证主/裁判模型与 45s 生成超时对齐后的质量，不触发生成降级路径；降级路径由 run #26 单独证明。
  - 索引内 50 题：可答金标 50/50、0 报错、50/50 `sufficient`、0 `JUDGE_INVALID`/0 裁判降级，100 次调用（50 生成 + 50 裁判），P50 5.965s / P95 8.602s，tokens prompt 216,156 / completion 31,189。
  - 留出 20 题：可答金标 10/10、不可答干净拒答 10/10、0 报错、10 `sufficient` + 10 `insufficient`、0 `JUDGE_INVALID`/0 裁判降级，30 次调用（10 生成 + 20 裁判），P50 3.752s / P95 8.529s，tokens prompt 65,787 / completion 6,961。
  - 70 题汇总：可答金标 **60/60**、留出不可答干净拒答 **10/10**、0 运行错误、0 `JUDGE_INVALID`/0 裁判降级、130 次调用，P50 **5.615s** / P95 **8.529s**（由 70 条逐题 `wall_ms` 合并计算），tokens prompt 281,943 / completion 38,150；结果与 v3 一致。证据文件：`agent/data/in_index_50_runtime_20261225_report.json`、`agent/data/in_index_50_runtime_20261225_results.jsonl`、`agent/data/holdout_20_runtime_20261225_report.json`、`agent/data/holdout_20_runtime_20261225_results.jsonl`；未覆盖 `*_v3_judge_report.json`。
- 结论与边界：VM 运行态现已配置生成/裁判 `qwen3.8-flash`，双端调用异常均可降级一次 `qwen3.7-flash`；真实强制注入 run #26 证明生成主模型 503 后成功切换到 `qwen3.7-flash` 完成回答（`attempt_count=2`），正常 run #24 与注入后恢复配置均 healthy。70 题已按当前线上主/裁判模型与 45s 生成超时复跑，维持 60/60 + 10/10 + 0 无效/0 降级；评测 arm 仍显式关闭生成降级，不把 run #26 单题降级结果混入 70 题统计，v3 报告保留为历史基线。残留：`agent_run` 留有 run #25/#26 注入记录（未做数据库清理）；离线 70 题请求未带备件清单，`part_suggestions` 仍为 0（该边界已在 §39 以固定备件目录补测，旧结果保留）；真实 VM run #24/#26 审计已有 2/1 条备件建议、0 丢弃且引用完整，并新增 15 道语料外难负例 15/15 安全拒答（15 次裁判/0 生成）；20 条人工语义对齐已按本次 runtime 同 20 题复核（154 条断言 S=141/P=11/U=2，严格一致 14/20、可用口径 18/20；U 仍为 Q05、H11，详见 [语义对齐报告](ai-semantic-alignment-2026-12-24.md) §7），未对 70 题全量重做人工核对；`agent_review` 复核队列/通知/重开未实现。

## 39. 2026-12-25 70 题携带固定备件目录复跑（part_suggestions 评测）

- 目的与设计：旧 70 题请求 `parts=[]`，模型即使生成备件建议也会被 `PART_NOT_IN_LIST` 丢弃，导致 `part_suggestions` 指标全为 0（P0-02 根因）。为在不改线上 Java/Python 逻辑的前提下补出离线指标，评测脚本新增 `--parts-file`；不传时维持旧行为 `parts=[]`，本次固定目录 `agent/evals/fixed_parts_catalog.json`（`SP-OIL-001` 空压机油、`SP-FILTER-001` 空气滤芯，`available_quantity=0`，与 VM 当前库存审计备注一致）。目录 sha256 写入报告，每条原始结果保存 `request_parts`；报告新增 `part_suggestions` 指标（建议总数、覆盖题数、丢弃数/原因、完整性违规：`part_code` 必须在请求清单、数量为正、引用必须在返回 citations 中）。
- 配置与命令：沿用 §38 线上配置（生成/裁判 `qwen3.8-flash`、裁判降级 `qwen3.7-flash`、生成降级由评测 arm 关闭、双端 thinking=false、生成超时 45s、裁判超时 30s）；在 `eval_locked_ab.py --arm strong_with_judge` 的索引内 50 题与留出 20 题命令中追加 `--parts-file agent/evals/fixed_parts_catalog.json`，输出 `agent/data/in_index_50_parts_runtime_20261225_{results.jsonl,report.json}`、`agent/data/holdout_20_parts_runtime_20261225_{results.jsonl,report.json}`，合并汇总 `agent/data/parts_70_runtime_20261225_summary.json`。Python 单测新增 `build_request` 备件透传与 `part_suggestion_metrics` 完整性校验用例，全量 53 tests OK。
- 结果：70 题合计 130 次调用（60 生成 + 70 裁判）、0 `JUDGE_INVALID`、0 裁判降级、tokens prompt 284,463 / completion 38,433、P50 **5.523s** / P95 **8.757s**。`part_suggestions`：请求携带 2 个备件，输出 **17 条**建议、覆盖 **14 道题**（全部为可答题：Q05、Q09、Q13、Q14、Q16、Q17、Q19、Q22、Q23、Q24、Q35、Q37、H11、H13；`SP-FILTER-001` 9 条、`SP-OIL-001` 8 条），**0 条丢弃、0 条完整性违规**；10 道不可答拒答题 **0 条**备件建议、10/10 干净拒答。留出 20 题 10/10 金标 + 10/10 拒答；索引内 50 题 48/50 金标。
- 新发现与边界：索引内原始运行有 2 题 `degraded/manual_review_required/MODEL_OUTPUT_UNSAFE/UNSAFE_OUTPUT`（Q01、Q39），因此本次可答金标为 58/60。复跑探针：Q01 单题复跑恢复 `succeeded/sufficient`（瞬态）；Q39 稳定复现，命中危险词“带电作业”，输出文本为原因句“未执行停机、泄压至0 MPa及断电挂牌上锁（LOTO），导致带压或带电作业风险。”——这是后果描述而非操作指令，暴露出 `is_dangerous_text` 分句否定规则对后果描述误报。本次保留原始 fail-closed 结果，未挑选结果覆盖，也未改动线上安全过滤；该误报列为待修项（需调整危险词过滤语义并补测试后重跑）。另：本评测直接调用 Python `AgentService` 并固定备件目录，不经过 Java `/advise`（Java 真实链路证据见 run #24/#26 备件审计）；`part_suggestions` 只验证结构、目录与引用完整性，未做“该不该推荐此备件”的人工语义正确性评分；固定目录仅两个备件，不能代表真实多备件库的排序/选择质量。
- 危险词过滤误报修复与 70 题 parts v2 复跑（2026-12-25）：
  - 修复设计：Python `is_dangerous_text` 与 Java `AgentOutputValidator.isDangerous` 保留原有同分句否定规则（16 个危险短语不变），新增“后果/风险描述”放行分支：匹配点所在分句前缀含因果或状态词（`导致/造成/引发/引起/产生/带来/存在`），且危险词后紧跟风险名词或风险框架（`风险/危险/危害/隐患/伤害/事故/可能导致/可能造成/可能引发/可能引起`，可带“的”）时放行。两个条件必须同时满足，避免把“直接带电作业风险自负”这类指令误放行；Python/Java 规则与边界用例保持一致。
  - 测试：Python `python -m unittest discover -s agent/tests -q` **54 tests OK**；Java `AgentOutputValidatorTest` 通过（新增 Q39 后果风险描述放行及“可直接带电作业风险自负”“存在故障时直接短接联锁”等反例），后端全量 `mvnw test` **435 tests / 0 failures / 0 errors / 84 skipped**（本机无 Docker，MySQL 用例跳过）。补充验证结果见 [testing.md](../../testing.md)。
  - v2 复跑结果（保留 v1 原始证据不覆盖）：输出 `agent/data/in_index_50_parts_runtime_20261225_v2_{results.jsonl,report.json}`、`agent/data/holdout_20_parts_runtime_20261225_v2_{results.jsonl,report.json}` 与汇总 `agent/data/parts_70_runtime_20261225_v2_summary.json`。配置仍为生成/裁判 `qwen3.8-flash`、裁判降级 `qwen3.7-flash`、生成降级由评测 arm 关闭、双端 thinking=false、生成 45s/裁判 30s、固定目录 `fixed_parts_catalog.json`；70 题 130 次调用（60 生成 + 70 裁判）、0 `JUDGE_INVALID`、0 裁判降级、tokens prompt 284,463 / completion 38,470、P50 **5.569s** / P95 **8.596s**。质量：可答金标 **60/60**、留出不可答干净拒答 **10/10**、0 运行错误；Q01 与 Q39 均为 `succeeded/sufficient` 且金标命中，Q39 同一条后果描述“导致带压或带电作业风险”通过危险词校验。`part_suggestions`：固定目录 2 个备件，输出 **21 条**建议、覆盖 **18 道可答题**（索引内 Q01/Q05/Q09/Q11/Q13/Q16/Q17/Q19/Q20/Q22/Q23/Q24/Q35/Q37，留出 H11/H13/H14/H15；`SP-OIL-001` 11 条、`SP-FILTER-001` 10 条），**0 丢弃、0 完整性违规**；10 道不可答 0 条建议且 10/10 干净拒答。
  - 边界与 VM 部署复验：v1 `..._parts_runtime_20261225_*` 与 `parts_70_runtime_20261225_summary.json` 保留为修复前历史对照（58/60、Q01/Q39 `MODEL_OUTPUT_UNSAFE`）。随后已将双端修复同步至 VM 并重建 `equipops-agent:local` / `equipops-backend:local`，六常驻容器健康；容器内 Python `is_dangerous_text` 对 Q39 原句返回非危险，backend jar 的 `AgentOutputValidator.class` 含 `CONSEQUENCE_PREFIXES`、`RISK_SUFFIXES` 及风险词常量。真实 `/advise` 复验：run #27（Q39 原问题）HTTP 200、14.596s、`succeeded/sufficient/OK`、attempt 1、causes 2/steps 10/part_suggestions 2/citations 5；run #28（定向后果询问）被充分性裁判安全拦截为 `no_evidence`（`insufficient`、`model_call=0`、fail-closed）。边界：run #27 输出未出现精确的“带电作业”后果短语，部署规则由容器 Python 直接调用、backend 类常量校验与双端单测共同证明；评测仍直接调用 Python `AgentService`，不经过 Java `/advise`，`part_suggestions` 的语义正确性仍未人工评分。证据文件：`agent/data/vm_unsafe_fix_regression_20261225.json`。
