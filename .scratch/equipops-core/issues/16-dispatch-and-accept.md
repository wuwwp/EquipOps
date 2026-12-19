# 16: 派单与接单

**What to build:** 工单派单与接单纵向切片：`POST /api/work-orders/{id}/dispatch` 仅维修主管，`{technician_id}` 必须为启用维修工，`pending_dispatch → assigned`；`POST /api/work-orders/{id}/accept` 仅被指派维修工（非被派维修工按数据范围返回 404），`assigned → accepted`，`accepted_at` 仅首次写入。两者均先锁工单行、条件更新状态、同事务写状态历史与审计，并接入幂等执行器；并发接单按 C-01/C-01b 断言（1 个成功 200，其余 409 `INVALID_TRANSITION` 或幂等回放）。

**Blocked by:** #14 人工报修建单、重复并入与单号/停机关联

**Status:** ready-for-agent

- [ ] 主管派单成功进入 `assigned`；非主管 403；禁用/不存在/非维修工 `technician_id` 返回 400
- [ ] 仅被指派维修工可接单，其他维修工返回 404 且工单状态不变（C-01b）
- [ ] 并发 10 次同被派维修工接单仅 1 个成功，其余 409 `INVALID_TRANSITION`（C-01）
- [ ] `accepted_at` 仅首次写入；状态历史与审计（按 #3）完整
- [ ] 幂等同 key 回放/冲突与缺 key 400 测试通过
