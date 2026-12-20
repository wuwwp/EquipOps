# AGENTS.md

## Agent skills

### Issue tracker

Issue 与 spec 以 markdown 文件形式存放在本仓库 `.scratch/<feature-slug>/` 下。见 `docs/agents/issue-tracker.md`。

### Triage labels

沿用默认五类标签（`needs-triage`、`needs-info`、`ready-for-agent`、`ready-for-human`、`wontfix`），以 `Status:` 行记录在每个 issue 文件顶部。见 `docs/agents/triage-labels.md`。

### Domain docs

单上下文（single-context）：领域术语与设计文档当前统一维护在 `docs/INDEX.md`、`docs/domain-model.md` 及现有 `docs/` 文档中；仓库尚未建立根目录 `GLOSSARY.md` 或 `docs/adr/`，需要新增时再按 `docs/agents/domain.md` 约定创建并同步 `docs/INDEX.md`。

## 文档按需阅读路由（渐进式披露）

硬规则：

- 开工先读当前工单的 `## Context Pack`，不先通读 `README.md` 或 `docs/` 全文。
- 禁止对 `docs/` 下超过 300 行的文件调用不带 `offset`/`limit` 的整篇 Read；只读与本单相关的小节。
- 读小节：先用 Grep 定位标题行，再用 Read 的 `offset`/`limit` 读到下一个同级或更高级标题之前。
- 操作协议见 `docs/agents/progressive-disclosure.md`；文档地图与锚点清单见 `docs/INDEX.md`。

### 任务路由表

| 任务 | 先读这些锚点 |
|---|---|
| 工单状态机与业务规则 | `docs/design.md#3. 工单状态机`；`docs/domain-model.md#2.2 工单与维修`；`docs/api.md#4.2 工单` |
| 权限与认证 | `docs/permissions.md#2. 权限矩阵`；`docs/permissions.md#3. 认证与 HTTP 状态码`；`docs/permissions.md#5. 数据范围`；`docs/api.md#2. 登录与 JWT（本地登录 + 自签 JWT）` |
| 库存、并发、幂等 | `docs/design.md#4.3 备件`；`docs/domain-model.md#2.4 备件`；`docs/api.md#3. 幂等规则（全写操作，租约 + fencing）`；`docs/api.md#6. 事务与并发约定（实现约束）` |
| 安全许可、停机、验收 | `docs/design.md#4.2 安全许可闸门`；`docs/design.md#4.4 停机与验收`；`docs/domain-model.md#2.3 安全许可`；`docs/domain-model.md#2.5 停机` |
| 冻结契约决策（审计/时间戳/投影/规范化） | `docs/contracts/phase1-decisions.md#3. 审计 action 命名与 before/after 结构（#03）`；`docs/contracts/phase1-decisions.md#4. 时间戳更新语义（#04）`；`docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）`；`docs/contracts/canonicalization.md#6. 哈希类型汇总` |
| 测试 | 按用例编号查 `docs/testing.md`：并发 `docs/testing.md#4. 并发测试（唯一预期）`、E2E `docs/testing.md#5. 端到端场景（固定数据）`、业务规则 `docs/testing.md#6. 业务规则测试（补充）`、门槛 `docs/testing.md#9. 总体通过标准（验收门槛，待执行）`；编码前放行门 `docs/design.md#9. 编码前放行门（v13 建立，v14 沿用）` |
| SLA、通知、报表（后置） | `docs/operations-rules.md`；`docs/design.md#4.6 SLA、通知与报表（冻结）` |
| AI 助手（最后做） | `docs/design.md#5. AI 助手边界`；`docs/data-license.md`；`docs/api.md#4.5 AI 助手`；`docs/testing.md#7. 故障注入（Agent/工具）与状态唯一断言` |
