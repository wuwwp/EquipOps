# 文档体系治理与代码一致性审计（2026-12-26）

> **归档快照**：本次审计在会话认证改造与全量 E2E（25 passed）完成后执行，记录当日的文档增删改/合并/拆分/归档动作与检查结果；后续变更以现行文档与 `docs/INDEX.md` 为准。

## 1. 核对基准（代码/契约/部署）

| 维度 | 当日核对结果 | 依据 |
|---|---|---|
| 认证与权限 | 服务端会话 Cookie + Header-only CSRF + `X-EquipOps-Actor-Id`；37 个用户权限码 / 40 个业务权限 Handler；`main` 已无 JWT 类引用 | `shared/security`、`Permission`、`RolePermissions`、`tooling/contract-check` |
| OpenAPI 契约 | 44 operations（19 读 + 25 写）；20 个 JSON 请求体路由（19 POST + 1 PUT）；23 个 CSRF 写；21 个业务幂等写；5 个无 body 写；27 错误码 | `openapi/equipops-v1.yaml`、`node tooling/contract-check/check.mjs` |
| 数据库 | Flyway `V0`（占位）+ `V1`–`V12` 共 28 张业务表；V12 `user_session` 仅存会话哈希；不存在 `agent_review`/附件/转单/更正/通知等未来表 | `backend/src/main/resources/db/migration` |
| 运行时与部署 | Compose 11 个服务（9 常驻 + `seed`/`rag-index` 一次性）；9 常驻容器 `deploy.resources.limits.memory` 合计 **2560 MB**（不是 2GB）；仅 Nginx 发布宿主 HTTP 端口，监控三件套回环端口 | `compose.yaml`、`scripts/compose-up.sh`、`.env.example` |
| 测试规模 | 后端 86 测试类 / 775 用例，其中 19 个 MySQL 8.4 集成测试类（17 个 `*MySqlIntegrationTest` + `CoreDatabaseIntegrationTest` + `PauseBaselineMigrationUpgradeTest`）共 93 个本机跳过用例；前端 Vitest 6 文件 / 43 用例；Playwright 7 spec / 25 用例（干净 Compose 栈 25 passed / 3.3m） | `backend/src/test`、`frontend/tests`、`frontend/e2e`、`docs/testing.md` |
| 前端实现 | 实际布局 `DesktopLayout`/`MobileLayout`；组件为 `StatusPill`、`WorkOrderTimeline`、`SourceEventsPanel`、`SourceDedupQueue`、`PermitHistory`、`RepairHistory`、`ReservationHistory`、`AcceptanceHistory`、`SupervisorActions`、`AgentAdviceCard`、`EChart` 等；错误码映射在 `utils/labels.ts`（不是 `error-messages.ts`）；备件页待退库任务已实现 | `frontend/src` |
| 可观测性 | Prometheus 9 条告警规则；Grafana Overview 13 面板 / AI Diagnostics 11 面板；Alertmanager record-only | `observability/` |
| 语料与许可 | 11 份文档（9 入索引 + 2 留出）、23 父块、67 子块、23 条 allowlist、manifest 21 条、`index_version=31d9cbd…` | `agent/data/build_report.json`、`docs/licenses/manifest.jsonl`、`agent/corpus/corpus_registry.json` |

## 2. 文档治理动作

### 归档 / 拆分

- 已完成会话认证实施方案从 `docs/plans/session-auth-refactor-plan.md` 移入 `docs/archive/plans/session-auth-refactor-plan-2026-12-26.md`，文首补充归档说明并更新 `docs/session-auth-design.md` 引用；删除空的 `docs/plans/` 目录。
- `docs/industrial-iot.md` 文末“实施记录（2026-12-23）”拆出并归档为 `docs/archive/reports/industrial-iot-implementation-history-2026-12-23.md`；现行文档只保留当前接口/验收入口，并标注 41 operations / 413 tests 属历史快照。
- 归档 README 增加“已完成方案 → `docs/archive/plans/`”规则与本轮三份归档索引。

### 修改 / 合并 / 删除过期表述

- `docs/design.md`：AI 边界补充现行实现声明与未来 `agent_review` 区分；修正 SQLite 表名 `rag_parent_chunk`/`rag_child_chunk`；删除与 §7/§10 重复且错误的“整栈 ≤2GB”表述，统一为 Compose `limits.memory` 合计 2560 MB；修正部署章节失效引用、E2E 过时场景数与历史计数注记。
- `docs/permissions.md`：权限矩阵中附件、转单、更正、通知、报表、设备履历、AI 复核/重开逐行标注“后续未实现/后续设计”；“文档安全基线”改为“安全基线”；修正数据范围与测试章节未来能力口径。
- `docs/api.md`：multipart 附件流程与 §4.7 未来投影块标注“后续未实现”；同步 AI 状态日期为 2026-12-26；移除审计留痕中的“通知已实现”歧义。
- `docs/frontend-design.md` / `docs/frontend-pages.md`：按实际代码重写组件清单与目录说明（布局、composables、错误映射 `utils/labels.ts`），修正 §7.1 标题层级和 `§9` 失效引用；备件页待退库任务由“扩展位”改为已实现；标注 §2.1/§2.2 已实施、§2.3 后续；修正“上下文档”错字。
- `docs/domain-model.md` / `docs/domain-enums.md`：补回 §1“领域枚举”指向页（修复章节编号从 2 开始及交叉引用失效）；转单/附件/SLA 枚举与未来状态标注实现状态。
- `docs/testing.md`：修正 19 个 MySQL 集成测试类的构成（17 + 2）；补充文档工具链命令与质量门；同步 `tooling/docs` 检查入口。
- `docs/contracts/phase1-decisions.md`：保留冻结决策原文并补充历史口径说明（JWT/36 operations/20 幂等写为第一阶段历史基线，现行以 44 operations/23 CSRF/21 幂等写为准）。
- `docs/architecture.md`、`docs/industrial-iot.md`、`docs/observability.md`、`docs/data-license.md`、`docs/ai-assistant.md`、`README.md`、`AGENTS.md`：同步代码地图（`agent/app/config.py`、`frontend/layouts`、`composables`、`scripts`、`tooling/docs`）、当前边界、状态日期与工具命令。
- 修复归档文档因目录迁移产生的失效相对链接（原平面目录 → `../../` 现行文档 / `../reports/` 报告 / 仓库根路径）。

