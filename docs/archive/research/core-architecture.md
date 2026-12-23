# EquipOps 第一阶段核心流程实现骨架（架构研究）

> 状态：架构研究基线；第一阶段 Java 核心闭环已按 #01~#25 落地验收，结构差异已在本文标注（如未单独抽出 `EquipmentStatusSynchronizer`、持久化实际使用 Spring `JdbcTemplate`）。
> 基线：`README.md`、`docs/design.md` §4/§9、`docs/domain-model.md`、`docs/api.md` §4/§6、`docs/permissions.md`、`docs/testing.md`、`docs/archive/research/tech-stack-verification.md`（2026-12-19）。
> 约束：MyBatis-Plus 依赖固定为 `mybatis-plus-spring-boot4-starter:3.5.19`（第一阶段主代码未调用其 API，实际持久化实现使用 Spring `JdbcTemplate`）；Testcontainers 使用 `org.testcontainers:testcontainers-mysql:2.0.5`；Docker 镜像 digest 与 Python/Docker 运行时实测留待后续放行门。

## 1. 第一阶段范围

### 1.1 纳入实现（核心闭环）

| 能力 | 接口（核心） | 说明 |
|---|---|---|
| 登录与权限 | `POST /api/auth/login`、`GET /api/auth/me`；目录只读：`GET /api/scan/{token}`、`GET /api/equipment`、`GET /api/equipment/{id}`、`GET /api/fault-types`、`GET /api/users?role=technician` | BCrypt、HS256 JWT（Nimbus `JwtEncoder`/`JwtDecoder`，单数 `role` claim）、失败锁定、登录限流、角色 403、范围 404 |
| 建单与重复并入 | `POST /api/work-orders`、`POST /api/integrations/alarms`、`POST /api/equipment/{id}/simulated-alarms`、`GET /api/source-events`、`POST /api/source-events/{event_row_id}/dedup-review` | 故障类型解析、`equipment_event` + `work_order_source_event`、`active_dedup_key` 唯一、300 秒/内容冲突/裁决、事件时间窗口 |
| 派单 / 接单 | `POST /api/work-orders/{id}/dispatch`、`POST /api/work-orders/{id}/accept` | 状态条件更新、`assigned_to` 校验、首次 `accepted_at` |
| 安全许可 | `POST /api/work-orders/{id}/safety-confirmations`、`POST /api/work-orders/{id}/safety-permits/review`、`GET /api/work-orders/{id}/safety-permits` | 版本快照、A/B 完整检查 / C 简化检查、`expected_version` |
| 维修过程 | `POST /api/work-orders/{id}/start`、`POST /api/work-orders/{id}/pause`、`POST /api/work-orders/{id}/continue-repair`、`PUT /api/work-orders/{id}/repair-record` | 维修周期、返工新周期、暂停区间、许可版本校验、恢复条件 |
| 验收与关单 | `POST /api/work-orders/{id}/submit-acceptance`、`POST /api/work-orders/{id}/acceptance`、`POST /api/work-orders/{id}/close`、`POST /api/work-orders/{id}/cancel` | 验收记录、退回重置许可、`pending_close` 释放去重键、取消闭包 |
| 备件 | `GET /api/spare-parts`、`GET /api/spare-parts/{id}/movements`、`POST /api/spare-parts/{id}/receive`、`POST /api/work-orders/{id}/reservations`、`GET /api/work-orders/{id}/reservations`、`POST /api/reservations/{id}/issue`、`POST /api/reservations/{id}/return`、`POST /api/reservations/{id}/release` | 锁顺序 + 条件原子更新 + 库存不变量 |
| 停机与设备状态 | 由建单/开工/暂停/恢复/提交验收/验收/取消内部驱动，无独立写接口 | 活跃停机唯一、`primary`/`linked`、回拨、停机结束、设备状态投影 |
| 状态历史 / 审计 / 幂等 | 所有写接口统一经过幂等执行器；`GET /api/audit-logs`（维修主管）；`GET /api/work-orders`、`GET /api/work-orders/{id}`（角色投影，仅第一阶段字段块） | `work_order_status_history`、`audit_log`、`idempotency_record` 租约 + fencing |

### 1.2 明确后置

| 后置能力 | 后置内容 | 对第一阶段的影响 |
|---|---|---|
| 附件 | `attachment` 表、上传/下载接口、对账任务 | 第一阶段不建表、不实现 `multipart` 幂等分支；`acceptance` 接口本来就不收附件 |
| 转单 | `work_order_transfer` 表及接口 | 不建表；转单批准触发的许可重置在第二阶段接入 `resetToHold` |
| 更正经办 | `work_order_correction` 表及接口 | 不建表；已完成工单只读 |
| AI 助手 / AI 复核 | `agent_run`、`agent_review`、`agent_review_history`、Python 服务及接口 | 不建表；工单详情投影不返回 AI 块 |
| SLA | `due_response_at`/`due_resolve_at`/`response_sla_result`/`resolve_sla_result` 的计算与定时任务 | `work_order` DDL 保留这些列（`sla_class` 建单时照常快照）；第一阶段不计算、不写结果，默认 `pending`/空 |
| 通知 | `notification` 表、站内通知接口、事件通知触发 | 不建表、不写通知；各写用例只在同事务写审计与状态历史，第二阶段把通知写入挂到相同用例入口 |
| 报表 | 报表查询接口 | 不建表、不实现接口 |
| 设备履历 / 转单队列读取 | `GET /api/equipment/{id}/history`、转单相关读取 | 读取接口后置；`GET /api/work-orders/{id}` 仅返回第一阶段字段块 |

## 2. 系统追踪：共享状态、所有者与写入路径

### 2.1 共享状态所有权矩阵

每个可变状态只有一个所有者模块；其他模块只能调用其公开端口（同一事务内执行），不得直接写对方的表。

