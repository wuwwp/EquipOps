# 23: 取消工单与库存/停机闭包

**What to build:** 取消工单纵向切片：`POST /api/work-orders/{id}/cancel`（仅维修主管，`{reason}`）仅允许 `pending_dispatch`/`assigned`/`accepted`/`paused` 且无任何维修周期，`cancelled` 只由本接口产生。锁顺序：先无锁读工单取 `equipment_id`，**无条件先锁设备**，再锁 `work_order` → `spare_part`（id 升序）→ `spare_part_reservation`（id 升序），锁后复核状态与停机关联。同一事务：若 `paused` 闭合打开的 `work_order_pause` 并更新 `pause_ended_at` 且保留最近一次暂停快照；对该工单全部预占（`active`/`partially_issued`/`issued`/`released`）先释放剩余预占，再对 `issued_quantity - returned_quantity` 自动生成 `return` 流水并更新备件与预占（最终 `returned` 或 `released`）；停机 `primary` 被取消时先改 `linked` 再提升最早活跃 `linked` 为 `primary`，无活跃工单则停机结束、设备 `running`，否则同步设备状态；记录 `cancel_reason`、状态历史与审计；时间戳按 #4 决策。不依赖验收关单工单。

**Blocked by:** #20 发料、退库与释放; #21 暂停与恢复维修; #4 决定暂停/恢复时间戳字段更新语义（不依赖 #22 提交验收、验收与关单）

**Status:** ready-for-agent

- [ ] 仅合法状态可取消，其余 409 `INVALID_TRANSITION`；非主管 403；`cancelled` 无其他产生路径
- [ ] 暂停中（无周期）取消闭合暂停区间、正确计算 `duration_seconds`、保留最近一次暂停快照（§6.11 用例 D）
- [ ] 全部预占取消闭包用例 A~D 通过：释放剩余 + 已发未退自动 `return`，无活跃预占/未退发料残留，库存不变量成立
- [ ] 停机 `primary` 改派/结束、设备状态、`active_dedup_key` 释放、状态历史与审计正确；`ended` 停机不可改
- [ ] C-08、C-18、C-19 并发断言通过；幂等与锁顺序测试通过

## Context Pack

**必读**

- `docs/api.md#4.2 工单` — `/cancel` 的状态门槛、无条件先锁设备、同一事务释放+自动退库+停机重算。
- `docs/design.md#4.3 备件` — 取消时覆盖全部预占状态的释放/退库闭包规则。
- `docs/contracts/phase1-decisions.md#3.2 action 与字段集合` — `work_order.cancelled` 及自动释放/退库的联动审计字段。
- `docs/contracts/phase1-decisions.md#4. 时间戳更新语义（#04）` — `paused → cancelled` 的暂停区间闭合与快照保留。
- `docs/permissions.md#2. 权限矩阵` — 仅维修主管可取消，其他角色 403。
- `docs/permissions.md#5. 数据范围` — 维修主管全量数据范围与越界返回口径。
- `docs/testing.md#4. 并发测试（唯一预期）` — C-08、C-18、C-19 的唯一预期结果。
- `docs/testing.md#6.4 备件、库存不变量与并发` — 取消闭包用例 A~D 与 I-01~I-06 断言。
- `docs/testing.md#6.11 人工报修事件与取消闭环` — 取消状态限制、暂停快照保留与停机 primary 提升用例。

**按需**

- `docs/api.md#6. 事务与并发约定（实现约束）` — 落地条件前缀锁顺序与取消锁序时读。

**明确不读**

- `docs/operations-rules.md` — SLA、通知、报表为后置口径，本单不涉及。
- `docs/data-license.md`、`docs/contracts/canonicalization.md`、`docs/archive/pre-coding-audit.md`、`docs/research/core-architecture.md` — 与取消工单实现无关。
- `docs/design.md` 的 AI 助手与放行门章节 — 后置能力，本单不读。
