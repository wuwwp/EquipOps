"""EquipOps Agent 独立可观测层。

边界约定：
- 业务 Service 不直接创建定时器/计数器；模型调用通过 ObservedModelClient 装饰器统一记录，
  `/advise` 出口通过 record_advice_result 统一记录结果、阶段耗时与裁判诊断；
- 所有 Prometheus 标签均为受控低基数枚举，禁止请求体、Prompt、原文、密钥进入标签或日志；
- 日志为单行 JSON，trace_id 通过 contextvar 在 middleware -> 路由 -> 日志间传播。
"""
from __future__ import annotations

import contextvars
import json
import logging
import re
import sys
import time
import uuid
from datetime import datetime, timezone
from typing import Any

from prometheus_client import Counter, Gauge, Histogram, generate_latest

from .model_client import ModelCallError, ModelClient, ModelResponse

TRACE_ID_HEADER = "X-Trace-Id"
_TRACE_ID_RE = re.compile(r"[A-Za-z0-9_-]{8,64}")
_MODEL_RE = re.compile(r"[A-Za-z0-9._:-]{1,64}")
_TRACE_ID: contextvars.ContextVar[str | None] = contextvars.ContextVar("trace_id", default=None)

AI_DURATION_BUCKETS = (
    0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0, 10.0, 20.0, 30.0, 45.0, 60.0, 90.0,
)
STAGE_NAMES = (
    "local_retrieval",
    "prompt_budget",
    "allowlist_gate",
    "sufficiency_judge",
    "model_call",
    "schema_validate",
    "citation_validate",
    "unsafe_filter",
)
_BUSINESS_STATUSES = {"succeeded", "degraded", "failed"}
_EVIDENCE_LABELS = {"sufficient", "limited", "manual_review_required", "no_evidence"}
_JUDGE_VERDICTS = {"sufficient", "partial", "insufficient", "conflict", "none"}
_PURPOSES = {"generation", "judge"}
_ROLES = {"primary", "fallback"}
_OUTCOMES = {
    "ok",
    "timeout",
    "connection",
    "rate_limited",
    "server_error",
    "bad_request",
    "other",
}
_HTTP_METHODS = {"GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD"}
_ENDPOINT_LABELS = {"/advise"}
_SAFE_LOG_FIELDS = {
    "method",
    "endpoint",
    "status",
    "duration_ms",
    "error_type",
    "purpose",
    "role",
    "outcome",
    "business_status",
    "evidence_label",
    "stage_timings",
    "model",
    "used_model",
    "fallback_used",
    "verdict",
    "judge_valid",
    "attempts",
}

HTTP_REQUESTS = Counter(
    "equipops_agent_http_requests_total",
    "Agent HTTP requests excluding /health and /metrics",
    ["method", "endpoint", "status"],
)
HTTP_DURATION = Histogram(
    "equipops_agent_http_request_duration_seconds",
    "Agent HTTP request duration in seconds",
    ["method", "endpoint"],
    buckets=AI_DURATION_BUCKETS,
)
ADVICE_RUNS = Counter(
    "equipops_agent_advice_runs_total",
    "Agent /advise business outcome distribution",
    ["status", "evidence_label"],
)
STAGE_DURATION = Histogram(
    "equipops_agent_stage_duration_seconds",
    "Agent stage duration in seconds for stages that actually executed",
    ["stage"],
    buckets=AI_DURATION_BUCKETS,
)
MODEL_CALLS = Counter(
    "equipops_agent_model_calls_total",
    "Model calls by purpose, model, role and outcome",
    ["purpose", "model", "role", "outcome"],
)
MODEL_CALL_DURATION = Histogram(
    "equipops_agent_model_call_duration_seconds",
    "Model call duration in seconds",
    ["purpose", "model", "role"],
    buckets=AI_DURATION_BUCKETS,
)
MODEL_TOKENS = Counter(
    "equipops_agent_model_tokens_total",
    "Model token usage by purpose, model, role and kind",
    ["purpose", "model", "role", "kind"],
)
JUDGE_RESULTS = Counter(
    "equipops_agent_judge_results_total",
    "Sufficiency judge outcomes by verdict, validity and fallback usage",
    ["verdict", "valid", "fallback_used"],
)

INDEX_READY = Gauge("equipops_agent_index_ready", "Agent index readiness (1 ready, 0 not ready)")
ALLOWLIST_READY = Gauge("equipops_agent_allowlist_ready", "Agent allowlist readiness (1 ready, 0 not ready)")
MODEL_CONFIGURED = Gauge("equipops_agent_model_configured", "Generation model configured (1/0)")
JUDGE_CONFIGURED = Gauge("equipops_agent_judge_configured", "Sufficiency judge configured (1/0)")


def resolve_trace_id(incoming: str | None) -> str:
    value = (incoming or "").strip()
    if value and _TRACE_ID_RE.fullmatch(value):
        return value
    return str(uuid.uuid4())


