# 20: 发料、退库与释放

**What to build:** 备件发料、退库与释放纵向切片：`POST /api/reservations/{id}/issue`（备件员，数量 > 0，锁工单→备件→预占，条件原子更新；支持部分发料，状态 `active → partially_issued → issued`；超剩余 409 `RESERVATION_EXCEEDED`、超库存 409 `INSUFFICIENT_STOCK`）、`POST /api/reservations/{id}/return`（备件员，仅 `issued`/`partially_issued`/`released` 且 `issued_quantity > 0`，超额 409 `RETURN_EXCEEDED`，全部已发料退回后状态 `returned`，部分退回保持原状态，支持 `released → returned`）、`POST /api/reservations/{id}/release`（维修主管，仅 `active`/`partially_issued`，释放剩余预占 `reserved -= 剩余`、`released_quantity += 剩余`、状态 `released`）。同步写库存流水与审计，覆盖并发发料/释放/退库（C-03/C-05/C-15/C-16）及库存不变量 I-03~I-06。

**Blocked by:** #19 备件目录、补货、预占与期初 receive seed

**Status:** ready-for-agent

- [ ] 部分发料/全部发料状态与数量正确；超剩余/超库存条件原子更新失败返回 409，无负库存与重复流水
- [ ] 并发发同一预占 1 成功 1 409（C-03）；并发发料/释放互斥（C-15）；并发退库不超额（C-16）
- [ ] 退库支持部分退回与全部退回转 `returned`，以及 `released → returned` 路径；错误状态/量被拒
- [ ] 释放只释放剩余预占，已发料不退；再次释放 409
- [ ] 库存不变量 I-03~I-06 在每个测试后成立；流水与审计按 #3 落库
- [ ] 角色权限（备件员发料/退库、主管释放）与幂等测试通过
