import sys
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.config import Settings
from app.main import app

TOKEN = "t" * 32


def settings():
    return Settings(
        agent_root=ROOT,
        db_path=ROOT / "data" / "rag.sqlite3",
        allowlist_path=ROOT / "data" / "allowlist.json",
        internal_token=TOKEN,
        llm_api_base=None,
        llm_api_key=None,
        llm_model=None,
    )


class FakeService:
    def __init__(self):
        self.calls = 0

    def health(self):
        return {"status": "ok", "model_configured": False, "index_ready": True, "index_version": "idx"}

    def _advise(self, request):
        self.calls += 1
        return {
            "status": "failed",
            "evidence_label": "manual_review_required",
            "evidence_conflict": False,
            "budget_ms_echo": request.budget_ms,
            "query": request.query,
        }


class HttpTests(unittest.TestCase):
    def setUp(self):
        self.service = FakeService()
        self.client = TestClient(app)

    def test_health_does_not_require_token(self):
        with patch("app.main.get_settings", settings), patch("app.main.get_service", lambda: self.service):
            response = self.client.get("/health")
        self.assertEqual(200, response.status_code)
        self.assertEqual("ok", response.json()["status"])

    def test_advise_rejects_missing_or_wrong_token_without_calling_service(self):
        with patch("app.main.get_settings", settings), patch("app.main.get_service", lambda: self.service):
            missing = self.client.post("/advise", json={})
            wrong = self.client.post("/advise", json={}, headers={"X-Internal-Token": "x" * 32})
        self.assertEqual(401, missing.status_code)
        self.assertEqual(401, wrong.status_code)
        self.assertEqual(0, self.service.calls)

    def test_advise_validates_budget_before_service(self):
        with patch("app.main.get_settings", settings), patch("app.main.get_service", lambda: self.service):
            response = self.client.post(
                "/advise",
                json={"budget_ms": -1},
                headers={"X-Internal-Token": TOKEN},
            )
        self.assertEqual(422, response.status_code)
        self.assertEqual("invalid_request", response.json()["detail"])
        self.assertEqual(0, self.service.calls)

    def test_advise_accepts_known_fields_and_ignores_extra(self):
        with patch("app.main.get_settings", settings), patch("app.main.get_service", lambda: self.service):
            response = self.client.post(
                "/advise",
                json={"budget_ms": 1234, "query": "超温", "alarm_code": "E057 secret", "unknown": 1},
                headers={"X-Internal-Token": TOKEN},
            )
        self.assertEqual(200, response.status_code)
        body = response.json()
        self.assertEqual(1234, body["budget_ms_echo"])
        self.assertEqual("超温", body["query"])
        self.assertNotIn("alarm_code", body)
        self.assertEqual(1, self.service.calls)


if __name__ == "__main__":
    unittest.main()