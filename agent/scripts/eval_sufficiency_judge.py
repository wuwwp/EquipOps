"""Phase 0 offline evaluation for the pre-generation sufficiency judge.

Reads agent/evals/calibration_20.jsonl, retrieves top-5 parent chunks using the
same retrieval path as the service, asks qwen-flash for a strict sufficiency
verdict, and validates schema and exact supporting quotes locally.

Secrets: reads LLM_API_KEY (or Qwen fallback) from the environment and never
prints or persists it.
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.config import Settings  # noqa: E402
from app.model_client import LangChainModelClient, ModelCallError  # noqa: E402
from app.retrieval import Retriever  # noqa: E402
from app.tokenizer import normalize_text  # noqa: E402

DEFAULT_API_BASE = "https://ws-hq0t1m9rw95cloea.cn-beijing.maas.aliyuncs.com/compatible-mode/v1"
FAULT_CODES = {"overheat", "low_pressure", "oil_leak", "vibration", "noise", "other"}

JUDGE_PROMPT_VERSION = "judge-v2-2026-12-24"

JUDGE_SYSTEM_PROMPT = """你是设备维修知识库的“资料充分性裁判”，只判断给定资料能否直接回答用户问题，不回答用户问题，不提供维修建议。
判定规则：
1. 只能依据【可引用资料】判断，不得使用资料外的常识、经验或猜测补齐信息。
2. 必须同时满足以下条件才可判 sufficient：
   - 设备/对象一致；
   - 资料直接覆盖问题所问的具体部件、动作或作业阶段，而不是只提到同一设备或相邻故障；
   - 问题限定的场景和条件（例如“某处理之后”“恢复运行后”“除了某部件之外”）在资料中有直接对应依据；
   - 问题要求的步骤、检查项、参数、数值或单位在资料中完整给出，不能只覆盖其中一部分。
3. 以下情况不得判 sufficient，应判 partial 或 insufficient：
   - 资料只给泛化步骤、通用巡检项或相邻故障步骤，没有回答问题的具体场景或限定条件；
   - 资料只提到问题中的部分部件或关键词，但没有给出问题所问的动作、检查项或结论；
   - 只能靠常识、推断或补全清单才能回答。
   资料只支持问题的一部分时判 partial；完全未覆盖或只能泛化回答时判 insufficient。
