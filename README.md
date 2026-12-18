# EquipOps · 设备故障应急台

> 面向中小制造工厂的设备运维与故障应急平台。
>
> **状态：设计阶段（草案）。** 设计基线正在整理中，业务代码尚未开始。

## 项目简介

EquipOps 面向中小制造工厂的设备维修与故障应急场景，覆盖“故障报修 / 模拟设备告警 → 工单 → 派工 → 安全许可 → 维修 / 备件 → 验收 → 关单 → 可靠性报表”的完整闭环。

Java 后端负责业务状态、备件、安全许可、SLA、权限与审计；Python AI 助手只提供只读的诊断建议，基于有许可的文档检索，给出引用和依据标签。AI 助手不改工单状态、不动库存、不控制设备。

## 计划能力

- **设备台账与二维码**：一机一档，扫码进入现场报修/验收页面。
- **工单状态机**：派工、接单、维修、暂停、返工、验收、关单。
- **安全许可闸门**：上锁挂牌（LOTO）、能源隔离、资质、批准版作业指导书；结果为 `阻断(HOLD)` / `待审批(APPROVAL_REQUIRED)` / `放行(RELEASE)`。
- **备件管理**：预占、发料、补货、退库；库存不能为负；并发发料条件校验。
- **SLA 与停机**：可配置响应/解决时限，暂停停表，MTTR 报表。
- **AI 诊断助手（只读）**：SQLite FTS5 本地检索手册/历史，带引用、依据标签；低依据转维修主管复核。
- **电脑端 + 手机 H5**：维修主管/备件员用电脑端；操作工/维修工用手机 H5。

## 架构（计划）

```mermaid
flowchart LR
    Operator[操作工 / 维修工 H5] --> Web[电脑端 / 手机 H5]
    Supervisor[维修主管 / 备件员] --> Web
    Simulator[告警模拟器] --> API[Java 后端<br/>Spring Boot 4.2.1]
    Web --> API
    API --> DB[(MySQL 8.4)]
    API --> Agent[Python AI 助手<br/>FastAPI + LangChain]
    Agent --> FTS[(SQLite FTS5<br/>本地知识索引)]
    Agent -. 只读工具 .-> API
```

## 计划技术栈

| 层 | 技术栈 |
|---|---|
| Java 后端 | Java 21 LTS、Spring Boot 4.2.1、MyBatis-Plus 3.5.19、Spring Security 7.2.1（OAuth2 Resource Server / JWT）、MySQL 8.4 LTS、Flyway 12.11.0、springdoc-openapi 3.3.0 |
| 前端 | Vue 3.5、Vite 7.3、TypeScript、Element Plus 2.14（电脑端）、Vant 4.10（H5）、ECharts、Axios |
| AI 助手 | Python 3.12、FastAPI 0.168、LangChain 1.7（单次编排）、SQLite FTS5 / BM25 |
| 部署 | Docker Compose、Nginx、HTTPS；Actuator + Micrometer |

## 计划目录结构

```text
equipops/
├─ README.md
├─ LICENSE
├─ NOTICE
├─ .gitignore
├─ backend/        # Java 后端（Spring Boot）
├─ frontend/       # Vue 3 电脑端 + H5
├─ agent/          # Python AI 助手
├─ docs/           # 公开设计/架构/测试文档
├─ scripts/        # 种子数据 / 告警模拟 / 评测脚本
└─ tests/          # 金标工单 / E2E / RAG 评测夹具
```

## 文档

- [设计基线（草案）](docs/design.md)

## 数据与许可

- 演示数据均为合成数据（模拟设备、告警、工单、备件）。
- 可引入有公开许可的文档并保留署名（如 MIT-0 样例、CC BY-SA 数据集）。
- 版权设备手册**不会**在本仓库重新分发。
- 第三方数据许可在适用时记录在 `NOTICE` 中。

## 路线图

1. 设计基线：状态机、数据模型、API 契约、测试夹具、评测集。
2. Java 后端：设备台账、工单状态机、派工、安全许可、备件、SLA、审计。
3. 前端：电脑端工作台与手机 H5。
4. AI 助手：本地 FTS 检索、带引用的建议、评测脚本。
5. 部署与加固：Docker Compose、Nginx/HTTPS、监控、负载/内存检查。

## 许可

MIT — 见 [LICENSE](LICENSE)。
