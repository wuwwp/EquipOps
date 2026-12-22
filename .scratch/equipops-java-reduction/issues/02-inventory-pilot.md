# 02　验证库存幂等场景能否共用流程

Status: ready-for-agent

批次 1 / 6　前置工单 [01](01-baseline.md)。先核对其通过、保留或待验记录。

## Context Pack

**必读**

- `.scratch/equipops-java-reduction/spec.md#交接约定` — 核对已确认的边界和回退原则。
- `docs/testing.md#6.4 备件、库存不变量与并发` — 确认出入库及库存不变量。
- `docs/testing.md#6.8 幂等（全写操作，租约 + fencing）` — 逐项检查重放与所有权丢失。
- `docs/api.md#3. 幂等规则（全写操作，租约 + fencing）` — 核对请求身份、重放、冲突和失败清理。

**按需**

- `docs/permissions.md#2. 权限矩阵` — 核对可操作角色及数据权限。
- `docs/contracts/phase1-decisions.md#3. 审计 action 命名与 before/after 结构（#03）` — 核对审计类型、数量及内容。
- `.scratch/equipops-java-reduction/spec.md#验证命令` — 使用已核实的工作目录与严格模式。
- `docs/api.md#6. 事务与并发约定（实现约束）` — 核对加锁顺序与回滚范围。

**明确不读**

- `docs/testing.md#7. 故障注入（Agent/工具）与状态唯一断言` — 本批不涉及后置 AI 工具流程。

## 试点位置

`backend/src/test/java/com/equipops/inventory/web/ReservationConflictHttpIntegrationTest.java`。检索以 `issueOnMissingReservation`、`returnOnMissingReservation`、`releaseOnMissingReservation` 开头的三个测试方法。只处理这三例，保持生产代码不变。

## 执行

先单独运行原测试类并记录三组结果。尝试共用请求顺序，使用具名参数或独立测试入口。每例重新准备状态、角色与幂等键。预期结果独立定义，不能调用被测生产逻辑计算预期。

| 场景 | 差异与断言 |
| --- | --- |
| 发料 | 仓管发料 1.00，已发量为 1.00，发料流水和对应审计各一条。 |
| 退库 | 仓管先发料 2.00，再退 1.00，退库量为 1.00，退库流水和对应审计各一条。 |
| 释放 | 主管发送空请求体，状态变为 `released`，释放审计只有一条。 |

三例分别验证首次成功 200、同键换成不存在的预占 ID 返回 409 和 `IDEMPOTENCY_KEY_CONFLICT`、新键请求该 ID 返回 404 和 `NOT_FOUND` 且清除占位。原键原路径重放应返回 200、`Idempotent-Replay: true` 和原响应体。逐步复核数量、状态、流水及审计，防止重复生效。

## 完成条件

- [ ] 用相同命令跑新测试，报告中三例可独立识别。按原方法列出对应的新参数或入口与关键断言。
- [ ] 对比包含辅助代码在内的净减量和可读性。若分支过多或难以定位失败，保留各自流程，只共用清晰的准备步骤。把结论交给工单 04。
