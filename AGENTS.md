# AGENTS.md

## Agent skills

### Issue tracker

Issue 与 spec 以 markdown 文件形式存放在本仓库 `.scratch/<feature-slug>/` 下。见 `docs/agents/issue-tracker.md`。

### Triage labels

沿用默认五类标签（`needs-triage`、`needs-info`、`ready-for-agent`、`ready-for-human`、`wontfix`），以 `Status:` 行记录在每个 issue 文件顶部。见 `docs/agents/triage-labels.md`。

### Domain docs

单上下文（single-context）：领域术语与设计文档当前统一维护在 `docs/INDEX.md`、`docs/domain-model.md` 及现有 `docs/` 文档中；仓库尚未建立根目录 `GLOSSARY.md` 或 `docs/adr/`，需要新增时再按 `docs/agents/domain.md` 约定创建并同步 `docs/INDEX.md`。

## 文档按需阅读路由（渐进式披露）

硬规则：

- 开工先读当前工单的 `## Context Pack`，不先通读 `README.md` 或 `docs/` 全文。
- 禁止对 `docs/` 下超过 300 行的文件调用不带 `offset`/`limit` 的整篇 Read；只读与本单相关的小节。
- 读小节：先用 Grep 定位标题行，再用 Read 的 `offset`/`limit` 读到下一个同级或更高级标题之前。
- 操作协议见 `docs/agents/progressive-disclosure.md`；文档地图与锚点清单见 `docs/INDEX.md`。

### 任务路由表

| 任务 | 先读这些锚点 |
|---|---|
| 工单状态机与业务规则 | `docs/design.md#3. 工单状态机`；`docs/domain-model.md#2.2 工单与维修`；`docs/api.md#4.2 工单` |
| 权限与认证 | `docs/permissions.md#2. 权限矩阵`；`docs/permissions.md#3. 认证与 HTTP 状态码`；`docs/permissions.md#5. 数据范围`；`docs/api.md#2. 登录与 JWT（本地登录 + 自签 JWT）` |
| 库存、并发、幂等 | `docs/design.md#4.3 备件`；`docs/domain-model.md#2.4 备件`；`docs/api.md#3. 幂等规则（全写操作，租约 + fencing）`；`docs/api.md#6. 事务与并发约定（实现约束）` |
| 安全许可、停机、验收 | `docs/design.md#4.2 安全许可闸门`；`docs/design.md#4.4 停机与验收`；`docs/domain-model.md#2.3 安全许可`；`docs/domain-model.md#2.5 停机` |
| 冻结契约决策（审计/时间戳/投影/规范化） | `docs/contracts/phase1-decisions.md#3. 审计 action 命名与 before/after 结构（#03）`；`docs/contracts/phase1-decisions.md#4. 时间戳更新语义（#04）`；`docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）`；`docs/contracts/canonicalization.md#6. 哈希类型汇总` |
| 测试 | 按用例编号查 `docs/testing.md`：并发 `docs/testing.md#4. 并发测试（唯一预期）`、E2E `docs/testing.md#5. 端到端场景（固定数据）`、业务规则 `docs/testing.md#6. 业务规则测试（补充）`、门槛 `docs/testing.md#9. 总体通过标准（验收门槛，待执行）`；编码前放行门 `docs/design.md#9. 编码前放行门（v13 建立，v14 沿用）` |
| SLA、通知、报表（后置） | `docs/operations-rules.md`；`docs/design.md#4.6 SLA、通知与报表（冻结）` |
| Docker Compose 部署与排障 | `docs/deployment.md#1. 目标与边界`；`docs/deployment.md#8. 一键操作`；`docs/deployment.md#10. 实施记录`；`docs/testing.md#6.18 Docker Compose 一键部署（2026-12-23）` |
| 可观测性/监控/告警 | `docs/observability.md#2.1 组件拓扑`；`docs/observability.md#3.1 通用约束`；`docs/observability.md#4. 日志与 trace 关联`；`docs/observability.md#5. 告警与看板`；`docs/observability.md#7. 验证与回归` |
| AI 助手（最后做） | `docs/design.md#5. AI 助手边界`；`docs/data-license.md`；`docs/api.md#4.5 AI 助手`；`docs/testing.md#7. 故障注入（Agent/工具）与状态唯一断言` |

