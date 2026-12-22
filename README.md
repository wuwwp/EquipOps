# EquipOps · 设备故障应急台

> 面向中小制造工厂的设备运维与故障应急平台。
>
> **状态：第一阶段 Java 后端核心闭环已完成并验收通过（#01~#25，最新提交见 git 历史）。** 已落地 Maven Wrapper、Spring Boot 4.2.1、MySQL 8.4/Flyway 24 张核心表（V1 核心表 + V2 幂等作用域 ASCII 二进制排序规则迁移 + V3 第二轮审计修复：暂停发料基线、库存累计列 `DECIMAL(20,2)` 扩容与错误码 27 + V4 第三轮审计：按审计证据重建暂停基线 + V5 状态历史非负清理与约束 + V6 旧版未来/负区间停机校正）、36 个 OpenAPI operation（20 个幂等写接口，安全许可输入枚举拆分为阻断项/审批项两组）、四角色权限与工单投影、审计查询及哈希/契约校验；367 个自动化测试（本机 Windows 287 通过 / 0 failures / 0 errors / 80 个真实 MySQL 集成用例因无 Docker 跳过；验收方在本地 D 盘 Ubuntu VM 用 `git archive b33b0be` 未改写快照 + Docker 29.9.2 + 原版 Testcontainers + `mysql:8.4`（MySQL 8.4.13）全量复测 `367/0/0/0`、61 个测试类、0 skipped：16 个真实 MySQL 类 80 用例全部通过，18 个内存 HTTP/过滤测试类 157 用例与 27 个其他单元/契约类 130 用例同批通过；另 6 个 OpenAPI strict 测试本机通过）。第一轮独立审计硬化已关闭 10 项问题（严格 JSON、媒体类型前置协商、claim 前静态校验、占位/清理锁错误有界重试、幂等键大小写敏感），第二轮独立审计已关闭 11 项（F-01～F-11）并冻结 R-01/R-02/R-03：暂停发料基线、设备状态只按活跃停机关联的 `in_progress` 工单重算、全部写路径锁后取时与 `min(occurred_at, now)`、预占操作并发快照冲突、取消仅锁预占行、库存累计上限 409 `STOCK_LIMIT_EXCEEDED`、审计预占字段 `reservation_*`、许可检查项静态校验、4 个无 body 接口严格空体、共享整事务 1213/1205 重试及真实 MySQL 跨表回滚故障注入；第三轮独立审计 11 项（P1-01～P3-02）已修复并提交 `e87185e`，验收方已在真实 MySQL 8.4.13 复测通过（合并解析全部 `Accept` 头与 RFC 9110 优先级、整事务重试复用首次预占快照、V4 审计证据重建暂停基线、取消全锁后统一取时、状态历史非负约束与 V5 清理、事件窗口锁后复核、V6 未来停机升级、验收未关联停机不重算设备状态、安全许可 claim 前完整性与已决项重复审批预检、无 body 接口非空字节统一 400、预占累计上限判定顺序与合法测试夹具）；第四轮独立审计 9 项（P1-01～P3-02）已修复并提交 `e53b7e6`（当前 git 历史：媒体过滤改用应用相对 `RequestPath` + `PathPattern` 兼容非根 context-path 与合法编码路径段、逐头严格解析 `Accept` 并显式确保成功响应 `application/json`、四个无 body 接口在过滤器按原始流前置判空、首次预占快照前移到静态校验后与 claim 前、事件窗口在设备→工单全部行锁后用最终时间复核、许可确认 claim 前等级校验仅限本人受派工单、V4 审计 ID 严格 JSON 整数校验后保守回退、V6 结束时间校正与许可预检测试矩阵补齐）。第四轮修复关闭确认发现的 4 项 P2、3 项 P3 已修复并提交 `b33b0be`（Accept 原始语法严格校验与 PUT 路由 18/18 OpenAPI 校验、预占缺失快照与幂等冲突优先级、无 body 零字节屏蔽 Content-Type、唯一键冲突分支单套时间、V4 重复发料测试区分度）；验收记录见 [第一阶段验收报告](.scratch/equipops-core/phase1-core-loop-acceptance-report.md)（第三轮复测见 §14，第四轮复测见 §15，关闭确认修复与证据分类更正见 §16，最终关闭确认见 §17）；第五轮独立只读关闭确认已通过（第四轮 9/9、第三轮 11/11 关闭，无新增 P0～P3），四轮审计闭环完成，可推送/归档。`docs/` 下 v14 文档仍是全量产品设计基线（含前端、Python Agent、附件/转单/通知/SLA/报表等后置内容），第一阶段实际范围与后置项见 [架构研究](docs/research/core-architecture.md) §1。

### v14 变更摘要

