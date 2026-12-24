# 工业数据接入与实时推送（第二阶段）

> 状态：已实施并通过本地 / VM 真实 MySQL 与 Mosquitto 真实链路验证（2026-12-23）；实施记录见文末（文中 41 operations / 413 tests 等为第二阶段历史快照；当前机器契约为 43 operations / 20 个 JSON 请求体路由，迁移 V1–V11 共 27 张表，当前测试基线见 [testing.md](testing.md) 与 [README](../README.md)）。
> 范围：模拟空压机 MQTT 遥测、后端阈值判定与告警联动、WebSocket 实时推送、前端实时监控大屏。真实 PLC/SCADA、OPC UA、Modbus TCP 不在本阶段，所有模拟数据在接口与界面明确标注为“模拟遥测”。

## 1. 整体链路

```text
simulator/equipops_simulator.py（空压机模拟器，纯标准库 MQTT 3.1.1 QoS1）
        │  topic: equipops/telemetry/{device_code}
        ▼
Mosquitto（仅内网/本地演示）
        │
        ▼
Java 后端 MqttTelemetrySubscriber
        │  整事务（READ COMMITTED + 1213/1205 重试，锁顺序：设备 → 活跃告警周期 → 工单）
        ├─ equipment_event(source_type=telemetry, event_type=telemetry) 落库 + 去重
        ├─ 阈值判定：触发 → IntakeService.handleIntegrationAlarm（复用告警周期聚合/建单）
        │           恢复 → AlarmEpisodeService 恢复活跃周期（无活跃周期不写 orphan 事件）
        ▼
WebSocket /ws/telemetry?token=<JWT>（snapshot / telemetry / alarm 事件推送）
        ▼
Vue 3 大屏（实时参数卡、遥测曲线、告警流、连接状态；断开保留最近数据与时间，不冒充实时）
```

## 2. 设备遥测 MQTT 契约

- Topic：`equipops/telemetry/{device_code}`（后端订阅 `equipops/telemetry/+`，默认 QoS 1）。
- Payload 为 UTF-8 JSON，标识 `"simulated": true` 可省略；服务端按模拟遥测接入，不做真实设备认证，生产不得暴露公网 broker。
- 字段（严格 JSON，未知字段拒绝）：

| 字段 | 类型 | 必填 | 约束 |
|---|---|---|---|
| `source_event_id` | string | 是 | UUID v4；同一 `source_event_id` 重复投递按 payload 哈希去重（相同 → 不重复落库/不重复判定；不同 → 记录冲突并丢弃，不覆盖） |
| `device_code` | string | 是 | 对应 `equipment.asset_code`，不存在则拒绝并记录日志（不落库） |
| `occurred_at` | string | 是 | 带偏移 ISO-8601；合法窗口 `[now-24h, now+5min]`，越界拒绝 |
| `temperature_c` | number | 是 | 排气温度 ℃，`-50 ~ 300`，最多 2 位小数 |
| `discharge_pressure_mpa` | number | 是 | 排气压力 MPa，`0 ~ 2`，最多 2 位小数 |
| `vibration_mm_s` | number | 是 | 振动 mm/s，`0 ~ 100`，最多 2 位小数 |
| `current_a` | number | 是 | 电流 A，`0 ~ 500`，最多 2 位小数 |
| `run_status` | string | 是 | `running` / `idle` / `fault` / `stopped`；`fault`、`stopped` 触发告警时 `is_downtime=true` |

- 持久化：复用 `equipment_event`（`source_type='telemetry'`、`event_type='telemetry'`、`source_event_id`、`occurred_at`、规范化 payload、`payload_hash`、`received_at`）；`V9__phase2_telemetry_index.sql` 增加 `(equipment_id, source_type, event_type, occurred_at, id)` 索引，不新增表。
- 规范化 payload 字段：`equipment_code/occurred_at(UTC Instant)/temperature_c/discharge_pressure_mpa/vibration_mm_s/current_a/run_status`；`payload_hash` 使用现有 `HashService.payloadHash`。
- 消费语义：Paho MQTT 客户端，clean session、自动重连、手动 ack（处理完成/确认丢弃后 ack，避免重复堆积）；回调内不向客户端抛异常。启动时 broker 不可达由应用层按 5s×尝试次数退避重试（上限 30s）补足初次连接失败；连接建立后断线由 Paho `automaticReconnect` 重连并在 `connectComplete` 重新订阅。重复投递、进程重启重放由 `(source_type, source_event_id)` 唯一约束 + 哈希比对保证幂等。
- 非法消息（字段缺失/越界/非 UUID/设备不存在/时间越界）只记录结构化告警日志并 ack 丢弃，不落库、不建单、不影响后续消息。

## 3. 阈值判定与告警/恢复联动