| 状态 / 表 | 所有者模块 | 写入触发 | 保护 / 约束 |
|---|---|---|---|
| `work_order` 行（状态、指派、时间戳、暂停快照、取消/关单字段） | `workorder` | 建单/并入、派单、接单、开工、暂停、恢复、提交验收、验收、关单、取消 | 行锁 + 条件更新 `where id=? and status=?`；生成列 `active_dedup_key` 唯一索引；`order_no` 唯一 |
| `work_order_status_history` | `workorder` | 每次工单状态迁移 | 与 `work_order` 同事务：旧当前行写 `left_at`，插入新当前行 `left_at=null` |
| `work_order_pause` + 工单暂停快照 | `workorder` | 暂停、恢复、取消（暂停中） | 每次进入暂停一行；恢复/取消闭合打开行；取消不清空最近一次快照 |
| `work_order_no_seq` | `workorder` | 建单 | 与建单在同一事务内锁 `work_order_no_seq` 行自增；`biz_date` 按 Asia/Shanghai |
| `repair_cycle` / `repair_record` | `repair`（或并入 `workorder`，二选一后固定） | 开工/恢复、保存维修记录、提交验收 | `(work_order_id, cycle_no)` 唯一、`repair_record(repair_cycle_id)` 唯一；条件更新状态 |
| `acceptance_record` | `repair` | 操作工验收 | `repair_cycle_id` 唯一；`rejected` 必须有 `rework_reason` |
| `safety_permit` / `safety_permit_check` | `permit` | 安全确认、许可审批、验收退回（第二阶段转单批准） | `(work_order_id, version)` 唯一；`expected_version`；无记录时 `latest_version=0` |
| `spare_part` | `inventory` | 补货、发料、退库、释放、取消自动退库 | 行锁 + 条件原子更新；生成列 `available_quantity`；检查约束与非负约束 |
| `spare_part_reservation` | `inventory` | 预占、发料、退库、释放、取消闭包 | 行锁 + 条件原子更新；`quantity > 0`、`issued+released <= quantity`、`returned <= issued` |
| `stock_movement` | `inventory` | 补货、发料、退库、取消自动退库 | 只追加；类型 `receive/issue/return` |
| `downtime` / `downtime_work_order` | `downtime` | 建单/告警、验收通过、取消 | `active_equipment_id` 唯一、`active_primary_downtime_id` 唯一；设备行锁内变更 |
| `equipment.status` | 表所有者 `catalog`；实际由 `downtime.DowntimeService`、`repair.WorkOrderProgressService`、`WorkOrderAcceptanceService`、`WorkOrderCancelService` 在持有设备行锁的调用路径内更新（原设计 `downtime.EquipmentStatusSynchronizer` 未单独建类） | 建单创建停机、进入/离开 `in_progress`、验收通过结束停机、取消 | 设备行锁内按「活跃停机 + 任一关联工单 `in_progress`」重算 |
| `equipment_event` / `work_order_source_event` | `intake` | 人工报修、告警接收、疑似重复裁决 | `equipment_event(source_type,source_event_id)` 唯一；`work_order_source_event(source_type,source_event_id)` 唯一、`equipment_event_id` 唯一 |
| `audit_log` | `shared.audit` | 全部写用例 | 只追加，脱敏，和业务同事务 |
| `idempotency_record` | `shared.idempotency` | 所有需要幂等的写接口 | `(actor_id, endpoint, idempotency_key)` 唯一；租约 + `owner_token` fencing |
| `user` 登录计数 / 锁定 / 最后登录时间 | `identity` | 登录成功/失败 | 行锁/原子自增；第 5 次失败锁 15 分钟，第 6 次起 429 |

### 2.2 全局加锁顺序（条件前缀，唯一）

- 涉及设备/停机的路径：`equipment → work_order（多张按 id 升序）→ spare_part（id 升序）→ spare_part_reservation（id 升序）`。`/cancel` 先无锁读工单取 `equipment_id`，**无条件先锁 equipment**，再按序锁余下资源并复核状态。
- 不涉及设备的库存路径：`work_order → spare_part（id 升序）→ spare_part_reservation（id 升序）`。
- `receive` 只锁 `spare_part`；安全许可提交/审批、保存维修记录、关单、派单、接单只锁 `work_order` 行。
- 需要锁预占但不知道 `part_id` 时：先无锁读候选预占的 `part_id` 集合，按序锁备件后再锁预占并复核。
- 所有事务隔离级别 `READ COMMITTED`；捕获 1213/1205 时整事务回滚最多重试 2 次（第一阶段无外部副作用，均可安全重试）。

### 2.3 写用例 × 锁与写入矩阵

