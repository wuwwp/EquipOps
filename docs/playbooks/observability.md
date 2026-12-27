# Playbook：可观测性

<!-- doc-meta
summary: 修改指标、埋点、日志/trace 关联、Prometheus 规则、Alertmanager 或 Grafana 看板前的最小上下文与强约束。
tags: playbook, observability, prometheus, grafana, metrics, tracing
-->

## 适用任务

新增/修改 Micrometer/Agent 指标、埋点位置、结构化日志与 trace、Prometheus 抓取/规则、Alertmanager 路由、Grafana provisioning 看板。

## Context Pack

### 必读

- `docs/observability.md#9. 不可违反的观测规范（强约束）`
- `docs/observability.md#3.1 通用约束`
- `docs/observability.md#4. 日志与 trace 关联`
- `docs/observability.md#5. 告警与看板`
- `docs/architecture.md#3.4 可观测性`

### 按需

- `docs/observability.md#7. 验证与回归`
- `docs/observability.md#2. 架构与目录`
- `docs/deployment.md#6. 监控三件套访问`
- `docs/design.md#10. 非功能需求与约束（一期，第十轮补充）`

### 明确不读

- `docs/archive/` 历史可观测性报告。
- 业务领域全表、AI 评测与许可文档（除非指标涉及对应字段）。
- `.scratch/` 历史报告。

## 执行要点

- 配置即代码：只改 `observability/`（或独立可观测模块）并回写仓库；禁止只改运行中的 Grafana/Prometheus 页面。
- 埋点只在横切适配层（`HttpPythonAgentClient`、`ObservedModelClient`、Agent middleware）或明确边界；低基数受控标签，严禁用户/工单/Prompt/密钥/高基数 ID。
- Java → Python 必须透传 `X-Trace-Id`；日志只记录受控摘要，不记录请求体/Prompt/引用原文。
- 告警当前 `record-only`；接通知渠道只改 `observability/alertmanager/alertmanager.yml`。OTel/Jaeger/Loki 属后续独立阶段，不做补丁式埋点。
- 现状与验证结果写本地文档，测试/契约基线统一引用 [status.md](../status.md)。

## 验证

```powershell
# 规则与配置（路径以 observability/ 为准）
promtool check config observability/prometheus/prometheus.yml
promtool check rules observability/prometheus/rules/*.yml
# 代码测试
Push-Location backend
.\mvnw.cmd -q -Dtest=<可观测性/指标相关测试类> test
Pop-Location
Push-Location agent
.\.venv\Scripts\python.exe -m unittest discover -s tests
Pop-Location
node tooling/contract-check/check.mjs
```

- 在 VM 部署后用 `docs/observability.md#7. 验证与回归` 的 curl/Prometheus/Grafana 步骤复核；文档改动跑 [docs-governance.md](docs-governance.md) 的检查命令。