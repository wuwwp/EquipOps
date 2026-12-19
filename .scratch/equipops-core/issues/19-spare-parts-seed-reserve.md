# 19: 备件目录、补货、预占与期初 receive seed

**What to build:** 备件库存与预占纵向切片：`GET /api/spare-parts`（主管/备件员完整字段；维修工仅目录字段 id/part_code/name/unit/available_quantity）、`GET /api/spare-parts/{id}/movements`、`POST /api/spare-parts/{id}/receive`（备件员，数量 > 0，锁备件行，增加 `on_hand_quantity`，写 `stock_movement(receive)` 与审计，不自动恢复暂停工单）、`POST /api/work-orders/{id}/reservations`（维修工 own，仅工单 `accepted`/`in_progress`/`paused`/`returned` 可预占，锁工单→备件，可用不足 409 `INSUFFICIENT_STOCK` 且不写预占，成功写 `active` 预占并原子增加 `reserved_quantity`）、`GET /api/work-orders/{id}/reservations` 按角色投影。扩展种子脚本通过正常 `receive` 建立期初库存：`SP-OIL-001` 一条 `receive=3`（note“期初库存”），`SP-FILTER-001` 无流水，并保持种子脚本幂等不重复入库。

**Blocked by:** #16 派单与接单

**Status:** ready-for-agent

- [ ] 备件列表/流水/预占查询按角色投影与数据范围返回；维修工看不到非目录字段
- [ ] `receive` 校验数量 > 0、锁备件行、写流水与审计；同 key 回放不重复加库存；不同 key 并发累加正确（C-11/C-14）
- [ ] 预占校验工单状态、可用量并原子更新；可用不足 409 且不写记录；并发 10 个预占仅 1 成功（C-02）
- [ ] 种子脚本通过正常 `receive` 建立 `SP-OIL-001` 期初 3，`SP-FILTER-001` 无流水；重复执行种子不重复增加库存
- [ ] 库存不变量 I-01/I-02 断言通过；幂等与角色权限测试通过