| 用例 | 锁顺序 | 主要写入 | 关键校验与失败码 |
|---|---|---|---|
| 登录 | 锁 `user` 行（失败计数） | `user.failed_login_count/locked_until/last_login_at` | 1–4 次 401、第 5 次 401 + 锁 15 分钟、第 6 次起 429 `AUTH_ACCOUNT_LOCKED`；用户名+IP 10 次/分 429 `AUTH_RATE_LIMITED` |
| 人工报修 / 告警接收（建单或并入） | 锁 `equipment` → 目标 `work_order`（并入时）→ `work_order_no_seq`（仅新建，与建单同一事务） | `equipment_event`、`work_order_source_event`、`work_order`、`downtime`/`downtime_work_order`、`equipment.status`、历史、审计 | 时间窗口 `EVENT_TIME_OUT_OF_RANGE`；故障类型 `FAULT_TYPE_UNKNOWN`/`FAULT_TYPE_AMBIGUOUS`；来源事件同 ID 不同 hash `SOURCE_EVENT_CONFLICT`；`active_dedup_key` 唯一冲突 → 查回原单并入；`dedup_review_status=pending` 规则 |
| 疑似重复裁决 | 锁 `work_order_source_event` 行 | 裁决字段 + 审计 | 仅 `pending` 可裁决；`comment` 必填；`resolved_separate` 不建单不迁移 |
| 派单 | 锁 `work_order` | 状态/指派/历史/审计 | 仅 `pending_dispatch`；维修工必须启用；否则 409 `INVALID_TRANSITION`/400 |
| 接单 | 锁 `work_order` | 状态、`accepted_at`（仅首次）、历史、审计 | 非被派维修工 404；条件更新 `assigned → accepted`，并发失败 409 |
| 安全确认 / 许可审批 | 锁 `work_order` | `safety_permit` + `safety_permit_check`、审计 | 仅 `accepted`/`returned`；`expected_version` 不符 409 `PERMIT_VERSION_CONFLICT`；检查项/决策集合严格校验 400；C 类审批 409 `INVALID_TRANSITION` |
| 开工 / 返工重新开工 | 锁 `equipment` → `work_order` | `work_order`、`repair_cycle`、历史、`equipment.status`、审计 | 校验最新许可版本与 `RELEASE`：`PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`；`accepted→cycle_no=1`，`returned→cycle_no=max+1,is_rework=true` |
| 暂停 | 锁 `equipment` → `work_order` | 工单状态/暂停快照、`work_order_pause`、历史、`equipment.status`、审计 | 仅 `accepted`/`in_progress`；从 `accepted` 暂停须最新 `RELEASE` 否则 409 `SAFETY_PERMIT_NOT_RELEASED`；`reason` 仅 `waiting_parts`、`note` ≤200 |
| 恢复维修 | 锁 `equipment` → `work_order` | 闭合 `work_order_pause`、`repair_cycle`（创建或累加 `pause_seconds`）、工单状态/快照、历史、`equipment.status`、审计 | 版本不一致 `PERMIT_VERSION_CONFLICT`；非 `RELEASE` `SAFETY_PERMIT_NOT_RELEASED`；自 `pause_started_at` 以来无 `issue` 流水 409 `CONTINUE_CONDITION_NOT_MET` |
| 保存维修记录 | 锁 `work_order` | `repair_record`（当前周期 upsert）、审计 | 仅 own 且 `in_progress`；提交验收后不可改 |
| 提交验收 | 锁 `equipment` → `work_order` | 工单状态、周期 `ended_at`、`submit_acceptance_at/first_submitted_at`、历史、`equipment.status`、审计 | 维修记录完整；`in_progress → pending_acceptance` |
| 验收（passed） | 锁 `equipment` → `work_order` | `acceptance_record`、工单状态 `pending_close`、`accepted_acceptance_at`、`downtime` 结束（无其他活跃工单时）、`equipment.status`、历史、审计 | 操作工范围校验 404；`active_dedup_key` 自动释放；`pending_close` 不算停机活跃工单 |
| 验收（rejected） | 锁 `equipment` → `work_order` | `acceptance_record`、工单 `returned`、新许可版本（重置 `HOLD`）、`equipment.status`、历史、审计 | `rework_reason` 必填；同事务重置许可 |
| 关单 | 锁 `work_order` | 工单 `completed`、`closed_at/by`、历史、审计 | 仅 `pending_close`；存在 `active`/`partially_issued` 预占 409 `ACTIVE_RESERVATION_ON_CLOSE`；`issued`/`released` 已发未退不强制退 |
| 取消 | 无条件锁 `equipment` → `work_order` → `spare_part`（升序）→ `spare_part_reservation`（升序） | 工单 `cancelled`、暂停区间闭合、全部预占释放/自动退库、停机 `primary` 重算或结束、设备状态、历史、审计 | 仅 `pending_dispatch`/`assigned`/`accepted`/`paused` 且无周期；无活跃残留与未退发料；`ended` 停机不可改 |
| 补货 receive | 锁 `spare_part` | 库存、`stock_movement(receive)`、审计 | `quantity > 0`；不自动恢复暂停工单；期初库存也走本路径 |
| 预占 | 锁 `work_order` → `spare_part` | `spare_part.reserved_quantity`、`spare_part_reservation`、审计 | 工单状态限 `accepted`/`in_progress`/`paused`/`returned`；可用不足 409 `INSUFFICIENT_STOCK`，不写预占 |
| 发料 | 无锁读预占取 id → 锁 `work_order` → `spare_part` → `reservation` | 库存、预占、`stock_movement(issue)`、审计 | 条件更新 `remaining >= qty`、`on_hand >= qty`；不足 409 `RESERVATION_EXCEEDED`/`INSUFFICIENT_STOCK` |
| 退库 | 锁 `work_order` → `spare_part` → `reservation` | 库存、预占、`stock_movement(return)`、审计 | 仅 `issued`/`partially_issued`/`released` 且已发料；超额 409 `RETURN_EXCEEDED`；全部已退 → `returned` |
| 释放 | 锁 `work_order` → `spare_part` → `reservation` | 库存 `reserved`、预占、审计 | 仅 `active`/`partially_issued`；释放剩余预占，状态 `released`；并发发料/释放互斥 |

## 3. 两套候选方案

### 3.1 方案 A：领域所有权模块化单体 + 用例编排 + 显式事务脚本

**表结构**：按 `domain-model.md` v14 原样规范落地核心表（生成列、唯一索引、检查约束、外键全部下推到 MySQL），不新增业务表。第一阶段建 24 张表（含 `equipment_type` 引用表，见 §5.1）：

- 参考与身份：`workshop`、`equipment_type`、`fault_type`、`user`、`equipment`、`qr_token`
- 接入：`equipment_event`、`work_order_source_event`
- 工单与维修：`work_order`、`work_order_status_history`、`work_order_pause`、`repair_cycle`、`repair_record`、`acceptance_record`、`work_order_no_seq`
- 安全许可：`safety_permit`、`safety_permit_check`
- 备件：`spare_part`、`spare_part_reservation`、`stock_movement`
- 停机：`downtime`、`downtime_work_order`
- 平台：`idempotency_record`、`audit_log`

附件、转单、更正、通知、Agent 表留到后续 Flyway 迁移（`V2+`）。`work_order` 的 SLA 结果列保留但第一阶段不计算。

**模块边界**（依赖单向：`web → usecase → 领域模块 → shared`）：

