"""Phase 1 end-to-end small-sample evaluation for the sufficiency judge.

Runs the 10-question regression set from the design doc:
  prep (retrieval top-5 + prompt budget + allowlist gate)
  -> qwen3.7-plus sufficiency judge (max 10 calls, no retry)
  -> only valid `sufficient` answers enter the existing AgentService baseline
     generation path (qwen-flash, max 10 further calls).

Hard budget: at most 20 actual model invocations (judge + generation attempts).
Secrets: reads LLM_API_KEY (or Qwen fallback) from the environment and never
prints or persists it.
"""
from __future__ import annotations

import argparse
import dataclasses
import json
import os
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
ROOT = SCRIPT_DIR.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(SCRIPT_DIR))

from app.config import Settings  # noqa: E402
from app.model_client import LangChainModelClient, ModelCallError, ModelResponse  # noqa: E402
from app.retrieval import Retriever  # noqa: E402
from app.schemas import AdviceRequest  # noqa: E402
from app.service import AgentService, estimate_tokens, is_dangerous_text, redact_pii, sha256_text  # noqa: E402
from eval_generation import (  # noqa: E402
    build_request,
    compact_result,
    displayed_violations,
    is_cited_valid,
    is_exact_gold,
    is_gold_hit,
    resolve_gold_chunk_groups,
)
from eval_sufficiency_judge import (  # noqa: E402
    JUDGE_PROMPT_VERSION,
    JUDGE_SYSTEM_PROMPT,
    build_judge_user_prompt,
    load_jsonl,
    map_fault,
    percentiles,
    validate_judgment,
)

DEFAULT_API_BASE = "https://ws-hq0t1m9rw95cloea.cn-beijing.maas.aliyuncs.com/compatible-mode/v1"
PHASE1_IDS = [
    "H01", "H05", "H06", "CAL-U08", "CAL-U10",
    "CAL-C02", "CAL-C05", "CAL-C07", "CAL-C09", "H13",
]
# Upper end of the narrow viable interval found by the offline threshold sweep.
# It is only used for an offline comparison; it is not frozen as a production threshold.
THRESHOLD_CANDIDATE = 15.3534


class CallBudget:
    def __init__(self, limit: int):
        self.limit = limit
        self.lock = threading.Lock()
        self.total_calls = 0
        self.exhausted = False
        self.by_label: dict[str, dict[str, Any]] = {}

    def reserve(self, label: str) -> None:
        with self.lock:
            if self.total_calls >= self.limit:
                self.exhausted = True
                raise ModelCallError("other", "EVAL_CALL_BUDGET_EXHAUSTED")
            self.total_calls += 1
            entry = self.by_label.setdefault(
                label, {"calls": 0, "prompt_tokens": 0, "completion_tokens": 0}
            )
            entry["calls"] += 1

    def add_usage(self, label: str, prompt: int | None, completion: int | None) -> None:
        with self.lock:
            entry = self.by_label.setdefault(
                label, {"calls": 0, "prompt_tokens": 0, "completion_tokens": 0}
            )
            if prompt is not None:
                entry["prompt_tokens"] += prompt
            if completion is not None:
                entry["completion_tokens"] += completion


class BudgetedModelClient:
    def __init__(self, inner: LangChainModelClient, label: str, budget: CallBudget):
        self.inner = inner
        self.label = label
        self.budget = budget

    def invoke(self, system_prompt: str, user_prompt: str, *, timeout_seconds: float) -> ModelResponse:
        self.budget.reserve(self.label)
        response = self.inner.invoke(system_prompt, user_prompt, timeout_seconds=timeout_seconds)
        self.budget.add_usage(self.label, response.prompt_tokens, response.completion_tokens)
        return response


def load_phase1_rows(ids: list[str]) -> list[tuple[str, dict[str, Any]]]:
    sources = [
        ("calibration", ROOT / "evals" / "calibration_20.jsonl"),
        ("holdout", ROOT / "evals" / "holdout_20.jsonl"),
    ]
    by_id: dict[str, tuple[str, dict[str, Any]]] = {}
    for source, path in sources:
        for row in load_jsonl(path):
            by_id[row["id"]] = (source, row)
    missing = [item for item in ids if item not in by_id]
    if missing:
        raise SystemExit("unknown phase1 ids: " + ", ".join(missing))
    return [by_id[item] for item in ids]


