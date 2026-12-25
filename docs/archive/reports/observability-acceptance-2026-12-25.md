# 可观测性验收记录（归档快照，2026-12-25）

> **归档快照**：原 `docs/observability.md` §7 的 2026-12-25 逐次验收日志，保留当时 VM、Playwright 与监控三件套实测细节；当前规范与回归清单见 [docs/observability.md](../../observability.md)，全项目 E2E 基线见 [docs/testing.md](../../testing.md)。

- 2026-12-25 VM 实测：`equipops-backend`/`equipops-agent`/`prometheus` 三 target UP；Grafana 自动加载 Overview 13 面板与 AI Diagnostics 11 面板；Prometheus→Alertmanager record-only 自测告警可见且验证后清理；真实 `/advice` 同一 `X-Trace-Id` 贯穿 Java 响应头、Agent JSON 日志与 `audit_log.trace_id`，AI 调用/阶段/token/裁判指标均有样本；监控三件套运行态内存约 305 MiB。
- 2026-12-25 Playwright 实测：`observability.spec.ts` 通过（1 passed，8.0s），两个看板 13/11 面板完整渲染、无控制台/页面/请求错误；首次运行发现并修正了 AI 看板“诊断成功比例”空窗误显示红色 0% 的比率口径问题。
- 2026-12-25 监控三件套页面覆盖：新增 `frontend/e2e/monitoring-ui.spec.ts`，配置 `PROMETHEUS_E2E_URL`、`ALERTMANAGER_E2E_URL`（本机 SSH 隧道转发）与 Grafana 环境变量后，覆盖 Prometheus Graph 查询执行及 targets/rules/alerts/status/tsdb/flags/config 页面、Alertmanager alerts/silences/status/settings/new silence 并校验 `record-only`、Grafana 首页/看板目录/Explore/Alerting/Connections 数据源/Administration/Profile；连同业务页面共 7 spec / 25 用例在 VM 干净库全量 25/25 通过（2.7m）。
