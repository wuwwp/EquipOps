# EquipOps 测试策略与验收基线（现行）

<!-- doc-meta
summary: 测试分层、Playwright 干净库 E2E 矩阵、本地/VM 命令、测试数据隔离与提交质量门。
tags: testing, e2e, playwright, mysql, quality-gate
-->

> 全局测试/契约计数、最近一次通过结果与提交证据统一见 [status.md](status.md) §2；本文只维护测试分层、E2E 矩阵、命令与质量门，不重复记录日期日志。
> 配套：[系统架构](architecture.md)、[API 契约](api.md)、[AI 评测](ai-evaluation.md)、[部署手册](deployment.md)、[可观测性](observability.md)。v14 历史细则已归档：[archive/design/testing-design-v14-and-acceptance-2026-12-25.md](archive/design/testing-design-v14-and-acceptance-2026-12-25.md)。

## 1. 测试分层与当前基线

| 层 | 位置 | 说明 |
|---|---|---|
| 后端单元/HTTP 集成 | `backend/src/test/java` | JUnit 4 + Spring MVC 测试；内存替身与 HTTP 集成覆盖业务/权限/会话/幂等/契约；测试数量与最近结果见 [status.md](status.md) §2 |
| 后端真实 MySQL 集成 | `backend/src/test/java` 中的 `*MySqlIntegrationTest`、`CoreDatabaseIntegrationTest`、`PauseBaselineMigrationUpgradeTest` | Testcontainers MySQL 8.4 验证排序规则、行锁、生成列、迁移幂等与真实事务；本机 Windows 无 Docker 时跳过，必须在 `user-center-vm` 执行 |
| Python Agent | `agent/tests` | unittest；检索/建库/裁判/生成/结构校验/可观测性/评测计分；不调用真实模型 |
| 前端单元/组件 | `frontend/tests` | Vitest + Vue Test Utils；会话生命周期/CSRF/Actor/HTTP 错误/WebSocket、分析页北京时间输入转换等；路由守卫由 Playwright `auth-and-navigation.spec.ts` 覆盖 |
| 前端构建与类型 | `frontend/` | `npm run build`（`vue-tsc --noEmit` + `vite build`）；生产构建由 Nginx 容器承载 |
| Playwright E2E | `frontend/e2e` | 干净库基准全项目 E2E，矩阵见 §2；最近一次完整实测结果与未复跑说明见 [status.md](status.md) §2 |
| 契约/文档校验 | `tooling/context-check`、`tooling/contract-check`、`tooling/docs`、`scripts/check-openapi` | 文档元数据/索引/锚点/Playbook 预算、链接与文档工具测试；OpenAPI 路由/写操作/幂等/错误码/角色投影；权限码与角色映射由 `PermissionRegistryContractTest` 与 `contract-check` 覆盖，数值见 [status.md](status.md) §2 |

## 2. Playwright 全项目 E2E（干净库基准）

- 基准数据：种子库 12 设备、2 备件、0 工单。每次全量前在 VM 执行 `docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d` 重建干净卷并等 9 个常驻服务 healthy/running、`seed`/`rag-index` 退出码 0、Flyway 到最新版本。
- 运行配置：`frontend/playwright.config.ts`（`testDir=./e2e`、90s timeout、12s expect、workers=1、headless、1440×900）；全量由**本地 Windows** 的 Playwright/Chrome 执行（`E2E_BROWSER_CHANNEL=chrome`），经 SSH 隧道访问 VM 回环端口：`E2E_BASE_URL=http://127.0.0.1:18080`、`PROMETHEUS_E2E_URL=http://127.0.0.1:19090`、`ALERTMANAGER_E2E_URL=http://127.0.0.1:19093`、`GRAFANA_E2E_URL=http://127.0.0.1:13000`（隧道参数见 [deployment.md](deployment.md) §10）；VM `.env` 的 `WS_ALLOWED_ORIGINS` 需包含 `http://127.0.0.1:18080` 与 `http://localhost:18080`（`HTTP_PORT=18080` 时）。也支持 `E2E_BASE_URL=http://192.168.216.128:18080` 直连。
- 必需环境变量：`E2E_DEMO_PASSWORD`、`E2E_SCAN_TOKEN`（设备 1 active token）、`E2E_SCAN_TOKEN_OPEN`（设备 4 active token）、`PROMETHEUS_E2E_URL`、`ALERTMANAGER_E2E_URL`、`GRAFANA_E2E_URL`、`GRAFANA_ADMIN_PASSWORD`。演示密码与 Grafana 密码从 VM `.env` 读取，扫码 token 在干净 reseed 后从 MySQL `qr_token` 查询 active 记录，均不写入仓库；未配置监控 URL 时对应 4 条自动跳过，AI 诊断用例需要真实 Agent 服务与模型密钥。
- 实测结果记录：最新一次完整通过结果、提交号、是否在后续修复后重跑 E2E，全部记录在 [status.md](status.md) §2；复跑后只更新那里，不在本文追加历史日志。
- 覆盖矩阵：

