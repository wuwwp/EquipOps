# EquipOps Java 精简执行报告

本报告按工单顺序记录每批已验证的改动、待验项、回退情况与下一步，供中断后续做。规划数据不作为执行结果。

## 工单 01　基线（批次 0）

### 起点与环境

- 工作区：`D:\AIProject\EquipOps`，分支 `main`，HEAD `070833b66ce05820b7f8f5b9189b3e600d9f0f02`（与规划基线一致，非浅克隆）。
- 起点差异：`git status --short` 仅有未跟踪的规划文档 `.scratch/equipops-java-reduction/`；无已修改/已暂存文件，无既有精简代码。本轮未覆盖任何用户改动。
- 工具链：JDK 21.0.13（Temurin，`D:\dev\jdk-21`）、Maven 3.9.16、Node.js v26.15.0、npm 11.21.3、Git（`D:\Git\cmd\git.exe`，不在默认 PATH，命令中临时加入）。
- Docker：本机未安装 Docker Desktop、未启用 WSL、无 mysqld，无法运行 Testcontainers；工单 01 本机基线中 80 个真实 MySQL 用例跳过。工单 07 已改用可直接连接的 Ubuntu VM（`user-center-vm`，实际 IP `192.168.216.128`，Docker 29.9.2、`mysql:8.4` 即 MySQL 8.4.13、JDK 21.0.13.1、Maven 3.9.16）完成全量严格测试，补齐真实 MySQL/Testcontainers 证据。
- 行数（按 spec 计量口径，工作区文件计数）：生产 210 文件 / 16,352 行，测试 81 文件 / 40,501 行，合计 291 文件 / 56,853 行。与规划基线完全一致。

### 基线验证结果（本轮）

命令：`mvn.cmd -B -ntp '-Dcontract.strict=true' clean test`（在 `backend/` 执行），退出码 0。

- 结果：367 个用例，Failures 0，Errors 0，Skipped 80，BUILD SUCCESS。与历史报告一致（287 通过、80 跳过）。
- 跳过原因：80 个均为 `@Testcontainers(disabledWithoutDocker = true)` 的真实 MySQL 集成测试（无 Docker）。
- 原始日志：`.scratch/equipops-java-reduction/baseline-mvn.log`；Surefire XML 归档：`.scratch/equipops-java-reduction/baseline-reports/`。
- 根目录静态检查：`verify_hash_vectors` 通过（25 vectors）、`context-check` 通过（13 个工单 Context Pack）、`contract-check` 通过（36 operations / 20 idempotent writes / 4 role projections / 27 error codes）、redocly lint 通过、`git diff --check` 无输出。
- 历史基线对照：`.scratch/equipops-core/phase1-core-loop-acceptance-report.md` 16.3 节（`b33b0be` 快照，真实 MySQL 8.4.13）记录 367 用例中 80 个真实 MySQL 通过；本机基线全部跳过，属环境缺口，不能视为通过；该缺口已在工单 07 由 VM 全量复测补齐。

### 可独立开展与依赖环境的待验项（工单 01 基线阶段；环境缺口已在工单 07 补齐）

- 可独立开展：所有内存 HTTP、单元、契约、静态检查及重构验证（本机可执行）。
- 依赖环境待验（工单 01 基线阶段）：全部 80 个真实 MySQL 用例（Docker + `mysql:8.4`），包括本轮及后续涉及的 `JdbcIntakeRepository.updateEquipmentEventTimes` 唯一键冲突分支、`fencingOwnerLostRollsBackReceiveAndReserveInMysql` 等；上述用例已在工单 07 VM 全量验收中全部执行通过（见下）。
- 受影响场景索引起点：原报告第 4–8 节场景清单（E2E-01~05、A-01、C-01~C-19、I-01~I-06、20 个幂等写接口、权限与投影）保留在本报告后续各批次；库存试点三例见工单 02。

### 下一步

进入工单 02：库存幂等测试试点（`ReservationConflictHttpIntegrationTest` 三例），生产代码不变。

## 工单 02　库存幂等测试试点（批次 1）

- 范围：`ReservationConflictHttpIntegrationTest` 的 `issueOnMissingReservation…`、`returnOnMissingReservation…`、`releaseOnMissingReservation…` 三例，生产代码未改。
- 改动：合并为 `@ParameterizedTest` + `@MethodSource("missingReservationScenarios")` 的 `missingReservationKeepsConflictAndReplayPriorityOverNotFound`，参数记录 `MissingReservationScenario` 携带原订单号、操作、预发料步骤、请求体、角色、数量字段、期望状态、流水类型与审计 action；三例各自独立准备状态/幂等键，展示名分别为 `issue` / `return` / `release`。原三例的断言逐项保留：首次 200；缺失 ID 同键 409 `IDEMPOTENCY_KEY_CONFLICT` 且副作用仍仅一次、审计总数不变；新键缺失 ID 404 `NOT_FOUND` 且占位清除；原键原路径重放 200、`Idempotent-Replay: true`、响应体相同、副作用仍仅一次。预期由场景参数直接声明，不调用生产逻辑计算。
- 验证：`mvn.cmd -B -ntp '-Dtest=ReservationConflictHttpIntegrationTest' test`，23 通过 / 0 失败 / 0 跳过，退出码 0。
- 净减量：该类 1,107 → 1,066 行（-41，含新增辅助记录与方法）；可读性：三例结构一致、失败时按参数名定位，无分支套娃。结论交工单 04 推广“共用清晰流程”，保留各场景独立准备。

## 工单 03　测试数据与辅助工具（批次 2）

- `TestValues`（新增）：统一 `jsonText`（byte[]/String）、`timestamp`（LocalDateTime/Timestamp/OffsetDateTime → UTC，其他类型抛 `IllegalArgumentException`）、`flag`、`jsonWithInvalidUtf8Byte`。核对 8 个 MySQL 集成测试类与 7 个 HTTP 测试类原实现逐字一致后替换，调用处以静态导入复用；非法输入字节与解析语义未变。
- `AlarmRequestBodies`（新增）：`AlarmIntakeHttpIntegrationTest` 与 `AlarmIntakeMySqlIntegrationTest` 的 `v07AlarmBody` / `alarmBody` / `simulatedBody` 字段顺序、可选字段省略规则一致，提取为共享构造，两个测试类保留同名转发方法，调用处字节不变。
- `OwnerExpiringIdempotencyStore` 复用：`SparePartsMySqlIntegrationTest` 的私有 `FaultInjectingIdempotencyStore` 与 `testsupport.OwnerExpiringIdempotencyStore` 实现逐字等价（故障状态为实例字段，按场景隔离），删除私有副本并改用共享类；维修进度与验收用例原本已用共享类。
- `QueryIntegrationTestConfig` 复用：`AlarmIntakeHttpIntegrationTest`、`ManualReportHttpIntegrationTest`、`SafetyPermitHttpIntegrationTest`、`WorkOrderDispatchAcceptHttpIntegrationTest`、`NoBodyEndpointsHttpIntegrationTest` 改为 `@Import(QueryIntegrationTestConfig.class)`，删除各自重复的 `TestConfig`；`ApiMediaPathIntegrationTest`、`ApiMediaContextPathIntegrationTest` 同步改为导入共享配置。对需要库存/审计回滚的 4 个 HTTP 测试（SpareParts、Acceptance、Cancel、Progress）新增 `TransactionalHttpTestConfig`（同 Query 配置 + 注册库存与审计资源的 `TestTransactionRunner`），保持原回滚语义，不用带大量开关的基类统一。
- 新增通用支撑：`HttpTestSupport`（HTTP 请求构造、JSON/数值访问、并发执行、错误响应统一断言、token）、`InMemoryHttpTestSupport`（标准内存存储自动清理、标准用户/设备/故障类型构造）、`MySqlTestSupport`（业务表全量清理、重种、常用查询与行数计数）。
- 验证：上述受影响 12 个 HTTP 测试类与库存试点一起运行，123 通过 / 0 失败 / 0 跳过，退出码 0；全部测试源码 `test-compile` 通过（含 8 个 MySQL 类）。
- 待验（环境缺口）：真实 MySQL 上的 `fencingOwnerLostRollsBackReceiveAndReserveInMysql` 收货与预占两次独立故障回滚、幂等归属与审计无残留（本机无 Docker，80 个实库用例全部跳过）；代码等价已核对，未作为已通过证据。
- 下一步：工单 04 分模块重构测试；生产代码仍保持原样。

