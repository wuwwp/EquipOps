# EquipOps 部署设计（Docker Compose 一键演示栈）

> **归档快照（不随代码更新）**：本文为历史设计/报告，仅用于追溯；当前实现口径见 [docs/INDEX.md](../../INDEX.md) 中的现行文档。


> 状态：已实施并通过 VM 真实 Docker Compose 验收（2026-12-23）；第三阶段新增只读 AI 服务 `rag-index`（一次性建库，写命名卷 `equipops-rag-data`）与 `agent`（FastAPI :8000，仅内网，读同一卷的 SQLite 与 allowlist），backend 只读挂载 allowlist，Nginx 为 `/api/work-orders/{id}/advice` 单独配置 130s 读超时；2026-12-25 新增可观测性三件套 `prometheus`/`alertmanager`/`grafana`（仅宿主回环端口，告警 record-only）。**当前 VM 实际部署（2026-12-25 更新）**：`/home/wwp/equipops-ai`、项目名 `equipops-ai`、`HTTP_PORT=18080`，Flyway 已迁移至 V11；V10/V11、生成前充分性裁判、生成模型 `qwen3.8-flash` 与生成端异常降级 `qwen3.7-flash` 已部署并完成真实复验（详见 §11、[裁判设计](../reports/ai-sufficiency-judge-design-2026-12-24.md) §33–§39）。
> 范围：单机 Docker Compose 一键启动完整演示栈：Nginx 前端、Java 后端、MySQL 8.4、Mosquitto、模拟空压机、幂等种子（一次性），第三阶段 `rag-index`（一次性）与 `agent`（只读 AI 服务），以及可观测性三件套 `prometheus`、`alertmanager`、`grafana`（仅宿主回环端口）。
> 非范围：生产 HTTPS 证书签发、跨主机高可用、多实例 WebSocket、Kubernetes、真实 PLC/SCADA；本栈定位本地 / 内网演示与面试现场演示。

## 1. 目标与边界

- 一条命令从干净仓库启动完整系统：`bash scripts/compose-up.sh`（内部执行 `docker compose up -d --build`，首次自动生成不提交的 `.env` 强随机密钥与演示密码）。
- 前置条件：Linux 主机（2C4G 及以上）安装 Docker Engine 与 Compose v2（需支持 `depends_on.condition: service_completed_successfully`）；首次生成 `.env` 需要 `openssl`；构建镜像需可拉取 Docker Hub 或配置镜像加速。
- 启动完成后浏览器访问 `http://<主机>:${HTTP_PORT:-80}`，即可用四个演示账号登录并看到模拟空压机遥测实时大屏。
- 仅对外发布 Nginx 的 HTTP 端口；MySQL、Mosquitto、后端、模拟器、agent 只在 Compose 内部网络可达，避免数据库与匿名 MQTT 暴露；Prometheus、Alertmanager、Grafana 只绑定宿主机 `127.0.0.1`（默认 19090/19093/13000），通过 SSH 隧道访问，不改变对外入口。
- 边界：演示栈默认 HTTP 明文且 MQTT 匿名明文，仅用于本地 / 内网；生产必须补 HTTPS/WSS、MQTT 认证与 TLS、密钥管理与镜像 digest 固定，不在本次范围。

## 2. 部署拓扑

```text
浏览器（PC / 手机）
        │  HTTP :${HTTP_PORT:-80}（同源 /、/api、/ws）
        ▼
┌──────────────────────────────┐
│ frontend（Nginx 1.27-alpine） │
│ 静态资源 + /api 反代 + /ws 升级 │
└───────────────┬──────────────┘
                │ compose 内网 :8080
                ▼
┌──────────────────────────────┐        ┌──────────────────────────────┐
│ backend（Java 21 / Spring）   │◀──────▶│ mysql（MySQL 8.4）           │
│ Flyway V1–V11 / MQTT / WS     │        │ 命名卷 equipops-mysql-data   │
└───────────────┬──────────────┘        └──────────────────────────────┘
                │ MQTT tcp://mosquitto:1883
                ▼
        ┌──────────────────┐        ┌──────────────────────────────┐
        │ mosquitto:2       │◀───────│ simulator（Python 3.12）      │
        │ 内网 1883，匿名演示 │        │ 模拟空压机 MQTT QoS1 周期上报  │
        └──────────────────┘        └──────────────────────────────┘
```

> 第三阶段增量：`rag-index`（一次性，写 `equipops-rag-data` 命名卷）→ `agent`（内网 :8000，读 SQLite/allowlist）；`backend` 只读挂载 allowlist，Nginx 为 advice 单独配置 130s 读超时。详见 §11。
>
> 可观测性增量（2026-12-25）：Prometheus 抓取 `backend:8080/actuator/prometheus` 与 `agent:8000/metrics`，加载 9 条告警规则并发送 Alertmanager（record-only）；Grafana 通过 provisioning 自动加载 Prometheus/Alertmanager 数据源与 Overview/AI Diagnostics 看板；全部配置位于 `observability/`，详见 [observability.md](../../observability.md)。

## 3. 容器清单与职责