def bind_trace_id(trace_id: str) -> contextvars.Token[str | None]:
    return _TRACE_ID.set(trace_id)


def reset_trace_id(token: contextvars.Token[str | None]) -> None:
    _TRACE_ID.reset(token)


def current_trace_id() -> str | None:
    return _TRACE_ID.get()


def _normalize_choice(value: Any, allowed: set[str], default: str = "other") -> str:
    text = str(value or "").strip()
    return text if text in allowed else default


def _normalize_model_name(value: Any) -> str:
    text = str(value or "").strip()
    if not text:
        return "unknown"
    return text if _MODEL_RE.fullmatch(text) else "unknown"


def _normalize_status_code(value: Any) -> str:
    try:
        code = int(value)
    except (TypeError, ValueError):
        return "other"
    return str(code) if 100 <= code <= 599 else "other"


def _normalize_endpoint(path: str) -> str:
    return path if path in _ENDPOINT_LABELS else "other"


def record_http_request(method: str, path: str, status: Any, duration_seconds: float) -> None:
    safe_method = str(method or "").upper()
    if safe_method not in _HTTP_METHODS:
        safe_method = "OTHER"
    endpoint = _normalize_endpoint(path)
    status_label = _normalize_status_code(status)
    HTTP_REQUESTS.labels(method=safe_method, endpoint=endpoint, status=status_label).inc()
    HTTP_DURATION.labels(method=safe_method, endpoint=endpoint).observe(max(0.0, float(duration_seconds)))


def record_advice_result(result: dict[str, Any]) -> None:
    status = _normalize_choice(result.get("status"), _BUSINESS_STATUSES, "unknown")
    evidence_label = _normalize_choice(result.get("evidence_label"), _EVIDENCE_LABELS, "unknown")
    ADVICE_RUNS.labels(status=status, evidence_label=evidence_label).inc()

    timings = result.get("stage_timings")
    if isinstance(timings, dict):
        for stage in STAGE_NAMES:
            raw_ms = timings.get(stage)
            if isinstance(raw_ms, (int, float)) and not isinstance(raw_ms, bool) and raw_ms > 0:
                STAGE_DURATION.labels(stage=stage).observe(float(raw_ms) / 1000.0)

    judge = result.get("sufficiency_judge")
    judge_fields: dict[str, Any] = {}
    if isinstance(judge, dict):
        verdict = _normalize_choice(judge.get("verdict"), _JUDGE_VERDICTS, "none")
        valid = bool(judge.get("valid"))
        fallback_used = bool(judge.get("fallback_used"))
        JUDGE_RESULTS.labels(
            verdict=verdict,
            valid="true" if valid else "false",
            fallback_used="true" if fallback_used else "false",
        ).inc()
        judge_fields = {
            "judge_valid": valid,
            "verdict": verdict,
            "fallback_used": fallback_used,
            "used_model": _normalize_model_name(judge.get("used_model")),
        }

    model = result.get("model") if isinstance(result.get("model"), dict) else {}
    log_fields: dict[str, Any] = {
        "business_status": status,
        "evidence_label": evidence_label,
        "duration_ms": _safe_int(result.get("latency_ms")),
        "stage_timings": _safe_stage_timings(timings),
        "model": _normalize_model_name(model.get("name")),
        **judge_fields,
    }
    log_event("advice.completed", **log_fields)


def _safe_int(value: Any) -> int | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    return max(0, int(value))


def _safe_stage_timings(timings: Any) -> dict[str, int]:
    if not isinstance(timings, dict):
        return {}
    return {
        stage: max(0, int(timings[stage]))
        for stage in STAGE_NAMES
        if isinstance(timings.get(stage), (int, float))
        and not isinstance(timings.get(stage), bool)
    }


def refresh_health_metrics(health: dict[str, Any]) -> None:
    INDEX_READY.set(1.0 if health.get("index_ready") else 0.0)
    ALLOWLIST_READY.set(1.0 if health.get("allowlist_ready") else 0.0)
    MODEL_CONFIGURED.set(1.0 if health.get("model_configured") else 0.0)
    JUDGE_CONFIGURED.set(1.0 if health.get("sufficiency_judge_configured") else 0.0)


def mark_health_unavailable() -> None:
    for gauge in (INDEX_READY, ALLOWLIST_READY, MODEL_CONFIGURED, JUDGE_CONFIGURED):
        gauge.set(0.0)


