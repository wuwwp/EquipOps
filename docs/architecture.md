# EquipOps 系统架构与代码地图（现行）

<!-- doc-meta
summary: 系统定位、运行时组件、核心数据流、代码地图与当前实现边界。
tags: architecture, overview, code-map
-->

> 状态：2026-12-27 核对代码后的现行总览（含权限体系重构 P0–P5、会话认证改造与 v10 精简重构 WP2–WP5：MyBatis-Plus 仓储、许可有效期/班次、简化 SLA 报表）。业务规则见 [design.md](design.md)、[domain-model.md](domain-model.md) 与 [domain-enums.md](domain-enums.md)；接口与权限见 [api.md](api.md)、[permissions.md](permissions.md)；部署与运行见 [deployment.md](deployment.md)；测试见 [testing.md](testing.md)；AI 见 [ai-assistant.md](ai-assistant.md)、[ai-sufficiency-judge.md](ai-sufficiency-judge.md)、[ai-evaluation.md](ai-evaluation.md)；可观测性见 [observability.md](observability.md)。
> 历史设计与一次性报告已移至 [docs/archive](archive/README.md)。

## 1. 系统定位

EquipOps 是面向制造企业设备维修场景的演示级系统：四个角色通过桌面 Web 或手机 H5 完成“报修/告警 → 工单 → 派单/接单 → 安全许可 → 维修/备件 → 验收 → 关单”的闭环；模拟空压机经 MQTT 上报遥测并驱动告警周期；维修中可由当前被指派维修工发起只读 AI 辅助诊断；全栈提供 Prometheus/Alertmanager/Grafana 可观测性（告警仅 record-only）。

## 2. 运行时组件

Docker Compose 共 11 个服务（9 个常驻 + 2 个一次性任务），仅 `frontend` 对外发布 HTTP 端口：

| 服务 | 端口/访问 | 职责 |
|---|---|---|
| `frontend` | 宿主 `${HTTP_PORT:-80}`（VM 验收用 `18080`） | Nginx 1.27：Vue 静态资源、`/api` 反代、`/ws` 升级、SPA 回退、安全头、无查询串日志 |
| `backend` | 内网 `8080` | Java 21 / Spring Boot：REST、MySQL 服务端会话 + Cookie/CSRF、Flyway、MyBatis-Plus + Mapper XML、MQTT 订阅、WebSocket 推送、AI 编排与幂等/审计、简化 SLA 扫描与报表 |
| `mysql` | 内网 `3306` | MySQL 8.4；Flyway `V0`（占位）+ `V1`–`V13` 共 28 张业务表（V12 新增 `user_session`；V13 只给 `safety_permit` 增加可空 `valid_from`/`valid_until` 与成对 CHECK，不加表） |
| `mosquitto` | 内网 `1883` | MQTT broker（演示匿名明文，不持久化） |
| `simulator` | 无 | Python 模拟空压机，按 `SIMULATOR_INTERVAL_SECONDS` 上报 `equipops/telemetry/+` |
| `seed` | 一次性 | 幂等种子：3 车间、4 演示账号、12 设备、2 备件、0 工单 |
| `rag-index` | 一次性 | 复用 `equipops-agent:local`，构建 `rag.sqlite3` / `allowlist.json` 到命名卷 `equipops-rag-data` |
| `agent` | 内网 `8000` | Python 3.12 + FastAPI：`GET /health`、`GET /metrics`、内部 `POST /advise`（`X-Internal-Token`） |
| `prometheus` | `127.0.0.1:${PROMETHEUS_PORT:-19090}` | 抓取 backend/agent 指标、加载 9 条告警规则、15d 保留 |
| `alertmanager` | `127.0.0.1:${ALERTMANAGER_PORT:-19093}` | 告警分组/去重/静默与 `record-only` 展示，不接外部通知 |
| `grafana` | `127.0.0.1:${GRAFANA_PORT:-13000}` | 预置 Prometheus/Alertmanager 数据源与 Overview（13 面板）/ AI Diagnostics（11 面板）看板 |

数据归属：

- MySQL：28 张表（核心业务 + `alarm_episode` / `work_order_pause_part` / `agent_run` / V12 `user_session` 等）。`agent_run` 在 V10 建表、V11 增加 `sufficiency_judge`；`user_session` 在 V12 建表（仅存会话 SHA-256 哈希，不存原始会话值）；V13 在 `safety_permit` 增加可空 `valid_from`/`valid_until`（成对 CHECK，旧双空票保留但不可放行），表数量不变；**不存在** `agent_review`、`attachment`、`work_order_transfer`、`work_order_correction`、`notification` 等后续阶段表。
- SQLite（`equipops-rag-data/rag.sqlite3`）：11 份文档（9 份入索引 + 2 份留出）、23 父块、67 子块、23 条 allowlist、2 条留出块；Schema 为 `rag_document` / `rag_parent_chunk` / `rag_child_chunk` / `rag_child_fts` / `rag_index_meta`。
- 只读 allowlist：`/data/rag/allowlist.json`，Python 调用模型前与 Java 收到响应后共用的许可白名单。
- 命名卷：`equipops-mysql-data`、`equipops-rag-data`、`equipops-prometheus-data`、`equipops-alertmanager-data`、`equipops-grafana-data`。

