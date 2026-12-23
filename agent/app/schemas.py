from __future__ import annotations

from typing import Any

from pydantic import BaseModel, ConfigDict, Field


class AdviceRequest(BaseModel):
    model_config = ConfigDict(extra="ignore")

    budget_ms: int = Field(default=15000, ge=0, le=90000)
    context_version: str | None = None
    query: str | None = None
    work_order: dict[str, Any] = Field(default_factory=dict)
    equipment: dict[str, Any] = Field(default_factory=dict)
    telemetry: dict[str, Any] = Field(default_factory=dict)
    events: list[dict[str, Any]] = Field(default_factory=list)
    current_repair: dict[str, Any] = Field(default_factory=dict)
    history: list[dict[str, Any]] = Field(default_factory=list)
    parts: list[dict[str, Any]] = Field(default_factory=list)