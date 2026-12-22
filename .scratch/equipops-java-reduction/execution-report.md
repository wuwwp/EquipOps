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
- 工单（workorder 4 文件）：`WorkOrderQueryHttpIntegrationTest` 1,043 → 863；`WorkOrderQueryMySqlIntegrationTest` 810 → 676；`WorkOrderDispatchAcceptHttpIntegrationTest` 681 → 543；`WorkOrderDispatchAcceptMySqlIntegrationTest` 661 → 527。合计 3,195 → 2,609（-18.3%）。HTTP 迁入 `InMemoryHttpTestSupport`，MySQL 迁入 `MySqlTestSupport`；保留角色投影字段集断言、C-01/C-01b 并发与严格请求校验。Query HTTP 8 个/ Dispatch 4 个用例名称不变。验证：两 HTTP 类 13 通过 / 0 失败 / 0 跳过；MySQL 编译通过、运行跳过（待验）。
- 共享与测试支撑（shared 20 文件 + testsupport）：shared 3,678 → 3,297（-10.4%）；testsupport 3,872 → 3,734（-3.6%；含新增 `InMemoryIntegrationTestConfig` 公共基类抽取）。`NoBodyEndpointsHttpIntegrationTest`、`ApiMediaPathIntegrationTest`、`ApiMediaContextPathIntegrationTest` 迁入共享基类，媒体类型/过滤器矩阵保留。**该批次完成后执行全量严格测试：367 通过 / 0 失败 / 0 错误 / 80 跳过（MySQL，无 Docker），BUILD SUCCESS。**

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
- 验证：`mvn.cmd -B -ntp '-Dtest=LoginRateLimiterTest,AlarmRateLimiterTest,AuthServiceTest,AuthHttpIntegrationTest,AlarmIntakeHttpIntegrationTest,OpenApiContractConsistencyTest' '-Dcontract.strict=true' test`，38 通过 / 0 失败 / 0 跳过；随后全量严格测试（工单 04 共享批次之后）367 通过 / 0 失败 / 80 跳过。覆盖第 10/11 次、跨窗口、并发、不同用户名/IP、锁定、重置与审计断言。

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
- 本机结果：**367 用例，Failures 0，Errors 0，Skipped 80**（与基线用例总数一致，无测试删除）；80 跳过均为 `@Testcontainers(disabledWithoutDocker = true)` 真实 MySQL 类（本机无 Docker/MySQL）。日志：`.scratch/equipops-java-reduction/final-mvn.log`；Surefire XML 归档：`.scratch/equipops-java-reduction/final-reports/`。
- VM 全量严格测试（完整验收）：将当前工作区（含未跟踪新增源码与测试，共生产 212 / 测试 88 个 Java 文件）同步到 VM `/home/wwp/equipops-java-reduction`，在 `backend/` 执行 `JAVA_HOME=/opt/jdk-21 /opt/maven/bin/mvn -B -ntp -Dcontract.strict=true clean test`；环境为 Ubuntu、Docker 29.9.2、`mysql:8.4`（实际 mysqld 8.4.13，镜像 `sha256:a0225d1ea6631c8bc2385dc4c2faba17bbf1834ecf369e1659a9a382bd8d5dd7`）、JDK 21.0.13.1、Maven 3.9.16；2026-12-22 运行完成，退出码 0，BUILD SUCCESS，Total time 05:47 min。
- VM 结果：**367 用例，Failures 0，Errors 0，Skipped 0**；61 份 Surefire XML 汇总一致；80 个真实 MySQL/Testcontainers 用例全部执行并通过，覆盖 `fencingOwnerLostRollsBackReceiveAndReserveInMysql` 两次故障回滚与审计无残留、`JdbcIntakeRepository.updateEquipmentEventTimes` 唯一键冲突分支及全部实库迁移/并发/回滚用例。日志：`.scratch/equipops-java-reduction/vm-full-mvn.log`；Surefire XML 归档：`.scratch/equipops-java-reduction/vm-full-reports/`。
- 根目录检查（全部退出码 0）：`verify_hash_vectors`（25 vectors）、`context-check`（13 个工单 Context Pack）、`contract-check`（36 operations / 20 idempotent writes / 4 role projections / 27 error codes）、`npm --prefix tooling/contract-check run lint`、`git diff --check`、`git diff --cached --check`。
- 场景与断言核对：E2E-01~05、A-01、C-01/C-01b、C-02~C-19、I-01~I-06、固定种子随机库存不变量、跨表回滚与锁顺序测试均保留；20 个需幂等键写接口、4 种角色投影、27 个错误码契约检查通过；严格 JSON/非法 UTF-8/媒体类型/权限/审计/幂等重放与冲突矩阵逐项保留。唯一结构性变化：`ReservationConflictHttpIntegrationTest` 合并 2 组参数化入口（原 2×2 例改为 1×4 参数），调用总数仍为 23，场景与 1205/1213 输入均保留；其余测试方法名不变。
- 历史结果对照：本机基线为 367 用例 / 287 通过 / 80 跳过；VM 全量本轮为 367 / 0 / 0 / 0，与历史完整结果 367 / 0 / 0 / 0 一致。
- 是否完成全量验收：**是**。本机可运行范围与 VM 真实 MySQL 全量范围均通过；不再有待验的 Testcontainers/MySQL 用例。

### 回退情况

- 未发生需要整体回退的批次；各模块小步改动均在目标测试通过后保留。库存试点先单独验证再推广到其他模块；生产 05/06 改动在共享与模块测试之后执行并随最终全量测试复核。无用户已有修改受影响（起点仅未跟踪规划文档）。
