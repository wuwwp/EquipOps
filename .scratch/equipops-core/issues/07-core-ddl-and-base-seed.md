# 07: 核心 DDL 迁移与基础种子

**What to build:** 第一阶段核心数据库迁移与基础种子，覆盖 24 张核心表（按 #1 决策落地 `equipment_type`）：生成列（`work_order.active_dedup_key`、`qr_token.active_equipment_id`、`downtime.active_equipment_id`、`downtime_work_order.active_primary_downtime_id`、`spare_part.available_quantity`）、唯一/检查约束、外键与索引；SQL 关键字小写。幂等基础种子只建立车间、四角色账号（`DEMO_PASSWORD` 经 BCrypt）、设备（含 `CP-01-001` A 类与 `CP-01-002` C 类）、二维码、标准故障类型与备件目录；**不建立任何期初库存 `receive=3` 流水**（期初库存移到 #19 的备件补货工单）。不创建任何后置表。

**Blocked by:** #1 决定 equipment_type 建模方式; #6 后端最小工程骨架

**Status:** resolved

- [x] 空库执行迁移从零成功，重复校验迁移无漂移
- [x] 24 张核心表及生成列、唯一索引、检查约束、外键、索引全部落地；直接 SQL 违反检查约束/唯一索引被数据库拒绝
- [x] `work_order` 的 SLA 快照列保留（`sla_class` 可写，结果列默认 `pending`/空），不计算 SLA
- [x] 不创建附件、转单、更正、通知、Agent 相关表
- [x] 基础种子脚本可重复执行且幂等，包含车间、用户、设备、二维码、故障类型、备件目录，不写任何库存流水/期初库存
- [x] 不含任何业务 HTTP 接口

## Decision

- 真实 MySQL 8.4 Testcontainers 已在外部虚拟机验证通过，共 14 个：CoreDatabaseIntegrationTest 3、AuthMySqlIntegrationTest 4、CatalogMySqlIntegrationTest 3、IdempotencyMySqlIntegrationTest 4；本机无 Docker 跳过项不再列为未验证。
- 本单验收以切片时点为准：当时 24 张核心表落地、种子无业务接口且不写任何库存流水；后续 #11~#24 新增业务接口，#19 在 `DatabaseSeeder` 增加期初库存 `receive=3`（`SP-OIL-001`，由正常 `receive` 流水建立），此后以 #19 与 #25 验收结果为准。
- #25 外部 Linux VM + Docker + Testcontainers `mysql:8.4` 全量复测通过（239 tests，0 failures/errors/skipped），包含空库 Flyway 迁移、seed 幂等与 MySQL 约束验证。