## 可观测性开发规范（强约束）

1. 所有指标、抓取配置、告警规则、Grafana 数据源/看板必须落在 `observability/` 或独立可观测模块中，配置即代码；禁止只改 Grafana/Prometheus 页面后不回写仓库。
2. 埋点只允许放在横切适配层或明确边界（如 `HttpPythonAgentClient`、`ObservedModelClient`、Agent middleware），禁止在业务 Service/Controller 中散落 Timer/Counter、临时 `/metrics` 或临时日志字段。
3. 指标标签只能使用受控低基数枚举；禁止写入 `work_order_id`、`agent_run_id`、用户名、IP、Prompt、用户问题、维修单原文、模型原始输出、密钥或 Token；请求细节留在日志和 `agent_run` 审计，指标只做聚合趋势与告警。
4. Java 调用 Python Agent 必须透传 `X-Trace-Id`；Python 结构化日志必须带同一 `trace_id`，且只记录受控摘要（状态、耗时、模型/裁判元数据），不记录请求体、Prompt、引用原文或密钥。
5. 新增或修改指标必须同步 `docs/observability.md`、对应测试和看板/告警；规则改完跑 `promtool check config`、`promtool check rules`，代码改完跑后端/Agent 测试与 `node tooling/context-check/check.mjs`、`node tooling/contract-check/check.mjs`。
6. 当前告警为 record-only（Alertmanager/Grafana 页面可见，不发外部通知）；接入通知渠道只改 `observability/alertmanager/alertmanager.yml`，不在应用代码里发告警。
7. OTel/Jaeger/Loki 属于后续独立阶段；如启用，必须复用本规范的低基数标签、trace 协议和独立适配层，禁止另起一套补丁式埋点。

## 项目运行记忆（本地开发与联调环境）

> 记录不易变动、跨会话复用的事实；当前进度看 Context Pack 与 `docs/frontend-design.md#8.3 阶段实施记录`。本节的演示密码仅用于本地演示环境，生产/公网部署必须替换为强密码并改为不入库配置。

### 实施顺序与当前阶段

