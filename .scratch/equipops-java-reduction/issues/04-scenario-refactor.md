# 04　分模块重构测试并确认覆盖等价

Status: ready-for-agent

批次 3 / 6　前置工单 [03](03-test-support.md)。先核对其通过、保留或待验记录。

## Context Pack

**必读**

- `.scratch/equipops-java-reduction/spec.md#交接约定` — 核对已确认的边界和回退原则。
- `docs/testing.md#5. 端到端场景（固定数据）` — 核对 E2E-01 至 E2E-05 与 A-01。
- `docs/testing.md#4. 并发测试（唯一预期）` — 核对各场景应当出现的唯一结果。
- `docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）` — 核对四种角色返回结构。

**按需**

- `docs/api.md#4.7 工单详情与附件按角色投影（DTO，冻结）` — 核对角色可见字段和隐藏字段。
- `docs/permissions.md#2. 权限矩阵` — 核对可操作角色及数据权限。
- `docs/design.md#3. 工单状态机` — 核对状态迁移与非法路径。
- `docs/testing.md#6.8 幂等（全写操作，租约 + fencing）` — 逐项检查重放与所有权丢失。
- `.scratch/equipops-java-reduction/spec.md#验收与交付` — 确认完成条件及证据格式。

**明确不读**

- `docs/testing.md#7. 故障注入（Agent/工具）与状态唯一断言` — 本批不涉及后置 AI 工具流程。

## 执行

工单 02 的结果决定是否推广参数化。无论试点是否成功，都可按工单 03 的结论复用工具。生产代码暂时保持不变。以下路径相对 `backend/src/test/java/com/equipops/`。

1. `repair/` 原有 12,321 行。对比 `WorkOrderProgressHttpIntegrationTest`、`WorkOrderAcceptanceHttpIntegrationTest`、`WorkOrderCancelHttpIntegrationTest` 的建单、许可、维修记录构造和测试准备。保留暂停与恢复、返工、验收、取消时的库存、停机、时间、锁顺序和跨表回滚验证。
2. `inventory/` 和 `intake/` 分别有 6,307 和 5,763 行。优先对照 `SpareParts`、`ManualReport`、`AlarmIntake` 的 HTTP 与 MySQL 测试。可共享输入，仍分别检查 HTTP 行为、数据库行、幂等状态、并发结果和审计。保留随机库存操作的固定种子和不变量。
3. 对许可、工单及其他模块按实际重复程度决定是否合并。核对四种角色可见和不可见的字段。检查 `NoBodyEndpointsHttpIntegrationTest` 内 2 × 3 × 4 种组合。调整其 `TestConfig` 前核对 `ApiMediaPathIntegrationTest` 和 `ApiMediaContextPathIntegrationTest` 的导入。

## 完成条件

- [ ] 每组留下原方法和输入组合到新用例的映射，特别关注循环、参数化、负例和异常路径。断言层级保持独立，不用内存仓储代替实库。
- [ ] 每组先跑受影响的类与共享工具调用方，再在原生产版本上全量严格复核。解释新增、合并或减少的用例数，确认原断言没有失效。
- [ ] 保存已核实的测试版本或差异。待验场景隔离记录，影响后续生产改动时先补证据或保留原实现。
