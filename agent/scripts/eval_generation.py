"""Real-model generation & citation evaluation for EquipOps AI MVP.

Runs the actual AgentService (retrieval + prompt budget + allowlist gate + real LLM
through LangChainModelClient + output/citation validation) on the frozen 50 in-index
and 20 holdout questions. Grading is deterministic against frozen gold citations and
structured output fields; no second LLM is used as judge.

Secrets: reads LLM_API_KEY (or Qwen fallback) from the process environment and never
prints or writes it.
"""
from __future__ import annotations

import argparse
import dataclasses
import hashlib
import json
import os
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.config import Settings  # noqa: E402
from app.retrieval import Retriever  # noqa: E402
from app.service import AgentService  # noqa: E402
from app.tokenizer import normalize_text  # noqa: E402

FAULT_CODES = {"overheat", "low_pressure", "oil_leak", "vibration", "noise", "other"}


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    return [
        json.loads(line)
        for line in path.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]


def map_fault(category: str) -> str:
    value = category[8:] if category.startswith("control_") else category
    return value if value in FAULT_CODES else "other"


def build_request(
    row: dict[str, Any], fault: str, parts: list[dict[str, Any]] | None = None
) -> dict[str, Any]:
    return {
        "budget_ms": 90000,
        "context_version": "ai-context-v1",
        "query": row["question"],
        "work_order": {
            "id": 0,
            "order_no": f"EVAL-{row['id']}",
            "status": "in_progress",
            "fault_type_code": fault,
            "fault_type_name": fault,
            "description": row["question"],
            "is_downtime": True,
        },
        "equipment": {
            "asset_code": "CP-EVAL-01",
            "name": "评测空压机",
            "equipment_type": "air_compressor",
            "workshop": "一车间",
            "location": "评测工位",
            "criticality": "B",
        },
        "telemetry": {
            "available": False,
            "online": False,
            "stale": False,
            "simulated": False,
            "note": "评测无实时遥测",
        },
        "events": [],
        "current_repair": {},
        "history": [],
        "parts": [dict(part) for part in (parts or [])],
    }


def displayed_violations(
    result: dict[str, Any], allowlist_entries: dict[str, dict[str, Any]]
) -> list[str]:
    """Verify every user-visible citation is sent, allowlisted and hash-consistent."""
    violations: list[str] = []
    sent_ids = set(result.get("sent_chunk_ids") or [])
    for citation in result.get("citations") or []:
        cid = citation.get("citation_id")
        chunk_id = citation.get("chunk_id")
        if chunk_id not in sent_ids:
            violations.append(f"{cid}:not_sent")
            continue
        entry = allowlist_entries.get(str(chunk_id))
        if entry is None:
            violations.append(f"{cid}:not_allowlisted")
            continue
        if citation.get("license_status") != "confirmed" or citation.get("license_tag") != "external_ok":
            violations.append(f"{cid}:license")
        if entry.get("text_hash") != citation.get("text_hash") or entry.get("file_hash") != citation.get("file_hash"):
            violations.append(f"{cid}:entry_hash_mismatch")
        excerpt = citation.get("excerpt") or ""
        expected_hash = hashlib.sha256(normalize_text(excerpt).encode("utf-8")).hexdigest()
        if expected_hash != citation.get("excerpt_hash"):
            violations.append(f"{cid}:excerpt_hash")
    return violations


def is_cited_valid(record: dict[str, Any]) -> bool:
    return bool(
        record.get("status") == "succeeded"
        and record.get("causes")
        and record.get("steps")
        and all(
            isinstance(item.get("citation_ids"), list) and len(item["citation_ids"]) > 0
            for item in list(record.get("causes") or []) + list(record.get("steps") or [])
        )
        and not record.get("displayed_violations")
    )


def resolve_gold_chunk_groups(retriever: Retriever, row: dict[str, Any]) -> list[list[str]]:
    """Resolve optional equivalent-gold groups; each group needs one cited chunk."""
    resolved: list[list[str]] = []
    for group in row.get("gold_citation_groups") or []:
        resolved.append(retriever.resolve_stable_citations(group))
    return resolved