| 服务 | 镜像 | 端口 | 职责 | 健康检查 | 内存上限 |
|---|---|---|---|---|---|
| `frontend` | 构建 `node:22-alpine`，运行 `nginx:1.27-alpine` | 发布 `${HTTP_PORT:-80}:80` | 提供前端静态资源；`/api` 反代后端；`/ws` WebSocket 升级；history 回退；安全响应头 | `wget /` | 64 MB |
| `backend` | 构建 `maven:3.9-eclipse-temurin-21`，运行 `eclipse-temurin:21-jre` | 仅内网 8080 | Spring Boot 单体；Flyway 迁移；MQTT 订阅；WebSocket 推送 | 请求 `/actuator/health` 判断 `UP` | 640 MB |
| `seed` | 复用 backend 镜像 | 无 | 一次性幂等种子（`SeedApplication`），创建演示账号与基础数据 | 退出码 0 | 256 MB（短暂） |
| `mysql` | `mysql:8.4` | 仅内网 3306 | 业务数据库；命名卷持久化；不发布宿主端口 | `mysqladmin ping` | 768 MB |
| `mosquitto` | `eclipse-mosquitto:2` | 仅内网 1883 | MQTT broker，匿名明文演示配置；不持久化消息 | `mosquitto_pub` 发布探针 | 64 MB |
| `simulator` | `python:3.12-alpine` | 无 | 运行 `equipops_simulator.py`，默认 `normal` 场景周期上报 | 无 | 64 MB |
| `rag-index` | 复用 `equipops-agent:local`（`agent/Dockerfile`） | 无 | 一次性构建 SQLite 索引与 allowlist 到 `equipops-rag-data`，`chmod 0644`；退出码 0 | 退出码 0 | 256 MB（短暂） |
| `agent` | 构建 `python:3.12-alpine` | 仅内网 8000 | FastAPI `/health`、`/metrics` 与内部 `POST /advise`；只读挂载 `equipops-rag-data`；生成前充分性裁判 | 请求 `/health` | 256 MB |
| `prometheus` | `prom/prometheus:v2.54.1` | `127.0.0.1:${PROMETHEUS_PORT:-19090}:9090` | 抓取后端与 Agent 指标、评估 9 条告警规则、转发 Alertmanager；15d 保留 | `wget /-/healthy` | 384 MB |
| `alertmanager` | `prom/alertmanager:v0.27.0` | `127.0.0.1:${ALERTMANAGER_PORT:-19093}:9093` | 告警分组/去重/静默与 record-only 页面记录；不接外部通知 | `wget /-/healthy` | 64 MB |
| `grafana` | `grafana/grafana:11.2.2` | `127.0.0.1:${GRAFANA_PORT:-13000}:3000` | 预置 Prometheus/Alertmanager 数据源与两个只读看板 | `wget /api/health` | 256 MB |

九常驻服务（`frontend`/`backend`/`mysql`/`mosquitto`/`simulator`/`agent`/`prometheus`/`alertmanager`/`grafana`，不含两个一次性任务）合计内存上限 2560 MB（原六常驻 1856 MB + 监控 704 MB）；一次性 `seed`/`rag-index` 各 256 MB 上限且退出后释放；部署验收实测六常驻约 800 MiB（见 §11），监控三件套另计。

## 4. 启动顺序与初始化

1. `mysql`、`mosquitto` 各自健康后，`backend` 启动；`backend` 不依赖 `rag-index` 成功（allowlist 缺失时 AI 调用 fail-closed，核心业务不受影响；若 backend 早于 allowlist 启动可按需重启一次以加载 allowlist）。等待期间不对外提供前端服务。
2. `backend` 启动时执行 Flyway `V1–V11`，并连接 `tcp://mosquitto:1883` 订阅 `equipops/telemetry/+`。
3. `rag-index` 作为一次性任务构建索引，退出码 0 后 `agent` 启动（`depends_on: service_completed_successfully`）；`backend` 健康后 `seed` 执行幂等种子，`frontend` 与 `simulator` 等待 `seed` 成功退出后启动，避免种子完成前登录失败或首条遥测因“设备不存在”被拒；随后 `simulator` 开始按 `SIMULATOR_INTERVAL_SECONDS` 上报模拟遥测。
4. `seed` 使用与后端相同的数据库账号，密码来自 `.env`；重复执行不会更新已有用户密码，不重复写入业务基础数据。
5. `seed` 或 `rag-index` 失败时：`frontend`/`simulator` 或 `agent` 不会启动；`compose-up.sh` 检测到非零退出码后打印日志并返回失败。核心工单功能在 `rag-index` 失败时仍可通过 backend 使用。
6. 可观测性：`prometheus` 等待 `backend`/`agent` healthy 后启动，`alertmanager` 先行就绪，`grafana` 等待 Prometheus/Alertmanager healthy 后启动；监控三件套不在核心业务依赖链上，监控故障不影响前端与工单业务。

## 5. 配置矩阵

`.env` 不入库，模板为 `.env.example`；`scripts/compose-up.sh` 首次运行用 `openssl rand` 生成强随机值并打印演示密码。

| 变量 | 默认 / 生成 | 用途 |
|---|---|---|
| `HTTP_PORT` | `80` | 前端宿主机发布端口 |
| `MYSQL_DATABASE` / `MYSQL_USER` | `equipops` / `equipops` | 数据库与业务账号 |
| `MYSQL_PASSWORD` / `MYSQL_ROOT_PASSWORD` | 脚本生成随机值 | MySQL 业务账号与 root 密码 |
| `JWT_SECRET` | 脚本生成 ≥ 32 字节 | JWT HS256 签名 |
| `DEMO_PASSWORD` | 脚本生成（含字母与数字） | 四个演示账号初始密码 |
| `ALARM_API_KEY` | 脚本生成 | 告警接入 `X-Alarm-Key` |
| `AGENT_INTERNAL_TOKEN` | 脚本生成 | Java 调用 Python `/advise` 的 `X-Internal-Token` 共享密钥（≥32 字节） |
| `MQTT_ENABLED` / `MQTT_BROKER_URL` | Compose 固定 `true` / `tcp://mosquitto:1883` | Compose 内开启 MQTT 订阅；`.env.example` 保留本地非 Compose 默认 `false` / `tcp://127.0.0.1:1883` |
| `MQTT_CLIENT_ID` | `equipops-backend` | MQTT 客户端 ID |
| `TELEMETRY_*` | 与 `application.yml` 默认值一致 | 阈值、滞回与离线判定 |
| `SIMULATOR_SCENARIO` | `normal` | 模拟器场景：`normal` / `cycle` / `overheat` 等 |
| `SIMULATOR_INTERVAL_SECONDS` | `3` | 模拟遥测上报间隔 |
| `LLM_API_BASE` / `LLM_API_KEY` / `LLM_MODEL` | 留空；VM `.env` 配置（`LLM_MODEL=qwen3.8-flash`，Key 不入库） | 生成模型调用；`LLM_MODEL` 无代码默认值 |
| `LLM_GENERATION_FALLBACK_MODEL` | 空（`.env.example`/Compose 推荐 `qwen3.7-flash`） | 生成端降级模型；仅 timeout/connection/429/5xx 时降级一次，留空关闭 |
| `LLM_JUDGE_MODEL` / `LLM_JUDGE_FALLBACK_MODEL` | `qwen3.8-flash` / `qwen3.7-flash` | 生成前充分性裁判主/降级模型；`LLM_JUDGE_MODEL` 留空关闭裁判 |
| `LLM_GENERATION_ENABLE_THINKING` / `LLM_JUDGE_ENABLE_THINKING` | `false` / `false` | 生成/裁判关闭 thinking |
| `LLM_TIMEOUT_SECONDS` / `LLM_GENERATION_TIMEOUT_SECONDS` / `LLM_JUDGE_TIMEOUT_SECONDS` | `30` / 空（VM `45`）/ 空（VM `30`） | 单次超时；生成/裁判留空继承旧 `LLM_TIMEOUT_SECONDS` |
| `GRAFANA_ADMIN_USER` / `GRAFANA_ADMIN_PASSWORD` | `admin` / 脚本生成随机值（必填，旧 `.env` 自动补齐） | Grafana 管理员账号与密码；密码仅保存在 `.env`，不提交 |
| `GRAFANA_PORT` / `PROMETHEUS_PORT` / `ALERTMANAGER_PORT` | `13000` / `19090` / `19093` | 监控三件套宿主机回环端口（固定绑定 `127.0.0.1`） |