## 工单 04　分模块测试重构（批次 3，完成）

### 库存模块（完成）

- 行数：`SparePartsHttpIntegrationTest` 2,744 → 1,780（-35.1%）；`SparePartsMySqlIntegrationTest` 2,139 → 1,244（-41.8%）；`ReservationConflictHttpIntegrationTest` 1,066 → 828（-22.3%）；`StockLimitUnitTest` 224 → 207（-7.6%）。合计 6,173 → 4,059（-34.2%）。
- 改动：HTTP 测试迁到 `InMemoryHttpTestSupport` + 共享配置（`TransactionalHttpTestConfig`），删除重复字段/清库/请求/断言辅助；MySQL 测试迁到 `MySqlTestSupport`，复用清理/查询/转换；库存三例试点保持。新增领域断言辅助（字段/数量/状态/审计/分页/错误），负例输入列表完整保留。
- 用例映射：SpareParts HTTP 20 个、MySQL 12 个、StockLimit 6 个原方法名全部保留；ReservationConflict 的 23 次调用保留，其中原 `issueBlockedAtClaimDuringLockRetryAfterFirstSnapshotOnlyOneWins`（1205/1213）与 `issueBlockedAtBusinessLockDuringRetryAfterFirstSnapshotOnlyOneWins`（1205/1213）合并为 `issueBlockedAtGateDuringLockRetryAfterFirstSnapshotOnlyOneWins` 四参数（display: `claim-1205`/`claim-1213`/`lock-1205`/`lock-1213`），订单号、幂等键、门控类型与断言一致。
- 验证：`mvn.cmd -B -ntp '-Dtest=SparePartsHttpIntegrationTest,ReservationConflictHttpIntegrationTest,StockLimitUnitTest' test`，49 通过 / 0 失败 / 0 跳过；两个 MySQL 类 `test-compile` 通过但运行跳过（无 Docker，待验）。

### 维修模块（完成）

- 行数：
  - `WorkOrderProgressHttpIntegrationTest` 2,576 → 2,132（-17.2%）；`WorkOrderProgressMySqlIntegrationTest` 2,070 → 1,787（-13.7%）；`StatusHistoryClockGuardTest` 344 → 282；`TimeOrderingInterleavingTest` 351 → 350；`WorkOrderCancelLockOrderTest` 343 → 330。小计 5,684 → 4,881（-14.1%）。
  - `WorkOrderAcceptanceHttpIntegrationTest` 1,791 → 1,296（-27.6%）；`WorkOrderAcceptanceMySqlIntegrationTest` 1,259 → 948（-24.7%）；`WorkOrderCancelHttpIntegrationTest` 1,473 → 1,072（-27.2%）；`WorkOrderCancelMySqlIntegrationTest` 1,455 → 1,135（-22.0%）；`LegacyFutureDowntimeUpgradeMySqlIntegrationTest` 296 → 230；`PauseBaselineFallbackMySqlIntegrationTest` 244 → 209。小计 6,518 → 4,890（-25.0%）。
- 改动：HTTP/MySQL 类迁到共享基类与配置（Acceptance/Cancel/Progress 使用 `TransactionalHttpTestConfig` 保持库存/审计回滚注册）；删除重复的装配、清理、HTTP/JSON/转换辅助；新增领域断言辅助（校验矩阵、审计头、状态历史、门控拒绝、停机与设备状态、幂等记录、并发执行）；保留严格 JSON/UTF-8 字节、trace id、并发 latch 与锁顺序断言。迁移类（Legacy/Pause）保留自定义 MySQLContainer、Flyway 步骤与种子 SQL。
- 用例映射：全部测试方法名保持不变：Progress HTTP 16、MySQL 8、Acceptance HTTP 10、MySQL 4、Cancel HTTP 12、MySQL 8、TimeOrdering 2、StatusHistory 10、CancelLock 3；验证矩阵仍按原用例标识循环，无输入组合缺失。
- 验证：`mvn.cmd -B -ntp '-Dtest=WorkOrderProgressHttpIntegrationTest,TimeOrderingInterleavingTest,StatusHistoryClockGuardTest,WorkOrderCancelLockOrderTest' test` 31 通过 / 0 失败 / 0 跳过；`mvn.cmd -B -ntp '-Dtest=WorkOrderAcceptanceHttpIntegrationTest,WorkOrderCancelHttpIntegrationTest' test` 22 通过 / 0 失败 / 0 跳过；全部测试 `test-compile` 通过。MySQL 运行均跳过（无 Docker，待验）。

### 入库 / 许可 / 工单模块（完成）

- 入库（intake 7 文件）：`AlarmIntakeHttpIntegrationTest` 1,259 → 1,016；`AlarmIntakeMySqlIntegrationTest` 887 → 666；`ManualReportHttpIntegrationTest` 1,077 → 913；`ManualReportMySqlIntegrationTest` 769 → 608；`EventTimeWindowRecheckHttpIntegrationTest` 619 → 570；`AlarmTransactionLockRetryHttpIntegrationTest` 272 → 251；`IntakeServiceTest` 459 → 446。合计 5,342 → 4,470（-16.3%）。Alarm/Manual HTTP 迁入 `InMemoryHttpTestSupport`，MySQL 迁入 `MySqlTestSupport`；EventTimeWindow 与 AlarmTransaction 保留自定义门控/锁失败配置并继承 `HttpTestSupport`。测试名与输入组合未变。验证：5 个 HTTP/单元测试类 28 通过 / 0 失败 / 0 跳过；MySQL 2 类编译通过、运行跳过（待验）。
- 许可（permit 2 文件）：`SafetyPermitHttpIntegrationTest` 1,441 → 1,193；`SafetyPermitMySqlIntegrationTest` 934 → 751；合计 2,375 → 1,944（-18.1%）。HTTP 改用 `QueryIntegrationTestConfig` + `InMemoryHttpTestSupport`；MySQL 迁入 `MySqlTestSupport`。9 个 HTTP 用例、3 个 MySQL 用例名称不变。验证：`SafetyPermitHttpIntegrationTest` 9 通过 / 0 失败 / 0 跳过；MySQL 编译通过、运行跳过（待验）。
- 工单（workorder 4 文件）：`WorkOrderQueryHttpIntegrationTest` 1,043 → 863；`WorkOrderQueryMySqlIntegrationTest` 810 → 676；`WorkOrderDispatchAcceptHttpIntegrationTest` 681 → 543；`WorkOrderDispatchAcceptMySqlIntegrationTest` 661 → 527。合计 3,195 → 2,609（-18.3%）。HTTP 迁入 `InMemoryHttpTestSupport`，MySQL 迁入 `MySqlTestSupport`；保留角色投影字段集断言、C-01/C-01b 并发与严格请求校验。Query HTTP 9 个/ Dispatch 4 个用例名称不变。验证：两 HTTP 类 13 通过 / 0 失败 / 0 跳过；MySQL 编译通过、运行跳过（待验）。
- 共享与测试支撑（shared 20 文件 + testsupport）：shared 3,678 → 3,297（-10.4%）；testsupport 3,872 → 3,734（-3.6%；含新增 `InMemoryIntegrationTestConfig` 公共基类抽取）。`NoBodyEndpointsHttpIntegrationTest`、`ApiMediaPathIntegrationTest`、`ApiMediaContextPathIntegrationTest` 迁入共享基类，媒体类型/过滤器矩阵保留。**该批次完成后执行全量严格测试：367 用例中 287 通过 / 0 失败 / 0 错误 / 80 跳过（MySQL，无 Docker），BUILD SUCCESS。**

### 其余模块（identity / audit / catalog / fixtures / bootstrap）

- identity 1,206 → 968（-19.7%）：`AuthServiceTest` 344 → 288、`LoginRateLimiterTest` 78 → 72、`AuthHttpIntegrationTest` 453 → 369、`AuthMySqlIntegrationTest` 331 → 239。
- audit 410 → 300（-26.8%）`AuditLogHttpIntegrationTest`。
- catalog 701 → 532（-24.1%）：`CatalogHttpIntegrationTest` 399 → 318、`CatalogMySqlIntegrationTest` 302 → 214。
- fixtures 197 → 187（-5.1%）`PhaseOneFixtureBaselineTest`（黄金样本与断言未变）。
- bootstrap 911 → 863（-5.3%）：`CoreDatabaseIntegrationTest` 361 → 339、`CoreSchemaMigrationTest` 77 → 70、`PauseBaselineMigrationUpgradeTest` 398 → 383、`SeedDataTest` 75 → 71；迁移 SQL/容器配置保留。
- 合计 3,425 → 2,850（-16.8%）。用例名/计数不变。验证：8 个非容器测试类 43 通过 / 0 失败 / 0 跳过；MySQL/容器类编译通过、运行跳过（待验）。

