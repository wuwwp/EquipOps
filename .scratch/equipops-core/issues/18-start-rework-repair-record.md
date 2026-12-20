# 18: 开工、返工、维修记录与设备状态

**What to build:** 开工与维修过程纵向切片：`POST /api/work-orders/{id}/start` 处理 `accepted → in_progress`（创建 `repair_cycle`：`cycle_no=1, is_rework=false`）与 `returned → in_progress`（新周期 `cycle_no=当前最大+1, is_rework=true`），请求必须带 `expected_permit_version`，锁工单行后校验最新许可版本一致（否则 409 `PERMIT_VERSION_CONFLICT`）且结果 `RELEASE`（否则 409 `SAFETY_PERMIT_NOT_RELEASED`）；若有活跃停机则将设备置 `maintenance`；更新 `start_repair_at` 等字段按 #4 决策。`PUT /api/work-orders/{id}/repair-record` 支持当前周期维修记录 upsert（`cause`/`measures`/`test_result`/`labor_hours`），仅负责维修工且在 `in_progress` 当前周期可写。全部写状态历史与审计；权限按 own 范围；接入幂等执行器。

**Blocked by:** #17 安全许可提交、审批与版本查询; #4 决定暂停/恢复时间戳字段更新语义

**Status:** resolved

## Decision

- 已实现开工/返工与维修记录纵向切片：`POST /api/work-orders/{id}/start`（`accepted → in_progress` 创建 `cycle_no=1`；`returned → in_progress` 创建 `max+1, is_rework=true`；复用 `SafetyPermitService.requireReleased` 与同一 `work_order` 行锁）与 `PUT /api/work-orders/{id}/repair-record`（当前周期 upsert、审计文本截断）；均接入幂等执行器；未新增契约外路由。
- `work_order.start_rejected` 为新增审计动作：`object_type="work_order"`、`object_id=work_order_id`；`before={status}`；`after={attempted_action:"start", expected_from:"accepted/returned", to_status:null, error_code:<原错误码>, expected_permit_version, latest_permit_version, permit_result}`（无许可时 `permit_result=null`）；仅在进入许可闸门后返回 `SAFETY_PERMIT_NOT_RELEASED` / `PERMIT_VERSION_CONFLICT` 时于业务事务回滚后独立写入，原 409 错误响应不变；400/404/403、幂等冲突与 `INVALID_TRANSITION` 不写此动作，`work_order.transition_rejected` 保持。
- `/start` 与 `/repair-record` 入口采用严格 JSON 校验：`expected_permit_version` 必须为 JSON 整数且 ≥0；维修记录三个文本字段必须为 JSON 字符串、非空白且 UTF-8 字节数 ≤65535；`labor_hours` 保持严格十进制字符串校验；未知/缺失字段一律 400 `VALIDATION_ERROR`。
- `/start` 的 `maintenance` 联动仅当当前工单通过 `downtime_work_order` 关联到该设备的 `status='active'` 停机时触发（`hasActiveDowntimeLinkedToWorkOrder(equipmentId, workOrderId)`）；同设备其他工单的活跃停机不触发。
- 外部 VM 真实 MySQL 8.4 全量 149 个测试通过，0 失败、0 错误、0 跳过；真实 MySQL 累计验证 Core 3、Auth 4、Catalog 3、Idempotency 4、ManualReport 5、Alarm 6、DispatchAccept 3、SafetyPermit 3、WorkOrderProgress 4，共 35 个。

- [x] `accepted → in_progress` 创建 `cycle_no=1,is_rework=false` 周期，时间戳符合 #4，设备状态联动正确
- [x] `returned → in_progress` 创建 `cycle_no=max+1,is_rework=true` 周期（可用夹具或验收后退回路径验证）
- [x] 许可版本不一致/非 `RELEASE`/缺 `expected_permit_version` 的错误码与状态保持正确；许可变更与开工并发按 C-13 唯一断言
- [x] 维修记录在 `in_progress` 当前周期可新增/修改，非本人或非 `in_progress` 被拒；`labor_hours` 等字段校验正确
- [x] 状态历史、审计（按 #3）与幂等回放/冲突测试通过
