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
| AI 助手（最后做） | `docs/design.md#5. AI 助手边界`；`docs/data-license.md`；`docs/api.md#4.5 AI 助手`；`docs/testing.md#7. 故障注入（Agent/工具）与状态唯一断言` |

## 项目运行记忆（本地开发与联调环境）

> 记录不易变动、跨会话复用的事实；当前进度看 Context Pack 与 `docs/frontend-design.md#8.3 阶段实施记录`。本节的演示密码仅用于本地演示环境，生产/公网部署必须替换为强密码并改为不入库配置。

### 实施顺序与当前阶段

- 第三阶段只读 AI 辅助诊断 MVP 已按 `docs/ai-assistant.md` 实施（2026-12-23）：`agent/`（SQLite FTS5 + FastAPI `/advise` + LangChain 模型客户端 + 测试/评测）、`backend` V10 `agent_run` 与 Java 编排/校验/持久化、前端 `AgentAdviceCard.vue` 只读卡片、Compose `rag-index`/`agent` 服务与 Nginx advice 130s 超时。MVP 不含 `agent_review` 主管复核队列、通知、重开、版本并发；`review_required` 仅页面提示。OpenAPI 43 operations / 20 JSON 请求体路由，错误码 27 个不变。下一步为 VM 上 Compose + 真实模型验收与评测；报表/SLA、真实 PLC/SCADA、HTTPS/WSS 与 MQTT 认证等仍后置。
- 第一阶段前端 F0–F5 已完成并提交；真实联调和 Playwright E2E 已通过，文档记录在 `docs/frontend-design.md` 的 `8.3 阶段实施记录`。
- 第二阶段三项业务修正已完成并提交；第二阶段工业数据接入与实时推送已完成（Python MQTT 模拟空压机、Mosquitto 演示配置、后端阈值判定/周期聚合/恢复、WebSocket 实时帧、前端大屏实时遥测与告警流，迁移 V9，OpenAPI 41 operations），设计、实施记录与真实链路验收见 `docs/industrial-iot.md`。
- Docker Compose 一键演示栈已完成第一/二阶段验收（2026-12-23）：根目录 `compose.yaml`、`backend/frontend/simulator/agent` Dockerfile、`frontend/nginx.conf`、`scripts/compose-up.sh`；第三阶段已追加 `rag-index` 与 `agent` 服务（`equipops-rag-data` 命名卷只读挂载给 backend/agent；LLM 配置留在未提交 `.env`，不写入仓库）。设计与实施记录见 `docs/deployment.md`、`docs/ai-assistant.md`；报表/SLA、真实 PLC/SCADA、HTTPS/WSS 与 MQTT 认证等仍后置。

### 本机工具路径（Windows / PowerShell）

- 仓库：`D:\AIProject\EquipOps`；主分支 `main`；远端 `origin=https://github.com/wuwwp/EquipOps.git`。
- Node/npm：`D:\nodejs\node.exe`、`D:\nodejs\npm.cmd`；运行前端命令前先 `$env:Path='D:\nodejs;' + $env:Path`。
- Git：`D:\Git\cmd\git.exe`（直接调用完整路径）。
- SSH：`C:\Windows\System32\OpenSSH\ssh.exe`、`scp.exe`；`~/.ssh/config` 已配 `Host user-center-vm`（`192.168.216.128`，用户 `wwp`，密钥 `~/.ssh/id_ed25519`）。
- 本机无 Docker/MySQL；真实 MySQL 联调用 VM。

### VM 真实 MySQL 与后端联调环境

- VM 演示目录：`~/equipops-demo/`（由本机 `git archive HEAD backend scripts` 同步；改后端后需重新同步）。
- MySQL 容器：`equipops-demo-mysql`，镜像 `mysql:8.4`，`127.0.0.1:3306:3306`，数据卷 `equipops-demo-mysql`，`MYSQL_ALLOW_EMPTY_PASSWORD=yes`，数据库 `equipops`，root 空密码。
- 后端 jar：`~/equipops-demo/backend/target/equipops-backend-0.1.0-SNAPSHOT.jar`；日志 `~/equipops-demo/backend.log`；PID 文件 `~/equipops-demo/backend.pid`。
- 构建（VM）：
  `cd ~/equipops-demo/backend && export JAVA_HOME=/opt/jdk-21 && export PATH=/opt/jdk-21/bin:/opt/maven/bin:$PATH && mvn -B -ntp -Dmaven.repo.local=/home/wwp/.m2/equipops-repo -DskipTests package`
- 启动后端（VM，需先确保 MySQL 已就绪并完成 Flyway 迁移；需要 MQTT 时加 `MQTT_ENABLED=true MQTT_BROKER_URL=tcp://127.0.0.1:1883`）：
  `MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 MYSQL_DATABASE=equipops MYSQL_USER=root MYSQL_PASSWORD= DEMO_PASSWORD=DemoPass123 JWT_SECRET=equipops-demo-jwt-secret-32bytes-minimum-2026 ALARM_API_KEY=equipops-demo-alarm-key AGENT_INTERNAL_TOKEN=equipops-demo-internal-token-32bytes-min nohup /opt/jdk-21/bin/java -jar target/equipops-backend-0.1.0-SNAPSHOT.jar > ~/equipops-demo/backend.log 2>&1 < /dev/null &`
