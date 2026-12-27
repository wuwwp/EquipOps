# EquipOps 测试策略与验收基线（现行）

> 状态：2026-12-27 核对代码与最近一次本机/VM 验收（含 v10 精简重构 WP1–WP5）。测试设计、命令与基线以本文为准；逐次历史验收日志与 v14 细则已归档：[archive/design/testing-design-v14-and-acceptance-2026-12-25.md](archive/design/testing-design-v14-and-acceptance-2026-12-25.md)。
> 配套：[系统架构](architecture.md)、[API 契约](api.md)、[AI 评测](ai-evaluation.md)、[部署手册](deployment.md)、[可观测性](observability.md)。

## 1. 测试分层与当前基线

| 层 | 位置 | 当前规模/结果（2026-12-27） | 说明 |
|---|---|---|---|
| 后端单元/HTTP 集成 | `backend/src/test/java` | **91 个测试类、801 个用例**；本机 697 executed / 104 skipped / 0 failure / 0 error；Linux VM 真实 MySQL 8.4 全量 **801 tests / 0 failures / 0 errors / 3 skipped**（3 skipped 为需外部探针容器的 WP1 兼容测试，已单独 3/3 通过） | 104 个本机跳过 = 20 个 MySQL 集成测试类（18 个 `*MySqlIntegrationTest` + `CoreDatabaseIntegrationTest` + `PauseBaselineMigrationUpgradeTest`，共 101 个用例）+ `Wp1MyBatisCompatibilityTest` 3 个探针；v10 新增 `SafetyShiftPropertiesTest`、`SafetyPermitGateTest`、`SlaServiceTest`（扫描逐单异常隔离）、`SlaMySqlIntegrationTest`，并扩展许可有效期/跨班重提、暂停 `pause_id` 防误恢复、SLA 建单/接单/首次提交/扫描/报表真实 MySQL 用例；既有权限、会话、AI 用例保留 |
| Python Agent | `agent/tests` | **61 tests OK**（6.28s，2026-12-27 复跑） | 检索/建库/裁判/生成/结构校验/可观测性/评测计分；不调用真实模型 |
| 前端单元/组件 | `frontend/tests` | **45 tests**（6 个文件，2026-12-27 复跑通过） | Vitest + Vue Test Utils；含会话生命周期/CSRF/Actor/HTTP 错误/WebSocket 等认证改造用例、分析页北京时间输入值转换用例；路由守卫由 Playwright `auth-and-navigation.spec.ts` 覆盖 |
| 前端构建与类型 | `frontend/` | `npm run build`（`vue-tsc --noEmit` + `vite build`）通过（2026-12-27，16.90s） | 生产构建由 Nginx 容器承载 |
| Playwright E2E | `frontend/e2e` | **7 spec / 25 tests**；2026-12-27 v10 重构验收提交 `a97664e`（V13）重建 VM Compose 干净栈后全量 **25 passed (2.7m)**，0 skipped、0 未执行；复审修复 `e2be47f` 未重跑 E2E（见 §2 说明） | 覆盖登录/退出/路由守卫/核心闭环/桌面端/移动端/扫码/WebSocket 大屏、监控三件套 UI 与真实 AI 诊断；已同步分析页 SLA 两张超时率卡、待接入 4 项与继续维修确认弹窗交互，详见 §2 |
| 契约/文档校验 | `tooling/context-check`、`tooling/contract-check`、`tooling/docs`、`scripts/check-openapi` | 通过（文档索引重建后复跑） | 文档锚点/INDEX（`build-index.mjs` / `check-links.mjs`）、OpenAPI 路由、45 operations / 23 个 Cookie 写操作 / 21 个幂等写操作 / 27 错误码 / 4 角色投影检查；38 个权限码与 4 角色映射另由后端 `PermissionRegistryContractTest` 校验（不在 `scripts/check-openapi` 中执行） |

说明：2026-12-27 复审修复后后端总数为 801（91 个测试类；本机 697 executed + 104 skipped；VM 801 tests、0 fail/error、3 skipped 为外部探针 WP1，已另跑 3/3；总计 798 个业务/集成用例在 VM 通过）。真实 MySQL 语义由 Testcontainers `mysql:8.4` 在 VM 上全量执行；WP1 三组 MyBatis 兼容探针在同 VM 临时 MySQL 8.4 容器上 3/3 通过并已清理容器。

## 2. Playwright 全项目 E2E（干净库基准）

