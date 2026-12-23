# EquipOps · 设备故障应急台

> 面向中小制造工厂的设备运维与故障应急平台。

## 当前状态（2026-12-23）

- **第一阶段后端核心闭环已完成并验收**（#01~#25）：Java 21 / Spring Boot 4.2.1 / MySQL 8.4 / Flyway，V1～V9 共 26 张表（24 张核心表 + V7 `work_order_pause_part` + V8 `alarm_episode`；V9 仅新增遥测复合索引），OpenAPI 41 个 operation（19 个 JSON 请求体路由不变），四角色权限与工单投影、审计查询、严格请求与幂等执行器、哈希/契约校验。
- **第一阶段前端 F0–F5 已完成并补充 F6 实时大屏**：Vue 3 + TypeScript + Vite + Element Plus/Vant + ECharts，覆盖电脑端（维修主管/备件员）与手机 H5（操作工/维修工）；大屏已接入实时遥测曲线、连接状态、设备告警流与工单联动。
- **第二阶段当前步骤三项业务修正已完成**：
  1. 取消工单不再自动退库：只释放剩余预占，已发未退备件转为待退库任务（`GET /api/spare-parts/return-tasks`），由备件员退库核销；
  2. 暂停等备件关联缺料明细（`work_order_pause_part`）：继续维修按缺料备件逐项校验实际发料量，不足返回 `CONTINUE_CONDITION_NOT_MET` 与 `missing_parts`；
  3. 持续告警按活跃周期聚合与恢复（`alarm_episode`）：同设备同故障周期内聚合、滚动窗口满写汇总、支持 `POST /api/integrations/alarms/recovery` 恢复与 `GET /api/alarm-episodes` 查询。
- **第二阶段工业数据接入与实时推送已完成并验证**：
  - Python 模拟空压机（`simulator/equipops_simulator.py`，零第三方依赖）通过 MQTT QoS1 周期上报遥测 → 后端 `MqttTelemetrySubscriber` 订阅、严格校验、幂等去重与整事务处理；
  - 阈值触发（温度高/压力低/振动异常）复用告警周期聚合与建单，滞回恢复写 recovery 事件且不自动关单、无活跃周期不写 orphan 事件；
  - `GET /api/telemetry/latest`、`GET /api/equipment/{id}/telemetry` 与 `WS /ws/telemetry?token=<JWT>` 提供快照/遥测/告警帧；前端大屏实时展示参数、ECharts 曲线、告警流，断线保留最后帧并明确提示，模拟数据统一标注“模拟设备遥测（MQTT）”。
- **验证基线**：后端 413 个自动化测试（本机 Windows 329 通过 / 84 个真实 MySQL 用例跳过；VM MySQL 8.4 全量 413/0/0/0）；前端 Vitest 27 通过、`typecheck`/`build` 通过；Playwright 真实后端 E2E 3/3；VM 上 Mosquitto 2.0.18 + 模拟器 + Paho 后端 + Chrome 大屏真实链路验收通过（45 条完整周期遥测：3 触发、12 聚合、3 恢复，3 张工单、3 个周期全部 recovered）。
- **Docker Compose 一键演示栈已落地并验证（2026-12-23）**：`bash scripts/compose-up.sh` 首次自动生成 `.env` 并完成构建、启动、Flyway V9、幂等种子与等待健康；Nginx 同源托管前端并反代 `/api`、`/ws`，仅发布宿主 80 端口，MySQL、Mosquitto、后端与模拟器仅内网可达；VM Docker 29.9.2 + Compose v5.6.1 验证干净启动、命名卷持久化、安全头/转发头与日志脱敏、Chrome 大屏触发→恢复无 console error、容器化 E2E 3/3（49.2s），运行态内存约 704 MiB。详见 [部署设计](docs/deployment.md)。
- **后续仍保留**：报表/通知/SLA 计算、第三阶段只读 AI 诊断助手（含附件、转单、更正等后置项）、真实 PLC/SCADA（OPC UA、Modbus TCP）接入；演示栈的 HTTPS/WSS、MQTT 认证与 TLS、镜像 digest 固定属于后续加固项。

## 项目简介

EquipOps 面向中小制造工厂的设备维修与故障应急场景，覆盖“故障报修 / 模拟设备告警 → 工单 → 派工 → 安全许可 → 维修 / 备件 → 验收 → 关单 → 可靠性报表”的完整闭环，并支持模拟空压机经 MQTT 上报运行参数、后端阈值告警与 WebSocket 实时大屏展示。

Java 后端负责业务状态、备件、安全许可、权限与审计；Python AI 助手（后续阶段）只提供只读的诊断建议，基于有许可的文档检索，给出引用和依据标签；AI 助手不改工单状态、不动库存、不控制设备。

## 能力概览