4. 资料之间互相矛盾时判 conflict。
5. 输出一个 JSON 对象，不要 Markdown 或解释文字：
{"verdict":"sufficient|partial|insufficient|conflict","reason":"简短依据","supporting_spans":[{"citation_id":"C1","quote":"资料原文片段"}]}
6. sufficient 至少给出 1 条 supporting_spans。
7. quote 必须从对应 citation_id 的正文中逐字、连续复制：不得改写、概括、增删字词、拼接多个不相邻句子或跨段合并；保持原文标点；建议只复制一个能直接支持结论的完整短句。citation_id 只能使用本次提供的编号。"""


class JudgeSpan(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    citation_id: str = Field(min_length=1)
    quote: str = Field(min_length=1)


class JudgeVerdict(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    verdict: Literal["sufficient", "partial", "insufficient", "conflict"]
    reason: str = Field(min_length=1, max_length=300)
    supporting_spans: list[JudgeSpan] = Field(default_factory=list)


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def map_fault(category: str) -> str:
    value = category[8:] if category.startswith("control_") else category
    return value if value in FAULT_CODES else "other"


def build_judge_user_prompt(question: str, fault: str, sent_with_ids: list[tuple[str, Any]]) -> str:
    lines = [
        "【用户问题】",
        question,
        "",
        "【业务背景】",
        "设备类型：air_compressor",
        f"故障类型：{fault}",
        "",
        "【可引用资料】",
    ]
    for citation_id, chunk in sent_with_ids:
        lines.append(f"[{citation_id}] 《{chunk.title}》 第{chunk.page}页 | {chunk.section}")
        lines.append(chunk.normalized_text)
        lines.append("")
    lines.append("请严格按系统提示的 JSON 对象输出。")
    return "\n".join(lines)


def validate_judgment(payload: dict[str, Any], sent_with_ids: list[tuple[str, Any]]) -> tuple[JudgeVerdict | None, str | None, bool]:
    """Return parsed verdict, validation error, and whether schema/quote checks passed."""
    try:
        judgment = JudgeVerdict.model_validate(payload)
    except ValidationError as exc:
        return None, f"SCHEMA_ERROR: {exc.errors()[0].get('msg', 'invalid')}", False

    chunk_by_id = {cid: chunk for cid, chunk in sent_with_ids}
    if judgment.verdict == "sufficient" and not judgment.supporting_spans:
        return judgment, "SUFFICIENT_EMPTY_SPANS", False
    for span in judgment.supporting_spans:
        chunk = chunk_by_id.get(span.citation_id)
        if chunk is None:
            return judgment, f"INVALID_CITATION_ID: {span.citation_id}", False
        if normalize_text(span.quote) not in chunk.normalized_text:
            return judgment, f"QUOTE_NOT_FOUND: {span.citation_id}", False
    return judgment, None, True


def percentiles(values: list[float]) -> dict[str, float | None]:
    if not values:
        return {"p50": None, "p95": None}
    ordered = sorted(values)
    def pick(q: float) -> float:
        pos = (len(ordered) - 1) * q
        low = int(pos)
        high = min(low + 1, len(ordered) - 1)
        weight = pos - low
        return round(ordered[low] * (1 - weight) + ordered[high] * weight, 2)
    return {"p50": pick(0.50), "p95": pick(0.95)}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--eval", default=str(ROOT / "evals" / "calibration_20_v2.jsonl"))
    parser.add_argument("--raw", default=str(ROOT / "data" / "sufficiency_judge_phase0_v2_results.jsonl"))
    parser.add_argument("--out", default=str(ROOT / "data" / "sufficiency_judge_phase0_v2_report.json"))
    parser.add_argument("--ids", default="", help="comma-separated calibration IDs (default: all)")
    parser.add_argument("--dry-run", action="store_true", help="build and validate prompts without model calls")
    args = parser.parse_args()

    eval_path = Path(args.eval)
    raw_path = Path(args.raw)
    out_path = Path(args.out)
    rows = load_jsonl(eval_path)
    if args.ids:
        wanted = {item.strip() for item in args.ids.split(",") if item.strip()}
        rows = [row for row in rows if row["id"] in wanted]
    if not rows:
        raise SystemExit("no calibration rows selected")

    settings = Settings.from_env(ROOT)
    retriever = Retriever(settings.db_path)
    allowlist_payload = json.loads(settings.allowlist_path.read_text(encoding="utf-8"))
    allowlist_entries = {entry["chunk_id"]: entry for entry in allowlist_payload.get("entries", [])}

    api_key = os.getenv("LLM_API_KEY") or os.getenv("Qwen") or ""
    api_base = os.getenv("LLM_API_BASE") or DEFAULT_API_BASE
    model_name = os.getenv("LLM_MODEL") or "qwen-flash"
    client = None
    if not args.dry_run:
        if not api_key:
            raise SystemExit("missing LLM_API_KEY/Qwen")
        client = LangChainModelClient(api_base=api_base, api_key=api_key, model=model_name)

    results: list[dict[str, Any]] = []
    for row in rows:
        fault = map_fault(row["category"])
        retrieved = retriever.search(
            row["question"], "air_compressor", fault, model_route=True, limit=settings.max_external_parents
        )
        sent_with_ids = [(f"C{i}", chunk) for i, chunk in enumerate(retrieved, start=1)]
        gate_ok = bool(sent_with_ids)
        for _, chunk in sent_with_ids:
            entry = allowlist_entries.get(chunk.chunk_id)
            if (
                entry is None
                or entry.get("file_hash") != chunk.file_hash
                or entry.get("text_hash") != chunk.text_hash
                or chunk.license_status != "confirmed"
                or chunk.license_tag != "external_ok"
            ):
                gate_ok = False
                break
        if not gate_ok:
            raise SystemExit(f"ALLOWLIST_GATE_FAILED or empty retrieval for {row['id']}")

        user_prompt = build_judge_user_prompt(row["question"], fault, sent_with_ids)
        record: dict[str, Any] = {
            "id": row["id"],
            "answerable": bool(row["answerable"]),
            "expected_verdict": row["expected_verdict"],
            "category": row["category"],
            "fault": fault,
            "question": row["question"],
            "top1_score": round(retrieved[0].score, 4),
            "sent_chunk_ids": [chunk.chunk_id for _, chunk in sent_with_ids],
            "sent_titles": [chunk.title for _, chunk in sent_with_ids],
            "judge_prompt_version": JUDGE_PROMPT_VERSION,
            "system_prompt": JUDGE_SYSTEM_PROMPT,
            "user_prompt_chars": len(user_prompt),
            "dry_run": bool(args.dry_run),
        }
        if args.dry_run:
            record.update({
                "valid": True,
                "validation_error": None,
                "verdict": None,
                "effective_allowed": None,
            })
            results.append(record)
            continue

        started = time.perf_counter()
        try:
            response = client.invoke(
                JUDGE_SYSTEM_PROMPT,
                user_prompt,
                timeout_seconds=min(settings.llm_timeout_seconds, 30.0),
            )
            latency_ms = round((time.perf_counter() - started) * 1000, 1)
            record.update({
                "latency_ms": latency_ms,
                "prompt_tokens": response.prompt_tokens,
                "completion_tokens": response.completion_tokens,
                "raw_content": response.content,
            })
            try:
                payload = json.loads(response.content)
                if not isinstance(payload, dict):
                    raise ValueError("not a JSON object")
            except Exception as exc:
                record.update({
                    "valid": False,
                    "validation_error": f"JSON_ERROR: {type(exc).__name__}",
                    "verdict": None,
                    "reason": None,
                    "supporting_spans": [],
                    "effective_allowed": False,
                })
                results.append(record)
                continue
            judgment, validation_error, valid = validate_judgment(payload, sent_with_ids)
            record.update({
                "valid": valid,
                "validation_error": validation_error,
                "verdict": judgment.verdict if judgment else payload.get("verdict"),
                "reason": judgment.reason if judgment else payload.get("reason"),
                "supporting_spans": [span.model_dump() for span in judgment.supporting_spans] if judgment else [],
                "effective_allowed": bool(valid and judgment is not None and judgment.verdict == "sufficient"),
            })
        except ModelCallError as exc:
            record.update({
                "latency_ms": round((time.perf_counter() - started) * 1000, 1),
                "valid": False,
                "validation_error": f"MODEL_CALL_ERROR: {exc.kind}",
                "verdict": None,
                "effective_allowed": False,
            })
        results.append(record)

    raw_path.write_text(
        "\n".join(json.dumps(item, ensure_ascii=False) for item in results) + "\n",
        encoding="utf-8",
    )
    if args.dry_run:
        print(json.dumps({
            "dry_run": True,
            "rows": len(results),
            "ids": [item["id"] for item in results],
            "sample_user_prompt_chars": results[0]["user_prompt_chars"],
        }, ensure_ascii=False, indent=2))
        return

    unanswerable = [item for item in results if not item["answerable"]]
    answerable = [item for item in results if item["answerable"]]
    invalid = [item for item in results if not item.get("valid")]
    sufficient_results = [item for item in results if item.get("verdict") == "sufficient"]
    sufficient_span_valid = [
        item for item in sufficient_results
        if item.get("valid") and item.get("supporting_spans")
    ]
    total_spans = sum(len(item.get("supporting_spans") or []) for item in results)
    valid_span_checks = 0
    for item in results:
        if not item.get("valid"):
            continue
        valid_span_checks += len(item.get("supporting_spans") or [])
    latencies = [item["latency_ms"] for item in results if item.get("latency_ms") is not None]
    prompt_tokens = sum(item.get("prompt_tokens") or 0 for item in results)
    completion_tokens = sum(item.get("completion_tokens") or 0 for item in results)
    unanswerable_blocked = [item for item in unanswerable if not item.get("effective_allowed")]
    answerable_passed = [item for item in answerable if item.get("effective_allowed")]
    metrics = {
        "total": len(results),
        "unanswerable_total": len(unanswerable),
        "unanswerable_blocked": len(unanswerable_blocked),
        "unanswerable_block_rate": round(len(unanswerable_blocked) / len(unanswerable), 4) if unanswerable else None,
        "answerable_total": len(answerable),
        "answerable_passed": len(answerable_passed),
        "answerable_pass_rate": round(len(answerable_passed) / len(answerable), 4) if answerable else None,
        "judge_invalid_count": len(invalid),
        "sufficient_total": len(sufficient_results),
        "sufficient_with_valid_spans": len(sufficient_span_valid),
        "sufficient_span_validation_rate": (
            round(len(sufficient_span_valid) / len(sufficient_results), 4) if sufficient_results else None
        ),
        "total_spans": total_spans,
        "valid_span_checks": valid_span_checks,
        "verdict_counts": {
            verdict: sum(1 for item in results if item.get("verdict") == verdict)
            for verdict in ["sufficient", "partial", "insufficient", "conflict", None]
        },
        "latency_ms": percentiles(latencies),
        "prompt_tokens": prompt_tokens,
        "completion_tokens": completion_tokens,
    }
    gates = {
        "unanswerable_blocked_min": 9,
        "answerable_passed_min": 9,
        "sufficient_span_validation_rate_min": 0.95,
        "judge_invalid_max": 1,
    }
    phase0_passed = bool(
        metrics["unanswerable_blocked"] >= gates["unanswerable_blocked_min"]
        and metrics["answerable_passed"] >= gates["answerable_passed_min"]
        and (metrics["sufficient_span_validation_rate"] or 0.0) >= gates["sufficient_span_validation_rate_min"]
        and metrics["judge_invalid_count"] <= gates["judge_invalid_max"]
    )
    try:
        eval_file = str(eval_path.resolve().relative_to(ROOT.resolve()))
    except ValueError:
        eval_file = str(eval_path.resolve())
    report = {
        "model": model_name,
        "api_base": api_base,
        "judge_prompt_version": JUDGE_PROMPT_VERSION,
        "eval_file": eval_file,
        "index_version": retriever.meta().get("index_version"),
        "metrics": metrics,
        "gates": gates,
        "phase0_passed": phase0_passed,
        "invalid_items": [
            {"id": item["id"], "error": item.get("validation_error"), "verdict": item.get("verdict")}
            for item in invalid
        ],
        "unanswerable_allowed_ids": [
            item["id"] for item in unanswerable if item.get("effective_allowed")
        ],
        "answerable_blocked_ids": [
            item["id"] for item in answerable if not item.get("effective_allowed")
        ],
        "results": results,
    }
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({
        "model": model_name,
        "metrics": metrics,
        "gates": gates,
        "phase0_passed": phase0_passed,
        "invalid_items": report["invalid_items"],
        "unanswerable_allowed_ids": report["unanswerable_allowed_ids"],
        "answerable_blocked_ids": report["answerable_blocked_ids"],
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()