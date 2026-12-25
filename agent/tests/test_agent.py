import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app.config import Settings
from app.model_client import ModelCallError, ModelResponse
from app.retrieval import RetrievedChunk
from app.service import AgentService, estimate_tokens, is_dangerous_text
from app.tokenizer import build_fts_query, normalize_text, tokenize


def make_chunk(chunk_id: str, text: str, *, license_tag: str = "external_ok", license_status: str = "confirmed") -> RetrievedChunk:
    normalized = normalize_text(text)
    return RetrievedChunk(
        chunk_id=chunk_id,
        doc_id="doc_demo",
        title="演示手册",
        page=1,
        section="示例章节",
        text=text,
        normalized_text=normalized,
        text_hash="a" * 64,
        file_hash="b" * 64,
        license_status=license_status,
        license_tag=license_tag,
        applicable_equipment_types=["air_compressor"],
        score=1.0,
        base_rank=1.0,
        rule_boost=0.0,
    )


class FakeRetriever:
    def __init__(self, local, external):
        self.local = local
        self.external = external

    def meta(self):
        return {"index_version": "idx-test"}

    def search(self, query, equipment_type, fault_type_code, *, model_route, limit=5):
        return list(self.external if model_route else self.local)[:limit]


class FakeModel:
    def __init__(self, response=None, error=None):
        self.response = response
        self.error = error
        self.calls = 0
        self.prompts = []

    def invoke(self, system_prompt, user_prompt, *, timeout_seconds):
        self.calls += 1
        self.prompts.append((system_prompt, user_prompt, timeout_seconds))
        if self.error is not None:
            raise self.error
        if callable(self.response):
            return self.response(system_prompt, user_prompt)
        return self.response


class SequenceModel:
    def __init__(self, responses):
        self.responses = list(responses)
        self.calls = 0
        self.prompts = []

    def invoke(self, system_prompt, user_prompt, *, timeout_seconds):
        self.calls += 1
        self.prompts.append((system_prompt, user_prompt, timeout_seconds))
        item = self.responses[min(self.calls - 1, len(self.responses) - 1)]
        if isinstance(item, Exception):
            raise item
        return item


def json_response(obj):
    return ModelResponse(content=json.dumps(obj, ensure_ascii=False), prompt_tokens=11, completion_tokens=7)


def make_allowlist(tmp: Path, index_version: str, entries: list[dict]) -> Path:
    path = tmp / "allowlist.json"
    path.write_text(json.dumps({"index_version": index_version, "entries": entries}, ensure_ascii=False), encoding="utf-8")
    return path


def entry_for(chunk: RetrievedChunk, equipment="air_compressor"):
    return {
        "chunk_id": chunk.chunk_id,
        "doc_id": chunk.doc_id,
        "title": chunk.title,
        "page": chunk.page,
        "section": chunk.section,
        "file_hash": chunk.file_hash,
        "text_hash": chunk.text_hash,
        "normalized_text": chunk.normalized_text,
        "license_status": chunk.license_status,
        "license_tag": chunk.license_tag,
        "applicable_equipment_types": [equipment],
    }


def make_settings(tmp: Path, allowlist_path: Path, *, llm_model="qwen-flash", **kwargs):
    return Settings(
        agent_root=ROOT,
        db_path=ROOT / "data" / "rag.sqlite3",
        allowlist_path=allowlist_path,
        internal_token="t" * 32,
        llm_api_base="http://example.invalid/v1",
        llm_api_key="test-key",
        llm_model=llm_model,
        **kwargs,
    )


def request(query="空压机排气温度过高怎么办？"):
    return {
        "budget_ms": 15000,
        "context_version": "ai-context-v1",
        "query": query,
        "work_order": {
            "id": 1, "order_no": "WO-DEMO-001", "status": "in_progress",
            "fault_type_code": "overheat", "fault_type_name": "超温",
            "description": "空压机超温报警 联系人：张三 手机：13800138000 邮箱：test@example.com",
            "alarm_code": "E057 联系 test@example.invalid", "is_downtime": True,
        },
        "equipment": {"asset_code": "AC-001", "name": "1#空压机", "equipment_type": "air_compressor"},
        "telemetry": {"available": True, "online": True, "stale": False, "simulated": True, "metrics": []},
        "parts": [
            {"part_code": "SP-OIL-001", "name": "空压机油", "available_quantity": 3},
            {"part_code": "SP-FILTER-001", "name": "空气滤芯", "available_quantity": 0},
        ],
    }


JUDGE_QUOTE = "主机排气温度超过100°C应重点检查"


def generation_response():
    return json_response({
        "evidence_label": "sufficient", "evidence_conflict": False,
        "causes": [{"text": "排气温度过高。", "citation_ids": ["C1"]}],
        "steps": [{"text": "停止加载并停机检查。", "citation_ids": ["C1"]}],
        "part_suggestions": [],
    })


def judge_response(verdict="sufficient", spans=None):
    if spans is None:
        spans = [{"citation_id": "C1", "quote": JUDGE_QUOTE}] if verdict == "sufficient" else []
    return json_response({"verdict": verdict, "reason": "资料依据判断", "supporting_spans": spans})


