> **归档快照（2026-12-26）**：本文是权限体系重构 v4 冻结设计与 P0–P5 实施/验收记录，已由现行 [permissions.md](../../permissions.md)、[api.md](../../api.md)、[testing.md](../../testing.md)、[observability.md](../../observability.md) 与代码取代；仅用于追溯，不作为现状依据。
# EquipOps 权限体系重构设计：领域授权层（v4，已冻结，P5 已完成）

> **状态：设计基线 v4 已冻结（2026-12-25 第三轮评审后），不再进行逐轮评审；P0、P1、P2、P3、P4、P5 已全部完成并在 Linux VM 验证。** 冻结范围以本文 §6–§11 为准；后续新意见只登记为实施备忘/后续阶段，不阻断实施。现行行为以 [permissions.md](../../permissions.md)、[api.md](../../api.md)、OpenAPI 与后端代码为准，P0–P5 已落地项在配套文档标注。
> 范围：Java 后端访问控制重构（接口权限码 RBAC + 领域资源授权 + 权限矩阵测试 + 契约与拒绝日志同步）；不含数据库业务表变更、AI 业务逻辑改造、前端页面重构。
> v4 核心变更：**冻结 AI 失败/回放契约与 AgentRun 字段映射修复（P0 独立缺陷）；补全特殊执行顺序的锁后时间复核与 AI 事务重试边界；把“方法安全生效测试”独立成层；修正MySQL AI 测试夹具与外键清理；按阶段分配反向验收；修正 v3 的事实错误与配套文档漂移。**

## 0. 修订记录

### 0.1 第三轮评审（v4）修改

| 评审项 | 处理 | 本版落点 |
|---|---|---|
| M8 AgentRun 全文读取字段映射缺陷 | 采纳，P0 独立修复 | §2.6、§6.4、§10.1、§11 P0c：`causes`/`steps` 仅在 `output` JSON，读取 `row.get("causes")`/`steps` 得到空集合；修读取并验证 POST→落库→GET full/audit 正文一致 |
| M9 AI 回放绑定原运行并冻结拒绝路径 | 采纳，删除“建议”措辞 | §6.4、§8.2：从缓存取 `agent_run_id`，核验 `work_order_id`、`requested_by`、`request_hash`、`idempotency_record_id` 绑定、原 `snapshot_stale=false` 及当前快照；过期/不一致/missing/无法证明归属统一 409 `INVALID_TRANSITION`，不回正文、无回放头、保留 completed 记录 |
| M10 四角色全允许接口的方法安全盲区 | 采纳 | §10.1：10 个全允许 operation（9 默认登录 + 预占查询）无角色拒绝样本；新增“40 个 Handler × 缺目标 permission 的有效角色主体”方法安全专项，真实 Spring 代理验证拒绝发生在业务/claim/外部调用之前 |
| M11 AI 真实 MySQL 测试夹具 | 采纳 | §10.1、§11 P0a：`cleanupBusinessRows` 先删 `agent_run` 再删 `work_order`/`user`；AI 测试用真实 JDBC/MySQL + 替换 `PythonAgentClient`；同 Spring Context 连续/乱序执行通过 |
| M12 P0 反向验收阶段依赖 | 采纳 | §10.3、§10.4：按 P0/P1/P2/P3/P4 分配反向验收；P5 汇总证据；删除“P0 全部反向验收通过” |
| M13 锁后时间复核、缺失快照与 AI 事务重试 | 采纳 | §8.2：人工报修/外部告警/模拟告警最后相关锁后取最终时间并复核；库存 missing 快照延迟到获得执行权后 404；AI claim/远程/最终事务/清理分开重试，不把远程调用包进事务重试 |
| S12 五条不变量反向断言 | 采纳 | §6.1：无筛选=允许集合、有筛选=交集、详情 200 且响应 ID 正确、隐藏/不存在精确 404；排序/无重复/总数/子资源 |
| S13 AI 历史三层断言 | 采纳 | §6.4、§10.1：SQL（≤5 条）→预算裁剪（3/1/0）→Python 请求→`context_summary`，分夹具验证 |
| S14 拒绝副作用按错误类型精确区分 | 采纳 | §10.1：补 `work_order.start_rejected`；按异常精确断言审计 action/数量与禁止变化的数据表 |
| S15 AI 显式角色限制入参与阶段 | 采纳 | §6.4、§7.3、§11 P0d：`advise`/`getRun` 接收可信主体或模块已有身份，显式 `technician`/`technician|supervisor`；随 P0 AI 一起改 |
| S16 非法 ID 契约核对范围 | 采纳 | §2.6、§8.1、§10.2：统一格式错/非正数 400、正数不存在/越界 404；补 AgentRun、工单详情、许可历史、设备列表/详情 OpenAPI 400 |
| S17 并单确认十字段冻结 | 采纳 | §6.5、§10.1：固定 `IntakeResultResponse` 十字段可见性与预期值，验证原报修人/受派人不变、副作用、不扩权 |
| S18 AI 审计嵌套字段白名单 | 采纳 | §6.4、§9：`sufficiency_judge` 白名单与 `usage`/`stage_timings`/`model_citation_stats` 通用 JSON 分级；未知字段夹具验证落库与审计投影 |
| S19 P1/P2 迁移中间态校验 | 采纳 | §10.2、§11：迁移期间每个 Handler 必须匹配已验证旧表达式或正确新表达式；9 个待迁移入口清单只缩不增；P2 结束删除兼容检查 |
| N6/N7/N8 | 采纳 | §12 五条不变量；附录 `telemetry/ws/` 路径；§5 缩减重复映射表；历史 skipped 数不作硬门槛 |
| 事实/文档漂移 | 采纳 | 修正跨设备并单、扫码停机范围、扫码关联来源、历史裁剪顺序、AI 审计白名单、幂等例外、错误语义、Actuator 范围、引用与测试宣称；同步 `permissions.md`/`api.md`/`ai-assistant.md` |

### 0.2 前两轮已采纳且保持的决策

静态权限码 RBAC + 领域策略，不做完整动态 RBAC；`ROLE_` 兼容 authority 保留；`WorkOrderScope` 共享工单可见性；`M3 requested_by` P0 立即修复；`M7` P1/P2 验收拆分；机器认证不进入 37 个用户权限码；拒绝日志先行、指标后置；不建通用授权框架/强制策略类/ArchUnit/Markdown 解析。

### 0.3 实施冻结决定（2026-12-25）

- **停止评审循环**：v4 为实施基线，不再等待下一轮“通过”结论；未关闭的评审问题按 §11 阶段转为可执行任务与测试证据。
- **P0 先做独立缺陷**：按 P0a→P0e 顺序推进；P0b/P0c/P0d 的 AI 三项缺陷先落测试再修实现，不依赖权限码迁移。
- **变更控制**：实施中发现契约缺口先补测试与文档差异登记，再改实现；不回滚为开放式方案讨论。每个阶段结束以实际测试结果更新配套文档，未运行的测试不得写成已通过。
- **P0 当前进度（已完成）**：P0a–P0e 全部落地。AI 三项（`requested_by`、`output` 读取、回放绑定）与 `agent_run` 夹具清理已修复；P0e 补齐设备列表/详情、工单详情、许可历史、AgentRun 的 OpenAPI 400 声明与 `contract-check` 强制断言，新增 S17 并单确认十字段冻结测试与 AgentRun 非正数 HTTP 测试。Linux VM 执行 `JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn -B -ntp -Dcontract.strict=true clean test`：**450 用例、0 failure/error、0 skipped**（`AgentAdviceServiceTest` 7、`AgentAdviceMySqlIntegrationTest` 3、`ManualReportHttpIntegrationTest` 11 均通过）；特殊顺序既有回归套件（`EventTimeWindowRecheckHttpIntegrationTest`、`SafetyPermitHttpIntegrationTest`、`ReservationConflictHttpIntegrationTest` 等）全绿。
- **P1 当前进度（已完成）**：新增 `Permission`（37 个用户权限码）与 `RolePermissions`（四角色精确 10/20/26/13 码）；`JwtSecurityConfig` 对四角色同时授予 `ROLE_<大写>` 与用户权限码 authority；40 个 JWT operation 添加唯一 `x-equipops-permission`，登录与机器接口不写；Node `contract-check` 强化生效 `security` 完整结构与扩展格式校验；新增 `PermissionRegistryContractTest`（4 例，独立 40 行期望对齐 `Permission`/`RolePermissions`/OpenAPI/31 处旧 `@PreAuthorize` 角色资格）并更新 `JwtSecurityTest`（四角色业务 authority 精确匹配，Spring Security `FACTOR_BEARER` 标记单独断言）。Linux VM 全量：**454 用例、0 failure/error、0 skipped**（72 个测试类）；旧 Controller 注解保持原样，留待 P2 迁移。
- **P2 当前进度（已完成）**：19 个业务 Controller 的 31 处旧角色注解全部替换，并为 9 个默认登录 JWT 入口补注解，40 个 JWT Handler 均为单一 `hasAuthority('权限码')`（登录与 2 个机器告警接口无用户方法安全注解，生产 Controller 无 `hasRole(`/`hasAnyRole(`）；新增共享独立期望夹具 `AuthorizationMatrixFixture`（40 行人工基准）。`PermissionRegistryContractTest` 升级为 5 例严格契约（含 Handler/OpenAPI/注册表精确一致与源码静态检查）；新增 `PermissionGateMethodSecurityTest` 40 例（有效身份、合法角色、仅缺目标权限经真实 Spring 代理拒绝且 Controller 依赖/业务/查询/claim/外部调用未进入）；新增 `PermissionGateHttpIntegrationTest` 200 例（40 匿名 401 + 40×4=160 格 HTTP JWT/方法安全矩阵，81 允许/79 拒绝）；旧角色表达式兼容检查已删除。Linux VM 全量：**695 用例、0 failure/error、0 skipped**（74 个测试类）。
- **P3 当前进度（已完成）**：真实 MySQL 8.4 验证车间比较语义——库默认 `utf8mb4_0900_ai_ci` 下 SQL `=` 忽略大小写与重音、不忽略尾随空格（NO PAD），而 Java `String.equals` 全部精确；**决策采用精确编码匹配**，不归一化、不扩权。新增 `WorkOrderAccessPolicy`（唯一共享查看谓词）、不可变 `WorkOrderScope`（仅由策略生成）与 `WorkOrderScopeSql`（SQL 车间比较显式 `collate utf8mb4_0900_bin = ?`，参数化），删除 `WorkOrderVisibility`。工单列表/总数/详情只接收 Scope；扫码、许可历史、预占读取、AI 发起/全文/相似历史共用同一策略。角色投影从 Controller 收进 `WorkOrderViewProjection`、`SafetyPermitViewProjection`、`ReservationViewProjection`，字段白名单不变。新增 `WorkOrderAccessPolicyTest` 4 例、`WorkOrderQueryMySqlIntegrationTest` 车间精确边界 1 例（共 3 例）、`AgentAdviceMySqlIntegrationTest` 相似历史三层 2 例与 `agent_run` 三视图精确字段白名单（共 5 例）。反向验收：去掉二进制 collation 使精确车间用例失败；把 AI 历史归属改为主管 Scope 使三层历史用例失败；两项均恢复后通过。本机全量 702 用例（612 executed / 90 skipped）；Linux VM 真实 MySQL 全量 **702 用例、0 failure/error、0 skipped**（75 个测试类）。
- **P4 当前进度（已完成）**：`WorkOrderAccessPolicy` 补 `isAssignedTo` / `isReporter` 纯谓词并让 `canView` 复用；各写模块保留业务命名动作方法并调用共享谓词：工单接单/维修进度/提交验收/安全确认/库存预占的受派校验、操作工验收与手工报修的精确车间/报修人校验、AI 发起与收尾的受派校验。未改幂等执行器、许可预检、库存首次快照、锁顺序、审计记录与 AI 事务边界。新增 5 个测试方法：`WorkOrderAccessPolicyTest` 谓词边界（5/5）、接单/启动暂停继续维修记录/提交验收/预占/AI 对“本人报修但指派他人”的只读工单拒绝写入（404，AI 非受派为 409），并在既有测试加强跨用户检查。反向验收：把提交验收的受派校验替换为查看资格（受派或报修人），新增提交验收报修人用例预期 404 实际 409 失败，恢复后通过。本机全量 707 用例（617 executed / 90 skipped）；Linux VM 真实 MySQL 全量 **707 用例、0 failure/error、0 skipped**（75 个测试类）。
- **P5 当前进度（已完成）**：新增内部 `AuthzDenialReason`（`NOT_FOUND` / `OUT_OF_SCOPE` / `PERMISSION_DENIED` / `STATE_CONFLICT`），`ApiException.outOfScope(...)` 保持外部 404 `NOT_FOUND` 文案与 envelope 不变且 reason 不写入响应；越界访问调用点（工单详情/动作、维修进度与验收、许可历史/确认、预占读取/创建、手工报修设备范围、AI 发起/getRun）改用内部越界 reason，普通缺失仍为 `NOT_FOUND`，状态冲突 `INVALID_TRANSITION` 归 `STATE_CONFLICT`。新增 `AuthzDenialLogger` 与 `RequiredPermissionInterceptor`：请求内 attribute 去重一次，字段白名单 `event=authz_denied trace_id actor_id role permission route_template reason http_status`，只记录权限拒绝与越界，401/普通 404/409 不记录；`GlobalExceptionHandler` 与 `RestAccessDeniedHandler` 共用该 logger，方法安全拒绝不双计；`handleNotFound` 不再输出原始异常路径/扫码 token。新增 `AuthzDenialLoggerTest` 2 例、`AuthzDenialHttpIntegrationTest` 5 例（权限拒绝脱敏单条、越界 404 同 envelope + 单条日志、普通 404/409/401 不记）；`AuthHttpIntegrationTest` 增 2 例区分 `currentUser` 查库入口与直接 JWT 入口的删除/禁用/角色/车间变化；`TelemetryHttpIntegrationTest` 握手测试补过期 token 401。机器接口、Python 内部 token、Actuator 与前端路由守卫沿用既有测试并复验通过。反向验收：将 `ApiException.outOfScope` 的内部 reason 改回 `null`，越界日志用例因 0 条 `authz_denied` 失败，恢复后通过且 SHA-256 一致。本机全量 **716 用例（626 executed / 90 skipped / 0 failure / 0 error）**；Linux VM 真实 MySQL 全量 **716 用例、0 failure/error、0 skipped**（77 个测试类）；Python 61、前端 27 单测 + build、Playwright 25 全量通过。指标后置独立验收，P5 不新增拒绝指标，现有 Prometheus/Grafana 监控验收沿用并通过 Playwright 监控用例复验。

