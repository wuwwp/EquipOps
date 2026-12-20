# 25: 核心闭环总验收与门一/二/四复核

**What to build:** 对第一阶段核心闭环与门一/门二/门四资产做总体验收复核：运行并确认 E2E-01~E2E-05、A-01，并发 C-01、C-01b、C-02~C-19，库存不变量 I-01~I-06 与随机操作属性测试，全写接口幂等与租约 fencing，角色权限/投影矩阵，OpenAPI 3.1 契约一致性，空库迁移与种子幂等，hash golden vectors 逐位复核；形成第一阶段验收结果记录。确认排除项：`work_order` 的 SLA 列保留但不计算、默认 pending/空，不暴露 SLA 计算/报表接口；附件、转单、更正、通知、Agent 表不建；门三依赖/镜像 digest、门五运行手册、门六 2C4G 验证另开后续工单。

**Blocked by:** #24 工单查询、角色投影与审计查询; #10 第一阶段测试夹具与金标工单基线

**Status:** ready-for-agent

- [ ] E2E-01~E2E-05 与 A-01 全部通过（状态、库存、停机/设备状态、状态历史、审计断言）
- [ ] C-01、C-01b、C-02~C-19 全部通过；I-01~I-06 与随机操作属性测试通过
- [ ] 第一阶段每个写接口的幂等回放/冲突/租约接管 fencing/失败清理测试通过
- [ ] OpenAPI 3.1 契约一致性、空库 Flyway 迁移与种子幂等、hash vectors Java/参考脚本复核通过
- [ ] 确认 `work_order` 的 SLA 列保留但不计算、默认 pending/空，不暴露 SLA 计算/报表接口；附件、转单、更正、通知、Agent 表不建
- [ ] 明确记录门三依赖/镜像 digest、门五运行手册、门六 2C4G 验证另开后续工单，不在本次验收范围
- [ ] 验收结果与测试报告已保存

## Context Pack

**必读**

- `docs/testing.md#9. 总体通过标准（验收门槛，待执行）` — 总验收门槛与报告要求。
- `docs/testing.md#4. 并发测试（唯一预期）` — C-01、C-01b、C-02~C-19 的唯一预期结果。
- `docs/testing.md#5. 端到端场景（固定数据）` — E2E-01~E2E-05 与 A-01 的最终状态、库存与审计断言。
- `docs/testing.md#6.4 备件、库存不变量与并发` — I-01~I-06 与随机操作后的库存不变量。
- `docs/design.md#9. 编码前放行门（v13 建立，v14 沿用）` — 门一、门二、门四的放行条件与资产清单。
- `docs/permissions.md#2. 权限矩阵` — 角色权限矩阵复核依据。
- `docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）` — 角色投影矩阵与越权字段复核依据。
- `docs/api.md#4.7 工单详情与附件按角色投影（DTO，冻结）` — 接口响应投影裁剪表的复核依据。

**按需**

- `docs/testing.md#6.8 幂等（全写操作，租约 + fencing）` — 复核全写接口幂等、租约接管与失败清理时读。
- `docs/contracts/canonicalization.md#8. 校验方式` — 复核 hash golden vectors 与参考脚本时读。

**明确不读**

- `docs/operations-rules.md` — SLA、通知、报表为后置，本单只确认排除项。
- `docs/data-license.md` — RAG 语料许可，非本阶段核心闭环验收对象。
- `docs/archive/pre-coding-audit.md`、`docs/research/core-architecture.md` — 历史审计与架构调研，结论已并入冻结文档。