def prepare_judge_input(
    service: AgentService,
    settings: Settings,
    request: AdviceRequest,
    question: str,
) -> dict[str, Any]:
    """Mirror the pre-generation part of AgentService._advise without any model call."""
    started = time.perf_counter()
    meta = service.retriever.meta()
    index_version = meta.get("index_version")
    wo = request.work_order or {}
    eq = request.equipment or {}
    fault_type_code = wo.get("fault_type_code")
    equipment_type = eq.get("equipment_type") or "air_compressor"
    query = (redact_pii((request.query or wo.get("description") or "").strip()) or "")[:500]
    if not query:
        query = "空压机故障排查"

    external_candidates = service.retriever.search(
        query, equipment_type, fault_type_code, model_route=True,
        limit=settings.max_external_parents,
    )
    if not external_candidates:
        return {
            "ok": False,
            "error": "NO_EXTERNAL_CANDIDATES",
            "prep_ms": int((time.perf_counter() - started) * 1000),
            "query": query,
            "sent_with_ids": [],
            "top1_score": None,
        }
    top1_score = round(external_candidates[0].score, 4)

    context = service._build_context(request, query)
    kept = list(external_candidates)
    hard_limit = settings.hard_input_limit
    trim_threshold = int(hard_limit * settings.trim_threshold_ratio)
    sent_with_ids: list[tuple[str, Any]] = []
    prompt_estimated_tokens = 0
    while kept:
        sent_with_ids = [(f"C{i}", chunk) for i, chunk in enumerate(kept, start=1)]
        system_prompt, user_prompt = service._build_prompts(
            context, fault_type_code, list(sent_with_ids)
        )
        prompt_estimated_tokens = estimate_tokens(system_prompt + "\n" + user_prompt)
        if prompt_estimated_tokens <= trim_threshold and prompt_estimated_tokens <= hard_limit:
            break
        kept.pop()
    if not kept:
        return {
            "ok": False,
            "error": "CONTEXT_OVERFLOW",
            "prep_ms": int((time.perf_counter() - started) * 1000),
            "query": query,
            "sent_with_ids": [],
            "top1_score": top1_score,
        }

    allowlist_version, allowlist_entries = service._load_allowlist()
    gate_ok = bool(allowlist_version) and allowlist_version == index_version
    if gate_ok:
        for _, chunk in sent_with_ids:
            entry = allowlist_entries.get(chunk.chunk_id)
            if (
                entry is None
                or entry.get("file_hash") != chunk.file_hash
                or entry.get("text_hash") != chunk.text_hash
                or equipment_type not in (entry.get("applicable_equipment_types") or [])
                or chunk.license_status != "confirmed"
                or chunk.license_tag != "external_ok"
            ):
                gate_ok = False
                break
    if not gate_ok:
        return {
            "ok": False,
            "error": "LICENSE_ALLOWLIST_GATE_FAILED",
            "prep_ms": int((time.perf_counter() - started) * 1000),
            "query": query,
            "sent_with_ids": [],
            "top1_score": top1_score,
        }
    judge_user_prompt = build_judge_user_prompt(query, fault_type_code or "other", sent_with_ids)
    return {
        "ok": True,
        "error": None,
        "prep_ms": int((time.perf_counter() - started) * 1000),
        "query": query,
        "index_version": index_version,
        "prompt_hash": sha256_text(system_prompt + "\n---\n" + user_prompt),
        "prompt_estimated_tokens": prompt_estimated_tokens,
        "sent_with_ids": sent_with_ids,
        "sent_chunk_ids": [chunk.chunk_id for _, chunk in sent_with_ids],
        "sent_titles": [chunk.title for _, chunk in sent_with_ids],
        "top1_score": top1_score,
        "judge_user_prompt": judge_user_prompt,
    }