## 工单 05　共用响应组装与限流（批次 4）

- A 响应组装：新增 `shared/web/IdempotentResponses.toResponse(IdempotencyResult)`，统一“状态码 + 重放响应头 + 响应体”组装；替换 11 个控制器中的 12 处重复代码（含 `ReservationActionController.respond`、`WorkOrderAcceptanceController.toResponse`、`WorkOrderProgressController.toResponse` 等），路由、角色校验、请求解析顺序、幂等键、状态码、全部响应头与异常审计保持不变。
- B 限流：新增 `shared/time/FixedWindowCounter`（固定对齐窗口、并发计数、清理阈值、重试秒数向上取整）；`LoginRateLimiter` 按用户名+IP 作为 key、保持 `MAX_ATTEMPTS=10/WINDOW_MILLIS=60000` 与 `RateLimitResult`；`AlarmRateLimiter` 按 IP 作为 key、保持 `MAX_FAILURES=10/WINDOW_MILLIS=60000`、`reset/clear` 与审计规则不变。两套计数相互独立。
- 验证：`mvn.cmd -B -ntp '-Dtest=LoginRateLimiterTest,AlarmRateLimiterTest,AuthServiceTest,AuthHttpIntegrationTest,AlarmIntakeHttpIntegrationTest,OpenApiContractConsistencyTest' '-Dcontract.strict=true' test`，38 通过 / 0 失败 / 0 跳过；随后全量严格测试（工单 04 共享批次之后）367 用例中 287 通过 / 0 失败 / 0 错误 / 80 跳过。覆盖第 10/11 次、跨窗口、并发、不同用户名/IP、锁定、重置与审计断言。

## 工单 06　模块内清理（批次 5）

- 删除项（有调用证据）：
  - `shared/web/StrictQueryParams.value(String)`：生产与测试均无调用（仅定义本身），删除并移除无用 `Optional` 导入。
  - `inventory/ReservationSnapshotHolder.isMissing()`：生产与测试均无调用，快照缺失路径使用内部状态/`getOrCapture`，删除。
  - `shared/web/GlobalExceptionHandler`：9 个异常处理器重复的 JSON 错误响应组装抽为私有 `error(status, code, message)`，响应状态、Content-Type、错误码、消息、details 与日志保持不变。
- 保留项说明：`StrictJson` record 反射绑定、`scripts/seed` 的 `SeedApplication`、OpenAPI 契约检查、`JdbcIntakeRepository.updateEquipmentEventTimes` 唯一键冲突分支、V1–V6 迁移、种子数据与黄金样本均保留原实现；各业务模块职责、锁顺序、事务边界、权限投影与错误优先级未重排。
- 验证：`test-compile` 通过；全量严格测试在工单 07 复核。
- 说明：生产代码基线 16,352 行，本轮 05/06 后约 16,333 行（-19，含新增两个共用类）；确认生产代码本身已较紧凑，未发现可安全批量删除的死代码/转发层，未以牺牲正确性换取行数。

## 工单 07　全量验收（批次 6）

### 最终行数（按 spec 口径统计工作区 Java 文件，含未跟踪新增）

| 组 | 起始文件 / 行 | 最终文件 / 行 | 净减 | 减幅 |
| --- | --- | --- | --- | --- |
| 生产 | 210 / 16,352 | 212 / 16,333 | -19 | -0.1% |
| 测试 | 81 / 40,501 | 88 / 32,861 | -7,640 | -18.9% |
| 合计 | 291 / 56,853 | 300 / 49,194 | -7,659 | -13.5% |

- 新增公共测试文件（7 个）：`TestValues`、`AlarmRequestBodies`、`HttpTestSupport`、`InMemoryHttpTestSupport`、`InMemoryIntegrationTestConfig`、`TransactionalHttpTestConfig`、`MySqlTestSupport`；新增生产文件（2 个）：`IdempotentResponses`、`FixedWindowCounter`。均计入上表。
- 是否达到 50%：**否**。安全净减 7,659 行（13.5%）。测试代码本身是 367 个用例的密集输入矩阵与断言，进一步减半需要删除/合并已核对的有效输入组合或断言、或破坏 HTTP/MySQL 独立证据，违反“质量优先、不降低测试有效性”；生产代码已较紧凑，仅余少量可证实的无用方法与重复组装/限流逻辑，未发现可安全批量删除的死代码或转发层。

### 最终验证结果（本轮，非历史数字）

- 本机严格测试（Windows，最终工作区）：命令（backend/）`mvn.cmd -B -ntp '-Dcontract.strict=true' clean test`，退出码 0，BUILD SUCCESS。
- 本机结果：**367 用例中 287 通过、0 失败、0 错误、80 跳过**（与基线用例总数一致，无测试删除）；80 跳过均为 `@Testcontainers(disabledWithoutDocker = true)` 真实 MySQL 类（本机无 Docker/MySQL）。日志：`.scratch/equipops-java-reduction/final-mvn.log`；Surefire XML 归档：`.scratch/equipops-java-reduction/final-reports/`。
- VM 全量严格测试（上轮完整验收）：将上一轮工作区（含未跟踪新增源码与测试，共生产 212 / 测试 88 个 Java 文件）同步到 VM `/home/wwp/equipops-java-reduction`，在 `backend/` 执行 `JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn -B -ntp -Dcontract.strict=true clean test`；环境为 Ubuntu、Docker 29.9.2、`mysql:8.4`（实际 mysqld 8.4.13，镜像 `sha256:a0225d1ea6631c8bc2385dc4c2faba17bbf1834ecf369e1659a9a382bd8d5dd7`）、JDK 21.0.13.1、Maven 3.9.16；2026-12-22 运行完成，退出码 0，BUILD SUCCESS，Total time 05:47 min。
- VM 结果（上轮）：**367 用例中 367 通过、0 失败、0 错误、0 跳过**；61 份 Surefire XML 汇总一致；80 个真实 MySQL/Testcontainers 用例全部执行并通过，覆盖 `fencingOwnerLostRollsBackReceiveAndReserveInMysql` 两次故障回滚与审计无残留及全部实库迁移/并发/回滚用例。**审查更正**：该轮并未动态证明 `JdbcIntakeRepository.updateEquipmentEventTimes` 唯一键冲突分支被执行；全量测试通过不代表该分支已被覆盖，原报告此处表述不准确。本轮审查已补充可重复的真实 MySQL 针对性用例并在 VM 复测，见文末“独立审查修复与复测（2026-12-23）”。日志：`.scratch/equipops-java-reduction/vm-full-mvn.log`；Surefire XML 归档：`.scratch/equipops-java-reduction/vm-full-reports/`。
- 根目录检查（全部退出码 0）：`verify_hash_vectors`（25 vectors）、`context-check`（13 个工单 Context Pack）、`contract-check`（36 operations / 20 idempotent writes / 4 role projections / 27 error codes）、`npm --prefix tooling/contract-check run lint`、`git diff --check`、`git diff --cached --check`。
- 场景与断言核对：E2E-01~05、A-01、C-01/C-01b、C-02~C-19、I-01~I-06、固定种子随机库存不变量、跨表回滚与锁顺序测试均保留；20 个需幂等键写接口、4 种角色投影、27 个错误码契约检查通过；严格 JSON/非法 UTF-8/媒体类型/权限/审计/幂等重放与冲突矩阵逐项保留。结构性变化：
  - 工单 02：`ReservationConflictHttpIntegrationTest` 的三个方法 `issueOnMissingReservationKeepsConflictAndReplayPriorityOverNotFound`、`returnOnMissingReservationKeepsConflictAndReplayPriorityOverNotFound`、`releaseOnMissingReservationKeepsConflictAndReplayPriorityOverNotFound` 合并为参数化测试 `missingReservationKeepsConflictAndReplayPriorityOverNotFound`，参数场景展示名 `issue` / `return` / `release`，共 3 次调用；原订单号、幂等键、准备步骤、断言与副作用逐项保留。
  - 工单 04：同一类中 `issueBlockedAtClaimDuringLockRetryAfterFirstSnapshotOnlyOneWins`（1205/1213）与 `issueBlockedAtBusinessLockDuringRetryAfterFirstSnapshotOnlyOneWins`（1205/1213）合并为 `issueBlockedAtGateDuringLockRetryAfterFirstSnapshotOnlyOneWins` 四参数（display `claim-1205`/`claim-1213`/`lock-1205`/`lock-1213`）；该类调用总数仍为 23。其余原测试方法名保持不变。
