# 可观测性设计与运行规范（Observability）

<!-- doc-meta
summary: 可观测性架构、指标规范、日志与 trace 关联、告警看板、部署访问、验证与强约束。
tags: observability, metrics, prometheus, grafana
-->

> 状态：2026-12-25 设计并实施，2026-12-26 会话认证改造后复验，2026-12-27 v10 重构验收（提交 `a97664e`）复跑全量 E2E 通过；监控 UI 用例覆盖 3 条、Grafana 看板 1 条。适用对象：Java 后端、Python Agent、Docker Compose 部署栈及后续 AI 开发。

## 1. 目标与边界

本项目的可观测性目标不是堆监控组件，而是让线上问题能回答四个问题：

1. **服务是否正常**：Prometheus `up`、Actuator/Agent 健康检查、业务结果状态；
2. **慢在哪里**：HTTP 延迟、JVM/连接池指标、Agent 8 个阶段耗时、模型/裁判耗时；
3. **AI 调用是否异常**：模型错误、降级、裁判结论、`JUDGE_INVALID`、token 用量；
4. **一个请求经历了什么**：同一个 `X-Trace-Id` 串起 Java 日志、Python 结构化日志与 `agent_run` 审计记录。

当前范围：单机 Docker Compose 内的 Prometheus + Alertmanager + Grafana 平台化闭环。**不包含** OpenTelemetry/Jaeger 自动 Span 树、Loki/ELK 集中日志、多集群高可用和外部即时通讯告警通知；告警先只在 Alertmanager/Grafana 页面记录与展示，后续接入通知渠道时只需补 Alertmanager receiver。

设计原则：可观测性是独立横切层，指标、日志、trace 透传只能在统一适配边界接入；业务规则、接口契约和业务表不因可观测性改造而改变。

## 2. 架构与目录

### 2.1 组件拓扑

```text
Browser -> Nginx(frontend) -> backend:8080 -> agent:8000 -> LLM/Retriever
                                     │              │
                                     └───── X-Trace-Id ─────┘
Prometheus:9090  --scrape--> backend:8080/actuator/prometheus
        │        --scrape--> agent:8000/metrics
        ├── 告警规则 --> Alertmanager:9093（record-only，页面可见，不发外部通知）
        └── 数据源 --> Grafana:3000（预置 Overview / AI Diagnostics 看板）
```

- Prometheus、Alertmanager、Grafana 仅绑定宿主机 `127.0.0.1`，通过 SSH 隧道访问；不改变 Nginx 对外入口，也不对外暴露 `/actuator` 或 `/metrics`。
- 告警以 **Prometheus 规则为唯一来源**，Alertmanager 只做分组、去重、静默和页面记录；Grafana 只读展示，不允许页面手工改配置作为唯一来源。

### 2.2 仓库布局

- `observability/prometheus/prometheus.yml`：抓取目标与 Alertmanager 连接；
- `observability/prometheus/rules/equipops-alerts.yml`：全部告警规则；
- `observability/alertmanager/alertmanager.yml`：record-only 路由配置；
- `observability/grafana/provisioning/`：数据源与看板自动加载配置；
- `observability/grafana/dashboards/equipops-overview.json`：后端与依赖总览；
- `observability/grafana/dashboards/equipops-ai.json`：AI 调用、阶段耗时、模型降级与裁判诊断；
- `backend/`：Micrometer + Actuator 暴露 `/actuator/prometheus`；`HttpPythonAgentClient` 统一透传 `X-Trace-Id`；
- `agent/app/observability.py`：Python 独立可观测层（trace 上下文、结构化日志、指标、模型客户端装饰器）；
- `compose.yaml`：新增 `prometheus`、`alertmanager`、`grafana` 三个常驻服务。

## 3. 指标规范

### 3.1 通用约束

- 指标名统一使用 `equipops_` 前缀（Java 自动指标保留 Micrometer 标准名）。
- 标签必须是受控低基数枚举；**禁止**把 `work_order_id`、`agent_run_id`、用户名、IP、Prompt、用户问题、维修单原文、模型原始输出、密钥或 Token 放进标签或示例。
- 延迟统一用秒（Histogram），吞吐用 Counter（Prometheus 导出带 `_total`），状态/开关用 Gauge。
- 新增指标必须同步：本文件、至少一条验证测试、Grafana 看板或明确说明不上面板；告警规则变更必须跑 `promtool check rules`。
- 单个请求的细节不再复制进指标，留在日志与 `agent_run` 审计中；指标只承担聚合趋势与告警。

