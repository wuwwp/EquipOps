# EquipOps 前端设计（v1）

> 状态：第一阶段前端设计基线；第二阶段 MQTT/WebSocket 实时遥测大屏与 Docker Compose Nginx 生产化部署已实施（2026-12-23）；第三阶段只读 AI 辅助诊断卡片已实施（2026-12-24 已接入生成前充分性裁判）。
> 依据：[设计基线](design.md)、[API 契约](api.md)、[角色权限矩阵](permissions.md)、[领域数据模型](domain-model.md)、[工业数据接入与实时推送](industrial-iot.md)、[OpenAPI 契约](../openapi/equipops-v1.yaml)、[测试策略](testing.md)、[AI 辅助诊断](ai-assistant.md)。
> 范围：桌面端管理界面与手机 H5；第一阶段覆盖 36 个 OpenAPI operation，第二阶段已同步暂停缺料明细/继续维修缺料提示、取消不自动退库提示、备件页待退库任务，以及 MQTT 实时遥测与 WebSocket 大屏；当前机器契约 43 个 operation / 20 个 JSON 请求体路由；第三阶段 AI 辅助诊断只读卡片已落地（见 [frontend-pages.md](frontend-pages.md) §2.2 AI 辅助诊断）。

## 1. 目标与边界

### 1.1 目标

- 让维修主管、备件员在桌面端完成日常管理，让操作工、维修工在手机 H5 上完成现场操作。
- 用真实后端数据走通“报修/告警 → 工单 → 派单/接单 → 安全许可 → 维修/备件 → 验收 → 关单”的核心闭环。
- 以 `openapi/equipops-v1.yaml` 作为前端类型和接口调用的唯一契约来源，避免页面散落硬编码字段。
- 在实时监控大屏已落地的基础上，工单详情只读 AI 辅助诊断卡片已落地（见 [frontend-pages.md](frontend-pages.md) §2.2），并为后续 AI 能力保留清晰扩展位置。

### 1.2 第一阶段范围

- 登录、当前用户、角色路由与退出。
- 设备目录、设备详情、扫码入口、手动报修。
- 工单列表、工单详情、状态时间线、派单、接单、安全确认/审批、维修记录、暂停/恢复、验收、关单、取消、疑似重复裁决、审计查看。
- 备件库存、库存流水、补货、预占、发料、退库、释放。
- 基础设备/工单/备件汇总展示与分析页壳。
- 桌面端与 H5 的响应式布局、统一错误态、幂等写操作和核心流程 E2E。

### 1.3 明确不做

| 能力 | 第一阶段处理 | 后续接入条件 |
|---|---|---|
| 附件上传/下载 | 不展示真实上传入口，仅在详情/验收区域预留区块 | 后端提供 `attachment` 表、multipart 幂等接口与对账任务后接入 |
| 转单与转单审批 | 不提供按钮和路由 | 后端 OpenAPI 增加转单接口后接入 |
| 已完成工单更正 | 不做更正表单 | 后端提供更正接口后接入 |
| 通知中心 | 不做站内通知列表 | 后端通知表和接口落地后接入 |
| SLA 计算与超时标记 | 不在前端自行计算或显示假超时 | 后端计算并返回 SLA 结果后展示 |
| 正式报表 | 仅用现有接口展示基础汇总 | 后端报表接口按 `docs/operations-rules.md` 口径落地后接入 |
| 设备履历 | 设备详情仅展示基础档案和现有工单 | 后端 `GET /api/equipment/{id}/history` 落地后接入 |
| MQTT/WebSocket 实时遥测 | 第二阶段已落地：大屏实时遥测面板、告警流与断线状态（详见 [industrial-iot.md](industrial-iot.md) §6） | 真实 PLC/SCADA、OPC UA、Modbus TCP 后续接入 |
| AI 辅助诊断 | 第三阶段已落地：只读卡片 `AgentAdviceCard.vue`（仅当前被指派维修工且 `in_progress` 可见），失败/无接口时受控降级 | `agent_review` 复核队列/重开与通知后续接入 |
| 多租户、多工厂切换、微前端 | 不做 | 当前产品范围不支持，避免提前抽象 |

