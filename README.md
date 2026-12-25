# EquipOps · 设备故障应急台

> 面向中小制造工厂的设备运维与故障应急平台。

## 当前状态（2026-12-25）

- **第一阶段后端核心闭环已完成并验收**（#01~#25）：Java 21 / Spring Boot 4.2.1 / MySQL 8.4 / Flyway，迁移 V1～V11 共 27 张表（V1 24 张核心表 + V7 `work_order_pause_part` + V8 `alarm_episode` + V10 `agent_run`；V9 仅新增遥测复合索引，V11 为 `agent_run` 增加 `sufficiency_judge` 列），OpenAPI 43 个 operation（20 个 JSON 请求体路由：19 POST + 1 PUT），四角色权限与工单投影、审计查询、严格请求与幂等执行器、哈希/契约校验。
- **第一阶段前端 F0–F5 已完成并补充 F6 实时大屏**：Vue 3 + TypeScript + Vite + Element Plus/Vant + ECharts，覆盖电脑端（维修主管/备件员）与手机 H5（操作工/维修工）；大屏已接入实时遥测曲线、连接状态、设备告警流与工单联动。
- **第二阶段当前步骤三项业务修正已完成**：
  1. 取消工单不再自动退库：只释放剩余预占，已发未退备件转为待退库任务（`GET /api/spare-parts/return-tasks`），由备件员退库核销；
  2. 暂停等备件关联缺料明细（`work_order_pause_part`）：继续维修按缺料备件逐项校验实际发料量，不足返回 `CONTINUE_CONDITION_NOT_MET` 与 `missing_parts`；
  3. 持续告警按活跃周期聚合与恢复（`alarm_episode`）：同设备同故障周期内聚合、滚动窗口满写汇总、支持 `POST /api/integrations/alarms/recovery` 恢复与 `GET /api/alarm-episodes` 查询。
- **第二阶段工业数据接入与实时推送已完成并验证**：
  - Python 模拟空压机（`simulator/equipops_simulator.py`，零第三方依赖）通过 MQTT QoS1 周期上报遥测 → 后端 `MqttTelemetrySubscriber` 订阅、严格校验、幂等去重与整事务处理；
  - 阈值触发（温度高/压力低/振动异常）复用告警周期聚合与建单，滞回恢复写 recovery 事件且不自动关单、无活跃周期不写 orphan 事件；
  - `GET /api/telemetry/latest`、`GET /api/equipment/{id}/telemetry` 与 `WS /ws/telemetry?token=<JWT>` 提供快照/遥测/告警帧；前端大屏实时展示参数、ECharts 曲线、告警流，断线保留最后帧并明确提示，模拟数据统一标注“模拟设备遥测（MQTT）”。
