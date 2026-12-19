# 01: 决定 equipment_type 建模方式

**What to build:** 冻结 `equipment_type` 的建模选择：是建立独立引用表（`code` 主键、种子 `air_compressor`、设备/故障类型/工单外键引用），还是使用列级 check 约束。只记录用户确认后的决策及其影响，不替用户选定方案，供核心 DDL 迁移、种子与 OpenAPI 夹具使用。

**Blocked by:** None (can start immediately)

**Status:** resolved

## Decision

采用独立引用表 `equipment_type(code pk, name)`，三处外键引用，`air_compressor` 种子；详见 `docs/contracts/phase1-decisions.md` §1。

- [x] 记录已确认的建模选择（引用表或列级 check）及理由
- [x] 明确对表结构、外键/检查约束、种子数据与测试夹具的影响
- [x] 决策写入可供后续 DDL 工单引用的契约说明，不再留有未决表述