- 基准数据：种子库 12 设备、2 备件、0 工单。2026-12-27 v10 重构验收（提交 `a97664e`）使用 VM Docker Compose 干净栈：同步代码到 `/home/wwp/equipops-ai` 并重建镜像后执行 `docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d`；9 个常驻服务 healthy/running，`seed`、`rag-index` 退出码 0，Flyway 到 V13。
- 运行配置：`frontend/playwright.config.ts`（`testDir=./e2e`、90s timeout、12s expect、workers=1、headless、1440×900）；全量由**本地 Windows** 的 Playwright/Chrome 执行（`E2E_BROWSER_CHANNEL=chrome`），经 SSH 隧道访问 VM 回环端口：`E2E_BASE_URL=http://127.0.0.1:18080`、`PROMETHEUS_E2E_URL=http://127.0.0.1:19090`、`ALERTMANAGER_E2E_URL=http://127.0.0.1:19093`、`GRAFANA_E2E_URL=http://127.0.0.1:13000`（隧道参数见 [deployment.md](deployment.md) §6）；VM `.env` 的 `WS_ALLOWED_ORIGINS` 需包含 `http://127.0.0.1:18080` 与 `http://localhost:18080`（`HTTP_PORT=18080` 时）。历史验收也支持 `E2E_BASE_URL=http://192.168.216.128:18080` 直连。
- 必需环境变量：`E2E_DEMO_PASSWORD`、`E2E_SCAN_TOKEN`（设备 1 active token）、`E2E_SCAN_TOKEN_OPEN`（设备 4 active token）、`PROMETHEUS_E2E_URL`、`ALERTMANAGER_E2E_URL`、`GRAFANA_E2E_URL`、`GRAFANA_ADMIN_PASSWORD`。演示密码与 Grafana 密码从 VM `.env` 读取，扫码 token 在干净 reseed 后从 MySQL `qr_token` 查询 active 记录，均不写入仓库；未配置监控 URL 时对应 4 条自动跳过，AI 诊断用例需要真实 Agent 服务与模型密钥。
- **2026-12-27 v10 重构验收结果（提交 `a97664e`；VM Docker Compose 干净栈，本地 Playwright 执行）**：
  - 重建干净库后全量命令 `npx playwright test --reporter=list`：**25 passed (2.7m)**，覆盖全部 7 个 spec / 25 用例，无 skipped、无未执行：认证导航 4/4、核心闭环 3/3（含继续维修确认弹窗交互）、桌面操作 6/6（含分析页 SLA 响应/首次提交验收超时率卡与待接入 4 项、维修工 AI 诊断卡真实调用）、移动端 3/3、监控三件套 UI 3/3、Grafana 看板可观测性 1/1、扫码与设备 5/5。
  - 首跑 24 passed / 1 failed 暴露分析页 E2E 仍按旧版断言（4 张汇总卡/5 项待接入）；已更新为 6 张汇总卡（含 SLA 两张）、4 项待接入并在干净栈重跑全量 25/25。
  - 复审修复提交 `e2be47f` 只改后端 SLA 扫描异常隔离与分析页北京时间输入值换算（`frontend/src/utils/format.ts` / `AnalyticsPage.vue`），未重跑 E2E；该提交已通过后端全量 801、前端 45 单测与 `npm run build`。
  - 历史会话认证改造基线为 **25 passed (3.3m)**。
- 覆盖矩阵：

| Spec | 用例 | 覆盖 |
|---|---:|---|
| `auth-and-navigation.spec.ts` | 4 | 登录表单校验/演示账号填充/错误凭证/未登录重定向与回跳/退出；四角色首页与导航；403 越权；404 未登录与已登录 |
| `core-flow.spec.ts` | 3 | 核心工单闭环（报修→派单→接单→安全确认/审批→开工→预占/发料→维修记录→验收→关单）；备件补货/流水/审计分析/大屏；暂停缺料→部分发料→继续提示→取消不退库→待退库与退库 |
| `desktop-operations.spec.ts` | 6 | 主管工单筛选/新建校验/复核队列操作区；备件员只读投影；备件低库存/补货校验/流水/主管只读；运维分析与审计；维修中详情与维修工真实 AI 诊断；主管/备件员大屏与源事件 |
| `mobile-pages.spec.ts` | 3 | 操作工首页/扫码弹窗/工单列表/手工报修（本车间设备范围、逐级校验、提交）；`/m/acceptance/:id` 与 `/m/repair` 重定向；维修工退回返工流程；移动只读区块 |
| `monitoring-ui.spec.ts` | 3 | Prometheus Graph 查询与 targets/rules/alerts/status/tsdb/flags/config；Alertmanager alerts/silences/status/settings/new silence；Grafana 首页/看板/Explore/Alerting/Connections 数据源/Administration/Profile |
| `observability.spec.ts` | 1 | Grafana EquipOps Overview（13 面板）与 AI Diagnostics（11 面板）完整渲染、无错误 |
| `scan-and-equipment.spec.ts` | 5 | 设备台账/筛选/扫码弹窗与无效 token；有效 token 扫码页；主管模拟告警建单与内容冲突裁决；扫码页操作工报修预填/维修工处理未关闭工单；备件员设备详情投影 |
| **合计** | **25** | 7 spec |

