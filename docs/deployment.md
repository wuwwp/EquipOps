# EquipOps 部署与运维手册（Docker Compose）

<!-- doc-meta
summary: 容器栈、启动顺序、配置矩阵、日常操作、监控访问、验收排障、公网演示部署与本机/VM 开发环境手册。
tags: deployment, docker, vm, operations, public-demo
owner: EquipOps 维护者
reviewed: 2026-12-27
-->

> 状态：2026-12-27 按 `compose.yaml`、`.env.example`、`scripts/compose-up.sh`、V13 迁移与 VM 干净栈实测核对。历史部署设计与逐日验收记录归档在 [archive/design/deployment-design-and-acceptance-2026-12-25.md](archive/design/deployment-design-and-acceptance-2026-12-25.md)。
> 定位：单机 Docker Compose 一键演示栈（本地 / 内网面试演示），不是生产高可用方案。组件与端口总览见 [architecture.md](architecture.md)，监控细节见 [observability.md](observability.md)，测试见 [testing.md](testing.md)。

## 1. 前置条件与范围

- Linux 主机（2C4G 及以上），Docker Engine + Compose v2（支持 `depends_on.condition: service_completed_successfully`），首次生成 `.env` 需要 `openssl`；构建镜像需可拉取 Docker Hub 或配置镜像加速。
- 本机验收 VM：`ssh user-center-vm`（`192.168.216.128`，用户 `wwp`），部署目录 `/home/wwp/equipops-ai`，Compose 项目名 `equipops-ai`，`HTTP_PORT=18080`，入口 `http://192.168.216.128:18080`。
- 对外只发布 Nginx HTTP 端口；MySQL、Mosquitto、backend、simulator、agent 仅在 Compose 内网；Prometheus/Alertmanager/Grafana 只绑定宿主机 `127.0.0.1`。
- 非范围：生产 HTTPS/WSS 证书、跨主机高可用、多实例 WebSocket、Kubernetes、真实 PLC/SCADA、镜像 digest 固定、MQTT 认证/TLS、外部告警通知。

## 2. 容器清单

Compose 共 11 个服务：9 个常驻 + 2 个一次性任务（`seed`、`rag-index`）。

| 服务 | 镜像 | 端口 | 职责 | 健康检查 | 内存上限 |
|---|---|---|---|---|---:|
| `frontend` | 构建 `node:22-alpine`，运行 `nginx:1.27-alpine` | 宿主 `${HTTP_PORT:-80}:80` | 同源静态资源、`/api` 反代（透传 Cookie/CSRF/Actor）、`/ws` 升级（Cookie/Origin/外部 host:port）、SPA 回退、安全头、无 query 日志、`/actuator/**` 404 | `wget /` | 64 MB |
| `backend` | 构建 `maven:3.9-eclipse-temurin-21`，运行 `eclipse-temurin:21-jre-noble` | 内网 `8080` | Spring Boot：REST、MySQL 服务端会话 Cookie + Header-only CSRF、Flyway、MQTT/WebSocket、AI 编排与幂等/审计 | `/actuator/health=UP` | 640 MB |
| `mysql` | `mysql:8.4` | 内网 `3306` | 业务库（Flyway V0–V13，28 表，V12 新增 `user_session`、V13 增加 `safety_permit` 可空有效期列与成对 CHECK），命名卷持久化 | `mysqladmin ping` | 768 MB |
| `mosquitto` | `eclipse-mosquitto:2` | 内网 `1883` | MQTT broker（演示匿名明文，不持久化） | `mosquitto_pub` 探针 | 64 MB |
| `simulator` | 构建 `python:3.12-alpine` | 无 | 模拟空压机周期上报遥测 | 无 | 64 MB |
| `seed` | 复用 backend 镜像 | 无 | 一次性幂等种子：3 车间、4 账号、12 设备、2 备件、0 工单 | 退出码 0 | 256 MB 短暂 |
| `rag-index` | 复用 `equipops-agent:local` | 无 | 一次性建 SQLite 索引与 allowlist 到 `equipops-rag-data` | 退出码 0 | 256 MB 短暂 |
| `agent` | 构建 `python:3.12-alpine` | 内网 `8000` | FastAPI：`/health`、`/metrics`、内部 `POST /advise`（含充分性裁判与生成降级） | `/health` | 256 MB |
| `prometheus` | `prom/prometheus:v2.54.1` | `127.0.0.1:${PROMETHEUS_PORT:-19090}:9090` | 抓取 backend/agent、9 条告警规则、15d 保留 | `/-/healthy` | 384 MB |
| `alertmanager` | `prom/alertmanager:v0.27.0` | `127.0.0.1:${ALERTMANAGER_PORT:-19093}:9093` | 分组/去重/静默、`record-only` 记录，不接通知 | `/-/healthy` | 64 MB |
| `grafana` | `grafana/grafana:11.2.2` | `127.0.0.1:${GRAFANA_PORT:-13000}:3000` | provisioning 数据源 + Overview（13 面板）/AI Diagnostics（11 面板） | `/api/health` | 256 MB |