### 3.2 后端指标

- **自动指标**：Spring Boot Actuator + Micrometer + `micrometer-registry-prometheus` 暴露 HTTP 服务指标（`http_server_requests_seconds_*`，开启直方图）、JVM（`jvm_memory_*`、`jvm_gc_*`）、Hikari 连接池（`hikaricp_connections_*`）与进程指标。
- **拒绝指标（后置独立验收，P5 未启用）**：`authz_denied` 当前只写结构化日志，不新增 Counter。后续如启用拒绝指标，仅允许低基数标签 `permission`、`reason`（不得写 route_template、原始 URI、扫码 token、资源 id、用户名），同步本文件、验证测试与 Grafana 看板；现有告警保持 record-only。
- **AI 客户端指标**：由 `PythonAgentClient` 边界的装饰器 `ObservedPythonAgentClient` 统一记录（`AgentClientMetrics` 负责命名与标签归一），业务 Service 不散落埋点：
  - `equipops_backend_agent_calls_total{outcome}`：`ok`、`timeout`、`unreachable`、`unauthorized`、`non_200`、`invalid_response`、`unexpected`；
  - `equipops_backend_agent_call_duration_seconds_{bucket,count,sum}`：Java 调用 Python `/advise` 的耗时，带 `outcome` 标签和直方图桶。
- **安全约束**：`/actuator/health`、`/actuator/prometheus` 在 Spring Security 放行 GET 供 Compose 内网健康检查/Prometheus 抓取，且不查用户会话、不生成 CSRF Cookie；Nginx 已对 `/actuator/` 返回 404，backend 端口不映射宿主机。若未来拆分管理端口或暴露给其他网络，必须改为独立管理端口或抓取认证。
- **协议兼容**：Spring Boot 4 在 OpenMetrics 内容协商下会输出 `# TYPE jvm info`，Prometheus 2.54 会报 `invalid metric type "info"`；因此 Prometheus 的 `equipops-backend` job 固定 `scrape_protocols: [PrometheusText0.0.4]`，使用 Micrometer 兼容的 Prometheus 文本格式。

### 3.3 Agent 指标

Python `agent/app/observability.py` 使用 `prometheus-client` 暴露 `/metrics`，所有标签均为受控枚举：

| 指标（Prometheus 导出名） | 类型 | 标签 | 用途 |
|---|---|---|---|
| `equipops_agent_http_requests_total` | Counter | `method,endpoint,status` | `/advise` HTTP 请求量与状态；`/health`、`/metrics` 自身不计数 |
| `equipops_agent_http_request_duration_seconds` | Histogram | `method,endpoint` | `/advise` HTTP 端到端延迟 |
| `equipops_agent_advice_runs_total` | Counter | `status,evidence_label` | 诊断业务结果分布（`succeeded/degraded/failed`） |
| `equipops_agent_stage_duration_seconds` | Histogram | `stage` | 8 个执行阶段耗时（仅记录 >0ms 的阶段） |
| `equipops_agent_model_calls_total` | Counter | `purpose,model,role,outcome` | 模型实际调用：`purpose=generation/judge`，`role=primary/fallback`，`outcome=ok/timeout/connection/rate_limited/server_error/bad_request/other` |
| `equipops_agent_model_call_duration_seconds` | Histogram | `purpose,model,role` | 模型单次调用耗时 |
| `equipops_agent_model_tokens_total` | Counter | `purpose,model,role,kind` | `kind=prompt/completion` 的 token 用量 |
| `equipops_agent_judge_results_total` | Counter | `verdict,valid,fallback_used` | 充分性裁判结论与校验结果 |
| `equipops_agent_index_ready` | Gauge | — | 索引可用（1/0） |
| `equipops_agent_allowlist_ready` | Gauge | — | allowlist 可用（1/0） |
| `equipops_agent_model_configured` | Gauge | — | 生成模型已配置（1/0） |
| `equipops_agent_judge_configured` | Gauge | — | 裁判模型已配置（1/0） |

