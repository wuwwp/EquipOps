# 技术栈版本核对报告

> 核对日期：2026-12-19
> 依据：`README.md`、`docs/design.md` §7（技术栈（一期））、§9（编码前放行门）
> 原则：只记录实际查询/解析得到的证据，不凭记忆断言。所有查询在当日网络环境下执行。

## 核对方法

- **Maven 制品**：查询 Maven Central `maven-metadata.xml` / POM，并在临时目录（仓库外）用真实 `pom.xml` + `mvn -B -ntp dependency:resolve` 实际解析整套 Java 依赖（Java 21 + Maven 3.9.16）。
- **npm 制品**：请求 `https://registry.npmjs.org/<pkg>/<version>` 并读取 `engines` / `peerDependencies`。
- **PyPI 制品**：请求 `https://pypi.org/pypi/<pkg>/<version>/json` 并读取 `requires_python`。
- **发布物/服务端**：GitHub Releases API、python.org Releases API、Adoptium API、MySQL 官方文档站点。
- **本机环境**：`java -version`、`mvn -version`、`node -v`、`docker --version`、`python --version`。

临时验证用 `pom.xml` 的关键依赖（其余由 Spring Boot BOM 管理）：

```xml
<parent>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-parent</artifactId>
  <version>4.2.1</version>
</parent>
<properties><java.version>21</java.version></properties>
<dependencies>
  spring-boot-starter-webmvc / oauth2-resource-server / actuator
  com.baomidou:mybatis-plus-spring-boot4-starter:3.5.19
  com.mysql:mysql-connector-j (runtime)
  org.flywaydb:flyway-core / flyway-mysql
  org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.0
  org.apache.tika:tika-core:3.4.0
  com.google.zxing:core:3.5.4
  org.testcontainers:testcontainers-mysql:2.0.5 (test)
  spring-boot-starter-test (test)
</dependencies>
```

执行结果：`BUILD SUCCESS`（`dependency:resolve` 耗时约 41 秒），关键解析版本：

```text
org.springframework.boot:spring-boot:jar:4.2.1
org.springframework.security:spring-security-core:jar:7.2.1
org.springframework.security:spring-security-oauth2-resource-server:jar:7.2.1
com.baomidou:mybatis-plus-spring-boot4-starter:jar:3.5.19
com.mysql:mysql-connector-j:jar:26.10.0          (Boot BOM 管理)
org.flywaydb:flyway-core:jar:12.11.0
org.flywaydb:flyway-mysql:jar:12.11.0
org.springdoc:springdoc-openapi-starter-webmvc-ui:jar:3.3.0
org.apache.tika:tika-core:jar:3.4.0
com.google.zxing:core:jar:3.5.4
org.testcontainers:testcontainers-mysql:jar:2.0.5
```

## 核对结果

