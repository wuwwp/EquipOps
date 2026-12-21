# EquipOps 文档索引（Docs Index）

> 行号只是快照，标题锚点才是稳定标识。
> 引用文档一律写反引号包裹的 `path#Heading`（标题文本与原文完全一致）；改文档后行号可能漂移，以标题匹配为准。本表是静态快照，可用 `node tooling/context-check/check.mjs` 校验锚点与覆盖。

## 使用说明

- 先读当前工单的 `## Context Pack`，再按其中的 `path#Heading` 用 Grep 定位标题、Read 带 `offset`/`limit` 读取小节；协议见 `docs/agents/progressive-disclosure.md`。
- 本文件不复制任何业务正文，只列文档地图：每个文件下逐个列出二级/三级标题原文、稳定锚点写法、起止行号、一句话用途与何时读/何时不读。
- 行号范围为 `起始行–结束行`（含端点），结束于下一个同级或更高级标题之前；仅作快照参考。

## 文档地图

### 1. 核心设计与契约

#### `docs/design.md`

全文 205 行。用途：设计基线：范围、状态机、业务规则、AI 边界与放行门。何时读：任何业务切片开工前按锚点取相关小节。何时不读：不整篇通读；与任务无关章节不读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 范围 | `docs/design.md#1. 范围` | 7–13 | 界定一期范围与交付边界 | 读：确认某能力是否在一期；不读：已明确在范围内的小节实现细节 |
| 2. 角色与职责 | `docs/design.md#2. 角色与职责` | 14–24 | 四类角色的业务职责划分 | 读：首次理解业务角色；不读：查具体接口权限（看 permissions） |
| 3. 工单状态机 | `docs/design.md#3. 工单状态机` | 25–48 | 工单状态、暂停/返工/取消路径与关键定义 | 读：实现或核对任何状态迁移前；不读：只改只读查询/投影 |
| 4. 业务规则 | `docs/design.md#4. 业务规则` | 49–115 | 业务规则总标题 | 读：不单独读正文，直接读 4.1–4.6；不读：落地任务都应至少读相关小节 |
| 4.1 重复工单 | `docs/design.md#4.1 重复工单` | 51–65 | 同设备同故障去重、报修/告警并入与疑似重复裁决 | 读：建单、告警接入、重复裁决任务；不读：与建单无关的工单推进/查询 |
| 4.2 安全许可闸门 | `docs/design.md#4.2 安全许可闸门` | 66–77 | A/B/C 类许可检查项、判定与版本校验 | 读：安全许可提交/审批、开工/恢复校验任务；不读：库存或纯查询任务 |
| 4.3 备件 | `docs/design.md#4.3 备件` | 78–90 | 预占、发料、退库、释放、补货与取消闭包规则 | 读：所有库存/备件写操作与取消任务；不读：不涉及库存的工单迁移 |
| 4.4 停机与验收 | `docs/design.md#4.4 停机与验收` | 91–101 | 停机开始/结束、设备状态联动、验收与附件规则 | 读：验收、关单、停机与设备状态任务；不读：纯库存或安全许可任务 |
| 4.5 幂等、并发与认证 | `docs/design.md#4.5 幂等、并发与认证` | 102–108 | 幂等、并发冲突、登录认证的统一口径 | 读：新增写接口、接幂等执行器或认证任务；不读：无需写入的只读查询 |
| 4.6 SLA、通知与报表（冻结） | `docs/design.md#4.6 SLA、通知与报表（冻结）` | 109–115 | SLA 时限、通知与报表口径（后置） | 读：做 SLA/通知/报表或确认排除项时；不读：核心闭环实现任务 |
| 5. AI 助手边界 | `docs/design.md#5. AI 助手边界` | 116–136 | AI 诊断助手只读边界、许可与复核流程 | 读：AI 助手任务（最后做）；不读：第 1–4 阶段业务切片 |
| 6. 测试与验收计划 | `docs/design.md#6. 测试与验收计划` | 137–146 | 规则、E2E、金标与 AI 评测的验收要求 | 读：规划阶段验收或确认测试范围；不读：实现单个接口细节（看 testing） |
| 7. 技术栈（一期） | `docs/design.md#7. 技术栈（一期）` | 147–155 | 一期技术栈目标版本 | 读：环境/依赖/构建配置任务；不读：业务逻辑实现 |
| 8. 许可与数据 | `docs/design.md#8. 许可与数据` | 156–162 | 数据与许可总体原则 | 读：涉及许可/数据引用时；不读：与数据许可无关的代码 |
| 9. 编码前放行门（v13 建立，v14 沿用） | `docs/design.md#9. 编码前放行门（v13 建立，v14 沿用）` | 163–179 | 编码前六道放行门与资产清单 | 读：总验收或核对放行资产时；不读：前置资产已完成后的日常切片 |
| 10. 非功能需求与约束（一期，第十轮补充） | `docs/design.md#10. 非功能需求与约束（一期，第十轮补充）` | 180–198 | 性能、安全等非功能约束 | 读：涉及非功能/部署约束时；不读：普通业务接口实现 |
| 本地开发环境 | `docs/design.md#本地开发环境` | 189–198 | 本地开发环境约定 | 读：搭建本地环境时；不读：业务实现 |
| 11. 第十轮范围裁剪（冻结） | `docs/design.md#11. 第十轮范围裁剪（冻结）` | 199–205 | 一期明确裁剪项与保留项 | 读：确认排除项（SLA/附件/AI 等）时；不读：切片实现细节 |

#### `docs/domain-model.md`

