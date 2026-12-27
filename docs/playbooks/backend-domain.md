# Playbook：后端领域与工单

<!-- doc-meta
summary: 修改工单状态机、领域表、暂停/停机/维修周期或重工/返修规则前的最小上下文与验证步骤。
tags: playbook, backend, domain, work-order, state-machine
-->

## 适用任务

工单状态流转、重复工单/并单、暂停与复工、维修周期、验收与停机、领域模型/枚举/约束变更，以及任何需要理解工单领域不变量的后端改动。

## Context Pack

### 必读

- `docs/domain-model.md#work_order（工单）`
- `docs/design.md#3. 工单状态机`
- `docs/domain-enums.md#工单状态 work_order.status`

### 按需

- `docs/design.md#4.1 重复工单`
- `docs/design.md#4.4 停机与验收`
- `docs/operations-rules.md#1. 许可班次与精简 SLA`
- `docs/domain-model.md#work_order_status_history（状态历史/区间）`
- `docs/domain-model.md#repair_cycle（维修周期，方案 B）`
- `docs/design.md#9. 编码前放行门（v13 建立，v14 沿用）`

### 明确不读

- `docs/archive/` 历史设计与报告；不再作为现行依据。
- `docs/ai-assistant.md`、`docs/ai-evaluation.md`、`docs/frontend-pages.md`（非本任务领域）。
- `.scratch/equipops-*` 历史 Context Pack。

## 执行要点

- 状态机、行锁、影响行数校验与 `work_order` 状态历史/暂停区间/维修周期保持原子一致；不要绕过领域服务在 Controller 里直接改表。
- 修改迁移必须保持 `V0`–`V13` 顺序与 MySQL 8.4 CHECK/唯一键语义；涉及真实 MySQL 语义（排序规则、生成列、行锁、回滚）必须在 `user-center-vm` 跑真实 MySQL 测试或指定 `*MySqlIntegrationTest`。
- 业务规则变更同步契约、权限/幂等、MySQL 集成测试和对应现行文档；若改的是共享策略而非局部补丁，先修共享层。
- 许可有效期、SLA 计时、幂等细节分别读本表按需锚点或 [security-auth.md](security-auth.md)、[backend-api.md](backend-api.md)。

## 验证

```powershell
Push-Location backend
.\mvnw.cmd -q -Dtest=<受影响的测试类> test
# 涉及真实 MySQL/Flyway/并发：在 user-center-vm 仓库副本跑全量
Pop-Location
node tooling/contract-check/check.mjs
```

- 修改现行文档后运行 [docs-governance.md](docs-governance.md) 的检查命令。
- 不要在 Windows 本机跳过 MySQL 用例后宣称真实 MySQL 已通过；结果口径与最近基线见 [status.md](../status.md)。