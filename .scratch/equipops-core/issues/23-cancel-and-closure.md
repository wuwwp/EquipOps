# 23: 取消工单与库存/停机闭包

**What to build:** 取消工单纵向切片：`POST /api/work-orders/{id}/cancel`（仅维修主管，`{reason}`）仅允许 `pending_dispatch`/`assigned`/`accepted`/`paused` 且无任何维修周期，`cancelled` 只由本接口产生。锁顺序：先无锁读工单取 `equipment_id`，**无条件先锁设备**，再锁 `work_order` → `spare_part`（id 升序）→ `spare_part_reservation`（id 升序），锁后复核状态与停机关联。同一事务：若 `paused` 闭合打开的 `work_order_pause` 并更新 `pause_ended_at` 且保留最近一次暂停快照；对该工单全部预占（`active`/`partially_issued`/`issued`/`released`）先释放剩余预占，再对 `issued_quantity - returned_quantity` 自动生成 `return` 流水并更新备件与预占（最终 `returned` 或 `released`）；停机 `primary` 被取消时先改 `linked` 再提升最早活跃 `linked` 为 `primary`，无活跃工单则停机结束、设备 `running`，否则同步设备状态；记录 `cancel_reason`、状态历史与审计；时间戳按 #4 决策。不依赖验收关单工单。

**Blocked by:** #20 发料、退库与释放; #21 暂停与恢复维修; #4 决定暂停/恢复时间戳字段更新语义（不依赖 #22 提交验收、验收与关单）

**Status:** ready-for-agent

- [ ] 仅合法状态可取消，其余 409 `INVALID_TRANSITION`；非主管 403；`cancelled` 无其他产生路径
- [ ] 暂停中（无周期）取消闭合暂停区间、正确计算 `duration_seconds`、保留最近一次暂停快照（§6.11 用例 D）
- [ ] 全部预占取消闭包用例 A~D 通过：释放剩余 + 已发未退自动 `return`，无活跃预占/未退发料残留，库存不变量成立
- [ ] 停机 `primary` 改派/结束、设备状态、`active_dedup_key` 释放、状态历史与审计正确；`ended` 停机不可改
- [ ] C-08、C-18、C-19 并发断言通过；幂等与锁顺序测试通过