- 稳定性与认证改造约定：后端登录限流为同一 username+IP 每 60s 最多 10 次；`helpers.ts` 的 `apiLogin` 为每个角色创建独立 `APIRequestContext`（独立 Cookie 罐）并按用户名缓存。登录前先 `GET /api/auth/me` 获取 CSRF Cookie，再用 `X-XSRF-TOKEN` Header 调登录；所有非 GET 请求自动带 CSRF Header，业务写额外带 `X-EquipOps-Actor-Id`；不保存/发送 `Authorization`。页面健康监听忽略 favicon、Prometheus/Alertmanager 上游内置库 `console.error` 与 Grafana 探测未启用 OnCall 插件 404；API 前置按当前工单状态幂等推进，并带 UUID 幂等键。
- 本轮/历史 E2E 发现并修复：扫码接口按当前用户可见范围过滤开放工单（共享策略 `WorkOrderAccessPolicy`）；操作工手工报修仅展示本车间设备（与 `IntakeService.requireEquipmentScope` 同口径）；会话改造后 E2E helper 改为逐角色 Cookie 罐 + CSRF/Actor 流程。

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
# 前端单测与构建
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

VM 上的 Compose 部署、监控隧道与环境变量见 [deployment.md](deployment.md) §6；本机 Windows 运行全量 E2E 时先建立 18080/13000/19090/19093 SSH 隧道（命令见 deployment.md §6），确认 VM `.env` 的 `WS_ALLOWED_ORIGINS` 包含 `http://127.0.0.1:18080,http://localhost:18080`，并从 VM `.env` 与 MySQL 读取密码和扫码 token，按 §2 设置 `E2E_BASE_URL` 等环境变量后运行：

```powershell
Push-Location frontend
$env:E2E_BASE_URL = 'http://127.0.0.1:18080'
npx playwright test --reporter=list
npx playwright test e2e/monitoring-ui.spec.ts --reporter=list
Pop-Location
```

## 4. 测试数据与隔离原则

- 后端测试默认用内存替身与 HTTP 集成测试；MySQL 语义（排序规则、行锁、生成列、迁移幂等、真实事务）由 20 个 MySQL 集成测试类（18 个 `*MySqlIntegrationTest` + `CoreDatabaseIntegrationTest` + `PauseBaselineMigrationUpgradeTest`，共 101 个用例）使用 Testcontainers MySQL 8.4 验证，在带 Docker 的 Linux VM 全量执行；WP1 的 3 组 MyBatis 兼容探针另用外部临时 MySQL 8.4 容器单独跑并通过。
- 每次 Playwright 全量运行前执行 `docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d` 重建干净卷数据库（种子库 12 设备/2 备件/0 工单）；测试后数据库包含测试写入数据，演示前可再次重建，或恢复备份。
- 资金/库存/工时使用十进制字符串与 `DECIMAL`，测试中禁止浮点近似断言。
- 外部模型调用不进入单测；真实模型行为仅由离线评测脚本与 VM 手工/受控验收验证，记录日期、模型与配置。

## 5. 质量门与边界