默认阈值（均可通过环境变量覆盖，明确为演示阈值）：

| 故障类型 | 触发条件 | 恢复条件（滞回） | 默认优先级 | 来源 |
|---|---|---|---|---|
| `overheat` 排气温度高 | `temperature_c >= 100.0` | `temperature_c <= 95.0` | urgent | 阈值规则 |
| `low_pressure` 排气压力低 | `discharge_pressure_mpa <= 0.55` | `discharge_pressure_mpa >= 0.65` | high | 阈值规则 |
| `vibration` 振动异常 | `vibration_mm_s >= 7.1` | `vibration_mm_s <= 6.0` | medium | 阈值规则 |

- 每次新遥测（非重复）按固定顺序 `overheat → low_pressure → vibration` 逐项判定：
  - 命中触发条件 → 生成一条告警事件（独立随机 `source_event_id`、`fault_type_code`、`occurred_at` 取遥测时间、`raw_fault_text` 带指标值与阈值说明、`is_downtime=(run_status in ('fault','stopped'))`），调用现有 `IntakeService.handleIntegrationAlarm`，完整复用告警周期聚合、窗口汇总、去重合并、建单/停机与审计；`source_type=alarm`、`reporter_id=null`。
  - 未触发且达到恢复条件 → 仅当存在该设备该故障的活跃 `alarm_episode` 时，调用恢复逻辑写 recovery `equipment_event`、周期置 `recovered`、写 `alarm.recovered` 审计；无活跃周期不写任何 recovery 记录（避免正常遥测产生 orphan 事件）。恢复不关闭工单、不改设备状态/停机，与 `POST /api/integrations/alarms/recovery` 语义一致。
  - 处于滞回区间（如 95 < 温度 < 100）不触发也不恢复。
- 多条规则同时满足时分别建周期/工单（`work_order.active_dedup_key = equipment_id:fault_type_code`）；持续异常样本由活跃周期聚合，窗口满（默认 `PT5M`）写汇总来源事件。
- 所有写入在同一个事务内完成；WebSocket 推送在事务提交成功后执行，回滚不推送。

## 4. WebSocket 实时推送协议

- 端点：`WS /ws/telemetry?token=<JWT>`。握手时校验 JWT 签名/iss/aud/过期/角色 claim；缺失或非法 token 返回 401 拒绝握手；任意已登录角色可订阅（与设备台账公开范围一致）。`/ws/**` 不进入 `/api/**` 媒体类型过滤器。
- 服务端文本帧信封：`{ "type": "...", "sent_at": "...", "data": {...} }`，`type` 如下：

| type | 触发时机 | data |
|---|---|---|
| `snapshot` | 连接建立后立即发送 | `TelemetryLatestResponse`（同 `GET /api/telemetry/latest`） |
| `telemetry` | 新遥测事务提交后 | 单台设备最新快照（同 latest item，字段一致） |
| `alarm` | 阈值告警触发/周期聚合/恢复后 | `{action:"triggered"|"aggregated"|"recovered", equipment_id, asset_code, fault_type_code, fault_type_name, episode_id, work_order_id, order_no, occurrence_count, recovered_at, occurred_at}`（无值字段为 null） |

- 发送使用 `ConcurrentWebSocketSessionDecorator`（发送缓冲 64 KiB、超时 5s），发送失败移除断开连接；服务端不持久化连接状态。
- 客户端（`frontend/src/api/realtime/telemetrySocket.ts`）：
  - `ws://` 或 `wss://` 按页面协议选择，token 来自会话；指数退避重连（1s → 2s → 4s → 8s → 最大 10s），组件卸载/退出登录关闭连接。
  - 状态 `connecting|connected|reconnecting|disconnected`；断开时保留最近一次参数与 `last_frame_at`，界面明确显示“已断开/重连中”与最后更新时间，不把旧值显示为实时。
  - 收到 `alarm` 后刷新工单/设备摘要（保证开放工单和停机状态及时出现）。

## 5. HTTP 查询接口

- `GET /api/telemetry/latest`（已登录全部角色）：返回全部设备最新快照与 `server_time`；每项字段：
  `equipment_id, asset_code, equipment_name, equipment_status, online, last_seen_at, occurred_at, temperature_c, discharge_pressure_mpa, vibration_mm_s, current_a, run_status, active_alarm_count, simulated=true`。
  - `online = last_seen_at != null && now - last_seen_at <= stale-after`（默认 30s，`equipops.telemetry.stale-after`），以服务端 `received_at` 判定，避免设备时钟偏差；无遥测时 `online=false`、指标与时间为 null；`active_alarm_count` 为当前活跃告警周期数。
