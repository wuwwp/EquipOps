# Playbook：备件与库存

<!-- doc-meta
summary: 修改备件主数据、预占/发料/退库/释放/待退库、库存流水或锁顺序前的最小上下文。
tags: playbook, backend, spare-parts, inventory, concurrency
-->

## 适用任务

备件预占与释放、暂停缺料明细联动、发料/退库/待退库任务、库存流水与并发锁顺序、库存类报表前置数据。

## Context Pack

### 必读

- `docs/domain-model.md#spare_part_reservation（预占）`
- `docs/design.md#4.3 备件`

### 按需

- `docs/api.md#4.3 备件`
- `docs/api.md#6. 事务与并发约定（实现约束）`
- `docs/domain-model.md#stock_movement（库存流水）`
- `docs/domain-model.md#spare_part（备件）`
- `docs/domain-model.md#待退库任务（return-tasks，派生查询，不建表）`
- `docs/domain-enums.md#备件预占状态 spare_part_reservation.status`

### 明确不读

- `docs/archive/` 历史实现与验收记录。
- AI、前端页面、部署与可观测性文档（除非任务同时涉及）。
- `.scratch/equipops-*` 历史 Context Pack。

## 执行要点

- 预占与库存流水分离：写库存流水/扣减库存必须与预占状态变化同事务；严格保持全系统统一锁顺序（工单 → 停机/缺料 → 安全许可 → 备件 → 幂等记录，具体以 `docs/api.md#6. 事务与并发约定（实现约束）` 与领域模型锁规则为准）。
- 所有金额/库存/数量用 `DECIMAL` 与十进制字符串比较，禁止浮点近似；影响行数与并发 owner fencing 不得省略。
- 暂停缺料明细（`work_order_pause_part`）、发料/退库/释放、待退库派生查询的业务一致性改动必须补真实 MySQL 集成测试。

## 验证

```powershell
Push-Location backend
.\mvnw.cmd -q -Dtest=<备件/预占相关测试类> test
Pop-Location
# 涉及真实 MySQL 行锁/并发/事务：在 user-center-vm 跑全量后端测试或指定 MySqlIntegrationTest
node tooling/contract-check/check.mjs
```

- 文档改动运行 [docs-governance.md](docs-governance.md) 的检查命令；最近验证基线见 [status.md](../status.md)。