9 个常驻服务内存上限合计 2560 MB；一次性任务退出后释放。

## 3. 启动顺序

1. `mysql`、`mosquitto` healthy 后启动 `backend`；`backend` 不等 `rag-index`（allowlist 缺失时 AI fail-closed，核心业务不受影响；若 backend 早于 allowlist 启动，可重启 backend 一次加载 allowlist）。
2. `backend` 启动时执行 Flyway `V0`–`V13`（V13 只给 `safety_permit` 增加可空有效期列与成对 CHECK，仍为 28 张表），并连接 `tcp://mosquitto:1883` 订阅 `equipops/telemetry/+`。
3. `rag-index` 一次性建索引，退出码 0 后 `agent` 启动；`backend` healthy 后 `seed` 执行（重复 seed 不更新已有用户密码；仅当角色/车间/启用状态实际变化时吊销该用户全部会话，不踢未变账号）；`frontend` 与 `simulator` 等 `seed` 成功后再启动，避免登录失败与“设备不存在”遥测拒绝。
4. `prometheus` 等 `backend`/`agent` healthy；`alertmanager` 先行；`grafana` 等两者 healthy。监控三件套不在核心业务依赖链上。
5. `seed` 幂等：重复执行不更新已有用户密码、不重复写基础数据。`seed`/`rag-index` 失败时 `compose-up.sh` 打印日志并返回非零。

## 4. 配置矩阵（`.env`，模板 `.env.example`）

`.env` 不入库，权限 600；`scripts/compose-up.sh` 首次生成随机密钥，已有 `.env` 保留，旧文件缺 `GRAFANA_ADMIN_PASSWORD` 自动补齐；从旧 JWT 版本升级时自动删除退役的 `JWT_SECRET`/`JWT_SECRET_PREVIOUS`，并补齐缺失的显式 demo 会话配置（不覆盖用户值）；脚本固定使用 Compose 项目名 `equipops-ai`（与本文所有 `docker compose -p equipops-ai` 命令一致）；`HTTP_PORT` 非 80 且 `WS_ALLOWED_ORIGINS` 仍为默认值时打印提醒。

下表区分应用默认值、Compose 默认值与 `.env` 实际透传项：Compose 使用 `${VAR:-default}`，空值也会回退默认值；生产不能依赖“删除变量”获取安全默认，必须显式写入生产配置（包括非 `demo`/`dev` profile、Secure Cookie、`__Host-` Cookie 名与 HTTPS Origin）。

