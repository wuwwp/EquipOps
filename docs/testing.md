# EquipOps 测试设计（一期 v5）

> 配套：[设计基线](design.md)、[领域数据模型](domain-model.md)、[角色权限矩阵](permissions.md)、[API 契约](api.md)、[SLA、通知与报表口径](operations-rules.md)。
> 覆盖：返工重新开工与许可重置、暂停许可闸门、开工/恢复许可版本竞态、退库上限与释放后退库、库存锁顺序、幂等租约 + fencing、停机唯一/primary 并发、故障类型命名与歧义拒绝、附件归属、Agent 失败状态唯一映射与输入防泄漏、JWT iss/aud/轮换、数据库唯一约束。

## 1. 测试对象分开命名

| 测试对象 | 数量（一期） | 存哪 | 用途 |
|---|---:|---|---|
| 规则测试 | 按用例数 | JUnit | 状态机、并发、库存、安全、权限、SLA、通知、报表、幂等、登录、Agent 状态映射 |
| 端到端场景 | 5 + 1 个待审批测试 | 集成测试/脚本 | 正常、缺备件、返工、重复告警、LOTO 阻断；待审批单独测 |
| 金标工单 `golden_work_orders` | 20 | JSONL/DB fixture | 标准结论、状态、库存、审计、通知（进入实现前编写） |
| RAG 评测问题 `rag_eval_questions` | 50（约 80% 中文） | JSONL | 只测 `confirmed + external_ok` 语料的 AI 引用 |
| 本地手册检索测试 | 单独 | JSONL/测试 | 测 `local_only` 手册的本地检索/展示，不计入 AI 引用正确率 |
| 合成工单 | 二期 100 | JSONL | 增强评测 |

## 2. 测试用例模板

每条测试必须包含：测试编号、初始数据（设备编号、工单、库存、角色、时间点）、操作人、请求头（`Idempotency-Key`；安全许可为 `expected_version`；开工/恢复为 `expected_permit_version`）、请求参数、预期 HTTP 结果与错误码、预期工单/安全许可/停机/设备状态、预期库存（现有/预占/可用/已发料/已退库/已释放）、预期审计日志、预期通知、清理方式。E2E 写死设备编号、备件数量、时间点和最终库存。

## 3. 时钟注入

- 业务代码使用 `Clock` 抽象；测试注入固定时钟。
- 300 秒去重、SLA 80% 提醒、超时升级、幂等租约到期用 `TestClock` 快进。
- Python 评测固定随机种子、模型温度 0；记录模型名/版本、提示词哈希、语料版本/索引版本、评测脚本版本、依赖版本、Docker 镜像 digest。

## 4. 并发测试（唯一预期）

