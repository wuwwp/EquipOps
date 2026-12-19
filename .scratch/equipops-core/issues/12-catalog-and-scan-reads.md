# 12: 设备目录、扫码与选人只读接口

**What to build:** 第一阶段只读目录切片：`GET /api/scan/{token}`、`GET /api/equipment`、`GET /api/equipment/{id}`、`GET /api/fault-types`、`GET /api/users?role=technician`。覆盖二维码解析（无效/撤销 token 返回 404）、设备基础信息与当前活跃停机/开放工单摘要、按角色与数据范围过滤设备列表、故障类型仅返回启用项且不含 aliases、维修工列表仅支持 `?role=technician`（缺省或非法值 400 `VALIDATION_ERROR`）。

**Blocked by:** #11 登录/JWT/权限基础

**Status:** resolved

## Decision

已实现五个只读接口：扫码解析（active token、活跃停机、开放工单摘要、无效/撤销 404）、设备分页列表（默认 1/20、上限 100、按 `created_at desc`）、设备档案、启用故障类型（不含 `aliases`）、主管专用启用维修工列表（非主管 403、非法 `role` 400）。设备台账/档案按 `docs/api.md` §4.1 与权限矩阵作为本厂公开设备基础信息对四个已登录角色可见，未按车间裁剪；未新增写接口。`./mvnw -B -ntp test` 79 个测试通过（失败 0、错误 0、跳过 10 个 Docker/MySQL 相关测试）；`scripts/check-openapi` 非严格路由一致性通过。

未验证项（无 Docker，测试被 `@Testcontainers(disabledWithoutDocker = true)` 跳过）：`CatalogMySqlIntegrationTest` 的 3 个真实 MySQL 测试（分页/详情/启用故障类型、启用维修工列表与权限、扫码活跃停机/开放工单/换码撤销），`AuthMySqlIntegrationTest` 的 4 个真实 MySQL 测试，以及 #07 的 `CoreDatabaseIntegrationTest` 3 个 MySQL 测试。

真实 MySQL 8.4 Testcontainers 已在外部虚拟机验证通过，共 14 个：CoreDatabaseIntegrationTest 3、AuthMySqlIntegrationTest 4、CatalogMySqlIntegrationTest 3、IdempotencyMySqlIntegrationTest 4；本机无 Docker 跳过项不再列为未验证。

- [x] 五个只读接口按 OpenAPI 3.1 契约返回，角色/数据范围过滤生效
- [x] 无效或已撤销二维码返回 404；换码后旧 token 404
- [x] `GET /api/fault-types` 仅返回启用标准故障类型字段（不含 aliases）
- [x] `GET /api/users` 缺省或非 `technician` 参数返回 400 `VALIDATION_ERROR`；仅返回启用维修工字段
- [x] 未登录 401、非主管访问 `/api/users` 403、越界设备 404 的测试通过
- [x] 本切片不提供任何写接口