| 变量 | 默认/线上值 | 说明 |
|---|---|---|
| `HTTP_PORT` | 本地 80 / VM `18080` | 前端宿主机端口 |
| `MYSQL_DATABASE` / `MYSQL_USER` / `MYSQL_PASSWORD` / `MYSQL_ROOT_PASSWORD` | `equipops` / `equipops` / 随机 | MySQL 库与账号 |
| `SPRING_PROFILES_ACTIVE` | Compose/`.env` 默认 `demo`（可覆盖） | 显式 profile；生产必须显式设为非 `demo`/`dev` 值并启用 HTTPS 与生产 Cookie 校验；仅删除该变量会回退到 Compose 默认 `demo` |
| `SESSION_COOKIE_NAME` / `CSRF_COOKIE_NAME` | Compose/`.env` 默认 `equipops_session` / `XSRF-TOKEN`；生产必须显式设为 `__Host-equipops_session` / `__Host-XSRF-TOKEN` | 会话与 CSRF Cookie 名；生产名强制 `__Host-` 约束（Secure、Path=/、无 Domain） |
| `SESSION_COOKIE_SECURE` | 应用默认 `true`；Compose/`.env` 默认 `false`；生产必须显式设 `true` | 生产强制 `Secure` 且无 `Domain`、`Path=/`；仅 `demo`/`dev` 可关闭。注意 Compose 演示栈覆盖为 `false`，生产仅删 `.env` 项会回退为 `false` |
| `WS_ALLOWED_ORIGINS` | Compose/`.env` 默认 `http://127.0.0.1,http://localhost`（非 80 端口需含 `:${HTTP_PORT}`）；VM 全量 E2E 需含 `http://127.0.0.1:18080,http://localhost:18080`；生产 `https://<host>` | WebSocket 握手精确 Origin 白名单，逗号分隔 `scheme://host[:port]`；生产禁止通配符 |
| `VITE_XSRF_COOKIE_NAME` / `VITE_XSRF_HEADER_NAME` | Compose/`.env` 默认 `XSRF-TOKEN` / `X-XSRF-TOKEN`；生产 `__Host-XSRF-TOKEN` / `X-XSRF-TOKEN` | 前端构建期注入的 CSRF Cookie/Header 名，须与后端配置一致；修改后需重建 `frontend` 镜像 |
| 可选会话调参（应用参数） | `SESSION_IDLE_TIMEOUT=PT30M`、`SESSION_ABSOLUTE_TIMEOUT=PT12H`、`SESSION_TOUCH_THROTTLE=PT60S`、`SESSION_CLEANUP_RETENTION=P7D`、`SESSION_CLEANUP_BATCH_SIZE=500`、`SESSION_CLEANUP_INTERVAL=PT1H` | 默认值见 `application.yml`；这些项未列入 `.env.example` 且 Compose 当前未透传，应用直启可用，容器部署需额外 Compose override |
| `DEMO_PASSWORD` | 随机字母+数字 | 4 个演示账号初始密码（`operator1`/`technician1`/`supervisor1`/`storekeeper1`） |
| `ALARM_API_KEY`（可选 `ALARM_API_KEY_PREVIOUS`） | 随机 | 告警接入 `X-Alarm-Key` |
| `AGENT_INTERNAL_TOKEN` | 随机 ≥32 字节 | Java→Python `/advise` 的 `X-Internal-Token` |
| `MQTT_ENABLED` / `MQTT_BROKER_URL` | Compose 固定 `true` / `tcp://mosquitto:1883` | `.env.example` 本地默认 `false` / `tcp://127.0.0.1:1883` |
| `MQTT_CLIENT_ID` / `MQTT_TOPIC` / `MQTT_QOS` | `equipops-backend` / `equipops/telemetry/+` / 1 | MQTT 订阅 |
| `TELEMETRY_*` | 见 `.env.example` | 阈值/滞回/离线判定（默认 `100/95`、`0.55/0.65`、`7.1/6.0`、`PT30S`） |
| `SIMULATOR_DEVICE` / `SIMULATOR_SCENARIO` / `SIMULATOR_INTERVAL_SECONDS` | `CP-01-001` / `normal` / 3 | 模拟器场景：`normal`、`cycle`、`overheat`、`low-pressure`、`vibration` |
| `RAG_ALLOWLIST_FILE` | `/data/rag/allowlist.json` | Java 读取 allowlist 的容器路径；Python 用 `RAG_ALLOWLIST_PATH` 同文件 |
| `LLM_API_BASE` / `LLM_API_KEY` / `LLM_MODEL` | 留空（VM 真实 Key 只在 `.env`）/ VM `qwen3.8-flash` | 生成主模型；`LLM_MODEL` 无代码默认值；不配 Key 时模型调用 0、仅本地检索 |
| `LLM_GENERATION_FALLBACK_MODEL` | Compose/`.env` 默认 `qwen3.7-flash`（空值也回退默认）；应用直启留空才关闭 | 生成端异常降级一次；Compose 要关闭需额外 override，不能只靠留空 |
| `LLM_JUDGE_MODEL` / `LLM_JUDGE_FALLBACK_MODEL` | 代码默认 `qwen3.8-flash` / `qwen3.7-flash`；Compose 同样传默认（空值回退默认）；应用直启将 `LLM_JUDGE_MODEL` 置空才关闭裁判 | 充分性裁判主/降级模型；Compose 要关闭裁判需额外 override，不能只靠留空 |
| `LLM_GENERATION_ENABLE_THINKING` / `LLM_JUDGE_ENABLE_THINKING` | `false` / `false` | 关闭 thinking |
| `LLM_TIMEOUT_SECONDS` / `LLM_GENERATION_TIMEOUT_SECONDS` / `LLM_JUDGE_TIMEOUT_SECONDS` | 30 / VM 45 / VM 30 | 单次超时；独立项留空继承兼容项 |
| `LLM_MAX_CONCURRENCY` / `MAX_INPUT_TOKENS` | 2 / 6000 | 并发与输入预算 |
| `ADVICE_TOTAL_BUDGET_MS` / `JAVA_FINISH_RESERVE_MS` | 90000 / 10000 | Java 端到端预算与收尾预留；Nginx `/advice` 读超时 130s |
| `GRAFANA_ADMIN_USER` / `GRAFANA_ADMIN_PASSWORD` | `admin` / 随机（必填） | Grafana 管理员；密码只在 `.env`，不回显 |
| `GRAFANA_PORT` / `PROMETHEUS_PORT` / `ALERTMANAGER_PORT` | 13000 / 19090 / 19093 | 仅宿主 `127.0.0.1` 绑定 |

