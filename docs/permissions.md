# EquipOps 角色权限矩阵（一期 v14）

> **实现状态（2026-12-26，P0–P5 已完成）**：可执行权限以 `openapi/equipops-v1.yaml` 43 个 operation、`Permission` 37 个用户权限码、40 个 JWT Handler 单一 `hasAuthority` 与后端代码为准。P0–P5 已完成：AI 契约修复、权限码注册、Handler 统一门禁、工单读取 Scope/投影、写操作归属、内部拒绝原因与去重脱敏 `authz_denied` 结构化日志。重构设计、阶段进度与逐项验收证据已归档至 [authorization-design-v4-2026-12-26.md](archive/design/authorization-design-v4-2026-12-26.md)；现行测试基线见 [testing.md](testing.md)，运行态日志字段见 [observability.md](observability.md)。
> **当前实现范围（2026-12-26）**：以 `openapi/equipops-v1.yaml` 43 个 operation 为准；附件、转单、更正、通知、报表、SLA 结果、设备履历、AI 复核队列/重开仅保留为后续设计，不生效。其余注记见下一段。

> 配套：[设计基线](design.md)、[领域数据模型](domain-model.md)、[API 契约](api.md)、[SLA、通知与报表口径](operations-rules.md)、[测试设计](testing.md)。**第一阶段范围注记（2026-12-20）**：Java 核心闭环已按 #01~#25 验收；附件上传/下载、转单申请/审批、更正、通知标记、报表、AI 复核/重开与设备履历读取等权限行随对应功能后置，第一阶段不实现；第一阶段已实现接口的权限以 `openapi/equipops-v1.yaml`、`docs/contracts/phase1-decisions.md` 与后端校验为准。下表角色职责为全量产品口径，涉及后置功能的权限行随对应阶段接入。**第三阶段只读 AI 注记（2026-12-23）**：新增 `POST /api/work-orders/{id}/advice`（仅当前被指派维修工本人且工单 `in_progress`；数据范围外 404，状态/非当前指派 409）与 `GET /api/agent-runs/{id}`（维修主管 `view=audit`；维修工仅当为发起该运行记录的维修工本人、仍为当前被指派、`in_progress` 且快照一致时 `view=full`；非发起人即使当前被指派且快照一致也只有 `view=summary`；发起人仍有工单查看资格但已暂停、完成或快照不一致时 `view=summary`；原发起人已失去工单查看资格或工单不可见时 404；操作工、备件员 403）。AI 只读，不授予修改工单/库存/安全许可权限；`agent_review` 复核队列/重开/通知权限行属后续阶段，MVP 不启用。**第二阶段注记（2026-12-23）**：当前步骤已补充取消不自动退库、待退库任务（`GET /api/spare-parts/return-tasks`，备件员/维修主管）、告警恢复（`X-Alarm-Key`）与告警周期列表（仅维修主管）。

## 1. 角色

| 角色 | 说明 | 端 |
|---|---|---|
| `operator` 操作工 | 现场发现异常、报修、验收 | 手机 H5 |
| `technician` 维修工 | 接单、安全确认、开始/暂停/恢复维修、维修记录、申请备件、提交验收 | 手机 H5 |
| `supervisor` 维修主管 | 派单、转单审批、疑似重复裁决、安全许可审批、关单、取消、更正、AI 复核、看报表、代报修 | 电脑 Web |
| `storekeeper` 备件员 | 库存、确认发料、退库、补货入库、看库存/流水/备件消耗 | 电脑 Web |

二期：`production_manager`、`admin`。一期一个账号只有一个角色。

## 2. 权限矩阵

图例：✓ 允许；own 仅自己范围内的；— 不允许；审批=可批准/拒绝。