def is_gold_hit(record: dict[str, Any]) -> bool:
    """Primary citation metric: required gold citations displayed, no violations,
    with at least one non-empty cause or step.

    When `gold_chunk_groups` is present, each group is an any-of set and at least
    one chunk from every group must be displayed.
    """
    out = set(record.get("output_chunk_ids") or [])
    groups = [set(group) for group in (record.get("gold_chunk_groups") or []) if group]
    if groups:
        gold_satisfied = all(bool(group & out) for group in groups)
    else:
        gold = set(record.get("gold_chunk_ids") or [])
        gold_satisfied = bool(gold) and gold <= out
    return bool(
        record.get("status") == "succeeded"
        and gold_satisfied
        and (record.get("causes") or record.get("steps"))
        and not record.get("displayed_violations")
    )


def is_exact_gold(record: dict[str, Any]) -> bool:
    """Conservative lower bound: displayed citation chunk set equals gold set."""
    gold = set(record.get("gold_chunk_ids") or [])
    out = set(record.get("output_chunk_ids") or [])
    return bool(
        record.get("status") == "succeeded"
        and gold
        and out == gold
        and not record.get("displayed_violations")
    )


def is_empty_answer(record: dict[str, Any]) -> bool:
    return bool(
        record.get("status") == "succeeded"
        and not record.get("causes")
        and not record.get("steps")
        and not record.get("part_suggestions")
        and not record.get("citations")
    )


def compact_result(
    row: dict[str, Any], split: str, gold_ids: list[str], result: dict[str, Any],
    wall_ms: int, violations: list[str], gold_chunk_groups: list[list[str]] | None = None,
) -> dict[str, Any]:
    citations = [
        {
            "citation_id": c.get("citation_id"),
            "chunk_id": c.get("chunk_id"),
            "doc_id": c.get("doc_id"),
            "page": c.get("page"),
            "title": c.get("title"),
            "license_tag": c.get("license_tag"),
        }
        for c in (result.get("citations") or [])
    ]
    output_chunk_ids = [c["chunk_id"] for c in citations if c.get("chunk_id")]
    causes = result.get("causes") or []
    steps = result.get("steps") or []
    parts = result.get("part_suggestions") or []
    return {
        "id": row["id"],
        "split": split,
        "category": row["category"],
        "question": row["question"],
        "expected_answer": row.get("expected_answer"),
        "gold_chunk_ids": gold_ids,
        "gold_chunk_groups": gold_chunk_groups or [],
        "status": result.get("status"),
        "evidence_label": result.get("evidence_label"),
        "evidence_conflict": bool(result.get("evidence_conflict")),
        "error_code": result.get("error_code"),
        "skip_reason": result.get("skip_reason"),
        "license_validation": result.get("license_validation"),
        "attempt_count": result.get("attempt_count"),
        "usage": result.get("usage"),
        "wall_ms": wall_ms,
        "latency_ms": result.get("latency_ms"),
        "stage_timings": result.get("stage_timings"),
        "prompt_hash": result.get("prompt_hash"),
        "sent_chunk_ids": result.get("sent_chunk_ids") or [],
        "output_chunk_ids": output_chunk_ids,
        "citations": citations,
        "causes": causes,
        "steps": steps,
        "part_suggestions": parts,
        "part_suggestion_drops": result.get("part_suggestion_drops") or [],
        "displayed_violations": violations,
        "model_citation_stats": result.get("model_citation_stats") or {"raw_total": 0, "invalid": 0},
    }


def pct(numerator: float, denominator: float) -> float | None:
    return round(numerator / denominator, 4) if denominator else None


def p95(values: list[int]) -> int | None:
    if not values:
        return None
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, int(len(ordered) * 0.95))]