## 2. 技术栈与工程结构

### 2.1 技术选型

| 层次 | 选型 | 说明 |
|---|---|---|
| 基础框架 | Vue 3.5 + TypeScript + Vite | 与项目目标技术栈一致，使用 Composition API |
| 桌面组件 | Element Plus | 管理端表格、表单、抽屉、对话框、日期/数字输入 |
| 手机 H5 组件 | Vant | 操作工/维修工触屏操作、扫码入口、底部操作区 |
| 图表 | ECharts | 设备状态分布、故障排行、基础趋势分析 |
| 请求 | Axios | 统一 baseURL、鉴权头、错误体解析、超时 |
| 路由/状态 | Vue Router、Pinia | 只保存登录态、当前用户、字典和跨页异步状态 |
| 测试 | Vitest + Vue Test Utils、Playwright | 适配层与组件单测、四角色核心闭环 E2E |

### 2.2 目录结构

```text
frontend/
├─ index.html
├─ vite.config.ts
├─ playwright.config.ts
├─ src/
│  ├─ api/                 # OpenAPI 生成类型、Axios 实例、端点封装；api/realtime/ 实时连接
│  ├─ stores/              # Pinia store（登录态、字典等）
│  ├─ router/              # 桌面与 H5 路由、角色守卫
│  ├─ layouts/             # DesktopLayout.vue、MobileLayout.vue
│  ├─ pages/
│  │  ├─ HomeRedirect.vue  # 已登录根路径按角色跳默认页
│  │  ├─ ScanPage.vue      # /scan/:token 扫码解析
│  │  ├─ desktop/          # 大屏、设备、工单、备件、分析、审计
│  │  ├─ mobile/           # 现场首页、工单列表/详情、手工报修
│  │  └─ auth/             # 登录、403、404
│  ├─ components/          # 状态标签、时间线、许可检查、数量输入、AgentAdviceCard 等
│  ├─ composables/         # 权限、分页、请求状态、幂等提交
│  ├─ utils/               # 时间、十进制字符串、错误码文案
│  └─ styles/              # 主题变量与桌面/H5 样式
├─ tests/                  # Vitest 单元测试（5 文件 27 用例）
└─ e2e/                    # Playwright 7 spec / 25 用例
```

### 2.3 构建与部署

- 开发环境：Vite 开发服务器通过代理把 `/api` 转发到后端地址；配置项使用 `VITE_API_BASE_URL`，不把地址写死在页面里。
- 生产环境：前端构建为静态资源，由 Nginx 同源提供静态文件和 `/api` 反向代理，满足后端仅同源 CORS 的安全基线；Compose 栈中 Nginx 同时代理 `/ws`（WebSocket Upgrade）、动态解析 `backend` 容器名、覆盖 `X-Forwarded-For` 并启用安全头（`nosniff`、`DENY`、`no-referrer`、CSP），`/actuator/**` 对外 404。
- 路由使用 history 模式，Nginx 对非静态路径回退到 `index.html`；`index.html` 不缓存，`/assets/*` 长缓存。
- Nginx 访问日志使用自定义 `noquery` 格式，不记录查询串，避免 `/ws/telemetry?token=<JWT>` 的 JWT 落入日志；但 `$uri` 仍会记录 `/scan/<token>` 路径中的扫码 token，该路径脱敏属独立安全改进登记，尚未修复。
- Vant 图标字体构建时移除外部 `at.alicdn.com` CDN 回退，只保留内嵌 woff2，避免离线演示与 CSP `font-src 'self' data:` 拦截（`frontend/vite.config.ts` 的 `stripExternalVantFontFallback` 插件）。
- 禁止在前端包中写入任何真实密钥、告警 key 或内部 token。

