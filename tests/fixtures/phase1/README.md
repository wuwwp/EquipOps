# 第一阶段核心流程测试夹具与金标工单基线

> 对应工单 #10。基线依据：`docs/testing.md` §4/§5/§6、`docs/contracts/phase1-decisions.md` §3/§4/§5、`docs/domain-model.md`。
> 本基线仅覆盖第一阶段核心闭环；AI 助手、AI 复核、SLA、通知、报表、附件、转单、更正与二期功能不在夹具要求内。通知与 SLA 在期望结果中保留 `null` 占位，待后续阶段补齐。

## 固定时钟

- 起始时刻：`2026-12-17T09:00:00+08:00`（`Asia/Shanghai`），对应 UTC `2026-12-17T01:00:00Z`。
- 测试使用可注入 `Clock`（固定时钟可快进）；金标工单时间戳均以 UTC `Z` 结尾，偏移量以相对起始时刻的分钟数在夹具生成说明中记录。
- SLA 列（`due_response_at`、`due_resolve_at`、`response_sla_result`、`resolve_sla_result`）第一阶段保留但不计算；夹具中通知与 SLA 统一为 `null` 占位。

## 固定数据与会话前提

- 车间：`workshop_1` 动力车间、`workshop_2` 机加车间、`workshop_3` 装配车间。
- 演示账号：`operator1`（操作工）、`technician1`（维修工）、`supervisor1`（维修主管）、`storekeeper1`（备件员），密码由 `DEMO_PASSWORD` 经 BCrypt 写入。
- 设备：`CP-01-001`（空压机，A 类，`workshop_1` 动力车间，初始 `running`）、`CP-01-002`（空压机，C 类，`workshop_1` 动力车间，初始 `running`）；其余设备由基础种子提供，不参与本基线固定场景。
- 备件：`SP-OIL-001` 初始 `on_hand=3.00`，由 1 条 `receive(3.00, note="期初库存")` 流水建立（由 #19 扩展种子脚本通过正常 `receive` 路径完成）；`SP-FILTER-001` 初始 `on_hand=0.00`、无流水。所有数量以十进制字符串表示，精度 `decimal(12,2)`。
- 每个金标工单与 E2E 场景假设在**隔离的空库 + 基础种子 + 期初 `receive` 流水**上执行，且 `work_order_no_seq` 为空；因此第一个工单号预期为 `WO-20261217-0001`。
- 本基线不内嵌 hash 期望值；哈希用例见 `tests/fixtures/hash/vectors.jsonl`（#08）。

## 文件清单

| 文件 | 内容 |
|---|---|
| `fixed-clock.json` | 固定时钟、时区与可快进标记 |
| `e2e-fixed-data.json` | E2E-01~E2E-05、A-01 固定数据与期望摘要（金标 `GW-01`~`GW-06` 对应） |
| `golden-work-orders.jsonl` | 10 条金标工单（期望状态、安全许可、库存、停机/设备、时间戳、审计；通知/SLA 置空占位） |
| `concurrency-cases.json` | C-01、C-01b、C-02~C-19 并发唯一预期骨架 |
| `permission-cases.json` | 第一阶段操作权限矩阵、数据范围与 #5 角色投影字段基线 |
| `idempotency-cases.json` | 幂等重放/冲突/处理中/租约接管 fencing/失败清理/过期用例骨架 |
| `safety-permit-cases.json` | A/B 完整检查与 C 简化检查、版本与 `expected_version` 边界 |
| `downtime-cases.json` | 活跃停机唯一、primary/linked、回拨、结束语义与设备状态 |
| `inventory-invariants.json` | I-01~I-06 库存不变量与操作约束 |

## 金标工单 JSONL 字段

每条金标一行，公共结构：

- `id`、`title`、`covers`（对应 E2E/A-01 或专项用例编号）、`assumption`；
- `fixed_data`：设备、故障类型、来源、初始库存等输入；
- `timeline`：相对 `t0` 的操作时间偏移（分钟）与预期结果/错误码；
- `expected`：
  - `work_order`：状态、关键时间戳（符合 #4 决策）、暂停快照等；
  - `safety_permit`：`latest_version`、最终结果、风险等级、版本摘要（即使无许可也给出 `latest_version: 0` 的结构）；
  - `repair_cycles` / `acceptance_records`；
  - `inventory`：备件库存不变量期望（现有/预占/可用/已发料/已退库）；
  - `reservations` / `stock_movements`；
  - `downtime` / `equipment`；
  - `status_history`；
  - `audit`：按 #3 决策 `domain.action` 命名与关键 `after` 字段；
  - `rejected_attempts`（若有）：预期拒绝的请求及错误码；
  - `notifications: null`、`sla: null`：后置占位；
- `deferred`：明确 `notifications` 与 `sla` 为后置占位。

## 验证

`cd backend && ./mvnw -B -ntp test` 中的 `PhaseOneFixtureBaselineTest` 会解析本目录全部 JSON/JSONL 文件并校验结构、金标条数、审计 action 命名与置空占位。