- 第三阶段只读 AI 辅助诊断 MVP 已按 `docs/ai-assistant.md` 实施并验收（截至 2026-12-25）：`agent/`（SQLite FTS5 + FastAPI `/advise` + LangChain 模型客户端 + 测试/评测）、`backend` V10 `agent_run` + V11 `sufficiency_judge` 与 Java 编排/校验/持久化、前端 `AgentAdviceCard.vue` 只读卡片、Compose `rag-index`/`agent` 服务与 Nginx advice 130s 超时。已接入生成前充分性裁判（主 `qwen3.8-flash`、调用异常降级一次 `qwen3.7-flash`；校验失败 `JUDGE_INVALID` fail-closed），完成 VM 镜像重建、真实运行/故障注入复验、v3 70 题评测（可答金标 60/60、留出不可答干净拒答 10/10）、20 条人工语义对齐及 runtime 同题复核（严格一致 14/20、可用口径 18/20，残留 Q05/H11 两条 U），以及 2026-12-25 按线上配置复跑 70 题（60/60 + 10/10、0 无效/0 降级）与 run #26 真实强制生成降级注入（503→`qwen3.7-flash`，`attempt_count=2`）；新增 15 道语料外难负例 15/15 安全拒答（15 次裁判/0 生成，0 误答/0 错误/0 `JUDGE_INVALID`/0 降级），并核验 VM run #24/#26 备件建议共 2/1 条、0 丢弃、引用完整；另以固定备件目录复跑 70 题补出离线 `part_suggestions`（初始 v1：17 条有效建议、覆盖 14 道可答题、0 丢弃/0 完整性违规、不可答仍 10/10 拒答；可答金标 58/60，Q01/Q39 触发 `MODEL_OUTPUT_UNSAFE`，Q39 为危险词过滤对后果描述“带电作业”误报）；随后修复该误报并以相同配置 v2 复跑：可答金标 60/60、不可答 10/10 拒答、21 条有效建议/18 道可答题、0 丢弃/0 完整性违规）。MVP 不含 `agent_review` 主管复核队列、通知、重开、版本并发；`review_required` 仅页面提示。OpenAPI 43 operations / 20 JSON 请求体路由（19 POST + 1 PUT），错误码 27 个不变。剩余后置项：报表/SLA、真实 PLC/SCADA、HTTPS/WSS、MQTT 认证/ACL、`agent_review`；危险词后果描述误报已修复并重建 VM `agent`/`backend` 镜像，真实 `/advise` run #27 `succeeded/sufficient/OK`、run #28 定向探针安全拒答；详见 `README.md` 与 `docs/ai-sufficiency-judge-design-2026-12-24.md` §33–§39。
- 第一阶段前端 F0–F5 已完成并提交；真实联调和 Playwright E2E 已通过，文档记录在 `docs/frontend-design.md` 的 `8.3 阶段实施记录`。
- 第二阶段三项业务修正已完成并提交；第二阶段工业数据接入与实时推送已完成（Python MQTT 模拟空压机、Mosquitto 演示配置、后端阈值判定/周期聚合/恢复、WebSocket 实时帧、前端大屏实时遥测与告警流，迁移 V9，当时 OpenAPI 41 operations，当前 43），设计、实施记录与真实链路验收见 `docs/industrial-iot.md`。
- Docker Compose 一键演示栈已完成第一/二阶段验收（2026-12-23）：根目录 `compose.yaml`、`backend/frontend/simulator/agent` Dockerfile、`frontend/nginx.conf`、`scripts/compose-up.sh`；第三阶段已追加 `rag-index` 与 `agent` 服务（`equipops-rag-data` 命名卷只读挂载给 backend/agent；LLM 配置留在未提交 `.env`，不写入仓库）。设计与实施记录见 `docs/deployment.md`、`docs/ai-assistant.md`；报表/SLA、真实 PLC/SCADA、HTTPS/WSS 与 MQTT 认证等仍后置。

### 本机工具路径（Windows / PowerShell）

- 仓库：`D:\AIProject\EquipOps`；主分支 `main`；远端 `origin=https://github.com/wuwwp/EquipOps.git`。
- Node/npm：`D:\nodejs\node.exe`、`D:\nodejs\npm.cmd`；运行前端命令前先 `$env:Path='D:\nodejs;' + $env:Path`。
- Git：`D:\Git\cmd\git.exe`（直接调用完整路径）。
- SSH：`C:\Windows\System32\OpenSSH\ssh.exe`、`scp.exe`；`~/.ssh/config` 已配 `Host user-center-vm`（`192.168.216.128`，用户 `wwp`，密钥 `~/.ssh/id_ed25519`）。
- 本机无 Docker/MySQL；真实 MySQL 联调用 VM。

### VM 真实 MySQL 与旧手工联调环境（历史参考）

- 旧手工演示目录 `~/equipops-demo/`（含旧 MySQL 容器 `equipops-demo-mysql`、8080 后端与 1883 Mosquitto）仅作历史参考，不再是当前验收入口；不要复用其中的旧端口或明文凭据。
- 当前真实 MySQL 联调与验证统一使用 VM Docker Compose 栈 `/home/wwp/equipops-ai`（见下节）或 Testcontainers；凭据从 VM `.env` 读取，不写入仓库或回复正文。
- 从 Windows `git archive` 同步出的 `./mvnw` 可能是 CRLF 且无执行位，VM 上直接用 `/opt/maven/bin/mvn`；`scripts/seed` 同理。