- 合并前必须通过：后端单元/HTTP 测试（涉及 MySQL 的改动加 VM 真实 MySQL 全量）、Python 61 单测、前端 45 单测 + `npm run build`、Playwright 受改动影响的 spec（全项目页面变更按 §2 跑全量并如实记录 skip/未执行项）、`context-check`、`contract-check`、`tooling/docs/check-links.mjs`、`tooling/docs/tools.test.mjs`（修改标题或文件后先运行 `build-index.mjs` 再跑 `context-check`）。
- 2026-12-27 复审修复后已执行：VM 真实 MySQL 8.4 后端全量 **801 tests / 0 failures / 0 errors / 3 skipped**（3 skipped 为需外部探针容器的 WP1 兼容测试，已单独 3/3 通过）；Windows 本机 **697 executed / 104 skipped / 0 failure / 0 error**；WP2 旧 JDBC 与 MyBatis 固定夹具对比 40/40 通过（见 `.scratch/equipops-full-refactor/wp2-comparison-report.md`，不提交）；Python **61 OK**；前端 **45 passed** + build 通过；`contract-check` 通过（45 operations、23 个 Cookie 写操作、21 个幂等写操作、4 角色投影、27 错误码），文档索引/链接/context-check 复跑通过；Playwright 为 v10 重构验收提交 `a97664e` 的 VM Compose 干净栈结果 **25 passed (2.7m)**（复审修复 `e2be47f` 未重跑 E2E）；真实 MySQL 升级→回滚→再升级演练历史结果见 [会话认证设计](session-auth-design.md) §10.2。
- 当前 Playwright 覆盖所有用户可访问 UI 入口（桌面、移动、登录/403/404/扫码、Prometheus/Alertmanager/Grafana 与真实 AI 诊断）；后续复跑监控 UI 与 AI 诊断用例时需保持监控栈与 LLM 密钥已配置。
- 未覆盖/后续：真实 HTTPS/WSS 与公网入口、真实 MQTT 认证/TLS、多实例 WebSocket、后续阶段的附件/转单/更正/通知中心/MTTR 等其他报表/复核队列接口（这些功能本身尚未实现）。

## 6. 历史测试口径索引（v14 归档引用保留）

> 以下标题仅保留给既有 Context Pack 的锚点引用；v14 详细用例表与 2026-12-20~25 历次验收日志已归档至 [archive/design/testing-design-v14-and-acceptance-2026-12-25.md](archive/design/testing-design-v14-and-acceptance-2026-12-25.md)。当前实现以 §1–§5、[api.md](api.md) 与 OpenAPI 为准。

<!-- index:skip -->
### 3. 时钟注入

历史 v14 时钟注入说明见归档文档对应章节；当前实现通过 `Clock` 注入与 HTTP 测试中的显式时间控制验证时间窗、登录锁定与幂等租约。

<!-- index:skip -->
### 4. 并发测试（唯一预期）

历史唯一预期并发口径见归档文档；当前并发/锁语义由 `IdempotencyMySqlIntegrationTest`、库存/工单 MySQL 集成测试与 `TransactionLockRetry` 相关测试覆盖。

<!-- index:skip -->
### 5. 端到端场景（固定数据）

历史 v14 固定数据场景见归档文档；当前用户可访问场景由 §2 的 7 个 Playwright spec / 25 用例覆盖。

<!-- index:skip -->
### 6.1 状态机、维修周期与返工

历史 v14 状态机测试表见归档文档；当前状态机实现见 [domain-model.md](domain-model.md) 与 `WorkOrder*` 测试。

<!-- index:skip -->
### 6.11 人工报修事件与取消闭环

历史人工报修/取消细则见归档文档；当前取消不退库、待退库与缺料暂停由 core-flow 与后端测试覆盖。

<!-- index:skip -->
### 6.4 备件、库存不变量与并发

历史库存不变量测试见归档文档；当前实现与测试见 [domain-model.md](domain-model.md) §2.4 与 `inventory` 测试。

<!-- index:skip -->
### 6.5 维修记录、验收、附件、更正

注意：附件与已完成更正属于后续阶段，当前未实现；维修记录与验收由当前状态机测试覆盖，历史 v14 附件/更正设计仅作归档参考。

<!-- index:skip -->
### 6.8 幂等（全写操作，租约 + fencing）

历史幂等测试矩阵见归档文档；当前规则见 [api.md](api.md) §3，测试见 `Idempotency*`。

<!-- index:skip -->
### 6.9 登录、JWT 与权限

历史标题保留用于既有 Context Pack 锚点；该标题下的旧 JWT 测试矩阵已归档，当前认证规则为 MySQL 服务端会话 Cookie + Header-only CSRF + Actor 一致性，见 [api.md](api.md) §2、[permissions.md](permissions.md) §3 与 [session-auth-design.md](session-auth-design.md)。当前会话/权限测试覆盖见 §1 与 `Session*`、`Auth*`、`Permission*`、`Telemetry*` 测试类。

<!-- index:skip -->
### 7. 故障注入（Agent/工具）与状态唯一断言

历史 v14 Agent 故障注入方案见归档文档；当前 AI 失败/降级/`JUDGE_INVALID` 语义见 [ai-assistant.md](ai-assistant.md) 与 [ai-sufficiency-judge.md](ai-sufficiency-judge.md)，模型失败与降级单测位于 `agent/tests` 与后端 `Agent*` 测试。

<!-- index:skip -->
### 9. 总体通过标准（验收门槛，待执行）

历史 v14 放行门槛见归档文档；当前已执行并通过的门槛见 §1、§2 与 [deployment.md](deployment.md)。