```text
web/            控制器、请求校验、错误映射、角色/范围入口
usecase/        每个写用例一个显式命令处理器；事务边界、锁计划、编排
identity/       user、登录、失败锁定、限流
catalog/        workshop/equipment_type/equipment/qr_token/fault_type
intake/         equipment_event、work_order_source_event、去重与故障类型映射
workorder/      work_order、状态机、状态历史、暂停、维修周期/记录/验收、单号
permit/         safety_permit、逐项评估规则
inventory/      备件、预占、库存流水、条件原子更新
downtime/       停机、停机关联、设备状态同步器
shared/         security(JWT)、idempotency、canonical、audit、tx/lock、clock、web
```

- 领域模块拥有自己的表；跨模块只调用对方 `Port` 接口，且所有模块操作都在调用方开启的同一事务中执行，领域模块内部不自行开事务。
- 状态迁移集中在 `workorder`：一张纯代码的允许迁移表 + 唯一 `WorkOrderTransitionRecorder`，同步写 `work_order`、`status_history`、`audit_log`。
- 每个写用例一个处理器，显式写清楚锁顺序、状态校验、调用的端口、返回响应；幂等执行器在外层统一包住事务与 fencing。
- MyBatis-Plus 只做单表 CRUD 与基础映射；`select ... for update`、条件原子更新、复杂查询写在 mapper XML/注解里，SQL 关键字小写。

**关键接口草图**：

```java
// shared/idempotency
interface IdempotentCommandExecutor {
  <T> T execute(IdempotencyContext ctx, Supplier<CommandResult<T>> command);
}
record IdempotencyContext(long recordId, String ownerToken, String actorScopeKey,
                          String endpoint, String requestHash, Actor actor) {}
record CommandResult<T>(int status, T body) {}

// shared/tx
interface TransactionRunner { <T> T inTx(Supplier<T> work); }
interface LockCoordinator {
  void lockEquipment(long equipmentId);
  void lockWorkOrder(long workOrderId);
  void lockSpareParts(Collection<Long> partIds);        // 按 id 升序
  void lockReservations(Collection<Long> reservationIds); // 按 id 升序
}

// workorder
interface WorkOrderService {
  WorkOrder lockAndLoad(long id);
  void transition(long id, WorkOrderAction action, Actor actor, TransitionMeta meta); // 条件更新+历史+审计
  long createFromIntake(NewWorkOrder newOrder); // 分配单号、写初始历史
}
interface OrderNoAllocator { String next(Instant now); }

// permit
interface PermitService {
  PermitSnapshot latest(long workOrderId);                 // 无记录 version=0
  void requireReleased(long workOrderId, int expectedVersion);
  PermitSnapshot submitConfirmation(long workOrderId, int expectedVersion, Actor tech, List<CheckInput> checks);
  PermitSnapshot review(long workOrderId, int expectedVersion, Actor supervisor, List<DecisionInput> decisions);
  PermitSnapshot resetToHold(long workOrderId, Long actorId);
}

// inventory
interface InventoryService {
  Reservation reserve(long workOrderId, long partId, BigDecimal qty, Actor actor);
  void issue(long reservationId, BigDecimal qty, Actor actor);
  void returnQty(long reservationId, BigDecimal qty, Actor actor);
  void release(long reservationId, Actor actor);
  void cancelClosure(long workOrderId, Actor actor); // 释放剩余+自动退已发料
  boolean hasOpenRemaining(long workOrderId);        // active/partially_issued
  boolean hasIssueSince(long workOrderId, Instant since);
}

// downtime / catalog
interface DowntimeService {
  void attachOnIntake(long equipmentId, long workOrderId, IntakeDowntimeInfo info);
  void onWorkOrderEnteredInProgress(long workOrderId);
  void onWorkOrderLeftInProgress(long workOrderId);
  void onWorkOrderLeftActiveSet(long workOrderId, Instant at); // 验收通过/取消
  void onCancel(long workOrderId, long equipmentId, Instant at);
}
interface EquipmentStatusSynchronizer { void sync(long equipmentId); } // 原设计接口：第一阶段未单独抽出该类型，状态更新在持有设备行锁的 downtime/repair 服务中完成

// shared/audit
interface AuditRecorder { void record(AuditEntry entry); }
```

**事务与幂等入口**：所有带 `Idempotency-Key` 的写接口都由 `IdempotentCommandExecutor` 包住：外层先占位/回放/冲突/接管，内层用一个 `READ_COMMITTED` 事务执行业务，提交前在同一事务执行 `idempotency_record` 的 `owner_token` 条件完成更新；影响 0 行整体回滚并返回 409。登录、告警接收（天然幂等）用 `TransactionRunner` 或各自的唯一约束实现，不伪造幂等键。

### 3.2 方案 B：状态机引擎 + 同步领域事件监听 + 聚合/JSON 精简表

**表结构**：以「事件日志为事实源、当前状态为投影」组织，精简为约 17 张表：

- `work_order_event`（新增，通用只追加事件表：`work_order_id, action, from_status, to_status, payload json, actor_id, created_at`）记录每次动作；`work_order` 作为当前状态投影；`work_order_status_history` 与审计从事件派生或只保留最小摘要。
- `safety_permit` 用一个 `checks json` 列保存全部检查项，删除 `safety_permit_check` 表。
- `repair_cycle` 合并维修记录字段（`cause/measures/test_result/labor_hours`）与验收结论字段（`result/comment/rework_reason/accepted_by/at`），删除 `repair_record`、`acceptance_record` 表。
- 暂停区间从 `work_order_status_history` 的 `paused` 区间推导，删除 `work_order_pause` 表。
- 备件、停机、幂等、审计保持规范表结构。

**模块边界**：

```text
web → TransitionEngine（通用状态机引擎）
        ├─ TransitionDefinition 表（from/action/to/guard）
        ├─ PermitEffect / InventoryEffect / DowntimeEffect / HistoryAuditEffect（同步监听器）
        └─ 各能力 Repository（直接按表读写）
```

**关键接口草图**：

```java
interface TransitionEngine {
  TransitionResult apply(TransitionCommand command); // 查定义 → guard → 锁 → 改 work_order 投影 → 写 event → 同步派发 effect
}
interface TransitionDefinition {
  WorkOrderStatus from(); WorkOrderAction action(); WorkOrderStatus to();
  boolean guard(TransitionContext ctx);
}
interface TransitionEffect {
  void onTransition(TransitionEvent event); // 与状态写入同一事务同步执行
}
```