- Compose 给后端设置 `SERVER_FORWARD_HEADERS_STRATEGY=native`，只信任内网 Nginx 覆写的 `X-Forwarded-For`，登录限流/审计才能取真实客户端 IP；本地直连开发不信任转发头。Nginx 的 `/api`、`/ws` 反代保留 `Cookie`/`Set-Cookie`/`Origin`/`X-XSRF-TOKEN`/`X-EquipOps-Actor-Id`/`Upgrade`/`Connection` 与外部 `Host`；生产 TLS 示例见 `frontend/nginx.prod.conf.example`（演示 `frontend/nginx.conf` 仅用于 HTTP 演示栈，生产禁止直接复用）。
- 登录/登出 Cookie 为 `HttpOnly` 会话 + JS 可读 CSRF Cookie；前端容器构建期接收 `VITE_XSRF_COOKIE_NAME`/`VITE_XSRF_HEADER_NAME`，不从 Vite production 模式推断 HTTPS；同一主机不混跑生产与演示 Cookie。
- Dockerfile 固定 `MAVEN_OPTS=-Djava.net.preferIPv4Stack=true`；backend 镜像包含 `java.security.properties`（`networkaddress.cache.ttl=0`、`negative.ttl=0`），并通过 `-Djava.security.properties` 启用，避免 agent 重启后 DNS 缓存导致连接失败。

## 5. 日常操作

```bash
# 首次或改代码后（VM 上执行）：生成 .env（如不存在）→ 校验 → up -d --build → 等待 backend 健康与 seed 成功
cd /home/wwp/equipops-ai
bash scripts/compose-up.sh

# 手动方式（已有 .env）
docker compose -p equipops-ai up -d --build
docker compose -p equipops-ai ps
docker compose -p equipops-ai logs -f backend seed simulator

# 只重建单个服务（例如改了后端/前端）
docker compose -p equipops-ai up -d --build backend
docker compose -p equipops-ai up -d --build frontend

# 停止（保留数据卷）/ 彻底重置演示库（清空卷后重新 seed，12 设备/2 备件/0 工单）
docker compose -p equipops-ai down
docker compose -p equipops-ai down -v --remove-orphans
docker compose -p equipops-ai up -d
```

- `down -v` 会清空 MySQL、RAG SQLite/allowlist、Prometheus/Alertmanager/Grafana 数据卷；演示库重置前如需保留数据请先在 VM 备份（例：`/home/wwp/equipops-ai/backups/*.sql`）。
- 重 seed 后扫码 token 会变化：在 MySQL 查询 `qr_token` 中 `status='active'` 的记录（E2E 用设备 1/4 token）。
- 查看密码（不要输出到公共日志）：VM `.env` 的 `DEMO_PASSWORD`、`GRAFANA_ADMIN_PASSWORD`。

## 6. 监控三件套访问

