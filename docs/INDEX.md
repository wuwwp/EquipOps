# EquipOps 文档索引（自动生成）

> **不要整篇读本页。** 定位文档和锚点用：`node tooling/docs/find.mjs "关键词"`；列出全部现行文档用：`node tooling/docs/find.mjs --list`。
> 完整标题元数据在 `docs/index.json`（脚本检索用，不进入模型上下文）。本页与 `docs/index.json` 由 `node tooling/docs/build-index.mjs` 生成；`--check` 只校验不写盘。

## 使用方式

- 开工先读 `AGENTS.md` 的任务路由，再读对应 `docs/playbooks/*.md`。
- Playbook 里的 `path#Heading` 用 Grep 精确匹配标题行，再用 Read 的 `offset`/`limit` 读小节；不要整读大文件。
- 现行参考是当前实现口径；`docs/archive/` 只用于追溯，不作为事实来源。

## 任务 Playbooks

| 文档 | 摘要 | 标签 | 体量 |
|---|---|---|---:|
| [ai-assistant.md](playbooks/ai-assistant.md) `docs/playbooks/ai-assistant.md` | 修改只读 AI 助手、充分性裁判、检索/许可过滤、模型降级或离线评测前的最小上下文。 | playbook, ai, agent, rag, evaluation, license | 2.3 KB |
| [backend-api.md](playbooks/backend-api.md) `docs/playbooks/backend-api.md` | 新增或修改后端 HTTP 接口、OpenAPI、错误码、幂等与事务并发约定时的最小上下文。 | playbook, backend, api, openapi, contract, idempotency | 2.3 KB |
| [backend-domain.md](playbooks/backend-domain.md) `docs/playbooks/backend-domain.md` | 修改工单状态机、领域表、暂停/停机/维修周期或重工/返修规则前的最小上下文与验证步骤。 | playbook, backend, domain, work-order, state-machine | 2.4 KB |
| [deployment-vm.md](playbooks/deployment-vm.md) `docs/playbooks/deployment-vm.md` | 部署 Compose 栈、切换本机/VM 环境、更新演示栈或排查运行问题时读本文的 Context Pack 与操作约束。 | playbook, deployment, vm, docker, compose, environment | 2.4 KB |
| [docs-governance.md](playbooks/docs-governance.md) `docs/playbooks/docs-governance.md` | 新增/删除/修改/合并/拆分/归档文档、重建索引、校验锚点与 Context Pack 预算、按写作检查清单写文档或执行语义审计时读本文。 | playbook, docs, governance, index, progressive-disclosure, archive, semantic-audit, writing-checklist | 7.3 KB |
| [frontend.md](playbooks/frontend.md) `docs/playbooks/frontend.md` | 修改 Vue 前端页面、路由/状态、API 适配或 Playwright E2E 前的最小上下文。 | playbook, frontend, vue, e2e, playwright | 2.2 KB |
| [observability.md](playbooks/observability.md) `docs/playbooks/observability.md` | 修改指标、埋点、日志/trace 关联、Prometheus 规则、Alertmanager 或 Grafana 看板前的最小上下文与强约束。 | playbook, observability, prometheus, grafana, metrics, tracing | 2.4 KB |
| [overview.md](playbooks/overview.md) `docs/playbooks/overview.md` | 新任务先建立系统全貌：运行时组件、核心数据流、代码地图与实现边界。执行前先读本文 Context Pack。 | playbook, overview, architecture, routing | 1.7 KB |
| [security-auth.md](playbooks/security-auth.md) `docs/playbooks/security-auth.md` | 修改认证、CSRF、会话、WebSocket 鉴权、权限码、数据范围或拒绝日志前的最小上下文。 | playbook, security, auth, permissions, csrf, session | 2.4 KB |
| [spare-parts.md](playbooks/spare-parts.md) `docs/playbooks/spare-parts.md` | 修改备件主数据、预占/发料/退库/释放/待退库、库存流水或锁顺序前的最小上下文。 | playbook, backend, spare-parts, inventory, concurrency | 2.1 KB |
| [testing-verification.md](playbooks/testing-verification.md) `docs/playbooks/testing-verification.md` | 选择测试层级、准备干净库 E2E、执行后端/Python/前端/契约与文档质量门时的最小上下文。 | playbook, testing, verification, e2e, mysql, quality-gate | 2.9 KB |

## 现行参考文档