全文 413 行。用途：领域数据模型：枚举、表字段、不变量与锁顺序约定（含 V3～V6 迁移、R-01～R-03、F-01～F-11 与第三轮 P1-01～P3-02 口径）。何时读：建表、写事务、投影字段核对时按域取 2.x 小节。何时不读：不整篇通读；不为查一个字段读完整文件。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 枚举值 | `docs/domain-model.md#1. 枚举值` | 7–139 | 全部枚举取值的总标题 | 读：不单独读正文，按需读下列具体枚举；不读：已明确取值时 |
| 工单状态 `work_order.status` | `` docs/domain-model.md#工单状态 `work_order.status` `` | 9–26 | 工单状态枚举与合法迁移集合 | 读：状态迁移与投影实现；不读：未涉及工单状态 |
| 暂停原因 `work_order.pause_reason` | `` docs/domain-model.md#暂停原因 `work_order.pause_reason` `` | 27–29 | 暂停原因枚举（一期仅 waiting_parts） | 读：暂停校验；不读：未涉及暂停 |
| 工单来源 `work_order.source_type` | `` docs/domain-model.md#工单来源 `work_order.source_type` `` | 30–32 | 工单来源类型枚举 | 读：建单/来源事件；不读：其他任务 |
| 设备来源 `equipment_event.source_type` | `` docs/domain-model.md#设备来源 `equipment_event.source_type` `` | 33–35 | 设备事件来源枚举 | 读：报修/告警事件落库；不读：其他任务 |
| 优先级 `work_order.priority` | `` docs/domain-model.md#优先级 `work_order.priority` `` | 36–38 | 工单优先级枚举 | 读：建单默认优先级/校验；不读：其他任务 |
| 设备关键等级 `equipment.criticality` / 工单 SLA 等级 `work_order.sla_class` | `` docs/domain-model.md#设备关键等级 `equipment.criticality` / 工单 SLA 等级 `work_order.sla_class` `` | 39–41 | 设备关键等级与 SLA 等级映射 | 读：SLA 分类与设备建模；不读：未涉及 SLA/设备等级 |
| 设备状态 `equipment.status` | `` docs/domain-model.md#设备状态 `equipment.status` `` | 42–48 | 设备状态枚举与流转约束 | 读：停机/维修设备状态联动；不读：其他任务 |
| 安全许可结果 `safety_permit.result` | `` docs/domain-model.md#安全许可结果 `safety_permit.result` `` | 49–51 | 安全许可三态结果枚举 | 读：许可判定与开工校验；不读：其他任务 |
| 安全许可检查项 `safety_permit_check.check_code` | `` docs/domain-model.md#安全许可检查项 `safety_permit_check.check_code` `` | 52–60 | A/B/C 类检查项 code 集合 | 读：安全确认/审批校验；不读：其他任务 |
| 安全许可风险等级 `safety_permit.risk_level` | `` docs/domain-model.md#安全许可风险等级 `safety_permit.risk_level` `` | 61–63 | 安全许可风险等级枚举 | 读：安全许可评估；不读：其他任务 |
| 转单状态 `work_order_transfer.status` | `` docs/domain-model.md#转单状态 `work_order_transfer.status` `` | 64–66 | 转单状态枚举 | 读：转单功能；不读：非转单任务 |
| 疑似重复裁决 | `docs/domain-model.md#疑似重复裁决` | 67–71 | 疑似重复裁决结果与原因枚举 | 读：告警裁决相关；不读：其他任务 |
| 故障类型字段命名（统一） | `docs/domain-model.md#故障类型字段命名（统一）` | 72–77 | fault_type_code 与 source_fault_code 命名约定 | 读：故障类型解析与建模；不读：其他任务 |
| 备件预占状态 `spare_part_reservation.status` | `` docs/domain-model.md#备件预占状态 `spare_part_reservation.status` `` | 78–82 | 预占状态枚举与迁移 | 读：预占/发料/退库/释放/取消闭包；不读：非库存任务 |
| 停机状态 `downtime.status` | `` docs/domain-model.md#停机状态 `downtime.status` `` | 83–85 | 停机状态枚举 | 读：停机建模与结束逻辑；不读：其他任务 |
| 停机关联类型 `downtime_work_order.relation_type` | `` docs/domain-model.md#停机关联类型 `downtime_work_order.relation_type` `` | 86–88 | primary/linked 关联类型 | 读：停机 primary 提升与关联；不读：其他任务 |
| 附件存储状态 `attachment.storage_status` | `` docs/domain-model.md#附件存储状态 `attachment.storage_status` `` | 89–91 | 附件 pending/stored/missing 状态 | 读：附件功能；不读：非附件任务 |
| 库存流水类型 `stock_movement.type` | `` docs/domain-model.md#库存流水类型 `stock_movement.type` `` | 92–94 | receive/issue/return 流水类型 | 读：库存流水写入与核对；不读：非库存任务 |
| 角色 `user.role` | `` docs/domain-model.md#角色 `user.role` `` | 95–97 | 用户角色枚举 | 读：权限/认证相关；不读：其他任务 |
| 验收结果 `acceptance_record.result` | `` docs/domain-model.md#验收结果 `acceptance_record.result` `` | 98–100 | 验收 passed/rejected 枚举 | 读：验收实现；不读：其他任务 |
| 通知类型 `notification.type` | `` docs/domain-model.md#通知类型 `notification.type` `` | 101–103 | 站内通知类型枚举 | 读：通知功能（后置）；不读：核心闭环任务 |
| 幂等记录状态 `idempotency_record.state` | `` docs/domain-model.md#幂等记录状态 `idempotency_record.state` `` | 104–106 | 幂等记录 processing/completed 状态 | 读：幂等执行器；不读：其他任务 |
| AI 依据标签 `agent_run.evidence_label` | `` docs/domain-model.md#AI 依据标签 `agent_run.evidence_label` `` | 107–109 | AI 依据标签枚举 | 读：AI 助手；不读：第 1–4 阶段 |
| AI 运行状态 `agent_run.status`（唯一映射） | `` docs/domain-model.md#AI 运行状态 `agent_run.status`（唯一映射） `` | 110–126 | AI 运行状态与错误码唯一映射 | 读：AI 助手；不读：核心闭环 |
| AI 复核原因 `agent_review.reason` | `` docs/domain-model.md#AI 复核原因 `agent_review.reason` `` | 127–129 | AI 复核原因枚举与优先级 | 读：AI 复核；不读：核心闭环 |
| AI 复核状态 `agent_review.status` | `` docs/domain-model.md#AI 复核状态 `agent_review.status` `` | 130–132 | AI 复核状态枚举 | 读：AI 复核；不读：核心闭环 |
| SLA 结果 `work_order.response_sla_result` / `resolve_sla_result` | `` docs/domain-model.md#SLA 结果 `work_order.response_sla_result` / `resolve_sla_result` `` | 133–135 | SLA 达成结果枚举 | 读：SLA（后置）；不读：核心闭环 |
| 许可三态 `rag_document.license_status` / `license_tag` | `` docs/domain-model.md#许可三态 `rag_document.license_status` / `license_tag` `` | 136–139 | RAG 文档许可状态枚举 | 读：数据许可/AI；不读：业务代码 |
| 2. 表与字段 | `docs/domain-model.md#2. 表与字段` | 140–401 | 全部表结构的总标题 | 读：不单独读正文，按子表域读 2.1–2.7；不读：只查单个表时 |
| 2.1 用户与设备 | `docs/domain-model.md#2.1 用户与设备` | 142–169 | workshop/user/equipment/qr_token/equipment_event 表结构 | 读：认证、目录、扫码或设备建模任务；不读：只做库存/取消等已理解的表 |
| 2.2 工单与维修 | `docs/domain-model.md#2.2 工单与维修` | 170–257 | work_order 及状态历史/暂停/周期/记录/验收/附件/转单/更正表结构 | 读：工单生命周期、验收、暂停恢复、查询投影任务；不读：纯库存或认证任务 |
| 2.3 安全许可 | `docs/domain-model.md#2.3 安全许可` | 258–276 | safety_permit 与检查项表结构 | 读：安全许可提交/审批/查询任务；不读：无关切片 |
| 2.4 备件 | `docs/domain-model.md#2.4 备件` | 277–324 | spare_part/预占/库存流水表结构、不变量与锁顺序 | 读：预占、补货、发料、退库、释放、取消闭包任务；不读：非库存任务 |
| 2.5 停机 | `docs/domain-model.md#2.5 停机` | 325–341 | downtime 与停机-工单关联表结构、结束与 primary 规则 | 读：停机、验收结束停机、取消重算任务；不读：不涉及停机的库存/许可任务 |
| 2.6 通知 / 幂等 / 审计 | `docs/domain-model.md#2.6 通知 / 幂等 / 审计` | 342–362 | notification/idempotency_record/audit_log 表结构 | 读：审计查询、幂等或通知任务；不读：纯业务投影且已明确字段时 |
| 2.7 AI / Agent（`agent_run`/`agent_review` 存 MySQL；`rag_*` 存 SQLite） | `` docs/domain-model.md#2.7 AI / Agent（`agent_run`/`agent_review` 存 MySQL；`rag_*` 存 SQLite） `` | 363–401 | AI 运行/复核与 RAG 索引表结构 | 读：AI 助手相关任务；不读：核心闭环切片 |
| 3. 命名与约束约定 | `docs/domain-model.md#3. 命名与约束约定` | 402–413 | 工单号、JSON 数值、唯一约束、全局加锁顺序与幂等约定 | 读：写接口建模、唯一约束或锁顺序拿不准时；不读：仅改映射/只读投影且已熟悉约定 |