| 操作 | 操作工 | 维修工 | 维修主管 | 备件员 |
|---|---|---|---|---|
| 登录/查看工作台 | ✓（个人待办） | ✓（个人待办） | ✓（全厂工作台） | ✓（库存待办） |
| 查看设备台账/设备档案/履历 | ✓（履历中已完成工单摘要按本车间+自己报的裁剪） | ✓（履历中已完成工单摘要按被指派给自己的+自己报的裁剪） | ✓ | ✓（只读；备件更换汇总不含价格） |
| 扫码解析设备 | ✓ | ✓ | ✓ | ✓ |
| 查看标准故障类型列表 | ✓ | ✓ | ✓ | ✓ |
| 查看可选维修工列表（派单/转单选人） | — | — | ✓ | — |
| 查看疑似重复裁决队列（来源事件） | — | — | ✓ | — |
| 查看告警周期列表（`GET /api/alarm-episodes`） | — | — | ✓ | — |
| 查看转单待审批队列（`GET /api/transfers`） | — | — | ✓（主管） | — |
| 查看本工单转单记录（`GET /api/work-orders/{id}/transfers`） | — | 自己发起的与涉及自己的 | ✓（全部） | — |
| 查看审计日志 | — | — | ✓ | — |
| 扫码/H5 人工报修 | ✓（本车间设备） | ✓ | ✓（电脑端代报修，全部设备） | — |
| 上传报修照片 | 自己报的工单 | 自己报的工单 / 自己负责的工单 | ✓ | — |
| 查看工单列表 | 本车间设备 + 自己报的 | 被指派给自己的 + 自己报的 | ✓（全部） | 只看备件关联（存在预占或库存流水，只读） |
| 查看工单详情（按 [API 契约](api.md) §4.7 DTO 投影） | 本车间设备 + 自己报的（仅投影内字段） | 被指派给自己的 + 自己报的（仅投影内字段；自己报的他人工单只读，另可上传/下载 `report` 报修附件） | ✓（全量） | 仅存在预占或库存流水关联时可见（仅领用关联字段，看不到维修记录全文、安全许可细节、AI 内容、通知） |
| 派单 | — | — | ✓ | — |
| 接单 | — | own | — | — |
| 申请转单（仅已派单/已接单） | — | own | — | — |
| 转单审批 | — | — | ✓ | — |
| 疑似重复裁决 | — | — | ✓（`resolved_separate` = 经核实不属于原工单故障/非重复；判定为不同问题 ≠ 自动建单，不迁移来源事件，来源事件仍挂原工单追溯，需按正确 `fault_type_code` 由报修人重新报修；`review_comment` 必填） | — |
| 查看安全许可版本 | 本车间/自己报的（只读，仅当前结果摘要 result/version/evaluated_at） | 受派人或报修人（只读；自己报的他人工单也可读） | ✓ | — |
| 提交安全确认 | — | own | — | — |
| 安全许可审批（逐项批准/拒绝） | — | — | ✓ | — |
| 开始维修 / 返工重新开工（带 `expected_permit_version`） | — | own | — | — |
| 暂停（等备件；请求必填缺料备件与数量；从已接单暂停前须已放行） | — | own | ✓ | — |
| 恢复维修（带 `expected_permit_version`，按缺料明细逐项满足发料数量） | — | own | ✓ | — |
| 填写/修改维修记录 | — | own（`in_progress` 时） | — | — |
| 上传维修照片/完成证据（`repair_record`） | — | own（`in_progress` 当前周期） | — | — |
| 上传验收附件（`acceptance_record`） | 本车间设备 + 自己报的（仅在验收记录生成后：passed→`pending_close` 后或 rejected→`returned` 后；验收接口本身不接收附件） | — | — | — |
| 下载附件（`GET /api/attachments/{id}`） | 本车间设备 + 自己报的 | own 或自己报的工单 | ✓ 全部 | —（不可下载） |
| 提交验收 | — | own | — | — |
| 查看备件目录（选择预占用） | — | ✓（仅 id/编码/名称/单位/可用数量） | ✓ | ✓ |
| 申请备件预占 | — | own | — | — |
| 查看工单预占（`GET /api/work-orders/{id}/reservations`） | 本车间/自己报的（只读） | own 或自己报的（只读；可看授权工单关联流水，但不能调独立备件流水接口） | ✓（全部，无记录返回 200 空集合） | 仅当工单存在预占或库存流水关联时可见（否则 404） |
| 确认发料 | — | — | — | ✓ |
| 确认退库 | — | — | — | ✓ |
| 查看待退库任务（`GET /api/spare-parts/return-tasks`） | — | — | ✓（只读） | ✓ |
| 补货入库（receive） | — | — | — | ✓ |
| 释放剩余预占 | — | — | ✓ | — |
| 查看备件流水/库存 | — | — | ✓ | ✓ |
| 手动触发模拟告警（后台按钮） | — | — | ✓ | — |
| 查看 AI 建议 | — | 发起人本人 + 当前受派 + 维修中 + 快照一致 → `full`；仍有工单查看资格的其他情况 → `summary`；无查看资格 → 404 | 全部 → `audit` | — |
| 发起 AI 建议 | — | own（仅 `in_progress`） | — | — |
| 查看设备最新/历史遥测 | ✓ | ✓ | ✓ | ✓（现行四角色全厂可读，不按车间裁剪） |
| AI 复核（认可/驳回/要求补证据；仅 `pending` 且带 `expected_version`） | — | — | ✓ | — |
| AI 复核重开（仅 `needs_more_evidence`，维修工补证据后重开；带 `expected_version` 与必填 `new_agent_run_id`） | — | own 工单（发起该 AI 建议的维修工本人） | — | — |
| 验收（通过/不通过，不接收附件） | 本车间设备 + 自己报的 | — | — | — |
| 关单 | — | — | ✓（仅不允许存在 `active`/`partially_issued` 未发剩余预占；`issued`/`released` 已发未退部分视为已消耗，不强制退库、不自动退库） | — |
| 取消工单（待派单/已派单/已接单，或暂停且无维修周期；只释放剩余预占，不自动退库，已发未退转待退库任务） | — | — | ✓ | — |
| 更正已完成工单（追加更正记录） | — | — | ✓ | — |
| 查看报表 | — | — | ✓（全部） | 库存/消耗 |
| 查看/标记自己的通知 | ✓ | ✓ | ✓ | ✓ |
| 修改基础数据 | — | — | 一期种子数据预置；二期管理员 | — |