## 3. 核心数据流

### 3.1 工单与库存闭环

1. 扫码 / 手工报修 / 模拟告警 / 外部告警写 `equipment_event` 与 `work_order_source_event`，按 `(equipment_id, fault_type_code)` 生成或并入开放工单；持续告警进入 `alarm_episode` 周期聚合。
2. 主管派单 → 维修工接单 → A/B 类 5 项阻断+2 项审批、C 类仅 LOTO → 主管审批放行（放行版本绑定当前上海班次有效期 `[valid_from, valid_until)`）→ 开工（创建 `repair_cycle`）；`accepted`/`returned`/`paused`/`in_progress` 可重新确认或审批许可，跨班旧票失效后需当班重提。
3. 保存维修记录、申请备件预占；备件员按预占发料/补货/退库；暂停必须带缺料明细；恢复需最新有效 `RELEASE` 许可、`expected_pause_id` 匹配当前唯一打开暂停、`conditions_unchanged=true` 且缺料逐项满足；暂停中可重新确认/审批许可但不改变暂停状态与缺料基线。
4. 提交验收 → 操作工通过/退回 → 主管关单/取消。取消只释放剩余预占、不自动退库，已发未退形成待退库任务。简化 SLA 在建单写入 `due_*`，接单/首次提交即时判定响应/修复结果，每分钟扫描严格超时；`GET /api/reports/sla` 按上海时区 `[from, to)` 汇总超时率（响应不扣暂停、修复扣全部暂停；取消排除、旧空 `due_*` 跳过）。
5. 全写操作（除登录、登出、告警接收/恢复外）要求 `Idempotency-Key`；幂等记录带 5 分钟租约与 owner fencing；事务写路径统一锁顺序与 1213/1205 重试。浏览器认证使用 HttpOnly 会话 Cookie（`user_session` 存 SHA-256 哈希）与 Header-only CSRF，业务写另带 `X-EquipOps-Actor-Id` 身份一致性 Header；调度清理任务删除过期/已吊销超 7 天会话。

### 3.2 只读 AI 诊断

入口仅 `POST /api/work-orders/{id}/advice`（当前被指派维修工且工单 `in_progress`）与 `GET /api/agent-runs/{id}`（主管 `audit` / 当前维修工 `full` 或 `summary`）。Java 构建快照与脱敏上下文 → Python 本地检索 + allowlist 前置门禁 → 生成前充分性裁判（`judge-v3-2026-12-24`，仅 `sufficient` 进入生成）→ 生成 `causes/steps/part_suggestions/citations` → Python 结构/引用/危险词校验 → Java allowlist 二次校验与落库。任何失败受控降级，不改工单/库存。

### 3.3 遥测与实时推送

模拟器 → Mosquitto → backend MQTT 订阅落 `equipment_event` 并评估阈值滞回 → 告警/恢复事件与 `alarm_episode` → `/ws/telemetry`（会话 Cookie + 精确 `Origin` 白名单 + `telemetry:read` 握手鉴权，PENDING→ACTIVE 注册，60 秒复核）推送 `snapshot` / `telemetry` / `alarm` 帧 → 桌面监控大屏。

### 3.4 可观测性

backend Actuator/Micrometer 暴露 `/actuator/prometheus` 并生成结构化日志与 `trace_id`；权限拒绝/资源越界输出去重脱敏的 `event=authz_denied` 单行日志（`trace_id actor_id role permission route_template reason http_status`，401/普通 404/409 不记，拒绝指标未启用）；Python `/metrics` 暴露 `equipops_agent_*` 指标与 JSON 日志；Prometheus 抓取两服务并评估 `observability/prometheus/rules/equipops-alerts.yml`，Alertmanager `record-only`，Grafana 预置看板。`X-Trace-Id` 从 Nginx/Java/Python/审计日志贯通。

## 4. 代码地图