| 编号 | 场景 | 并发 | 唯一预期 |
|---|---|---|---|
| C-01 | 10 个维修工同时接同一张“已派单”工单（不同幂等 key） | 10 | 1 个 200 成功；9 个 409；最终 `accepted`，`assigned_to` 唯一 |
| C-02 | 10 个请求同时预占仅剩 1 件的备件（不同幂等 key） | 10 | 1 个 201 成功；9 个 409；`reserved=1`、`available=0`、`on_hand=1` |
| C-03 | 两个请求同时发料同一预占（数量都 ≤ 剩余） | 2 | 1 个成功；另 1 个 409；`reserved_quantity` 不为负；`stock_movement` 只有 1 条 issue 成功记录 |
| C-04 | 同一设备同故障 10 个并发告警（不同 `source_event_id`，300 秒内） | 10 | 只建 1 张开放工单：首个 201，其余 9 个 200 返回原工单；`work_order_source_event` 有 10 行关联（唯一 `(source_type, source_event_id)`） |
| C-04b | 同一 `(source_type, source_event_id)` 重复到达 10 次（同 payload_hash） | 10 | 只建 1 张工单、1 行来源事件；重复请求返回原工单，状态码 200，`duplicate=true` |
| C-04c | 同一 `(source_type, source_event_id)` 但 payload_hash 不同 | 2 | 1 个成功；另 1 个 409 `SOURCE_EVENT_CONFLICT` |
| C-05 | 10 个并发发料导致库存为负 | 10 | 不允许负数；条件更新失败返回 409 |
| C-06 | 10 个并发请求创建同设备同故障工单（不同幂等 key） | 10 | 只建 1 张开放工单：首个 201，其余 9 个 200 返回原工单；无重复建单 |
| C-07 | 原工单完成后，同设备同故障再次创建 | 1 | 201 新建成功（`active_dedup_key` 已释放） |
| C-08 | 原工单取消后，同设备同故障再次创建 | 1 | 201 新建成功（`active_dedup_key` 已释放） |
| C-09 | 同故障超过 300 秒但原单仍开放 | 1 | 200 并入原工单，不新建；来源事件增加一行且 `dedup_review_status=pending`、`dedup_review_reason=over_300s` |
| C-10 | 两个主管/维修工并发操作同一安全许可版本（同 `expected_version`） | 2 | 1 个成功生成 version+1；另 1 个 409 `PERMIT_VERSION_CONFLICT`；不允许丢审批 |
| C-11 | 同一 `Idempotency-Key` 并发 10 次 `POST /api/spare-parts/{id}/receive`（+1） | 10 | 最多 1 个成功处理；其余 409 `IDEMPOTENCY_IN_PROGRESS` 或回放同一响应；`on_hand` 只增加 1 次 |
| C-12 | 10 个并发 `POST .../close`（无活跃预占） | 10 | 1 个 200；其余 409（状态已是 completed）或幂等回放（同 key）；状态只迁移一次 |
| C-13 | 许可审批/重新确认（把版本从 RELEASE 改为 HOLD 或重置）与 `/start`（带旧 `expected_permit_version`）并发 | 2 | 两者串行（先锁工单行者先行）：若许可更新先提交，`/start` → 409 `PERMIT_VERSION_CONFLICT` 且状态仍 `accepted`/`returned`；若 `/start` 先提交，许可更新 → 409 `INVALID_TRANSITION`（已不在 accepted/returned）；任何结果下不存在 `in_progress` 且最新许可非 RELEASE |
| C-14 | 10 个不同幂等 key 并发 `receive` 各 +1 | 10 | 10 个 200；`on_hand += 10`，流水 10 条，无丢更新 |
| C-15 | 同一预占（部分发料剩余 1）并发 `issue 1` 与 `release` | 2 | 1 个成功、另 1 个 409；不会同时发料又释放同一剩余；`reserved` 不为负、预占剩余为 0 |
| C-16 | 同一预占 `issued_quantity=1` 并发 2 次 `return 1` | 2 | 1 个 200（状态 `returned`）；另 1 个 409 `RETURN_EXCEEDED`；`returned_quantity` 不超过 `issued_quantity`，`on_hand` 只加回 1 |
| C-17 | 同一设备两个不同故障并发报修且 `is_downtime=true` | 2 | 只创建 1 条活跃 `downtime`（`active_equipment_id` 唯一）；先拿设备锁者为 `primary`，另一工单为 `linked`（唯一 active primary）；`started_at` 取两者最早 `occurred_at`；无重复停机 |
| C-18 | 同一设备并发“取消 primary 工单”与“新建 linked 工单” | 2 | 设备行锁串行；最终若有活跃工单则恰有 1 条 primary（最早活跃 linked 被提升），若无活跃工单则停机在事件时间结束，无两条 primary |

实现：MySQL `active_dedup_key`、`downtime.active_equipment_id`、`downtime_work_order.active_primary_downtime_id`、`work_order_transfer.active_pending_work_order_id` 生成列唯一索引；全局加锁顺序 `equipment → work_order → spare_part(id 升序) → spare_part_reservation(id 升序)`；库存条件更新；安全许可 `where version = ?`；`READ COMMITTED`。

## 5. 端到端场景（固定数据）

固定：设备 `CP-01-001`（空压机，A 类，动力车间）、设备 `CP-01-002`（空压机，C 类，动力车间）；备件 `SP-OIL-001`（现有 3、安全库存 2）、`SP-FILTER-001`（现有 0、安全库存 2）；时间 2026-12-17 09:00 起（时钟可快进）。

