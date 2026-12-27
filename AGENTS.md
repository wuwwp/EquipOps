# AGENTS.md

## 环境选择硬规则（先看这条）

- 需要真实 MySQL、Docker、全量集成回归、演示栈或前端 E2E 时，使用完整环境 VM：`ssh user-center-vm`（`192.168.216.128`，用户 `wwp`，仓库 `/home/wwp/equipops-ai`，Compose 项目 `equipops-ai`）。
- 不要用代理环境列表里的 Linux 云主机 `vm` 代替这套环境；它不是项目的完整运行环境。
- 本机 Windows 无 Docker/MySQL；纯编译和单元测试可在本机跑，涉及真实 MySQL 的测试走 `user-center-vm`。

## Agent skills

- **Issue tracker**：Issue 与 spec 以 markdown 存放在本仓库 `.scratch/<feature-slug>/`（未跟踪草稿区）。见 `docs/agents/issue-tracker.md`。
- **Triage labels**：五类标签（`needs-triage`、`needs-info`、`ready-for-agent`、`ready-for-human`、`wontfix`），以 `Status:` 行记录。见 `docs/agents/triage-labels.md`。
- **Domain docs**：单上下文；领域术语/设计/契约统一在 `docs/`，地图见 `docs/INDEX.md`。尚未建立根目录 `GLOSSARY.md` 或 `docs/adr/`，新增时按 `docs/agents/domain.md` 同步 `docs/INDEX.md`。

## 文档按需阅读路由（渐进式披露）

硬规则：

- 开工先读当前工单的 `## Context Pack`，不通读全部文档。
- 禁止对 `docs/` 下超过 300 行的文件整篇 Read；用 Grep 找标题行，再用 Read 的 `offset`/`limit` 读小节。
- 操作协议见 `docs/agents/progressive-disclosure.md`；文档地图与锚点清单见 `docs/INDEX.md`。
- 当前事实以 `docs/INDEX.md` 的“现行文档”为准；`docs/archive/` 仅历史追溯，不引用为现状。

### 任务路由表

| 任务 | 先读这些锚点 |
|---|---|
| 系统总览与代码地图 | `docs/architecture.md#3. 核心数据流`；`docs/architecture.md#4. 代码地图`；`docs/architecture.md#5. 当前实现边界` |
| 工单状态机与业务规则 | `docs/design.md#3. 工单状态机`；`docs/domain-model.md#2.2 工单与维修`；`docs/api.md#4.2 工单` |
| 权限与认证 | `docs/permissions.md#2. 权限矩阵`；`docs/permissions.md#3. 认证与 HTTP 状态码`；`docs/permissions.md#5. 数据范围`；`docs/api.md#2. 登录与 Cookie 会话（服务端会话 + CSRF）` |
| 库存、并发、幂等 | `docs/design.md#4.3 备件`；`docs/domain-model.md#2.4 备件`；`docs/api.md#3. 幂等规则（全写操作，租约 + fencing）`；`docs/api.md#6. 事务与并发约定（实现约束）` |
| 安全许可、停机、验收 | `docs/design.md#4.2 安全许可闸门`；`docs/design.md#4.4 停机与验收`；`docs/domain-model.md#2.3 安全许可`；`docs/domain-model.md#2.5 停机` |
| 冻结契约决策 | `docs/contracts/phase1-decisions.md#3. 审计 action 命名与 before/after 结构（#03）`；`docs/contracts/phase1-decisions.md#4. 时间戳更新语义（#04）`；`docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）`；`docs/contracts/canonicalization.md#6. 哈希类型汇总` |
| 测试与验收 | `docs/testing.md#1. 测试分层与当前基线`；`docs/testing.md#2. Playwright 全项目 E2E（干净库基准）`；`docs/testing.md#3. 本地与 VM 运行命令`；`docs/design.md#9. 编码前放行门（v13 建立，v14 沿用）` |
| SLA、报表与通知 | `docs/operations-rules.md`（精简 SLA 与 `GET /api/reports/sla` 已实现；通知中心及其他报表未实现）；`docs/design.md#4.6 SLA、通知与报表（冻结）` |
| Docker Compose 部署与排障 | `docs/deployment.md#2. 容器清单`；`docs/deployment.md#5. 日常操作`；`docs/deployment.md#6. 监控三件套访问`；`docs/deployment.md#8. 常见问题` |
| 可观测性/监控/告警 | `docs/observability.md#2.1 组件拓扑`；`docs/observability.md#3.1 通用约束`；`docs/observability.md#4. 日志与 trace 关联`；`docs/observability.md#5. 告警与看板`；`docs/observability.md#7. 验证与回归` |
| 只读 AI 与充分性裁判 | `docs/ai-assistant.md#2. 组件与链路`；`docs/ai-assistant.md#3. 模型与运行配置`；`docs/ai-sufficiency-judge.md#1. 目的与位置`；`docs/ai-evaluation.md#4. 人工语义对齐`；`docs/data-license.md` |
| 前端页面与 E2E | `docs/frontend-design.md#8. 测试与验收`；`docs/testing.md#2. Playwright 全项目 E2E（干净库基准）`；`docs/frontend-design.md#8.3 阶段实施记录` |

