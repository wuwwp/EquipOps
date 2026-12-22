# 01　建立可复核的原版基线

Status: ready-for-agent

批次 0 / 6　起点。仅建立基线。

## Context Pack

**必读**

- `.scratch/equipops-java-reduction/spec.md#交接约定` — 核对已确认的边界和回退原则。
- `.scratch/equipops-java-reduction/spec.md#计量口径` — 按相同口径核对 Java 行数。
- `.scratch/equipops-java-reduction/spec.md#验证命令` — 使用已核实的工作目录与严格模式。
- `.scratch/equipops-core/phase1-core-loop-acceptance-report.md#16.3 真实 MySQL 8.4.13 原版 Testcontainers 全量复测` — 区分历史通过、跳过和未覆盖路径。
- `docs/testing.md#9. 总体通过标准（验收门槛，待执行）` — 区分已实现的第一阶段功能和后置事项。

**按需**

- `docs/api.md#1. 通用约定` — 核对接口和通用错误响应。
- `docs/permissions.md#2. 权限矩阵` — 核对可操作角色及数据权限。
- `docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）` — 核对四种角色返回结构。
- `.scratch/equipops-java-reduction/spec.md#验收与交付` — 确认完成条件及证据格式。

**明确不读**

- `docs/design.md#4.6 SLA、通知与报表（冻结）` — 后置功能不在精简任务内。

## 执行

1. 先执行 `git status --short`、`git rev-parse HEAD`，列出已有修改及未跟踪文件。比较实际起点、历史基线和任何已完成的精简工作。不要覆盖现有修改。
2. 复核 Java 行数，确认 JDK、Maven、Node.js、依赖和 Docker 可用性。用 spec 的全量严格命令运行原版，保存本轮 Surefire XML 摘要、失败详情和跳过原因，执行仓库根目录检查。不要把上次生成的 XML 当作新结果。
3. 对照原验收报告第 4–8 节建立受影响场景的记录索引。先记录库存试点三例，其余模块在各自改动开始前补齐。记录原实现、测试和报告之间的版本关系。

## 完成条件

- [ ] 给出起点、已存在差异、生产和测试行数、环境及检查结果。原始结果与历史数字不同时解释差异。
- [ ] 列出能独立开展的工作和依赖环境的待验项。基线中已失败的场景不能被删去或降低要求。
- [ ] 在 `.scratch/equipops-java-reduction/execution-report.md` 记录本轮基线。随后进入工单 02 的 `## Context Pack`，在同一份生产代码上完成库存试点。