- 后端在 Compose 内额外设置 `SERVER_FORWARD_HEADERS_STRATEGY=native`，只信任 Compose 内网 Nginx 覆写后的 `X-Forwarded-For`，让登录限流与审计获取真实客户端 IP；本地不经 Nginx 的开发模式保持默认不信任转发头。
- 不把任何密钥写入镜像、仓库或前端构建产物。

## 6. 网络、反向代理与安全边界

- 仅 `frontend` 对外发布宿主端口；`backend`、`mysql`、`mosquitto`、`simulator`、`rag-index`、`agent` 不发布宿主端口（`agent` 仅内网 `agent:8000`），外部无法直连数据库、MQTT、后端或 AI 服务；`prometheus`、`alertmanager`、`grafana` 只发布 `127.0.0.1` 回环端口（SSH 隧道访问）。
- Nginx 同源提供静态资源与 `/api`、`/ws`，满足后端同源约束；`X-Forwarded-For` 用 `$remote_addr` 覆盖而非追加，后端只信任该内网代理。
- Nginx 访问日志使用不含查询串的格式，避免 WebSocket 握手 URL 中的 JWT 落入日志；`/actuator/**` 不对外暴露（Nginx 返回 404），`/actuator/prometheus` 仅 Spring Security 放行 GET 供 Compose 内网 Prometheus 抓取；Agent `/metrics` 仅内网 `agent:8000` 可达。
- 静态资源设置长缓存；`index.html` 不缓存；添加 `X-Content-Type-Options: nosniff`、`X-Frame-Options: DENY`、`Referrer-Policy: no-referrer` 与 CSP（允许同源脚本、样式、连接与 `ws/wss`）。
- 本演示栈的 HTTP 明文、匿名 MQTT、演示账号密码均不得直接用于公网或生产；生产加固项见 §1。

## 7. 数据卷与持久化

- `equipops-mysql-data`：命名卷挂载 MySQL 数据目录；`docker compose down` 保留，`docker compose down -v` 清空（文档明确警告会删除数据）。
- `equipops-rag-data`：命名卷由 `rag-index` 一次性构建 SQLite 索引与 allowlist；`agent` 只读挂载、`backend` 只读挂载 allowlist；`down` 保留，`down -v` 清空后需重跑 `rag-index`。
- `equipops-prometheus-data`：Prometheus TSDB（15d 保留，384M 内存限制）；`equipops-alertmanager-data`：Alertmanager 静默/通知日志状态；`equipops-grafana-data`：Grafana 内部数据库（provisioning 文件只读挂载，页面改动不落回仓库，`down -v` 可重置）。
- Mosquitto 使用 `simulator/mosquitto.conf`（`persistence false`），不落盘；模拟器数据由后端幂等落库。
- 只读挂载 `simulator/mosquitto.conf` 到 broker 配置目录；模拟器代码打入自建镜像。

## 8. 一键操作

```bash
# 首次或修改代码后：生成 .env（如不存在）、构建并启动，等待后端健康与种子成功
bash scripts/compose-up.sh

# 或手动准备 .env 后：
cp .env.example .env   # 填写强随机密钥与演示密码
docker compose up -d --build
docker compose ps

# 查看日志 / 停止
docker compose logs -f backend seed simulator
docker compose down         # 保留 MySQL 数据卷
docker compose down -v      # 同时删除数据卷（谨慎）
```

`compose-up.sh` 行为：
1. 若根目录无 `.env`，从 `.env.example` 生成 `.env`（随机密钥、随机 `DEMO_PASSWORD`、随机 `GRAFANA_ADMIN_PASSWORD`、`HTTP_PORT=80`、`SIMULATOR_*`；MQTT 连接由 `compose.yaml` 固定指向内网 `mosquitto:1883`），并 `chmod 600`；若已存在则保留不覆盖；旧 `.env` 缺少 `GRAFANA_ADMIN_PASSWORD` 时自动用 `openssl rand -hex 16` 追加。
2. 校验 `.env` 必填变量（含 `GRAFANA_ADMIN_PASSWORD`）且不含模板占位符。
3. 执行 `docker compose up -d --build`。
4. 轮询等待 `backend` 健康、`seed` 退出码为 0，超时失败时打印日志并返回非零。
5. 打印访问地址、四个演示账号与读取自 `.env` 的演示密码，以及 Grafana/Prometheus/Alertmanager 回环地址与端口。

## 9. 验收方案