| Spec | 用例 | 覆盖 |
|---|---:|---|
| `auth-and-navigation.spec.ts` | 4 | 登录表单校验/演示账号填充/错误凭证/未登录重定向与回跳/退出；四角色首页与导航；403 越权；404 未登录与已登录 |
| `core-flow.spec.ts` | 3 | 核心工单闭环（报修→派单→接单→安全确认/审批→开工→预占/发料→维修记录→验收→关单）；备件补货/流水/审计分析/大屏；暂停缺料→部分发料→继续提示→取消不退库→待退库与退库 |
| `desktop-operations.spec.ts` | 6 | 主管工单筛选/新建校验/复核队列操作区；备件员只读投影；备件低库存/补货校验/流水/主管只读；运维分析与审计（含 SLA 响应/首次提交验收超时率卡与待接入项）；维修中详情与维修工真实 AI 诊断；主管/备件员大屏与源事件 |
| `mobile-pages.spec.ts` | 3 | 操作工首页/扫码弹窗/工单列表/手工报修（本车间设备范围、逐级校验、提交）；`/m/acceptance/:id` 与 `/m/repair` 重定向；维修工退回返工流程；移动只读区块 |
| `monitoring-ui.spec.ts` | 3 | Prometheus Graph 查询与 targets/rules/alerts/status/tsdb/flags/config；Alertmanager alerts/silences/status/settings/new silence；Grafana 首页/看板/Explore/Alerting/Connections 数据源/Administration/Profile |
| `observability.spec.ts` | 1 | Grafana EquipOps Overview（13 面板）与 AI Diagnostics（11 面板）完整渲染、无错误 |
| `scan-and-equipment.spec.ts` | 5 | 设备台账/筛选/扫码弹窗与无效 token；有效 token 扫码页；主管模拟告警建单与内容冲突裁决；扫码页操作工报修预填/维修工处理未关闭工单；备件员设备详情投影 |
| **合计** | **25** | 7 spec |

- 稳定性与认证约定：后端登录限流为同一 username+IP 每 60s 最多 10 次；`helpers.ts` 的 `apiLogin` 为每个角色创建独立 `APIRequestContext`（独立 Cookie 罐）并按用户名缓存。登录前先 `GET /api/auth/me` 获取 CSRF Cookie，再用 `X-XSRF-TOKEN` Header 调登录；所有非 GET 请求自动带 CSRF Header，业务写额外带 `X-EquipOps-Actor-Id`；不保存/发送 `Authorization`。页面健康监听忽略 favicon、Prometheus/Alertmanager 上游内置库 `console.error` 与 Grafana 探测未启用 OnCall 插件 404；API 前置按当前工单状态幂等推进，并带 UUID 幂等键。
- 已修复的 E2E 口径：扫码接口按当前用户可见范围过滤开放工单（共享策略 `WorkOrderAccessPolicy`）；操作工手工报修仅展示本车间设备（与 `IntakeService.requireEquipmentScope` 同口径）；分析页 SLA 两张超时率卡与 4 项待接入断言随页面更新；继续维修确认弹窗交互已纳入核心闭环用例。

## 3. 本地与 VM 运行命令

