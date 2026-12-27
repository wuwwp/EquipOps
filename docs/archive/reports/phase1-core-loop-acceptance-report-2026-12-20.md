# 第一阶段核心闭环总验收与门一/二/四复核报告（issue #25）

> 归档快照（2026-12-20）：本报告为第一阶段核心闭环验收与多轮独立复核的历史记录，不作为当前实现或测试基线。现行状态见 [docs/status.md](../../status.md)，现行测试说明见 [docs/testing.md](../../testing.md)，历史审计决策见 [phase1-audit-decisions-2026-12-21.md](phase1-audit-decisions-2026-12-21.md)。

- 验收日期：2026-12-20
- 复核依据：`docs/testing.md` §4/§5/§6.4/§6.8/§9、`docs/design.md` §9、`docs/permissions.md` §2/§5/§6、`docs/contracts/phase1-decisions.md` §5、`docs/api.md` §4.7、`docs/contracts/canonicalization.md` §8
- 约束遵守：实现与复核阶段未修改冻结文档、`openapi/equipops-v1.yaml`、错误码；验收提交时由验收人补充外部 VM 真实 MySQL 复测记录并更新 issue #25 状态与勾选。

## 1. 验收范围与排除项

### 1.1 本次复核范围

1. E2E-01~E2E-05 与 A-01 固定数据、最终状态/库存/停机/设备/状态历史/审计断言。
2. 并发 C-01、C-01b、C-02~C-19（C-20 属 AI 阶段，排除）。
3. 库存不变量 I-01~I-06 与固定随机种子随机操作属性测试。
4. 第一阶段 20 个幂等写接口（除登录、告警接入外全部 POST/PUT 业务写接口）的幂等回放、冲突、失败清理、owner_token 约束、租约接管 fencing、非法 UTF-8/类型错误在 claim 前 400。
5. 角色权限、数据范围、工单详情投影矩阵及子资源投影。
6. OpenAPI 3.1 契约一致性、空库 Flyway 迁移、seed 幂等、hash golden vectors Java/参考脚本复核。
7. 明确排除项状态检查。

### 1.2 排除项与状态确认

| 排除内容 | 核查结果 |
|---|---|
| `work_order` 的 SLA 列保留但不计算、默认 pending/空，不暴露 SLA 计算/报表接口 | 已核对 `V1__core_schema.sql`：`due_response_at`/`due_resolve_at` 可空且无计算写入；`response_sla_result`/`resolve_sla_result` 默认 `'pending'`；`sla_class` 仅用于分类/筛选。Java 代码无到期时间/SLA 结果计算逻辑，OpenAPI 无 SLA 报表/计算接口，投影 DTO 不含 `due_*`/`*_sla_result`/`overdue`；`CoreSchemaMigrationTest`、`tooling/contract-check` 均覆盖禁止字段校验。 |
| 附件、转单、更正、通知、Agent 表不建 | `CoreSchemaMigrationTest.coreSchemaDeclaresAll24CoreTablesAndNoDeferredTables` 通过：迁移声明 24 张核心表，`attachment`/`work_order_transfer`/`work_order_correction`/`notification`/`agent_run`/`agent_review`/`agent_review_history` 均不存在；`V1__core_schema.sql` 实际 `create table` 计数 24。OpenAPI 契约检查确认无 `/attachments`、`/transfers`、`/corrections`、`/notifications`、`/agent-*`、`/reports` 路径，也无对应 schema/错误码。仅保留未使用配置占位（`equipops.storage.attachment-path`、`equipops.agent.*`），未建表、未暴露接口。 |
| 附件、转单、更正、通知、Agent、SLA 计算/报表接口、Python 部分 | 未实现、未新增；本阶段验收不包含。 |
| 门三依赖与镜像 digest、门五运行手册、门六 2C4G 验证 | 不在本单范围，未实现；另开后续工单处理（本报告仅记录排除状态，不创建这些后续工单文件）。 |
| 通知断言 | 仓库无通知实现与通知表；E2E/A-01 中通知相关期望在本阶段记为“本阶段排除/未实现”，未伪造通过断言。 |
| SLA 暂停停表/解决 SLA 断言 | 第一阶段不计算 SLA；E2E-02/E2E-03 中 SLA 相关期望在验收中标记为排除，未伪造断言。 |

## 2. 本机环境与版本

| 项 | 值 |
|---|---|
| 操作系统 | Windows 11 Home China 10.0.26300, amd64 |
| Java | OpenJDK 21.0.13 LTS（Temurin，`D:\dev\jdk-21`） |
| Maven Wrapper | Apache Maven 3.9.16 |
| Spring Boot（测试启动日志） | 4.2.1 |
| Node.js | v26.15.0 |
| MySQL 测试目标 | Testcontainers `mysql:8.4`，Testcontainers 2.0.5（本机无 Docker，未实际启动） |
| Docker | 不可用（`docker: command not found`） |

## 3. 测试命令与实际结果

### 3.1 全量 Java 测试

命令：

```bash
cd backend && ./mvnw -B -ntp test
```

实际结果：`Tests run: 239, Failures: 0, Errors: 0, Skipped: 66`，`BUILD SUCCESS`。

#### 3.1.1 外部 VM 真实 MySQL 8.4 全量复测（验收人补记）

在具备 Docker 的外部 Linux VM 上同步同一未提交工作区，执行 `mvn -B -ntp -o test`（Testcontainers `mysql:8.4`）：

| 项 | 值 |
|---|---|
| 执行环境 | Linux VM，Docker 可用，OpenJDK 21，Maven 3.9.x 离线仓库 |
| 数据库 | Testcontainers `mysql:8.4`，真实启动容器并执行空库 Flyway 迁移 |
| 实际结果 | `Tests run: 239, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`（exit 0） |
| 说明 | 本机跳过的 66 个 Testcontainers MySQL 测试（13 个测试类）全部在 VM 执行通过，含 `CoreDatabaseIntegrationTest` 6、`AlarmIntakeMySqlIntegrationTest` 7（含新增 C-04c）、`WorkOrderQueryMySqlIntegrationTest` 2 及各并发/锁顺序/租约 fencing 测试。§4~§9 中“本机跳过”为 Claude Code 本机执行记录，均已由本次 VM 全量复测覆盖通过。 |

### 3.2 跳过的 66 个测试（本机无 Docker，Testcontainers 自动跳过；已由 3.1.1 VM 复测全部通过）

| 测试类 | 跳过数 | 覆盖内容 |
|---|---:|---|
| `CoreDatabaseIntegrationTest` | 6 | 空库 Flyway 迁移、24 核心表、约束、seed 幂等与期初 `receive` 流水 |
| `CatalogMySqlIntegrationTest` | 3 | 设备/扫码读接口真实 MySQL 行为 |
| `AuthMySqlIntegrationTest` | 4 | 登录/JWT/锁定/审计真实 MySQL 行为 |
| `AlarmIntakeMySqlIntegrationTest` | 7 | 告警接入、来源事件幂等、C-04/C-04b/C-04c 并发、去重队列真实 MySQL 行为 |
| `ManualReportMySqlIntegrationTest` | 5 | 人工报修落库、订单号、C-06/C-17 并发、合并/去重真实 MySQL 行为 |
| `SparePartsMySqlIntegrationTest` | 12 | C-02/C-03/C-05/C-11/C-14/C-15/C-16、库存不变量、幂等清理/fencing 真实 MySQL 行为 |
| `SafetyPermitMySqlIntegrationTest` | 3 | 安全许可生命周期、C-10 并发、投影真实 MySQL 行为 |
| `WorkOrderAcceptanceMySqlIntegrationTest` | 3 | 验收/返工/关单、C-12 并发真实 MySQL 行为 |
| `WorkOrderCancelMySqlIntegrationTest` | 6 | 取消自动闭环、C-08/C-18/C-19 并发真实 MySQL 行为 |
| `WorkOrderProgressMySqlIntegrationTest` | 7 | 开工/暂停/继续/维修记录、C-13 并发真实 MySQL 行为 |
| `IdempotencyMySqlIntegrationTest` | 5 | 幂等记录、24 小时过期、租约接管/旧 owner 回滚/不误删接管记录真实 MySQL 行为 |
| `WorkOrderDispatchAcceptMySqlIntegrationTest` | 3 | 派单/接单、C-01/C-01b 并发真实 MySQL 行为 |
| `WorkOrderQueryMySqlIntegrationTest` | 2 | 工单列表/详情/审计查询真实 MySQL 行为 |
| **合计** | **66** | 本机未执行；均已由 3.1.1 外部 VM 真实 MySQL 8.4 复测通过 |

### 3.3 其他校验命令结果

| 命令 | 实际结果 |
|---|---|
| `cd backend && ./mvnw -B -ntp -Dtest=OpenApiContractConsistencyTest -Dcontract.strict=true test` | 通过（exit 0） |
| `node scripts/verify_hash_vectors.mjs` | `Verified 25 vectors (18 hashes, 7 rejected-input cases).` |
| `node tooling/context-check/check.mjs` | `docs/INDEX.md: 225 个标题锚点通过校验`；`AGENTS.md: 28 个标题锚点通过校验`；`OK: 6 个工单 Context Pack 通过校验` |
| `node tooling/contract-check/check.mjs --contract openapi/equipops-v1.yaml` | `Contract check passed: 36 operations, 20 idempotent writes, 4 role projections, 22 error codes.` |
| `cd tooling/contract-check && npm run lint` | `openapi/equipops-v1.yaml: validated`，`Woohoo! Your API description is valid.` |

## 4. E2E-01~05 与 A-01 对照表

说明：HTTP 集成测试使用 Spring Boot RANDOM_PORT 与内存适配器（与 MySQL 行为对齐的业务规则/HTTP 层）；下表“跳过（无 Docker）”仅指 Claude Code 本机执行状态，对应真实 MySQL 测试均已由 3.1.1 外部 VM 全量复测通过。通知断言一律标注为“本阶段排除/未实现”。

