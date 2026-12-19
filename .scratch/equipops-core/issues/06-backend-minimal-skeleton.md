# 06: 后端最小工程骨架

**What to build:** 一个可构建、可启动的最小 Java 后端工程骨架，不包含任何业务接口：Maven Wrapper、Java 21 + Spring Boot 4.2.1、Flyway 依赖与迁移入口、Testcontainers MySQL 集成测试基线（`org.testcontainers:testcontainers-mysql:2.0.5`）、环境变量配置映射、可注入时钟、`trace_id` 生成与日志贯穿、JSON 时间/十进制字符串基础约定，以及按技术栈核对报告固定的依赖（含 `mybatis-plus-spring-boot4-starter:3.5.19`）。作为后续所有切片的运行基础。

**Blocked by:** None (can start immediately)

**Status:** ready-for-agent

- [ ] Maven Wrapper 能执行构建与测试，固定依赖版本与技术栈核对报告一致
- [ ] Spring Boot 应用可在本地配置下启动，环境变量配置映射与 `.env.example` 对齐
- [ ] Flyway 已接入，Testcontainers MySQL 集成测试基线可运行并验证数据库连接与迁移入口
- [ ] 每个请求生成/透传 `trace_id`，错误日志与基础响应骨架包含 `trace_id`
- [ ] 统一 `Clock` 注入可用，测试可注入固定时钟
- [ ] 工程不包含任何业务接口；Docker 镜像 digest、Python/Docker 运行时实测留待后续放行门记录