## 3. 认证与 HTTP 状态码

- 本地登录：`POST /api/auth/login` 用户名+密码（BCrypt）；成功后由 Java 签发 HS256 JWT（30 分钟），客户端带 `Authorization: Bearer`；密钥来自环境变量 `JWT_SECRET`，轮换用 `JWT_SECRET_PREVIOUS` 仅验签过渡。
- **文档安全基线（v14）**：
  - 账号：用户名规范化为小写并满足 `^[a-z0-9_]{3,32}$`；密码 ≥8 位且同时含字母和数字；只存 BCrypt 哈希。
  - 登录限流：按用户名+IP（10 次/分，超限 429 + `Retry-After`）；失败计数用行锁/原子自增（`failed_login_count = failed_login_count + 1`）。
  - 传输与浏览器：仅同源 CORS；安全响应头 CSP `default-src 'self'`、`X-Content-Type-Options: nosniff`、`X-Frame-Options: DENY`、`Referrer-Policy`；验收/生产仅 HTTPS。
  - **CSRF 结论（v14）**：一期所有已认证接口使用 `Authorization: Bearer` JWT，**不使用 Cookie/Session**，浏览器不会自动携带凭据，因此无经典 CSRF 攻击面，不设 CSRF token；**约束**：若未来引入 Cookie/Session 会话，必须启用 CSRF token（同步器令牌或双提交 Cookie）后才可上线。
  - **反向代理信任策略（v14）**：Java 端口不直接对外暴露，只经同机/Compose 内 Nginx 访问；Nginx 必须**覆盖**而非追加客户端传入的 `X-Forwarded-For`/`X-Forwarded-Host`/`X-Forwarded-Proto`（以 `$remote_addr` 等自身观测值重写）；Spring 仅信任来自内网 Nginx 的转发头（native/内部代理配置，如 `server.forward-headers-strategy` 限定内网代理），拒绝外部直连伪造头；客户端 IP 仅用于审计/限流辅助，令牌签发与登录限流不依赖可伪造的头（令牌校验仅依赖 JWT 签名/claims，登录限流以服务端源地址 + 用户名计数）。
  - 暴露面：`/actuator/**` 不对外暴露（仅内网/本地及 health）。
  - 告警接收：`X-Alarm-Key` 用环境变量 `ALARM_API_KEY` + 可选 `ALARM_API_KEY_PREVIOUS` 轮换、常数时间比较、限流与审计；告警恢复 `POST /api/integrations/alarms/recovery` 复用同一密钥、限流与审计。
  - Agent 内部接口：`/advise` 要求 `X-Internal-Token`（= `AGENT_INTERNAL_TOKEN`，≥32 字节、不入库，常数时间比较，缺失/错误 401）；`/health` 保持内网无鉴权。
  - 日志与审计脱敏：不记录 `password_hash`、JWT/幂等令牌/密钥、完整附件内容。
