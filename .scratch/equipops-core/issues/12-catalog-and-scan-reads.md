# 12: 设备目录、扫码与选人只读接口

**What to build:** 第一阶段只读目录切片：`GET /api/scan/{token}`、`GET /api/equipment`、`GET /api/equipment/{id}`、`GET /api/fault-types`、`GET /api/users?role=technician`。覆盖二维码解析（无效/撤销 token 返回 404）、设备基础信息与当前活跃停机/开放工单摘要、按角色与数据范围过滤设备列表、故障类型仅返回启用项且不含 aliases、维修工列表仅支持 `?role=technician`（缺省或非法值 400 `VALIDATION_ERROR`）。

**Blocked by:** #11 登录/JWT/权限基础

**Status:** ready-for-agent

- [ ] 五个只读接口按 OpenAPI 3.1 契约返回，角色/数据范围过滤生效
- [ ] 无效或已撤销二维码返回 404；换码后旧 token 404
- [ ] `GET /api/fault-types` 仅返回启用标准故障类型字段（不含 aliases）
- [ ] `GET /api/users` 缺省或非 `technician` 参数返回 400 `VALIDATION_ERROR`；仅返回启用维修工字段
- [ ] 未登录 401、非主管访问 `/api/users` 403、越界设备 404 的测试通过
- [ ] 本切片不提供任何写接口