| 组件 | 文档版本 | 验证方式 / 命令 | 证据链接或输出摘要 | 结论 | 若不可用的兼容候选版本 |
|---|---|---|---|---|---|
| Java | 21 LTS | 本机 `java -version`；Adoptium `available_releases` API | 本机 `Temurin-21.0.13+9 (build 21.0.13+9-LTS)`；API `available_lts_releases` 含 21；Oracle 下载页 HTTP 200 | 可用 | — |
| Spring Boot | 4.2.1 | Maven Central metadata；临时 pom 实际解析 | `release=4.2.1`；`spring-boot-starter-webmvc` / `oauth2-resource-server` / `actuator` 的 4.2.1 POM 均 HTTP 200；解析得到 `spring-boot:4.2.1`、`spring-framework:7.1.1`、`mysql-connector-j:26.10.0` | 可用 | — |
| MyBatis-Plus | 3.5.19 | Maven Central metadata；POM 检查；临时 pom 解析 | `mybatis-plus-core` 与各 starter 均有 3.5.19；Boot 4 适配坐标为 `mybatis-plus-spring-boot4-starter`（POM 基于 Boot 4.1.0 依赖管理，`mybatis-spring:4.1.0`），在 Boot 4.2.1 下解析成功；`spring-boot3-starter` 面向 Boot 3.5.9 | 可用（Boot 4 须用 `spring-boot4-starter` 坐标） | — |
| Spring Security | 7.2.1 | Maven Central metadata；Boot 4.2.1 BOM；临时 pom 解析 | `spring-security-core` metadata `release=7.2.1`；Boot 4.2.1 BOM `<spring-security.version>7.2.1</spring-security.version>` 与文档一致；解析出 `spring-security-oauth2-resource-server:7.2.1` | 可用 | — |
| MySQL | 8.4 LTS | MySQL 官方文档站点 | `dev.mysql.com/doc/refman/8.4/en/` 标题为 MySQL 8.4 Reference Manual 且页面标注 LTS；Release Notes 覆盖 8.4.0–8.4.13；下载页显示 MySQL Community Server 8.4.13.1 | 可用（服务端版本已证实）；**Docker 镜像 tag/digest 待验证（门三）** | — |
| Flyway | 12.11.0 | Maven Central metadata；Boot 4.2.1 BOM；临时 pom 解析 | `flyway-core` / `flyway-mysql` 均有 12.11.0；Boot BOM `<flyway.version>12.11.0</flyway.version>`；解析得到 12.11.0（注：上游最新已是 13.15.0，文档版本仍在 Maven Central 可得且由 BOM 锁定） | 可用 | — |
| springdoc-openapi | 3.3.0 | Maven Central metadata；POM；临时 pom 解析 | `springdoc-openapi-starter-webmvc-ui` metadata `release=3.3.0`；父 POM 使用 `spring-boot-starter-parent:4.2.0`；在 Boot 4.2.1 下解析成功 | 可用 | — |
| Apache Tika | 3.4.0 | Maven Central metadata；jar HEAD；临时 pom 解析 | metadata 含 `3.4.0`；`tika-core-3.4.0.jar` HTTP 200；解析得到 3.4.0 | 可用 | — |
| ZXing | 3.5.4 | Maven Central metadata；临时 pom 解析 | `com.google.zxing:core` metadata `release=3.5.4`；解析得到 `core:3.5.4` | 可用 | — |
| Testcontainers MySQL | 2.0.5 | Maven Central metadata；BOM 检查；临时 pom 解析 | 旧坐标 `org.testcontainers:mysql` 仅到 `1.21.4`，**没有 2.0.5**；Testcontainers 2.x 坐标为 `org.testcontainers:testcontainers-mysql:2.0.5`，在 Boot 4.2.1 BOM `<testcontainers.version>2.0.5</testcontainers.version>` 管理中，解析成功 | 可用（须改用 `testcontainers-mysql` 坐标；本机未安装 Docker，容器实际启动待验证） | 若需旧坐标则最高 `1.21.4`（不推荐，回退主版本） |
| Maven | 3.9.16 | 本机 `mvn -version`；Maven Central metadata；Apache 官网下载页 | 本机 `Apache Maven 3.9.16`；`apache-maven` metadata 含 3.9.16；`apache-maven-3.9.16-bin.zip` HTTP 200；官网下载页显示 3.9.16；实际构建即用该版本完成 | 可用 | — |
| Vue | 3.5.47 | npm registry | `registry.npmjs.org/vue/3.5.47` HTTP 200；`peerDependencies.typescript="*"` | 可用 | — |
| Vite | 7.3.8 | npm registry | `registry.npmjs.org/vite/7.3.8` HTTP 200；`engines.node="^20.19.0 || >=22.12.0"`，本机 Node v26.15.0 满足 | 可用 | — |
| Element Plus | 2.14.10 | npm registry | `registry.npmjs.org/element-plus/2.14.10` HTTP 200；`peerDependencies.vue="^3.3.7"`，与 Vue 3.5.47 兼容 | 可用 | — |
| Vant | 4.10.2 | npm registry | `registry.npmjs.org/vant/4.10.2` HTTP 200；`peerDependencies.vue="^3.0.0"`，与 Vue 3.5.47 兼容 | 可用 | — |
| ECharts | 6.1.0 | npm registry | `registry.npmjs.org/echarts/6.1.0` HTTP 200 | 可用 | — |
| Axios | 1.22.0 | npm registry | `registry.npmjs.org/axios/1.22.0` HTTP 200 | 可用 | — |
| Python | 3.12 | python.org Releases API；本机 `python --version` | API 返回 3.12.x 共 17 个已发布版本，最新补丁 3.12.16；**本机未安装 Python**（`python` 为 Microsoft Store 占位别名，无法运行） | 可用（官方发布已证实；本机运行时未实测） | 补丁建议锁定到当时最新 3.12.x（当前 3.12.16） |
| FastAPI | 0.168.3 | PyPI JSON | `pypi.org/pypi/fastapi/0.168.3/json` HTTP 200；`requires_python=">=3.11"`，与 Python 3.12 兼容 | 可用 | — |
| LangChain | 1.7.0 | PyPI JSON | `pypi.org/pypi/langchain/1.7.0/json` HTTP 200；`requires_python=">=3.11.0,<4.0.0"`，与 Python 3.12 兼容 | 可用 | — |
| Uvicorn | 0.58.0 | PyPI JSON | `pypi.org/pypi/uvicorn/0.58.0/json` HTTP 200；`requires_python=">=3.11"` | 可用 | — |
| Pydantic | 2.14.4 | PyPI JSON | `pypi.org/pypi/pydantic/2.14.4/json` HTTP 200；`requires_python=">=3.10"` | 可用 | — |
| pytest | 9.2.0 | PyPI JSON | `pypi.org/pypi/pytest/9.2.0/json` HTTP 200；`requires_python=">=3.10"` | 可用 | — |
| httpx | 0.29.0 | PyPI JSON | `pypi.org/pypi/httpx/0.29.0/json` HTTP 200；`requires_python=">=3.10"` | 可用 | — |
| Docker Compose | v5.8.1 | GitHub Releases API | `GET /repos/docker/compose/releases/tags/v5.8.1` HTTP 200：`tag_name=v5.8.1`、`published_at=2026-11-27T13:24:04Z`、`prerelease=false`，为当前最新正式发布；**本机未安装 Docker**（`docker: command not found`），运行未实测 | 可用（发布已确认；本机运行时待验证） | — |