| 编号 | 测试类/方法 | 结果 | 断言覆盖与说明 |
|---|---|---|---|
| E2E-01 | `WorkOrderAcceptanceHttpIntegrationTest.e2e01SubmitAcceptancePassCloseHappyPath` | 通过 | 告警/人工报修建单→派单→接单→A 类安全确认+主管审批→`/start`→预占/发料→维修记录→提交验收→操作工通过→主管关单全链路；最终 `completed`，`SP-OIL-001` `on_hand=2/reserved=0/available=2/issued=1/returned=0`，预占 `issued`，停机结束设备 `running`，状态历史 7 条，审计/幂等记录完整；通知断言排除/未实现。 |
| E2E-01（MySQL） | `WorkOrderAcceptanceMySqlIntegrationTest.submitAcceptanceAcceptanceClosePersistsRowsAuditIdempotencyAndStock` | 跳过（无 Docker） | 真实 MySQL 下同链路落库、审计、幂等、库存断言；本机未执行。 |
| E2E-02 | `WorkOrderProgressHttpIntegrationTest.e2e02PauseReplenishReserveIssueContinuePath` | 通过 | 已补齐至最终 `completed`：预占缺货 409 不落库→暂停 `waiting_parts`→补货→预占/发料→`/continue-repair` 创建 `cycle_no=1`→维修记录→提交验收→验收通过→关单；最终 `SP-FILTER-001` `on_hand=1/reserved=0/available=1/issued=1/returned=0`，预占 `issued`，暂停期间不停停机、停机在验收通过时结束、设备 `running`，状态历史含 `paused→in_progress→pending_acceptance→pending_close→completed`，审计覆盖暂停/恢复/验收/关单；SLA 停表与通知断言排除/未实现。 |
| E2E-02（MySQL） | `WorkOrderProgressMySqlIntegrationTest.pauseReplenishReserveIssueContinuePersistsMysqlRowsInMysql` | 跳过（无 Docker） | 真实 MySQL 下暂停→补货→预占→发料→恢复至 `in_progress` 的落库与库存断言；本机未执行（MySQL 完整闭环另由 E2E-01/验收测试覆盖）。 |
| E2E-03 | `WorkOrderAcceptanceHttpIntegrationTest.acceptanceRejectedCreatesReturnedPermitHoldAndReworkCycle` | 通过 | 验收不通过→`returned` 且自动新许可版本 HOLD→维修工重新确认→主管审批→返工 `/start` 创建 `cycle_no=2,is_rework=true`→新周期维修记录→再次提交验收→通过→关单；状态历史、许可版本历史、返工计数、停机/设备、审计完整；SLA 仍按首次待验收的断言按排除处理。 |
| E2E-03（MySQL） | `WorkOrderAcceptanceMySqlIntegrationTest.rejectionCreatesNewHoldPermitAndReworkCycleInMysql` | 跳过（无 Docker） | 真实 MySQL 下同流程落库断言；本机未执行。 |
| E2E-04 | `AlarmIntakeHttpIntegrationTest.e2e04TwoAlarmSourceEventsWithinWindowShareSingleOpenWorkOrder` | 通过 | 同设备同故障 300 秒内两个不同来源事件：首个 201 建单，第二个 200 `merged=true,duplicate=false,dedup_review_status=none`；只有 1 张开放工单、2 条来源事件关联、1 条停机 primary、设备 `down`，审计含 `work_order.created` + `work_order.merged`。 |
| E2E-04（MySQL） | `AlarmIntakeMySqlIntegrationTest.aliasResolutionMergeRulesQueueAndDedupReviewPersistInMysql` | 跳过（无 Docker） | 真实 MySQL 下来源事件/合并/去重队列持久化；本机未执行。 |
| E2E-05 | `WorkOrderProgressHttpIntegrationTest.e2e05LotoBlockedHoldBlocksStartUntilReleasedPermit` | 通过 | LOTO 失败→HOLD 版本 1→`/start(expected=1)` 409 `SAFETY_PERMIT_NOT_RELEASED`（`start_rejected` 审计）→重新确认 expected=1 生成版本 2 `APPROVAL_REQUIRED`→主管两项批准版本 3 RELEASE→`/start(expected=3)` 成功进入 `in_progress`；状态历史、许可版本、审计断言完整。 |
| E2E-05（MySQL） | `SafetyPermitMySqlIntegrationTest.fullPermitLifecyclePersistsMysqlRowsProjectionsAuditAndIdempotency`（相关许可落库部分） | 跳过（无 Docker） | 真实 MySQL 安全许可生命周期/版本/投影/审计；本机未执行。 |
| A-01 | `WorkOrderProgressHttpIntegrationTest.a01ApprovalRequiredAndRejectResetFlowAllowsStartOnlyAfterApproval` | 通过 | 分支一：阻断项全过+审批未批→版本 1 `APPROVAL_REQUIRED`→主管批准两项→版本 2 RELEASE→`/start` 成功。分支二：主管拒绝一项→`APPROVAL_REQUIRED`+拒绝原因→`/start` 409 `SAFETY_PERMIT_NOT_RELEASED`→维修工重新确认（审批项重置 pending）→主管重新批准→RELEASE→开工成功；审批/拒绝/版本/审计完整；通知断言排除/未实现。 |
| A-01（MySQL） | `SafetyPermitMySqlIntegrationTest` 相关许可生命周期测试 | 跳过（无 Docker） | 真实 MySQL 许可落库/审批/版本断言；本机未执行。 |

## 5. 并发测试 C-01、C-01b、C-02~C-19 对照表

| 编号 | 测试类/方法 | 结果 | 说明 |
|---|---|---|---|
| C-01 | `WorkOrderDispatchAcceptMySqlIntegrationTest.concurrentAcceptC01AndOtherTechnicianC01bInMysql` | 跳过（无 Docker） | 真实 MySQL 10 并发接单：1 个 200、9 个 409 `INVALID_TRANSITION`；最终 `accepted`、`assigned_to` 唯一。 |
| C-01b | 同上 | 跳过（无 Docker） | 非被派维修工调用 `/accept` 返回 404，工单仍 `assigned` 且 `assigned_to` 不变。 |
| C-02 | `SparePartsHttpIntegrationTest.concurrentReservationsRespectAvailableStockC02`；`SparePartsMySqlIntegrationTest.reservationsMysqlRowsProjectionsIdempotencyTransitionAuditAndC02` | HTTP 通过 / MySQL 跳过 | 10 并发预占仅剩 1 件：1 个 201、9 个 409；`reserved=1,available=0,on_hand=1`。 |
| C-03 | `SparePartsHttpIntegrationTest.concurrentIssueAndReturnRespectAtomicGuardsC03C05C16`；`SparePartsMySqlIntegrationTest.concurrentIssueReturnC03C05C16InMysql` | HTTP 通过 / MySQL 跳过 | 两个并发发料同预占：1 个 200、1 个 409 `RESERVATION_EXCEEDED`；`reserved` 不为负，`issue` 流水仅 1 条。 |
| C-04 | `AlarmIntakeMySqlIntegrationTest.concurrentDifferentAlarmEventsCreateSingleOpenWorkOrderInMysql` | 跳过（无 Docker） | 10 并发告警（不同来源事件 ID，300 秒内）：1 个 201、9 个 200 返回原单；1 张开放工单，`work_order_source_event` 10 行。 |
| C-04b | `AlarmIntakeMySqlIntegrationTest.concurrentDuplicateSourceEventIsNaturalIdempotentInMysql` | 跳过（无 Docker） | 同 `(source_type, source_event_id)` 同 hash 并发 10 次：1 张工单、1 行来源事件；其余 200 `duplicate=true`。 |
| C-04c | `AlarmIntakeMySqlIntegrationTest.concurrentSameSourceEventDifferentPayloadHashConflictsInMysql`（本单新增） | 跳过（无 Docker） | 同来源事件 ID 不同 payload_hash 并发 2 次：1 个 201、1 个 409 `SOURCE_EVENT_CONFLICT`；仅 1 张工单/1 条来源事件/1 条审计。 |
| C-05 | `SparePartsHttpIntegrationTest.concurrentIssueAndReturnRespectAtomicGuardsC03C05C16`；`SparePartsMySqlIntegrationTest.concurrentIssueReturnC03C05C16InMysql` | HTTP 通过 / MySQL 跳过 | 10 并发发料不允许负库存：1 个 200、9 个 409，库存不为负。 |
| C-06 | `ManualReportMySqlIntegrationTest.concurrentIntakeCreatesSingleOpenWorkOrderAndSingleDowntimeInMysql` | 跳过（无 Docker） | 10 并发不同幂等 key 同设备同故障建单：1 个 201、9 个 200 并入原单；无重复建单，单一停机。 |
| C-07 | `ManualReportHttpIntegrationTest.completedAndCancelledOrdersDoNotBlockNewReportCreationC07C08`（本单新增） | 通过 | 原工单 `completed` 后同设备同故障新建返回 201，新工单 `pending_dispatch`；`active_dedup_key` 不阻塞。 |
| C-08 | `WorkOrderCancelHttpIntegrationTest.cancelPausedClosesPauseIntervalPreservesSnapshotAndReleasesDedupKeyC08`；`WorkOrderCancelMySqlIntegrationTest.cancelPausedOrderPersistsPauseSnapshotDowntimeAuditIdempotencyAndC08`；新增 `ManualReportHttpIntegrationTest.completedAndCancelledOrdersDoNotBlockNewReportCreationC07C08` | HTTP 通过 / MySQL 跳过 | 取消后同设备同故障再次创建 201；暂停取消闭合暂停区间、保留快照并释放 dedup key。 |
| C-09 | `IntakeServiceTest.mergeDedupWindowIncludesExactly300SecondsAndFlagsLaterEvents`；`ManualReportHttpIntegrationTest.mergedReportWithinWindowContentConflictAndOver300sAreMarkedCorrectly`；`AlarmIntakeHttpIntegrationTest.sourceEventQueueAndDedupReviewSemanticsIncludingResolvedSeparate`；MySQL 对应测试 | 单元/HTTP 通过；MySQL 跳过 | 300 秒边界内正常合并，超过/早于建单时间且原单开放均 200 并入并标记 `pending/over_300s`；MySQL 侧落库覆盖在跳过列表。 |
| C-10 | `SafetyPermitMySqlIntegrationTest.concurrentSameVersionOnlyOneSucceedsC10InMysql` | 跳过（无 Docker） | 同 `expected_version` 并发 2 次：1 个成功生成 version+1，另 1 个 409 `PERMIT_VERSION_CONFLICT`，不丢审批。 |
| C-11 | `SparePartsHttpIntegrationTest.concurrentReceiveSameKeyC11AndDifferentKeysC14`；`SparePartsMySqlIntegrationTest.receiveWritesMysqlMovementAuditIdempotencyAndConcurrentC11C14` | HTTP 通过 / MySQL 跳过 | 同 key 并发 10 次 `receive`：最多 1 次成功生效，其余 409 `IDEMPOTENCY_IN_PROGRESS` 或回放；`on_hand` 只加 1 次。 |
| C-12 | `WorkOrderAcceptanceHttpIntegrationTest.concurrentCloseOnlyOneSucceedsC12`；`WorkOrderAcceptanceMySqlIntegrationTest.closeReservationRulesAndC12ConcurrencyInMysql` | HTTP 通过 / MySQL 跳过 | 10 并发 `/close`：1 个 200，其余 409 或幂等回放；状态只迁移一次。 |
| C-13 | `WorkOrderProgressMySqlIntegrationTest.permitChangeAndStartConcurrencyFollowsC13InMysql` | 跳过（无 Docker） | 许可变更/审批与 `/start` 并发按 `work_order` 锁串行，分支断言 409 `PERMIT_VERSION_CONFLICT` / 409 `INVALID_TRANSITION`，无“`in_progress` 且最新许可非 RELEASE”状态。 |
| C-14 | `SparePartsHttpIntegrationTest.concurrentReceiveSameKeyC11AndDifferentKeysC14`；`SparePartsMySqlIntegrationTest.receiveWritesMysqlMovementAuditIdempotencyAndConcurrentC11C14` | HTTP 通过 / MySQL 跳过 | 10 个不同 key 并发 `receive` +1：10 个 200，`on_hand += 10`，10 条流水，无丢更新。 |
| C-15 | `SparePartsHttpIntegrationTest.concurrentIssueAndReleaseAreMutuallyExclusiveC15`；`SparePartsMySqlIntegrationTest.concurrentIssueAndReleaseC15InMysql` | HTTP 通过 / MySQL 跳过 | 同预占并发 `issue 1` 与 `release`：1 个成功、另 1 个 409；剩余为 0，`reserved` 不为负，不同时发料又释放同一剩余。 |
| C-16 | `SparePartsHttpIntegrationTest.concurrentIssueAndReturnRespectAtomicGuardsC03C05C16`；`SparePartsMySqlIntegrationTest.concurrentIssueReturnC03C05C16InMysql` | HTTP 通过 / MySQL 跳过 | 同预占 `issued_quantity=1` 并发 2 次 `return 1`：1 个 200（`returned`），另 1 个 409 `RETURN_EXCEEDED`；`returned_quantity<=issued_quantity`，`on_hand` 只加回 1。 |
| C-17 | `ManualReportMySqlIntegrationTest.concurrentDifferentFaultsShareOneActiveDowntimeWithEarliestStartInMysql` | 跳过（无 Docker） | 同设备两不同故障并发报修：仅 1 条活跃停机，先拿锁者为 `primary`、另一为 `linked`，`started_at` 取最早 `occurred_at`。 |
| C-18 | `WorkOrderCancelHttpIntegrationTest.concurrentCancelPrimaryAndCreateLinkedOrderC18`；`WorkOrderCancelMySqlIntegrationTest.concurrentCancelPrimaryAndCreateLinkedOrderC18` | HTTP 通过 / MySQL 跳过 | 取消 primary 与新建 linked 并发按设备行锁串行；最终无两条 primary，无活跃工单时停机按取消时间结束、设备 `running`。 |
| C-19 | `WorkOrderCancelHttpIntegrationTest.concurrentCancelAndIssueOrdersSeriallyC19`；`WorkOrderCancelMySqlIntegrationTest.concurrentCancelAndIssueOrdersSeriallyC19` | HTTP 通过 / MySQL 跳过 | 取消（带部分发料预占）与 issue 并发按锁顺序串行；最终工单 `cancelled`、无活跃/部分发料预占、无未退发料、库存不变量成立。 |
| C-20 | — | 本单排除 | 属 AI 复核阶段（后置），第一阶段不实现、不验收。 |

