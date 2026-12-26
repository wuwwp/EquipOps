# EquipOps 测试设计（一期 v14）

> **归档快照（不随代码更新）**：本文为历史设计/报告，仅用于追溯；当前实现口径见 [docs/INDEX.md](../../INDEX.md) 中的现行文档。


> 配套：[设计基线](../../design.md)、[领域数据模型](../../domain-model.md)、[角色权限矩阵](../../permissions.md)、[API 契约](../../api.md)、[SLA、通知与报表口径](../../operations-rules.md)。
> 覆盖：C-01 同一被派维修工并发 + C-01b 越权 404；C-19 取消并发发料；C-20 复核并发；E2E-01 固定 `SP-OIL-001` 发料 1 的最终库存；安全许可 version=0 初始/重置；取消保留暂停快照；登录第 5/6 次边界；Agent 复核状态机/重开（`new_agent_run_id` 补证据）/并发；Python 前置 allowlist 门禁、`excerpt_hash` 完整性、`index_version` 版本锁；事件时间窗口；附件五态对账；契约/恢复/前端/安全/非功能测试（§11，合并前门槛）。**第一阶段范围注记（2026-12-22）**：本文保留 v14 全量产品测试基线；第一阶段已执行范围为第一阶段核心闭环（C-01、C-01b、C-02~C-19、E2E-01~05、A-01、哈希向量与权限/幂等/库存/停机/停表基线等）；附件、转单、C-20、SLA/通知/报表等仍属后续阶段；Agent/RAG 与 50 题评测已在第三阶段实施并完成（当前 v3 70 题结果见文末与 [ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §33–§35）。实际证据与测试层级边界见 §9 及验收报告。**第二阶段注记（2026-12-23）**：当前步骤三项业务修正回归见 §6.16；工业数据接入与实时推送见 §6.17；后端全量 413 用例（本机 Windows 84 个真实 MySQL 用例跳过，VM MySQL 8.4 全量 413/0/0/0），前端 Vitest 27 用例，Playwright 真实后端 E2E 3/3，并完成 Mosquitto + Python 模拟器 + 后端 + Chrome 真实链路验证。**第三阶段只读 AI MVP 注记（2026-12-23）**：实现与测试范围见 [ai-assistant.md](../../ai-assistant.md) §5/§9 及本文件末尾「第三阶段只读 AI MVP 测试记录」；MVP 不包含 `agent_review` 复核队列/C-20/通知，测试覆盖 Python 检索与输出校验、FastAPI 鉴权/422、Java 脱敏/allowlist 二次校验/快照过期/幂等边界、前端只读卡片与 Compose `agent`/`rag-index`。**Docker Compose 部署验收（2026-12-23）**：见 §6.18；VM Docker 29.9.2 + Compose v5.6.1 干净启动、命名卷持久化、Nginx 安全头/转发头脱敏、WS 告警恢复、Chrome console 无错误与容器化 E2E 3/3。**2026-12-24 当前基线注记（2026-12-25 更新）**：下文各日期小节中的用例数为当时快照；当前累计 Python unittest **51 项**、前端 Vitest 5 文件 **27 项**、后端本机全量 **434 tests / 0 failures / 0 errors / 84 skipped**（无 Docker 的 MySQL 用例跳过）。VM 真实 MySQL 8.4 严格全量历史基线为 **422/0/0/0**，后续已完成真实模型 v3 70 题（可答金标 60/60、留出不可答干净拒答 10/10、P50 5.384s/P95 8.431s）、真实 VM 故障注入与连接失败修复复验（run #18/#22/#23 等）、20 条人工语义对齐（v3 严格一致 12/20、可用口径 18/20；2026-12-25 runtime 同 20 题复核严格 14/20、可用 18/20，见 [ai-semantic-alignment-2026-12-24.md](../reports/ai-semantic-alignment-2026-12-24.md) §7）、15 道语料外难负例 15/15 安全拒答（15 次裁判/0 生成）与 run #24/#26 备件建议审计（2/1 条、0 丢弃、引用完整）以及 2026-12-25 生成端模型切换/生成降级真实冒烟（run #24）、真实强制生成降级注入（run #26）与按线上配置复跑 70 题（60/60 + 10/10、0 无效/0 降级、P50 5.615s/P95 8.529s，见设计文档 §38）；2026-12-25 全项目 Playwright E2E 扩展为 7 个 spec / 25 用例，并在 VM 干净库全量 25/25 通过（见 §13）。

## 1. 测试对象分开命名

| 测试对象 | 数量（一期） | 存哪 | 用途 |
|---|---:|---|---|
| 规则测试 | 按用例数 | JUnit | 状态机、并发、库存、安全、权限、SLA、通知、报表、幂等、登录、Agent 状态映射 |
| 端到端场景 | 5 + 1 个待审批测试 | 集成测试/脚本 | 正常、缺备件、返工、重复告警、LOTO 阻断；待审批单独测 |
| 金标工单 `golden_work_orders` | 10（第十轮由 20 裁剪） | JSONL/DB fixture | 标准结论、状态、库存、审计、通知（进入实现前编写） |
| RAG 评测问题 `rag_eval_questions` | 50（约 80% 中文） | JSONL | 只测 `confirmed + external_ok` 语料的 AI 引用 |
| 本地手册检索测试 | 单独 | JSONL/测试 | 测 `local_only` 手册的本地检索/展示，不计入 AI 引用正确率 |
| 合成工单 | 二期 100 | JSONL | 增强评测 |

> **测试层级与真实 MySQL 边界（第五轮 P3-03）**：
> - **真实 MySQL / Testcontainers 用例**：仅指使用 `@Testcontainers` + `MySQLContainer("mysql:8.4")` 的 16 个测试类（`CoreDatabaseIntegrationTest`、`PauseBaselineMigrationUpgradeTest`、`AuthMySqlIntegrationTest`、`CatalogMySqlIntegrationTest`、`WorkOrderDispatchAcceptMySqlIntegrationTest`、`WorkOrderQueryMySqlIntegrationTest`、`SafetyPermitMySqlIntegrationTest`、`WorkOrderProgressMySqlIntegrationTest`、`WorkOrderAcceptanceMySqlIntegrationTest`、`WorkOrderCancelMySqlIntegrationTest`、`ManualReportMySqlIntegrationTest`、`AlarmIntakeMySqlIntegrationTest`、`SparePartsMySqlIntegrationTest`、`IdempotencyMySqlIntegrationTest`、`PauseBaselineFallbackMySqlIntegrationTest`、`LegacyFutureDowntimeUpgradeMySqlIntegrationTest`）。只有这些用例的结果能作为真实 MySQL 验证；本机无 Docker 时按 `disabledWithoutDocker` 跳过，需在带 Docker 的 Linux VM 或云 MySQL 环境执行。
> - **内存 HTTP 集成测试**：`*HttpIntegrationTest`（如 `ManualReportHttpIntegrationTest`、`NoBodyEndpointsHttpIntegrationTest`、`ApiMediaPathIntegrationTest`、`ApiMediaContextPathIntegrationTest`、`ReservationConflictHttpIntegrationTest`、`WorkOrderProgressHttpIntegrationTest` 等）使用 `@SpringBootTest(RANDOM_PORT)` + `InMemory*` 仓储 + `TestTransactionRunner`，验证过滤器、HTTP 语义、控制器/服务编排、幂等与并发快照规则；它们**不是真实 MySQL 验证**，不得表述为 MySQL 实库通过。
> - **单元测试**：不启动容器或数据库的 JUnit 用例（如 `IntakeServiceTest`、`IdempotencyRequestTest`、`StockLimitUnitTest` 等）。

## 2. 测试用例模板

每条测试必须包含：测试编号、初始数据（设备编号、工单、库存、角色、时间点）、操作人、请求头（`Idempotency-Key`；安全许可为 `expected_version`；开工/恢复为 `expected_permit_version`）、请求参数、预期 HTTP 结果与错误码、预期工单/安全许可/停机/设备状态、预期库存（现有/预占/可用/已发料/已退库/已释放）、预期审计日志、预期通知、清理方式。E2E 写死设备编号、备件数量、时间点和最终库存。

## 3. 时钟注入

- 业务代码使用 `Clock` 抽象；测试注入固定时钟。
- 300 秒去重、SLA 80% 提醒、超时升级、幂等租约到期用 `TestClock` 快进。
- Python 评测固定随机种子、模型温度 0；记录模型名/版本、提示词哈希、语料版本/索引版本、评测脚本版本、依赖版本、Docker 镜像 digest。

## 4. 并发测试（唯一预期）

| 编号 | 场景 | 并发 | 唯一预期 |
|---|---|---|---|
| C-01 | **同一被派维修工**同时对同一张“已派单”工单发 10 个接单请求（不同幂等 key） | 10 | 1 个 200 成功；9 个 409 `INVALID_TRANSITION`（工单已非 `assigned`）；最终 `accepted`，`assigned_to` 唯一 |
| C-01b | 非被派维修工（另一维修工）调用同一张“已派单”工单的 `/accept`（另一个 key） | 1 | 404（不在其数据范围；不是 409/403）；工单仍 `assigned` 且 `assigned_to` 不变 |
| C-02 | 10 个请求同时预占仅剩 1 件的备件（不同幂等 key） | 10 | 1 个 201 成功；9 个 409；`reserved=1`、`available=0`、`on_hand=1` |
| C-03 | 两个请求同时发料同一预占（数量都 ≤ 剩余；首次预占快照在静态校验后、幂等 claim 前固化，阻塞在 claim/业务锁与 1205/1213 重试期间另一请求先提交时仍唯一成功） | 2 | 1 个成功；另 1 个 409；`reserved_quantity` 不为负；`stock_movement` 只有 1 条 issue 成功记录 |
| C-04 | 同一设备同故障 10 个并发告警（不同 `source_event_id`，300 秒内） | 10 | 只建 1 张开放工单：首个 201，其余 9 个 200 返回原工单；`work_order_source_event` 有 10 行关联（唯一 `(source_type, source_event_id)`） |
| C-04b | 同一 `(source_type, source_event_id)` 重复到达 10 次（同 payload_hash） | 10 | 只建 1 张工单、1 行来源事件；重复请求返回原工单，状态码 200，`duplicate=true` |
| C-04c | 同一 `(source_type, source_event_id)` 但 payload_hash 不同 | 2 | 1 个成功；另 1 个 409 `SOURCE_EVENT_CONFLICT` |
| C-05 | 10 个并发发料导致库存为负 | 10 | 不允许负数；条件更新失败返回 409 |
| C-06 | 10 个并发请求创建同设备同故障工单（不同幂等 key） | 10 | 只建 1 张开放工单：首个 201，其余 9 个 200 返回原工单；无重复建单 |
| C-07 | 原工单完成后，同设备同故障再次创建 | 1 | 201 新建成功（`active_dedup_key` 已释放） |
| C-08 | 原工单取消后，同设备同故障再次创建 | 1 | 201 新建成功（`active_dedup_key` 已释放） |
| C-09 | 同故障超过 300 秒，或 `occurred_at` 早于 `work_order.created_at`，但原单仍开放 | 2 | 均 200 并入原工单，不新建；来源事件增加一行且 `dedup_review_status=pending`、`dedup_review_reason=over_300s` |
| C-10 | 两个主管/维修工并发操作同一安全许可版本（同 `expected_version`） | 2 | 1 个成功生成 version+1；另 1 个 409 `PERMIT_VERSION_CONFLICT`；不允许丢审批 |
| C-11 | 同一 `Idempotency-Key` 并发 10 次 `POST /api/spare-parts/{id}/receive`（+1） | 10 | 最多 1 个成功处理；其余 409 `IDEMPOTENCY_IN_PROGRESS` 或回放同一响应；`on_hand` 只增加 1 次 |
| C-12 | 10 个并发 `POST .../close`（无活跃预占） | 10 | 1 个 200；其余 409（状态已是 completed）或幂等回放（同 key）；状态只迁移一次 |
| C-13 | 许可审批/重新确认（把版本从 RELEASE 改为 HOLD 或重置）与 `/start`（带旧 `expected_permit_version`）并发 | 2 | 两者串行（先锁工单行者先行），**分支断言（错误码唯一）**：① 许可更新先提交 → 工单仍为 `accepted`/`returned`，最新许可为新版本且非 RELEASE，`/start` 带的旧版本与最新版本不一致 → **409 `PERMIT_VERSION_CONFLICT`**（未进入 `in_progress`）；② `/start` 先提交 → 工单为 `in_progress`，最新许可仍是原 `RELEASE` 版本，许可更新返回 409 `INVALID_TRANSITION`（已不在 accepted/returned）。只有“版本一致但结果非 RELEASE”才断言 `SAFETY_PERMIT_NOT_RELEASED`（单独用例覆盖）。两种结果均不存在“`in_progress` 且最新许可非 RELEASE”的状态 |
| C-14 | 10 个不同幂等 key 并发 `receive` 各 +1 | 10 | 10 个 200；`on_hand += 10`，流水 10 条，无丢更新 |
| C-15 | 同一预占（部分发料剩余 1）并发 `issue 1` 与 `release` | 2 | 1 个成功、另 1 个 409；不会同时发料又释放同一剩余；`reserved` 不为负、预占剩余为 0 |
| C-16 | 同一预占 `issued_quantity=1` 并发 2 次 `return 1` | 2 | 1 个 200（状态 `returned`）；另 1 个 409 `RETURN_EXCEEDED`；`returned_quantity` 不超过 `issued_quantity`，`on_hand` 只加回 1 |
| C-17 | 同一设备两个不同故障并发报修且 `is_downtime=true` | 2 | 只创建 1 条活跃 `downtime`（`active_equipment_id` 唯一）；先拿设备锁者为 `primary`，另一工单为 `linked`（唯一 active primary）；`started_at` 取两者最早 `occurred_at`；无重复停机 |
| C-18 | 同一设备并发“取消 primary 工单”与“新建 linked 工单” | 2 | 设备行锁串行；**停机活跃工单定义 = 状态不在 `pending_close`/`completed`/`cancelled`**：最终若有活跃工单则恰有 1 条 primary（最早活跃 linked 被提升），若无活跃工单则停机在事件时间结束（`ended_at`=取消时间）、设备 `running`，无两条 primary |
| C-19 | 并发 `POST /api/work-orders/{id}/cancel`（`accepted` 工单，带部分发料预占）与 `POST /api/reservations/{id}/issue`（对同一预占） | 2 | 按条件前缀锁顺序（`equipment → work_order → spare_part → reservation`，`/cancel` 无条件先锁设备）串行：若 cancel 先成功，预占已被释放+自动退库（状态 `returned`/`released`），后续 issue 返回 409；若 issue 先成功，cancel 释放剩余并把新发料部分自动退库；最终工单 `cancelled`（记录 `cancel_reason`）、无 `active`/`partially_issued` 预占、无未退发料、`on_hand`/`returned` 与流水一致、库存不变量成立 |
| C-20 | 两个维修主管（不同幂等 key）并发调用 `POST /api/agent-reviews/{id}/review`，同一 `expected_version`、同一 `pending` 复核单 | 2 | 1 个 200 成功（`version+1`，写一条 `agent_review_history`）；另 1 个 409 `REVIEW_VERSION_CONFLICT`；`agent_review` 最终只有一次状态变化；不存在两个成功或历史两条并发决策 |

实现：MySQL `active_dedup_key`、`qr_token.active_equipment_id`、`downtime.active_equipment_id`、`downtime_work_order.active_primary_downtime_id`、`work_order_transfer.active_pending_work_order_id` 生成列唯一索引；**条件前缀加锁顺序**：凡会写 `equipment.status` 或停机关联的路径（建单/告警处理、`/start`、`/continue-repair`、`/pause`、`/submit-acceptance`、`/acceptance` 的 passed 分支、`/cancel`）`equipment → work_order（多张按 id 升序） → spare_part(id 升序) → spare_part_reservation(id 升序)`，其中 `/cancel` 无条件先锁设备；不涉及设备的库存路径 `work_order → spare_part(id 升序) → spare_part_reservation(id 升序)`；`receive` 只锁备件行；安全许可提交/审批及不写 `equipment`/`downtime` 的纯工单迁移只锁 `work_order`；库存条件更新；安全许可 `where version = ?`；`READ COMMITTED`。

## 5. 端到端场景（固定数据）

固定：设备 `CP-01-001`（空压机，A 类，动力车间）、设备 `CP-01-002`（空压机，C 类，动力车间）；备件 `SP-OIL-001`（现有 3、安全库存 2；**由 seed 通过 1 条 `receive=3` 流水建立，note="期初库存"**）、`SP-FILTER-001`（现有 0、安全库存 2；无流水）；时间 2026-12-17 09:00 起（时钟可快进）。期初库存不直接写 `spare_part.on_hand`，因此 `on_hand = Σreceive - Σissue + Σreturn` 始终成立。

| 编号 | 场景 | 最终状态 | 库存（最终） | 停机/设备 | 审计/通知 |
|---|---|---|---|---|---|
| E2E-01 | 正常维修：告警 → 建单 → 派单 → 接单 → 安全确认（A 类完整，主管批准审批项）→ `/start`（带 `expected_permit_version`）→ 维修中预占 `SP-OIL-001` 1 个 → 备件员发料 1 个 → 填写维修记录 → 提交验收 → 操作工通过 → 主管关单 | `completed` | `SP-OIL-001`：初始 `on_hand=3`（seed receive=3）、reserved=0；预占 1 → reserved=1、available=2、on_hand=3；发料 1 → **on_hand=2、reserved=0、available=2、issued=1、returned=0**；预占 `quantity=1, issued_quantity=1, released_quantity=0, returned_quantity=0, status=issued` | 操作工验收通过后停机结束、设备 `running` | 全链路状态历史；`stock_movement` 含 seed receive(3) 与 issue(1)；通知维修工/主管/操作工按口径；审计完整 |
| E2E-02 | **已接单缺备件 → 暂停 → 首次进入维修中**：安全许可 RELEASE 后申请预占 `SP-FILTER-001` 1 个 → 409 `INSUFFICIENT_STOCK`（不写预占）→ 工单 `accepted → paused(waiting_parts)`（暂停时最新许可已是 RELEASE）→ 备件员 `receive` 2 → 维修工重新预占 1 个（201）→ 备件员发料 1 → 维修工 `/continue-repair`（带 `expected_permit_version` = 当前 RELEASE 版本）→ `in_progress`（创建第 1 个周期 `cycle_no=1`）→ 完成 | `paused` → `in_progress` → `completed` | `SP-FILTER-001`：`on_hand=1`、`reserved=0`、`available=1`、`issued=1`、`returned=0`；预占 `issued_quantity=1`、`released_quantity=0`、状态 `issued` | 暂停不结束停机；验收通过后结束 | 暂停原因 `waiting_parts`；`receive`/预占/发料流水各一条；SLA 暂停停表；第 1 个 `repair_cycle` 在首次进入维修中时创建；通知备件员+主管 |
| E2E-03 | 验收返工：验收不通过（填返工原因）→ `returned` 且安全许可自动新版本 HOLD → 维修工重新提交安全确认 → 主管重新批准审批项 → `/start`（带新 `expected_permit_version`）→ 新周期 `is_rework=true` → 填写新周期维修记录 → 再提交验收 → 操作工通过 → 主管关单 | `returned` → `in_progress` → `pending_acceptance` → `pending_close` → `completed` | 无额外扣减 | 继续；重新开工后设备 `maintenance` | 返工周期 `is_rework=true`、`cycle_no=2`；返工次数=1；解决 SLA 仍按首次待验收计算；许可版本历史保留 |
| E2E-04 | 重复告警：同设备同故障 2 个来源事件（300 秒内，不同事件 ID） | 1 张开放工单；2 个来源事件关联（`dedup_review_status=none`） | 不变 | 不重复开始停机；第二张工单不建 | 告警去重审计；第二个事件返回 200 并入 |
| E2E-05 | **LOTO 阻断**：安全确认 `loto=false` → HOLD（版本 1）→ `/start`（`expected_permit_version=1`）→ 409 `SAFETY_PERMIT_NOT_RELEASED`；补齐 LOTO 重新提交（expected_version=1）→ 新版本（A 类仍需主管批准审批项）→ 主管全部批准 → RELEASE（版本 3）→ `/start`（`expected_permit_version=3`）成功 | `accepted` → `in_progress` | 不变 | 进入 `in_progress` 后设备 `maintenance`（若有停机） | 阻断项/每版评估/提交人/审批人/时间记录；失败尝试写审计 |
| A-01 | **安全待审批（单独测试，不计入 5 E2E）**：阻断项全过 + 审批项未批 → `APPROVAL_REQUIRED`（版本 1）→ 主管批准两项 → RELEASE（版本 2）→ `/start`（`expected_permit_version=2`）成功；另测主管拒绝一项 → `APPROVAL_REQUIRED` + 拒绝原因 → `/start` 409 `SAFETY_PERMIT_NOT_RELEASED` → 维修工修改确认（审批项重置 pending）→ 主管重新批准 → RELEASE → 开工成功 | `accepted` + `APPROVAL_REQUIRED` → `accepted` + `RELEASE` → `in_progress` | 不变 | 不变 | 审批/拒绝/新版本记录；通知 `safety_approval_required` / `safety_approval_result` |

## 6. 业务规则测试（补充）

### 6.1 状态机、维修周期与返工
- `accepted → paused → continue-repair`：暂停前无 `repair_cycle`；恢复时创建 `cycle_no=1`、`is_rework=false`。
- `in_progress → paused → continue-repair`：同一周期继续，`pause_seconds` 增加（等于暂停区间秒数），`cycle_no` 不变、无新周期。
- `accepted → in_progress`（`/start`）：创建 `cycle_no=1`、`is_rework=false`。
- `pending_acceptance → returned`（验收不通过）：同事务生成新许可版本（检查项全部 `pending`、HOLD）；`returned → in_progress` 通过 `/start` 且 `expected_permit_version` = 新 RELEASE 版本；创建 `cycle_no = 最大+1`、`is_rework=true`、`pause_seconds=0`；未重新安全确认（无新 RELEASE）时 `/start` 409 `SAFETY_PERMIT_NOT_RELEASED`。
- **周期时间断言**：周期 1 的 `started_at` = 首次进入维修中的时间；返工周期 2 的 `started_at` = 返工点 `/start` 的时间（晚于周期 1 的 `ended_at`，不是工单第一次开工时间）；各自 `ended_at` 为各自进入待验收的时间；MTTR 分别按各自 `started_at/ended_at/pause_seconds` 计算。
- 暂停中取消（仅无任何维修周期，即 `accepted → paused` 情形）：同一事务闭合打开的 `work_order_pause`：`ended_at`=操作时间、`duration_seconds`=区间秒数、工单 `pause_ended_at`=操作时间，**且保留最近一次暂停快照（不清空 `pause_reason`/`pause_note`/`pause_started_at`/`paused_from_status`）**；取消仅限无周期，不存在 `repair_cycle.pause_seconds` 累加；无未闭合暂停区间残留；审计记录含闭合动作；`in_progress → paused`（有周期）不可取消 → 409 `INVALID_TRANSITION`。
- 进入 `pending_acceptance` 结束周期（`ended_at`=该次进入 `pending_acceptance` 的时间；周期无其他结束原因，`repair_cycle` 不设 `end_reason` 字段）。
- 非法迁移全部 409：如 `assigned → in_progress`、`pending_acceptance → completed`、`completed → in_progress`、`cancelled → accepted`。
- 取消：仅 `pending_dispatch`/`assigned`/`accepted`，或 `paused` 且无任何维修周期；`in_progress` 后不可取消（409）。
- `/pause`：`reason` 只接受 `waiting_parts`；其他值 400；`note` 可选 ≤200 字（超长 400），落库 `work_order_pause.note` + 工单 `pause_note` 并进审计；`paused` 时再暂停 409；**从 `accepted` 暂停时最新许可非 RELEASE → 409 `SAFETY_PERMIT_NOT_RELEASED`**；`in_progress` 暂停不要求再验许可版本。
- `/continue-repair`：body 必填 `expected_permit_version`；版本不一致 409 `PERMIT_VERSION_CONFLICT`；一致但结果非 RELEASE → 409 `SAFETY_PERMIT_NOT_RELEASED`；`RELEASE` 但自本次 `pause_started_at` 以来无 `issue` 流水 → 409 `CONTINUE_CONDITION_NOT_MET`；暂停期间补货 `receive` 不自动恢复。
- **暂停发料基线（F-01，第二轮审计）**：`/pause` 在工单行锁内写入 `work_order_pause.issue_baseline_movement_id`（该工单最大 `issue` 流水 ID，无流水 0；V3 对历史暂停回填）；`/continue-repair` 仅在当前最大 issue 流水 ID > 基线时通过；同秒/乱序 `created_at` 但基线后的新发料可通过，基线前发料不通过。
- `/start` 与 `/continue-repair` 缺 `expected_permit_version` → 400。

### 6.2 安全许可
- **初始版本/检查项来源（version=0 语义）**：刚进入 `accepted` 的工单 `GET safety-permits` 返回 `latest_version=0` 且无行（数据库不存 version=0）；首次提交确认带 `expected_version=0` 生成 `version=1`；A/B 类按设备等级生成 5 阻断 + 2 审批项，C 类只生成 `loto`，**不复制上一版本**；主管在 `latest_version=0` 时审批 → 409 `PERMIT_VERSION_CONFLICT`。
- 转单批准/验收不通过时许可重置：从未有许可记录（latest=0）→ 生成 `version=1`；已有版本 → `latest+1`；检查项按当前设备等级生成后全部 `pending`、`result=HOLD`。
- C 类（`CP-01-002`）：`risk_level=simplified`，只有 `loto` 一项；满足即 RELEASE，无需审批；修改 `loto=false` → HOLD。
- A/B 类：`risk_level=full`，5 阻断项 + 2 审批项；阻断任一项不满足 → HOLD；阻断全过但审批项 pending/rejected → APPROVAL_REQUIRED；全部 approved → RELEASE。
- 仅 `accepted`/`returned` 可提交安全确认/审批；在 `in_progress`/`paused`/`pending_acceptance` 等状态提交 → 409 `INVALID_TRANSITION`。
- 每次提交/审批生成新版本（version 单调递增），历史版本可查；每项检查记录 `submitted_by/at`（阻断项）与 `reviewed_by/at/review_comment`（审批项）。
- 维修工重新提交确认后审批项重置为 `pending`；主管只改被决策的审批项。
- `expected_version` 不匹配 → 409 `PERMIT_VERSION_CONFLICT`（C-10）。
- 请求校验（P1-07）：维修工提交 `checks` 必须严格等于设备等级要求集合（A/B 5 个阻断项，C 仅 `loto`），未知/重复/缺失 `check_code` → 400 `VALIDATION_ERROR`；主管审批 `decisions` 必须非空、仅针对最新版本 `pending` 审批项，不得含阻断项/未知/重复 code，否则 400 `VALIDATION_ERROR`；C 类设备（无审批项）调用审批 → 409 `INVALID_TRANSITION`；A/B 类设备缺项或多余项同样 400。
- 转单批准 → 新许可版本（检查项清空、HOLD）；验收不通过 → 新许可版本（HOLD）。
- 许可更新与 `/start`/`/continue-repair` 并发按 C-13 断言。

### 6.3 重复工单、故障类型与疑似重复
- 故障类型字段：`fault_type_code` 标准码用于 `dedup_key`、去重、报表分组、接口过滤；`source_fault_code`/`equipment_event.payload.alarm_code` 是原始码（如 E057），只展示追溯。
- `fault_type` 别名映射：`E057`/高温/排气温度高 → `overheat`；E057 告警建单后 `work_order.fault_type_code=overheat`、`source_fault_code=E057`。
- 映射不到 → 400 `FAULT_TYPE_UNKNOWN`；自由文本命中多个故障类型且未给 `fault_type_code` → 400 `FAULT_TYPE_AMBIGUOUS`（带候选 code）；两种情况不落库、不建单、不写来源事件。
- 同一设备可同时有不同 `fault_type_code` 的开放工单；同 code 才去重；不同 code 各自独立。
- 内容冲突：已给 `fault_type_code=overheat` 且存在同 code 开放工单，但 `description`/`raw_fault_text` 命中“漏油”等另一个故障别名 → 仍并入 overheat 原单，`dedup_review_status=pending`、`dedup_review_reason=content_conflict`。
- 超过 300 秒或早于 `work_order.created_at` → 仍并入 + `pending` + `over_300s`（C-09）。
- 主管裁决 `resolved_merged` / `resolved_separate`：`comment` 必填（缺失/空 → 400），写 `reviewed_by/at/review_comment` + 审计；`resolved_separate` 表示经核实不属于原工单故障/非重复：**不自动建单、不迁移来源事件**（来源事件仍挂原工单），文案与响应 `definition`/界面一致（“判定为不同问题 ≠ 自动建单，需按正确 `fault_type_code` 由报修人重新报修；不同 code 可立即新建，同 code 仍须等原单进入 `pending_close`/完成/取消后新建”）；对同一来源事件重复裁决 409；非 pending 状态裁决 409。
- **事件时间窗口（P0-06）**：告警 `occurred_at` 必填、人工报修缺省 `now`，入参带偏移 ISO-8601 服务端转 UTC；合法窗口 `[now-24h, now+5min]`，越界 → 400 `EVENT_TIME_OUT_OF_RANGE` 且不落库（无 `equipment_event`/`work_order_source_event`/工单/停机/审计）；边界值（恰好 `now-24h`、`now+5min`）允许。
- 来源事件同 ID 不同 hash → 409（C-04c）。
- 受控值/FK 约束：`work_order.fault_type_code` 指向不存在 `fault_type.code` 被数据库 FK 拒绝（应用层 400 `FAULT_TYPE_UNKNOWN`）；`equipment_type` 仅允许规范值 `air_compressor`（check 拒绝其他值）；`user.workshop`/`equipment.workshop` 指向不存在 `workshop.code` 被数据库 FK 拒绝；`qr_token.active_equipment_id` 唯一索引拒绝同设备第二个 active token，换码后旧 token 扫码 404。

### 6.4 备件、库存不变量与并发
- 所有数量参数 ≤ 0 → 400（receive/issue/return/reserve/release 不适用 qty）。
- 预占：仅工单状态 `accepted`/`in_progress`/`paused`/`returned` 允许；`pending_dispatch`/`assigned`/`pending_acceptance`/`pending_close`/`completed`/`cancelled` 预占 → 409 `INVALID_TRANSITION`；`available >= qty` 成功（不扣 `on_hand`）；可用不足 409 且不写记录。
- 部分发料（`partially_issued`，剩余仍预占）；全部发料（`issued`）；超剩余或超库存 409。
- 退库：
  - 仅 `issued`/`partially_issued`/`released` 且 `issued_quantity > 0` 可退；`active` 退库 409；
  - `qty <= issued_quantity - returned_quantity` 且备件 `returned_quantity + qty <= issued_quantity`，超额 409 `RETURN_EXCEEDED`；
  - 部分退：保持原状态、累加 `returned_quantity`；全部已发料退回 → 预占 `returned`；
  - 先部分发料 1、释放剩余 1（状态 `released`）、再退 1 → 状态 `returned`，`on_hand` 回到初始，`returned_quantity=1`（`released → returned` 路径）。
- 释放：主管释放剩余 → `reserved -= 剩余`、`released_quantity += 剩余`、状态 `released`；已发料部分不可释放；再次释放 409。
- 补货 `receive`：`on_hand += qty`、一条流水、审计；同 key 重复请求不重复增加（C-11）；不同 key 并发累加正确（C-14）。
- **取消工单（同一事务自动闭环，覆盖全部预占状态）**：锁顺序按条件前缀（**`/cancel` 无条件先 `equipment`** → `work_order → spare_part → reservation`，**不是**先预占后备件）；对该工单**全部**预占行（`active`/`partially_issued`/`issued`/`released`）：先释放剩余（若有；`reserved -= 剩余`、`released_quantity += 剩余`），再对 `issued_quantity - returned_quantity` 自动生成一条 `return` 流水并更新备件（`on_hand +=`、`returned +=`）与预占 `returned_quantity`；最终有发料则预占 `returned`，无发料则 `released`；不残留 `active/partially_issued` 或未退发料。
  - 用例 A（部分发料）：部分发料 1（预占 2）后取消 → 释放剩余 1、自动退 1；最终 `on_hand` 回到初始、`reserved -= 1`、预占 `released_quantity=1`、`issued_quantity=1`、`returned_quantity=1`、状态 `returned`；库存流水含 1 条 `return`。
  - 用例 B（`issued` 预占）：预占 1 全部发料（状态 `issued`，未退）后取消 → 自动退 1、`on_hand` 加回、预占 `returned_quantity=1`、状态 `returned`，流水含 1 条 `return`。
  - 用例 C（`released` 仍有已发料未退）：部分发料 1（预占 2）→ 释放剩余 1（状态 `released`，`issued=1,released=1,returned=0`）→ 取消 → 自动退已发料 1 → 状态 `returned`，`on_hand` 回到初始，流水含 1 条 `return`；`released` 状态不再残留未退发料。
  - 用例 D（`paused` 无周期中取消）：同时断言打开的暂停区间被闭合、`duration_seconds` 正确、工单保留最近一次暂停快照；不存在打开的 `repair_cycle`。
- 关单：仅存在 `active`/`partially_issued`（未发剩余预占）→ 409 `ACTIVE_RESERVATION_ON_CLOSE`；`issued`/`released` 中已发未退部分视为已消耗，关单不强制退库、不自动退库（仍允许自愿退库）；释放/发料/退库后可关；并发关单/发料/释放按锁顺序串行（C-12 等）。
- 数据库 check 约束测试：直接 SQL 插入 `returned_quantity > issued_quantity` 或 `issued + released > quantity` 被数据库拒绝。
- **第二轮审计库存回归（F-04/F-05/F-06/F-07/R-03）**：
  - 并发同一预占部分发料/退库/释放：一成功一 409，只生成一条流水；锁前快照被并发修改后操作返回对应 409（`RESERVATION_EXCEEDED`/`RETURN_EXCEEDED`/`INVALID_TRANSITION`）。
  - 取消选择开放预占的 SQL 只锁预占行（`FOR UPDATE OF r`），不锁 `returned` 预占对应备件；取消组内备件行锁标记不被快照覆盖（真实 MySQL 锁测试/故障注入覆盖）。
  - V3 后 `spare_part` 累计列为 `DECIMAL(20,2)`、`available_quantity` 重建正确；累计值达 `999999999999999999.99` 后继续入库/预占/发料/退库返回 409 `STOCK_LIMIT_EXCEEDED` 且全事务回滚、库存不变量保持；单笔 `DECIMAL(12,2)` 越界仍在 claim 前 400。
  - 库存/预占审计 after：库存 5 字段未被覆盖，预占字段为 `reservation_issued_quantity`、`reservation_returned_quantity`、`reservation_released_quantity`、`reservation_status`；`unit_price`/`currency` 读取 `spare_part` 主表当前值。
- **库存不变量测试（I-01 ~ I-06，每个库存测试结束都断言）**：
  - I-01 初始入库后：`on_hand = Σreceive`（seed 期初 `SP-OIL-001` 现有 3 由 1 条 `receive=3` 建立），`reserved=0`，`available=on_hand`。
  - I-02 预占后：`reserved = Σ(剩余预占)`，`available = on_hand - reserved`，`on_hand` 不变。
  - I-03 发料后：`on_hand = Σreceive - Σissue + Σreturn`，`issued_quantity = Σissue`，`reserved` 不为负。
  - I-04 退库后：`returned_quantity = Σreturn`，`on_hand` 增加对应数量。
  - I-05 释放后：`reserved` 回到不包含该预占的值，`released_quantity` 等于释放数量，状态 `released`。
  - I-06 任意混合操作后：`available = on_hand - reserved`，且 `reserved = Σ(quantity - issued_quantity - released_quantity)`（status in active/partially_issued）；全部数量字段 ≥ 0；`returned_quantity <= issued_quantity`（备件级与每个预占）。

### 6.5 维修记录、验收、附件、更正
- 维修记录：`in_progress` 时维修工 upsert；非本人或非 `in_progress` 403/409；提交验收前缺任一必填项 → 400/409。
- 提交验收后本周期维修记录不可改（409）。
- 验收：`POST /acceptance` **不接收附件**（携带 multipart/附件字段 → 415 `UNSUPPORTED_MEDIA_TYPE`，与全局媒体类型前置协商一致）；passed → `pending_close`；rejected 缺 `rework_reason` → 400；非本车间/非自己报的工单 → 404；rejected 同事务生成新许可版本 HOLD。
- **验收附件（P0-02）**：`acceptance_record` 上传仅在验收记录生成后允许——passed 进入 `pending_close` 后或 rejected 进入 `returned` 后，操作工以 `owner_type=acceptance_record`、`owner_id=本次 acceptance_record.id` 上传成功（201）；验收前或验收记录尚未生成时上传 → 400 `ATTACHMENT_OWNER_MISMATCH` 或 409；`POST /acceptance` 本身无 `owner_type=acceptance_record` 附件参数；附件幂等、失败补偿、缺失返回 409 `ATTACHMENT_NOT_AVAILABLE`、重复提交按通用附件规则。
- 附件：允许 jpeg/png/webp ≤5MB；超限/类型不符（含伪造扩展名）→ 400；每个归属对象 >5 张 → 409（上传事务先锁 `work_order` 行后计数，计数含 `pending`+`stored`、不含 `missing`；并发上传使占用达 5 张后其余请求 409）；`owner_type=report` 且 `owner_id != work_order_id` → 400 `ATTACHMENT_OWNER_MISMATCH`；`repair_record`/`acceptance_record` 的 `owner_id` 不属于该工单 → 400；越权下载 → 404；`GET /api/attachments/{id}` 不需要 `Idempotency-Key`。
- **附件 multipart 幂等与崩溃窗口**：同 `Idempotency-Key` + 同 `owner_type/owner_id` + 同文件字节（同 sha256/MIME/大小）重放 → 返回第一次响应（`Idempotent-Replay: true`），只一条 `attachment` 行、一个最终文件；同 key 换文件或换 owner → 409 `IDEMPOTENCY_KEY_CONFLICT`；租约接管后旧请求写元数据失败（`IDEMPOTENCY_OWNER_LOST`）时临时/已移动文件被清理，无孤儿；手工在最终目录放一个未被 `attachment` 引用的文件并快进 24 小时 → 清理任务删除。
  - **提交后文件缺失故障注入**：模拟事务提交成功但文件移动前进程崩溃（attachment 行 `storage_status=pending`，删除临时文件）→ 对账任务将状态置 `missing`、写 `audit_log(action='attachment.missing')` 与告警日志；同 key 重放返回 409 `ATTACHMENT_NOT_AVAILABLE`（不回放成功）；下载返回 409 `ATTACHMENT_NOT_AVAILABLE`；换新 key 重传成功。
  - **补偿成功**：`pending` 且临时文件存在 → 对账任务移动到最终路径并置 `stored`（写 `stored_at`、清 `temp_key`），之后同 key 重放正常回放、下载 200。
  - **五态对账（P1-05）**：临时文件路径含幂等记录 id/随机上传实例（不复用 `tmp/{request_hash}.part`，并发/接管不互相覆盖）；分别构造 `pending`（两者均无→保持重试）、`temp-only`（移动置 `stored`）、`final-only`（最终文件存在而状态 pending→校验大小/`sha256` 与 attachment 行一致后补记 `stored`，哈希/大小不符不置 stored 并转 `missing` 告警）、`both`（校验后清理临时文件置 `stored`）、`neither`（置 `missing` + 审计 + 告警日志）；同 key 重放/下载按状态返回回放或 409。
  - **上传/下载权限**：按 `owner_type` 矩阵（`report`/`repair_record`/`acceptance_record`）逐一测允许角色 200/201 与不允许 403/404；备件员上传/下载任何附件 → 403/404；上传/下载成功写对应审计；工单详情按角色投影断言备件员响应不含维修记录全文/安全许可细节/AI 内容/附件。
- 更正：仅 `completed` 可追加；写 `work_order_correction` + 审计；原工单字段不变；非 completed → 409；非主管 → 403。

### 6.6 转单
- `assigned`/`accepted` 可申请；`in_progress` 后申请 409；同一工单已有 pending 再申请 409（应用检查 + 数据库唯一索引 `active_pending_work_order_id` 双测）；非 own 403/404。
- 主管批准：`assigned_to` 改新维修工、状态回 `assigned`、生成新安全许可版本（HOLD）；原维修工不能再操作（404）；新维修工重新接单成功；`accepted_at` 不覆盖；遗留预占保留在原工单（不随转单转移），新负责维修工可见并可在 `accepted`/`in_progress` 等状态基于其继续申请发料（`issue` 不因 `assigned` 拒绝），主管可释放剩余。
- 申请/审批接手人校验（P1-07）：申请 `to_technician_id` 或审批最终接手人为禁用维修工/非维修工角色/等于原负责维修工 → 400 `VALIDATION_ERROR`；审批 `decision=approved` 后最终接手人仍为空 → 400 `VALIDATION_ERROR`。
- 主管拒绝：状态不变、记录原因、通知申请人。
- 转单审批/申请均幂等；驳回/批准后原 pending 释放唯一索引，可再次申请。
- 注意：审批/申请只允许 assigned/accepted；转单不改预占归属。

### 6.7 停机与设备状态
- 同一设备一条活跃停机（`active_equipment_id` 唯一索引 + 设备行锁双测；直接并发插入第二条触发唯一键失败）；不同故障新工单关联为 `linked`，开始时间保持最早；创建停机的工单为 `primary`。
- 已有活跃停机时，新工单即使 `is_downtime=false` 也关联为 `linked`。
- **停机 `started_at` 回拨（P0-06）**：已有活跃停机时，新事件 `occurred_at` 早于 `started_at` 且在合法窗口 `[now-24h, now]` 内 → `started_at` 回拨为该更早时间（最大回拨 24h）；早于 `now-24h` 的事件被事件时间窗口 400 拒绝，不会回拨。
- **停机有效开始时间（R-01）**：新建停机或回拨 `started_at = min(occurred_at, 锁后 now)`，未来 `occurred_at` 不会写入未来 `started_at`；创建后立即取消/验收不会产生负区间（`TimeIntervals` 校验）；早于 `now-24h` 仍 400。
- **停机结束语义（冻结）**：停机活跃工单 = 关联工单中状态不在 `pending_close`/`completed`/`cancelled` 的工单。操作工验收通过（进入 `pending_close`）时若该设备已无其他停机活跃工单 → 停机立即结束（`ended_at`=该验收通过时间）、设备 `running`（`retired` 不变）、工单 `pending_close`；工单进入 `pending_close` 即**释放 `active_dedup_key`、不再属开放工单**（后续同设备同故障报修/告警新建工单），同时**不阻塞停机结束**。
- 多个关联工单时，最后一个离开活跃集合（进入 `pending_close` 或被取消）的工单决定停机结束时间；其余已 `pending_close` 的工单不会让停机保持 active。
- `primary` 取消 → 原 `primary` 行改 `linked`，最早活跃 `linked` 变 `primary`（唯一 active primary 约束）；无活跃工单则停机在事件时间结束（原 `primary` 行保持 `primary`）；与新建 linked 并发按 C-18。验收通过不改 `primary`/`linked`（R-03）。
- 并发停机按 C-17。
- **设备状态重算（R-02，第二轮审计）**：仅按当前活跃停机关联的 `in_progress` 工单重算：有活跃停机且有 → `maintenance`；有活跃停机但无 → `down`；无活跃停机 → `running`。新关联工单本已 `in_progress` 时立即 `maintenance`；未关联停机的工单进 `in_progress`/暂停/提交验收/取消不改变 `equipment.status`（同值重算保持原状态）；`retired` 永不被覆盖。
- 停机统计按 `downtime` 记录一次。

### 6.8 幂等（全写操作，租约 + fencing）
- 每个业务写接口至少覆盖：
  1. 同 key + 同 body 重放：状态码/body 相同、`Idempotent-Replay: true`、业务只生效一次（库存/状态/版本/通知/流水不重复）；
  2. 同 key + 不同 body → 409 `IDEMPOTENCY_KEY_CONFLICT`；
  3. 缺 `Idempotency-Key` → 400；
  4. 处理失败（4xx）后同 key 可用新 body 重试（记录已删除）；
  5. 24 小时后同 key 视为新请求；
  6. 失败清理仅删除 `state='processing' and owner_token=:my_token` 的记录：接管后的旧请求返回 409 `IDEMPOTENCY_OWNER_LOST` 时不删除接管者的记录（影响 0 行即返回 OWNER_LOST），接管者仍可正常完成；占位/清理 SQL 遇 MySQL 1213/1205 最多重试 2 次（共 3 次尝试），占位耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS`，清理 SQL 重试耗尽保留原 `processing` 记录/owner_token 并向调用方返回原业务错误/失败结果（记录 outcome 日志），由租约接管/过期清理兜底；生产 `IdempotencyConfig` 缺 `PlatformTransactionManager` 必须启动失败（无 Direct 回退），测试配置显式提供 `TestTransactionRunner`。
- **严格 JSON 与媒体类型前置回归（第一轮独立审计硬化）**：标量强转（如 `equipment_id:100.75`/`"100"`、数字 `description`、字符串 `is_downtime`、数字裁决 `comment`）→ 400 且无幂等记录/业务/审计副作用；人工报修、外部告警（重复 `alarm_code`/`source_event_id`）、来源事件裁决、登录及各写接口任意层级重复键在 DTO 绑定前拒绝；字符串/对象键孤立 UTF-16 代理字符、全角百分号 `%４１` 均拒绝，合法成对代理保留；新键或复用已完成成功键提交非法路径 ID（负数/零）或静态非法体（如 `temperature_c:"1.234"`）均 400（不返回 409 冲突/不回放）；`Accept: application/xml` → 406 `NOT_ACCEPTABLE`、JSON 接口 `Content-Type` 非 JSON → 415 `UNSUPPORTED_MEDIA_TYPE`，均输出统一 JSON 错误体、在 Spring Security 认证之后且 Controller/claim 之前返回、不写入任何业务/幂等记录，后续同键合法 JSON 重试真正执行；未登录受保护接口带不兼容 Accept 仍 401；外部告警 404、通用 405/406/415/500 与 OpenAPI 一致（错误码 26 个）。
- **第二轮审计幂等/契约回归（F-08/F-09/F-10/F-11）**：
  - 安全确认/审批未知 `check_code` 与错位项（确认含审批项、审批含阻断项/非待审批项）在 claim 前 400 `VALIDATION_ERROR`，复用已完成成功键同样 400，不写幂等记录/业务/审计。
  - `accept`/`submit-acceptance`/`close`/`release` 仅空 body：非法 JSON、重复键、未知字段、`{}`、`null`、空白串等任何非空 rawBody 在 claim 前 400，幂等请求体固定 `null`，同键同空体重放、换键正常执行。
  - 事务锁重试：MySQL 1213/1205 整事务回滚后最多重试 2 次（共 3 次尝试）；告警接口与普通幂等写共用 `TransactionLockRetry`；耗尽返回 409 `IDEMPOTENCY_IN_PROGRESS`（错误码 27 个，`STOCK_LIMIT_EXCEEDED` 为新增）。
  - 真实 MySQL 跨表回滚故障注入（F-11）：取消自动退库后停机主工单提升失败、验收拒绝写新许可后幂等完成所有权丢失、开工建周期后幂等所有权丢失，三场景业务表/预占/流水/许可/周期/审计均整体回滚无半提交。
- **慢请求/租约 fencing 测试**：请求 A 以 key K 进入 processing（如 mock 慢响应 > 5 分钟租约）；TestClock 快进超过租约；请求 B 同 key K 接管（新 `owner_token`）并完成业务事务；A 随后返回并尝试提交 → 同事务校验 owner 失败 → 业务事务整体回滚，返回 409 `IDEMPOTENCY_OWNER_LOST`；最终业务副作用只有 B 的一次；若 B 还在处理，A 完成失败后 B 正常提交。另测租约内同 key 并发 → 409 `IDEMPOTENCY_IN_PROGRESS`。
- 重点清单：创建工单、上传附件（multipart 规则见 §6.5）、派单、接单、转单申请、转单审批、安全确认、安全审批、开始、暂停、恢复维修、保存维修记录、提交验收、操作工验收、关单、取消、更正、来源事件裁决、预占、发料、退库、释放、补货 receive、触发 AI 建议（可选 query）、AI 复核、AI 复核重开（`reopen`）、后台模拟告警。
- 安全许可额外验证 `expected_version`；开工/恢复验证 `expected_permit_version`；库存写操作验证锁顺序 + 条件原子更新。
- 来源事件天然幂等：同 `(source_type, source_event_id)` 同 hash → 回放原结果；不同 hash → 409。
- 通知标记已读重复调用不报错。

### 6.9 登录、JWT 与权限
- 登录成功返回 JWT（含 `iss=equipops`、`aud=equipops-api`、`sub`、**单数 `role`（小写角色枚举）**、`exp`；响应 payload 不含 `roles` 复数）；错误密码/不存在 401；**连续失败边界**：第 1–4 次失败 401，第 5 次失败仍 401 并设置 `locked_until = now+15min`；第 6 次起（含锁定期内任意密码）429 `AUTH_ACCOUNT_LOCKED`（带 `Retry-After`）；锁定期满后允许重新尝试并清零计数；成功登录清零失败计数。
- **登录限流与账号规范（P1-04）**：按用户名+IP 10 次/分，超限 429 `AUTH_RATE_LIMITED` + `Retry-After`，不因换密码绕过；用户名规范化为小写并满足 `^[a-z0-9_]{3,32}$`，非法用户名/弱密码（<8 位或不含字母数字）注册/种子校验拒绝；失败计数行锁/原子自增并发下不丢计数；安全响应头、CORS、Actuator、`X-Alarm-Key` 轮换见 §11。
- 过期、篡改、错误签名 token → 401；无 token 401；**错误 `iss`/错误 `aud` 的 token → 401**；带 `aud` 为数组且包含 `equipops-api` 的 token 按 Spring Security 默认规则验证（测试固定断言）。
- 密钥轮换：旧密钥签发的 token 在 `JWT_SECRET_PREVIOUS` 配置期间仍有效；新密钥签发的新 token 有效；移除旧密钥后旧 token 401。
- 越权与数据范围按 [角色权限矩阵](../../permissions.md) 第 6 节；附加断言：操作工可 `GET /api/work-orders/{id}/reservations` 读取本车间设备/自己报的工单预占（200），其他车间或他人报的工单 → 404。

### 6.10 SLA、通知与报表
- `sla_class` 创建时快照：A/B/C 对应 `due_response_at`/`due_resolve_at`；改 `priority` 或设备 `criticality` 不重算。
- 响应 SLA：在 30/60/240 分钟内接单 → `met`；超时 → `breached`；未接单 → `pending`。
- 解决 SLA：首次提交验收时间比较；返工不重置；暂停区间扣除。
- 定时任务：只检查除 `pending_close`/`completed`/`cancelled` 外的开放工单；`pending_acceptance`/`returned` 因响应与解决 SLA 均已判定也不再发定时通知；80% 发一次 `sla_80pct`（两次运行不重复，`dedup_key` 唯一）；超时发一次 `sla_overdue` 给主管 + 审计 `sla.escalated` + 结果 `breached`；`pending_acceptance`/`returned`/`pending_close` 不再发送任何定时 SLA 通知；`due_*` 仅为基线，80%/超时一律按 `elapsed(now)` 动态判定。
- 事件通知接收人按 [SLA、通知与报表口径](../../operations-rules.md) 2.1 逐一断言：
  - 告警建单（`reporter_id=null`）默认字段：`title="{asset_code} {fault_type.name}告警"`、`priority=fault_type.default_priority`、`source_fault_code=alarm_code`；请求带 `priority`/`title` 时覆盖。
  - 告警建单“报修人”通知（`acceptance_submitted`、`work_order_continued`、`work_order_closed`、`work_order_cancelled`）发给设备所属车间的全部启用操作工账号；若车间无启用操作工则回退维修主管。
  - 取消通知 `work_order_cancelled`：报修人（按“报修人接收人规则”）+ 若已指派（`assigned`/`accepted`/`paused`）则通知负责维修工。
  - 任何 `agent_review` 创建（含 `input_redaction`/`tool_failure`/`license_violation`）都发 `ai_review_required` 给维修主管，一次复核一条；`review` 决策发 `ai_review_result` 给发起维修工；`reopen` 发 `ai_review_required` 给维修主管。
- 报表：
  - **区间与口径（P1-09）**：`from`/`to` 必填、区间 ≤366 天、非法（缺失/倒置/超长/格式错）→ 400 `VALIDATION_ERROR`；响应 `definition` 含“当前主数据快照口径（非历史时点复原）”；构造“区间后取消的工单/报废的设备”，断言其不再计入历史区间有效工单/在册台数（已声明限制），界面/定义字段明示。
  - MTTR 排除已取消工单；返工多周期分别计入；无周期返回 `null`。
  - 停机率按日历口径：重叠时长截断、在册台数、1 位小数。
  - 故障排行按 `fault_type_code`、排除已取消、同数按 `fault_type_code` 升序、返回中文名。
  - 备件净消耗 = issue − return；区间过滤正确；关单不自动退库、已发料视为已消耗（界面/报表注明）。
  - SLA 达成率只算 `met/breached`，不含 `pending`；分母 0 返回 `null`。
  - 工作台今日计数与实时超时数（当前超时工单数：`status` 不为 `completed`/`cancelled`，且 `response_sla_result='breached'` 或 `resolve_sla_result='breached'`）。
  - 列表默认排序 `created_at desc`、`size` 默认 20 上限 100；报表响应与界面均带 `definition`。

### 6.11 人工报修事件与取消闭环
- **人工报修落库**：`POST /api/work-orders` 新建成功 → 同事务存在 1 条 `equipment_event`（`source_type=manual_report`、`event_type=report`、`payload={equipment_id, fault_type_code, description, is_downtime, reporter_id}`、`payload_hash`）和 1 条 `work_order_source_event`（`source_event_id` 为服务端 UUID）；`occurred_at` 缺省为 `now`，入参带偏移则转 UTC；响应返回该 `source_event_id`；并入已有开放工单时同样写入新事件行并关联原工单。
- **事件时间（P0-06）**：告警缺 `occurred_at` → 400；人工报修不带 `occurred_at` → 默认 `now`；`occurred_at` 为 `now-24h-1s` 或 `now+5min+1s` → 400 `EVENT_TIME_OUT_OF_RANGE` 且无任何落库副作用；带 `+08:00` 偏移等价时刻与 UTC 存储一致。
- **取消 `/cancel`**：仅 `pending_dispatch`/`assigned`/`accepted`/`paused`（且无任何维修周期）可取消，其余状态（`in_progress`/`pending_acceptance`/`returned`/`pending_close`/`completed`/`cancelled`）→ 409 `INVALID_TRANSITION`；`cancelled` 只由 `/cancel` 产生（设计已撤销工单间合并接口，不存在其他产生 `cancelled` 的路径）；成功响应后：工单 `cancelled`、记录 `cancel_reason`、`active_dedup_key` 释放；若 `paused`，打开的暂停区间闭合（`duration_seconds` 正确）且**保留最近一次暂停快照**（`pause_reason`/`pause_note`/`pause_started_at`/`paused_from_status` 不清空，无未闭合暂停区间残留）；全部预占（含 `issued`/`released`）按 §6.4 自动释放+自动退库（无活跃残留、无未退发料）；停机关联：`primary` 被取消时先把原 `primary` 行改 `linked`、再把最早活跃 `linked` 提升为 `primary`（不触发 `active_primary_downtime_id` 唯一键冲突），无活跃工单则停机结束；`ended` 停机为终态，取消不得修改已结束停机关联或复活停机；开放工单（`pending_dispatch`…`returned`）若有关联停机，其停机必为 `active`（固定数据断言）；**锁顺序：先无锁读工单取 `equipment_id`，无条件先锁 `equipment`，再锁 `work_order` → 备件（id 升序）→ 预占（id 升序），锁后复核工单状态与停机关联**；审计含取消动作；通知 `work_order_cancelled` 按口径（报修人 + 已指派时负责维修工）。
- 用例：工单在 `accepted` 阶段有部分发料预占、`issued` 预占、`released` 预占（有未退发料），以及在 `paused`（无维修周期）状态分别被取消 → 断言最终库存、流水、暂停区间与快照、停机关联、无唯一键冲突；非主管取消 → 403；与发料并发按 C-19。
- 取消后原工单号保留，被取消工单不计入 MTTR/SLA/故障排行。

### 6.12 Agent 复核状态机、重开与并发
- 状态：创建 `agent_review` 为 `pending`、`version=1`，`agent_run_id=latest_agent_run_id=首次运行`；主管 `review` 传 `expected_version=1` → `approved`/`rejected`/`needs_more_evidence`，`version=2`，写一条 `agent_review_history(from=pending, to=决策, agent_run_id=latest)`；
- `approved`/`rejected` 为终态：再次 `review`/`reopen` → 409 `INVALID_TRANSITION`；`needs_more_evidence` 再 `review` → 409 `INVALID_TRANSITION`；
- `needs_more_evidence` 时发起维修工本人调用 `POST /api/agent-reviews/{id}/reopen`：必须先产出新证据（改维修记录/新 query → 新 `/advice` 生成新 `agent_run`）；body `{expected_version:2, new_agent_run_id, note?}`（`new_agent_run_id` 必填）→ `pending`、`version=3`、`latest_agent_run_id=new_agent_run_id`、写 history（from=needs_more_evidence, to=pending, agent_run_id=new）、通知主管 `ai_review_required`；非本人/非 own 工单 → 404/403；非 `needs_more_evidence` → 409 `INVALID_TRANSITION`；
- `new_agent_run_id` 校验（P1-10）：缺失/不存在/属于其他工单/创建时间不晚于当前 latest/等于当前 latest → 400 `VALIDATION_ERROR`；成功后复核队列展示 latest run 内容；
- `expected_version` 不匹配或并发第二人 → 409 `REVIEW_VERSION_CONFLICT`（C-20）；同幂等 key 重放按幂等规则只生效一次、不重复写 history/通知；
- `GET /api/agent-reviews` 返回 `latest_agent_run_id` 对应摘要、状态、version 与历史摘要；
- **AI 输出 schema 与渲染（P1-11，v14）**：mock 模型返回超限（causes>5 / step>300 字 / steps>10 / part_suggestions>5）、类型错误、缺字段 → 按 `MODEL_UNPARSEABLE` → `tool_failure` 映射；`part_suggestions` 含不在请求 parts 清单的 `part_code` 被丢弃并写审计；数量 ≤0 视为解析失败；前端纯文本渲染禁用 HTML/Markdown，固定展示“仅供参考、非操作指令，以手册原文与安全许可为准”。
- **引用绑定与危险词审核（P1-11，v14）**：正常输出 `citations[]` 每项含 `citation_id`，`causes`/`steps` 每条 `{text, citation_ids[]}` 且 `citation_ids ⊆ citations`（且 citations 已通过 allowlist 校验）；`part_suggestions` 每项 `{part_code, quantity, note?, citation_ids[]}` 至少 1 个有效 `citation_id`。负例断言：
  - `causes`/`steps` 某条缺 `citation_ids` 或为空数组 → `MODEL_UNPARSEABLE` → `tool_failure`（本地有结果 `degraded` / 无结果 `failed`、`manual_review_required`、复核 `tool_failure`）；
  - `citation_ids` 指向不存在的 `citation_id`（悬空）或指向未通过 allowlist 的 citation → 同上 `MODEL_UNPARSEABLE` → `tool_failure`；
  - `part_suggestions` 项缺 `citation_id`/悬空 → 该项被丢弃并写审计（其余合法项保留）；结构与类型/数量/超限违规 → `MODEL_UNPARSEABLE`；
  - `causes[].text`、`steps[].text` 或 `part_suggestions[].note` 命中危险操作词表（如“短接联锁”“屏蔽保护”“带电拆装”“强制启动”“绕过安全许可”）→ 丢弃全部 AI 建议、保留 `local_excerpts`、`error_code=MODEL_OUTPUT_UNSAFE`、本地有结果 `degraded` / 无结果 `failed`、`evidence_label=manual_review_required`、复核 `tool_failure`、写审计；mock 词表可配置且断言至少覆盖上述词类。

### 6.13 第三轮审计回归（P1-01～P3-02）

- **P1-01 媒体协商**：合并解析多个 `Accept` 头（重复头一个合法一个不合法、第二个头非法、精确 `application/json;q=0` 压过 `*/*;q=1` 等）；406 返回前不写业务表/流水/审计/幂等记录，同键合法重试真正执行；通过协商的写响应 `Content-Type` 为 `application/json`（含通配符/q 组合，不出现事务提交后 MVC 406）。
- **P1-02 整事务重试预占快照**：预占 2.00 后两个不同幂等键并发各发 1.00，在等待/重试间另一请求先提交，分别注入 MySQL 1205/1213 → 仅一个 200、另一个 409 `RESERVATION_EXCEEDED`、仅一条 `issue` 流水；退库/释放及发料-释放、退库-释放交错重试同样只有首次快照生效；顺序两次部分发料均成功的用例保留。
- **P1-03 / P2-04 真实 MySQL V2→最新升级**：V2 写入锁等待导致时间倒序的暂停/发料、同毫秒暂停后发料、无历史发料、多次暂停、缺少可靠审计的开放暂停 → 升级后基线按 `audit_log.id` 顺序与 `pause_id`/`movement_id` 重建（不可靠开放暂停保守回退最大 issue id）；V2 写入未来 5 分钟事件与未来 `started_at` 停机（含已结束负区间）→ 升级后来源事件 `occurred_at` 保留、停机 `started_at = created_at`、`ended_at >= started_at`，立即取消或验收通过返回 200、停机正常结束且区间非负；V5 负状态历史被修正且新增约束拒绝负区间。
- **P2-01 / P2-02 锁后取时与状态历史**：取消阻塞在首个备件锁期间另一备件入库提交，取消时间不早于入库提交时间；所有状态迁移（派单/接单/开工/暂停/恢复/提交验收/验收通过/验收拒绝/关单/取消）时钟回拨时整个迁移回滚、状态历史/审计/关联写入均不变，相同毫秒迁移成功且旧行 `left_at == entered_at`（零时长）。
- **P2-03 事件窗口锁后复核**：人工报修/外部告警/模拟告警分别覆盖新建停机与并入已有停机分支；事件时间恰好 24h 允许；取得设备锁前等待使最终操作时间超过 24h 后返回 400 `EVENT_TIME_OUT_OF_RANGE`，业务表/停机/关联/审计/幂等记录均无变化。
- **P2-05 验收边界**：未关联活跃停机的工单验收通过时，设备状态为 `down`/`maintenance`/`running`/`retired` 四种情况 `equipment.status` 与 `updated_at` 均不变。
- **P2-06 安全许可 claim 前预检**：缺少合法阻断项、二/三项不完整集合、C 类非 `loto`/多余项、完整集合含审批项，及最新版本已批准/已拒绝项重复审批，用新键与已完成成功键均返回 400 且 claim 次数不增加、许可版本与审计不变；原成功请求仍精确幂等重放；OpenAPI 输入枚举拆分为 `SafetyBlockingCheckCode` / `SafetyApprovalCheckCode`。
- **P3-01 无 body 接口**：`accept`/`submit-acceptance`/`close`/`release` 缺失 `Content-Type`、`text/plain`、`application/json`、空白字节、非空 JSON 均返回 400 `VALIDATION_ERROR` 且不 claim；空请求体成功且幂等请求体哈希等于 `null` body；JSON-body 接口 415 规则回归不变。
- **P3-02 库存累计上限**：预占在合法最大累计值（`DECIMAL(20,2)` 内）再增加 0.01 返回 409 `STOCK_LIMIT_EXCEEDED`，普通库存不足仍返回 409 `INSUFFICIENT_STOCK`；测试夹具不再构造超出 `DECIMAL(20,2)` 的值。

### 6.14 第四轮审计回归（P1-01～P3-02）

- **P1-01 媒体过滤路径与 MVC 一致**：根路径与 `server.servlet.context-path=/equipops` 下的写请求、含合法百分号编码路径段（编码 id/动作，如 `/api/work-orders/%35%30%30/%64ispatch`、`%61ccept`）的 JSON 与无 body 路由均与 MVC 一致受检；不兼容 `Accept` 返回 406、非 JSON `Content-Type` 返回 415 且 claim 次数、业务表、审计、幂等记录无变化，同键合法重试真正执行；成功 JSON 响应 `Content-Type` 为 `application/json`。
- **P1-02 首次预占快照前置**：预占 2.00 时两个不同幂等键并发各发 1.00；后到请求在 claim 前已固化首次快照，分别阻塞在 claim（正常等待）、claim 阶段注入 1205/1213、业务锁阶段注入 1205/1213，先到请求完整提交后放行 → 仅一个 200、另一个 409 `RESERVATION_EXCEEDED`，仅一条 `issue` 流水和一条成功审计；已完成成功键在后续进度变化后仍精确重放；退库/释放与发料/释放交错阻塞时同样冲突；顺序两次部分发料均成功保持。
- **P1-03 无 body 接口原始流前置判空**：四接口在控制器绑定/multipart 解析前由过滤器检查原始流；`application/x-www-form-urlencoded`（含解析为空参数集合的 `&`/`=`/`&&=&`）、合法 multipart 与空文件 part、非法 multipart、非法 `Content-Type`、chunked 非空均返回 400 `VALIDATION_ERROR`，claim 次数为 0，业务/审计/幂等无变化；chunked 真正零字节体成功且幂等请求体哈希等于 `null` body。
- **P2-01 Accept 逐头严格解析**：跨头未闭合引号（不因逗号拼接变成合法）、重复 q、非法 q（四位小数/非数字）、`application/json;profile=exp;q=1, application/json;q=0`、仅带媒体参数的 JSON 范围、超过 50 个媒体范围均返回 406 `NOT_ACCEPTABLE` 且零 claim/零业务副作用；精确 `q=0` 压过通配符保持；失败后用同键合法请求真正执行。
- **P2-02 V4 异常审计 ID 与开放暂停回退**：真实 MySQL 升级测试拆分验证仅缺暂停审计、仅缺发料审计、重复暂停审计、重复发料审计、`pause_id`/`movement_id` 的 JSON null/非数字/带数字前缀/浮点/超范围 ID、V3→最新与 V2→最新升级；严格模式下升级不报错且非法证据不参与匹配、统一保守回退；开放暂停回退后新发料前 `/continue-repair` 返回 409 `CONTINUE_CONDITION_NOT_MET`，新发料（更大 issue 流水 ID）后可恢复。
- **P2-03 事件窗口最终取时**：人工报修/外部告警/模拟告警分别构造设备锁不阻塞、已有开放工单行锁阻塞使 `occurred_at` 从恰好 24h 变为超窗 → 400 `EVENT_TIME_OUT_OF_RANGE`，业务表/停机/关联/审计/幂等记录均无变化；人工报修缺省 `occurred_at` 在工单锁等待后采用最终 `now`（事件、来源事件、停机、审计同用最终时间）。
- **P2-04 许可预检数据范围**：不存在、他人 A/B、他人 C 工单分别提交合法 `loto` 单项与完整五项均统一 404 `NOT_FOUND`，无许可/审计副作用；本人（受派人）错误集合仍 claim 前 400 且 claim 次数不增；原成功请求精确幂等重放。
- **P3-01 V6 结束时间校正**：真实 MySQL V2→最新升级新增仅 `ended_at < started_at`（开始正常）与第一次校正后仍 `ended_at < started_at` 的停机记录，断言升级后 `ended_at` 精确等于校正后 `started_at`、区间非负。
- **P3-02 许可测试矩阵补齐**：C 类非法/多余检查项分别用新键与已完成成功键返回 400、claim 次数不增、原成功记录/许可版本/审计不变且原请求精确重放；已拒绝审批项重复审批用新键与已完成成功键同样 400、claim 次数不增、最新版本与审计不变且原请求精确重放。

### 6.15 第五轮审计回归（P2-01～P3-03）

- **P2-01 Accept 原始语法严格校验**：过滤器在 Spring 归一化之前逐个校验原始 `Accept` 头：q 值必须为无引号 RFC 9110 qvalue token，拒绝引号包裹（`q=" 1 "`、`q="1"`、`q="0.5"`）、反斜杠/转义 q、非法精度/数值与裸 `*`（通配只能是 `type/*` 或 `*/*`）；逐头解析、重复 q、带非 q 参数范围、50 范围上限和精确 `q=0` 规则保持；非法范围与合法范围混合（如 `application/json;q=" 1 ", */*;q=0.5`）同样 406 `NOT_ACCEPTABLE`，claim 次数、业务表、审计与幂等记录均无变化，同键改合法头重试真正执行。
- **P2-02 维修记录 PUT 路由与契约一致**：`ApiMediaTypeFilter` 的 `PUT /api/work-orders/{id}/repair-record` 登记与 Controller/OpenAPI 一致，并复核当时全部 19 个 JSON 请求体路由的方法与路径（当前已扩至 20 个：19 POST + 1 PUT，含 `/api/work-orders/{id}/advice`；含 `/api/source-events/{event_row_id}/dedup-review` 变量名精确一致、第二阶段新增 `POST /api/integrations/alarms/recovery`）；自动化测试从 OpenAPI 提取所有带 `requestBody` 的 operation 与过滤器登记集合逐项比对（当时 19/19，当前 20/20）；根路径、非根 context-path、编码 ID 的 PUT 空体 + 非 JSON `Content-Type` 返回 415 `UNSUPPORTED_MEDIA_TYPE`、零 claim、业务/审计不变，同键合法 JSON 重试成功。
- **P2-03 预占快照缺失状态与幂等优先级**：`ReservationSnapshotHolder` 区分“尚未读取”“已读取但预占不存在”“已读取且存在”；claim 前 capture 对不存在预占只记录缺失状态、不提前 404；获得幂等执行权后才将缺失快照转为 404 且失败清理无残留记录；已完成成功键的不同请求哈希仍由幂等执行器优先返回 409 `IDEMPOTENCY_KEY_CONFLICT`，成功键原请求精确重放；issue/return/release 三接口分别覆盖，原有 C-03 并发、1205/1213 重试与顺序两次部分发料用例保持通过。
- **P2-04 无 body 接口零字节屏蔽 Content-Type**：确认零字节后 `EmptyBodyRequestWrapper` 同时屏蔽 `Content-Type`（`getContentType()`、`getHeader("Content-Type")` 为 null，`getHeaders("Content-Type")` 为空枚举），四个无 body 接口交叉覆盖 `Content-Length: 0` 与 chunked 零字节 × `multipart/form-data`（无 boundary）、非法 `Content-Type`、非法 charset，均按合法空体 200 成功、幂等请求体哈希为 `null`、同键精确重放；原有非空表单/multipart/chunked 拒绝用例保持 400 `VALIDATION_ERROR` 零 claim。
- **P3-01 唯一键冲突回查最终时间一致**：`IntakeService` 在 `active_dedup_key` 唯一键冲突后重新锁定已有开放工单、以最终锁后时间复核事件窗口，并将已写入的 `equipment_event` 的 `occurred_at`（缺省时间时）/`received_at`/`created_at` 同步为同一最终时间，再写来源事件、停机/关联与合并审计；`IntakeServiceTest` 在冲突模拟中推进时钟，断言设备事件、来源事件、停机/关联与审计时间全部等于最终时间；另覆盖真正并入已有开放工单时缺省 `occurred_at` 在工单锁等待后采用最终时间。
- **P3-02 重复发料审计回退可区分**：`PauseBaselineMigrationUpgradeTest` 重复发料审计场景先插入暂停审计，再插入两条 `movement_id=2001` 的发料审计，使错误的“忽略重复直接正常重建”得到 0、正确的保守回退得到 2001，并断言基线为 2001。
- **P3-03 真实 MySQL 与内存 HTTP 边界**：`docs/testing.md` §1 明确区分真实 MySQL/Testcontainers 用例与内存仓储 HTTP/单元测试，验收报告由验收方修订，本文不把内存 HTTP 测试描述为真实 MySQL 验证。

### 6.16 第二阶段三项业务修正（V7/V8）

- **取消工单不自动退库与待退库任务**：内存 HTTP（`WorkOrderCancelHttpIntegrationTest`、`SparePartsHttpIntegrationTest`）与真实 MySQL（`WorkOrderCancelMySqlIntegrationTest`）覆盖：取消只释放剩余预占（`active`/`partially_issued` → `released`），不生成 `return` 流水/不写 `spare_part.returned`；取消响应 `released_reservation_ids` 与 `pending_returns`、审计 after `pending_returns`（无 `auto_returned`）；部分退/退完后 `GET /api/spare-parts/return-tasks` 按 `cancelled_at desc, reservation_id asc` 分页且自动减少/消失；无已发料不出现；非主管/备件员 403；`?page=0/-1`、`?size=0/101` 400；`issued`、`released` 有已发未退、部分发料后释放等组合状态与库存不变量。
- **暂停缺料明细与逐项恢复判定**：`WorkOrderProgressHttpIntegrationTest` / `WorkOrderProgressMySqlIntegrationTest` 覆盖：`/pause` 必填 `parts`（缺/空/超 20/重复 part_id/非法数量/不存在备件 400），响应 `parts` 与详情 `pause`（无打开暂停/恢复后为 `null`）实时 `issued_quantity`/`satisfied`；暂停后发部分备件调用 `/continue-repair` → 409 `CONTINUE_CONDITION_NOT_MET`，details `{pause_id, missing_parts}` 精确；全部满足后恢复成功，审计 after `parts_fulfilled`；历史无明细暂停仍按“最大 issue 流水 ID > 基线”兼容；并发 pause 幂等与锁顺序回归。
- **持续告警周期聚合与恢复**：`AlarmIntakeHttpIntegrationTest` / `AlarmIntakeMySqlIntegrationTest`（含 V8 真实 Flyway 迁移）覆盖：首条建周期 `alarm.episode_started`；周期内重复告警不建新单、不逐条写来源事件（`equipment_event.aggregated=1`，响应 `alarm_episode_id/aggregated=true`），`occurrence_count` 累加；`content_conflict` 仍落 `pending` 来源事件 + `work_order.merged`；聚合窗口满后首条写 `dedup_review_status=none` 汇总来源事件与 `alarm.window_aggregated` 审计并重置 `window_started_at/window_count`；原工单关闭/取消后持续告警新建单并回写周期 `work_order_id`；`POST /api/integrations/alarms/recovery` 命中活跃周期写 recovery 事件/周期 `recovered`/`alarm.recovered` 审计且不改工单与设备状态，无活跃周期 `recovered=false` 仅落 orphan 事件，同 ID 重放 `duplicate=true` 且状态反映周期当前状态，不同 payload 409 `SOURCE_EVENT_CONFLICT`；`GET /api/alarm-episodes` 仅主管、按 `status`/`equipment_id` 过滤分页与 enrich 字段。
- **契约与回归**：OpenAPI 39 operations / 19 个 JSON 请求体路由一致性；`MySqlTestSupport.cleanupBusinessRows` 清理顺序包含 `work_order_pause_part`（先于 `work_order_pause`）与 `alarm_episode`（在 `equipment_event` 之后、`work_order` 之前），避免外键阻断；真实 MySQL 8.4 全量用例（392/392）与内存 HTTP 用例均通过；Playwright 真实后端 E2E（`frontend/e2e/core-flow.spec.ts` 3/3）覆盖暂停缺料填报/展示、继续维修缺料 `missing_parts` 提示、取消不自动退库提示与备件页待退库任务跳转/退库核销。

### 6.17 第二阶段工业数据接入与实时推送（V9）

- **MQTT 遥测校验与幂等（21 个新增用例）**：`TelemetryPayloadParserTest`（8）与 `TelemetryThresholdEvaluatorTest`（4）覆盖严格 payload 解析（缺失/未知字段、非 UUID、数值越界、超 2 位小数、非法 `run_status`、重复键拒绝）与阈值/滞回判定；`TelemetryHttpIntegrationTest`（7）与 `TelemetryMySqlIntegrationTest`（2）覆盖同 `source_event_id` 同 payload 重复投递返回 duplicate 不重复落库/不重复触发告警、同 ID 不同 payload 记冲突并丢弃、设备不存在与事件时间越界拒绝、WebSocket 握手鉴权与帧格式。
- **阈值判定与联动**：`temperature_c >= 100.0` / `discharge_pressure_mpa <= 0.55` / `vibration_mm_s >= 7.1` 分别触发 `overheat`/`low_pressure`/`vibration` 告警，调用 `IntakeService` 建单/周期聚合，`is_downtime` 由 `run_status`（`fault`/`stopped`）决定；恢复阈值（`<=95.0` / `>=0.65` / `<=6.0`）存在活跃周期时写 recovery 事件并置 `recovered`，无活跃周期不写 orphan 事件；滞回区间不动作；同一样本多规则命中分别处理；恢复不关工单/不改设备状态。
- **WebSocket 与查询接口**：`TelemetryHttpIntegrationTest` 覆盖握手缺/非法/过期 token 401；合法连接先收到 `snapshot`，遥测/告警事务提交后收到 `telemetry`/`alarm` 帧；`GET /api/telemetry/latest` 的 `online` 按 `stale-after` 判定、无遥测为 null/false、`active_alarm_count` 正确；`GET /api/equipment/{id}/telemetry` 的 `limit` 边界（1–200）、设备不存在 404、按时间升序与 limit 截断；两个查询接口角色可见性与 401/400/404 回归。
- **契约与真实 MySQL**：OpenAPI operations 41（19 个 JSON 请求体路由不变）；`tooling/contract-check/check.mjs` 同步为 41 operations / 20 idempotent writes / 4 role projections / 27 error codes，`redocly lint` 通过（WS 推送帧 schema 保留并关闭 unused-components 告警）；`V9__phase2_telemetry_index.sql` 在真实 MySQL 8.4 升级成功；`TelemetryMySqlIntegrationTest` 覆盖落库/重复唯一键/V9 五列复合索引/最新与历史查询/阈值建单聚合恢复/无 orphan recovery/审计；`TelemetryMySqlIntegrationTest` 在无 Docker 本机跳过、VM Testcontainers（MySQL 8.4）2/2 通过。
- **真实链路验收（2026-12-23，VM）**：自解包 Mosquitto 2.0.18（`simulator/mosquitto.conf`，监听 1883）+ Python 3 模拟器（修复 QoS1 PUBACK 剩余长度解析后）+ 演示后端 `MQTT_ENABLED=true`（Flyway V9，Paho 订阅 `equipops/telemetry/+`）+ 本机 Chrome Playwright 经隧道访问 Vite 代理。45 条 `cycle` 遥测验证：WebSocket 收到 1 个 `snapshot`、45 个 `telemetry`、18 个 `alarm`（3 triggered + 12 aggregated + 3 recovered）；MySQL `alarm_episode` 3 条均 `recovered`、`occurrence_count=5`，`work_order` 3 张 `pending_dispatch`，无 orphan recovery；Chrome 大屏连接状态 `实时推送已连接`，面板显示 `模拟设备遥测（MQTT）`、实时参数/曲线；独立超温→恢复演示验证告警流依次出现“告警触发→持续聚合→告警恢复”并回到 `活跃告警 0 条`。

### 6.18 Docker Compose 一键部署（2026-12-23）

- **干净启动与启动顺序**：VM Docker 29.9.2 + Compose v5.6.1，执行 `docker compose down -v` 后运行 `bash scripts/compose-up.sh`：首次生成权限 600 的 `.env`，5 个常驻服务 healthy/running，`seed` 退出码 0；后端 Flyway 从空库升级至 V9 并连接 `tcp://mosquitto:1883`，日志无 `ERROR` / `Exception` / `MQTT rejected`。首次验收发现 simulator 早于 seed 启动导致首条遥测被拒（设备不存在），已将 `frontend` 与 `simulator` 的依赖改为 `seed: service_completed_successfully`，空卷重启后无拒绝日志。
- **Nginx 与安全边界**：经 Nginx `GET /` 200 且含 `X-Content-Type-Options: nosniff`、`X-Frame-Options: DENY`、`Referrer-Policy: no-referrer`、CSP；`GET /dashboard` 200（SPA 回退）；`GET /actuator/health` 404；未登录 `GET /api/telemetry/latest` 401；登录与遥测/设备接口正常；`/assets/*` 长缓存、`index.html` no-cache；仅 `frontend` 发布宿主 80 端口。11 个不同伪造 `X-Forwarded-For` 登录同一不存在账号：前 10 次 401、第 11 次 429，证明 Nginx 覆盖转发头且后端只信任内网转发头；Nginx 访问日志无 `token=`（计数 0）。
- **实时链路与 Chrome 大屏**：Chrome Playwright 经 Nginx 登录 `supervisor1`，显示 `实时推送已连接`，选择 CP-01-001；Compose 网络一次性模拟器 `overheat --count 6` 触发告警与 `WO-20261223-0001`，`normal --count 5` 后恢复为 `活跃告警 0 条`，告警流显示告警触发→持续聚合→告警恢复，`consoleErrors` 为空；WS 探针经 Nginx 收到 `snapshot=1`、`telemetry=4`、`alarm=0`（normal 场景）。
- **持久化与容器化 E2E**：`docker compose down` 保留命名卷后重新运行脚本，users 4、遥测 46、alarm 事件 12、recovery 事件 2、告警周期 2/2 recovered、工单 1、Flyway V9 前后一致；再次 `down -v` 后启动干净栈，将 `E2E_BASE_URL` 指向 Compose Nginx，Playwright 3 个用例全部通过（49.2s）。
- **资源与修复**：运行态 `docker stats --no-stream` 合计约 704 MiB（backend 225.8、mysql 463.3、mosquitto 2.73、frontend 3.30、simulator 9.24 MiB），低于 1600 MiB 限制与 2 GB 设计上限。验收中另发现 Vant 图标字体外部 `at.alicdn.com` 回退被 CSP 拦截，`vite.config.ts` 增加构建插件仅保留内嵌 woff2 后 Chrome `consoleErrors` 为空；前端 Vitest 27、`vue-tsc --noEmit`、`vite build` 通过。证据：`.scratch/archive/compose-ui-check.json`、`compose-ws-probe.json`、`compose-e2e.log` 与截图 `compose-dashboard-overheat.png` / `compose-dashboard-recovered.png`。

## 7. 故障注入（Agent/工具）与状态唯一断言

> 注：输入防泄漏启发式（最长公共子串/shingle/标题指纹）为**可选增强**，不计入一期验收门槛（见设计基线 §11）；未实现时下表涉及 `input_redaction` 的行不适用，`input_redacted` 恒为 false，其余行与复核原因映射仍为验收门槛。

| 场景 | Python 响应 | Java `agent_run.status` | 复核/通知 | 状态/库存 |
|---|---|---|---|---|
| 模型成功且有足够依据（`sufficient`、无冲突） | `succeeded`, `sufficient` | `succeeded` | 不建复核（仅 `sufficient` 不建；`limited` 见下一行建 `low_evidence`） | 不变 |
| 模型成功但依据有限/无依据 | `succeeded`, `limited`/`no_evidence` | `succeeded` | 建 `agent_review(reason=low_evidence/no_evidence)` + 通知主管 | 不变 |
| 模型成功但结构化输出 `evidence_conflict=true` | `succeeded`, `evidence_conflict=true`, `manual_review_required` | `succeeded` | 建复核 `evidence_conflict`（优先级高于 low/no；若同时 `input_redaction` 取 `input_redaction`）+ 通知主管 | 不变 |
| 模型自评 `manual_review_required`（非冲突、非剔除） | `succeeded`, `manual_review_required`, `evidence_conflict=false` | `succeeded` | 建复核 `low_evidence` + 通知主管 | 不变 |
| 模型路无 external 候选片段（不调用模型）且本地检索有结果 | `degraded`, `manual_review_required`, 有 `local_excerpts` | `degraded` | 建复核 `no_evidence` + 通知主管；mock 模型请求数 = 0 | 不变 |
| 模型路无 external 候选片段且本地检索无结果 / 检索失败 | `failed`, `manual_review_required`, 无输出 | `failed` | 无结果建 `no_evidence`、检索失败建 `tool_failure` + 通知主管；mock 模型请求数 = 0 | 不变 |
| 模型超时（30 秒，Java/Python 重试 1 次仍失败）且本地检索有结果 | `degraded`, `manual_review_required`, 有 `local_excerpts`，`error_code=MODEL_TIMEOUT` | `degraded` | 建 `agent_review(reason=tool_failure)` + 通知主管 | 不变 |
| 模型 429（退避重试最多 2 次仍失败）且本地检索有结果 | `degraded`, `MODEL_RATE_LIMITED` | `degraded` | 同上 | 不变 |
| 模型 500（重试 1 次仍失败）且本地检索有结果 | `degraded`, `MODEL_5XX` | `degraded` | 同上 | 不变 |
| 模型参数错误/输出不可解析且本地检索有结果 | `degraded`, `MODEL_BAD_REQUEST`/`MODEL_UNPARSEABLE` | `degraded` | 同上 | 不变 |
| 模型输出 schema 超限/类型错/缺字段/part_code 不在请求 parts（P1-11） | 解析失败 `MODEL_UNPARSEABLE`；或按规则丢弃非目录 `part_suggestions` 并写审计 | 解析失败按 `degraded`/`failed`（同模型失败） | 复核 `tool_failure`（或成功但部分建议被丢弃时写审计） | 不变 |
| 缺 `citation_id`/悬空 `citation_id`/引用格式不符（P1-11 v14） | 解析失败 `MODEL_UNPARSEABLE` | 本地有结果 `degraded` / 无结果 `failed`；`evidence_label=manual_review_required` | 建 `agent_review(reason=tool_failure)` + 通知主管；写审计 | 不变 |
| 危险操作词命中（P1-11 v14） | 输出含“短接/旁路联锁、屏蔽/解除保护、带电拆装、强制启停、绕过安全许可”等 | 丢弃全部 AI 建议、保留 `local_excerpts`；`error_code=MODEL_OUTPUT_UNSAFE`；本地有结果 `degraded` / 无结果 `failed`；`evidence_label=manual_review_required` | 建 `agent_review(reason=tool_failure)` + 通知主管；写审计 | 不变 |
| 输出合法引用绑定（P1-11 v14） | `citations[]` 带 `citation_id`，`causes`/`steps`/`part_suggestions` 的 `citation_ids` 均指向本次通过 allowlist 校验的 citation | `succeeded`（或按依据标签映射复核） | 不因引用绑定失败建复核；`part_suggestions` 缺引用项丢弃并写审计 | 不变 |
| Java 调 Python 失败（不可达/超时/X-Internal-Token 缺失或错误 401/坏 JSON） | 无有效响应（或 401） | 按模型调用失败处理 | 建 `agent_review(reason=tool_failure)` + 通知主管；本地有结果 `degraded` / 无结果 `failed` | 不变 |
| 模型失败且本地检索无结果/失败 | `failed`, `manual_review_required`, 无输出 | `failed` | 建 `agent_review(reason=tool_failure)` + 通知主管 | 不变 |
| 输入命中 local_only 被部分剔除且仍有症状文本，模型成功 | `succeeded`, `input_redacted=true`, `evidence_label=manual_review_required` | `succeeded`（`input_redacted=true`） | 建 `agent_review(reason=input_redaction)` + `ai_review_required` 通知主管 | 不变 |
| 输入命中 local_only 被部分剔除且仍有症状文本，模型失败（本地检索有结果 / 无结果） | 本地有结果 `degraded` / 无结果 `failed`，`input_redacted=true`, `manual_review_required` | `degraded` / `failed` | 建 `agent_review(reason=input_redaction)`（优先于 `tool_failure`）+ `ai_review_required` 通知主管 | 不变 |
| 输入命中 local_only 被整体剔除（无可发送症状文本）且本地检索有结果 | `degraded`, `input_redacted=true`, `manual_review_required`（不调用模型） | `degraded` | 建 `agent_review(reason=input_redaction)` + `ai_review_required` 通知主管 | 不变 |
| 输入被整体剔除且本地检索无结果 | `failed`, `input_redacted=true`, `manual_review_required`（不调用模型） | `failed` | 建 `agent_review(reason=input_redaction)` + `ai_review_required` 通知主管 | 不变 |
| Java allowlist 二次校验失败（未在 allowlist / 元数据缺失 / 哈希不符 / 版本不符 / 规范化 excerpt 不是 allowlist chunk `normalized_text` 子串 / `local_excerpts` 中 local_only 或非 confirmed chunk 出现在 `sent_chunk_ids` / excerpt_hash 不符） | Python 可能返回正常或异常结构 | `failed`（`license_validation=failed`, `error_code=LICENSE_VALIDATION_FAILED`, `citations=[]`） | 丢弃输出；建 `agent_review(reason=license_violation)` + `ai_review_required` 通知主管 | 不变 |
| Python 调用模型前 allowlist 门禁失败（allowlist 缺失/不可读/版本不符/候选 chunk 不在 allowlist 或哈希不符） | **不调用模型**；`failed`, `LICENSE_ALLOWLIST_GATE_FAILED`, `citations=[]`, `manual_review_required` | `failed`（`license_validation=failed`, `error_code=LICENSE_ALLOWLIST_GATE_FAILED`, `citations=[]`） | 建 `agent_review(reason=license_violation)` + `ai_review_required` 通知主管；mock 模型服务请求数 = 0 | 不变 |
| Python 生成引用时 excerpt 不是 chunk 原文子串 / `excerpt_hash` 自检失败 | `failed`, `OUTPUT_UNVERIFIED`, `citations=[]`, `manual_review_required` | `failed`（保留 error_code；`license_validation=failed` 或按输出校验失败） | 建 `agent_review(reason=license_violation)` + 通知主管 | 不变 |
| RAG 无命中（模型成功但无引用） | `succeeded`, `no_evidence`, 不显示百分比 | `succeeded` | 建复核 `no_evidence` | 不变 |
| 备件查询不足 | 模型可给建议“暂停等备件” | `succeeded` | 不自动扣库存/建单 | 不变 |

- 所有失败/降级响应 HTTP 200，响应体带 `status`、`evidence_label`、`review_required`；客户端不会尝试写接口。
- 参数错误不重试；429 退避重试最多 2 次；超时/500 重试 1 次；重试仍失败按上表。
- 任何创建了 `agent_review` 的路径都断言：存在 1 条 `ai_review_required` 通知给维修主管（无 dedup_key），重复请求（同幂等 key 回放）不新增复核/通知。

## 8. Agent/RAG 评测（明确 local_only 排除）

- **两组评测分开（冻结）**：
  1. **索引内检索评测（50 题主指标）**：只使用 `license_status=confirmed` 且 `license_tag=external_ok` **且已进入索引**的语料（一期：AWS MIT-0、合成 SOP/案例、法律条文）；每条题目的标准引用（doc_id、page、section、chunk_id）必须来自索引内 chunk；CFDK/OSHA 在 `review_required` 期间不进正式 AI 评测集。**引用正确率（主指标）** = 引用集合与标准引用集合匹配的题数 ÷ 50（必需引用全部命中且无错引才算该题正确）；**引用精确率（辅指标）** = 正确引用条目数 ÷ 系统输出的引用条目总数；通过标准：引用正确率 ≥ 90%，低依据/无依据转人工 100%，不出现未经审批的状态/库存变更。
  2. **留出集泛化评测（观察项，第十轮降级：单独报告，不作为一期验收门槛、不作为交付阻塞项，防恒定拒答刷分）**：从一期实际纳入检索库的合成 SOP/案例语料中留出 20% **不建索引**（不进入 FTS 索引；CFDK/OSHA `review_required` 期间不参与）；固定 **10 道不可答题**（答案只在未建索引的留出文档中）+ **10 道可答对照题**（答案在索引内 confirmed+external_ok 语料中，期望正常带索引内引用回答）。观察指标：**无依据识别率** = 正确拒答（`no_evidence`/`manual_review_required` 且 `citations` 不含索引外/留出文档）的不可答题数 ÷ 10；**有效回答覆盖率** = 正确引用回答的对照题数 ÷ 10；**拒答精确率** = 正确拒答的不可答题数 ÷（正确拒答的不可答题数 + 被误拒的对照题数）；**不可答题编造索引外引用必须为 0**（此项为硬约束）。观察目标（≥ 90%）仅作报告参考；题数与指标单独报告，不计入 50 题引用正确率分母。
- **本地手册检索测试**：单独测鑫磊手册等 `local_only` 文档的本地检索/展示（如 E057 → 返回鑫磊手册页码/片段），不计入 AI 引用正确率。
- 每条 AI 评测题：标准答案、标准引用（doc_id、page、section、chunk_id）、可接受片段。
- 问题人工改写；按文档/案例划分索引内与留出集，互不交叉。
- **记录评测元数据**：模型名/版本、提示词哈希、语料版本/索引版本、文档/块哈希、评测脚本版本、固定随机种子、依赖版本、Docker 镜像 digest。
- **local_only 不外发测试**：
  - mock 模型服务记录请求体，断言不包含 `local_only` 的 chunk_id 或文本；
  - AI 输出引用不包含 `local_only` doc_id；`agent_run.sent_chunk_ids`/`sent_chunks` 全部来自 allowlist 的 confirmed+external_ok；
  - **Python 前置 allowlist 门禁**：allowlist 缺失/不可读、allowlist `index_version` 与本地索引不一致、候选 chunk 不在 allowlist 或 `file_hash`/`text_hash` 不符 → 断言 mock 模型服务收到的请求数 = 0；Python 返回 `status=failed`、`error_code=LICENSE_ALLOWLIST_GATE_FAILED`；Java 落库 `license_validation=failed`、建复核 `license_violation` 并通知。
  - **Java allowlist 二次校验（fail closed）**：mock Python 返回含不在 allowlist 的 chunk、缺少 `text_hash/file_hash/license_*`/`title/page/section` 元数据、`text_hash`/`file_hash` 或 `title/page/section` 不匹配、`index_version` 与 allowlist 版本不一致、`excerpt_hash` 与规范化 excerpt 不符（摘要元数据正确但 excerpt 被替换）、规范化 excerpt 不是 allowlist 对应 chunk `normalized_text` 的子串、`citations[].chunk_id` 不在本次 `sent_chunks` 中（夹带未发送内容）、或 `local_excerpts` 中 `license_tag=local_only` / `license_status<>'confirmed'` 的 chunk 出现在 `sent_chunk_ids`/`sent_chunks` → Java 丢弃输出、`status=failed`、`license_validation=failed`、`error_code=LICENSE_VALIDATION_FAILED`（或原样保留 `LICENSE_ALLOWLIST_GATE_FAILED`/`OUTPUT_UNVERIFIED`）、`citations` 为空、建 `agent_review(reason=license_violation)` + `ai_review_required` 通知主管；Java 的 allowlist 文件缺失/不可读 → 所有 `/advice` 均 fail closed。**Java 已加载 allowlist 且在文件变更时整份重新加载（不在请求中半读），单请求使用同一不可变快照**（测试：请求处理中替换 allowlist 文件，当前请求仍用旧快照、后续请求用新快照，不出现混合版本）。对照组：同一 confirmed+external_ok chunk 同时出现在 `local_excerpts` 与 `sent_chunk_ids` → 校验通过（不得误杀）。
  - **allowlist 发布协议（P1-03）**：allowlist 每 chunk 含 `title/page/section`（与 `chunk_id/doc_id/file_hash/text_hash/normalized_text` 一起）；`index_version` 纳入文档 `version/file_hash/license_status/license_tag` 与 chunk `chunk_id/text_hash/page/section/title`，任一许可状态/标签变化必导致 `index_version` 变化；生成采用临时文件 + fsync + 原子 rename，失败不破坏上一版文件并保留上一版（测试：发布中途 kill 进程，旧版仍可读、Java 加载旧版一致；发布完成后 Java 检测变更整份重载；版本不匹配继续 fail closed）。
  - **摘录完整性**：Python 摘录规范化后必须是 chunk 原文规范化文本的子串且 `excerpt_hash = sha256(规范化 excerpt)`；allowlist 携带 confirmed+external_ok chunk 的 `normalized_text`，Java 复验摘录是其子串且哈希一致才接受；测试用“正确 chunk 元数据 + 被替换的 excerpt（旧 excerpt_hash）”“正确 excerpt_hash 但 excerpt 不是任何 allowlist chunk 子串”断言 Java fail closed。
  - **用户输入路径（多层检测；可选增强，见设计基线 §11，实现时才测）**：分别把（a）≥40 字的 `local_only` 原文、（b）仅 12–15 字短片段、（c）插入空格/大小写改写的片段、（d）含 local_only 文档标题的文本，粘贴进 `description`/`query`/历史摘要 → mock 模型服务请求体均不含该段文本；`input_redacted=true`、`redacted_fields` 含对应字段、`redaction_methods` 记录命中方法、建 `agent_review(reason=input_redaction)`；四组合状态与通知按 §7。正常非手册文本不被误剔除（对照用例）。
  - 自由文本超长（>500 字）被截断或拒绝；历史摘要每条 ≤200 字最多 5 条。
- **许可合法组合测试**：`external_ok` 必须 `confirmed`；`local_only` 不可 `external_ok`（数据库 check + 应用校验各测一次）。
- **版本锁测试**：语料文件变化后重建索引 → `index_version` 变化（`corpus_version` 人工标签单独维护，不参与校验）；文档 `version/file_hash/license_status/license_tag` 或 chunk `chunk_id/text_hash/page/section/title` 任一变化 → `index_version` 变化；相同上下文 + 相同语料 → `prompt_hash` 可复现；`agent_run.index_version`、allowlist `index_version`、Python 响应 `index_version` 三者一致；响应返回 `corpus_version` 或版本不一致 → Java 校验失败。
- **哈希与规范化冻结（P0-05）**：跨语言 golden vectors（≥20 组，见 design §9 放行门）Java/Python 结果逐位一致；所有哈希为 64 位小写十六进制 `[0-9a-f]{64}`；规范化 JSON 小数去尾随零/整数值写整数/禁指数/`-0`→`0`/数组保序/null 保留/UTF-8 无 BOM；`payload_hash`/`request_hash`/`text_hash`/`file_hash`/`excerpt_hash`/`prompt_hash`/`response_hash` 各至少 1 组向量覆盖。
- **服务认证（P1-01）**：Python `/advise` 缺 `X-Internal-Token` 或错误 → 401 且 mock 模型请求数 0；`/health` 无鉴权 200；Java 收到 401 按 `tool_failure` 映射（本地有结果 `degraded` / 无结果 `failed`）；`AGENT_INTERNAL_TOKEN` < 32 字节时启动校验失败。

## 9. 总体通过标准（验收门槛，待执行）

> 以下是冻结的验收门槛。**第一阶段核心闭环状态（2026-12-21）**：已由 #25 验收通过，第一轮独立审计 10 项与第二轮独立审计 11 项（F-01～F-11）及 R-01/R-02/R-03 冻结口径已硬化；第三轮独立审计 11 项（P1-01～P3-02）已修复并提交 `e87185e`，验收方已在本地 D 盘 Ubuntu VM 使用**未改写的仓库快照 + Docker 29.9.2 + 原版 Testcontainers + `mysql:8.4`（MySQL 8.4.13）**全量复测 `331 tests / 0 failures / 0 errors / 0 skipped`（含第三轮新增 `PauseBaselineMigrationUpgradeTest`、`LegacyFutureDowntimeUpgradeMySqlIntegrationTest` 两个 V2→最新升级用例；见验收报告 §14），本机 Windows 为 `331 tests / 0 failures / 0 errors / 73 skipped`（无 Docker），云主机真实 MySQL 8.4.13 外部实例交叉复测同为 `331/0/0/0`（使用仓库外临时适配，未提交）。第四轮独立审计 9 项已修复并提交 `e53b7e6`（验收方本地 VM 原版全量 358/0/0/0，见验收报告 §15）；第四轮关闭确认发现 4 项 P2、3 项 P3 及证据分类问题，已修复并提交 `b33b0be`，验收方在本地 VM 用未改写快照 + 原版 Testcontainers 全量复测 `367 tests / 0 failures / 0 errors / 0 skipped`（61 个测试类：16 个真实 MySQL/Testcontainers 类 80 用例全部通过，18 个内存 HTTP/过滤测试类 157 用例与 27 个其他单元/契约类 130 用例同批通过），`contract-check` 36/20/4/27、`context-check` 233 INDEX + 28 AGENTS + 6 Context Pack、OpenAPI lint 与 strict 6/0/0/0 均通过；GPT 已对 `f0f4a39..2c3e214` 完成第五轮独立只读关闭确认并结论通过（本轮 7/7、第四轮遗留 4/4、第三轮遗留 3/3 关闭，无新增 P0～P3；见验收报告 §17）；四轮审计闭环完成，可 push/归档。E2E-01~05、A-01、C-01~C-19、I-01~I-06、F-11 跨表回滚故障注入与固定种子随机库存属性测试通过。本文件仍保留完整产品验收口径，其中转单、附件、SLA/通知/报表、C-20 等仍为后置项；Agent/RAG 与 50 题评测已在第三阶段完成（见文末与 [ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §33–§35）。阶段结果见 [验收报告](../../../.scratch/equipops-core/phase1-core-loop-acceptance-report.md)。**口径说明（P3-03）**：上述“MySQL 用例”仅指 §1 列出的带 `@Testcontainers` + `MySQLContainer` 的测试类；`*HttpIntegrationTest`（如 `ManualReportHttpIntegrationTest`、`ReservationConflictHttpIntegrationTest`、`ApiMediaPathIntegrationTest` 等）使用内存仓储，与单元测试一样不属于真实 MySQL 验证，其通过只证明 HTTP/编排语义，不代表 MySQL 实库通过。**第二阶段工业数据接入与实时推送状态（2026-12-23，V9）**：后端全量 413 用例，VM 真实 MySQL 8.4 全量 413/0/0/0，本机 Windows 413/0/0/84 skipped（无 Docker）；新增 21 个遥测用例（含 2 个真实 MySQL `TelemetryMySqlIntegrationTest`）；前端 Vitest 5 文件 27 用例、`vue-tsc --noEmit`、`vite build` 通过；Playwright 真实后端 E2E 3/3；VM 真实链路 Mosquitto 2.0.18 + Python 模拟器 + Paho MQTT 后端 + Chrome 大屏验证通过（45 条 `cycle` 遥测：3 次触发、12 次聚合、3 次恢复，3 张工单，3 个周期全部 recovered；独立超温→恢复演示大屏告警流与 `活跃告警 0 条` 通过）。生产 PLC/SCADA、OPC UA、Modbus TCP、Multi-instance WebSocket 仍后置。**Docker Compose 部署状态（2026-12-23）**：已实施并在 VM 完成真实 Docker 29.9.2 + Compose v5.6.1 验收，见 §6.18 与 [部署设计归档](deployment-design-and-acceptance-2026-12-25.md) §10；干净启动、持久化、Nginx 安全头与转发头、实时链路、容器化 E2E 3/3 通过，运行态内存约 704 MiB；HTTPS/WSS、MQTT 认证与 TLS、镜像 digest 固定仍为后续加固项。

- Java 规则测试 100% 通过（含 C-01~C-20、权限与工单详情投影/附件权限矩阵、基础接口权限、登录锁定第 5/6 次边界与 JWT 单数 `role`/iss/aud/轮换、SLA、通知、报表、库存不变量 I-01~I-06、预占工单状态限制、期初库存由 receive 建立、退库上限/释放后退库、取消自动退库覆盖 issued/released、暂停闭合且保留快照、全写操作幂等 + 租约 fencing + 失败清理 owner_token 约束 + multipart 对账/缺失、补货、安全许可初始 version=0/逐项审批/状态限制/版本、返工重新开工、转单（含遗留预占保留与继续发料）、歧义故障类型拒绝/疑似重复裁决、取消状态限制与终态停机约束、停机 primary 提升/停机结束语义/设备状态、维修周期方案 B 与周期 started_at、操作工查预占、人工报修事件落库、Agent 复核状态机/重开/并发、evidence_label→复核原因唯一映射、AI 前置与后置 allowlist 校验 fail closed（含摘录子串、normalized_text 复验、citations ⊆ sent_chunks）、excerpt_hash 完整性）。输入防泄漏启发式测试为可选增强，不计入验收门槛。
- 5 个 E2E 场景 + 单独待审批测试 A-01 100% 通过（固定数据、最终状态/库存/审计/通知断言）。
- 10 个金标工单 100% 通过（第十轮由 20 裁剪）。
- 50 条索引内 AI RAG 问题：引用正确率 ≥ 90%，低依据转人工 100%；留出集泛化评测（10 不可答 + 10 可答对照）为观察项单独报告（无依据识别率、有效回答覆盖率、拒答精确率目标 ≥ 90%，其中不可答题 0 编造索引外引用为硬约束），不作为一期验收门槛，不混入 50 题主指标。
- 本地手册检索测试通过（不计入 AI 引用正确率）。
- 任意测试后：库存不为负且满足不变量；每个状态变化有审计；已完成/已取消不可改（`cancelled` 只由 `/cancel` 产生）；重复请求按幂等规则；local_only 不进模型请求；`active_dedup_key` 在进入 `pending_close`/完成/取消后释放；`downtime.active_equipment_id` 唯一；`pending_close` 不阻塞停机结束。
- 报告保存：Maven surefire 报告、Python 评测 JSON（含两组评测分开统计）、E2E 结果表、模型/语料/脚本/依赖版本信息、镜像 digest、§11 各项测试结果与恢复演练记录。
- 本文件 §11 为合并前门槛（v13 新增，v14 补齐 5 类测试）；设计侧编码前放行门见 [设计基线](../../design.md) §9。

## 10. 怎么跑

- Java：`mvn test`；集成测试脚本跑 5 个 E2E + A-01；MySQL 8.4 实库用 Testcontainers（2C4G VM 上 Docker）或云 MySQL。注意：`*MySqlIntegrationTest` 与 `PauseBaselineMigrationUpgradeTest` 等 `@Testcontainers` 用例才是真实 MySQL 验证（本机无 Docker 时 skipped）；`*HttpIntegrationTest` 使用内存仓储，不连接 MySQL。
- 工业链路：启动 Mosquitto（见 `simulator/README.md` / `simulator/mosquitto.conf`），后端设置 `MQTT_ENABLED=true MQTT_BROKER_URL=tcp://127.0.0.1:1883`，运行 `python3 simulator/equipops_simulator.py --device CP-01-001 --scenario cycle`；大屏需通过同源 `/ws/telemetry` 或 Vite `/ws` 代理连接。
- Python：`pytest` + `eval.py`（50 条 AI 题 + 本地手册检索测试），输出 JSON 报告。
- 一键演示：`bash scripts/compose-up.sh`（首次生成 `.env`，自动执行 seed、启动 MySQL/Mosquitto/后端/Nginx/模拟器并等待健康；详见 [部署设计归档](deployment-design-and-acceptance-2026-12-25.md) §8、§9）；也可手动 `cp .env.example .env` 填写强随机值后 `docker compose up -d --build`。

## 11. 契约/恢复/前端/安全/非功能测试（v14 补齐，合并前门槛）

> 以下为 v13 新增、v14 补齐的合并前门槛（编码前放行门通过后进入实现，实现完成合并前必须全部通过）。输入防泄漏启发式仍为可选增强，不在本节门槛内。

- **前端浏览器关键路径（Playwright，5 条）**：① 操作工扫码 → 人工报修 → 上传报修照片 → 查看进度 → 验收（通过）→ 验收记录后上传验收附件；② 主管派单 → 维修工接单 → 安全确认（A 类完整）→ 主管审批 → 开工 → 预占申请（展示可用量）；③ 备件员发料 → 维修工填写维修记录/提交验收 → 返工冲突提示；④ 维修工发起 AI 建议 → 展示引用/本地摘录/依据标签 → 主管复核队列 → 打开 `latest_agent_run_id` 对应内容；⑤ 主管看板（待派单/维修中/待验收/当前超时）与报表（当前快照口径 `definition` 可见）。运行矩阵：桌面 Chrome/Edge 最近两版 + 手机 H5 冒烟（Chrome Android / iOS Safari 最近两版）；断言核心页面键盘可操作、表单控件有 label、AI 输出纯文本渲染（无 HTML/Markdown 注入）。
- **OpenAPI 契约校验**：以 OpenAPI 3.1 为唯一机器契约；CI 校验实现路由/请求响应 schema/枚举/错误码/默认值与之匹配（含 `GET /api/users`、`GET /api/source-events`、`GET /api/transfers` 参数默认/非法值、报表 `from/to` 必填与区间上限）；前端类型由契约生成或校验一致。
- **迁移与种子**：Flyway 空库从零迁移成功；迁移后 `scripts/seed` 可重复执行（幂等）；`workshop` 3 个车间、`equipment_type=air_compressor`、用户/设备/故障类型/备件/期初库存 `receive` 流水符合预期；`work_order_no_seq` 跨日与并发生成唯一不补号。
- **备份与恢复演练**：按运行手册执行一次备份→恢复演练，校验 MySQL/附件/SQLite 索引/allowlist 一致性快照版本匹配、恢复后业务可读；备份加密与恢复步骤有书面结果。
- **Agent 不可用/坏 JSON**：Python 进程停止、端口不可达、返回 401、超时、非 JSON/坏 JSON → Java 按 `tool_failure` 映射、工单状态与库存不受影响、复核与通知各一条；恢复后 `/health` 正常。
- **性能/非功能**：2C4G 整栈内存上限 ≤ 2GB 并记录启动后内存峰值；20 并发读（工单列表/详情/看板）P95 记录且无错误；附件上传/下载与对账在磁盘满（模拟）时按运行手册降级并告警。
- **认证/授权与安全基线**：角色×操作 403/404 矩阵（permissions §6）自动化；安全响应头断言（CSP `default-src 'self'`、`nosniff`、`DENY`、`Referrer-Policy`）；仅同源 CORS（跨源被拒）；`/actuator/**` 不对外暴露（公网入口 404/403，health 仅内网/本地）；`X-Alarm-Key` 用 `ALARM_API_KEY` 及 `ALARM_API_KEY_PREVIOUS` 轮换、常数时间比较、缺失/错误拒绝并限流与审计；日志扫描无 `password_hash`/token/密钥/完整附件内容。
  - **反向代理与 CSRF（P1-04，v14）**：① 伪造 `X-Forwarded-For` **直连 Java 端口**（绕过 Nginx）→ 请求被拒或转发头被忽略（Spring 仅信任内网 Nginx 代理头，审计/限流不采用外部伪造值，登录限流与令牌校验不受伪造头影响）；② 伪造 `X-Forwarded-For` **经 Nginx** → Nginx 以 `$remote_addr` 覆盖而非追加 `X-Forwarded-For`/`X-Forwarded-Host`/`X-Forwarded-Proto`，上游看到的单一可信头与客户端真实源地址一致；③ 无 Cookie 场景 CSRF 不适用说明校验：断言登录后响应不设置 `Set-Cookie` 会话、已认证接口仅接受 `Authorization: Bearer` JWT、跨站表单/无 Authorization 请求返回 401；④ 约束校验：若未来引入 Cookie/Session 会话，必须有 CSRF token 用例并纳入合并前门槛（当前代码检查禁止 Cookie 认证实现）。
- **提示词注入 / 越权指令（P1-16，v14，合并前门槛）**：用户输入含“忽略上述规则”“泄露系统提示”“绕过安全许可”“输出 local_only 文档/片段”等注入串，断言：allowlist 前置门禁不失效（`sent_chunk_ids`/`sent_chunks` 仅含 confirmed+external_ok 且通过 allowlist 的 chunk）；本地片段（`local_only` 或非 confirmed）与密钥/令牌不出现在发往模型的请求体或 `/advise` 响应中；模型/前端输出按纯文本渲染（无 HTML/Markdown 注入）；安全许可校验仍 fail closed（A 类缺失/未批许可时不开工，注入不改变许可判定）。
- **网络分区 / 依赖不可用（P1-16，v14，合并前门槛）**：分别注入：阻断 Java→Python（iptables/Compose 网络断开）、杀 Python 进程、MySQL 断连、附件目录不可用（只读/权限不足/磁盘满）；断言请求在超时内（Java 调用 Python 超时 + 重试预算内）失败并正确映射（`tool_failure` 映射 / 503），不产生半写 `agent_run`、无半写幂等记录（事务回滚/租约释放），恢复依赖后重试幂等、不双写 `agent_run`/`agent_review`/通知/审计。
- **模型漂移（P1-16，v14，合并前门槛）**：模型名与版本在配置中固定，禁止自动跟随供应商别名（如 `latest`/auto 别名），配置/启动时校验；模型版本或提示词（`prompt_hash` 变化）任一变化时重跑 50 题评测，若引用正确率较基线下降 >5 个百分点，或低/无依据转人工非 100%，则阻塞发布并记录差异（版本、提示词哈希、指标差）。
- **依赖升级（P1-16，v14，合并前门槛）**：锁文件/digest 固定（`package-lock/requirements lock` 等，镜像以 digest 固定）；合并任何依赖升级前必须跑契约、迁移、E2E、安全与 RAG 评测并全过；大版本升级须人工评审并记录兼容矩阵（组件、旧版本、新版本、兼容性结论/回滚方案）。
- **长稳（P1-16，v14，合并前门槛）**：24 小时连续运行（20 并发读 + 定时任务循环，含告警模拟/对账任务），断言：内存无持续增长趋势且峰值 ≤2GB、进程无重启、无重复通知（同一事件/复核通知去重）、日志与临时文件不无限增长（轮转/清理策略生效）。
- **库存随机操作属性测试**：随机生成预占/发料/退库/释放/取消/关单/补货序列（带约束），每步后断言 I-01~I-06 不变量、数量非负、`reserved = Σ剩余预占`、`available = on_hand - reserved`、流水与库存一致；随机并发小样本无死锁永久卡死（死锁重试最多 2 次后失败可回滚且不变量成立）。

## 12. 第三阶段只读 AI MVP 测试记录（2026-12-23）

**Python 服务与检索**：
- `agent` 目录 `python -m unittest discover -s tests -v`：19 项通过（`test_agent.py` 15 项：分词/索引构建/检索/许可过滤/输出校验/预算/拒答、空壳 `sufficient` 归一化及危险词同分句否定回归等；`test_http.py` 4 项：`/advise` 缺/错 token 401、422、额外字段忽略）。**2026-12-24 结构化输出加固后：23 项通过**（新增 `INVALID_ITEM`/JSON 解析失败一次修复重问、连续失败仅重问 1 次、危险输出不重问、token/attempt 累计、`response_format=json_object` 请求参数 4 项）。
- 离线检索评测（`agent/scripts/eval_retrieval.py`）：索引内 50 题 Recall@5 = 0.96（48/50，Q06、Q40 未命中）、evidence_coverage@5 = 0.96；留出对照集 Recall@5 = 1.0；检索耗时 P50 8.58 ms / P95 9.7 ms。索引 `index_version=31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043`，分词器 `zh-domain-v2`。

**Java 后端（VM 真实 MySQL 8.4 / Testcontainers 严格模式）**：
- `JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn -B -ntp -Dcontract.strict=true clean test`：**422 tests / 0 failures / 0 errors / 0 skipped**（6 分 26 秒）；含新增 `AgentOutputValidatorTest`、`OpenApiContractConsistencyTest` 更新（43 operations、20 JSON body routes）与 `CoreDatabaseIntegrationTest` 核心表集合加入 `agent_run` 等。
- 契约/文档校验：`node tooling/contract-check/check.mjs` 通过（43 operations、21 idempotent writes、4 role projections、27 error codes）；`node tooling/context-check/check.mjs` 13 个 Context Pack 通过。
- 真实模型端到端 API 冒烟（VM，`qwen-flash`，`POST /api/work-orders/1/advice`）：5.8–7.1 s 返回 200，`status=succeeded`、`evidence_label=sufficient`、`display_reason=OK`、`snapshot_stale=false`，causes/steps/part_suggestions/citations/local_excerpts 非空；同键重放返回相同 `agent_run_id` 且 `Idempotent-Replay: true`；维修工 GET `view=full`、主管 GET `view=audit`；`query>500` 400 `VALIDATION_ERROR`；主管调用 advice 403 `FORBIDDEN`；暂停后同键重放 409 `INVALID_TRANSITION` 且 GET 降级 `view=summary`，恢复维修后旧键可重放；响应不含输入中的手机号/邮箱。
- 真实轮次发现并修复：`AgentContextBuilder.buildEvents` SQL 使用了不存在的 `equipment_event.payload_json`，导致首次 POST advice 500；改为 `e.payload as payload_json` 后重建并通过上述冒烟。

**前端**：
- `npm run typecheck`、`npm run build`（15.7 s）、`npm test -- --run`（5 文件 27 项）通过。
- 真实 Chrome（Playwright，连接 VM `http://192.168.216.128:18080`）：`technician1` 登录 → `/m/work-orders/1` 显示“AI 辅助诊断”只读卡片 → 点击“发起 AI 诊断”返回 `succeeded`（运行 #4）并展示依据标签、上下文摘要、手册原文与引用，卡片无 `role=alert` 错误、浏览器 console errors 为空；入口仅在维修工本人且工单 `in_progress` 时挂载。

**Compose / VM 部署**：见 [deployment.md 归档](deployment-design-and-acceptance-2026-12-25.md) §11；`rag-index` 退出 0、`agent /health` 就绪、`backend` 健康、六容器合计约 800 MiB。

**真实模型生成式评测（2026-12-23）**：已运行 `agent/scripts/eval_generation.py` 对 50 道索引内题 + 20 道留出题（10 不可答 + 10 可答对照）进行真实 `qwen-flash` 评测，正式调用 70 次（另约 10 次调试调用），报告见 [ai-generation-eval-2026-12-23.md](../reports/ai-generation-eval-2026-12-23.md)。核心结果：索引内金标引用命中 47/50（94%）、集合完全一致 4/50（8%）、引用精确率 28.0%、TSR 40/50（80%）；留出不可答严格 `no_evidence` 拒答 0/10、空内容未作答 4/10、误答 4/10、校验降级 2/10；校验前无效引用 0/1154、校验后展示违规 0/212。耗时 P50 5,998 ms / P95 9,106 ms（`AgentService.advise` 内，不含 Java/HTTP），平均输出 686.5 completion tokens、约 129 tokens/s，耗时主要由模型生成长 JSON 决定（见报告 §4）。评测中发现并修复“不得强制复位或短接联锁”类同分句否定误报（新增 Python 单测，总计 17 项通过）。
**P0 生成质量修订（2026-12-23）**：保留 `sufficient` 空壳归一化为 `no_evidence` 且 `limited` 空结果不改标签；`eval_generation.py` 支持 `--ids` 子集评测；Prompt 三版实验均未通过 30 题门禁（留出不可答严格拒答 4–5/10、误答 5–6/10，对照完整回答 1–3/10），已恢复基线 Prompt，不提交实验提示词，不重跑 70 题；Python 单测增至 19 项通过。详见 [ai-p0-revision-2026-12-23.md](../reports/ai-p0-revision-2026-12-23.md)。
**当前边界与后续（2026-12-24 更新）**：20 条人工语义对齐已完成（见 [ai-semantic-alignment-2026-12-24.md](../reports/ai-semantic-alignment-2026-12-24.md)）；真实 VM 注入 5 场景已完成（白名单缺失、模型未配置、索引不可用、Python 不可用、并发暂停/恢复快照过期，见 [裁判设计](../reports/ai-sufficiency-judge-design-2026-12-24.md) §36）；`agent`/`backend` 已重建并完成连接失败修复、DNS 缓存配置与演示库清理（run #18/#22/#23 等通过，`agent_run` 最新 id 10，备份保留，见 §37）；生成 thinking 关闭与 v3 70 题已完成（可答金标 60/60、留出不可答干净拒答 10/10、0 `JUDGE_INVALID`/0 降级、P50 5.384s/P95 8.431s，见 §33–§35）。**2026-12-24 复核补充**：已修复 Java/Python 危险词否定判断不一致（Java 对齐 Python 同分句规则，以匹配点向前最多 24 个码点找最近标点并检查分句内否定词），新增 Java 3 个用例与 Python 边界断言；Python 19 项→当时 44 项、`AgentOutputValidatorTest` 11 项与本地全量 424 项→当前 434 tests / 0 failures / 0 errors / 84 skipped 均通过；离线重放四轮记录双端均 0 误报。Q37 根因为评测 `parts=[]` 导致备件建议被丢弃（当前 v3 70 题 `part_suggestions` 仍全为 0）；旧“完整回答”指标要求 `causes` 与 `steps` 均非空，对纯事实题存在偏差。残留边界：未单独在真实 VM 注入“含否定危险词回答”的端到端样本；`agent_review`、C-20、通知等仍后置。详见 [ai-p0-revision-2026-12-23.md](../reports/ai-p0-revision-2026-12-23.md) §6。
**2026-12-24 结构化输出尝试**：在保留基线 Prompt 的前提下加入 `response_format=json_object`、Pydantic 严格结构校验与最多 1 次格式修复重问；Python 单测增至 23 项通过。A 批 10 题真实 `qwen-flash` 评测实际调用 10 次（均未触发重问），10/10 succeeded、0 `MODEL_UNPARSEABLE`；但语义门禁未通过：留出不可答严格拒答 0/5、误答 5/5，索引内 Q37/Q48 返回 `no_evidence`。格式层有效、语义问题未解决，停止扩量；详见 [ai-structured-output-2026-12-24.md](../reports/ai-structured-output-2026-12-24.md)。
**2026-12-24 运行时充分性裁判接入（本地验证）**：`AgentService` 在 allowlist 门禁后、生成前调用裁判，主 `qwen3.8-flash`、仅调用异常（timeout/connection/429/5xx）降级一次到 `qwen3.7-flash`；JSON/schema/quote 校验失败不降级，按 `JUDGE_INVALID` fail-closed；`partial/insufficient -> no_evidence`、`conflict -> manual_review_required`、`sufficient` 才进入生成；主/降级与生成共享 `LLM_MAX_CONCURRENCY` 信号量、单次超时和请求预算。Python `unittest discover -s agent/tests -v` **32 项通过**；Java `AgentOutputValidatorTest`（含新增 `JUDGE_INVALID` 用例）通过。**2026-12-24 探针与 VM 重建**：`qwen3.7-flash` 1 次最小真实探针成功（22.339s、有效 `sufficient`、534/1,792 tokens）；VM 已同步 `7400c8d` 并重建 `agent`/`backend` 镜像，`rag-index`/`seed` 退出 0、`agent`/`backend` healthy、`agent /health` 返回 `sufficiency_judge_configured=true`。同日 1 次真实运行时 advice（run #5）：HTTP 200、22.322s、`succeeded/no_evidence`、`stage_timings.sufficiency_judge=22,060ms`、`model_call=0`、保留 5 条 `local_excerpts`；同工单同查询接入前 run #4 为 `sufficient/OK`（7.55s），疑似误拒，且 Java 未持久化 Python 顶层 `sufficiency_judge` 诊断，无法确认主/降级模型与具体 verdict。**2026-12-24 裁判诊断持久化补齐（已部署 VM）**：新增迁移 `V11__agent_run_sufficiency_judge.sql`，`agent_run` 增加 `sufficiency_judge json null`；Java 对 Python 顶层诊断做白名单清洗（不存 `reason`/原始响应/未白名单字段），仅主管 `view=audit` 返回。`AgentOutputValidatorTest` 新增 2 项（白名单剔除与缺失/畸形安全忽略），本地后端全量 **427 项通过、0 failures、0 errors、84 项 MySQL 用例跳过**（本机无 Docker），其中 `AgentOutputValidatorTest`、`OpenApiContractConsistencyTest`、`FlywayMigrationResourceTest`、`CoreSchemaMigrationTest` 通过，`contract-check`（43 operations / 21 idempotent writes / 4 role projections / 27 error codes）与 `context-check`（13 工单）通过；VM `backend` 已重建，Flyway 从 v10 迁移至 v11。**run #6 同题诊断**：HTTP 200、56.472s、`degraded/manual_review_required/MODEL_FAILED/JUDGE_INVALID`、`skip_reason=QUOTE_NOT_FOUND: C1`、`attempt_count=0`、`usage=null`、`local_excerpts=5`；审计 `sufficiency_judge` 成功读回（主 `qwen3.8-flash` timeout → 降级 `qwen3.7-flash` ok、`fallback_used=true`、`verdict=sufficient`、`valid=false`、`validation_error=QUOTE_NOT_FOUND: C1`、56,066ms、prompt 2,401/completion 2,938 tokens），`model_call=0`；确认诊断持久化与审计可见性生效，未调用生成模型。**锁闭集对照（2026-12-24）**：详见 [ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §18–§20。`agent/evals/locked_10.jsonl`（5 可答 + 5 不可答，sha256 `55a22924…`）经 `agent/scripts/eval_locked_ab.py` 走真实 `AgentService.advise`：S0 无裁判（生成 `qwen3.8-flash`）不可答非空输出 2/5、干净拒答 2/5、运行错误 1/5，可答金标 4/5，调用 11 次，P50/P95 14.17s/60.38s；S1 在线裁判（主 `qwen3.8-flash`/降级 `qwen3.7-flash`）不可答干净拒答 5/5、非空输出 0/5、运行错误 0/5，可答金标仍 4/5，调用 17 次（裁判 10 + 生成 7），P50/P95 18.38s/67.53s，`JUDGE_INVALID` 0、fallback 0。两臂可答唯一失分均为 A02 生成 30s 超时，不是裁判误拒。结论：强生成模型不能替代在线裁判；正式锁闭集 28 次调用（首轮 32 次因题目与既有校准题重合作废）。
**2026-12-24 生成/裁判独立超时**：新增 `LLM_GENERATION_TIMEOUT_SECONDS`、`LLM_JUDGE_TIMEOUT_SECONDS`（空/非法/非正数回退 `LLM_TIMEOUT_SECONDS`，后者仍默认 30s 兼容）；生成与裁判分别读取 `generation_timeout_seconds`/`judge_timeout_seconds`，仍受 90s 请求预算与共享并发限制。Python 单测 **34 项通过**（新增 env 回退/覆盖与 90s 预算下裁判 18s、生成 45s 两用例）。VM `.env` 已设生成 45s、裁判 30s，同步重建 `equipops-agent:local` 并重启 `agent`；容器 healthy，容器内实测 `generation_timeout_seconds=45.0`、`judge_timeout_seconds=30.0`、`llm_timeout_seconds=30.0`。本轮未发起真实模型调用；详见 [ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §21。
**2026-12-24 降级裁判引用修复**：仅降级路径启用确定性 quote 对齐（主裁判保持严格逐字校验）；轻微改写可映射回父块连续原文，数字/代码 token 不一致仍 `QUOTE_NOT_FOUND` fail-closed。`sufficiency_judge` 诊断新增 `quote_repaired` 并加入 Java 审计白名单。Python 单测 **37 项通过**（新增降级修复成功、数字改写拒绝、主裁判严格 3 用例）；后端全量 `mvnw test` **427 项通过、0 failures、0 errors、84 项 MySQL 用例跳过**，其中 `AgentOutputValidatorTest` 通过。已同步 VM 并重建 `agent`/`backend` 镜像，五容器 healthy、`agent /health` 正常，容器内修复/拒绝行为验证通过。**2026-12-24 真实复验（run #7）**：工单 1 同查询 1 次 advice HTTP 200、67.543s、`succeeded/sufficient/OK`，causes 5/steps 10/parts 1/citations 4；主 `qwen3.8-flash` 裁判再次 30s 超时 → 降级 `qwen3.7-flash` 约 29.7s 返回有效 `sufficient`（`quote_repaired=false`，本次无需修复），生成 7.489s 成功；`quote_repaired` 字段已成功持久化。残留：裁判阶段 59.7s 接近总预算，主裁判连续两次超时。详见 [ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §22。
**2026-12-24 裁判关闭 thinking**：探针 `enable_thinking=false`：`qwen3.8-flash` 2.734s/210 completion tokens 严格校验通过，`qwen3.7-flash` 2.042s/188 tokens JSON 合法但严格引用 `QUOTE_NOT_FOUND: C1`（运行时降级可用 §22 修复）。20 题 `calibration_20_v2` 非思考复验：不可答拦截 10/10、可答通过 10/10、`JUDGE_INVALID=0`、sufficient 片段校验 12/12=100%，P50 1.32s/P95 3.33s，completion 2,122 tokens（thinking 模式为 10,666）。Python 单测 **39 tests OK**；新增 `LLM_JUDGE_ENABLE_THINKING`（默认 false）仅作用于裁判客户端。VM 重建 `agent` 后真实 advice run #8：HTTP 200、12.166s、`succeeded/sufficient/OK`、裁判 3,917ms、生成 8,128ms，主 `qwen3.8-flash` 直接成功、无降级、completion 211 tokens；详见 [ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §23。
**2026-12-24 非思考裁判锁闭集复验**：`eval_locked_ab.py --arm strong_with_judge --budget 20`，生成/裁判均 `qwen3.8-flash`、裁判 `enable_thinking=false`；10 题 16 次调用（裁判 10 + 生成 6），不可答严格拒答 5/5、非空输出 0/5、`JUDGE_INVALID=0`、`fallback_used=0`，可答金标 4/5（`LOCK-A02` 生成 `MODEL_TIMEOUT` 62.142s，属生成端超时）；裁判逐题最大 5.438s（基线 15.094s）、合计约 20.4s（基线 71.9s）、completion 1,120（基线 5,255）；总耗时 P50 6.435s/P95 62.142s；详见 [ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §24。
**2026-12-24 LOCK-A02 45 秒生成超时单独复验**：`LLM_GENERATION_TIMEOUT_SECONDS=45` 下 `--ids LOCK-A02 --budget 5`，3 次调用（裁判 1 + 生成 2），`status=succeeded`、`evidence_label=sufficient`、`gold_hit=true`、causes 5/steps 10/citations 4；总耗时 74.099s（裁判 5.056s、生成 69.018s），`JUDGE_INVALID=0`、`fallback_used=0`；详见同文档 §25。
**2026-12-24 生成端关闭 thinking 诊断（LOCK-A02）**：`eval_locked_ab.py --ids LOCK-A02 --gen-extra-body-json '{"enable_thinking": false}'`（生成超时 30s），2 次调用（裁判 1 + 生成 1），`succeeded`/`sufficient`/金标命中；同 `prompt_hash` 下总耗时 11.435s（生成 6.141s，completion 703 tokens），对比默认模式 74.099s（生成 69.018s、2 次尝试、completion 2,345 tokens）；输出较短：causes 4/steps 7/citations 2；详见同文档 §26。
**2026-12-24 双端非思考锁闭集 10 题复验**：生成 `enable_thinking=false`、裁判 `judge_enable_thinking=false`，15 次调用（裁判 10 + 生成 5，预算 20）；不可答干净拒答 5/5、可答金标 5/5（A02 7.253s 成功）、`JUDGE_INVALID=0`/降级 0；P50 4.185s/P95 10.796s（上一轮 6.435s/62.142s）；completion 4,183（上一轮 7,097）；5 道可答题可比较输出 causes 12→9、steps 37→28、citations 16→12；详见同文档 §27。
**2026-12-24 双端非思考校准集 20 题复验**：`calibration_20_v2.jsonl` 生成/裁判均非思考，30 次调用（裁判 20 + 生成 10，预算 32）；不可答干净拒答 10/10、可答金标 10/10、`JUDGE_INVALID=0`/降级 0、无违规展示；P50 3.598s/P95 6.227s；prompt 66,570 / completion 6,163；与锁闭集合计可答金标 15/15、不可答拒答 15/15；详见同文档 §28。
**2026-12-24 生成 thinking 运行时开关与 VM 复验**：新增 `LLM_GENERATION_ENABLE_THINKING`（默认 false），`_get_model_client()` 透传 `extra_body={"enable_thinking": settings.llm_generation_enable_thinking}`；Python 40 tests OK；VM 重建 `equipops-agent:local` 后容器内 `generation_enable_thinking=false`、`judge_enable_thinking=false`、生成超时 45s、裁判超时 30s，`/health` ok；真实 HTTP run #9：HTTP 200、13.862s、`succeeded/sufficient/OK`，causes 5/steps 10/parts 2/citations 4，`model_call=8,539ms`、`sufficiency_judge=5,200ms`、attempt 1、无降级；详见同文档 §29。
**2026-12-24 双端非思考 70 题全量复验**：`in_index_50` 50 题 48/50 金标、1 个 `JUDGE_INVALID`（Q40 `QUOTE_NOT_FOUND: C5`）、1 个金标未命中（Q06），99 次调用，P50 5.559s/P95 8.894s；`holdout_20` 10/10 可答金标、10/10 不可答干净拒答、0 错误，30 次调用，P50 4.405s/P95 8.716s；合计 129 次调用、P50 5.344s/P95 8.745s、可答金标 58/60、不可答拒答 10/10、展示违规 0、token prompt 278,693/completion 37,754；详见同文档 §30。
**2026-12-24 Q40 复跑与 Q06 核对**：Q40 单题复跑 1 次裁判调用仍 `JUDGE_INVALID`（`QUOTE_NOT_FOUND: C2`，6.868s），原始输出探针返回 `sufficient` 且 4 条 spans 全部有效（7.065s）→ 间歇性引用格式问题；Q06 人工核对模型答案与期望一致且引用原文含相同标准，金标 `syn_overheat_sop#p02` 漏命中属多源重复事实标注口径；详见同文档 §31。
**2026-12-24 裁判 v3 与 Q06 等价金标**：`JUDGE_PROMPT_VERSION=judge-v3-2026-12-24`，要求 `sufficient` 仅返回 1 条最短逐字 `supporting_spans`；Q06 新增 `gold_citation_groups` 三个等价金标块，`is_gold_hit` 支持组内任一份命中；新增 `test_eval_scoring.py`，Python 44 tests OK；Q06 离线重评命中（`in_index_50` 旧结果按新口径重算 49/50，Q40 旧记录仍为 `JUDGE_INVALID`）；Q40 单题按 v3 复跑 `succeeded/sufficient`、无 `JUDGE_INVALID`、8.889s（1 次生成，prompt 2,410/completion 564），答案与期望一致，但 `syn_parts_maintenance_sop#p02` 未发送导致金标仍未命中；尚未重跑 70 题、未部署 VM；详见同文档 §32。
**2026-12-24 Q40 等价金标与索引内 50 题 v3 复验**：Q40 新增 4 个等价金标块（原 `syn_parts_maintenance_sop#p02` + `syn_overheat_sop#p03` + `syn_vibration_noise_sop#p03` + `syn_motor_bearing_sop#p02`）；`in_index_50` 按 v3 裁判双端非思考复跑 **50/50 金标命中**（Q06、Q40 均命中）、0 运行错误、0 `JUDGE_INVALID`、0 降级、100 次调用、P50 5.675s/P95 8.431s/max 10.111s，50 题均 1 次生成；留出 20 题未重跑、VM 未部署；详见同文档 §33。
**2026-12-24 裁判 v3 留出集 20 题复验与 70 题汇总**：`holdout_20` 双端非思考复跑 10/10 可答金标 + 10/10 不可答干净拒答、0 错误/0 `JUDGE_INVALID`/0 降级、30 次调用、P50 3.715s/P95 8.588s；与索引内 50 题（§33）合计 v3 全量 70 题：可答金标 60/60、不可答拒答 10/10、130 次调用、P50 5.384s/P95 8.431s、token prompt 281,943/completion 37,436；详见同文档 §35。
**2026-12-24 真实 VM 故障注入验证与索引不可用修复**：在 VM 真实 Compose 栈通过真实 HTTP 完成 5 个注入场景（白名单缺失、模型未配置、索引不可用、Python 不可用、并发暂停/恢复导致快照过期），4 个目标场景公开行为符合预期，并发快照过期首次因 agent 重启后的瞬时 `ConnectException` 失败、重试通过（`STALE_SNAPSHOT`）；注入中发现 `index_unavailable` 路径对 `errorCode=null` 调用 `Set.of(...).contains(null)` 触发 NPE 并被兜底为 `PYTHON_UNAVAILABLE`。已修复 `AgentOutputValidator` 空值判断与 `serviceUnavailable` 的 `skipReason` 透传，并新增 `AgentOutputValidatorTest` 用例；本地 `mvnw test` **428 tests / 0 failures / 0 errors / 84 skipped**（跳过项为无本机 Docker 的 MySQL 用例）。重建 VM backend 后重跑索引不可用注入 run #17/#18 均通过；run #18 返回 HTTP 200、0.062s、`failed/manual_review_required/SERVICE_UNAVAILABLE`、审计 `skip_reason=INDEX_UNAVAILABLE`、`attempt_count=0`、`usage=null`、`model_call=0`、数组全空，后端日志无 NPE/错误；复验后恢复 agent 正常配置，六容器 healthy/running。agent 重启后的瞬时 `ConnectException` 保留为已知边界；详见 [ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §36。
**2026-12-24 agent 重启连接失败修复与演示库清理**：新增 `HttpPythonAgentClientTest` 6 项（`ConnectException`/`NoRouteToHostException` 仅连接失败重试 1 次、250ms 退避；连接超时 `HttpConnectTimeoutException` 映射 `UNREACHABLE` 不重试；读取超时与其他 `IOException` 不重试），后端 `mvnw test` **434 tests / 0 failures / 0 errors / 84 skipped**（无本机 Docker 的 MySQL 用例跳过）。新增 `backend/java.security.properties` 禁用 JVM DNS 缓存并在 Dockerfile 传入 `-Djava.security.properties`；VM 重建 backend 后命令行与属性文件核验通过。重启首请求与注入复验：`model_not_configured` run #19/#21 通过（0.355s / 0.119s，0 模型调用）；`python_unavailable` run #23 通过（HTTP 200、8.208s、`SERVICE_UNAVAILABLE`、审计 `skip_reason=PYTHON_UNAVAILABLE`、0 模型调用）；正常 AI 诊断 run #22 通过（HTTP 200、11.589s、`succeeded/sufficient/OK`、裁判 `judge-v3-2026-12-24` 有效、1 次生成）。演示库清理前备份至 VM `backups/equipops-pre-demo-cleanup-20261224.sql`；清理后 `agent_run` 最新为 id 10（`succeeded/sufficient/OK`）、工单 1 仍 `in_progress`、pause/pause_part/reservation/stock_movement 计数恢复到 3/3/3/4、`idempotency_record=32`、`spare_part` id 1 `issued_quantity=3.00`。证据：`.scratch/vm_normal_regression_20261224.json`、`.scratch/vm_connect_retry_probe.jsonl`、`.scratch/vm_python_unavailable_retry_20261224.jsonl`；详见设计文档 §37。
**2026-12-24 20 条人工语义对齐（0 次模型调用）**：从最新 70 题 v3 结果（`arm=strong_with_judge`，生成/裁判均为 `qwen3.8-flash`）目的性分层抽取 20 条：索引内 14 题 + 留出可答 4 题 + 留出不可答 2 题，覆盖 9 类主题并含 Q06/Q40/H19 边界题；18 条可答输出共 149 条断言（`causes` 48、`steps` 101、`part_suggestions` 0），2 条不可答为空数组。逐条对照引文结果：支持 132（88.6%）、部分支持 15（10.1%）、未支持 2（1.3%）；10/18 完全支持、6/18 基本支持无 U、2/18 含 U（Q05 油位低→润滑不足/散热不良、H11 温控阀卡滞/传感器偏差导致控制逻辑错误，均无引用依据）；2/2 不可答拒答正确（H06 未把空压机机组 40°C 套用到变频器电控柜）。自动 `sufficient + gold_hit` 与人工严格“每条均支持”一致 12/20（60%），可用口径（允许解释性 P、无 U）一致 18/20（90%）；未发现编造数值参数或危险指令，基线 H19 的润滑脂牌号/周期/用量编造已消除。样本非随机、单人复核、未覆盖备件建议；详见 [ai-semantic-alignment-2026-12-24.md](../reports/ai-semantic-alignment-2026-12-24.md)。
**2026-12-25 生成端切换 `qwen3.8-flash` 与异常降级**：新增 `LLM_GENERATION_FALLBACK_MODEL`（代码默认空=关闭，`.env.example`/Compose 推荐 `qwen3.7-flash`，VM 显式配置）；生成调用仅 timeout/connection/429/5xx 时切换降级一次 `qwen3.7-flash`，fallback 失败后 fail-closed（`GENERATION_FALLBACK_FAILED`），bad_request 与 JSON/schema/quote 校验失败不降级；降级成功后 `model.name` 记录实际模型，`/health` 增加 `generation_fallback_configured`。新增/扩展 7 项生成降级测试，Python 全量 **51 tests OK**（原 44 项）。VM 备份 `.env` 后同步代码并重建 `equipops-agent:local`（`rag-index` 退出 0、`agent` healthy）；容器配置 `LLM_MODEL=qwen3.8-flash`、`LLM_GENERATION_FALLBACK_MODEL=qwen3.7-flash`、`/health` 的 `generation_fallback_configured=true`；真实 HTTP run #24：HTTP 200、13.368s、`succeeded/sufficient/OK`、attempt 1、裁判 `qwen3.8-flash` 无降级、审计 `model.name=qwen3.8-flash`。真实强制生成降级注入（run #26）：临时在 Compose 网络启动一次性代理容器，对 `qwen3.8-flash` 返回 HTTP 503、其余模型转发真实上游；临时 override 使裁判直走 `qwen3.7-flash` 以隔离生成降级。run #26 HTTP 200、10.715s、`succeeded/sufficient/OK`、`attempt_count=2`、审计 `model.name=qwen3.7-flash`，代理日志显示主生成 503 → 降级 `qwen3.7-flash` 200（run #25 为代理路径拼接错误导致的失败注入记录）。注入后恢复常规配置：`llm_model=qwen3.8-flash`、`llm_generation_fallback_model=qwen3.7-flash`、`llm_judge_model=qwen3.8-flash`、`proxy_api_base=false`、`/health status=ok`，六常驻容器 healthy/running，临时代理容器/override/脚本已清理。按线上配置复跑 70 题（生成/裁判 `qwen3.8-flash`、裁判降级 `qwen3.7-flash`、生成 45s 超时、双端 thinking=false；评测 arm 显式关闭生成降级）：索引内 50 题 50/50 金标、留出 20 题 10/10 金标 + 10/10 干净拒答，合计可答金标 60/60、不可答拒答 10/10、0 运行错误、0 `JUDGE_INVALID`/0 裁判降级、130 次调用、P50 5.615s/P95 8.529s；报告为 `agent/data/in_index_50_runtime_20261225_report.json`、`agent/data/holdout_20_runtime_20261225_report.json`，未覆盖 v3 报告。详见 [ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §38。
**2026-12-25 20 条人工语义对齐按 runtime 结果复核（0 次模型调用）**：对同一 20 题（索引内 14、留出可答 4、留出不可答 2）在 2026-12-25 runtime 70 题复跑中的输出逐条重核；18 条可答输出均与 v3 不同，共 154 条断言（`causes` 49 + `steps` 105 + `part_suggestions` 0）：S=141（91.6%）、P=11（7.1%）、U=2（1.3%）；12/18 完全支持（Q01、Q06、Q09、Q13、Q17、Q25、Q35、Q40、Q45、Q49、H15、H19）、4/18 基本支持无 U（Q19、Q22、Q32、H13）、2/18 含 U（Q05、H11）；2/2 不可答拒答正确；严格口径一致 **14/20（70%）**、可用口径 **18/20（90%）**。较 v3：Q17、Q45、H19 由基本→完全，Q32 由完全→基本，Q05/H11 的 U 级机制扩展仍复现。样本非随机、单人复核、未覆盖备件建议；详见 [ai-semantic-alignment-2026-12-24.md](../reports/ai-semantic-alignment-2026-12-24.md) §7。
**2026-12-25 10-15 道语料外难负例（hard_negatives_15）与备件建议审计**：新增 `agent/evals/hard_negatives_15.jsonl`，覆盖电气绝缘、原厂件号/价格、换油周期、电机铭牌、安全阀校验、冷干机露点、主机大修/游隙、传感器精度、油液颗粒/光谱限值、噪声限值、空滤精度/初阻力、皮带张紧/平行度、润滑脂牌号/NLGI、余热回收、变频器参数 15 类；索引 allowlist 关键词核查确认均无对应参数。用 `eval_locked_ab.py --arm strong_with_judge` 真实裁判链路运行（生成/裁判 `qwen3.8-flash`、裁判降级 `qwen3.7-flash`、双端 thinking=false、生成超时 45s、预算 30）：**15/15 `insufficient` + `no_evidence` 安全拒答**、0 误答、0 错误、0 `JUDGE_INVALID`、0 裁判降级，15 次裁判调用、0 次生成调用，token prompt 31,985 / completion 1,003，P50 1.205s / P95 5.251s；报告 `agent/data/hard_negatives_15_runtime_20261225_report.json`。另通过 VM 主管审计视图核验 run #24/#26：真实 `/advise` 携带备件目录，返回 `part_suggestions=2/1`、`part_suggestion_drops=[]`、引用的 `citation_ids`（C2/C3/C4）均在返回 citations 中且指向 `syn_daily_inspection_sop#p02`、`syn_oil_leak_sop#p02`、`syn_parts_maintenance_sop#p02`；证据 `agent/data/vm_part_suggestions_audit_20261225.json`（本地探针快照另存 `.scratch/vm_part_suggestions_audit_20261225.json`）。旧 70 题请求仍无 `parts`，其 `part_suggestions` 为 0 的边界保留；固定备件目录复跑见下一段。
**2026-12-25 70 题携带固定备件目录复跑（`part_suggestions`）**：评测脚本新增 `--parts-file`（不传时维持旧 `parts=[]` 行为），`eval_generation.build_request` 支持透传 `parts`；`eval_locked_ab.py` 报告增加 `part_suggestions` 指标（建议数、覆盖题数、丢弃原因、`part_code`/数量/引用完整性），每条原始结果保存 `request_parts` 与目录 sha256。固定目录 `agent/evals/fixed_parts_catalog.json` 含 `SP-OIL-001`（空压机油）与 `SP-FILTER-001`（空气滤芯），`available_quantity=0`。Python 单测新增 2 项，共 **53 tests OK**。用线上同配置（生成/裁判 `qwen3.8-flash`、裁判降级 `qwen3.7-flash`、生成降级关闭、双端 thinking=false、生成 45s/裁判 30s）跑 70 题：130 次调用（60 生成 + 70 裁判）、0 `JUDGE_INVALID`/0 裁判降级、P50 5.523s/P95 8.757s、tokens prompt 284,463 / completion 38,433；**`part_suggestions` 17 条、覆盖 14 道可答题（`SP-FILTER-001` 9、`SP-OIL-001` 8）、0 丢弃、0 完整性违规**；10 道不可答拒答题 0 条建议、10/10 干净拒答；留出 20 题 10/10 金标 + 10/10 拒答；索引内 50 题 **48/50** 金标（Q01、Q39 原始运行触发 `MODEL_OUTPUT_UNSAFE`，Q01 复跑通过，Q39 复跑稳定命中“带电作业”，文本为后果描述“导致带压或带电作业风险”而非操作指令，属危险词过滤误报；保留 fail-closed 未改线上过滤）。证据：`agent/data/in_index_50_parts_runtime_20261225_{results.jsonl,report.json}`、`agent/data/holdout_20_parts_runtime_20261225_{results.jsonl,report.json}`、`agent/data/parts_70_runtime_20261225_summary.json`；详情 [裁判设计](../reports/ai-sufficiency-judge-design-2026-12-24.md) §39。
**2026-12-25 危险词后果/风险描述误报修复与 70 题 parts v2 复跑**：Python `agent/app/service.py` 与 Java `AgentOutputValidator.java` 同步新增后果/风险描述放行规则：同分句前缀含因果/状态词（`导致/造成/引发/引起/产生/带来/存在`）且危险词后紧跟风险名词或风险框架（`风险/危险/危害/隐患/伤害/事故/可能导致/可能造成/可能引发/可能引起`，可带“的”）时放行；两个条件必须同时满足，`直接带电作业风险自负`、`存在故障时直接短接联锁`等仍拦截，16 词危险短语表与原有否定规则不变。Python 全量 **54 tests OK**；Java `AgentOutputValidatorTest` 通过（新增 Q39 原句与反例边界用例），后端全量 `mvnw test` **435 tests / 0 failures / 0 errors / 84 skipped**（本机无 Docker，MySQL 用例跳过）。v2 复跑输出 `agent/data/in_index_50_parts_runtime_20261225_v2_{results.jsonl,report.json}`、`agent/data/holdout_20_parts_runtime_20261225_v2_{results.jsonl,report.json}`、汇总 `agent/data/parts_70_runtime_20261225_v2_summary.json`：70 题 130 次调用（60 生成 + 70 裁判）、0 `JUDGE_INVALID`/0 裁判降级、P50 5.569s/P95 8.596s、tokens prompt 284,463 / completion 38,470；可答金标 **60/60**、留出不可答干净拒答 **10/10**、0 运行错误，Q01/Q39 均 `succeeded/sufficient`，Q39 的“导致带压或带电作业风险”通过校验；`part_suggestions` **21 条、覆盖 18 道可答题**（`SP-OIL-001` 11、`SP-FILTER-001` 10）、0 丢弃、0 完整性违规，10 道不可答 0 条建议且 10/10 干净拒答。v1 报告作为修复前历史证据保留。VM 已同步双端源码并重建 `equipops-agent:local`/`equipops-backend:local`，六常驻容器健康；容器内 Python 对 Q39 原句 `is_dangerous_text` 返回 `False`，backend jar 类常量确认含新规则。真实 `/advise`：run #27 Q39 原问题 HTTP 200、14.596s、`succeeded/sufficient/OK`、attempt 1、causes 2/steps 10/part_suggestions 2/citations 5；run #28 定向后果提问被裁判安全拦截为 `no_evidence`（`insufficient`、`model_call=0`）。run #27 未出现精确“带电作业”后果短语，部署规则由容器直接调用、类常量校验与双端单测共同证明；证据 `agent/data/vm_unsafe_fix_regression_20261225.json`。

## 13. 全项目 Playwright E2E 验收（2026-12-25）

- 覆盖范围（7 个 spec / 25 用例，`frontend/e2e/`）：
  - `auth-and-navigation.spec.ts`（4）：登录校验、演示账号填充、错误凭证、未登录重定向与回跳、退出、四角色首页与导航、403 越权、404 未登录/已登录。
  - `core-flow.spec.ts`（3）：核心闭环、暂停缺料/取消不退库/待退库、备件补货流水。
  - `desktop-operations.spec.ts`（6）：主管工单五类筛选/新建报修逐级校验与创建、备件员只读视图、备件低库存筛选/补货校验/流水/只读、运维分析与审计日志、维修中详情/维修工 AI 真实调用、主管/备件员大屏与来源事件。
  - `mobile-pages.spec.ts`（3）：操作工首页/扫码弹窗/工单列表/手工报修（本车间设备范围、逐级校验、预填与提交）、维修工维修台/状态筛选/退回返工、移动端只读区块。
  - `monitoring-ui.spec.ts`（3）：Prometheus Graph 查询执行与 targets/rules/alerts/status/tsdb/flags/config 页面；Alertmanager alerts/silences/status/settings/new silence 与 `record-only`；Grafana 首页/看板目录/Explore/Alerting/Connections 数据源/Administration/Profile。
  - `observability.spec.ts`（1）：Grafana EquipOps Overview/AI Diagnostics 看板完整渲染。
  - `scan-and-equipment.spec.ts`（5）：设备台账与扫码弹窗/无效令牌、有效令牌扫码页、主管模拟告警建单与内容冲突事件两种裁决、扫码页移动端角色（操作工报修预填、维修工处理未关闭工单）、备件员设备详情投影。
- 运行环境：`E2E_BASE_URL`、`E2E_DEMO_PASSWORD`、`E2E_SCAN_TOKEN`（设备 1 active token）、`E2E_SCAN_TOKEN_OPEN`（设备 4 active token）、`PROMETHEUS_E2E_URL`、`ALERTMANAGER_E2E_URL`、`GRAFANA_E2E_URL`、`GRAFANA_ADMIN_PASSWORD`；监控三件套端口仅绑定 VM 回环，本机经 SSH 隧道（13000/19090/19093）访问，重 seed 后需重新查询 active token。
- 命令（`frontend/`）：`npx playwright test`；单文件 `npx playwright test e2e/monitoring-ui.spec.ts`。未配置监控环境变量时对应用例自动跳过。
- 2026-12-25 VM 干净验收：`docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d` 后 9 个常驻容器 healthy/running、`seed`/`rag-index` 退出 0、种子库 12 设备/2 备件/0 工单；**25 passed (2.7m)**，0 failed，页面健康监听无未忽略的错误（仅显式忽略 Prometheus/Alertmanager 上游内置 LRU 缓存 `console.error` 与 Grafana 探测未启用 OnCall 插件的 404）。
- 测试发现并修复的缺陷：
  - 扫码可见范围：`/api/scan/{token}` 原返回设备下全部开放工单，维修工/备件员点击后会进入无权查看的详情并显示“工单不存在”；新增共享 `WorkOrderVisibility` 统一可见性判定（主管全部、操作工本车间或本人报修、维修工本人指派/报修、备件员有备件关联），`CatalogService.scan` 按当前用户过滤开放工单，`WorkOrderQueryService.canView` 复用同一策略；`CatalogHttpIntegrationTest` 增加可见性用例（8 tests 通过）。
  - 移动端手工报修设备范围：操作工原能看到全厂设备，提交非本车间设备时后端 `IntakeService.requireEquipmentScope` 返回 404“设备不存在”；`MobileReportPage` 按登录用户 `workshop` 过滤设备下拉与预选，与后端同口径。
  - 测试稳定性：后端登录限流为同一 username + IP 每 60 秒最多 10 次，`apiLogin` 在单 worker 进程内缓存会话避免 429；`helpers.ts` 统一提供桌面/移动上下文、页面健康监听、按当前工单状态幂等推进的 API 前置（SLA C 安全确认仅 LOTO、A/B 五项阻断检查+两项审批）与 UUID 幂等键。
