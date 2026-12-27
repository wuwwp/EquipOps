# Playbook：只读 AI 诊断与评测

<!-- doc-meta
summary: 修改只读 AI 助手、充分性裁判、检索/许可过滤、模型降级或离线评测前的最小上下文。
tags: playbook, ai, agent, rag, evaluation, license
-->

## 适用任务

只读诊断链路、SQLite FTS5 检索、许可 allowlist、充分性裁判、输出/降级语义、模型配置、评测集与语料许可。

## Context Pack

### 必读

- `docs/ai-assistant.md#1. 边界与入口`
- `docs/ai-assistant.md#5. 输出与降级语义`
- `docs/ai-assistant.md#9. 当前边界`
- `docs/ai-sufficiency-judge.md#1. 目的与位置`

### 按需

- `docs/design.md#5. AI 助手边界`
- `docs/ai-assistant.md#4. 检索与许可数据`
- `docs/ai-sufficiency-judge.md#2. 输出与确定性校验`
- `docs/ai-evaluation.md#3. 指标与离线复跑`
- `docs/data-license.md#三、索引与 allowlist 设计（当前实现）`
- `docs/data-license.md#六、禁止事项`

### 明确不读

- `docs/archive/` 历史 AI 审计与评测报告。
- `docs/domain-model.md` 全表与前端页面文档（仅按需读相关表）。
- 真实模型密钥、原始语料内容；只读许可矩阵与索引设计。

## 执行要点

- 助手只读：不写 MySQL、不触发工单/库存写操作；工具只能走 `ToolRegistry` 白名单。
- 检索前后 `/allow` 过滤不可移除；许可状态退化只允许 `unavailable/non_actionable/error`，不回退未校验规则答案。
- 生成前充分性裁判与生成端危险词过滤、超时与降级顺序不可跳过；模型配置只通过 `.env`，不在代码/镜像硬编码。
- 语料或 allowlist 变更跑 `tools/import_corpus.py` / `rag-index` 与 `tools/evaluate_sufficiency.py`，确认 `file_hash` 一致；不要改原始语料字节或换行。

## 验证

```powershell
Push-Location agent
.\.venv\Scripts\python.exe -m unittest discover -s tests
# 涉及检索/裁判/生成时（按需，输出记入验收记录）：
.\.venv\Scripts\python.exe tools\evaluate_sufficiency.py
.\.venv\Scripts\python.exe tools\eval_ai.py
Pop-Location
```

- 本地单测不调用真实模型；真实模型只做离线/VM 受控验收，并记录日期、模型与配置。评测结论边界见 [ai-evaluation.md](../ai-evaluation.md)，基线数字见 [status.md](../status.md)。