- **第三阶段只读 AI 辅助诊断 MVP 已实现并验收（截至 2026-12-25，按 [ai-assistant.md](docs/ai-assistant.md)）**：`agent/`（SQLite FTS5 本地检索 + FastAPI `/advise` + LangChain 模型客户端 + 11 文档/23 父块/67 子块/23 allowlist，in-index Recall@5 0.96、holdout 对照 1.0）、MySQL `V10__agent_run.sql` + `V11__agent_run_sufficiency_judge.sql`（共 27 张表）与 Java 编排/脱敏/allowlist 二次校验/90s 端到端预算/快照一致性/幂等持久化、前端 `AgentAdviceCard.vue` 只读卡片、Compose `rag-index` 与 `agent` 服务。VM 生成模型为 `qwen3.8-flash`（`LLM_MODEL` 无代码默认值），生成调用异常（timeout/connection/429/5xx）时降级一次 `qwen3.7-flash`，Key 仅从环境变量/不提交 `.env` 读取；`review_required` 仅页面提示，不实现 `agent_review` 复核队列/通知/重开。**生成前充分性裁判已接入并完成 VM 复验**：主 `qwen3.8-flash`、仅调用异常（timeout/connection/429/5xx）降级一次 `qwen3.7-flash`，校验失败 `JUDGE_INVALID` fail-closed，生成/裁判关闭 thinking 并采用独立超时（VM 45s/30s）。最终 v3 70 题评测（生成与裁判均 `qwen3.8-flash`、fallback `qwen3.7-flash`）：可答金标 **60/60**、留出不可答干净拒答 **10/10**、0 `JUDGE_INVALID`/0 降级、130 次调用、P50 5.384s/P95 8.431s；**2026-12-25 VM 运行时生成已切 `qwen3.8-flash` 并补齐生成端降级，run #24 正常冒烟与 run #26 强制主生成 503→降级 `qwen3.7-flash` 均通过；按线上配置（评测 arm 仍关闭生成降级、生成 45s 超时）复跑 70 题同为 60/60 + 10/10、0 `JUDGE_INVALID`/0 降级、130 次调用（P50 5.615s/P95 8.529s）**；20 条人工语义对齐已完成并对 2026-12-25 runtime 结果按同 20 题复核（v3 严格一致 12/20、可用口径 18/20；runtime 154 条断言 S=141/P=11/U=2，严格一致 14/20、可用口径 18/20，残留 Q05/H11 两条 U 级机制扩展），见 [裁判设计](docs/ai-sufficiency-judge-design-2026-12-24.md) §33–§39 与 [语义对齐报告](docs/ai-semantic-alignment-2026-12-24.md) §7；新增 15 道语料外难负例 15/15 安全拒答（15 次裁判、0 生成、0 误答），真实 VM run #24/#26 备件建议审计 2/1 条、0 丢弃、引用完整；另以固定备件目录（`SP-OIL-001`/`SP-FILTER-001`）复跑 70 题补出离线 `part_suggestions`：初始 v1 为 17 条有效建议覆盖 14 道可答题、0 丢弃/0 完整性违规、不可答 10/10 拒答，可答金标 58/60（Q01/Q39 `MODEL_OUTPUT_UNSAFE`，Q39 复现为危险词过滤对后果描述误报）；随后修复误报并以相同配置 v2 复跑：可答金标 **60/60**、不可答 10/10 拒答、**21 条有效建议/18 道可答题**、0 丢弃/0 完整性违规，详见 [裁判设计](docs/ai-sufficiency-judge-design-2026-12-24.md) §39。
- **验证基线（2026-12-25）**：Python unittest **61 项**通过（含生成端降级与可观测层新增测试）；前端 Vitest 5 文件 **27 项**通过；后端本机全量 **438 tests / 0 failures / 0 errors / 84 skipped**（无 Docker 的 MySQL 用例跳过，含可观测性新增用例）；VM 历史真实 MySQL 8.4 严格全量 **422/0/0/0** 及后续真实运行/故障注入复验（run #18/#22/#23/#24/#26 等）通过、按线上配置复跑 70 题 60/60 + 10/10；`contract-check`（43 operations / 21 idempotent writes / 4 role projections / 27 error codes）与 `context-check` 通过。2026-12-23 `qwen-flash` 70 题基线（索引内金标 47/50、TSR 40/50、留出严格拒答 0/10）保留为历史对照，见 [ai-generation-eval-2026-12-23.md](docs/ai-generation-eval-2026-12-23.md)；当前结果见 [裁判设计](docs/ai-sufficiency-judge-design-2026-12-24.md) §35 与 §38。详见 [测试设计](docs/testing.md) 与 [AI 实施设计](docs/ai-assistant.md)。
- **Docker Compose 一键演示栈已落地并验证**：`compose.yaml` 定义 11 个服务（9 个常驻：`mysql`/`mosquitto`/`backend`/`agent`/`frontend`/`simulator`/`prometheus`/`alertmanager`/`grafana`；2 个一次性：`seed`/`rag-index`，退出码 0）；`bash scripts/compose-up.sh` 首次自动生成 `.env`（含 `GRAFANA_ADMIN_PASSWORD`）并完成构建、启动、Flyway V11、幂等种子、索引构建与等待健康。Nginx 为 `/api/work-orders/{id}/advice` 单独配置 130s 读超时；仅发布宿主 `${HTTP_PORT:-80}`，监控三件套仅绑定宿主机 `127.0.0.1`（默认 13000/19090/19093），其余服务内网可达。VM 实际以 `-p equipops-ai` 部署于 `/home/wwp/equipops-ai`、`HTTP_PORT=18080`。详见 [部署设计](docs/deployment.md)。
- **可观测性已落地（2026-12-25）**：独立横切层而非业务补丁：Java Micrometer/Actuator 暴露 `/actuator/prometheus`，Python Agent 独立 `observability.py`（trace 上下文、结构化 JSON 日志、`/metrics`、`ObservedModelClient` 装饰器），`X-Trace-Id` 从 Java 透传到 Python；Prometheus 9 条告警规则 + Alertmanager（record-only，仅在 UI 记录与展示，不发外部通知）+ Grafana 两个自动加载看板（Overview / AI Diagnostics）。详见 [可观测性规范](docs/observability.md)。
- **后续仍保留**：报表/通知/SLA 计算、附件/转单/更正、`agent_review` 主管复核队列与重开、真实 PLC/SCADA（OPC UA、Modbus TCP）接入；可观测性后续为外部告警通知、OpenTelemetry/Jaeger、Loki 集中日志；演示栈的 HTTPS/WSS、MQTT 认证与 TLS、镜像 digest 固定属于后续加固项。

