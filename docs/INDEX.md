# EquipOps 文档索引（Docs Index）

> 本文件：docs/INDEX.md。行号只是快照，标题锚点才是稳定标识。
> 引用文档一律写反引号包裹的 `path#Heading`（标题文本与原文完全一致）；改文档后行号可能漂移，以标题匹配为准。本表由 `node tooling/docs/build-index.mjs` 生成，`node tooling/context-check/check.mjs` 校验锚点与覆盖，`node tooling/docs/check-links.mjs` 校验相对链接。
> 小节“用途/何时读”已有条目会从旧 INDEX 保留（可手工修订后重建），新增小节自动摘录正文；标有 `<!-- index:skip -->` 的标题仅作历史兼容锚点，不进入索引。

> 本文件小节锚点：
`docs/INDEX.md#使用说明`、`docs/INDEX.md#现行文档`、`docs/INDEX.md#归档文档（历史快照，不随代码更新）`

## 使用说明

- 先读当前工单的 `## Context Pack`，再按其中的 `path#Heading` 用 Grep 定位标题、Read 带 `offset`/`limit` 读取小节；协议见 `docs/agents/progressive-disclosure.md`。
- 本文件不复制任何业务正文，只列文档地图：每个文件下逐个列出二级/三级标题原文、稳定锚点写法、起止行号、一句话用途与何时读/何时不读。
- 行号范围为 `起始行–结束行`（含端点），结束于下一个同级或更高级标题之前；仅作快照参考。
- 现行文档是当前实现与契约口径；`docs/archive/` 是历史快照，只用于追溯，不作为事实来源。

## 现行文档

#### `docs/agents/domain.md`

全文 51 行。用途：domain.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 探索之前先读这些 | `docs/agents/domain.md#探索之前先读这些` | 5–12 | 探索前读取 GLOSSARY/ADR 的提示 | 读：领域建模/探索前；不读：普通实现任务 |
| 文件结构 | `docs/agents/domain.md#文件结构` | 13–40 | 单/多上下文仓库文档结构示例 | 读：配置领域文档结构时；不读：已有结构时 |
| 使用术语表的词汇 | `docs/agents/domain.md#使用术语表的词汇` | 41–46 | 术语表使用要求 | 读：写领域术语时；不读：普通实现 |
| 标注 ADR 冲突 | `docs/agents/domain.md#标注 ADR 冲突` | 47–51 | ADR 冲突标注方式 | 读：与 ADR 冲突时；不读：无冲突时 |

#### `docs/agents/issue-tracker.md`

全文 31 行。用途：issue-tracker.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 约定 | `docs/agents/issue-tracker.md#约定` | 5–13 | issue/spec 文件命名、状态行与 Context Pack 约定 | 读：创建或维护 issue 时；不读：实现代码任务 |
| 技能要求“发布到 issue tracker”时 | `docs/agents/issue-tracker.md#技能要求“发布到 issue tracker”时` | 14–17 | 发布新 issue 的操作位置 | 读：创建新 issue；不读：读取已有 issue |
| 技能要求“获取对应工单”时 | `docs/agents/issue-tracker.md#技能要求“获取对应工单”时` | 18–21 | 获取 issue 的读取方式 | 读：查找/读取 issue 时；不读：已拿到 issue 文件 |
| Wayfinding 操作 | `docs/agents/issue-tracker.md#Wayfinding 操作` | 22–31 | wayfinder map 与子工单规则 | 读：使用 /wayfinder 时；不读：普通实现类工单 |

#### `docs/agents/progressive-disclosure.md`

全文 35 行。用途：progressive-disclosure.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 开工顺序 | `docs/agents/progressive-disclosure.md#1. 开工顺序` | 5–10 | 开工读取顺序与禁止整篇通读规则 | 读：每次开工前；不读：已熟悉协议 |
| 2. 读取一个 `path#Heading` | ``docs/agents/progressive-disclosure.md#2. 读取一个 `path#Heading` `` | 11–16 | 1. 在目标文件中用 Grep 搜索标题原文（例如 ^### 4.2 工单），定位标题所在行。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 证据不足时的升级 | `docs/agents/progressive-disclosure.md#3. 证据不足时的升级` | 17–24 | 升级读取的边界、并行上限与明确不读 | 读：需要扩大读取范围时；不读：Context Pack 已足够 |
| 4. 代码探索 | `docs/agents/progressive-disclosure.md#4. 代码探索` | 25–29 | 代码定位与读取约定 | 读：探索代码前；不读：无需查代码 |
| 5. 新增实现类工单要求 | `docs/agents/progressive-disclosure.md#5. 新增实现类工单要求` | 30–35 | Context Pack 格式与校验命令 | 读：新建实现类工单时；不读：实现已有工单 |

#### `docs/agents/triage-labels.md`

全文 15 行。用途：triage-labels.md 文档。何时读：按需读对应小节（现行文档优先）。

（无二/三级标题）

#### `docs/ai-assistant.md`

全文 90 行。用途：现行只读 AI 辅助诊断实现：入口/权限、组件链路、模型配置、检索许可、响应、审计、前端与边界。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 边界与入口 | `docs/ai-assistant.md#1. 边界与入口` | 8–14 | 仅当前被指派维修工且工单为 in_progress 时可调用 POST /api/work-orders/{id}/advice；请求体可为空或… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 组件与链路 | `docs/ai-assistant.md#2. 组件与链路` | 15–36 | 前端 AgentAdviceCard | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 模型与运行配置 | `docs/ai-assistant.md#3. 模型与运行配置` | 37–48 | 默认关闭 thinking/reasoning（LLM_GENERATION_ENABLE_THINKING=false、LLM_JUDGE_E… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 检索与许可数据 | `docs/ai-assistant.md#4. 检索与许可数据` | 49–55 | 语料：11 份文档（2 份 AWS MIT-0 外部文档 + 7 份自编 SOP + 2 份留出不建索引文档），共 23 父块、67 子块；索引… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 输出与降级语义 | `docs/ai-assistant.md#5. 输出与降级语义` | 56–66 | AgentAdviceResponse 公开字段： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 数据表与审计 | `docs/ai-assistant.md#6. 数据表与审计` | 67–72 | MySQL 仅 agent_run（V10 建表，V11 增 sufficiency_judge json）：记录 actor/work_ord… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7. 前端呈现 | `docs/ai-assistant.md#7. 前端呈现` | 73–78 | frontend/src/components/AgentAdviceCard.vue 嵌入桌面工单详情和移动端维修工详情，仅当前被指派且 in… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8. 可观测性与验证 | `docs/ai-assistant.md#8. 可观测性与验证` | 79–84 | 指标：equipops_agent_advice_runs_total{status}、equipops_agent_model_calls_t… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9. 当前边界 | `docs/ai-assistant.md#9. 当前边界` | 85–90 | 只读诊断，不自动执行维修、不创建工单/备件预占、不修改状态。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/ai-evaluation.md`

全文 64 行。用途：现行 AI 评测：题库、指标、基线、复跑命令与人工语义对齐。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 语料与索引基线 | `docs/ai-evaluation.md#1. 语料与索引基线` | 5–10 | 语料 11 份：2 份 AWS 官方文档（MIT-0）、7 份自编合成 SOP、2 份留出文档（不建索引）。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 评测集 | `docs/ai-evaluation.md#2. 评测集` | 11–21 | 该小节规则与说明 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 指标与离线复跑 | `docs/ai-evaluation.md#3. 指标与离线复跑` | 22–52 | 3.1 检索 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3.1 检索 | `docs/ai-evaluation.md#3.1 检索` | 24–27 | 脚本 agent/scripts/eval_retrieval.py；指标：Recall@5、evidence_coverage@5、延迟与命中… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.2 生成 + 裁判端到端 | `docs/ai-evaluation.md#3.2 生成 + 裁判端到端` | 28–37 | 主脚本 agent/scripts/eval_generation.py（以及 eval_locked_ab.py 用于对照臂）： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.3 命令示例 | `docs/ai-evaluation.md#3.3 命令示例` | 38–52 | 在 agent/ 并激活 .venv 后： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4. 人工语义对齐 | `docs/ai-evaluation.md#4. 人工语义对齐` | 53–59 | 方式：对 20 道题（索引内 14 + 留出可答 4 + 留出不可答 2）的真实生成结果逐条核对每条 cause/step/part_sugge… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 评测结论与边界 | `docs/ai-evaluation.md#5. 评测结论与边界` | 60–64 | 检索阈值单独无法承担语义拒答（高分难负例与可答题重叠），线上用“阈值初筛 + 充分性裁判”组合；裁判失败 fail-closed。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/ai-sufficiency-judge.md`