- 历史/上轮结果对照：本机基线为上轮 Windows 367 用例中 287 通过、0 失败、0 错误、80 跳过；上轮 VM 全量为 367 用例中 367 通过、0 失败、0 错误、0 跳过（但 `updateEquipmentEventTimes` 分支动态覆盖证明缺失，已在本轮补证）。本轮审查修复后的 Windows 与 VM 结果见下一节。
- 是否完成全量验收（上轮交付）：本地可运行范围与 VM 全部用例通过；但如上所述 `updateEquipmentEventTimes` 分支的执行证据不足，该缺陷在本轮审查中修复并完成 VM 复测（见下文）。

### 回退情况

- 未发生需要整体回退的批次；各模块小步改动均在目标测试通过后保留。库存试点先单独验证再推广到其他模块；生产 05/06 改动在共享与模块测试之后执行并随最终全量测试复核。无用户已有修改受影响（起点仅未跟踪规划文档）。

## 独立审查修复与复测（2026-12-23，基于 `fb8944c` 工作区）

本轮只修改测试代码与测试支撑（`backend/src/test/java/com/equipops/**`）及本报告；生产代码未改动（`git diff --name-only -- backend/src/main` 为空）。本轮优先恢复断言严格性与验收证据准确性，未追求进一步减少行数。

### 逐项核实与修复

- **P2-01 审计字段存在性断言退化（已修复）**：
  - 根因：重构后的私有 `assertFields` 在期望值为 `null` 时只执行 `assertThat(map.get(key)).isNull()`，字段缺失时 `get` 返回 `null` 也能通过；同类私有辅助共 22 份。
  - 修复：收敛后的 JSON/领域/JDBC 三套断言辅助在判断值之前一律先断言 `map.containsKey(key)`（缺失字段直接失败）；`reporter_id`、`to_status`、`cancel_reason` 等字段恢复“存在且值为 null”的独立校验；全仓扫描并将 59 处直接 `assertThat(map.get(...)).isNull()` 改为 `assertThat(map).containsEntry(key, null)`（同时校验存在性与 null）。涉及 `AlarmIntakeHttpIntegrationTest`、`WorkOrderAcceptanceHttpIntegrationTest`、`WorkOrderCancelHttpIntegrationTest`、`AlarmIntakeMySqlIntegrationTest`、`WorkOrderDispatchAcceptMySqlIntegrationTest` 等。
  - 验证：定向 HTTP 测试全部通过；VM 真实 MySQL 全量通过；负向用例 `AssertionStrictnessTest` 证明缺失字段与显式 null 可被区分。
- **P2-02 布尔值断言类型退化（已修复）**：
  - 根因：`TestValues.flag` 接受任意对象并把缺失/null/字符串转成 `false`，且 MySQL 测试同一 `assertFields` 同时处理 JSON 响应与 JDBC 行。
  - 修复：删除宽松 `flag`；新增 `TestValues.jdbcBoolean`，JDBC 列仅接受 `Boolean` 或精确整型 `0/1`，拒绝 null、字符串、`2`、`0.5` 等；新增 `JdbcRowAssertions` 专用于 JDBC 行（`assertBooleanColumn`/`assertFields`），`JsonAssertions` 专用于 JSON 响应/解析后的 JSON（Boolean 期望必须为 JSON `Boolean`，`"true"`、`null`、数字 `1`、缺失字段均失败）；`DomainAssertions` 用于领域/审计映射（Boolean 必须为 Java `Boolean`）。`merged`、`duplicate`、`is_downtime` 等字段全部走严格校验。
  - 验证：`AssertionStrictnessTest` 覆盖 String/null/整数/小数/缺失拒绝；VM 全量通过。
- **P2-03 数字断言精度退化（已修复）**：
  - 根因：多处使用 `((Number) value).longValue()/intValue()` 或 `assertFields` 内的 `longValue()` 比较，`1.5` 会被截断为 `1` 而通过；合同中的整数 ID/计数与小数金额未区分。
  - 修复：`HttpTestSupport.longValue/intValue` 改为委托 `JsonAssertions` 的整型严格校验（要求 JSON 整型类型、范围检查、拒绝浮点/字符串/缺失）；移除全部裸 `(Number)...longValue()/intValue()` 断言转换，改为 `JsonAssertions.longValue/intValue`（JSON）、`JdbcRowAssertions.longValue/intValue/assertFields`（JDBC）、`TestValues.integralLong/integralInt`（列表/通用）或 `TestValues.integralInt`（表行数期望）；随机库存数量使用 `BigDecimal.intValueExact()`；fixtures 的 `JsonNode.intValue()` 前先断言 `isIntegralNumber()`。`DomainAssertions`/`JdbcRowAssertions` 对 `BigDecimal` 保留 `isEqualByComparingTo` 数值比较语义，JDBC 期望字符串金额仅允许与 `BigDecimal` 做精确数值比较。当前测试源码仅 `TestValues.toBigInteger` 内部保留受 `isIntegral` 保护的 `Number.longValue()`。
  - 验证：`AssertionStrictnessTest` 证明 `1.5`、`1.0`、字符串 `"1"`、缺失键均不能匹配整数 `1`；VM 全量通过。
- **P2-04 真实 MySQL 验收证据不准确（已核实并补齐）**：
  - 独立核实：原 `IntakeServiceTest.duplicateDedupKeyInsertFallsBackToExistingOpenWorkOrderMergeWithFinalLockTime` 通过测试替身 `RaceSimulatingWorkOrderRepository` 模拟 `DuplicateDedupKeyException`，只能证明内存模拟路径；上轮 VM 全量日志/报告不能证明 `JdbcIntakeRepository.updateEquipmentEventTimes` 的唯一键冲突分支被执行，原报告“覆盖”表述撤回并更正（见工单 07 章节）。
  - 补证：在 `ManualReportMySqlIntegrationTest` 新增真实 MySQL 用例 `duplicateActiveDedupKeyRaceUpdatesEquipmentEventTimesInMysql`（该测试类 5 → 6 个用例）。仅测试侧 `RacingWorkOrderRepository` 包装真实 `JdbcWorkOrderRepository`：预置同一 `active_dedup_key` 的开放工单，首次开放工单查询返回空模拟竞态，随后真实 SQL `insert` 触发 MySQL 唯一键冲突（`DuplicateDedupKeyException`），并推进时钟到 post-lock 最终时间；断言响应对应已有工单（`merged=true`、`duplicate=false`）、仅 1 张工单、`equipment_event` 三时间列均被真实 UPDATE 为最终时间、`work_order_source_event.event_time` 与合并审计时间一致、序列号与表计数正确。未改变任何生产业务行为。
  - 验证：VM 上该用例通过；上轮 VM 报告不覆盖该新增用例，本轮新增报告见下。
- **P3-01 测试失败定位能力下降（已修复）**：
  - `AuthHttpIntegrationTest.invalidLoginRequestsReturn400ValidationErrorEnvelope` 改为具名场景（`username violates pattern`、`password too short`、`unknown json field`、`missing password field`、`malformed json`），每个场景的失败信息带场景名；`assertError`/`assertErrorEnvelope`/`assertTraceEnvelope` 增加场景描述参数，逐条断言带场景标签，失败输出不包含密码、Token 或原始请求体。
  - 其余循环/批量断言复核：非敏感校验列表保留原描述；`Permission`/角色循环既有 `.as(username)` 等标签保留。
- **P3-02 验收报告统计错误（已更正）**：
  - 已修正原报告把“367 用例（含 80 跳过）”写成“367 通过”的表述；按 Surefire XML 复核：基线/上轮 Windows 归档 = 367 总计 / 287 通过 / 0 失败 / 0 错误 / 80 跳过；上轮 VM = 367 总计 / 367 通过 / 0 跳过；本轮 Windows = 374 总计 / 293 通过 / 81 跳过；本轮 VM = 374 总计 / 374 通过 / 0 跳过。
  - 历史/上轮/本轮结果已分开列出；补齐工单 02 库存三个缺失预占方法合并为参数化测试的记录（见工单 07 场景核对）。