## 6. 库存不变量 I-01~I-06 与随机操作属性测试

### 6.1 不变量覆盖

`SparePartsHttpIntegrationTest.assertInventoryInvariants()`（及 MySQL 测试中的同名断言）在每个库存测试结束处断言：

| 编号 | 断言内容 | 覆盖情况 |
|---|---|---|
| I-01 | `on_hand = Σreceive`，`reserved=0`，`available=on_hand`；`SP-OIL-001` 期初由 1 条 `receive=3,note="期初库存"` 建立 | HTTP：`sparePartReadsAndWorkOrderReservationProjections...` 等通过；MySQL `CoreDatabaseIntegrationTest`/`SparePartsMySqlIntegrationTest.openingSeedAndReadEndpointsUseMysqlRowsWithRoleProjections` 本机跳过。 |
| I-02 | 预占后 `reserved = Σ(剩余预占)`，`available = on_hand - reserved`，`on_hand` 不变 | HTTP 通过；MySQL 断言同源但本机跳过。 |
| I-03 | 发料后 `on_hand = Σreceive - Σissue + Σreturn`，`issued_quantity = Σissue`，`reserved >= 0` | HTTP 通过；MySQL 断言同源但本机跳过。 |
| I-04 | 退库后 `returned_quantity = Σreturn`，`on_hand` 增加对应数量 | HTTP 通过；MySQL 断言同源但本机跳过。 |
| I-05 | 释放后 `reserved` 不含该预占，`released_quantity` 等于释放数量，状态 `released` | HTTP 通过；MySQL 断言同源但本机跳过。 |
| I-06 | 任意混合操作后 `available = on_hand - reserved`，`reserved = Σ(quantity - issued_quantity - released_quantity)`（status in active/partially_issued），全部数量 >=0，`returned_quantity <= issued_quantity`（备件级与预占级） | HTTP/MySQL 断言同源；HTTP 全部通过，MySQL 本机跳过。 |

另：`CoreDatabaseIntegrationTest`（跳过）包含直接 SQL 插入违反 check 约束被拒绝的测试；`CoreSchemaMigrationTest`（通过）断言 DDL 中存在 `chk_spare_part_returned_le_issued`、`chk_reservation_returned_le_issued` 等约束。

### 6.2 固定随机种子随机操作属性测试（本单新增）

- 测试：`SparePartsHttpIntegrationTest.fixedSeedRandomOperationsPreserveInventoryInvariants`
- 结果：**通过**
- 设计：固定随机种子 `20261217L` 洗牌生成 202 步操作序列（30 `receive`、50 `reserve`、40 `issue`、35 `return`、25 `release`、12 `cancel`、10 `close` 的组合；含 16 张 `accepted` 工单、2 张 `pending_close` 工单，其中 1 张预置预占），每一步 HTTP 操作后断言：
  - 库存不为负、`available = on_hand - reserved`；
  - 备件级 `on_hand/issued/returned` 与流水汇总一致（I-01~I-06）；
  - 每个预占 `issued_quantity == Σissue 流水`、`returned_quantity == Σreturn 流水`；
  - 五种预占状态（`active/partially_issued/issued/released/returned`）与数量字段一致，终态剩余为 0、`returned <= issued`；
  - `issue/return` 流水必须引用存在且备件匹配的预占，`receive` 流水不引用预占；
  - 七类操作在固定序列中均至少成功执行一次（含取消自动闭环与关单规则）。

## 7. 第一阶段写接口幂等覆盖清单（20 个需 `Idempotency-Key` 的写接口）

通用机制测试（所有接口共用 `IdempotentCommandExecutor`）：

- `IdempotentCommandExecutorTest`（16 个通过）：缺 key/非法 key 400、同 key 同 body 回放 `Idempotent-Replay`、同 key 不同 body 409 冲突、作用域隔离、租约内并发 409 `IDEMPOTENCY_IN_PROGRESS`、租约到期接管后旧 owner 409 `IDEMPOTENCY_OWNER_LOST` 且业务回滚、失败清理仅删除 `processing + owner_token` 记录、失败清理不误删接管者记录并返回 OWNER_LOST、死锁/锁等待重试、只缓存 2xx、24 小时过期视为新请求。
- `IdempotencyRequestTest`（2 个通过）：请求哈希与黄金向量/规范化。
- `IdempotencyMySqlIntegrationTest`（5 个，**本机跳过**）：真实 MySQL 下回放/冲突/24 小时过期、失败回滚清理、租约接管旧 owner 回滚、失败清理不删除接管者记录、死锁重试耗尽清理。
- `SparePartsMySqlIntegrationTest.fencingOwnerLostRollsBackReceiveAndReserveInMysql`（**本机跳过**）：receive/reserve 真实 MySQL 的接管 fencing 与业务回滚。
- 所有 HTTP 写接口测试均断言非法请求后无残留幂等记录或业务副作用；本单还统一补强了预校验与 claim 顺序（见第 10 节）。

| # | 写接口 | 同 key 回放 | 同 key 不同 body 409 | 缺 key 400 | 失败清理/重试 | 非法 UTF-8/类型 claim 前 400 | 主要测试 |
|---:|---|---|---|---|---|---|---|
| 1 | `POST /api/work-orders` | 是 | 是 | 是 | 是（越界 400 清理后同 key 重试成功） | 是（本单补 invalid UTF-8 + 真类型错误 400，已存在完成 key 不被回放/冲突） | `ManualReportHttpIntegrationTest.rolesScopeValidationAndIdempotencyBehavior` |
| 2 | `POST /api/work-orders/{id}/dispatch` | 是 | 是 | 是 | 是（无效/冲突 409 不缓存） | 是（本单补 invalid UTF-8 + 类型错误） | `WorkOrderDispatchAcceptHttpIntegrationTest.dispatchTransitions...` |
| 3 | `POST /api/work-orders/{id}/accept` | 是 | 是（不同工单路径） | 是 | 是（再次接单 409 不缓存） | 是（本单补 invalid UTF-8） | `WorkOrderDispatchAcceptHttpIntegrationTest.acceptRequires...` |
| 4 | `POST /api/work-orders/{id}/safety-confirmations` | 是 | 是 | 是 | 是（版本冲突清理后同 key 重试成功） | 是（本单补 invalid UTF-8 + `{}` 结构错误） | `SafetyPermitHttpIntegrationTest.fullPermitLifecycle...`、`requestValidationStateRulesPermissionsAndFailureRetry` |
| 5 | `POST /api/work-orders/{id}/safety-permits/review` | 是 | 是 | 是 | 是（版本/状态冲突 409 清理） | 是（本单补 invalid UTF-8 + 结构错误） | 同上 |
| 6 | `POST /api/work-orders/{id}/start` | 是 | 是 | 是 | 是（版本冲突 409 不缓存，非法状态迁移清理） | 是（类型校验已有，本单补 invalid UTF-8） | `WorkOrderProgressHttpIntegrationTest.startAccepted...` |
| 7 | `POST /api/work-orders/{id}/pause` | 是 | 是 | 是 | 是（不满足许可/状态不缓存） | 是（已有 invalid UTF-8/类型测试） | `WorkOrderProgressHttpIntegrationTest.pauseValidates...` |
| 8 | `POST /api/work-orders/{id}/continue-repair` | 是 | 是 | 是 | 是（条件不满足 409 不缓存） | 是（本单补 invalid UTF-8） | `WorkOrderProgressHttpIntegrationTest.continueRepairFromAcceptedPaused...` |
| 9 | `PUT /api/work-orders/{id}/repair-record` | 是 | 是 | 是 | 是（400 清理后同 key 重试成功） | 是（已有 invalid UTF-8/类型测试） | `WorkOrderProgressHttpIntegrationTest.repairRecordUpsert...` |
| 10 | `POST /api/work-orders/{id}/submit-acceptance` | 是 | 是（本单补不同工单路径 409） | 是 | 是（缺记录/状态 409 不缓存） | 是（已有/本单补完成 key 下 invalid UTF-8 400） | `WorkOrderAcceptanceHttpIntegrationTest.e2e01...`、`submitAcceptanceRequiresCompleteRecordAndOwnership` |
| 11 | `POST /api/work-orders/{id}/acceptance` | 是 | 是 | 是 | 是（状态冲突 409 清理，无副作用） | 是（已有 invalid UTF-8/类型测试，含完成 key 类型错误 400） | `WorkOrderAcceptanceHttpIntegrationTest.e2e01...`、`acceptanceValidationScopeAttachmentsAndIdempotencyPrecedence` |
| 12 | `POST /api/work-orders/{id}/close` | 是 | 是（本单补不同工单路径 409） | 是 | 是（活跃预占 409 不缓存） | 是（本单补 invalid UTF-8 claim 前 400，无记录无副作用） | `WorkOrderAcceptanceHttpIntegrationTest.e2e01...`、`closeRejectsActiveOrPartiallyIssuedReservationsAndKeepsIssued` |
| 13 | `POST /api/work-orders/{id}/cancel` | 是 | 是 | 是 | 是（非法请求/再次取消 409 不缓存） | 是（已有 invalid UTF-8/类型测试，含完成 key 不回放） | `WorkOrderCancelHttpIntegrationTest.cancelRoleValidationIdempotencyAndNoSideEffects` |
| 14 | `POST /api/equipment/{id}/simulated-alarms` | 是 | 是 | 是 | 是（越界 400 清理后同 key 重试成功） | 是（本单补 invalid UTF-8 + 类型错误） | `AlarmIntakeHttpIntegrationTest.simulatedAlarmRequiresSupervisor...` |
| 15 | `POST /api/source-events/{event_row_id}/dedup-review` | 是 | 是 | 是 | 是（非 pending 409 清理） | 是（本单补 invalid UTF-8 + 类型错误） | `AlarmIntakeHttpIntegrationTest.sourceEventQueueAndDedupReviewSemantics...` |
| 16 | `POST /api/spare-parts/{id}/receive` | 是 | 是 | 是 | 是（400/409 清理，24 小时过期，owner lost MySQL 跳过） | 是（已有 invalid UTF-8/类型测试） | `SparePartsHttpIntegrationTest.receiveValidatesStrictly...`、`invalidUtf8...`、`expired...`；MySQL 跳过 |
| 17 | `POST /api/work-orders/{id}/reservations` | 是 | 是 | 是 | 是（409/回滚清理，24 小时过期，owner lost MySQL 跳过） | 是（已有 invalid UTF-8/类型测试） | `SparePartsHttpIntegrationTest.reservationValidates...`、`invalidUtf8...`、`inconsistentInventory...`、`expired...`；MySQL 跳过 |
| 18 | `POST /api/reservations/{id}/issue` | 是 | 是 | 是 | 是（409 `RESERVATION_EXCEEDED` 清理后同 key 成功重试） | 是（已有 invalid UTF-8/类型测试） | `SparePartsHttpIntegrationTest.issueValidates...` |
| 19 | `POST /api/reservations/{id}/return` | 是 | 是 | 是 | 是（超额 409 不缓存） | 是（本单补 invalid UTF-8，含完成 key 400） | `SparePartsHttpIntegrationTest.returnValidates...` |
| 20 | `POST /api/reservations/{id}/release` | 是 | 是（不同预占路径） | 是 | 是（重复释放 409 不缓存，本单补断言） | 无请求体（严格解码路径不适用；缺 key 已覆盖） | `SparePartsHttpIntegrationTest.releaseReleasesOnlyRemaining...` |

