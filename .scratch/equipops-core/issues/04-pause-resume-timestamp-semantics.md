# 04: 决定暂停/恢复时间戳字段更新语义

**What to build:** 冻结工单生命周期时间戳字段在各分支的更新口径，至少覆盖 `start_repair_at`、`pause_ended_at`、`first_submitted_at`、`submit_acceptance_at`、`accepted_acceptance_at` 在以下路径上的更新规则：`accepted → in_progress`、`accepted → paused → continue-repair`、`in_progress → paused → continue-repair`、`pending_acceptance → returned → in_progress`（返工）、`pending_acceptance → returned`、暂停中取消。不擅自替用户决定。

**Blocked by:** None (can start immediately)

**Status:** resolved

## Decision

冻结全部相关路径的时间戳更新/保留规则及暂停快照语义；详见 `docs/contracts/phase1-decisions.md` §4。

- [x] 用分支表格冻结每个相关时间戳字段的更新规则（何时写、何时保留原值）
- [x] 与 `domain-model.md` 字段语义及测试设计 §6.1 一致
- [x] 结论可供开工/暂停恢复/验收/取消工单实现与夹具引用