#### `docs/api.md`

全文 273 行。用途：API 契约：通用约定、幂等、端点清单、投影与事务约束（含严格空体、27 错误码、整事务锁重试与第三轮审计约定）。何时读：实现或修改任一接口前取对应端点小节。何时不读：不整篇通读；只读与当前端点相关的 4.x 小节。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 通用约定 | `docs/api.md#1. 通用约定` | 6–26 | API 前缀、时间/数值格式、分页、错误体、状态码与严格请求/媒体类型约定 | 读：新增/修改任何端点前；不读：已熟悉且只查具体端点 |
| 1.1 Java HTTP/API 错误码清单（响应体 `code`，仅列实际使用） | `` docs/api.md#1.1 Java HTTP/API 错误码清单（响应体 `code`，仅列实际使用） `` | 21–23 | Java HTTP 错误码全集（27 个） | 读：选择 400/406/409/415 等错误码时；不读：未涉及错误响应 |
| 1.2 Agent 响应体 `error_code` 清单（非 HTTP 错误码，写入 `agent_run.error_code`） | `` docs/api.md#1.2 Agent 响应体 `error_code` 清单（非 HTTP 错误码，写入 `agent_run.error_code`） `` | 24–26 | Agent 响应体 error_code 清单 | 读：AI 助手任务；不读：核心闭环切片 |
| 2. 登录与 JWT（本地登录 + 自签 JWT） | `docs/api.md#2. 登录与 JWT（本地登录 + 自签 JWT）` | 27–44 | 登录端点、JWT claims、锁定与限流规则 | 读：认证/权限相关任务；不读：已认证后的业务切片 |
| 3. 幂等规则（全写操作，租约 + fencing） | `docs/api.md#3. 幂等规则（全写操作，租约 + fencing）` | 45–74 | Idempotency-Key 格式、作用域、request_hash、租约 fencing、V2 大小写敏感与整事务锁重试 | 读：接入写接口幂等或排查幂等测试；不读：只读接口 |
| 4. 接口清单 | `docs/api.md#4. 接口清单` | 75–226 | 全部接口总标题 | 读：不单独读正文，按域读 4.1–4.7；不读：不要整段读取 |
| 4.1 扫码、设备与告警 | `docs/api.md#4.1 扫码、设备与告警` | 79–97 | 扫码解析、设备目录、故障类型、用户列表与告警接收接口 | 读：目录/扫码/告警接入任务；不读：与这些端点无关的切片 |
| 4.2 工单 | `docs/api.md#4.2 工单` | 98–131 | 全部工单命令与查询接口 | 读：所有工单状态推进与查询任务；不读：纯备件目录/认证任务 |
| 4.3 备件 | `docs/api.md#4.3 备件` | 132–143 | 备件目录、流水、补货、预占、发料、退库、释放接口 | 读：库存/备件写操作任务；不读：非库存任务 |
| 4.4 安全许可版本示例 | `docs/api.md#4.4 安全许可版本示例` | 144–165 | 安全许可版本请求/响应示例 | 读：实现安全许可接口需对照示例时；不读：其他工单接口 |
| 4.5 AI 助手 | `docs/api.md#4.5 AI 助手` | 166–191 | AI 建议、复核接口与错误语义 | 读：AI 助手任务；不读：核心闭环切片 |
| 4.6 通知与报表 | `docs/api.md#4.6 通知与报表` | 192–205 | 通知、报表与审计查询接口（含 GET /api/audit-logs） | 读：通知/报表（后置）或审计查询任务；不读：其他业务端点 |
| 4.7 工单详情与附件按角色投影（DTO，冻结） | `docs/api.md#4.7 工单详情与附件按角色投影（DTO，冻结）` | 206–226 | 四角色 DTO 投影与附件权限矩阵 | 读：工单详情/列表/子资源投影与附件任务；不读：命令写接口实现 |
| 5. Python Agent 内部接口（仅 Docker 内网，不对公网暴露） | `docs/api.md#5. Python Agent 内部接口（仅 Docker 内网，不对公网暴露）` | 227–251 | Agent 内部 /advise 等接口与响应格式 | 读：AI 助手任务；不读：Java 业务切片 |
| 6. 事务与并发约定（实现约束） | `docs/api.md#6. 事务与并发约定（实现约束）` | 252–273 | 全局加锁顺序、条件更新、死锁重试与停机/库存事务约束 | 读：涉及多表加锁或并发的写路径；不读：单表只读查询 |

#### `docs/permissions.md`

全文 141 行。用途：角色权限矩阵、认证状态码、数据范围与权限测试。何时读：做角色校验、数据范围或权限测试时。何时不读：不整篇通读；与本次操作无关的角色行不读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 角色 | `docs/permissions.md#1. 角色` | 5–15 | 四角色定义 | 读：首次了解角色时；不读：查具体权限（看 §2） |
| 2. 权限矩阵 | `docs/permissions.md#2. 权限矩阵` | 16–71 | 每个操作 × 角色允许/own/禁止矩阵 | 读：任何接口的角色校验与测试；不读：仅内部纯函数 |
| 3. 认证与 HTTP 状态码 | `docs/permissions.md#3. 认证与 HTTP 状态码` | 72–111 | 登录/JWT、安全基线、401/403/404/409 口径 | 读：认证、错误码或安全相关任务；不读：纯业务查询字段裁剪 |
| 4. 幂等约定（全写操作） | `docs/permissions.md#4. 幂等约定（全写操作）` | 112–122 | 写接口幂等要求与冲突语义摘要 | 读：快速核对幂等要求；不读：详细实现（看 api §3） |
| 5. 数据范围 | `docs/permissions.md#5. 数据范围` | 123–131 | 四角色可见数据范围与越界返回 | 读：查询过滤、数据范围与 404 判定；不读：无范围限制的管理端操作 |
| 6. 权限与幂等测试 | `docs/permissions.md#6. 权限与幂等测试` | 132–141 | 权限矩阵、基础接口权限、投影与幂等测试清单 | 读：编写权限/投影/幂等测试时；不读：实现尚未写测试且已了解规则 |

#### `docs/operations-rules.md`

