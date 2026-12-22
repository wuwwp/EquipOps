# 06　按模块排查无用代码和多余转发层

Status: ready-for-agent

批次 5 / 6　前置工单 [05](05-shared-production.md)。先核对其通过、保留或待验记录。

## Context Pack

**必读**

- `.scratch/equipops-java-reduction/spec.md#交接约定` — 核对已确认的边界和回退原则。
- `docs/api.md#6. 事务与并发约定（实现约束）` — 核对加锁顺序与回滚范围。
- `docs/permissions.md#2. 权限矩阵` — 核对可操作角色及数据权限。
- `docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）` — 核对四种角色返回结构。

**按需**

- `docs/design.md#3. 工单状态机` — 核对状态迁移与非法路径。
- `docs/permissions.md#5. 数据范围` — 核对不同角色的数据可见范围。
- `docs/testing.md#4. 并发测试（唯一预期）` — 核对各场景应当出现的唯一结果。
- `docs/api.md#4.7 工单详情与附件按角色投影（DTO，冻结）` — 核对角色可见字段和隐藏字段。
- `docs/contracts/phase1-decisions.md#3. 审计 action 命名与 before/after 结构（#03）` — 核对审计类型、数量及内容。

**明确不读**

- `docs/design.md#4.6 SLA、通知与报表（冻结）` — 后置功能不在精简任务内。

## 执行

按模块审查剩余生产 Java 文件。每个候选先记录调用证据和预计收益，分别处理死亡分支、仅转发的内部层次和相同的映射逻辑。保留业务模块的职责和状态所有权。文件长度或静态搜索没有命中都不能单独证明可删。

1. 查调用方、配置、注解、组件扫描、依赖注入、代理、反射、序列化、脚本、启动点和测试。尤其核对 `StrictJson` 对 record 字段和构造器的读取、`scripts/seed` 使用的 `com.equipops.bootstrap.SeedApplication`、`scripts/check-openapi` 指定的 `OpenApiContractConsistencyTest`。
2. 判断转发层是否承载事务、锁、权限、错误优先级、审计、时间戳、状态迁移或幂等边界。判断 DTO 是否承担角色字段隔离。看起来相似但职责不同的代码保留。
3. 按模块小步修改。逐批执行相关单元、HTTP、实库和契约测试。对库存、停机、许可和工单迁移，额外核查加锁顺序、失效后的回滚与并发唯一结果。没有独立验证的高风险路径先补证据，做不到就保留原实现。
4. `JdbcIntakeRepository.updateEquipmentEventTimes` 的唯一键冲突路径未在历史实库全量中触发，不得因罕见就移除。保留原始 OpenAPI、V1–V6 迁移、种子数据和验收资产。

## 完成条件

- [ ] 每个删除项有不再需要的证据或等价替代位置，保留项有原因。记录受影响模块、验证结果和净减量。
- [ ] 复核运行时依赖、脚本入口和权限投影。继续提取只会增加绕行、条件分支或跨模块依赖时，停止该项。
