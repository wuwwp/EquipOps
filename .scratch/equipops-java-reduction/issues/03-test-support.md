# 03　复用测试数据与辅助工具

Status: ready-for-agent

批次 2 / 6　前置工单 [02](02-inventory-pilot.md)。先核对其通过、保留或待验记录。

## Context Pack

**必读**

- `.scratch/equipops-java-reduction/spec.md#交接约定` — 核对已确认的边界和回退原则。
- `docs/testing.md#3. 时钟注入` — 确认测试时间与状态隔离。
- `docs/testing.md#6.8 幂等（全写操作，租约 + fencing）` — 逐项检查重放与所有权丢失。
- `docs/contracts/phase1-decisions.md#4. 时间戳更新语义（#04）` — 核对时钟及时间精度。

**按需**

- `docs/api.md#6. 事务与并发约定（实现约束）` — 核对加锁顺序与回滚范围。
- `docs/permissions.md#2. 权限矩阵` — 核对可操作角色及数据权限。
- `docs/testing.md#6.4 备件、库存不变量与并发` — 确认出入库及库存不变量。
- `.scratch/equipops-java-reduction/spec.md#验证命令` — 使用已核实的工作目录与严格模式。

**明确不读**

- `docs/design.md#4.6 SLA、通知与报表（冻结）` — 后置功能不在精简任务内。

## 执行

按以下顺序分别处理，优先复用现有 `testsupport`。先核实实现是否等价，再合并。

1. 对照 `AlarmIntakeHttpIntegrationTest` 和 `AlarmIntakeMySqlIntegrationTest` 的请求构造。保留原始字节、错误格式、缺失字段、时间和密钥差异，避免正常序列化掩盖非法输入。
2. 按 `jsonText` 和 `timestamp` 搜索 8 个 MySQL 集成测试类。核对字节数组和字符串、UTC、日期类型、精度与不支持类型的异常。仅提取行为一致的转换。
3. 对照 `SparePartsMySqlIntegrationTest.FaultInjectingIdempotencyStore` 与 `testsupport/OwnerExpiringIdempotencyStore`。维修进度和验收用例已在使用后者。若等价，库存用例也可复用。故障状态仍按场景隔离。
4. 对照现有 `QueryIntegrationTestConfig` 评估内存装配能否复用。保留每例对时钟、仓储、审计、故障开关的重置。不要把所有业务测试装进一个带大量开关的基类。

## 完成条件

- [ ] 受影响的类单独和一起运行结果一致。共享工具修改后，所有已有调用方也通过验证。
- [ ] 真实 MySQL 上复核 `fencingOwnerLostRollsBackReceiveAndReserveInMysql` 中收货和预占两次独立故障，确认事务回滚、幂等归属及审计无残留。无实库证据时标明待验。
- [ ] 某工具导致输入变化或状态串扰时撤回它及相关调用修改。保持测试和生产实现独立。