监控端口只绑定 VM `127.0.0.1`，本机通过 SSH 隧道访问。全量 Playwright E2E 还需转发前端入口 18080；VM `.env` 的 `WS_ALLOWED_ORIGINS` 须包含 `http://127.0.0.1:18080` 与 `http://localhost:18080`（`HTTP_PORT=18080` 时）：

```bash
ssh -N -o ExitOnForwardFailure=yes \
  -L 18080:127.0.0.1:18080 \
  -L 13000:127.0.0.1:13000 \
  -L 19090:127.0.0.1:19090 \
  -L 19093:127.0.0.1:19093 user-center-vm
```

仅访问监控看板可省略 `18080` 转发。

- Grafana `http://127.0.0.1:13000`（`admin` / `.env` 中 `GRAFANA_ADMIN_PASSWORD`）：自动加载 `equipops-overview`、`equipops-ai` 两个看板和 `Prometheus`/`Alertmanager` 两个 provisioning 数据源。
- Prometheus `http://127.0.0.1:19090`：targets 应含 `equipops-backend`、`equipops-agent`、`prometheus` 且 `UP`；规则 9 条。
- Alertmanager `http://127.0.0.1:19093`：Status 页 receiver 为 `record-only`；不发送外部通知。
- 验证后关闭隧道：仅停止带 `13000:127.0.0.1:13000` 转发参数的本地 `ssh` 进程。

## 7. 验收检查清单

1. 干净重建后 `docker compose -p equipops-ai ps`：9 常驻 healthy/running，`seed`/`rag-index` Exited 0。
2. `curl -I http://<host>:18080/` 返回 200 与安全头；`/dashboard` SPA 回退 200；`/actuator/health` 经 Nginx 404；未登录业务 API 401 且 `GET /api/auth/me` 下发 CSRF Cookie；经 Nginx 登录成功（响应 `Set-Cookie` 含会话与 CSRF Cookie，body 仅 `user`）、响应无 `JSESSIONID`；业务写带 `X-XSRF-TOKEN` 与 `X-EquipOps-Actor-Id`；登出 204 并清 Cookie。
3. 模拟遥测落库并驱动 `/ws/telemetry`（同源会话 Cookie + 精确 `Origin`，无 `?token=`）；`overheat` 场景触发告警→工单→恢复后活跃告警归零（WebSocket 日志不记录凭证/查询串）。
4. `bash scripts/compose-up.sh` 幂等重启后账号与数据保留；`docker stats --no-stream` 各容器低于内存上限。
5. Prometheus targets UP、规则 9 条、`promtool check config/rules` 与 `amtool check-config` 通过；Grafana 两个看板可读；真实 `/advice` 的 `X-Trace-Id` 可在 Java/Python 日志与 `audit_log` 关联。
6. 自动化验收结果统一记录在 [status.md](status.md) §2（含最近一次 E2E 结果及未复跑项）；部署验收同时运行 `node tooling/context-check/check.mjs`、`node tooling/contract-check/check.mjs`、文档链接检查与 OpenAPI lint。

## 8. 常见问题

- **`seed`/`rag-index` 非零**：`docker compose -p equipops-ai logs seed` 或 `logs rag-index`；`rag-index` 依赖语料文件原始字节与 LF 换行，`file_hash` 不匹配会导致失败，重建时禁止转换换行。
- **Prometheus 解析错误 `invalid metric type "info"`**：Spring Boot 4 在 OpenMetrics 协商下输出类型不被 Prometheus 2.54 接受；`prometheus.yml` 已将 backend job 固定为 `scrape_protocols: [PrometheusText0.0.4]`，修改配置后执行 `/-/reload` 或重启 prometheus。
- **AI 返回不可用但核心业务正常**：检查 `agent` health、allowlist 文件存在与可读（UID 10001）、`AGENT_INTERNAL_TOKEN`、`.env` 的 `LLM_API_BASE/KEY`；allowlist 缺失时 backend 需重启一次重新加载；`GET /health` 会展示 `model_configured`、`sufficiency_judge_configured`、`generation_fallback_configured`、`index_ready`、`allowlist_ready`。
- **扫码页/移动报修权限问题**：扫码开放工单按当前用户角色过滤（现统一为共享 `WorkOrderAccessPolicy`）；操作工手工报修只展示本车间设备（与后端 `requireEquipmentScope` 同口径）。
- **登录 429**：同一用户名+IP 每 60s 最多 10 次（`AUTH_RATE_LIMITED`）；单账号连续错 5 次后第 6 次起锁定 15 分钟（`AUTH_ACCOUNT_LOCKED`）。E2E 的 API 登录按角色维护独立 Cookie 罐并缓存。
- **清理旧栈**：旧项目名 `equipops-compose` 如仍存在，先 `docker compose -p equipops-compose down --remove-orphans`（保留卷），再操作 `equipops-ai`。