## 3. 角色、布局与路由

### 3.1 角色与默认入口

| 角色 | 端 | 默认入口 | 主要能力 |
|---|---|---|---|
| 操作工 `operator` | 手机 H5 | 扫码/我的报修 | 扫码进入设备、提交报修、查看自己报修/本车间工单的进度与验收，提交验收通过/退回 |
| 维修工 `technician` | 手机 H5 | 我的维修工单 | 查看受派工单、接单、安全确认、开工、填写维修记录、暂停/恢复、申请备件、提交验收 |
| 维修主管 `supervisor` | 电脑端 | 工厂设备监控大屏 | 查看设备与工单全量、派单、疑似重复裁决、安全许可审批、取消、关单、审计、备件释放、分析 |
| 备件员 `storekeeper` | 电脑端 | 备件管理 | 查看备件、补货入库、确认发料、退库、查看库存流水与工单预占摘要 |

### 3.2 路由规划

桌面端路由（`frontend/src/router/index.ts`）：

| 路径 | 页面 | 路由守卫允许角色 |
|---|---|---|
| `/login` | 登录 | 公开；已登录且用户有效时按角色跳默认入口 |
| `/` | `HomeRedirect` 工作区重定向 | 全部已登录角色 |
| `/dashboard` | 工厂设备监控大屏 | 全部已登录角色（按角色裁剪内容） |
| `/equipment` | 设备列表 | 全部已登录角色 |
| `/equipment/:id` | 设备详情 | 全部已登录角色 |
| `/work-orders` | 工单管理 | 全部已登录角色（后端按数据范围裁剪） |
| `/work-orders/:id` | 工单详情 | 全部已登录角色（后端按数据范围校验） |
| `/spare-parts` | 备件管理 | `storekeeper`、`supervisor` |
| `/analytics` | 运维分析 | `supervisor` |
| `/audit-logs` | 审计日志 | `supervisor` |

H5 路由：

| 路径 | 页面 | 路由守卫允许角色 |
|---|---|---|
| `/m` | 重定向 `/m/home` | `operator`、`technician` |
| `/m/home` | 现场首页 | `operator`、`technician` |
| `/m/work-orders` | 我的/本车间工单 | `operator`、`technician` |
| `/m/work-orders/:id` | 现场工单详情 | `operator`、`technician`（后端按数据范围校验） |
| `/m/report` | 设备报修页 | `operator`、`technician` |
| `/m/repair` | 兼容旧路径，重定向 `/m/home` | `operator`、`technician` |
| `/m/acceptance/:id` | 验收操作页（复用 `MobileWorkOrderDetailPage`） | `operator`、`technician`（实际验收操作权限由后端校验） |

其他路由：

| 路径 | 页面 | 路由守卫允许角色 |
|---|---|---|
| `/scan/:token` | 扫码解析与设备入口 | 全部已登录角色（后端校验设备/工单可见性） |
| `/forbidden` | 无权限页 | 全部已登录角色 |
| `/:pathMatch(.*)*` | 404 页面 | 公开 |

说明：手机端与桌面端共用同一登录接口和 JWT（没有独立 `/m/login` 路由）；桌面角色登录后可停留在桌面布局，操作工/维修工默认进入 H5 布局。页面路径只是前端组织方式，真实权限始终由后端校验。

### 3.3 路由守卫

- 未登录访问业务路由：跳转登录页，并记录安全的站内返回地址。
- 已登录访问无权限路由：重定向 `/forbidden` 无权限页，不静默放行。
- 登录态过期或接口返回 401：清理会话并跳转登录页。
- 页面刷新后重新调用 `GET /api/auth/me` 校验登录态，不能只信任本地 token 存在。

## 4. 页面设计

页面级设计（登录、监控大屏、设备详情、工单管理、H5 维修工作台、备件管理、运维分析）与 MQTT/AI 扩展设计已拆分至 [frontend-pages.md](frontend-pages.md)；角色路由、接口约定与测试验收保留在本文。