class ObservedModelClient:
    """ModelClient 装饰器：只记录元数据、耗时、结果与 token，不接触 Prompt/原始输出。"""

    def __init__(
        self,
        inner: ModelClient,
        *,
        purpose: str,
        role: str,
        model_name: str | None,
    ) -> None:
        self._inner = inner
        self._purpose = _normalize_choice(purpose, _PURPOSES, "other")
        self._role = _normalize_choice(role, _ROLES, "other")
        self._model = _normalize_model_name(model_name)

    def invoke(self, system_prompt: str, user_prompt: str, *, timeout_seconds: float) -> ModelResponse:
        started = time.monotonic()
        outcome = "other"
        try:
            response = self._inner.invoke(
                system_prompt, user_prompt, timeout_seconds=timeout_seconds
            )
        except ModelCallError as exc:
            outcome = _normalize_choice(exc.kind, _OUTCOMES, "other")
            raise
        except Exception:
            outcome = "other"
            raise
        else:
            outcome = "ok"
            self._record_tokens(response)
            return response
        finally:
            duration = max(0.0, time.monotonic() - started)
            MODEL_CALLS.labels(
                purpose=self._purpose,
                model=self._model,
                role=self._role,
                outcome=outcome,
            ).inc()
            MODEL_CALL_DURATION.labels(
                purpose=self._purpose,
                model=self._model,
                role=self._role,
            ).observe(duration)
            if outcome != "ok":
                log_event(
                    "model.call.failed",
                    level=logging.WARNING,
                    purpose=self._purpose,
                    model=self._model,
                    role=self._role,
                    outcome=outcome,
                    duration_ms=int(duration * 1000),
                )

    def _record_tokens(self, response: ModelResponse) -> None:
        for kind, value in (
            ("prompt", response.prompt_tokens),
            ("completion", response.completion_tokens),
        ):
            if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
                MODEL_TOKENS.labels(
                    purpose=self._purpose,
                    model=self._model,
                    role=self._role,
                    kind=kind,
                ).inc(value)


def observed_model_client(
    inner: ModelClient,
    *,
    purpose: str,
    role: str,
    model_name: str | None,
) -> ModelClient:
    if isinstance(inner, ObservedModelClient):
        return inner
    return ObservedModelClient(inner, purpose=purpose, role=role, model_name=model_name)


class TraceContextFilter(logging.Filter):
    def filter(self, record: logging.LogRecord) -> bool:
        record.trace_id = current_trace_id() or "-"
        return True


class JsonFormatter(logging.Formatter):
    """单行 JSON 业务日志；仅输出白名单字段，避免敏感内容进入日志。"""

    def format(self, record: logging.LogRecord) -> str:
        payload: dict[str, Any] = {
            "timestamp": datetime.fromtimestamp(record.created, timezone.utc)
            .isoformat()
            .replace("+00:00", "Z"),
            "level": record.levelname,
            "logger": record.name,
            "event": record.getMessage(),
            "trace_id": getattr(record, "trace_id", current_trace_id() or "-"),
        }
        fields = getattr(record, "fields", None)
        if isinstance(fields, dict):
            safe = _filter_log_fields(fields)
            if safe:
                payload["fields"] = safe
        return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def _filter_log_fields(fields: dict[str, Any]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in fields.items():
        if key not in _SAFE_LOG_FIELDS or value is None:
            continue
        if key == "stage_timings":
            result[key] = _safe_stage_timings(value)
        elif key == "attempts" and isinstance(value, list):
            safe_attempts = []
            for item in value[:4]:
                if isinstance(item, dict):
                    safe_attempts.append(
                        {
                            "model": _normalize_model_name(item.get("model")),
                            "status": _normalize_choice(item.get("status"), _OUTCOMES, "other"),
                        }
                    )
            result[key] = safe_attempts
        elif isinstance(value, (str, int, float, bool)):
            result[key] = value
    return result


_LOGGER = logging.getLogger("equipops.agent")
_LOGGER.setLevel(logging.INFO)
_LOGGER.propagate = False
if not _LOGGER.handlers:
    _handler = logging.StreamHandler(sys.stdout)
    _handler.addFilter(TraceContextFilter())
    _handler.setFormatter(JsonFormatter())
    _LOGGER.addHandler(_handler)


def log_event(event: str, *, level: int = logging.INFO, **fields: Any) -> None:
    safe_fields = _filter_log_fields(fields)
    _LOGGER.log(level, event, extra={"fields": safe_fields})


def log_http_request(
    method: str,
    path: str,
    status: Any,
    duration_seconds: float,
    *,
    error_type: str | None = None,
) -> None:
    endpoint = _normalize_endpoint(path)
    safe_method = str(method or "").upper()
    if safe_method not in _HTTP_METHODS:
        safe_method = "OTHER"
    fields: dict[str, Any] = {
        "method": safe_method,
        "endpoint": endpoint,
        "status": _normalize_status_code(status),
        "duration_ms": max(0, int(duration_seconds * 1000)),
    }
    if error_type:
        fields["error_type"] = error_type
    log_event("http.request", level=logging.INFO, **fields)


def metrics_payload() -> bytes:
    return generate_latest()