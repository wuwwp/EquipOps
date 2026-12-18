# EquipOps Design Baseline (Draft)

> Status: **Draft — design in progress.** This document describes the planned business scope, state machine, domain rules, AI boundaries, and test approach before implementation starts.
>
> Version: 0.1-draft · 2026-12-18

## 1. Scope

- One manufacturing plant, three workshops, one equipment category in the first release: **air compressors** (10–20 units).
- Four roles: **operator**, **technician**, **maintenance supervisor**, **storekeeper**.
- Work-order source: manual report (QR / web / mobile) and simulated sensor alarm. No real PLC/SCADA integration; the alarm simulator emits the same JSON contract a real gateway would.
- Out of scope for phase 1: motors, gear pumps, preventive-maintenance plans, inspections, multi-tenant SaaS, billing, procurement, ERP/MES integration, native mobile apps, multi-agent orchestration.

## 2. Roles and Responsibilities

| Role | Channel | Main actions |
|---|---|---|
| Operator | Mobile H5 | Scan equipment QR, report fault (photos), accept/reject repair |
| Technician | Mobile H5 | Accept work order, pre-work safety confirmation, repair log, request spare parts, submit acceptance |
| Maintenance supervisor | PC console | Dispatch, transfer approval, duplicate handling, safety-permit approval, close work order, reports |
| Storekeeper | PC console | Stock, confirm reservation, issue/return parts, restock |

All safety approvals in phase 1 are performed by the maintenance supervisor. Authorization is enforced by the backend; hiding buttons is not a security control.

## 3. Work-Order State Machine

```text
pending_dispatch → assigned → accepted → in_progress → pending_acceptance → pending_close → completed

accepted        → paused → in_progress      (safety permit released; no repair cycle before pause)
in_progress     → paused → in_progress      (same repair cycle continues; pause seconds accumulate)
pending_acceptance → returned → in_progress (new repair cycle, is_rework = true)
pending_dispatch / assigned / accepted / paused (no repair cycle yet) → cancelled
```

Key definitions:

- **Safety permit** is a separate result object, not a work-order status: `HOLD` (blocker), `APPROVAL_REQUIRED` (pending approval), `RELEASE`. Every evaluation is versioned. Only `RELEASE` allows entry to `in_progress`.
- **Repair cycle** represents one complete repair attempt: from the first entry to `in_progress` until `pending_acceptance`. Pause does not end the cycle; `pause_seconds` accumulates. Rework creates a new cycle with `is_rework = true`. `MTTR = average(ended_at - started_at - pause_seconds)`.
- **SLA class** is snapshotted at work-order creation from `equipment.criticality`. Changing priority does not recalculate deadlines. Response SLA: creation → `accepted`; resolution SLA: creation → `pending_acceptance`; paused time is excluded.
- **Pause reasons** in phase 1: `waiting_parts`, `other`.

## 4. Business Rules

### 4.1 Duplicate Work Orders

- A single open work order is allowed per `equipment + standard fault type code` (e.g., fault code E057 / high exhaust temperature maps to `overheat`).
- While an open work order exists, new reports/alarms for the same equipment and fault **merge into the original** as source events; they do not create a second work order.
- A new work order can be created only after the original is completed or cancelled. A different fault type code can create a new work order.
- MySQL enforces uniqueness with a generated `active_dedup_key` column (dedup key for open statuses, `NULL` otherwise) plus a unique index. Concurrent creation returns the existing open work order (HTTP 200) after the first successful create (HTTP 201).
- `work_order_source_event` is one-to-many and unique on `(source_type, source_event_id)`. Duplicate event → HTTP 200 with `duplicate=true` and the existing work order; same event id with a different `payload_hash` → HTTP 409.

### 4.2 Safety Permit Gate

- **Blockers → HOLD**: LOTO (lockout/tagout), energy-isolation verification, technician qualification, approved work instruction, critical-equipment safety permit approval.
- **Pending approval → APPROVAL_REQUIRED**: shutdown window not approved, emergency-work escalation not completed. These are approved by the maintenance supervisor in phase 1.
- **Release → RELEASE**: all blockers cleared and no pending approvals.
- Missing spare parts are **not** a safety-permit approval; they put the work order into `paused` (`waiting_parts`).
- Any change or approval triggers a **full re-evaluation** of all checks, producing a new permit version.
- Low-risk rule (fixed in phase 1): `equipment.criticality = C` and not marked critical/high-risk uses a simplified check; A/B classes use the full permit.

### 4.3 Spare Parts

- Quantities: `on_hand_quantity`, `reserved_quantity`, `available_quantity = on_hand - reserved`, `issued_quantity`, `returned_quantity`; reservations also track `released_quantity`.
- Reservation does not reduce `on_hand`; it increases `reserved` atomically when available ≥ requested quantity.
- Issue is an atomic conditional update: issued quantity ≤ remaining reservation (`quantity - issued_quantity - released_quantity`) and ≤ `on_hand_quantity`. Concurrent issues against one reservation succeed once; the other returns 409.
- Restock (`receive`) increases `on_hand` and writes a stock movement plus audit log. It does **not** automatically continue a paused work order; a technician/supervisor explicitly resumes it after parts are available and the safety permit is re-checked.
- Cancellation/merge releases active reservations (`released_quantity`), and already-issued parts go through return flow.
- Stock cannot be negative; direct stock edits are forbidden. Closing a work order is rejected with 409 if active/partially issued reservations remain.

