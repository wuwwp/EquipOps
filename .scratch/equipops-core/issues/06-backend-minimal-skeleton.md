# 06: 后端最小工程骨架

**What to build:** 一个可构建、可启动的最小 Java 后端工程骨架，不包含任何业务接口：Maven Wrapper、Java 21 + Spring Boot 4.2.1、Flyway 依赖与迁移入口、Testcontainers MySQL 集成测试基线（`org.testcontainers:testcontainers-mysql:2.0.5`）、环境变量配置映射、可注入时钟、`trace_id` 生成与日志贯穿、JSON 时间/十进制字符串基础约定，以及按技术栈核对报告固定的依赖（含 `mybatis-plus-spring-boot4-starter:3.5.19`）。作为后续所有切片的运行基础。

**Blocked by:** None (can start immediately)

**Status:** resolved

- [x] Maven Wrapper 能执行构建与测试，固定依赖版本与技术栈核对报告一致
- [x] Spring Boot 应用可在本地配置下启动，环境变量配置映射与 `.env.example` 对齐
- [x] Flyway 已接入，Testcontainers MySQL 集成测试基线可运行并验证数据库连接与迁移入口
- [x] 每个请求生成/透传 `trace_id`，错误日志与基础响应骨架包含 `trace_id`
- [x] 统一 `Clock` 注入可用，测试可注入固定时钟
- [x] 工程不包含任何业务接口；Docker 镜像 digest、Python/Docker 运行时实测留待后续放行门记录

## Decision

- 本单工程骨架已落地并作为后续切片基础：Maven Wrapper、Spring Boot 4.2.1、Flyway、Testcontainers MySQL 基线、`Clock` 注入、`trace_id`、配置映射与 `.env.example` 对齐。
- `mybatis-plus-spring-boot4-starter:3.5.19` 依赖已按技术栈固定；实际持久化实现采用 Spring `JdbcTemplate`（未调用 MyBatis-Plus API），已在 README/design 中注明。
- “工程不包含任何业务接口”仅针对 #06 切片时点；#11 起后续工单已新增 36 个业务接口并通过 #25 验收。Docker 镜像 digest、Python/Docker 运行时实测按放行门记录留待后续。