## 失败项与待验证项

1. **Docker Hub / registry-1.docker.io 不可达**：`hub.docker.com` 与 `registry-1.docker.io` 均连接超时，无法核对 `mysql:8.4` 镜像 tag 及 digest；本机无 `docker` 命令，也无法拉取验证。按 §9 门三，镜像 tag 与基础镜像 digest 仍需在可访问 Docker 的环境验证并写入交付物。
2. **Testcontainers 坐标差异（非版本失败，但需改实现写法）**：Testcontainers 2.0.5 的 MySQL 模块坐标是 `org.testcontainers:testcontainers-mysql:2.0.5`；文档写成“Testcontainers MySQL 2.0.5”不构成错误，但若按 1.x 习惯写 `org.testcontainers:mysql` 会解析失败。
3. **MyBatis-Plus 的 Boot 4 坐标**：文档写“MyBatis-Plus 3.5.19”可解析，但必须选择 `mybatis-plus-spring-boot4-starter`；`mybatis-plus-spring-boot3-starter` 面向 Boot 3.5.9。
4. **本机缺少 Python 与 Docker**：Python 3.12 及 PyPI 包的版本存在性、`requires_python` 已证实，但未在本机实际 `pip install` / 启动；Docker Compose 与 MySQL 容器同样未实测运行。建议在门三/门六的真实环境补齐运行时验证。
5. **未执行前端实际安装**：npm 六个包已通过 registry 元数据核对版本、`engines` 与 `peerDependencies`，但未生成 `package-lock.json`（属于门三交付物，本次不生成）。

## 结论摘要

- 文档 §7 列出的全部目标版本在对应官方仓库/发布渠道中均存在（无“需替换”项）。
- Java 侧整套依赖已用真实临时 pom 在 Java 21 + Maven 3.9.16 下解析通过（`BUILD SUCCESS`），且 Spring Security 7.2.1、Flyway 12.11.0、Testcontainers 2.0.5 与 Spring Boot 4.2.1 BOM 管理版本一致。
- 仍需在后续门禁中补齐：Docker 镜像 tag/digest（Docker Hub 当前网络不可达）、Python/Docker 运行时实测、前端锁文件与依赖兼容性矩阵。
- 本次核对不修改任何现有设计文档，也不生成锁文件或运行时工程资产。