全文 123 行。用途：SLA、通知与报表口径（后置）。何时读：实现 SLA/通知/报表或确认排除项时。何时不读：核心闭环实现任务不读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. SLA | `docs/operations-rules.md#1. SLA` | 6–38 | SLA 口径总标题 | 读：不单独读正文，按 1.1–1.3 读；不读：核心闭环任务 |
| 1.1 等级与时限（一期基线，可配置但默认值冻结） | `docs/operations-rules.md#1.1 等级与时限（一期基线，可配置但默认值冻结）` | 8–18 | SLA 等级与响应/解决时限 | 读：SLA 任务；不读：核心闭环 |
| 1.2 计时与停表 | `docs/operations-rules.md#1.2 计时与停表` | 19–28 | SLA 计时与暂停停表规则 | 读：SLA/暂停时长相关；不读：核心闭环 |
| 1.3 定时任务 | `docs/operations-rules.md#1.3 定时任务` | 29–38 | SLA 定时检查与通知任务 | 读：SLA 定时任务；不读：核心闭环 |
| 2. 通知（一期：仅站内 `in_app`） | `` docs/operations-rules.md#2. 通知（一期：仅站内 `in_app`） `` | 39–77 | 站内通知总标题 | 读：通知任务；不读：核心闭环 |
| 2.1 事件通知（实时，每条业务事件一次） | `docs/operations-rules.md#2.1 事件通知（实时，每条业务事件一次）` | 45–66 | 各业务事件的实时通知接收人 | 读：通知任务；不读：核心闭环 |
| 2.2 定时/升级通知 | `docs/operations-rules.md#2.2 定时/升级通知` | 67–72 | 定时与升级通知规则 | 读：通知/SLA 任务；不读：核心闭环 |
| 2.3 幂等 | `docs/operations-rules.md#2.3 幂等` | 73–77 | 通知幂等与去重键 | 读：通知任务；不读：核心闭环 |
| 3. 报表口径（一期） | `docs/operations-rules.md#3. 报表口径（一期）` | 78–123 | 报表口径总标题 | 读：报表任务；不读：核心闭环 |
| 3.0 统一口径名称（v13，冻结） | `docs/operations-rules.md#3.0 统一口径名称（v13，冻结）` | 82–84 | 报表统一口径命名 | 读：报表任务；不读：核心闭环 |
| 3.1 工单统计范围（通用） | `docs/operations-rules.md#3.1 工单统计范围（通用）` | 85–89 | 报表工单统计范围 | 读：报表任务；不读：核心闭环 |
| 3.2 MTTR（平均维修时间） | `docs/operations-rules.md#3.2 MTTR（平均维修时间）` | 90–96 | MTTR 计算口径 | 读：报表任务；不读：核心闭环 |
| 3.3 停机时长与停机率 | `docs/operations-rules.md#3.3 停机时长与停机率` | 97–102 | 停机时长与停机率口径 | 读：报表任务；不读：核心闭环 |
| 3.4 故障排行 | `docs/operations-rules.md#3.4 故障排行` | 103–107 | 故障排行统计口径 | 读：报表任务；不读：核心闭环 |
| 3.5 备件消耗 | `docs/operations-rules.md#3.5 备件消耗` | 108–113 | 备件消耗统计口径 | 读：报表任务；不读：核心闭环 |
| 3.6 SLA 达成率 | `docs/operations-rules.md#3.6 SLA 达成率` | 114–120 | SLA 达成率口径 | 读：报表任务；不读：核心闭环 |
| 3.7 工作台（实时快照，非区间报表） | `docs/operations-rules.md#3.7 工作台（实时快照，非区间报表）` | 121–123 | 工作台实时快照口径 | 读：工作台任务；不读：核心闭环 |

#### `docs/testing.md`

全文 351 行。用途：测试设计：并发、E2E、业务规则、第二/三轮审计回归、Agent 评测与验收门槛。何时读：按用例编号查对应小节。何时不读：不整篇通读；只读本单相关用例小节。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 测试对象分开命名 | `docs/testing.md#1. 测试对象分开命名` | 6–16 | 规则/E2E/夹具等测试对象命名约定 | 读：新增测试类或夹具命名时；不读：只查具体用例 |
| 2. 测试用例模板 | `docs/testing.md#2. 测试用例模板` | 17–20 | 测试用例书写模板 | 读：补测试文档格式时；不读：直接编码测试 |
| 3. 时钟注入 | `docs/testing.md#3. 时钟注入` | 21–26 | 固定时钟注入约定 | 读：涉及时间/暂停时长测试；不读：无时间断言测试 |
| 4. 并发测试（唯一预期） | `docs/testing.md#4. 并发测试（唯一预期）` | 27–56 | C-01~C-20 并发场景与唯一预期 | 读：编写/复核并发测试或锁顺序；不读：无并发场景的切片 |
| 5. 端到端场景（固定数据） | `docs/testing.md#5. 端到端场景（固定数据）` | 57–69 | E2E-01~05 与 A-01 固定数据与最终断言 | 读：端到端/验收测试；不读：单元级规则实现 |
| 6. 业务规则测试（补充） | `docs/testing.md#6. 业务规则测试（补充）` | 70–255 | 业务规则测试总标题 | 读：不单独读正文，按 6.1–6.12 读；不读：不要整段读取 |
| 6.1 状态机、维修周期与返工 | `docs/testing.md#6.1 状态机、维修周期与返工` | 72–86 | 状态迁移、周期、暂停/恢复、取消与返工用例 | 读：工单状态机/暂停/开工/取消任务；不读：库存/认证任务 |
| 6.2 安全许可 | `docs/testing.md#6.2 安全许可` | 87–99 | 安全许可提交/审批/版本用例 | 读：安全许可任务；不读：其他任务 |
| 6.3 重复工单、故障类型与疑似重复 | `docs/testing.md#6.3 重复工单、故障类型与疑似重复` | 100–111 | 建单去重、故障类型解析、疑似重复裁决用例 | 读：建单/告警接入任务；不读：其他任务 |
| 6.4 备件、库存不变量与并发 | `docs/testing.md#6.4 备件、库存不变量与并发` | 112–142 | 发料/退库/释放/取消闭包用例与 I-01~I-06 | 读：库存写操作、取消闭包与库存断言；不读：非库存任务 |
| 6.5 维修记录、验收、附件、更正 | `docs/testing.md#6.5 维修记录、验收、附件、更正` | 143–155 | 维修记录、验收、附件与更正用例 | 读：验收/关单/附件/更正任务；不读：库存/认证任务 |
| 6.6 转单 | `docs/testing.md#6.6 转单` | 156–163 | 转单申请与审批用例 | 读：转单任务；不读：非转单切片 |
| 6.7 停机与设备状态 | `docs/testing.md#6.7 停机与设备状态` | 164–175 | 停机开始/回拨/结束/primary 提升与设备状态用例 | 读：停机、验收结束停机、取消重算任务；不读：其他任务 |
| 6.8 幂等（全写操作，租约 + fencing） | `docs/testing.md#6.8 幂等（全写操作，租约 + fencing）` | 176–195 | 全写接口幂等、租约接管、失败清理与两轮审计严格请求/空体/锁重试回归 | 读：接入/测试幂等时；不读：只读查询 |
| 6.9 登录、JWT 与权限 | `docs/testing.md#6.9 登录、JWT 与权限` | 196–202 | 登录锁定、JWT 校验、密钥轮换与越权数据范围用例 | 读：认证/权限/数据范围任务；不读：其他任务 |
| 6.10 SLA、通知与报表 | `docs/testing.md#6.10 SLA、通知与报表` | 203–222 | SLA、通知、报表测试用例（后置） | 读：后置功能任务；不读：核心闭环切片 |
| 6.11 人工报修事件与取消闭环 | `docs/testing.md#6.11 人工报修事件与取消闭环` | 223–229 | 人工报修落库、事件时间与取消闭包用例 | 读：建单/取消任务；不读：其他任务 |
| 6.12 Agent 复核状态机、重开与并发 | `docs/testing.md#6.12 Agent 复核状态机、重开与并发` | 230–243 | Agent 复核/重开与并发用例 | 读：AI 助手任务；不读：核心闭环 |
| 6.13 第三轮审计回归（P1-01～P3-02） | `docs/testing.md#6.13 第三轮审计回归（P1-01～P3-02）` | 244–255 | 第三轮 11 项审计修复的回归与真实 MySQL 升级测试用例 | 读：复核第三轮审计修复或编写回归测试时；不读：常规业务切片 |
| 7. 故障注入（Agent/工具）与状态唯一断言 | `docs/testing.md#7. 故障注入（Agent/工具）与状态唯一断言` | 256–291 | Agent/工具故障注入与状态唯一断言 | 读：AI 助手或故障恢复测试；不读：核心闭环实现 |
| 8. Agent/RAG 评测（明确 local_only 排除） | `docs/testing.md#8. Agent/RAG 评测（明确 local_only 排除）` | 292–314 | Agent/RAG 评测集与防泄漏要求 | 读：AI 助手评测任务；不读：业务后端切片 |
| 9. 总体通过标准（验收门槛，待执行） | `docs/testing.md#9. 总体通过标准（验收门槛，待执行）` | 315–327 | 一期总体通过标准与报告要求 | 读：阶段验收/总验收复核；不读：单个接口实现 |
| 10. 怎么跑 | `docs/testing.md#10. 怎么跑` | 328–333 | 测试运行命令与说明 | 读：首次运行测试/环境问题；不读：已熟悉运行方式 |
| 11. 契约/恢复/前端/安全/非功能测试（v14 补齐，合并前门槛） | `docs/testing.md#11. 契约/恢复/前端/安全/非功能测试（v14 补齐，合并前门槛）` | 334–351 | 合并前契约、恢复、前端、安全与非功能测试门槛 | 读：合并前检查/非功能验证；不读：日常业务切片 |

