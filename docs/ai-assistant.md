# 只读 AI 辅助诊断（现行实现）

> 状态：2026-12-27 按代码核对（v10 复审修复后）。第三阶段已落地“只读 AI 诊断 + 检索 + 生成前充分性裁判 + 生成端降级 + 备件建议”；不含 `agent_review` 复核队列、通知、工单重开或任何写操作。
> **P0 修复与 P3–P5 权限收口（已完成，2026-12-26）**：`getRun` 已补发起人 `requested_by` 全文资格、`causes`/`steps` 从 `agent_run.output` JSON 读取、`advise` 旧键回放绑定原运行与当前快照（不一致返回 409 `INVALID_TRANSITION`），由 `AgentAdviceServiceTest` 单元测试覆盖；真实 MySQL 集成测试 `AgentAdviceMySqlIntegrationTest` 覆盖相似历史过滤与预算一致性、Python 请求、`context_summary` 与 `agent_run` 三视图精确字段白名单。P4 起 AI 发起/收尾受派判断复用 `WorkOrderAccessPolicy.isAssignedTo`；P5 将无查看资格（发起与 `getRun`）改用 `AgentErrors.outOfScope()`（外部仍 404 `NOT_FOUND`“资源不存在”，内部标记 `OUT_OF_SCOPE` 供拒绝日志使用），原运行缺失等普通 404 保持 `NOT_FOUND`。P5 当时 VM 全量 716 用例/77 测试类；v10 精简重构（WP1–WP5）及复审修复后当前基线为 **801 用例 / 91 测试类**（见 [testing.md](testing.md)）；Python Agent 61 单测通过；拒绝指标未启用（后置独立验收）。
> 配套：[系统架构](architecture.md)、[API 契约](api.md) §4.5/§5、[充分性裁判](ai-sufficiency-judge.md)、[AI 评测](ai-evaluation.md)、[数据与许可](data-license.md)、[可观测性](observability.md)。
> v14 全量设计与评审记录已归档：[archive/design/ai-assistant-mvp-design-v14-2026-12-23.md](archive/design/ai-assistant-mvp-design-v14-2026-12-23.md)。

## 1. 边界与入口

- 仅当前被指派维修工且工单为 `in_progress` 时可调用 `POST /api/work-orders/{id}/advice`；请求体可为空或 `{ "query": "≤500 字补充说明" }`，要求 `Idempotency-Key`。
- 结果按 `agent_run` 持久化：`GET /api/agent-runs/{id}` 对维修主管返回 `audit` 投影；对维修工仅当本人是发起人（`requested_by`）、仍为当前受指派、`in_progress` 且快照一致时返回 `full`，非发起人即使当前受指派或发起人暂停/完成/快照不一致但仍有工单查看资格时返回 `summary`，失去查看资格/不可见返回 404；操作工、备件员 403。
- AI 全程只读：不修改工单、安全许可、备件库存或告警状态；前端 `AgentAdviceCard.vue` 展示固定免责声明、引用纯文本原文与重试入口。
- `review_required` 仅作为“需人工复核”的界面提示，不创建复核任务；当前没有 `agent_review` 表与主管复核队列。

## 2. 组件与链路

```text
前端 AgentAdviceCard
  -> Java AgentAdviceService（权限/幂等/快照/预算/审计）
  -> Python FastAPI POST /advise（X-Internal-Token）
       1. 本地 SQLite 父子块检索（BM25/领域 tokenizer，无外部 embedding）
       2. top-1 阈值初筛 + prompt 预算裁剪 + allowlist 门禁
       3. 充分性裁判 LLM（仅 sufficient 进入生成）
       4. 生成 LLM（JSON Object + Pydantic 严格校验；异常按条件降级一次）
       5. 引用/摘录/危险词/备件 code 校验
  -> Java AgentOutputValidator（allowlist 与摘录二次校验、危险词过滤、字段裁剪）
  -> MySQL agent_run + audit_log
```

Java 侧关键约束：

- **快照**：捕获工单状态、当前周期、安全许可版本、最新遥测与相似已完成工单；Python 返回后再次复核快照，若工单状态/周期/许可版本已变化，首次响应与落库标记 `snapshot_stale=true`、`display_reason=STALE_SNAPSHOT`、`review_required=true`、正文数组清空，不把过期建议当作当前有效结论。
- **幂等与预算**：与全局一致，5 分钟租约；端到端预算 `ADVICE_TOTAL_BUDGET_MS`（默认 90000ms），收尾预留 `JAVA_FINISH_RESERVE_MS`（默认 10000ms）；超时返回受控失败并写审计。已完成请求的旧键回放须绑定原 `agent_run` 并核对原 `snapshot_stale=false` 与当前快照；不一致、原记录缺失或无法确认时返回 409 `INVALID_TRANSITION`（不返回正文、无成功回放头、不重调模型），保留原 completed 记录；超过 24 小时按新请求处理。相似历史按发起人过滤，最多 5 条，预算裁剪 3/1/0 后与 `context_summary` 一致。
- **脱敏**：对补充说明中的手机号、身份证号、邮箱、详细门牌等做规则脱敏，返回 `input_redacted` / `redacted_fields`；当前未实现“发送前可选脱敏增强/输入防泄漏第三层”，保持 `input_redaction` 相关配置默认关闭。
- **许可**：Python 调用模型前检查 `allowlist.json`（索引版本、块元数据、许可标签）；Java 收到响应后再次校验引用的 `chunk_id/doc_id/text_hash/file_hash/license_*` 与摘录子串，失败按 `LICENSE_VALIDATION_FAILED` 或 `OUTPUT_UNVERIFIED` 降级。