### 重复断言工具收敛

- 删除 22 份私有 `assertFields` 与 6 份私有 `assertValues`，统一为 3 个按语义区分的共享工具（无万能分支工具）：
  - `JsonAssertions`（269 处调用）：JSON 响应/解析 JSON 严格类型与字段存在性校验，整型拒绝浮点。
  - `DomainAssertions`（107 处调用）：审计/领域 Map 与直接领域值，`BigDecimal` 使用 `isEqualByComparingTo`，Boolean/整型类型严格。
  - `JdbcRowAssertions`（157 处调用）：JDBC 行 Map，字段存在性、严格 JDBC Boolean/时间戳转换、整型与 `BigDecimal` 语义分离。
- 未创建包含业务分支的万能断言工具；无法安全合并的类内领域辅助（如 `assertReservation`、`assertAuditActor` 等）保留独立，失败描述清晰。

### 新增负向测试

- `backend/src/test/java/com/equipops/testsupport/AssertionStrictnessTest.java`（6 个测试方法，Windows 与 VM 均通过）：
  1. JSON 字段缺失与显式 null 区分（`reporter_id`）。
  2. JSON Boolean 拒绝字符串、null、数字、缺失（`merged`/`duplicate`/`is_downtime`）。
  3. JSON 整型拒绝 `1.5`/`1.0`/字符串/缺失，`longValue`/`intValue` 拒绝小数与越界。
  4. 领域/审计字段存在性与类型严格（`reporter_id`/`to_status`/`cancel_reason`、Boolean、整型、`BigDecimal`）。
  5. JDBC 行字段缺失/显式 null 区分，Boolean 仅接受 Boolean 或 0/1，拒绝字符串/null/2/0.5。
  6. JDBC 整型拒绝小数/BigDecimal 小数/字符串/缺失，BigDecimal 与时间戳比较语义保留，字符串时间戳被拒绝。
- 以上负向用例直接验证“字段被删除、Boolean 被替换为字符串或 null、整数 ID 被替换为小数、必需审计字段缺失”等错误会失败；未保留故意破坏业务行为的临时代码。

### 本轮验证结果

- Windows 本地（2026-12-23）：`mvn.cmd -B -ntp '-Dcontract.strict=true' clean test`，退出码 0，BUILD SUCCESS；**374 用例：293 通过、0 失败、0 错误、81 跳过**（81 个跳过均为真实 MySQL/Testcontainers 类，本机无 Docker）。日志 `.scratch/equipops-java-reduction/audit-round-windows-mvn.log`；62 份 Surefire XML 归档 `.scratch/equipops-java-reduction/audit-round-windows-reports/`。
- Ubuntu VM 真实 MySQL 全量（2026-12-23，`user-center-vm` 192.168.216.128，Docker 29.9.2，`mysql:8.4` 镜像 digest `sha256:a0225d1ea6631c8bc2385dc4c2faba17bbf1834ecf369e1659a9a382bd8d5dd7`，JDK 21.0.13.1，Maven 3.9.16）：`JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn -B -ntp -Dcontract.strict=true clean test`，退出码 0，BUILD SUCCESS，Total time 05:32 min；**374 用例：374 通过、0 失败、0 错误、0 跳过**；62 份 Surefire XML 汇总一致（含新增 `AssertionStrictnessTest` 6 例与 `ManualReportMySqlIntegrationTest` 6 例含新增真实 MySQL 回归用例）。日志 `.scratch/equipops-java-reduction/audit-round-vm-mvn.log`；Surefire XML 归档 `.scratch/equipops-java-reduction/audit-round-vm-reports/`。
- 根目录检查全部退出码 0：`verify_hash_vectors`（25 vectors）、`context-check`、`contract-check`（36 operations / 20 idempotent writes / 4 role projections / 27 error codes）、`npm --prefix tooling/contract-check run lint`、`git diff --check`、`git diff --cached --check`。
- 用例数变化说明：较上轮 +7（新增 6 个严格断言负向测试 + 1 个真实 MySQL 唯一键冲突分支回归测试），无原有用例删除；上轮参数化合并映射（库存 3 例、ReservationConflict 4 例）保持不变；本轮未新增或删除原业务场景。

### 本轮行数变化（按 spec 相同口径，含未跟踪新增文件）

| 组 | 基线 070833b | 上轮 fb8944c | 本轮结束 | 本轮相对上轮 | 本轮相对基线 |
| --- | --- | --- | --- | --- | --- |
| 生产 | 210 / 16,352 | 212 / 16,333 | 212 / 16,333 | 0 | -19 |
| 测试 | 81 / 40,501 | 88 / 32,861 | 92 / 33,104 | +243 | -7,397（-18.3%） |
| 合计 | 291 / 56,853 | 300 / 49,194 | 304 / 49,437 | +243 | -7,416（-13.0%） |

- 生产代码本轮未变化；测试代码增加 4 个文件（3 个共享断言工具 + 1 个负向测试类）并恢复严格断言，允许为恢复测试严格性增加行数。

### 未验证路径与剩余风险

- 本轮所有 374 个用例均已在 VM 的真实 MySQL 8.4（Testcontainers）执行通过，包括全部 81 个真实 MySQL/容器测试；Windows 本地 81 个 MySQL 用例因无 Docker 跳过，未计为通过。
- 剩余风险：测试侧显式区分了 JSON/JDBC/领域断言语义，但 `JdbcRowAssertions` 对 JDBC 整型的严格类型假设依赖 Connector/J 对 MySQL 整数列的返回类型；已在本轮完整 VM 全量运行中验证当前全部 SQL 查询路径。若未来新增返回类型不同的列（如生成列/聚合返回 `BigDecimal`），应按列语义显式断言而非放宽转换。
- 未执行远程推送或合并到 `main`；工作区仅包含测试/测试支撑与报告修改及归档报告目录。

### 是否建议合并

- 建议合并（在本分支评审通过后）。本轮修复了审查发现的全部 P2/P3 项并补齐真实 MySQL 分支覆盖证据；Windows 293/293 可运行用例与 VM 374/374 全量用例通过，严格契约与根目录静态检查通过；质量与测试严格性恢复优先于行数指标。

## 第二轮独立审查修复与最终验收（2026-12-23，基于 `fb8944c` 未提交工作区）

本轮只修改测试代码、测试支撑与报告，生产代码未改动（`git diff --name-only -- backend/src/main` 为空；生产 212 文件 / 16,333 行与 `fb8944c` 一致）。所有 P2/P3 项已关闭，未删除或弱化原有有效断言，未修改生产行为来规避测试失败。历史证据目录与日志保持不变，本轮新增证据单独保存在 `round2-*` 文件中。

### P2-01 库存审计 BigDecimal 小数位精度（已修复）

- 根因：`DomainAssertions.assertFields` 对 `BigDecimal` 期望值使用 `isEqualByComparingTo`，`2.5`、`2.500` 都能匹配 `2.50`；原始基线在审计 map 上使用 `containsEntry` 的 `BigDecimal.equals`，同时要求数值、类型和小数位一致。`JsonConventionsConfig` 以 `toPlainString()` 序列化，不同 scale 的输出确实不同。
- 修复：`DomainAssertions.assertFields` 的 `BigDecimal` 分支改为在确认实际值为 `BigDecimal` 后用对象等值断言（数值、类型、scale 均相等），恢复基线 `containsEntry` 语义；`DomainAssertions.assertValues` 用于直接领域 getter（基线为 `isEqualByComparingTo`）保留数学等价比较，并在类注释中区分两种语义。`JdbcRowAssertions` 的 DECIMAL 期望保持“实际值必须为 `BigDecimal` + 数值比较”，与基线 `(BigDecimal) row.get(...)` 后 `isEqualByComparingTo` 一致；JSON 金额/数量仍按字符串精确比较。
- 调用点核对：`SparePartsHttpIntegrationTest`、`WorkOrderCancelHttpIntegrationTest` 等审计字段期望均为 `BigDecimal`（`amount(...)` / `new BigDecimal(...)`），全部符合精确比较语义；无其他公共断言提取放宽 scale 的场景。
- 负向测试：`AssertionStrictnessTest.domainAuditDecimalAssertionsKeepExactScale` 验证 `BigDecimal("2.50")` 匹配 `2.50`；`BigDecimal("2.5")`、`BigDecimal("2.500")` 与字符串 `"2.50"` 均失败且报错包含字段名。
- 验证证据：修复前运行定向负向测试失败（`round2-red-assertion-strictness.log`，2 个失败分别对应本项 scale 与 P2-02 字符串方向）；修复后 `round2-green-assertion-strictness.log` 9 个用例全部通过。