#### `docs/contracts/phase1-decisions.md`

全文 171 行。用途：第一阶段冻结决策：equipment_type、规范化边界、审计、时间戳、投影 DTO 与第一/二/三轮独立审计硬化。何时读：编写审计字段、时间戳更新、工单投影、幂等/解析/媒体类型、第二/三轮状态机/库存/停机口径或升级迁移前。何时不读：不整篇通读；按 #03/#04/#05/§6/§7/§8 对应小节读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. `equipment_type` 建模方式（#01） | `` docs/contracts/phase1-decisions.md#1. `equipment_type` 建模方式（#01） `` | 6–16 | 冻结 equipment_type 采用独立引用表 | 读：建表/迁移或设备类型字段建模；不读：其他业务切片 |
| 2. 规范化 JSON 边界规则（#02） | `docs/contracts/phase1-decisions.md#2. 规范化 JSON 边界规则（#02）` | 17–30 | 重复键、BOM、query 空值等规范化边界 | 读：实现/核对 canonicalization 或幂等哈希；不读：普通业务接口 |
| 3. 审计 action 命名与 before/after 结构（#03） | `docs/contracts/phase1-decisions.md#3. 审计 action 命名与 before/after 结构（#03）` | 31–78 | 审计 action 命名与字段总标题 | 读：不单独读正文，直接读 3.1/3.2；不读：不需要审计字段时 |
| 3.1 通用约定 | `docs/contracts/phase1-decisions.md#3.1 通用约定` | 33–42 | 审计 object_type、截断、脱敏与事务约定 | 读：写审计字段前；不读：不涉及审计的只读任务 |
| 3.2 action 与字段集合 | `docs/contracts/phase1-decisions.md#3.2 action 与字段集合` | 43–78 | 各业务动作审计 before/after 固定字段表 | 读：实现任何写接口审计或审计断言测试；不读：纯只读查询 |
| 4. 时间戳更新语义（#04） | `docs/contracts/phase1-decisions.md#4. 时间戳更新语义（#04）` | 79–101 | 各迁移路径的时间戳/暂停快照更新表 | 读：暂停、恢复、验收、返工、取消相关任务；不读：不写时间字段的任务 |
| 5. 第一阶段工单投影 DTO（#05） | `docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）` | 102–127 | 四角色工单投影字段集合与 403/404 口径 | 读：工单查询、详情、子资源投影任务；不读：命令写接口内部实现 |
| 6. 第一轮独立审计硬化决策（2026-12-20） | `docs/contracts/phase1-decisions.md#6. 第一轮独立审计硬化决策（2026-12-20）` | 128–138 | 严格 JSON、规范化/query、媒体类型前置、V2 幂等排序、claim 前校验与执行器/事务配置 | 读：复核审计修复、异常路径或幂等配置时；不读：常规业务切片 |
| 7. 第二轮独立审计决策（2026-12-21，基于 `d4cf14b`） | `` docs/contracts/phase1-decisions.md#7. 第二轮独立审计决策（2026-12-21，基于 `d4cf14b`） `` | 139–156 | F-01～F-11 修复与 R-01/R-02/R-03 口径冻结（暂停基线、设备状态、锁后取时、库存上限/审计、空体、整事务重试、回滚测试） | 读：复核第二轮审计修复、冻结口径或回归测试时；不读：常规业务切片 |
| 8. 第三轮独立审计决策（2026-12-21，基于 `709406e`） | `` docs/contracts/phase1-decisions.md#8. 第三轮独立审计决策（2026-12-21，基于 `709406e`） `` | 157–171 | P1-01～P3-02 修复与 V4/V5/V6 迁移决策（媒体协商、快照复用、暂停基线重建、取消锁阶段、状态历史约束、事件窗口复核、未来停机升级、验收边界、许可预检、空体、库存上限顺序） | 读：复核第三轮审计修复或升级迁移时；不读：常规业务切片 |

#### `docs/contracts/canonicalization.md`

全文 116 行。用途：规范化与哈希规范及 golden vectors 格式（含 12 组审计硬化向量）。何时读：实现或复核请求哈希/向量时。何时不读：不涉及哈希的业务切片不读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 编码与通用错误 | `docs/contracts/canonicalization.md#1. 编码与通用错误` | 7–16 | UTF-8 无 BOM 编码、通用错误与孤立代理拒绝 | 读：实现哈希/规范化前；不读：常规业务切片 |
| 2. 规范化 JSON（`canonical_json`） | `` docs/contracts/canonicalization.md#2. 规范化 JSON（`canonical_json`） `` | 17–44 | canonical_json 总标题 | 读：不单独读正文，读 2.1/2.2；不读：不涉及哈希 |
| 2.1 解析规则 | `docs/contracts/canonicalization.md#2.1 解析规则` | 21–26 | JSON 解析阶段规则（重复键/BOM 等） | 读：实现规范化解析；不读：不涉及哈希 |
| 2.2 输出规则 | `docs/contracts/canonicalization.md#2.2 输出规则` | 27–44 | 规范化 JSON 输出格式 | 读：实现规范化输出/向量复核；不读：不涉及哈希 |
| 3. 文本规范化（`text_hash` / `excerpt_hash`） | `` docs/contracts/canonicalization.md#3. 文本规范化（`text_hash` / `excerpt_hash`） `` | 45–54 | text_hash/excerpt_hash 的文本规范化 | 读：AI 摘录哈希；不读：核心闭环哈希 |
| 4. 规范化 query | `docs/contracts/canonicalization.md#4. 规范化 query` | 55–66 | 规范化 query 排序、编码与 ASCII 十六进制限制 | 读：request_hash 计算；不读：不涉及哈希 |
| 5. 请求哈希 `request_hash` | `` docs/contracts/canonicalization.md#5. 请求哈希 `request_hash` `` | 67–81 | request_hash 拼接与算法 | 读：幂等执行器/请求哈希实现；不读：不涉及幂等 |
| 6. 哈希类型汇总 | `docs/contracts/canonicalization.md#6. 哈希类型汇总` | 82–93 | 全部哈希类型与输入字节汇总 | 读：核对某哈希定义时；不读：不涉及哈希 |
| 7. Golden vectors 格式 | `docs/contracts/canonicalization.md#7. Golden vectors 格式` | 94–112 | 跨语言 golden vectors 格式与 12 组硬化向量 | 读：复核/新增向量；不读：常规业务切片 |
| 8. 校验方式 | `docs/contracts/canonicalization.md#8. 校验方式` | 113–116 | golden vectors 独立参考与 Java 向量校验 | 读：总验收复核 hash vectors 时；不读：常规业务切片 |

