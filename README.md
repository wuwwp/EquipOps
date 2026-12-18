# EquipOps · 设备故障应急台

> Equipment maintenance and fault response platform for small and mid-size manufacturing plants.
>
> **Status: Design phase (draft).** The design baseline is being finalized; production code has not started yet.

## Overview

EquipOps is a maintenance and fault-response platform for small and mid-size manufacturing plants. It covers the full loop from fault report / simulated equipment alarm to work order, dispatch, safety permit, repair, spare parts, acceptance, close-out, and reliability reporting.

The Java backend owns business state, spare parts, safety permits, SLA, RBAC, and audit. A small Python AI assistant provides read-only diagnosis suggestions grounded in licensed documentation, with citations and evidence labels. The AI assistant never changes work-order state, inventory, or equipment.

## Planned Capabilities

- **Equipment ledger & QR identity** — one record per machine, QR entry for on-site reporting.
- **Work-order state machine** — dispatch, accept, repair, pause, rework, acceptance, close.
- **Safety permit gate** — LOTO, energy isolation, qualification, approved work instruction; `HOLD` / `APPROVAL_REQUIRED` / `RELEASE`.
- **Spare parts** — reservation, issue, restock, return, non-negative stock, atomic updates.
- **SLA & downtime** — configurable response/resolution targets, pause-aware clocks, MTTR reporting.
- **AI diagnosis assistant (read-only)** — manual/history retrieval via SQLite FTS5, citations, evidence labels, low-confidence human review.
- **PC + H5** — PC console for supervisors/storekeepers; mobile H5 for operators/technicians.

## Architecture (planned)

```mermaid
flowchart LR
    Operator[Operator / Technician H5] --> Web[PC Console / H5]
    Supervisor[Supervisor / Storekeeper] --> Web
    Simulator[Alarm Simulator] --> API[Java Backend<br/>Spring Boot 4.2.1]
    Web --> API
    API --> DB[(MySQL 8.4)]
    API --> Agent[Python Agent<br/>FastAPI + LangChain]
    Agent --> FTS[(SQLite FTS5<br/>local knowledge index)]
    Agent -. read-only tools .-> API
```

## Tech Stack (planned)

| Layer | Stack |
|---|---|
| Java backend | Java 21 LTS, Spring Boot 4.2.1, MyBatis-Plus 3.5.19, Spring Security 7.2.1 (OAuth2 Resource Server / JWT), MySQL 8.4 LTS, Flyway 12.11.0, springdoc-openapi 3.3.0 |
| Frontend | Vue 3.5, Vite 7.3, TypeScript, Element Plus 2.14 (PC), Vant 4.10 (H5), ECharts, Axios |
| AI assistant | Python 3.12, FastAPI 0.168, LangChain 1.7 (single orchestration), SQLite FTS5 / BM25 |
| Ops | Docker Compose, Nginx, HTTPS; Actuator + Micrometer |

## Repository Layout (planned)

```text
equipops/
├─ README.md
├─ LICENSE
├─ NOTICE
├─ .gitignore
├─ backend/        # Java backend (Spring Boot)
├─ frontend/       # Vue 3 console + H5
├─ agent/          # Python AI assistant
├─ docs/           # public design/architecture/testing docs
├─ scripts/        # seed / alarm simulator / evaluation scripts
└─ tests/          # golden work orders / E2E / RAG evaluation fixtures
```

## Documentation

- [Design Baseline (Draft)](docs/design.md)

## Data & Licensing

- Demo data is synthetic (simulated equipment, alarms, work orders, spare parts).
- Public/licensed documentation may be indexed with attribution (e.g., MIT-0 samples, CC BY-SA datasets).
- Copyrighted equipment manuals are **not** redistributed in this repository.
- Third-party data licenses are listed in `NOTICE` when applicable.

## Roadmap

1. Design baseline: state machine, data model, API contract, test fixtures, evaluation sets.
2. Java backend: equipment ledger, work-order state machine, dispatch, safety permit, spare parts, SLA, audit.
3. Frontend: PC console and mobile H5.
4. AI assistant: local FTS retrieval, citation-bound suggestions, evaluation harness.
5. Deployment and hardening: Docker Compose, Nginx/HTTPS, monitoring, load/memory checks.

## License

MIT — see [LICENSE](LICENSE).