## 5. 接口接入与通用约定

### 5.1 OpenAPI 类型与适配层

- 以 `openapi/equipops-v1.yaml` 为源生成 TypeScript 类型或维护同步类型定义；每次后端契约变更后重新生成并提交变更。
- `src/api/` 内按认证、设备、工单、安全许可、备件、审计分组封装方法，页面不直接拼接 URL 或不带类型的响应。
- Axios 实例统一设置 baseURL、超时、`Authorization: Bearer <token>` 和响应错误体解包。
- 错误体统一形如 `{code, message, details, trace_id}`；页面展示可读的 `message`，并把 `trace_id` 放入错误详情方便排查。

### 5.2 请求与响应格式

- 时间：提交使用带偏移 ISO-8601；响应为 UTC ISO-8601，展示时转本地时区。
- Decimal：数量、金额、工时等十进制字符串保持字符串格式，不在前端做二进制浮点算术；展示统一格式化，输入提交前校验精度与范围。
- ID：前端使用字符串/安全整数展示，不自行补零或截断。
- 分页：`page` 从 1 开始，`size` 默认 20、最大 100；列表页显示总数、页码和页大小。
- 严格请求：不发送未知字段；无 body 的四个接口（接单、提交验收、关单、释放预占）不发送 JSON body。
- 媒体类型：请求体使用 `application/json`；不传与后端协商冲突的 `Accept` 值。

### 5.3 幂等写操作

- 所有需要 `Idempotency-Key` 的 POST/PUT 请求由统一请求封装生成合法 key（`[A-Za-z0-9_-]{8,64}`，默认 UUID）。
- 同一次用户操作因网络超时或失败重试时复用同一个 key；用户修改表单内容或开始另一业务动作时重新生成 key。
- 收到 `Idempotent-Replay: true` 时按成功响应处理并提示已恢复原结果；收到 `IDEMPOTENCY_KEY_CONFLICT`、`IDEMPOTENCY_IN_PROGRESS`、`IDEMPOTENCY_OWNER_LOST` 时显示明确冲突提示，不自动换 key 重试。
- 提交中禁用按钮，防止双击产生并发请求；跳转或关闭确认弹窗不重复触发请求。

### 5.4 角色投影与可选字段

- 后端按角色返回不同工单详情投影；前端类型将后续阶段字段标记为可选，不在页面中假设字段必然存在。
- 字段缺失时显示“无”或隐藏对应区块，不把 `undefined` 渲染成异常内容。
- 操作按钮由当前用户角色和工单状态共同决定展示，但前端隐藏按钮不等于授权；以接口 403/404 为准。

### 5.5 后续协议扩展位

- WebSocket：已落地 `src/api/realtime/telemetrySocket.ts`（同源 ws/wss、指数退避重连、状态回调去重与帧分发）；大屏已接入遥测/告警流，设备详情按需扩展。
- AI：工单详情已落地 `components/AgentAdviceCard.vue` 只读卡片（异步请求、引用展开、降级提示、140s 专用超时）；`agent_review` 等后置能力后续按需扩展，不请求不存在端点。

## 6. 组件与状态设计

### 6.1 基础组件

- `AppShell`：桌面端顶栏、侧边导航、内容区和全局消息提示。
- `H5Layout`：顶部导航、内容区、底部操作栏和安全区适配。
- `PageHeader`：标题、面包屑、返回和主操作区。
- `FilterBar`：可折叠筛选表单，支持重置和查询。
- `DataTable`：统一 loading、空状态、错误重试、分页和行操作。
- `StatusTag`：工单/设备/许可/预占状态颜色和中文标签统一映射。
- `WorkOrderTimeline`：状态历史时间线。
- `SafetyChecklist`：A/B/C 类安全许可检查项展示、提交和审批表单。
- `QuantityInput`：十进制字符串数量输入，支持精度与大于零校验。
- `IdempotentActionButton`：带加载态、二次确认和失败重试的动作按钮。
- `EmptyState` / `ErrorState` / `LoadingSkeleton`：统一页面状态。
- `AuditTrail`：审计记录列表与字段摘要。

