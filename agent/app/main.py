from __future__ import annotations

import hmac
import logging
import time
from functools import lru_cache
from typing import Any

from fastapi import FastAPI, Header, HTTPException, Request
from fastapi.responses import JSONResponse, Response
from prometheus_client import CONTENT_TYPE_LATEST
from pydantic import ValidationError

from .config import Settings
from .observability import (
    TRACE_ID_HEADER,
    bind_trace_id,
    log_event,
    log_http_request,
    mark_health_unavailable,
    metrics_payload,
    record_advice_result,
    record_http_request,
    refresh_health_metrics,
    reset_trace_id,
    resolve_trace_id,
)
from .schemas import AdviceRequest
from .service import AgentService

app = FastAPI(title="EquipOps AI Agent", version="1.0.0", docs_url=None, redoc_url=None, openapi_url=None)


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    return Settings.from_env()


@lru_cache(maxsize=1)
def get_service() -> AgentService:
    return AgentService(get_settings())


@app.middleware("http")
async def observe_http(request: Request, call_next):
    trace_id = resolve_trace_id(request.headers.get(TRACE_ID_HEADER))
    token = bind_trace_id(trace_id)
    started = time.monotonic()
    status_code = 500
    error_type: str | None = None
    try:
        response = await call_next(request)
        status_code = response.status_code
        response.headers[TRACE_ID_HEADER] = trace_id
        return response
    except Exception as exc:
        error_type = type(exc).__name__
        raise
    finally:
        duration = time.monotonic() - started
        path = request.url.path
        if path not in ("/health", "/metrics"):
            record_http_request(request.method, path, status_code, duration)
            log_http_request(request.method, path, status_code, duration, error_type=error_type)
        reset_trace_id(token)


@app.get("/health")
def health() -> dict[str, Any]:
    return get_service().health()


@app.get("/metrics")
def metrics() -> Response:
    try:
        refresh_health_metrics(get_service().health())
    except Exception as exc:
        log_event("metrics.health_failed", level=logging.WARNING, error_type=type(exc).__name__)
        mark_health_unavailable()
    return Response(content=metrics_payload(), media_type=CONTENT_TYPE_LATEST)


@app.post("/advise")
def advise(
    payload: dict[str, Any],
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> JSONResponse:
    settings = get_settings()
    if not settings.internal_token or not x_internal_token or not hmac.compare_digest(
        settings.internal_token, x_internal_token
    ):
        raise HTTPException(status_code=401, detail="unauthorized")
    try:
        request = AdviceRequest.model_validate(payload)
    except ValidationError as exc:
        raise HTTPException(status_code=422, detail="invalid_request") from exc
    result = get_service()._advise(request)
    record_advice_result(result)
    return JSONResponse(content=result)