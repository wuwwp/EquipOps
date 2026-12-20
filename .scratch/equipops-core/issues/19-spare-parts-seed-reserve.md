# 19: 备件目录、补货、预占与期初 receive seed

**What to build:** 备件库存与预占纵向切片：`GET /api/spare-parts`（主管/备件员完整字段；维修工仅目录字段 id/part_code/name/unit/available_quantity）、`GET /api/spare-parts/{id}/movements`、`POST /api/spare-parts/{id}/receive`（备件员，数量 > 0，锁备件行，增加 `on_hand_quantity`，写 `stock_movement(receive)` 与审计，不自动恢复暂停工单）、`POST /api/work-orders/{id}/reservations`（维修工 own，仅工单 `accepted`/`in_progress`/`paused`/`returned` 可预占，锁工单→备件，可用不足 409 `INSUFFICIENT_STOCK` 且不写预占，成功写 `active` 预占并原子增加 `reserved_quantity`）、`GET /api/work-orders/{id}/reservations` 按角色投影。扩展种子脚本通过正常 `receive` 建立期初库存：`SP-OIL-001` 一条 `receive=3`（note“期初库存”），`SP-FILTER-001` 无流水，并保持种子脚本幂等不重复入库。

**Blocked by:** #16 派单与接单

**Status:** resolved

- [x] 备件列表/流水/预占查询按角色投影与数据范围返回；维修工看不到非目录字段
- [x] `receive` 校验数量 > 0、锁备件行、写流水与审计；同 key 回放不重复加库存；不同 key 并发累加正确（C-11/C-14）
- [x] 预占校验工单状态、可用量并原子更新；可用不足 409 且不写记录；并发 10 个预占仅 1 成功（C-02）
- [x] 种子脚本通过正常 `receive` 建立 `SP-OIL-001` 期初 3，`SP-FILTER-001` 无流水；重复执行种子不重复增加库存
- [x] 库存不变量 I-01/I-02 断言通过；幂等与角色权限测试通过

## Decision

- 预占创建（首次 201 与幂等回放）统一返回 `ReservationTechnicianResponse`，不下发 `unit_price`/`currency`；OpenAPI 201 引用 `ReservationTechnician`。
- 备件员查询无预占且无流水关联的工单返回 404 `NOT_FOUND`，主管仍返回 200 空集合；预占仅允许加锁后 `assigned_to` 为当前维修工的工单，自报未指派返回 404 且不写 `work_order.transition_rejected`。
- `receive`/`reserve` 在幂等 claim/replay 之前完成请求 JSON 结构、字段集合与字段类型校验（含重复键与规范化前类型），原成功幂等记录不受影响；两个 POST 的原始字节在进入幂等执行器前用 `CharsetDecoder` + `CodingErrorAction.REPORT` 严格按 UTF-8 解码，非法字节返回 400 `VALIDATION_ERROR` 且无任何副作用。
- 公共 `IdempotentCommandExecutor` 识别根因 `SQLException` 的 MySQL 1213/1205（含 Spring 包装异常与 `nextException`），保留 processing 记录与 owner token 整事务重试最多 2 次；不重试业务 4xx、`OWNER_LOST` 或非 1213/1205 异常。契约未规定重试耗尽专用码且不新增 `ErrorCode` 枚举，耗尽后清理 processing 记录并复用现有 409 `IDEMPOTENCY_IN_PROGRESS` 表示并发冲突（可立即重试）。
- `DatabaseSeeder` 新增 `DataSource` 入口，打开独立连接与独立事务并显式设置 `READ COMMITTED`；期初库存在备件行锁内用锁定读复查“期初库存”流水，核对 `part_id`/`type=receive`/`quantity=3.00`/`note=期初库存`/`operator_id=storekeeper1`/`work_order_id=null`/`reservation_id=null` 及唯一对应 `spare_part.received` 审计，完全匹配才跳过，否则抛出明确异常。
- 抽取 `SparePartReceiveOperation` 供 `InventoryService.receive` 与期初 seed 共用（行锁、上限校验、`on_hand` 增加、receive 流水、不变量校验、`spare_part.received` 审计）；seed 固定操作人 `storekeeper1`、`trace_id`/`ip` 为 null。
- `receive`/`reserve`（含期初 seed）在持有备件行锁的同一事务内校验跨表库存不变量（流水合计、预占剩余、已发/已退、可用量、非负、逐预占数量约束），不一致即抛异常整体回滚。
- 修正库存测试夹具使直接插入的流水同步库存/预占字段；HTTP 与 MySQL 库存不变量断言补齐已发/已退流水合计、逐预占约束与 `released` 剩余为 0，并在每个库存测试结尾执行；补齐 `CoreDatabaseIntegrationTest` 预占检查约束拒绝用例。
- 收紧 C-11 并发断言：恰好 1 个无 `Idempotent-Replay` 的 200，其余 200 必须带 `Idempotent-Replay: true` 且响应体与首次成功完全一致，其余 409 为 `IDEMPOTENCY_IN_PROGRESS`。
- 补 `receive`/`reserve` 24 小时幂等过期按新请求生效测试；真实 MySQL 补 owner_token 失效/接管故障注入，断言旧请求 409 `IDEMPOTENCY_OWNER_LOST` 且库存、流水、预占、审计整体回滚，接管者幂等记录与副作用保留；InMemory 测试事务补齐库存仓库与审计记录的快照/回滚。
- 既有 MySQL 测试改为 seed 后记录期初审计 ID 并仅按该 ID 排除，保留“期初审计恰好 1 条”断言。
- OpenAPI 为三个备件/预占 GET 补 400 响应，`SparePartListResponse` 由 `oneOf` 改为 `anyOf`，并增加空页响应契约测试校验满足 schema。
- 外部 VM 真实 MySQL 8.4 全量 174 个测试通过，0 失败、0 错误、0 跳过；真实 MySQL 用例 47 个（含备件 MySQL 8 个、幂等 MySQL 5 个、Core 数据库 6 个及既有回归）。