## 9. 边界

演示栈为 HTTP 明文、内网匿名 MQTT、单实例 WebSocket；演示 `nginx.conf` 不包含 TLS，生产需按 `frontend/nginx.prod.conf.example` 提供 TLS/WSS 证书入口并设置生产 Cookie/Origin 配置；未做 MQTT 认证/ACL、镜像 digest 固定、多实例会话共享、备份自动化与外部告警通知。历史部署验收数据与交付证据见归档文档。

## 10. 本机与 VM 开发环境

> 从根 `AGENTS.md` 迁入的运行手册（2026-12-27 文档重构）。只记录环境操作，不复制测试/契约基线；基线统一见 [status.md](status.md)。

### 本机工具路径（Windows / PowerShell）

- 仓库：`D:\AIProject\EquipOps`；主分支 `main`，v10 重构工作分支 `refactor/wp1-mybatis-compat`；远端 `origin=https://github.com/wuwwp/EquipOps.git`。
- Node/npm：`D:\nodejs\node.exe`、`D:\nodejs\npm.cmd`；前端命令前可设置 `$env:Path='D:\nodejs;' + $env:Path`。
- Git：`D:\Git\cmd\git.exe`；如本机代理已开启，推送可加 `-c http.proxy=http://127.0.0.1:7890`。
- SSH：`ssh user-center-vm`（`192.168.216.128`，用户 `wwp`，密钥 `~/.ssh/id_ed25519`）。
- 本机无 Docker/MySQL；涉及 MySQL 语义的测试用 VM。不要用代理环境列表里的 Linux 云主机 `vm` 代替 `user-center-vm`。

### VM 全套执行环境与临时验收目录

- VM 有完整工具链：JDK `/opt/jdk-21`、Maven `/opt/maven/bin/mvn`、Node `/opt/node22`、Docker 29.9（可直接跑 Testcontainers MySQL 8.4 后端全量测试）；无 `unzip`，可用 `python3 -m zipfile -e`。
- 临时验收目录示例 `/tmp/equipops-wp`（或 `/tmp/equipops-old`）：`cd /tmp/equipops-wp/backend && JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn test`。
- 不要覆盖 VM 演示仓库 `/home/wwp/equipops-ai` 的 `.env`、`backups/` 与语料原始字节；保留语料原始字节与 LF 换行，否则 `rag-index` 会报 `file_hash mismatch`。

### VM 演示栈（`/home/wwp/equipops-ai`，Compose 项目 `-p equipops-ai`）

- 入口 `http://192.168.216.128:18080`（`HTTP_PORT=18080`）；9 个常驻服务 `mysql`/`mosquitto`/`backend`/`agent`/`frontend`/`simulator`/`prometheus`/`alertmanager`/`grafana`，加一次性 `seed`/`rag-index` 任务。
- 监控端口只绑定 `127.0.0.1`（Prometheus 13000 / Alertmanager 19090 / Grafana 19093）。
- `.env` 只在 VM（权限 600，不入库）：包含演示密码、`GRAFANA_ADMIN_PASSWORD`、模型 Key 与模型配置（生成/裁判、降级模型与超时以 VM `.env` 为准）。凭据只从 VM `.env` 读取，不写入仓库或回复正文。
- 同步源码到 VM 时排除 `.git`、`.scratch`、`backend/target`、`frontend/node_modules`、`frontend/dist`、`frontend/test-results`；不要覆盖 `.env`、`backups/` 与语料原始字节。
- 重建：改 `agent` 后 `docker compose -p equipops-ai build rag-index && docker compose -p equipops-ai up -d --no-build agent`；改后端/前端分别 `up -d --build backend` / `up -d --build frontend`。
- 重置演示库（清空卷）：`docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d`；重置后需重查 `qr_token` active token。备份放 `/home/wwp/equipops-ai/backups/`。
- 监控隧道：`ssh -N -o ExitOnForwardFailure=yes -L 13000:127.0.0.1:13000 -L 19090:127.0.0.1:19090 -L 19093:127.0.0.1:19093 user-center-vm`；验证后只关闭带该转发参数的 ssh 进程。
- 部署/配置完整表见本文 §2–§9。