- 从干净状态（`docker compose down -v`）执行 `bash scripts/compose-up.sh`，确认所有服务状态、`seed` 退出码 0、SQL 表结构与迁移版本符合预期。
- 冒烟：`GET /` 200 且返回前端入口；`GET /api/telemetry/latest` 经 Nginx 可访问需要鉴权；`POST /api/auth/login` 经 Nginx 登录成功；`GET /actuator/health` 经 Nginx 不暴露；响应头包含安全头。
- 实时链路：默认模拟器上报 `normal` 遥测后，MySQL 有遥测记录，WebSocket `/ws/telemetry?token=<JWT>` 收到 `snapshot` 与 `telemetry` 帧；将 `SIMULATOR_SCENARIO` 或命令切到 `overheat` 后触发告警与工单，恢复后告警流显示恢复且活跃告警归零。
- 持久化：`docker compose down` 后重新 `up`，遥测与账号保留。
- 资源：`docker stats --no-stream` 记录各容器内存，确认整栈运行态内存低于 2 GB。
- 可观测性：`promtool check config`/`check rules` 通过；Prometheus `/api/v1/targets` 中 `equipops-backend`/`equipops-agent` 均为 `UP`；Grafana 两个预置看板可读；Alertmanager 配置校验通过并可查看告警记录；真实 `/advise` 透传 `X-Trace-Id` 且 Java/Python 日志可关联。
- 兼容回归：后端全量测试、前端单测/类型检查/构建、E2E、契约与文档校验保持通过。

## 10. 实施记录

**验收环境（2026-12-23，VM）**：Ubuntu 24.04，3.8 GiB 内存，Docker 29.9.2，Docker Compose v5.6.1；x86_64。所有命令与结果均在真实 VM 上执行，不依赖本机模拟。

**已落地文件**：
- 根目录：`compose.yaml`（项目名 `equipops`，6 个服务、2 个轻量卷/网络定义、健康检查、内存上限与 `X-Forwarded-*` 配置）、`.env.example`（新增 `HTTP_PORT`、`SIMULATOR_*`）、`.gitattributes`（LF 规范）。
- 后端：`backend/Dockerfile`（`maven:3.9-eclipse-temurin-21` 构建，`eclipse-temurin:21-jre-noble` 运行，非 root UID 10001）、`backend/.dockerignore`。
- 前端：`frontend/Dockerfile`（`node:22-alpine` 构建，`nginx:1.27-alpine` 运行）、`frontend/.dockerignore`、`frontend/nginx.conf`（同源静态资源、`/api`、`/ws` 升级、动态解析 `backend`、SPA 回退、安全头、无查询串日志、`/actuator/**` 404）；`frontend/vite.config.ts` 新增构建插件移除 Vant 图标字体的外部 CDN 回退，仅保留内嵌 woff2，满足离线自包含与 CSP `font-src 'self' data:`。
- 模拟器：`simulator/Dockerfile`（`python:3.12-alpine`，非 root UID 10001）。
- 脚本：`scripts/compose-up.sh`（首次生成 `.env` 并 `chmod 600`、占位符校验、构建启动、轮询 backend 健康与 seed 退出码 0、打印访问地址和演示账号/密码；已有 `.env` 保留不覆盖）。

**验证结果**：
- **干净启动**：`docker compose down -v` 后执行 `bash scripts/compose-up.sh`，5 个常驻服务全部 healthy/running，`seed` 退出码 0；后端 Flyway 从空库升级至 V9 并连接 `tcp://mosquitto:1883`（Paho 订阅 `equipops/telemetry/+`）；backend 日志无 `ERROR` / `Exception` / `MQTT rejected`。
- **启动顺序修复**：首次验收发现 simulator 在 seed 前启动导致首条遥测因“设备不存在”被拒；将 `frontend` 与 `simulator` 的 `depends_on` 改为 `seed: service_completed_successfully` 后，从空卷重启不再出现拒绝日志。`seed` 重复执行验证幂等（users 保持 4，已有业务数据不变）。
- **Nginx 冒烟与安全**：`GET /` 200 且带 `X-Content-Type-Options: nosniff`、`X-Frame-Options: DENY`、`Referrer-Policy: no-referrer`、CSP；`GET /dashboard` 200（SPA 回退）；`GET /actuator/health` 经 Nginx 404；未登录 `GET /api/telemetry/latest` 401；经 Nginx 登录成功并访问遥测/设备接口；静态 `/assets/*` 返回 `Cache-Control: max-age=31536000`，`index.html` 返回 `no-cache`；仅 `frontend` 发布宿主 80 端口，其余服务不发布端口。
- **转发头与日志脱敏**：经 Nginx 使用 11 个不同伪造 `X-Forwarded-For` 尝试同一不存在账号登录，前 10 次 401、第 11 次 429（证明 Nginx 用 `$remote_addr` 覆盖且后端仅信任内网转发头，真实 IP 限流生效）；Nginx 访问日志中 `/ws/telemetry` 请求行无 `token=` 查询串，`grep -c "token="` 为 0。
- **实时链路与 Chrome 大屏**：Chrome Playwright 经 Nginx 访问 `http://127.0.0.1:18080`（SSH 隧道至 VM:80）登录 `supervisor1`，连接 `实时推送已连接`，选择 CP-01-001；通过 Compose 网络一次性运行模拟器容器 `overheat --count 6` 触发告警与 `WO-20261223-0001`，随后 `normal --count 5` 恢复到 `活跃告警 0 条`；告警流出现“告警触发 → 持续聚合 → 告警恢复”，`consoleErrors` 为空；直接 WS 探针经 Nginx 收到 `snapshot=1`、`telemetry=4`、`alarm=0`（normal 场景）。
- **持久化**：执行 `docker compose down`（保留命名卷）后重新运行 `bash scripts/compose-up.sh`，数据统计前后一致（users 4、遥测 46、alarm 事件 12、recovery 事件 2、告警周期 2/2 recovered、工单 1，Flyway V9），且 `.env` 保留（权限 600）。
- **容器化 E2E**：干净 `down -v` 后执行脚本启动，设置 `E2E_BASE_URL=http://127.0.0.1:18080` 对 Compose Nginx 入口运行 `frontend/e2e/core-flow.spec.ts`，3 个用例全部通过（49.2s）；最终数据为 users 4、遥测 25、工单 2、Flyway V9。
- **资源实测**：运行态 `docker stats --no-stream` 为 backend 225.8 MiB / 640 MiB、mysql 463.3 MiB / 768 MiB、mosquitto 2.73 MiB / 64 MiB、frontend 3.30 MiB / 64 MiB、simulator 9.24 MiB / 64 MiB，合计约 704 MiB，低于 1600 MiB 限制与 2 GB 设计上限。
- **兼容回归**：前端 Vitest 5 文件 27 用例通过、`vue-tsc --noEmit`、`vite build` 通过；本次未改 Java 代码，后端基线保持 413 用例（VM 真实 MySQL 8.4 全量 413/0/0/0）；契约/文档校验与提交前检查见最终提交记录。
- **实际基础镜像摘要（VM 拉取）**：`mysql:8.4` sha256:a0225d1e…、`eclipse-mosquitto:2` sha256:fa12172a…、`eclipse-temurin:21-jre-noble` sha256:24993b03…、`maven:3.9-eclipse-temurin-21` sha256:99e61abc…、`node:22-alpine` sha256:83d923b3…、`nginx:1.27-alpine` sha256:65645c7b…、`python:3.12-alpine` sha256:3ed2b2d6…。Compose 当前按 tag 消费；生产/验收按 digest 固定仍为后续加固项。