- JWT claim 使用**单数 `role`**（单值小写角色枚举 `operator`/`technician`/`supervisor`/`storekeeper`，不使用 `roles` 复数）；Resource Server 映射为 `ROLE_<大写>`。
- Resource Server 必须校验签名、`exp`（容忍 60 秒偏移）、`iss=equipops`、`aud=equipops-api`；不匹配返回 401。
- 登录失败不区分用户不存在/密码错误（统一 401）；第 1–4 次失败 401，第 5 次失败仍 401 并设置 `locked_until=now+15 分钟`；第 6 次起（含锁定期内任意密码）返回 429 `AUTH_ACCOUNT_LOCKED` + `Retry-After`；锁定到期或成功登录清零计数。
- 无 refresh token、无服务端登出。
- **已知接受的风险（冻结）**：
  - JWT 无状态，有效期内（≤30 分钟，容忍 60 秒时钟偏移）不复核账号权限状态（`enabled`、角色、车间）——账号被禁用或操作工调车间后，旧 token 在过期前仍按旧 claim 生效；`AuthService.currentUser` 会查库确认用户存在并取显示名，但角色/车间仍取 JWT claim，且 8 个 JWT operation 不经 `currentUser`。P5 已由 `AuthHttpIntegrationTest` 两类入口测试固定：`currentUser` 入口删除用户返回 401，禁用/改角色/改车间后仍按旧 claim；直接 JWT 入口（如 `GET /api/users?role=technician`）在账号禁用/改角色/删除后旧 token 仍按有效签名与权限授权；WS 握手过期 token 返回 401；
  - 账号锁定可被恶意触发（对已知用户名连续 5 次错误密码即锁 15 分钟，形成定向 DoS）；
  - 一期不做 refresh token、服务端吊销与验证码；
  - **用户粘贴自由文本的版权内容防泄漏**：检索片段中的 `local_only` 永不进入模型路；但用户粘贴进自由文本的内容在一期未启用输入防泄漏增强时不保证拦截，由前端固定提示“请勿粘贴版权手册/敏感内容”与操作规范兜底，风险接受。

| 场景 | 返回 |
|---|---|
| 未登录 / token 失效 / 签名错误 / 错误 iss 或 aud | `401` |
| 登录失败（凭据错误） | `401` |
| 登录失败次数过多，账号锁定 / 登录限流超限 | `429`（带 `Retry-After`；`AUTH_ACCOUNT_LOCKED` / `AUTH_RATE_LIMITED`） |
| 已登录但角色不允许 | `403` |
| 资源不存在 / 不在自己数据范围 | `404`（不暴露是否存在） |
| 参数校验失败 / 缺少 Idempotency-Key / 缺少 expected_version / 缺少 expected_permit_version / 缺少 new_agent_run_id / 数量 ≤ 0 | `400` |
| 事件时间越界（不在 `[now-24h, now+5min]`） | `400`（`EVENT_TIME_OUT_OF_RANGE`，不落库） |
| 故障类型未知或映射不唯一 | `400`（`FAULT_TYPE_UNKNOWN` / `FAULT_TYPE_AMBIGUOUS`）；`ATTACHMENT_OWNER_MISMATCH` 属后续附件功能错误码，当前不在 OpenAPI 枚举中 |
| 状态不允许（非法迁移、已完成/已取消再改、非 accepted/returned 提交许可） | `409` |
| 并发冲突（已被别人接单、库存不足、超额退库、关单时仍有活跃预占、恢复条件不满足） | `409`（含 `RETURN_EXCEEDED`） |
| 幂等冲突（同 key 不同 body / 租约内处理中 / 接管后旧请求） | `409`（`IDEMPOTENCY_KEY_CONFLICT` / `IDEMPOTENCY_IN_PROGRESS` / `IDEMPOTENCY_OWNER_LOST`） |
| 安全许可版本冲突 / 未放行 | `409`（`PERMIT_VERSION_CONFLICT` / `SAFETY_PERMIT_NOT_RELEASED`） |
| 来源事件同 ID 不同内容 | `409`（`SOURCE_EVENT_CONFLICT`） |
| 成功 | `200`（创建 `201`） |