| 编号 | 场景 | 最终状态 | 库存（最终） | 停机/设备 | 审计/通知 |
|---|---|---|---|---|---|
| E2E-01 | 正常维修：告警 → 建单 → 派单 → 接单 → 安全确认（A 类完整，主管批准审批项）→ `/start`（带 `expected_permit_version`）→ 填写维修记录 → 提交验收 → 操作工通过 → 主管关单 | `completed` | 领用后扣减（如油滤 3→2） | 操作工验收通过后停机结束、设备 `running` | 全链路状态历史；通知维修工/主管/操作工按口径；审计完整 |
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
- 进入 `pending_acceptance` 结束周期（`ended_at`、`end_reason=pending_acceptance`）。
- 非法迁移全部 409：如 `assigned → in_progress`、`pending_acceptance → completed`、`completed → in_progress`、`cancelled → accepted`。
- 取消：仅 `pending_dispatch`/`assigned`/`accepted`，或 `paused` 且无任何维修周期；`in_progress` 后不可取消（409）。
- `/pause`：`reason` 只接受 `waiting_parts`；其他值 400；`paused` 时再暂停 409；**从 `accepted` 暂停时最新许可非 RELEASE → 409 `SAFETY_PERMIT_NOT_RELEASED`**；`in_progress` 暂停不要求再验许可版本。
- `/continue-repair`：body 必填 `expected_permit_version`；版本不一致 409 `PERMIT_VERSION_CONFLICT`；一致但结果非 RELEASE → 409 `SAFETY_PERMIT_NOT_RELEASED`；`RELEASE` 但自本次 `pause_started_at` 以来无 `issue` 流水 → 409 `CONTINUE_CONDITION_NOT_MET`；暂停期间补货 `receive` 不自动恢复。
- `/start` 与 `/continue-repair` 缺 `expected_permit_version` → 400。

### 6.2 安全许可
- C 类（`CP-01-002`）：`risk_level=simplified`，只有 `loto` 一项；满足即 RELEASE，无需审批；修改 `loto=false` → HOLD。
- A/B 类：`risk_level=full`，5 阻断项 + 2 审批项；阻断任一项不满足 → HOLD；阻断全过但审批项 pending/rejected → APPROVAL_REQUIRED；全部 approved → RELEASE。
- 仅 `accepted`/`returned` 可提交安全确认/审批；在 `in_progress`/`paused`/`pending_acceptance` 等状态提交 → 409 `INVALID_TRANSITION`。
- 每次提交/审批生成新版本（version 单调递增），历史版本可查；每项检查记录 `submitted_by/at`（阻断项）与 `reviewed_by/at/review_comment`（审批项）。
- 维修工重新提交确认后审批项重置为 `pending`；主管只改被决策的审批项。
- `expected_version` 不匹配 → 409 `PERMIT_VERSION_CONFLICT`（C-10）。
- 转单批准 → 新许可版本（检查项清空、HOLD）；验收不通过 → 新许可版本（HOLD）。
- 许可更新与 `/start`/`/continue-repair` 并发按 C-13 断言。

### 6.3 重复工单、故障类型与疑似重复
- 故障类型字段：`fault_type_code` 标准码用于 `dedup_key`、去重、报表分组、接口过滤；`source_fault_code`/`equipment_event.payload.alarm_code` 是原始码（如 E057），只展示追溯。
- `fault_type` 别名映射：`E057`/高温/排气温度高 → `overheat`；E057 告警建单后 `work_order.fault_type_code=overheat`、`source_fault_code=E057`。
- 映射不到 → 400 `FAULT_TYPE_UNKNOWN`；自由文本命中多个故障类型且未给 `fault_type_code` → 400 `FAULT_TYPE_AMBIGUOUS`（带候选 code）；两种情况不落库、不建单、不写来源事件。
- 同一设备可同时有不同 `fault_type_code` 的开放工单；同 code 才去重；不同 code 各自独立。
- 内容冲突：已给 `fault_type_code=overheat` 且存在同 code 开放工单，但 `description`/`raw_fault_text` 命中“漏油”等另一个故障别名 → 仍并入 overheat 原单，`dedup_review_status=pending`、`dedup_review_reason=content_conflict`。
- 超过 300 秒 → 并入 + `pending` + `over_300s`（C-09）。
- 主管裁决 `resolved_merged` / `resolved_separate`：写 `reviewed_by/at/review_comment` + 审计；对同一来源事件重复裁决 409；非 pending 状态裁决 409。
- 被合并工单取消：`merged_into_work_order_id`、释放预占、不计统计、停机合并。
- 来源事件同 ID 不同 hash → 409（C-04c）。