**未解决边界**：演示栈仍为 HTTP 明文、内网匿名 MQTT、单实例 WebSocket；未做 TLS/WSS 终止、MQTT 认证与 ACL、镜像 digest 固定、多实例会话共享；这些不阻塞本地/内网演示与面试演示。

## 11. 第三阶段只读 AI 服务部署与实施记录（2026-12-23，VM）

**增量拓扑**：
- `agent`：独立 Python 3.12 + FastAPI 容器（非 root UID 10001，仅 Compose 内网 `:8000`，不发布宿主端口，`mem_limit=256m`），提供 `/health` 与内部 `POST /advise`（`X-Internal-Token` 鉴权）。
- `rag-index`：一次性任务容器，复用 `equipops-agent:local` 镜像，启动时在命名卷 `equipops-rag-data` 生成 `rag.sqlite3`、`allowlist.json`、`build_report.json` 并 `chmod 0644`（backend/agent 均以只读方式消费该卷，UID 10001 需要可读权限）；`agent` 通过 `depends_on: rag-index: condition: service_completed_successfully` 保证索引先于服务就绪。
- `backend`：只读挂载 `/data/rag:ro`，注入 `AGENT_BASE_URL`、`AGENT_INTERNAL_TOKEN`、`ADVICE_TOTAL_BUDGET_MS=90000`、`JAVA_FINISH_RESERVE_MS=10000`、`AGENT_HTTP_MAX_SECONDS`、`AI_CONTEXT_VERSION=ai-context-v1`；若 backend 早于 allowlist 文件启动，需重启一次以加载 allowlist。
- `agent` 环境变量：`LLM_API_BASE`、`LLM_API_KEY`、`LLM_MODEL=qwen3.8-flash`、`LLM_GENERATION_FALLBACK_MODEL=qwen3.7-flash`（仅 timeout/connection/429/5xx 时降级一次，留空可关闭）、`LLM_JUDGE_MODEL`（默认 `qwen3.8-flash`）、`LLM_JUDGE_FALLBACK_MODEL`（默认 `qwen3.7-flash`；仅 timeout/connection/429/5xx 时降级一次，留空可关闭裁判）、`LLM_GENERATION_ENABLE_THINKING`（默认 false，生成调用关闭 thinking）、`LLM_JUDGE_ENABLE_THINKING`（默认 false，仅裁判关闭 thinking）、`LLM_TIMEOUT_SECONDS=30`（兼容默认，未单独配置时同时作用于生成与裁判）、`LLM_GENERATION_TIMEOUT_SECONDS`（可选，留空继承 `LLM_TIMEOUT_SECONDS`）、`LLM_JUDGE_TIMEOUT_SECONDS`（可选，留空继承 `LLM_TIMEOUT_SECONDS`）、`LLM_MAX_CONCURRENCY=2`、`RAG_ALLOWLIST_PATH=/data/rag/allowlist.json`（Java 侧经 `RAG_ALLOWLIST_FILE` 读取同一卷中的 allowlist）。真实模型 Key 仅保存在 VM 的 `.env`，不入库、不提交。**2026-12-24 已同步提交 `7400c8d`、重建 `equipops-agent:local` 与 `equipops-backend:local`，并在 VM `.env` 显式设置 `LLM_JUDGE_MODEL=qwen3.8-flash`、`LLM_JUDGE_FALLBACK_MODEL=qwen3.7-flash`；`rag-index`/`seed` 退出 0，`agent`/`backend` healthy，`agent /health` 返回 `sufficiency_judge_configured=true`、`index_version=31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043`。同日完成 1 次真实 `POST /api/work-orders/1/advice`（run #5）：HTTP 200、22.322s、`succeeded/no_evidence`、`stage_timings.sufficiency_judge=22,060ms`、`model_call=0`（生成被前置拦截）；同工单同查询接入前 run #4 为 `sufficient/OK`，疑似误拒且裁判诊断未持久化，详见设计文档 §18。同步源码时必须保留语料原始字节与 LF 换行，否则 `file_hash mismatch` 会导致 `rag-index` 失败。**2026-12-24 已补裁判诊断持久化（提交 `95ac8b7`，V11 `agent_run.sufficiency_judge` + 审计视图白名单返回），同步并重建 VM `backend` 后 Flyway 从 v10 迁移到 v11 成功、backend healthy；随后 1 次同题诊断（run #6）成功从审计视图读回 `sufficiency_judge`（主 `qwen3.8-flash` 30s 超时 → 降级 `qwen3.7-flash` 返回 `sufficient` 但 `QUOTE_NOT_FOUND: C1` 触发 `JUDGE_INVALID`，未调用生成；总耗时 56.472s），详见设计文档 §19。****2026-12-24 生成/裁判独立超时已部署 VM**：VM `.env` 设置 `LLM_GENERATION_TIMEOUT_SECONDS=45`、`LLM_JUDGE_TIMEOUT_SECONDS=30`（旧 `LLM_TIMEOUT_SECONDS=30` 保留兼容兜底），同步代码/`compose.yaml` 后重建 `equipops-agent:local` 并 `up -d --no-build agent`；`agent` healthy，容器内 `Settings.from_env` 实测 `generation_timeout_seconds=45.0`、`judge_timeout_seconds=30.0`、`llm_timeout_seconds=30.0`，详见设计文档 §21。**
- `frontend/nginx.conf`：为 `POST /api/work-orders/{id}/advice` 单独配置 130s `proxy_read_timeout`/`proxy_send_timeout`，覆盖 Java 90s 总预算与上传/网络开销。
- **2026-12-24 真实 VM 注入验证与索引不可用修复**：使用真实 Compose 栈、真实 HTTP 与临时 override 完成 5 个注入场景（白名单缺失、模型未配置、索引不可用、Python 不可用、并发暂停/恢复快照过期）；公开行为全部符合预期（并发快照过期首次因 agent 重启后瞬时 `ConnectException` 失败，重试返回 `STALE_SNAPSHOT` 通过）。注入中发现 `index_unavailable` 触发 Java `NullPointerException` 并被兜底为 `PYTHON_UNAVAILABLE`；已修复 `AgentOutputValidator` 的 `errorCode` 空值判断并让 `serviceUnavailable` 保留 `INDEX_UNAVAILABLE`，新增单测。仅同步该 Java 文件并执行 `docker compose -p equipops-ai up -d --build backend` 重建 backend 后，重跑索引不可用注入 run #17/#18 通过（run #18：HTTP 200、0.062s、`SERVICE_UNAVAILABLE`、审计 `skip_reason=INDEX_UNAVAILABLE`、0 模型调用、日志无 NPE）；验证后已恢复 `compose.yaml` 配置并清理 VM `/tmp` 临时文件，六容器 healthy/running。详见 [../reports/../reports/ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §36。
- **2026-12-24 生成 thinking 开关部署**：VM `.env` 追加 `LLM_GENERATION_ENABLE_THINKING=false`，同步代码与 `compose.yaml` 后重建 `equipops-agent:local` 并重启 agent；容器内 `Settings.from_env` 验证生成/裁判 thinking 均为 false、生成超时 45s、裁判超时 30s，`agent` healthy；真实 HTTP run #9 返回 200、13.862s、`succeeded/sufficient/OK`、attempt 1、无降级，详见设计文档 §29。**2026-12-24 裁判 v3 与 Q40 等价金标部署**：同步 `agent/app/sufficiency.py`、评测脚本/数据与文档，重建 `equipops-agent:local` 并重启 agent；容器内 `prompt_version=judge-v3-2026-12-24`、双端 thinking=false、生成超时 45s、裁判超时 30s、生成模型 `qwen-flash`、裁判模型 `qwen3.8-flash`，`/health` ok；真实 HTTP run #10 返回 200、12.077s、`succeeded/sufficient/OK`、attempt 1、无降级，`sufficiency_judge` 有效且 `fallback_used=false`，详见设计文档 §34。