## 4. 幂等约定（全写操作）

- **要求 `Idempotency-Key` 的接口**：除 `POST /api/auth/login`、`POST /api/integrations/alarms` 与 `POST /api/integrations/alarms/recovery`（来源事件天然幂等）外，**现行业务写接口**（POST/PUT/PATCH/DELETE）一律要求，包括：创建工单、派单、接单、提交安全确认、安全许可审批、开始维修、暂停、恢复维修、保存维修记录、提交验收、操作工验收、关单、取消、疑似重复裁决、预占、发料、退库、释放预占、补货入库、触发 AI 建议（可选 query）、后台模拟告警。以下 v14 设计项**后续未实现**：上传附件（multipart 哈希含 owner/文件 sha256/MIME/大小）、转单申请/审批、更正、通知标记已读、AI 复核、AI 复核重开（`reopen`）；`GET /api/attachments/{id}` 同样未实现。
- 作用域：`(操作人, 接口, Idempotency-Key)`；保留 24 小时。
- 相同 key + 相同请求体 → 回放第一次的响应（状态码与 body 相同，响应头 `Idempotent-Replay: true`），不重复生效。**例外**：安全许可审批在 claim 前对最新版已决定项的非法请求可返回 400（不增加 claim）；AI 建议的旧键回放须核对原运行绑定与当前快照，快照不一致/无法确认时返回 409 `INVALID_TRANSITION`，不回放历史正文、不带成功回放头（详见设计文档 §6.4）。
- 相同 key + 不同请求体 → `409 IDEMPOTENCY_KEY_CONFLICT`。
- 同一 key 并发处理中（5 分钟租约内）→ `409 IDEMPOTENCY_IN_PROGRESS`；只缓存 2xx 响应，失败删除记录允许同 key 重试；AI 失败/降级走 HTTP 200 时仍按成功记录保存，原请求同键回放原状态码与响应。
- 租约到期后允许接管（更换所有者令牌）；原请求晚到提交时因令牌不匹配整体回滚并返回 `409 IDEMPOTENCY_OWNER_LOST`，不会双写。
- 幂等回放不算“重复提交冲突”；真正的状态冲突返回 `409`。
- 安全许可提交/审批额外要求 body 带 `expected_version`（当前最新版本号；首次为 0），不一致 `409 PERMIT_VERSION_CONFLICT`；开始/返工重新开工/恢复维修要求 `expected_permit_version`，版本不一致 `409 PERMIT_VERSION_CONFLICT`，非 `RELEASE` `409 SAFETY_PERMIT_NOT_RELEASED`。

## 5. 数据范围

- 一期单工厂；无多租户。
- 操作工：`user.workshop` 对应车间设备 + 自己报的工单；可验收本车间设备或自己报的工单。
- 维修工：被指派给自己的工单 + 自己报的工单。自己报的工单若已指派他人：仅只读查看 + 可上传/下载 `report` 报修附件（不可接单、不可执行状态操作如开工/暂停/恢复/提交验收/维修记录/申请预占/AI 建议）；转单批准后归新维修工。设备履历中，设备公开档案/停机记录可见，已完成工单摘要按上述工单数据范围裁剪，备件更换汇总不含价格。
- 维修主管：全部工单、设备、备件、报表、复核队列。
- 备件员：备件库存、预占、发料、退库、补货入库、流水；不看维修记录全文、不派工、不关单。
- 权限在后端校验，前端隐藏按钮不算安全措施。