## 项目简介

EquipOps 面向中小制造工厂的设备维修与故障应急场景，覆盖“故障报修 / 模拟设备告警 → 工单 → 派工 → 安全许可 → 维修 / 备件 → 验收 → 关单 → 可靠性报表”的完整闭环，并支持模拟空压机经 MQTT 上报运行参数、后端阈值告警与 WebSocket 实时大屏展示。

Java 后端负责业务状态、备件、安全许可、权限与审计；Python AI 助手（第三阶段，只读）提供基于受控文档检索的诊断建议、引用和依据标签；AI 助手不改工单状态、不动库存、不控制设备。

## 能力概览

- **设备台账与二维码**：一机一档，扫码进入现场报修/验收页面。
- **工单状态机**：派单、接单、转单（未开工阶段）、开始维修、暂停（等备件，记录缺料明细）、恢复、返工、验收、关单、更正。
- **安全许可闸门**：上锁挂牌（LOTO）、能源隔离、资质、批准版作业指导书；结果为 `阻断(HOLD)` / `待审批(APPROVAL_REQUIRED)` / `放行(RELEASE)`；每次提交/审批保留新版本并逐项记录审批人。
- **备件管理**：预占、发料、补货、退库、释放、待退库任务；库存不能为负；并发发料条件校验；库存不变量。
- **告警受理**：人工报修与告警接入（`X-Alarm-Key`）；同设备同故障持续告警周期聚合、恢复事件与周期查询。
- **工业数据接入与实时大屏**：Python 模拟空压机经 MQTT（Mosquitto，`equipops/telemetry/+`，QoS1）周期上报温度/压力/振动/电流/工况；后端严格校验、按 `source_event_id` 幂等去重、阈值触发/滞回恢复并联动工单；WebSocket（`/ws/telemetry?token=<JWT>`）推送快照、遥测与告警帧；大屏展示实时参数、最近 60 点曲线、告警流与连接状态，断线保留最后帧并明确提示，全部标注“模拟设备遥测（MQTT）”。
- **Docker Compose 一键演示**：根目录 `compose.yaml` 编排 Nginx 前端、Java 后端、MySQL 8.4、Mosquitto、Python 模拟器与幂等种子；`bash scripts/compose-up.sh` 自动生成随机密钥 `.env`、构建并等待健康，浏览器访问 `http://<主机>:${HTTP_PORT:-80}` 即可演示。仅 Nginx 对外，其余服务在 Compose 内网；MQTT 降级为本地/内网演示。
- **SLA、通知与报表（后续）**：A/B/C 分级响应/解决时限，暂停停表，站内通知与升级记录，MTTR / 停机率 / 故障排行 / 备件消耗报表。
- **AI 诊断助手（第三阶段，只读）**：SQLite FTS5 本地检索手册与自编 SOP、带引用与证据标签；`review_required` 仅页面提示；不修改工单/库存/许可；主管复核队列 `agent_review` 与通知为后续能力。
- **电脑端 + 手机 H5**：维修主管/备件员用电脑端；操作工/维修工用手机 H5。

## 架构

```mermaid
flowchart LR
    Operator[操作工 / 维修工 H5] --> Web[电脑端 / 手机 H5]
    Supervisor[维修主管 / 备件员] --> Web
    Simulator[模拟空压机<br/>Python MQTT 发布器] --> Broker[Mosquitto MQTT Broker]
    Broker --> API[Java 后端<br/>Spring Boot 4.2.1]
    Web ---> API
    API -.-> WS[WebSocket 实时推送]
    WS -.-> Web
    API --> DB[(MySQL 8.4)]
    API -. 第三阶段 .-> Agent[Python AI 助手<br/>FastAPI + LangChain]
    Agent -.-> FTS[(SQLite FTS5<br/>本地知识索引)]
```