**VM 实际部署**：目录 `/home/wwp/equipops-ai`，Compose 项目名 `equipops-ai`，`HTTP_PORT=18080`，Flyway 已迁移至 V11；旧栈 `equipops-compose` 已 `docker compose down --remove-orphans`（保留数据卷）后切换到新栈。`rag-index` 退出码 0，`agent /health` 返回 `status=ok, model_configured=true, sufficiency_judge_configured=true, index_ready=true, allowlist_ready=true`，`index_version=31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043`；`mysql`、`mosquitto`、`backend`、`frontend`、`agent` 均 healthy，`seed` 退出 0，`simulator` 运行中。

**真实链路验收**：
- API 冒烟（VM 脚本）：维修工 `POST /api/work-orders/1/advice` 返回 200（约 5.8–7.1s），`status=succeeded`、`evidence_label=sufficient`、`display_reason=OK`、`snapshot_stale=false`，返回 causes、steps、part_suggestions、citations、local_excerpts，响应不含手机号/邮箱；主管调用 advice 返回 403 `FORBIDDEN`；同键重放返回相同 `agent_run_id` 且 `Idempotent-Replay: true`；维修工 `GET /api/agent-runs/{id}` 为 `view=full`，主管为 `view=audit`；`query>500` 返回 400 `VALIDATION_ERROR`；暂停后同键重放拒绝 409 `INVALID_TRANSITION`、GET 降级为 `view=summary`；满足缺料明细并恢复维修后，旧键返回原结果与 replay 头。
- 排查记录：首次真实调用 500 根因为 `AgentContextBuilder.buildEvents` 查询了不存在的 `equipment_event.payload_json` 列，改为 `e.payload as payload_json` 并重建 backend 后通过。
- Chrome 页面验证：本机真实 Chrome 经 Playwright 登录 `technician1`，打开 `/m/work-orders/1`，仅被指派维修工且 `in_progress` 时显示只读 AI 卡片；点击“发起 AI 诊断”返回 `succeeded`（运行 #4），展示依据标签、上下文摘要、手册原文与引用，无 console error、无错误告警。
- 资源实测（`docker stats --no-stream`）：backend 227.3 MiB、mysql 463.7 MiB、agent 90.19 MiB、simulator 9.24 MiB、frontend 5.83 MiB、mosquitto 4.74 MiB，六容器合计约 800 MiB（各容器均低于自身限额，整栈低于 2 GB）。