## 6. 权限与幂等测试

- 角色 × 操作矩阵：允许 2xx，不允许 403；未登录 401；越界资源 404；登录失败/锁定 401/429；错误 `iss`/`aud` 或过期 token 401；密钥轮换期间旧 token 可用、移除旧密钥后 401。
- 基础接口权限：`/api/fault-types` 所有已登录角色可读；`/api/users`、`/api/source-events`、`/api/audit-logs`、`/api/alarm-episodes` 仅维修主管（其他角色 403）；`/api/spare-parts/return-tasks` 仅维修主管与备件员（其他角色 403）；工单子资源中的 `safety-permits`/`reservations` 按 §2 投影与数据范围裁剪。以下为后续未实现设计：`/api/transfers` 仅维修主管，工单子资源 `transfers` 与附件按 §2 投影与数据范围裁剪。
- 越权：操作工调派工 → 403；维修工调审批 → 403；备件员调关单 → 403；维修工看别人的工单 → 404；备件员看维修记录 → 404/403；维修工/备件员调用 `POST /api/work-orders/{id}/cancel` → 403（`GET /api/transfers` 为后续未实现设计，预期 403）；操作工查本车间/自己报的工单预占 → 200，查其他车间/他人 → 404。
- 查询接口参数校验：`GET /api/users` 仅支持 `?role=technician`，缺省或非法值 → 400 `VALIDATION_ERROR`；`GET /api/source-events` 的 `dedup_review_status` 缺省默认 `pending`，仅不支持的取值 → 400 `VALIDATION_ERROR`。`GET /api/transfers`（`status` 缺省默认 `pending`，非法值 400）为后续未实现设计。
- 附件权限矩阵（后续未实现）：`report` 上传=操作工（自己报的）/维修工（被指派给自己的或自己报的）/主管；`repair_record` 上传=当前负责维修工（in_progress 当前周期）；`acceptance_record` 上传=操作工（scope；仅在验收记录生成后）；`POST /acceptance` 不接收附件；备件员上传/下载 → 403/404；附件下载按工单数据范围，越界 404；上传/下载写审计。维修工对自己报的他人工单只读查看 + 可上传/下载 `report` 报修附件，不可接单/执行其他操作。附件上传事务锁 `work_order` 行，每归属对象 ≤5 张（含 `pending`+`stored`，不含 `missing`）。
- 工单详情投影：备件员响应中不含维修记录全文、安全许可检查细节、AI 运行/复核、通知、附件；操作工不含 AI 运行/复核、维修记录全文、审计原文；越权字段不下发。
- 状态冲突：已接单再次接单（不同 key）→ 409；已完成再改 → 409；库存不足发料 → 409；超额退库 → 409；关单时存在 active/partially_issued 预占 → 409；恢复条件不满足（含缺料明细任一备件未满足）→ 409；非 accepted/returned 提交安全许可 → 409；安全许可 `expected_version`/`expected_permit_version` 过期 → 409；未放行开工/恢复/从已接单暂停 → 409 `SAFETY_PERMIT_NOT_RELEASED`。
- 第二阶段三项修正权限/行为回归：取消工单不再自动退库，`return-tasks` 仅主管/备件员可读且退库核销后消失；暂停必须带合法 `parts`（缺/空/重复/非法数量/不存在备件 → 400）；`/api/alarm-episodes` 仅主管且支持 status/equipment_id/分页过滤；`/api/integrations/alarms/recovery` 仅接受有效 `X-Alarm-Key`，无活跃周期返回 `recovered=false`。
- 幂等：每一类业务写接口至少一条同 key 同 body 回放（不重复生效，补货不重复加库存、发料不重复扣库存、审批不重复产生版本）与同 key 不同 body 409 的测试；另测租约接管后旧请求回滚（`IDEMPOTENCY_OWNER_LOST`）。