#### `docs/data-license.md`

全文 120 行。用途：数据与许可：语料、索引、许可矩阵、评测与禁止事项。何时读：AI 助手或语料引入相关任务。何时不读：后端核心闭环任务不读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 一、一期范围与数据规模 | `docs/data-license.md#一、一期范围与数据规模` | 6–11 | 一期数据范围与规模 | 读：数据/许可任务；不读：业务代码任务 |
| 二、RAG 语料（一期基线） | `docs/data-license.md#二、RAG 语料（一期基线）` | 12–26 | RAG 语料组成与基线 | 读：AI/数据许可任务；不读：核心闭环 |
| 三、PDF 提取实测（pypdf） | `docs/data-license.md#三、PDF 提取实测（pypdf）` | 27–39 | PDF 提取实测结果 | 读：RAG 建库调研；不读：核心闭环 |
| 四、持久化索引设计（一期） | `docs/data-license.md#四、持久化索引设计（一期）` | 40–61 | SQLite FTS5 持久化索引设计 | 读：AI/RAG 任务；不读：核心闭环 |
| 五、许可矩阵（细化，带三态） | `docs/data-license.md#五、许可矩阵（细化，带三态）` | 62–85 | 数据许可三态矩阵 | 读：数据许可/AI 任务；不读：核心闭环 |
| 五之二、许可证据 manifest（不重新分发原文，v14） | `docs/data-license.md#五之二、许可证据 manifest（不重新分发原文，v14）` | 86–94 | 许可证据 manifest 规则 | 读：数据许可审计；不读：核心闭环 |
| 六、评测集与防泄漏（两组评测分开） | `docs/data-license.md#六、评测集与防泄漏（两组评测分开）` | 95–112 | RAG 评测集与防泄漏要求 | 读：AI 评测任务；不读：核心闭环 |
| 七、禁止事项 | `docs/data-license.md#七、禁止事项` | 113–120 | 数据许可禁止事项 | 读：引入语料/文档前；不读：普通代码任务 |

### 2. 工程与流程文档

#### `docs/agents/issue-tracker.md`

全文 31 行。用途：本地 Markdown issue tracker 约定与 Context Pack 要求。何时读：创建或维护 issue 时。何时不读：实现代码任务不读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 约定 | `docs/agents/issue-tracker.md#约定` | 5–13 | issue/spec 文件命名、状态行与 Context Pack 约定 | 读：创建或维护 issue 时；不读：实现代码任务 |
| 技能要求“发布到 issue tracker”时 | `docs/agents/issue-tracker.md#技能要求“发布到 issue tracker”时` | 14–17 | 发布新 issue 的操作位置 | 读：创建新 issue；不读：读取已有 issue |
| 技能要求“获取对应工单”时 | `docs/agents/issue-tracker.md#技能要求“获取对应工单”时` | 18–21 | 获取 issue 的读取方式 | 读：查找/读取 issue 时；不读：已拿到 issue 文件 |
| Wayfinding 操作 | `docs/agents/issue-tracker.md#Wayfinding 操作` | 22–31 | wayfinder map 与子工单规则 | 读：使用 /wayfinder 时；不读：普通实现类工单 |

#### `docs/agents/triage-labels.md`

全文 15 行。用途：五类分诊标签映射。何时读：分诊打标签时。何时不读：普通实现不读。

无二级/三级标题；整篇较短，需要时读全文即可。

#### `docs/agents/progressive-disclosure.md`

全文 35 行。用途：渐进式文档披露操作协议。何时读：开工读 Context Pack 前或新建实现类工单时。何时不读：已熟悉协议且按 Context Pack 执行时不读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 开工顺序 | `docs/agents/progressive-disclosure.md#1. 开工顺序` | 5–10 | 开工读取顺序与禁止整篇通读规则 | 读：每次开工前；不读：已熟悉协议 |
| 2. 读取一个 `path#Heading` | `` docs/agents/progressive-disclosure.md#2. 读取一个 `path#Heading` `` | 11–16 | Grep 定位标题 + Read offset/limit 的精确读法 | 读：第一次按锚点读文档前；不读：已按此执行 |
| 3. 证据不足时的升级 | `docs/agents/progressive-disclosure.md#3. 证据不足时的升级` | 17–24 | 升级读取的边界、并行上限与明确不读 | 读：需要扩大读取范围时；不读：Context Pack 已足够 |
| 4. 代码探索 | `docs/agents/progressive-disclosure.md#4. 代码探索` | 25–29 | 代码定位与读取约定 | 读：探索代码前；不读：无需查代码 |
| 5. 新增实现类工单要求 | `docs/agents/progressive-disclosure.md#5. 新增实现类工单要求` | 30–35 | Context Pack 格式与校验命令 | 读：新建实现类工单时；不读：实现已有工单 |

#### `docs/agents/domain.md`

全文 51 行。用途：领域文档探索约定（GLOSSARY/ADR）。何时读：领域建模或探索代码库前。何时不读：普通实现任务不读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 探索之前先读这些 | `docs/agents/domain.md#探索之前先读这些` | 5–12 | 探索前读取 GLOSSARY/ADR 的提示 | 读：领域建模/探索前；不读：普通实现任务 |
| 文件结构 | `docs/agents/domain.md#文件结构` | 13–40 | 单/多上下文仓库文档结构示例 | 读：配置领域文档结构时；不读：已有结构时 |
| 使用术语表的词汇 | `docs/agents/domain.md#使用术语表的词汇` | 41–46 | 术语表使用要求 | 读：写领域术语时；不读：普通实现 |
| 标注 ADR 冲突 | `docs/agents/domain.md#标注 ADR 冲突` | 47–51 | ADR 冲突标注方式 | 读：与 ADR 冲突时；不读：无冲突时 |

### 3. 历史与研究资料

#### `docs/archive/pre-coding-audit.md`