### VM Docker Compose 一键演示栈（当前：`/home/wwp/equipops-ai`）

- 目录：`/home/wwp/equipops-ai`（由本机 tar 同步工作树，排除 `.git`、`.scratch`、`backend/target`、`frontend/node_modules`、`frontend/dist`、`frontend/test-results`；保留语料原始字节与 LF 换行，避免 `rag-index` 报 `file_hash mismatch`）。
- 一键启动：`cd ~/equipops-ai && bash scripts/compose-up.sh`；VM 以 `-p equipops-ai` 运行（覆盖 `compose.yaml` 顶层 `name: equipops`），`HTTP_PORT=18080`，仅 `frontend` 发布宿主 `18080`，访问 `http://192.168.216.128:18080/`；本机隧道 `ssh -N -L 127.0.0.1:18080:127.0.0.1:18080 user-center-vm`。
- `.env` 只存在 VM `/home/wwp/equipops-ai/.env`（脚本首次生成，权限 600，不入库）；当前 VM `.env` 配置：`LLM_MODEL=qwen3.8-flash`、`LLM_GENERATION_FALLBACK_MODEL=qwen3.7-flash`、`LLM_JUDGE_MODEL=qwen3.8-flash`、`LLM_JUDGE_FALLBACK_MODEL=qwen3.7-flash`、生成/裁判 thinking 均 false、`LLM_GENERATION_TIMEOUT_SECONDS=45`、`LLM_JUDGE_TIMEOUT_SECONDS=30`、旧 `LLM_TIMEOUT_SECONDS=30` 保留兼容；演示密码与模型 Key 从该文件读取，不要写入仓库或回复正文。
- 服务（11 个）：常驻 `mysql`、`mosquitto`、`backend`、`agent`（FastAPI 仅内网 8000）、`frontend`（Nginx）、`simulator`、`prometheus`（仅宿主机回环 19090）、`alertmanager`（仅回环 19093，record-only）、`grafana`（仅回环 13000）；一次性 `seed`、`rag-index`（均应退出码 0，`rag-index` 写 `equipops-rag-data` 命名卷并 `chmod 0644`）。`agent` 依赖 `rag-index: service_completed_successfully`；`frontend`/`simulator` 依赖 `seed: service_completed_successfully`；`backend` 只读挂载 `equipops-rag-data` 获取 allowlist；`prometheus` 等待 `backend`/`agent` healthy，`grafana` 等待 `prometheus`/`alertmanager` healthy。当前九常驻容器应 healthy/running，`agent_run` 最新 id 30（2026-12-25 Playwright 可观测性验收 run #30；此前可观测性真实冒烟 run #29、生成端切换冒烟 run #24、强制降级注入 run #26、危险词修复复验 run #27/#28；run #25 为首次注入路径错误失败记录；演示库清理想定基线为 id 10，备份在 `/home/wwp/equipops-ai/backups/equipops-pre-demo-cleanup-20261224.sql`；`.env` 切换前备份 `.env.bak-20261225-model-switch`；`.env` 已追加 `GRAFANA_ADMIN_PASSWORD`，不回显不提交）。
- 常用：`docker compose -p equipops-ai ps -a`、`docker compose -p equipops-ai logs -f backend agent`、`docker compose -p equipops-ai down`（保留数据卷）、`docker compose -p equipops-ai down -v`（清空数据卷）；修改 `.env` 的 `SIMULATOR_SCENARIO` 后 `docker compose -p equipops-ai up -d --force-recreate simulator`。
- 镜像：`equipops-backend:local`、`equipops-frontend:local`、`equipops-simulator:local`、`equipops-agent:local`（`rag-index` 与 `agent` 复用）；基础镜像 `mysql:8.4`、`eclipse-mosquitto:2`、`eclipse-temurin:21-jre-noble`、`maven:3.9-eclipse-temurin-21`、`node:22-alpine`、`nginx:1.27-alpine`、`python:3.12-alpine`。VM 已配置镜像加速；若 Docker Hub 直连拉取卡住，可改从 `docker.m.daocloud.io/library/<image>` 拉取后 `docker tag` 为原 tag。改 `agent` 代码后执行 `docker compose -p equipops-ai build rag-index` 重建 `equipops-agent:local`，再 `up -d --no-build agent`。
- 容器化 E2E：设置 `E2E_BASE_URL=http://127.0.0.1:18080` 与 `E2E_DEMO_PASSWORD`（读取 VM `.env`）后运行 `frontend` 的 `npm run test:e2e`。
- 旧栈与历史：旧 `/home/wwp/equipops-compose` 已 `docker compose down --remove-orphans`（保留数据卷）；旧手工 `/home/wwp/equipops-demo` 仅历史参考，不要把旧端口/凭据与当前栈混用。历史验收证据在 `.scratch/archive/compose-ui-check.json`、`compose-ws-probe.json`、`compose-e2e.log` 与 `compose-dashboard-*.png`。