**优点**：新增动作只需加一条定义和若干监听器；天然统一时间线和审计；表少、映射少。**问题**：事务边界与锁顺序被隐藏在引擎/监听器之间——取消工单需要同时锁设备、工单、备件、预占并按序操作，监听器难以声明和验证这一计划；JSON 字段丢失数据库级约束与后续外键（例如第二阶段附件必须引用 `acceptance_record.id`，合并表会破坏该归属键；逐项审批人也无法用唯一约束/外键保护）；派生 `status_history`/暂停区间会让 SLA 与状态查询复杂化；与 v14 冻结表结构冲突，需要重写数据模型和放行门交付物。

### 3.3 对比与推荐

| 维度 | 方案 A（领域所有权模块化单体 + 用例编排） | 方案 B（状态机引擎 + 事件监听 + JSON 精简表） |
|---|---|---|
| 表结构与不变量 | 规范表 + 生成列/唯一/检查/外键，数据库兜底 | 合并表 + JSON，约束大量转移到应用层 |
| 状态与并发所有权 | 每个用例显式锁顺序、条件更新，清晰可审计 | 引擎与监听器隐式编排，锁计划难统一校验 |
| 事务与幂等位置 | 幂等执行器唯一拥有事务边界，fencing 与业务同事务 | 事务包在引擎外，effect 与幂等的协作需要额外约定 |
| 与 v14 文档 / §9 兼容 | 直接对应 `domain-model.md`，DDL/OpenAPI 可交付 | 需改数据模型与测试夹具，放行门返工 |
| 二期演进（附件/转单/AI/通知） | `acceptance_record.id` 等外键现成；新表按迁移递增 | 合并表破坏附件归属键，后续需返工拆分 |
| 测试与排错 | 每个接口一条显式路径，C-01~C-19 易定位 | 事件/监听器顺序问题难排查，测试需要更多脚手架 |
| 实现成本 | 每个用例有显式处理器与锁计划样板 | 初期套引擎后样板少，复杂场景（取消/验收）反而更绕 |

**推荐方案 A**。取舍：接受每个用例写显式编排与锁计划带来的样板代码，换取状态所有权清晰、并发正确性可逐条核对、不偏离冻结的 v14 数据模型；同时吸收方案 B 的一个优点——把允许迁移集中为纯代码的 `WorkOrderTransitions` 表，但不用事件引擎驱动副作用。若未来用例数量继续增长（第二阶段转单/附件、后续 AI 复核），再评估把事件监听作为「通知/审计」这一单一横切点的实现细节，不改变领域所有权与锁顺序。

## 4. 推荐方案的实施骨架

### 4.1 请求与写事务链路

```text
HTTP
 → Spring Security 过滤器：JWT 验签/iss/aud/exp、role → ROLE_<大写>、Actor
 → IdempotencyFilter（仅需要幂等的写接口）：解析/校验 Idempotency-Key，缓存请求体，计算 request_hash；
     completed 同 hash → 回放；completed 异 hash → 409；processing 租约内 → 409；
     processing 租约过期 → 条件接管；无记录 → 插入 processing（owner_token 随机 128 位，lease=now+5min）
 → Controller：参数校验 → 调用 usecase 命令处理器（不直接写 SQL）
 → IdempotentCommandExecutor：开启 READ_COMMITTED 事务 → 命令处理器按锁计划执行 → 同事务完成幂等记录（owner_token 条件更新）→ 提交
     ↑ 失败回滚后：条件删除 processing 记录（owner_token 匹配）；影响 0 行 → 409 IDEMPOTENCY_OWNER_LOST
 → 序列化响应（回放时使用同一状态码与 body，响应头 Idempotent-Replay: true）
```

### 4.2 幂等记录细节

- 作用域唯一键 `(actor_id, endpoint, idempotency_key)`，`endpoint = METHOD + 路由模板`；`expires_at = created_at + 24h`，过期后同 key 视为新请求（查询时忽略过期记录并在同一唯一键上重新占位/清理）。
- JSON 写接口的 `request_hash` 按 `method + "\n" + 实际路径 + "\n" + 规范化 query + "\n" + 规范化 JSON body` 计算（各段固定顺序、`\n` 连接；实际路径含资源 id、不含 query 串；path 无 query 时规范化 query 为空串）；multipart 分支后置到附件阶段。
- 同 key 同 hash 且 `state='completed'`：回放 `response_status`/`response_body`，不重新执行，带头 `Idempotent-Replay: true`。
- 同 key 异 hash：409 `IDEMPOTENCY_KEY_CONFLICT`；同 key 处理中租约内：409 `IDEMPOTENCY_IN_PROGRESS`。
- 租约过期接管：条件更新 `owner_token=new, lease_expires_at=now+5min where state='processing' and lease_expires_at < now()`；原请求提交时 `owner_token` 条件更新影响 0 行 → 事务回滚 → 409 `IDEMPOTENCY_OWNER_LOST`。
- 只缓存成功（2xx）响应；4xx/5xx 失败清理必须带 `state='processing' and owner_token=:my_token`，影响 0 行不删除并返回 409 `IDEMPOTENCY_OWNER_LOST`。
- 告警接收使用 `(source_type, source_event_id)` 唯一约束天然幂等（同 hash 回原结果、异 hash 409 `SOURCE_EVENT_CONFLICT`）；登录走正常事务 + 失败锁定/限流，不占幂等表。

### 4.3 身份、权限与数据范围