### 新增

- 新增 `tooling/docs/build-index.mjs`（从 `.scratch` 草稿工具提升为可复现工具的 `docs/INDEX.md` 生成器，修复默认摘要 28 表/章节来源）与 `tooling/docs/check-links.mjs`（检查 README、AGENTS 及 `docs/` 全量 Markdown 相对链接，含归档目录）。
- 新增本审计报告，登记于 `docs/archive/README.md`。

## 3. 校验结果

- `node tooling/docs/build-index.mjs`：重建 `docs/INDEX.md`（44 个文档文件；INDEX 由生成器统一维护）。
- `node tooling/docs/check-links.mjs`：相对链接检查通过（398 条链接 / 47 个文件，0 broken）。
- `node tooling/context-check/check.mjs`：13 个工单 Context Pack 与 `docs/INDEX.md` 标题锚点校验通过。
- `node tooling/contract-check/check.mjs`：通过（44 operations / 23 CSRF writes / 21 idempotent writes / 4 role projections / 27 error codes）。
- `node --test tooling/docs/tools.test.mjs`：2/2 通过（人工摘要保留、CRLF 归一、连续生成稳定、任意工作目录定位根目录、空扫描失败）。
- `redocly lint openapi/equipops-v1.yaml`：有效；保留既有 warning `TelemetryAlarmPush` 未使用组件（WebSocket 推送帧 schema，不在 HTTP paths 中）。

## 4. 遗留说明（未在文档治理中改动代码）

- `backend/src/test` 仍有 39 个测试文件、41 处 `JWT_SECRET` Spring 测试属性占位；`backend/src/main` 已无 JWT 类/配置引用，这些属性不参与运行时绑定。是否清理归入后续测试代码整理，不影响现行文档的运行时口径。
- `docs/design.md` 中 v14 的未来能力（附件/转单/通知/SLA/复核队列等）与 `docs/operations-rules.md` 保留为后续设计，不作为现状；其中复核相关内容已加块级边界说明。
- `docs/contracts/phase1-decisions.md` 等冻结文件保留当时审计记录与计数，文首已声明历史口径；引用现状须以现行文档与 OpenAPI 为准。

## 5. GPT 复审修复（2026-12-26）

- **B1 阻塞**：`docs/api.md` 保留 `<!-- index:skip -->` 历史兼容锚点 `### 2. 登录与 JWT（本地登录 + 自签 JWT）`，正文指向现行会话认证；`.scratch/equipops-java-reduction/issues/05-shared-production.md` 恢复 HEAD 版本，不提交 `.scratch` 修改，排除该目录后 Context Pack 校验仍通过。
- **S1/S2 索引工具与过期摘要**：`build-index.mjs` 改为按未转义且不在行内代码跨度内的 `|` 解析表格，支持嵌套反引号锚点、归一并保留 CRLF 旧 INDEX 摘要、连续生成字节稳定；修正 5 条过期摘要与 2 条手工摘要，并新增 `tooling/docs/tools.test.mjs` 回归测试。
- **S3 归档章节引用**：归档报告中 8 处指向现行 testing/deployment/ai-assistant 旧章节的引用改为对应日期的归档设计文档章节。
- **S4 部署配置**：`deployment.md` §4 区分应用默认值、Compose 默认值与 `.env` 实际透传项，补充生产必须显式配置非 demo profile、Secure 与 `__Host-` Cookie、Compose 未透传会话调参以及空值回退默认的行为。
- **S5–S7/S9 事实修正**：修正剩余“当前 JWT”和登录状态码表述；前端版权固定提示改为待补措施；补充设备履历/备件更换汇总未实现边界；按源码修正工单列表筛选/列、限流静态提示、模拟告警入口、运维分析角色与 B 组 H01–H10/H11–H20 说明。
- **S8 可复现命令**：`testing.md` §3 用 `Push-Location/Pop-Location` 隔离目录并从仓库根执行；`deployment.md` §6 增加 18080 E2E 转发与 `WS_ALLOWED_ORIGINS` 配置要求。
- **L1–L3**：`check-links.mjs` 基于脚本位置定位仓库根并拒绝空扫描；OpenAPI 简介纳入只读 AI；修正前端路由守卫与 `scripts/check-openapi` 职责描述。
- **提交边界**：工作区中的会话认证实现、Flyway V12、OpenAPI 与测试必须先于或随本批文档作为同一发布单元提交；若仅提交文档，HEAD `73b0edc` 仍是 43 operations 与 JWT 旧实现，文档与代码不一致。