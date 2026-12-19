# 05: 决定第一阶段工单投影 DTO 字段集合

**What to build:** 冻结第一阶段 `GET /api/work-orders`、`GET /api/work-orders/{id}` 及子资源（安全许可、备件预占等）的逐角色字段投影集合：维修主管、操作工、维修工、备件员各能看到哪些字段块与子字段。明确第一阶段不包含附件、AI 运行/复核、通知摘要、转单记录、审计原文等后置块，并定义无数据范围/越权时的 404 口径。不擅自替用户决定字段集合。

**Blocked by:** None (can start immediately)

**Status:** resolved

## Decision

冻结四角色基础块/子块投影、第一阶段排除字段与 401/403/404 口径；详见 `docs/contracts/phase1-decisions.md` §5。

- [x] 冻结角色 × 字段块/字段矩阵，覆盖工单详情与列表、安全许可子资源、预占子资源
- [x] 明确第一阶段明确不下发的字段/块
- [x] 明确越权与不存在均返回 404 的边界及角色级 403 场景
- [x] 结论可直接用于 OpenAPI 3.1 DTO schema 与投影测试
