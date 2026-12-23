# EquipOps 空压机模拟器（第二阶段演示）

模拟空压机通过 MQTT 3.1.1 QoS1 周期上报运行参数，用于本地演示“遥测 → 阈值告警 → 工单 → 恢复 → WebSocket 大屏”。

> 所有数据均为模拟值，不是真实工厂设备采集。

## 文件

- `equipops_simulator.py`：纯 Python 3 标准库实现的最小 MQTT 客户端与模拟器（无需 pip 安装依赖）。
- `mosquitto.conf`：本地/内网演示用 Mosquitto 配置（匿名、明文，禁止暴露公网）。
- `Dockerfile`：`python:3.12-alpine` 非 root 运行镜像，由根目录 `compose.yaml` 构建为 `equipops-simulator:local`。

## 启动

### Compose 一键演示（推荐）

在仓库根目录执行 `bash scripts/compose-up.sh`，Compose 会以 `normal` 场景每 3 秒向内部 Mosquitto 发布 `CP-01-001` 模拟遥测，并等待 `seed` 完成后再启动，避免设备尚未入库导致首条消息被拒。相关环境变量：`SIMULATOR_DEVICE`、`SIMULATOR_SCENARIO`、`SIMULATOR_INTERVAL_SECONDS`。

临时触发一次故障演示（在 VM Compose 目录执行，使用 Compose 内网 broker）：

```bash
docker compose run --rm --no-deps simulator --host mosquitto --port 1883 \
  --device CP-01-001 --scenario overheat --interval 0.35 --count 6
docker compose run --rm --no-deps simulator --host mosquitto --port 1883 \
  --device CP-01-001 --scenario normal --interval 0.35 --count 5
```

### 手动分步启动

```bash
# 1) 启动 broker
docker run -d --name equipops-mqtt -p 1883:1883 \
  -v "$PWD/simulator/mosquitto.conf:/mosquitto/config/mosquitto.conf:ro" eclipse-mosquitto:2

# 2) 后端开启 MQTT 订阅（示例）
MQTT_ENABLED=true MQTT_BROKER_URL=tcp://127.0.0.1:1883

# 3) 发送模拟遥测
python3 simulator/equipops_simulator.py --host 127.0.0.1 --port 1883 \
  --device CP-01-001 --interval 2 --scenario cycle
```

## 参数

| 参数 | 默认 | 说明 |
|---|---|---|
| `--host` / `--port` | `127.0.0.1` / `1883` | broker 地址 |
| `--device` | `CP-01-001` | 对应 `equipment.asset_code` |
| `--interval` | `2.0` | 发布间隔秒数 |
| `--scenario` | `normal` | `normal` / `overheat` / `low-pressure` / `vibration` / `cycle` |
| `--duplicate-first` | 关 | 首条消息用同一 `source_event_id` 连发两次，演示服务端幂等去重 |
| `--count` | `0` | 发送 N 条后退出；0 表示持续运行 |

`cycle` 顺序：正常 6 条 → 温度高 5 条 → 恢复正常 8 条 → 压力低 5 条 → 恢复正常 8 条 → 振动异常 5 条 → 恢复正常 8 条，循环执行，用于演示告警触发、持续聚合与滞回恢复。

## 演示阈值（后端默认值，可用环境变量覆盖）

| 故障 | 触发 | 恢复 |
|---|---|---|
| 排气温度高 `overheat` | `temperature_c >= 100.0` | `<= 95.0` |
| 排气压力低 `low_pressure` | `discharge_pressure_mpa <= 0.55` | `>= 0.65` |
| 振动异常 `vibration` | `vibration_mm_s >= 7.1` | `<= 6.0` |