### 6.4 备件、库存不变量与并发
- 所有数量参数 ≤ 0 → 400（receive/issue/return/reserve/release 不适用 qty）。
- 预占：`available >= qty` 成功（不扣 `on_hand`）；可用不足 409 且不写记录。
- 部分发料（`partially_issued`，剩余仍预占）；全部发料（`issued`）；超剩余或超库存 409。
- 退库：
  - 仅 `issued`/`partially_issued`/`released` 且 `issued_quantity > 0` 可退；`active` 退库 409；
  - `qty <= issued_quantity - returned_quantity` 且备件 `returned_quantity + qty <= issued_quantity`，超额 409 `RETURN_EXCEEDED`；
  - 部分退：保持原状态、累加 `returned_quantity`；全部已发料退回 → 预占 `returned`；
  - 先部分发料 1、释放剩余 1（状态 `released`）、再退 1 → 状态 `returned`，`on_hand` 回到初始，`returned_quantity=1`（`released → returned` 路径）。
- 释放：主管释放剩余 → `reserved -= 剩余`、`released_quantity += 剩余`、状态 `released`；已发料部分不可释放；再次释放 409。
- 补货 `receive`：`on_hand += qty`、一条流水、审计；同 key 重复请求不重复增加（C-11）；不同 key 并发累加正确（C-14）。
- 取消/合并工单：锁工单→预占→备件，自动释放活跃预占；已发料走退库；与发料并发按 C-15。
- 关单：存在 `active`/`partially_issued` 预占 → 409 `ACTIVE_RESERVATION_ON_CLOSE`；释放/发料/退库后可关；并发关单/发料/释放按锁顺序串行（C-12 等）。
- 数据库 check 约束测试：直接 SQL 插入 `returned_quantity > issued_quantity` 或 `issued + released > quantity` 被数据库拒绝。
- **库存不变量测试（I-01 ~ I-06，每个库存测试结束都断言）**：
  - I-01 初始入库后：`on_hand = Σreceive`，`reserved=0`，`available=on_hand`。
  - I-02 预占后：`reserved = Σ(剩余预占)`，`available = on_hand - reserved`，`on_hand` 不变。
  - I-03 发料后：`on_hand = Σreceive - Σissue + Σreturn`，`issued_quantity = Σissue`，`reserved` 不为负。
  - I-04 退库后：`returned_quantity = Σreturn`，`on_hand` 增加对应数量。
  - I-05 释放后：`reserved` 回到不包含该预占的值，`released_quantity` 等于释放数量，状态 `released`。
  - I-06 任意混合操作后：`available = on_hand - reserved`，且 `reserved = Σ(quantity - issued_quantity - released_quantity)`（status in active/partially_issued）；全部数量字段 ≥ 0；`returned_quantity <= issued_quantity`（备件级与每个预占）。

### 6.5 维修记录、验收、附件、更正
- 维修记录：`in_progress` 时维修工 upsert；非本人或非 `in_progress` 403/409；提交验收前缺任一必填项 → 400/409。
- 提交验收后本周期维修记录不可改（409）。
- 验收：passed → `pending_close`；rejected 缺 `rework_reason` → 400；非本车间/非自己报的工单 → 404；rejected 同事务生成新许可版本 HOLD。
- 附件：允许 jpeg/png/webp ≤5MB；超限/类型不符（含伪造扩展名）→ 400；每个归属对象 >5 张 → 409；`owner_type=report` 且 `owner_id != work_order_id` → 400 `ATTACHMENT_OWNER_MISMATCH`；`repair_record`/`acceptance_record` 的 `owner_id` 不属于该工单 → 400；越权下载 → 404。
- 更正：仅 `completed` 可追加；写 `work_order_correction` + 审计；原工单字段不变；非 completed → 409；非主管 → 403。