以上服务由根目录 `compose.yaml` 编排为一键演示栈，详见 [部署设计](docs/deployment.md)。

## 技术栈

| 层 | 已落地 / 目标版本 |
|---|---|
| Java 后端 | Java 21 LTS、Spring Boot 4.2.1、Spring `JdbcTemplate`（MyBatis-Plus 仅为已固定依赖，未调用 API）、Spring Security 7.2.1（JWT）、MySQL 8.4 LTS、Flyway 12.11.0、springdoc-openapi 3.3.0 |
| 工业接入与实时 | Eclipse Paho MQTT v3 1.2.5（QoS1 订阅、手动 ack）、Spring WebSocket、Mosquitto 2（演示）、Python 3 标准库模拟器（零第三方依赖） |
| 前端 | Vue 3.5.47、Vite 7.3.8、TypeScript、Element Plus 2.14.10（电脑端）、Vant 4.10.2（H5）、ECharts 6.1.0、Axios 1.22.0 |
| AI 助手（第三阶段） | Java 21 编排（JDK `HttpClient`、MySQL `agent_run`、幂等/脱敏/二次 allowlist 校验）；Python 3.12、FastAPI、Uvicorn、Pydantic、LangChain 1.7（`ChatOpenAI` 调 `qwen3.8-flash`，调用异常降级一次 `qwen3.7-flash`；生成前充分性裁判主 `qwen3.8-flash`、调用异常降级 `qwen3.7-flash`）、httpx、pypdf、SQLite FTS5 / BM25、版本化词典 `zh-domain-v2`；Vue 3 `AgentAdviceCard.vue` 只读卡片；MVP 不建向量库/rerank |
| 可观测性 | Prometheus 2.54.1、Alertmanager 0.27.0、Grafana 11.2.2、Spring Boot Actuator + Micrometer（Prometheus registry）、Python `prometheus-client`；指标/规则/看板全部配置即代码，告警当前 record-only |
| 部署（演示栈已落地） | Docker Compose（11 服务：9 常驻 + 2 一次性）、Nginx 1.27（同源静态 + `/api` / `/ws` 反向代理、安全头、无查询串访问日志）、MySQL 8.4、Mosquitto 2、Python 模拟器容器、`rag-index` 与内网 `agent` 容器、Prometheus/Alertmanager/Grafana（仅宿主回环）；HTTPS、镜像 digest 固定为后续加固 |

> 设计基线中的目标版本与放行门以 [docs/design.md](docs/design.md) §7、§9 为准。

## 目录结构

```text
equipops/
├─ README.md
├─ AGENTS.md       # 开发约定、环境与文档路由
├─ LICENSE / NOTICE / .env.example / .gitignore
├─ compose.yaml    # Docker Compose 一键演示栈（Nginx/后端/MySQL/Mosquitto/模拟器/seed/rag-index/agent/Prometheus/Alertmanager/Grafana）
├─ observability/  # Prometheus 规则、Alertmanager record-only 配置、Grafana provisioning 与看板 JSON
├─ backend/        # Java 后端（Spring Boot，含 Dockerfile）
├─ frontend/       # Vue 3 电脑端 + H5（含 Dockerfile 与 nginx.conf）
├─ openapi/        # OpenAPI 3.1 机器契约
├─ simulator/      # 模拟空压机 MQTT 发布器、Mosquitto 配置与 Dockerfile
├─ docs/           # 设计/契约/测试文档；历史审计与研究在 docs/archive/
├─ scripts/        # 种子数据 / compose-up.sh 一键部署脚本
├─ tests/          # 夹具与向量
├─ tooling/        # 文档与契约校验工具
└─ agent/          # Python 只读 AI 助手（SQLite FTS5 语料/检索、FastAPI /advise、测试与评测）
```

## 文档

