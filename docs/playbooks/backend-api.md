# Playbook：后端 HTTP 接口与契约

<!-- doc-meta
summary: 新增或修改后端 HTTP 接口、OpenAPI、错误码、幂等与事务并发约定时的最小上下文。
tags: playbook, backend, api, openapi, contract, idempotency
-->

## 适用任务

新增/修改 HTTP 端点、请求响应字段、错误码、分页/排序、幂等规则或事务并发展望，以及 OpenAPI 与前端类型生成同步。

## Context Pack

### 必读

- `docs/api.md#1. 通用约定`
- `docs/contracts/canonicalization.md#6. 哈希类型汇总`

### 按需

- `docs/api/work-orders.md#4.2 工单（现行实现）`
- `docs/api.md#3. 幂等规则（全写操作，租约 + fencing）`
- `docs/permissions.md#4. 幂等约定（全写操作）`

> 其他端点章节（备件、AI、报表、主体网关等）未列入按需是为了控制预算：用 `node tooling/docs/find.mjs "接口 关键词"` 找到对应 H3 后单独读取该小节，不要整读 `docs/api.md`。

### 明确不读

- `docs/archive/` 历史 API/验收报告。
- `docs/api/work-orders-future.md`（除非任务明确实现/评审后续设计）。
- 前端页面、AI 评测与部署手册。

## 执行要点

- 契约源是 `openapi/equipops-v1.yaml`；接口变更同步 Controller/Service 校验、错误码、权限码与 Handler、CSRF/幂等规则、OpenAPI 与前端生成类型（`npm run gen:api`）。
- 可空参数、UTC 时间、DECIMAL 字符串、事务边界与锁顺序按 `docs/api.md` §6；跨模块共享规则先改共享层，不写重复补丁。
- 不新增与现有错误码语义重叠的新错误码；需要时同步契约测试与 `docs/api.md#1. 通用约定`。
- 新增接口先核对是否属于 [status.md](../status.md) 的“后续未实现边界”；不要把后续设计当现行契约实现。

## 验证

```powershell
node tooling/contract-check/check.mjs
Push-Location backend
.\mvnw.cmd -q -Dtest=<Contract 或 HttpIntegration 测试类> test
Pop-Location
# 改了 OpenAPI 后：
Push-Location frontend
npm run gen:api
npm run build
Pop-Location
```

- 涉及 MySQL 事务/锁/幂等的改动在 `user-center-vm` 跑全量后端测试与真实 MySQL 集成；文档改动跑 [docs-governance.md](docs-governance.md) 的检查命令。
- 契约基线数字只读 [status.md](../status.md)，不在本文另写一套。