实现边界：

- `ObservedModelClient` 装饰器在创建模型客户端时包装，统一记录 `purpose/role/model` 下的调用结果、耗时和 token；不在检索、校验等业务分支里散落计时器。
- `main.py` 的 `/advise` 响应出口调用 `record_advice_result(result)`，一次记录业务结果、阶段耗时与裁判诊断；`/metrics` 抓取时刷新健康类 Gauge。
- 阶段耗时字段与 `docs/ai-assistant.md#8. 可观测性与验证` 中的 `stage_timings` 保持同一来源，不另造一套口径。

## 4. 日志与 trace 关联

- Java：`TraceIdFilter` 为请求生成或透传 `X-Trace-Id`（匹配 `[A-Za-z0-9_-]{8,64}`），写入 MDC、响应头、错误响应体与 `audit_log`；日志模板统一含 `[trace_id=...]`。
- 权限拒绝结构化日志（P5）：`AuthzDenialLogger` 经 `GlobalExceptionHandler` 与 `RestAccessDeniedHandler` 共用，只对 `PERMISSION_DENIED` 与 `OUT_OF_SCOPE` 每请求至多输出一条 `WARN`：`event=authz_denied trace_id=<trace> actor_id=<内部用户id> role=<角色> permission=<权限码或-> route_template=<路径模板或-> reason=PERMISSION_DENIED|OUT_OF_SCOPE http_status=<403|404>`。`permission` 由 `RequiredPermissionInterceptor` 从 HandlerMethod 的唯一 `hasAuthority('...')` 捕获；`route_template` 取 MVC 最佳匹配模板，不记录原始 URI/查询串/扫码 token/资源 id；字段值经白名单正则清洗，非法值替换为 `-`；不记录 token、请求体、用户名、密码、幂等键。401 未认证/会话过期/吊销、CSRF 校验失败（403 `CSRF_INVALID`）、身份一致性失败（403 `ACTOR_MISMATCH`）、普通 404（`NOT_FOUND`）与状态冲突（`STATE_CONFLICT`/409）不记录 `authz_denied`。`GlobalExceptionHandler.handleNotFound` 只记录 `trace_id`，不回显原始异常路径。会话原始 ID 仅写入 HttpOnly Cookie，不写数据库、不写日志；日志排查只使用内部 `user_id`/trace 与吊销原因码，不记录 session id 或 CSRF token。
- Java → Python：`HttpPythonAgentClient` 在调用 `/advise` 时统一附加 `X-Trace-Id`；Python middleware 校验并沿用该值，缺失/非法时生成新 UUID，并回写响应头 `X-Trace-Id`。
- Python 日志：`agent/app/observability.py` 为 `equipops.agent` logger 配置单行 JSON 格式，字段包含 `timestamp`、`level`、`logger`、`event`、`trace_id`、`fields`；请求访问日志只记方法、路径、状态和耗时，业务日志只记受控摘要（状态、阶段耗时、模型/裁判元数据），**不记录**请求 body、query、Prompt、引用原文、模型原始输出或密钥。
- 同一请求可按 `X-Trace-Id` 查 Java 日志、Python 日志与 `audit_log.trace_id` / `agent_run` 审计记录；Python 日志不写数据库，运行细节仍以 `agent_run` 为权威审计来源。
- 当前为 `trace_id` 级日志关联，不是 OpenTelemetry 自动 Span 树；如需自动调用树，后续在相同 trace 上下文约定上接入 OTel，不替换业务审计字段。

## 5. 告警与看板

### 5.1 告警规则

规则文件 `observability/prometheus/rules/equipops-alerts.yml`，字段包含 `severity`、`summary`、`description`，并指向本文件排障章节：