### 6.6 转单
- `assigned`/`accepted` 可申请；`in_progress` 后申请 409；同一工单已有 pending 再申请 409（应用检查 + 数据库唯一索引 `active_pending_work_order_id` 双测）；非 own 403/404。
- 主管批准：`assigned_to` 改新维修工、状态回 `assigned`、生成新安全许可版本（HOLD）；原维修工不能再操作（404）；新维修工重新接单成功；`accepted_at` 不覆盖。
- 主管拒绝：状态不变、记录原因、通知申请人。
- 转单审批/申请均幂等；驳回/批准后原 pending 释放唯一索引，可再次申请。

### 6.7 停机与设备状态
- 同一设备一条活跃停机（`active_equipment_id` 唯一索引 + 设备行锁双测；直接并发插入第二条触发唯一键失败）；不同故障新工单关联为 `linked`，开始时间保持最早；创建停机的工单为 `primary`。
- 已有活跃停机时，新工单即使 `is_downtime=false` 也关联为 `linked`。
- 操作工验收通过且该设备无其他未完成工单 → 停机结束、设备 `running`、工单 `pending_close`。
- 多个活跃工单时，最后一个验收通过/取消才结束停机。
- `primary` 取消/合并 → 最早活跃 `linked` 变 `primary`（唯一 active primary 约束）；无活跃工单则停机在事件时间结束；与新建 linked 并发按 C-18。
- 并发停机按 C-17。
- 设备状态：创建停机 → `down`；任一关联工单进 `in_progress` → `maintenance`；离开 `in_progress` 且无其他 `in_progress` → `down`（有停机）/`running`（无停机）；停机结束 → `running`。
- 停机统计按 `downtime` 记录一次。

### 6.8 幂等（全写操作，租约 + fencing）
- 每个业务写接口至少覆盖：
  1. 同 key + 同 body 重放：状态码/body 相同、`Idempotent-Replay: true`、业务只生效一次（库存/状态/版本/通知/流水不重复）；
  2. 同 key + 不同 body → 409 `IDEMPOTENCY_KEY_CONFLICT`；
  3. 缺 `Idempotency-Key` → 400；
  4. 处理失败（4xx）后同 key 可用新 body 重试（记录已删除）；
  5. 24 小时后同 key 视为新请求。
- **慢请求/租约 fencing 测试**：请求 A 以 key K 进入 processing（如 mock 慢响应 > 5 分钟租约）；TestClock 快进超过租约；请求 B 同 key K 接管（新 `owner_token`）并完成业务事务；A 随后返回并尝试提交 → 同事务校验 owner 失败 → 业务事务整体回滚，返回 409 `IDEMPOTENCY_OWNER_LOST`；最终业务副作用只有 B 的一次；若 B 还在处理，A 完成失败后 B 正常提交。另测租约内同 key 并发 → 409 `IDEMPOTENCY_IN_PROGRESS`。
- 重点清单：创建工单、上传附件、派单、接单、转单申请、转单审批、安全确认、安全审批、开始、暂停、恢复维修、保存维修记录、提交验收、操作工验收、关单、取消、更正、来源事件裁决、预占、发料、退库、释放、补货 receive、触发 AI 建议、AI 复核、后台模拟告警。
- 安全许可额外验证 `expected_version`；开工/恢复验证 `expected_permit_version`；库存写操作验证锁顺序 + 条件原子更新。
- 来源事件天然幂等：同 `(source_type, source_event_id)` 同 hash → 回放原结果；不同 hash → 409。
- 通知标记已读重复调用不报错。

### 6.9 登录、JWT 与权限
- 登录成功返回 JWT（含 `iss=equipops`、`aud=equipops-api`、`sub`、`role`、`exp`）；错误密码/不存在 401；连续 5 次失败后第 6 次 429（带 `Retry-After`）；锁定期满后可登录；成功后失败计数清零。
- 过期、篡改、错误签名 token → 401；无 token 401；**错误 `iss`/错误 `aud` 的 token → 401**；带 `aud` 为数组且包含 `equipops-api` 的 token 按 Spring Security 默认规则验证（测试固定断言）。
- 密钥轮换：旧密钥签发的 token 在 `JWT_SECRET_PREVIOUS` 配置期间仍有效；新密钥签发的新 token 有效；移除旧密钥后旧 token 401。
- 越权与数据范围按 [角色权限矩阵](permissions.md) 第 6 节。