### 演示账号与登录约束

- 账号：`operator1`（操作工）、`technician1`（维修工）、`supervisor1`（维修主管）、`storekeeper1`（备件员）；密码取 VM `.env` 的 `DEMO_PASSWORD`。
- 登录限流：用户名+IP 每 60 秒最多 10 次；连续 5 次失败后第 6 次起锁定 15 分钟（429 `AUTH_ACCOUNT_LOCKED`）；反复失败会触发 429，测试不要故意输错密码。

### 前端与 E2E 运行提示

- 前端目录 `frontend`：`npm run typecheck`、`npm run test`、`npm run build`、`npm run test:e2e`；E2E 矩阵见 [testing.md](testing.md) §2，最近一次结果见 [status.md](status.md)。
- 全量 E2E 前在 VM 重建干净库，并按 `docs/testing.md` §2 设置 `E2E_BASE_URL`、`E2E_DEMO_PASSWORD`、`E2E_SCAN_TOKEN`、`E2E_SCAN_TOKEN_OPEN`、`PROMETHEUS_E2E_URL`、`ALERTMANAGER_E2E_URL`、`GRAFANA_E2E_URL`、`GRAFANA_ADMIN_PASSWORD`；监控 UI 与真实 AI 诊断用例需监控栈与模型已配置。

## 11. 公网演示部署（腾讯云轻量，备案期间）

- 主机与目录：腾讯云轻量广州（Ubuntu 24.04，2C/3.6GB），部署目录 `/opt/equipops`，Compose 项目 `equipops-ai`；系统 Nginx 接管 80/443，`/api`、`/ws` 反代到 `127.0.0.1:18081`，其余反代前端容器 `127.0.0.1:18080`；监控三件套仅绑定 `127.0.0.1`。
- **当前公网访问已关闭（2026-12-27）**：备案期间已在腾讯云轻量防火墙关闭 80/443 入站，公网访问 `http://175.178.245.44/` 实测连接超时，不可作为在线 Demo 链接；服务器上的 Nginx 与 Compose 栈保持原配置，仅服务器本机/SSH 隧道可自测。云防火墙规则在腾讯云控制台，不在服务器系统内，SSH 无法修改；恢复公网访问必须由维护者在控制台重新放行 80/443。
- 域名与作品集：`wuwwp.cn` / `www.wuwwp.cn` 的 DNS 解析与 TrustAsia DV 证书已配好，但域名在中国大陆服务器且正在 ICP 备案，腾讯云未备案拦截会阻断域名访问（HTTP 302 到 `webblock.html`、HTTPS 握手被重置）。备案通过后 `https://wuwwp.cn` 根站只提供只读静态个人作品集（源文件 `portfolio/`，含 EquipOps 项目页与运行截图；不放登录、表单、IP 或 Demo 入口），真实 EquipOps 交互系统不公开挂出，需要实机演示时由维护者临时私发并限时开启；**域名备案通过且维护者明确确认前不使用域名、不开放公网**。
- 当前公网栈采用 `SPRING_PROFILES_ACTIVE=demo`（Cookie `equipops_session` / `XSRF-TOKEN`、`SESSION_COOKIE_SECURE=false`）以支持 IP HTTP 访问；备案通过后如切回生产安全配置：非 `demo`/`dev` profile、`__Host-equipops_session`、`__Host-XSRF-TOKEN`、`SESSION_COOKIE_SECURE=true`、`WS_ALLOWED_ORIGINS` 仅保留 HTTPS 域名，并用对应 `VITE_XSRF_COOKIE_NAME` 重建前端镜像。
- 服务器 `.env` 仅在服务器维护（权限 600，不入库）；演示密码取服务器 `.env` 的 `DEMO_PASSWORD`；`LLM_API_KEY` 当前留空，AI 诊断按设计降级为本地检索。
