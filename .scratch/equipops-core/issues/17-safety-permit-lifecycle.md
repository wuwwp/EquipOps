# 17: 安全许可提交、审批与版本查询

**What to build:** 安全许可纵向切片：`POST /api/work-orders/{id}/safety-confirmations`、`POST /api/work-orders/{id}/safety-permits/review`、`GET /api/work-orders/{id}/safety-permits`。A/B 类使用完整检查（5 个阻断项 + 2 个审批项），C 类仅 `loto` 阻断项；无记录时 `latest_version=0`（不落库 version=0 行），首次确认 `expected_version=0` 生成 `version=1` 且按设备等级生成检查项，之后每次确认/审批生成 `latest+1`；维修工重新提交把审批项重置 `pending`；主管决策仅针对最新版本待审批项。严格校验 `checks`/`decisions` 集合与值，仅 `accepted`/`returned` 可提交/审批；`expected_version` 不一致 409 `PERMIT_VERSION_CONFLICT`；C 类调用审批 409 `INVALID_TRANSITION`；逐项记录提交人/时间与审批人/时间/意见，写审计；查询按角色投影。

**Blocked by:** #16 派单与接单

**Status:** ready-for-agent

- [ ] A/B 类完整检查与 C 类简化检查的评估逻辑、阻断/审批项状态转换与 `HOLD`/`APPROVAL_REQUIRED`/`RELEASE` 判定正确
- [ ] 初始 `version=0` 语义、首次/后续版本递增、历史版本可查（§6.2）
- [ ] 非 `accepted`/`returned` 提交或审批 409；未知/重复/缺失检查项或非法决策 400
- [ ] `expected_version` 冲突 409；并发同一版本仅一个成功（C-10）；C 类审批 409
- [ ] 检查项证据、提交人/审批人/时间/意见与审计完整落库；`GET safety-permits` 按角色投影
- [ ] 幂等执行器与角色权限测试通过