- [设计基线](docs/design.md)
- [AI 辅助诊断实施设计（第三阶段 MVP，修订稿）](docs/ai-assistant.md)
- [Docker Compose 部署设计](docs/deployment.md)
- [可观测性设计与运行规范](docs/observability.md)
- [工业数据接入与实时推送（第二阶段）](docs/industrial-iot.md)
- [前端设计](docs/frontend-design.md)
- [领域数据模型](docs/domain-model.md)
- [API 契约](docs/api.md)
- [角色权限矩阵](docs/permissions.md)
- [SLA、通知与报表口径（后置）](docs/operations-rules.md)
- [测试设计](docs/testing.md)
- [真实模型生成与引用评测报告（2026-12-23 基线）](docs/ai-generation-eval-2026-12-23.md)
- [AI P0 生成质量修订记录（2026-12-23 基线）](docs/ai-p0-revision-2026-12-23.md)
- [AI 结构化输出与格式修复方案（2026-12-24）](docs/ai-structured-output-2026-12-24.md)
- [AI 生成前充分性裁判设计与实施（2026-12-24）](docs/ai-sufficiency-judge-design-2026-12-24.md)
- [AI 检索阈值离线扫描（2026-12-24）](docs/ai-retrieval-threshold-sweep-2026-12-24.md)
- [AI 20 条人工语义对齐报告（2026-12-24，含 2026-12-25 runtime 复核）](docs/ai-semantic-alignment-2026-12-24.md)
- [AI P0 问题与修复总账（2026-12-24）](docs/ai-p0-issues-register.md)
- [数据与许可](docs/data-license.md)
- 冻结决策与规范化：[第一阶段冻结决策](docs/contracts/phase1-decisions.md)、[规范化与哈希](docs/contracts/canonicalization.md)
- 历史归档：[编码前审计](docs/archive/pre-coding-audit.md)、[架构研究](docs/archive/research/core-architecture.md)、[技术栈核对记录](docs/archive/research/tech-stack-verification.md)
- 文档地图与按需阅读协议：[docs/INDEX.md](docs/INDEX.md)、[docs/agents/progressive-disclosure.md](docs/agents/progressive-disclosure.md)

`docs/` 下核心文档保留 v14 全量产品设计基线并已并入第二阶段当前步骤修订；实现状态与后置边界以 [docs/INDEX.md](docs/INDEX.md)、[AGENTS.md](AGENTS.md) 及各文档头部注记为准。许可证据 manifest：`docs/licenses/manifest.jsonl`。

## 数据与许可

- 演示数据均为合成数据（模拟设备、告警、工单、备件）。
- 可引入有公开许可的文档并保留署名（如 MIT-0 样例、CC BY-SA 数据集）。
- 版权设备手册**不会**在本仓库重新分发。
- 第三方数据许可在适用时记录在 `NOTICE`（摘要）中；逐文件核验记录见许可证据 manifest `docs/licenses/manifest.jsonl`，规则见 [docs/data-license.md](docs/data-license.md)。

## 路线图

1. **已完成**：设计基线与编码前放行门；第一阶段 Java 后端核心闭环（#01~#25）；第一阶段前端 F0–F5 与真实后端 E2E；第二阶段当前步骤三项业务修正（V7/V8）；第二阶段工业数据接入与实时推送（V9：MQTT 模拟器、阈值告警/聚合/恢复、WebSocket 与实时大屏）；第三阶段只读 AI 辅助诊断（V10/V11：SQLite FTS5 检索、生成前充分性裁判、只读卡片、v3 70 题评测与 20 条人工语义对齐）；Docker Compose 一键演示栈（11 服务，含可观测性三件套：Prometheus/Alertmanager/Grafana，告警 record-only）；全项目 Playwright E2E（7 spec / 25 用例，覆盖桌面端、移动端、扫码页与监控 UI，VM 干净库 25/25 通过）。
2. **第二阶段后续**：报表/通知/SLA 计算、附件/转单/更正、真实 PLC/SCADA（OPC UA、Modbus TCP）扩展。
3. **第三阶段后续**：`agent_review` 主管复核队列/重开/通知；危险词后果描述误报已修复并完成 v2 固定备件目录 70 题复跑（60/60 + 10/10、21 条有效建议/18 题、0 丢弃/0 完整性违规，见 `agent/data/parts_70_runtime_20261225_v2_summary.json`），VM `agent`/`backend` 镜像已重建并完成真实 `/advise` run #27 复验（`succeeded/sufficient/OK`；run #28 定向探针安全拒答；见 `agent/data/vm_unsafe_fix_regression_20261225.json`）；如继续提升引用逐条严格支持度，可另建未参与设计的留出题集或强化引用约束。
4. **持续**：HTTPS/WSS、MQTT 认证与 TLS、镜像 digest 固定、可观测性后续（外部告警通知、OpenTelemetry/Jaeger、Loki 集中日志）与负载/内存检查。

## 许可

MIT — 见 [LICENSE](LICENSE)。