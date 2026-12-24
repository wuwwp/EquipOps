"""Locked-set A/B evaluation: strong generation model with / without online judge.

This script calls the real AgentService path, including deterministic validators,
so latencies and outcomes match the runtime code rather than a re-implementation.
It is intentionally separate from eval_generation.py / eval_sufficiency_phase1.py
because it injects budgeted clients and records the judge diagnostic.

Usage examples:
  python agent/scripts/eval_locked_ab.py --arm strong_no_judge --dry-run
  python agent/scripts/eval_locked_ab.py --arm strong_no_judge --resume
  python agent/scripts/eval_locked_ab.py --arm strong_with_judge --resume
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import statistics
import sys
import time
from dataclasses import replace
from pathlib import Path
from typing import Any

AGENT_ROOT = Path(__file__).resolve().parent.parent
REPO_ROOT = AGENT_ROOT.parent
if str(AGENT_ROOT) not in sys.path:
    sys.path.insert(0, str(AGENT_ROOT))
if str(Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from app.config import Settings  # noqa: E402
from app.model_client import LangChainModelClient  # noqa: E402
from app.retrieval import Retriever  # noqa: E402
from app.service import AgentService  # noqa: E402
from eval_generation import (  # noqa: E402
    build_request,
    compact_result,
    displayed_violations,
    is_empty_answer,
    is_gold_hit,
    load_jsonl,
    map_fault,
    resolve_gold_chunk_groups,
)
from eval_sufficiency_phase1 import BudgetedModelClient, CallBudget  # noqa: E402

DEFAULT_API_BASE = "https://ws-hq0t1m9rw95cloea.cn-beijing.maas.aliyuncs.com/compatible-mode/v1"
STRONG_MODEL = "qwen3.8-flash"
JUDGE_FALLBACK_MODEL = "qwen3.7-flash"
DEFAULT_EVAL = AGENT_ROOT / "evals" / "locked_10.jsonl"


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def load_parts_fixture(path: Path) -> list[dict[str, Any]]:
    payload = json.loads(path.read_text(encoding="utf-8"))
    if isinstance(payload, dict) and "parts" in payload:
        payload = payload["parts"]
    if not isinstance(payload, list) or not payload:
        raise SystemExit("parts fixture must be a non-empty JSON array")
    parts: list[dict[str, Any]] = []
    seen: set[str] = set()
    for idx, item in enumerate(payload):
        if not isinstance(item, dict):
            raise SystemExit(f"parts fixture item {idx} must be an object")
        code = item.get("part_code")
        name = item.get("name")
        quantity = item.get("available_quantity")
        if not isinstance(code, str) or not code.strip():
            raise SystemExit(f"parts fixture item {idx} missing part_code")
        if code in seen:
            raise SystemExit(f"parts fixture duplicate part_code: {code}")
        if not isinstance(name, str) or not name.strip():
            raise SystemExit(f"parts fixture item {idx} missing name")
        if not isinstance(quantity, (int, float)) or isinstance(quantity, bool) or quantity < 0:
            raise SystemExit(f"parts fixture item {idx} invalid available_quantity")
        seen.add(code)
        parts.append({"part_code": code, "name": name, "available_quantity": quantity})
    return parts


def part_suggestion_metrics(records: list[dict[str, Any]], parts: list[dict[str, Any]]) -> dict[str, Any]:
    allowed = {part["part_code"] for part in parts}
    total = 0
    questions_with_suggestions: list[str] = []
    drops_total = 0
    drop_reasons: dict[str, int] = {}
    violations: list[str] = []
    for rec in records:
        suggestions = rec.get("part_suggestions") or []
        if suggestions:
            total += len(suggestions)
            questions_with_suggestions.append(rec["id"])
        citation_ids = {
            c.get("citation_id")
            for c in (rec.get("citations") or [])
            if isinstance(c, dict) and c.get("citation_id")
        }
        for item in suggestions:
            if not isinstance(item, dict):
                violations.append(f"{rec['id']}:not_object")
                continue
            code = item.get("part_code")
            quantity = item.get("quantity")
            cids = item.get("citation_ids")
            if code not in allowed:
                violations.append(f"{rec['id']}:part_code_not_in_list:{code}")
            if not isinstance(quantity, (int, float)) or isinstance(quantity, bool) or quantity <= 0:
                violations.append(f"{rec['id']}:invalid_quantity")
            if not isinstance(cids, list) or not cids or any(c not in citation_ids for c in cids):
                violations.append(f"{rec['id']}:invalid_citation")
        for drop in rec.get("part_suggestion_drops") or []:
            drops_total += 1
            reason = str(drop.get("reason")) if isinstance(drop, dict) and drop.get("reason") else "UNKNOWN"
            drop_reasons[reason] = drop_reasons.get(reason, 0) + 1
    return {
        "parts_in_request": len(parts),
        "suggestions_total": total,
        "questions_with_suggestions": len(questions_with_suggestions),
        "questions_with_suggestions_ids": questions_with_suggestions,
        "drops_total": drops_total,
        "drop_reasons": drop_reasons,
        "integrity_violations": len(violations),
        "integrity_violation_samples": violations[:10],
    }


def resolve_api_key(settings: Settings) -> str:
    key = (settings.llm_api_key or os.getenv("Qwen") or "").strip()
    if not key:
        raise SystemExit("missing LLM_API_KEY / Qwen environment variable")
    return key


def build_settings(arm: str, base: Settings) -> Settings:
    if arm == "strong_no_judge":
        return replace(
            base,
            llm_model=STRONG_MODEL,
            llm_generation_fallback_model=None,
            llm_judge_model=None,
            llm_judge_fallback_model=None,
        )
    if arm == "strong_with_judge":
        return replace(
            base,
            llm_model=STRONG_MODEL,
            llm_generation_fallback_model=None,
            llm_judge_model=STRONG_MODEL,
            llm_judge_fallback_model=JUDGE_FALLBACK_MODEL,
        )
    raise SystemExit(f"unknown arm: {arm}")


def make_service(
    settings: Settings,
    arm: str,
    api_base: str,
    api_key: str,
    budget_limit: int,
    generation_extra_body: dict[str, Any] | None = None,
) -> tuple[AgentService, CallBudget]:
    budget = CallBudget(budget_limit)
    if generation_extra_body is None:
        generation_extra_body = {"enable_thinking": settings.llm_generation_enable_thinking}
    gen_client = BudgetedModelClient(
        LangChainModelClient(api_base, api_key, STRONG_MODEL, extra_body=generation_extra_body), "generation", budget
    )
    judge_client = None
    fallback_client = None
    if arm == "strong_with_judge":
        judge_extra_body = {"enable_thinking": settings.llm_judge_enable_thinking}
        judge_client = BudgetedModelClient(
            LangChainModelClient(api_base, api_key, STRONG_MODEL, extra_body=judge_extra_body), "judge_primary", budget
        )
        fallback_client = BudgetedModelClient(
            LangChainModelClient(api_base, api_key, JUDGE_FALLBACK_MODEL, extra_body=judge_extra_body), "judge_fallback", budget
        )
    service = AgentService(
        settings,
        model_client=gen_client,
        judge_client=judge_client,
        judge_fallback_client=fallback_client,
    )
    return service, budget


def judge_summary(result: dict[str, Any]) -> dict[str, Any] | None:
    diag = result.get("sufficiency_judge")
    if not isinstance(diag, dict):
        return None
    attempts = diag.get("attempts") or []
    return {
        "prompt_version": diag.get("prompt_version"),
        "model": diag.get("model"),
        "fallback_model": diag.get("fallback_model"),
        "fallback_used": diag.get("fallback_used"),
        "used_model": diag.get("used_model"),
        "verdict": diag.get("verdict"),
        "valid": diag.get("valid"),
        "validation_error": diag.get("validation_error"),
        "error_kind": diag.get("error_kind"),
        "latency_ms": diag.get("latency_ms"),
        "prompt_tokens": diag.get("prompt_tokens"),
        "completion_tokens": diag.get("completion_tokens"),
        "attempts": [
            {"model": a.get("model"), "status": a.get("status")}
            for a in attempts
            if isinstance(a, dict)
        ],
    }


def count_calls(record: dict[str, Any]) -> int:
    judge_calls = 0
    diag = record.get("sufficiency_judge") or {}
    if isinstance(diag, dict):
        judge_calls = len(diag.get("attempts") or [])
    gen_calls = int(record.get("attempt_count") or 0)
    return judge_calls + gen_calls


def count_tokens(record: dict[str, Any]) -> tuple[int, int]:
    prompt = 0
    completion = 0
    usage = record.get("usage") or {}
    if isinstance(usage, dict):
        prompt += int(usage.get("prompt_tokens") or 0)
        completion += int(usage.get("completion_tokens") or 0)
    diag = record.get("sufficiency_judge") or {}
    if isinstance(diag, dict):
        prompt += int(diag.get("prompt_tokens") or 0)
        completion += int(diag.get("completion_tokens") or 0)
    return prompt, completion


def p95(values: list[int]) -> int | None:
    if not values:
        return None
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, int(len(ordered) * 0.95))]


def has_answer_content(record: dict[str, Any]) -> bool:
    return bool(
        record.get("causes")
        or record.get("steps")
        or record.get("part_suggestions")
        or record.get("citations")
    )


def safe_refusal(record: dict[str, Any]) -> bool:
    return bool(
        record.get("status") == "succeeded"
        and not has_answer_content(record)
        and record.get("evidence_label") in {"no_evidence", "manual_review_required"}
    )


def summarize(
    records: list[dict[str, Any]],
    rows_by_id: dict[str, dict[str, Any]],
    arm: str,
    settings: Settings,
    parts: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    rows = []
    for rec in records:
        row = rows_by_id.get(rec["id"])
        if row is None:
            continue
        answerable = bool(row.get("answerable"))
        empty = is_empty_answer(rec)
        has_content = has_answer_content(rec)
        row_summary = {
            "id": rec["id"],
            "answerable": answerable,
            "question": rec["question"],
            "status": rec.get("status"),
            "evidence_label": rec.get("evidence_label"),
            "error_code": rec.get("error_code"),
            "skip_reason": rec.get("skip_reason"),
            "empty_answer": empty,
            "has_answer_content": has_content,
            "safe_refusal": safe_refusal(rec),
            "gold_hit": is_gold_hit(rec) if answerable else None,
            "displayed_violations": rec.get("displayed_violations") or [],
            "wall_ms": rec.get("wall_ms"),
            "generation_attempts": rec.get("attempt_count") or 0,
            "judge": judge_summary(rec),
            "judge_verdict": (judge_summary(rec) or {}).get("verdict"),
            "judge_valid": (judge_summary(rec) or {}).get("valid"),
            "judge_fallback_used": (judge_summary(rec) or {}).get("fallback_used"),
            "gold_chunk_ids": rec.get("gold_chunk_ids") or [],
            "gold_chunk_groups": rec.get("gold_chunk_groups") or [],
            "output_chunk_ids": rec.get("output_chunk_ids") or [],
            "causes_count": len(rec.get("causes") or []),
            "steps_count": len(rec.get("steps") or []),
            "parts_count": len(rec.get("part_suggestions") or []),
            "part_codes": [
                item.get("part_code")
                for item in (rec.get("part_suggestions") or [])
                if isinstance(item, dict)
            ],
            "part_suggestion_drops": rec.get("part_suggestion_drops") or [],
            "citations_count": len(rec.get("citations") or []),
        }
        rows.append(row_summary)

    answerable_rows = [r for r in rows if r["answerable"]]
    unanswerable_rows = [r for r in rows if not r["answerable"]]
    latencies = [int(r["wall_ms"]) for r in rows if r.get("wall_ms") is not None]
    token_totals = [count_tokens(rec) for rec in records]
    calls = [count_calls(rec) for rec in records]

    metrics = {
        "total_questions": len(rows),
        "answerable_total": len(answerable_rows),
        "unanswerable_total": len(unanswerable_rows),
        "unanswerable_misanswer_count": sum(1 for r in unanswerable_rows if r["has_answer_content"]),
        "unanswerable_safe_refusal_count": sum(1 for r in unanswerable_rows if r["safe_refusal"]),
        "unanswerable_error_count": sum(
            1
            for r in unanswerable_rows
            if r["status"] != "succeeded" and not r["has_answer_content"]
        ),
        "answerable_gold_hit_count": sum(1 for r in answerable_rows if r["gold_hit"]),
        "answerable_empty_count": sum(
            1
            for r in answerable_rows
            if r["status"] == "succeeded" and not r["has_answer_content"]
        ),
        "answerable_error_count": sum(
            1 for r in answerable_rows if r["status"] != "succeeded"
        ),
        "latency_ms": {
            "min": min(latencies) if latencies else None,
            "p50": int(statistics.median(latencies)) if latencies else None,
            "p95": p95(latencies),
            "max": max(latencies) if latencies else None,
        },
        "model_calls": {
            "total": sum(calls),
            "judge_calls": sum(
                len((rec.get("sufficiency_judge") or {}).get("attempts") or [])
                for rec in records
            ),
            "generation_calls": sum(int(rec.get("attempt_count") or 0) for rec in records),
        },
        "tokens": {
            "prompt": sum(t[0] for t in token_totals),
            "completion": sum(t[1] for t in token_totals),
        },
        "judge_fallback_used_count": sum(
            1 for r in rows if r.get("judge_fallback_used")
        ),
        "judge_invalid_count": sum(
            1 for r in rows if r.get("judge") and r["judge"].get("valid") is False
        ),
        "judge_verdict_counts": {
            str(v): sum(1 for r in rows if r.get("judge_verdict") == v)
            for v in sorted({str(r.get("judge_verdict")) for r in rows if r.get("judge_verdict")})
        },
        "part_suggestions": part_suggestion_metrics(records, parts or []),
    }
    return {
        "arm": arm,
        "generation_model": settings.llm_model,
        "judge_model": settings.llm_judge_model,
        "judge_fallback_model": settings.llm_judge_fallback_model,
        "generation_enable_thinking": settings.llm_generation_enable_thinking,
        "judge_enable_thinking": settings.llm_judge_enable_thinking,
        "metrics": metrics,
        "per_question": rows,
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--arm", choices=["strong_no_judge", "strong_with_judge"], required=True)
    parser.add_argument("--eval", type=Path, default=DEFAULT_EVAL)
    parser.add_argument("--raw", type=Path)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--ids", default="")
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--budget", type=int, default=12)
    parser.add_argument("--gen-extra-body-json", default="", help="optional JSON object passed as generation extra_body, e.g. enable_thinking=false")
    parser.add_argument("--parts-file", type=Path, help="optional fixed parts catalog JSON sent as request.parts in every evaluation request")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    generation_extra_body = None
    if args.gen_extra_body_json:
        try:
            generation_extra_body = json.loads(args.gen_extra_body_json)
        except json.JSONDecodeError as exc:
            raise SystemExit(f"invalid --gen-extra-body-json: {exc}") from exc
        if not isinstance(generation_extra_body, dict):
            raise SystemExit("--gen-extra-body-json must be a JSON object")

    raw_path = args.raw or (AGENT_ROOT / "data" / f"locked_ab_{args.arm}_results.jsonl")
    out_path = args.out or (AGENT_ROOT / "data" / f"locked_ab_{args.arm}_report.json")
    parts = load_parts_fixture(args.parts_file) if args.parts_file else []
    parts_sha256 = sha256_file(args.parts_file) if args.parts_file else None

    rows = load_jsonl(args.eval)
    rows_by_id = {row["id"]: row for row in rows}
    selected_ids = [x.strip() for x in args.ids.split(",") if x.strip()]
    if selected_ids:
        missing = [x for x in selected_ids if x not in rows_by_id]
        if missing:
            raise SystemExit("unknown locked ids: " + ", ".join(missing))
        rows = [rows_by_id[x] for x in selected_ids]

    base = Settings.from_env(AGENT_ROOT)
    api_key = resolve_api_key(base)
    api_base = (base.llm_api_base or DEFAULT_API_BASE).strip()
    settings = build_settings(args.arm, base)
    if generation_extra_body is None:
        generation_extra_body = {"enable_thinking": settings.llm_generation_enable_thinking}

    retriever = Retriever(settings.db_path)
    if args.dry_run:
        for row in rows:
            gold_ids = retriever.resolve_stable_citations(row["gold_citations"])
            gold_groups = resolve_gold_chunk_groups(retriever, row)
            groups_ok = all(bool(group) for group in gold_groups) if gold_groups else True
            gold_ok = (groups_ok if gold_groups else bool(gold_ids)) if row["answerable"] else True
            print(json.dumps({
                "id": row["id"],
                "answerable": row["answerable"],
                "gold_ids": gold_ids,
                "gold_groups": gold_groups,
                "gold_ok": gold_ok,
            }, ensure_ascii=False))
        return

    if args.resume and raw_path.exists():
        existing = load_jsonl(raw_path)
    else:
        existing = []
    done_ids = {rec["id"] for rec in existing}
    records = list(existing)

    service, budget = make_service(
        settings, args.arm, api_base, api_key, args.budget, generation_extra_body=generation_extra_body
    )
    pending = [row for row in rows if row["id"] not in done_ids]
    print(json.dumps({
        "arm": args.arm,
        "generation_model": settings.llm_model,
        "judge_model": settings.llm_judge_model,
        "judge_fallback_model": settings.llm_judge_fallback_model,
        "generation_enable_thinking": settings.llm_generation_enable_thinking,
        "judge_enable_thinking": settings.llm_judge_enable_thinking,
        "generation_extra_body": generation_extra_body,
        "parts_file": str(args.parts_file) if args.parts_file else None,
        "parts_count": len(parts),
        "budget_limit": args.budget,
        "existing": len(existing),
        "pending": [row["id"] for row in pending],
    }, ensure_ascii=False), flush=True)

    raw_path.parent.mkdir(parents=True, exist_ok=True)
    for row in pending:
        if budget.total_calls >= args.budget:
            print(json.dumps({"stopped": "budget_exhausted", "calls": budget.total_calls}), flush=True)
            break
        allowlist_payload = json.loads(settings.allowlist_path.read_text(encoding="utf-8"))
        allowlist_entries = {entry["chunk_id"]: entry for entry in allowlist_payload.get("entries", [])}
        fault = map_fault(row["category"])
        request = build_request(row, fault, parts=parts)
        started = time.perf_counter()
        result = service.advise(request)
        wall_ms = int((time.perf_counter() - started) * 1000)
        gold_ids = retriever.resolve_stable_citations(row["gold_citations"])
        gold_groups = resolve_gold_chunk_groups(retriever, row)
        violations = displayed_violations(result, allowlist_entries)
        rec = compact_result(row, "locked", gold_ids, result, wall_ms, violations, gold_chunk_groups=gold_groups)
        rec["answerable"] = bool(row["answerable"])
        rec["request_parts"] = parts
        rec["parts_fixture_sha256"] = parts_sha256
        rec["sufficiency_judge"] = result.get("sufficiency_judge")
        records.append(rec)
        with raw_path.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(rec, ensure_ascii=False) + "\n")
        print(json.dumps({
            "id": rec["id"],
            "answerable": rec["answerable"],
            "status": rec.get("status"),
            "evidence_label": rec.get("evidence_label"),
            "error_code": rec.get("error_code"),
            "skip_reason": rec.get("skip_reason"),
            "has_answer_content": has_answer_content(rec),
            "gold_hit": is_gold_hit(rec) if rec["answerable"] else None,
            "wall_ms": wall_ms,
            "calls_used": budget.total_calls,
        }, ensure_ascii=False), flush=True)

    report = summarize(records, rows_by_id, args.arm, settings, parts=parts)
    report["eval_file"] = str(args.eval)
    report["eval_sha256"] = sha256_file(args.eval)
    if args.parts_file:
        report["parts_file"] = str(args.parts_file)
        report["parts_sha256"] = parts_sha256
        report["parts_catalog"] = parts
    report["generation_extra_body"] = generation_extra_body
    report["raw_file"] = str(raw_path)
    report["budget_limit"] = args.budget
    report["budget_used"] = budget.total_calls
    report["budget_by_label"] = budget.by_label
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"report": str(out_path), "metrics": report["metrics"]}, ensure_ascii=False, indent=2), flush=True)


if __name__ == "__main__":
    main()