from __future__ import annotations

import hmac
from functools import lru_cache
from typing import Any

from fastapi import FastAPI, Header, HTTPException
from fastapi.responses import JSONResponse
from pydantic import ValidationError

from .config import Settings
from .schemas import AdviceRequest
from .service import AgentService

app = FastAPI(title="EquipOps AI Agent", version="1.0.0", docs_url=None, redoc_url=None, openapi_url=None)


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    return Settings.from_env()


@lru_cache(maxsize=1)
def get_service() -> AgentService:
    return AgentService(get_settings())


@app.get("/health")
def health() -> dict[str, Any]:
    return get_service().health()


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
    return JSONResponse(content=result)