import json
import logging
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from app import observability as obs
from app.model_client import ModelCallError, ModelResponse


def metric_value(text: str, name: str, *fragments: str) -> float:
    for line in text.splitlines():
        if line.startswith(name + "{") or line.startswith(name + " "):
            if all(fragment in line for fragment in fragments):
                return float(line.rsplit(" ", 1)[1])
    return 0.0


class SuccessfulModel:
    def __init__(self):
        self.prompts = []

    def invoke(self, system_prompt, user_prompt, *, timeout_seconds):
        self.prompts.append((system_prompt, user_prompt))
        return ModelResponse(content="SECRET_OUTPUT", prompt_tokens=12, completion_tokens=7)


class FailingModel:
    def invoke(self, system_prompt, user_prompt, *, timeout_seconds):
        raise ModelCallError("timeout", "SECRET_PROMPT_CONTENT")


class ObservabilityTests(unittest.TestCase):
    def test_trace_id_validation_and_context(self):
        self.assertEqual("trace-valid-1234", obs.resolve_trace_id("trace-valid-1234"))
        generated = obs.resolve_trace_id("bad id!")
        self.assertNotEqual("bad id!", generated)
        self.assertGreaterEqual(len(generated), 8)
        token = obs.bind_trace_id("trace-context-1234")
        try:
            self.assertEqual("trace-context-1234", obs.current_trace_id())
        finally:
            obs.reset_trace_id(token)
        self.assertIsNone(obs.current_trace_id())

    def test_observed_model_client_records_calls_tokens_and_failure_without_prompt(self):
        model_name = "test-model-obs-ok"
        client = obs.observed_model_client(
            SuccessfulModel(), purpose="generation", role="primary", model_name=model_name
        )
        response = client.invoke("SECRET_SYSTEM", "SECRET_USER", timeout_seconds=1.0)
        self.assertEqual("SECRET_OUTPUT", response.content)

        text = obs.metrics_payload().decode()
        self.assertGreater(
            metric_value(
                text,
                "equipops_agent_model_calls_total",
                f'model="{model_name}"',
                'purpose="generation"',
                'role="primary"',
                'outcome="ok"',
            ),
            0.0,
        )
        self.assertGreater(
            metric_value(
                text,
                "equipops_agent_model_tokens_total",
                f'model="{model_name}"',
                'kind="prompt"',
            ),
            0.0,
        )
        self.assertGreater(
            metric_value(
                text,
                "equipops_agent_model_tokens_total",
                f'model="{model_name}"',
                'kind="completion"',
            ),
            0.0,
        )
        self.assertNotIn("SECRET_OUTPUT", text)
        self.assertNotIn("SECRET_SYSTEM", text)

        failing_name = "test-model-obs-fail"
        failing_client = obs.observed_model_client(
            FailingModel(), purpose="judge", role="fallback", model_name=failing_name
        )
        with self.assertRaises(ModelCallError):
            failing_client.invoke("SECRET_SYSTEM", "SECRET_USER", timeout_seconds=1.0)

        text = obs.metrics_payload().decode()
        self.assertGreater(
            metric_value(
                text,
                "equipops_agent_model_calls_total",
                f'model="{failing_name}"',
                'purpose="judge"',
                'role="fallback"',
                'outcome="timeout"',
            ),
            0.0,
        )
        self.assertNotIn("SECRET_PROMPT_CONTENT", text)

    def test_record_advice_result_updates_metrics_using_bounded_labels(self):
        before = obs.metrics_payload().decode()
        before_runs = metric_value(
            before,
            "equipops_agent_advice_runs_total",
            'status="succeeded"',
            'evidence_label="sufficient"',
        )
        before_judge = metric_value(
            before,
            "equipops_agent_judge_results_total",
            'verdict="sufficient"',
            'valid="true"',
            'fallback_used="false"',
        )
        result = {
            "status": "succeeded",
            "evidence_label": "sufficient",
            "latency_ms": 12345,
            "model": {"name": "test-model-obs-result"},
            "stage_timings": {
                "local_retrieval": 35,
                "sufficiency_judge": 3789,
                "model_call": 10465,
                "schema_validate": 0,
            },
            "sufficiency_judge": {
                "verdict": "sufficient",
                "valid": True,
                "fallback_used": False,
                "used_model": "test-model-obs-result",
            },
        }
        obs.record_advice_result(result)
        after = obs.metrics_payload().decode()
        self.assertEqual(
            before_runs + 1.0,
            metric_value(
                after,
                "equipops_agent_advice_runs_total",
                'status="succeeded"',
                'evidence_label="sufficient"',
            ),
        )
        self.assertEqual(
            before_judge + 1.0,
            metric_value(
                after,
                "equipops_agent_judge_results_total",
                'verdict="sufficient"',
                'valid="true"',
                'fallback_used="false"',
            ),
        )
        self.assertGreater(
            metric_value(after, "equipops_agent_stage_duration_seconds_count", 'stage="model_call"'),
            0.0,
        )

        before_zero = metric_value(after, "equipops_agent_stage_duration_seconds_count", 'stage="schema_validate"')
        obs.record_advice_result({**result, "stage_timings": {"schema_validate": 0}})
        after_zero = metric_value(
            obs.metrics_payload().decode(),
            "equipops_agent_stage_duration_seconds_count",
            'stage="schema_validate"',
        )
        self.assertEqual(before_zero, after_zero)

    def test_json_formatter_and_allowlist_drop_sensitive_fields(self):
        record = logging.LogRecord("equipops.agent", logging.INFO, __file__, 1, "test.event", (), None)
        record.fields = {
            "business_status": "succeeded",
            "prompt": "SECRET_PROMPT",
            "query": "SECRET_QUERY",
            "raw_response": "SECRET_RESPONSE",
            "stage_timings": {"model_call": 100, "unknown": 5},
        }
        token = obs.bind_trace_id("trace-log-1234")
        try:
            obs.TraceContextFilter().filter(record)
            payload = json.loads(obs.JsonFormatter().format(record))
        finally:
            obs.reset_trace_id(token)

        self.assertEqual("trace-log-1234", payload["trace_id"])
        self.assertEqual("succeeded", payload["fields"]["business_status"])
        self.assertEqual({"model_call": 100}, payload["fields"]["stage_timings"])
        encoded = json.dumps(payload)
        self.assertNotIn("SECRET_PROMPT", encoded)
        self.assertNotIn("SECRET_QUERY", encoded)
        self.assertNotIn("SECRET_RESPONSE", encoded)

    def test_http_and_health_metrics_are_low_cardinality(self):
        obs.record_http_request("POST", "/advise", 200, 0.125)
        obs.record_http_request("POST", "/users/42?secret=x", 404, 0.001)
        obs.refresh_health_metrics(
            {
                "index_ready": True,
                "allowlist_ready": True,
                "model_configured": True,
                "sufficiency_judge_configured": True,
            }
        )
        text = obs.metrics_payload().decode()
        self.assertGreater(
            metric_value(
                text,
                "equipops_agent_http_requests_total",
                'method="POST"',
                'endpoint="/advise"',
                'status="200"',
            ),
            0.0,
        )
        self.assertGreater(
            metric_value(
                text,
                "equipops_agent_http_requests_total",
                'method="POST"',
                'endpoint="other"',
                'status="404"',
            ),
            0.0,
        )
        self.assertNotIn("users/42", text)
        self.assertIn("equipops_agent_index_ready 1.0", text)
        self.assertIn("equipops_agent_model_configured 1.0", text)
        self.assertIn("equipops_agent_judge_configured 1.0", text)


if __name__ == "__main__":
    unittest.main()