| 告警 | 条件 | 严重级别 | 说明 |
|---|---|---|---|
| `EquipOpsTargetDown` | `up{job=~"equipops-backend\|equipops-agent"} == 0` 持续 1m | critical | 抓取目标不可用 |
| `EquipOpsBackendHigh5xxRate` | 后端全部 HTTP 请求 5xx 比例 >5% 持续 5m | warning | 后端接口错误率异常 |
| `EquipOpsBackendHighLatencyP95` | 非 advice 请求 P95 >2s 持续 5m | warning | 后端接口延迟异常 |
| `EquipOpsBackendHeapHigh` | JVM 堆使用率 >90% 持续 10m | warning | 内存压力 |
| `EquipOpsAgentHighFailureRate` | `status="failed"` 的业务结果比例 >20% 持续 5m | warning | Agent 生成/裁判失败升高 |
| `EquipOpsAgentHighLatencyP95` | `/advise` HTTP P95 >20s（10 分钟速率窗口），持续 5m 触发 | warning | 诊断端到端延迟异常 |
| `EquipOpsModelFallbackHigh` | fallback 模型调用占比 >10% 持续 5m | warning | 主模型异常触发降级 |
| `EquipOpsJudgeInvalid` | 10m 内 `valid="false"` 的裁判结果 >0 | warning | 裁判校验失败，需查 `agent_run.sufficiency_judge` |
| `EquipOpsAgentIndexNotReady` | 索引或 allowlist Gauge 为 0 持续 5m | critical | 检索/授权门不可用 |

告警当前为 record-only：Prometheus 评估规则后发送到 Alertmanager，Alertmanager 的 `record-only` receiver 不配置任何外部通知，仅在 UI 展示活跃告警；后续接入飞书/邮件等，只需在 `observability/alertmanager/alertmanager.yml` 增加 receiver 与路由，不改应用代码。

### 5.2 Grafana 看板

数据源和看板通过 `observability/grafana/provisioning/` 自动加载：

- **EquipOps Overview**：目标在线、后端 QPS/5xx 比例/P95/P99、JVM 堆使用、Hikari 连接池、Java 调 Agent 结果与耗时、Agent HTTP 请求与延迟、Agent 健康 Gauge。
- **EquipOps AI Diagnostics**：诊断业务结果分布、阶段 P95（按 `stage` 标签）、模型调用按用途/模型/角色/结果分布、模型调用延迟、fallback 调用、token 用量速率、裁判 verdict/valid/fallback 分布。
- **比例卡片口径**：Overview 的“后端 5xx 比例/Agent 诊断失败比例”和 AI Diagnostics 的“诊断成功比例/诊断失败比例/模型降级比例”使用当前进程累计计数器计算比例，分母为 0 时显示 `noValue: 无请求`（面板 description 已注明“进程重启后计数器归零”）；不使用 5m `rate`/`increase` 直接做空窗比率，避免无流量时显示红色 0%，也避免新 label 序列首次自增被 Prometheus `increase` 漏算。告警仍使用 5m/10m 窗口速率规则。

看板 JSON 与规则均在版本库；Grafana 页面修改不会自动保存回仓库，演练或开发时只允许改文件后重新 provision。

## 6. 部署与访问

- 端口：`PROMETHEUS_PORT`（默认 19090）、`ALERTMANAGER_PORT`（默认 19093）、`GRAFANA_PORT`（默认 13000），均绑定宿主机 `127.0.0.1`。
- `.env` 新增必填 `GRAFANA_ADMIN_PASSWORD`；`scripts/compose-up.sh` 首次生成或为旧 `.env` 自动补齐随机值，不写入仓库。
- 本地/VM 访问需 SSH 隧道：
  - Grafana：`http://127.0.0.1:13000`（用户 `admin`，密码取 `.env` 的 `GRAFANA_ADMIN_PASSWORD`）
  - Prometheus：`http://127.0.0.1:19090`
  - Alertmanager：`http://127.0.0.1:19093`
- 新增服务使用独立命名卷 `equipops-prometheus-data`、`equipops-alertmanager-data`、`equipops-grafana-data`，并配置健康检查与内存限制。
- 不修改 Nginx 对 `/actuator/` 的 404 兜底；不修改 backend 不发布宿主端口的约定。

## 7. 验证与回归

