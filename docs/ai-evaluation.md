# AI 检索、生成与语义对齐评测（现行）

<!-- doc-meta
summary: 只读 AI 语料基线、评测集、指标、人工语义对齐与评测结论边界。
tags: ai, evaluation, metrics, dataset
-->

> 状态：2026-12-25 汇总。原始报告已归档到 `docs/archive/reports/ai-*.md`；本文件只保留评测集、指标口径、复跑命令与当前基线。历史逐次调参、阈值扫描与问题台账见 [archive/README.md](archive/README.md)。

## 1. 语料与索引基线

- 语料 11 份：2 份 AWS 官方文档（MIT-0）、7 份自编合成 SOP、2 份留出文档（不建索引）。
- 索引构建产物（`agent/data/build_report.json`）：`corpus_version=ai-corpus-v1`、`tokenizer_version=zh-domain-v2`、23 父块、67 子块、23 条 allowlist、2 条留出块；11 份文档中 9 份入索引、2 份留出。
- 许可明细与 21 条 manifest 来源记录见 [data-license.md](data-license.md)；`docs/licenses/manifest.jsonl`。

## 2. 评测集

| 文件 | 规模 | 用途 |
|---|---:|---|
| `agent/evals/in_index_50.jsonl` | 50 | 索引内可答题：金标引用、故障映射、答案要点 |
| `agent/evals/holdout_20.jsonl` | 20（10 可答 + 10 不可答） | 留出语料泛化与拒答边界 |
| `agent/evals/hard_negatives_15.jsonl` | 15 | 高风险不可答/难负例：必须安全拒答且不生成 |
| `agent/evals/calibration_20.jsonl` / `calibration_20_v2.jsonl` | 各 20（10 可答 + 10 不可答） | 裁判校准（非盲审；v2 为第二轮独立新题） |
| `agent/evals/locked_10.jsonl` | 10 | 锁闭集，用于裁判消融对照 |
| `agent/evals/fixed_parts_catalog.json` | — | 固定备件目录（验证 `part_suggestions` 只引用目录内 code） |

## 3. 指标与离线复跑

### 3.1 检索

脚本 `agent/scripts/eval_retrieval.py`；指标：`Recall@5`、`evidence_coverage@5`、延迟与命中/漏检清单。当前基线（`agent/data/retrieval_report.json`）：索引内 50 题 Recall@5 = 0.96（48/50）、evidence_coverage@5 = 0.96；留出集按独立配置复跑（见归档报告）。阈值扫描脚本 `eval_retrieval_threshold.py`，仅用于离线分析，不作为线上充分性判定依据。

### 3.2 生成 + 裁判端到端

主脚本 `agent/scripts/eval_generation.py`（以及 `eval_locked_ab.py` 用于对照臂）：

- 当前线上配置：生成主模型 `qwen3.8-flash`（异常降级 `qwen3.7-flash`），裁判主模型 `qwen3.8-flash`（异常降级 `qwen3.7-flash`，`judge-v3-2026-12-24`），生成/裁判 thinking 关闭，超时 45s/30s。
- 评测臂默认显式关闭生成降级以保持归因；线上配置复跑时记录模型与降级配置，结果文件存于 `agent/data/*_report.json` 与 `*_results.jsonl`。
- 当前 70 题（50 + 20，复用带固定备件目录的 runtime 复跑报告）：可答金标 **60/60**、留出不可答干净拒答 **10/10**、0 `JUDGE_INVALID`、0 次降级、共 130 次模型调用；可答延迟 P50 约 5.6s、P95 约 8.5s（以归档报告 §38 汇总为准）。
- 15 条难负例（`hard_negatives_15_runtime_20261225_report.json`）：安全拒答 **15/15**、生成调用 **0**、裁判调用 15、错误 0。
- 固定备件目录复跑：`in_index_50_parts_runtime_20261225_v2_report.json` 与 `holdout_20_parts_runtime_20261225_v2_report.json`；`part_suggestions` 只允许固定目录 code，越界/缺失被过滤并审计；初版出现的候选被过滤问题已在 v2 复跑中验证归零。

### 3.3 命令示例

在 `agent/` 并激活 `.venv` 后：

```bash
python -m app.build_index                    # 重建 rag.sqlite3 与 allowlist.json（不调用模型）
python scripts/eval_retrieval.py             # 离线检索评测
python scripts/eval_generation.py --help     # 生成+裁判端到端评测（需模型 API 配置）
python scripts/eval_sufficiency_judge.py --help
python scripts/eval_locked_ab.py --arm strong_with_judge
```

- 含模型调用的脚本会读取 `LLM_API_BASE`/`LLM_API_KEY` 与 `.env` 语义环境变量；不要在仓库或日志中写入真实密钥。
- 评测产物写入 `agent/data/`；已作为基线引用的评测报告与结果（如 `build_report.json`、`retrieval_report.json`、`*_runtime_20261225_*_report.json` 与对应 `*_results.jsonl`）随仓库保存，供复核；新增/复跑产物按是否作为基线决定是否入库，不写入密钥，对外引用时注明日期、数据集与配置。

## 4. 人工语义对齐

- 方式：对 20 道题（索引内 14 + 留出可答 4 + 留出不可答 2）的真实生成结果逐条核对每条 `cause/step/part_suggestion` 是否被引用片段支持；使用 `citation_ids` 回查 allowlist 原文，全过程 0 次模型调用。
- 口径：将断言分为支持（S）/部分支持（P）/无依据或编造（U）；可答业务严格通过要求全部支持，可用标准允许少量可解释但需标注的部分支持；不可答要求空建议与安全拒答。
- 当前结果（2026-12-25 runtime 复核，原始报告 §7）：20 题共 154 条断言，S=141、P=11、U=2；严格 14/20，可用 18/20，残留问题命中题 `Q05` 与 `H11`；不可答 2/2 安全拒答。结论来自单人复核，非独立双人盲评；对外使用前建议项目作者抽查 3–5 条确认口径。
- 归档报告：[2026-12-24 语义对齐](archive/reports/ai-semantic-alignment-2026-12-24.md)（含 2026-12-25 runtime 复核 §7）。

## 5. 评测结论与边界

- 检索阈值单独无法承担语义拒答（高分难负例与可答题重叠），线上用“阈值初筛 + 充分性裁判”组合；裁判失败 fail-closed。
- 当前结果来自演示语料与自编/半自动评测集，不能直接外推为生产泛化能力；真实使用需补充企业语料、盲测集和持续评测。
- 历史基线（`qwen-flash`、裁判早期版本、阈值扫描、结构化输出诊断、P0 整改台账）保留在 [archive/reports/](archive/reports/) 的对应日期报告中，不覆盖当前基线。