### 4.4 Downtime and Acceptance

- Downtime starts from the earliest fault/alarm time when the report is marked as downtime (or the alarm is a downtime alarm).
- One active downtime per equipment. Additional work orders for other faults attach to the existing downtime through `downtime_work_order` (primary/linked/merged); the start time remains the earliest.
- Downtime ends when the last active linked work order is accepted; operator acceptance with no other unfinished work orders also sets equipment back to `running` and moves the work order to `pending_close`.
- Supervisor closes the work order after reviewing completion evidence. Completed work orders are immutable; corrections are stored as separate correction records.
- Idempotency: create, accept, reserve, issue, return, acceptance, close, and cancel require `Idempotency-Key`, scoped by `(actor, endpoint, key)` and kept 24 hours. Same key + same body replays the first response (`Idempotent-Replay: true`); same key + different body returns 409. State/concurrency conflicts also return 409.

## 5. AI Assistant Boundary

- The assistant is available only during `in_progress`; it is a single orchestration (local retrieval + one model call), with read-only tools.
- Retrieval: persistent SQLite FTS5 / BM25, filtered by `equipment_type = air_compressor` through a join with the document table. No vector database, RRF, or reranker in phase 1.
- Output: possible causes, repair steps, spare-part suggestions, citations (document id, page, section, snippet), and an evidence label: `sufficient`, `limited`, `needs_human_review`, or `no_relevant_evidence`. No citation → no percentage shown.
- The UI shows two separate blocks: **Manual excerpt (local retrieval)** and **AI suggestion (licensed external-ready corpus only)**.
- The assistant never changes work-order state, closes orders, modifies stock, controls equipment, or invents evidence.
- Licensing: documents carry `license_status` (`confirmed` / `review_required` / `local_only`) and `license_tag` (`external_ok` / `local_only`). Only `confirmed + external_ok` content may be placed in a model prompt. Copyrighted manuals stay local-only for retrieval/display and are not sent to third-party models. `review_required` defaults to local-only until verified.

## 6. Testing and Acceptance Plan

- **Rule tests**: state transitions, repair-cycle model, concurrent accept/reserve/issue/create, non-negative stock, safety blocking, duplicate/merge rules, acceptance/rework, SLA clocks with an injectable clock, permissions (401/403/404/409/400), idempotency.
- **End-to-end scenarios (5)**: normal repair; accepted-but-missing-part → pause → first repair cycle; acceptance rework; duplicate alarm; LOTO `HOLD` → fix → re-evaluate. A separate test covers `APPROVAL_REQUIRED` approve/reject.
- **Golden work orders**: 20 cases with expected final state, safety result, stock, audit, and notification.
- **AI RAG evaluation**: 50 questions (about 80% Chinese) using only `confirmed + external_ok` corpus; citation accuracy = matched questions ÷ 50 ≥ 90%; low-evidence routing to human = 100%. A separate local-manual retrieval test covers `local_only` documents and is not counted in AI citation accuracy.
- **Leakage control**: 20% of cases/documents are held out from the retrieval index for evaluation; questions are paraphrased.
- **Fault injection**: tool timeout, 429, 500, invalid parameters, empty retrieval, insufficient parts.
- Evaluation reports record model name/version, prompt hash, corpus version/hash, evaluation script version, random seed, dependency versions, and Docker image digests.

## 7. Technology Stack (Phase 1)

- Java 21 LTS; Spring Boot 4.2.1; `spring-boot-starter-webmvc`; MyBatis-Plus 3.5.19; Spring Security 7.2.1 with OAuth2 Resource Server (Nimbus JWT); MySQL 8.4 LTS; Flyway 12.11.0; springdoc-openapi 3.3.0; Actuator + Micrometer.
- Vue 3.5 + Vite 7.3 + TypeScript + Element Plus 2.14 (PC) + Vant 4.10 (H5) + ECharts.
- Python 3.12 + FastAPI 0.168.3 + LangChain 1.7.0 (single orchestration) + Uvicorn 0.58.0 + SQLite FTS5.
- Docker Compose + Nginx (HTTPS); 2C4G target deployment with memory limits.
- Deliberately excluded in phase 1: Redis, MQ, MQTT, SSE, vector databases, RRF/rerank, workflow engines, Spring AI, native apps, multi-tenant SaaS.

## 8. Licensing and Data

- Synthetic demo data only; no real customer/employee data.
- Publicly licensed sample documents (e.g., MIT-0 maintenance samples) and CC BY-SA datasets may be indexed with attribution and share-alike compliance.
- Copyrighted equipment manuals are not redistributed and are used only for local reference; they are not sent to external model providers.
- `NOTICE` lists third-party licenses and attributions.

## 9. Open Design Items (Draft)

- Finalize data model DDL and API contracts.
- Finalize notification strategy, SLA values per class, and report definitions.
- Finalize the 20 golden work orders, 50 AI evaluation questions, and local manual retrieval test fixtures.
- Verify MySQL 8.4 migration, Testcontainers, Docker Compose, and memory footprint on a 2C4G host.
- Confirm license status of datasets before including them in the formal AI evaluation set.