- **复核收尾（4 项部分关闭补齐）**：P1-04 补 CSRF 结论（一期 `Authorization: Bearer` JWT、无 Cookie/Session，未来引入 Cookie 必须启用 CSRF token）与反向代理信任策略（Java 仅经 Nginx 访问、Nginx 覆盖而非追加 `X-Forwarded-*`、Spring 仅信任内网代理、限流不依赖可伪造头）；P1-11 AI 输出逐项引用绑定（`citations[].citation_id`、`causes/steps` 每项 `{text, citation_ids[]}`、`part_suggestions` 每项带 `citation_ids[]`，缺引用/悬空 `citation_id` → `MODEL_UNPARSEABLE`）+ 危险操作词表审核（命中 → `MODEL_OUTPUT_UNSAFE`，丢弃全部 AI 建议、保留本地摘录）；P1-16 测试 §11 补齐提示词注入、网络分区/依赖不可用、模型漂移、依赖升级、长稳 5 类合并前门槛；P1-17 新增 `docs/licenses/manifest.jsonl`（12 份 AWS PDF 实测 SHA-256，MIT-0），`data-license.md` 修正合成 SOP/案例与法律条文为 `review_required（待补 manifest）` 且建库脚本强制校验 `confirmed` 绑定 manifest。

### v13 变更摘要

- **接受并落地**：`resolved_separate` 仅表示“非原工单故障/非重复”，不自动建单、不迁移来源事件（需重新报修）；验收附件改为“验收后上传”（验收接口不收附件）；统一接口模板/默认值（`{event_row_id}`、`/api/reservations/{id}/issue`、`GET /api/source-events`/`GET /api/transfers` 缺省 `pending`、`GET /api/users` 仅 `?role=technician`）；哈希/规范化冻结（64 位小写十六进制、十进制精确数字、UTF-8 无 BOM）；事件时间窗口 `[now-24h, now+5min]` 与 300 秒自动并入语义；`/advise` 增加 `X-Internal-Token` 服务认证；allowlist 发布协议（含 `title/page/section`、许可状态入 `index_version`、临时文件+fsync+原子 rename、Java 整份重载快照）；安全基线（密码/用户名规则、登录限流、CORS/安全头、Actuator 不对外、`ALARM_API_KEY` 轮换）；附件随机临时路径与五态对账；`workshop`/`air_compressor`/`fault_type` 外键与 `qr_token` 活跃唯一；请求严格校验；已发料视为已消耗（关单不自动退库）；当前主数据快照口径（非历史时点复原）；AI 复核 `latest_agent_run_id` 与 `reopen` 补证据；AI 输出 schema 与纯文本渲染；`work_order_no_seq` 与 JSON 数值约定；许可证据 manifest。
- **未做绝对化承诺**：输入防泄漏启发式仍为可选增强；检索片段中的 `local_only` 永不进模型路，但用户粘贴进自由文本的内容一期不保证拦截（前端提示 + 已声明接受风险）。
- **放行门（§9）**：OpenAPI 3.1 唯一机器契约、可执行 MySQL DDL/迁移、canonicalization + ≥20 组跨语言 golden vectors、BOM/锁文件/兼容性矩阵/镜像 digest、种子/金标/RAG 题/local_only 夹具/allowlist/hash vectors 交付格式与责任、部署与运行手册（探针/迁移回滚/备份恢复/日志保留/故障处置）、真实 2C4G 验证。
- **版本表述**：下述技术栈版本为**目标版本**（尚未经放行门验证），不再称“冻结栈”。

## 项目简介

EquipOps 面向中小制造工厂的设备维修与故障应急场景，覆盖“故障报修 / 模拟设备告警 → 工单 → 派工 → 安全许可 → 维修 / 备件 → 验收 → 关单 → 可靠性报表”的完整闭环。

Java 后端负责业务状态、备件、安全许可、SLA、权限与审计；Python AI 助手只提供只读的诊断建议，基于有许可的文档检索，给出引用和依据标签。AI 助手不改工单状态、不动库存、不控制设备。

## 计划能力

- **设备台账与二维码**：一机一档，扫码进入现场报修/验收页面。
- **工单状态机**：派单、接单、转单（未开工阶段）、开始维修、暂停（等备件）、恢复、返工、验收、关单、更正。
- **安全许可闸门**：上锁挂牌（LOTO）、能源隔离、资质、批准版作业指导书；结果为 `阻断(HOLD)` / `待审批(APPROVAL_REQUIRED)` / `放行(RELEASE)`；每次提交/审批保留新版本并逐项记录审批人。
- **备件管理**：预占、发料、补货、退库、释放；库存不能为负；并发发料条件校验；库存不变量。
- **SLA、通知与停机**：A/B/C 分级响应/解决时限，暂停停表，站内通知与升级记录，MTTR / 停机率 / 故障排行 / 备件消耗报表。
- **AI 诊断助手（只读）**：SQLite FTS5 本地检索手册/历史，带引用、依据标签；低依据转维修主管复核队列。
- **电脑端 + 手机 H5**：维修主管/备件员用电脑端；操作工/维修工用手机 H5。