- MQTT 演示：配置见 `simulator/mosquitto.conf` 与 `simulator/README.md`；本机/VM 无 Docker 镜像时可用系统包解包的 Mosquitto 2 直接运行（仅内网/本地匿名明文演示，禁止暴露公网）。
- 种子（后端首次启动完成迁移后执行；重复执行不会更新已有用户密码）：
  `cd ~/equipops-demo/backend && export DEMO_PASSWORD=DemoPass123 MYSQL_HOST=127.0.0.1 MYSQL_DATABASE=equipops MYSQL_USER=root MYSQL_PASSWORD= && /opt/jdk-21/bin/java -Dloader.main=com.equipops.bootstrap.SeedApplication -cp target/equipops-backend-0.1.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher`
- 本机隧道：`C:\Windows\System32\OpenSSH\ssh.exe -N -L 127.0.0.1:8080:127.0.0.1:8080 user-center-vm`；健康检查 `http://127.0.0.1:8080/actuator/health`。
- 前端入口：Vite dev server `http://127.0.0.1:5173`（`/api` 与 `/ws` 代理到 `127.0.0.1:8080`，`/ws` 启用 WebSocket）。
- VM 注意：从 Windows `git archive` 同步出的 `./mvnw` 是 CRLF 且无执行位，直接用 `/opt/maven/bin/mvn`；`scripts/seed` 同理。

### VM Docker Compose 一键演示栈（2026-12-23）

- 目录：`/home/wwp/equipops-compose`（由本机 tar 同步工作树，排除 `.git`、`.scratch`、`backend/target`、`frontend/node_modules`、`frontend/dist`、`frontend/test-results`）。
- 一键启动：`cd ~/equipops-compose && bash scripts/compose-up.sh`；项目名 `equipops`，仅 `frontend` 发布宿主 `80`（`HTTP_PORT` 可改），访问 `http://192.168.216.128/`；本机隧道可 `ssh -N -L 127.0.0.1:18080:127.0.0.1:80 user-center-vm`。
- `.env` 只存在 VM `/home/wwp/equipops-compose/.env`（脚本首次生成，权限 600，不入库）；演示密码从该文件读取，不要写入仓库或回复正文。
- 服务：`mysql`、`mosquitto`、`backend`、`seed`（一次性 `Exited (0)`）、`frontend`（Nginx）、`simulator`；`frontend`/`simulator` 依赖 `seed: service_completed_successfully`，改动依赖顺序时不要退回仅等 `backend healthy`（否则首条遥测会因设备尚未 seed 被拒）。
- 常用：`docker compose ps -a`、`docker logs -f equipops-backend-1`、`docker compose down`（保留 MySQL 卷）、`docker compose down -v`（清空数据卷）；修改 `.env` 的 `SIMULATOR_SCENARIO` 后 `docker compose up -d --force-recreate simulator`。
- 镜像：`equipops-backend:local`、`equipops-frontend:local`、`equipops-simulator:local`；基础镜像 `mysql:8.4`、`eclipse-mosquitto:2`、`eclipse-temurin:21-jre-noble`、`maven:3.9-eclipse-temurin-21`、`node:22-alpine`、`nginx:1.27-alpine`、`python:3.12-alpine`。VM 已配置镜像加速；若 Docker Hub 直连拉取卡住，可改从 `docker.m.daocloud.io/library/<image>` 拉取后 `docker tag` 为原 tag。
- 容器化 E2E：设置 `E2E_BASE_URL=http://127.0.0.1:18080` 与 `E2E_DEMO_PASSWORD`（读取 VM `.env`）后运行 `frontend` 的 `npm run test:e2e`。
- 与旧演示环境并存：旧 `/home/wwp/equipops-demo` 后端 8080、Mosquitto 1883、MySQL 127.0.0.1:3306 仍可能在线，属于旧手工演示环境；Compose 演示走 80/18080，不要把两者端口混用。验收证据在 `.scratch/archive/compose-ui-check.json`、`compose-ws-probe.json`、`compose-e2e.log` 与 `compose-dashboard-*.png`。

### 演示账号与登录约束

- 账号：`operator1`（操作工）、`technician1`（维修工）、`supervisor1`（维修主管）、`storekeeper1`（备件员）。
- 密码规则：文档约定由运行时环境变量 `DEMO_PASSWORD` 提供；当前本地 VM 演示密码为 `DemoPass123`。
- 登录限流：用户名+IP 10 次/分钟；连续 5 次失败锁 15 分钟，第 6 次起 429；测试时不要反复输错密码。

### 前端与验证命令

- 前端目录 `D:\AIProject\EquipOps\frontend`；Vue 3 + TS + Vite + Element Plus/Vant + ECharts + Axios。
- 常用命令（在 `frontend` 目录）：`npm run typecheck`、`npm run test`（Vitest 27 用例）、`npm run build`、`npm run test:e2e`。
- Playwright 配置 `frontend/playwright.config.ts`；真实后端 E2E `frontend/e2e/core-flow.spec.ts`；默认使用系统 Chrome。
- 跑真实后端 E2E 前需确保 Vite、SSH 隧道、VM 后端、MySQL 在线，并设置 `$env:E2E_DEMO_PASSWORD='DemoPass123'`。
- 文档校验：仓库根目录运行 `D:\nodejs\node.exe tooling/context-check/check.mjs`；改 `docs/` 标题或行数后需同步 `docs/INDEX.md` 起止行。
- 文档按需读：`docs/` 下超过 300 行的文件禁止不带 `offset`/`limit` 整篇 Read。
- `.scratch/` 是未跟踪草稿区（含历史验收报告和求职字样材料，明确不提交）；提交时显式列路径，禁止 `git add .`。
- 后端测试基线：413 用例（含第二阶段三项修正与工业数据接入/实时推送新增用例）；Windows 无 Docker 时 84 个 MySQL 用例跳过，真实 MySQL 8.4 全量验收在 VM 执行。后续后端改动须同步迁移、OpenAPI、权限、幂等与真实 MySQL 测试。