全文 215 行。用途：v13 修订依据的外部编码前审计原始记录。何时读：追溯审计项结论与历史背景时。何时不读：日常实现与验收不读（结论已并入冻结文档）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 审计范围与结论 | `docs/archive/pre-coding-audit.md#审计范围与结论` | 3–19 | 审计范围与总体结论 | 读：追溯审计背景时；不读：日常实现与验收 |
| 放行评分 | `docs/archive/pre-coding-audit.md#放行评分` | 9–19 | 编码前审计评分 | 读：了解审计结论时；不读：日常实现与验收 |
| P0 级阻塞项 | `docs/archive/pre-coding-audit.md#P0 级阻塞项` | 20–72 | P0 阻塞项总标题 | 读：不单独读，按具体项读；不读：日常实现 |
| P0-01 疑似重复的“判定为不同问题”没有业务结果 | `docs/archive/pre-coding-audit.md#P0-01 疑似重复的“判定为不同问题”没有业务结果` | 22–29 | 记录 P0-01 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P0-02 验收附件流程无法按现有接口完成 | `docs/archive/pre-coding-audit.md#P0-02 验收附件流程无法按现有接口完成` | 30–37 | 记录 P0-02 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P0-03 API 路由与查询默认值存在直接冲突 | `docs/archive/pre-coding-audit.md#P0-03 API 路由与查询默认值存在直接冲突` | 38–50 | 记录 P0-03 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P0-04 领域模型还不能直接落成一致数据库 | `docs/archive/pre-coding-audit.md#P0-04 领域模型还不能直接落成一致数据库` | 51–58 | 记录 P0-04 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P0-05 Java、Python 和模拟器没有共同的可执行哈希规范 | `docs/archive/pre-coding-audit.md#P0-05 Java、Python 和模拟器没有共同的可执行哈希规范` | 59–66 | 记录 P0-05 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P0-06 事件时间可以破坏去重和停机统计 | `docs/archive/pre-coding-audit.md#P0-06 事件时间可以破坏去重和停机统计` | 67–72 | 记录 P0-06 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1 级高风险项 | `docs/archive/pre-coding-audit.md#P1 级高风险项` | 73–176 | P1 高风险项总标题 | 读：不单独读，按具体项读；不读：日常实现 |
| P1-01 Agent 内部接口没有服务认证 | `docs/archive/pre-coding-audit.md#P1-01 Agent 内部接口没有服务认证` | 75–80 | 记录 P1-01 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-02 可选输入防泄漏与“local_only 不外发”目标不一致 | `docs/archive/pre-coding-audit.md#P1-02 可选输入防泄漏与“local_only 不外发”目标不一致` | 81–86 | 记录 P1-02 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-03 Allowlist 不能证明完整引用元数据，也不能可靠绑定许可变更 | `docs/archive/pre-coding-audit.md#P1-03 Allowlist 不能证明完整引用元数据，也不能可靠绑定许可变更` | 87–92 | 记录 P1-03 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-04 认证和外围安全控制不完整 | `docs/archive/pre-coding-audit.md#P1-04 认证和外围安全控制不完整` | 93–98 | 记录 P1-04 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-05 附件幂等和崩溃恢复仍有文件竞态 | `docs/archive/pre-coding-audit.md#P1-05 附件幂等和崩溃恢复仍有文件竞态` | 99–104 | 记录 P1-05 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-06 数据模型控制词汇和引用关系不足 | `docs/archive/pre-coding-audit.md#P1-06 数据模型控制词汇和引用关系不足` | 105–110 | 记录 P1-06 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-07 转单和安全许可请求缺少完整校验 | `docs/archive/pre-coding-audit.md#P1-07 转单和安全许可请求缺少完整校验` | 111–116 | 记录 P1-07 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-08 库存关闭语义需要明确 | `docs/archive/pre-coding-audit.md#P1-08 库存关闭语义需要明确` | 117–122 | 记录 P1-08 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-09 报表历史结果会随当前状态变化 | `docs/archive/pre-coding-audit.md#P1-09 报表历史结果会随当前状态变化` | 123–128 | 记录 P1-09 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-10 AI 复核“补证据”没有补证据的数据通道 | `docs/archive/pre-coding-audit.md#P1-10 AI 复核“补证据”没有补证据的数据通道` | 129–134 | 记录 P1-10 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-11 AI 输出与备件建议没有领域校验 | `docs/archive/pre-coding-audit.md#P1-11 AI 输出与备件建议没有领域校验` | 135–140 | 记录 P1-11 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-12 `order_no`、ID 和精度没有可执行约定 | `` docs/archive/pre-coding-audit.md#P1-12 `order_no`、ID 和精度没有可执行约定 `` | 141–146 | 记录 P1-12 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-13 API 契约不够机器可执行 | `docs/archive/pre-coding-audit.md#P1-13 API 契约不够机器可执行` | 147–152 | 记录 P1-13 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-14 依赖版本没有锁定，也没有兼容性证据 | `docs/archive/pre-coding-audit.md#P1-14 依赖版本没有锁定，也没有兼容性证据` | 153–158 | 记录 P1-14 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-15 运行、备份和发布方案不完整 | `docs/archive/pre-coding-audit.md#P1-15 运行、备份和发布方案不完整` | 159–164 | 记录 P1-15 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-16 测试覆盖面仍不能证明可上线 | `docs/archive/pre-coding-audit.md#P1-16 测试覆盖面仍不能证明可上线` | 165–170 | 记录 P1-16 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P1-17 数据许可记录不可复现 | `docs/archive/pre-coding-audit.md#P1-17 数据许可记录不可复现` | 171–176 | 记录 P1-17 的问题与修订结论 | 读：追溯该审计项时；不读：日常实现与验收（结论已并入冻结文档） |
| P2 级完善项 | `docs/archive/pre-coding-audit.md#P2 级完善项` | 177–186 | P2 完善项摘要 | 读：了解非阻塞完善项时；不读：日常实现 |
| 编码前必须完成的放行门 | `docs/archive/pre-coding-audit.md#编码前必须完成的放行门` | 187–212 | 六道编码前放行门总览 | 读：核对放行门历史表述时；不读：日常实现（现行要求见 design §9） |
| 门一，产品决策闭环 | `docs/archive/pre-coding-audit.md#门一，产品决策闭环` | 189–192 | 记录门一，产品决策闭环的审计要求 | 读：追溯编码前放行门历史表述时；不读：日常实现（现行要求见 design §9） |
| 门二，生成式契约 | `docs/archive/pre-coding-audit.md#门二，生成式契约` | 193–196 | 记录门二，生成式契约的审计要求 | 读：追溯编码前放行门历史表述时；不读：日常实现（现行要求见 design §9） |
| 门三，跨语言一致性 | `docs/archive/pre-coding-audit.md#门三，跨语言一致性` | 197–200 | 记录门三，跨语言一致性的审计要求 | 读：追溯编码前放行门历史表述时；不读：日常实现（现行要求见 design §9） |
| 门四，安全与许可 | `docs/archive/pre-coding-audit.md#门四，安全与许可` | 201–204 | 记录门四，安全与许可的审计要求 | 读：追溯编码前放行门历史表述时；不读：日常实现（现行要求见 design §9） |
| 门五，真实可验收资产 | `docs/archive/pre-coding-audit.md#门五，真实可验收资产` | 205–208 | 记录门五，真实可验收资产的审计要求 | 读：追溯编码前放行门历史表述时；不读：日常实现（现行要求见 design §9） |
| 门六，依赖与运行验证 | `docs/archive/pre-coding-audit.md#门六，依赖与运行验证` | 209–212 | 记录门六，依赖与运行验证的审计要求 | 读：追溯编码前放行门历史表述时；不读：日常实现（现行要求见 design §9） |
| 审计备注 | `docs/archive/pre-coding-audit.md#审计备注` | 213–215 | 审计补充说明 | 读：追溯审计上下文时；不读：日常实现与验收 |

#### `docs/research/core-architecture.md`