- `identity` 使用 BCrypt；登录成功校验 `enabled=1` 并清零失败计数、刷新 `last_login_at`；失败时按行锁/原子自增累加；`locked_until` 与第 5/6 次边界严格按 `permissions.md` §3。用户名+IP 限流在单实例内存中按固定窗口计数（10 次/分），用可注入 `Clock` 便于测试；重启清零，单实例部署可接受，后续多实例再外置。
- JWT：Nimbus `JwtEncoder` 签 HS256（`iss=equipops`、`aud=equipops-api`、`sub`、`username`、单数 `role`、`workshop`、`iat`、`exp=30min`）；`JwtDecoder` 适配器支持 `JWT_SECRET` 与可选 `JWT_SECRET_PREVIOUS` 验签，校验签名、`exp`（60 秒偏移）、`iss`、`aud`；`JwtAuthenticationConverter` 仅接受四个角色值并映射为 `ROLE_<大写>`。密钥只从环境变量读取，长度不足启动失败。
- 授权分两层：`web`/usecase 先校验角色（不允许 → 403）；查询与命令统一使用 `AccessScope(actor)` 过滤数据范围，资源不存在或越界 → 404（不泄露存在性）。`GET /api/work-orders/{id}` 与子资源使用同一投影器，按角色裁剪字段块；第一阶段不返回附件/AI/通知/转单块（后续阶段扩展 schema）。
- 安全响应头、同源 CORS、Actuator 暴露范围、反向代理头策略按 `design.md` §10 与 `permissions.md` §3 配置。

### 4.4 状态机与业务规则落点

- `WorkOrderTransitions`：以 `(fromStatus, action) → toStatus` 的纯枚举表集中定义合法迁移；`/start` 在 `accepted` 与 `returned` 都有目标 `in_progress`，靠状态判断周期创建规则；取消额外校验无维修周期。
- 状态迁移统一经 `WorkOrderTransitionRecorder`：条件更新 `work_order`（影响 0 行 → 409 `INVALID_TRANSITION`）→ 关闭旧 `status_history` 行并插入新行 → 写审计；任何绕过该组件的状态写入被架构测试拒绝。
- 安全许可：每次提交/审批都在 `expected_version` 校验通过后插入 `version=latest+1` 新快照及检查项；`risk_level` 由 `equipment.criticality` 决定（A/B `full`，C `simplified`）；版本 0 仅在应用层存在。`/start`、`/continue-repair` 先锁工单再调用 `PermitService.requireReleased`。
- 维修周期：`/start` 创建 `cycle_no=1,is_rework=false`（`accepted` 首次）或 `max+1,is_rework=true`（`returned` 返工）；暂停不结束周期；`/continue-repair` 对已有周期累加 `pause_seconds`，无周期则创建第 1 个周期（`accepted→paused` 首次恢复）；`/submit-acceptance` 写当前周期 `ended_at`。
- 建单：`equipment_event` + `work_order_source_event` + 工单同事务；`OrderNoAllocator` 与建单在同一事务内锁 `work_order_no_seq` 行自增；`active_dedup_key` 唯一键捕获重复后查回开放工单并入；故障类型解析顺序和默认值严格按 `design.md` §4.1。
- 停机：`DowntimeService` 与 `repair` 下的 Progress/Acceptance/Cancel 服务在持有设备行锁时按 `domain-model.md` §2.5 重算 `equipment.status`（`down`/`maintenance`/`running`）；原设计的独立 `EquipmentStatusSynchronizer` 类第一阶段未抽出。
- 审计：`AuditRecorder` 只追加；`before`/`after` 记录结构化字段，统一脱敏（不含密码哈希、token、密钥、附件内容），`trace_id` 从 MDC 贯穿；登录失败、非法迁移尝试、审批/裁决均留痕。审计 action 命名在阶段一冻结为 `domain.action` 形式（如 `work_order.created`、`work_order.safety_confirmed`、`spare_part.issued`）。

### 4.5 技术落地约定

- 依赖：Java 21、Spring Boot 4.2.1、`spring-boot-starter-webmvc`、`spring-boot-starter-oauth2-resource-server`、`spring-boot-starter-actuator`（仅内网 health）、`mybatis-plus-spring-boot4-starter:3.5.19`（依赖已固定；第一阶段主代码改用 Spring `JdbcTemplate`）、`flyway-core`/`flyway-mysql`、`springdoc-openapi-starter-webmvc-ui:3.3.0`（当前未引入，第一阶段使用静态 OpenAPI YAML 与 contract-check）；测试用 `org.testcontainers:testcontainers-mysql:2.0.5` + `spring-boot-starter-test`。仅为测试依赖，不引入 JPA/Redis/MQ。
- 测试容器：集成测试通过 Testcontainers 启动 MySQL 8.4（已在外部 Linux VM + Docker 全量实测通过）。单元测试用固定 `Clock` 注入。
- 配置：`.env` 提供 `JWT_SECRET`、可选 `JWT_SECRET_PREVIOUS`、`DEMO_PASSWORD`、`ALARM_API_KEY`、`ALARM_API_KEY_PREVIOUS`、`ATTACHMENT_STORAGE_PATH`（第一阶段未用）、`AGENT_INTERNAL_TOKEN`（未用，环境模板保留）等；`scripts/seed` 读取环境变量，以正常 `receive` 流水建立期初库存。

## 5. 第一阶段交付物清单

### 5.1 DDL 与迁移

