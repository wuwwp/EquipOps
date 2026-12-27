# EquipOps · 设备故障应急台

> 面向中小制造工厂的设备运维与故障应急平台：Java 后端 + Vue 前端 + Python 只读 AI 助手 + MQTT/WebSocket 实时大屏 + Prometheus/Grafana 可观测性。

## 当前状态

当前实现范围、契约与测试基线、最近验证证据和后续未实现边界，统一见 **[docs/status.md](docs/status.md)**（唯一事实源，本文不复制数字）。

- 已实现：工单/许可/备件/停机核心闭环；v10 精简重构（MyBatis-Plus 仓储、许可班次有效期、暂停 ID 防误恢复、简化 SLA 与超时率报表）；服务端会话 Cookie + CSRF + WebSocket Origin 鉴权；四角色权限与数据范围；MQTT 遥测与实时大屏；只读 AI 诊断 + 充分性裁判 + 备件建议；Docker Compose 演示栈与可观测性三件套。
- 后续未实现：附件、转单、已完成更正、通知中心、其他 SLA/MTTR 报表、设备履历、`agent_review` 复核队列、真实 PLC/SCADA、生产 HTTPS/WSS、MQTT 认证/TLS、外部告警通知。

## 公网演示与作品集（备案期间）

- 部署地址：`http://175.178.245.44/`（腾讯云轻量，2026-12-27 部署）。**当前公网访问已关闭**：备案期间已在腾讯云轻量防火墙关闭 80/443 入站，公网不可访问，请勿作为在线 Demo 链接；服务器上的 Nginx 与 Compose 栈保持原配置，仅服务器本机/SSH 隧道可自测。
- `wuwwp.cn` / `www.wuwwp.cn` 正在办理 ICP 备案，域名当前不可用。备案通过后 `https://wuwwp.cn` 只提供**只读静态个人作品集**（源文件 `portfolio/`，包含 EquipOps 项目介绍、架构图与运行截图；不放登录、表单、IP 或 Demo 入口）；真实交互系统不公开挂出，需要实机演示时由维护者临时私发并限时开启。
- 恢复公网访问必须由维护者在腾讯云控制台放行 80/443；备案期间不修改防火墙、DNS 解析与安全组。演示账号：`operator1`（操作工）、`technician1`（维修工）、`supervisor1`（维修主管）、`storekeeper1`（备件员）；演示密码由服务器 `.env` 维护，不写入仓库。

## 功能截图

> 截图来自个人部署环境的实际运行画面；完整项目展示见只读作品集（`portfolio/`）。

| 监控大屏 | 工单管理 |
|---|---|
| ![监控大屏](docs/assets/screenshots/dashboard.png) | ![工单管理](docs/assets/screenshots/work-orders.png) |

| 安全许可与维修周期 | 诊断建议 |
|---|---|
| ![安全许可与维修周期](docs/assets/screenshots/work-order-progress.png) | ![诊断建议](docs/assets/screenshots/diagnosis.png) |

![可观测性看板](docs/assets/screenshots/observability.png)

## 能力概览

- **设备与扫码**：一机一档、二维码 token、主管模拟告警、扫码页按当前用户过滤可见开放工单。
- **工单状态机**：派单、接单、维修、暂停等备件（缺料明细）、返工、验收、关单、取消；取消只释放剩余预占、不自动退库，已发未退进入待退库任务。
- **安全许可闸门**：A/B 类五项阻断检查 + 两项审批，C 类仅 LOTO；`HOLD` / `APPROVAL_REQUIRED` / `RELEASE`，版本递增与审批留痕。
- **备件管理**：预占、发料、补货、退库、释放、待退库任务；库存非负与并发条件校验。
- **告警与实时**：人工报修 / 告警接入 `X-Alarm-Key`；持续告警周期聚合、恢复事件、周期查询；MQTT 遥测 + WebSocket 实时大屏。
- **只读 AI**：当前被指派维修工在 `in_progress` 可发起诊断；引用片段/本地摘录/备件建议只读展示，任何失败受控降级并保留审计。
- **角色分工**：主管与备件员用桌面端，操作工与维修工用移动 H5；登录限流 10 次/分/IP+用户名。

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
| 后端 | Java 21、Spring Boot 4.2.1、Spring Security（服务端会话 Cookie + Header-only CSRF）、MyBatis-Plus 3.5.19 + Mapper XML、Flyway（V0–V13）、MySQL 8.4、Paho MQTT v3、Spring WebSocket |
| 前端 | Vue 3.5、Vite 7、TypeScript、Element Plus 2、Vant 4、ECharts 6、Axios、Vitest、Playwright |
| AI | Python 3.12、FastAPI/Uvicorn、Pydantic、LangChain `ChatOpenAI`、SQLite FTS5/BM25、httpx、pypdf；生成/裁判与降级模型由 `.env` 配置 |
| 可观测性 | Spring Boot Actuator/Micrometer、Python `prometheus-client`、Prometheus 2.54.1、Alertmanager 0.27.0、Grafana 11.2.2 |
| 部署 | Docker Compose（11 服务）、Nginx 1.27、Mosquitto 2、Prometheus/Alertmanager/Grafana 仅回环端口 |