- **设备台账与二维码**：一机一档，扫码进入现场报修/验收页面。
- **工单状态机**：派单、接单、转单（未开工阶段）、开始维修、暂停（等备件，记录缺料明细）、恢复、返工、验收、关单、更正。
- **安全许可闸门**：上锁挂牌（LOTO）、能源隔离、资质、批准版作业指导书；结果为 `阻断(HOLD)` / `待审批(APPROVAL_REQUIRED)` / `放行(RELEASE)`；每次提交/审批保留新版本并逐项记录审批人。
- **备件管理**：预占、发料、补货、退库、释放、待退库任务；库存不能为负；并发发料条件校验；库存不变量。
- **告警受理**：人工报修与告警接入（`X-Alarm-Key`）；同设备同故障持续告警周期聚合、恢复事件与周期查询。
- **工业数据接入与实时大屏**：Python 模拟空压机经 MQTT（Mosquitto，`equipops/telemetry/+`，QoS1）周期上报温度/压力/振动/电流/工况；后端严格校验、按 `source_event_id` 幂等去重、阈值触发/滞回恢复并联动工单；WebSocket（`/ws/telemetry?token=<JWT>`）推送快照、遥测与告警帧；大屏展示实时参数、最近 60 点曲线、告警流与连接状态，断线保留最后帧并明确提示，全部标注“模拟设备遥测（MQTT）”。
- **Docker Compose 一键演示**：根目录 `compose.yaml` 编排 Nginx 前端、Java 后端、MySQL 8.4、Mosquitto、Python 模拟器与幂等种子；`bash scripts/compose-up.sh` 自动生成随机密钥 `.env`、构建并等待健康，浏览器访问 `http://<主机>:${HTTP_PORT:-80}` 即可演示。仅 Nginx 对外，其余服务在 Compose 内网；MQTT 降级为本地/内网演示。
- **SLA、通知与报表（后续）**：A/B/C 分级响应/解决时限，暂停停表，站内通知与升级记录，MTTR / 停机率 / 故障排行 / 备件消耗报表。
- **AI 诊断助手（第三阶段，只读）**：SQLite FTS5 本地检索手册/历史，带引用、依据标签；低依据转维修主管复核队列。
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
| AI 助手（第三阶段） | Python 3.12、FastAPI、LangChain、Uvicorn、Pydantic、SQLite FTS5 / BM25 |
| 部署（演示栈已落地） | Docker Compose、Nginx 1.27（同源静态 + `/api` / `/ws` 反向代理、安全头、无查询串访问日志）、MySQL 8.4、Mosquitto 2、Python 模拟器容器；运行态内存实测约 704 MiB；HTTPS、镜像 digest 固定为后续加固 |

> 设计基线中的目标版本与放行门以 [docs/design.md](docs/design.md) §7、§9 为准。

## 目录结构

```text
equipops/
├─ README.md
├─ AGENTS.md       # 开发约定、环境与文档路由
├─ LICENSE / NOTICE / .env.example / .gitignore
├─ compose.yaml    # Docker Compose 一键演示栈（Nginx/后端/MySQL/Mosquitto/模拟器/seed）
├─ backend/        # Java 后端（Spring Boot，含 Dockerfile）
├─ frontend/       # Vue 3 电脑端 + H5（含 Dockerfile 与 nginx.conf）
├─ openapi/        # OpenAPI 3.1 机器契约
├─ simulator/      # 模拟空压机 MQTT 发布器、Mosquitto 配置与 Dockerfile
├─ docs/           # 设计/契约/测试文档；历史审计与研究在 docs/archive/
├─ scripts/        # 种子数据 / compose-up.sh 一键部署脚本
├─ tests/          # 夹具与向量
├─ tooling/        # 文档与契约校验工具
└─ agent/          # Python AI 助手（第三阶段，暂未创建）
```

## 文档

- [设计基线](docs/design.md)
- [Docker Compose 部署设计](docs/deployment.md)
- [工业数据接入与实时推送（第二阶段）](docs/industrial-iot.md)
- [前端设计](docs/frontend-design.md)
- [领域数据模型](docs/domain-model.md)
- [API 契约](docs/api.md)
- [角色权限矩阵](docs/permissions.md)
- [SLA、通知与报表口径（后置）](docs/operations-rules.md)
- [测试设计](docs/testing.md)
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

1. **已完成**：设计基线与编码前放行门；第一阶段 Java 后端核心闭环（#01~#25）；第一阶段前端 F0–F5 与真实后端 E2E；第二阶段当前步骤三项业务修正（V7/V8）；第二阶段工业数据接入与实时推送（V9：MQTT 模拟器、阈值告警/聚合/恢复、WebSocket 与实时大屏）；Docker Compose 一键演示栈（Nginx、MySQL 8.4、Mosquitto、后端、模拟器、幂等 seed）。
2. **第二阶段后续**：报表/通知/SLA 计算、真实 PLC/SCADA（OPC UA、Modbus TCP）扩展。
3. **第三阶段**：Python AI 只读诊断助手（本地 FTS 检索、带引用建议、评测脚本）。
4. **持续**：HTTPS/WSS、MQTT 认证与 TLS、镜像 digest 固定、监控与负载/内存检查。

## 许可

MIT — 见 [LICENSE](LICENSE)。