**当前评测结论与边界（2026-12-25 更新）**：第三阶段最终 v3 70 题（`in_index_50` + `holdout_20`，评测报告 `generation_model=qwen3.8-flash`、`judge_model=qwen3.8-flash`、fallback `qwen3.7-flash`、双端 thinking 关闭；**VM 运行时生成模型已切换为 `qwen3.8-flash`，生成/裁判均支持调用异常降级一次 `qwen3.7-flash`**）为可答金标 **60/60**、留出不可答干净拒答 **10/10**、0 运行错误、0 `JUDGE_INVALID`、0 裁判降级，130 次调用，P50 **5.384s** / P95 **8.431s**（2026-12-25 按线上配置复跑 70 题结果一致：60/60 + 10/10、0 无效/0 降级、130 次调用、P50 5.615s/P95 8.529s，详见 [../reports/../reports/ai-sufficiency-judge-design-2026-12-24.md](../reports/ai-sufficiency-judge-design-2026-12-24.md) §38；历史 v3 见 §33–§35）；20 条人工语义对齐（v3 严格一致 12/20、可用口径 18/20；2026-12-25 runtime 同 20 题复核 154 条断言 S=141/P=11/U=2，严格一致 14/20、可用口径 18/20，残留 Q05/H11 两条 U）（[报告](../reports/ai-semantic-alignment-2026-12-24.md) §7）。2026-12-23 的 `qwen-flash` 基线（金标引用命中 47/50、TSR 40/50、留出拒答 0/10）保留为历史对照，见 [../reports/../reports/ai-generation-eval-2026-12-23.md](../reports/ai-generation-eval-2026-12-23.md)。离线检索评测索引内 50 题 Recall@5=0.96、evidence_coverage@5=0.96，holdout 对照 Recall@5=1.0。残留：旧版无 `parts` 70 题评测 `part_suggestions` 为 0；2026-12-25 另以固定备件目录复跑 70 题（[裁判设计](../reports/ai-sufficiency-judge-design-2026-12-24.md) §39）：初始 v1 补出离线 `part_suggestions` 17 条/14 题、0 丢弃/0 完整性违规、不可答 10/10 拒答，可答金标 58/60（Q01/Q39 `MODEL_OUTPUT_UNSAFE`，Q39 复现为危险词过滤对“带电作业”后果描述误报）；修复误报后 v2 复跑 70 题达到可答金标 60/60、不可答 10/10 拒答、`part_suggestions` 21 条/18 题、0 丢弃/0 完整性违规；真实 VM run #24/#26 已审计备件建议 2/1 条、0 丢弃、引用完整；新增 15 道语料外难负例 15/15 安全拒答（15 次裁判/0 生成）；`agent_review` 复核队列/重开/通知未实现；HTTPS/WSS、MQTT 认证、镜像 digest 固定等边界同 §10。

**2026-12-24 agent 重启连接失败修复与演示库清理**：新增 `backend/java.security.properties`（`networkaddress.cache.ttl=0`、`networkaddress.cache.negative.ttl=0`），`backend/Dockerfile` 复制该文件并在 ENTRYPOINT 传入 `-Djava.security.properties=/app/java.security.properties`；`HttpPythonAgentClient` 仅对 `ConnectException`/`NoRouteToHostException` 重试 1 次（250ms 退避），并将连接建立超时 `HttpConnectTimeoutException` 归类为 `UNREACHABLE`（审计 `PYTHON_UNAVAILABLE`）。同步源码后执行 `docker compose -p equipops-ai build backend && docker compose -p equipops-ai up -d --no-build backend`，容器命令行确认含 `-Djava.security.properties=/app/java.security.properties`、属性文件可读、backend healthy、六容器 healthy/running。VM 复验：`model_not_configured` run #19/#21 通过（0.355s/0.119s，0 模型调用）；`python_unavailable` run #23 通过（HTTP 200、8.208s、`SERVICE_UNAVAILABLE`、审计 `skip_reason=PYTHON_UNAVAILABLE`）；正常诊断 run #22 通过（HTTP 200、11.589s、`succeeded/sufficient/OK`、裁判 v3 有效、1 次生成）。清理前完整备份至 `/home/wwp/equipops-ai/backups/equipops-pre-demo-cleanup-20261224.sql`（14MiB，600）；清理后 `agent_run` 最新 id 10、工单 1 仍 `in_progress`、库存/暂停/幂等记录恢复注入前计数；VM `/tmp` 临时脚本、token 缓存与证据文件已清理。详见设计文档 §37。

**2026-12-25 生成端切换 `qwen3.8-flash` 与异常降级部署**：VM `.env` 备份为 `.env.bak-20261225-model-switch`（600），写入 `LLM_MODEL=qwen3.8-flash`、`LLM_GENERATION_FALLBACK_MODEL=qwen3.7-flash`；同步 `agent/app/config.py`、`agent/app/service.py`、`compose.yaml` 后重建 `equipops-agent:local` 并重启 `agent`（`rag-index` 退出 0、`agent` healthy）。容器内配置核验：`llm_model=qwen3.8-flash`、`llm_generation_fallback_model=qwen3.7-flash`、`generation_fallback_configured=true`、`llm_judge_model=qwen3.8-flash`、`generation/judge timeout=45/30s`、双端 thinking=false；`/health` 返回 `generation_fallback_configured=true`、`sufficiency_judge_configured=true`、`index_ready=true`。真实 HTTP 冒烟 run #24：HTTP 200、13.368s、`succeeded/sufficient/OK`、`attempt_count=1`、causes 4/steps 5/parts 2/citations 4，审计 `model.name=qwen3.8-flash`，裁判 `qwen3.8-flash` 且 `fallback_used=false`。2026-12-25 真实强制生成降级注入 run #26 通过：临时代理对主模型 `qwen3.8-flash` 注入 HTTP 503，生成端自动降级 `qwen3.7-flash` 完成回答，HTTP 200、10.715s、`succeeded/sufficient/OK`、`attempt_count=2`、审计 `model.name=qwen3.7-flash`；代理日志为裁判 `qwen3.7-flash` 200 → 主生成 `qwen3.8-flash` 503 → 降级生成 `qwen3.7-flash` 200（run #25 为首次代理路径错误失败记录）。注入后已恢复常规配置并核验 `agent` healthy、`proxy_api_base=false`、六常驻容器正常，临时代理容器/override/脚本已清理。按当前线上配置（生成/裁判 `qwen3.8-flash`、生成 45s 超时；评测 arm 显式关闭生成降级）复跑 70 题：可答金标 60/60、留出不可答干净拒答 10/10、0 `JUDGE_INVALID`/0 降级、130 次调用、P50 5.615s/P95 8.529s。详见设计文档 §38。