## 3. 模型与运行配置

| 角色 | 主模型 | 异常降级 | 触发降级的条件 | 失败策略 |
|---|---|---|---|---|
| 生成 | `LLM_MODEL`（推荐/线上 `qwen3.8-flash`，无代码默认值） | `LLM_GENERATION_FALLBACK_MODEL`（`qwen3.7-flash`，留空关闭） | timeout / connection / 429 / 5xx（仅一次） | schema/引用/危险词校验失败不降级，受控失败 |
| 充分性裁判 | `LLM_JUDGE_MODEL`（默认 `qwen3.8-flash`，留空关闭裁判） | `LLM_JUDGE_FALLBACK_MODEL`（`qwen3.7-flash`） | timeout / connection / 429 / 5xx（仅一次） | JSON/schema/quote 校验失败按 `JUDGE_INVALID` fail-closed，不降级、不进入生成 |

- 默认关闭 thinking/reasoning（`LLM_GENERATION_ENABLE_THINKING=false`、`LLM_JUDGE_ENABLE_THINKING=false`），避免推理 token 影响时延与结构化输出。
- 超时：`LLM_TIMEOUT_SECONDS`（兼容项，默认 30s）；`LLM_GENERATION_TIMEOUT_SECONDS`（线上 45s）；`LLM_JUDGE_TIMEOUT_SECONDS`（线上 30s）；`LLM_MAX_CONCURRENCY=2`。
- 预算参数：`MAX_INPUT_TOKENS=6000`、上下文窗口 8000、输出预留 1200、安全余量 300、`trim_threshold_ratio=0.8`；最多 5 个外部父块、5 个本地摘录、输出 4000 字符。
- 配置集中在 `.env.example` 与 `compose.yaml`；真实密钥只在 VM `.env`，不入库不提交。

## 4. 检索与许可数据

- 语料：11 份文档（2 份 AWS MIT-0 外部文档 + 7 份自编 SOP + 2 份留出不建索引文档），共 23 父块、67 子块；索引 SQLite 位于命名卷 `equipops-rag-data`。
- 表结构：`rag_document`、`rag_parent_chunk`、`rag_child_chunk`、`rag_child_fts`（FTS5/BM25）、`rag_index_meta`；建库入口 `agent/app/build_index.py`，产物 `rag.sqlite3` 与 `allowlist.json`。
- 外部文档只以 allowlist 中 `license_status=confirmed` 且 `license_tag=external_ok` 的父块进入模型；2 份留出 SOP 登记在语料清单但不建索引，不参与线上检索；`docs/licenses/manifest.jsonl` 记录 21 条来源条目（12 条 AWS 原始清单、7 条合成、2 条留出）。
- 输出中的 `citations` 提供 `doc_id/title/page/section/chunk_id/text_hash/file_hash/license_status/license_tag/excerpt/excerpt_hash`；`local_excerpts` 在模型失败或输出被过滤时保留本地可读摘录。

## 5. 输出与降级语义

`AgentAdviceResponse` 公开字段：

