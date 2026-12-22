# 05　分别精简响应组装和限流实现

Status: ready-for-agent

批次 4 / 6　前置工单 [04](04-scenario-refactor.md)。先核对其通过、保留或待验记录。

## Context Pack

**必读**

- `.scratch/equipops-java-reduction/spec.md#交接约定` — 核对已确认的边界和回退原则。
- `docs/api.md#3. 幂等规则（全写操作，租约 + fencing）` — 核对请求身份、重放、冲突和失败清理。
- `docs/permissions.md#3. 认证与 HTTP 状态码` — 核对限流、拒绝及鉴权结果。
- `docs/contracts/phase1-decisions.md#3. 审计 action 命名与 before/after 结构（#03）` — 核对审计类型、数量及内容。
- `docs/testing.md#6.9 登录、JWT 与权限` — 核对登录与限流的独立验证。

**按需**

- `docs/api.md#2. 登录与 JWT（本地登录 + 自签 JWT）` — 核对登录、锁定和限流边界。
- `docs/testing.md#6.8 幂等（全写操作，租约 + fencing）` — 逐项检查重放与所有权丢失。
- `.scratch/equipops-java-reduction/spec.md#验证命令` — 使用已核实的工作目录与严格模式。
- `docs/permissions.md#2. 权限矩阵` — 核对可操作角色及数据权限。

**明确不读**

- `docs/testing.md#7. 故障注入（Agent/工具）与状态唯一断言` — 本批不涉及后置 AI 工具流程。

## A　响应组装

从 `WorkOrderProgressController` 和 `WorkOrderAcceptanceController` 的 `toResponse` 入手。在 `backend/src/main/java` 搜索 `result.headers().forEach`，规划基线有 11 个控制器、12 处相邻逻辑。逐处确认是否等价。共用范围限于把已有状态码、响应头和响应体组装成 HTTP 响应。

- 保留路由注解、角色校验、请求解析及校验顺序、幂等键、状态码、全部响应头和异常审计。外部告警有自己的去重规则。
- 先复核试点两类的成功、重放、无效请求和拒绝路径，再推广到其他等价位置。核对 `Idempotent-Replay` 与首次响应差异。

## B　限流

单独比较 `identity/LoginRateLimiter` 和 `intake/AlarmRateLimiter`。可共享固定时间窗口、并发计数和重试时间计算。两套计数分离，各自保留触发、重置和审计规则。

- 登录按用户名和 IP 统计尝试次数。超限返回 429 与 `Retry-After`，不新增登录审计。账号失败锁定另有规则，不得混同。
- 告警按 IP 统计密钥验证失败次数。密钥有效且请求体解码成功后才重置。超限返回 429 与重试时间，并记录一次限流审计。

## 完成条件

- [ ] A、B 分开验证和回退。复核所有受影响的 HTTP 测试以及严格契约检查。
- [ ] 运行 `LoginRateLimiterTest`、`AlarmRateLimiterTest`、`AuthServiceTest`、`AuthHttpIntegrationTest` 和 `AlarmIntakeHttpIntegrationTest`。核对第 10/11 次、跨窗口、并发、不同用户名与 IP、锁定、重置及审计。
- [ ] 若抽取后必须在公共层判断具体业务或加大维护成本，放弃该项。不得用修改测试预期来掩盖偏差。