### 6.10 SLA、通知与报表
- `sla_class` 创建时快照：A/B/C 对应 `due_response_at`/`due_resolve_at`；改 `priority` 或设备 `criticality` 不重算。
- 响应 SLA：在 30/60/240 分钟内接单 → `met`；超时 → `breached`；未接单 → `pending`。
- 解决 SLA：首次提交验收时间比较；返工不重置；暂停区间扣除。
- 定时任务：只检查除 `pending_close`/`completed`/`cancelled` 外的开放工单；80% 发一次 `sla_80pct`（两次运行不重复，`dedup_key` 唯一）；超时发一次 `sla_overdue` 给主管 + 审计 `sla.escalated` + 结果 `breached`；`pending_close` 不再发送任何定时 SLA 通知。
- 事件通知接收人按 [SLA、通知与报表口径](operations-rules.md) 2.1 逐一断言。
- 报表：
  - MTTR 排除取消/合并工单；返工多周期分别计入；无周期返回 `null`。
  - 停机率按日历口径：重叠时长截断、在册台数、1 位小数。
  - 故障排行按 `fault_type_code`、排除取消/合并、同数按 `fault_type_code` 升序、返回中文名。
  - 备件净消耗 = issue − return；区间过滤正确。
  - SLA 达成率只算 `met/breached`，不含 `pending`；分母 0 返回 `null`。
  - 工作台今日计数与实时超时数。

## 7. 故障注入（Agent/工具）与状态唯一断言

| 场景 | Python 响应 | Java `agent_run.status` | 复核/通知 | 状态/库存 |
|---|---|---|---|---|
| 模型成功且有足够依据 | `succeeded`, `sufficient` | `succeeded` | 不建复核（依据充分/有限不建） | 不变 |
| 模型成功但依据有限/无依据 | `succeeded`, `limited`/`no_evidence` | `succeeded` | 建 `agent_review(reason=low_evidence/no_evidence)` + 通知主管 | 不变 |
| 模型超时（30 秒，Java/Python 重试 1 次仍失败）且本地检索有结果 | `degraded`, `manual_review_required`, 有 `manual_excerpts`，`error_code=MODEL_TIMEOUT` | `degraded` | 建 `agent_review(reason=tool_failure)` + 通知主管 | 不变 |
| 模型 429（退避重试最多 2 次仍失败）且本地检索有结果 | `degraded`, `MODEL_RATE_LIMITED` | `degraded` | 同上 | 不变 |
| 模型 500（重试 1 次仍失败）且本地检索有结果 | `degraded`, `MODEL_5XX` | `degraded` | 同上 | 不变 |
| 模型参数错误/输出不可解析且本地检索有结果 | `degraded`, `MODEL_BAD_REQUEST`/`MODEL_UNPARSEABLE` | `degraded` | 同上 | 不变 |
| 模型失败且本地检索无结果/失败 | `failed`, `manual_review_required`, 无输出 | `failed` | 建 `agent_review(reason=tool_failure)` + 通知主管 | 不变 |
| 输入命中 local_only 被部分剔除且仍有症状文本 | `succeeded`, `input_redacted=true`, `evidence_label=manual_review_required` | `succeeded`（`input_redacted=true`） | 建 `agent_review(reason=input_redaction)` + 通知主管 | 不变 |
| 输入命中 local_only 被整体剔除（无可发送症状文本）且本地检索有结果 | `degraded`, `input_redacted=true`, `manual_review_required` | `degraded` | 建 `agent_review(reason=input_redaction)` + 通知主管 | 不变 |
| 输入被整体剔除且本地检索无结果 | `failed`, `input_redacted=true`, `manual_review_required` | `failed` | 建 `agent_review(reason=input_redaction)` + 通知主管 | 不变 |
| RAG 无命中（模型成功但无引用） | `succeeded`, `no_evidence`, 不显示百分比 | `succeeded` | 建复核 `no_evidence` | 不变 |
| 备件查询不足 | 模型可给建议“暂停等备件” | `succeeded` | 不自动扣库存/建单 | 不变 |

- 所有失败/降级响应 HTTP 200，响应体带 `status`、`evidence_label`、`review_required`；客户端不会尝试写接口。
- 参数错误不重试；429 退避重试最多 2 次；超时/500 重试 1 次；重试仍失败按上表。