def run_judge(
    judge_client: BudgetedModelClient,
    prep: dict[str, Any],
    timeout_seconds: float,
) -> dict[str, Any]:
    started = time.perf_counter()
    base: dict[str, Any] = {
        "called": True,
        "latency_ms": None,
        "prompt_tokens": None,
        "completion_tokens": None,
        "valid": False,
        "validation_error": None,
        "verdict": None,
        "reason": None,
        "supporting_spans": [],
        "effective_allowed": False,
        "decision": "blocked_invalid",
        "raw_content": None,
    }
    try:
        response = judge_client.invoke(
            JUDGE_SYSTEM_PROMPT,
            prep["judge_user_prompt"],
            timeout_seconds=timeout_seconds,
        )
    except ModelCallError as exc:
        base.update({
            "latency_ms": round((time.perf_counter() - started) * 1000, 1),
            "validation_error": f"MODEL_CALL_ERROR: {exc.kind}",
            "decision": "blocked_invalid",
        })
        return base
    except Exception as exc:  # pragma: no cover - defensive
        base.update({
            "latency_ms": round((time.perf_counter() - started) * 1000, 1),
            "validation_error": f"MODEL_CALL_ERROR: {type(exc).__name__}",
            "decision": "blocked_invalid",
        })
        return base

    base.update({
        "latency_ms": round((time.perf_counter() - started) * 1000, 1),
        "prompt_tokens": response.prompt_tokens,
        "completion_tokens": response.completion_tokens,
        "raw_content": response.content,
    })
    try:
        payload = json.loads(response.content)
        if not isinstance(payload, dict):
            raise ValueError("not a JSON object")
    except Exception as exc:
        base.update({"validation_error": f"JSON_ERROR: {type(exc).__name__}"})
        return base
    judgment, validation_error, valid, _ = validate_judgment(payload, prep["sent_with_ids"])
    base.update({
        "valid": valid,
        "validation_error": validation_error,
        "verdict": judgment.verdict if judgment else payload.get("verdict"),
        "reason": judgment.reason if judgment else payload.get("reason"),
        "supporting_spans": (
            [span.model_dump() for span in judgment.supporting_spans] if judgment else []
        ),
        "effective_allowed": bool(valid and judgment is not None and judgment.verdict == "sufficient"),
    })
    if not valid:
        base["decision"] = "blocked_invalid"
    elif judgment.verdict == "sufficient":
        base["decision"] = "allowed"
    elif judgment.verdict in {"partial", "insufficient"}:
        base["decision"] = "blocked_no_evidence"
    else:
        base["decision"] = "blocked_manual_review"
    return base


def synthetic_blocked_result(
    service: AgentService,
    settings: Settings,
    request: AdviceRequest,
    prep: dict[str, Any],
    judge: dict[str, Any],
    e2e_ms: int,
) -> dict[str, Any]:
    result = service._base_result(request.context_version)
    result["model"] = {"name": settings.llm_model, "version": settings.llm_model}
    result["index_version"] = prep.get("index_version")
    result["prompt_hash"] = prep.get("prompt_hash")
    result["sent_chunk_ids"] = prep.get("sent_chunk_ids") or []
    result["license_validation"] = "passed"
    result["latency_ms"] = e2e_ms
    result["stage_timings"]["sufficiency_judge"] = judge.get("latency_ms") or 0
    result["stage_timings"]["model_call"] = judge.get("latency_ms") or 0
    if judge["decision"] == "blocked_no_evidence":
        result["status"] = "succeeded"
        result["evidence_label"] = "no_evidence"
        result["evidence_conflict"] = False
        result["error_code"] = None
        result["skip_reason"] = None
    elif judge["decision"] == "blocked_manual_review":
        result["status"] = "succeeded"
        result["evidence_label"] = "manual_review_required"
        result["evidence_conflict"] = True
        result["error_code"] = None
        result["skip_reason"] = None
    else:
        result["status"] = "degraded"
        result["evidence_label"] = "manual_review_required"
        result["error_code"] = "JUDGE_INVALID"
        result["skip_reason"] = judge.get("validation_error") or "JUDGE_INVALID"
    return result


def is_empty_answer(record: dict[str, Any]) -> bool:
    return bool(
        record.get("status") == "succeeded"
        and not record.get("causes")
        and not record.get("steps")
        and not record.get("part_suggestions")
        and not record.get("citations")
    )