- `GET /api/equipment/{id}/telemetry?limit=60`（已登录全部角色）：设备不存在 404；`limit` 默认 60、范围 1–200，非法 400 `VALIDATION_ERROR`；返回该设备最近 `limit` 条遥测，按 `occurred_at asc, id asc` 排列（供曲线图），字段 `equipment_id, asset_code, limit, items[{source_event_id, occurred_at, received_at, temperature_c, discharge_pressure_mpa, vibration_mm_s, current_a, run_status}]`。

## 6. 前端大屏

- 大屏顶部增加 WebSocket 连接状态条（已连接/重连中/已断开 + 最后帧时间）与“模拟遥测”标识；增加“遥测在线”指标卡。
- 指标卡下方增加实时遥测面板：设备选择器、当前温度/压力/振动/电流与在线状态、ECharts 折线趋势（温度/压力/振动/电流 四个指标切换，最近 60 点）；首次加载调用历史接口，随后由 WebSocket 追加；无遥测时显示空状态。
- 右侧增加实时告警流：最新 20 条触发/聚合/恢复事件，可点击跳转工单；所有模拟数据明确标注“模拟设备遥测（MQTT）”；断开时保留最近帧并显示离线提示。
- 设备卡片展示最近遥测摘要与在线/离线标记；保留现有手工刷新按钮作为降级。
- `frontend/src/components/EChart.vue` 增加 `LineChart` 注册。

## 7. 配置与运行

环境变量（`.env.example` 与 `application.yml` 同步，默认 `MQTT_ENABLED=false` 便于测试与本地无 broker 启动）：

| 变量 | 默认 | 说明 |
|---|---|---|
| `MQTT_ENABLED` | `false` | 设为 `true` 启动 MQTT 订阅 |
| `MQTT_BROKER_URL` | `tcp://127.0.0.1:1883` | Mosquitto 地址 |
| `MQTT_CLIENT_ID` | `equipops-backend` | 客户端 ID |
| `MQTT_USERNAME` / `MQTT_PASSWORD` | 空 | broker 认证（可选） |
| `MQTT_TOPIC` | `equipops/telemetry/+` | 订阅主题 |
| `MQTT_QOS` | `1` | 订阅 QoS |
| `TELEMETRY_OVERHEAT_TRIGGER` / `_RECOVER` | `100.0` / `95.0` | 温度阈值（℃） |
| `TELEMETRY_LOW_PRESSURE_TRIGGER` / `_RECOVER` | `0.55` / `0.65` | 压力阈值（MPa） |
| `TELEMETRY_VIBRATION_TRIGGER` / `_RECOVER` | `7.1` / `6.0` | 振动阈值（mm/s） |
| `TELEMETRY_STALE_AFTER` | `PT30S` | 在线判定超时 |

演示启动（推荐使用根目录一键 Compose 栈，自动包含 Mosquitto、模拟器、后端 MQTT 订阅与持久化卷，见 [部署设计](deployment.md)）：
```bash
bash scripts/compose-up.sh
# 浏览器访问 http://<主机>:80，登录后打开实时大屏
```
手动分步启动：
```bash
docker run -d --name equipops-mqtt -p 1883:1883 \
  -v "$PWD/simulator/mosquitto.conf:/mosquitto/config/mosquitto.conf:ro" eclipse-mosquitto:2
# 后端：MQTT_ENABLED=true MQTT_BROKER_URL=tcp://127.0.0.1:1883
python3 simulator/equipops_simulator.py --host 127.0.0.1 --port 1883 \
  --device CP-01-001 --interval 2 --scenario cycle
```
`--scenario` 支持 `normal`、`overheat`、`low-pressure`、`vibration`、`cycle`（正常 → 故障 → 恢复正常，用于演示触发与恢复）；模拟器零第三方依赖（内置最小 MQTT 3.1.1 QoS1 客户端），支持断线重连与 `--duplicate-first` 重复投递演示去重。

## 8. 安全与边界

- MQTT broker 仅本地/内网演示，生产需独立内网、认证与 TLS；后端 MQTT 入站不走 `X-Alarm-Key`（broker 侧隔离）。
- WebSocket 使用短期 JWT 查询参数握手；生产必须 HTTPS/WSS，避免 token 出现在代理访问日志（`frontend/nginx.conf` 已使用 `noquery` 日志格式关闭查询串记录，Compose 验收 `token=` 计数为 0）。
- 恢复事件不自动关单/不复位设备状态；维修闭环仍由主管关单或取消；AI/附件等仍后置。
- 不引入 Redis/消息队列：MQTT 消费直接落 MySQL，WebSocket 为单实例内存会话；明确单实例边界。

## 9. 测试与验收