### 7.1 幂等/租约 fencing 补充说明

- 租约接管后旧请求 409 `IDEMPOTENCY_OWNER_LOST` 且不误删新记录：`IdempotentCommandExecutorTest.takeoverAfterLeaseExpiryFailsLateOldOwnerAndRollsBackItsEffect` / `failureCleanupDoesNotDeleteTakeoverProcessingRecordAndReturnsOwnerLost`（通过）；`IdempotencyMySqlIntegrationTest.leaseTakeoverFencesLateOldOwnerAndRollsBackItsMysqlEffect` / `failureCleanupDoesNotDeleteTakeoverProcessingRecordInMysql`（本机跳过）；`SparePartsMySqlIntegrationTest.fencingOwnerLostRollsBackReceiveAndReserveInMysql`（本机跳过）。
- 失败清理仅删除 `state='processing' and owner_token=:my_token` 记录：`IdempotentCommandExecutorTest.failureStatusRollsBackAndCleansUpOwnRecordAndAllowsRetry`、`thrownExceptionRollsBackCleansUpAndRethrows`、`failureCleanupDoesNotDeleteTakeoverProcessingRecordAndReturnsOwnerLost`（通过）；MySQL 对应断言在跳过的 MySQL 测试中。
- 非法 UTF-8/类型错误在 claim 前 400 的统一实现：`IdempotencyKeys.requireValid → StrictRequestBody.decode → service 预校验 → IdempotentCommandExecutor`；本单修复了旧控制器遗漏（见第 10 节）。

## 8. 权限与工单详情投影覆盖清单

### 8.1 权限、认证与数据范围

| 矩阵/规则 | 测试覆盖 | 结果 |
|---|---|---|
| 未登录/无效 token 401；角色不允许 403；越界/不存在 404 | `AuthHttpIntegrationTest`、`JwtSecurityTest`、各业务 HTTP 测试的 401/403/404 断言（含 `WorkOrderQueryHttpIntegrationTest.unauthorizedDetailPathAndDataScopeReturn401And404`） | 通过 |
| 登录成功/锁定第 5/6 次边界/429 `AUTH_RATE_LIMITED`/JWT 单数 `role`/iss/aud/过期/轮换 | `AuthHttpIntegrationTest`、`AuthServiceTest`、`JwtSecurityTest`、`LoginRateLimiterTest` | 通过（MySQL 版本跳过） |
| 五类只读接口认证与四角色可读 | `CatalogHttpIntegrationTest.allFiveReadEndpointsRequireAuthentication`、`allFourRolesCanReadScanEquipmentDetailAndFaultTypes`（本单新增）；`AuthHttpIntegrationTest.meReturnsCurrentUserForAllFourRoles`（本单新增） | 通过 |
| `/api/users`、`/api/source-events`、`/api/audit-logs` 仅主管 | `CatalogHttpIntegrationTest.usersEndpointRequiresSupervisor...`；`AlarmIntakeHttpIntegrationTest`（本单补 technician/storekeeper 403 循环）；`AuditLogHttpIntegrationTest.auditLogsRequireSupervisor...` | 通过 |
| 人工报修角色与操作工车间范围 | `ManualReportHttpIntegrationTest.rolesScopeValidationAndIdempotencyBehavior`（storekeeper 403、操作工跨车间 404、维修工/主管可报修） | 通过 |
| 派单/接单/安全确认/审批/开工/暂停/继续/维修记录/验收/关单/取消/库存操作角色 | `WorkOrderDispatchAcceptHttpIntegrationTest`、`SafetyPermitHttpIntegrationTest`、`WorkOrderProgressHttpIntegrationTest`（含主管暂停/恢复）、`WorkOrderAcceptanceHttpIntegrationTest`、`WorkOrderCancelHttpIntegrationTest`、`SparePartsHttpIntegrationTest` | 通过 |
| 工单列表/详情数据范围（操作工本车间+自己报、维修工自己+自己报、主管全部、备件员仅领用关联） | `WorkOrderQueryHttpIntegrationTest.listApplies...`、`detail...`、`unauthorizedDetailPath...` | 通过 |
| 备件预占/流水/目录角色与范围 | `SparePartsHttpIntegrationTest.sparePartReads...`、`storekeeperReservationViewRequires...`、`SparePartsMySqlIntegrationTest`（跳过） | HTTP 通过 / MySQL 跳过 |
| 来源事件裁决、模拟告警仅主管；告警接入 X-Alarm-Key | `AlarmIntakeHttpIntegrationTest`（含本单补角色循环） | 通过 |

### 8.2 工单详情与子资源投影

| 投影块 | 测试覆盖 | 结果 |
|---|---|---|
| 基础块全员字段（操作工/维修工/主管）与备件员 9 字段子集 | `WorkOrderQueryHttpIntegrationTest.supervisorDetail...`、`operatorDetail...`、`technicianDetail...`、`storekeeperDetail...`；`BASIC_FULL_FIELDS`/`BASIC_STOREKEEPER_FIELDS` 精确集合断言；`assertNoPostPhaseFields` | 通过 |
| 来源事件（主管/维修工全量、操作工摘要、备件员不下发） | `WorkOrderQueryHttpIntegrationTest` 详情与子资源投影断言 | 通过 |
| 安全许可（主管全量、操作工当前摘要、维修工全部版本但去掉 `review_comment`、备件员不下发） | `WorkOrderQueryHttpIntegrationTest` + `SafetyPermitHttpIntegrationTest` + `subresourceProjectionsFollowRoleMatrixAndDataScope` | 通过 |
| 维修记录（主管/维修工可见，操作工/备件员不下发） | `WorkOrderQueryHttpIntegrationTest` 详情字段集合断言；`operator` 不包含 `repair_cycles`，`storekeeper` 不包含 `acceptance_records/repair_cycles` | 通过 |
| 验收记录（主管/操作工/维修工全量，备件员不下发） | `WorkOrderQueryHttpIntegrationTest` | 通过 |
| 备件预占/流水（主管/备件员含价格；维修工无价格有流水；操作工摘要无价格无流水） | `WorkOrderQueryHttpIntegrationTest.subresourceProjections...`、`SparePartsHttpIntegrationTest.sparePartReads...` | 通过 |
| 越权字段不下发（附件/转单/AI/通知/审计原文/dedup key/SLA 计算字段/password_hash/owner_token） | `assertNoPostPhaseFields`、各角色精确字段集合、`tooling/contract-check` 禁止字段检查 | 通过 |
| 子资源投影（`/safety-permits`、`/reservations`） | `WorkOrderQueryHttpIntegrationTest.subresourceProjectionsFollowRoleMatrixAndDataScope`（401/403/404、空数据、操作工摘要/维修工去价/主管与备件员全量、备件员无关联 404） | 通过 |
| 附件/转单子资源 | 本阶段不实现（无表、无接口、无投影字段），已列入排除项 | 排除 |

## 9. OpenAPI、迁移、seed、hash vectors 结果

| 项目 | 命令/测试 | 结果 |
|---|---|---|
| OpenAPI 3.1 契约结构检查 | `node tooling/contract-check/check.mjs --contract openapi/equipops-v1.yaml` | 通过：36 operations、20 idempotent writes、4 role projections、26 error codes（第一轮审计后更新） |
| OpenAPI lint | `cd tooling/contract-check && npm run lint` | 通过：`equipops-v1.yaml` valid |
| 实现路由与契约一致性 | `OpenApiContractConsistencyTest`（4 个测试通过，含 strict 模式单独执行通过） | 通过 |
| 冻结 DDL / 迁移静态检查 | `CoreSchemaMigrationTest`（2 通过）、`FlywayMigrationResourceTest`（1 通过） | 通过：24 核心表、生成列/唯一/check 约束、无延迟表；但未在真实空 MySQL 执行 |
| 空库 Flyway 迁移、约束、seed 幂等 | `CoreDatabaseIntegrationTest`（6 个，**本机全部跳过**） | 未验证（Docker 不可用），不得记为通过 |
| 基础 seed 目录与密码策略 | `SeedDataTest`（3 通过） | 通过 |
| 第一阶段夹具基线 | `PhaseOneFixtureBaselineTest`（6 通过） | 通过 |
| Hash golden vectors（Java） | `HashVectorTest`（3 通过，包含全量 25 向量逐位比对与非法输入错误类别） | 通过 |
| Hash golden vectors（独立参考实现） | `node scripts/verify_hash_vectors.mjs` | 通过：`Verified 25 vectors (18 hashes, 7 rejected-input cases).` |

## 10. 发现与修复

### 10.1 生产缺陷（最小修复）

发现：部分较早完成的写接口控制器仍使用 `String rawBody` 接收请求体，且部分请求 JSON 结构/类型校验发生在幂等 claim 之后的命令内：

- 涉及入口：`ManualReportController`、`SimulatedAlarmController`、`SourceEventController`、`SafetyPermitController`、`WorkOrderActionController`、`AlarmIntegrationController`。
- 风险：Spring 将 `String` 请求体按宽松 UTF-8 解码，非法字节可能被替换为 U+FFFD 而继续进入 JSON/业务逻辑；部分类型错误/未知字段要等到 claim 后清理，不满足“非法 UTF-8/类型错误在 claim 前 400”的统一约束，也会与同 key 已完成请求产生错误的回放/冲突交互。

修复（不改变合法请求接口行为与 OpenAPI/错误码）：

1. 上述写接口统一改为 `byte[] rawBodyBytes`，在构建 `IdempotencyRequest`/进入幂等执行器前执行 `IdempotencyKeys.requireValid` → `StrictRequestBody.decode`（严格 UTF-8，非法字节 400）→ service 预校验（`parseRaw`/结构校验）→ `IdempotentCommandExecutor`。
2. 新增服务预校验入口：`IntakeService.validateManualReportRequest`、`IntakeService.validateSimulatedAlarmRequest`、`SourceEventService.validateReviewRequest`、`SafetyPermitService.validateConfirmationRequest`/`validateReviewRequest`、`WorkOrderActionService.validateDispatchRequest`；`AlarmIntegrationController` 在告警密钥校验通过后使用 `StrictRequestBody.decode`。
3. 新增/补强回归测试：ManualReport、Dispatch、Accept、SafetyPermit confirm/review、Start、Continue、Acceptance、Close、Return、SimulatedAlarm、DedupReview 在“已存在完成幂等 key”下发送非法 UTF-8/类型错误，断言返回 400 `VALIDATION_ERROR` 而不是回放/409 冲突，且业务副作用与幂等记录不被污染。