- 位置：`backend/src/main/resources/db/migration/V1__core_schema.sql`（Flyway 12.11.0；空库从零迁移；SQL 关键字小写）。
- 表（24）：`workshop`、`equipment_type`、`fault_type`、`user`、`equipment`、`qr_token`、`equipment_event`、`work_order`、`work_order_source_event`、`work_order_status_history`、`work_order_pause`、`repair_cycle`、`repair_record`、`acceptance_record`、`work_order_no_seq`、`safety_permit`、`safety_permit_check`、`spare_part`、`spare_part_reservation`、`stock_movement`、`downtime`、`downtime_work_order`、`idempotency_record`、`audit_log`。
- 生成列：`work_order.active_dedup_key`（开放状态集合）、`qr_token.active_equipment_id`、`downtime.active_equipment_id`、`downtime_work_order.active_primary_downtime_id`、`spare_part.available_quantity`；对应唯一索引。
- 唯一约束：`(source_type, source_event_id)`（`equipment_event`/`work_order_source_event`）、`work_order_source_event.equipment_event_id`、`safety_permit(work_order_id, version)`、`repair_cycle(work_order_id, cycle_no)`、`repair_record(repair_cycle_id)`、`acceptance_record(repair_cycle_id)`、`idempotency_record(actor_id, endpoint, idempotency_key)`、`user.username`、`work_order.order_no`、`spare_part.part_code`、`workshop.code`、`fault_type.code`、`work_order_no_seq.biz_date`。
- 检查约束：备件与预占非负数量、`returned_quantity <= issued_quantity`、`issued_quantity + released_quantity <= quantity`、`quantity > 0`；受控枚举（角色、工单状态、优先级、许可结果、预占状态、流水类型、停机状态等）；`acceptance_record.result='rejected'` 必须有 `rework_reason`。
- 外键：`user.workshop`/`equipment.workshop` → `workshop.code`；`equipment.equipment_type`/`fault_type.equipment_type`/`work_order.equipment_type` → `equipment_type.code`；`work_order.fault_type_code` → `fault_type.code`；业务子表到父表均建 FK，删除策略统一 `restrict`（业务数据不物理删除）。
- 索引：工单查询（`status`、`equipment_id`、`assigned_to`、`created_at`）、来源事件（`work_order_id`、`dedup_review_status`）、库存流水（`work_order_id, type, created_at`、`reservation_id`）、审计（`object_type, object_id, created_at`、`actor_id, created_at`）、幂等清理（`expires_at`）等。
- 阶段一不创建：`attachment`、`work_order_transfer`、`work_order_correction`、`notification`、`agent_run`、`agent_review`、`agent_review_history`。`equipment_type` 在 `domain-model.md` §2 未单列而 §3 约束汇总出现，本骨架按引用表落地，需在门一确认。
- 种子与夹具：`scripts/seed` 幂等可重复执行；参考词表、3 个车间、演示账号（`DEMO_PASSWORD` 经 BCrypt）、故障类型 6 个、设备 10~20 台（含 `CP-01-001` A 类、`CP-01-002` C 类）、备件（`SP-OIL-001` 经 `receive=3` 创建、`SP-FILTER-001` 无流水）。

### 5.2 OpenAPI 3.1 契约

- 唯一机器契约文件（阶段一 `openapi/equipops-v1.yaml`，后续阶段只做向后兼容追加）：覆盖 §1.1 的 36 个路径操作（登录 2、目录只读 5、建单/告警/裁决 5、工单读与命令 15、备件 8、审计 1）。
- 组件：
  - `securitySchemes`：`bearerAuth`（JWT）与 `alarmKey`（`X-Alarm-Key`）；
  - 公共参数：`Idempotency-Key`（`^[A-Za-z0-9_-]{8,64}$`，除登录/告警外的写接口必填）、分页 `page/size`（默认 1/20、上限 100）、`GET /api/users` 仅允许 `?role=technician`、`GET /api/source-events` 缺省 `pending`；
  - 统一错误体 `{code, message, details, trace_id}` 与第一阶段错误码清单（`API.md §1.1` 中与阶段一接口相关的子集）；
  - 枚举（工单状态、优先级、许可结果/检查项、预占状态、流水类型、验收结果、角色等）、`decimal` 一律十进制字符串、时间入参带偏移 ISO-8601 / 响应 UTC；
  - 各写请求 schema：`expected_version`、`expected_permit_version`、安全确认 `checks` 严格集合、审批 `decisions` 校验边界、`@` 路径资源 id；
  - 工单列表/详情按角色投影的 DTO schema（第一阶段仅基础字段、来源事件、许可、维修记录、验收、预占摘要；不含附件/AI/通知/转单）；
  - 状态码约定：200/201、400/401/403/404/409/429。
- 契约校验：CI 校验实现的路由、方法、请求/响应 schema、枚举、默认值与 `openapi/equipops-v1.yaml` 一致（第一道用 OpenAPI 3.1 schema 校验与实现路由扫描对比）；后续前端类型由该契约生成/校验。

### 5.3 哈希与规范化 golden vectors

- 交付物：`docs/contracts/canonicalization.md`（规范化规范）与 `tests/fixtures/hash/vectors.jsonl`（≥20 组，建议 24 组；64 位小写十六进制 sha256，UTF-8 无 BOM）。
- 文件格式：每行 `{id, hash_kind, input, expected_sha256, notes}`；覆盖：`payload_hash`、`request_hash`（JSON 请求）、`text_hash`、`file_hash`、`excerpt_hash`、`prompt_hash`、`response_hash`。阶段一 Java 规范化实现与测试必须逐位匹配全部向量；Python/脚本侧在对应阶段接入同一文件（阶段一提供不依赖 Java 的参考校验脚本/说明，避免同一实现自证）。
- 向量组（不少于）：①对象键 Unicode 码点排序（大小写/CJK/emoji 键）；②嵌套对象与数组保序；③`null` 保留、未提供字段不补；④去掉多余空白；⑤字符串 RFC 8259 最小转义（引号、反斜杠、控制字符、斜杠不转义、中文/emoji UTF-8）；⑥整数无前导零；⑦小数去尾随零、`1.0`→`1`；⑧`-0`/`-0.0`→`0`；⑨拒绝指数记数法；⑩拒绝超出列精度/范围；⑪UTF-8 无 BOM（BOM 输入拒绝或剔除需在规范冻结）；⑫规范化 query：key 升序、同名 key 保序、value RFC 3986 百分号编码（空格 `%20`）；⑬`request_hash` 使用实际路径含资源 id、不含 query；⑭`request_hash` 带规范化 query；⑮`payload_hash` 告警 payload（含 `alarm_code`、数值）；⑯`payload_hash` 人工报修 payload；⑰`payload_hash` 含中文 description；⑱`request_hash` 中文/特殊字符 body；⑲`text_hash` 规范化文本；⑳`excerpt_hash` 规范化摘录；㉑`file_hash` 原始字节；㉒`prompt_hash` 消息 JSON；㉓`response_hash` 模型原始响应；㉔非法输入/边界（重复 JSON 键行为在规范中冻结并测试、空对象、空数组）。

### 5.4 测试夹具清单