## 快速开始（VM 演示栈）

```bash
cd /home/wwp/equipops-ai
bash scripts/compose-up.sh          # 首次生成 .env、构建、启动、等待健康与 seed
docker compose -p equipops-ai ps -a # 9 常驻 healthy/running + seed/rag-index Exited 0
```

- 入口 `http://192.168.216.128:18080`；演示账号 `operator1`/`technician1`/`supervisor1`/`storekeeper1`，密码取 VM `.env` 的 `DEMO_PASSWORD`（不入库）。
- 本机/VM 环境与监控隧道（Grafana `127.0.0.1:13000`、Prometheus `127.0.0.1:19090`、Alertmanager `127.0.0.1:19093`）见 [部署手册](docs/deployment.md) §10。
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
├─ openapi/              # OpenAPI 3.1 机器契约
├─ scripts/              # compose-up.sh、seed、check-openapi、verify_hash_vectors.mjs
├─ tooling/              # docs 索引/检索、context-check、contract-check
├─ tests/                # 测试夹具（fixtures）
└─ docs/                 # 现行文档、Playbooks 与 archive 归档
```

## 文档导航

- **给 AI / 新协作者**：先读根 [AGENTS.md](AGENTS.md)，按任务路由进入 `docs/playbooks/*.md`；渐进式阅读协议见 [docs/agents/progressive-disclosure.md](docs/agents/progressive-disclosure.md)。
- **当前状态与基线**：[docs/status.md](docs/status.md)；用 `node tooling/docs/find.mjs "关键词"` 检索锚点，文档索引见 [docs/INDEX.md](docs/INDEX.md)（给人看，AI 优先用检索）。
- **架构与契约**：[架构与代码地图](docs/architecture.md)、[设计基线](docs/design.md)、[领域数据模型](docs/domain-model.md)、[领域枚举值](docs/domain-enums.md)、[API 契约](docs/api.md)、[权限矩阵](docs/permissions.md)、[会话认证设计](docs/session-auth-design.md)、[SLA 与报表口径](docs/operations-rules.md)。
- **功能实现**：[前端设计](docs/frontend-design.md)、[前端页面](docs/frontend-pages.md)、[工业数据接入与实时推送](docs/industrial-iot.md)、[AI 辅助诊断](docs/ai-assistant.md)、[充分性裁判](docs/ai-sufficiency-judge.md)、[AI 评测](docs/ai-evaluation.md)、[数据与许可](docs/data-license.md)。
- **运行与质量**：[部署手册](docs/deployment.md)、[可观测性](docs/observability.md)、[测试策略](docs/testing.md)。
- **历史归档**：仅追溯，不作为现状依据；说明与映射表见 [docs/archive/README.md](docs/archive/README.md)。

## 数据与许可

- 演示设备、告警、工单、备件与 7 份合成 SOP 为自编数据；外部语料含 2 份 AWS MIT-0 文档；2 份留出文档不建索引。
- 逐文件许可与来源记录见 `docs/licenses/manifest.jsonl` 与 [docs/data-license.md](docs/data-license.md)；第三方许可见 [NOTICE](NOTICE)。版权设备手册不在仓库重新分发。

## 路线图

- **已完成**：核心工单/库存/许可闭环、工业遥测与实时大屏、只读 AI 诊断与评测、Compose 演示栈与可观测性三件套、权限体系重构、会话 Cookie/CSRF/WebSocket Origin 认证、v10 精简重构（MyBatis-Plus 仓储、许可班次有效期、暂停 ID 防误恢复、简化 SLA 与超时率报表）。细节与验证结果见 [docs/status.md](docs/status.md)。
- **后续**：附件/转单/更正/通知/其他报表/设备履历、`agent_review` 复核队列、真实 PLC/SCADA、生产 HTTPS/WSS 与 MQTT 安全加固、外部告警通知与 OTel/Loki。

## 许可

MIT — 见 [LICENSE](LICENSE)。