### 10.2 测试缺口补齐（不改接口行为）

1. E2E-02 补齐到最终 `completed`（维修记录→提交验收→验收通过→关单）的最终状态/库存/停机/设备/状态历史/审计断言；同时把 `WorkOrderProgressHttpIntegrationTest` 测试配置的 `InMemoryDowntimeRepository` 接线补全为带工单/设备仓库，以匹配生产语义。
2. 新增 E2E-04 专项 HTTP 测试；新增 E2E-05 与 A-01 完整 HTTP 测试（LOTO 阻断后放行开工、审批拒绝后重置再批准开工）。
3. 新增 C-04c 并发 MySQL 测试（同来源事件不同 payload_hash → 1 成功 + 409 `SOURCE_EVENT_CONFLICT`）；新增 C-07/C-08 人工报修去重 key 释放测试；新增固定随机种子随机库存操作属性测试。
4. 补齐提交验收/关单/释放的冲突与失败清理断言；新增四角色只读接口与 `/api/auth/me` 的全角色覆盖测试；补强来源事件/去重裁决角色 403 循环。
5. 未发现其他生产缺陷；冻结文档、OpenAPI、错误码未改动。

## 11. 未验证项与后续工单

1. **本机无 Docker，66 个 Testcontainers MySQL 测试在本机自动跳过**：包括所有 `*MySqlIntegrationTest`、`CoreDatabaseIntegrationTest`、`IdempotencyMySqlIntegrationTest`；其中包含 C-01、C-01b、C-04、C-04b、C-04c、C-06、C-10、C-13、C-17 的真实 MySQL 并发验收，空库 Flyway 迁移与 seed 幂等、check/唯一约束、真实 MySQL 锁顺序与租约 fencing。上述 66 个测试已由验收人在外部 Linux VM + Docker + Testcontainers `mysql:8.4` 环境全量复测通过（见 3.1.1：239 tests / 0 failures / 0 errors / 0 skipped）。
2. **后续工单（不在本单实现/验收）**：
   - 门三：依赖 BOM/wrapper 锁文件、依赖兼容性矩阵、基础镜像 digest 验证；
   - 门五：部署拓扑、健康/就绪探针、迁移回滚、备份加密与恢复演练、日志与审计保留、故障处置运行手册；
   - 门六：真实 2C4G 环境启动/迁移/内存峰值/备份恢复/附件补偿与 Agent 不可用演练；
   - 后续阶段：附件、转单、更正、通知、Agent/AI 复核、SLA 计算与报表接口、Python/RAG 部分（本单已确认未建表、未暴露接口）。
3. 真实 MySQL 集成测试已在具备 Docker 的外部 VM 重新执行 `mvn -B -ntp -o test` 并全量通过（见 3.1.1）。
4. 验收提交时同步更新 issue #25：`Status: resolved`、7 项验收勾选、追加 `## Decision`，并将本报告随提交入库。

## 12. 第一轮独立审计修复与复测（2026-12-20，基于 `def4c0c` 之后工作树）

独立只读审计发现 10 项问题（P1 5 / P2 4 / P3 1），已全部修复并追加两处验收补丁，尚未提交。

### 12.1 审计修复清单

| 审计项 | 修复结果 |
|---|---|
| P1-1/2/3、P3-10 严格 JSON 解析与规范化 | 新增 `StrictJson`/`StrictField` 统一替换所有请求 DTO 与手写树解析入口：任意层级重复键 400；禁止数字/字符串布尔/数字描述等标量强转；未知字段、缺失必填、非 nullable 显式 null、类型错误分别拒绝；非法 UTF-8 400；外部告警重复 `alarm_code`/`source_event_id` 在绑定前拒绝且不落库。`CanonicalJson`/`HashService` 递归拒绝字符串与对象键中的孤立 UTF-16 代理（成对保留），规范化与哈希统一严格 UTF-8，文本规范化不再把孤立代理替换为 `?`，百分号解码仅接受 ASCII `[0-9A-Fa-f]`；新增 12 条独立 Node crypto 硬编码期望硬化向量（H01–H12）。 |
| P1-4 媒体类型前置协商 | `/api/**` 新增 `ApiMediaTypeFilter`：不兼容 `Accept` → 406 `NOT_ACCEPTABLE`，带请求体接口非 JSON `Content-Type` → 415 `UNSUPPORTED_MEDIA_TYPE`，均输出 JSON 错误体；失败不 claim 幂等键、不写业务数据，同键合法 JSON 重试会真正执行。GlobalExceptionHandler 补 406/415 处理。本助手补丁将 Filter `@Order` 调整为 `-90`（位于 Spring Security `-100` 之后、MVC/幂等执行器之前），并新增“未认证 + 坏 Accept 仍先返回 401”断言。 |
| P1-5 幂等键大小写敏感 | 新增 `V2__idempotency_ascii_binary.sql`，将 `idempotency_record.endpoint/idempotency_key/owner_token` 改为 `ascii + ascii_bin`，长度、非空与 `(actor_id, endpoint, idempotency_key)` 唯一索引不变；内存实现与 MySQL 语义一致。 |
| P2-6 claim 前静态校验 | 20 个幂等写接口均在构造幂等请求和 claim 前完成正整数路径 ID、静态请求体格式/范围/十进制精度校验；复用已完成成功键再发非法请求也返回 400，不返回 409 或回放旧响应。 |
| P2-7/8 幂等执行器与事务配置 | `claim` 与带 `owner_token` 条件的清理增加独立有界 1213/1205 锁错误重试（最多重试 2 次，共 3 次）；claim 耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS`；清理失败不掩盖原始业务异常，异常清理保留原 owner_token 由租约接管兜底。本助手补丁恢复冻结语义：清理返回 `IDEMPOTENCY_OWNER_LOST` 时优先返回 409 `IDEMPOTENCY_OWNER_LOST`，仅清理 SQL 重试耗尽（FAILED）时记录诊断日志并重抛原业务异常。`IdempotencyConfig` 删除生产 Direct 执行回退，缺事务管理器启动 fail-fast；仅测试配置显式提供 `TestTransactionRunner`。 |
| P2-9 / 406 / 415 契约与检查 | 外部告警接口补 404，通用响应补 405/406/415/500；`ErrorCode` 由 24 增至 26；`tooling/contract-check/check.mjs` 同步并校验数量；新增契约结构一致性与实际 HTTP 状态码/错误码测试；验收 multipart 越界探针期望由 400 改为 415。 |

### 12.2 补丁后验证结果

- 本地定向测试（`IdempotentCommandExecutorTest,ManualReportHttpIntegrationTest,IdempotencyConfigTest`）：32 tests，0 failures，0 errors，通过。
- 本地全量 `mvnw test`（补丁后）：`Tests run: 267, Failures: 0, Errors: 0, Skipped: 67`，BUILD SUCCESS（67 skipped 为 Testcontainers/MySQL 用例，本机无 Docker）。
- 外部 Linux VM + Docker + Testcontainers `mysql:8.4` 全量 `mvn -B -ntp -o test`（补丁后）：见下节 12.3。
- `node tooling/context-check/check.mjs`：通过（226 个 INDEX 锚点 + 28 个 AGENTS 锚点，6 个工单 Context Pack）。
- `node tooling/contract-check/check.mjs --contract openapi/equipops-v1.yaml`：通过（36 operations、20 idempotent writes、4 role projections、26 error codes）。
- `cd tooling/contract-check && npm run lint`：通过（OpenAPI description valid）。
- `OpenApiContractConsistencyTest -Dcontract.strict=true`：通过。

### 12.3 真实 MySQL 复测（补丁后）

外部 Linux VM（192.168.216.130，Docker + Testcontainers `mysql:8.4`、离线 Maven 仓库）对补丁后代码执行 `mvn -B -ntp -o test`：

- `Tests run: 267, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`，`[EXIT=0]`。
- 覆盖 V2 幂等排序规则迁移、全部 `*MySqlIntegrationTest`、真实 MySQL 并发/锁顺序/租约 fencing，以及本助手补丁涉及的媒体类型 Filter 顺序、幂等清理 `OWNER_LOST` 语义与锁重试路径。
- 结论：第一轮审计 10 项修复 + 验收补丁在本地与真实 MySQL 8.4 均通过，可提交归档。

## 13. 第二轮独立审计修复与复测（2026-12-21，基于 `d4cf14b`）

第二轮独立只读审计发现 11 项问题（P1 3 / P2 7 / P3 1）并冻结 R-01/R-02/R-03 口径；全部修复、回归测试与同步文档提交于 `1af02e7`（父提交 `d4cf14b`），本节验收报告随下一提交入库。

### 13.1 修复结果

| 审计项 | 修复结果 |
|---|---|
| F-01 暂停恢复发料判定 | `work_order_pause` 新增 `issue_baseline_movement_id`（V3 迁移并回填历史暂停）；`/pause` 锁工单行后记录当时最大 `issue` 流水 ID；恢复要求当前最大 `issue` 流水 ID 严格大于基线，不再按时间戳比较。 |
| F-02 / R-02 设备状态重算 | 新增 `EquipmentStatusRules`：设备状态只按“活跃停机关联的 `in_progress` 工单”重算（有活跃停机且存在 → `maintenance`，有停机无 → `down`，无停机 → `running`）；新关联已 `in_progress` 工单立即重算；未关联停机的工单不改变设备状态；`retired` 永不被覆盖。 |
| F-03 锁后取时与时间顺序 | 各写路径（工单进度/验收/取消、许可、库存、建单/告警、来源事件、登录）在取得行锁后读取 `now`；暂停/状态区间由 `TimeIntervals` 拒绝负区间，不再用 `Math.max(0, ...)` 掩盖。 |
| R-01 停机有效开始时间 | 新停机与活跃停机回拨统一 `effectiveStart = min(occurred_at, 锁后 now)`，不写未来 `started_at`，保留 `[now-24h, now+5min]` 事件窗口与 24h 回拨上限。 |
| F-04 预占并发快照 | 发料/退库/释放加锁前读取预占快照，锁后不一致按操作返回 409（`RESERVATION_EXCEEDED` / `RETURN_EXCEEDED` / `INVALID_TRANSITION`）；并发部分发料仅一次成功且只生成一条流水。 |
| F-05 取消锁定 SQL | 取消选择开放预占的加锁 SQL 仅锁预占行（`FOR UPDATE OF r`），不锁不参与取消的已退预占对应备件；保持备件 id 升序 → 预占 id 升序锁顺序。 |
| F-06 库存扩容与上限 | V3 将 `spare_part` 累计列扩为 `DECIMAL(20,2)` 并重建 `available_quantity`；单笔仍 `DECIMAL(12,2)`；新增累计上限 `999999999999999999.99`，超限 409 `STOCK_LIMIT_EXCEEDED`；错误码 26→27，OpenAPI/contract-check 同步。 |
| F-07 审计字段去重 | 库存前后值固定 `on_hand_quantity/reserved_quantity/available_quantity/issued_quantity/returned_quantity`；预占侧改名 `reservation_issued_quantity`、`reservation_returned_quantity`、`reservation_released_quantity`（及 `reservation_status`），不再互相覆盖。 |
| F-08 安全许可静态校验 | 确认/审批未知 `check_code`、审批项进入确认或阻断项进入审批等错位项在 claim 前拒绝 400；复用已完成成功键提交非法 code 同样 400。 |
| F-09 无 body 接口严格空体 | `accept`/`submit-acceptance`/`close`/`release` 仅接受空 body；任何非空 rawBody（非法 JSON、重复键、未知字段、`{}`、`null`、空白等）在 claim 前 400，幂等请求体固定 `null`。 |
| F-10 整事务锁重试 | 抽取共享 `TransactionLockRetry`（1213/1205 整事务回滚后最多重试 2 次、共 3 次尝试）；外部告警接口复用；耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS`。 |
| F-11 真实 MySQL 回滚测试 | 新增 3 个真实 MySQL 跨表回滚故障注入测试：取消自动退库后停机主工单提升失败、验收拒绝写新许可后幂等完成所有权丢失、开工建周期后幂等所有权丢失。 |
| R-03 契约外决策 | `primary` 仅在原 `primary` 取消时提升/改派，验收通过不改关联；价格/币种不做预占/流水快照，读取 `spare_part` 主表当前值；仅文档记录。 |

