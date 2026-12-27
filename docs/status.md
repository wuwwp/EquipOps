# EquipOps 当前状态与验证基线

<!-- doc-meta
summary: 当前实现范围、契约/测试基线、已知边界与证据入口（全局状态的唯一事实源）。
tags: status, baseline, tests, contracts, evidence
-->

> 本文件是全局状态、基线和测试计数的**唯一事实源**。其他现行文档只链接这里，不再复制同一组基线数字；专题细节以各自的规范/矩阵为准。
> 最近核对：2026-12-27（当前仓库基于 v10 精简重构完成后的代码基线）。

## 1. 当前已实现范围

- **核心业务闭环**：Java 21 / Spring Boot 4.2.1 / MySQL 8.4 / Flyway `V0`–`V13`；四角色权限、严格请求校验、幂等租约与 owner fencing、审计、安全许可版本与上海班次有效期、备件预占/发料/退库/释放/待退库、暂停缺料明细、告警周期聚合与恢复、简化 SLA 与 `GET /api/reports/sla` 已实现。
- **认证与会话**：MySQL 服务端会话（V12 `user_session`，仅存 SHA-256 哈希）+ HttpOnly Cookie + Header-only CSRF（`X-XSRF-TOKEN`）+ 业务写 `X-EquipOps-Actor-Id` 身份一致性；WebSocket 使用会话 Cookie + 精确 `Origin` 白名单 + `telemetry:read` 握手鉴权、`PENDING→ACTIVE` 注册与 60 秒复核。设计见 [session-auth-design.md](session-auth-design.md)。
- **权限体系**：`Permission` 权限码、`RolePermissions`、业务权限 Handler 单一门禁、共享工单 Scope/角色投影、写操作归属谓词、内部拒绝原因与去重脱敏 `authz_denied` 结构化日志。现行权限以 [permissions.md](permissions.md) 与 OpenAPI 为准。
- **v10 精简重构（WP1–WP5 已完成）**：核心仓储迁移为 MyBatis-Plus 3.5.19 + Mapper XML；许可放行绑定上海班次有效期 `[valid_from, valid_until)`，跨班旧票失效并允许在 `accepted`/`returned`/`paused`/`in_progress` 重提确认/审批；复工要求 `expected_pause_id` 与 `conditions_unchanged=true`；简化 SLA（建单写 `due_*`、接单/首次提交即时判定、每分钟扫描严格超时、修复扣全部暂停、终值不改）与主管只读超时率报表已落地。规则见 [operations-rules.md](operations-rules.md)。
- **工业数据、前端与只读 AI**：MQTT 遥测 → 告警周期/工单联动 → WebSocket 实时大屏；桌面端（主管/备件员）与移动 H5（操作工/维修工）；FastAPI + SQLite FTS5/BM25 + allowlist 前置/后置门禁 + 生成前充分性裁判 + 生成端降级 + 危险词过滤；上线模型为 `qwen3.8-flash`，调用异常降级一次 `qwen3.7-flash`。详见 [industrial-iot.md](industrial-iot.md)、[frontend-design.md](frontend-design.md)、[ai-assistant.md](ai-assistant.md)、[ai-sufficiency-judge.md](ai-sufficiency-judge.md)。
- **部署与可观测性**：Docker Compose 11 服务（9 常驻 + `seed`/`rag-index` 一次性任务）；Actuator/Micrometer + Agent `/metrics` + 统一 `X-Trace-Id`；Prometheus 规则 + Alertmanager（`record-only`）+ Grafana 两个 provisioning 看板。详见 [deployment.md](deployment.md)、[observability.md](observability.md)。
- **公网演示（备案期间暂停）**：腾讯云轻量（广州）已部署全套 Compose 栈，但已在腾讯云轻量防火墙关闭 80/443 入站，**当前公网不可访问、不可作为在线 Demo 链接**；Nginx/Compose 保持原配置，仅服务器本机可自测。备案通过后 `https://wuwwp.cn` 只提供只读静态个人作品集（源文件 `portfolio/`，含 EquipOps 项目页与运行截图），真实交互系统不公开挂出、按需私发临时演示；恢复公网需维护者在腾讯云控制台放行，域名备案通过并明确确认前不使用域名。详见 [deployment.md §11](deployment.md#11-公网演示部署腾讯云轻量备案期间)。

## 2. 契约与测试基线

> 口径：2026-12-27 最近一次核对；测试结果来自最近一次本机/VM 验收记录（E2E 完整复验见下）。测试方法、矩阵与命令见 [testing.md](testing.md)。

| 项目 | 当前基线 | 验证/说明 |
|---|---|---|
| OpenAPI operation | **45 operations**（20 读 + 25 写） | `node tooling/contract-check/check.mjs` |
| 写接口校验面 | **23 个 CSRF 写操作**（21 业务写 + login + logout）、**21 个业务幂等写操作**、4 角色投影 | `contract-check`；权限码映射另由后端 `PermissionRegistryContractTest` |
| 权限与错误码 | **38 个权限码**、**41 个业务权限 Handler**、**27 个错误码** | 权限：`PermissionRegistryContractTest`；错误码：`contract-check` |
| 数据库 | Flyway `V0`–`V13`，**28 张表**（V13 不加表） | 迁移脚本与领域模型 [domain-model.md](domain-model.md) |
| 后端测试 | **801 用例 / 91 个测试类**；本机 Windows 无 Docker 时 `697 executed / 104 skipped / 0 fail / 0 error`；Linux VM 真实 MySQL 8.4 全量 `801 tests / 0 fail / 0 error / 3 skipped`（3 skipped 为需外部探针的 WP1 兼容测试，已单独 3/3 通过） | 2026-12-27 复验记录；命令与分层见 [testing.md](testing.md) §3 |
| Python Agent 测试 | **61 tests OK**（2026-12-27 复跑，6.28s） | `agent/tests`，不调用真实模型 |
| 前端单元/构建 | Vitest **45 tests**（6 文件）+ `npm run build` 通过 | 2026-12-27 复跑 |
| Playwright E2E | **7 spec / 25 tests**；最近完整干净栈结果 **25 passed (2.7m)** | 2026-12-27，提交 `a97664e`，VM Docker Compose 干净栈 + 本地 Chrome 经 SSH 隧道；无 skipped/未执行。复审修复 `e2be47f` 只改 SLA 扫描异常隔离与分析页北京时间换算，已过后端全量、前端 45 单测与 build，**未重跑 E2E**（见 [testing.md](testing.md) §2） |
| AI 评测 | 70 题可答金标 60/60、留出不可答 10/10 干净拒答、15 难负例 15/15 安全拒答 | 细节与边界见 [ai-evaluation.md](ai-evaluation.md) |
| 文档治理 | 索引由 `build-index` 生成、锚点/元数据/Playbook 预算由 `context-check` 校验、相对链接由 `check-links` 校验；5 个典型任务必读文档字节均值 **31,255B → 18,441B（-41.0%）**（`6109d35`→`936b3ec`，含路径级 AGENTS 与测试基线的字节代理，不等于 token 或任务正确率） | 命令见 [docs/playbooks/docs-governance.md](playbooks/docs-governance.md) |

## 3. 当前实现边界

后续未实现、不得按现行接口实现或验收的能力：附件上传/对账、转单、已完成更正、通知中心与 80% 提醒、MTTR/停机/故障排行/备件消耗等其他报表、设备履历、`agent_review` 复核队列、真实 PLC/SCADA、生产 HTTPS/WSS 实际部署、MQTT 认证/TLS、外部告警通知。

- 现行边界总表：[architecture.md](architecture.md) §5。
- 工单后续未实现设计单独隔离在 [api/work-orders-future.md](api/work-orders-future.md)，不要当作现行契约。
- 设计基线文档中标注为“后续未实现/冻结口径”的段落仅是设计参考；事实以 OpenAPI、代码、本文件及现行参考文档为准。

## 4. 验证口径与复跑入口

- 提交前按改动范围选择测试；全量或涉及真实 MySQL/E2E 的验证在 VM 上执行，环境与命令见 [deployment.md](deployment.md) 与 [testing.md](testing.md) §3。
- 历史评测、审计与验收日志只用于追溯，入口见 [archive/README.md](archive/README.md)；不要把它们当现行状态。
- 更新基线数字时只改本文件，并同步更新核对日期与证据提交；其他文档改为链接本文件。