## 1. 背景与现状

EquipOps 是单工厂、四固定角色的设备运维平台：`operator`、`technician`、`supervisor`、`storekeeper`。单账号单角色，`user.role` 保存小写枚举，JWT claim 单数 `role`，Spring Security 映射 `ROLE_<大写>`。

截至 2026-12-25 静态复核（第三轮评审）：

| 事实 | 现状 |
|---|---|
| OpenAPI | 43 个 operation、41 条路径：40 个用户 JWT、1 个公开登录、2 个机器认证 `X-Alarm-Key` |
| 存储与认证 | 无动态 RBAC 表；JWT HS256、30 分钟、60 秒时钟偏移容忍、无 refresh token/服务端吊销 |
| REST Controller | 20 个；第三轮评审时 15 个含 `@PreAuthorize`、31 处（22 个 `hasRole` + 9 个 `hasAnyRole`）、9 个 JWT operation 仅依赖默认登录；**P2 后已全部收敛为 40 处单一 `hasAuthority('权限码')`**（登录与 2 个机器告警接口除外） |
| 角色引用 | 生产代码 94 行、95 次 `role()` 调用（含审计、投影、业务合法性判断） |
| 工单可见性 | **P3 已收敛**：`WorkOrderAccessPolicy` + 不可变 `WorkOrderScope` 为唯一查看谓词，`WorkOrderScopeSql` 把 Scope 转为参数化 SQL（车间精确二进比较）；工单列表/总数/详情、扫码、许可历史、预占读取与 AI 均复用；内存仓储 `matchesScope` 仅调用共享策略；旧 `WorkOrderVisibility` 已删除 |
| 当前用户解析 | 32 个 Controller 方法调用 `AuthService.currentUser(jwt)`（查库确认存在并取显示名；`role`/`workshop` 取 JWT claim，不复核 `enabled`）；8 个 JWT operation 不走 `currentUser` |
| 入口集合差异 | 9 个默认登录接口与 8 个不调用 `currentUser` 的接口**不是同一集合**（如扫码会调 `currentUser`，`GET /api/users` 有方法授权但不调）；10 个四角色全允许 JWT operation（9 个默认登录 + `GET /api/work-orders/{id}/reservations`） |
| 权限文档 | [permissions.md](../../permissions.md) 已补遥测、许可读取、预占关联；[api.md](../../api.md)、[ai-assistant.md](../../ai-assistant.md) 存在第三轮指出的漂移，本版一并修正 |
| 错误语义 | 401/403/404/409/400 按端点与错误类别定义；无全局固定执行顺序 |
| 测试基线 | P0 前本机：69 个测试类、439 用例、84 skipped、0 failure/error；P0 后 VM 真实 MySQL 全量 450 用例、0 failure/error/skipped；P1 后 VM 全量 454 用例；P2 后 VM 全量 695 用例（74 个测试类）；P3 后 VM 全量 702 用例（75 个测试类）；P4 后 VM 全量 707 用例（75 个测试类）；**P5 后 VM 全量 716 用例、0 failure/error/skipped（77 个测试类）**，本机 626 executed / 90 skipped；Playwright 7 spec / 25 tests；`context-check`、`contract-check`（含严格 `security` 结构、40 个权限扩展、5 个读接口 400 声明）通过；P0 已补 AI 直接授权与并单十字段冻结测试，P5 已补拒绝日志与 JWT 生命周期测试 |

## 2. 现状的问题与已登记差异

### 2.1 接口权限以角色名散落 Controller

31 处 `@PreAuthorize` 直接写角色名，接口所需能力不可读；新增角色要全局搜索替换；漏注解只能靠零散测试发现。

### 2.2 列表、详情、写操作各自实现范围判断

**P3 已收敛**：共享 `WorkOrderAccessPolicy` 只保留查看谓词并生成不可变 `WorkOrderScope`；SQL、内存仓储与 AI 历史归属均对齐同一语义，旧分散角色分支已删除。

### 2.3 数据范围与投影耦合

备件员只看关联字段、操作工只看许可摘要、维修工对他人受派的自己报修工单只读等规则，混合接口权限、资源资格与响应投影，测试难穷举。

### 2.4 权限矩阵缺少可执行约束

文档/OpenAPI/Controller 注解没有三方机器校验；当前 `permissions.md` 是人工矩阵，仍可能漂移。

### 2.5 拒绝路径可观测性与日志

方法授权失败已有 trace 日志；资源越界与普通不存在共用状态码/错误码，缺内部原因；`ApiException.notFound(message)` 的 message 由调用方传入，同资源的“不存在/越界”外部文案需保证一致；现有 Nginx `$uri` 日志含扫码 token、幂等异常日志含幂等键。

### 2.6 已登记契约/实现差异（P0 必须先处理）

> 状态更新（2026-12-26）：P0a–P0e 已完成，P1 权限注册已完成，P2 接口门禁迁移已完成，P3 读取范围与投影已完成，P4 写操作归属已完成，P5 安全边界与发布已完成。P0 AI 三项缺陷、AI 直接授权测试、MySQL 夹具清理、OpenAPI 400 声明与 S17 并单十字段测试均已落地；P1 37 个用户权限码、`RolePermissions`、JWT 双 authority、40 个 OpenAPI 权限扩展完成；P2 40 个 JWT Handler 单一 `hasAuthority`、严格契约、40 缺权限方法安全与 200 HTTP 矩阵完成；P3 共享策略/Scope、SQL 精确车间比较、读取投影收口、AI 历史三层与 `agent_run` 三视图白名单完成；P4 共享受派/报修/车间谓词、各模块动作归属收口与报修人只读跨用户写测试完成；P5 内部拒绝原因、去重脱敏 `authz_denied` 结构化日志、JWT 生命周期两类入口、WS/机器接口/内部端点/前端守卫与反向验收完成。Linux VM 真实 MySQL 全量 716 用例通过（0 skipped，77 个测试类），`AgentAdviceMySqlIntegrationTest` 5/5 通过；Python 61、前端 27+build、Playwright 25/25 通过。

| 差异 | 现状/证据 | 处置/状态 |
|---|---|---|
| `GET /api/agent-runs/{id}` 全文资格缺 `requested_by` | `api.md`/OpenAPI 要求发起维修工 + 当前受派 + 维修中 + 快照一致；原实现未比较 `requested_by`；记录已有该字段 | **P0b 已修**：非发起人即使当前受派且快照匹配也只 `summary`；保留 `snapshot_stale=false` 与状态历史/周期/许可版本校验；`AgentAdviceServiceTest` 覆盖 |
| **M8** AgentRun `causes`/`steps` 读写映射缺陷 | 写入把 `causes`/`steps` 放入 `agent_run.output` JSON（表无同名独立列）；原 `getRun` 读不存在的 `causes`/`steps` 列得到空集合 | **P0c 已修**：从 `output` JSON 读取（无迁移）；单测覆盖非空原因/步骤与 summary 不含正文键；VM 真实 MySQL 集成测试验证 POST→落库→GET full/audit 正文一致 |
| **M9** AI 同键回放跨快照 | 原 `advise` 的 `REPLAY` 只反序列化缓存响应，不核对原运行状态历史 ID、维修周期、许可版本 | **P0d 已修**：从缓存取 `agent_run_id` 核验 `work_order_id`/`requested_by`/`request_hash`/`idempotency_record_id`/原 `snapshot_stale=false` 与当前快照；不一致统一 409 `INVALID_TRANSITION`、不回正文、保留 completed 记录、不调模型；单测与 VM 真实 MySQL 集成测试（3/3）通过 |
| AgentRun 非正数 ID | Service 原无正数校验，0/负数预计查询后 404 | **P0e 已闭合**：`getRun`/`advise` 非正数 ID 400；`AgentAdviceMySqlIntegrationTest` 覆盖 `/api/agent-runs/0`、`/-1`、`/not-a-number` 均 400 `VALIDATION_ERROR`；OpenAPI 已声明 400 |
| 工单详情、许可历史、设备列表/详情非法参数 400 契约 | 现有测试断言非法 ID/非法分页返回 400，但对应 OpenAPI 未声明 400 | **P0e 已修**：OpenAPI 为 `GET /api/equipment`、`/api/equipment/{id}`、`/api/work-orders/{id}`、`/api/work-orders/{id}/safety-permits`、`/api/agent-runs/{id}` 补 400；`contract-check` 增加强制断言；既有 HTTP 测试覆盖 0/-1/非数字/非法分页 400 |
| 并单确认信息 | 同设备、同故障码报修可能并入本人不可见的开放工单；返回目标工单及来源事件/去重字段；并单会追加来源事件、`attachOnIntake` 停机副作用与审计 | **P0e 已冻结测试（S17）**：`ManualReportHttpIntegrationTest.technicianMergingIntoInvisibleOpenOrderKeepsTenFieldContractAndDoesNotExpandAccess` 固定十字段键集合与期望值，验证原报修人不变、未新增受派人、来源事件追加、停机创建与设备置 `down`，且提交维修工访问目标工单/许可/预占均 404 |
| AI 直接授权测试缺口 | 原 `backend/src/test` 未发现直接覆盖 `AgentAdviceService`、`/advice`、`/agent-runs` 授权的测试 | **P0a/P0d 已补**：`AgentAdviceServiceTest`（7 例）+ `AgentAdviceMySqlIntegrationTest`（2 例，VM 真实 MySQL 通过） |
| MySQL AI 测试夹具外键风险 | `MySqlTestSupport.cleanupBusinessRows` 原未删 `agent_run`；`agent_run` 对 `work_order`、`user` 为 `ON DELETE RESTRICT` | **P0a 已修**：清理列表首位加入 `agent_run`；VM 真实 MySQL 全量 450 用例通过（0 skipped），连续/乱序清理不再触发外键冲突 |
| AI 审计嵌套字段边界 | `sufficiency_judge` 有白名单，但 `usage`、`stage_timings`、`model_citation_stats` 以 `Object.class` 通用 JSON 读取 | §6.4/§9 明确受控字段与未知字段测试；实际泄露未证实 |
| 车间比较语义 | 多数 Java 资源/动作检查用 `String.equals` 精确比较；SQL `e.workshop = ?` 走 `utf8mb4_0900_ai_ci`（忽略大小写/重音，不忽略尾随空格） | **P3 已决策并修复**：真实 MySQL 8.4 差分验证后采用精确编码匹配，不归一化、不扩大读取范围；`WorkOrderScopeSql` 对车间比较使用 `collate utf8mb4_0900_bin = ?`，新增 `WorkOrderQueryMySqlIntegrationTest.workshopScopeUsesExactCodeComparisonOnRealMySql` 固定大小写/重音/尾随空格边界，`WorkOrderAccessPolicyTest` 固定空车间与本人报修例外 |
| 基线口径 | P0 后本机 450（87 skipped）；VM 真实 MySQL 全量 450 用例、0 failure/error/skipped | 不将 skipped 固定为验收门槛；改造后 VM 真实 MySQL 全量无意外跳过 |