## 可观测性开发规范（强约束）

1. 所有指标、抓取配置、告警规则、Grafana 数据源/看板必须落在 `observability/` 或独立可观测模块中，配置即代码；禁止只改 Grafana/Prometheus 页面后不回写仓库。
2. 埋点只允许放在横切适配层或明确边界（`HttpPythonAgentClient`、`ObservedModelClient`、Agent middleware），禁止在业务 Service/Controller 中散落 Timer/Counter、临时 `/metrics` 或临时日志字段。
3. 指标标签只能使用受控低基数枚举；禁止写入 `work_order_id`、`agent_run_id`、用户名、IP、Prompt、用户问题、维修单原文、模型原始输出、密钥或 Token；请求细节留在日志和 `agent_run` 审计。
4. Java 调用 Python Agent 必须透传 `X-Trace-Id`；Python 结构化日志带同一 `trace_id`，只记录受控摘要，不记录请求体、Prompt、引用原文或密钥。
5. 新增/修改指标必须同步 `docs/observability.md`、测试和看板/告警；规则改完跑 `promtool check config`、`promtool check rules`，代码改完跑后端/Agent 测试与 `node tooling/context-check/check.mjs`、`node tooling/contract-check/check.mjs`。
6. 当前告警为 record-only（Alertmanager/Grafana 页面可见，不发外部通知）；接入通知渠道只改 `observability/alertmanager/alertmanager.yml`，不在应用代码里发告警。
7. OTel/Jaeger/Loki 属于后续独立阶段；启用时复用低基数标签、trace 协议和独立适配层，禁止补丁式埋点。

## 项目运行记忆（本地开发与联调环境）

### 当前阶段（2026-12-27）

- 核心闭环、工业遥测/大屏、只读 AI 诊断 + 充分性裁判 + 备件建议、Compose 11 服务（含 Prometheus/Alertmanager/Grafana）、权限体系重构 P0–P5、会话认证改造（MySQL 服务端会话 Cookie + Header-only CSRF + Actor 一致性 + WebSocket Cookie/Origin 鉴权，V12 `user_session`）均已完成并部署 VM。
- **v10 精简重构 WP1–WP5 已完成**：四个核心仓储迁移为 MyBatis-Plus 3.5.19 + Mapper XML；V13 给 `safety_permit` 增加 `valid_from/valid_until` 与成对 CHECK，放行绑定上海班次有效期，`paused`/`in_progress` 可重提审批，复工要求 `expected_pause_id` + `conditions_unchanged=true`；简化 SLA 建单写 `due_*`、接单/首提即时判定、每分钟扫描严格超时、修复扣暂停、终值不改，`GET /api/reports/sla`（`report:sla:read`）供主管查询响应/首次提交验收超时率；代码复审后的扫描异常隔离（逐单兜底继续）与分析页北京时间区间已补齐；当前契约 45 operations / 38 权限码 / 41 业务权限 Handler / 27 错误码，测试基线 801 用例 / 91 类。
- 当前实现边界与后置能力（附件、转单、更正、通知中心/80% 提醒、MTTR/停机/故障排行/备件消耗等其他报表、`agent_review`、真实 PLC/SCADA、HTTPS/WSS、MQTT 认证、外部告警通知）以 [docs/architecture.md](docs/architecture.md) §5 为准。
- 历史设计、权限体系重构 v4 设计（含 P0–P5 进度与验收证据）及日期报告已归档到 `docs/archive/`，不要恢复为顶层现行文档；现行权限以 [docs/permissions.md](docs/permissions.md) 与 OpenAPI 为准。

### 本机工具路径（Windows / PowerShell）

- 仓库：`D:\AIProject\EquipOps`；主分支 `main`，当前工作分支 `refactor/wp1-mybatis-compat`；远端 `origin=https://github.com/wuwwp/EquipOps.git`。
- Node/npm：`D:\nodejs\node.exe`、`D:\nodejs\npm.cmd`；前端命令前可 `$env:Path='D:\nodejs;' + $env:Path`。
- Git：`D:\Git\cmd\git.exe`；push：`git -c http.proxy=http://127.0.0.1:7890 push origin main`。
- SSH：`ssh user-center-vm`（`192.168.216.128`，用户 `wwp`，密钥 `~/.ssh/id_ed25519`）。
- VM 全套执行环境（不要误以为 VM 只有外部数据库）：JDK `/opt/jdk-21`、Maven `/opt/maven/bin/mvn`、Node `/opt/node22`、Docker 29.9（Testcontainers MySQL 8.4 可直接跑全量后端测试）；无 `unzip`，用 `python3 -m zipfile -e`。临时验收目录 `/tmp/equipops-wp`（或 `/tmp/equipops-old`），全量后端命令示例：`cd /tmp/equipops-wp/backend && JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn test`；不要覆盖 `/home/wwp/equipops-ai` 的 `.env`、`backups/` 与语料原始字节。
- 本机无 Docker/MySQL；涉及 MySQL 语义的测试用 VM。