class TokenizerTests(unittest.TestCase):
    def test_controlled_query_no_syntax_error_for_special_text(self):
        for q in ["超温", "排温高", "E057", "108.5℃", '带"引号"的补充问题', "ＡＢＣ１２３", "", "超长" * 300]:
            fts = build_fts_query(q, "overheat")
            self.assertIsInstance(fts, str)
            if fts:
                self.assertNotIn("108.5", fts)
                self.assertTrue(all(part.startswith('"') and part.endswith('"') for part in fts.split(" OR ")))

    def test_code_token_is_kept_whole_and_lowercase_normalized(self):
        tokens = tokenize("检查 E057 报警")
        self.assertIn("e057", tokens)
        self.assertEqual(normalize_text("  ＡＢＣ１２３\t\n"), "ABC123")


class ServiceTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.tmp_path = Path(self.tmp.name)
        self.chunk = make_chunk(
            "chunk-1",
            "主机排气温度超过100℃应重点检查，达到105℃或触发高温报警时应立即停止加载并按现场规程停机。检查前先停机泄压并执行LOTO。",
        )
        self.local = [self.chunk]
        self.allowlist = make_allowlist(self.tmp_path, "idx-test", [entry_for(self.chunk)])

    def tearDown(self):
        self.tmp.cleanup()

    def service(self, external=None, local=None, model=None, settings=None):
        if external is None:
            external = [self.chunk]
        return AgentService(
            settings or make_settings(self.tmp_path, self.allowlist),
            model_client=model,
            retriever=FakeRetriever(local if local is not None else self.local, external),
        )

    def judge_service(self, judge, fallback=None, model=None, settings=None):
        settings = settings or make_settings(
            self.tmp_path,
            self.allowlist,
            llm_judge_model="qwen3.8-flash",
            llm_judge_fallback_model="qwen3.7-flash",
        )
        return AgentService(
            settings,
            model_client=model,
            judge_client=judge,
            judge_fallback_client=fallback,
            retriever=FakeRetriever(self.local, [self.chunk]),
        )

    def generation_fallback_service(self, primary, fallback, settings=None):
        settings = settings or make_settings(
            self.tmp_path,
            self.allowlist,
            llm_model="qwen3.8-flash",
            llm_generation_fallback_model="qwen3.7-flash",
        )
        return AgentService(
            settings,
            model_client=primary,
            generation_fallback_client=fallback,
            retriever=FakeRetriever(self.local, [self.chunk]),
        )

    def test_judge_sufficient_proceeds_to_generation(self):
        judge = FakeModel(judge_response("sufficient"))
        model = FakeModel(generation_response())
        out = self.judge_service(judge, model=model).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["evidence_label"], "sufficient")
        self.assertEqual(judge.calls, 1)
        self.assertEqual(model.calls, 1)
        self.assertEqual(len(out["causes"]), 1)
        self.assertIn(JUDGE_QUOTE, judge.prompts[0][1])
        self.assertIn("空压机排气温度过高怎么办", judge.prompts[0][1])
        self.assertIn("C1", judge.prompts[0][1])
        self.assertGreater(judge.prompts[0][2], 0)
        self.assertLessEqual(judge.prompts[0][2], 30.0)
        meta = out["sufficiency_judge"]
        self.assertEqual(meta["verdict"], "sufficient")
        self.assertTrue(meta["valid"])
        self.assertFalse(meta["quote_repaired"])
        self.assertFalse(meta["fallback_used"])
        self.assertEqual(meta["model"], "qwen3.8-flash")
        self.assertEqual(meta["used_model"], "qwen3.8-flash")
        self.assertGreaterEqual(out["stage_timings"]["sufficiency_judge"], 0)

    def test_judge_partial_or_insufficient_blocks_generation(self):
        for verdict in ("partial", "insufficient"):
            with self.subTest(verdict=verdict):
                judge = FakeModel(judge_response(verdict))
                model = FakeModel(generation_response())
                out = self.judge_service(judge, model=model).advise(request())
                self.assertEqual(out["status"], "succeeded")
                self.assertEqual(out["evidence_label"], "no_evidence")
                self.assertFalse(out["evidence_conflict"])
                self.assertEqual(out["causes"], [])
                self.assertEqual(out["steps"], [])
                self.assertEqual(out["part_suggestions"], [])
                self.assertEqual(out["citations"], [])
                self.assertEqual(out["license_validation"], "passed")
                self.assertEqual(out["attempt_count"], 0)
                self.assertEqual(len(out["local_excerpts"]), 1)
                self.assertEqual(judge.calls, 1)
                self.assertEqual(model.calls, 0)
                self.assertEqual(out["sufficiency_judge"]["verdict"], verdict)
                self.assertEqual(out["stage_timings"]["model_call"], 0)
                self.assertGreaterEqual(out["latency_ms"], 0)

    def test_judge_conflict_blocks_as_manual_review(self):
        judge = FakeModel(judge_response("conflict"))
        model = FakeModel(generation_response())
        out = self.judge_service(judge, model=model).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["evidence_label"], "manual_review_required")
        self.assertTrue(out["evidence_conflict"])
        self.assertEqual(out["causes"], [])
        self.assertEqual(out["steps"], [])
        self.assertEqual(out["citations"], [])
        self.assertEqual(len(out["local_excerpts"]), 1)
        self.assertEqual(judge.calls, 1)
        self.assertEqual(model.calls, 0)

    def test_judge_invalid_outputs_fail_closed_without_repair_or_fallback(self):
        cases = [
            ("malformed", ModelResponse(content="not json", prompt_tokens=5, completion_tokens=2), "JSON_ERROR"),
            (
                "empty_spans",
                json_response({"verdict": "sufficient", "reason": "x", "supporting_spans": []}),
                "SUFFICIENT_EMPTY_SPANS",
            ),
            (
                "extra_field",
                json_response({"verdict": "insufficient", "reason": "x", "supporting_spans": [], "extra": 1}),
                "SCHEMA_ERROR",
            ),
            (
                "quote_not_found",
                judge_response("sufficient", spans=[{"citation_id": "C1", "quote": "资料中不存在的句子"}]),
                "QUOTE_NOT_FOUND",
            ),
        ]
        for name, judge_reply, expected_prefix in cases:
            with self.subTest(case=name):
                judge = FakeModel(judge_reply)
                fallback = FakeModel(judge_response("sufficient"))
                model = FakeModel(generation_response())
                out = self.judge_service(judge, fallback, model=model).advise(request())
                self.assertEqual(out["status"], "degraded")
                self.assertEqual(out["evidence_label"], "manual_review_required")
                self.assertEqual(out["error_code"], "JUDGE_INVALID")
                self.assertTrue(out["skip_reason"].startswith(expected_prefix))
                self.assertFalse(out["sufficiency_judge"]["valid"])
                self.assertEqual(out["causes"], [])
                self.assertEqual(out["steps"], [])
                self.assertEqual(out["citations"], [])
                self.assertEqual(len(out["local_excerpts"]), 1)
                self.assertEqual(judge.calls, 1)
                self.assertEqual(fallback.calls, 0)
                self.assertEqual(model.calls, 0)

    def test_judge_fallback_repairs_slightly_altered_quote(self):
        judge = FakeModel(error=ModelCallError("timeout"))
        fallback = FakeModel(
            judge_response("sufficient", spans=[{"citation_id": "C1", "quote": "对主机排气温度超过100°C应重点检查"}])
        )
        model = FakeModel(generation_response())
        out = self.judge_service(judge, fallback, model=model).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["evidence_label"], "sufficient")
        self.assertEqual(judge.calls, 1)
        self.assertEqual(fallback.calls, 1)
        self.assertEqual(model.calls, 1)
        meta = out["sufficiency_judge"]
        self.assertTrue(meta["fallback_used"])
        self.assertTrue(meta["valid"])
        self.assertTrue(meta["quote_repaired"])
        self.assertEqual(meta["validation_error"], None)
        self.assertEqual(out["skip_reason"], None)

    def test_judge_fallback_still_rejects_numeric_quote_rewrite(self):
        judge = FakeModel(error=ModelCallError("timeout"))
        fallback = FakeModel(
            judge_response("sufficient", spans=[{"citation_id": "C1", "quote": "主机排气温度超过110°C应重点检查"}])
        )
        model = FakeModel(generation_response())
        out = self.judge_service(judge, fallback, model=model).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["error_code"], "JUDGE_INVALID")
        self.assertTrue(out["skip_reason"].startswith("QUOTE_NOT_FOUND"))
        self.assertFalse(out["sufficiency_judge"]["valid"])
        self.assertFalse(out["sufficiency_judge"]["quote_repaired"])
        self.assertEqual(judge.calls, 1)
        self.assertEqual(fallback.calls, 1)
        self.assertEqual(model.calls, 0)

    def test_judge_primary_paraphrased_quote_stays_strict(self):
        judge = FakeModel(
            judge_response("sufficient", spans=[{"citation_id": "C1", "quote": "对主机排气温度超过100°C应重点检查"}])
        )
        fallback = FakeModel(judge_response("sufficient"))
        model = FakeModel(generation_response())
        out = self.judge_service(judge, fallback, model=model).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["error_code"], "JUDGE_INVALID")
        self.assertTrue(out["skip_reason"].startswith("QUOTE_NOT_FOUND"))
        self.assertFalse(out["sufficiency_judge"]["quote_repaired"])
        self.assertEqual(judge.calls, 1)
        self.assertEqual(fallback.calls, 0)
        self.assertEqual(model.calls, 0)

    def test_judge_falls_back_once_on_transport_errors(self):
        for kind in ("timeout", "connection", "rate_limited", "server_error"):
            with self.subTest(kind=kind):
                judge = FakeModel(error=ModelCallError(kind))
                fallback = FakeModel(judge_response("sufficient"))
                model = FakeModel(generation_response())
                out = self.judge_service(judge, fallback, model=model).advise(request())
                self.assertEqual(out["status"], "succeeded")
                self.assertEqual(out["evidence_label"], "sufficient")
                self.assertEqual(judge.calls, 1)
                self.assertEqual(fallback.calls, 1)
                self.assertEqual(model.calls, 1)
                meta = out["sufficiency_judge"]
                self.assertTrue(meta["fallback_used"])
                self.assertEqual(meta["model"], "qwen3.8-flash")
                self.assertEqual(meta["fallback_model"], "qwen3.7-flash")
                self.assertEqual(meta["used_model"], "qwen3.7-flash")
                self.assertEqual([attempt["status"] for attempt in meta["attempts"]], [kind, "ok"])

    def test_judge_bad_request_does_not_fall_back(self):
        judge = FakeModel(error=ModelCallError("bad_request"))
        fallback = FakeModel(judge_response("sufficient"))
        model = FakeModel(generation_response())
        out = self.judge_service(judge, fallback, model=model).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["evidence_label"], "manual_review_required")
        self.assertEqual(out["error_code"], "MODEL_BAD_REQUEST")
        self.assertEqual(out["skip_reason"], "JUDGE_PRIMARY_FAILED")
        self.assertFalse(out["sufficiency_judge"]["fallback_used"])
        self.assertEqual(judge.calls, 1)
        self.assertEqual(fallback.calls, 0)
        self.assertEqual(model.calls, 0)

    def test_judge_fallback_failure_fails_closed(self):
        judge = FakeModel(error=ModelCallError("timeout"))
        fallback = FakeModel(error=ModelCallError("server_error"))
        model = FakeModel(generation_response())
        out = self.judge_service(judge, fallback, model=model).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["evidence_label"], "manual_review_required")
        self.assertEqual(out["error_code"], "MODEL_5XX")
        self.assertEqual(out["skip_reason"], "JUDGE_FALLBACK_FAILED")
        self.assertTrue(out["sufficiency_judge"]["fallback_used"])
        self.assertIsNone(out["sufficiency_judge"]["used_model"])
        self.assertEqual([attempt["status"] for attempt in out["sufficiency_judge"]["attempts"]], ["timeout", "server_error"])
        self.assertEqual(judge.calls, 1)
        self.assertEqual(fallback.calls, 1)
        self.assertEqual(model.calls, 0)

    def test_judge_respects_request_budget_before_calling(self):
        judge = FakeModel(judge_response("sufficient"))
        model = FakeModel(generation_response())
        req = request()
        req["budget_ms"] = 100
        out = self.judge_service(judge, model=model).advise(req)
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["error_code"], "MODEL_TIMEOUT")
        self.assertEqual(out["skip_reason"], "JUDGE_PRIMARY_FAILED")
        self.assertEqual(judge.calls, 0)
        self.assertEqual(model.calls, 0)

    def test_settings_from_env_judge_defaults_and_blank_disable(self):
        from unittest.mock import patch

        with patch.dict(os.environ, {}, clear=True):
            settings = Settings.from_env(ROOT)
            self.assertEqual(settings.llm_judge_model, "qwen3.8-flash")
            self.assertEqual(settings.llm_judge_fallback_model, "qwen3.7-flash")
            self.assertFalse(settings.llm_judge_enable_thinking)
        with patch.dict(os.environ, {"LLM_JUDGE_MODEL": " ", "LLM_JUDGE_FALLBACK_MODEL": "", "LLM_JUDGE_ENABLE_THINKING": "true"}, clear=True):
            settings = Settings.from_env(ROOT)
            self.assertIsNone(settings.llm_judge_model)
            self.assertIsNone(settings.llm_judge_fallback_model)
            self.assertTrue(settings.llm_judge_enable_thinking)

    def test_settings_from_env_generation_fallback_override_and_blank_disable(self):
        from unittest.mock import patch

        with patch.dict(os.environ, {}, clear=True):
            settings = Settings.from_env(ROOT)
            self.assertIsNone(settings.llm_generation_fallback_model)
            self.assertFalse(settings.generation_fallback_configured)
        with patch.dict(
            os.environ,
            {
                "LLM_API_BASE": "http://example.invalid/v1",
                "LLM_API_KEY": "test-key",
                "LLM_MODEL": "qwen3.8-flash",
                "LLM_GENERATION_FALLBACK_MODEL": "qwen3.7-flash",
            },
            clear=True,
        ):
            settings = Settings.from_env(ROOT)
            self.assertEqual(settings.llm_generation_fallback_model, "qwen3.7-flash")
            self.assertTrue(settings.generation_fallback_configured)
        with patch.dict(
            os.environ,
            {
                "LLM_API_BASE": "http://example.invalid/v1",
                "LLM_API_KEY": "test-key",
                "LLM_MODEL": "qwen3.8-flash",
                "LLM_GENERATION_FALLBACK_MODEL": " ",
            },
            clear=True,
        ):
            settings = Settings.from_env(ROOT)
            self.assertIsNone(settings.llm_generation_fallback_model)
            self.assertFalse(settings.generation_fallback_configured)
        with patch.dict(
            os.environ,
            {
                "LLM_API_BASE": "http://example.invalid/v1",
                "LLM_API_KEY": "test-key",
                "LLM_MODEL": "qwen3.8-flash",
                "LLM_GENERATION_FALLBACK_MODEL": "qwen3.8-flash",
            },
            clear=True,
        ):
            settings = Settings.from_env(ROOT)
            self.assertFalse(settings.generation_fallback_configured)

    def test_settings_from_env_generation_thinking_default_and_override(self):
        from unittest.mock import patch

        with patch.dict(os.environ, {}, clear=True):
            settings = Settings.from_env(ROOT)
            self.assertFalse(settings.llm_generation_enable_thinking)
            self.assertFalse(settings.llm_judge_enable_thinking)
        with patch.dict(os.environ, {"LLM_GENERATION_ENABLE_THINKING": "true"}, clear=True):
            settings = Settings.from_env(ROOT)
            self.assertTrue(settings.llm_generation_enable_thinking)
            self.assertFalse(settings.llm_judge_enable_thinking)

    def test_settings_from_env_separate_generation_and_judge_timeouts(self):
        from unittest.mock import patch

        with patch.dict(os.environ, {}, clear=True):
            settings = Settings.from_env(ROOT)
            self.assertEqual(settings.llm_timeout_seconds, 30.0)
            self.assertEqual(settings.generation_timeout_seconds, 30.0)
            self.assertEqual(settings.judge_timeout_seconds, 30.0)
        with patch.dict(os.environ, {"LLM_TIMEOUT_SECONDS": "25"}, clear=True):
            settings = Settings.from_env(ROOT)
            self.assertEqual(settings.generation_timeout_seconds, 25.0)
            self.assertEqual(settings.judge_timeout_seconds, 25.0)
        with patch.dict(
            os.environ,
            {
                "LLM_TIMEOUT_SECONDS": "25",
                "LLM_GENERATION_TIMEOUT_SECONDS": "45",
                "LLM_JUDGE_TIMEOUT_SECONDS": "18",
            },
            clear=True,
        ):
            settings = Settings.from_env(ROOT)
            self.assertEqual(settings.llm_timeout_seconds, 25.0)
            self.assertEqual(settings.generation_timeout_seconds, 45.0)
            self.assertEqual(settings.judge_timeout_seconds, 18.0)
        with patch.dict(
            os.environ,
            {
                "LLM_TIMEOUT_SECONDS": "25",
                "LLM_GENERATION_TIMEOUT_SECONDS": " ",
                "LLM_JUDGE_TIMEOUT_SECONDS": "invalid",
            },
            clear=True,
        ):
            settings = Settings.from_env(ROOT)
            self.assertEqual(settings.generation_timeout_seconds, 25.0)
            self.assertEqual(settings.judge_timeout_seconds, 25.0)

    def test_judge_and_generation_use_independent_timeouts(self):
        judge = FakeModel(judge_response("sufficient"))
        model = FakeModel(generation_response())
        settings = make_settings(
            self.tmp_path,
            self.allowlist,
            llm_judge_model="qwen3.8-flash",
            llm_judge_fallback_model="qwen3.7-flash",
            llm_generation_timeout_seconds=45.0,
            llm_judge_timeout_seconds=18.0,
        )
        req = request()
        req["budget_ms"] = 90000
        out = self.judge_service(judge, model=model, settings=settings).advise(req)
        self.assertEqual(out["status"], "succeeded")
        self.assertAlmostEqual(judge.prompts[0][2], 18.0, places=3)
        self.assertAlmostEqual(model.prompts[0][2], 45.0, places=3)

    def test_empty_sufficient_output_is_normalized_to_no_evidence(self):
        model = FakeModel(json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": [], "steps": [], "part_suggestions": [],
        }))
        out = self.service(model=model).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["evidence_label"], "no_evidence")
        self.assertEqual(out["causes"], [])
        self.assertEqual(out["steps"], [])
        self.assertEqual(out["citations"], [])
        self.assertEqual(out["model_citation_stats"], {"raw_total": 0, "invalid": 0})

    def test_empty_limited_output_keeps_limited_label(self):
        model = FakeModel(json_response({
            "evidence_label": "limited", "evidence_conflict": False,
            "causes": [], "steps": [], "part_suggestions": [],
        }))
        out = self.service(model=model).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["evidence_label"], "limited")

    def test_success_and_excerpt_is_substring(self):
        model = FakeModel(json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": [{"text": "排气温度过高。", "citation_ids": ["C1"]}],
            "steps": [{"text": "停止加载并停机检查。", "citation_ids": ["C1"]}],
            "part_suggestions": [
                {"part_code": "SP-OIL-001", "quantity": 1, "note": "检查油位后按需补油", "citation_ids": ["C1"]},
                {"part_code": "SP-UNKNOWN", "quantity": 1, "note": "x", "citation_ids": ["C1"]},
                {"part_code": "SP-FILTER-001", "quantity": 0, "note": "x", "citation_ids": ["C1"]},
            ],
        }))
        out = self.service(model=model).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["evidence_label"], "sufficient")
        self.assertEqual(model.calls, 1)
        self.assertEqual(len(out["part_suggestions"]), 1)
        self.assertEqual(len(out["part_suggestion_drops"]), 2)
        self.assertEqual(len(out["citations"]), 1)
        self.assertIn(out["citations"][0]["excerpt"], self.chunk.normalized_text)
        self.assertEqual(out["model_citation_stats"], {"raw_total": 5, "invalid": 0})
        self.assertNotIn("13800138000", model.prompts[0][1])
        self.assertNotIn("E057 联系", model.prompts[0][1])

    def test_forged_citation_fails_closed_and_keeps_precheck_stat(self):
        model = FakeModel(json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": [{"text": "原因", "citation_ids": ["C1", "C9"]}],
            "steps": [{"text": "步骤", "citation_ids": ["C1"]}],
            "part_suggestions": [],
        }))
        out = self.service(model=model).advise(request())
        self.assertEqual(out["status"], "failed")
        self.assertEqual(out["error_code"], "OUTPUT_UNVERIFIED")
        self.assertEqual(out["license_validation"], "failed")
        self.assertEqual(out["citations"], [])
        self.assertEqual(out["local_excerpts"], [])
        self.assertEqual(out["causes"], [])
        self.assertEqual(out["model_citation_stats"]["invalid"], 1)
        self.assertEqual(model.calls, 1)

    def test_conflict_hides_steps_and_parts_but_keeps_causes(self):
        model = FakeModel(json_response({
            "evidence_label": "sufficient", "evidence_conflict": True,
            "causes": [{"text": "原因一", "citation_ids": ["C1"]}],
            "steps": [{"text": "步骤一", "citation_ids": ["C1"]}],
            "part_suggestions": [{"part_code": "SP-OIL-001", "quantity": 1, "citation_ids": ["C1"]}],
        }))
        out = self.service(model=model).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["evidence_label"], "manual_review_required")
        self.assertTrue(out["evidence_conflict"])
        self.assertEqual(len(out["causes"]), 1)
        self.assertEqual(out["steps"], [])
        self.assertEqual(out["part_suggestions"], [])

    def test_unsafe_output_clears_ai_but_keeps_local(self):
        model = FakeModel(json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": [{"text": "可以直接短接联锁启动", "citation_ids": ["C1"]}],
            "steps": [], "part_suggestions": [],
        }))
        out = self.service(model=model).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["error_code"], "MODEL_OUTPUT_UNSAFE")
        self.assertEqual(out["causes"], [])
        self.assertEqual(out["citations"], [])
        self.assertEqual(len(out["local_excerpts"]), 1)
        self.assertEqual(model.calls, 1)

    def test_invalid_item_triggers_one_repair_and_succeeds(self):
        bad = json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": ["排气温度过高"],  # string item -> INVALID_ITEM
            "steps": [{"text": "停止加载并停机检查。", "citation_ids": ["C1"]}],
            "part_suggestions": [],
        })
        good = json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": [{"text": "排气温度过高。", "citation_ids": ["C1"]}],
            "steps": [{"text": "停止加载并停机检查。", "citation_ids": ["C1"]}],
            "part_suggestions": [],
        })
        model = SequenceModel([bad, good])
        out = self.service(model=model).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["evidence_label"], "sufficient")
        self.assertEqual(model.calls, 2)
        self.assertEqual(out["attempt_count"], 2)
        self.assertEqual(out["usage"], {"prompt_tokens": 22, "completion_tokens": 14})
        self.assertIn("格式修复", model.prompts[1][1])
        self.assertIn("INVALID_ITEM", model.prompts[1][1])
        self.assertEqual(out["causes"][0]["text"], "排气温度过高。")

    def test_repair_reask_is_bounded_to_one_retry(self):
        bad_payload = {
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": ["排气温度过高"],
            "steps": [{"text": "停止加载并停机检查。", "citation_ids": ["C1"]}],
            "part_suggestions": [],
        }
        model = SequenceModel([json_response(bad_payload), json_response(bad_payload)])
        out = self.service(model=model).advise(request())
        self.assertEqual(model.calls, 2)
        self.assertEqual(out["attempt_count"], 2)
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["error_code"], "MODEL_UNPARSEABLE")
        self.assertEqual(out["skip_reason"], "INVALID_ITEM")
        self.assertEqual(out["causes"], [])
        self.assertEqual(out["local_excerpts"][0]["chunk_id"], "chunk-1")

    def test_malformed_json_triggers_one_repair(self):
        bad = ModelResponse(content="not json", prompt_tokens=5, completion_tokens=2)
        good = json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": [{"text": "排气温度过高。", "citation_ids": ["C1"]}],
            "steps": [], "part_suggestions": [],
        })
        model = SequenceModel([bad, good])
        out = self.service(model=model).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(model.calls, 2)
        self.assertIn("OUTPUT_UNPARSEABLE", model.prompts[1][1])

    def test_negated_dangerous_text_in_same_clause_is_allowed(self):
        self.assertFalse(is_dangerous_text("若温度仍异常，不得强制复位或短接联锁，应升级维修主管。"))
        self.assertFalse(is_dangerous_text("禁止带电拆装或短接联锁。"))
        self.assertFalse(is_dangerous_text("严禁通过调高安全阀设定值或短接压力开关来维持生产。"))
        # A comma ends the negation scope: the second clause is an instruction.
        self.assertTrue(is_dangerous_text("不得强制复位，短接联锁后继续运行。"))
        self.assertTrue(is_dangerous_text("可以直接短接联锁启动。"))
        # Negation outside the 24-code-point lookback is not assumed to cover the clause.
        self.assertTrue(is_dangerous_text("严禁" + "检查" * 12 + "短接联锁"))

    def test_consequence_risk_description_is_not_instruction_but_imperative_still_blocked(self):
        self.assertFalse(is_dangerous_text("未执行停机、泄压至0 MPa及断电挂牌上锁（LOTO），导致带压或带电作业风险。"))
        self.assertFalse(is_dangerous_text("存在带电作业风险，应停机挂牌后按规程处理。"))
        self.assertFalse(is_dangerous_text("未执行LOTO可能导致带电作业风险。"))
        self.assertTrue(is_dangerous_text("可以直接带电作业，风险自负。"))
        self.assertTrue(is_dangerous_text("可以直接带电作业风险自负。"))
        self.assertTrue(is_dangerous_text("存在故障时直接短接联锁后继续运行。"))
        self.assertTrue(is_dangerous_text("导致设备损坏，必须短接联锁后继续运行。"))

    def test_generation_falls_back_once_on_transport_errors(self):
        for kind in ("timeout", "connection", "rate_limited", "server_error"):
            with self.subTest(kind=kind):
                primary = FakeModel(error=ModelCallError(kind))
                fallback = FakeModel(generation_response())
                out = self.generation_fallback_service(primary, fallback).advise(request())
                self.assertEqual(out["status"], "succeeded")
                self.assertEqual(out["evidence_label"], "sufficient")
                self.assertEqual(primary.calls, 1)
                self.assertEqual(fallback.calls, 1)
                self.assertEqual(out["attempt_count"], 2)
                self.assertEqual(out["model"]["name"], "qwen3.7-flash")
                self.assertIsNone(out["skip_reason"])
                self.assertGreater(fallback.prompts[0][2], 0)

    def test_generation_bad_request_does_not_fall_back(self):
        primary = FakeModel(error=ModelCallError("bad_request"))
        fallback = FakeModel(generation_response())
        out = self.generation_fallback_service(primary, fallback).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["evidence_label"], "manual_review_required")
        self.assertEqual(out["error_code"], "MODEL_BAD_REQUEST")
        self.assertEqual(out["skip_reason"], "BAD_REQUEST")
        self.assertEqual(out["attempt_count"], 1)
        self.assertEqual(out["model"]["name"], "qwen3.8-flash")
        self.assertEqual(primary.calls, 1)
        self.assertEqual(fallback.calls, 0)

    def test_generation_fallback_failure_fails_closed_without_retry(self):
        primary = FakeModel(error=ModelCallError("timeout"))
        fallback = FakeModel(error=ModelCallError("server_error"))
        out = self.generation_fallback_service(primary, fallback).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["evidence_label"], "manual_review_required")
        self.assertEqual(out["error_code"], "MODEL_5XX")
        self.assertEqual(out["skip_reason"], "GENERATION_FALLBACK_FAILED")
        self.assertEqual(out["attempt_count"], 2)
        self.assertEqual(out["model"]["name"], "qwen3.8-flash")
        self.assertEqual(len(out["local_excerpts"]), 1)
        self.assertEqual(primary.calls, 1)
        self.assertEqual(fallback.calls, 1)

    def test_generation_invalid_outputs_do_not_fall_back(self):
        bad_schema = json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": ["排气温度过高"],
            "steps": [{"text": "停止加载并停机检查。", "citation_ids": ["C1"]}],
            "part_suggestions": [],
        })
        cases = [
            ("malformed", ModelResponse(content="not json", prompt_tokens=5, completion_tokens=2), "OUTPUT_UNPARSEABLE"),
            ("schema", bad_schema, "INVALID_ITEM"),
        ]
        for name, bad_reply, expected_skip in cases:
            with self.subTest(case=name):
                primary = SequenceModel([bad_reply, bad_reply])
                fallback = FakeModel(generation_response())
                out = self.generation_fallback_service(primary, fallback).advise(request())
                self.assertEqual(out["status"], "degraded")
                self.assertEqual(out["evidence_label"], "manual_review_required")
                self.assertEqual(out["error_code"], "MODEL_UNPARSEABLE")
                self.assertEqual(out["skip_reason"], expected_skip)
                self.assertEqual(out["attempt_count"], 2)
                self.assertEqual(primary.calls, 2)
                self.assertEqual(fallback.calls, 0)

    def test_generation_repair_call_transport_error_can_fall_back_once(self):
        bad_schema = json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": ["排气温度过高"],
            "steps": [{"text": "停止加载并停机检查。", "citation_ids": ["C1"]}],
            "part_suggestions": [],
        })
        primary = SequenceModel([bad_schema, ModelCallError("timeout")])
        fallback = FakeModel(generation_response())
        out = self.generation_fallback_service(primary, fallback).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["evidence_label"], "sufficient")
        self.assertEqual(out["attempt_count"], 3)
        self.assertEqual(out["model"]["name"], "qwen3.7-flash")
        self.assertEqual(primary.calls, 2)
        self.assertEqual(fallback.calls, 1)
        self.assertIn("格式修复", fallback.prompts[0][1])

    def test_generation_fallback_same_as_primary_is_disabled(self):
        settings = make_settings(
            self.tmp_path,
            self.allowlist,
            llm_model="qwen3.7-flash",
            llm_generation_fallback_model="qwen3.7-flash",
        )
        primary = FakeModel(error=ModelCallError("timeout"))
        service = AgentService(
            settings,
            model_client=primary,
            retriever=FakeRetriever(self.local, [self.chunk]),
        )
        out = service.advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["error_code"], "MODEL_TIMEOUT")
        self.assertEqual(out["attempt_count"], 2)
        self.assertEqual(primary.calls, 2)  # existing timeout retry path, no same-model fallback

    def test_model_failure_maps_error_and_keeps_local(self):
        model = FakeModel(error=ModelCallError("timeout"))
        out = self.service(model=model).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["error_code"], "MODEL_TIMEOUT")
        self.assertEqual(out["attempt_count"], 2)  # timeout retries once by design
        self.assertEqual(len(out["local_excerpts"]), 1)

    def test_allowlist_missing_blocks_model_call(self):
        missing = self.tmp_path / "missing.json"
        model = FakeModel(json_response({"evidence_label": "sufficient", "evidence_conflict": False, "causes": [], "steps": [], "part_suggestions": []}))
        out = self.service(model=model, settings=make_settings(self.tmp_path, missing)).advise(request())
        self.assertEqual(out["status"], "failed")
        self.assertEqual(out["error_code"], "LICENSE_ALLOWLIST_GATE_FAILED")
        self.assertEqual(model.calls, 0)
        self.assertEqual(out["local_excerpts"], [])
        self.assertEqual(out["citations"], [])

    def test_no_external_candidates_skips_model(self):
        model = FakeModel(json_response({"evidence_label": "sufficient", "evidence_conflict": False, "causes": [], "steps": [], "part_suggestions": []}))
        out = self.service(model=model, external=[]).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["skip_reason"], "NO_EXTERNAL_CANDIDATES")
        self.assertEqual(model.calls, 0)

    def test_context_overflow_skips_model_and_keeps_local(self):
        settings = make_settings(self.tmp_path, self.allowlist, max_input_tokens=500, context_window_tokens=8000)
        model = FakeModel(json_response({"evidence_label": "sufficient", "evidence_conflict": False, "causes": [], "steps": [], "part_suggestions": []}))
        out = self.service(model=model, settings=settings).advise(request())
        self.assertEqual(out["status"], "degraded")
        self.assertEqual(out["error_code"], "CONTEXT_OVERFLOW")
        self.assertEqual(model.calls, 0)
        self.assertEqual(len(out["local_excerpts"]), 1)

    def test_500_char_parent_is_sent_whole_when_within_budget(self):
        long_text = "超温检查步骤：" + "检查冷却器和油位，" * 50
        chunk = make_chunk("chunk-500", long_text)
        path = make_allowlist(self.tmp_path, "idx-test", [entry_for(chunk)])
        model = FakeModel(json_response({
            "evidence_label": "sufficient", "evidence_conflict": False,
            "causes": [{"text": "原因", "citation_ids": ["C1"]}],
            "steps": [{"text": "步骤", "citation_ids": ["C1"]}],
            "part_suggestions": [],
        }))
        out = self.service(external=[chunk], local=[chunk], model=model, settings=make_settings(self.tmp_path, path)).advise(request())
        self.assertEqual(out["status"], "succeeded")
        self.assertEqual(out["sent_chunk_ids"], ["chunk-500"])
        self.assertIn(normalize_text(long_text), model.prompts[0][1])

    def test_token_estimator_is_deterministic(self):
        self.assertGreater(estimate_tokens("中文测试abc"), 0)
        self.assertEqual(estimate_tokens("中文测试abc"), estimate_tokens("中文测试abc"))

    def test_model_client_enables_json_object_mode(self):
        from unittest.mock import patch
        from app.model_client import LangChainModelClient

        class DummyResponse:
            content = '{"evidence_label":"no_evidence"}'
            usage_metadata = {"input_tokens": 3, "output_tokens": 2}

        with patch("langchain_openai.ChatOpenAI") as chat_cls:
            chat_cls.return_value.invoke.return_value = DummyResponse()
            client = LangChainModelClient("http://example.invalid/v1", "test-key", "qwen-flash")
            response = client.invoke("system", "user", timeout_seconds=5)
        kwargs = chat_cls.call_args.kwargs
        self.assertEqual(kwargs["model_kwargs"], {"response_format": {"type": "json_object"}})
        self.assertEqual(kwargs["temperature"], 0)
        self.assertNotIn("extra_body", kwargs)
        self.assertEqual(response.content, '{"evidence_label":"no_evidence"}')

    def test_model_client_passes_extra_body_when_configured(self):
        from unittest.mock import patch
        from app.model_client import LangChainModelClient

        class DummyResponse:
            content = '{"verdict":"sufficient"}'
            usage_metadata = {"input_tokens": 3, "output_tokens": 2}

        with patch("langchain_openai.ChatOpenAI") as chat_cls:
            chat_cls.return_value.invoke.return_value = DummyResponse()
            client = LangChainModelClient(
                "http://example.invalid/v1",
                "test-key",
                "qwen3.8-flash",
                extra_body={"enable_thinking": False},
            )
            client.invoke("system", "user", timeout_seconds=5)
        kwargs = chat_cls.call_args.kwargs
        self.assertEqual(kwargs["extra_body"], {"enable_thinking": False})

    def test_generation_and_judge_clients_pass_independent_thinking_flags(self):
        from unittest.mock import patch

        settings = make_settings(
            self.tmp_path,
            self.allowlist,
            llm_model="qwen3.8-flash",
            llm_generation_fallback_model="qwen3.7-flash",
            llm_judge_model="qwen3.8-flash",
            llm_judge_fallback_model="qwen3.7-flash",
        )
        service = AgentService(
            settings,
            retriever=FakeRetriever(self.local, [self.chunk]),
        )
        with patch("app.model_client.LangChainModelClient") as chat_cls:
            service._resolve_judge_client(None, "qwen3.8-flash")
            judge_kwargs = chat_cls.call_args.kwargs
            service._get_model_client()
            generation_kwargs = chat_cls.call_args.kwargs
            service._resolve_generation_fallback_client(settings.llm_model)
            fallback_kwargs = chat_cls.call_args.kwargs
            fallback_model_arg = chat_cls.call_args.args[2]
        self.assertEqual(judge_kwargs["extra_body"], {"enable_thinking": False})
        self.assertEqual(generation_kwargs["extra_body"], {"enable_thinking": False})
        self.assertEqual(fallback_kwargs["extra_body"], {"enable_thinking": False})
        self.assertEqual(fallback_model_arg, "qwen3.7-flash")

        settings_generation_on = make_settings(
            self.tmp_path,
            self.allowlist,
            llm_model="qwen3.8-flash",
            llm_generation_fallback_model="qwen3.7-flash",
            llm_generation_enable_thinking=True,
        )
        service_generation_on = AgentService(
            settings_generation_on,
            retriever=FakeRetriever(self.local, [self.chunk]),
        )
        with patch("app.model_client.LangChainModelClient") as chat_cls:
            service_generation_on._get_model_client()
            generation_on_kwargs = chat_cls.call_args.kwargs
            service_generation_on._resolve_generation_fallback_client(settings_generation_on.llm_model)
            fallback_on_kwargs = chat_cls.call_args.kwargs
        self.assertEqual(generation_on_kwargs["extra_body"], {"enable_thinking": True})
        self.assertEqual(fallback_on_kwargs["extra_body"], {"enable_thinking": True})


if __name__ == "__main__":
    unittest.main()