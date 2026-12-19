# 22: 提交验收、验收与关单

**What to build:** 提交验收、操作工验收与关单纵向切片：`POST /api/work-orders/{id}/submit-acceptance`（维修工 own）要求当前周期维修记录完整，结束当前维修周期（`ended_at`），时间戳按 #4 更新；`POST /api/work-orders/{id}/acceptance`（passed 分支进入 `pending_close` 并释放 `active_dedup_key`、无其他停机活跃工单时结束停机且设备回 `running`；rejected 分支必须填 `rework_reason`、进入 `returned` 并同事务生成新安全许可版本（检查项全部重置 `pending`、`HOLD`）；接口不接收附件）由操作工按本车间/自己报的范围执行；`POST /api/work-orders/{id}/close`（维修主管）`pending_close → completed`，仅存在 `active`/`partially_issued` 未发剩余预占时 409 `ACTIVE_RESERVATION_ON_CLOSE`，`issued`/`released` 已发未退视为已消耗、不自动退库。写 `acceptance_record`、状态历史与审计，接入幂等执行器。

**Blocked by:** #18 开工、返工、维修记录与设备状态; #19 备件目录、补货、预占与期初 receive seed; #20 发料、退库与释放; #4 决定暂停/恢复时间戳字段更新语义

**Status:** ready-for-agent

- [ ] 提交验收要求维修记录完整并结束周期；非 `in_progress`/维修记录不完整/非本人被正确拒绝
- [ ] `POST /api/work-orders/{id}/acceptance`（passed 分支）进入 `pending_close`、释放去重键、按规则结束停机并更新设备状态；不接收附件
- [ ] rejected 必须填返工原因并进入 `returned`，同事务生成新许可版本 `HOLD`；返工后 `/start` 创建新周期（`is_rework=true, cycle_no+1`）
- [ ] 关单校验活跃未发预占 409，`issued`/`released` 不强制退库；并发关单（C-12）唯一成功
- [ ] E2E-01 正常闭环、E2E-03 返工闭环中本切片相关断言通过
- [ ] 角色数据范围、幂等、状态历史与审计（按 #3）测试通过
