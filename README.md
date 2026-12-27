# EquipOps · 设备故障应急台

> 面向中小制造工厂的设备运维与故障应急平台：Java 后端 + Vue 前端 + Python 只读 AI 助手 + MQTT/WebSocket 实时大屏 + Prometheus/Grafana 可观测性。

## 当前状态（2026-12-27）

- **核心业务闭环**：Java 21 / Spring Boot 4.2.1 / MySQL 8.4 / Flyway（`V0`–`V13`，28 张表；V13 给安全许可加可空有效期列与成对 CHECK，不加表），OpenAPI **45 个 operation**（20 读 + 25 写；关键契约基线：45 operations、23 个 Cookie 写操作、21 个幂等写操作、38 个权限码、27 个错误码）；四角色权限、严格请求校验、幂等租约/owner fencing、审计、安全许可版本与班次有效期、备件库存与待退库、暂停缺料明细、告警周期聚合与恢复均已实现。
- **v10 精简重构（WP1–WP5 已完成）**：四个核心仓储由 JdbcTemplate 替换为 MyBatis-Plus 3.5.19 + Mapper XML（WP1 探针与 WP2 固定夹具对比通过）；安全许可放行绑定上海班次有效期 `[valid_from, valid_until)`，跨班旧票失效并在 `accepted`/`returned`/`paused`/`in_progress` 可重新确认/审批；`/continue-repair` 必填 `expected_pause_id` 与 `conditions_unchanged=true` 防误恢复；落地简化 SLA（建单写 `due_*`、接单/首次提交即时判定、每分钟扫描严格超时、修复扣全部暂停、终值不改）与主管只读 `GET /api/reports/sla` 超时率报表。设计基线见 [operations-rules.md](docs/operations-rules.md)。
- **认证与会话安全（2026-12-26 已完成）**：浏览器认证使用 MySQL 服务端会话（V12 `user_session` 仅存 SHA-256 哈希）+ HttpOnly Cookie + Header-only CSRF（`X-XSRF-TOKEN`），登录响应仅返回 `user`；21 个业务写校验 `X-EquipOps-Actor-Id` 身份一致性；WebSocket 使用 Cookie + 精确 `Origin` 白名单 + `telemetry:read` 握手鉴权与 PENDING→ACTIVE 注册/60 秒复核。设计基线见 [会话认证设计](docs/session-auth-design.md)。
- **权限体系重构（P0–P5 已完成）**：38 个用户权限码与 `RolePermissions`、41 个业务权限 Handler 单一 `hasAuthority`、共享工单 Scope/角色投影、写操作归属谓词（受派/报修/精确车间）；P5 新增内部拒绝原因与去重脱敏的 `authz_denied` 结构化日志（响应不暴露内部 reason）。设计与实施记录归档在 [授权重构归档](docs/archive/design/authorization-design-v4-2026-12-26.md)，现行权限以 [权限矩阵](docs/permissions.md) 与 OpenAPI 为准。
- **前端**：Vue 3 + TypeScript + Vite + Element Plus/Vant + ECharts；桌面端（主管/备件员）与移动 H5（操作工/维修工），含扫码页、登录/403/404、实时遥测大屏与只读 `AgentAdviceCard.vue`。
- **工业数据**：Python 模拟空压机经 Mosquitto MQTT QoS1 上报 → 后端阈值滞回/告警周期/工单联动 → `/ws/telemetry`（会话 Cookie + 精确 Origin 握手）推送 → 前端大屏实时曲线与告警流（页面明确标注“模拟设备遥测（MQTT）”）。
- **只读 AI 辅助诊断**：`agent/`（FastAPI + SQLite FTS5/BM25 + Pydantic 严格校验 + allowlist 前置/后置门禁 + 生成前充分性裁判 + 生成端降级 + 危险词过滤），Java 侧 `agent_run`（V10/V11）审计与 90s 预算；线上生成/裁判主模型 `qwen3.8-flash`，调用异常降级一次 `qwen3.7-flash`，`JUDGE_INVALID` fail-closed；不含 `agent_review` 复核队列、通知与重开。最新评测：70 题可答金标 60/60、留出不可答 10/10 干净拒答、15 难负例 15/15 安全拒答；详见 [AI 评测](docs/ai-evaluation.md)。
- **可观测性**：backend Actuator/Micrometer + Agent `/metrics` + 统一 `X-Trace-Id` 与 `authz_denied` 结构化拒绝日志（权限拒绝/越界每请求至多一条、字段白名单），Prometheus 9 条规则 + Alertmanager（`record-only`，不接外部通知）+ Grafana 两个 provisioning 看板（Overview 13 面板、AI Diagnostics 11 面板）。
- **一键部署**：`compose.yaml` 11 服务（9 常驻 + `seed`/`rag-index` 两个一次性任务）；仅 Nginx 发布宿主 HTTP 端口，监控三件套只绑定 `127.0.0.1`。详见 [部署手册](docs/deployment.md)。

