# Playbook：系统总览

<!-- doc-meta
summary: 新任务先建立系统全貌：运行时组件、核心数据流、代码地图与实现边界。执行前先读本文 Context Pack。
tags: playbook, overview, architecture, routing
-->

## 适用任务

首次进入仓库、跨模块改动、需要确认组件/数据流/当前边界，或判断某需求是否属于后续未实现能力。

## Context Pack

### 必读

- `docs/architecture.md#3. 核心数据流`
- `docs/architecture.md#4. 代码地图`
- `docs/architecture.md#5. 当前实现边界`

### 按需

- `docs/architecture.md#2. 运行时组件`
- `docs/design.md#3. 工单状态机`
- `docs/design.md#7. 技术栈（一期）`
- `docs/status.md#1. 当前已实现范围`
- `docs/domain-model.md#work_order（工单）`

### 明确不读

- `docs/archive/` 下全部历史报告与已完成方案。
- `.scratch/` 未跟踪草稿与历史 Context Pack。
- 其他 Playbook 的详细 Context Pack（除非本次任务位于该领域）。

## 执行要点

- 先按 [status.md](../status.md) 确认能力是否已经实现；边界表与 [api/work-orders-future.md](../api/work-orders-future.md) 中未实现设计不得按现行契约验收。
- 后端在 `backend/`（Spring Boot），Agent 在 `agent/`（FastAPI），前端在 `frontend/`（Vue 3），部署在 `compose.yaml` / `observability/` / `scripts/`。
- 大多数任务应直接进入对应领域 Playbook，不要只停留在本文。

## 验证

- 只做理解/评审：无需运行代码；引用结论前核对 `docs/status.md` 或对应现行小节。
- 涉及文件改动：按任务所属 Playbook 的“验证”执行，并运行文档检查（见 [docs-governance.md](docs-governance.md)）。