## 8. Agent/RAG 评测（明确 local_only 排除）

- **50 条 AI 评测题**：只使用 `license_status=confirmed` 且 `license_tag=external_ok` 的语料（一期：AWS MIT-0、合成 SOP/案例、法律条文）；CFDK/OSHA 在 `review_required` 期间不进一期正式 AI 评测集。
- **本地手册检索测试**：单独测鑫磊手册等 `local_only` 文档的本地检索/展示（如 E057 → 返回鑫磊手册页码/片段），不计入 AI 引用正确率。
- 每条 AI 评测题：标准答案、标准引用（doc_id、page、section、chunk_id）、可接受片段。
- **引用正确率（主指标）** = 引用集合与标准引用集合匹配的题数 ÷ 50（必需引用全部命中且无错引才算该题正确）。
- **引用精确率（辅指标）** = 正确引用条目数 ÷ 系统输出的引用条目总数。
- 通过标准：引用正确率 ≥ 90%；低依据/无依据转人工 100%；不出现未经审批的状态/库存变更。
- 防泄漏：**从一期实际纳入检索库的合成语料中留出 20%** 不进入检索库，只作评测（CFDK 在 review_required 期间不纳入正式检索/评测集）；问题人工改写；按文档/案例划分。
- **记录评测元数据**：模型名/版本、提示词哈希、语料版本/索引版本、文档/块哈希、评测脚本版本、固定随机种子、依赖版本、Docker 镜像 digest。
- **local_only 不外发测试**：
  - mock 模型服务记录请求体，断言不包含 `local_only` 的 chunk_id 或文本；
  - AI 输出引用不包含 `local_only` doc_id；`agent_run.sent_chunk_ids` 全部来自 confirmed+external_ok；
  - **用户输入路径**：把一段 ≥40 字的 `local_only` 手册原文粘贴进报修 `description` 或 AI `query`（或历史维修记录摘要）→ mock 模型服务请求体不含该段文本、`input_redacted=true`、`redacted_fields` 含对应字段、建 `agent_review(reason=input_redaction)`；
  - 自由文本超长（>500 字）被截断或拒绝；历史摘要每条 ≤200 字最多 5 条。
- **许可合法组合测试**：`external_ok` 必须 `confirmed`；`local_only` 不可 `external_ok`（数据库 check + 应用校验各测一次）。
- **版本锁测试**：语料文件变化后重建索引 → `index_version` 变化；相同上下文 + 相同语料 → `prompt_hash` 可复现；`agent_run.corpus_version` 等于索引版本。

## 9. 总体通过标准

- Java 规则测试 100% 通过（含 C-01~C-18、权限、登录/JWT iss/aud/轮换、SLA、通知、报表、库存不变量 I-01~I-06、退库上限/释放后退库、全写操作幂等 + 租约 fencing、补货、安全许可逐项审批/状态限制/版本、返工重新开工、转单、歧义故障类型拒绝/疑似重复裁决、停机 primary/设备状态、维修周期方案 B）。
- 5 个 E2E 场景 + 单独待审批测试 A-01 100% 通过（固定数据、最终状态/库存/审计/通知断言）。
- 20 个金标工单 100% 通过。
- 50 条 AI RAG 问题：引用正确率 ≥ 90%，低依据转人工 100%。
- 本地手册检索测试通过（不计入 AI 引用正确率）。
- 任意测试后：库存不为负且满足不变量；每个状态变化有审计；已完成/已取消不可改；重复请求按幂等规则；local_only 不进模型请求（含用户输入路径）；`active_dedup_key` 完成后/取消后释放；`downtime.active_equipment_id` 唯一。
- 报告保存：Maven surefire 报告、Python 评测 JSON、E2E 结果表、模型/语料/脚本/依赖版本信息、镜像 digest。

## 10. 怎么跑

- Java：`mvn test`；集成测试脚本跑 5 个 E2E + A-01；MySQL 8.4 实库用 Testcontainers（2C4G VM 上 Docker）或云 MySQL。
- Python：`pytest` + `eval.py`（50 条 AI 题 + 本地手册检索测试），输出 JSON 报告。
- 一键演示：`docker compose up` → `scripts/seed` → `scripts/simulate_alarm` → `scripts/eval`。