### 13.2 本地与静态校验

- 本地全量 `mvnw.cmd -B -ntp test`（修正 MySQL 测试期望后）：`Tests run: 301, Failures: 0, Errors: 0, Skipped: 71`，`BUILD SUCCESS`（71 个 Testcontainers MySQL 测试在本机跳过，已在 13.3 真实 MySQL 复测）。
- `OpenApiContractConsistencyTest -Dcontract.strict=true`：`Tests run: 5, Failures: 0, Errors: 0, Skipped: 0`，通过。
- `node tooling/context-check/check.mjs`：通过（227 个 INDEX 锚点 + 28 个 AGENTS 锚点，6 个工单 Context Pack）。
- `node tooling/contract-check/check.mjs --contract openapi/equipops-v1.yaml`：通过（36 operations、20 idempotent writes、4 role projections、27 error codes）。
- `cd tooling/contract-check && npm run lint --silent`：通过（OpenAPI description valid）。

### 13.3 真实 MySQL 8.4.13 复测与临时环境说明

- **环境透明披露**：复测时本机 Docker 不可用、原 F 盘 VM 不可用；云主机 Docker 又受权限限制无法创建容器（原 netns 缺 `CAP_NET_ADMIN`，私有 netns 内 runc cgroup 只读）。因此改用官方 `mysql:8.4` 镜像（MySQL Community Server **8.4.13**）内提取的 `mysqld` rootfs 在云主机 Linux 以真实外部实例运行于 `127.0.0.1:3307`（非 Docker/Testcontainers 容器），设置 `time_zone='+00:00'`。
- 为把仓库的 71 个 Testcontainers MySQL 测试接到该外部真实实例，**仅云主机临时副本** `/home/user/equipops-round2` 新增 `LocalMySql84Container extends MySQLContainer`（每个测试重建唯一空库并授权，`start/stop` 空实现，`getJdbcUrl` 指向 `127.0.0.1:3307`），并移除 13 个 MySQL 测试类的 `@Testcontainers(disabledWithoutDocker = true)` / `@Container` 及替换容器构造。**这些临时适配未提交**，仓库测试源码仍为标准 Testcontainers 配置，有 Docker 时可直接运行。
- 空库 Flyway `V1`–`V3` 迁移、约束、seed 幂等：`CoreDatabaseIntegrationTest` 6 tests / 0 failures / 0 errors / 0 skipped，通过；全量中包含真实 MySQL 并发、锁顺序、幂等 fencing、启动/取消/验收/库存/许可与 F-11 跨表回滚故障注入。
- **首次云全量发现 1 个本地被跳过的过期测试期望**：`ManualReportMySqlIntegrationTest.timeWindowRolesScopeFaultTypeValidationAndRetryCleanupInMysql:522` 断言未来 5 分钟事件把 `downtime.started_at` 写成未来时间 `2026-12-17T01:05:00Z`，实际按 R-01 冻结口径钳制为锁后操作时间 `2026-12-17T01:00:00Z`。已修正该断言并补充 `equipment_event.occurred_at == 01:05:00Z` 断言（纳入 `1af02e7`），定向重跑 `ManualReportMySqlIntegrationTest` 5/0/0/0；随后云全量重跑：
  - `mvn -B -ntp -Dtest='!OpenApiContractConsistencyTest' test`：`Tests run: 296, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`，`rc=0`（排除的 5 个 `OpenApiContractConsistencyTest` 已在本机 strict 模式通过；两环境合并覆盖全部 301 个测试，其中 71 个 MySQL 测试全部在真实 MySQL 8.4.13 上通过）。
- 结论：第二轮审计 F-01～F-11 与 R-01/R-02/R-03 冻结口径在代码、测试、OpenAPI 契约、真实 MySQL 8.4.13 与同步文档中闭环，修复与文档提交 `1af02e7`。

## 14. 第三轮独立审计修复与复测（2026-12-21，基于 `709406e`）

GPT 第三轮独立只读审计结论为**不通过**：P1 3 项、P2 6 项、P3 2 项（无 P0）。Claude Code 完成 11 项修复、回归测试与文档同步并提交 `e87185e`（父提交 `709406e`，未修改 V1/V2/V3，新增 V4/V5/V6，未 push）。本节由验收方独立复测后追加，不采信 Claude 自报结论。

### 14.1 审计项核对结果

| 审计项 | 验收核对结果 |
|---|---|
| P1-01 媒体协商 | `ApiMediaTypeFilter` 合并解析全部 `Accept` 头并按媒体范围优先级处理 `q=0`/非法值，协商通过后包装 `Accept=application/json`；回归覆盖重复头、非法第二头、精确 `q=0`+通配符、406 无副作用与同键重试，通过。 |
| P1-02 整事务重试快照 | 请求级 `ReservationSnapshotHolder` 跨 1213/1205 整事务重试复用首次快照；每轮仍重新加锁并比对快照；并发部分发料仅一次成功、顺序两次部分发料均成功，通过。 |
| P1-03 暂停基线重建 | 新增 V4 以 `audit_log` 的 `pause_id`/`movement_id` 与审计顺序重建历史基线，不可靠时保守回退最大 issue 流水；真实 MySQL V2→最新升级测试覆盖锁等待倒序、同毫秒、无流水、多暂停与回退，通过。 |
| P2-01 取消取时 | `/cancel` 拆分锁定/执行阶段，取得备件、预占、暂停、停机全部锁后统一取 `now`；备件锁阻塞期间另一备件入库的回归测试通过。 |
| P2-02 状态历史 | 关闭当前历史增加 `entered_at <= now` 且要求恰好更新 1 行；V5 清理负区间并新增 `chk_wo_status_history_non_negative` 约束；10 类状态迁移时钟回拨/零时长测试与 MySQL 约束验证通过。 |
| P2-03 事件窗口 | 人工报修、外部告警、模拟告警取得设备锁后按最终 `now` 复核 `[now-24h, now+5min]`；三种入口×新建/并入×边界/等待超窗测试通过且超窗无业务变化。 |
| P2-04 旧版未来停机 | 新增 V6 将 `started_at > created_at` 校正为 `created_at`，修正 `ended_at < started_at`，保留来源事件 `occurred_at`；真实 MySQL V2→最新升级后立即取消/验收通过，通过。 |
| P2-05 验收边界 | 验收通过仅在当前工单关联活跃停机时重算设备状态，未关联时 `down/maintenance/running/retired` 的 `status` 与 `updated_at` 均不变，通过。 |
| P2-06 许可 claim 预检 | 确认请求阻断项集合完整性、主管审批对最新版本已决项的重复决策在 claim 前 400，不增加 claim 调用；原成功请求仍可重放；OpenAPI 拆分 `SafetyBlockingCheckCode`/`SafetyApprovalCheckCode`，通过。 |
| P3-01 无 body 接口 | 四个无 body 接口对缺失/`text/plain`/`application/json` 及空白字节均返回 400 `VALIDATION_ERROR`，合法空体幂等请求体为 `null`，通过。 |
| P3-02 库存累计上限 | 预占先判目标累计上限再判可用库存；合法 `DECIMAL(20,2)` 最大夹具 +0.01 返回 `STOCK_LIMIT_EXCEEDED`，普通不足返回 `INSUFFICIENT_STOCK`，通过。 |

### 14.2 本地与静态校验

- 本地 Windows `mvnw.cmd -q test`：`Tests run: 331, Failures: 0, Errors: 0, Skipped: 73`（73 个 Testcontainers MySQL 用例因本机无 Docker 跳过）；`OpenApiContractConsistencyTest -Dcontract.strict=true`：`5/0/0/0`。
- `node tooling/context-check/check.mjs`：通过（229 个 INDEX 锚点 + 28 个 AGENTS 锚点 + 6 个 Context Pack）；`node tooling/contract-check/check.mjs`：通过（36 operations、20 idempotent writes、4 role projections、27 error codes）；OpenAPI lint 与 `git diff --check` 通过。

### 14.3 真实 MySQL 8.4.13 复测

- **本地 D 盘 Ubuntu VM（主证据，无任何测试源码适配）**：`D:\Virtual Machines\Ubuntu 24.04.5\Ubuntu 24.04.5.vmx`，运行中，DHCP 地址 `192.168.216.128`，2 vCPU/4 GB；Docker 29.9.2、`mysql:8.4` 镜像实际为 MySQL Community Server **8.4.13**（`mysql@sha256:a0225d1ea6631c8bc2385dc4c2faba17bbf1834ecf369e1659a9a382bd8d5dd7`）。使用 `git archive e87185e` 原始快照解压至 `/home/wwp/equipops-round3`，确认不存在 `LocalMySql84Container` 等临时适配后执行 `mvn -q test`：Surefire 报告 **58 个测试类、331 tests、0 failures、0 errors、0 skipped**；73 个 MySQL/Testcontainers 用例（含新增 2 个 V2→最新升级迁移测试）全部在真实 MySQL 8.4.13 容器中通过。说明：全量结束时日志出现 1 条 Surefire fork 退出等待 30 秒警告，线程 dump 指向 `testcontainers-ryuk` 关闭钩子；全部用例报告成功，单独复跑 `CoreDatabaseIntegrationTest` 的 Maven 退出码为 0。
- **云主机交叉复测**：仍以外部真实 `mysqld 8.4.13` + 仓库外临时 `LocalMySql84Container` 适配副本 `/home/user/equipops-round3` 运行全量 `mvn -q test`：**331/0/0/0，0 skipped**，与本地 VM 原始 Testcontainers 结果一致；临时适配未提交。此结果仅作交叉验证，主证据为上一项未改写的原始快照测试。
- **上一轮遗漏纠正**：第二轮复测时本地 D 盘 VM 尚未恢复、SSH 配置仍指向旧地址 `192.168.216.130`，故临时改用云主机外部 MySQL；本轮已通过 VMware 租约找到新地址 `192.168.216.128` 并在本地 VM 完成原版 Testcontainers 全量复测，弥补 §13.3 的环境限制。

### 14.4 结论与后续（第四轮审计后修订）

- 原结论“第三轮独立审计 3 项 P1、6 项 P2、2 项 P3 均已关闭”**已被第四轮独立只读审计推翻**：第四轮判定第三轮 11 项中 5 项已关闭、4 项部分关闭（P1-02、P1-03、P2-03、P2-06）、2 项未关闭（P1-01、P3-01），并新发现 P2/P3 问题（第四轮合计 9 项：P1 3 / P2 4 / P3 2）。因此 `e87185e` 通过第三轮验收方复测，不等于第三轮问题已全部关闭；详细修订与第四轮复测见 §15。
- 按四轮约定，第四轮独立只读复审已于 2026-12-21 执行（结论不通过）；Claude Code 修复提交 `e53b7e6` 后由验收方独立复测，见 §15。在 GPT 对第四轮修复完成关闭确认前，仍不推送远端、不结项。