**2026-12-25 可观测性增量部署与验收（Prometheus + Alertmanager + Grafana）**：向 VM `/home/wwp/equipops-ai` 同步 `observability/`、后端/Agent 可观测代码、`compose.yaml`、`.env.example` 与 `scripts/compose-up.sh`；VM `.env` 自动追加随机 `GRAFANA_ADMIN_PASSWORD`（权限 600，不回显）；`docker compose config`、`promtool check config`/`check rules`（9 条规则）、`amtool check-config` 与 `bash -n scripts/compose-up.sh` 全部通过，三个监控镜像（`prom/prometheus:v2.54.1`、`prom/alertmanager:v0.27.0`、`grafana/grafana:11.2.2`）内 `wget` 可用。重建 `equipops-backend:local` 与共享 `equipops-agent:local`（`backend/Dockerfile` 增加 `MAVEN_OPTS=-Djava.net.preferIPv4Stack=true` 固定 IPv4 依赖下载；VM 构建时临时使用阿里云 Maven 镜像加速，构建后已恢复仓库 Dockerfile 并删除临时 settings）并 `docker compose -p equipops-ai up -d --no-build`：9 个常驻容器全部 running/healthy（新增 `prometheus`/`alertmanager`/`grafana` 仅绑定 `127.0.0.1:19090/19093/13000`），`seed`/`rag-index` 退出码 0。首次抓取发现 Spring Boot 4 在 OpenMetrics 内容协商下输出 `# TYPE jvm info`，Prometheus 2.54 报 `invalid metric type "info"`；将 `equipops-backend` job 固定为 `scrape_protocols: [PrometheusText0.0.4]` 并热加载后，`equipops-backend`、`equipops-agent`、`prometheus` 三个 target 全部 `UP`，可查询 `http_server_requests_seconds_count`、`jvm_memory_used_bytes`、`hikaricp_connections_active` 与 Agent 健康 Gauge=1。Grafana `/api/health` 返回 11.2.2 OK，自动加载 `equipops-overview`（13 面板）、`equipops-ai`（11 面板）与 `equipops-prometheus`/`equipops-alertmanager` 两个数据源；Alertmanager `/api/v2/status` cluster ready。以临时自测规则验证 `Prometheus firing → Alertmanager active`（receiver `record-only`，无外部通知），验证后已删除规则并清理活跃告警，恢复 9 条规则且无遗留告警。真实链路经 Nginx 登录 `technician1` 调用 `POST /api/work-orders/1/advice`（`Idempotency-Key: obs-trace-20261225-001`）：HTTP 200、run #29、`succeeded/sufficient/OK`、13.376s；响应头 `X-Trace-Id=b3029fa3-b672-4ed2-b2d3-1696f9103010` 与 Agent JSON 日志 `advice.completed`/`http.request` 及 MySQL `audit_log` id 62（`agent.advice_generated`）一致；Prometheus 实测 `equipops_backend_agent_calls_total{outcome="ok"}=1`，Agent 记录 HTTP `/advise` 1 次、`advice_runs_total{status="succeeded",evidence_label="sufficient"}=1`、模型调用 judge/generation 各 1 次、token（judge prompt 2313/completion 264；generation prompt 2813/completion 906）、裁判 `valid=true/verdict=sufficient/fallback_used=false` 1 次、阶段耗时 `local_retrieval/sufficiency_judge/model_call` 各 1 次。运行态内存实测：backend 242.6 MiB、mysql 252.8 MiB、grafana 175.6 MiB、agent 97.1 MiB、prometheus 91.9 MiB、alertmanager 38.0 MiB、frontend 2.3 MiB、mosquitto 2.2 MiB、simulator 2.1 MiB，九常驻合计约 905 MiB（监控三件套约 305 MiB）。

**2026-12-25 Playwright 可观测性 UI 验收与比率口径修复**：新增 `frontend/e2e/observability.spec.ts`，通过环境变量 `GRAFANA_E2E_URL`/`GRAFANA_ADMIN_PASSWORD` 启用（未配置自动跳过），覆盖 Grafana 登录、Overview 13 面板与 AI Diagnostics 11 面板完整渲染、关键标题、无面板错误、无浏览器控制台/页面错误及失败请求。首次 Playwright 验证发现 AI 看板“诊断成功比例”在没有新样本或新 label 首次自增时因 `rate(5m) + or vector(0)` 显示红色 `0%`；已将两个看板共 5 个比例卡片改为进程累计计数器口径（分母为 0 时 `noValue: 无请求`，面板 description 注明进程重启归零），并用 VM Prometheus 查询确认 `success=1`、`failed=0`、`fallback=0`、后端 `5xx=0`。同步看板并重启 Grafana 后，在 VM 触发真实 `/advice`（Idempotency-Key `obs-playwright-20261225-001`）run #30：HTTP 200、1.857s、`status=succeeded`、`evidence_label=no_evidence`、`X-Trace-Id=c1fd5dab-836f-4067-99db-d4e8d724c06c`；随后经 SSH 隧道运行 Playwright：`1 passed (8.0s)`，两个看板渲染完整且无错误。

**2026-12-25 全项目 Playwright E2E 验收与两处业务缺陷修复**：按“用户可访问页面全覆盖”补充 `frontend/e2e/{helpers,auth-and-navigation,desktop-operations,mobile-pages,scan-and-equipment,monitoring-ui}.spec.ts`（连同原 `core-flow`/`observability` 共 7 spec / 25 用例），覆盖四角色桌面/移动页面、登录/403/404/扫码、工单全流程与 AI 诊断卡、大屏遥测 WebSocket、Prometheus/Alertmanager/Grafana 监控 UI。修复扫码可见范围（新增共享 `WorkOrderVisibility`，`CatalogService.scan` 按当前用户角色过滤开放工单）与移动端报修设备范围（操作工仅展示本车间设备，与后端 `IntakeService.requireEquipmentScope` 同口径），同步 VM 源码并重建 `backend`/`frontend` 镜像。验收前执行 `docker compose -p equipops-ai down -v --remove-orphans && docker compose -p equipops-ai up -d` 重建干净库（12 设备/2 备件/0 工单），本机经 SSH 隧道（13000/19090/19093）设置 `E2E_BASE_URL`、`E2E_DEMO_PASSWORD`、`E2E_SCAN_TOKEN`、`E2E_SCAN_TOKEN_OPEN`、`PROMETHEUS_E2E_URL`、`ALERTMANAGER_E2E_URL`、`GRAFANA_E2E_URL`、`GRAFANA_ADMIN_PASSWORD` 后在 `frontend/` 运行 `npx playwright test`：**25 passed (2.7m)**，9 个常驻容器保持 healthy/running。