| 文档 | 摘要 | 标签 | 体量 |
|---|---|---|---:|
| [AGENTS.md](AGENTS.md) `docs/AGENTS.md` | docs/ 目录的元数据、索引、锚点、归档与校验规则入口。 | agents, docs, governance | 1.2 KB |
| [ai-assistant.md](ai-assistant.md) `docs/ai-assistant.md` | 只读 AI 辅助诊断的边界、组件链路、检索/许可、输出降级、表与审计、前端呈现和验证。 | ai, assistant, agent, rag, degradation | 12.0 KB |
| [ai-evaluation.md](ai-evaluation.md) `docs/ai-evaluation.md` | 只读 AI 语料基线、评测集、指标、人工语义对齐与评测结论边界。 | ai, evaluation, metrics, dataset | 5.9 KB |
| [ai-sufficiency-judge.md](ai-sufficiency-judge.md) `docs/ai-sufficiency-judge.md` | 生成前充分性裁判的目的、输出校验、模型超时降级、与生成链路区别及边界。 | ai, sufficiency-judge, fallback | 5.6 KB |
| [api.md](api.md) `docs/api.md` | HTTP 接口通用约定、会话认证、幂等规则、接口清单导航、Python 内部接口与事务并发约束。 | api, http, contract, idempotency | 64.3 KB |
| [work-orders-future.md](api/work-orders-future.md) `docs/api/work-orders-future.md` | 后续未实现的工单扩展设计：转单、附件、更正；不得按现行接口实现或验收。 | api, work-order, future, deferred | 3.8 KB |
| [work-orders.md](api/work-orders.md) `docs/api/work-orders.md` | 现行工单 HTTP 接口清单与请求约束（从 api.md §4.2 拆出的已实现部分）。 | api, http, work-order, contract | 11.9 KB |
| [architecture.md](architecture.md) `docs/architecture.md` | 系统定位、运行时组件、核心数据流、代码地图与当前实现边界。 | architecture, overview, code-map | 12.0 KB |
| [canonicalization.md](contracts/canonicalization.md) `docs/contracts/canonicalization.md` | JSON/文本/查询规范化、请求哈希与 golden vectors 校验规范。 | contracts, canonicalization, hashing | 9.2 KB |
| [phase1-decisions.md](contracts/phase1-decisions.md) `docs/contracts/phase1-decisions.md` | 第一阶段冻结决策：equipment_type 建模、规范化 JSON、审计 action、时间戳与工单投影 DTO。 | contracts, decisions, audit | 13.8 KB |
| [data-license.md](data-license.md) `docs/data-license.md` | 语料许可矩阵、许可证据 manifest、索引 allowlist 设计、脱敏边界与禁止事项。 | ai, license, corpus, allowlist | 7.9 KB |
| [deployment.md](deployment.md) `docs/deployment.md` | 容器栈、启动顺序、配置矩阵、日常操作、监控访问、验收排障、公网演示部署与本机/VM 开发环境手册。 | deployment, docker, vm, operations, public-demo | 22.9 KB |
| [design.md](design.md) `docs/design.md` | 一期设计基线：范围、角色、工单状态机与业务规则、AI 边界、技术栈、放行门与范围裁剪。 | design, work-order, rules, baseline | 64.2 KB |
| [domain-enums.md](domain-enums.md) `docs/domain-enums.md` | 领域枚举值清单与状态取值说明。 | domain, enums, reference | 12.6 KB |
| [domain-model.md](domain-model.md) `docs/domain-model.md` | 领域数据表与字段定义、锁顺序与命名约束约定。 | domain, data-model, mysql | 72.5 KB |
| [frontend-design.md](frontend-design.md) `docs/frontend-design.md` | 前端技术栈与工程结构、角色路由、接口接入约定、组件状态、权限安全与测试验收。 | frontend, vue, design | 21.9 KB |
| [frontend-pages.md](frontend-pages.md) `docs/frontend-pages.md` | 桌面端/移动端页面设计与后续扩展设计（实时大屏、AI 辅助诊断等）。 | frontend, pages, ui | 12.6 KB |
| [industrial-iot.md](industrial-iot.md) `docs/industrial-iot.md` | MQTT 遥测契约、阈值告警联动、WebSocket 推送协议、HTTP 查询、前端大屏与安全边界。 | iot, mqtt, websocket, alerts | 15.6 KB |
| [observability.md](observability.md) `docs/observability.md` | 可观测性架构、指标规范、日志与 trace 关联、告警看板、部署访问、验证与强约束。 | observability, metrics, prometheus, grafana | 18.3 KB |
| [operations-rules.md](operations-rules.md) `docs/operations-rules.md` | 安全许可班次有效期、精简 SLA 时限与判定口径、报表口径与后续未实现报表参考。 | sla, safety-permit, operations, reports | 6.4 KB |
| [permissions.md](permissions.md) `docs/permissions.md` | 角色权限矩阵、认证与 HTTP 状态码、幂等约定、数据范围与权限测试要求。 | permissions, auth, scope | 26.5 KB |
| [session-auth-design.md](session-auth-design.md) `docs/session-auth-design.md` | 服务端会话 Cookie、CSRF、WebSocket 鉴权、前端认证生命周期与测试上线回滚设计。 | auth, session, csrf, websocket | 25.6 KB |
| [status.md](status.md) `docs/status.md` | 当前实现范围、契约/测试基线、已知边界与证据入口（全局状态的唯一事实源）。 | status, baseline, tests, contracts, evidence | 7.3 KB |
| [testing.md](testing.md) `docs/testing.md` | 测试分层、Playwright 干净库 E2E 矩阵、本地/VM 命令、测试数据隔离与提交质量门。 | testing, e2e, playwright, mysql, quality-gate | 10.5 KB |

## 指南与协议

| 文档 | 摘要 | 标签 | 体量 |
|---|---|---|---:|
| [domain.md](agents/domain.md) `docs/agents/domain.md` | 本仓库领域文档入口、术语与 ADR 文件缺失时的规则、以及术语统一和冲突标注方式。 | guide, domain, glossary, adr, terminology | 2.0 KB |
| [issue-tracker.md](agents/issue-tracker.md) `docs/agents/issue-tracker.md` | 本地 .scratch Markdown 工单/spec 的目录约定、Context Pack 要求与 Wayfinding 操作。 | guide, issue-tracker, scratch, triage, wayfinding | 2.9 KB |
| [progressive-disclosure.md](agents/progressive-disclosure.md) `docs/agents/progressive-disclosure.md` | AI 读取文档的三层入口、锚点读取法、Context Pack 预算规则与升级停止条件。 | guide, progressive-disclosure, context-pack, reading-protocol | 3.7 KB |
| [triage-labels.md](agents/triage-labels.md) `docs/agents/triage-labels.md` | 五个规范分诊角色到本仓库本地 issue tracker 标签字符串的映射。 | guide, triage, labels, issue-tracker | 1.3 KB |

## 归档文档

- 23 个历史快照，仅用于追溯：见 [archive/README.md](archive/README.md)；检索加 `--archive` 或 `--all`。