## 15. 第四轮独立审计修复与复测（2026-12-21，基于 `d712c76`）

GPT 第四轮独立只读审计结论为**不通过**：第四轮新发现 9 项（P1 3 / P2 4 / P3 2，无 P0），同时判定第三轮 11 项中 5 项已关闭、4 项部分关闭、2 项未关闭；该轮基于源码与依赖源码静态分析，未动态复现。Claude Code 完成 9 项修复、回归测试与文档同步并提交 `e53b7e6`（父提交 `d712c76`，未改 V1/V2/V3、未改 R-01/R-02/R-03、未改本验收报告，未 push）。本节由验收方独立复测后追加，不采信 Claude 自报结论。

### 15.1 审计项核对结果

| 审计项 | 验收核对结果 |
|---|---|
| P1-01 媒体过滤路径 | `ApiMediaTypeFilter` 改用 `ServletRequestPathUtils.parse` 的应用相对 `RequestPath` + `PathPattern` 匹配 `/api/**`、JSON-body 与无 body 路由（去 context-path、逐段解码）；新增 `JsonContentTypeAdvice` 显式设置成功响应 `application/json`。新增 `ApiMediaPathIntegrationTest`（2 用例）与 `ApiMediaContextPathIntegrationTest`（3 用例）覆盖编码 id/动作、非根 context-path、406/415 零 claim 与同键重试；`ManualReportHttpIntegrationTest` 9 用例通过。 |
| P1-02 首次预占快照 | 发料/退库/释放静态校验后、幂等 claim 前调用 `InventoryService.captureReservationSnapshot` 固化快照；`ReservationSnapshotHolder` 保持请求级复用；成功键重放优先、锁内权威比对不变。`ReservationConflictHttpIntegrationTest` 20 用例通过：覆盖 claim 正常等待、claim 1205/1213、业务锁 1205/1213、退库/释放与发料交错、成功键重放、顺序两次部分发料。 |
| P1-03 无 body 原始流 | 过滤器在 MVC 绑定/multipart 解析前对四个无 body 接口判原始流：已知正长度直接 400，未知/chunked 读首字节；空体包装为空流（长度 0、无 chunked 标记）。`NoBodyEndpointsHttpIntegrationTest` 4 用例覆盖 `&`/`=`/`&&=&` 表单、合法/非法 multipart 与空文件 part、非法 Content-Type、chunked 非空与零字节体，非空一律 400 且零 claim。 |
| P2-01 Accept 解析 | 逐个头值严格解析后合并；拒绝跨头未闭合引号、重复/非法 q、带非 q 媒体参数范围（不匹配纯 JSON 表示，不再覆盖普通 JSON q=0）、超过 50 个媒体范围；精确 q=0 仍压过通配符。`ManualReportHttpIntegrationTest` 新增 7 类非法头用例并断言 406 零 claim/零业务变化及失败后同键重试真正执行，通过。 |
| P2-02 V4 异常 ID | V4（未推送）直接改为 `json_type='INTEGER'` 且 `[1, 9223372036854775807]` 校验后再匹配，异常值不参与匹配并统一保守回退。`PauseBaselineMigrationUpgradeTest` 7 用例（仅缺暂停/发料审计、重复暂停/发料审计、null/非数字/数字前缀/浮点/超范围 × 暂停侧/发料侧共 10 场景、V3→最新等）与 `PauseBaselineFallbackMySqlIntegrationTest` 1 用例（真实 MySQL 上回退后 `/continue-repair` 409，新发料后可恢复）全部通过。 |
| P2-03 事件窗口最终取时 | 三种受理入口在设备行锁及并入开放工单时的 `work_order` 行锁后执行 `finalizeAfterLocks`，以最终 `now` 再校验窗口；缺省 `occurred_at` 使用最终 `now`，校验通过后才写来源事件/停机/审计。`EventTimeWindowRecheckHttpIntegrationTest` 5 用例覆盖三入口×设备锁等待及工单锁等待超窗、缺省 `occurred_at` 使用最终时间，均无业务副作用，通过。 |
| P2-04 许可预检范围 | 确认预检传入当前 `PermitActor`，仅对存在且受派给当前维修工的工单做 SLA 等级集合校验；不存在/越界统一由锁内路径 404。`SafetyPermitHttpIntegrationTest` 9 用例覆盖他人 A/B/C 与不存在工单×合法单项/完整五项均 404 且无许可/审计副作用、本人错误集合 claim 前 400 与原成功键重放，通过。 |
| P3-01 V6 结束时间校正 | 真实 MySQL 升级测试新增 703（仅 `ended_at < started_at`）与 704（未来 `started_at` 校正后仍区间为负），断言 `ended_at` 精确等于校正后的 `started_at`；`LegacyFutureDowntimeUpgradeMySqlIntegrationTest` 1 用例通过，第二条校正 SQL 已被独立验证。 |
| P3-02 许可测试矩阵 | `SafetyPermitHttpIntegrationTest` 补齐 C 类非法/多余集合与已拒绝审批项重复审批分别使用新键和已完成成功键，断言 400、claim 次数不增、原成功记录/许可版本/审计不变且原请求精确重放，通过。 |

- 第三轮遗留与第四轮关闭状态曾在本节由验收方判为全部达到关闭条件，但 GPT 第四轮关闭确认未通过：第四轮 9 项中 P1-01、P1-03、P2-01、P2-03 仍仅部分关闭；第三轮遗留 6 项中 P1-01、P2-03、P3-01 仍仅部分关闭（详见 §16）。

### 15.2 本地静态与 Windows 校验

- 验收方独立执行 `OpenApiContractConsistencyTest`（strict）：`Tests run: 5, Failures: 0, Errors: 0, Skipped: 0`，通过。
- `node tooling/context-check/check.mjs`：通过（231 个 INDEX 锚点 + 28 个 AGENTS 锚点 + 6 个 Context Pack）；`node tooling/contract-check/check.mjs`：通过（36 operations、20 idempotent writes、4 role projections、27 error codes）；`tooling/contract-check` 的 `npm run lint --silent` 通过；`git diff --check` 通过。
- 按 2026-12-21 优化流程，验收方未在 Windows 重复跑全量（Claude 自报本机 358 tests / 278 通过 / 0 failures / 0 errors / 80 skipped；主证据为下一节本地 VM 原版全量）。

### 15.3 真实 MySQL 8.4.13 原版 Testcontainers 全量复测

- **环境**：本地 D 盘 Ubuntu VM（`Ubuntu 24.04.5.vmx`，2 vCPU/4 GB，未调整配置），DHCP `192.168.216.128`，Docker 29.9.2，`mysql:8.4` 镜像为 MySQL Community Server **8.4.13**（`mysql@sha256:a0225d1ea6631c8bc2385dc4c2faba17bbf1834ecf369e1659a9a382bd8d5dd7`）。
- **无改写快照**：`git archive e53b7e6` 生成快照解压至 VM `/home/wwp/equipops-round4`，未做任何测试源码适配；执行 `/opt/maven/bin/mvn -B test`（依赖仓库已预热）。
- **结果**：`tests 358 / failures 0 / errors 0 / skipped 0`，**61 个测试类**，`BUILD SUCCESS`，总耗时 **5:24**。
- **证据分类更正（关闭确认 P3-03）**：本节原先把下列内存 HTTP 集成测试列入“真实 MySQL/Testcontainers 用例”，表述错误。358 个用例实际为：① 真实 MySQL/Testcontainers **16 个测试类 / 80 用例**（`CoreDatabaseIntegrationTest` 6、`PauseBaselineMigrationUpgradeTest` 7、`PauseBaselineFallbackMySqlIntegrationTest` 1、`LegacyFutureDowntimeUpgradeMySqlIntegrationTest` 1、`AuthMySqlIntegrationTest` 4、`CatalogMySqlIntegrationTest` 3、`ManualReportMySqlIntegrationTest` 5、`AlarmIntakeMySqlIntegrationTest` 7、`SafetyPermitMySqlIntegrationTest` 3、`SparePartsMySqlIntegrationTest` 12、`WorkOrderAcceptanceMySqlIntegrationTest` 4、`WorkOrderCancelMySqlIntegrationTest` 8、`WorkOrderDispatchAcceptMySqlIntegrationTest` 3、`WorkOrderProgressMySqlIntegrationTest` 8、`WorkOrderQueryMySqlIntegrationTest` 2、`IdempotencyMySqlIntegrationTest` 6）；② 其余 45 个测试类 / 278 个 JVM 用例，包含 18 个内存仓储 HTTP/过滤器测试类及单元/契约测试。原先被误列的 `ReservationConflictHttpIntegrationTest` 20、`EventTimeWindowRecheckHttpIntegrationTest` 5、`SafetyPermitHttpIntegrationTest` 9、`ApiMediaPathIntegrationTest` 2、`ApiMediaContextPathIntegrationTest` 3、`NoBodyEndpointsHttpIntegrationTest` 4、`ManualReportHttpIntegrationTest` 9（共 52 用例）均使用内存仓储，不是真实 MySQL 验证；真实 MySQL 结果仅来自上述 16 类 80 用例。
- **V4 checksum 说明**：V4 属未推送版本的第三轮新增迁移，本轮按决策直接修正其异常 JSON ID 校验（不新增无法在 V4 失败后执行的 V7）。仓库尚未推送、无生产数据库使用旧 V4 checksum；V2→最新、V3→最新升级均在真实 MySQL 8.4.13 新建库/重建至 V2/V3 后执行并全部通过。若本地或云主机存在执行过 `e87185e` 旧 V4 的临时测试库，仅属可丢弃数据，应重建或丢弃，不用于本轮验收。

### 15.4 结论与后续（关闭确认后修订）

- 本节原结论“第四轮 9 项问题均已实现并复测通过，第三轮 6 项遗留达到关闭条件”未获 GPT 第四轮关闭确认通过：第四轮 9 项中 5 项已关闭、4 项部分关闭，第三轮遗留 6 项中 3 项已关闭、3 项部分关闭，并新发现 P2 4 项 / P3 3 项（无 P0/P1），详见 §16。该事实证明“全量测试通过”不能替代逐项关闭确认，本报告不再沿用原全部关闭结论。
- 第五轮修复提交 `b33b0be` 后的验收方复测与修订见 §16；在 GPT 再次完成关闭确认前维持不 push、不结项。

## 16. 第四轮修复关闭确认发现问题（第五轮）修复与复测（2026-12-21，基于 `f0f4a39`）

GPT 对 `d712c76..f0f4a39` 的独立只读关闭确认结论为**不通过**：第四轮 9 项中 5 项已关闭、4 项部分关闭；第三轮遗留 6 项中 3 项已关闭、3 项部分关闭；新发现 P2 4 项、P3 3 项，无 P0/P1；该轮基于源码、依赖源码、契约与既有 Surefire 报告分析，未动态执行测试。Claude Code 修复并提交 `b33b0be`（父提交 `f0f4a39`，22 个文件，未改 V1～V6、未改 R-01/R-02/R-03、未改本验收报告，未 push）。本节由验收方独立复测后追加，并同时更正 §15.1/§15.3/§15.4 的过早或分类错误结论。

### 16.1 关闭确认问题核对结果