## 3. 方案比较与决策

| 方案 | 内容 | 问题 | 结论 |
|---|---|---|---|
| A. 维持现状 | `@PreAuthorize(hasRole...)` + 各服务手写角色判断 | 权限分散、列表/详情/动作漂移、测试靠人补 | 不采用 |
| B. 完整动态 RBAC | 建角色/权限/关联表、配置后台、缓存 | 四固定角色组合爆炸；解决不了范围与状态；权限进库后代码评审/grep 失效；制造非法权限组合 | 不采用 |
| C. 领域授权层 | 静态权限码 RBAC + 领域策略 + 单一工单可见范围 + 独立矩阵 + 契约一致性 | 需跨模块重构，必须严格冻结行为与回归 | 采用 |

**不做完整动态 RBAC 的原因**：动态 RBAC 只决定“维修工能否调用接单接口”，决定不了“是否指派给我、状态是否允许、许可是否最新”；后台可配置会把“审批安全许可”授予操作工，需要另写约束阻止；项目亮点是并发/库存不变量/状态机/只读 AI/审计，不是通用权限后台。

**未来扩展表述**：权限码与领域策略层可保留，`RolePermissions` 映射源未来可改数据库并加缓存；但 DB CHECK、JWT `Role` 枚举、响应投影、前端路由都绑定现有角色，必须一起设计，不承诺“只换映射即可”。

## 4. 目标架构

### 4.1 分层与职责（职责关系，不是请求执行顺序）

> 下图只表示职责分层；实际请求顺序受幂等、许可预检、参数绑定影响，**执行顺序以 §8 为准**。

```text
JWT 认证（Authentication）
  -> 接口权限码（RBAC 静态矩阵，Controller 方法级门禁）
  -> 领域资源资格（可见性；各模块动作归属与业务谓词）
  -> 查询范围与响应投影（列表/总数/详情共享 Scope；投影只做字段最小化）
  -> 业务状态机 / 幂等 / 许可版本 / 库存并发（保持现状，不被授权层替代）
  -> 结构化拒绝日志（区分角色拒绝、越界、普通不存在）
```

原则：接口权限码是契约；资格与状态分离；读写资格分离；行为等价优先（发现差异先登记决策，不静默改行为）。

### 4.2 概念模型（精简版）

| 概念 | 定义 |
|---|---|
| `Role` | 现有四角色枚举 |
| `Permission` | **37 个用户权限码**，接口级业务能力单位；机器接口不进此枚举 |
| `RolePermissions` | 代码内唯一角色→用户权限码静态映射；测试校验无悬空码 |
| 可信主体 | 沿用/收敛现有 `CurrentUserProfile`（userId/role/workshop）与领域 `InventoryActor`/`PermitActor`；不强制新增多层 `AuthzActor` DTO；统一处必须使用 `Role` 枚举；AI 内部入口显式携带主体角色，不能只收 `actorId` |
| `WorkOrderScope` | 工单可见集合的可判定描述，由受信任策略生成并可转为参数化 SQL：`ALL`、`WORKSHOP_OR_REPORTER`、`ASSIGNED_OR_REPORTER`、`SPARE_PART_LINKED` |
| 领域策略 | 只保留真正共享的谓词（工单查看、受派人、报修人、车间）与各模块业务命名动作方法；不建全局 `canPerform(Action)` 分发器 |
| AI 快照判定 | GET 全文与 POST 回放共享同一“原运行快照是否仍有效”判定；两者保留各自 HTTP 返回语义 |
| 响应投影 | 复用现有 DTO，集中到模块内单处选择方法；不重新做授权判断 |

### 4.3 明确不建的通用框架

- 不建 `DomainAccessPolicy` 通用接口、统一 `AuthzDecision` 框架、策略引擎或授权注册中心；
- 不强制每模块建 `*AccessPolicy`/`*ProjectionSelector`；审计/遥测不建独立策略；
- 不增加反射式启动扫描、ArchUnit、多套 grep 或 Java 解析 Markdown 权限表；
- 不把 `canPerform(action)` 扩散为横跨维修/许可/库存/AI 的大型 switch；许可审批、库存、验收等保留模块内业务命名方法。

## 5. 权限码与角色映射

`Permission` 只定义 **37 个用户权限码**；`RolePermissions` 四角色→用户权限码集合。机器告警接口不进用户权限枚举，由 OpenAPI `security: alarmKey` 与 `AlarmKeyAuthenticator` 表达。

### 5.1 角色规模与关键差异

| 角色 | 用户权限码数 | 允许 operation | 拒绝 operation | 关键业务差异 |
|---|---:|---:|---:|---|
| `operator` | 10 | 13 | 27 | 报修、本车间/本人报的查看、验收；无维修/库存/许可审批 |
| `technician` | 20 | 23 | 17 | 接单、安全确认、维修、申请预占、发起 AI；无审批/发料/关单 |
| `supervisor` | 26 | 29 | 11 | 派单、许可审批、释放预占、关单、取消、告警/来源事件、审计、AI audit |
| `storekeeper` | 13 | 16 | 24 | 备件目录/流水、补货、发料、退库；无工单写权限 |
| 合计 | 37 个唯一用户权限码 | 81 允许 | 79 拒绝 | 40 个 JWT operation × 4 角色 = 160 格 |

完整 operation→权限码→角色清单以 §5.2 为准；生产映射唯一来源是 `RolePermissions`，人工批准的完整角色映射保存在独立测试夹具（不从生产映射推导；避免多张人工表漂移）。只有 3 个用户权限码跨 operation 复用：`equipment:read`（列表/详情）、`work_order:read`（列表/详情）、`telemetry:read`（最新/历史）；`reservation:read` 四角色、三种投影。

### 5.2 43 个 operation 的接口级权限清单（人工批准基准）

| # | Operation | 权限码/认证 | 允许角色（接口级） |
|---:|---|---|---|
| 1 | `POST /api/auth/login` | 公开 | 无（`security: []`） |
| 2 | `GET /api/auth/me` | `auth:me` | 四角色 |
| 3 | `GET /api/scan/{token}` | `equipment:scan` | 四角色（设备基础信息 + 当前活跃停机 + 按范围过滤的开放工单摘要） |
| 4 | `GET /api/equipment` | `equipment:read` | 四角色（现行全厂可读） |
| 5 | `GET /api/equipment/{id}` | `equipment:read` | 四角色（现行全厂可读） |
| 6 | `GET /api/fault-types` | `fault_type:read` | 四角色 |
| 7 | `GET /api/users` | `user:list_technicians` | 维修主管 |
| 8 | `POST /api/work-orders` | `work_order:create` | 操作工（本车间）、维修工、维修主管 |
| 9 | `GET /api/work-orders` | `work_order:read` | 四角色（数据范围 + 投影） |
| 10 | `GET /api/work-orders/{id}` | `work_order:read` | 四角色（数据范围 + 投影） |
| 11 | `POST /api/work-orders/{id}/dispatch` | `work_order:dispatch` | 维修主管 |
| 12 | `POST /api/work-orders/{id}/accept` | `work_order:accept` | 维修工（当前受派） |
| 13 | `POST /api/work-orders/{id}/safety-confirmations` | `permit:submit` | 维修工（当前受派） |
| 14 | `POST /api/work-orders/{id}/safety-permits/review` | `permit:review` | 维修主管 |
| 15 | `GET /api/work-orders/{id}/safety-permits` | `permit:read` | 操作工、维修工、维修主管（范围 + 投影） |
| 16 | `POST /api/work-orders/{id}/start` | `repair:start` | 维修工（当前受派） |
| 17 | `POST /api/work-orders/{id}/pause` | `repair:pause` | 维修工（当前受派）、维修主管 |
| 18 | `POST /api/work-orders/{id}/continue-repair` | `repair:continue` | 维修工（当前受派）、维修主管 |
| 19 | `PUT /api/work-orders/{id}/repair-record` | `repair:record:write` | 维修工（当前受派且 `in_progress`） |
| 20 | `POST /api/work-orders/{id}/submit-acceptance` | `acceptance:submit` | 维修工（当前受派） |
| 21 | `POST /api/work-orders/{id}/acceptance` | `acceptance:decide` | 操作工（本车间/本人报的） |
| 22 | `POST /api/work-orders/{id}/close` | `work_order:close` | 维修主管 |
| 23 | `POST /api/work-orders/{id}/cancel` | `work_order:cancel` | 维修主管 |
| 24 | `POST /api/integrations/alarms` | 机器认证 `X-Alarm-Key`（非用户权限码） | 无角色（`security: alarmKey`） |
| 25 | `POST /api/integrations/alarms/recovery` | 机器认证 `X-Alarm-Key`（非用户权限码） | 无角色（`security: alarmKey`） |
| 26 | `GET /api/alarm-episodes` | `alarm_episode:read` | 维修主管 |
| 27 | `POST /api/equipment/{id}/simulated-alarms` | `alarm:simulate` | 维修主管 |
| 28 | `GET /api/source-events` | `source_event:read` | 维修主管 |
| 29 | `POST /api/source-events/{event_row_id}/dedup-review` | `source_event:dedup_review` | 维修主管 |
| 30 | `GET /api/spare-parts` | `spare_part:read` | 维修工（精简字段）、维修主管、备件员 |
| 31 | `GET /api/spare-parts/{id}/movements` | `spare_part:movement:read` | 维修主管、备件员 |
| 32 | `POST /api/spare-parts/{id}/receive` | `spare_part:receive` | 备件员 |
| 33 | `GET /api/spare-parts/return-tasks` | `spare_part:return_task:read` | 维修主管、备件员 |
| 34 | `POST /api/work-orders/{id}/reservations` | `reservation:create` | 维修工（当前受派） |
| 35 | `GET /api/work-orders/{id}/reservations` | `reservation:read` | 四角色（范围 + 投影） |
| 36 | `POST /api/reservations/{id}/issue` | `reservation:issue` | 备件员 |
| 37 | `POST /api/reservations/{id}/return` | `reservation:return` | 备件员 |
| 38 | `POST /api/reservations/{id}/release` | `reservation:release` | 维修主管 |
| 39 | `GET /api/audit-logs` | `audit_log:read` | 维修主管 |
| 40 | `GET /api/telemetry/latest` | `telemetry:read` | 四角色（现行全厂可读） |
| 41 | `GET /api/equipment/{id}/telemetry` | `telemetry:read` | 四角色（现行全厂可读） |
| 42 | `POST /api/work-orders/{id}/advice` | `advice:create` | 维修工（仅当前受派且维修中） |
| 43 | `GET /api/agent-runs/{id}` | `agent_run:read` | 维修工、维修主管（视图规则见 §6.4） |

