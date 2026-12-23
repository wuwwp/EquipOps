# 24: 工单查询、角色投影与审计查询

**What to build:** 工单读取与审计查询纵向切片：`GET /api/work-orders`、`GET /api/work-orders/{id}` 及子资源投影（安全许可、备件预占等）按 #5 冻结的逐角色字段集合返回，第一阶段只含基础字段、时间线/状态历史、来源事件、安全许可、维修记录、验收记录、备件预占摘要等已实现块；不返回附件、AI、通知、转单、审计原文等后置块。覆盖列表分页、排序与契约定义的过滤参数，数据范围越权/不存在统一 404；`GET /api/audit-logs` 仅维修主管，支持契约定义的过滤与分页。提供权限矩阵与越权字段不下发测试。

**Blocked by:** #15 告警接收、来源事件幂等与疑似重复裁决; #22 提交验收、验收与关单; #23 取消工单与库存/停机闭包

**Status:** resolved

- [x] `GET /api/work-orders` 与 `GET /api/work-orders/{id}` 按角色返回 #5 投影字段，越权字段不下发且越界资源 404
- [x] 子资源（安全许可、预占）按角色与工单数据范围投影，操作工仅见许可结果摘要与预占摘要
- [x] 列表分页、默认排序、过滤参数及非法参数校验符合 OpenAPI 3.1 契约
- [x] `GET /api/audit-logs` 仅主管可访问，过滤与分页按契约工作，脱敏字段不泄露
- [x] 第一阶段权限矩阵 401/403/404 与投影测试通过
- [x] 接口响应通过契约一致性校验，不暴露任何后置字段或接口

## Context Pack

**必读**

- `docs/api.md#4.2 工单` — `GET /api/work-orders` 与 `GET /api/work-orders/{id}` 的过滤、分页与投影入口。
- `docs/api.md#4.6 通知与报表` — `GET /api/audit-logs` 的查询参数、倒序分页与仅主管可见。
- `docs/api.md#4.7 工单详情与附件按角色投影（DTO，冻结）` — 四角色可见字段块与子资源投影裁剪表。
- `docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）` — 冻结字段集合、不下发字段与 403/404 口径。
- `docs/permissions.md#2. 权限矩阵` — 各角色查看工单、子资源与审计日志的权限。
- `docs/permissions.md#5. 数据范围` — 四角色数据范围与越界 404。
- `docs/permissions.md#6. 权限与幂等测试` — 权限矩阵、基础接口权限与投影测试清单。
- `docs/testing.md#6.9 登录、JWT 与权限` — 操作工查本车间/自己报工单预占的附加断言。

**按需**

- `docs/domain-model.md#2.2 工单与维修` — 核对详情时间线与子资源对应表字段时读。
- `docs/domain-model.md#2.6 通知 / 幂等 / 审计` — 核对 `audit_log` 字段与脱敏范围时读。

**明确不读**

- `docs/operations-rules.md` — SLA、通知、报表统计口径，本单只做查询与投影。
- `docs/data-license.md`、`docs/contracts/canonicalization.md`、`docs/archive/pre-coding-audit.md`、`docs/archive/research/core-architecture.md` — 与工单查询/投影无关。
- `docs/design.md` 的 AI 助手与放行门章节 — 后置能力与流程资产，本单不读。

## Decision

- 读侧核心位于 `WorkOrderQueryService` / `JdbcWorkOrderQueryRepository` / `WorkOrderQueryController`，响应按四角色拆分为独立记录 DTO，只构造允许字段块，不下发附件、转单、AI、通知、审计原文、`active_dedup_key`/`dedup_key`、SLA 计算字段与 `overdue` 过滤；响应通过 OpenAPI schema 校验。
- 数据范围：维修主管全量；操作工本车间设备或本人报修；维修工被指派给本人或本人报修；备件员仅见存在预占或库存流水关联的工单；越权与不存在统一 404。列表在 SQL 内推送角色范围与过滤条件，按 `created_at desc, id desc` 稳定分页，支持 `status`/`equipment_id`/`assigned_to`/`fault_type_code`/`sla_class`/`page`/`size`，`page>=1`、`1<=size<=100`、默认 page=1/size=20。
- 详情投影：主管返回全量来源事件、全部许可版本/检查项/审批意见、维修周期与记录、验收记录、含单价的完整预占；操作工来源事件仅 `source_type,event_time`、安全许可仅当前版本摘要（`version,result,evaluated_at`）、验收记录与不含单价预占摘要；维修工许可剔除 `review_comment`、预占与流水不含 `unit_price/currency`；备件员仅基础子集 + 含单价完整预占。
- 查询参数由 `StrictQueryParams` 严格解析：未知参数、重复参数、空/空白值、非整数、越界、非法枚举、无偏移时间、`from > to` 均返回 400 `VALIDATION_ERROR`；`fault_type_code` 为精确匹配字符串。
- `GET /api/audit-logs` 仅维修主管（其余 403），支持 `object_type`/`object_id`/`actor_id`/`action`/`from`/`to`/`page`/`size`，时间按 `[from, to)`，结果按 `created_at desc, id desc` 分页；`before`/`after` 递归脱敏敏感键（密码、token、密钥、Authorization、prompt、附件内容等）并屏蔽 Bearer/JWT 形态字符串。
- 子资源 `GET /safety-permits`、`GET /reservations` 复用既有角色投影实现，补齐四角色裁剪、越权 404、角色 403 与 Schema 校验测试。
- 外部 VM 真实 MySQL 8.4 全量测试：231 个测试，0 失败、0 错误、0 跳过；新增 `WorkOrderQueryHttpIntegrationTest` 9 个、`AuditLogHttpIntegrationTest` 3 个与 `WorkOrderQueryMySqlIntegrationTest` 2 个全部通过。