全文 73 行。用途：现行生成前充分性裁判实现：输出校验、模型/超时/降级、审计与边界。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 目的与位置 | `docs/ai-sufficiency-judge.md#1. 目的与位置` | 5–22 | 单一检索阈值无法稳定区分“检索到相关片段”和“资料足以回答问题”的难负例。裁判位于 **检索后、生成前**，只判断本次实际发送的许可父块是否足以… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 输出与确定性校验 | `docs/ai-sufficiency-judge.md#2. 输出与确定性校验` | 23–38 | { | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 模型、超时与降级 | `docs/ai-sufficiency-judge.md#3. 模型、超时与降级` | 39–51 | 降级只发生在模型调用层；充分性判定结果不因降级而放宽。裁判失败时整体 status=failed、evidence_label=manual_r… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 与生成链路的区别 | `docs/ai-sufficiency-judge.md#4. 与生成链路的区别` | 52–61 | 该小节规则与说明 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 审计与可观测性 | `docs/ai-sufficiency-judge.md#5. 审计与可观测性` | 62–68 | agent_run.sufficiency_judge 保存：裁判 verdict、模型/降级模型、校验是否通过、耗时、错误类型、支持片段校验结… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 边界 | `docs/ai-sufficiency-judge.md#6. 边界` | 69–73 | 裁判只读当前请求片段，不利用历史会话，也不调用外部知识。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/api.md`

全文 298 行。用途：api.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 通用约定 | `docs/api.md#1. 通用约定` | 7–28 | API 前缀、时间/数值格式、分页、错误体、状态码与严格请求/媒体类型约定 | 读：新增/修改任何端点前；不读：已熟悉且只查具体端点 |
| 1.1 Java HTTP/API 错误码清单（响应体 `code`，仅列实际使用） | ``docs/api.md#1.1 Java HTTP/API 错误码清单（响应体 `code`，仅列实际使用） `` | 23–25 | AUTH_INVALID_CREDENTIALS(401)、AUTH_ACCOUNT_LOCKED(429)、AUTH_RATE_LIMITED… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.2 Agent 响应体 `error_code` 与 `display_reason` 清单 | ``docs/api.md#1.2 Agent 响应体 `error_code` 与 `display_reason` 清单 `` | 26–28 | MODEL_TIMEOUT、MODEL_RATE_LIMITED、MODEL_5XX、MODEL_BAD_REQUEST、MODEL_UNPAR… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2. 登录与 Cookie 会话（服务端会话 + CSRF） | `docs/api.md#2. 登录与 Cookie 会话（服务端会话 + CSRF）` | 29–62 | 账号存 user 表，密码只存 BCrypt 哈希；用户名 ^[a-z0-9_]{3,32}$ 小写规范化，密码 ≥8 位且含字母和数字；演示账… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 幂等规则（全写操作，租约 + fencing） | `docs/api.md#3. 幂等规则（全写操作，租约 + fencing）` | 63–93 | Idempotency-Key 格式、作用域、request_hash、租约 fencing、V2 大小写敏感与整事务锁重试 | 读：接入写接口幂等或排查幂等测试；不读：只读接口 |
| 4. 接口清单 | `docs/api.md#4. 接口清单` | 94–259 | 全部接口总标题 | 读：不单独读正文，按域读 4.1–4.7；不读：不要整段读取 |
| 4.1 扫码、设备与告警 | `docs/api.md#4.1 扫码、设备与告警` | 98–122 | 扫码解析、设备目录、故障类型、用户列表与告警接收接口 | 读：目录/扫码/告警接入任务；不读：与这些端点无关的切片 |
| 4.2 工单 | `docs/api.md#4.2 工单` | 123–157 | 全部工单命令与查询接口 | 读：所有工单状态推进与查询任务；不读：纯备件目录/认证任务 |
| 4.3 备件 | `docs/api.md#4.3 备件` | 158–170 | 备件目录、流水、补货、预占、发料、退库、释放接口 | 读：库存/备件写操作任务；不读：非库存任务 |
| 4.4 安全许可版本示例 | `docs/api.md#4.4 安全许可版本示例` | 171–192 | 安全许可版本请求/响应示例 | 读：实现安全许可接口需对照示例时；不读：其他工单接口 |
| 4.5 AI 助手 | `docs/api.md#4.5 AI 助手` | 193–219 | AI 建议、复核接口与错误语义 | 读：AI 助手任务；不读：核心闭环切片 |
| 4.6 通知与报表 | `docs/api.md#4.6 通知与报表` | 220–236 | SLA 报表已实现；通知/其他报表为后续设计；含 GET /api/audit-logs | 读：SLA/审计查询任务或确认后置项；不读：其他业务端点 |
| 4.7 工单详情与附件按角色投影（DTO，冻结） | `docs/api.md#4.7 工单详情与附件按角色投影（DTO，冻结）` | 237–259 | 四角色 DTO 投影与附件权限矩阵 | 读：工单详情/列表/子资源投影与附件任务；不读：命令写接口实现 |
| 5. Python Agent 内部接口（仅 Docker 内网，不对公网暴露） | `docs/api.md#5. Python Agent 内部接口（仅 Docker 内网，不对公网暴露）` | 260–276 | Agent 内部 /advise 等接口与响应格式 | 读：AI 助手任务；不读：Java 业务切片 |
| 6. 事务与并发约定（实现约束） | `docs/api.md#6. 事务与并发约定（实现约束）` | 277–298 | 全局加锁顺序、条件更新、死锁重试与停机/库存事务约束 | 读：涉及多表加锁或并发的写路径；不读：单表只读查询 |

#### `docs/architecture.md`

全文 79 行。用途：现行架构总览：11 个 Compose 服务、28 张 MySQL 表、端口、数据流、代码地图与实现边界。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 系统定位 | `docs/architecture.md#1. 系统定位` | 6–9 | EquipOps 是面向制造企业设备维修场景的演示级系统：四个角色通过桌面 Web 或手机 H5 完成“报修/告警 → 工单 → 派单/接单 →… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 运行时组件 | `docs/architecture.md#2. 运行时组件` | 10–34 | Docker Compose 共 11 个服务（9 个常驻 + 2 个一次性任务），仅 frontend 对外发布 HTTP 端口： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 核心数据流 | `docs/architecture.md#3. 核心数据流` | 35–56 | 3.1 工单与库存闭环 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3.1 工单与库存闭环 | `docs/architecture.md#3.1 工单与库存闭环` | 37–44 | 1. 扫码 / 手工报修 / 模拟告警 / 外部告警写 equipment_event 与 work_order_source_event，按 … | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.2 只读 AI 诊断 | `docs/architecture.md#3.2 只读 AI 诊断` | 45–48 | 入口仅 POST /api/work-orders/{id}/advice（当前被指派维修工且工单 in_progress）与 GET /api… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.3 遥测与实时推送 | `docs/architecture.md#3.3 遥测与实时推送` | 49–52 | 模拟器 → Mosquitto → backend MQTT 订阅落 equipment_event 并评估阈值滞回 → 告警/恢复事件与 al… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.4 可观测性 | `docs/architecture.md#3.4 可观测性` | 53–56 | backend Actuator/Micrometer 暴露 /actuator/prometheus 并生成结构化日志与 trace_id；P… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4. 代码地图 | `docs/architecture.md#4. 代码地图` | 57–74 | 该小节规则与说明 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 当前实现边界 | `docs/architecture.md#5. 当前实现边界` | 75–79 | 已实现：核心工单闭环、安全许可版本、备件库存与待退库、MQTT 遥测与告警周期、WebSocket 大屏、扫码/设备/审计/分析页、只读 AI … | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/README.md`

全文 31 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 归档规则 | `docs/archive/README.md#归档规则` | 5–12 | 带日期的一次性评测、诊断、复盘报告 → docs/archive/reports/； | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 文件映射 | `docs/archive/README.md#文件映射` | 13–31 | 归档文件与原位置、现行替代文档的映射表（新增归档须登记） | 读：查历史材料或确认归档替代关系时；不读：查现行实现 |

#### `docs/contracts/canonicalization.md`

全文 116 行。用途：canonicalization.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 编码与通用错误 | `docs/contracts/canonicalization.md#1. 编码与通用错误` | 7–16 | UTF-8 无 BOM 编码、通用错误与孤立代理拒绝 | 读：实现哈希/规范化前；不读：常规业务切片 |
| 2. 规范化 JSON（`canonical_json`） | ``docs/contracts/canonicalization.md#2. 规范化 JSON（`canonical_json`） `` | 17–44 | 用于 payload_hash、prompt_hash 以及 request_hash 的 body 段。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2.1 解析规则 | `docs/contracts/canonicalization.md#2.1 解析规则` | 21–26 | JSON 解析阶段规则（重复键/BOM 等） | 读：实现规范化解析；不读：不涉及哈希 |
| 2.2 输出规则 | `docs/contracts/canonicalization.md#2.2 输出规则` | 27–44 | 规范化 JSON 输出格式 | 读：实现规范化输出/向量复核；不读：不涉及哈希 |
| 3. 文本规范化（`text_hash` / `excerpt_hash`） | ``docs/contracts/canonicalization.md#3. 文本规范化（`text_hash` / `excerpt_hash`） `` | 45–54 | 输入以 U+FEFF 开头时拒绝（错误类别 BOM），其余按以下步骤依次执行： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 规范化 query | `docs/contracts/canonicalization.md#4. 规范化 query` | 55–66 | 规范化 query 排序、编码与 ASCII 十六进制限制 | 读：request_hash 计算；不读：不涉及哈希 |
| 5. 请求哈希 `request_hash` | ``docs/contracts/canonicalization.md#5. 请求哈希 `request_hash` `` | 67–81 | 仅适用于 JSON 写请求（multipart 附件上传公式不属于本期，留待附件阶段）： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 哈希类型汇总 | `docs/contracts/canonicalization.md#6. 哈希类型汇总` | 82–93 | 全部哈希类型与输入字节汇总 | 读：核对某哈希定义时；不读：不涉及哈希 |
| 7. Golden vectors 格式 | `docs/contracts/canonicalization.md#7. Golden vectors 格式` | 94–112 | 跨语言 golden vectors 格式与 12 组硬化向量 | 读：复核/新增向量；不读：常规业务切片 |
| 8. 校验方式 | `docs/contracts/canonicalization.md#8. 校验方式` | 113–116 | golden vectors 独立参考与 Java 向量校验 | 读：总验收复核 hash vectors 时；不读：常规业务切片 |

#### `docs/contracts/phase1-decisions.md`

全文 198 行。用途：phase1-decisions.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. `equipment_type` 建模方式（#01） | ``docs/contracts/phase1-decisions.md#1. `equipment_type` 建模方式（#01） `` | 7–17 | 采用**独立引用表**： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 规范化 JSON 边界规则（#02） | `docs/contracts/phase1-decisions.md#2. 规范化 JSON 边界规则（#02）` | 18–31 | 重复键、BOM、query 空值等规范化边界 | 读：实现/核对 canonicalization 或幂等哈希；不读：普通业务接口 |
| 3. 审计 action 命名与 before/after 结构（#03） | `docs/contracts/phase1-decisions.md#3. 审计 action 命名与 before/after 结构（#03）` | 32–79 | 审计 action 命名与字段总标题 | 读：不单独读正文，直接读 3.1/3.2；不读：不需要审计字段时 |
| 3.1 通用约定 | `docs/contracts/phase1-decisions.md#3.1 通用约定` | 34–43 | 审计 object_type、截断、脱敏与事务约定 | 读：写审计字段前；不读：不涉及审计的只读任务 |
| 3.2 action 与字段集合 | `docs/contracts/phase1-decisions.md#3.2 action 与字段集合` | 44–79 | 各业务动作审计 before/after 固定字段表 | 读：实现任何写接口审计或审计断言测试；不读：纯只读查询 |
| 4. 时间戳更新语义（#04） | `docs/contracts/phase1-decisions.md#4. 时间戳更新语义（#04）` | 80–102 | 各迁移路径的时间戳/暂停快照更新表 | 读：暂停、恢复、验收、返工、取消相关任务；不读：不写时间字段的任务 |
| 5. 第一阶段工单投影 DTO（#05） | `docs/contracts/phase1-decisions.md#5. 第一阶段工单投影 DTO（#05）` | 103–128 | 四角色工单投影字段集合与 403/404 口径 | 读：工单查询、详情、子资源投影任务；不读：命令写接口内部实现 |
| 6. 第一轮独立审计硬化决策（2026-12-20） | `docs/contracts/phase1-decisions.md#6. 第一轮独立审计硬化决策（2026-12-20）` | 129–139 | 严格 JSON、规范化/query、媒体类型前置、V2 幂等排序、claim 前校验与执行器/事务配置 | 读：复核审计修复、异常路径或幂等配置时；不读：常规业务切片 |
| 7. 第二轮独立审计决策（2026-12-21，基于 `d4cf14b`） | ``docs/contracts/phase1-decisions.md#7. 第二轮独立审计决策（2026-12-21，基于 `d4cf14b`） `` | 140–157 | 来源：提交 d4cf14b 的第二轮独立只读审计（状态机/取消/库存/停机切片，11 项：P1 3 / P2 7 / P3 1）及 R-01/R… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8. 第三轮独立审计决策（2026-12-21，基于 `709406e`） | ``docs/contracts/phase1-decisions.md#8. 第三轮独立审计决策（2026-12-21，基于 `709406e`） `` | 158–173 | 来源：提交 709406e 的第三轮独立只读审计（11 项：P1 3 / P2 6 / P3 2）。不改变冻结口径 R-01/R-02/R-03… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9. 第四轮独立审计决策（2026-12-21，基于 `d712c76`） | ``docs/contracts/phase1-decisions.md#9. 第四轮独立审计决策（2026-12-21，基于 `d712c76`） `` | 174–187 | 来源：提交 d712c76 的第四轮独立只读审计（9 项：P1 3 / P2 4 / P3 2）。不改变冻结口径 R-01/R-02/R-03，… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 10. 第五轮审计关闭确认修复决策（2026-12-21，基于 `f0f4a39`） | ``docs/contracts/phase1-decisions.md#10. 第五轮审计关闭确认修复决策（2026-12-21，基于 `f0f4a39`） `` | 188–198 | 来源：第四轮修复关闭确认复审（4 项 P2 / 3 项 P3）。不改变冻结口径 R-01/R-02/R-03，不修改 V1/V2/V3/V4/V… | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/data-license.md`

全文 56 行。用途：现行数据与许可：语料/许可见 manifest、SQLite 索引与 allowlist、脱敏边界与评测集。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 一、语料现状与许可矩阵 | `docs/data-license.md#一、语料现状与许可矩阵` | 6–20 | 许可三态：confirmed / review_required / local_only；license_tag：external_ok / … | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 二、许可证据 manifest | `docs/data-license.md#二、许可证据 manifest` | 21–27 | 路径：docs/licenses/manifest.jsonl（UTF-8 无 BOM，每行一条 JSON）。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 三、索引与 allowlist 设计（当前实现） | `docs/data-license.md#三、索引与 allowlist 设计（当前实现）` | 28–37 | 索引：Python 侧只读 SQLite agent/data/rag.sqlite3，由 agent/app/build_index.py（p… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 四、输入脱敏与防泄漏边界 | `docs/data-license.md#四、输入脱敏与防泄漏边界` | 38–43 | 当前实现：Java AgentContextBuilder 以规则 ai-redact-v1 对人员/联系方式等 PII 脱敏，记录 redac… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 五、评测集与防泄漏 | `docs/data-license.md#五、评测集与防泄漏` | 44–50 | 题库：agent/evals/ 共 70 题——A 组索引内 50 题（可答金标 60/60 含对照）、B 组留出 20 题（10 道不可答 +… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 六、禁止事项 | `docs/data-license.md#六、禁止事项` | 51–56 | 不把版权手册提交到公开仓库，不把版权/local_only 片段发给外部模型。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/deployment.md`

全文 144 行。用途：现行部署与运维手册：Compose 11 服务、启动顺序、配置矩阵、日常操作、SSH 隧道与排障。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 前置条件与范围 | `docs/deployment.md#1. 前置条件与范围` | 6–12 | Linux 主机（2C4G 及以上），Docker Engine + Compose v2（支持 depends_on.condition: s… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 容器清单 | `docs/deployment.md#2. 容器清单` | 13–32 | Compose 共 11 个服务：9 个常驻 + 2 个一次性任务（seed、rag-index）。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 启动顺序 | `docs/deployment.md#3. 启动顺序` | 33–40 | 1. mysql、mosquitto healthy 后启动 backend；backend 不等 rag-index（allowlist 缺失… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 配置矩阵（`.env`，模板 `.env.example`） | ``docs/deployment.md#4. 配置矩阵（`.env`，模板 `.env.example`） `` | 41–78 | .env 不入库，权限 600；scripts/compose-up.sh 首次生成随机密钥，已有 .env 保留，旧文件缺 GRAFANA_A… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 日常操作 | `docs/deployment.md#5. 日常操作` | 79–104 | 首次或改代码后（VM 上执行）：生成 .env（如不存在）→ 校验 → up -d --build → 等待 backend 健康与 seed … | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 监控三件套访问 | `docs/deployment.md#6. 监控三件套访问` | 105–123 | 监控端口只绑定 VM 127.0.0.1，本机通过 SSH 隧道访问： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7. 验收检查清单 | `docs/deployment.md#7. 验收检查清单` | 124–132 | 1. 干净重建后 docker compose -p equipops-ai ps：9 常驻 healthy/running，seed/rag-… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8. 常见问题 | `docs/deployment.md#8. 常见问题` | 133–141 | **seed/rag-index 非零**：docker compose -p equipops-ai logs seed 或 logs rag… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9. 边界 | `docs/deployment.md#9. 边界` | 142–144 | 演示栈为 HTTP 明文、内网匿名 MQTT、单实例 WebSocket；未做 TLS/WSS、MQTT 认证/ACL、镜像 digest 固定… | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/design.md`

全文 222 行。用途：design.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 范围 | `docs/design.md#1. 范围` | 15–21 | 界定一期范围与交付边界 | 读：确认某能力是否在一期；不读：已明确在范围内的小节实现细节 |
| 2. 角色与职责 | `docs/design.md#2. 角色与职责` | 22–32 | 四类角色的业务职责划分 | 读：首次理解业务角色；不读：查具体接口权限（看 permissions） |
| 3. 工单状态机 | `docs/design.md#3. 工单状态机` | 33–56 | 工单状态、暂停/返工/取消路径与关键定义 | 读：实现或核对任何状态迁移前；不读：只改只读查询/投影 |
| 4. 业务规则 | `docs/design.md#4. 业务规则` | 57–130 | 业务规则总标题 | 读：不单独读正文，直接读 4.1–4.6；不读：落地任务都应至少读相关小节 |
| 4.1 重复工单 | `docs/design.md#4.1 重复工单` | 59–75 | 同设备同故障去重、报修/告警并入与疑似重复裁决 | 读：建单、告警接入、重复裁决任务；不读：与建单无关的工单推进/查询 |
| 4.2 安全许可闸门 | `docs/design.md#4.2 安全许可闸门` | 76–87 | A/B/C 类许可检查项、判定与版本校验 | 读：安全许可提交/审批、开工/恢复校验任务；不读：库存或纯查询任务 |
| 4.3 备件 | `docs/design.md#4.3 备件` | 88–101 | 预占、发料、退库、释放、补货与取消闭包规则 | 读：所有库存/备件写操作与取消任务；不读：不涉及库存的工单迁移 |
| 4.4 停机与验收 | `docs/design.md#4.4 停机与验收` | 102–112 | 停机开始/结束、设备状态联动、验收与附件规则 | 读：验收、关单、停机与设备状态任务；不读：纯库存或安全许可任务 |
| 4.5 幂等、并发与认证 | `docs/design.md#4.5 幂等、并发与认证` | 113–119 | 幂等、并发冲突、登录认证的统一口径 | 读：新增写接口、接幂等执行器或认证任务；不读：无需写入的只读查询 |
| 4.6 SLA、通知与报表（冻结） | `docs/design.md#4.6 SLA、通知与报表（冻结）` | 120–125 | 精简 SLA/报表已实现；通知、80% 提醒与其他报表为后续设计；现行口径见 operations-rules.md | 读：做 SLA/报表或确认后置项时；不读：核心闭环实现任务 |
| 4.7 工业数据接入与实时告警（第二阶段） | `docs/design.md#4.7 工业数据接入与实时告警（第二阶段）` | 126–130 | MQTT 遥测、阈值告警/周期恢复与 WebSocket 实时推送设计边界 | 读：改工业接入、告警联动或实时大屏时；不读：纯核心工单/库存切片 |
| 5. AI 助手边界 | `docs/design.md#5. AI 助手边界` | 131–153 | AI 诊断助手只读边界、许可与复核流程 | 读：AI 助手任务（最后做）；不读：第 1–4 阶段业务切片 |
| 6. 测试与验收计划 | `docs/design.md#6. 测试与验收计划` | 154–163 | 规则、E2E、金标与 AI 评测的验收要求 | 读：规划阶段验收或确认测试范围；不读：实现单个接口细节（看 testing） |
| 7. 技术栈（一期） | `docs/design.md#7. 技术栈（一期）` | 164–172 | 一期技术栈目标版本 | 读：环境/依赖/构建配置任务；不读：业务逻辑实现 |
| 8. 许可与数据 | `docs/design.md#8. 许可与数据` | 173–179 | 数据与许可总体原则 | 读：涉及许可/数据引用时；不读：与数据许可无关的代码 |
| 9. 编码前放行门（v13 建立，v14 沿用） | `docs/design.md#9. 编码前放行门（v13 建立，v14 沿用）` | 180–196 | 编码前六道放行门与资产清单 | 读：总验收或核对放行资产时；不读：前置资产已完成后的日常切片 |
| 10. 非功能需求与约束（一期，第十轮补充） | `docs/design.md#10. 非功能需求与约束（一期，第十轮补充）` | 197–215 | 性能、安全等非功能约束 | 读：涉及非功能/部署约束时；不读：普通业务接口实现 |
| 本地开发环境 | `docs/design.md#本地开发环境` | 206–215 | 本地开发环境约定 | 读：搭建本地环境时；不读：业务实现 |
| 11. 第十轮范围裁剪（冻结） | `docs/design.md#11. 第十轮范围裁剪（冻结）` | 216–222 | 一期范围裁剪与保留项（SLA/AI 等已由后续阶段落地，以现行文档为准） | 读：确认排除项（附件/转单/通知等）时；不读：切片实现细节 |

#### `docs/domain-enums.md`

全文 125 行。用途：现行领域枚举值：工单、设备、许可、备件、AI 等枚举取值（从 domain-model.md 拆出）。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 枚举值 | `docs/domain-enums.md#1. 枚举值` | 5–125 | 工单状态 work_order.status | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 工单状态 `work_order.status` | ``docs/domain-enums.md#工单状态 `work_order.status` `` | 7–24 | 开放工单集合（去重规则用）：pending_dispatch, assigned, accepted, in_progress, paused,… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 暂停原因 `work_order.pause_reason` | ``docs/domain-enums.md#暂停原因 `work_order.pause_reason` `` | 25–27 | 一期只有 waiting_parts（等备件）。other、waiting_window 放二期（停机窗口未批在安全许可里体现为待审批，不进入暂… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 工单来源 `work_order.source_type` | ``docs/domain-enums.md#工单来源 `work_order.source_type` `` | 28–30 | alarm（模拟告警）、manual_report（扫码/H5 手工报修、维修主管电脑端代报修）；二期：inspection、maintenan… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 设备来源 `equipment_event.source_type` | ``docs/domain-enums.md#设备来源 `equipment_event.source_type` `` | 31–33 | 一期：alarm、telemetry、manual_report。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 优先级 `work_order.priority` | ``docs/domain-enums.md#优先级 `work_order.priority` `` | 34–36 | urgent（紧急）、high（高）、medium（中）、low（低）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 设备关键等级 `equipment.criticality` / 工单 SLA 等级 `work_order.sla_class` | ``docs/domain-enums.md#设备关键等级 `equipment.criticality` / 工单 SLA 等级 `work_order.sla_class` `` | 37–39 | A、B、C。sla_class 创建工单时从 equipment.criticality 复制快照。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 设备状态 `equipment.status` | ``docs/domain-enums.md#设备状态 `equipment.status` `` | 40–46 | running（运行）、down（停机待修）、maintenance（维修中）、retired（报废，二期；一期仅种子字段）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 安全许可结果 `safety_permit.result` | ``docs/domain-enums.md#安全许可结果 `safety_permit.result` `` | 47–49 | HOLD（阻断）、APPROVAL_REQUIRED（待审批）、RELEASE（放行）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 安全许可检查项 `safety_permit_check.check_code` | ``docs/domain-enums.md#安全许可检查项 `safety_permit_check.check_code` `` | 50–58 | 完整检查（A/B 类）： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 安全许可风险等级 `safety_permit.risk_level` | ``docs/domain-enums.md#安全许可风险等级 `safety_permit.risk_level` `` | 59–61 | simplified（C 类简化检查）、full（A/B 类完整检查）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 转单状态 `work_order_transfer.status`（后续未实现） | ``docs/domain-enums.md#转单状态 `work_order_transfer.status`（后续未实现） `` | 62–64 | pending（待审批）、approved（已批准）、rejected（已拒绝）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 疑似重复裁决 | `docs/domain-enums.md#疑似重复裁决` | 65–69 | work_order_source_event.dedup_review_status：none（自动并入，无需裁决）、pending（疑似重复… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 故障类型字段命名（统一） | `docs/domain-enums.md#故障类型字段命名（统一）` | 70–75 | fault_type.code：标准故障类型代码（如 overheat）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 备件预占状态 `spare_part_reservation.status` | ``docs/domain-enums.md#备件预占状态 `spare_part_reservation.status` `` | 76–80 | active（预占中）、partially_issued（部分发料，剩余仍预占）、issued（已全部发料）、released（未发料部分已释放… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 停机状态 `downtime.status` | ``docs/domain-enums.md#停机状态 `downtime.status` `` | 81–83 | active（进行中）、ended（已结束）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 停机关联类型 `downtime_work_order.relation_type` | ``docs/domain-enums.md#停机关联类型 `downtime_work_order.relation_type` `` | 84–86 | primary（创建停机的工单）、linked（后续关联工单；原 primary 被取消时改为 linked 以释放唯一 primary 槽位）… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 附件存储状态 `attachment.storage_status`（后续未实现） | ``docs/domain-enums.md#附件存储状态 `attachment.storage_status`（后续未实现） `` | 87–89 | pending（元数据已提交、文件尚未移动到最终路径）、stored（文件已落盘并校验）、missing（对账确认文件缺失，已告警）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 库存流水类型 `stock_movement.type` | ``docs/domain-enums.md#库存流水类型 `stock_movement.type` `` | 90–92 | 一期：receive（补货入库）、issue（发料）、return（退库）；二期：adjust（盘点调整）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 角色 `user.role` | ``docs/domain-enums.md#角色 `user.role` `` | 93–95 | 一期：operator、technician、supervisor、storekeeper；二期：production_manager、admi… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 验收结果 `acceptance_record.result` | ``docs/domain-enums.md#验收结果 `acceptance_record.result` `` | 96–98 | passed（通过）、rejected（不通过）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 通知类型（后续未实现） | `docs/domain-enums.md#通知类型（后续未实现）` | 99–101 | notification 表当前未创建、通知中心未实现；v14 设计值（work_order_dispatched、work_order_acc… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 幂等记录状态 `idempotency_record.state` | ``docs/domain-enums.md#幂等记录状态 `idempotency_record.state` `` | 102–104 | processing（处理中）、completed（已完成）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| AI 依据标签 `agent_run.evidence_label` | ``docs/domain-enums.md#AI 依据标签 `agent_run.evidence_label` `` | 105–107 | sufficient（依据充分）、limited（依据有限）、manual_review_required（需要人工复核）、no_evidenc… | 读：需要该小节规则时；不读：未涉及该子主题 |
| AI 展示原因 `agent_run.display_reason`（V10 check 约束，9 值） | ``docs/domain-enums.md#AI 展示原因 `agent_run.display_reason`（V10 check 约束，9 值） `` | 108–110 | OK、REVIEW_REQUIRED、NO_EVIDENCE、EVIDENCE_CONFLICT、MODEL_NOT_CONFIGURED、MO… | 读：需要该小节规则时；不读：未涉及该子主题 |
| AI 运行状态 `agent_run.status`（当前实现） | ``docs/domain-enums.md#AI 运行状态 `agent_run.status`（当前实现） `` | 111–116 | succeeded：模型调用成功且输出通过 Python/Java 双端校验（依据标签可为 sufficient/limited/manual_… | 读：需要该小节规则时；不读：未涉及该子主题 |
| AI 复核原因（后续未实现） | `docs/domain-enums.md#AI 复核原因（后续未实现）` | 117–119 | low_evidence、no_evidence、evidence_conflict、tool_failure、input_redaction、… | 读：需要该小节规则时；不读：未涉及该子主题 |
| SLA 结果 `work_order.response_sla_result` / `resolve_sla_result`（简化实现已落地） | ``docs/domain-enums.md#SLA 结果 `work_order.response_sla_result` / `resolve_sla_result`（简化实现已落地） `` | 120–122 | pending（未结束）、met（按时达成）、breached（超时）。建单写入 due_response_at/due_resolve_at；… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 许可三态 `rag_document.license_status` / `license_tag` | ``docs/domain-enums.md#许可三态 `rag_document.license_status` / `license_tag` `` | 123–125 | license_status：confirmed / review_required / local_only；license_tag：exte… | 读：需要该小节规则时；不读：未涉及该子主题 |

#### `docs/domain-model.md`

全文 300 行。用途：domain-model.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 领域枚举 | `docs/domain-model.md#1. 领域枚举` | 7–10 | 状态机与枚举值见 [domain-enums.md](domain-enums.md)（原 §1 已拆出；随后续未实现能力保留的枚举在该文逐项标… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 表与字段 | `docs/domain-model.md#2. 表与字段` | 11–288 | 全部表结构的总标题 | 读：不单独读正文，按子表域读 2.1–2.7；不读：只查单个表时 |
| 2.1 用户与设备 | `docs/domain-model.md#2.1 用户与设备` | 13–54 | workshop/user/equipment/qr_token/equipment_event 表结构 | 读：认证、目录、扫码或设备建模任务；不读：只做库存/取消等已理解的表 |
| 2.2 工单与维修 | `docs/domain-model.md#2.2 工单与维修` | 55–149 | work_order 及状态历史/暂停/周期/记录/验收/附件/转单/更正表结构 | 读：工单生命周期、验收、暂停恢复、查询投影任务；不读：纯库存或认证任务 |
| 2.3 安全许可 | `docs/domain-model.md#2.3 安全许可` | 150–169 | safety_permit 与检查项表结构 | 读：安全许可提交/审批/查询任务；不读：无关切片 |
| 2.4 备件 | `docs/domain-model.md#2.4 备件` | 170–224 | spare_part/预占/库存流水表结构、不变量与锁顺序 | 读：预占、补货、发料、退库、释放、取消闭包任务；不读：非库存任务 |
| 2.5 停机 | `docs/domain-model.md#2.5 停机` | 225–241 | downtime 与停机-工单关联表结构、结束与 primary 规则 | 读：停机、验收结束停机、取消重算任务；不读：不涉及停机的库存/许可任务 |
| 2.6 通知 / 幂等 / 审计 | `docs/domain-model.md#2.6 通知 / 幂等 / 审计` | 242–262 | notification/idempotency_record/audit_log 表结构 | 读：审计查询、幂等或通知任务；不读：纯业务投影且已明确字段时 |
| 2.7 AI / Agent（`agent_run` 存 MySQL；`rag_*` 存 SQLite） | ``docs/domain-model.md#2.7 AI / Agent（`agent_run` 存 MySQL；`rag_*` 存 SQLite） `` | 263–288 | **当前实现（2026-12-27，V13）**：MySQL 在 AI 阶段新增 agent_run 表（V10 建表，V11 加 suffic… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3. 命名与约束约定 | `docs/domain-model.md#3. 命名与约束约定` | 289–300 | 工单号、JSON 数值、唯一约束、全局加锁顺序与幂等约定 | 读：写接口建模、唯一约束或锁顺序拿不准时；不读：仅改映射/只读投影且已熟悉约定 |

#### `docs/frontend-design.md`

全文 249 行。用途：frontend-design.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 目标与边界 | `docs/frontend-design.md#1. 目标与边界` | 7–39 | 前端目标与阶段范围总标题 | 读：确认前端范围时；不读：不单独读正文 |
| 1.1 目标 | `docs/frontend-design.md#1.1 目标` | 9–15 | 第一阶段前端建设目标 | 读：前端规划/验收时；不读：已明确范围 |
| 1.2 第一阶段范围 | `docs/frontend-design.md#1.2 第一阶段范围` | 16–24 | 第一阶段纳入的前端能力 | 读：实现页面或验收前；不读：明确排除的实现 |
| 1.3 明确不做 | `docs/frontend-design.md#1.3 明确不做` | 25–39 | 后置功能与接入条件 | 读：确认不要做假入口或提前实现时；不读：仅做已纳入页面 |
| 2. 技术栈与工程结构 | `docs/frontend-design.md#2. 技术栈与工程结构` | 40–88 | 技术选型与工程结构总标题 | 读：搭工程前；不读：已熟悉结构 |
| 2.1 技术选型 | `docs/frontend-design.md#2.1 技术选型` | 42–53 | Vue/TS/组件库/测试选型 | 读：初始化工程时；不读：已定选型 |
| 2.2 目录结构 | `docs/frontend-design.md#2.2 目录结构` | 54–79 | 前端目录与模块边界 | 读：新增页面/模块前；不读：改单个组件 |
| 2.3 构建与部署 | `docs/frontend-design.md#2.3 构建与部署` | 80–88 | 开发代理、生产 Nginx 与安全边界 | 读：联调与部署配置时；不读：纯页面开发 |
| 3. 角色、布局与路由 | `docs/frontend-design.md#3. 角色、布局与路由` | 89–146 | 角色布局与路由总标题 | 读：设计导航前；不读：不单独读正文 |
| 3.1 角色与默认入口 | `docs/frontend-design.md#3.1 角色与默认入口` | 91–99 | 四角色端与默认页面 | 读：实现登录跳转/菜单时；不读：已明确角色 |
| 3.2 路由规划 | `docs/frontend-design.md#3.2 路由规划` | 100–138 | 桌面与 H5 路由清单 | 读：新增路由/守卫前；不读：改组件内部 |
| 3.3 路由守卫 | `docs/frontend-design.md#3.3 路由守卫` | 139–146 | 登录态、401 与权限守卫 | 读：实现鉴权跳转时；不读：页面内部逻辑 |
| 4. 页面设计 | `docs/frontend-design.md#4. 页面设计` | 147–150 | 页面设计总标题 | 读：实现页面前；不读：不单独读正文 |
| 5. 接口接入与通用约定 | `docs/frontend-design.md#5. 接口接入与通用约定` | 151–186 | 接口适配与格式约定总标题 | 读：新增接口调用前；不读：不单独读正文 |
| 5.1 OpenAPI 类型与适配层 | `docs/frontend-design.md#5.1 OpenAPI 类型与适配层` | 153–159 | 类型生成、Axios 与错误解包 | 读：搭建 API 层时；不读：页面样式 |
| 5.2 请求与响应格式 | `docs/frontend-design.md#5.2 请求与响应格式` | 160–168 | 时间、十进制字符串、分页与严格请求 | 读：实现表单/列表序列化时；不读：纯展示 |
| 5.3 幂等写操作 | `docs/frontend-design.md#5.3 幂等写操作` | 169–175 | Idempotency-Key 生命周期与冲突处理 | 读：接入所有写接口时；不读：只读查询 |
| 5.4 角色投影与可选字段 | `docs/frontend-design.md#5.4 角色投影与可选字段` | 176–181 | 四角色字段差异与可选字段渲染 | 读：实现工单详情时；不读：无关页面 |
| 5.5 后续协议扩展位 | `docs/frontend-design.md#5.5 后续协议扩展位` | 182–186 | 实时遥测 WebSocket 与只读 AI 卡片的现行协议/展示边界（已落地，不再只是预留） | 读：排查 WS/AI 前端集成时；不读：纯桌面表单页面 |
| 6. 组件与状态设计 | `docs/frontend-design.md#6. 组件与状态设计` | 187–213 | 组件和状态设计总标题 | 读：抽公共组件前；不读：不单独读正文 |
| 6.1 布局与业务组件 | `docs/frontend-design.md#6.1 布局与业务组件` | 189–200 | layouts/DesktopLayout.vue / layouts/MobileLayout.vue：桌面侧边导航与移动 H5 顶栏/底部安… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.2 状态管理 | `docs/frontend-design.md#6.2 状态管理` | 201–207 | auth、字典与页面状态边界 | 读：增加 store 前；不读：无跨页状态 |
| 6.3 UI 文案和错误映射 | `docs/frontend-design.md#6.3 UI 文案和错误映射` | 208–213 | 错误码映射、限流和状态文案 | 读：统一错误处理时；不读：无错误逻辑 |
| 7. 权限、数据范围与安全 | `docs/frontend-design.md#7. 权限、数据范围与安全` | 214–230 | 前端路由/菜单权限、数据范围、会话 Cookie 与渲染安全（不保存认证凭证） | 读：实现权限/登录态时；不读：纯样式 |
| 7.1 认证生命周期（2026-12-26） | `docs/frontend-design.md#7.1 认证生命周期（2026-12-26）` | 222–230 | 浏览器只通过 HttpOnly 会话 Cookie 持有随机 session id；JS、localStorage、sessionStorage… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8. 测试与验收 | `docs/frontend-design.md#8. 测试与验收` | 231–249 | 前端测试与验收总标题 | 读：验证前；不读：不单独读正文 |
| 8.1 自动化测试 | `docs/frontend-design.md#8.1 自动化测试` | 233–237 | 单测、组件测与 E2E 场景 | 读：写测试时；不读：实现单页内部 |
| 8.2 验收标准 | `docs/frontend-design.md#8.2 验收标准` | 238–245 | 构建、闭环、响应式验收门槛 | 读：前端验收时；不读：开发中途 |
| 8.3 阶段实施记录 | `docs/frontend-design.md#8.3 阶段实施记录` | 246–249 | 各阶段落地内容与验证状态（含 F7 全项目 Playwright E2E 25/25 与缺陷修复） | 读：继续下一阶段前；不读：查接口设计 |

#### `docs/frontend-pages.md`

全文 119 行。用途：现行前端页面与扩展设计：桌面/H5 各页面、MQTT 大屏与只读 AI 卡片（从 frontend-design.md 页面设计章节拆分）。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 页面设计 | `docs/frontend-pages.md#1. 页面设计` | 5–97 | 1.1 登录与角色首页 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 1.1 登录与角色首页 | `docs/frontend-pages.md#1.1 登录与角色首页` | 7–14 | 登录表单包含用户名、密码、提交按钮；按后端规则提示不区分“用户不存在/密码错”。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.2 工厂设备监控大屏 | `docs/frontend-pages.md#1.2 工厂设备监控大屏` | 15–29 | 定位：桌面端第一视觉页面，作为项目最有辨识度的展示入口。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.3 设备详情 | `docs/frontend-pages.md#1.3 设备详情` | 30–39 | 数据：GET /api/equipment/{id} 的设备档案、GET /api/work-orders?equipment_id=... 的… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.4 工单管理 | `docs/frontend-pages.md#1.4 工单管理` | 40–57 | 列表页： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.5 维修工作台（手机 H5） | `docs/frontend-pages.md#1.5 维修工作台（手机 H5）` | 58–75 | 面向维修工： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.6 备件管理 | `docs/frontend-pages.md#1.6 备件管理` | 76–87 | 库存列表：备件编码、名称、单位、现有/预占/可用/已发料/已退库/安全库存；支持筛选和分页。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.7 运维分析 | `docs/frontend-pages.md#1.7 运维分析` | 88–97 | 第一阶段展示现有接口可获得的基础汇总，不在前端用分页列表伪造全量指标： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2. 后续扩展设计 | `docs/frontend-pages.md#2. 后续扩展设计` | 98–119 | 2.1 MQTT 与 WebSocket 实时大屏 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2.1 MQTT 与 WebSocket 实时大屏（已实施） | `docs/frontend-pages.md#2.1 MQTT 与 WebSocket 实时大屏（已实施）` | 102–108 | 第二阶段实时遥测已落地，设计与验证见 [工业数据接入与实时推送](industrial-iot.md)：api/realtime/telemet… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.2 AI 辅助诊断（已实施） | `docs/frontend-pages.md#2.2 AI 辅助诊断（已实施）` | 109–115 | 入口放在工单详情的安全区域或独立 tab，保持只读：不提供直接修改状态、库存、安全许可的按钮。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.3 其他后置能力 | `docs/frontend-pages.md#2.3 其他后置能力` | 116–119 | 附件、转单、更正、通知、其他正式报表和设备履历在各自后端接口落地后，通过新增路由、详情 tab 和 API 适配方法接入。 | 读：需要该小节规则时；不读：未涉及该子主题 |

#### `docs/industrial-iot.md`

全文 143 行。用途：industrial-iot.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 整体链路 | `docs/industrial-iot.md#1. 整体链路` | 6–25 | 端到端数据流与事务边界 | 读：理解整体链路时；不读：已熟悉流程 |
| 2. 设备遥测 MQTT 契约 | `docs/industrial-iot.md#2. 设备遥测 MQTT 契约` | 26–47 | topic、payload 字段与消息语义 | 读：改模拟器/消费端前；不读：只改前端展示 |
| 3. 阈值判定与告警/恢复联动 | `docs/industrial-iot.md#3. 阈值判定与告警/恢复联动` | 48–64 | 阈值、滞回、触发/恢复规则 | 读：调整阈值或告警联动时；不读：不涉及判定 |
| 4. WebSocket 实时推送协议 | `docs/industrial-iot.md#4. WebSocket 实时推送协议` | 65–83 | 端点、握手鉴权与帧格式 | 读：改实时推送/前端连接时；不读：仅改 HTTP |
| 5. HTTP 查询接口 | `docs/industrial-iot.md#5. HTTP 查询接口` | 84–90 | latest/history 查询契约 | 读：实现接口或前端取数时；不读：仅改 MQTT |
| 6. 前端大屏 | `docs/industrial-iot.md#6. 前端大屏` | 91–98 | 大屏实时面板、曲线与告警流 | 读：实现大屏实时交互时；不读：纯后端切片 |
| 7. 配置与运行 | `docs/industrial-iot.md#7. 配置与运行` | 99–130 | 环境变量与演示启动命令 | 读：部署或本地演示时；不读：改业务逻辑 |
| 8. 安全与边界 | `docs/industrial-iot.md#8. 安全与边界` | 131–137 | broker/WS 安全与单实例边界 | 读：部署与评审时；不读：编码细节 |
| 9. 测试与验收 | `docs/industrial-iot.md#9. 测试与验收` | 138–143 | 测试范围与真实链路验收 | 读：补测与验收时；不读：仅改样式 |

#### `docs/observability.md`

全文 158 行。用途：observability.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 目标与边界 | `docs/observability.md#1. 目标与边界` | 5–17 | 可观测性四个目标、当前范围与明确不做项 | 读：确认监控范围与边界；不读：只查指标名时 |
| 2. 架构与目录 | `docs/observability.md#2. 架构与目录` | 18–46 | 组件拓扑总标题 | 读：不单独读正文，按 2.1/2.2 取用；不读：与当前任务无关时 |
| 2.1 组件拓扑 | `docs/observability.md#2.1 组件拓扑` | 20–34 | Prometheus 抓取、Alertmanager 记录、Grafana 展示与 trace 透传链路 | 读：部署或排查抓取链路；不读：只加业务指标时 |
| 2.2 仓库布局 | `docs/observability.md#2.2 仓库布局` | 35–46 | 配置、看板、规则与前后端接入文件位置 | 读：改文件前定位；不读：只查运行命令时 |
| 3. 指标规范 | `docs/observability.md#3. 指标规范` | 47–91 | 指标规范总标题 | 读：不单独读正文，按 3.1–3.3 取用；不读：无关任务 |
| 3.1 通用约束 | `docs/observability.md#3.1 通用约束` | 49–56 | 命名、标签低基数、敏感信息禁止与变更联动要求 | 读：新增/修改任何指标前；不读：仅用现成看板时 |
| 3.2 后端指标 | `docs/observability.md#3.2 后端指标` | 57–66 | Actuator/Micrometer 自动指标、AI 客户端指标、安全边界与抓取协议兼容 | 读：改后端监控或抓取安全；不读：只改 Agent 时 |
| 3.3 Agent 指标 | `docs/observability.md#3.3 Agent 指标` | 67–91 | Agent HTTP/业务/阶段/模型/裁判指标表与接入边界 | 读：改 Agent 监控、模型客户端或看板前；不读：仅改业务规则时 |
| 4. 日志与 trace 关联 | `docs/observability.md#4. 日志与 trace 关联` | 92–100 | X-Trace-Id 生成/透传、结构化日志字段与脱敏边界 | 读：改请求日志、Agent 日志或排查跨服务问题；不读：纯指标任务 |
| 5. 告警与看板 | `docs/observability.md#5. 告警与看板` | 101–130 | 告警与看板总标题 | 读：不单独读正文，按 5.1/5.2 取用；不读：只查端口时 |
| 5.1 告警规则 | `docs/observability.md#5.1 告警规则` | 103–120 | 规则阈值、严重级别与 record-only 说明 | 读：改告警或验证告警触发；不读：仅看仪表盘时 |
| 5.2 Grafana 看板 | `docs/observability.md#5.2 Grafana 看板` | 121–130 | 两个预置看板的面板内容、只读约束与比例卡片口径 | 读：改看板或以看板演示；不读：仅排查抓取时 |
| 6. 部署与访问 | `docs/observability.md#6. 部署与访问` | 131–141 | 端口、Grafana 密码、SSH 隧道与数据卷 | 读：启动或访问监控栈时；不读：代码实现时 |
| 7. 验证与回归 | `docs/observability.md#7. 验证与回归` | 142–153 | 单测、配置校验、文档校验、Playwright UI（Grafana 双看板 + Prometheus/Alertmanager/Grafana 全页面）、VM 实测与真实链路验收项 | 读：改动后验收；不读：只查设计原因时 |
| 8. 边界与后续 | `docs/observability.md#8. 边界与后续` | 154–158 | OTel/Loki/通知等后续边界与评测分工 | 读：规划下一步；不读：当前实现时 |

#### `docs/operations-rules.md`

全文 53 行。用途：operations-rules.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 许可班次与精简 SLA | `docs/operations-rules.md#1. 许可班次与精简 SLA` | 6–34 | 1.1 安全许可有效期（精简版） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 1.1 安全许可有效期（精简版） | `docs/operations-rules.md#1.1 安全许可有效期（精简版）` | 8–14 | 配置项：equipops.permit.shift-starts，默认按升序 00:00、08:00、16:00（Asia/Shanghai），… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.2 等级与时限（默认值冻结） | `docs/operations-rules.md#1.2 等级与时限（默认值冻结）` | 15–25 | 配置项：equipops.sla.response-a/b/c、equipops.sla.resolve-a/b/c（Duration，默认值同… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.3 计时、暂停与判定 | `docs/operations-rules.md#1.3 计时、暂停与判定` | 26–34 | 响应结束点：首次 accepted_at；响应不扣暂停。修复结束点：首次 first_submitted_at；修复扣全量暂停（返工不重置结束点… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2. 通知（后续设计，当前未实现） | `docs/operations-rules.md#2. 通知（后续设计，当前未实现）` | 35–37 | 当前精简版不发站内通知、不做 80% 提醒，仅写 audit_log（如 work_order.resumed）。v14 通知接收人、事件通知与… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 报表口径 | `docs/operations-rules.md#3. 报表口径` | 38–53 | 3.1 已实现：GET /api/reports/sla?from=&to= | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3.1 已实现：`GET /api/reports/sla?from=&to=` | ``docs/operations-rules.md#3.1 已实现：`GET /api/reports/sla?from=&to=` `` | 40–46 | 仅维修主管可访问（权限码 report:sla:read）。from、to 必填、带时区偏移的 ISO-8601 日期时间，按上海时区解释区间 … | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.2 后续未实现报表（v14 口径参考） | `docs/operations-rules.md#3.2 后续未实现报表（v14 口径参考）` | 47–53 | 通用有效工单：查询时 status <> 'cancelled'；被取消工单不计入 MTTR、故障排行、SLA 超时率。 | 读：需要该小节规则时；不读：未涉及该子主题 |

#### `docs/permissions.md`

全文 156 行。用途：permissions.md 文档。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 角色 | `docs/permissions.md#1. 角色` | 8–18 | 四角色定义 | 读：首次了解角色时；不读：查具体权限（看 §2） |
| 2. 权限矩阵 | `docs/permissions.md#2. 权限矩阵` | 19–77 | 每个操作 × 角色允许/own/禁止矩阵 | 读：任何接口的角色校验与测试；不读：仅内部纯函数 |
| 3. 认证与 HTTP 状态码 | `docs/permissions.md#3. 认证与 HTTP 状态码` | 78–124 | 服务端会话 Cookie/CSRF、Actor 一致性、安全基线、401/403/404/409 口径 | 读：认证、错误码或安全相关任务；不读：纯业务查询字段裁剪 |
| 4. 幂等约定（全写操作） | `docs/permissions.md#4. 幂等约定（全写操作）` | 125–135 | 写接口幂等要求与冲突语义摘要 | 读：快速核对幂等要求；不读：详细实现（看 api §3） |
| 5. 数据范围 | `docs/permissions.md#5. 数据范围` | 136–144 | 四角色可见数据范围与越界返回 | 读：查询过滤、数据范围与 404 判定；不读：无范围限制的管理端操作 |
| 6. 权限与幂等测试 | `docs/permissions.md#6. 权限与幂等测试` | 145–156 | 权限矩阵、基础接口权限、投影与幂等测试清单 | 读：编写权限/投影/幂等测试时；不读：实现尚未写测试且已了解规则 |

#### `docs/session-auth-design.md`

全文 297 行。用途：现行会话认证设计：服务端会话 Cookie、Header-only CSRF、Actor 一致性、WebSocket Cookie/Origin 鉴权与验收记录。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 结论与设计原因 | `docs/session-auth-design.md#1. 结论与设计原因` | 9–19 | **保留同源单体的定位，把浏览器认证从「无状态 JWT」改为「MySQL 服务端会话 + 随机 opaque 会话 ID + HttpOnly … | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 设计目标与非目标 | `docs/session-auth-design.md#2. 设计目标与非目标` | 20–38 | 2.1 目标 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2.1 目标 | `docs/session-auth-design.md#2.1 目标` | 22–30 | 1. 浏览器只通过 HttpOnly Cookie 持有随机会话 ID；JS、localStorage、sessionStorage 不保存认证… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.2 非目标 | `docs/session-auth-design.md#2.2 非目标` | 31–38 | 不接 SSO/LDAP/OIDC/Keycloak/Spring Authorization Server，不做原生 App/PDA，不做 Re… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3. 会话数据模型与生命周期 | `docs/session-auth-design.md#3. 会话数据模型与生命周期` | 39–88 | 3.1 V12 user_session | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3.1 V12 `user_session` | ``docs/session-auth-design.md#3.1 V12 `user_session` `` | 41–60 | 索引：user_id、expires_at、revoked_at；检查约束 last_seen_at >= created_at AND idl… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.2 过期与续期 | `docs/session-auth-design.md#3.2 过期与续期` | 61–70 | 空闲 30 分钟、绝对 12 小时。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.3 吊销与账号变更 | `docs/session-auth-design.md#3.3 吊销与账号变更` | 71–88 | 四角色权限集合不是简单高低等级，必须比较权限集合与数据范围变化，不能只比较角色名称。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4. 认证过滤链、CSRF 与状态码矩阵 | `docs/session-auth-design.md#4. 认证过滤链、CSRF 与状态码矩阵` | 89–143 | 4.1 过滤器职责与顺序 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4.1 过滤器职责与顺序 | `docs/session-auth-design.md#4.1 过滤器职责与顺序` | 91–102 | Servlet 层保持 SessionCreationPolicy.STATELESS，禁用 request cache，不创建、不接受 Htt… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.2 CSRF 实现 | `docs/session-auth-design.md#4.2 CSRF 实现` | 103–117 | CookieCsrfTokenRepository + 自定义 CsrfTokenRequestHandler：**Header-only**，… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.3 状态码矩阵（冻结） | `docs/session-auth-design.md#4.3 状态码矩阵（冻结）` | 118–138 | CSRF_INVALID 与 ACTOR_MISMATCH 只使用既有错误体的 details.reason，不新增错误码（保持 27）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.4 机器接口与监控接口 | `docs/session-auth-design.md#4.4 机器接口与监控接口` | 139–143 | 仅 POST /api/integrations/alarms、POST /api/integrations/alarms/recovery 豁… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5. Cookie、HTTPS 与配置 | `docs/session-auth-design.md#5. Cookie、HTTPS 与配置` | 144–160 | 生产 profile 默认要求 Secure=true 且满足 __Host- 约束（Secure、Path=/、无 Domain）；配置错误启… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 登录、登出与多标签页身份一致性 | `docs/session-auth-design.md#6. 登录、登出与多标签页身份一致性` | 161–184 | 6.1 登录 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6.1 登录 | `docs/session-auth-design.md#6.1 登录` | 163–169 | 保留严格 JSON、限流、5 次失败锁 15 分钟、BCrypt、enabled 检查。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.2 登出 | `docs/session-auth-design.md#6.2 登出` | 170–176 | 新增 POST /api/auth/logout：permitAll + 强制 CSRF，无请求体。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.3 业务写身份一致性 | `docs/session-auth-design.md#6.3 业务写身份一致性` | 177–184 | 21 个业务写接口必须携带 X-EquipOps-Actor-Id: <页面预期用户 ID>；该 Header 不参与认证或授权，只作为执行一致… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7. WebSocket 鉴权、注册状态机与关闭码 | `docs/session-auth-design.md#7. WebSocket 鉴权、注册状态机与关闭码` | 185–216 | 7.1 握手阶段（HTTP 状态） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7.1 握手阶段（HTTP 状态） | `docs/session-auth-design.md#7.1 握手阶段（HTTP 状态）` | 187–201 | /ws/** 要求已认证，不再 permitAll。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.2 注册状态机 | `docs/session-auth-design.md#7.2 注册状态机` | 202–209 | 1. afterConnectionEstablished：创建连接并以 PENDING 状态加入注册表（按 session hash 索引）；… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.3 已建立连接与复核 | `docs/session-auth-design.md#7.3 已建立连接与复核` | 210–216 | 每 60 秒按 session hash 去重复核（无连接不查库）；会话过期/吊销/禁用/权限丢失则关闭；数据库不可用关闭 1011。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 8. 前端认证生命周期 | `docs/session-auth-design.md#8. 前端认证生命周期` | 217–229 | utils/session.ts：移除 token 的 sessionStorage 读写；启动一次性清理旧 equipops.token，保留… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9. 后端与契约改动清单 | `docs/session-auth-design.md#9. 后端与契约改动清单` | 230–263 | 9.1 新增 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9.1 新增 | `docs/session-auth-design.md#9.1 新增` | 232–241 | Flyway V12 user_session（28 表）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 9.2 修改与退役 | `docs/session-auth-design.md#9.2 修改与退役` | 242–254 | 退役 JwtClaims、JwtKeyRing、JwtTokenService、RotatingJwtDecoder、OAuth2 Resour… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 9.3 OpenAPI 契约 | `docs/session-auth-design.md#9.3 OpenAPI 契约` | 255–263 | bearerAuth → cookieAuth（apiKey in cookie，生产名 __Host-equipops_session，演示名… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 10. 测试、验收与上线回滚 | `docs/session-auth-design.md#10. 测试、验收与上线回滚` | 264–287 | 10.1 验收重点 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 10.1 验收重点 | `docs/session-auth-design.md#10.1 验收重点` | 266–275 | 会话：生成格式、哈希落库、原始值不落库不入日志、空闲/绝对过期、条件续期、被动请求不续期、清理任务批次与重复执行。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 10.2 上线与回滚 | `docs/session-auth-design.md#10.2 上线与回滚` | 276–287 | 发布单元：compose.yaml、scripts/compose-up.sh、.env.example、应用镜像、前端构建/镜像、Nginx/… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 11. 关联文档 | `docs/session-auth-design.md#11. 关联文档` | 288–297 | 关联文档索引（历史方案已归档到 docs/archive/plans/，现行依据为本文与 API/权限/测试文档） | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/testing.md`

全文 144 行。用途：现行测试策略与验收基线：分层、Playwright 25 用例矩阵、运行命令、数据隔离与历史锚点。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 测试分层与当前基线 | `docs/testing.md#1. 测试分层与当前基线` | 6–18 | 2026-12-27 基线：后端 91 类 801 用例（本机 697 executed/104 skipped，VM 801/0/0/3 skipped）、Python 61、前端 45、Playwright 7 spec/25 用例全量 25 passed、契约 45 ops/38 权限码 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. Playwright 全项目 E2E（干净库基准） | `docs/testing.md#2. Playwright 全项目 E2E（干净库基准）` | 19–44 | 2026-12-27 v10 重构验收（a97664e）VM Docker Compose 干净栈 + 本地 Playwright 全量 25 passed (2.7m)，含监控 UI 4 条与真实 AI 诊断 1 条；复审修复 e2be47f 未重跑 E2E | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 本地与 VM 运行命令 | `docs/testing.md#3. 本地与 VM 运行命令` | 45–83 | 后端（Windows 无 Docker 时 MySQL 集成用例会 skip） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 测试数据与隔离原则 | `docs/testing.md#4. 测试数据与隔离原则` | 84–90 | 后端测试默认用内存/H2 风格替身与 HTTP 集成测试；MySQL 语义（排序规则、行锁、生成列、迁移幂等、真实事务）由 *MySqlInte… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 质量门与边界 | `docs/testing.md#5. 质量门与边界` | 91–97 | 合并前必须通过后端/VM 真实 MySQL、Python 61、前端 45 + build、Playwright 全量 25 passed（v10 验收提交 a97664e；含监控与 AI 诊断）、context/contract 检查 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 历史测试口径索引（v14 归档引用保留） | `docs/testing.md#6. 历史测试口径索引（v14 归档引用保留）` | 98–144 | 以下标题仅保留给既有 Context Pack 的锚点引用；v14 详细用例表与 2026-12-20~25 历次验收日志已归档至 [archi… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 时钟注入 | `docs/testing.md#3. 时钟注入` | 102–105 | 固定时钟注入约定 | 读：涉及时间/暂停时长测试；不读：无时间断言测试 |
| 4. 并发测试（唯一预期） | `docs/testing.md#4. 并发测试（唯一预期）` | 106–109 | C-01~C-20 并发场景与唯一预期 | 读：编写/复核并发测试或锁顺序；不读：无并发场景的切片 |
| 5. 端到端场景（固定数据） | `docs/testing.md#5. 端到端场景（固定数据）` | 110–113 | E2E-01~05 与 A-01 固定数据与最终断言 | 读：端到端/验收测试；不读：单元级规则实现 |
| 6.1 状态机、维修周期与返工 | `docs/testing.md#6.1 状态机、维修周期与返工` | 114–117 | 状态迁移、周期、暂停/恢复、取消与返工用例 | 读：工单状态机/暂停/开工/取消任务；不读：库存/认证任务 |
| 6.11 人工报修事件与取消闭环 | `docs/testing.md#6.11 人工报修事件与取消闭环` | 118–121 | 人工报修落库、事件时间与取消闭包用例 | 读：建单/取消任务；不读：其他任务 |
| 6.4 备件、库存不变量与并发 | `docs/testing.md#6.4 备件、库存不变量与并发` | 122–125 | 发料/退库/释放/取消闭包用例与 I-01~I-06 | 读：库存写操作、取消闭包与库存断言；不读：非库存任务 |
| 6.5 维修记录、验收、附件、更正 | `docs/testing.md#6.5 维修记录、验收、附件、更正` | 126–129 | 维修记录、验收、附件与更正用例 | 读：验收/关单/附件/更正任务；不读：库存/认证任务 |
| 6.8 幂等（全写操作，租约 + fencing） | `docs/testing.md#6.8 幂等（全写操作，租约 + fencing）` | 130–133 | 全写接口幂等、租约接管、失败清理与两轮审计严格请求/空体/锁重试回归 | 读：接入/测试幂等时；不读：只读查询 |
| 6.9 登录、JWT 与权限 | `docs/testing.md#6.9 登录、JWT 与权限` | 134–137 | 历史标题保留（Context Pack 锚点兼容）；现行服务端会话/CSRF/Actor 与权限数据范围测试，JWT 仅历史语境 | 读：认证/权限/数据范围任务；不读：其他任务 |
| 7. 故障注入（Agent/工具）与状态唯一断言 | `docs/testing.md#7. 故障注入（Agent/工具）与状态唯一断言` | 138–141 | Agent/工具故障注入与状态唯一断言 | 读：AI 助手或故障恢复测试；不读：核心闭环实现 |
| 9. 总体通过标准（验收门槛，待执行） | `docs/testing.md#9. 总体通过标准（验收门槛，待执行）` | 142–144 | 一期总体通过标准与报告要求（含真实 MySQL 口径说明） | 读：阶段验收/总验收复核；不读：单个接口实现 |

## 归档文档（历史快照，不随代码更新）

#### `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md`

全文 645 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 0. 评审结论与修订说明 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#0. 评审结论与修订说明` | 11–80 | 0.1 项目现状 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 0.1 项目现状 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#0.1 项目现状` | 13–21 | **业务**：面向制造企业的设备智能运维与故障管理平台；一期只做空压机（10–20 台）、3 个车间、4 个角色（操作工、维修工、维修主管、备件… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 0.2 评审结论与冻结范围 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#0.2 评审结论与冻结范围` | 22–32 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 0.3 与 v14 冻结基线的差异索引 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#0.3 与 v14 冻结基线的差异索引` | 33–48 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 0.4 评审问题响应表 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#0.4 评审问题响应表` | 49–80 | **第二轮复审补充响应** | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1. 问题、目标与设计原则 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#1. 问题、目标与设计原则` | 81–101 | 1.1 为什么需要这个功能 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 1.1 为什么需要这个功能 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#1.1 为什么需要这个功能` | 83–86 | 制造业空压机故障排查依赖三样东西：设备当前状态、相同故障的历史处置、可追溯的规程/手册。现场维修工在“维修中”需要先判断可能原因、该检查什么、需… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.2 为什么 AI 只读且有边界 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#1.2 为什么 AI 只读且有边界` | 87–93 | **业务权威在 Java**：权限、工单状态、安全许可、库存、审计均在 Java/MySQL；AI 无写接口，不派单、不改状态、不动库存、不审批… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1.3 如何证明检索与生成有效 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#1.3 如何证明检索与生成有效` | 94–101 | 把三件事分开证明，不能拿 mock 的预置答案冒充模型能力： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2. 目标、范围与执行链路 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#2. 目标、范围与执行链路` | 102–146 | 2.1 用户可见目标 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2.1 用户可见目标 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#2.1 用户可见目标` | 104–113 | 维修工在工单处于“维修中”时，在工单详情页看到“AI 辅助诊断”入口；点击后进行一次诊断，页面按固定顺序展示： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.2 MVP 范围 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#2.2 MVP 范围` | 114–123 | 工单详情页入口：仅被指派维修工本人、仅 in_progress 工单；可选补充症状说明（≤500 字）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.3 执行链路 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#2.3 执行链路` | 124–146 | flowchart LR | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3. 固定工作流与模型职责 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#3. 固定工作流与模型职责` | 147–183 | 3.1 固定工作流 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3.1 固定工作流 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#3.1 固定工作流` | 149–164 | 1. Java 从请求入口记录端到端截止时间（默认 90s）；完成认证、静态参数与当前读取权限校验；在**短事务一**内按 §7.3 处理新发起… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.2 诊断 Playbook（Skill 思路的最小实现） | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#3.2 诊断 Playbook（Skill 思路的最小实现）` | 165–170 | 按故障类型（overheat、low_pressure、vibration 等）维护独立诊断 playbook：关注要点、必须核对的安全前提、推… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.3 模型生成边界 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#3.3 模型生成边界` | 171–183 | 输出 schema：causes ≤5 条（每条 ≤200 字、至少 1 个有效引用）、steps ≤10 条（每条 ≤300 字、至少 1 个… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4. 上下文、权限、脱敏与记忆设计 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#4. 上下文、权限、脱敏与记忆设计` | 184–253 | 4.1 历史工单可见范围与外发脱敏 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4.1 历史工单可见范围与外发脱敏 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#4.1 历史工单可见范围与外发脱敏` | 186–201 | **历史可见范围（P0）**： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.2 从“事件日志”到“诊断工作状态” | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#4.2 从“事件日志”到“诊断工作状态”` | 202–214 | Java 不传原始数据库事件流，而是组装一份有边界的诊断状态；原数据库记录完整保留、不删不改： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.3 预算、裁剪与引用单位 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#4.3 预算、裁剪与引用单位` | 215–235 | **两层预算（P1 修订）**： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.4 记忆分层 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#4.4 记忆分层` | 236–244 | **短期记忆**：仅一次请求的诊断状态，不保留多轮对话；再次点击生成新的 agent_run，不注入上次自由文本回答，避免旧答案污染新事实。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.5 可观测性与运行快照 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#4.5 可观测性与运行快照` | 245–253 | 每个 agent_run 视为可回放轨迹：claim → context_built → local_retrieval → prompt_bu… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5. 知识库与 RAG 检索设计 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#5. 知识库与 RAG 检索设计` | 254–312 | 5.1 语料、许可与设备适用范围 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5.1 语料、许可与设备适用范围 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#5.1 语料、许可与设备适用范围` | 256–268 | 建库时为每份文档维护 applicable_equipment_types（一期非空且来自受控词表，当前只允许 air_compressor）；… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5.2 父子分块与索引 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#5.2 父子分块与索引` | 269–277 | **父块**：按 SOP 小节/故障主题切分，约 300–600 字，保留完整处置段落；作为发送给模型、展示引用和 allowlist 校验的唯… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5.3 查询构造与双路检索 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#5.3 查询构造与双路检索` | 278–287 | **固定查询模板**：受控标准故障类型 + 受控告警词/规范码（仅限白名单命中的码）+ 遥测事实的受控术语 + 设备类型 + 可选补充问题中的受… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5.4 中文分词与 FTS5 查询构造 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#5.4 中文分词与 FTS5 查询构造` | 288–298 | **不能用默认 FTS5 直接吃中文原文**：评审已在 SQLite 3.54.1 内存小样复现“默认查询‘排气温度’0 条、带小数点的示例字符… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5.5 稀疏/稠密与 rerank 的取舍 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#5.5 稀疏/稠密与 rerank 的取舍` | 299–304 | MVP 语料规模小、中文短故障描述为主、2C4G 资源有限，先用 BM25 + 同义词/规则排序 + 父子分块；中文分词方案见 §5.4。规则加… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5.6 许可与引用约束 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#5.6 许可与引用约束` | 305–312 | 模型 Prompt 只放已通过 Python 前置 allowlist 门禁、且属于本次适用设备的 confirmed + external_o… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6. 失败处理、状态映射与时间预算 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#6. 失败处理、状态映射与时间预算` | 313–368 | 6.1 统一状态与展示表（冻结） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6.1 统一状态与展示表（冻结） | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#6.1 统一状态与展示表（冻结）` | 315–339 | Java 根据 Python 响应、许可/引用校验、快照与业务规则决定 status、evidence_label、display_reason… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.2 重试与全链路时间预算（冻结） | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#6.2 重试与全链路时间预算（冻结）` | 340–368 | **端到端 90 秒预算**：与 docs/design.md §10 最坏预算一致，但 90 秒属于整个诊断接口，不是 Python 独占。J… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7. 数据模型、接口与权限 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#7. 数据模型、接口与权限` | 369–450 | 7.1 接口（与现有契约对齐） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7.1 接口（与现有契约对齐） | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#7.1 接口（与现有契约对齐）` | 371–388 | **context_summary 字段约定**（MVP 增量，实施前写入契约）： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.2 MySQL 最小持久化 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#7.2 MySQL 最小持久化` | 389–402 | 新增迁移（版本号实施时确定）创建 agent_run，保存最终可展示与可审计内容： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.3 三阶段幂等、权限优先与事务边界 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#7.3 三阶段幂等、权限优先与事务边界` | 403–441 | 现有 IdempotentCommandExecutor 在可重试事务中执行业务回调（见其 executeOwned），**不能直接套用**在模… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.4 权限、历史范围与审计 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#7.4 权限、历史范围与审计` | 442–450 | **发起**：只有当前被指派维修工本人在 in_progress 工单可调用 POST /advice；操作工、备件员无权限；其他维修工按既有规… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 8. 前端交互设计 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#8. 前端交互设计` | 451–478 | **入口**：工单详情页“维修记录/安全许可”下方独立卡片“AI 辅助诊断”；仅 in_progress 且当前用户为被指派维修工时显示；桌面端… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9. 部署、配置与安全 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#9. 部署、配置与安全` | 479–504 | **Compose 新增内部服务**： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 10. 评测与验收方案 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#10. 评测与验收方案` | 505–559 | 10.1 评测集、留出与固定环境 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 10.1 评测集、留出与固定环境 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#10.1 评测集、留出与固定环境` | 507–516 | **先形成语料与稳定引用位置，再冻结，最后建库**：M1 先形成默认自编空压机 SOP/案例并补齐 manifest、适用设备与稳定引用位置（d… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 10.2 三类评测与指标 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#10.2 三类评测与指标` | 517–538 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 10.3 轨迹、消融与人工对齐 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#10.3 轨迹、消融与人工对齐` | 539–546 | **轨迹评估**：除最终答案外，检查权限/历史过滤、脱敏、设备过滤、分词/查询、许可门禁、最终预算、模型调用次数、引用校验、快照过期与落库是否按… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 10.4 端到端验收 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#10.4 端到端验收` | 547–559 | 1. **正常路径**：默认自编空压机语料 + 独立演示夹具 → 超温工单 in_progress → 维修工点击 → 页面显示本次遥测（单位/… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 11. 实施分期与明确不做 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#11. 实施分期与明确不做` | 560–578 | 11.1 实施顺序 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 11.1 实施顺序 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#11.1 实施顺序` | 562–571 | 1. **M0 契约冻结**：本修订稿确认；把 display_reason、context_summary、snapshot_stale、ou… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 11.2 v14 全量方案中本阶段裁剪 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#11.2 v14 全量方案中本阶段裁剪` | 572–578 | 暂不做：agent_review 主管复核队列、重开补证据、版本并发、通知升级（v14 中对应的 C-20、队列/通知/重开/并发测试暂停并在实… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 12. 面试自检：必须能脱离文档回答 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#12. 面试自检：必须能脱离文档回答` | 579–587 | 1. **每一步的异常怎么兜底？** 用 §6.1/§6.2：权限直接拒绝；Java 入口起端到端 90s 截止并预留收尾时间；Python 在… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 13. 设计决策记录（待实施验证） | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#13. 设计决策记录（待实施验证）` | 588–598 | **模型采用可配置 OpenAI 兼容接口**：不绑定单一供应商；无 key 自动降级本地检索；模型质量以真实模型/真实录制评测为准，mock … | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 14. 附录 A：v14 AI 契约速览（便于独立评审） | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#14. 附录 A：v14 AI 契约速览（便于独立评审）` | 599–631 | 本附录摘录评审所需最小上下文；冻结口径以 docs/design.md §5、docs/api.md §4.5/§5、docs/data-lic… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 14.1 接口、认证与响应 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#14.1 接口、认证与响应` | 603–608 | **Java 对外**：POST /api/work-orders/{id}/advice（当前被指派维修工本人，仅 in_progress，必… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 14.2 输出校验、状态与错误码 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#14.2 输出校验、状态与错误码` | 609–617 | **依据标签**：sufficient（依据充分）、limited（依据有限）、manual_review_required（需要人工复核）、n… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 14.3 许可、版本与校验 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#14.3 许可、版本与校验` | 618–625 | **许可两维**：license_status ∈ {confirmed, review_required, local_only}，licen… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 14.4 超时重试与既有测试基线 | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#14.4 超时重试与既有测试基线` | 626–631 | **重试**：模型调用超时 30 秒；超时与 500 重试 1 次；429 退避重试最多 2 次；400 参数错误、401、输出不可解析、许可/… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 15. 附录 B：面试题对照（求职准备用，不作为设计验收依据） | `docs/archive/design/ai-assistant-mvp-design-v14-2026-12-23.md#15. 附录 B：面试题对照（求职准备用，不作为设计验收依据）` | 632–645 | 该小节规则与说明 | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/design/authorization-design-v4-2026-12-26.md`

全文 568 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 0. 修订记录 | `docs/archive/design/authorization-design-v4-2026-12-26.md#0. 修订记录` | 8–46 | 0.1 第三轮评审（v4）修改 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 0.1 第三轮评审（v4）修改 | `docs/archive/design/authorization-design-v4-2026-12-26.md#0.1 第三轮评审（v4）修改` | 10–30 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 0.2 前两轮已采纳且保持的决策 | `docs/archive/design/authorization-design-v4-2026-12-26.md#0.2 前两轮已采纳且保持的决策` | 31–34 | 静态权限码 RBAC + 领域策略，不做完整动态 RBAC；ROLE_ 兼容 authority 保留；WorkOrderScope 共享工单可… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 0.3 实施冻结决定（2026-12-25） | `docs/archive/design/authorization-design-v4-2026-12-26.md#0.3 实施冻结决定（2026-12-25）` | 35–46 | **停止评审循环**：v4 为实施基线，不再等待下一轮“通过”结论；未关闭的评审问题按 §11 阶段转为可执行任务与测试证据。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 1. 背景与现状 | `docs/archive/design/authorization-design-v4-2026-12-26.md#1. 背景与现状` | 47–65 | EquipOps 是单工厂、四固定角色的设备运维平台：operator、technician、supervisor、storekeeper。单账… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 现状的问题与已登记差异 | `docs/archive/design/authorization-design-v4-2026-12-26.md#2. 现状的问题与已登记差异` | 66–105 | 2.1 接口权限以角色名散落 Controller | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2.1 接口权限以角色名散落 Controller | `docs/archive/design/authorization-design-v4-2026-12-26.md#2.1 接口权限以角色名散落 Controller` | 68–71 | 31 处 @PreAuthorize 直接写角色名，接口所需能力不可读；新增角色要全局搜索替换；漏注解只能靠零散测试发现。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.2 列表、详情、写操作各自实现范围判断 | `docs/archive/design/authorization-design-v4-2026-12-26.md#2.2 列表、详情、写操作各自实现范围判断` | 72–75 | **P3 已收敛**：共享 WorkOrderAccessPolicy 只保留查看谓词并生成不可变 WorkOrderScope；SQL、内存仓… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.3 数据范围与投影耦合 | `docs/archive/design/authorization-design-v4-2026-12-26.md#2.3 数据范围与投影耦合` | 76–79 | 备件员只看关联字段、操作工只看许可摘要、维修工对他人受派的自己报修工单只读等规则，混合接口权限、资源资格与响应投影，测试难穷举。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.4 权限矩阵缺少可执行约束 | `docs/archive/design/authorization-design-v4-2026-12-26.md#2.4 权限矩阵缺少可执行约束` | 80–83 | 文档/OpenAPI/Controller 注解没有三方机器校验；当前 permissions.md 是人工矩阵，仍可能漂移。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.5 拒绝路径可观测性与日志 | `docs/archive/design/authorization-design-v4-2026-12-26.md#2.5 拒绝路径可观测性与日志` | 84–87 | 方法授权失败已有 trace 日志；资源越界与普通不存在共用状态码/错误码，缺内部原因；ApiException.notFound(messag… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.6 已登记契约/实现差异（P0 必须先处理） | `docs/archive/design/authorization-design-v4-2026-12-26.md#2.6 已登记契约/实现差异（P0 必须先处理）` | 88–105 | 状态更新（2026-12-26）：P0a–P0e 已完成，P1 权限注册已完成，P2 接口门禁迁移已完成，P3 读取范围与投影已完成，P4 写操… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3. 方案比较与决策 | `docs/archive/design/authorization-design-v4-2026-12-26.md#3. 方案比较与决策` | 106–117 | **不做完整动态 RBAC 的原因**：动态 RBAC 只决定“维修工能否调用接单接口”，决定不了“是否指派给我、状态是否允许、许可是否最新”；… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 目标架构 | `docs/archive/design/authorization-design-v4-2026-12-26.md#4. 目标架构` | 118–154 | 4.1 分层与职责（职责关系，不是请求执行顺序） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4.1 分层与职责（职责关系，不是请求执行顺序） | `docs/archive/design/authorization-design-v4-2026-12-26.md#4.1 分层与职责（职责关系，不是请求执行顺序）` | 120–134 | 下图只表示职责分层；实际请求顺序受幂等、许可预检、参数绑定影响，**执行顺序以 §8 为准**。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.2 概念模型（精简版） | `docs/archive/design/authorization-design-v4-2026-12-26.md#4.2 概念模型（精简版）` | 135–147 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.3 明确不建的通用框架 | `docs/archive/design/authorization-design-v4-2026-12-26.md#4.3 明确不建的通用框架` | 148–154 | 不建 DomainAccessPolicy 通用接口、统一 AuthzDecision 框架、策略引擎或授权注册中心； | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5. 权限码与角色映射 | `docs/archive/design/authorization-design-v4-2026-12-26.md#5. 权限码与角色映射` | 155–218 | Permission 只定义 **37 个用户权限码**；RolePermissions 四角色→用户权限码集合。机器告警接口不进用户权限枚举，… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5.1 角色规模与关键差异 | `docs/archive/design/authorization-design-v4-2026-12-26.md#5.1 角色规模与关键差异` | 159–170 | 完整 operation→权限码→角色清单以 §5.2 为准；生产映射唯一来源是 RolePermissions，人工批准的完整角色映射保存在独… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5.2 43 个 operation 的接口级权限清单（人工批准基准） | `docs/archive/design/authorization-design-v4-2026-12-26.md#5.2 43 个 operation 的接口级权限清单（人工批准基准）` | 171–218 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6. 领域资源授权规则 | `docs/archive/design/authorization-design-v4-2026-12-26.md#6. 领域资源授权规则` | 219–332 | 6.1 工单：可见资格、动作归属、状态机分离 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6.1 工单：可见资格、动作归属、状态机分离 | `docs/archive/design/authorization-design-v4-2026-12-26.md#6.1 工单：可见资格、动作归属、状态机分离` | 221–255 | **可见资格（WorkOrderScope / canView）** | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.2 安全许可与预占读取 | `docs/archive/design/authorization-design-v4-2026-12-26.md#6.2 安全许可与预占读取` | 256–264 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.3 备件关联谓词 | `docs/archive/design/authorization-design-v4-2026-12-26.md#6.3 备件关联谓词` | 265–276 | workOrderHasSparePartLink(workOrderId) := | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.4 AI 诊断与 AgentRun（P0 重点，契约冻结） | `docs/archive/design/authorization-design-v4-2026-12-26.md#6.4 AI 诊断与 AgentRun（P0 重点，契约冻结）` | 277–325 | **发起 AI 建议 POST /api/work-orders/{id}/advice** | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.5 报修并单确认信息与间接写入 | `docs/archive/design/authorization-design-v4-2026-12-26.md#6.5 报修并单确认信息与间接写入` | 326–332 | 同设备、同故障码（equipment_id + fault_type_code）的开放工单会触发合并；维修工可能对**本人不可见**的开放工单并… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7. 代码落地设计 | `docs/archive/design/authorization-design-v4-2026-12-26.md#7. 代码落地设计` | 333–365 | 7.1 Spring Security 与权限码 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7.1 Spring Security 与权限码 | `docs/archive/design/authorization-design-v4-2026-12-26.md#7.1 Spring Security 与权限码` | 335–343 | 新增 Permission（仅 37 个用户权限码）、RolePermissions（四角色→权限集合）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.2 工单 Scope 与查询一致性 | `docs/archive/design/authorization-design-v4-2026-12-26.md#7.2 工单 Scope 与查询一致性` | 344–349 | WorkOrderAccessPolicy 只保留共享谓词并生成不可变 WorkOrderScope；查询方法只接收 Scope（及筛选条件），… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.3 领域策略与投影范围（避免过度设计） | `docs/archive/design/authorization-design-v4-2026-12-26.md#7.3 领域策略与投影范围（避免过度设计）` | 350–361 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.4 数据库与部署 | `docs/archive/design/authorization-design-v4-2026-12-26.md#7.4 数据库与部署` | 362–365 | 不新增表、不新增 Flyway 迁移、不改变 JWT claim 格式；无新服务/缓存/中间件；每阶段独立提交、可回滚，不维护长期双轨授权开关。… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 8. 错误语义与执行顺序 | `docs/archive/design/authorization-design-v4-2026-12-26.md#8. 错误语义与执行顺序` | 366–414 | 8.1 基本分类 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8.1 基本分类 | `docs/archive/design/authorization-design-v4-2026-12-26.md#8.1 基本分类` | 368–380 | **不规定全局固定 401→403→404→409 顺序**；有效（可被业务处理）请求坚持“接口权限 → 资源范围 → 状态”的授权优先级，特殊… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 8.2 特殊端点执行顺序（必须冻结/保持） | `docs/archive/design/authorization-design-v4-2026-12-26.md#8.2 特殊端点执行顺序（必须冻结/保持）` | 381–399 | **锁顺序不可统一改写**：api.md §6 的条件加锁顺序必须保留。/cancel 先无锁读工单取 equipment_id，无条件先锁 e… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 8.3 非 REST 与其他入口安全边界 | `docs/archive/design/authorization-design-v4-2026-12-26.md#8.3 非 REST 与其他入口安全边界` | 400–414 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 9. 拒绝可观测性 | `docs/archive/design/authorization-design-v4-2026-12-26.md#9. 拒绝可观测性` | 415–422 | **P5 已实施**：ApiException.notFound(message) 的 message 由调用方传入，统一的是状态码与 NOT_… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 10. 测试与验收 | `docs/archive/design/authorization-design-v4-2026-12-26.md#10. 测试与验收` | 423–509 | 10.1 独立权限矩阵、方法安全与防假阳性 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 10.1 独立权限矩阵、方法安全与防假阳性 | `docs/archive/design/authorization-design-v4-2026-12-26.md#10.1 独立权限矩阵、方法安全与防假阳性` | 425–463 | **独立期望表**（人工批准，不从生产 RolePermissions 推导）固定： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 10.2 OpenAPI、契约与静态约束 | `docs/archive/design/authorization-design-v4-2026-12-26.md#10.2 OpenAPI、契约与静态约束` | 464–483 | **P1/P2 验收拆分**：P1 校验注册表、角色集合、OpenAPI 与旧角色注解等价（保留旧 hasRole 时不要求 Handler 权… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 10.3 反向验收（按阶段生效，不引变异测试框架） | `docs/archive/design/authorization-design-v4-2026-12-26.md#10.3 反向验收（按阶段生效，不引变异测试框架）` | 484–500 | 各阶段执行对应反向验收并留证据；P5 汇总全部证据，不要求 P0 完成后续阶段才存在的注入项。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 10.4 验收门槛 | `docs/archive/design/authorization-design-v4-2026-12-26.md#10.4 验收门槛` | 501–509 | 37 个用户权限码注册完整；40 个 JWT Handler 全部使用 hasAuthority 单一权限表达式；Controller 0 个 … | 读：需要该小节规则时；不读：未涉及该子主题 |
| 11. 分阶段实施计划 | `docs/archive/design/authorization-design-v4-2026-12-26.md#11. 分阶段实施计划` | 510–522 | 每阶段独立提交、可回滚；已登记缺陷单独修复与验收，行为等价重构不夹带权限变更。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 12. 风险与缓解 | `docs/archive/design/authorization-design-v4-2026-12-26.md#12. 风险与缓解` | 523–538 | 该小节规则与说明 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 13. 明确不做的事情（非目标） | `docs/archive/design/authorization-design-v4-2026-12-26.md#13. 明确不做的事情（非目标）` | 539–547 | 不建 role/permission/user_role/role_permission 表、不做权限后台、多角色、继承、缓存热更新。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 14. 实施检查点（冻结后待办，不作为评审阻塞项） | `docs/archive/design/authorization-design-v4-2026-12-26.md#14. 实施检查点（冻结后待办，不作为评审阻塞项）` | 548–560 | 以下条目按 P0→P5 在实施中用代码、测试与文档证据逐项关闭；未验证项保持“待验证”登记，不宣称已修复。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 附录 A：证据索引 | `docs/archive/design/authorization-design-v4-2026-12-26.md#附录 A：证据索引` | 561–568 | 权限矩阵与数据范围：[docs/permissions.md](permissions.md)、[docs/api.md](api.md)、[d… | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md`

全文 206 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 目标与边界 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#1. 目标与边界` | 10–17 | 一条命令从干净仓库启动完整系统：bash scripts/compose-up.sh（内部执行 docker compose up -d --b… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 部署拓扑 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#2. 部署拓扑` | 18–45 | 浏览器（PC / 手机） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 容器清单与职责 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#3. 容器清单与职责` | 46–63 | 九常驻服务（frontend/backend/mysql/mosquitto/simulator/agent/prometheus/alertm… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 启动顺序与初始化 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#4. 启动顺序与初始化` | 64–72 | 1. mysql、mosquitto 各自健康后，backend 启动；backend 不依赖 rag-index 成功（allowlist 缺… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 配置矩阵 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#5. 配置矩阵` | 73–101 | .env 不入库，模板为 .env.example；scripts/compose-up.sh 首次运行用 openssl rand 生成强随机… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 网络、反向代理与安全边界 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#6. 网络、反向代理与安全边界` | 102–109 | 仅 frontend 对外发布宿主端口；backend、mysql、mosquitto、simulator、rag-index、agent 不发… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7. 数据卷与持久化 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#7. 数据卷与持久化` | 110–117 | equipops-mysql-data：命名卷挂载 MySQL 数据目录；docker compose down 保留，docker compo… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8. 一键操作 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#8. 一键操作` | 118–141 | 首次或修改代码后：生成 .env（如不存在）、构建并启动，等待后端健康与种子成功 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9. 验收方案 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#9. 验收方案` | 142–151 | 从干净状态（docker compose down -v）执行 bash scripts/compose-up.sh，确认所有服务状态、seed… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 10. 实施记录 | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#10. 实施记录` | 152–176 | **验收环境（2026-12-23，VM）**：Ubuntu 24.04，3.8 GiB 内存，Docker 29.9.2，Docker Com… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 11. 第三阶段只读 AI 服务部署与实施记录（2026-12-23，VM） | `docs/archive/design/deployment-design-and-acceptance-2026-12-25.md#11. 第三阶段只读 AI 服务部署与实施记录（2026-12-23，VM）` | 177–206 | **增量拓扑**： | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md`

全文 469 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 测试对象分开命名 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#1. 测试对象分开命名` | 9–24 | **测试层级与真实 MySQL 边界（第五轮 P3-03）**： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 测试用例模板 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#2. 测试用例模板` | 25–28 | 每条测试必须包含：测试编号、初始数据（设备编号、工单、库存、角色、时间点）、操作人、请求头（Idempotency-Key；安全许可为 expe… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 时钟注入 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#3. 时钟注入` | 29–34 | 业务代码使用 Clock 抽象；测试注入固定时钟。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 并发测试（唯一预期） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#4. 并发测试（唯一预期）` | 35–64 | 实现：MySQL active_dedup_key、qr_token.active_equipment_id、downtime.active_e… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 端到端场景（固定数据） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#5. 端到端场景（固定数据）` | 65–77 | 固定：设备 CP-01-001（空压机，A 类，动力车间）、设备 CP-01-002（空压机，C 类，动力车间）；备件 SP-OIL-001（现… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 业务规则测试（补充） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6. 业务规则测试（补充）` | 78–308 | 6.1 状态机、维修周期与返工 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6.1 状态机、维修周期与返工 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.1 状态机、维修周期与返工` | 80–94 | accepted → paused → continue-repair：暂停前无 repair_cycle；恢复时创建 cycle_no=1、i… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.2 安全许可 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.2 安全许可` | 95–107 | **初始版本/检查项来源（version=0 语义）**：刚进入 accepted 的工单 GET safety-permits 返回 late… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.3 重复工单、故障类型与疑似重复 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.3 重复工单、故障类型与疑似重复` | 108–119 | 故障类型字段：fault_type_code 标准码用于 dedup_key、去重、报表分组、接口过滤；source_fault_code/eq… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.4 备件、库存不变量与并发 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.4 备件、库存不变量与并发` | 120–150 | 所有数量参数 ≤ 0 → 400（receive/issue/return/reserve/release 不适用 qty）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.5 维修记录、验收、附件、更正 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.5 维修记录、验收、附件、更正` | 151–163 | 维修记录：in_progress 时维修工 upsert；非本人或非 in_progress 403/409；提交验收前缺任一必填项 → 400… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.6 转单 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.6 转单` | 164–171 | assigned/accepted 可申请；in_progress 后申请 409；同一工单已有 pending 再申请 409（应用检查 + … | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.7 停机与设备状态 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.7 停机与设备状态` | 172–183 | 同一设备一条活跃停机（active_equipment_id 唯一索引 + 设备行锁双测；直接并发插入第二条触发唯一键失败）；不同故障新工单关联… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.8 幂等（全写操作，租约 + fencing） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.8 幂等（全写操作，租约 + fencing）` | 184–203 | 每个业务写接口至少覆盖： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.9 登录、JWT 与权限 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.9 登录、JWT 与权限` | 204–210 | 登录成功返回 JWT（含 iss=equipops、aud=equipops-api、sub、**单数 role（小写角色枚举）**、exp；响… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.10 SLA、通知与报表 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.10 SLA、通知与报表` | 211–230 | sla_class 创建时快照：A/B/C 对应 due_response_at/due_resolve_at；改 priority 或设备 c… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.11 人工报修事件与取消闭环 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.11 人工报修事件与取消闭环` | 231–237 | **人工报修落库**：POST /api/work-orders 新建成功 → 同事务存在 1 条 equipment_event（source… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.12 Agent 复核状态机、重开与并发 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.12 Agent 复核状态机、重开与并发` | 238–251 | 状态：创建 agent_review 为 pending、version=1，agent_run_id=latest_agent_run_id=… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.13 第三轮审计回归（P1-01～P3-02） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.13 第三轮审计回归（P1-01～P3-02）` | 252–263 | **P1-01 媒体协商**：合并解析多个 Accept 头（重复头一个合法一个不合法、第二个头非法、精确 application/json;q… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.14 第四轮审计回归（P1-01～P3-02） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.14 第四轮审计回归（P1-01～P3-02）` | 264–275 | **P1-01 媒体过滤路径与 MVC 一致**：根路径与 server.servlet.context-path=/equipops 下的写请… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.15 第五轮审计回归（P2-01～P3-03） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.15 第五轮审计回归（P2-01～P3-03）` | 276–285 | **P2-01 Accept 原始语法严格校验**：过滤器在 Spring 归一化之前逐个校验原始 Accept 头：q 值必须为无引号 RFC… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.16 第二阶段三项业务修正（V7/V8） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.16 第二阶段三项业务修正（V7/V8）` | 286–292 | **取消工单不自动退库与待退库任务**：内存 HTTP（WorkOrderCancelHttpIntegrationTest、SparePart… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.17 第二阶段工业数据接入与实时推送（V9） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.17 第二阶段工业数据接入与实时推送（V9）` | 293–300 | **MQTT 遥测校验与幂等（21 个新增用例）**：TelemetryPayloadParserTest（8）与 TelemetryThres… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.18 Docker Compose 一键部署（2026-12-23） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#6.18 Docker Compose 一键部署（2026-12-23）` | 301–308 | **干净启动与启动顺序**：VM Docker 29.9.2 + Compose v5.6.1，执行 docker compose down -… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7. 故障注入（Agent/工具）与状态唯一断言 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#7. 故障注入（Agent/工具）与状态唯一断言` | 309–344 | 注：输入防泄漏启发式（最长公共子串/shingle/标题指纹）为**可选增强**，不计入一期验收门槛（见设计基线 §11）；未实现时下表涉及 i… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8. Agent/RAG 评测（明确 local_only 排除） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#8. Agent/RAG 评测（明确 local_only 排除）` | 345–367 | **两组评测分开（冻结）**： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9. 总体通过标准（验收门槛，待执行） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#9. 总体通过标准（验收门槛，待执行）` | 368–380 | 以下是冻结的验收门槛。**第一阶段核心闭环状态（2026-12-21）**：已由 #25 验收通过，第一轮独立审计 10 项与第二轮独立审计 1… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 10. 怎么跑 | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#10. 怎么跑` | 381–387 | Java：mvn test；集成测试脚本跑 5 个 E2E + A-01；MySQL 8.4 实库用 Testcontainers（2C4G V… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 11. 契约/恢复/前端/安全/非功能测试（v14 补齐，合并前门槛） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#11. 契约/恢复/前端/安全/非功能测试（v14 补齐，合并前门槛）` | 388–406 | 以下为 v13 新增、v14 补齐的合并前门槛（编码前放行门通过后进入实现，实现完成合并前必须全部通过）。输入防泄漏启发式仍为可选增强，不在本节… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 12. 第三阶段只读 AI MVP 测试记录（2026-12-23） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#12. 第三阶段只读 AI MVP 测试记录（2026-12-23）` | 407–452 | **Python 服务与检索**： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 13. 全项目 Playwright E2E 验收（2026-12-25） | `docs/archive/design/testing-design-v14-and-acceptance-2026-12-25.md#13. 全项目 Playwright E2E 验收（2026-12-25）` | 453–469 | 覆盖范围（7 个 spec / 25 用例，frontend/e2e/）： | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md`

全文 469 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 0. 结论摘要与已冻结决策 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#0. 结论摘要与已冻结决策` | 11–32 | **保留服务端会话方案：MySQL user_session + 随机 opaque 会话 ID + HttpOnly Cookie + Spr… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 1. 现状与问题 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#1. 现状与问题` | 33–41 | HS256 JWT，30 分钟 TTL，claims 含 role/username/workshop；无 jti、无服务端吊销、无 refre… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 目标与非目标 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#2. 目标与非目标` | 42–59 | 2.1 目标 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2.1 目标 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#2.1 目标` | 44–52 | 1. 浏览器只通过 HttpOnly Cookie 持有随机会话 ID，JS/localStorage/sessionStorage 不保存认证… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.2 非目标 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#2.2 非目标` | 53–59 | 不接 SSO/LDAP/OIDC/Keycloak/Spring Authorization Server；不做原生 App/PDA；不做 Re… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3. 冻结原则与关键前提 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#3. 冻结原则与关键前提` | 60–69 | 1. **同源单体**：Nginx 同时提供 SPA、/api、/ws；不引入 CORS。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 选型合理性与自研范围 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#4. 选型合理性与自研范围` | 70–87 | **结论**：继续 MySQL 服务端会话；自研范围限定为会话生成、存储、验证、过期/吊销。CSRF、SecurityContext、授权与错误… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 认证过滤链、状态码矩阵与 CSRF | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#5. 认证过滤链、状态码矩阵与 CSRF` | 88–148 | 5.1 过滤器/职责顺序 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5.1 过滤器/职责顺序 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#5.1 过滤器/职责顺序` | 90–106 | SessionAuthenticationFilter（OncePerRequestFilter，放在 SecurityContextHolde… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5.2 认证/CSRF 状态矩阵（冻结） | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#5.2 认证/CSRF 状态矩阵（冻结）` | 107–133 | 实现要点： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5.3 机器接口与监控接口精确豁免 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#5.3 机器接口与监控接口精确豁免` | 134–139 | 仅 POST /api/integrations/alarms 与 POST /api/integrations/alarms/recovery… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5.4 CSRF 生命周期 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#5.4 CSRF 生命周期` | 140–148 | 1. **首访**：SPA 启动调用 GET /api/auth/me；未登录 401 + CSRF Cookie；前端等待初始化完成后允许登录… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6. Cookie、HTTPS 与配置 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#6. Cookie、HTTPS 与配置` | 149–166 | 浏览器可能恢复上次会话，服务端过期时间始终是安全边界。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7. 会话数据模型与生命周期 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#7. 会话数据模型与生命周期` | 167–245 | 7.1 V12 user_session（Flyway） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7.1 V12 `user_session`（Flyway） | ``docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#7.1 V12 `user_session`（Flyway） `` | 169–202 | create table user_session ( | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.2 原子续期与被动请求 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#7.2 原子续期与被动请求` | 203–217 | 条件 SQL： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.3 清理任务 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#7.3 清理任务` | 218–222 | 显式启用 @EnableScheduling（专用配置类）；清理任务分批删除 expires_at < now-7d 或 revoked_at … | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.4 吊销与账号变更语义（冻结） | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#7.4 吊销与账号变更语义（冻结）` | 223–239 | 四个角色权限集合不是简单高低等级，必须按权限集合差异与数据范围变化判断，不能仅按角色名字比较。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.5 权限即时生效与幂等回放 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#7.5 权限即时生效与幂等回放` | 240–245 | 每次请求从 user 现算权限与 WorkOrderScope，覆盖全部 Controller。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 8. 登录、登出与身份一致性 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#8. 登录、登出与身份一致性` | 246–266 | 8.1 登录 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8.1 登录 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#8.1 登录` | 248–253 | 保持严格 JSON、限流、5 次失败锁定 15 分钟、BCrypt、enabled 检查。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 8.2 登出 `POST /api/auth/logout` | ``docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#8.2 登出 `POST /api/auth/logout` `` | 254–259 | permitAll + 强制 CSRF；无请求体（ApiMediaTypeFilter 无请求体写接口 4→5；非空体在吊销前返回 400）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 8.3 业务写身份一致性 Header | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#8.3 业务写身份一致性 Header` | 260–266 | 21 个业务写接口必须携带 X-EquipOps-Actor-Id:<页面预期用户ID>；该 Header **不参与认证/授权**，只作执行一… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 9. WebSocket 认证、注册状态机与关闭码 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#9. WebSocket 认证、注册状态机与关闭码` | 267–297 | 9.1 握手阶段（HTTP 状态） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9.1 握手阶段（HTTP 状态） | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#9.1 握手阶段（HTTP 状态）` | 269–281 | Origin 精确匹配配置的 scheme://host[:port]，生产禁止通配符，不从未经验证的 Host/Forwarded 动态生成白… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 9.2 注册状态机（消除 H-01 竞态） | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#9.2 注册状态机（消除 H-01 竞态）` | 282–289 | 1. afterConnectionEstablished：创建连接并以 PENDING 状态加入注册表（按 session hash 索引），… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 9.3 已建立连接与复核 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#9.3 已建立连接与复核` | 290–297 | 每 60 秒按 session hash 去重复核（无连接不查询）：会话过期/吊销/禁用/权限丢失则关闭；数据库不可用关闭为 1011，不继续广… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 10. 前端认证生命周期与迁移 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#10. 前端认证生命周期与迁移` | 298–315 | utils/session.ts：移除 token 的 sessionStorage 读写；启动一次性清理旧 equipops.token，保留… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 11. 后端改动清单 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#11. 后端改动清单` | 316–349 | 11.1 退役/依赖 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 11.1 退役/依赖 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#11.1 退役/依赖` | 318–325 | 删除/退役：JwtClaims、JwtKeyRing、JwtTokenService、RotatingJwtDecoder、OAuth2 Res… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 11.2 新增 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#11.2 新增` | 326–338 | Flyway V12 user_session（28 表）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 11.3 修改 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#11.3 修改` | 339–349 | AuthService、LoginTransactionService：登录事务提交后写 Cookie/轮换 CSRF；currentUser … | 读：需要该小节规则时；不读：未涉及该子主题 |
| 12. OpenAPI、契约、测试与文档迁移清单 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#12. OpenAPI、契约、测试与文档迁移清单` | 350–400 | 12.1 契约数量复核（保持冻结） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 12.1 契约数量复核（保持冻结） | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#12.1 契约数量复核（保持冻结）` | 352–374 | OpenAPI 具体变更： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 12.2 必须同步的代码/测试/文档 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#12.2 必须同步的代码/测试/文档` | 375–400 | **契约与后端测试** | 读：需要该小节规则时；不读：未涉及该子主题 |
| 13. 测试与验收 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#13. 测试与验收` | 401–422 | 13.1 后端 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 13.1 后端 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#13.1 后端` | 403–412 | 会话：生成/格式/哈希、原始值不落库不入日志、空闲/绝对过期、并发条件续期、被动请求不续期、清理批次/重复执行/失败隔离。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 13.2 前端/E2E/部署 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#13.2 前端/E2E/部署` | 413–418 | Vitest：无 Authorization、Header-only CSRF/内置 XSRF 配置、authEpoch、401 不递归 log… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 13.3 校验命令 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#13.3 校验命令` | 419–422 | mvn test（本机）→ Linux VM 真实 MySQL 全量 → Python 61 → 前端 Vitest/build → VM 栈 … | 读：需要该小节规则时；不读：未涉及该子主题 |
| 14. 上线、回滚与风险 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#14. 上线、回滚与风险` | 423–454 | 14.1 发布单元与切换 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 14.1 发布单元与切换 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#14.1 发布单元与切换` | 425–431 | 发布单元：compose.yaml、scripts/compose-up.sh、.env.example、应用镜像、前端构建/镜像、Nginx/… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 14.2 回滚（含停机边界） | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#14.2 回滚（含停机边界）` | 432–440 | 1. **暂停认证写入与新 WS 握手**（维护模式/关闭登录入口），等待在途登录事务结束。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 14.3 风险清单 | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#14.3 风险清单` | 441–454 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 15. 实施顺序（方案已冻结，按此执行） | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#15. 实施顺序（方案已冻结，按此执行）` | 455–463 | 1. V12 迁移、SessionRepository/哈希/时钟/条件续期/清理任务 + 单元测试。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 16. 冻结决策（不再复审） | `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md#16. 冻结决策（不再复审）` | 464–469 | 1. 直接改库边界：不加 DB 触发器/版本列；受控维护入口同事务吊销；独立进程 WS 关闭最多 60 秒复核。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/pre-coding-audit.md`

全文 215 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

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
| P1-12 `order_no`、ID 和精度没有可执行约定 | ``docs/archive/pre-coding-audit.md#P1-12 `order_no`、ID 和精度没有可执行约定 `` | 141–146 | docs/domain-model.md:385 只规定 WO-yyyyMMdd-序号，没有并发生成算法、日界线时区和补号策略。主键是 bigi… | 读：需要该小节规则时；不读：未涉及该子主题 |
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

#### `docs/archive/reports/ai-generation-eval-2026-12-23.md`

全文 116 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 总体指标 | `docs/archive/reports/ai-generation-eval-2026-12-23.md#1. 总体指标` | 15–27 | 注：评测前 8 题冒烟发现危险词过滤误报（“不得强制复位或短接联锁”被按前 4 字截断前缀判为危险），已修复为“同分句内否定词作用到并列动词”，… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 索引内 50 题（主评测） | `docs/archive/reports/ai-generation-eval-2026-12-23.md#2. 索引内 50 题（主评测）` | 28–46 | **主要问题** | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 留出集 20 题 | `docs/archive/reports/ai-generation-eval-2026-12-23.md#3. 留出集 20 题` | 47–71 | 3.1 不可答 10 题（答案只在未入库的 2 份留出文档） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3.1 不可答 10 题（答案只在未入库的 2 份留出文档） | `docs/archive/reports/ai-generation-eval-2026-12-23.md#3.1 不可答 10 题（答案只在未入库的 2 份留出文档）` | 49–61 | 严格口径无依据识别率 **0%**（目标建议 ≥90%）；即使按“空内容未作答”宽口径也只有 40%。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3.2 可答对照 10 题 | `docs/archive/reports/ai-generation-eval-2026-12-23.md#3.2 可答对照 10 题` | 62–71 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4. 延迟与输出长度 | `docs/archive/reports/ai-generation-eval-2026-12-23.md#4. 延迟与输出长度` | 72–78 | wall_ms 统计范围：Python AgentService.advise 单次调用（检索、上下文/Prompt 预算、真实模型调用、输出与… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 当前 AI 模块技术栈 | `docs/archive/reports/ai-generation-eval-2026-12-23.md#5. 当前 AI 模块技术栈` | 79–91 | 该小节规则与说明 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 结论 | `docs/archive/reports/ai-generation-eval-2026-12-23.md#6. 结论` | 92–116 | **通过的部分（安全与可追溯性）** | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/reports/ai-p0-issues-register.md`

全文 35 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 问题总表 | `docs/archive/reports/ai-p0-issues-register.md#1. 问题总表` | 8–23 | 该小节规则与说明 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 当前状态、已完成项与暂缓项 | `docs/archive/reports/ai-p0-issues-register.md#2. 当前状态、已完成项与暂缓项` | 24–30 | **语义拒答**：已完成检索阈值离线扫描（[ai-retrieval-threshold-sweep-2026-12-24.md](ai-ret… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 结果口径提醒 | `docs/archive/reports/ai-p0-issues-register.md#3. 结果口径提醒` | 31–35 | 评测结果只衡量固定语料版本与当次模型配置（2026-12-23 基线生成 qwen-flash；2026-12-24 v3 评测报告为生成与裁判… | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/reports/ai-p0-revision-2026-12-23.md`

全文 112 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 基线问题 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#1. 基线问题` | 8–14 | 留出不可答 10 题：严格 no_evidence 拒答 0/10；4 题空结果（limited）、4 题自信误答（sufficient 且引用… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 修订方案 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#2. 修订方案` | 15–35 | 2.1 Prompt 收紧 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2.1 Prompt 收紧 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#2.1 Prompt 收紧` | 17–23 | 先判定资料是否**直接回答**用户问题；资料只泛泛相关、只涉及相邻故障/设备或缺少问题所问的具体参数、对象、步骤时，必须返回 no_eviden… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.2 后校验兜底 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#2.2 后校验兜底` | 24–29 | 当 evidence_label=sufficient 且无冲突，但 causes、steps、part_suggestions 全空时，归一化… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 2.3 明确不做 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#2.3 明确不做` | 30–35 | 不改检索、分词、索引与模型（仍 qwen-flash、temperature=0）。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3. 验证与复测方案 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#3. 验证与复测方案` | 36–46 | Python 单测：新增 sufficient 空输出归一化用例及 Prompt 关键约束断言；全量 unittest 通过。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 执行结果 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#4. 执行结果` | 47–54 | **已保留的代码改动**：后校验将 sufficient 且无冲突但 causes/steps/part_suggestions 全空的输出归一… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 当前生效 Prompt 与状态（2026-12-24） | `docs/archive/reports/ai-p0-revision-2026-12-23.md#5. 当前生效 Prompt 与状态（2026-12-24）` | 55–76 | **状态**：工作区 Prompt 保持基线；代码保留后校验空壳归一化、eval_generation.py --ids 子集评测以及 JSON… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 复核发现与后续解决方案（2026-12-24） | `docs/archive/reports/ai-p0-revision-2026-12-23.md#6. 复核发现与后续解决方案（2026-12-24）` | 77–112 | 外部只读复核 4 轮共 150 条评测记录与报告，并核对服务、评测脚本和语料；复核期间外部模型调用 0 次、未改代码。结论：Prompt 收紧未… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6.1 已核实问题 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#6.1 已核实问题` | 81–88 | **指标偏差与“假退化”**：旧“对照完整回答”要求金标命中且 causes、steps 均非空，不等于语义正确。v2 相对基线少拿分的 5 题… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.2 解决方案与优先级 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#6.2 解决方案与优先级` | 89–96 | 1. **已修复 Java/Python 危险词否定判断不一致**：Java 改为与 Python 一致的同分句规则（以匹配点向前最多 24 个… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.3 当前状态 | `docs/archive/reports/ai-p0-revision-2026-12-23.md#6.3 当前状态` | 97–100 | 截至 2026-12-24 晚（基线实验时点）：已完成复核与双端否定判断修复及测试；候选 Prompt A 批失败已回退基线；JSON Obje… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.4 候选 Prompt A 批实测（2026-12-24） | `docs/archive/reports/ai-p0-revision-2026-12-23.md#6.4 候选 Prompt A 批实测（2026-12-24）` | 101–107 | 使用外部复核给出的候选 System Prompt 替换基线，仅测 A 批 10 题（H03/H04/H06/H09/H10/H13/H17/H… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 6.5 JSON Object + 一次格式修复实测（2026-12-24） | `docs/archive/reports/ai-p0-revision-2026-12-23.md#6.5 JSON Object + 一次格式修复实测（2026-12-24）` | 108–112 | 采用 response_format=json_object + Pydantic 严格结构校验 + 最多 1 次格式修复重问（不开启 json… | 读：需要该小节规则时；不读：未涉及该子主题 |

#### `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md`

全文 79 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 背景与目标 | `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md#1. 背景与目标` | 8–13 | 语义拒答拟采用分层门禁：先用检索分数阈值做低成本初筛，再决定是否加生成前充分性裁判。当前 Retriever.search 使用 SQLite … | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 数据与操作口径 | `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md#2. 数据与操作口径` | 14–20 | 索引内可答题：agent/evals/in_index_50.jsonl，50 题。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 扫描与指标 | `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md#3. 扫描与指标` | 21–31 | 候选阈值：0、全部观测到的 top-1 分数及相邻唯一分数的中点；输出按阈值排序的完整结果。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 决策规则（预设） | `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md#4. 决策规则（预设）` | 32–37 | 期望同时满足：不可答拒绝率 ≥ 7/10；可答题误拒 ≤ 1/60（索引内 50 + 留出对照 10）；索引内有效 Recall@5 ≥ 0.9… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 执行产物 | `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md#5. 执行产物` | 38–43 | 脚本：agent/scripts/eval_retrieval_threshold.py | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 风险与边界 | `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md#6. 风险与边界` | 44–49 | 留出不可答仅 10 题，且已参与此前 Prompt 调试；扫描结果属于探索性证据，不能声明泛化效果。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7. 实测结果（2026-12-24） | `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md#7. 实测结果（2026-12-24）` | 50–68 | 索引版本 31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043，分词… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8. 结论与下一步 | `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md#8. 结论与下一步` | 69–74 | **结论：单一 top-1 阈值不足以独立承担语义拒答。** 虽然在 10 道留出不可答题上存在窄区间（14.8657 < T <= 15.35… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9. 产物与复现 | `docs/archive/reports/ai-retrieval-threshold-sweep-2026-12-24.md#9. 产物与复现` | 75–79 | 脚本：agent/scripts/eval_retrieval_threshold.py | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/reports/ai-semantic-alignment-2026-12-24.md`

全文 142 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 抽样与覆盖 | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#1. 抽样与覆盖` | 11–18 | 抽样方式：目的性分层抽样（非随机），覆盖 9 个主题类别、索引内与留出集、以及已知边界题（Q06 多源金标、Q40 多个等价来源、H19 基线曾… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. Rubric 与计数口径 | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#2. Rubric 与计数口径` | 19–35 | 对每条 cause / step / part_suggestion（本样本最后一类为 0）对照其 citation_ids 指向的引文： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 总体结果 | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#3. 总体结果` | 36–45 | 149 条断言：**S=132（88.6%）、P=15（10.1%）、U=2（1.3%）**；支持 + 部分支持合计 147/149（98.7%… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 逐题结果 | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#4. 逐题结果` | 46–70 | 该小节规则与说明 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 主要发现 | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#5. 主要发现` | 71–84 | 1. **核心事实与安全边界可靠**：20 条中所有数值参数（105°C/100°C、0.65/0.8 MPa、0.15 MPa/4000 h、… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 结论与建议 | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#6. 结论与建议` | 85–93 | 结论：本轮 20 条对齐证明**主要答案质量可用**（16/18 可答无 U、2/2 不可答正确拒答、全部关键参数有据），但**不能把自动 su… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7. runtime 结果复核（2026-12-25） | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#7. runtime 结果复核（2026-12-25）` | 94–142 | 目的：同一 20 个题目 ID 的 2026-12-25 runtime 70 题复跑输出与 v3 输出并非逐字相同（18 条可答输出均发生变化… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 7.1 总体结果 | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#7.1 总体结果` | 100–110 | 18 条可答输出共 **154 条断言**（causes 49 条 + steps 105 条 + part_suggestions 0 条）；… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.2 逐题结果 | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#7.2 逐题结果` | 111–135 | 该小节规则与说明 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7.3 主要发现与边界 | `docs/archive/reports/ai-semantic-alignment-2026-12-24.md#7.3 主要发现与边界` | 136–142 | 1. **核心事实、安全边界与拒答保持稳定**：关键数值（105°C/100°C、0.65/0.8 MPa、0.15 MPa/4000 h、0.… | 读：需要该小节规则时；不读：未涉及该子主题 |

#### `docs/archive/reports/ai-structured-output-2026-12-24.md`

全文 80 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 问题与证据 | `docs/archive/reports/ai-structured-output-2026-12-24.md#1. 问题与证据` | 9–14 | 候选 Prompt A 批 10 题（10 次调用）：5 succeeded、5 degraded；5 次均为 MODEL_UNPARSEABL… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 调研结论（成熟做法） | `docs/archive/reports/ai-structured-output-2026-12-24.md#2. 调研结论（成熟做法）` | 15–30 | 参考阿里云百炼《如何让千问生成 JSON 字符串》： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 本项目落地方案 | `docs/archive/reports/ai-structured-output-2026-12-24.md#3. 本项目落地方案` | 31–52 | 保留当前基线 SYSTEM_PROMPT 与现有业务校验，新增两层： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 验证结果（2026-12-24） | `docs/archive/reports/ai-structured-output-2026-12-24.md#4. 验证结果（2026-12-24）` | 53–75 | 4.1 离线验证 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4.1 离线验证 | `docs/archive/reports/ai-structured-output-2026-12-24.md#4.1 离线验证` | 55–59 | Python 单测 **23 项通过**（原 19 项 + 新增 4 项）：覆盖 JSON 解析失败/INVALID_ITEM 触发一次修复后成… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.2 真实 A 批 10 题结果 | `docs/archive/reports/ai-structured-output-2026-12-24.md#4.2 真实 A 批 10 题结果` | 60–69 | 使用基线 Prompt + JSON Object 模式 + Pydantic + 最多 1 次格式修复，运行原 A 批 10 题（H03/H0… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 4.3 后续建议 | `docs/archive/reports/ai-structured-output-2026-12-24.md#4.3 后续建议` | 70–75 | 1. 保留 JSON Object + Pydantic + 一次修复重问作为格式层加固；它不改变既有业务契约，且离线测试覆盖异常路径。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5. 边界与后续 | `docs/archive/reports/ai-structured-output-2026-12-24.md#5. 边界与后续` | 76–80 | 该方案解决的是输出格式与结构校验问题，不解决模型跨设备误答或证据不足时仍作答的语义问题；后者仍受基线 Prompt 与已知局限约束。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md`

全文 554 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 背景 | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#1. 背景` | 8–13 | 检索阈值离线扫描表明：单一 top-1 阈值无法独立承担语义拒答。H01/H05/H06 等“检索相关但资料不充分”的题得分高于多道可答题，阈值… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 独立校准集（已补建） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#2. 独立校准集（已补建）` | 14–34 | 文件：agent/evals/calibration_20.jsonl，共 20 题，与既有 50+20 题无重复： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2.1 校准集离线预扫（0 次模型调用） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#2.1 校准集离线预扫（0 次模型调用）` | 23–34 | 按与 eval_retrieval.py 相同的检索调用和 fault 映射，top-1 分布： | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3. 裁判位置与数据流 | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#3. 裁判位置与数据流` | 35–51 | 建议链路（本轮只在离线脚本验证，不改 AgentService）： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 裁判输出结构 | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#4. 裁判输出结构` | 52–80 | 使用与主生成相同的 json_object + Pydantic 严格模型（extra="forbid", strict=True）： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4.1 程序侧确定性校验 | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#4.1 程序侧确定性校验` | 74–80 | verdict 只能取四个枚举值；未知值判为裁判无效。 | 读：需要该小节规则时；不读：未涉及该子主题 |
| 5. 当前裁判 System Prompt（`judge-v3-2026-12-24`） | ``docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#5. 当前裁判 System Prompt（`judge-v3-2026-12-24`） `` | 81–105 | 你是设备维修知识库的“资料充分性裁判”，只判断给定资料能否直接回答用户问题，不回答用户问题，不提供维修建议。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 6. 小样本验证方案与调用预算 | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#6. 小样本验证方案与调用预算` | 106–126 | Phase 0：裁判单独验证（最多 20 次调用） | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| Phase 0：裁判单独验证（最多 20 次调用） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#Phase 0：裁判单独验证（最多 20 次调用）` | 108–119 | 输入：校准集 20 题各自 top-5 检索父块（不先套阈值），每题调用裁判 1 次，qwen-flash、temperature=0、JSON… | 读：需要该小节规则时；不读：未涉及该子主题 |
| Phase 1：端到端小样本（仅 Phase 0 通过后，最多 20 次调用） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#Phase 1：端到端小样本（仅 Phase 0 通过后，最多 20 次调用）` | 120–126 | 10 题回归联调集：高分不可答 H01/H05/H06 + CAL-U08/CAL-U10，与可答对照 CAL-C02/CAL-C05/CAL-… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 7. 非目标与边界 | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#7. 非目标与边界` | 127–133 | 不改检索、索引、分词、模型名和主 System Prompt；不新增事实证明表或按题号/关键词硬编码规则。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 8. 执行前决定（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#8. 执行前决定（2026-12-24）` | 134–139 | 1. partial 与 insufficient 一律映射 no_evidence，conflict 映射 manual_review_req… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 9. Phase 0 v1 实测结果（旧校准集，2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#9. Phase 0 v1 实测结果（旧校准集，2026-12-24）` | 140–154 | 脚本：agent/scripts/eval_sufficiency_judge.py（提交 6a3def7 版本）；模型 qwen-flash、… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 10. 第一轮结论与止损决定 | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#10. 第一轮结论与止损决定` | 155–159 | 结论：裁判有潜力（原始可答通过 10/10，9/10 不可答在 fail-closed 门禁下被挡住，延迟约 1–3 秒），但 v1 Promp… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 11. Phase 0 v2 实测结果（新校准集，2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#11. Phase 0 v2 实测结果（新校准集，2026-12-24）` | 160–175 | 输入与脚本：agent/evals/calibration_20_v2.jsonl（20 道全新题，与 50+20 及 v1 无重复）；脚本 a… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 12. `qwen-flash` 两轮结论 | ``docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#12. `qwen-flash` 两轮结论 `` | 176–180 | 两轮合计 40 次 qwen-flash 调用（v1 20 + v2 20）。v2 已解决引用格式问题（0 无效、14/14 片段合法），但 *… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 13. `qwen3.7-plus` 模型对照实测（同一 v2 校准集，2026-12-24） | ``docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#13. `qwen3.7-plus` 模型对照实测（同一 v2 校准集，2026-12-24） `` | 181–193 | 对照条件：固定 agent/evals/calibration_20_v2.jsonl 20 题、固定 judge-v2-2026-12-24 … | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 14. 结论与下一步 | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#14. 结论与下一步` | 194–198 | 结论：换 qwen3.7-plus 作为裁判模型确实改善了语义区分（同一 v2 20 题从 6/10 不可答拦截提升到 10/10，4 题误放行… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 15. Phase 1 端到端 10 题实测（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#15. Phase 1 端到端 10 题实测（2026-12-24）` | 199–209 | 范围：按 §6 的 10 题回归集（5 不可答 H01/H05/H06/CAL-U08/CAL-U10 + 5 可答 CAL-C02/CAL-C… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 16. `qwen3.8-flash` 模型对照实测（同一 v2 校准集，2026-12-24） | ``docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#16. `qwen3.8-flash` 模型对照实测（同一 v2 校准集，2026-12-24） `` | 210–216 | 触发与复测：官方 OpenAI SDK 模板与现有 LangChainModelClient 均曾返回 403（当前工作空间免费额度耗尽且“仅免… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 17. `qwen3.8-flash` Phase 1 端到端 10 题复验（2026-12-24） | ``docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#17. `qwen3.8-flash` Phase 1 端到端 10 题复验（2026-12-24） `` | 217–224 | 条件：使用同一 Phase 1 10 题回归集与 eval_sufficiency_phase1.py，仅将裁判模型由 qwen3.7-plus… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 18. 运行时接入（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#18. 运行时接入（2026-12-24）` | 225–249 | 用户确认方案：主裁判 qwen3.8-flash；仅当调用异常（timeout / connection / rate_limited / se… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 19. 诊断持久化后的同题诊断（2026-12-24，VM，run #6） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#19. 诊断持久化后的同题诊断（2026-12-24，VM，run #6）` | 250–256 | 范围：对工单 1 使用同一查询执行 1 次 POST /api/work-orders/1/advice：HTTP 200、56.472s、ag… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 20. 强模型有无在线裁判的锁闭集对照评测（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#20. 强模型有无在线裁判的锁闭集对照评测（2026-12-24）` | 257–283 | 目的与范围：回答“换成更强生成模型后是否还需要在线裁判”。本轮仅比较两臂：S0 strong_no_judge（生成 qwen3.8-flash… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 21. 生成与裁判独立超时配置（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#21. 生成与裁判独立超时配置（2026-12-24）` | 284–295 | 背景：§20 显示两臂可答失分均来自 qwen3.8-flash 生成在 30s 单次超时下超时/重试；§19 run #6 显示裁判主调用 3… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 22. 降级裁判引用失败修复（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#22. 降级裁判引用失败修复（2026-12-24）` | 296–308 | 背景：§19 run #6 中主裁判 qwen3.8-flash 30s 超时后，降级 qwen3.7-flash 返回 verdict=suf… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 23. 裁判关闭 thinking 修复超时与高延迟（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#23. 裁判关闭 thinking 修复超时与高延迟（2026-12-24）` | 309–327 | 背景：§22 run #7 主裁判 qwen3.8-flash 连续 30s 超时、降级 qwen3.7-flash 后裁判阶段仍 59.7s，… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 24. 非思考裁判锁闭集 10 题复验（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#24. 非思考裁判锁闭集 10 题复验（2026-12-24）` | 328–339 | 目的：在 §23 关闭裁判 thinking 后，用未参与设计的 locked_10.jsonl（sha256 55a22924e8fa4482… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 25. LOCK-A02 45 秒生成超时单独复验（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#25. LOCK-A02 45 秒生成超时单独复验（2026-12-24）` | 340–350 | 目的：验证 LOCK-A02 在 VM 已配置的 LLM_GENERATION_TIMEOUT_SECONDS=45 下是否仍会生成超时。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 26. 生成端关闭 thinking 诊断（LOCK-A02，2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#26. 生成端关闭 thinking 诊断（LOCK-A02，2026-12-24）` | 351–362 | 目的：定位 LOCK-A02 生成端 69s / 2,345 completion tokens 的原因，验证生成端关闭 thinking 是否… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 27. 生成端与裁判端同时非思考的锁闭集 10 题复验（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#27. 生成端与裁判端同时非思考的锁闭集 10 题复验（2026-12-24）` | 363–376 | 目的：验证 §26 单题结果在 locked_10.jsonl 上是否复现，并评估生成输出是否明显缩水。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 28. 双端非思考的校准集 20 题复验（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#28. 双端非思考的校准集 20 题复验（2026-12-24）` | 377–390 | 目的：在 calibration_20_v2.jsonl（10 可答 + 10 不可答）上验证生成端与裁判端同时非思考，作为是否切换 runti… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 29. 生成端 thinking 运行时开关与 VM 部署复验（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#29. 生成端 thinking 运行时开关与 VM 部署复验（2026-12-24）` | 391–406 | 代码改动（提交 4adfe98）： | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 30. 双端非思考的 70 题全量复验（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#30. 双端非思考的 70 题全量复验（2026-12-24）` | 407–425 | 目的：用双端非思考（生成 qwen3.8-flash + 裁判 qwen3.8-flash，enable_thinking=false）跑全量 … | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 31. Q40 单题复跑与 Q06 人工核对（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#31. Q40 单题复跑与 Q06 人工核对（2026-12-24）` | 426–433 | Q40 单题复跑（配置同 §30，双端非思考、预算 3）：eval_locked_ab.py --eval agent/evals/in_ind… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 32. 裁判 v3 单片段约束与 Q06 等价金标（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#32. 裁判 v3 单片段约束与 Q06 等价金标（2026-12-24）` | 434–450 | 目的：落实 §31 建议的两项小改动，解决 Q40 这类主裁判多条/拼接引用偶发 QUOTE_NOT_FOUND，以及 Q06 多源重复事实下仅… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 33. Q40 等价金标与索引内 50 题 v3 复验（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#33. Q40 等价金标与索引内 50 题 v3 复验（2026-12-24）` | 451–460 | Q40 金标补充：agent/evals/in_index_50.jsonl 的 Q40 新增 gold_citation_groups，登记 … | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 34. 裁判 v3 与 Q40 等价金标部署 VM 复验（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#34. 裁判 v3 与 Q40 等价金标部署 VM 复验（2026-12-24）` | 461–467 | 部署：将 agent/app/sufficiency.py、评测脚本/数据与文档同步到 VM /home/wwp/equipops-ai；执行 … | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 35. 裁判 v3 留出集 20 题复验与 70 题汇总（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#35. 裁判 v3 留出集 20 题复验与 70 题汇总（2026-12-24）` | 468–481 | 命令：eval_locked_ab.py --arm strong_with_judge --eval agent/evals/holdout_… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 36. 真实 VM 注入验证与索引不可用 NPE 修复（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#36. 真实 VM 注入验证与索引不可用 NPE 修复（2026-12-24）` | 482–500 | 验证方式：在 VM 真实 Compose 栈（backend/agent/mysql/frontend/mosquitto/simulator）… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 37. agent 重启连接失败修复、DNS 缓存配置与演示库清理（2026-12-24） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#37. agent 重启连接失败修复、DNS 缓存配置与演示库清理（2026-12-24）` | 501–515 | 现象与根因：§36 注入验证中，agent 重新拉起后的首次 POST /api/work-orders/1/advice 偶发 Connect… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 38. 生成端切换 `qwen3.8-flash`、异常降级与 VM 部署（2026-12-25） | ``docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#38. 生成端切换 `qwen3.8-flash`、异常降级与 VM 部署（2026-12-25） `` | 516–543 | 背景：2026-12-24 核查确认 VM .env 与 agent 容器生成模型仍是 LLM_MODEL=qwen-flash，而 v3 70… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 39. 2026-12-25 70 题携带固定备件目录复跑（part_suggestions 评测） | `docs/archive/reports/ai-sufficiency-judge-design-2026-12-24.md#39. 2026-12-25 70 题携带固定备件目录复跑（part_suggestions 评测）` | 544–554 | 目的与设计：旧 70 题请求 parts=[]，模型即使生成备件建议也会被 PART_NOT_IN_LIST 丢弃，导致 part_sugges… | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/reports/doc-code-consistency-audit-2026-12-26.md`

全文 67 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 核对基准（代码/契约/部署） | `docs/archive/reports/doc-code-consistency-audit-2026-12-26.md#1. 核对基准（代码/契约/部署）` | 5–17 | 该小节规则与说明 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 文档治理动作 | `docs/archive/reports/doc-code-consistency-audit-2026-12-26.md#2. 文档治理动作` | 18–42 | 归档 / 拆分 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 归档 / 拆分 | `docs/archive/reports/doc-code-consistency-audit-2026-12-26.md#归档 / 拆分` | 20–25 | 已完成会话认证实施方案从 docs/plans/session-auth-refactor-plan.md 移入 docs/archive/pl… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 修改 / 合并 / 删除过期表述 | `docs/archive/reports/doc-code-consistency-audit-2026-12-26.md#修改 / 合并 / 删除过期表述` | 26–37 | docs/design.md：AI 边界补充现行实现声明与未来 agent_review 区分；修正 SQLite 表名 rag_parent_… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 新增 | `docs/archive/reports/doc-code-consistency-audit-2026-12-26.md#新增` | 38–42 | 新增 tooling/docs/build-index.mjs（从 .scratch 草稿工具提升为可复现工具的 docs/INDEX.md 生… | 读：需要该小节规则时；不读：未涉及该子主题 |
| 3. 校验结果 | `docs/archive/reports/doc-code-consistency-audit-2026-12-26.md#3. 校验结果` | 43–51 | 文档治理校验命令与结果记录（INDEX 44 个文档、链接 398/47、context-check 13 包、contract-check 44/23/21/4/27、docs 工具测试 2/2） | 读：复核本次文档治理或重跑校验命令时；不读：查业务规则 |
| 4. 遗留说明（未在文档治理中改动代码） | `docs/archive/reports/doc-code-consistency-audit-2026-12-26.md#4. 遗留说明（未在文档治理中改动代码）` | 52–57 | backend/src/test 仍有 39 个测试文件、41 处 JWT_SECRET Spring 测试属性占位；backend/src/m… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. GPT 复审修复（2026-12-26） | `docs/archive/reports/doc-code-consistency-audit-2026-12-26.md#5. GPT 复审修复（2026-12-26）` | 58–67 | **B1 阻塞**：docs/api.md 保留 <!-- index:skip --> 历史兼容锚点 ### 2. 登录与 JWT（本地登录 … | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/reports/doc-code-consistency-audit-2026-12-27.md`

全文 44 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 审计范围与基线事实 | `docs/archive/reports/doc-code-consistency-audit-2026-12-27.md#1. 审计范围与基线事实` | 5–14 | 核对对象为现行 docs/、根目录 README.md、AGENTS.md 与 docs/archive/README.md，对照实际代码、迁移… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 2. 修正的文档与代码不一致 | `docs/archive/reports/doc-code-consistency-audit-2026-12-27.md#2. 修正的文档与代码不一致` | 15–26 | docs/design.md：更新文档性质为 OpenAPI/V1–V13；将“SLA 未实现”改为“精简 SLA 与 GET /api/rep… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 3. 新增、删除、合并、拆分、归档结论 | `docs/archive/reports/doc-code-consistency-audit-2026-12-27.md#3. 新增、删除、合并、拆分、归档结论` | 27–33 | **新增**：本审计记录（归档报告）与 docs/archive/README.md 映射条目。 | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 4. 校验记录 | `docs/archive/reports/doc-code-consistency-audit-2026-12-27.md#4. 校验记录` | 34–40 | node tooling/docs/build-index.mjs、node tooling/docs/check-links.mjs、node… | 读：进入该主题前按需；不读：与当前任务无关的小节 |
| 5. 保留边界 | `docs/archive/reports/doc-code-consistency-audit-2026-12-27.md#5. 保留边界` | 41–44 | 权威清单中其余后续能力（附件、转单、更正、通知中心与 80% 提醒、MTTR/停机/故障排行/备件消耗/工作台快照报表、agent_review… | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/reports/frontend-implementation-history-2026-12-25.md`

全文 17 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

（无二/三级标题）

#### `docs/archive/reports/industrial-iot-implementation-history-2026-12-23.md`

全文 11 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 实施记录（2026-12-23） | `docs/archive/reports/industrial-iot-implementation-history-2026-12-23.md#实施记录（2026-12-23）` | 5–11 | **后端**：新增 com.equipops.telemetry 包（配置、严格 payload 解析与规范化、阈值/滞回判定、仓储、查询服务、… | 读：进入该主题前按需；不读：与当前任务无关的小节 |

#### `docs/archive/reports/observability-acceptance-2026-12-25.md`

全文 7 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

（无二/三级标题）

#### `docs/archive/research/core-architecture.md`

全文 361 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 1. 第一阶段范围 | `docs/archive/research/core-architecture.md#1. 第一阶段范围` | 7–35 | 调研版第一阶段范围 | 读：了解方案取舍背景时；不读：事实来源以 design 为准 |
| 1.1 纳入实现（核心闭环） | `docs/archive/research/core-architecture.md#1.1 纳入实现（核心闭环）` | 9–22 | 调研时纳入核心闭环的功能 | 读：了解调研范围；不读：已按 design 实施 |
| 1.2 明确后置 | `docs/archive/research/core-architecture.md#1.2 明确后置` | 23–35 | 调研时明确后置的功能 | 读：了解调研范围；不读：日常实现 |
| 2. 系统追踪：共享状态、所有者与写入路径 | `docs/archive/research/core-architecture.md#2. 系统追踪：共享状态、所有者与写入路径` | 36–93 | 共享状态所有权与写入路径分析 | 读：理解锁顺序/所有权权衡时；不读：已按 api/domain-model 约定实现 |
| 2.1 共享状态所有权矩阵 | `docs/archive/research/core-architecture.md#2.1 共享状态所有权矩阵` | 38–60 | 各共享状态的所有者与写路径矩阵 | 读：排查写路径归属时；不读：日常实现 |
| 2.2 全局加锁顺序（条件前缀，唯一） | `docs/archive/research/core-architecture.md#2.2 全局加锁顺序（条件前缀，唯一）` | 61–68 | 调研版全局加锁顺序 | 读：与现行 api §6 对照时；不读：以 api §6/domain-model 为准 |
| 2.3 写用例 × 锁与写入矩阵 | `docs/archive/research/core-architecture.md#2.3 写用例 × 锁与写入矩阵` | 69–93 | 写用例对应锁与写入路径矩阵 | 读：排查并发设计时；不读：日常实现 |
| 3. 两套候选方案 | `docs/archive/research/core-architecture.md#3. 两套候选方案` | 94–243 | 候选架构方案总标题 | 读：了解选型取舍时；不读：日常实现 |
| 3.1 方案 A：领域所有权模块化单体 + 用例编排 + 显式事务脚本 | `docs/archive/research/core-architecture.md#3.1 方案 A：领域所有权模块化单体 + 用例编排 + 显式事务脚本` | 96–193 | 方案 A 的模块化单体与事务脚本设计 | 读：了解备选方案；不读：日常实现 |
| 3.2 方案 B：状态机引擎 + 同步领域事件监听 + 聚合/JSON 精简表 | `docs/archive/research/core-architecture.md#3.2 方案 B：状态机引擎 + 同步领域事件监听 + 聚合/JSON 精简表` | 194–229 | 方案 B 的状态机引擎与事件监听设计 | 读：了解备选方案；不读：日常实现 |
| 3.3 对比与推荐 | `docs/archive/research/core-architecture.md#3.3 对比与推荐` | 230–243 | 两方案对比与推荐结论 | 读：了解选型理由；不读：日常实现 |
| 4. 推荐方案的实施骨架 | `docs/archive/research/core-architecture.md#4. 推荐方案的实施骨架` | 244–292 | 推荐方案的实现骨架总标题 | 读：了解推荐落地结构时；不读：日常实现 |
| 4.1 请求与写事务链路 | `docs/archive/research/core-architecture.md#4.1 请求与写事务链路` | 246–259 | 请求到写事务的链路设计 | 读：了解实现骨架；不读：日常实现 |
| 4.2 幂等记录细节 | `docs/archive/research/core-architecture.md#4.2 幂等记录细节` | 260–269 | 调研版幂等记录细节 | 读：对照现行幂等设计时；不读：以 api §3 为准 |
| 4.3 身份、权限与数据范围 | `docs/archive/research/core-architecture.md#4.3 身份、权限与数据范围` | 270–276 | 调研版身份权限落点 | 读：了解调研建议；不读：以 permissions 为准 |
| 4.4 状态机与业务规则落点 | `docs/archive/research/core-architecture.md#4.4 状态机与业务规则落点` | 277–286 | 调研版状态机规则落点 | 读：了解调研建议；不读：以 design/domain-model 为准 |
| 4.5 技术落地约定 | `docs/archive/research/core-architecture.md#4.5 技术落地约定` | 287–292 | 调研版技术落地约定 | 读：了解调研建议；不读：日常实现 |
| 5. 第一阶段交付物清单 | `docs/archive/research/core-architecture.md#5. 第一阶段交付物清单` | 293–354 | 调研版交付物总标题 | 读：了解调研交付清单；不读：日常实现 |
| 5.1 DDL 与迁移 | `docs/archive/research/core-architecture.md#5.1 DDL 与迁移` | 295–306 | 调研版 DDL/迁移交付物说明 | 读：追溯交付物来源时；不读：日常实现 |
| 5.2 OpenAPI 3.1 契约 | `docs/archive/research/core-architecture.md#5.2 OpenAPI 3.1 契约` | 307–319 | 调研版 OpenAPI 契约交付物说明 | 读：追溯交付物来源时；不读：日常实现 |
| 5.3 哈希与规范化 golden vectors | `docs/archive/research/core-architecture.md#5.3 哈希与规范化 golden vectors` | 320–325 | 调研版哈希与向量交付物说明 | 读：追溯交付物来源时；不读：日常实现 |
| 5.4 测试夹具清单 | `docs/archive/research/core-architecture.md#5.4 测试夹具清单` | 326–341 | 调研版测试夹具清单 | 读：追溯夹具来源时；不读：日常实现 |
| 5.5 第一阶段验收点 | `docs/archive/research/core-architecture.md#5.5 第一阶段验收点` | 342–354 | 调研版第一阶段验收点 | 读：了解调研验收点；不读：以 testing §9 为准 |
| 6. 需在门一/门二冻结的契约细节 | `docs/archive/research/core-architecture.md#6. 需在门一/门二冻结的契约细节` | 355–361 | 调研时待冻结细节清单 | 读：追溯决策来源时；不读：日常实现 |

#### `docs/archive/research/tech-stack-verification.md`

全文 96 行。用途：历史归档快照，仅用于追溯。何时读：按需读对应小节（现行文档优先）。

| 标题原文 | 锚点 | 起止行 | 一句话用途 | 何时读 / 何时不读 |
|---|---|---|---|---|
| 核对方法 | `docs/archive/research/tech-stack-verification.md#核对方法` | 7–52 | 技术栈核对方法 | 读：了解版本验证方式时；不读：日常实现 |
| 核对结果 | `docs/archive/research/tech-stack-verification.md#核对结果` | 53–82 | 依赖解析与兼容性核对结果 | 读：核对依赖版本来源时；不读：日常实现 |
| 失败项与待验证项 | `docs/archive/research/tech-stack-verification.md#失败项与待验证项` | 83–90 | 未通过/待验证项 | 读：排查依赖风险时；不读：日常实现 |
| 结论摘要 | `docs/archive/research/tech-stack-verification.md#结论摘要` | 91–96 | 技术栈核对结论 | 读：了解选型结论时；不读：日常实现 |