## 6. 领域资源授权规则

### 6.1 工单：可见资格、动作归属、状态机分离

**可见资格（`WorkOrderScope` / `canView`）**

| 角色 | 可见范围 |
|---|---|
| 维修主管 | 全部 |
| 操作工 | 设备车间 = 本人车间 **或** 本人是报修人 |
| 维修工 | 当前受派人 = 本人 **或** 本人是报修人 |
| 备件员 | 存在预占记录 **或** 存在库存流水（不要求已发料/预占仍有效；已释放/已完成历史预占仍算关联） |

- 扫码页开放工单 = 设备开放工单 ∩ 上述可见集合；扫码同时只返回设备基础信息与**当前活跃停机**（不返回全部停机历史）。
- 设备台账/设备详情/遥测现行对四角色全厂可读，不按车间裁剪；本轮不改变。

**动作归属（按模块业务方法，不做全局 `canPerform(Action)`）**

| 动作 | 归属规则 |
|---|---|
| 维修工直接写操作（接单、安全确认、开工、暂停、恢复、维修记录、提交验收、申请预占） | 必须是当前受派维修工；自己报修但已指派给他人按动作现行契约返回 404；暂停/恢复也允许主管 |
| 操作工人工报修 | 限本车间设备；维修工/主管可跨设备报修 |
| 操作工验收 | 本车间设备或本人报修 |
| 主管直接写操作（派单、许可审批、释放预占、关单、取消、暂停/恢复） | 全厂；状态、许可版本、库存条件仍由状态机校验 |
| 发起 AI 建议 | 仅当前受派维修工且 `in_progress`；查看资格/指派/状态检查先于同键回放；不满足按现行契约 409/404（P0 冻结） |
| 备件员操作 | 发料、退库、补货；不获得工单写权限 |

**状态机与并发**：原 `repair`/`permit`/`inventory` 状态迁移、版本、幂等与锁顺序保持不变，授权层不替代它们；不得把所有写操作统一改为先锁 `work_order`（例如取消无条件先锁设备，验收通过/拒绝设备读取方式不同；锁顺序以 `api.md` §6 为准）。

**验收不变量（五条，固定数据快照 + 夹具）**

1. 无筛选列表全分页可见 ID 集合 = 独立夹具定义的允许 ID 集合；带筛选列表 = 允许集合 ∩ 预期筛选结果；排序稳定、无重复、总数与集合一致；
2. 允许集合内 ID 详情精确 200 且响应对象 ID 等于请求 ID；允许集合外及不存在合法正数 ID 精确 404 `NOT_FOUND`（403/500 不算隐藏）；扫码开放工单 = 设备开放工单 ∩ 允许集合；
3. 对已有工单执行**直接用户命令**时，动作资格属于可见范围（可更严格），并另行检查状态与并发条件；
4. **并单、内部自动写入、成功幂等回放**不套用直接命令子集约束，分别按独立契约验证（§6.5、§8.2）；
5. 每个角色响应字段（含并单确认、列表、扫码、许可、预占、AI 三视图及嵌套字段）属于该角色投影白名单；子资源归属与响应 ID 正确。

### 6.2 安全许可与预占读取

| 资源 | 规则 |
|---|---|
| 安全许可历史 `GET /api/work-orders/{id}/safety-permits` | 角色限操作工/维修工/主管。操作工：本车间或报修人，仅返回当前结果摘要；维修工：受派人 **或** 报修人均可读（不是仅受派人），返回维修工投影；主管：全部；备件员：403 |
| 安全确认提交 | 仅受派维修工；结构校验后，claim 前设备等级预检只对“存在且受派给自己”的工单执行；不存在/越界跳过风险预检，随后仍可能由 claim 提前结束，锁内路径保持权威并统一 404；不得用 400/404 差异探测信息 |
| 工单预占读取 `GET /api/work-orders/{id}/reservations` | 四角色可调。操作工：本车间或报修人；维修工：受派人或报修人；主管：全部（无记录 200 空集合）；备件员：存在预占或库存流水才允许，否则 404。主管与备件员共享完整投影，操作工/维修工各自投影；维修工可见授权工单关联流水但不能调独立备件流水接口 |
| 发料/退库/释放 | 发料、退库限备件员；释放限主管；执行顺序见 §8.2 |

### 6.3 备件关联谓词

```text
workOrderHasSparePartLink(workOrderId) :=
    EXISTS(spare_part_reservation WHERE work_order_id = ?)
 OR EXISTS(stock_movement WHERE work_order_id = ?)
```

用途：工单列表/详情对备件员的可见性、`InventoryService.reservationView` 对备件员的存在性校验、扫码页 `WorkOrderAccessPolicy.canView(scope, ..., boolean hasSparePartLink)` 的布尔参数。该布尔值来源：详情由 `WorkOrderQueryService` 查询得到；扫码由 `JdbcCatalogRepository` 直接计算后经 `CatalogService` 传入。不得收窄为“已发料”或“有效预占”。

边界：已释放/已完成历史预占仍算关联；仅流水关联时工单详情可返回 200，详情内预占数组可为空；不要求各投影包含相同子资源。

### 6.4 AI 诊断与 AgentRun（P0 重点，契约冻结）

**发起 AI 建议 `POST /api/work-orders/{id}/advice`**

1. 接口权限 `advice:create`（仅维修工）；AI 模块策略显式校验角色为 `technician`，防止未来内部调用绕过 Controller；`advise` 需接收可信主体（`CurrentUserProfile` 或包含 userId+role 的模块主体），不能只传 `actorId`；
2. 当前查看资格、当前受派、`in_progress` 检查优先于同键 claim/回放（不满足：无查看资格 404；有查看资格但非当前受派或非维修中 409 `INVALID_TRANSITION`）；
3. 仅当前受派且 `in_progress` 可发起；远程调用期间不持有工单行锁，结束后最终短事务锁内复核快照；
4. 相似已完成工单历史按**发起人**过滤（已完成、排除当前工单、本人受派或本人报修、同设备或同故障类型、按完成时间倒序最多 5 条）；随后按预算可能在 3/1/0 中裁剪，再用裁剪后集合生成 `context_summary`。测试必须分三层断言：SQL 结果、发给 Python 的 `history`、`context_summary`；用不触发裁剪的夹具验证过滤、超预算夹具验证裁剪，避免“错误 SQL 被裁剪掩盖”。

**同键回放绑定原运行（M9 冻结）**

- `AgentAdviceResponse` 缓存体含 `agent_run_id`；旧键 `REPLAY` 必须据此读取原 `agent_run`，验证：`work_order_id` 一致、`requested_by == actor`、`request_hash == 当前请求哈希`、`idempotency_record_id` 非空且绑定当前 completed 幂等记录、原 `snapshot_stale=false`，并且当前状态历史 ID/维修周期/许可版本仍与当前工单快照一致（与 GET 共享快照有效性判定）。
- `agent_run.idempotency_record_id` 可空且只有普通索引，不能仅按工单取最新运行或信任缓存中的 `snapshot_stale`。

| 场景（入口资格检查通过后） | 目标结果 |
|---|---|
| 无工单查看资格 | 404 |
| 有查看资格但非当前受派或非 `in_progress` | 409 `INVALID_TRANSITION` |
| 同 key 不同请求哈希 | 409 `IDEMPOTENCY_KEY_CONFLICT` |
| 同 key 仍在处理中（租约内） | 409 `IDEMPOTENCY_IN_PROGRESS` |
| 同 key 同哈希，原运行与当前快照一致 | 原状态码 + 原响应体 + `Idempotent-Replay: true` |
| 原运行已过期，或当前快照与其不一致 | 409 `INVALID_TRANSITION`；不返回正文、不带成功回放头 |
| 原运行缺失、绑定错误或无法确认快照一致 | 409 `INVALID_TRANSITION` 受控拒绝；记录内部诊断，不返回正文 |
| 原 key 超过 24 小时保留期 | 按新请求处理，重新执行正常入口检查 |

- 优先复用现有 `INVALID_TRANSITION`，不新增错误码；若未来新增独立错误码，必须同步 OpenAPI、`api.md` 错误列表与 `contract-check` 的 27 个错误码约束。
- 拒绝分支保持原 `completed` 记录、原响应体与过期时间不变，不进入获得执行权后的失败清理逻辑，不重新调用模型。
- 区分两种过期：**首次调用过程中**快照失效保持现行 200、`snapshot_stale=true`、`display_reason=STALE_SNAPSHOT`、正文清空的语义；**已完成请求回放时**快照失效采用上表 409。
- 普通幂等规则保持不变；AI 跨快照回放属于单独批准的契约例外，需同步 `api.md` §3/§4.5、OpenAPI advice 描述、`permissions.md` §4 与 `ai-assistant.md`。

**读取 `GET /api/agent-runs/{id}`（P0b + P0c）**

| 访问人及条件 | 成功视图 / 拒绝 |
|---|---|
| 维修主管 | `audit` |
| 发起人本人（`requested_by == actor`）+ 仍为当前受派 + 工单 `in_progress` + 快照一致 | `full` |
| 非发起人（即使当前受派且快照匹配），或发起人但已暂停/完成/快照不一致等仍有查看资格的情形 | `summary` |
| 原发起人已失去工单查看资格 | 404 |
| 维修工不具有工单查看资格 | 404 |
| 操作工、备件员 | 403（无 `agent_run:read`） |

- 只有 `audit/full/summary` 三种成功视图，另有 403/404；`getRun` 须显式限制角色为 `technician|supervisor`，不再把“所有非主管调用者”默认维修工分支；
- **M8 字段映射**：`causes`/`steps` 存于 `agent_run.output` JSON；`getRun` 必须从该 JSON 解析（或按真实列读取），不再读不存在的 `row.get("causes")`/`steps`；无需数据库迁移。成功夹具必须有非空原因、步骤、引用；POST→持久化→GET `full`/`audit` 的 `causes`/`steps`/`citations` 内容一致；`summary` 完全不含正文键；失败/降级/快照过期保持各自投影；`full` 与 `audit` 均保留 `snapshot_stale=false` 与状态历史/周期/许可版本校验。

**AI 审计嵌套字段（S18）**

- `sufficiency_judge` 等裁判诊断已有字段白名单（过滤自由文本 `reason`、密钥、原始 Prompt）；`usage`、`stage_timings`、`model_citation_stats` 当前以通用 JSON 保存并原样返回，不能宣称“全部诊断字段已白名单”。
- 为实际返回的嵌套对象定义必要字段；用含额外未知字段的受控 Python 响应验证落库与审计投影只保留声明字段；禁止把原始诊断 JSON 直接作为新增公开字段。实际敏感内容泄露未证实。

### 6.5 报修并单确认信息与间接写入