### P2-02 JDBC DECIMAL 类型检查（已修复）

- 根因：`JdbcRowAssertions.assertStringColumn` 在期望值为字符串时接受实际 `BigDecimal` 并按数值解析比较，导致“期望字符串 `3.00`、实际 JDBC `BigDecimal("3.00")`”也能通过；原有负向测试只覆盖“期望 `BigDecimal`、实际字符串”的相反方向，未覆盖真实调用方向。
- 修复：删除字符串期望中兼容 `BigDecimal` 的分支；`String` 期望现在严格要求实际值为 `String` 且精确相等；DECIMAL 列必须使用 `BigDecimal` 期望，断言实际值 `isInstanceOf(BigDecimal.class)` 后按数值比较。全仓复核 `JdbcRowAssertions.assertFields` 所有调用点：`WorkOrderAcceptanceMySqlIntegrationTest`、`WorkOrderCancelMySqlIntegrationTest` 中 `spare_part`（`on_hand_quantity`、`reserved_quantity`、`available_quantity`、`issued_quantity`、`returned_quantity`）、`spare_part_reservation`（`quantity`、`issued_quantity`、`released_quantity`、`returned_quantity`）、`stock_movement.quantity` 的期望全部改为 `BigDecimal`（本地 `decimal(...)` 辅助，`expectedIssued`/`expectedReleased` 变量改为 `BigDecimal`）；其他 MySQL 测试中审计 after/before 为 JSON 字符串，已使用 `JsonAssertions` 严格按字符串校验；未发现剩余十进制列以字符串期望调用。
- 负向测试：`AssertionStrictnessTest.jdbcDecimalAssertionsRequireBigDecimalAndStringsRequireString` 覆盖：合法 `BigDecimal("3.00")` 通过；实际为字符串 `"3.00"`、`Double 3.0`、整数 `3` 均失败；普通字符串字段仍通过；字符串期望遇到实际 `BigDecimal("3.00")` 失败；字符串字段遇到整数失败。另在 `jdbcNumericAssertionsRejectFractionsAndLossyConversions` 中保留 JDBC DECIMAL `BigDecimal("1.0")` 与 `1.00` 数值等价（基线语义）。
- 验证证据：修复前定向负向测试按预期失败（`round2-red-assertion-strictness.log`）；修复后 `round2-green-assertion-strictness.log` 通过；受影响 HTTP 定向测试 `round2-targeted-http.log` 80 个用例通过；VM 真实 MySQL 全量通过（相关用例见下）。

### P3-01 登录测试异常定位（已修复）

- 修复：`HttpTestSupport` 新增带场景名的 `json(response, scenario)`，JSON 解析失败时抛出包含场景名与 HTTP 状态码的 `AssertionError` 并保留原始异常为 cause，不输出响应体、请求体、密码或 Token；`assertError` 使用该重载。`AuthHttpIntegrationTest` 的非法登录循环对请求异常附加场景名；`assertTraceEnvelope` 改为先用带场景名的断言检查 `X-Trace-Id` 响应头存在（移除无描述 `orElseThrow()`），再检查 `trace_id`、`details`、`message` 字段存在性和类型（字符串/Map）并带场景名；`assertAccountState` 的用户不存在异常也带明确描述。
- 负向测试：`AssertionStrictnessTest.httpAssertionFailuresIncludeScenarioAndPreserveCause` 验证畸形 JSON、缺失 `code` 字段、`code` 类型错误时错误信息包含场景名，JSON 解析失败保留原始 cause。
- 验证：`AuthHttpIntegrationTest` 8 个用例通过（含五组非法登录输入逐场景定位）；无密码、Token、JWT、密钥或完整敏感请求体写入错误信息。

### P3-02 验收报告测试分层统计（已重新统计）

本轮新增 3 个断言负向测试（`AssertionStrictnessTest` 6 → 9 例），总用例由 374 增至 377；以下数字均由本轮实际 Surefire XML 汇总，不使用上一轮旧数字。

分层口径：真实 MySQL = 标注 `@Testcontainers` 的 16 个测试类；内存 HTTP = 18 个使用 Spring Boot HTTP/内嵌服务器的测试类（`*HttpIntegrationTest` 15 个 + `ApiMediaPathIntegrationTest`、`ApiMediaContextPathIntegrationTest`、`NoBodyEndpointsHttpIntegrationTest`）；其他 = 28 个单元、契约、迁移脚本与测试支撑类。

**Windows 本地（无 Docker）**

| 分层 | 测试类 | 用例 | 通过 | 失败 | 错误 | 跳过 | 跳过原因 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 真实 MySQL | 16 | 81 | 0 | 0 | 0 | 81 | `@Testcontainers(disabledWithoutDocker = true)`，本机无 Docker，不计为通过 |
| 内存 HTTP | 18 | 157 | 157 | 0 | 0 | 0 | — |
| 其他单元/契约 | 28 | 139 | 139 | 0 | 0 | 0 | — |
| 合计 | 62 | 377 | 296 | 0 | 0 | 81 | — |

- 环境与命令：Windows 11，JDK 21.0.13（Temurin），Maven 3.9.16；在 `backend/` 执行 `mvn.cmd -B -ntp -Dcontract.strict=true clean test`，退出码 0，BUILD SUCCESS。
- 证据：日志 `.scratch/equipops-java-reduction/round2-windows-mvn.log`；Surefire XML `.scratch/equipops-java-reduction/round2-windows-reports/`（62 份，汇总一致）。

**Ubuntu VM（真实 MySQL 8.4 / Testcontainers）**

| 分层 | 测试类 | 用例 | 通过 | 失败 | 错误 | 跳过 | 跳过原因 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 真实 MySQL | 16 | 81 | 81 | 0 | 0 | 0 | — |
| 内存 HTTP | 18 | 157 | 157 | 0 | 0 | 0 | — |
| 其他单元/契约 | 28 | 139 | 139 | 0 | 0 | 0 | — |
| 合计 | 62 | 377 | 377 | 0 | 0 | 0 | — |

- 环境：Ubuntu 24.04.5 LTS（`user-center-vm`，192.168.216.128），Docker 29.9.2，`mysql:8.4` 镜像 `sha256:a0225d1ea6631c8bc2385dc4c2faba17bbf1834ecf369e1659a9a382bd8d5dd7`（实际 mysqld 8.4.13），JDK 21.0.13.1，Maven 3.9.16。
- 命令：将当前工作区打包同步至 VM `/home/wwp/equipops-java-reduction-round2` 后，在 `backend/` 执行 `JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn -B -ntp -Dcontract.strict=true clean test`，退出码 0，BUILD SUCCESS，Total time 05:23 min。
- 证据：日志 `.scratch/equipops-java-reduction/round2-vm-mvn.log`；Surefire XML `.scratch/equipops-java-reduction/round2-vm-reports/`（62 份，汇总 377/377 通过）。
- 真实 MySQL 唯一键冲突分支测试 `ManualReportMySqlIntegrationTest.duplicateActiveDedupKeyRaceUpdatesEquipmentEventTimesInMysql` 仍存在且在本轮 VM XML 中通过（该测试类 6 个用例全部通过）；真实 MySQL 81 个用例全部执行并通过。
- 根目录静态检查（本轮全部退出码 0）：`verify_hash_vectors.mjs`（25 vectors）、`context-check/check.mjs`（13 个工单 Context Pack）、`contract-check/check.mjs`（36 operations / 20 idempotent writes / 4 role projections / 27 error codes）、`npm --prefix tooling/contract-check run lint`、`git diff --check`、`git diff --cached --check`。

### 代码异味清理与独立自查发现