```powershell
# 以下命令均在仓库根目录开始；每段用 Push-Location/Pop-Location 隔离工作目录
Push-Location backend
# 后端（Windows 无 Docker 时 MySQL 集成用例会 skip）
.\mvnw.cmd -q test
.\mvnw.cmd -q -Dtest=CatalogHttpIntegrationTest test
Pop-Location

Push-Location agent
# Python Agent
.\.venv\Scripts\python.exe -m unittest discover -s tests
Pop-Location

Push-Location frontend
# 前端单测与构建（契约变更后先 npm run gen:api）
npm run test
npm run build
Pop-Location

# 文档与契约（顺序：重建索引 → 链接 → 文档工具回归 → Context Pack → 契约）
node tooling/docs/build-index.mjs
node tooling/docs/check-links.mjs
node --test tooling/docs/tools.test.mjs
node tooling/context-check/check.mjs
node tooling/contract-check/check.mjs
```

- VM 全量后端测试（复制当前改动到临时目录后）：`cd /tmp/equipops-wp/backend && JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn test`；VM 完整工具链与目录见 [deployment.md](deployment.md) §10。
- 本机 Windows 运行全量 E2E 时先建立 18080/13000/19090/19093 SSH 隧道（命令见 deployment.md §10），确认 VM `.env` 的 `WS_ALLOWED_ORIGINS` 包含 `http://127.0.0.1:18080,http://localhost:18080`，并从 VM `.env` 与 MySQL 读取密码和扫码 token，按 §2 设置 `E2E_BASE_URL` 等环境变量后运行：

```powershell
Push-Location frontend
$env:E2E_BASE_URL = 'http://127.0.0.1:18080'
npx playwright test --reporter=list
npx playwright test e2e/monitoring-ui.spec.ts --reporter=list
Pop-Location
```

## 4. 测试数据与隔离原则

- 后端测试默认用内存替身与 HTTP 集成测试；MySQL 语义（排序规则、行锁、生成列、迁移幂等、真实事务）由 Testcontainers MySQL 8.4 集成测试类在带 Docker 的 Linux VM 全量执行；WP1 的 MyBatis 兼容探针另用外部临时 MySQL 8.4 容器单独跑并通过。
- 每次 Playwright 全量运行前执行 `docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d` 重建干净卷数据库（种子库 12 设备/2 备件/0 工单）；测试后数据库包含测试写入数据，演示前可再次重建，或恢复备份。
- 资金/库存/工时使用十进制字符串与 `DECIMAL`，测试中禁止浮点近似断言。
- 外部模型调用不进入单测；真实模型行为仅由离线评测脚本与 VM 手工/受控验收验证，记录日期、模型与配置。

## 5. 质量门与边界

- 合并前必须通过：后端单元/HTTP 测试（涉及 MySQL 的改动加 VM 真实 MySQL 全量）、Python 单测、前端单测 + `npm run build`、Playwright 受改动影响的 spec（全项目页面变更按 §2 跑全量并如实记录 skip/未执行项）、`contract-check`、以及文档 `build-index` → `check-links` → `context-check` → `tools.test.mjs` 顺序检查。
- 当前最近一次执行基线、E2E 实测结果与证据缺口统一记录在 [status.md](status.md) §2；不要在本文复制数字或声称未重跑的验证已经通过。
- 当前 Playwright 覆盖所有用户可访问 UI 入口（桌面、移动、登录/403/404/扫码、Prometheus/Alertmanager/Grafana 与真实 AI 诊断）；后续复跑监控 UI 与 AI 诊断用例时需保持监控栈与 LLM 密钥已配置。
- 未覆盖/后续：真实 HTTPS/WSS 与公网入口、真实 MQTT 认证/TLS、多实例 WebSocket、后续阶段的附件/转单/更正/通知中心/MTTR 等其他报表/复核队列接口（这些功能本身尚未实现）。

> v14 历史测试口径已归档到 [archive/design/testing-design-v14-and-acceptance-2026-12-25.md](archive/design/testing-design-v14-and-acceptance-2026-12-25.md)；现行测试入口为本文 §1–§5。