全文 361 行。用途：架构调研：范围、所有权、候选方案与交付物清单。何时读：追溯选型取舍与调研结论时。何时不读：日常实现不读（事实来源以 docs 冻结文档为准）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 第一阶段范围 | `docs/research/core-architecture.md#1. 第一阶段范围` | 7–35 | 调研版第一阶段范围 | 读：了解方案取舍背景时；不读：事实来源以 design 为准 |
| 1.1 纳入实现（核心闭环） | `docs/research/core-architecture.md#1.1 纳入实现（核心闭环）` | 9–22 | 调研时纳入核心闭环的功能 | 读：了解调研范围；不读：已按 design 实施 |
| 1.2 明确后置 | `docs/research/core-architecture.md#1.2 明确后置` | 23–35 | 调研时明确后置的功能 | 读：了解调研范围；不读：日常实现 |
| 2. 系统追踪：共享状态、所有者与写入路径 | `docs/research/core-architecture.md#2. 系统追踪：共享状态、所有者与写入路径` | 36–93 | 共享状态所有权与写入路径分析 | 读：理解锁顺序/所有权权衡时；不读：已按 api/domain-model 约定实现 |
| 2.1 共享状态所有权矩阵 | `docs/research/core-architecture.md#2.1 共享状态所有权矩阵` | 38–60 | 各共享状态的所有者与写路径矩阵 | 读：排查写路径归属时；不读：日常实现 |
| 2.2 全局加锁顺序（条件前缀，唯一） | `docs/research/core-architecture.md#2.2 全局加锁顺序（条件前缀，唯一）` | 61–68 | 调研版全局加锁顺序 | 读：与现行 api §6 对照时；不读：以 api §6/domain-model 为准 |
| 2.3 写用例 × 锁与写入矩阵 | `docs/research/core-architecture.md#2.3 写用例 × 锁与写入矩阵` | 69–93 | 写用例对应锁与写入路径矩阵 | 读：排查并发设计时；不读：日常实现 |
| 3. 两套候选方案 | `docs/research/core-architecture.md#3. 两套候选方案` | 94–243 | 候选架构方案总标题 | 读：了解选型取舍时；不读：日常实现 |
| 3.1 方案 A：领域所有权模块化单体 + 用例编排 + 显式事务脚本 | `docs/research/core-architecture.md#3.1 方案 A：领域所有权模块化单体 + 用例编排 + 显式事务脚本` | 96–193 | 方案 A 的模块化单体与事务脚本设计 | 读：了解备选方案；不读：日常实现 |
| 3.2 方案 B：状态机引擎 + 同步领域事件监听 + 聚合/JSON 精简表 | `docs/research/core-architecture.md#3.2 方案 B：状态机引擎 + 同步领域事件监听 + 聚合/JSON 精简表` | 194–229 | 方案 B 的状态机引擎与事件监听设计 | 读：了解备选方案；不读：日常实现 |
| 3.3 对比与推荐 | `docs/research/core-architecture.md#3.3 对比与推荐` | 230–243 | 两方案对比与推荐结论 | 读：了解选型理由；不读：日常实现 |
| 4. 推荐方案的实施骨架 | `docs/research/core-architecture.md#4. 推荐方案的实施骨架` | 244–292 | 推荐方案的实现骨架总标题 | 读：了解推荐落地结构时；不读：日常实现 |
| 4.1 请求与写事务链路 | `docs/research/core-architecture.md#4.1 请求与写事务链路` | 246–259 | 请求到写事务的链路设计 | 读：了解实现骨架；不读：日常实现 |
| 4.2 幂等记录细节 | `docs/research/core-architecture.md#4.2 幂等记录细节` | 260–269 | 调研版幂等记录细节 | 读：对照现行幂等设计时；不读：以 api §3 为准 |
| 4.3 身份、权限与数据范围 | `docs/research/core-architecture.md#4.3 身份、权限与数据范围` | 270–276 | 调研版身份权限落点 | 读：了解调研建议；不读：以 permissions 为准 |
| 4.4 状态机与业务规则落点 | `docs/research/core-architecture.md#4.4 状态机与业务规则落点` | 277–286 | 调研版状态机规则落点 | 读：了解调研建议；不读：以 design/domain-model 为准 |
| 4.5 技术落地约定 | `docs/research/core-architecture.md#4.5 技术落地约定` | 287–292 | 调研版技术落地约定 | 读：了解调研建议；不读：日常实现 |
| 5. 第一阶段交付物清单 | `docs/research/core-architecture.md#5. 第一阶段交付物清单` | 293–354 | 调研版交付物总标题 | 读：了解调研交付清单；不读：日常实现 |
| 5.1 DDL 与迁移 | `docs/research/core-architecture.md#5.1 DDL 与迁移` | 295–306 | 调研版 DDL/迁移交付物说明 | 读：追溯交付物来源时；不读：日常实现 |
| 5.2 OpenAPI 3.1 契约 | `docs/research/core-architecture.md#5.2 OpenAPI 3.1 契约` | 307–319 | 调研版 OpenAPI 契约交付物说明 | 读：追溯交付物来源时；不读：日常实现 |
| 5.3 哈希与规范化 golden vectors | `docs/research/core-architecture.md#5.3 哈希与规范化 golden vectors` | 320–325 | 调研版哈希与向量交付物说明 | 读：追溯交付物来源时；不读：日常实现 |
| 5.4 测试夹具清单 | `docs/research/core-architecture.md#5.4 测试夹具清单` | 326–341 | 调研版测试夹具清单 | 读：追溯夹具来源时；不读：日常实现 |
| 5.5 第一阶段验收点 | `docs/research/core-architecture.md#5.5 第一阶段验收点` | 342–354 | 调研版第一阶段验收点 | 读：了解调研验收点；不读：以 testing §9 为准 |
| 6. 需在门一/门二冻结的契约细节 | `docs/research/core-architecture.md#6. 需在门一/门二冻结的契约细节` | 355–361 | 调研时待冻结细节清单 | 读：追溯决策来源时；不读：日常实现 |

#### `docs/research/tech-stack-verification.md`

全文 96 行。用途：技术栈依赖版本核对记录。何时读：追溯依赖版本来源时。何时不读：日常实现不读（目标版本见 design §7）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 核对方法 | `docs/research/tech-stack-verification.md#核对方法` | 7–52 | 技术栈核对方法 | 读：了解版本验证方式时；不读：日常实现 |
| 核对结果 | `docs/research/tech-stack-verification.md#核对结果` | 53–82 | 依赖解析与兼容性核对结果 | 读：核对依赖版本来源时；不读：日常实现 |
| 失败项与待验证项 | `docs/research/tech-stack-verification.md#失败项与待验证项` | 83–90 | 未通过/待验证项 | 读：排查依赖风险时；不读：日常实现 |
| 结论摘要 | `docs/research/tech-stack-verification.md#结论摘要` | 91–96 | 技术栈核对结论 | 读：了解选型结论时；不读：日常实现 |

### 4. 索引自身

#### `docs/INDEX.md`

全文 368 行。用途：文档地图与标题锚点索引（本文件）。何时读：需要查找文档/确认锚点时。何时不读：已有 Context Pack 锚点时不必读。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 使用说明 | `docs/INDEX.md#使用说明` | 6–11 | 本索引的引用规则与行号快照声明 | 读：首次使用索引时；不读：已知锚点写法 |
| 文档地图 | `docs/INDEX.md#文档地图` | 12–368 | 文档地图总标题 | 读：寻找文档入口时；不读：已有精确锚点 |
| 1. 核心设计与契约 | `docs/INDEX.md#1. 核心设计与契约` | 14–224 | 设计、模型、API、权限、测试与契约文档分组 | 读：查核心事实来源时；不读：查流程/历史文档 |
| 2. 工程与流程文档 | `docs/INDEX.md#2. 工程与流程文档` | 225–266 | agents 流程文档与渐进式披露协议分组 | 读：查 agent 流程文档时；不读：查业务设计 |
| 3. 历史与研究资料 | `docs/INDEX.md#3. 历史与研究资料` | 267–353 | 审计历史与调研资料分组 | 读：追溯历史决策时；不读：日常实现 |
| 4. 索引自身 | `docs/INDEX.md#4. 索引自身` | 354–368 | 本索引文件自身条目 | 读：一般不需要；不读：日常任务 |

