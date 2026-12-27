# 文档归档说明

本目录保存已过期的设计基线、一次性排查/评测报告和历史验收记录，用于追溯决策依据，**不作为当前实现事实来源**。现行文档用 `node tooling/docs/find.mjs "关键词"` 检索，或从 [AGENTS.md](../../AGENTS.md) 的任务路由进入；[文档索引](../INDEX.md) 仅作目录。

## 归档规则

- 带日期的一次性评测、诊断、复盘报告 → `docs/archive/reports/`；
- 已被新版替换的完整设计文档 → `docs/archive/design/`；
- 已完成且不再作为现行依据的实施方案 → `docs/archive/plans/`；
- 归档文档不再随代码修改，只允许补充勘误或归档说明；
- 新增历史材料时保留原文件名与日期，并在文首注明“归档快照”和现行替代文档。

## 文件映射

| 归档文件 | 原位置/性质 | 现行替代 |
|---|---|---|
| [design/testing-design-v14-and-acceptance-2026-12-25.md](design/testing-design-v14-and-acceptance-2026-12-25.md) | 原 `docs/testing.md`（v14 测试设计 + 389 行追加验收日志） | [docs/testing.md](../testing.md) |
| [design/deployment-design-and-acceptance-2026-12-25.md](design/deployment-design-and-acceptance-2026-12-25.md) | 原 `docs/deployment.md`（部署设计 + 历史验收记录） | [docs/deployment.md](../deployment.md) |
| [design/ai-assistant-mvp-design-v14-2026-12-23.md](design/ai-assistant-mvp-design-v14-2026-12-23.md) | 原 `docs/ai-assistant.md`（v14 全量设计与评审记录） | [docs/ai-assistant.md](../ai-assistant.md) |
| [design/authorization-design-v4-2026-12-26.md](design/authorization-design-v4-2026-12-26.md) | 原 `docs/authorization-design.md`（v4 冻结设计 + P0–P5 实施进度与验收证据） | [docs/permissions.md](../permissions.md)、[docs/api.md](../api.md)、[docs/testing.md](../testing.md)、[docs/observability.md](../observability.md) |
| [plans/session-auth-refactor-plan-2026-12-26.md](plans/session-auth-refactor-plan-2026-12-26.md) | 原 `docs/plans/session-auth-refactor-plan.md`（v3 冻结实施方案与评审记录） | [docs/session-auth-design.md](../session-auth-design.md) |
| [reports/ai-sufficiency-judge-design-2026-12-24.md](reports/ai-sufficiency-judge-design-2026-12-24.md) | 充分性裁判设计 + §9–§39 逐次实验/部署记录 | [docs/ai-sufficiency-judge.md](../ai-sufficiency-judge.md) |
| [reports/ai-generation-eval-2026-12-23.md](reports/ai-generation-eval-2026-12-23.md)、[reports/ai-p0-revision-2026-12-23.md](reports/ai-p0-revision-2026-12-23.md)、[reports/ai-structured-output-2026-12-24.md](reports/ai-structured-output-2026-12-24.md)、[reports/ai-retrieval-threshold-sweep-2026-12-24.md](reports/ai-retrieval-threshold-sweep-2026-12-24.md)、[reports/ai-semantic-alignment-2026-12-24.md](reports/ai-semantic-alignment-2026-12-24.md)、[reports/ai-p0-issues-register.md](reports/ai-p0-issues-register.md) | 原 `docs/` 根目录的一次性评测/问题台账 | [docs/ai-evaluation.md](../ai-evaluation.md) |
| [reports/frontend-implementation-history-2026-12-25.md](reports/frontend-implementation-history-2026-12-25.md) | 原 `docs/frontend-design.md` §8.3 阶段实施记录 | [docs/frontend-design.md](../frontend-design.md) |
| [reports/industrial-iot-implementation-history-2026-12-23.md](reports/industrial-iot-implementation-history-2026-12-23.md) | 原 `docs/industrial-iot.md` 文末实施记录（41 operations / 413 tests / JWT query token 历史快照） | [docs/industrial-iot.md](../industrial-iot.md) |
| [reports/doc-code-consistency-audit-2026-12-26.md](reports/doc-code-consistency-audit-2026-12-26.md) | 2026-12-26 文档体系治理与代码一致性审计记录 | [docs/INDEX.md](../INDEX.md) 现行文档 |
| [reports/doc-code-consistency-audit-2026-12-27.md](reports/doc-code-consistency-audit-2026-12-27.md) | 2026-12-27 v10 复审修复后文档体系与代码一致性复审记录 | [docs/INDEX.md](../INDEX.md) 现行文档 |
| [reports/observability-acceptance-2026-12-25.md](reports/observability-acceptance-2026-12-25.md) | 原 `docs/observability.md` §7 的逐条验收日志 | [docs/observability.md](../observability.md) |
| [reports/phase1-audit-decisions-2026-12-21.md](reports/phase1-audit-decisions-2026-12-21.md) | 原 `docs/contracts/phase1-decisions.md` §6–§10（第一至第五轮独立审计硬化与关闭确认） | [docs/contracts/phase1-decisions.md](../contracts/phase1-decisions.md) |
| [reports/phase1-core-loop-acceptance-report-2026-12-20.md](reports/phase1-core-loop-acceptance-report-2026-12-20.md) | 原 `.scratch/equipops-core/phase1-core-loop-acceptance-report.md`（第一阶段核心闭环总验收与多轮复核记录） | [docs/testing.md](../testing.md)、[docs/status.md](../status.md) |
| `pre-coding-audit.md`、`research/*` | 更早期编码前审查/调研 | [docs/design.md](../design.md)、[docs/architecture.md](../architecture.md) |

> 归档文档仅保留历史快照；查阅现行口径请使用上表右列链接或 [文档索引](../INDEX.md)。