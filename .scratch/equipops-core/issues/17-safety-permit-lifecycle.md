# 17: 安全许可提交、审批与版本查询

**What to build:** 安全许可纵向切片：`POST /api/work-orders/{id}/safety-confirmations`、`POST /api/work-orders/{id}/safety-permits/review`、`GET /api/work-orders/{id}/safety-permits`。A/B 类使用完整检查（5 个阻断项 + 2 个审批项），C 类仅 `loto` 阻断项；无记录时 `latest_version=0`（不落库 version=0 行），首次确认 `expected_version=0` 生成 `version=1` 且按设备等级生成检查项，之后每次确认/审批生成 `latest+1`；维修工重新提交把审批项重置 `pending`；主管决策仅针对最新版本待审批项。严格校验 `checks`/`decisions` 集合与值，仅 `accepted`/`returned` 可提交/审批；`expected_version` 不一致 409 `PERMIT_VERSION_CONFLICT`；C 类调用审批 409 `INVALID_TRANSITION`；逐项记录提交人/时间与审批人/时间/意见，写审计；查询按角色投影。

**Blocked by:** #16 派单与接单

**Status:** resolved

## Decision

- 已实现安全许可提交、审批与版本查询纵向切片：版本快照与检查项持久化、A/B 完整检查与 C 简化检查、`HOLD`/`APPROVAL_REQUIRED`/`RELEASE` 判定、审批项重置、`expected_version` 版本校验与并发串行、审计及按角色投影查询；未新增契约外路由。
- 后续 #18+ 前置约束：不在 #17 抽取 `/start`、`/continue-repair`、转单批准、验收退回的共享入口；后续实现时必须复用同一 `work_order` 行锁与许可版本校验/检查项生成逻辑，不得绕开行锁或另写分叉规则。
- `work_order.safety_reviewed` 审计的 `review_comment` 为多条审批意见拼接后按 Unicode code point 截断至 500 字符；发生截断时在 audit `after` 增加 `"truncated_fields": ["review_comment"]`，未截断时不加；`safety_permit_check.review_comment` 保留逐项原文。
- 真实 MySQL 8.4（外部虚拟机）全量 141 个测试通过，0 失败、0 错误、0 跳过。
- 真实 MySQL 累计验证 Core 3、Auth 4、Catalog 3、Idempotency 4、ManualReport 5、Alarm 6、DispatchAccept 3、SafetyPermit 3，共 31 个。
- `GET /api/work-orders/{id}/safety-permits` OpenAPI 已补充 403 响应。

- [x] A/B 类完整检查与 C 类简化检查的评估逻辑、阻断/审批项状态转换与 `HOLD`/`APPROVAL_REQUIRED`/`RELEASE` 判定正确
- [x] 初始 `version=0` 语义、首次/后续版本递增、历史版本可查（§6.2）
- [x] 非 `accepted`/`returned` 提交或审批 409；未知/重复/缺失检查项或非法决策 400
- [x] `expected_version` 冲突 409；并发同一版本仅一个成功（C-10）；C 类审批 409
- [x] 检查项证据、提交人/审批人/时间/意见与审计完整落库；`GET safety-permits` 按角色投影
- [x] 幂等执行器与角色权限测试通过
