# EquipOps 测试策略与验收基线（现行）

> 状态：2026-12-26 核对代码与最近一次本机/VM 验收。测试设计、命令与基线以本文为准；逐次历史验收日志与 v14 细则已归档：[archive/design/testing-design-v14-and-acceptance-2026-12-25.md](archive/design/testing-design-v14-and-acceptance-2026-12-25.md)。
> 配套：[系统架构](architecture.md)、[API 契约](api.md)、[AI 评测](ai-evaluation.md)、[部署手册](deployment.md)、[可观测性](observability.md)。

## 1. 测试分层与当前基线

| 层 | 位置 | 当前规模/结果（2026-12-26） | 说明 |
|---|---|---|---|
| 后端单元/HTTP 集成 | `backend/src/test/java` | 77 个测试类、**716 个用例**；本机 626 executed / 90 skipped / 0 failure / 0 error；Linux VM 真实 MySQL 全量 **716 通过 / 0 skipped** | 90 个为本机无 Docker 跳过的 MySQL 8.4 Testcontainers 用例；P0 新增 `AgentAdviceServiceTest` 7 例、`AgentAdviceMySqlIntegrationTest` 3 例、并单十字段冻结测试 1 例；P1 新增 `PermissionRegistryContractTest` 4 例并更新 `JwtSecurityTest` 6 例；P2 将 Handler 契约升级为 5 例，新增 `PermissionGateMethodSecurityTest` 40 例、`PermissionGateHttpIntegrationTest` 200 例（40 匿名 + 160 角色矩阵）；P3 新增 `WorkOrderAccessPolicyTest` 4 例、`WorkOrderQueryMySqlIntegrationTest` 车间精确比较 1 例、`AgentAdviceMySqlIntegrationTest` 相似历史三层与预算裁剪 2 例并固定 `agent_run` 三视图字段白名单；P4 新增 5 个测试方法：共享谓词精确边界、接单/维修进度/提交验收/预占/AI 的报修人只读与跨用户写拒绝，并加强既有跨用户断言；**P5 新增 `AuthzDenialLoggerTest` 2 例、`AuthzDenialHttpIntegrationTest` 5 例、`AuthHttpIntegrationTest` 2 例（`currentUser` 与直接 JWT 两类入口生命周期），`TelemetryHttpIntegrationTest` 握手测试扩充过期 token 401** |
| Python Agent | `agent/tests` | **61 tests OK**（约 4.9s） | 检索/建库/裁判/生成/结构校验/可观测性/评测计分；不调用真实模型 |
| 前端单元/组件 | `frontend/tests` | **27 tests**（5 个文件） | Vitest + Vue Test Utils；数量/时间/幂等/错误归一化/状态映射/WebSocket |
| 前端构建与类型 | `frontend/` | `npm run build`（`vue-tsc --noEmit` + `vite build`）通过 | 生产构建由 Nginx 容器承载 |
| Playwright E2E | `frontend/e2e` | **7 spec / 25 tests**，VM 干净库全量 **25 passed (2.7m)** | 用户可访问页面全覆盖，见 §2；需真实 Compose 栈 |
| 契约/文档校验 | `tooling/context-check`、`tooling/contract-check`、`scripts/check-openapi` | 通过 | 文档锚点/INDEX 与 OpenAPI 路由检查 |

说明：P5 后后端总数为 716（本机 626 executed + 90 skipped；VM 全量 716 通过、0 skipped，77 个测试类）。P5 反向验收：把 `ApiException.outOfScope` 的内部 reason 改回 `null`，`AuthzDenialHttpIntegrationTest#outOfScopeUsesSame404EnvelopeAndLogsReasonWithoutRawResourceId` 因预期 1 条 `authz_denied` 实得 0 条失败；恢复后通过且本机/VM 源文件 SHA-256 一致（`c95224425b877aa240242be125d0d1475435cd1fd905cf147880220f612534b6`）。涉及 MySQL 语义的改动应在带 Docker 的 VM 上运行全量集成测试。

## 2. Playwright 全项目 E2E（干净库基准）

- 基准数据：`docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d` 后种子库 12 设备、2 备件、0 工单；9 个常驻容器 healthy、`seed`/`rag-index` 退出 0。
- 运行配置：`frontend/playwright.config.ts`（`testDir=./e2e`、90s timeout、12s expect、workers=1、headless Chrome 1440×900）；`E2E_BASE_URL` 默认 `http://127.0.0.1:5173`，VM 验收为 `http://192.168.216.128:18080`。
- 必需环境变量：`E2E_DEMO_PASSWORD`、`E2E_SCAN_TOKEN`（设备 1 active token）、`E2E_SCAN_TOKEN_OPEN`（设备 4 active token）、`PROMETHEUS_E2E_URL`、`ALERTMANAGER_E2E_URL`、`GRAFANA_E2E_URL`、`GRAFANA_ADMIN_PASSWORD`。演示密码与 Grafana 密码从 VM `.env` 读取，不写入仓库；重 seed 后需重新查询 `qr_token` 中 `status='active'` 的 token。未配置监控 URL 时对应用例自动跳过。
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

- 稳定性约定：后端登录限流为同一 username+IP 每 60s 最多 10 次，`helpers.ts` 的 `apiLogin` 在单 worker 进程内缓存会话；页面健康监听忽略 favicon、Prometheus/Alertmanager 上游内置 LRU 缓存 `console.error` 与 Grafana 探测未启用 OnCall 插件 404；API 前置按当前工单状态幂等推进（C 类仅 LOTO，A/B 类五项阻断+两项审批），并带 UUID 幂等键。
- 本轮 E2E 发现并修复：扫码接口按当前用户可见范围过滤开放工单（现共享策略 `WorkOrderAccessPolicy`）；操作工手工报修仅展示本车间设备（与后端 `IntakeService.requireEquipmentScope` 同口径）。