## 架构（计划）

```mermaid
flowchart LR
    Operator[操作工 / 维修工 H5] --> Web[电脑端 / 手机 H5]
    Supervisor[维修主管 / 备件员] --> Web
    Simulator[告警模拟器] --> API[Java 后端<br/>Spring Boot 4.2.1]
    Web --> API
    API --> DB[(MySQL 8.4)]
    API --> Agent[Python AI 助手<br/>FastAPI + LangChain]
    Agent --> FTS[(SQLite FTS5<br/>本地知识索引)]
```

## 计划技术栈（目标版本）

| 层 | 技术栈（目标版本，待放行门验证） |
|---|---|
| Java 后端 | Java 21 LTS、Spring Boot 4.2.1、MyBatis-Plus 3.5.19（依赖已固定；第一阶段实际持久化实现使用 Spring `JdbcTemplate`，未调用 MyBatis-Plus API）、Spring Security 7.2.1（OAuth2 Resource Server / JWT）、MySQL 8.4 LTS、Flyway 12.11.0、springdoc-openapi 3.3.0 |
| 前端 | Vue 3.5.47、Vite 7.3.8、TypeScript、Element Plus 2.14.10（电脑端）、Vant 4.10.2（H5）、ECharts 6.1.0、Axios 1.22.0 |
| AI 助手 | Python 3.12、FastAPI 0.168.3、LangChain 1.7.0（单次编排）、Uvicorn 0.58.0、Pydantic 2.14.4、SQLite FTS5 / BM25 |
| 部署 | Docker Compose v5.8.1、Nginx、HTTPS；Actuator + Micrometer；基础镜像以 digest 固定 |

> 以上版本号均为**目标版本**：依赖可解析性、BOM/锁文件、兼容性矩阵与镜像 digest 尚未验证，须在 [docs/design.md](docs/design.md) §9 放行门完成后才可称冻结。精确版本（含 Tika 3.4.0、ZXing 3.5.4、Testcontainers 2.0.5 等）以 docs/design.md 与各专项文档为准。

## 目标目录结构（实现后）

```text
equipops/
├─ README.md
├─ LICENSE
├─ NOTICE
├─ .gitignore
├─ .env.example    # 环境变量占位模板（生产禁止项见文件注释）
├─ backend/        # Java 后端（Spring Boot）
├─ frontend/       # Vue 3 电脑端 + H5
├─ agent/          # Python AI 助手
├─ docs/           # 公开设计/架构/测试文档（历史审计在 docs/archive/pre-coding-audit.md）
├─ scripts/        # 种子数据 / 告警模拟 / 评测脚本
└─ tests/          # 金标工单 / E2E / RAG 评测夹具
```

## 文档

- [设计基线](docs/design.md)
- [领域数据模型](docs/domain-model.md)
- [API 契约](docs/api.md)
- [角色权限矩阵](docs/permissions.md)
- [SLA、通知与报表口径](docs/operations-rules.md)
- [测试设计](docs/testing.md)
- [数据与许可](docs/data-license.md)
- [外部编码前审计（原始副本，v13 修订依据）](docs/archive/pre-coding-audit.md)
- 文档地图与按需阅读协议：[docs/INDEX.md](docs/INDEX.md)、[docs/agents/progressive-disclosure.md](docs/agents/progressive-disclosure.md)

全部文档当前版本：v14（设计基线、领域数据模型、API 契约、角色权限矩阵、SLA/通知/报表口径、测试设计、数据与许可）。许可证据 manifest：`docs/licenses/manifest.jsonl`。

## 数据与许可

- 演示数据均为合成数据（模拟设备、告警、工单、备件）。
- 可引入有公开许可的文档并保留署名（如 MIT-0 样例、CC BY-SA 数据集）。
- 版权设备手册**不会**在本仓库重新分发。
- 第三方数据许可在适用时记录在 `NOTICE`（摘要）中；逐文件核验记录见许可证据 manifest `docs/licenses/manifest.jsonl`（AWS 12 份 PDF 已落盘并登记实测 SHA-256，不重新分发原文），规则见 [docs/data-license.md](docs/data-license.md)。

## 路线图

1. 设计基线：状态机、数据模型、API 契约、测试夹具、评测集。
1.5 编码前放行门（v13 建立，v14 沿用，[docs/design.md](docs/design.md) §9）：OpenAPI 3.1、可执行 DDL/迁移、canonicalization + golden vectors、锁文件/镜像 digest、夹具与运行手册、真实 2C4G 验证。
2. Java 后端（第一阶段核心闭环已完成：#01~#25 验收通过；SLA、通知、报表等后置）。
3. 前端：电脑端工作台与手机 H5。
4. AI 助手：本地 FTS 检索、带引用的建议、评测脚本。
5. 部署与加固：Docker Compose、Nginx/HTTPS、监控、负载/内存检查。

## 许可

MIT — 见 [LICENSE](LICENSE)。