- 单元/HTTP：遥测 payload 校验、重复/冲突、阈值触发/滞回恢复、无活跃周期不写 orphan、WebSocket 握手鉴权与帧格式、latest/history 接口权限与参数校验。
- 真实 MySQL：`TelemetryMySqlIntegrationTest` 验证 telemetry 事件落库、重复唯一键、latest/history 查询、阈值建单/周期聚合/恢复与 V9 索引。
- OpenAPI 契约：operations 41（新增 latest/history 两个 GET；19 个 JSON 请求体路由不变）。
- 真实链路验收（2026-12-23，VM）：自解包 Mosquitto 2.0.18 + Python 3 模拟器 + 演示后端 `MQTT_ENABLED=true`（Flyway V9，Paho 订阅 `equipops/telemetry/+`）+ Vite/Chrome 经隧道访问。45 条 `cycle` 遥测验证 WebSocket 收到 `snapshot=1`、`telemetry=45`、`alarm=18`（`triggered=3`、`aggregated=12`、`recovered=3`）；MySQL `alarm_episode` 3 个周期均 `recovered` 且 `occurrence_count=5`，对应 3 张 `pending_dispatch` 工单，无 orphan recovery。Chrome 大屏显示 `实时推送已连接`、`模拟设备遥测（MQTT）`、实时参数与折线图；独立超温→恢复演示中告警流依次展示触发/持续聚合/告警恢复，恢复后 `活跃告警 0 条`。

## 实施记录（2026-12-23）

- **后端**：新增 `com.equipops.telemetry` 包（配置、严格 payload 解析与规范化、阈值/滞回判定、仓储、查询服务、整事务接入服务、Paho MQTT 订阅者与 WebSocket 配置/握手/广播）；`V9__phase2_telemetry_index.sql` 仅新增 `idx_equipment_event_telemetry_latest(equipment_id, source_type, event_type, occurred_at, id)`，不新增表；新增 `GET /api/telemetry/latest`、`GET /api/equipment/{id}/telemetry` 与 `WS /ws/telemetry?token=<JWT>`（`snapshot`/`telemetry`/`alarm` 信封）；告警触发复用 `IntakeService.handleIntegrationAlarm`，恢复复用 `AlarmEpisodeService.recoverFromTelemetry`，无活跃周期不写 orphan recovery；事务提交后才广播 WebSocket。依赖新增 `spring-boot-starter-websocket` 与 `org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5`。
- **前端**：新增 `frontend/src/api/realtime/telemetrySocket.ts`（同源 ws/wss、token 查询参数、1→2→4→8→10s 指数退避、状态回调去重、帧分发）；更新 `DashboardPage.vue`（连接状态条、遥测在线指标卡、设备选择器、四项指标瓦片与阈值高亮、ECharts 单指标最近 60 点曲线、`模拟设备遥测（MQTT）` 徽标、断开保留最后帧与离线提示、右侧告警流、设备卡片遥测摘要）；`EChart.vue` 注册 `LineChart`；`vite.config.ts` 增加 `/ws` WebSocket 代理；`npm run gen:api` 重新生成 `schema.d.ts`（41 operations）。
- **模拟器与契约**：新增 `simulator/equipops_simulator.py`（纯 Python 标准库 MQTT 3.1.1 QoS1 客户端，支持 `normal`/`overheat`/`low-pressure`/`vibration`/`cycle`、`--duplicate-first`、断线重连退避）、`simulator/mosquitto.conf`、`simulator/README.md`；真实链路联调中修复了模拟器 QoS1 PUBACK 读取把固定头字节误当剩余长度首字节的问题。`openapi/equipops-v1.yaml` 新增 Telemetry tag、2 个 GET 路径与相关 schema；`tooling/contract-check/check.mjs` 同步为 41 operations / 20 idempotent writes，`redocly lint` 通过（`TelemetryAlarmPush` 为 WebSocket 推送帧 schema，不在 HTTP paths 中，保留组件并关闭 unused-components 告警）。
- **测试与验证**：新增 `TelemetryPayloadParserTest`（8）、`TelemetryThresholdEvaluatorTest`（4）、`TelemetryHttpIntegrationTest`（7）、`TelemetryMySqlIntegrationTest`（2，真实 MySQL 8.4）与前端 `telemetry-socket.spec.ts`（3）；本地 `mvn test` 413/0/0/84 skipped，VM 真实 MySQL 全量 413/0/0/0，前端 5 文件 27 单测、`vue-tsc --noEmit`、`vite build` 通过；真实链路与 Chrome 大屏验收结果见 §9。
- **边界与未做项**：不新增表、不引入 Redis/消息队列/MQTT 外置持久化；WebSocket 为单实例内存会话；MQTT broker 仅限本地/内网演示且明文匿名；恢复不关工单、不改设备状态；真实 PLC/SCADA（OPC UA/Modbus TCP）与 AI 诊断仍后置。