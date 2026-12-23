# 20: 发料、退库与释放

**What to build:** 备件发料、退库与释放纵向切片：`POST /api/reservations/{id}/issue`（备件员，数量 > 0，锁工单→备件→预占，条件原子更新；支持部分发料，状态 `active → partially_issued → issued`；超剩余 409 `RESERVATION_EXCEEDED`、超库存 409 `INSUFFICIENT_STOCK`）、`POST /api/reservations/{id}/return`（备件员，仅 `issued`/`partially_issued`/`released` 且 `issued_quantity > 0`，超额 409 `RETURN_EXCEEDED`，全部已发料退回后状态 `returned`，部分退回保持原状态，支持 `released → returned`）、`POST /api/reservations/{id}/release`（维修主管，仅 `active`/`partially_issued`，释放剩余预占 `reserved -= 剩余`、`released_quantity += 剩余`、状态 `released`）。同步写库存流水与审计，覆盖并发发料/释放/退库（C-03/C-05/C-15/C-16）及库存不变量 I-03~I-06。

**Blocked by:** #19 备件目录、补货、预占与期初 receive seed

**Status:** resolved

- [x] 部分发料/全部发料状态与数量正确；超剩余/超库存条件原子更新失败返回 409，无负库存与重复流水
- [x] 并发发同一预占 1 成功 1 409（C-03）；并发发料/释放互斥（C-15）；并发退库不超额（C-16）
- [x] 退库支持部分退回与全部退回转 `returned`，以及 `released → returned` 路径；错误状态/量被拒
- [x] 释放只释放剩余预占，已发料不退；再次释放 409
- [x] 库存不变量 I-03~I-06 在每个测试后成立；流水与审计按 #3 落库
- [x] 角色权限（备件员发料/退库、主管释放）与幂等测试通过

## Context Pack

**必读**

- `docs/api.md#4.3 备件` — 发料、退库、释放三个端点的请求体、状态门槛、409 错误码与部分发料/退库语义。
- `docs/domain-model.md#2.4 备件` — 预占、流水字段、条件原子更新与库存不变量口径，写事务前先对齐。
- `docs/contracts/phase1-decisions.md#3.2 action 与字段集合` — `spare_part.issued`、`spare_part.returned`、`spare_part.released` 审计前后固定字段。
- `docs/permissions.md#2. 权限矩阵` — 备件员可发料/退库、仅维修主管可释放的角色边界。
- `docs/permissions.md#5. 数据范围` — 备件员与维修主管的数据范围及越界返回口径。
- `docs/testing.md#4. 并发测试（唯一预期）` — C-03、C-05、C-15、C-16 的唯一预期结果。
- `docs/testing.md#6.4 备件、库存不变量与并发` — 发料/退库/释放规则与 I-03~I-06 断言。

**按需**

- `docs/api.md#6. 事务与并发约定（实现约束）` — 实现加锁顺序（工单→备件→预占）或排查并发 409/死锁时读。
- `docs/testing.md#6.8 幂等（全写操作，租约 + fencing）` — 接入幂等执行器或补幂等回放/冲突测试时读。

**明确不读**

- `docs/design.md#4.6 SLA、通知与报表（冻结）` — SLA、通知、报表后置，本单不涉及。
- `docs/operations-rules.md` — 同上，后置口径。
- `docs/data-license.md`、`docs/contracts/canonicalization.md`、`docs/archive/pre-coding-audit.md`、`docs/archive/research/core-architecture.md` — 与备件发料/退库/释放实现无关。

## Decision

- 发料/退库/释放核心逻辑位于 `ReservationStockOperation`，统一按 `work_order → spare_part → spare_part_reservation` 加锁，再执行条件更新、流水、库存不变量校验与审计；HTTP 写入口为 `ReservationActionController`，响应契约为 `ReservationMutationResponse`。
- 发料仅 `active`/`partially_issued` 可操作，部分发料转 `partially_issued`，发完剩余转 `issued`；退库支持 `issued`/`partially_issued`/`released`，全部已发料退回转 `returned`，并支持 `released → returned`；释放仅 `active`/`partially_issued`，只释放剩余预占并转 `released`。错误状态/超量/超库存复用冻结错误码 `INVALID_TRANSITION`、`RESERVATION_EXCEEDED`、`RETURN_EXCEEDED`、`INSUFFICIENT_STOCK`。
- 审查补正：`partially_issued` 全部已发料退库时，未发料剩余预占须同步计入预占行 `released_quantity`，与备件 `reserved_quantity` 扣减使用同一 `releaseRemaining`；`StockInvariantValidator` 补终态剩余为 0 与 `returned_quantity == issued_quantity` 校验。
- 外部 VM 真实 MySQL 8.4 全量测试：183 个测试，0 失败、0 错误、0 跳过（`SparePartsMySqlIntegrationTest` 12 个，含新增 `partiallyIssuedFullReturnReleasesRemainingInMysql`）。
