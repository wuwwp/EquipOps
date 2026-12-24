import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "scripts"))

from eval_generation import build_request, is_gold_hit, resolve_gold_chunk_groups  # noqa: E402
from eval_locked_ab import part_suggestion_metrics  # noqa: E402


class FakeRetriever:
    def resolve_stable_citations(self, citations):
        return [item["id"] for item in citations]


class GoldGroupScoringTests(unittest.TestCase):
    def record(self, output_chunk_ids, **extra):
        return {
            "status": "succeeded",
            "causes": [{"text": "原因"}],
            "steps": [],
            "displayed_violations": [],
            "gold_chunk_ids": ["gold"],
            "output_chunk_ids": output_chunk_ids,
            **extra,
        }

    def test_primary_gold_still_requires_all_chunks(self):
        self.assertTrue(is_gold_hit(self.record(["gold"])))
        self.assertFalse(is_gold_hit(self.record(["other"])))
        self.assertFalse(is_gold_hit(self.record([])))

    def test_equivalent_group_accepts_any_one_citation(self):
        record = self.record(["alt_b"], gold_chunk_groups=[["alt_a", "alt_b", "alt_c"]])
        self.assertTrue(is_gold_hit(record))
        record["output_chunk_ids"] = ["unrelated"]
        self.assertFalse(is_gold_hit(record))

    def test_every_group_must_be_satisfied(self):
        record = self.record(
            ["alt_a", "other"],
            gold_chunk_groups=[["alt_a", "alt_b"], ["other", "another"]],
        )
        self.assertTrue(is_gold_hit(record))
        record["output_chunk_ids"] = ["alt_a"]
        self.assertFalse(is_gold_hit(record))

    def test_resolve_groups_returns_all_resolved_ids(self):
        row = {"gold_citation_groups": [[{"id": "a"}, {"id": "b"}]]}
        self.assertEqual(resolve_gold_chunk_groups(FakeRetriever(), row), [["a", "b"]])
        self.assertEqual(resolve_gold_chunk_groups(FakeRetriever(), {}), [])


class EvalPartsTests(unittest.TestCase):
    def test_build_request_copies_fixed_parts_and_defaults_empty(self):
        parts = [{"part_code": "SP-OIL-001", "name": "空压机油", "available_quantity": 0}]
        request = build_request({"id": "Q01", "question": "问题"}, "other", parts=parts)
        self.assertEqual(request["parts"], parts)
        self.assertIsNot(request["parts"], parts)
        self.assertEqual(build_request({"id": "Q01", "question": "问题"}, "other")["parts"], [])

    def test_part_suggestion_metrics_counts_valid_and_detects_violations(self):
        parts = [{"part_code": "SP-OIL-001", "name": "空压机油", "available_quantity": 0}]
        valid = {
            "id": "Q01",
            "part_suggestions": [
                {"part_code": "SP-OIL-001", "quantity": 1, "citation_ids": ["C1"]}
            ],
            "citations": [{"citation_id": "C1"}],
            "part_suggestion_drops": [],
        }
        invalid = {
            "id": "Q02",
            "part_suggestions": [
                {"part_code": "SP-NOT-IN-LIST", "quantity": 0, "citation_ids": ["C9"]}
            ],
            "citations": [{"citation_id": "C1"}],
            "part_suggestion_drops": [{"index": 1, "reason": "PART_NOT_IN_LIST"}],
        }
        metrics = part_suggestion_metrics([valid, invalid], parts)
        self.assertEqual(metrics["parts_in_request"], 1)
        self.assertEqual(metrics["suggestions_total"], 2)
        self.assertEqual(metrics["questions_with_suggestions"], 2)
        self.assertEqual(metrics["questions_with_suggestions_ids"], ["Q01", "Q02"])
        self.assertEqual(metrics["drops_total"], 1)
        self.assertEqual(metrics["drop_reasons"], {"PART_NOT_IN_LIST": 1})
        self.assertEqual(metrics["integrity_violations"], 3)


if __name__ == "__main__":
    unittest.main()