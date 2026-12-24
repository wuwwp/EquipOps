from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path


def _int_env(name: str, default: int) -> int:
    try:
        return int(os.getenv(name, str(default)))
    except ValueError:
        return default


def _float_env(name: str, default: float) -> float:
    try:
        return float(os.getenv(name, str(default)))
    except ValueError:
        return default


def _optional_float_env(name: str) -> float | None:
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return None
    try:
        value = float(raw)
    except ValueError:
        return None
    return value if value > 0 else None


def _bool_env(name: str, default: bool) -> bool:
    value = os.getenv(name)
    if value is None:
        return default
    return value.strip().lower() in {"1", "true", "yes", "on"}


def _optional_env(name: str, default: str | None) -> str | None:
    value = os.getenv(name)
    if value is None:
        return default
    return value.strip() or None


@dataclass(frozen=True)
class Settings:
    agent_root: Path
    db_path: Path
    allowlist_path: Path
    internal_token: str
    llm_api_base: str | None
    llm_api_key: str | None
    llm_model: str | None
    llm_generation_fallback_model: str | None = None
    llm_judge_model: str | None = None
    llm_judge_fallback_model: str | None = None
    llm_timeout_seconds: float = 30.0
    llm_generation_timeout_seconds: float | None = None
    llm_judge_timeout_seconds: float | None = None
    llm_generation_enable_thinking: bool = False
    llm_judge_enable_thinking: bool = False
    llm_max_concurrency: int = 2
    max_input_tokens: int = 6000
    context_window_tokens: int = 8000
    output_reserve_tokens: int = 1200
    safety_margin_tokens: int = 300
    trim_threshold_ratio: float = 0.8
    max_external_parents: int = 5
    max_local_excerpts: int = 5
    max_output_chars: int = 4000
    allow_local_only_route: bool = True

    @property
    def model_configured(self) -> bool:
        return bool(
            (self.llm_api_base or "").strip()
            and (self.llm_api_key or "").strip()
            and (self.llm_model or "").strip()
        )

    @property
    def sufficiency_judge_configured(self) -> bool:
        return bool(self.model_configured and (self.llm_judge_model or "").strip())

    @property
    def generation_fallback_configured(self) -> bool:
        fallback = (self.llm_generation_fallback_model or "").strip()
        return bool(
            self.model_configured
            and fallback
            and fallback != (self.llm_model or "").strip()
        )

    @property
    def generation_timeout_seconds(self) -> float:
        return float(
            self.llm_generation_timeout_seconds
            if self.llm_generation_timeout_seconds is not None
            else self.llm_timeout_seconds
        )

    @property
    def judge_timeout_seconds(self) -> float:
        return float(
            self.llm_judge_timeout_seconds
            if self.llm_judge_timeout_seconds is not None
            else self.llm_timeout_seconds
        )

    @property
    def hard_input_limit(self) -> int:
        return min(
            self.max_input_tokens,
            self.context_window_tokens - self.output_reserve_tokens - self.safety_margin_tokens,
        )

    @classmethod
    def from_env(cls, agent_root: Path | None = None) -> "Settings":
        root = agent_root or Path(__file__).resolve().parent.parent
        db_path = Path(os.getenv("RAG_DB_PATH", str(root / "data" / "rag.sqlite3")))
        allowlist_path = Path(
            os.getenv("RAG_ALLOWLIST_PATH", str(root / "data" / "allowlist.json"))
        )
        return cls(
            agent_root=root,
            db_path=db_path,
            allowlist_path=allowlist_path,
            internal_token=os.getenv("AGENT_INTERNAL_TOKEN", ""),
            llm_api_base=os.getenv("LLM_API_BASE") or None,
            llm_api_key=os.getenv("LLM_API_KEY") or None,
            llm_model=os.getenv("LLM_MODEL") or None,
            llm_generation_fallback_model=_optional_env("LLM_GENERATION_FALLBACK_MODEL", None),
            llm_judge_model=_optional_env("LLM_JUDGE_MODEL", "qwen3.8-flash"),
            llm_judge_fallback_model=_optional_env("LLM_JUDGE_FALLBACK_MODEL", "qwen3.7-flash"),
            llm_timeout_seconds=_float_env("LLM_TIMEOUT_SECONDS", 30.0),
            llm_generation_timeout_seconds=_optional_float_env("LLM_GENERATION_TIMEOUT_SECONDS"),
            llm_judge_timeout_seconds=_optional_float_env("LLM_JUDGE_TIMEOUT_SECONDS"),
            llm_generation_enable_thinking=_bool_env("LLM_GENERATION_ENABLE_THINKING", False),
            llm_judge_enable_thinking=_bool_env("LLM_JUDGE_ENABLE_THINKING", False),
            llm_max_concurrency=max(1, _int_env("LLM_MAX_CONCURRENCY", 2)),
            max_input_tokens=_int_env("MAX_INPUT_TOKENS", 6000),
            context_window_tokens=_int_env("CONTEXT_WINDOW_TOKENS", 8000),
            output_reserve_tokens=_int_env("OUTPUT_RESERVE_TOKENS", 1200),
            safety_margin_tokens=_int_env("SAFETY_MARGIN_TOKENS", 300),
            trim_threshold_ratio=_float_env("PROMPT_TRIM_THRESHOLD_RATIO", 0.8),
            max_external_parents=_int_env("MAX_EXTERNAL_PARENTS", 5),
            max_local_excerpts=_int_env("MAX_LOCAL_EXCERPTS", 5),
            max_output_chars=_int_env("MAX_OUTPUT_CHARS", 4000),
            allow_local_only_route=_bool_env("ALLOW_LOCAL_ONLY_ROUTE", True),
        )