**验证基线（2026-12-27）**：后端 **801 用例**（91 个测试类；本机 697 executed / 104 skipped / 0 failure / 0 error；Linux VM 真实 MySQL 8.4 全量 **801 tests / 0 failures / 0 errors / 3 skipped**，3 skipped 为已单独 3/3 通过的 WP1 探针）；Python 61 tests OK；前端 Vitest **45 tests** + `npm run build` 通过；VM Docker Compose 干净栈上本地 Playwright **25 passed (2.7m)**（v10 重构验收提交 `a97664e`，7 spec 全量，含监控 UI 4 条与真实 AI 诊断 1 条，无 skipped/未执行；复审修复 `e2be47f` 未重跑 E2E，详见 [测试策略](docs/testing.md) §2）；WP2 旧新仓储固定夹具对比 40/40 通过；`context-check`、`contract-check`（45 operations / 23 Cookie 写操作 / 21 幂等写操作 / 4 角色投影 / 27 错误码）、文档链接检查通过。

## 能力概览

- **设备与扫码**：一机一档、二维码 token、主管模拟告警、扫码页按当前用户过滤可见开放工单。
- **工单状态机**：派单、接单、维修、暂停等备件（缺料明细）、返工、验收、关单、取消；取消只释放剩余预占、不自动退库，已发未退进入待退库任务。
- **安全许可闸门**：A/B 类五项阻断检查 + 两项审批，C 类仅 LOTO；`HOLD` / `APPROVAL_REQUIRED` / `RELEASE`，版本递增与审批留痕。
- **备件管理**：预占、发料、补货、退库、释放、待退库任务；库存非负与并发条件校验。
- **告警与实时**：人工报修 / 告警接入 `X-Alarm-Key`；持续告警周期聚合、恢复事件、周期查询；MQTT 遥测 + WebSocket 实时大屏。
- **只读 AI**：当前被指派维修工在 `in_progress` 可发起诊断；引用片段/本地摘录/备件建议只读展示，任何失败受控降级并保留审计。
- **角色分工**：主管与备件员用桌面端，操作工与维修工用移动 H5；登录限流 10 次/分/IP+用户名。
- **后续边界（未实现）**：附件上传/对账、转单、已完成更正、通知中心与 80% 提醒、MTTR/停机/故障排行/备件消耗等其他 SLA 报表、设备履历、`agent_review` 复核队列、真实 PLC/SCADA、生产 TLS 证书实际部署、MQTT 认证/TLS、外部告警通知。

## 架构与技术栈

```mermaid
flowchart LR
    U[桌面 / H5 / 扫码页] --> NG[Nginx frontend]
    NG --> API[Java backend<br/>Spring Boot 4.2.1]
    API --> DB[(MySQL 8.4)]
    MQ[Mosquitto 2] --> API
    SIM[Python 模拟器] --> MQ
    API <--> WS[WebSocket 实时推送]
    WS <--> U
    API -. HTTP + X-Trace-Id .-> AG[Python agent<br/>FastAPI + SQLite FTS5]
    AG -. 只读挂载 .-> RAG[(equipops-rag-data)]
    PR[Prometheus] --> API
    PR --> AG
    PR --> AM[Alertmanager record-only]
    PR --> GR[Grafana 看板]
```

| 层 | 技术 |
|---|---|
| 后端 | Java 21、Spring Boot 4.2.1、Spring Security（服务端会话 Cookie + Header-only CSRF）、MyBatis-Plus 3.5.19 + Mapper XML、Flyway 12.11.0（V0–V13）、MySQL 8.4、Paho MQTT v3、Spring WebSocket |
| 前端 | Vue 3.5、Vite 7、TypeScript、Element Plus 2、Vant 4、ECharts 6、Axios、Vitest、Playwright |
| AI | Python 3.12、FastAPI/Uvicorn、Pydantic、LangChain `ChatOpenAI`、SQLite FTS5/BM25、httpx、pypdf；生成/裁判 `qwen3.8-flash` → 异常降级 `qwen3.7-flash` |
| 可观测性 | Spring Boot Actuator/Micrometer、Python `prometheus-client`、Prometheus 2.54.1、Alertmanager 0.27.0、Grafana 11.2.2 |
| 部署 | Docker Compose（11 服务）、Nginx 1.27、Mosquitto 2、Prometheus/Alertmanager/Grafana 仅回环端口 |

## 快速开始（VM 演示栈）

