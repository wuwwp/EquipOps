# agent/AGENTS.md

先读根 [AGENTS.md](../AGENTS.md)，并读 [docs/playbooks/ai-assistant.md](../docs/playbooks/ai-assistant.md)。

- AI 助手**只读**：不得调用任何写接口、不得写 MySQL、不得绕过 `ToolRegistry` 直接访问数据库/文件/环境变量；AI 的解释不改工单状态。
- 检索前 `/allow` 后置双层过滤不可移除；被拒不因危险词或更严阈值绕过。状态退化只允许 `unavailable/non_actionable/error` 三态，不回退未校验规则答案。
- 模型走 `.env` 配置，不把凭证写入镜像/仓库/Nginx；本地测试不调用真实模型，使用显式假实现或本地桩。
- 改动后跑 `python -m unittest discover -s tests -q` 及 `tools/evaluate_sufficiency.py` / `tools/eval_ai.py`（如涉及检索/裁判/生成）；
- 文档/锚点/索引改动按 [docs/playbooks/docs-governance.md](../docs/playbooks/docs-governance.md)；基线数字只改 `docs/status.md`。