| 夹具 | 内容 | 对应用例 |
|---|---|---|
| 时钟与种子 | 固定 `Clock`（2026-12-17 09:00 +08:00 起，可快进）；3 车间、四角色账号、6 故障类型、10~20 台设备（`CP-01-001` A 类 / `CP-01-002` C 类）、`SP-OIL-001`（`receive=3`，note 期初库存）、`SP-FILTER-001`（无流水） | E2E-01~05、A-01、§6.11、§11 迁移种子 |
| 告警/报修来源事件 | 别名映射样例（E057/高温 → overheat）、未知/歧义映射、300 秒边界、内容冲突、同 `source_event_id` 同/异 hash、事件时间窗口 `[now-24h, now+5min]` | §6.3、C-04~C-09、C-17、C-18 |
| 金标工单 | `golden_work_orders` 10 条 JSONL（期望状态/许可/库存/审计；通知/SLA 字段留空占位，第二阶段补齐） | 10 个金标工单 100% |
| E2E 固定场景 | E2E-01 正常闭环（`SP-OIL-001` 1 个，最终 on_hand=2/reserved=0/issued=1）、E2E-02 缺备件暂停+首次周期、E2E-03 返工（cycle_no=2,is_rework=true）、E2E-04 重复告警并入、E2E-05 LOTO 阻断；A-01 审批通过/拒绝 | E2E-01~05 + A-01 |
| 并发夹具 | C-01、C-01b、C-02~C-19（含 C-04b/C-04c；C-20 属 AI 复核后置） | 并发唯一预期 |
| 安全许可夹具 | A 类 5 阻断+2 审批、C 类仅 `loto`；`version=0` 初始、`expected_version` 过期、审批项重置 | §6.2、C-10、C-13 |
| 库存与不变量夹具 | 预占/部分发料/全发/退库/释放/released→returned/取消闭包 A~D；随机操作属性序列；I-01~I-06 断言模板 | §6.4、C-02/C-03/C-05/C-11/C-14~C-16/C-19 |
| 停机夹具 | 活跃停机唯一、`primary` 取消提升最早活跃 `linked`、回拨、多个工单结束时机、设备状态转换 | §6.7、C-17/C-18 |
| 幂等夹具 | 每个写接口同 key 同 body/同 key 异 body；租约过期接管与旧请求回滚（可慢注入 mock）；失败清理 owner_token 校验；24 小时过期 | §6.8、C-11、C-12 |
| 登录与权限夹具 | 测试专用 JWT 密钥与旧密钥；过期/篡改/错误 `iss`/错误 `aud` token；锁定第 1~6 次边界；限流 10 次/分；角色×接口矩阵、数据范围与投影断言 | §6.9、permissions §6 |
| 哈希向量 | §5.3 `vectors.jsonl` | 跨语言 golden vectors 门槛 |

### 5.5 第一阶段验收点

1. `V1__core_schema.sql` 在空库 Flyway 从零迁移成功；`scripts/seed` 重复执行幂等；24 张表、生成列、唯一/检查/外键约束按 §5.1 落地；直接 SQL 违反检查约束/唯一索引被数据库拒绝。
2. OpenAPI 3.1 契约文件通过 schema 校验，且实现路由/方法/请求响应 schema/枚举/默认值/错误码与契约一致（契约一致性测试通过）。
3. 哈希向量 ≥20 组全部匹配（Java 实现逐位一致；参考校验脚本一致）。
4. 规则测试与并发测试：C-01、C-01b、C-02~C-19 全部通过；每次库存操作后 I-01~I-06 不变量成立；随机操作属性测试通过；§6.1~§6.9、§6.11 中第一阶段范围内用例通过。
5. E2E-01~E2E-05 与 A-01 通过，固定数据的最终状态、库存、停机/设备状态、状态历史、审计断言通过；通知与 SLA 断言按 §1.2 后置，不在第一阶段判失败。
6. 权限与安全：角色×第一阶段接口 401/403/404 矩阵通过；工单详情与子资源按角色投影，越权字段不下发；JWT 单数 `role`/iss/aud/轮换测试通过；登录第 5/6 次边界与限流通过；安全响应头/同源 CORS/Actuator 不对外通过。
7. 幂等：第一阶段每个写接口同 key 同 body 回放（`Idempotent-Replay: true`）、同 key 异 body 409、缺头 400、失败清理 owner_token、租约过期接管 fencing 通过；并发同 key 不重复生效。
8. 锁与事务：全部写路径按 §2.2 锁顺序执行（架构测试/代码评审检查 + 并发用例验证）；隔离级别 `READ COMMITTED`；1213/1205 重试最多 2 次后不变量仍成立。
9. 范围控制：附件/转单/AI/通知/SLA 计算/报表/更正/设备履历接口未在第一阶段实现且契约中不出现；`notification`/`attachment`/`work_order_transfer`/`agent_*` 表未创建；`work_order` 的 SLA 列存在但为空/`pending`。
10. 代码规范：SQL 关键字小写；`spring-boot-starter-webmvc`/`mybatis-plus-spring-boot4-starter:3.5.19`/`testcontainers-mysql:2.0.5` 等依赖按验证报告固定；Docker 镜像 digest、Python/Docker 运行时实测明确标记为后续放行门未验证项。

## 6. 需在门一/门二冻结的契约细节

1. `equipment_type` 是否建独立引用表（`domain-model.md` §3 提到 `equipment_type.code`，§2 未单列）——本骨架按引用表落地。
2. 规范化 JSON 对重复对象键的处理（建议拒绝并返回 400）、BOM 输入处理（建议拒绝）、query 空值编码规则——需写入 `canonicalization.md` 并配向量。
3. 审计 action 命名与 `before`/`after` 字段结构（本骨架提出 `domain.action` 约定，需在门一与测试夹具对齐）。
4. `work_order` 暂停/恢复时间戳字段在各分支的更新口径（`start_repair_at`、`pause_ended_at`、`first_submitted_at`）；本骨架按 `domain-model.md` 字段说明与 §6.1 断言实现。
5. 第一阶段投影 DTO 的字段集合（不含附件/AI/通知/转单块），并由 OpenAPI 3.1 固化；第二阶段只增字段不破坏已有客户端。
