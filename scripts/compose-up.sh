#!/usr/bin/env bash
# EquipOps Docker Compose 一键部署：首次生成 .env，构建并启动，等待后端健康与种子成功。
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

ENV_FILE="$ROOT_DIR/.env"
ENV_EXAMPLE="$ROOT_DIR/.env.example"
# 与 README/docs 里的 docker compose -p equipops-ai 命令保持同一项目名；避免 compose.yaml 的 name 让两套命令互不可见。
COMPOSE_PROJECT="${COMPOSE_PROJECT:-equipops-ai}"

if ! command -v docker >/dev/null 2>&1; then
  echo "错误：未找到 docker 命令。" >&2
  exit 1
fi
if ! docker compose version >/dev/null 2>&1; then
  echo "错误：docker compose v2 不可用。" >&2
  exit 1
fi
if [[ ! -f "$ENV_EXAMPLE" ]]; then
  echo "错误：缺少 .env.example。" >&2
  exit 1
fi

if [[ ! -f "$ENV_FILE" ]]; then
  if ! command -v openssl >/dev/null 2>&1; then
    echo "错误：首次生成 .env 需要 openssl；请手动复制 .env.example 为 .env 并填写强随机值。" >&2
    exit 1
  fi
  umask 077
  demo_password="Eq$(openssl rand -hex 6)"
  alarm_api_key="$(openssl rand -hex 24)"
  agent_internal_token="$(openssl rand -hex 32)"
  mysql_password="$(openssl rand -hex 16)"
  mysql_root_password="$(openssl rand -hex 16)"
  grafana_password="$(openssl rand -hex 16)"
  sed \
    -e "s|^DEMO_PASSWORD=.*|DEMO_PASSWORD=${demo_password}|" \
    -e "s|^ALARM_API_KEY=.*|ALARM_API_KEY=${alarm_api_key}|" \
    -e "s|^AGENT_INTERNAL_TOKEN=.*|AGENT_INTERNAL_TOKEN=${agent_internal_token}|" \
    -e "s|^MYSQL_PASSWORD=.*|MYSQL_PASSWORD=${mysql_password}|" \
    -e "s|^MYSQL_ROOT_PASSWORD=.*|MYSQL_ROOT_PASSWORD=${mysql_root_password}|" \
    -e "s|^GRAFANA_ADMIN_PASSWORD=.*|GRAFANA_ADMIN_PASSWORD=${grafana_password}|" \
    "$ENV_EXAMPLE" > "$ENV_FILE"
  chmod 600 "$ENV_FILE"
  echo "已生成 .env（仅当前用户可读，已被 .gitignore 忽略）。"
fi

if ! grep -q '^GRAFANA_ADMIN_PASSWORD=' "$ENV_FILE"; then
  if ! command -v openssl >/dev/null 2>&1; then
    echo "错误：现有 .env 缺少 GRAFANA_ADMIN_PASSWORD，且未找到 openssl；请手动在 .env 中补齐强随机值。" >&2
    exit 1
  fi
  umask 077
  grafana_password="$(openssl rand -hex 16)"
  printf '\n# 由 compose-up.sh 为旧 .env 自动补齐\nGRAFANA_ADMIN_PASSWORD=%s\n' "$grafana_password" >> "$ENV_FILE"
  chmod 600 "$ENV_FILE"
  echo "已为现有 .env 补充 GRAFANA_ADMIN_PASSWORD。"
fi

get_env_value() {
  awk -v key="$1" 'index($0, key "=") == 1 { value = substr($0, length(key) + 2) } END { print value }' "$ENV_FILE"
}

# 从旧版 JWT 配置升级：移除退役密钥，并补齐显式 demo 会话配置（仅补齐缺失项，不覆盖用户值）。
if grep -q '^JWT_SECRET' "$ENV_FILE"; then
  sed -i '/^JWT_SECRET=/d; /^JWT_SECRET_PREVIOUS=/d' "$ENV_FILE"
  echo "已从 .env 移除退役的 JWT_SECRET/JWT_SECRET_PREVIOUS。"
fi
append_env_default() {
  local key="$1" value="$2"
  if ! grep -q "^${key}=" "$ENV_FILE"; then
    printf '\n# 由 compose-up.sh 自动补齐（显式 demo 会话配置）\n%s=%s\n' "$key" "$value" >> "$ENV_FILE"
  fi
}
append_env_default SPRING_PROFILES_ACTIVE demo
append_env_default SESSION_COOKIE_NAME equipops_session
append_env_default CSRF_COOKIE_NAME XSRF-TOKEN
append_env_default SESSION_COOKIE_SECURE false
append_env_default WS_ALLOWED_ORIGINS "http://127.0.0.1,http://localhost"
append_env_default VITE_XSRF_COOKIE_NAME XSRF-TOKEN
append_env_default VITE_XSRF_HEADER_NAME X-XSRF-TOKEN

if grep -Eq 'replace-with-|change-me|CHANGE_ME' "$ENV_FILE"; then
  echo "错误：.env 仍含模板占位值，请替换为强随机密钥后再启动。" >&2
  exit 1
