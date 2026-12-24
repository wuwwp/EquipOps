import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.config import Settings
from app.retrieval import Retriever

FAULT_CODES = {"overheat", "low_pressure", "oil_leak", "vibration", "noise", "other"}


def load_jsonl(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def normalize_fault(category: str) -> str:
    value = category.replace("control_", "")
    return value if value in FAULT_CODES else "other"


def quantile(values: list[float], q: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    pos = (len(ordered) - 1) * q
    low = int(pos)
    high = min(low + 1, len(ordered) - 1)
    weight = pos - low
    return round(ordered[low] * (1 - weight) + ordered[high] * weight, 4)


def summarize_scores(scores: list[float]) -> dict:
    return {
        "count": len(scores),
        "min": round(min(scores), 4) if scores else None,
        "p25": quantile(scores, 0.25),
        "p50": quantile(scores, 0.50),
        "p75": quantile(scores, 0.75),
        "max": round(max(scores), 4) if scores else None,
    }


def evaluate_threshold(threshold: float, cases: list[dict]) -> dict:
    in_index = [case for case in cases if case["group"] == "in_index"]
    control = [case for case in cases if case["group"] == "holdout_answerable"]
    unanswerable = [case for case in cases if case["group"] == "holdout_unanswerable"]
    answerable = in_index + control

    def passed(case: dict) -> bool:
        return case["top1_score"] is not None and case["top1_score"] >= threshold

    rejected_unanswerable = [case["id"] for case in unanswerable if not passed(case)]
    rejected_in_index = [case["id"] for case in in_index if not passed(case)]
    rejected_control = [case["id"] for case in control if not passed(case)]
    accepted_unanswerable = [case["id"] for case in unanswerable if passed(case)]
    rejected_answerable = rejected_in_index + rejected_control
    effective_hits = sum(1 for case in in_index if passed(case) and case["gold_hit"])
    control_hits = sum(1 for case in control if passed(case) and case["gold_hit"])
    reject_rate = len(rejected_unanswerable) / len(unanswerable) if unanswerable else 0.0
    false_reject_rate = len(rejected_answerable) / len(answerable) if answerable else 0.0
    return {
        "threshold": round(threshold, 4),
        "unanswerable_reject_rate": round(reject_rate, 4),
        "unanswerable_rejected": len(rejected_unanswerable),
        "unanswerable_total": len(unanswerable),
        "answerable_false_reject_rate": round(false_reject_rate, 4),
        "answerable_false_rejected": len(rejected_answerable),
        "answerable_total": len(answerable),
        "in_index_false_reject_rate": round(len(rejected_in_index) / len(in_index), 4) if in_index else 0.0,
        "holdout_control_false_reject_rate": round(len(rejected_control) / len(control), 4) if control else 0.0,
        "effective_recall_at_5": round(effective_hits / len(in_index), 4) if in_index else 0.0,
        "holdout_control_gold_retention": round(control_hits / len(control), 4) if control else 0.0,
        "youden": round(reject_rate - false_reject_rate, 4),
        "rejected_in_index_ids": rejected_in_index,
        "rejected_control_ids": rejected_control,
        "accepted_unanswerable_ids": accepted_unanswerable,
    }


def main() -> None:
    settings = Settings.from_env(ROOT)
    retriever = Retriever(settings.db_path)
    datasets = [
        ("in_index", ROOT / "evals" / "in_index_50.jsonl"),
        ("holdout", ROOT / "evals" / "holdout_20.jsonl"),
    ]

    cases: list[dict] = []
    for source, path in datasets:
        for row in load_jsonl(path):
            fault = normalize_fault(row["category"])
            results = retriever.search(row["question"], "air_compressor", fault, model_route=True, limit=5)
            gold_ids = retriever.resolve_stable_citations(row.get("gold_citations", []))
            retrieved_ids = [result.chunk_id for result in results]
            if source == "in_index":
                group = "in_index"
            else:
                group = "holdout_answerable" if row.get("answerable") else "holdout_unanswerable"
            cases.append({
                "id": row["id"],
                "group": group,
                "category": row["category"],
                "fault": fault,
                "question": row["question"],
                "top1_score": round(results[0].score, 4) if results else None,
                "gold_ids": gold_ids,
                "retrieved_ids": retrieved_ids,
                "gold_hit": any(gold_id in retrieved_ids for gold_id in gold_ids),
                "top5_scores": [round(result.score, 4) for result in results],
                "top5_titles": [result.title for result in results],
            })

    observed_scores = sorted({case["top1_score"] for case in cases if case["top1_score"] is not None})
    thresholds = {0.0, *observed_scores}
    for left, right in zip(observed_scores, observed_scores[1:]):
        if left < right:
            thresholds.add((left + right) / 2)
    threshold_results = [evaluate_threshold(threshold, cases) for threshold in sorted(thresholds)]

    groups = {
        "in_index": [case for case in cases if case["group"] == "in_index"],
        "holdout_answerable": [case for case in cases if case["group"] == "holdout_answerable"],
        "holdout_unanswerable": [case for case in cases if case["group"] == "holdout_unanswerable"],
    }
    distributions = {
        group: {
            "top1_score": summarize_scores([case["top1_score"] for case in items if case["top1_score"] is not None]),
            "missing_top1": sum(1 for case in items if case["top1_score"] is None),
            "gold_hit_at_5": round(sum(1 for case in items if case["gold_hit"]) / len(items), 4) if items else 0.0,
        }
        for group, items in groups.items()
    }

    by_category: dict[str, dict] = {}
    for case in cases:
        key = f"{case['group']}:{case['category']}"
        bucket = by_category.setdefault(key, {"scores": [], "ids": []})
        if case["top1_score"] is not None:
            bucket["scores"].append(case["top1_score"])
        bucket["ids"].append(case["id"])
    by_category_summary = {
        key: {
            "count": len(bucket["ids"]),
            "min": round(min(bucket["scores"]), 4) if bucket["scores"] else None,
            "max": round(max(bucket["scores"]), 4) if bucket["scores"] else None,
            "ids": bucket["ids"],
        }
        for key, bucket in sorted(by_category.items())
    }

    meeting_targets = [
        result for result in threshold_results
        if result["unanswerable_rejected"] >= 7
        and result["answerable_false_rejected"] <= 1
        and result["effective_recall_at_5"] >= 0.90
    ]
    best_youden = max(
        threshold_results,
        key=lambda result: (
            result["youden"],
            result["unanswerable_rejected"],
            -result["answerable_false_rejected"],
            result["threshold"],
        ),
    )
    report = {
        "index_version": retriever.meta().get("index_version"),
        "tokenizer_version": retriever.meta().get("tokenizer_version"),
        "gate_definition": "top1_score < threshold => no_evidence; missing top1 always rejected",
        "datasets": {
            "in_index": len(groups["in_index"]),
            "holdout_answerable": len(groups["holdout_answerable"]),
            "holdout_unanswerable": len(groups["holdout_unanswerable"]),
        },
        "baseline_without_threshold": {
            "in_index_recall_at_5": distributions["in_index"]["gold_hit_at_5"],
            "holdout_control_gold_at_5": distributions["holdout_answerable"]["gold_hit_at_5"],
            "holdout_unanswerable_with_any_result": sum(
                1 for case in groups["holdout_unanswerable"] if case["top1_score"] is not None
            ),
        },
        "distributions": distributions,
        "by_category": by_category_summary,
        "targets": {
            "unanswerable_rejected_min": 7,
            "answerable_false_rejected_max": 1,
            "effective_recall_at_5_min": 0.90,
            "meeting_threshold_count": len(meeting_targets),
        },
        "meeting_targets": meeting_targets,
        "best_youden": best_youden,
        "threshold_scan": threshold_results,
        "cases": cases,
    }
    out_path = ROOT / "data" / "retrieval_threshold_scan.json"
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({
        "index_version": report["index_version"],
        "datasets": report["datasets"],
        "baseline_without_threshold": report["baseline_without_threshold"],
        "distributions": report["distributions"],
        "targets": report["targets"],
        "best_youden": report["best_youden"],
        "meeting_targets": meeting_targets,
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()