### VM 演示栈（`/home/wwp/equipops-ai`，`-p equipops-ai`）

- 入口 `http://192.168.216.128:18080`（`HTTP_PORT=18080`）；9 常驻 `mysql`/`mosquitto`/`backend`/`agent`/`frontend`/`simulator`/`prometheus`/`alertmanager`/`grafana` + 一次性 `seed`/`rag-index`；监控仅绑定 `127.0.0.1`（13000/19090/19093）。
- `.env` 只在 VM（权限 600，不入库）：演示密码、`GRAFANA_ADMIN_PASSWORD`、模型 Key 与模型配置（生成/裁判 `qwen3.8-flash`，降级 `qwen3.7-flash`，thinking 关闭，超时 45s/30s）。凭据从 VM `.env` 读取，不写入仓库或回复正文。
- 同步源码到 VM 时排除 `.git`、`.scratch`、`backend/target`、`frontend/node_modules`、`frontend/dist`、`frontend/test-results`；保留语料原始字节与 LF 换行，否则 `rag-index` 报 `file_hash mismatch`。
- 重建：改 `agent` 后 `docker compose -p equipops-ai build rag-index && docker compose -p equipops-ai up -d --no-build agent`；改后端/前端分别 `up -d --build backend|frontend`。
- 重置演示库（清空卷）：`docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d`；重置后需重查 `qr_token` active token。备份放 `/home/wwp/equipops-ai/backups/`。
- 监控隧道：`ssh -N -o ExitOnForwardFailure=yes -L 13000:127.0.0.1:13000 -L 19090:127.0.0.1:19090 -L 19093:127.0.0.1:19093 user-center-vm`；验证后只关闭带该转发参数的 ssh 进程。
- 部署/配置完整表见 `docs/deployment.md`。

### 演示账号与登录约束

- 账号：`operator1`（操作工）、`technician1`（维修工）、`supervisor1`（维修主管）、`storekeeper1`（备件员）；密码取 VM `.env` 的 `DEMO_PASSWORD`。
- 登录限流：用户名+IP 10 次/分钟；连续 5 次失败后第 6 次起锁定 15 分钟（429 `AUTH_ACCOUNT_LOCKED`）；反复失败会触发 429，测试不要输错密码。

### 前端与验证命令

- 前端目录 `D:\AIProject\EquipOps\frontend`；`npm run typecheck`、`npm run test`（Vitest 45 用例）、`npm run build`、`npm run test:e2e`。
- Playwright：`frontend/e2e` 共 7 spec / 25 tests，2026-12-27 v10 重构验收提交 `a97664e` 在 VM Docker Compose 干净栈 + 本机 Chrome 经 SSH 隧道全量 **25 passed (2.7m)**（含监控 UI 4 条与真实 AI 诊断 1 条，无 skipped/未执行）；复审修复 `e2be47f` 未重跑 E2E（只改后台扫描异常隔离与分析页北京时间输入换算，已通过后端全量、前端 45 单测与 build）。全量前重建干净库并设置 `E2E_BASE_URL`、`E2E_DEMO_PASSWORD`、`E2E_SCAN_TOKEN`、`E2E_SCAN_TOKEN_OPEN`、`PROMETHEUS_E2E_URL`、`ALERTMANAGER_E2E_URL`、`GRAFANA_E2E_URL`、`GRAFANA_ADMIN_PASSWORD`；命令与环境说明见 `docs/testing.md` §2–§3。
- 后端：`backend` 下 `.\mvnw.cmd -q test`（本机 801 tests，91 个测试类，无 Docker 时 104 个 MySQL/探针用例 skip；Linux VM 真实 MySQL 全量 **801 tests / 0 fail / 0 error / 3 skipped**，3 skipped 为已单独 3/3 通过的 WP1 探针）；Python：`agent` 下 `.\.venv\Scripts\python.exe -m unittest discover -s tests` → 61 tests OK。前端：`frontend` 下 `npm run test` → 45 tests + `npm run build`。E2E 与最近验收数字见 `docs/testing.md`。
- 文档/契约校验：仓库根运行 `D:\nodejs\node.exe tooling/context-check/check.mjs` 与 `D:\nodejs\node.exe tooling/contract-check\check.mjs`；增删改文档标题或文件后先运行 `node tooling/docs/build-index.mjs` 重建 `docs/INDEX.md`，再运行 `node tooling/docs/check-links.mjs`、`node --test tooling/docs/tools.test.mjs` 与 `tooling/context-check/check.mjs`。已完成的实施方案归档到 `docs/archive/plans/`，一次性审计/报告归档到 `docs/archive/reports/`，归档后从现行文档移除并更新链接。
- `.scratch/` 是未跟踪草稿区，不提交；提交时显式列路径，禁止 `git add .`。
- 后端改动须同步迁移、OpenAPI、权限、幂等与真实 MySQL 测试；架构性/共享策略修复优先于局部补丁。