- 同设备、同故障码（`equipment_id + fault_type_code`）的开放工单会触发合并；维修工可能对**本人不可见**的开放工单并单，返回目标 `work_order_id` 及当前状态、来源事件/去重字段。
- 并单会向目标工单追加来源事件、调用 `downtimeService.attachOnIntake`（可能更新停机开始时间/建立关联/创建停机记录）并写审计，即使提交者不是目标工单报修人。
- 因此并单属于独立业务契约，不受“直接命令写资格 ⊆ 可见范围”约束；允许“报修返回工单编号，但随后详情 404”，不自动扩大目标工单详情/许可/预占等资格。
- **冻结十个确认字段**（独立测试夹具固定，不由生产 DTO 反向生成）：`work_order_id`、`order_no`、`status`、`source_event_id`、`merged`、`duplicate`、`dedup_review_status`、`dedup_review_reason`、`alarm_episode_id`、`aggregated`。验证目标工单原报修人/受派人不变、来源事件与停机副作用正确、提交维修工不因此获得详情/许可/子资源访问。

## 7. 代码落地设计

### 7.1 Spring Security 与权限码

- 新增 `Permission`（仅 37 个用户权限码）、`RolePermissions`（四角色→权限集合）。
- **保留 `ROLE_` 兼容 authority**：JWT converter 同时授予 `ROLE_<大写>` 与用户权限码 authority；现有 `JwtSecurityTest`、`AuthHttpIntegrationTest` 依赖，不能写为可选保留。
- P1 保留旧 `@PreAuthorize(hasRole...)`，先建注册与测试；P2 分批替换 31 处并补齐其余 9 个默认登录 JWT operation（共 40 个），目标 Controller 中 0 个 `hasRole/hasAnyRole`，每个 JWT Handler 恰好声明一个可解析的权限码。
- 角色字符串改用 `Role` 枚举；保留合法服务层防守（非 HTTP/内部调用仍需保护，如 `AuditLogQueryService`、`InventoryService.requireRole`）；静态检查只禁止新增接口级硬编码角色，不禁止业务角色判断、目标用户类型校验与审计身份记录。
- 可信主体沿用/收敛现有 `CurrentUserProfile`、`InventoryActor`、`PermitActor`，用 `Role` 枚举；AI 内部入口显式传主体（P0d），不再只传 `actorId`。
- `AuthService.currentUser` 继续查库确认存在并取显示名；`role`/`workshop` 取 JWT claim，不复核 `enabled`；30 分钟 TTL + 60 秒偏移保持现状；P5 已补账号禁用、角色变化、车间变化、用户不存在、时钟偏移测试（`AuthHttpIntegrationTest` 2 例 + `JwtSecurityTest`），不引入 refresh token/吊销表。

### 7.2 工单 Scope 与查询一致性

- `WorkOrderAccessPolicy` 只保留共享谓词并生成不可变 `WorkOrderScope`；查询方法只接收 Scope（及筛选条件），不再同时接收可独立构造的 `scope + actor`。
- 列表与总数共用同一谓词（保留 `JdbcWorkOrderQueryRepository.buildPredicate` 模式）；内存仓储 `matchesScope`、`AgentContextBuilder` 历史归属 SQL 必须对齐语义。
- **车间比较权威语义（S1，P3 已决策，P4 已用于写资格）**：采用**精确编码匹配**（区分大小写/重音/尾随空格，不归一化）。Java 检查保持 `String.equals` / 共享 `WorkOrderAccessPolicy.sameWorkshop`；SQL 列表/总数谓词使用 `e.workshop collate utf8mb4_0900_bin = ?`；`user.workshop` 为空时仅保留本人报修例外；不新增别名兼容、不扩大读取范围或写资格。真实 MySQL 验证与固定测试见 `WorkOrderQueryMySqlIntegrationTest` 与 `WorkOrderAccessPolicyTest`。

### 7.3 领域策略与投影范围（避免过度设计）

| 模块 | 调整 |
|---|---|
| 工单 | `WorkOrderAccessPolicy` 共享查看/受派/报修/车间谓词（P4 补 `isAssignedTo`/`isReporter`，`canView` 复用）；不可变 `WorkOrderScope` 仅由策略生成；`WorkOrderScopeSql` 生成参数化 SQL；旧 `WorkOrderVisibility` 已删除并由策略替代；`WorkOrderActionService`/`WorkOrderProgressService` 保留模块内 `requireAssignedTechnician` 等业务动作方法 |
| 安全许可 | **P4 已完成**：模块内 `submitConfirmation` 保留提交归属（共享受派谓词）、审批预检与历史读取谓词 |
| 维修/验收 | **P4 已完成**：`WorkOrderProgressService`/`WorkOrderAcceptanceService` 的受派、报修人、精确车间校验收进模块内动作方法；保留状态机、幂等、锁顺序 |
| 库存/备件 | **P4 已完成**：预占复用受派谓词；读取复用资源关联与 Scope；保留 `InventoryService` 服务层防守、首次快照与 `missing` 状态语义 |
| AI | **P4 已完成**：显式角色限制；工单查看资格、受派校验与历史归属复用 `WorkOrderAccessPolicy`/`WorkOrderScopeSql`；`getRun` 与回放共享 `snapshotStillCurrent` 判定；原运行绑定与 `output` 读取保持；非受派报修人 409、同角色跨用户 404，历史过滤与投影三层测试 |
| 审计/遥测 | **不新增策略类**；仅接口权限码与现有服务检查 |
| 投影 | **P3 已完成**：复用现有 DTO；工单/许可历史/预占的 Controller `switch(role)` 收进模块内单处投影（`WorkOrderViewProjection`、`SafetyPermitViewProjection`、`ReservationViewProjection`）；`agent_run` 三视图在 `AgentAdviceService.getRun` 单处投影；字段白名单等价；未引入新框架 |

### 7.4 数据库与部署

不新增表、不新增 Flyway 迁移、不改变 JWT claim 格式；无新服务/缓存/中间件；每阶段独立提交、可回滚，不维护长期双轨授权开关。P0 修复 `requested_by`、M8、M9 均无需迁移。

## 8. 错误语义与执行顺序

### 8.1 基本分类

| 场景 | HTTP |
|---|---:|
| 未登录、令牌无效/过期 | 401 |
| 角色无接口权限码 | 403 |
| 格式错误或非正数 ID/非法分页 | 400（统一：ID 正整数；分页正整数且在范围内） |
| 正数资源不存在或超出数据范围 | 404 `NOT_FOUND`（不暴露资源存在性） |
| 授权/范围通过，参数/幂等/版本/状态/并发不允许 | 按端点 400/409 |
| 媒体类型/参数绑定错误 | 400/406/415（可能先于方法级授权） |

**不规定全局固定 401→403→404→409 顺序**；有效（可被业务处理）请求坚持“接口权限 → 资源范围 → 状态”的授权优先级，特殊端点按 §8.2 冻结执行顺序。

### 8.2 特殊端点执行顺序（必须冻结/保持）

| 端点类别 | 执行顺序与约束 | 证据/测试 |
|---|---|---|
| 普通幂等写 | 静态校验 → 幂等 claim/回放/冲突 → 获得执行权后业务事务与 fencing；整事务锁重试最多 2 次（3 次尝试） | `IdempotentCommandExecutor`、`api.md` §3 |
| 发料、退库、释放 | 静态校验 → **固定首次无锁快照**（预占不存在只记 `missing`，不提前 404） → claim/回放（已完成成功键同哈希精确回放；不同哈希 409 冲突优先） → 获得执行权后按锁顺序加锁并比较首次快照 → 锁内将 `missing` 转 404（新键无残留幂等记录）；1213/1205 整事务重试复用同一首次快照，每轮重新获取 `work_order → spare_part → reservation` 锁 | `InventoryService`、`ReservationActionController`；`ReservationConflictHttpIntegrationTest`；`api.md` §3/§6 |
| 安全许可审批 | 校验结构 → 查询最新许可 → 版本相同且非简化许可时预检审批项（仅最新版待审批项）→ claim → 锁内权威校验；已决定项再次审批 400，即使使用已完成 key 仍 400、`claimCalls()` 不增加、原合法请求仍可回放 | `SafetyPermitService.validateReviewRequest`/`review`、`SafetyPermitHttpIntegrationTest`；`api.md` §3、§4.4/§6 |
| 安全确认 | 结构校验后，仅对本人受派且存在的工单做设备等级预检；越界/不存在跳过风险预检，随后仍可能由 claim 提前结束；锁内路径权威并统一 404 | `SafetyPermitService.validateConfirmationRequest`/submit、`SafetyPermitHttpIntegrationTest` |
| AI 建议（M9） | 查看资格/当前受派/`in_progress` 检查先于 claim；claim/回放；旧键回放按 §6.4 绑定原运行并共享快照判定；远程 Python 调用在事务外；最终短事务锁内复核快照并落库；**分别处理 claim 锁重试、锁外远程调用（仅 HTTP 连接阶段有限重试）、最终短事务 1213/1205 重试（复用已有模型结果）、失败清理重试（不包住远程调用，避免重复调用模型）** | `AgentAdviceService`、`TransactionLockRetry`、`HttpPythonAgentClient`；`api.md` §3/§4.5 |
| 无 body 写接口 | JWT 认证 → Accept 检查 → 非空原始 body 返回 400 → MVC/方法授权 | `ApiMediaTypeFilter`；`api.md` §3 |
| 派单 | 请求结构校验 → claim → 校验目标维修工存在、角色及启用状态 → 锁工单 → 校验状态 | `WorkOrderActionService` |
| 人工报修 | claim 后检查事件时间窗口 → 锁设备并校验车间范围 → 按 `equipment_id + fault_type_code` 获取开放工单锁 → **取得最后相关锁后取最终 `now` 并再次校验事件窗口** → 并单或新建；唯一键冲突转并单时重新锁开放工单、重新 finalize 并同步 `equipment_event` 时间 | `IntakeService`、`EventTimeWindowRecheckHttpIntegrationTest`；`api.md` §4.2/§6 |
| 外部机器告警 | 媒体过滤 → 机器 `X-Alarm-Key` 认证；**失败路径**进入失败限流、审计并返回 401/429 终止；**成功路径**解码、重置失败计数，锁设备/活跃告警周期/开放工单后取最终时间并复核事件窗口，再走天然幂等、聚合与整事务重试 | `AlarmIntegrationController`、`IntakeService`、`EventTimeWindowRecheckHttpIntegrationTest` |
| 模拟告警 | 用户 JWT → 主管接口权限 → 普通幂等 claim → 事件时间窗口与聚合逻辑；同样在最后相关锁后复核时间窗口 | `SimulatedAlarmController`、`IntakeService`、`EventTimeWindowRecheckHttpIntegrationTest` |
| 媒体/参数绑定 | 可能先于方法级授权返回 400/406/415；混合错误按实际契约测试 | `ApiMediaTypeFilter`、`GlobalExceptionHandler` |
| 登录 | 公开；用户名/密码/限流/锁定现有顺序；无验证码 | `AuthService`；不纳入用户权限矩阵 |

**锁顺序不可统一改写**：`api.md` §6 的条件加锁顺序必须保留。`/cancel` 先无锁读工单取 `equipment_id`，无条件先锁 `equipment`，再按 `work_order → spare_part → reservation`（及暂停/停机）；验收通过/拒绝设备读取不同；不得为了复用统一授权方法把全部写操作改为先锁 `work_order`。`api.md` §3/§4.4/§6 对幂等、首次快照、许可版本、取时均有明确契约，重构直接引用并保留。

### 8.3 非 REST 与其他入口安全边界

