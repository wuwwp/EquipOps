# 03: 决定审计 action 命名与 before/after 结构

**What to build:** 冻结第一阶段审计事件的命名约定（`domain.action` 形式）以及各业务动作的 `before`/`after` 结构化字段，覆盖建单/并入、裁决、派单、接单、安全确认/审批、开工、暂停、恢复、维修记录、提交验收、验收、关单、取消、补货、预占、发料、退库、释放、登录失败与非法迁移尝试；同时遵守脱敏规则。不擅自替用户决定具体命名与字段。

**Blocked by:** None (can start immediately)

**Status:** resolved

## Decision

冻结 `domain.action` 命名、23 个第一阶段 action 的 before/after 字段与脱敏/截断规则；详见 `docs/contracts/phase1-decisions.md` §3。

- [x] 列出第一阶段全部审计 action 最终名称及触发场景
- [x] 每个 action 的 `before`/`after` 字段集合与示例已冻结
- [x] 明确审计脱敏/截断约束（不含密码哈希、token、密钥、附件内容）
- [x] 结论可供迁移、夹具与后续用例共同引用，无未决命名
