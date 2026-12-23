import json
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.config import Settings
from app.retrieval import Retriever

FAULT_CODES = {"overheat", "low_pressure", "oil_leak", "vibration", "noise", "other"}


def load_jsonl(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def main() -> None:
    settings = Settings.from_env(ROOT)
    retriever = Retriever(settings.db_path)
    in_index = load_jsonl(ROOT / "evals" / "in_index_50.jsonl")
    holdout = load_jsonl(ROOT / "evals" / "holdout_20.jsonl")
    hits = 0
    coverage_sum = 0.0
    latencies: list[float] = []
    misses: list[dict] = []
    for row in in_index:
        fault = row["category"] if row["category"] in FAULT_CODES else "other"
        start = time.perf_counter()
        results = retriever.search(row["question"], "air_compressor", fault, model_route=True, limit=5)
        latencies.append((time.perf_counter() - start) * 1000)
        gold_ids = retriever.resolve_stable_citations(row["gold_citations"])
        retrieved = [r.chunk_id for r in results]
        matched = [gid for gid in gold_ids if gid in retrieved]
        if matched:
            hits += 1
        else:
            misses.append({
                "id": row["id"], "question": row["question"], "model_route_fault": fault,
                "gold_ids": gold_ids, "retrieved": retrieved,
                "retrieved_titles": [r.title for r in results],
            })
        if gold_ids:
            coverage_sum += len(matched) / len(gold_ids)
    latencies.sort()
    p95 = latencies[min(len(latencies) - 1, int(len(latencies) * 0.95))]
    holdout_unanswerable = [r for r in holdout if not r.get("answerable")]
    holdout_answerable = [r for r in holdout if r.get("answerable")]
    holdout_retrieved_gold = 0
    for row in holdout_answerable:
        fault = row["category"].replace("control_", "")
        fault = fault if fault in FAULT_CODES else "other"
        results = retriever.search(row["question"], "air_compressor", fault, model_route=True, limit=5)
        gold_ids = retriever.resolve_stable_citations(row["gold_citations"])
        if any(g in [r.chunk_id for r in results] for g in gold_ids):
            holdout_retrieved_gold += 1

    report = {
        "index_version": retriever.meta().get("index_version"),
        "tokenizer_version": retriever.meta().get("tokenizer_version"),
        "in_index": {
            "total": len(in_index),
            "recall_at_5": round(hits / len(in_index), 4),
            "hits": hits,
            "evidence_coverage_at_5": round(coverage_sum / len(in_index), 4),
            "latency_p50_ms": round(latencies[len(latencies) // 2], 2),
            "latency_p95_ms": round(p95, 2),
            "misses": misses,
        },
        "holdout": {
            "total": len(holdout),
            "unanswerable": len(holdout_unanswerable),
            "answerable_control": len(holdout_answerable),
            "control_recall_at_5": round(holdout_retrieved_gold / len(holdout_answerable), 4) if holdout_answerable else None,
        },
    }
    out_path = ROOT / "data" / "retrieval_report.json"
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()