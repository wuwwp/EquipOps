# 09: OpenAPI 3.1 契约冻结与契约校验基线

**What to build:** 第一阶段唯一机器契约 OpenAPI 3.1：覆盖核心闭环 36 个路径操作（登录 2、目录只读 5、建单/告警/裁决 5、工单读与命令 15、备件 8、审计 1），包含 `bearerAuth` 与 `alarmKey` 安全方案、`Idempotency-Key` 请求头、分页默认值与上限、统一错误体与第一阶段错误码、全部枚举、时间与十进制字符串约定、安全许可/验收/备件等请求 schema、按 #5 冻结的角色投影 DTO；排除所有后置接口。交付契约 lint 与实现路由/契约一致性校验入口，作为门一前置资产。

**Blocked by:** #5 决定第一阶段工单投影 DTO 字段集合; #6 后端最小工程骨架

**Status:** resolved

## Decision

已发布 `openapi/equipops-v1.yaml`（36 路径操作、四角色投影 anyOf 变体、20 个幂等写接口、22 个第一阶段错误码）、Redocly lint 配置与 `scripts/check-openapi` 入口、`ContractRouteChecker` 与 `OpenApiContractConsistencyTest`；Redocly lint、结构检查与路由一致性测试通过（32 个后端测试，失败 0、跳过 3 个 Docker 相关测试），未实现任何业务接口。

- [x] OpenAPI 3.1 文件通过 schema 校验与 lint，版本声明为 3.1
- [x] 第一阶段 36 个路径操作齐全，路径、方法、状态码、请求/响应 schema、枚举与默认值与 `api.md` 一致
- [x] 后置接口（附件、转单、通知、AI 助手/复核、报表、更正、设备履历）不出现在契约中
- [x] 工单列表/详情与子资源的角色投影 schema 按 #5 决策表达，未定义字段不下发
- [x] 提供可运行的实现路由/契约一致性校验入口，检测到实现与契约漂移时失败
- [x] 不实现业务接口
