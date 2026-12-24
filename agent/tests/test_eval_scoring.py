import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "scripts"))

from eval_generation import is_gold_hit, resolve_gold_chunk_groups  # noqa: E402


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


if __name__ == "__main__":
    unittest.main()