# EquipOps AI P0 问题与修复总账（截至 2026-12-24）

> 用途：汇总第三阶段只读 AI 已发现的问题、根因、处理、验证与残留风险，便于复核和面试复盘。详细过程以各专项报告为准；本表不重复全部逐题数据。

## 1. 问题总表

| 编号 | 问题 | 根因 | 处理与验证 | 状态 / 残留风险 | 详细记录 |
|---|---|---|---|---|---|
| P0-01 | 留出不可答题误答；索引内引用冗余、TSR 偏低 | `qwen-flash` 未稳定区分“检索相关”与“能直接回答”；强化 Prompt 会压低可答题完整率 | 完成 70 题基线评测；三版 Prompt 收紧在 30/20 题门禁均未达标，恢复基线 Prompt 并停止扩量 | 未解决（语义层）；引用精确率 28.0%、TSR 40/50、留出严格拒答 0/10 | [ai-generation-eval-2026-12-23.md](ai-generation-eval-2026-12-23.md) §1–§6；[ai-p0-revision-2026-12-23.md](ai-p0-revision-2026-12-23.md) §1–§4 |
| P0-02 | Q37 返回 `sufficient` 但 `causes`/`steps`/`part_suggestions`/引用全空 | 评测请求 `parts=[]`，模型生成的备件建议被 `PART_NOT_IN_LIST` 丢弃；空壳归一化只改标签，未修复实际问答 | 后校验将 `sufficient` 且无冲突、四数组全空的输出归一化为 `no_evidence`；`eval_generation.py` 增加 `--ids`；真实 JSON mode A 批中 Q37/Q48 仍返回 `no_evidence` | 已缓解（空壳被拦截）；根因未完全解决（示例代码查询与实时领用建议未区分） | [ai-p0-revision-2026-12-23.md](ai-p0-revision-2026-12-23.md) §2.2、§4、§6.1；[ai-structured-output-2026-12-24.md](ai-structured-output-2026-12-24.md) §4.2 |
| P0-03 | Java 与 Python 对危险词否定判断不一致，正确禁令会在 Java 链路被降级 | Python 检查匹配点前 24 个码点同分句否定；Java 只检查前 4 字是否紧邻否定词 | Java 对齐 Python 同分句规则（向前最多 24 个 Unicode 码点，遇最近标点截断分句，含否定词则放行），不扩 16 词表；Python 19 项、`AgentOutputValidatorTest` 11 项、本地全量 424 项通过（84 项 MySQL 跳过），离线重放四轮记录双端均 0 误报 | 已修复（本机）；VM `agent` 镜像未重建复验 | [ai-p0-revision-2026-12-23.md](ai-p0-revision-2026-12-23.md) §6.1–§6.2；[testing.md](testing.md) §12 |
| P0-04 | 旧“对照完整回答”指标存在偏差，纯步骤题被扣分，编造参数仍可能得满分 | 指标要求金标命中且 `causes`、`steps` 均非空，不等于语义正确 | 外部复核确认偏差：v2 少拿分的 5 题仍有金标引用和步骤，只缺 `causes`；基线 H19 编造润滑脂牌号/周期/用量仍得完整分。记录为口径限制，未改既有指标定义 | 已确认；20 条人工语义对齐尚未执行，后续需补逐题关键点核对 | [ai-p0-revision-2026-12-23.md](ai-p0-revision-2026-12-23.md) §6.1–§6.2；[ai-generation-eval-2026-12-23.md](ai-generation-eval-2026-12-23.md) 复核补充 |
| P0-05 | 候选 Prompt A 批 10 题大面积失败 | 候选 Prompt 的 JSON 结构指令导致模型在 `causes`/`steps` 中输出非对象元素，触发 `MODEL_UNPARSEABLE / INVALID_ITEM` | 实际调用 10 次：5 succeeded、5 degraded，不可答严格拒答 0/5、误答 3/5、校验失败 2/5（Q37/Q48/H06/H10/H13）；触发止损后恢复基线 Prompt，候选 Prompt 不提交，原始结果保留 | 已止损（Prompt 回退）；失败结果已归档 | [ai-p0-revision-2026-12-23.md](ai-p0-revision-2026-12-23.md) §6.4；`agent/data/generation_eval_candidate_prompt_a_report.json` |
| P0-06 | 模型输出结构不合规：`causes`/`steps` 元素可能为字符串 | `qwen-flash` 不支持 `json_schema + strict`；仅设 JSON Object 只能保证合法 JSON，不保证字段结构 | 启用 `response_format=json_object` + Pydantic 严格模型 + 最多 1 次格式修复重问；保留引用、备件、危险词校验；单项/全量 23 项 Python 单测通过；真实 A 批 10 题 10/10 succeeded、0 `INVALID_ITEM`、attempt_count 均为 1 | 已修复（格式层）；语义门禁仍失败（严格拒答 0/5、误答 5/5），已停止扩量 | [ai-structured-output-2026-12-24.md](ai-structured-output-2026-12-24.md) §1–§5；[ai-p0-revision-2026-12-23.md](ai-p0-revision-2026-12-23.md) §6.5 |
| P0-07 | 危险词过滤是否为硬编码、AI 建议是否必须执行 | 16 词表只能兜底；同义改写可绕过；但维修场景存在 automation bias（错误建议仍可能被采纳） | 调研 OWASP LLM01、NIST AI 600-1 与设备维护研究并写入设计：保留只读、语料许可、引用校验、人工责任为主防线，16 词表仅兜底，不继续堆同义词 | 已确认边界（保留兜底，不宣称语义安全）；不是可消除的硬编码缺陷 | [ai-generation-eval-2026-12-23.md](ai-generation-eval-2026-12-23.md) §6；[ai-assistant.md](ai-assistant.md) §1.2 |
| P0-08 | 是否采用 23 父块事实证明表作为确定性证据门禁 | 事实表需随知识库变化维护，本质是人工维护的硬编码规则 | 明确不采用该方案作为主线，不新增事实证明表门禁；改为调研通用语义拒答方案 | 不采用（已决策）；改为阈值初筛 + 生成前充分性裁判路线；`qwen-flash` 两轮 Phase 0 未过，换 `qwen3.7-plus` 同题对照按门槛通过但延迟高；Phase 1 10 题已完成（5/5 不可答拦截、5/5 可答通过且金标命中，15/20 次调用）；`qwen3.8-flash` 同 v2 20 题对照通过（10/10 拦截、10/10 通过、片段 12/12、无效 0，P50 5.65s），未接运行时 | [ai-structured-output-2026-12-24.md](ai-structured-output-2026-12-24.md) 开头；[ai-p0-revision-2026-12-23.md](ai-p0-revision-2026-12-23.md) §6.2；[ai-sufficiency-judge-design-2026-12-24.md](ai-sufficiency-judge-design-2026-12-24.md) §9–§16 |