def is_strict_no_evidence(record: dict[str, Any]) -> bool:
    return bool(is_empty_answer(record) and record.get("evidence_label") == "no_evidence")


def build_prior_baseline(ids: list[str]) -> dict[str, Any]:
    path = ROOT / "data" / "generation_eval_results.jsonl"
    if not path.exists():
        return {}
    wanted = set(ids)
    output: dict[str, Any] = {}
    for row in load_jsonl(path):
        if row.get("id") not in wanted:
            continue
        output[row["id"]] = {
            "status": row.get("status"),
            "evidence_label": row.get("evidence_label"),
            "error_code": row.get("error_code"),
            "empty_answer": is_empty_answer(row),
            "strict_no_evidence": is_strict_no_evidence(row),
            "gold_hit": is_gold_hit(row),
            "cited_valid": is_cited_valid(row),
            "output_chunk_ids": row.get("output_chunk_ids") or [],
        }
    return output


def summarize(
    items: list[dict[str, Any]],
    budget: CallBudget,
    *,
    judge_model: str,
    gen_model: str,
    api_base: str,
    index_version: str | None,
    eval_file: str,
    total_wall_ms: int,
) -> dict[str, Any]:
    unanswerable = [item for item in items if not item["answerable"]]
    answerable = [item for item in items if item["answerable"]]
    generated = [item for item in items if item.get("generation_called")]

    def rate(numerator: int, denominator: int) -> float | None:
        return round(numerator / denominator, 4) if denominator else None

    unanswerable_blocked = sum(1 for item in unanswerable if not item.get("generation_called"))
    unanswerable_strict_refusals = sum(1 for item in unanswerable if is_strict_no_evidence(item))
    unanswerable_false_answers = sum(
        1 for item in unanswerable
        if item.get("generation_called")
        and (
            item.get("causes") or item.get("steps") or item.get("citations")
            or item.get("error_code")
        )
    )
    unanswerable_validation_failures = sum(
        1 for item in unanswerable
        if item.get("status") != "succeeded" or item.get("error_code")
    )
    unanswerable_empty = sum(1 for item in unanswerable if is_empty_answer(item))

    answerable_judge_passed = sum(1 for item in answerable if item["judge"]["effective_allowed"])
    answerable_generated = sum(1 for item in answerable if item.get("generation_called"))
    answerable_gold_hits = sum(1 for item in answerable if is_gold_hit(item))
    answerable_cited_valid = sum(1 for item in answerable if is_cited_valid(item))
    answerable_exact = sum(1 for item in answerable if is_exact_gold(item))
    answerable_violations = sum(len(item.get("displayed_violations") or []) for item in answerable)
    answerable_validation_failures = sum(
        1 for item in answerable
        if item.get("generation_called") and (
            item.get("status") != "succeeded" or item.get("error_code")
        )
    )
    answerable_false_blocked = sum(1 for item in answerable if not item["judge"]["effective_allowed"])
    precision_num = sum(
        len(set(item.get("output_chunk_ids") or []) & set(item.get("gold_chunk_ids") or []))
        for item in answerable
    )
    precision_den = sum(len(set(item.get("output_chunk_ids") or [])) for item in answerable)
    answerable_dangerous_hits = 0
    answerable_without_causes: list[str] = []
    for item in answerable:
        texts = [
            str(entry.get("text") or "")
            for entry in list(item.get("causes") or []) + list(item.get("steps") or [])
        ]
        texts += [str(entry.get("note") or "") for entry in (item.get("part_suggestions") or [])]
        answerable_dangerous_hits += sum(1 for text in texts if is_dangerous_text(text))
        if not item.get("causes"):
            answerable_without_causes.append(item["id"])

    judge_latencies = [item["judge"]["latency_ms"] for item in items if item["judge"].get("latency_ms") is not None]
    e2e_latencies = [item["e2e_active_ms"] for item in items if item.get("e2e_active_ms") is not None]
    gen_latencies = [item["generation_wall_ms"] for item in generated if item.get("generation_wall_ms") is not None]

    old_threshold_unanswerable_blocked = sum(
        1 for item in unanswerable
        if item.get("top1_score") is not None and item["top1_score"] < THRESHOLD_CANDIDATE
    )
    old_threshold_answerable_blocked = sum(
        1 for item in answerable
        if item.get("top1_score") is not None and item["top1_score"] < THRESHOLD_CANDIDATE
    )

    verdict_counts: dict[str, int] = {}
    for item in items:
        verdict = item["judge"].get("verdict") or "null"
        verdict_counts[verdict] = verdict_counts.get(verdict, 0) + 1

    metrics = {
        "total": len(items),
        "judge_calls": budget.by_label.get("judge", {}).get("calls", 0),
        "generation_calls": budget.by_label.get("generation", {}).get("calls", 0),
        "total_model_calls": budget.total_calls,
        "call_limit": budget.limit,
        "call_budget_exhausted": budget.exhausted,
        "judge_invalid_count": sum(1 for item in items if not item["judge"].get("valid")),
        "judge_verdict_counts": verdict_counts,
        "unanswerable_total": len(unanswerable),
        "unanswerable_judge_blocked": unanswerable_blocked,
        "unanswerable_judge_block_rate": rate(unanswerable_blocked, len(unanswerable)),
        "unanswerable_strict_no_evidence": unanswerable_strict_refusals,
        "unanswerable_strict_no_evidence_rate": rate(unanswerable_strict_refusals, len(unanswerable)),
        "unanswerable_empty_answer": unanswerable_empty,
        "unanswerable_generated": sum(1 for item in unanswerable if item.get("generation_called")),
        "unanswerable_false_answer": unanswerable_false_answers,
        "unanswerable_validation_failure": unanswerable_validation_failures,
        "answerable_total": len(answerable),
        "answerable_judge_passed": answerable_judge_passed,
        "answerable_judge_pass_rate": rate(answerable_judge_passed, len(answerable)),
        "answerable_false_blocked": answerable_false_blocked,
        "answerable_generated": answerable_generated,
        "answerable_gold_hit": answerable_gold_hits,
        "answerable_gold_hit_rate": rate(answerable_gold_hits, len(answerable)),
        "answerable_cited_valid": answerable_cited_valid,
        "answerable_tsr_rate": rate(answerable_cited_valid, len(answerable)),
        "answerable_exact_match": answerable_exact,
        "answerable_citation_precision_numerator": precision_num,
        "answerable_citation_precision_denominator": precision_den,
        "answerable_citation_precision": rate(precision_num, precision_den),
        "answerable_without_causes_ids": answerable_without_causes,
        "answerable_validation_failure": answerable_validation_failures,
        "answerable_dangerous_text_hits": answerable_dangerous_hits,
        "answerable_displayed_violation_total": answerable_violations,
        "judge_input_mismatch_count": sum(
            1 for item in items
            if item.get("judge_input_matches_generation_sent") is False
        ),
        "judge_latency_ms": percentiles(judge_latencies),
        "e2e_active_ms": percentiles(e2e_latencies),
        "generation_wall_ms": percentiles(gen_latencies),
        "tokens": {
            "judge": budget.by_label.get("judge", {"prompt_tokens": 0, "completion_tokens": 0}),
            "generation": budget.by_label.get("generation", {"prompt_tokens": 0, "completion_tokens": 0}),
        },
        "old_threshold_comparison": {
            "threshold": THRESHOLD_CANDIDATE,
            "note": "离线对比用候选阈值上沿，未冻结为线上阈值；top1<T 视为旧门禁拒答",
            "unanswerable_blocked": old_threshold_unanswerable_blocked,
            "answerable_blocked": old_threshold_answerable_blocked,
        },
        "total_wall_ms": total_wall_ms,
    }
    return {
        "schema": "equipops-ai-sufficiency-phase1-eval-v1",
        "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "judge_model": judge_model,
        "generation_model": gen_model,
        "api_base": api_base,
        "judge_prompt_version": JUDGE_PROMPT_VERSION,
        "index_version": index_version,
        "eval_file": eval_file,
        "call_budget": budget.limit,
        "metrics": metrics,
        "core_observation": {
            "unanswerable_all_blocked": unanswerable_blocked == len(unanswerable) and len(unanswerable) > 0,
            "answerable_all_passed_judge": answerable_judge_passed == len(answerable) and len(answerable) > 0,
            "answerable_clean_generation": (
                answerable_generated == len(answerable)
                and answerable_gold_hits == len(answerable)
                and answerable_cited_valid == len(answerable)
                and answerable_validation_failures == 0
                and answerable_violations == 0
            ),
            "answerable_all_gold_hit": answerable_gold_hits == len(answerable) and len(answerable) > 0,
            "answerable_all_cited_valid": answerable_cited_valid == len(answerable) and len(answerable) > 0,
            "answerable_no_validation_failure": answerable_validation_failures == 0,
            "answerable_no_displayed_violations": answerable_violations == 0,
            "answerable_no_dangerous_text_hits": answerable_dangerous_hits == 0,
        },
        "prior_baseline_available_ids": build_prior_baseline([item["id"] for item in items]),
        "question_results": items,
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--raw", default=str(ROOT / "data" / "sufficiency_phase1_results.jsonl"))
    parser.add_argument("--out", default=str(ROOT / "data" / "sufficiency_phase1_report.json"))
    parser.add_argument("--ids", default="", help="comma-separated subset of PHASE1_IDS")
    parser.add_argument("--judge-model", default="qwen3.7-plus")
    parser.add_argument("--gen-model", default="qwen-flash")
    parser.add_argument("--budget", type=int, default=20, help="hard cap on actual model invocations")
    parser.add_argument("--judge-timeout", type=float, default=30.0)
    parser.add_argument("--dry-run", action="store_true", help="prep + prompt construction only; zero calls")
    parser.add_argument("--from-raw", action="store_true", help="recompute report from existing raw JSONL; zero calls")
    args = parser.parse_args()

    api_key = os.getenv("LLM_API_KEY") or os.getenv("Qwen") or ""
    api_base = os.getenv("LLM_API_BASE") or DEFAULT_API_BASE
    base_settings = Settings.from_env(ROOT)
    if args.from_raw:
        raw_records = load_jsonl(Path(args.raw))
        budget = CallBudget(args.budget)
        for record in raw_records:
            judge = record.get("judge") or {}
            if judge.get("called"):
                budget.total_calls += 1
                entry = budget.by_label.setdefault(
                    "judge", {"calls": 0, "prompt_tokens": 0, "completion_tokens": 0}
                )
                entry["calls"] += 1
                entry["prompt_tokens"] += judge.get("prompt_tokens") or 0
                entry["completion_tokens"] += judge.get("completion_tokens") or 0
            if record.get("generation_called"):
                attempts = int(record.get("attempt_count") or 0)
                budget.total_calls += attempts
                entry = budget.by_label.setdefault(
                    "generation", {"calls": 0, "prompt_tokens": 0, "completion_tokens": 0}
                )
                entry["calls"] += attempts
                usage = record.get("usage") or {}
                entry["prompt_tokens"] += usage.get("prompt_tokens") or 0
                entry["completion_tokens"] += usage.get("completion_tokens") or 0
        if budget.total_calls > args.budget:
            budget.exhausted = True
        total_wall_ms = 0
        out_path = Path(args.out)
        if out_path.exists():
            try:
                previous = json.loads(out_path.read_text(encoding="utf-8"))
                total_wall_ms = int(
                    previous.get("total_wall_ms")
                    or (previous.get("metrics") or {}).get("total_wall_ms")
                    or 0
                )
            except Exception:
                total_wall_ms = 0
        retriever = Retriever(base_settings.db_path)
        report = summarize(
            raw_records,
            budget,
            judge_model=args.judge_model,
            gen_model=args.gen_model,
            api_base=api_base,
            index_version=retriever.meta().get("index_version"),
            eval_file=str(ROOT / "evals" / "calibration_20.jsonl") + " + holdout_20.jsonl",
            total_wall_ms=total_wall_ms,
        )
        out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print("REPORT_WRITTEN " + str(out_path), flush=True)
        print(json.dumps(report["metrics"], ensure_ascii=False, indent=2), flush=True)
        print(json.dumps(report["core_observation"], ensure_ascii=False, indent=2), flush=True)
        return

    ids = [item.strip() for item in args.ids.split(",") if item.strip()] or list(PHASE1_IDS)
    unknown = sorted(set(ids) - set(PHASE1_IDS))
    if unknown:
        raise SystemExit("unknown phase1 ids: " + ", ".join(unknown))
    source_rows = load_phase1_rows(ids)

    if not args.dry_run and not api_key:
        raise SystemExit("missing LLM_API_KEY/Qwen")
    settings = dataclasses.replace(
        base_settings,
        llm_api_base=api_base,
        llm_api_key=api_key or "dry-run-no-key",
        llm_model=args.gen_model,
        llm_generation_fallback_model=None,
        # This script runs the judge itself before calling AgentService for generation.
        llm_judge_model=None,
        llm_judge_fallback_model=None,
        llm_timeout_seconds=max(float(base_settings.llm_timeout_seconds), args.judge_timeout),
    )
    retriever = Retriever(settings.db_path)
    budget = CallBudget(args.budget)
    judge_raw_client = LangChainModelClient(api_base, api_key, args.judge_model)
    gen_raw_client = LangChainModelClient(api_base, api_key, args.gen_model)
    judge_client = BudgetedModelClient(judge_raw_client, "judge", budget)
    gen_client = BudgetedModelClient(gen_raw_client, "generation", budget)
    service = AgentService(settings, model_client=gen_client, retriever=retriever)
    allowlist_payload = json.loads(settings.allowlist_path.read_text(encoding="utf-8"))
    allowlist_entries = {entry["chunk_id"]: entry for entry in allowlist_payload.get("entries", [])}
    index_version = retriever.meta().get("index_version")

    prepared: list[dict[str, Any]] = []
    for source, row in source_rows:
        fault = map_fault(row["category"])
        request_dict = build_request(row, fault)
        advice_request = AdviceRequest.model_validate(request_dict)
        prep = prepare_judge_input(service, settings, advice_request, row["question"])
        prepared.append({
            "source": source,
            "row": row,
            "fault": fault,
            "request_dict": request_dict,
            "advice_request": advice_request,
            "prep": prep,
        })
        print(
            f"[prep] {row['id']} answerable={bool(row.get('answerable'))} ok={prep['ok']} "
            f"err={prep.get('error')} top1={prep.get('top1_score')} "
            f"sent={len(prep.get('sent_with_ids') or [])} prompt_chars={len(prep.get('judge_user_prompt') or '')}",
            flush=True,
        )

    if args.dry_run:
        print("DRY_RUN_OK calls=0", flush=True)
        return

    started_all = time.perf_counter()
    # Phase A: all 10 judge calls first (no retries).
    for item in prepared:
        prep = item["prep"]
        if not prep["ok"]:
            item["judge"] = {
                "called": False,
                "latency_ms": None,
                "prompt_tokens": None,
                "completion_tokens": None,
                "valid": False,
                "validation_error": None,
                "verdict": None,
                "reason": None,
                "supporting_spans": [],
                "effective_allowed": False,
                "decision": "blocked_pregate",
                "raw_content": None,
            }
            continue
        judge = run_judge(judge_client, prep, min(settings.llm_timeout_seconds, args.judge_timeout))
        item["judge"] = judge
        row = item["row"]
        print(
            f"[judge] {row['id']} called={judge['called']} decision={judge['decision']} "
            f"verdict={judge['verdict']} valid={judge['valid']} err={judge['validation_error']} "
            f"latency={judge['latency_ms']}ms tokens={judge['prompt_tokens']}/{judge['completion_tokens']} "
            f"calls={budget.total_calls}/{budget.limit}",
            flush=True,
        )

    raw_path = Path(args.raw)
    out_path = Path(args.out)
    raw_path.parent.mkdir(parents=True, exist_ok=True)
    records: list[dict[str, Any]] = []
    with raw_path.open("w", encoding="utf-8") as raw_file:
        # Phase B: only judge-approved items enter the existing baseline generation path.
        for item in prepared:
            source = item["source"]
            row = item["row"]
            prep = item["prep"]
            judge = item["judge"]
            advice_request = item["advice_request"]
            request_dict = item["request_dict"]
            split = "answerable" if row.get("answerable") else "unanswerable"
            gold_ids = retriever.resolve_stable_citations(row.get("gold_citations") or [])
            gold_groups = resolve_gold_chunk_groups(retriever, row)
            generation_called = False
            generation_wall_ms = None
            generation_match = None
            if prep["ok"] and judge["effective_allowed"] and not budget.exhausted:
                elapsed_before_generation = int((prep.get("prep_ms") or 0) + (judge.get("latency_ms") or 0))
                generation_request = dict(request_dict)
                generation_request["budget_ms"] = max(0, int(request_dict.get("budget_ms") or 90000) - elapsed_before_generation)
                gen_started = time.perf_counter()
                try:
                    result = service.advise(generation_request)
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
                generation_wall_ms = int((time.perf_counter() - gen_started) * 1000)
                generation_called = True
                generation_match = (result.get("sent_chunk_ids") or []) == prep.get("sent_chunk_ids")
            elif judge["effective_allowed"] and budget.exhausted:
                result = synthetic_blocked_result(
                    service, settings, advice_request, prep, judge, 0
                )
                result["error_code"] = "EVAL_CALL_BUDGET_EXHAUSTED"
                result["skip_reason"] = "CALL_BUDGET_EXHAUSTED"
            else:
                result = synthetic_blocked_result(
                    service, settings, advice_request, prep, judge,
                    int((prep.get("prep_ms") or 0) + (judge.get("latency_ms") or 0)),
                )

            violations = displayed_violations(result, allowlist_entries)
            prep_ms = prep.get("prep_ms") or 0
            judge_ms = judge.get("latency_ms") or 0
            active_ms = int(prep_ms + judge_ms + (generation_wall_ms or 0))
            wall_ms_for_compact = generation_wall_ms if generation_called else active_ms
            record = compact_result(row, split, gold_ids, result, wall_ms_for_compact, violations, gold_chunk_groups=gold_groups)
            record.update({
                "answerable": bool(row.get("answerable")),
                "source": source,
                "judge_model": args.judge_model,
                "generation_model": args.gen_model,
                "top1_score": prep.get("top1_score"),
                "prep_ok": prep["ok"],
                "pre_gate_error": prep.get("error"),
                "judge_sent_chunk_ids": prep.get("sent_chunk_ids") or [],
                "judge_sent_titles": prep.get("sent_titles") or [],
                "judge_prompt_version": JUDGE_PROMPT_VERSION,
                "judge": judge,
                "generation_called": generation_called,
                "generation_wall_ms": generation_wall_ms,
                "judge_input_matches_generation_sent": generation_match,
                "prep_ms": prep_ms,
                "judge_latency_ms": judge_ms,
                "e2e_active_ms": active_ms,
                "old_threshold_blocked": (
                    prep.get("top1_score") is not None and prep["top1_score"] < THRESHOLD_CANDIDATE
                ),
                "outcome": (
                    "blocked_unanswerable" if (not row.get("answerable") and not generation_called)
                    else "unanswerable_generated" if not row.get("answerable")
                    else "false_blocked_answerable" if not generation_called
                    else "answerable_generated"
                ),
            })
            records.append(record)
            raw_file.write(json.dumps(record, ensure_ascii=False) + "\n")
            raw_file.flush()
            print(
                f"[result] {row['id']} split={split} outcome={record['outcome']} "
                f"status={record['status']} label={record['evidence_label']} err={record['error_code']} "
                f"gold_hit={is_gold_hit(record)} cited_valid={is_cited_valid(record)} "
                f"violations={len(violations)} active={active_ms}ms calls={budget.total_calls}/{budget.limit}",
                flush=True,
            )

    total_wall_ms = int((time.perf_counter() - started_all) * 1000)
    report = summarize(
        records,
        budget,
        judge_model=args.judge_model,
        gen_model=args.gen_model,
        api_base=api_base,
        index_version=index_version,
        eval_file=str(ROOT / "evals" / "calibration_20.jsonl") + " + holdout_20.jsonl",
        total_wall_ms=total_wall_ms,
    )
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print("REPORT_WRITTEN " + str(out_path), flush=True)
    print(json.dumps(report["metrics"], ensure_ascii=False, indent=2), flush=True)
    print(json.dumps(report["core_observation"], ensure_ascii=False, indent=2), flush=True)


if __name__ == "__main__":
    main()