- 复用 `TestValues.isIntegral`：`DomainAssertions`、`JdbcRowAssertions`、`JsonAssertions` 删除各自重复的整型类型判断方法，统一调用 `TestValues.isIntegral`（语义一致：Byte/Short/Integer/Long/BigInteger）。
- 删除 `JsonAssertions.integralValue` 的无效 `boolean failOnMissing` 参数及未使用的 `BigInteger` 私有判断/导入；`longValue`/`intValue` 仍要求字段存在并拒绝非整型。
- 独立自查额外发现并修复：`WorkOrderAcceptanceMySqlIntegrationTest` 中 `closeAfter` 来自 JDBC 审计字段 `after` 的 JSON 解析结果，却使用 `JdbcRowAssertions` 校验；已改为 `JsonAssertions`，使 JSON/JDBC/审计对象的验证边界保持清晰（校验内容不变）。其余公共断言检查：字段缺失与显式 null 均先通过 `containsKey` 区分；整型截断仅存在于 `TestValues.toBigInteger` 内部且受 `isIntegral` 保护；JDBC 布尔、时间戳与 DECIMAL 类型边界均已严格校验；未发现删除有效断言或弱化规则的情况。
- 本轮未新增生产改动，未为通过测试修改业务逻辑。

### 本轮行数变化（按 spec 相同口径，含未跟踪新增 Java 文件）

| 组 | 基线 `070833b` | `fb8944c` | 上一轮工作区 | 本轮结束 | 相对基线 | 相对 `fb8944c` | 相对上一轮 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 生产 | 210 / 16,352 | 212 / 16,333 | 212 / 16,333 | 212 / 16,333 | -19（-0.1%） | 0 | 0 |
| 测试 | 81 / 40,501 | 88 / 32,861 | 92 / 33,104 | 92 / 33,191 | -7,310（-18.1%） | +330 | +87 |
| 合计 | 291 / 56,853 | 300 / 49,194 | 304 / 49,437 | 304 / 49,524 | -7,329（-12.9%） | +330 | +87 |

- 相对基线 `070833b`：文件数 291 → 304（新增 4 个测试断言工具/测试类与中间批次新增公共类），总行数净减 7,329 行（12.9%），未达到 50%，原因与上一轮一致：剩余主要为 377 个测试场景的输入矩阵与严格断言，进一步压缩需删除有效组合或弱化验证。
- 本轮测试行数 +87 全部来自严格断言补充与负向测试；生产代码本轮 0 变化。

### 未解决项与剩余风险

- Windows 本机 81 个真实 MySQL 用例因无 Docker 跳过，已在 Windows 表中明确不计为通过；真实 MySQL 证据由 VM 全量执行补齐（81/81 通过）。
- JDBC DECIMAL 期望采用“实际必须为 `BigDecimal` + 数值比较”，与基线 `(BigDecimal) row.get(...)` 后 `isEqualByComparingTo` 一致，未强制 JDBC 返回值的 scale；审计/领域 map 已强制类型、数值与 scale 精确一致。若未来要求 JDBC 层也固定 scale，应使用显式 scale 断言，而不是放宽公共断言。
- 未执行远程推送、未合并 `main`、未修改 Git 历史、未删除历史验收证据。

### 是否满足最终合并条件

- **满足**。所有 P2/P3 问题已关闭并通过负向测试与 VM 实库验证；全量严格测试零失败、零错误、零跳过（Windows MySQL 跳过项未计入通过）；契约与静态检查全部通过；生产代码未改动；本轮新增负向测试独立证明了修复有效。建议在创建本地提交后合并 `main`。

## 第三轮合并前审查修复（2026-12-23，基于 `9dbd747`）

本轮仅修改测试代码、测试支撑与验收报告；生产代码未变化（`git diff --name-only -- backend/src/main` 为空）。新增本轮证据目录与日志均以 `round3-*` 命名，旧证据未覆盖。

### 1. 登录失败信息场景定位与敏感信息保护（已修复）

- 根因：`HttpTestSupport.assertError` 对响应 Map 使用 `containsKey`、对原始字段值直接 `isEqualTo`/`isInstanceOf`，失败时 AssertJ 默认渲染整个响应 Map 或原始值；`json()` 将原始 Jackson 解析异常挂为 cause，`printStackTrace` 会打印包含原始响应片段的异常消息；`AuthHttpIntegrationTest.assertTraceEnvelope` 对 `details`、`message`、`trace_id` 的断言也会渲染原值。审查复现的 `{"access_token":"REVIEW_MARKER"}`、`{"code":{"token":"REVIEW_MARKER"}}` 与 `{"token":REVIEW_MARKER}` 均会经上述路径泄露虚构标记。
- 修复：
  - `HttpTestSupport` 新增 `assertErrorFieldPresent`、`assertErrorFieldType`、`assertErrorFieldEquals`、`assertErrorStringFieldNonBlank`，全部基于布尔/类型判断结果断言；失败描述仅包含场景名、HTTP 状态、字段名以及期望/实际类型名，不渲染响应 Map、原始值或异常消息。`assertError` 使用这些安全断言校验 `code` 的字段存在性、类型和值。
  - `json(response, scenario)` 解析失败时构造脱敏 `RuntimeException` 作为 cause：保留原异常类名、Jackson `TokenStreamLocation` 的行列位置和原异常栈帧（仅类/方法/文件/行号），不把原异常挂为 cause 或 suppressed，不输出原始异常消息或响应体。仍在异常消息中保留场景名、HTTP 状态与可诊断原因类型/位置。
  - `HttpTestSupport` 新增 `assertSafeTraceEnvelope`：以布尔断言校验 `X-Trace-Id` 存在与格式（不打印 header 值）、`trace_id` 字段存在性/类型/值与 header 相等（不回显值）、`details` 为 Map、`message` 为非空 String；失败描述带场景名与字段/类型信息。
  - `AuthHttpIntegrationTest` 删除重复的 message/details/trace_id 字段存在检查与私有 trace 断言实现，统一调用 `assertError` + `assertSafeTraceEnvelope`；五组非法登录输入与请求异常场景名包装保持不变；状态、字段存在性、类型、值、非空、追踪头及响应体匹配等原有校验全部保留。
- 新增负向测试（虚构标记 `REVIEW_MARKER`，覆盖三组指定响应、错误信封缺字段/错类型、追踪头缺失/非法、畸形响应）：
  - `AssertionStrictnessTest`：拆分 `httpErrorAssertionMissingCodeKeepsScenarioAndHidesMarker`、`httpErrorAssertionWrongCodeTypeKeepsScenarioAndHidesMarker`、`httpErrorAssertionMalformedJsonSanitizesCauseAndHidesMarker`、`httpErrorAssertionWrongCodeValueKeepsScenarioAndHidesMarker` 四个用例；断言异常消息和完整 `printStackTrace` 均包含场景名且不含虚构标记；畸形 JSON 额外断言脱敏 cause 保留 `tools.jackson.` 类型与 `line 1` 位置、栈帧非空、无 suppressed。
  - `AuthHttpIntegrationTest`：`errorEnvelopeMissingFieldsKeepScenarioAndHideMarkers`、`errorEnvelopeWrongTypesKeepScenarioAndHideMarkers`、`missingTraceHeaderKeepsScenarioAndHidesMarkers`、`invalidTraceHeaderKeepsScenarioAndHidesMarkers`、`malformedErrorResponseKeepsScenarioAndSanitizesCause` 五个用例，覆盖 code/message/details/trace_id/X-Trace-Id 失败路径，均验证场景名且无虚构标记。
  - 修复前证据：在临时 worktree 检出 `9dbd747` 后仅加入新增负向测试运行 `mvn -Dtest=AssertionStrictnessTest,AuthHttpIntegrationTest test`，**9 个失败**（Auth 4 个：缺字段、错误类型、非法 trace header、畸形响应；AssertionStrictness 5 个：4 个 HTTP 标记用例 + 1 个领域整型类型用例）。缺失追踪头用例因上一轮已具备场景化存在性断言在旧版未失败，仍纳入覆盖。日志 `.scratch/equipops-java-reduction/round3-red-negative.log`，Surefire XML 归档 `round3-red-reports/`。
  - 修复后：定向受影响测试 108 通过 / 0 失败 / 0 跳过，日志 `.scratch/equipops-java-reduction/round3-targeted-after.log`；随后 Windows 与 VM 全量通过（见下）。

### 2. 领域审计 Map 整型类型断言（已修复）