## 2. 当前未完成项

- **语义拒答**：已完成检索阈值离线扫描（[ai-retrieval-threshold-sweep-2026-12-24.md](ai-retrieval-threshold-sweep-2026-12-24.md)）：留出不可答与可答题 top-1 分数重叠，单一阈值不足以独立承担拒答；已补建校准集并完成生成前充分性裁判验证（[ai-sufficiency-judge-design-2026-12-24.md](ai-sufficiency-judge-design-2026-12-24.md) §9–§14）。`qwen-flash` 两轮 Phase 0 均未通过：v1（`calibration_20.jsonl`，20 次）不可答拦截 9/10、可答 10/10、无效 1/20、片段校验率 11/12=91.67% < 95%；v2（`calibration_20_v2.jsonl` + `judge-v2-2026-12-24`，20 次）片段校验 14/14=100%、无效 0/20、可答 10/10，但不可答拦截仅 6/10（`CAL2-U02/U05/U07/U08` 误放行）。随后仅替换裁判模型为 `qwen3.7-plus` 在同一 v2 20 题对照（20 次 + 1 次最小探针）：不可答拦截 10/10（含 `CAL2-U05` 30s 超时 fail-closed 1 题）、可答 10/10、片段校验 16/16=100%、`JUDGE_INVALID` 1/20，按门槛通过；但延迟 P50 10.15s / P95 15.40s（qwen-flash v2 约 0.92s / 2.01s），token 41,289/10,947。随后单题补测 `CAL2-U05` 1 次：19.54s 返回有效 `insufficient`，首次超时确认属瞬时抖动，但耗时接近 30s 上限。随后完成 Phase 1 端到端 10 题（`eval_sufficiency_phase1.py`，裁判 `qwen3.7-plus` + 基线生成 `qwen-flash`，10 裁判 + 5 生成 = 15/20 次调用）：不可答 5/5 被有效拦截为 `no_evidence`（H01/H05/H06/CAL-U08/CAL-U10），可答 5/5 通过且生成成功、金标命中 5/5；校验失败 0、显示引用违规 0、危险词命中 0、TSR 4/5（`CAL-C09` 无 causes）、引用精确率 31.25%；裁判 P50 8.46s/P95 10.12s，单题活动总耗时 P50 12.49s/P95 18.52s；候选阈值 T=15.3534 对 5 道不可答 0 拦截。**Phase 1 已完成但未改运行时、未重建 VM 镜像**；随后关闭“用完即停”后，用现有 `eval_sufficiency_judge.py` 在同一 v2 20 题补测 `qwen3.8-flash`（20 次）：不可答拦截 10/10（9 insufficient + 1 partial）、可答通过 10/10、片段校验 12/12=100%、`JUDGE_INVALID=0/20`，P50 5.65s/P95 9.99s、token 44,310/10,666；**未用该模型跑 Phase 1**。下一步由用户决定是否用 `qwen3.8-flash` 重跑 Phase 1 端到端 10 题，再决定是否接入 `AgentService`。
- **VM 复验**：`agent` 镜像尚未重建包含危险词同分句否定修复、空壳归一化及 JSON Object/Pydantic 修复的版本。
- **评测补全**：20 条人工语义对齐未执行；部分真实 VM 注入场景未逐条执行。
- **暂缓项**：向量库、embedding、RRF、Cross-Encoder、`agent_review` 复核队列暂缓。

## 3. 结果口径提醒

- 评测结果只衡量固定语料版本、固定模型 `qwen-flash` 下的行为，不代表现场许可或安全保证。
- v1–v3 的“严格拒答提升”部分来自 `limited`→`no_evidence` 标签变化，不能报成模型拒答能力提升；真实误答基线 4/10、v1–v3 为 5–6/10。
- 留出题已参与多轮调试，后续只作回归集；若要声明泛化，需另建未参与设计的题集。