- 后端：单测覆盖 `HttpPythonAgentClient` 的 `X-Trace-Id` 透传与 AI 客户端指标记录；使用 `PrometheusMeterRegistry` 抓取文本断言指标名、outcome 标签与异常消息不进入标签；全量 `mvnw test` 保持通过。
- Agent：单测覆盖 trace 解析/响应头、`/metrics` 暴露、`ObservedModelClient` 调用/token/错误指标、`record_advice_result` 阶段与裁判指标、结构化日志包含 `trace_id` 且不含敏感字段；`unittest discover -s tests -q` 通过。
- 基础设施：`docker compose config` 校验；VM 上以 `promtool check config` / `check rules` 校验 Prometheus；启动后检查 `/api/v1/targets` 三个目标（`equipops-backend`/`equipops-agent`/`prometheus`）均为 `UP`，Grafana provisioned dashboards 可读，Alertmanager 能显示规则触发记录。
- 可观测性 UI：`frontend/e2e/observability.spec.ts` 用 Playwright 登录 Grafana，校验两个看板 13/11 面板完整渲染、关键标题、比例卡片口径、无面板错误/控制台错误/失败请求；在 `frontend/` 下配置 `GRAFANA_E2E_URL`、`GRAFANA_ADMIN_PASSWORD`（取 VM `.env`）运行 `npx playwright test e2e/observability.spec.ts`，未配置时自动跳过。
- 文档：改动后依次运行 `node tooling/docs/build-index.mjs`、`node tooling/docs/check-links.mjs`、`node tooling/context-check/check.mjs` 与 `node tooling/contract-check/check.mjs`。
- 真实链路：VM 上触发一次真实 `/advise` 或健康请求，验证 Java/Python 日志出现同一 `X-Trace-Id`，Prometheus 查询 `equipops_agent_*` 与 `equipops_backend_*` 有样本，Alertmanager UI 可查看告警状态。
- 实测结果与日期证据统一记录在 [status.md](status.md) §2；逐条历史验收记录见 [observability-acceptance-2026-12-25.md](archive/reports/observability-acceptance-2026-12-25.md)。监控代码、指标名、规则与看板口径自 v10 重构验收以来未改动。

## 8. 边界与后续

- 当前不提供自动 Span 调用树、集中日志检索、跨主机高可用和外部通知；这些不阻塞当前 Prometheus/Grafana 演示与故障定位。
- 后续若岗位明确要求 OpenTelemetry/Loki：沿用本文件的低基数标签、trace 协议和独立适配层，新增 Collector/Tempo/Loki 与导出配置；禁止在业务代码里另写一套临时埋点。
- 模型质量与语义正确性仍由离线评测、人工语义对齐与 `agent_run` 审计负责（基线见 [status.md](status.md) 与 [ai-evaluation.md](ai-evaluation.md)），可观测性指标不能替代这些评测。

## 9. 不可违反的观测规范（强约束）

> 从根 `AGENTS.md` 迁入（2026-12-27 文档重构）；修改指标、埋点、告警、看板或部署配置前必须逐条遵守。

1. 所有指标、抓取配置、告警规则、Grafana 数据源/看板必须落在 `observability/` 或独立可观测模块中，配置即代码；禁止只改 Grafana/Prometheus 页面后不回写仓库。
2. 埋点只允许放在横切适配层或明确边界（`HttpPythonAgentClient`、`ObservedModelClient`、Agent middleware），禁止在业务 Service/Controller 中散落 Timer/Counter、临时 `/metrics` 或临时日志字段。
3. 指标标签只能使用受控低基数枚举；禁止写入 `work_order_id`、`agent_run_id`、用户名、IP、Prompt、用户问题、维修单原文、模型原始输出、密钥或 Token；请求细节留在日志和 `agent_run` 审计。
4. Java 调用 Python Agent 必须透传 `X-Trace-Id`；Python 结构化日志带同一 `trace_id`，只记录受控摘要，不记录请求体、Prompt、引用原文或密钥。
5. 新增/修改指标必须同步 `docs/observability.md`、测试和看板/告警；规则改完跑 `promtool check config`、`promtool check rules`，代码改完跑后端/Agent 测试与文档校验、契约检查。
6. 当前告警为 record-only（Alertmanager/Grafana 页面可见，不发外部通知）；接入通知渠道只改 `observability/alertmanager/alertmanager.yml`，不在应用代码里发告警。
7. OTel/Jaeger/Loki 属于后续独立阶段；启用时复用低基数标签、trace 协议和独立适配层，禁止补丁式埋点。