- 根因：`DomainAssertions.assertFields` 的整型分支把实际值与期望值都转成 `BigInteger` 比较，`Integer(3)` 与 `Long(3)` 同值异型可通过；基线 `containsEntry` 使用对象 `equals`，要求包装类型一致。涉及 `new_permit_version`（Integer）以及 `part_id`/`reservation_id`（Long）等审计字段。
- 修复：领域 Map 的整型分支改为要求 `TestValues.isIntegral(expected)`、`isInstanceOf(expected.getClass())` 且 `isEqualTo(expected)`，恢复基线的对象类型+值比较；BigDecimal 精确 scale 语义与 Boolean/String 严格语义保持不变；JSON 与 JDBC 数值/类型边界未放宽。
- 调用方核查：全部 58 处 `DomainAssertions.assertFields` 调用（报修入库、手工报修、库存、验收、取消）逐项核对期望包装类型，实际值来源与期望一致；库存/取消审计 `part_id`、`reservation_id`、`movement_id` 等均为 `long` → `Long`；验收到期 `new_permit_version` 来自 `int version` → `Integer` 与期望字面量 `3` 一致。受影响的定向测试全部通过，无调用方因恢复严格类型而失败。
- 负向测试：`AssertionStrictnessTest.domainAuditIntegralAssertionsRequireExactWrapperType` 覆盖 Integer/Long 同值两个异型方向均失败、同型同值通过；修复前该用例在旧版失败（计入上述 9 个失败），修复后通过。

### 3. 验收记录更正与纯排版删行恢复

- 修正 `.scratch/equipops-java-reduction/execution-report.md` 工单 04 工单模块记录：Query HTTP 用例数由 8 更正为 **9**，Dispatch 4，合计 13。已用基线 XML 与当前 XML 核对两者均为 9/4；有明确时间标注的历史运行结果保持不变。
- 恢复纯空行删减：复核 `git diff -U0 070833b..9dbd747 -- '*.java'`，独立空行删除共 137 处（审查估计 136 处；另有 1 行仅含空格的删除，为避免尾随空格不恢复），覆盖 18 个测试文件。已恢复全部 137 处空行，其中 `bootstrap/SeedDataTest.java` 恢复 4 个分段空行。未做整体格式化，未覆盖现有逻辑修改；`PauseBaselineMigrationUpgradeTest` 中 3 条注释行 diff 为注释随重构移动到 `runSingleOrderFallback`，内容未丢失。复核后无其他纯为减行或损害可读性的删行。
- 合并登录错误信封重复的字段存在检查：缺失/类型/非空检查集中在 `assertError` 与 `assertSafeTraceEnvelope` 各执行一次。

### 4. 本轮验证（修复后）

- 受影响定向测试（Windows）：`AssertionStrictnessTest,AuthHttpIntegrationTest,WorkOrderAcceptanceHttpIntegrationTest,WorkOrderCancelHttpIntegrationTest,SparePartsHttpIntegrationTest,ManualReportHttpIntegrationTest,AlarmIntakeHttpIntegrationTest,IntakeServiceTest,WorkOrderDispatchAcceptHttpIntegrationTest,WorkOrderCancelLockOrderTest,StatusHistoryClockGuardTest,TimeOrderingInterleavingTest`，**108 通过 / 0 失败 / 0 错误 / 0 跳过**。日志 `round3-targeted-after.log`。
- **Windows 全量严格测试**（Windows 11，JDK 21.0.13，Maven 3.9.16；`backend/` 执行 `mvn.cmd -B -ntp '-Dcontract.strict=true' clean test`，退出码 0，BUILD SUCCESS）：62 个测试类、**386 用例：305 通过、0 失败、0 错误、81 跳过**。分层：

| 分层 | 测试类 | 用例 | 通过 | 失败 | 错误 | 跳过 | 跳过原因 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 真实 MySQL | 16 | 81 | 0 | 0 | 0 | 81 | `@Testcontainers(disabledWithoutDocker = true)`，无 Docker，不计为通过 |
| 内存 HTTP | 18 | 162 | 162 | 0 | 0 | 0 | — |
| 其他单元/契约 | 28 | 143 | 143 | 0 | 0 | 0 | — |
| 合计 | 62 | 386 | 305 | 0 | 0 | 81 | — |

  - 证据：日志 `.scratch/equipops-java-reduction/round3-windows-mvn.log`；Surefire XML `.scratch/equipops-java-reduction/round3-windows-reports/`（62 份）。
- **Ubuntu VM 真实 MySQL 全量严格测试**（Ubuntu 24.04.5 LTS，Docker 29.9.2，`mysql:8.4` digest `sha256:a0225d1ea6631c8bc2385dc4c2faba17bbf1834ecf369e1659a9a382bd8d5dd7`，实跑 mysqld 8.4.13，JDK 21.0.13.1，Maven 3.9.16；同步至 `/home/wwp/equipops-java-reduction-round3` 后执行 `JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn -B -ntp -Dcontract.strict=true clean test`，退出码 0，BUILD SUCCESS，Total time 05:41 min）：62 个测试类、**386 用例：386 通过、0 失败、0 错误、0 跳过**；真实 MySQL 16 类 / 81 用例全部通过，内存 HTTP 18 类 / 162 用例通过，其他 28 类 / 143 用例通过。
  - 证据：日志 `.scratch/equipops-java-reduction/round3-vm-mvn.log`；Surefire XML `.scratch/equipops-java-reduction/round3-vm-reports/`（62 份，汇总一致）。
  - 上一轮补充的真实 MySQL 唯一键冲突分支用例 `ManualReportMySqlIntegrationTest.duplicateActiveDedupKeyRaceUpdatesEquipmentEventTimesInMysql` 仍存在且在本轮 VM XML 中通过（该类 6 个用例全部通过）。
- 相对上一轮 377 用例：本轮 **+9**（`AuthHttpIntegrationTest` 8 → 13，+5；`AssertionStrictnessTest` 9 → 13，+4），无原有场景/断言删除。新增负向用例覆盖三组指定标记场景、错误信封字段/类型、追踪头缺失/非法、畸形响应及领域整型同值异型。
- 根目录静态检查全部退出码 0：`node scripts/verify_hash_vectors.mjs`（25 vectors）、`node tooling/context-check/check.mjs`（13 个 Context Pack）、`node tooling/contract-check/check.mjs`（36 operations / 20 idempotent writes / 4 role projections / 27 error codes）、`npm --prefix tooling/contract-check run lint`、`git diff --check`、`git diff --cached --check`、`git diff --check 070833b`。

### 5. 本轮行数变化（按 spec 口径，含未跟踪新增 Java 文件）

| 组 | 基线 `070833b` | `9dbd747`（上轮结束） | 本轮结束 | 相对基线 | 相对 `9dbd747` |
| --- | --- | --- | --- | --- | --- |
| 生产 | 210 / 16,352 | 212 / 16,333 | 212 / 16,333 | -19（-0.1%） | 0 |
| 测试 | 81 / 40,501 | 92 / 33,191 | 92 / 33,546 | -6,955（-17.2%） | +355 |
| 合计 | 291 / 56,853 | 304 / 49,524 | 304 / 49,879 | -6,974（-12.3%） | +355 |

- 相对 `9dbd747` 的 +355 行中，137 行为恢复基线分段空行，218 行为本轮安全断言、负向测试与领域类型断言代码；生产代码本轮 0 变化。精简比例相对基线仍为 12.3%，未追求 50% 行数指标。

### 6. 剩余风险与合并建议

- Windows 本机 81 个真实 MySQL 用例因无 Docker 跳过且未计入通过；已由 VM 真实 MySQL 8.4.13 全量 81/81 通过补齐证据。
- 解析失败异常为保护敏感信息，主动丢弃了原始 Jackson 异常消息（可能回显响应片段），保留异常类型名、行列位置和栈帧；如需完整原始解析消息，应在受控环境本地复现而非在测试失败信息中回显。
- `DomainAssertions` 领域 Map 整型比较现在依赖包装类型完全一致（整数版本号为 Integer、`long` ID 为 Long）；已核查全部现有调用点，后续新增领域审计字段需按生产实际包装类型传入期望值，JSON/JDBC 断言边界保持不变。
- 未推送远程、未合并 `main`、未改写 Git 历史、未删除旧证据；本轮改动将在验收通过后仅作为本地提交保存。
- **合并建议**：**建议合并**。三组问题均已修复并由新增负向测试证明（修复前 9 项失败、修复后全部通过），Windows 305/305 可运行用例与 VM 386/386 全量用例通过，静态检查及基线 diff 检查通过，生产代码无变化。