### 演示账号与登录约束

- 账号：`operator1`（操作工）、`technician1`（维修工）、`supervisor1`（维修主管）、`storekeeper1`（备件员）。
- 密码规则：由运行时环境变量 `DEMO_PASSWORD` 提供；本地演示密码从 VM `/home/wwp/equipops-ai/.env` 读取（`compose-up.sh` 首次随机生成），不要写入仓库或回复正文。
- 登录限流：用户名+IP 10 次/分钟；连续 5 次失败锁 15 分钟，第 6 次起 429；测试时不要反复输错密码。

### 前端与验证命令

- 前端目录 `D:\AIProject\EquipOps\frontend`；Vue 3 + TS + Vite + Element Plus/Vant + ECharts + Axios。
- 常用命令（在 `frontend` 目录）：`npm run typecheck`、`npm run test`（Vitest 27 用例）、`npm run build`、`npm run test:e2e`。
- Playwright 配置 `frontend/playwright.config.ts`；真实后端 E2E `frontend/e2e/core-flow.spec.ts`；默认使用系统 Chrome。
- 跑真实后端 E2E 前需确保 Vite、SSH 隧道、VM 后端、MySQL 在线，并设置 `$env:E2E_DEMO_PASSWORD`（读取 VM `/home/wwp/equipops-ai/.env`，不要写死）。
- 文档校验：仓库根目录运行 `D:\nodejs\node.exe tooling/context-check/check.mjs`；改 `docs/` 标题或行数后需同步 `docs/INDEX.md` 起止行。
- 文档按需读：`docs/` 下超过 300 行的文件禁止不带 `offset`/`limit` 整篇 Read。
- `.scratch/` 是未跟踪草稿区（含历史验收报告和求职字样材料，明确不提交）；提交时显式列路径，禁止 `git add .`。
- 测试基线（2026-12-25）：后端本机全量 `mvnw test` 为 **434 tests / 0 failures / 0 errors / 84 skipped**（无 Docker 的 MySQL 用例跳过）；VM 真实 MySQL 8.4 严格全量历史基线 **422/0/0/0**，后续真实运行/故障注入复验见 `docs/ai-sufficiency-judge-design-2026-12-24.md` §36–§38。Python AI 单测：在 `agent/` 目录运行 `.venv/Scripts/python.exe -m unittest discover -s tests` → **51 tests OK**（PowerShell：`Set-Location agent; .\.venv\Scripts\python.exe -m unittest discover -s tests`；从仓库根直接跑会 0 tests）。前端 Vitest 5 文件 27 用例。后续后端改动须同步迁移、OpenAPI、权限、幂等与真实 MySQL 测试；文档改动后运行 `tooling/context-check/check.mjs`、`tooling/contract-check/check.mjs` 并同步 `docs/INDEX.md` 行号。