```bash
cd /home/wwp/equipops-ai
bash scripts/compose-up.sh          # 首次生成 .env、构建、启动、等待健康与 seed
docker compose -p equipops-ai ps -a # 9 常驻 healthy/running + seed/rag-index Exited 0
```

- 入口 `http://192.168.216.128:18080`；演示账号 `operator1`/`technician1`/`supervisor1`/`storekeeper1`，密码取 VM `.env` 的 `DEMO_PASSWORD`（不入库）。
- 监控页面通过 SSH 隧道访问：Grafana `127.0.0.1:13000`、Prometheus `127.0.0.1:19090`、Alertmanager `127.0.0.1:19093`，命令见 [部署手册](docs/deployment.md) §6。
- 重置演示库：`docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d`（会删除数据卷）。

## 目录结构

```text
EquipOps/
├─ README.md / AGENTS.md / LICENSE / NOTICE / .env.example
├─ compose.yaml          # 11 服务演示栈
├─ backend/              # Java 后端、Flyway 迁移、Dockerfile
├─ frontend/             # Vue 桌面/H5、e2e、nginx.conf、Dockerfile
├─ agent/                # FastAPI 只读 AI、语料/评测/脚本/测试
├─ simulator/            # 模拟空压机与 Mosquitto 配置
├─ observability/        # Prometheus 规则、Alertmanager、Grafana provisioning/看板
├─ openapi/              # OpenAPI 3.1 机器契约（45 operations）
├─ scripts/              # compose-up.sh、seed、check-openapi、verify_hash_vectors.mjs
├─ tooling/              # context-check、contract-check、docs（索引生成/链接检查）
├─ tests/                # 测试夹具（fixtures）
└─ docs/                 # 现行文档 + archive 归档
```

## 文档导航

- 总览与地图：[架构与代码地图](docs/architecture.md)、[文档索引](docs/INDEX.md)、[Agent 规范](AGENTS.md)、[渐进式阅读](docs/agents/progressive-disclosure.md)
- 设计与契约：[设计基线](docs/design.md)、[会话认证设计](docs/session-auth-design.md)、[领域数据模型](docs/domain-model.md)、[领域枚举值](docs/domain-enums.md)、[API 契约](docs/api.md)、[权限矩阵](docs/permissions.md)、[SLA 与报表口径](docs/operations-rules.md)、[冻结决策](docs/contracts/phase1-decisions.md)、[规范化与哈希](docs/contracts/canonicalization.md)
- 功能实现：[前端设计](docs/frontend-design.md)、[前端页面与扩展设计](docs/frontend-pages.md)、[工业数据接入与实时推送](docs/industrial-iot.md)、[AI 辅助诊断](docs/ai-assistant.md)、[充分性裁判](docs/ai-sufficiency-judge.md)、[AI 评测](docs/ai-evaluation.md)、[数据与许可](docs/data-license.md)
- 运行与质量：[部署手册](docs/deployment.md)、[可观测性](docs/observability.md)、[测试策略](docs/testing.md)
- 历史归档：[权限体系重构设计（v4 归档）](docs/archive/design/authorization-design-v4-2026-12-26.md)、[会话认证实施方案（归档）](docs/archive/plans/session-auth-refactor-plan-2026-12-26.md)、[文档一致性审计（2026-12-26）](docs/archive/reports/doc-code-consistency-audit-2026-12-26.md)、[文档一致性复审（2026-12-27）](docs/archive/reports/doc-code-consistency-audit-2026-12-27.md) 等旧设计基线、日期评测/排查报告与历史验收日志（仅追溯，不作为现状依据）：见 [历史归档说明](docs/archive/README.md)。

## 数据与许可

- 演示设备、告警、工单、备件与 7 份合成 SOP 为自编数据；外部语料含 2 份 AWS MIT-0 文档；2 份留出文档不建索引。
- 逐文件许可与来源记录见 `docs/licenses/manifest.jsonl`（21 条条目）与 [docs/data-license.md](docs/data-license.md)；第三方许可见 `NOTICE`。
- 版权设备手册不在仓库重新分发。

## 路线图

1. **已完成**：核心工单/库存/许可闭环、工业遥测与实时大屏、只读 AI 诊断 + 充分性裁判 + 备件建议、Compose 一键栈、可观测性三件套、权限体系重构 P0–P5、会话 Cookie/CSRF/WebSocket Origin 认证改造、v10 精简重构（MyBatis-Plus 仓储、许可班次有效期、暂停 ID 防误恢复、简化 SLA 与超时率报表）、全项目 Playwright 25/25。
2. **后续**：附件/转单/更正/通知/其他报表/设备履历、`agent_review` 复核队列、真实 PLC/SCADA、生产 HTTPS/WSS 与 MQTT 安全加固、外部告警通知与 OTel/Loki。

## 许可

MIT — 见 [LICENSE](LICENSE)。