fi

for key in MYSQL_PASSWORD MYSQL_ROOT_PASSWORD DEMO_PASSWORD ALARM_API_KEY AGENT_INTERNAL_TOKEN GRAFANA_ADMIN_PASSWORD; do
  if [[ -z "$(get_env_value "$key")" ]]; then
    echo "错误：.env 缺少必填变量 ${key}。" >&2
    exit 1
  fi
done

HTTP_PORT="$(get_env_value HTTP_PORT)"
HTTP_PORT="${HTTP_PORT:-80}"
if [[ "$HTTP_PORT" != "80" ]]; then
  ws_origins="$(get_env_value WS_ALLOWED_ORIGINS)"
  if [[ "$ws_origins" == "http://127.0.0.1,http://localhost" || -z "$ws_origins" ]]; then
    echo "提示：HTTP_PORT=${HTTP_PORT} 且 WS_ALLOWED_ORIGINS 仍为默认值，请确认 .env 的 WS_ALLOWED_ORIGINS 包含 http://127.0.0.1:${HTTP_PORT} 与 http://localhost:${HTTP_PORT}，否则大屏 WebSocket 握手会 403。"
  fi
fi
SIMULATOR_SCENARIO="$(get_env_value SIMULATOR_SCENARIO)"
SIMULATOR_SCENARIO="${SIMULATOR_SCENARIO:-normal}"
DEMO_PASSWORD="$(get_env_value DEMO_PASSWORD)"
GRAFANA_PORT="$(get_env_value GRAFANA_PORT)"
GRAFANA_PORT="${GRAFANA_PORT:-13000}"
PROMETHEUS_PORT="$(get_env_value PROMETHEUS_PORT)"
PROMETHEUS_PORT="${PROMETHEUS_PORT:-19090}"
ALERTMANAGER_PORT="$(get_env_value ALERTMANAGER_PORT)"
ALERTMANAGER_PORT="${ALERTMANAGER_PORT:-19093}"
GRAFANA_ADMIN_USER="$(get_env_value GRAFANA_ADMIN_USER)"
GRAFANA_ADMIN_USER="${GRAFANA_ADMIN_USER:-admin}"

echo "正在构建并启动 EquipOps（首次构建需要下载依赖，可能需要几分钟）..."
docker compose -p "$COMPOSE_PROJECT" up -d --build

echo "等待 backend 健康与 seed 初始化完成..."
deadline=$((SECONDS + 600))
backend_health="unknown"
seed_state="missing"
while (( SECONDS < deadline )); do
  backend_id="$(docker compose -p "$COMPOSE_PROJECT" ps -q backend 2>/dev/null || true)"
  if [[ -n "$backend_id" ]]; then
    backend_health="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$backend_id" 2>/dev/null || true)"
  fi
  seed_id="$(docker compose -p "$COMPOSE_PROJECT" ps -aq seed 2>/dev/null || true)"
  if [[ -n "$seed_id" ]]; then
    seed_state="$(docker inspect --format '{{.State.Status}}:{{.State.ExitCode}}' "$seed_id" 2>/dev/null || true)"
  fi
  if [[ "$backend_health" == "healthy" && "$seed_state" == "exited:0" ]]; then
    break
  fi
  if [[ "$seed_state" == exited:* && "$seed_state" != "exited:0" ]]; then
    echo "错误：种子初始化失败（${seed_state}）。" >&2
    docker compose -p "$COMPOSE_PROJECT" logs --tail=80 seed backend >&2 || true
    exit 1
  fi
  sleep 3
done

if [[ "$backend_health" != "healthy" || "$seed_state" != "exited:0" ]]; then
  echo "错误：等待启动超时（backend=${backend_health}, seed=${seed_state}）。" >&2
  docker compose -p "$COMPOSE_PROJECT" logs --tail=80 backend seed >&2 || true
  exit 1
fi

cat <<EOF
EquipOps 已启动：http://127.0.0.1:${HTTP_PORT}/
演示账号：operator1（操作工）、technician1（维修工）、supervisor1（维修主管）、storekeeper1（备件员）
演示密码：${DEMO_PASSWORD}（保存在 .env，仅当前用户可读）
模拟器场景：${SIMULATOR_SCENARIO}（修改 .env 的 SIMULATOR_SCENARIO 后执行 docker compose -p ${COMPOSE_PROJECT} up -d --force-recreate simulator）
可观测性（仅本机回环，需 SSH 隧道）：Grafana http://127.0.0.1:${GRAFANA_PORT}/（${GRAFANA_ADMIN_USER}，密码在 .env 的 GRAFANA_ADMIN_PASSWORD）；Prometheus http://127.0.0.1:${PROMETHEUS_PORT}/；Alertmanager http://127.0.0.1:${ALERTMANAGER_PORT}/
状态：docker compose -p ${COMPOSE_PROJECT} ps
日志：docker compose -p ${COMPOSE_PROJECT} logs -f backend simulator
停止：docker compose -p ${COMPOSE_PROJECT} down（保留 MySQL 数据卷）
EOF