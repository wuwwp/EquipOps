# 23: 取消工单与库存/停机闭包

**What to build:** 取消工单纵向切片：`POST /api/work-orders/{id}/cancel`（仅维修主管，`{reason}`）仅允许 `pending_dispatch`/`assigned`/`accepted`/`paused` 且无任何维修周期，`cancelled` 只由本接口产生。锁顺序：先无锁读工单取 `equipment_id`，**无条件先锁设备**，再锁 `work_order` → `spare_part`（id 升序）→ `spare_part_reservation`（id 升序），锁后复核状态与停机关联。同一事务：若 `paused` 闭合打开的 `work_order_pause` 并更新 `pause_ended_at` 且保留最近一次暂停快照；对该工单全部预占（`active`/`partially_issued`/`issued`/`released`）先释放剩余预占，再对 `issued_quantity - returned_quantity` 自动生成 `return` 流水并更新备件与预占（最终 `returned` 或 `released`）；停机 `primary` 被取消时先改 `linked` 再提升最早活跃 `linked` 为 `primary`，无活跃工单则停机结束、设备 `running`，否则同步设备状态；记录 `cancel_reason`、状态历史与审计；时间戳按 #4 决策。不依赖验收关单工单。

**Blocked by:** #20 发料、退库与释放; #21 暂停与恢复维修; #4 决定暂停/恢复时间戳字段更新语义（不依赖 #22 提交验收、验收与关单）

**Status:** resolved

- [x] 仅合法状态可取消，其余 409 `INVALID_TRANSITION`；非主管 403；`cancelled` 无其他产生路径
- [x] 暂停中（无周期）取消闭合暂停区间、正确计算 `duration_seconds`、保留最近一次暂停快照（§6.11 用例 D）
- [x] 全部预占取消闭包用例 A~D 通过：释放剩余 + 已发未退自动 `return`，无活跃预占/未退发料残留，库存不变量成立
- [x] 停机 `primary` 改派/结束、设备状态、`active_dedup_key` 释放、状态历史与审计正确；`ended` 停机不可改
- [x] C-08、C-18、C-19 并发断言通过；幂等与锁顺序测试通过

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
- `docs/data-license.md`、`docs/contracts/canonicalization.md`、`docs/archive/pre-coding-audit.md`、`docs/archive/research/core-architecture.md` — 与取消工单实现无关。
- `docs/design.md` 的 AI 助手与放行门章节 — 后置能力，本单不读。

## Decision

- 取消竖切核心逻辑位于 `WorkOrderCancelService`，HTTP 入口为 `WorkOrderCancelController`，响应 `CancelWorkOrderResponse` 落在 OpenAPI `WorkOrderActionResult` 内。仅维修主管可调用，请求体严格为 `{reason}`（非空、≤500 码点、拒绝未知字段与未知类型）；Controller 按 `IdempotencyKeys.requireValid → StrictRequestBody.decode → service 预校验 → IdempotencyRequest → IdempotentCommandExecutor` 执行，非法 UTF-8/类型错误在幂等 claim/replay 前返回 400，同 key 重放与冲突沿用现有幂等规则；非法状态迁移写 `work_order.transition_rejected`。
- 锁顺序固定为：无锁读工单取 `equipment_id` → 无条件先锁 `equipment` → 锁 `work_order` → 按 id 升序锁受影响的 `spare_part` → 按 id 升序锁 `spare_part_reservation`，锁后复核工单状态与“无任何维修周期”；只有 `pending_dispatch`/`assigned`/`accepted`/`paused` 且无维修周期可取消，`cancelled` 仅由本接口产生。
- 同一事务闭包：
  - `paused` 取消时闭合打开的 `work_order_pause`（写 `ended_at`、`duration_seconds`），更新工单 `pause_ended_at=操作时间`，保留 `paused_from_status`/`pause_reason`/`pause_note`/`pause_started_at` 暂停快照。
  - `InventoryService.closeReservationsForCancelledWorkOrder` 对该工单全部 `active`/`partially_issued`/`issued`/`released` 预占先释放剩余，再对 `issued_quantity - returned_quantity` 通过 `ReservationStockOperation` 的 locked 变体自动写 `return` 流水并更新备件与预占，最终 `returned` 或 `released`；复用现有库存更新与库存不变量校验，写对应 `spare_part.released`/`spare_part.returned` 审计。
  - 停机处理仅针对活跃停机：取消 `primary` 且仍有活跃工单时先把原行降级为 `linked`，再按 `work_order.created_at, id` 提升最早活跃 `linked` 为 `primary`；无其他活跃工单（排除 `pending_close`/`completed`/`cancelled`）则停机 `ended_at=操作时间` 且设备回 `running`（`retired` 不改设备）；仍有关联活跃工单时按其他 `in_progress` 情况同步 `maintenance`/`down`；已结束停机为终态不修改。
  - 写 `cancel_reason`、状态历史与 `work_order.cancelled` 审计（字段按 §3.2）；`active_dedup_key` 由生成列随 `cancelled` 状态释放。
- 审查补正：`WorkOrderCancelMySqlIntegrationTest.cancelClosureReleasesAndReturnsReservationsPersistsRowsAndInvariants` 中 `spare_part.released` 审计的 `on_hand_quantity` 期望改为 `2.00`（入库 3.00、发料 1.00，释放不改变现有量），自动退库后的 `spare_part.returned` 审计保持 `3.00`。
- 通知未落库：仓库尚无通知表与通知实现，本单按现有切片不实现通知。
- 外部 VM 真实 MySQL 8.4 全量测试：217 个测试，0 失败、0 错误、0 跳过；新增 `WorkOrderCancelHttpIntegrationTest` 10 个、`WorkOrderCancelMySqlIntegrationTest` 6 个与 `WorkOrderCancelLockOrderTest` 1 个全部通过（含闭包组合、暂停快照、primary 提升、已结束停机不变、C-08/C-18/C-19）。