| 入口 | 现状与边界 | 本轮处理 |
|---|---|---|
| `/ws/telemetry` | Spring Security 放行 `/ws/**`，`TelemetryHandshakeInterceptor` 握手校验 JWT；建立连接后未发现持续复核过期；`TelemetryWebSocketConfig` 使用 `setAllowedOriginPatterns("*")`；Nginx 代理超时不等于 JWT 有效期 | 保留握手缺失/非法/过期 token 401 测试（`TelemetryHttpIntegrationTest`）；登记“Origin 限制”“长连接过期关闭”为独立安全改进（通配 Origin 本身不绕过 JWT，可利用跨来源泄露未验证）；不把 HTTP 30 分钟承诺套用到长连接 |
| WS 实时告警 | `industrial-iot.md` 明确任意已登录角色可订阅，告警帧含 `episode_id`、`work_order_id`、`order_no`；Hub 全连接广播 | 属于现行允许的工业告警摘要暴露，不是工单详情权限；权限文档记录字段白名单例外，不据此推导详情可见 |
| 机器告警接入 | `X-Alarm-Key` 轮换、失败限流、审计；`/recovery` 复用同一密钥；两者均为天然幂等，不在普通 Idempotency-Key 清单 | 测试错误/旧密钥、429、仅带用户 JWT 的请求；不纳入用户 RBAC |
| MQTT 内部调用 | 遥测服务直接调用告警接入/恢复逻辑 | 不新增用户 Actor 要求 |
| Python Agent 内部接口 | `/advise` 要求 `X-Internal-Token`（常数时间比较）；`/health`、`/metrics` 保持内网无鉴权 | 保留认证测试；明确三端点差异；不引入用户权限码 |
| Actuator / 监控 | Java 仅对 `GET /actuator/health` 与 `GET /actuator/prometheus` 匿名放行，其余请求默认认证；仅内网抓取；Nginx 对 `/actuator/*` 返回 404，backend 不映射宿主机端口 | 保留部署边界验证与 Playwright 监控测试；不要表述为“Actuator 全部内网放行” |
| 模拟器 / Mosquitto | 模拟器与匿名明文 broker 仅用于隔离演示环境 | 文档明示不可暴露公网；不纳入生产安全承诺 |
| 前端路由 | 桌面备件管理路由限制主管/备件员；维修工仍可调精简目录 API；扫码/移动端按角色呈现 | 路由守卫与 API 权限分别测试，不强制一一对应 |
| JWT 入口差异 | 32 个 Controller 方法经 `currentUser` 查库确认存在性；8 个 JWT operation 直接依赖 JWT 与方法授权（catalog/telemetry/users/alarm-episodes/source-events 等）；role/workshop 始终取 JWT claim，不复核 `enabled`；TTL 30 分钟 + 60 秒偏移 | P5 已完成：`AuthHttpIntegrationTest` 区分两类入口验证用户不存在(401)/禁用/角色变化/车间变化（`currentUser` 查库但旧 claim 保持，直接 JWT 入口在账号禁用/改角色/删除后仍按有效 token 授权）；`permissions.md` 已改为“不复核账号权限状态”；9 个默认登录接口与 8 个不查 `currentUser` 接口分开统计 |
| 日志脱敏（现有风险登记） | Nginx `noquery` 去掉查询串但仍记录 `$uri`，扫码 token 在路径中；幂等异常日志当前包含幂等键 | 独立登记脱敏修正（扫码路径日志/幂等键日志），不混入 RBAC 迁移；P5 已完成新拒绝日志脱敏与去重验证，且 `GlobalExceptionHandler.handleNotFound` 不再记录原始异常路径/扫码 token，不新增泄露；Nginx 与幂等日志仍为独立未关闭登记项 |

## 9. 拒绝可观测性

- **P5 已实施**：`ApiException.notFound(message)` 的 message 由调用方传入，统一的是状态码与 `NOT_FOUND`；同资源的“普通不存在”与“越界”外部文案保持一致（不因文案差异暴露存在性）。内部新增仅内部使用的 `AuthzDenialReason`（`NOT_FOUND` / `OUT_OF_SCOPE` / `PERMISSION_DENIED` / `STATE_CONFLICT`），**禁止**写入外部 `details` 或响应体；`ApiException.outOfScope(message)` 仅内部携带 `OUT_OF_SCOPE`，覆盖 AI 自定义 `AgentErrors.outOfScope()` 与 MVC/安全处理器边界。
- 普通资源不存在不计入授权拒绝；越界与角色拒绝记录一次；状态机 409 不归类为授权失败；方法安全失败可能在 MVC 全局异常处理器处处理，统一在安全/异常适配边界记录，避免双计。`AuthzDenialLogger` 以请求 attribute 去重，只记录 `OUT_OF_SCOPE`/`PERMISSION_DENIED`。
- 结构化日志已交付：`event=authz_denied`、`trace_id`、`actor_id`（内部 id）、`role`、`permission`（`RequiredPermissionInterceptor` 从 HandlerMethod 的唯一 `hasAuthority('...')` 捕获，缺失/非白名单时为 `-`）、`route_template`（`BEST_MATCHING_PATTERN_ATTRIBUTE`，无模板或异常字符时为 `-`）、`reason`、`http_status`；禁止 Token、请求体、用户名、幂等键、密码、原始查询串、扫码 token、原始资源 id。字段值经白名单正则清洗，防止空白/控制字符注入。
- 指标后置独立验收：P5 不启用新的拒绝指标（计划低基数标签仍为 `permission`、`reason`，路由模板留日志，不写原始 URI、扫码 token、`work_order_id`、`agent_run_id`、用户名）；后续启用时同步 `docs/observability.md`、测试与看板/告警；现有告警保持 record-only 并通过 Playwright 监控 UI/看板用例复验。
- AI 审计投影按 §6.4 字段分级：`sufficiency_judge` 白名单化，`usage`/`stage_timings`/`model_citation_stats` 不能作为未定义原始诊断直接外放；用含额外字段的受控响应验证。

## 10. 测试与验收

### 10.1 独立权限矩阵、方法安全与防假阳性

**独立期望表**（人工批准，不从生产 `RolePermissions` 推导）固定：

```text
HTTP method + path → expectedPermission → expectedRoles → expectedSuccessStatus / 成功语义
```

| 层次 | 规模/要求 | 必须证明 |
|---|---|---|
| 独立映射 | 40 行期望 | 每个 operation 的权限码语义与角色集合正确；互换 `reservation:issue`/`return` 等能被发现 |
| JWT 转换 | 4 组 | 四角色实际用户权限集合精确等于 `RolePermissions`；`ROLE_` authority 仍存在 |
| HTTP 角色矩阵 | 160 格（40 个参数化接口场景 × 4 角色） | 81 允许/79 拒绝；共享只读夹具/上下文，各自隔离可变工单、库存、幂等键；不启动 160 个 Spring Context |
| 匿名矩阵 | 40 格 | 40 个 JWT operation 缺凭证均 401 |
| **方法安全缺权限** | **40 个 Handler 参数化** | 用有效身份、合法角色、仅缺少目标 permission 的测试 `Authentication`，经真实 Spring 代理调用 Handler；断言方法授权拒绝且 Controller 依赖/业务查询/claim/外部调用均未进入。重点覆盖 10 个无角色拒绝样本的全允许接口（9 默认登录 + `GET /api/work-orders/{id}/reservations`）；人工缺权限主体仅用于验证机制 |
| 成功语义 | 允许格使用合法请求 | 人工报修新建断言 **201 + 新工单/报修人**（意外并单 200 被发现）；模拟告警固定 201，必须同时断言 `merged` 与实际业务记录；预占断言 201 + 记录/库存；AI 正常成功断言 `status=succeeded` **且 `snapshot_stale=false`**、预期 `display_reason`、非空受控正文/引用、运行记录、Python 调用次数（`status=succeeded` 可与 stale 并存，不能只断言 200）；列表精确 ID/数量/总数/筛选结果；AgentRun 精确 `view` 与嵌套字段 |
| 资源/IDOR | 按规则分组 | 同角色跨用户、车间、报修人与受派人分离、仅预占/仅流水/无关联/不存在；直接写资格不得退化为查看资格 |
| 投影白名单 | 逐端点 | 工单详情四角色、许可历史、预占读取、备件目录、并单确认十字段、工单列表、扫码、`agent_run` 三视图的精确字段（含嵌套与敏感字段缺失）；summary 不含正文键 |
| AI 历史裁剪 | 两组夹具 | SQL 结果（最多 5、过滤/排序）→预算裁剪（3/1/0）→发给 Python 的 `history`→`context_summary` 三者权限一致、裁剪后集合与顺序一致；不触发裁剪夹具测过滤，超预算夹具测裁剪 |
| 拒绝副作用 | 按错误类型精确 | 方法授权拒绝不 claim；普通越界可能已 claim 后清理；已完成键冲突原记录不变；状态机拒绝允许且必须按异常断言审计 action/数量（含 `work_order.transition_rejected` 与许可闸门拒绝开工的 `work_order.start_rejected`），并断言工单/周期/幂等记录无错误变化；清理重试耗尽可保留待接管记录；AI 入口授权拒绝不调 Python（远程调用后才快照/所有权失效不套用） |
| AI 读写一致性 | P0 真实 MySQL | 受控成功响应含非空原因/步骤/引用：POST→落库→`GET full`/`audit` 内容一致；`summary` 无正文；非发起人 `full` 失败测试；暂停/恢复/返工旧键回放 409；缺失/绑定错误原运行拒绝；首次调用快照失效保持 200+stale+清空；失败/降级/过期语义回归；未知字段诊断不进入公开/审计未声明字段 |
| MySQL 差分 | VM 真实 MySQL | 固定数据快照比较列表 ID/总数/详情/扫码/许可历史/预占/AI 历史范围；覆盖空值、不同车间、大小写/重音/尾随空格边界；P3 前完成比较语义决策。**P3 已完成**：`WorkOrderQueryMySqlIntegrationTest` 固定车间精确边界与列表/总数/详情投影；`AgentAdviceMySqlIntegrationTest` 固定 AI 历史过滤与裁剪；既有 MySQL 测试覆盖扫码/许可/预占 |

**P0a 测试基础设施（M11）**：

- `MySqlTestSupport.cleanupBusinessRows` 子表优先清理 `agent_run`，再删 `work_order`、测试 `user` 等；避免 `ON DELETE RESTRICT` 外键冲突；
- AI 集成测试使用真实 JDBC/MySQL，替换 `PythonAgentClient` 为受控响应桩，保留 Java 输出校验与数据库读写；构造合法非空响应对齐 `AgentOutputValidatorTest` 思路；
- 同一 Spring Context 连续运行、改变用例顺序后仍各自独立通过；现有内存测试基类缺 AI 运行记录/快照/历史 SQL 完整替身时，AI 测试不依赖它。

**P5 安全边界与拒绝可观测性证据**：

- `AuthzDenialLoggerTest`（2 例）：同一请求重复调用只输出一条、非拒绝 reason 不输出、非法字段值替换为 `-` 且不带资源 id。
- `AuthzDenialHttpIntegrationTest`（5 例）：真实 JWT 过滤链 + MVC 边界下，权限拒绝 403 输出一条脱敏 `authz_denied`（含 trace_id、actor_id、role、permission、route_template、reason、http_status，不含 token/用户名/查询串/密码）；越界 404 与普通缺失 404 外部 envelope/文案一致，越界单条日志且不含原始资源 id，普通缺失/409/401 不记 `authz_denied`。
- `AuthHttpIntegrationTest`（+2 例）：`currentUser` 入口删除用户 401、禁用/角色变化/车间变化仍按 JWT 旧 claim 且显示名来自数据库；直接 JWT 入口 `/api/users` 在账号禁用/改角色/删除后仍按有效 token 授权。
- `TelemetryHttpIntegrationTest`：握手缺 token/非法 token/超过 30 分钟+60 秒偏移的过期 token 均 401，合法 token 建立连接并收发 snapshot/live/alarm 帧。
- 机器告警 `AlarmIntakeHttpIntegrationTest`（HTTP/MySQL）继续覆盖缺失/错误/旧密钥 401、429、仅 JWT 拒绝；Python `agent/tests/test_http.py` 覆盖 `/advise` 缺失/错误 `X-Internal-Token` 401、合法 token 200 及 `/health`、`/metrics` 无鉴权；`ApplicationContextSmokeTest` 覆盖 `/actuator/health`；前端 `frontend/e2e/auth-and-navigation.spec.ts` 覆盖角色路由守卫跳 `/forbidden`。