| 路径 | 内容 |
|---|---|
| `backend/src/main/java/com/equipops/` | `identity`（登录/会话创建与吊销/限流）、`catalog`（设备/扫码/故障类型）、`intake`（报修/告警/重复裁决）、`workorder`（工单查询/动作/MyBatis Mapper）、`permit`（安全许可与班次/有效期）、`repair`（维修记录/验收/暂停恢复）、`inventory`（备件/预占/流水/待退库）、`downtime`、`telemetry`（MQTT/告警周期/WebSocket）、`sla`（简化 SLA 判定/扫描/报表）、`agent`（AI 编排/校验/落库）、`audit`、`shared`、`bootstrap`；`shared/persistence` 提供 MyBatis 类型处理器，`shared/security` 含 `SessionAuthenticationFilter` / `SessionService` / `CookieCsrfTokenRepository` 配置 / `ActorConsistencyInterceptor` / `SessionCleanupJob`，以及 `WorkOrderAccessPolicy` / `WorkOrderScope` / `WorkOrderScopeSql`（共享查看范围与精确车间匹配）、`Permission` / `RolePermissions`（权限码与角色映射）、`AuthzDenialReason` / `AuthzDenialLogger` / `RequiredPermissionInterceptor`（内部拒绝原因与结构化日志） |
| `backend/src/main/java/com/equipops/workorder/query/`、`permit/`、`inventory/` | 角色投影白名单（`WorkOrderViewProjection`、`SafetyPermitViewProjection`、`ReservationViewProjection`）与 Scope 驱动查询；`MyBatis*Repository` 与 `backend/src/main/resources/mapper/` 下 XML 实现原有 JDBC 仓储 |
| `backend/src/main/resources/db/migration/` | Flyway `V0`–`V13` |
| `agent/app/` | `main.py`（FastAPI 认证/入口）、`config.py`、`schemas.py`、`service.py`（检索/裁判/生成/校验/降级）、`build_index.py`（语料建库与 allowlist 发布）、`retrieval.py`、`sufficiency.py`、`model_client.py`、`tokenizer.py`、`observability.py` |
| `agent/scripts/` | 离线评测 `eval_retrieval.py` / `eval_generation.py` / `eval_sufficiency_judge.py` / `eval_sufficiency_phase1.py` / `eval_locked_ab.py` / `eval_retrieval_threshold.py` |
| `agent/evals/` | 评测集：`in_index_50.jsonl`、`holdout_20.jsonl`、`locked_10.jsonl`、`calibration_20.jsonl`、`calibration_20_v2.jsonl`、`hard_negatives_15.jsonl`、`fixed_parts_catalog.json` |
| `agent/corpus/` | `corpus_registry.json`、`external/aws/`（2 份 MIT-0）、`synthetic/`（7 份）、`holdout/`（2 份，不建索引） |
| `frontend/src/` | Vue 3 + Vite + TS：`pages/desktop`、`pages/mobile`、`pages/ScanPage.vue`、`pages/HomeRedirect.vue`、`components/AgentAdviceCard.vue`、`layouts/`、`composables/`、`router/`、`stores/`、`api/`、`utils/`；页面细节见 [frontend-pages.md](frontend-pages.md) |
| `frontend/tests/`、`frontend/e2e/` | Vitest 45 用例；7 个 Playwright spec / 25 用例（见 [testing.md](testing.md)） |
| `observability/` | Prometheus 配置/规则、Alertmanager 配置、Grafana provisioning 与两个看板 |
| `openapi/equipops-v1.yaml` | 唯一机器契约（操作数、写操作、幂等/错误码与权限码等计数基线见 [status.md](status.md)；`cookieAuth` + 2 个 `alarmKey` 机器接口） |
| `scripts/` | `compose-up.sh`（首启生成 `.env`/校验/启动/等待）、`seed`、`check-openapi`（OpenAPI lint + 契约检查 + 后端路由一致性测试）、`verify_hash_vectors.mjs`（跨语言规范化哈希向量） |
| `tooling/context-check/`、`tooling/contract-check/`、`tooling/docs/` | 文档锚点与契约一致性校验、INDEX 生成（`build-index.mjs`）与全量 Markdown 相对链接检查（`check-links.mjs`） |

## 5. 当前实现边界

已实现：核心工单闭环、安全许可版本与班次有效期、备件库存与待退库、MQTT 遥测与告警周期、WebSocket 大屏、扫码/设备/审计/分析页、只读 AI 辅助诊断（含充分性裁判、生成端异常降级、备件建议）、简化 SLA 结果/每分钟超时扫描/SLA 超时率报表（`GET /api/reports/sla`）、MySQL 服务端会话 Cookie + Header-only CSRF + WebSocket Cookie/Origin 鉴权、MyBatis-Plus + Mapper XML 仓储、Compose 一键部署、可观测性三件套、全项目 Playwright E2E。

后续阶段（设计保留、代码/表/OpenAPI 均未落地）：附件上传与对账、转单申请/审批、已完成工单更正、通知中心/80% 提醒、MTTR/停机/故障排行/备件消耗等其他报表、设备履历接口、AI 复核队列 `agent_review` / 重开 / 通知、`input_redaction` 可选增强、生产 HTTPS/WSS 实际证书部署与 MQTT 认证、镜像 digest 固定。文档中涉及这些能力的段落已标注“后续/未实现”，不得当作现状引用。