# 15: 告警接收、来源事件幂等与疑似重复裁决

**What to build:** 告警接入与疑似重复裁决纵向切片：`POST /api/integrations/alarms` 以 `X-Alarm-Key` 认证（`ALARM_API_KEY`/`ALARM_API_KEY_PREVIOUS` 轮换、常数时间比较、限流与审计），来源事件 `(source_type, source_event_id)` 天然幂等（同 hash 返回原结果 200，不同 hash 409 `SOURCE_EVENT_CONFLICT`）；`POST /api/equipment/{id}/simulated-alarms` 供主管触发模拟告警。解析标准故障类型（请求 `fault_type_code` 优先，其次 `alarm_code`/`raw_fault_text` 唯一别名映射；未知/歧义返回 400 且不落库不建单不写来源事件）；沿用 #14 建单/并入与停机关联。超过 300 秒或早于原单创建时间/内容冲突时并入原单并标记 `dedup_review_status=pending` 与对应 `dedup_review_reason`。提供 `GET /api/source-events`（默认 `pending`，非法参数 400）与 `POST /api/source-events/{event_row_id}/dedup-review`（`comment` 必填、仅 pending 可裁决、`resolved_merged`/`resolved_separate` 语义与审计、不建单不迁移）。

**Blocked by:** #14 人工报修建单、重复并入与单号/停机关联

**Status:** resolved

## Decision

已实现 #15 告警接入与疑似重复裁决纵向切片：`POST /api/integrations/alarms`（`X-Alarm-Key` 轮换、常数时间校验、失败限流与审计、来源事件天然幂等、故障类型别名/显式解析与歧义/未知拒绝、V07 规范化 payload 哈希、并入/新建、停机关联与 #3 审计）、`POST /api/equipment/{id}/simulated-alarms`（主管专用、幂等执行器、服务端源事件 UUID、按契约返回 201）、`GET /api/source-events`（主管专用、默认 `pending`、分页与过滤）与 `POST /api/source-events/{event_row_id}/dedup-review`（主管专用、幂等、`comment` 校验、仅 `pending` 可裁决、`resolved_separate` 不建单不迁移、`work_order.dedup_reviewed` 审计）。复用 #14 受理事务流程并保存 `work_order.source_fault_code`；未新增契约外路由。

真实 MySQL 8.4 外部虚拟机验证通过：CoreDatabaseIntegrationTest 3、AuthMySqlIntegrationTest 4、CatalogMySqlIntegrationTest 3、IdempotencyMySqlIntegrationTest 4、ManualReportMySqlIntegrationTest 5、AlarmIntakeMySqlIntegrationTest 6，共 25 个。全量 127 个测试通过、0 失败、0 错误、0 跳过。

`alarm.auth_failed` 为新增审计动作：`object_type="integration"`、`object_id=null`、`actor_id/actor_role=null`、`before={}`、`after={reason}`，`reason` 仅 `missing_key`/`invalid_key`/`rate_limited`，不记录任何密钥。

- [x] 告警接收支持 `X-Alarm-Key` 轮换与常数时间校验，缺失/错误被拒并写限流/审计记录；模拟告警接口仅主管可用
- [x] 同来源事件同 hash 返回 200 原结果、不同 hash 返回 409 `SOURCE_EVENT_CONFLICT`（C-04b/C-04c）
- [x] 故障类型未知/歧义返回 400 且无任何落库副作用；别名映射、默认标题/优先级/`source_fault_code` 正确
- [x] 300 秒外/早于创建时间/内容冲突并入原单并标记 `pending` 与正确原因（C-09、§6.3）
- [x] `GET /api/source-events` 默认 `pending` 且非法值 400；裁决校验 `comment`/状态/审计，`resolved_separate` 不自动建单不迁移
- [x] 告警路径的停机/回拨/设备状态、来源事件与工单事务写入正确，审计按 #3 落库