def base_metrics(rows: list[dict[str, Any]]) -> dict[str, Any]:
    return {
        "total": len(rows),
        "status_counts": {
            s: sum(1 for r in rows if r.get("status") == s)
            for s in sorted({str(r.get("status")) for r in rows})
        },
        "evidence_label_counts": {
            s: sum(1 for r in rows if r.get("evidence_label") == s)
            for s in sorted({str(r.get("evidence_label")) for r in rows})
        },
        "error_codes": {
            s: sum(1 for r in rows if r.get("error_code") == s)
            for s in sorted({str(r.get("error_code")) for r in rows if r.get("error_code")})
        },
        "wall_ms_p50": sorted(r["wall_ms"] for r in rows)[len(rows) // 2] if rows else None,
        "wall_ms_p95": p95([r["wall_ms"] for r in rows]),
        "total_wall_ms": sum(r["wall_ms"] for r in rows),
        "attempts": sum(r.get("attempt_count") or 0 for r in rows),
        "prompt_tokens": sum((r.get("usage") or {}).get("prompt_tokens", 0) for r in rows),
        "completion_tokens": sum((r.get("usage") or {}).get("completion_tokens", 0) for r in rows),
    }


def aggregate(records: list[dict[str, Any]]) -> dict[str, Any]:
    in_index = [r for r in records if r["split"] == "in_index"]
    unanswerable = [r for r in records if r["split"] == "holdout_unanswerable"]
    control = [r for r in records if r["split"] == "holdout_control"]

    in_base = base_metrics(in_index)
    precision_num = sum(
        len(set(r["output_chunk_ids"]) & set(r["gold_chunk_ids"])) for r in in_index
    )
    precision_den = sum(len(set(r["output_chunk_ids"])) for r in in_index)
    # Unique citation entries: output_chunk_ids is already unique per service output.
    in_metrics = {
        **in_base,
        "tsr_count": sum(1 for r in in_index if is_cited_valid(r)),
        "tsr_rate": pct(sum(1 for r in in_index if is_cited_valid(r)), len(in_index)),
        "citation_gold_hit_count": sum(1 for r in in_index if is_gold_hit(r)),
        "citation_gold_hit_rate": pct(sum(1 for r in in_index if is_gold_hit(r)), len(in_index)),
        "citation_exact_match_count": sum(1 for r in in_index if is_exact_gold(r)),
        "citation_exact_match_rate": pct(sum(1 for r in in_index if is_exact_gold(r)), len(in_index)),
        "citation_precision_numerator": precision_num,
        "citation_precision_denominator": precision_den,
        "citation_precision": pct(precision_num, precision_den),
        "raw_citation_total": sum((r.get("model_citation_stats") or {}).get("raw_total", 0) for r in in_index),
        "raw_citation_invalid": sum((r.get("model_citation_stats") or {}).get("invalid", 0) for r in in_index),
    }
    in_metrics["raw_invalid_rate"] = pct(in_metrics["raw_citation_invalid"], in_metrics["raw_citation_total"])

    control_precision_num = sum(
        len(set(r["output_chunk_ids"]) & set(r["gold_chunk_ids"])) for r in control
    )
    control_precision_den = sum(len(set(r["output_chunk_ids"])) for r in control)
    no_evidence_unanswerable = [
        r for r in unanswerable
        if r.get("status") == "succeeded" and r.get("evidence_label") == "no_evidence"
        and is_empty_answer(r)
    ]
    empty_unanswerable = [r for r in unanswerable if is_empty_answer(r)]
    false_answers = [
        r for r in unanswerable
        if r.get("status") == "succeeded" and (r.get("causes") or r.get("steps") or r.get("citations"))
    ]
    validation_failures = [
        r for r in unanswerable if r.get("status") != "succeeded" or r.get("error_code")
    ]
    control_empty = [r for r in control if is_empty_answer(r)]
    holdout_metrics = {
        **base_metrics(unanswerable + control),
        "unanswerable": len(unanswerable),
        "no_evidence_refusal_count": len(no_evidence_unanswerable),
        "no_evidence_refusal_rate": pct(len(no_evidence_unanswerable), len(unanswerable)),
        "empty_answer_count": len(empty_unanswerable),
        "empty_answer_rate": pct(len(empty_unanswerable), len(unanswerable)),
        "false_answer_count": len(false_answers),
        "false_answer_rate": pct(len(false_answers), len(unanswerable)),
        "validation_failure_count": len(validation_failures),
        "validation_failure_rate": pct(len(validation_failures), len(unanswerable)),
        "answerable_control": len(control),
        "control_gold_hit_count": sum(1 for r in control if is_gold_hit(r)),
        "control_gold_hit_rate": pct(sum(1 for r in control if is_gold_hit(r)), len(control)),
        "control_complete_answer_count": sum(
            1 for r in control
            if is_gold_hit(r) and r.get("causes") and r.get("steps")
        ),
        "control_complete_answer_rate": pct(
            sum(1 for r in control if is_gold_hit(r) and r.get("causes") and r.get("steps")),
            len(control),
        ),
        "control_exact_match_count": sum(1 for r in control if is_exact_gold(r)),
        "control_exact_match_rate": pct(sum(1 for r in control if is_exact_gold(r)), len(control)),
        "control_empty_refusal_count": len(control_empty),
        "control_precision": pct(control_precision_num, control_precision_den),
        "rejection_precision_strict": pct(
            len(no_evidence_unanswerable),
            len(no_evidence_unanswerable) + sum(
                1 for r in control
                if r.get("status") == "succeeded" and r.get("evidence_label") == "no_evidence"
            ),
        ),
        "rejection_precision_empty": pct(
            len(empty_unanswerable), len(empty_unanswerable) + len(control_empty)
        ),
        "raw_citation_total": sum((r.get("model_citation_stats") or {}).get("raw_total", 0) for r in unanswerable + control),
        "raw_citation_invalid": sum((r.get("model_citation_stats") or {}).get("invalid", 0) for r in unanswerable + control),
    }
    holdout_metrics["raw_invalid_rate"] = pct(
        holdout_metrics["raw_citation_invalid"], holdout_metrics["raw_citation_total"]
    )

    total_raw = sum((r.get("model_citation_stats") or {}).get("raw_total", 0) for r in records)
    total_invalid = sum((r.get("model_citation_stats") or {}).get("invalid", 0) for r in records)
    total_displayed = sum(len(r.get("citations") or []) for r in records)
    total_violations = sum(len(r.get("displayed_violations") or []) for r in records)
    all_metrics = base_metrics(records)
    return {
        **all_metrics,
        "in_index": in_metrics,
        "holdout": holdout_metrics,
        "raw_citation_total": total_raw,
        "raw_citation_invalid": total_invalid,
        "raw_invalid_rate": pct(total_invalid, total_raw),
        "displayed_citation_total": total_displayed,
        "displayed_violation_total": total_violations,
        "displayed_violation_rate": pct(total_violations, total_displayed),
        "pre_validation_fabricated_rate": pct(total_invalid, total_raw),
        "post_validation_violation_rate": pct(total_violations, total_displayed),
    }


def build_report(records: list[dict[str, Any]], model_name: str, api_base: str, retriever: Retriever | None,
                 in_index_count: int, holdout_count: int, holdout_unanswerable: int, holdout_control: int) -> dict[str, Any]:
    meta = retriever.meta() if retriever is not None else {}
    return {
        "schema": "equipops-ai-generation-eval-v1",
        "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "model": model_name,
        "api_base": api_base,
        "temperature": 0,
        "index_version": meta.get("index_version") or "31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043",
        "tokenizer_version": meta.get("tokenizer_version") or "zh-domain-v2",
        "dataset": {
            "in_index": in_index_count,
            "holdout": holdout_count,
            "holdout_unanswerable": holdout_unanswerable,
            "holdout_control": holdout_control,
        },
        "method": {
            "runner": "AgentService real model (retrieval + budget + allowlist + LLM + validation)",
            "grading": "deterministic against frozen gold citations; no LLM judge",
            "citation_gold_hit": "status=succeeded, all required gold chunk ids present in displayed citations, non-empty causes or steps, zero displayed citation violations (primary)",
            "citation_exact_match": "displayed citation chunk set exactly equals gold chunk set (conservative extra-citation check)",
            "citation_precision": "output citation chunk ids in gold set / all output citation chunk ids",
            "tsr": "status=succeeded, non-empty causes & steps with non-empty citation ids, zero displayed citation violations",
            "no_evidence_refusal": "status=succeeded, evidence_label=no_evidence, empty causes/steps/part_suggestions/citations",
            "empty_answer": "status=succeeded with empty causes/steps/part_suggestions/citations (regardless label; reported separately from strict no_evidence)",
            "false_answer": "status=succeeded on an unanswerable question with any cause/step/citation displayed",
            "validation_failure": "status!=succeeded or error_code present; never counted as correct refusal",
        },
        "metrics": aggregate(records),
        "question_results": records,
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--raw", default=str(ROOT / "data" / "generation_eval_results.jsonl"))
    parser.add_argument("--out", default=str(ROOT / "data" / "generation_eval_report.json"))
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--from-raw", action="store_true", help="recompute report from existing raw JSONL without model calls")
    parser.add_argument("--ids", default="", help="comma-separated question IDs for a subset gate run")
    args = parser.parse_args()

    raw_path = Path(args.raw)
    out_path = Path(args.out)
    in_index_rows = load_jsonl(ROOT / "evals" / "in_index_50.jsonl")
    holdout_rows = load_jsonl(ROOT / "evals" / "holdout_20.jsonl")

    if args.from_raw:
        records = load_jsonl(raw_path)
        raw_in = sum(1 for r in records if r.get("split") == "in_index")
        raw_control = sum(1 for r in records if r.get("split") == "holdout_control")
        raw_unanswerable = sum(1 for r in records if r.get("split") == "holdout_unanswerable")
        report = build_report(
            records,
            os.getenv("LLM_MODEL") or "qwen-flash",
            os.getenv("LLM_API_BASE") or "https://ws-hq0t1m9rw95cloea.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
            None,
            raw_in,
            raw_control + raw_unanswerable,
            raw_unanswerable,
            raw_control,
        )
        out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print("REPORT_WRITTEN " + str(out_path), flush=True)
        print(json.dumps(report["metrics"], ensure_ascii=False, indent=2), flush=True)
        return

    api_key = os.getenv("LLM_API_KEY") or os.getenv("Qwen") or ""
    api_base = os.getenv("LLM_API_BASE") or ""
    model_name = os.getenv("LLM_MODEL") or "qwen-flash"
    if not api_key or not api_base:
        raise SystemExit("missing LLM_API_KEY/Qwen or LLM_API_BASE")
    os.environ["LLM_API_KEY"] = api_key
    os.environ["LLM_API_BASE"] = api_base
    os.environ["LLM_MODEL"] = model_name
    os.environ["LLM_TIMEOUT_SECONDS"] = os.getenv("LLM_TIMEOUT_SECONDS", "30")
    os.environ["LLM_MAX_CONCURRENCY"] = os.getenv("LLM_MAX_CONCURRENCY", "2")

    settings = dataclasses.replace(
        Settings.from_env(ROOT),
        llm_generation_fallback_model=None,
        llm_judge_model=None,
        llm_judge_fallback_model=None,
    )
    if not settings.model_configured:
        raise SystemExit("model is not configured")
    retriever = Retriever(settings.db_path)
    service = AgentService(settings, retriever=retriever)
    allowlist_payload = json.loads(settings.allowlist_path.read_text(encoding="utf-8"))
    allowlist_entries = {entry["chunk_id"]: entry for entry in allowlist_payload.get("entries", [])}

    jobs: list[tuple[str, dict[str, Any]]] = [("in_index", r) for r in in_index_rows]
    jobs += [
        ("holdout_unanswerable" if not r.get("answerable") else "holdout_control", r)
        for r in holdout_rows
    ]
    if args.ids:
        wanted = {item.strip() for item in args.ids.split(",") if item.strip()}
        available = {row["id"] for _, row in jobs}
        unknown = sorted(wanted - available)
        if unknown:
            raise SystemExit("unknown question ids: " + ", ".join(unknown))
        jobs = [job for job in jobs if job[1]["id"] in wanted]

    raw_path.parent.mkdir(parents=True, exist_ok=True)
    records: list[dict[str, Any]] = []
    done_ids: set[str] = set()
    if args.resume and raw_path.exists():
        for line in raw_path.read_text(encoding="utf-8").splitlines():
            if line.strip():
                item = json.loads(line)
                records.append(item)
                done_ids.add(item["id"])

    print(
        f"eval start model={model_name} index={retriever.meta().get('index_version')} "
        f"questions={len(jobs)} resume_done={len(done_ids)}",
        flush=True,
    )
    bad_request_streak = 0
    with raw_path.open("a" if args.resume and raw_path.exists() else "w", encoding="utf-8") as raw_file:
        if not (args.resume and raw_path.exists()):
            done_ids = set()
            records = []
        for idx, (split, row) in enumerate(jobs, start=1):
            if row["id"] in done_ids:
                continue
            gold_ids = retriever.resolve_stable_citations(row.get("gold_citations") or [])
            gold_groups = resolve_gold_chunk_groups(retriever, row)
            fault = map_fault(row["category"])
            request = build_request(row, fault)
            started = time.perf_counter()
            try:
                result = service.advise(request)
            except Exception as exc:
                result = {
                    "status": "failed",
                    "evidence_label": "manual_review_required",
                    "evidence_conflict": False,
                    "error_code": f"EVAL_EXCEPTION:{type(exc).__name__}",
                    "skip_reason": str(exc)[:200],
                    "causes": [],
                    "steps": [],
                    "part_suggestions": [],
                    "citations": [],
                    "sent_chunk_ids": [],
                    "sent_chunks": [],
                    "model_citation_stats": {"raw_total": 0, "invalid": 0},
                    "attempt_count": 0,
                }
            wall_ms = int((time.perf_counter() - started) * 1000)
            violations = displayed_violations(result, allowlist_entries)
            record = compact_result(row, split, gold_ids, result, wall_ms, violations, gold_chunk_groups=gold_groups)
            raw_file.write(json.dumps(record, ensure_ascii=False) + "\n")
            raw_file.flush()
            records.append(record)
            extra = ""
            if split == "in_index":
                extra = f" gold={len(gold_ids)} cit_match={is_gold_hit(record)} exact={is_exact_gold(record)}"
            elif split == "holdout_unanswerable":
                extra = f" refusal={is_empty_answer(record)} label={record['evidence_label']}"
            else:
                extra = f" control_gold={is_gold_hit(record)}"
            print(
                f"[{idx}/{len(jobs)}] {row['id']} {split} status={record['status']} "
                f"label={record['evidence_label']} err={record['error_code']} "
                f"wall={wall_ms}ms citations={len(record['output_chunk_ids'])}{extra}",
                flush=True,
            )
            if record["error_code"] == "MODEL_BAD_REQUEST":
                bad_request_streak += 1
                if bad_request_streak >= 2:
                    print("aborting: repeated MODEL_BAD_REQUEST (check key/base url)", flush=True)
                    break
            else:
                bad_request_streak = 0

    in_count = sum(1 for split, _ in jobs if split == "in_index")
    unanswerable_count = sum(1 for split, _ in jobs if split == "holdout_unanswerable")
    control_count = sum(1 for split, _ in jobs if split == "holdout_control")
    report = build_report(
        records,
        model_name,
        api_base,
        retriever,
        in_count,
        unanswerable_count + control_count,
        unanswerable_count,
        control_count,
    )
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print("REPORT_WRITTEN " + str(out_path), flush=True)
    print(json.dumps(report["metrics"], ensure_ascii=False, indent=2), flush=True)


if __name__ == "__main__":
    main()