### 6.2 状态管理

- `authStore`：token、当前用户、角色、车间、登录/登出/会话失效。
- `dictionaryStore`：故障类型、设备目录、维修工列表等低变化数据，按需缓存并支持刷新。
- 页面局部状态使用组件内组合式状态，不把所有列表数据都塞进全局 store。
- 请求状态统一区分 `idle / loading / success / error`，表单提交单独维护提交中与冲突状态。

### 6.3 UI 文案和错误映射

- 错误码映射表维护在 `utils/error-messages.ts`，覆盖现有错误码；未知错误回退到服务端 `message` 或通用错误文案。
- 409 冲突、429 限流、401 过期、403 无权限、404 不存在使用不同提示样式；限流展示 `Retry-After` 倒计时。
- 日期、状态、优先级、设备类型、故障类型等显示使用中文标签，接口值保持原枚举。

## 7. 权限、数据范围与安全

- 页面不自行推断允许访问的数据范围，列表和详情均调用后端已按角色过滤的接口。
- 操作工和维修工的 H5 token 与桌面端一致，仅支持 `Authorization: Bearer`，不使用 Cookie/Session，不引入 CSRF token 需求。
- token 默认保存在 `sessionStorage`，关闭标签页或退出登录后清除；任何 401 立即清理会话并跳转登录。
- 避免使用 `v-html` 渲染服务端或 AI 文本；AI 建议只用纯文本和安全引用列表渲染。
- 图片/附件在第一阶段只有占位，不开放任意 URL 加载；后续附件下载需走带鉴权的接口。
- 前端路由和菜单隐藏只改善体验，不替代后端权限校验。

## 8. 测试与验收

### 8.1 自动化测试

- 单元/组件测试（Vitest，`frontend/tests/` 5 文件 27 用例）：API 错误体解析、十进制/分换算与时间偏移格式化、幂等键与 `useIdempotentAction` 生命周期、`StatusPill` 与角色/状态标签映射、`telemetrySocket` 连接与 1s→2s→4s 指数退避重连（含无 token 不连接）。
- E2E（Playwright，2026-12-26 复验）：`frontend/e2e/` 共 **7 个 spec / 25 用例**，覆盖登录与角色首页/403/404、四角色核心闭环、桌面端工单/备件/分析/审计/大屏/AI 诊断卡、移动端首页/工单列表/手工报修/退回返工/只读区块、扫码页与设备台账、Prometheus/Alertmanager/Grafana 监控 UI；命令、环境变量与 VM 干净栈 25/25 结果见 [testing.md](testing.md)。

### 8.2 验收标准

- `typecheck`、构建、单元测试全部通过；核心流程 E2E 通过。
- 四角色能登录并看到符合角色和状态的菜单/操作，越权接口返回可理解提示。
- 核心闭环演示不需要手工修改数据库或绕过前端调用接口。
- 大屏、运维分析、后续模块的未实现区域明确标注或隐藏，不出现伪造实时数据。
- 桌面端在 1366×768 及以上可用；H5 在 Chrome Android、iOS Safari 常见尺寸可用。

### 8.3 阶段实施记录

- 阶段实施历史（F0–F7：骨架、设备/工单、主管端、H5、备件、大屏/分析、实时遥测、Compose/Nginx、全项目 E2E）已归档到 [frontend-implementation-history-2026-12-25.md](archive/reports/frontend-implementation-history-2026-12-25.md)。
- 当前验证基线：`vue-tsc --noEmit`、`vite build` 通过；Vitest 5 文件 27 用例通过；Playwright 7 spec / 25 用例（VM 干净库 25/25）通过；自动化矩阵见 [testing.md](testing.md)。