**单元/集成**：角色与对象归属判断表驱动；领域策略；真实 HTTP 集成覆盖并发/幂等/行锁/投影/回放（含上述 AI 测试）；资源、工单、库存、许可、验收到/建单/告警既有测试继续全绿。

### 10.2 OpenAPI、契约与静态约束

| 位置 | 唯一职责 |
|---|---|
| `Permission` | 37 个用户权限码定义 |
| `RolePermissions` | 生产角色授权映射 |
| Controller | 声明所需权限码 |
| OpenAPI | 40 个 JWT operation 的 `x-equipops-permission`；登录 `security: []`；机器接口 `security: alarmKey`，不写权限扩展 |
| 独立测试夹具 | 人工批准的 operation→permission→roles→成功语义（含完整角色映射） |
| Java 契约测试 | 比对实际 Handler、注册表、OpenAPI |
| Node `contract-check` | 校验扩展格式、生效 `security` 完整结构、公开/机器接口例外 |

- **P1/P2 验收拆分**：P1 校验注册表、角色集合、OpenAPI 与旧角色注解等价（保留旧 `hasRole` 时不要求 Handler 权限码一致）；P2 已完成 40 个 JWT operation 迁移并强制 Handler/OpenAPI/注册表一致。
- **迁移中间态（S19）**：P2 完成后已删除兼容检查；生产 Controller 无 `hasRole(`/`hasAnyRole(`，每个 JWT Handler 恰好一个单一 `hasAuthority('权限码')` 表达式。
- **Handler 一致性**：`PermissionRegistryContractTest` 复用 `RequestMappingHandlerMapping` 保留 handler ↔ route ↔ HTTP method 对应关系（不只 `Set<String>`）；每个 JWT Handler 限定为**单一权限码**，拒绝附加逻辑、多权限码、无法解析表达式与额外 `@PostAuthorize`/`@Secured`；40 个 JWT operation 恰好 1 个权限码，Controller 与 OpenAPI、`RolePermissions` 及独立表一致。
- **Node 检查**：强化生效 `security` 完整结构，排除额外匿名分支、其他可选认证分支与非预期组合（现有 `.some(...)` 过弱）；JWT operation 有且仅有一个合法权限扩展，登录/机器接口无用户权限扩展；不新增 Node 权限枚举、不解析 Java 源码。Java 不解析 Markdown 权限表。
- 静态检查（测试内即可，不引 ArchUnit）：Controller 无 `hasRole(`/`hasAnyRole(`；37 个用户权限码均有角色拥有且无悬空。
- **P0 契约核对（S16）**：统一格式错/非正数 ID 400、正数不存在/越界 404；补 OpenAPI：`GET /api/agent-runs/{id}` 正数校验与测试、工单详情、许可历史、设备列表非法分页、设备详情非法 ID 的 400 声明。
- 保持 `context-check`、`contract-check`（43 operations、21 幂等写、4 角色投影、27 错误码）与 `scripts/check-openapi --strict` 通过；错误码不因 AI 回放新增（复用 `INVALID_TRANSITION`）。

### 10.3 反向验收（按阶段生效，不引变异测试框架）

| 人为引入的错误 | 首次必须失败的阶段/测试 |
|---|---|
| 删除 `requested_by` 判断 | P0 修复后：AgentRun 非发起人全文测试 |
| 绕过 AI 回放快照/原运行绑定 | P0 修复后：暂停/恢复/返工同键回放测试 |
| 将库存首次快照移到 claim 之后 | P0 已有并发快照/重试测试 |
| 给维修工额外授予审批权限 | P1 权限集合测试；P2 HTTP 拒绝矩阵 |
| 互换发料与退库权限码 | P2 独立 operation→permission 期望表 |
| 移除 Controller 权限注解 / 增加额外放行表达式 | P2 Handler 契约一致性与方法安全缺权限测试 |
| 放开 AI 历史过滤范围 | P0 建基线；P3 三层历史测试强制回归。**P3 反向验收通过**：把历史归属 Scope 改为 `SUPERVISOR` 后 `similarHistoryFiltersBeforeBudgetAcrossSqlPythonAndSummary` 失败，恢复后通过 |
| 将维修工写资格替换成查看资格 | P0 建基线；P4 资源/跨用户写测试强制回归。**P4 反向验收通过**：把提交验收的受派校验替换为查看资格（受派或报修人）后 `reporterTechnicianCannotSubmitAcceptanceWhenOrderAssignedToAnotherTechnician` 预期 404 实际 409 失败，恢复后通过 |
| 去掉越界拒绝的内部 reason（`outOfScope` 退化为普通 `notFound`） | P5 新拒绝日志验收强制回归。**P5 反向验收通过**：修改 `ApiException.outOfScope` 内部 reason 为 `null` 后 `AuthzDenialHttpIntegrationTest#outOfScopeUsesSame404EnvelopeAndLogsReasonWithoutRawResourceId` 因预期 1 条 `authz_denied` 实得 0 条失败；恢复后通过且源文件 SHA-256 一致（本机与 VM 均执行） |
| 跳过 snapshot 原运行绑定或缺失时返回旧正文 | P0 AI 回放拒绝路径测试 |

各阶段执行对应反向验收并留证据；P5 汇总全部证据，不要求 P0 完成后续阶段才存在的注入项。

### 10.4 验收门槛

- 37 个用户权限码注册完整；40 个 JWT Handler 全部使用 `hasAuthority` 单一权限表达式；Controller 0 个 `hasRole/hasAnyRole`；合法服务层防守保留。
- 独立矩阵（81/79）、匿名矩阵（40）、方法安全缺权限（40，含 10 个全允许接口）、精确成功语义、资源/IDOR/投影/AI 历史三层/拒绝副作用/AI 读写一致性/MySQL 差分全部通过；各阶段反向验收通过。
- P0 修复均有“修复前失败、修复后通过”证据；真实 MySQL AI 测试可同 Context 连续/乱序执行。
- 原有基线不退化：P0 后 VM 真实 MySQL 全量 450 用例通过、P1 后 VM 全量 454 用例通过、P2 后 VM 全量 695 用例通过、P3 后 VM 全量 702 用例通过、P4 后 VM 全量 707 用例通过、**P5 后 VM 全量 716 用例通过（均 0 skipped；77 个测试类）**；本机 P5 716 用例中 626 executed / 90 skipped（无 Docker 仅跳过 MySQL 用例，不固化数量）；Python 61、前端 27+build、Playwright 7 spec/25 用例；新增套件全部实际执行。
- 无新增 Flyway 迁移；`context-check`、`contract-check`、`check-openapi --strict` 通过；`permissions.md`、`api.md`、`ai-assistant.md`、`observability.md`、`INDEX.md` 同步。
- P5 已交付拒绝日志去重、脱敏并带 `trace_id`；拒绝指标未在 P5 启用（后置独立验收），现有监控指标/看板/告警通过 Playwright 与观测验收复验且保持 record-only。

## 11. 分阶段实施计划

| 阶段 | 目标 | 改动边界 | 验收门槛 |
|---|---|---|---|
| **P0 行为冻结与独立缺陷修复（已完成）** | 立即消除 AI 契约缺口，建立可信基线 | **P0a** 最小 AI 集成夹具与 `agent_run` 清理 + 旧角色矩阵/特殊顺序基线测试；**P0b** 非发起人失败测试后单独修复 `requested_by`；**P0c** 独立修复 M8 `output` 读取；**P0d** 冻结 M9 回放 409 契约并修复、AI 显式内部角色限制、原运行绑定/首次过期/缺失测试（24h 过期复用 `IdempotencyStore`/`IdempotencyMySqlIntegrationTest` 既有测试）与文档同步；**P0e** 非法 ID 契约、并单确认十字段、特殊顺序回归 | 已完成：VM 450 用例、0 failure/error/skipped；OpenAPI 5 个读接口 400 声明及 `contract-check` 断言；S17 十字段集成测试；`AgentAdviceMySqlIntegrationTest` 3/3；旧接口 81/79；特殊顺序既有回归套件全绿 |
| **P1 权限注册（已完成）** | 建立静态能力模型与契约 | 37 个用户权限码、`RolePermissions`、JWT 双 authority、40 个 OpenAPI 权限扩展、Node 完整 `security` 结构检查；保留旧 Controller 注解 | 已完成：独立期望与生产映射/OpenAPI/旧角色资格一致（`PermissionRegistryContractTest` 4/4）；四角色实际业务 authority 精确匹配（`JwtSecurityTest` 6/6）；旧 JWT 与 `ROLE_` 兼容；额外授权可被发现；VM 全量 454 用例、0 failure/error/skipped；**不要求 Handler 权限码一致** |
| **P2 接口门禁迁移（已完成）** | 所有 JWT Handler 显式声明单一权限码 | 31 处旧注记替换 + 9 个默认入口补注解，共 40 个单一 `hasAuthority('权限码')`；保留 `ROLE_` 兼容 authority 与旧 JWT 格式；暂不改服务资源判断 | 已完成：40 个 Handler 与 OpenAPI/`RolePermissions`/独立表精确匹配（`PermissionRegistryContractTest` 5/5，含静态无 `hasRole`/`hasAnyRole` 检查）；`PermissionGateMethodSecurityTest` 40/40；`PermissionGateHttpIntegrationTest` 40 匿名 + 160 格（81 允许/79 拒绝）共 200/200；移除注解、互换权限码、额外放行、多权限/不可解析表达式均由严格校验发现；VM 全量 695 用例、0 failure/error/skipped |
| **P3 读取范围与投影（已完成）** | 收敛查询范围与字段边界 | 已完成：真实 MySQL 车间比较验证并采用精确编码匹配；`WorkOrderAccessPolicy` + 不可变 `WorkOrderScope` + `WorkOrderScopeSql` 统一工单列表/总数/详情、扫码、许可历史、预占与 AI 范围；旧 `WorkOrderVisibility` 删除；三类 Controller 角色投影收进模块单处投影类，AI 三视图白名单固定 | 已完成：无筛选/带筛选分页集合、总数、详情 200 且 ID 正确、隐藏/不存在精确 404、扫码交集由既有 HTTP/MySQL 测试覆盖；字段白名单（含 `agent_run` 三视图）、并单投影、AI 历史 SQL/裁剪/摘要三层（`AgentAdviceMySqlIntegrationTest` 5/5）通过；`WorkOrderAccessPolicyTest` 4/4、`WorkOrderQueryMySqlIntegrationTest` 3/3；反向验收（去二进制 collation 使车间精确测试失败；放宽历史归属使三层历史测试失败）通过；VM 全量 702 用例、0 failure/error/skipped（75 个测试类） |
| **P4 写操作归属（已完成）** | 收敛动作资格，保持事务语义 | 已完成：`WorkOrderAccessPolicy` 补受派/报修纯谓词；工单接单、维修进度、提交验收、安全确认、库存预占、手工报修、AI 发起/收尾在模块内业务方法中复用共享谓词；保留幂等执行器、许可预检、库存首次快照、AI 事务边界与原条件加锁顺序 | 已完成：同角色跨用户与报修人只读测试覆盖接单、开工、暂停、继续、维修记录、提交验收、预占、AI（404/409）与手工报修跨车间 404；状态、许可、库存、锁重试、回放、并单、审计（含 `start_rejected`）和 AI 收尾事务既有回归全绿；反向验收（写资格换查看资格使提交验收报告修人用例失败）通过；VM 全量 707 用例、0 failure/error/skipped（75 个测试类） |
| **P5 安全边界与发布（已完成）** | 拒绝可观测性及完整回归 | 已完成：内部拒绝原因 `AuthzDenialReason` + `ApiException.outOfScope`；`AuthzDenialLogger` 请求内去重/字段白名单/脱敏、`RequiredPermissionInterceptor` 权限捕获、异常与 Security 边界共用 logger；`handleNotFound` 去除原始路径日志；JWT 生命周期两类入口测试、WS 过期握手 401、机器接口/Python 内部 token/Actuator/前端守卫复验；文档同步 | 已完成：`AuthzDenialLoggerTest` 2、`AuthzDenialHttpIntegrationTest` 5、`AuthHttpIntegrationTest` +2、`TelemetryHttpIntegrationTest` 含过期 token 401；反向验收（越界 reason 退化）本机/VM 均先失败后通过且哈希一致；本机全量 716（626 executed/90 skipped）；VM 真实 MySQL 全量 **716 用例、0 failure/error/0 skipped**（77 个测试类）；Python 61、前端 27+build、Playwright 25/25；三项契约检查通过；无新增敏感日志；拒绝指标按设计后置独立验收 |