## 3. 本地与 VM 运行命令

```powershell
# 后端（Windows 无 Docker 时 MySQL 集成用例会 skip）
cd backend
.\mvnw.cmd -q test
.\mvnw.cmd -q -Dtest=CatalogHttpIntegrationTest test

# Python Agent
cd agent
.\.venv\Scripts\python.exe -m unittest discover -s tests

# 前端单测与构建
cd frontend
npm run test
npm run build

# 文档与契约
cd ..
node tooling/context-check/check.mjs
node tooling/contract-check/check.mjs
```

VM 上的 Compose 部署、监控隧道与环境变量见 [deployment.md](deployment.md)；E2E 运行：

```powershell
cd frontend
npx playwright test --reporter=list
npx playwright test e2e/monitoring-ui.spec.ts --reporter=list
```

## 4. 测试数据与隔离原则

- 后端测试默认用内存/H2 风格替身与 HTTP 集成测试；MySQL 语义（排序规则、行锁、生成列、迁移幂等、真实事务）由 `*MySqlIntegrationTest` 与迁移测试使用 Testcontainers MySQL 8.4 验证，在带 Docker 的 Linux VM 必须全量执行。
- 每次 Playwright 全量运行前重建干净卷数据库；测试后数据库包含测试写入数据，演示前可再次 `down -v` 重建，或恢复备份。
- 资金/库存/工时使用十进制字符串与 `DECIMAL`，测试中禁止浮点近似断言。
- 外部模型调用不进入单测；真实模型行为仅由离线评测脚本与 VM 手工/受控验收验证，记录日期、模型与配置。

## 5. 质量门与边界

- 合并前必须通过：后端单元/HTTP 测试（涉及 MySQL 的改动加 VM 全量）、Python 61 单测、前端 27 单测 + `npm run build`、Playwright 受改动影响的 spec（全项目页面变更跑 25 全量）、`context-check`、`contract-check`。P5 发布验收已执行：VM 后端 716/0 skipped、Python 61 OK、前端 27 passed + build 通过、Playwright 7 spec / 25 passed（含认证导航 403 路由守卫与监控三件套）。
- 当前 Playwright 覆盖所有用户可访问 UI 入口（桌面、移动、登录/403/404/扫码、Prometheus/Alertmanager/Grafana）。
- 未覆盖/后续：真实 HTTPS/WSS 与公网入口、真实 MQTT 认证/TLS、多实例 WebSocket、后续阶段的附件/转单/更正/通知/报表/复核队列接口（这些功能本身尚未实现）。

## 6. 历史测试口径索引（v14 归档引用保留）

> 以下标题仅保留给既有 Context Pack 的锚点引用；v14 详细用例表与 2026-12-20~25 历次验收日志已归档至 [archive/design/testing-design-v14-and-acceptance-2026-12-25.md](archive/design/testing-design-v14-and-acceptance-2026-12-25.md)。当前实现以 §1–§5、[api.md](api.md) 与 OpenAPI 为准。

### 3. 时钟注入

历史 v14 时钟注入说明见归档文档对应章节；当前实现通过 `Clock` 注入与 HTTP 测试中的显式时间控制验证时间窗、登录锁定与幂等租约。

### 4. 并发测试（唯一预期）

历史唯一预期并发口径见归档文档；当前并发/锁语义由 `IdempotencyMySqlIntegrationTest`、库存/工单 MySQL 集成测试与 `TransactionLockRetry` 相关测试覆盖。

### 5. 端到端场景（固定数据）

历史 v14 固定数据场景见归档文档；当前用户可访问场景由 §2 的 7 个 Playwright spec / 25 用例覆盖。

### 6.1 状态机、维修周期与返工

历史 v14 状态机测试表见归档文档；当前状态机实现见 [domain-model.md](domain-model.md) 与 `WorkOrder*` 测试。

### 6.11 人工报修事件与取消闭环

历史人工报修/取消细则见归档文档；当前取消不退库、待退库与缺料暂停由 core-flow 与后端测试覆盖。

### 6.4 备件、库存不变量与并发

历史库存不变量测试见归档文档；当前实现与测试见 [domain-model.md](domain-model.md) §2.4 与 `inventory` 测试。

### 6.5 维修记录、验收、附件、更正

注意：附件与已完成更正属于后续阶段，当前未实现；维修记录与验收由当前状态机测试覆盖，历史 v14 附件/更正设计仅作归档参考。

### 6.8 幂等（全写操作，租约 + fencing）

历史幂等测试矩阵见归档文档；当前规则见 [api.md](api.md) §3，测试见 `Idempotency*`。

### 6.9 登录、JWT 与权限

历史认证测试矩阵见归档文档；当前规则见 [api.md](api.md) §2 与 [permissions.md](permissions.md)。

### 7. 故障注入（Agent/工具）与状态唯一断言

历史 v14 Agent 故障注入方案见归档文档；当前 AI 失败/降级/`JUDGE_INVALID` 语义见 [ai-assistant.md](ai-assistant.md) 与 [ai-sufficiency-judge.md](ai-sufficiency-judge.md)，模型失败与降级单测位于 `agent/tests` 与后端 `Agent*` 测试。

### 9. 总体通过标准（验收门槛，待执行）

历史 v14 放行门槛见归档文档；当前已执行并通过的门槛见 §1、§2 与 [deployment.md](deployment.md)。