| 审计项 | 验收核对结果 |
|---|---|
| P2-01 非法 Accept 语法 | `ApiMediaTypeFilter` 在 Spring 归一化前逐头执行原始 RFC 9110 语法校验：q 必须为无引号 qvalue token，拒绝引号包裹/引号内空白/反斜杠转义/非法精度与数值、裸 `*`，任一非法范围（含与合法 JSON 混合）均 406；保留逐头解析、重复 q、参数范围、50 上限与精确 q=0 规则。`ManualReportHttpIntegrationTest` 新增带引号 q、引号内空白、转义 q、裸 `*`、非法与合法混合等用例，断言 406、零 claim、业务/审计/幂等无变化及同键合法头重试成功，通过。 |
| P2-02 维修记录 PUT 路由 | `ApiMediaTypeFilter` 已将 `repair-record` 登记改为 `PUT /api/work-orders/{id}/repair-record`，并同步 `source-events/{event_row_id}/dedup-review` 变量名；新增 `OpenApiContractConsistencyTest` 用例从 OpenAPI 提取全部 18 个 JSON 请求体路由与过滤器登记集合逐项比对，strict `6/0/0/0` 通过。`ApiMediaPathIntegrationTest` 3 用例与 `ApiMediaContextPathIntegrationTest` 4 用例覆盖根路径、非根 context-path、编码 ID 的 PUT 空体+非 JSON 415、零 claim 与同键合法 JSON 重试，通过。 |
| P2-03 预占缺失与幂等优先级 | `ReservationSnapshotHolder` 显式区分 `NOT_CAPTURED`/`MISSING`/`PRESENT`；claim 前 `captureReservationSnapshot` 对不存在预占只记录缺失状态，不提前 404；获得幂等执行权后在 `ReservationStockOperation.lockInOrder` 才转 404。`ReservationConflictHttpIntegrationTest` 23 用例通过：issue/return/release 均验证成功键改不存在预占 ID → 409 `IDEMPOTENCY_KEY_CONFLICT`、新键 → 404 `NOT_FOUND` 无残留记录、原成功请求精确重放；既有 C-03 并发、1205/1213 重试与顺序部分发料用例保持通过。 |
| P2-04 零字节 Content-Type 隔离 | `EmptyBodyRequestWrapper` 在确认零字节后同时屏蔽 `Content-Type`（`getContentType()`、`getHeader("Content-Type")` 返回 null，`getHeaders("Content-Type")` 为空枚举）。`NoBodyEndpointsHttpIntegrationTest` 5 用例通过：四个无 body 接口 × `Content-Length: 0`/chunked 零字节 × 无 boundary multipart、非法 Content-Type、非法 charset 全部按合法空体成功、幂等请求体哈希为 null 且同键精确重放；原有非空表单/multipart/chunked 拒绝测试保持通过。 |
| P3-01 唯一键冲突分支单套时间 | `IntakeService` 在唯一键冲突回查并锁定开放工单后按最终 `now` 复核事件窗口，并调用 `IntakeRepository.updateEquipmentEventTimes` 将此前写入 `equipment_event` 的 `occurred_at`（缺省时间场景）/`received_at`/`created_at` 对齐为同一最终时间，再写来源事件、停机/关联与合并审计。`IntakeServiceTest` 4 用例通过，含唯一键冲突模拟中推进时钟并断言全部时间一致为最终时间，以及真正并入已有开放工单时缺省 `occurred_at` 采用工单锁后最终时间。 |
| P3-02 重复发料审计测试区分度 | `PauseBaselineMigrationUpgradeTest` 重复发料审计场景改为先暂停审计、后两条 `movement_id=2001` 发料审计，使错误正常重建得到 0、正确保守回退得到 2001；真实 MySQL 8.4.13 上该测试类 `7/0/0/0` 通过。 |
| P3-03 验收证据分类纠正 | §15.3 与 §16.3 已按测试层级分别列出真实 MySQL/Testcontainers、内存 HTTP 集成测试及单元测试；`docs/testing.md` §1/§6.15/§9/§10 同步明确 16 个 `@Testcontainers` + `MySQLContainer("mysql:8.4")` 测试类才属于真实 MySQL 验证，`*HttpIntegrationTest` 使用内存仓储。 |

### 16.2 本地静态与 Windows 校验

- 验收方独立执行 `OpenApiContractConsistencyTest`（strict）：`Tests run: 6, Failures: 0, Errors: 0, Skipped: 0`，通过。
- `node tooling/context-check/check.mjs`：通过（233 个 INDEX 锚点 + 28 个 AGENTS 锚点 + 6 个 Context Pack）；`node tooling/contract-check/check.mjs`：通过（36 operations、20 idempotent writes、4 role projections、27 error codes）；`tooling/contract-check` 的 `npm run lint --silent` 通过；`git diff --check` 通过。
- 按 2026-12-21 优化流程，验收方未在 Windows 重复跑全量（Claude 自报本机 367 tests / 287 通过 / 0 failures / 0 errors / 80 skipped；主证据为下一节本地 VM 原版全量）。

### 16.3 真实 MySQL 8.4.13 原版 Testcontainers 全量复测

- **环境**：本地 D 盘 Ubuntu VM（`Ubuntu 24.04.5.vmx`，2 vCPU/4 GB，未调整配置），DHCP `192.168.216.128`，Docker 29.9.2，`mysql:8.4` 镜像为 MySQL Community Server **8.4.13**（`mysql@sha256:a0225d1ea6631c8bc2385dc4c2faba17bbf1834ecf369e1659a9a382bd8d5dd7`）。
- **无改写快照**：`git archive b33b0be` 生成快照解压至 VM `/home/wwp/equipops-round5`，未做任何测试源码修改或适配；执行 `/opt/maven/bin/mvn -B test`（依赖仓库已预热）。
- **结果**：`tests 367 / failures 0 / errors 0 / skipped 0`，**61 个测试类**，`BUILD SUCCESS`，总耗时 **6:48**。
- **测试层级实证分类**：
  - 真实 MySQL / Testcontainers：**16 个测试类 / 80 用例**全部通过（类及用例数：`CoreDatabaseIntegrationTest` 6、`PauseBaselineMigrationUpgradeTest` 7、`PauseBaselineFallbackMySqlIntegrationTest` 1、`LegacyFutureDowntimeUpgradeMySqlIntegrationTest` 1、`AuthMySqlIntegrationTest` 4、`CatalogMySqlIntegrationTest` 3、`ManualReportMySqlIntegrationTest` 5、`AlarmIntakeMySqlIntegrationTest` 7、`SafetyPermitMySqlIntegrationTest` 3、`SparePartsMySqlIntegrationTest` 12、`WorkOrderAcceptanceMySqlIntegrationTest` 4、`WorkOrderCancelMySqlIntegrationTest` 8、`WorkOrderDispatchAcceptMySqlIntegrationTest` 3、`WorkOrderProgressMySqlIntegrationTest` 8、`WorkOrderQueryMySqlIntegrationTest` 2、`IdempotencyMySqlIntegrationTest` 6）。
  - 内存仓储 HTTP / 过滤器测试：**18 个测试类 / 157 用例**全部通过，包括 `ReservationConflictHttpIntegrationTest` 23、`EventTimeWindowRecheckHttpIntegrationTest` 5、`SafetyPermitHttpIntegrationTest` 9、`ApiMediaPathIntegrationTest` 3、`ApiMediaContextPathIntegrationTest` 4、`NoBodyEndpointsHttpIntegrationTest` 5、`ManualReportHttpIntegrationTest` 10 等；这些不是真实 MySQL 验证。
  - 其余单元 / 契约 / 静态测试：**27 个测试类 / 130 用例**全部通过。
- **迁移与冻结口径**：`f0f4a39..b33b0be` 未修改任何迁移文件（V1～V6 保持与 `f0f4a39` 一致）；未修改 R-01/R-02/R-03 相关实现。
- **验证限制**：`P3-01` 的 `JdbcIntakeRepository.updateEquipmentEventTimes` 只在 `active_dedup_key` 唯一键冲突 catch 分支执行；真实 MySQL 全量中并发受理经设备行锁串行化后走正常并入路径，未触发该异常分支，因此该单条 SQL 未在 MySQL 8.4.13 实库动态执行（`IntakeServiceTest` 以内存仓储模拟验证；已静态核对 `equipment_event` 三列均为 `datetime(3) not null`，与 SQL 参数列一致）。

### 16.4 结论与后续

- 关闭确认发现的 4 项 P2、3 项 P3 均已实现并有对应回归测试；验收方在 Windows static/strict 与本地 VM 未改写快照原版 Testcontainers 全量（61 类 / 367 用例 / 0 failures / 0 errors / 0 skipped）上复测通过。
- 后续（2026-12-22 更新）：GPT 已对 `b33b0be` 与本报告 §16（HEAD `2c3e214`）完成独立只读关闭确认并结论通过，详见 §17；四轮审计闭环完成，解除此前等待 GPT 关闭确认的限制。

## 17. 第五轮独立只读关闭确认通过（2026-12-22，基于 `2c3e214`）

GPT 对 `f0f4a39..2c3e214` 的提交差异、生产源码、回归测试、依赖源码及现有 Surefire 报告做独立只读关闭确认，结论为**通过**：

- 本轮 7 项（4 项 P2、3 项 P3）全部关闭：Accept 原始语法严格校验、`repair-record` PUT 路由与 OpenAPI 18/18 自动一致性、预占缺失快照与幂等冲突优先级、无 body 零字节屏蔽 Content-Type（24 组组合）、唯一键冲突分支单套时间、V4 重复发料审计区分度、验收证据分类纠正。
- 历轮遗留全部关闭：第四轮 9/9、第三轮 11/11 达到关闭条件（含此前仍部分关闭的第四轮 4 项与第三轮遗留 3 项）；未发现新的 P0～P3 问题。
- 独立复核证据：`git diff --check f0f4a39..2c3e214` 通过；context-check 233 INDEX + 28 AGENTS + 6 Context Pack；contract-check 36 operations / 20 idempotent writes / 4 role projections / 27 error codes；Controller 与 OpenAPI 36/36、JSON 请求体过滤器与 OpenAPI 18/18、全部写路由与过滤器登记 22/22 一致。
- 测试层级与计数核对一致：第四轮基线 61 类 / 358 用例（16 类 80 MySQL + 18 类 150 内存 HTTP + 27 类 128 其他），第五轮 61 类 / 367 用例（16 类 80 MySQL + 18 类 157 内存 HTTP + 27 类 130 其他）；本机第五轮 287 通过、80 跳过；验收方 VM 原版 Testcontainers 全量 367/0/0/0 见 §16.3。
- 冻结契约未变：V1～V6 迁移目录 Git tree 在基线、修复提交、当前 HEAD 均为 `beb4b88cc852d9bd8985b0ca0c3ed222ca281146`，OpenAPI 未修改；R-01/R-02/R-03 保持冻结规则。
- 保留限制与披露：GPT 本轮未重新执行 VM 或 Maven 测试（采用 §16.3 验收方 VM 证据）；`JdbcIntakeRepository.updateEquipmentEventTimes` 唯一键冲突分支仍缺真实 MySQL 动态执行证据，仅内存模拟单测与静态核对（§16.3 已如实披露）；本机契约测试 XML 未记录 `contract.strict=true`，但 18/18 新增断言不依赖该开关且独立全量比对 36 个 operation 一致，不影响关闭结论。

**最终裁定：四轮独立审计闭环完成；第四轮 9/9、第三轮 11/11 关闭，无新增 P0～P3；验收结论通过，可解除不推送、不结项限制。**