每阶段独立提交、可回滚；已登记缺陷单独修复与验收，行为等价重构不夹带权限变更。

## 12. 风险与缓解

| 风险 | 影响 | 缓解 |
|---|---|---|
| 重构改变既有权限行为 | 隐藏回归或放权 | 行为等价 + P0 独立矩阵 + 现有测试 + 逐字段投影 + 差异单独立项 |
| 读写资格混用/并单间接写入误判 | 自己报的他人工单错误授权，或并单误阻断 | 三类判断分离；五条不变量；并单/回放/内部写入独立契约 |
| AI 发起人/全文映射/跨快照回放/历史范围缺口 | 全文或过期建议/上下文泄露、正文空返回 | P0b/P0c/P0d 立即修；共享快照判定与绑定原运行；AI 内部显式角色；三层历史与真实 MySQL 读写测试 |
| 方法安全被服务层兜底或全允许接口掩盖 | 删除注解仍绿 | 40 个 Handler 缺权限方法专项 + Handler 契约 + 真实 JWT HTTP 矩阵 |
| 固定错误顺序/错误锁顺序破坏幂等、预检 | 幂等回放、防探测、库存快照、并发回归 | §8.2 特殊顺序表 + `api.md` §3/§6 回归 + 现有并发测试；不得统一改写锁顺序 |
| 矩阵测试自证或假阳性 | 角色映射错、错误权限码互换、服务层掩盖仍绿 | 独立期望（method+path→permission→roles→success）；精确成功语义；方法安全层；阶段反向验收；AI 夹具检查 `merged`/`snapshot_stale` 等业务语义 |
| MySQL 测试夹具外键冲突 | AI 测试连续执行失败 | 先删 `agent_run`；同 Context 连续/乱序验收 |
| SQL/Java 比较语义漂移 | 列表/详情不一致或边界越权 | Scope 单一来源、共用谓词、内存对齐、真实 MySQL 差分、先验证再决策精确编码匹配 |
| 审计/日志泄露 | 扫码 token、幂等键、AI 未定义诊断字段 | 拒绝日志白名单；现有 Nginx `$uri`/幂等异常日志独立登记修正；AI 嵌套字段受控测试 |
| 非 REST/长连接边界 | WS Origin/过期/广播误解 | 明确现行工业告警摘要契约与独立改进项；不把 HTTP TTL 套用到长连接 |
| 过度设计 | 维护成本上升 | 37 用户权限码、无通用框架/强制策略类/机器权限枚举、无 ArchUnit/Markdown 解析；AI 仅共享必要快照判定 |

## 13. 明确不做的事情（非目标）

- 不建 `role`/`permission`/`user_role`/`role_permission` 表、不做权限后台、多角色、继承、缓存热更新。
- 不引入通用 ABAC/OPA/Casbin/自研策略引擎；机器认证不写入用户 `Permission` 枚举。
- 不改变角色种类、JWT 30 分钟无状态策略、refresh token/服务端吊销、前端路由结构。
- 不实现后续阶段附件、转单、更正、通知、报表、`agent_review` 权限。
- 不调整普通幂等规则、状态机、库存并发规则、设备/遥测现行可见范围与并单确认的既有权限边界；**唯一明确例外是 AI 跨快照回放的 P0 契约修正（§6.4）及配套文档，属于单独批准的契约例外，不属于普通幂等规则调整**。
- WS Origin 限制、长连接过期关闭、Nginx 扫码路径日志脱敏、幂等异常日志脱敏作为独立安全/脱敏改进登记，不混入本次 RBAC 迁移（P5 已验证新拒绝日志无泄露，以上四项仍未修复并保持登记）。

## 14. 实施检查点（冻结后待办，不作为评审阻塞项）

以下条目按 P0→P5 在实施中用代码、测试与文档证据逐项关闭；未验证项保持“待验证”登记，不宣称已修复。

1. **P0/P1/P2/P3/P4/P5 范围（已完成）**：P0a 真实 MySQL AI 夹具/集成测试、P0e 非法 ID/分页契约、并单十字段与特殊顺序基线回归均已落地并在 VM 验证；P1 权限注册、OpenAPI 权限扩展、Node 完整 `security`/扩展校验、独立期望测试完成；P2 完成 40 个 JWT Handler 单一 `hasAuthority` 迁移与严格契约/方法安全/HTTP 矩阵；P3 完成共享工单策略/Scope/SQL、车间精确比较、扫码/许可/预占/AI 范围与角色投影收口；P4 完成共享受派/报修/车间谓词与各写模块动作归属收口；P5 完成内部拒绝原因、去重脱敏 `authz_denied` 结构化日志、JWT 两类入口/WS/机器接口/内部端点/前端守卫验证与全量回归；VM 全量 716 用例、0 skipped。
2. **AI 契约回归**：保留已落地的 `requested_by` 全文资格、`output` JSON 读取 `causes`/`steps`、旧键回放绑定原运行与当前快照的 409 路径测试。
3. **M13/S14 特殊顺序**：P1–P3 未改业务执行顺序；按 §8.2 在后续实现阶段补锁后时间复核、库存 `missing` 快照、AI 分阶段重试与拒绝审计动作测试。
4. **M10/S12/S13/S17/S18 测试**：M10 的 40 Handler 缺权限方法安全已由 P2 完成；S12 五条不变量既有 HTTP/MySQL 测试通过；S13 AI 历史 SQL/裁剪/摘要三层已由 P3 的 `AgentAdviceMySqlIntegrationTest` 5 例覆盖；S17 并单十字段已于 P0e 完成；S18 嵌套字段白名单继续随 P4/P5 回归。
5. **S16/S19 契约**：P0e 已补 OpenAPI 400 声明与 `contract-check` 断言；P1 完成权限扩展、严格 `security` 结构与独立期望；P2 完成 40 Handler 单一 `hasAuthority` 校验、40 匿名、160 格 HTTP 矩阵与 40 缺权限方法测试，并删除旧角色表达式兼容检查；P3 未改 OpenAPI 路径/字段。
6. **S1 比较语义（P3 已决策，P4 已落地写资格）**：真实 MySQL 验证后决定精确编码匹配；SQL 车间比较使用 `utf8mb4_0900_bin`，Java 保持精确 `equals`；无历史别名证据、不扩大读写范围；P4 的验收报修人与手工报修均复用共享精确车间谓词。
7. **规模与抽象**：37 用户权限码、AI 共享快照判定、移除机器权限码、保留现有 Actor/DTO 按冻结方案执行，实施中仅在测试证明有缺陷时修正。
8. **剩余安全边界**：P5 已完成 JWT 两类入口生命周期、WS 握手（含过期 token）、机器接口、Python 内部接口、Actuator 边界、前端路由守卫与拒绝日志验收；WS Origin 限制/长连接过期关闭、Nginx 扫码路径日志脱敏、幂等异常日志脱敏、拒绝指标启用、MySQL 模拟器/AI 嵌套审计字段仍作为独立改进登记，不在本次 RBAC 迁移扩围或宣称已修复。

## 附录 A：证据索引

- 权限矩阵与数据范围：[docs/permissions.md](../../permissions.md)、[docs/api.md](../../api.md)、[docs/industrial-iot.md](../../industrial-iot.md)
- 工单：[`shared/security/WorkOrderAccessPolicy.java`](../../../backend/src/main/java/com/equipops/shared/security/WorkOrderAccessPolicy.java)、`shared/security/WorkOrderScope.java`、`shared/security/WorkOrderScopeSql.java`、`workorder/query/JdbcWorkOrderQueryRepository.java`、`workorder/query/WorkOrderQueryService.java`、`workorder/web/WorkOrderQueryController.java`、`workorder/web/WorkOrderViewProjection.java`、`workorder/WorkOrderActionService.java`、`repair/WorkOrderProgressService.java`、`repair/WorkOrderAcceptanceService.java`、`intake/IntakeService.java`、`intake/web/IntakeResultResponse.java`
- 安全许可/库存：`permit/SafetyPermitService.java`、`inventory/InventoryService.java`、`inventory/web/ReservationActionController.java`、`inventory/web/SparePartController.java`
- AI：`agent/web/AgentController.java`、`agent/AgentAdviceService.java`（`getRun`、`REPLAY`、`output` 读取）、`agent/AgentRunRepository.java`、`agent/AgentContextBuilder.java`、`agent/AgentOutputValidator.java`、`resources/db/migration/V10__agent_run.sql`
- 认证与入口：`identity/AuthService.java`、`shared/security/JwtSecurityConfig.java`、`shared/security/Permission.java`、`shared/security/RolePermissions.java`、`shared/security/AuthzDenialReason.java`、`shared/security/AuthzDenialLogger.java`、`shared/security/RequiredPermissionInterceptor.java`、`shared/security/RestAccessDeniedHandler.java`、`shared/web/ApiException.java`、`shared/web/GlobalExceptionHandler.java`、`telemetry/ws/TelemetryHandshakeInterceptor.java`、`telemetry/ws/TelemetryWebSocketConfig.java`、`frontend/nginx.conf`
- 契约与测试：`openapi/equipops-v1.yaml`、`tooling/contract-check/check.mjs`、`OpenApiContractConsistencyTest.java`、`PermissionRegistryContractTest.java`、`AuthorizationMatrixFixture.java`、`PermissionGateMethodSecurityTest.java`、`PermissionGateHttpIntegrationTest.java`、`AuthzDenialLoggerTest.java`、`AuthzDenialHttpIntegrationTest.java`、`AuthHttpIntegrationTest.java`、`WorkOrderAccessPolicyTest.java`、`WorkOrderDispatchAcceptHttpIntegrationTest.java`、`WorkOrderProgressHttpIntegrationTest.java`、`WorkOrderAcceptanceHttpIntegrationTest.java`、`SparePartsHttpIntegrationTest.java`、`AgentAdviceServiceTest.java`、`WorkOrderQueryMySqlIntegrationTest.java`、`AgentAdviceMySqlIntegrationTest.java`、`scripts/check-openapi`、`MySqlTestSupport.java`、`EventTimeWindowRecheckHttpIntegrationTest.java`、`SafetyPermitHttpIntegrationTest.java`、`ReservationConflictHttpIntegrationTest.java`、`AlarmIntakeHttpIntegrationTest.java`、`TelemetryHttpIntegrationTest.java`、`docs/testing.md`、`docs/observability.md`、`docs/ai-assistant.md`