# EquipOps 文档体系与代码一致性复审（2026-12-27）

> 归档说明：本文记录 2026-12-27 v10 精简重构与复审修复（基线提交 `e2be47f`，分支 `refactor/wp1-mybatis-compat`）后的文档治理与代码一致性核对结果，仅作追溯，不作为现状依据；现行文档从 [docs/INDEX.md](../../INDEX.md) 进入。

## 1. 审计范围与基线事实

核对对象为现行 `docs/`、根目录 `README.md`、`AGENTS.md` 与 `docs/archive/README.md`，对照实际代码、迁移、OpenAPI、依赖与已留存验证记录：

- 迁移：`V0__skeleton_bootstrap` 至 `V13__safety_permit_validity`，共 28 张表；V13 为 `safety_permit` 增加可空 `valid_from`/`valid_until` 与成对 CHECK。
- 机器契约：OpenAPI 45 个 operation（20 读 + 25 写）；`contract-check` 为 45 operations / 23 Cookie 写操作 / 21 幂等写操作 / 38 权限码 / 41 业务权限 Handler / 27 错误码 / 4 角色投影。
- 后端依赖：`backend/pom.xml` 实际包含 MyBatis-Plus 3.5.19、Flyway 12.11.0、Testcontainers 2.0.5、Paho MQTT 1.2.5；未引入 Apache Tika / ZXing（属后续附件与条码能力）。
- 前端：Vue 3 + Vite + TypeScript；`frontend/tests` 45 用例（6 文件）；Playwright 7 spec / 25 用例。
- 验证基线：后端 801 用例 / 91 测试类（VM 真实 MySQL 801 tests、3 skipped 为已单独 3/3 通过的 WP1 探针；本机 697 executed / 104 skipped）；Python 61 OK；前端 Vitest 45 + build；Playwright v10 验收提交 `a97664e` 25 passed (2.7m)（`e2be47f` 未重跑 E2E）。

## 2. 修正的文档与代码不一致

- `docs/design.md`：更新文档性质为 OpenAPI/V1–V13；将“SLA 未实现”改为“精简 SLA 与 `GET /api/reports/sla` 已实现，其他 SLA 报表未实现”；同步许可可在 `accepted`/`returned`/`paused`/`in_progress` 重提审批、复工 `expected_pause_id` 与 `conditions_unchanged=true`、简化 SLA 计时与判定口径；清理“取消自动退库”旧描述；移除未引入的 Tika/ZXing 依赖表述并修正失效的部署 §10 引用。
- `docs/architecture.md`：修正 SLA 报表口径为“响应不扣暂停、修复扣全部暂停”。
- `docs/domain-enums.md`：将 SLA 扫描触发描述改为“未结束且已用时长严格超过目标时由每分钟扫描兜底置 `breached`”，与代码边界一致。
- `docs/domain-model.md`：修正告警建单“通知里的报修人”失效引用，说明通知当前未实现；补充 `accepted` 首次暂停新建周期 `pause_seconds=0` 的现行实现与已知低优先级偏差。
- `docs/api.md`、`docs/operations-rules.md`、`docs/permissions.md`、`docs/session-auth-design.md`：清理失效操作规则引用与“设计文档 §6.4”引用；补记 SLA 扫描单张工单异常隔离；权限角色与历史计数注记对齐现行 38 权限码 / 41 业务权限 Handler。
- `docs/contracts/phase1-decisions.md`：按现行实现同步 `work_order.paused` / `resumed` / `cancelled` 审计 after 字段与取消不自动退库、`pending_returns` 语义，其余冻结决策保持不变。
- `docs/frontend-design.md`、`docs/frontend-pages.md`、`docs/industrial-iot.md`：移除“SLA 展示/正式报表全部未实现”旧表述；补记继续维修确认弹窗（`expected_pause_id` + `conditions_unchanged=true`）、分析页 SLA 两张超时率卡与 4 项待接入、北京时间区间换算；对齐 E2E 基线为 `a97664e` 的 25 passed (2.7m)。
- `docs/testing.md`：测试表日期改 2026-12-27；前端单测 43 → 45；明确 Playwright 为 `a97664e` 验收结果、复审修复 `e2be47f` 未重跑 E2E 的口径；同步 SLA 扫描异常隔离测试说明。
- `docs/deployment.md`、`docs/observability.md`、`docs/ai-assistant.md`、`README.md`、`AGENTS.md`：补充 V13 成对 CHECK 表述；更新 E2E 结果提交与未重跑说明；AI 权限矩阵 40 → 41 个 operation；`README` 技术栈 Flyway 版本与脚本清单对齐；`AGENTS.md` 记录当前工作分支；补充 SLA 与最近验证口径。

## 3. 新增、删除、合并、拆分、归档结论

- **新增**：本审计记录（归档报告）与 `docs/archive/README.md` 映射条目。
- **修改**：上述现行文档与根目录 `README.md`、`AGENTS.md`。
- **归档**：本报告归档至 `docs/archive/reports/`，不作为现行事实来源。
- **删除 / 合并 / 拆分**：本次核对未发现空文档、重复现行文档或孤立文件；`docs/agents/domain.md` 等为 `AGENTS.md` 引用的通用协议模板，保留；`design.md`、`domain-model.md`、`api.md`、`INDEX.md` 被 Context Pack 与 `path#Heading` 锚点广泛引用，强行拆分/合并不符合当前治理规则，故不做形式性调整。

## 4. 校验记录

- `node tooling/docs/build-index.mjs`：重建 INDEX，覆盖 45 个文档；`node tooling/docs/check-links.mjs`：416 条相对链接跨 48 个文件通过。
- `node --test tooling/docs/tools.test.mjs`：2/2 通过；`node tooling/context-check/check.mjs`：`docs/INDEX.md` 649 个标题锚点、`AGENTS.md` 43 个标题锚点、13 个 Context Pack 通过。
- `node tooling/contract-check/check.mjs`：通过（45 operations、23 CSRF writes、21 idempotent writes、4 role projections、27 error codes）。
- 以上文档及契约校验均在本次修改后重新执行并通过；后端/前端功能测试沿用 `e2be47f` 已有结果（本次未改代码）。

## 5. 保留边界

- 权威清单中其余后续能力（附件、转单、更正、通知中心与 80% 提醒、MTTR/停机/故障排行/备件消耗/工作台快照报表、`agent_review`、真实 PLC/SCADA、生产 HTTPS/WSS 与 MQTT 认证、镜像 digest 固定）仍未实现，文档已明确标注。
- 复审遗留的低优先级代码观察项（如 MyBatis XML 可空参数 `jdbcType`、`accepted` 首次暂停 `pause_seconds=0`、契约字段级自动校验未补等）不在本次文档治理范围内，未改代码。