- 顶部：`agent_run_id`、`status`、`evidence_label`（`sufficient|limited|manual_review_required|no_evidence`）、`evidence_conflict`、`display_reason`、`input_redacted`、`redacted_fields`、`snapshot_stale`、`review_required`。
- 内容：`causes[{text,citation_ids}]`、`steps[{text,citation_ids}]`、`part_suggestions[{part_code,quantity,note,citation_ids}]`、`citations[]`、`local_excerpts[]`、`context_summary{work_order,telemetry,similar_work_orders}`。
- `part_suggestions` 只能引用请求附带的固定备件目录中的 `part_code`；仅展示建议，不创建预占或写库存。
- `display_reason` 使用数据库 check 约束的 9 个固定值（`OK`、`REVIEW_REQUIRED`、`NO_EVIDENCE`、`EVIDENCE_CONFLICT`、`MODEL_NOT_CONFIGURED`、`MODEL_FAILED`、`SERVICE_UNAVAILABLE`、`VALIDATION_FAILED`、`STALE_SNAPSHOT`）；`JUDGE_INVALID` 等属 `error_code`，对外映射为 `MODEL_FAILED`，前端不展示原始 `error_code`。
- 失败也落 `agent_run` 审计：常见错误码包括 `MODEL_TIMEOUT`、`MODEL_RATE_LIMITED`、`MODEL_5XX`、`MODEL_BAD_REQUEST`、`MODEL_UNPARSEABLE`、`MODEL_OUTPUT_UNSAFE`、`LICENSE_ALLOWLIST_GATE_FAILED`、`LICENSE_VALIDATION_FAILED`、`OUTPUT_UNVERIFIED`、`CONTEXT_OVERFLOW`、`JUDGE_INVALID`、`PYTHON_TIMEOUT`、`PYTHON_UNAVAILABLE`。
- 安全过滤：Python 与 Java 双端维护危险操作模式（带电拆装/作业、强制启停、绕过安全许可、拆安全联锁等），并放过否定/后果语境；命中后丢弃全部 AI 建议、保留 `local_excerpts` 并记录审计。

## 6. 数据表与审计

- MySQL 仅 `agent_run`（V10 建表，V11 增 `sufficiency_judge json`）：记录 actor/work_order、snapshot hash、status/evidence/display_reason、review_required、input_redacted/redacted_fields、temperature、model、prompt/citation/output/response hash、usage/attempt/stage timings、trimmed sections、sent chunks/citations/local excerpts/part_suggestions/context_summary、sufficiency_judge、error_code 与时间戳。
- `audit_log` 写 `agent.advice_generated` 事件（actor、`agent_run`、工单、状态/展示原因/skip/快照/响应哈希/脱敏摘要等），含 trace_id；`sufficiency_judge` 仅 `GET /api/agent-runs/{id}` 审计视图返回，不进入公开诊断响应。`causes`/`steps` 存于 `agent_run.output` JSON，`GET` 必须从该 JSON 读取。
- 无 `agent_review`、`agent_review_history`、`notification` 表；v14 中相关复核/通知设计属于后续阶段。

## 7. 前端呈现

- `frontend/src/components/AgentAdviceCard.vue` 嵌入桌面工单详情和移动端维修工详情，仅当前被指派且 `in_progress` 可见。
- 支持补充说明输入（≤500 字）、幂等键提交/重试、请求编号展示、`display_reason` 固定文案、`snapshot_stale`/复核/降级提示、上下文信息、AI 建议与本地摘录双栏、引用展开纯文本原文、备件建议只读展示。
- 前端请求超时单独放宽至 140 秒（高于后端 90 秒总预算），409/429/5xx 显示可理解错误并保留重试入口；网络异常保留请求编号。

## 8. 可观测性与验证

- 指标（与 `docs/observability.md` §3.3 和 `agent/app/observability.py` 一致）：`equipops_agent_advice_runs_total{status,evidence_label}`、`equipops_agent_model_calls_total{purpose,model,role,outcome}`、`equipops_agent_stage_duration_seconds{stage}`、`equipops_agent_judge_results_total{verdict,valid,fallback_used}`、`equipops_agent_http_request_duration_seconds{method,endpoint}`、`equipops_agent_index_ready`、`equipops_agent_allowlist_ready` 等；Grafana AI Diagnostics 看板 11 面板；告警规则含失败率、P95、降级占比、`JUDGE_INVALID`、索引未就绪。
- 测试：Python 61 单测（含充分性裁判、生成降级、语义/结构校验、可观测性、评测计分）；后端 `Agent*` 单测/集成覆盖输出校验、脱敏、降级、落库/审计、相似历史与预算一致性，`AgentAdviceServiceTest` 覆盖其他维修工、报修人非受派等发起前置条件，`AgentAdviceMySqlIntegrationTest` 覆盖 `agent_run` 三视图投影与跨用户读取越界。`POST /api/work-orders/{id}/advice` 与 `GET /api/agent-runs/{id}` 已纳入 `AuthorizationMatrixFixture`，由 `PermissionGateHttpIntegrationTest` 覆盖 41 个 operation × 4 角色权限矩阵；`AuthzDenialHttpIntegrationTest` 覆盖越界 404 脱敏日志与普通 404 不记日志。Playwright 覆盖维修工真实 AI 诊断卡与失败展示。
- 评测基线与复跑方法见 [ai-evaluation.md](ai-evaluation.md)；充分性裁判口径见 [ai-sufficiency-judge.md](ai-sufficiency-judge.md)。

## 9. 当前边界

- 只读诊断，不自动执行维修、不创建工单/备件预占、不修改状态。
- 无向量检索/外部知识访问；检索仅本地 BM25 父子块。
- 无多轮会话、无历史会话记忆；每次诊断独立。
- 复核队列、人工裁决流转、通知、重开、输入脱敏增强与生产租户隔离均为后续阶段。