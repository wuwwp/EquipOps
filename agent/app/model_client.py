from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Protocol


@dataclass(frozen=True)
class ModelResponse:
    content: str
    prompt_tokens: int | None = None
    completion_tokens: int | None = None


class ModelCallError(RuntimeError):
    def __init__(
        self,
        kind: str,
        message: str = "",
        *,
        status_code: int | None = None,
        retry_after: float | None = None,
    ):
        super().__init__(message or kind)
        self.kind = kind
        self.status_code = status_code
        self.retry_after = retry_after


class ModelClient(Protocol):
    def invoke(self, system_prompt: str, user_prompt: str, *, timeout_seconds: float) -> ModelResponse:
        ...


class LangChainModelClient:
    """Thin adapter around LangChain's OpenAI-compatible ChatOpenAI client.

    Retries and budgets deliberately stay in AgentService so every attempt is
    visible in attempt_count and bounded by the Java-supplied budget_ms.
    """

    def __init__(
        self,
        api_base: str,
        api_key: str,
        model: str,
        *,
        extra_body: dict[str, Any] | None = None,
    ):
        self.api_base = api_base
        self.api_key = api_key
        self.model = model
        self.extra_body = extra_body

    def invoke(self, system_prompt: str, user_prompt: str, *, timeout_seconds: float) -> ModelResponse:
        try:
            from langchain_core.messages import HumanMessage, SystemMessage
            from langchain_openai import ChatOpenAI
        except Exception as exc:  # pragma: no cover - depends on installed runtime
            raise ModelCallError("other", f"langchain unavailable: {exc}") from exc

        try:
            llm_kwargs = {
                "model": self.model,
                "base_url": self.api_base,
                "api_key": self.api_key,
                "temperature": 0,
                "timeout": timeout_seconds,
                "max_retries": 0,
                # qwen-flash supports JSON Object mode, not strict json_schema.
                # Pydantic validation + one repair reask remains the schema guard.
                "model_kwargs": {"response_format": {"type": "json_object"}},
            }
            if self.extra_body is not None:
                llm_kwargs["extra_body"] = self.extra_body
            llm = ChatOpenAI(**llm_kwargs)
            response = llm.invoke(
                [SystemMessage(content=system_prompt), HumanMessage(content=user_prompt)]
            )
        except Exception as exc:
            raise _translate_exception(exc) from exc

        content = _content_text(getattr(response, "content", ""))
        prompt_tokens, completion_tokens = _extract_usage(response)
        return ModelResponse(content=content, prompt_tokens=prompt_tokens, completion_tokens=completion_tokens)


def _content_text(content: object) -> str:
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        pieces: list[str] = []
        for item in content:
            if isinstance(item, str):
                pieces.append(item)
            elif isinstance(item, dict):
                if isinstance(item.get("text"), str):
                    pieces.append(item["text"])
            elif hasattr(item, "text"):
                pieces.append(str(getattr(item, "text")))
        return "".join(pieces)
    return str(content or "")


def _extract_usage(response: object) -> tuple[int | None, int | None]:
    usage = getattr(response, "usage_metadata", None)
    if isinstance(usage, dict):
        prompt = usage.get("input_tokens", usage.get("prompt_tokens"))
        completion = usage.get("output_tokens", usage.get("completion_tokens"))
        if isinstance(prompt, int) and isinstance(completion, int):
            return prompt, completion
    metadata = getattr(response, "response_metadata", None)
    if isinstance(metadata, dict):
        token_usage = metadata.get("token_usage") or metadata.get("usage") or {}
        if isinstance(token_usage, dict):
            prompt = token_usage.get("prompt_tokens", token_usage.get("input_tokens"))
            completion = token_usage.get("completion_tokens", token_usage.get("output_tokens"))
            if isinstance(prompt, int) and isinstance(completion, int):
                return prompt, completion
    return None, None


def _translate_exception(exc: Exception) -> ModelCallError:
    name = type(exc).__name__.lower()
    status = getattr(exc, "status_code", None)
    if status is None:
        status = getattr(exc, "status", None)
    response = getattr(exc, "response", None)
    if status is None and response is not None:
        status = getattr(response, "status_code", None)
    if isinstance(status, int):
        if status == 429:
            retry_after = None
            headers = getattr(response, "headers", None) if response is not None else None
            if headers is not None:
                raw = headers.get("retry-after") or headers.get("Retry-After")
                if raw is not None:
                    try:
                        retry_after = max(0.0, float(raw))
                    except (TypeError, ValueError):
                        retry_after = None
            return ModelCallError("rate_limited", str(exc), status_code=status, retry_after=retry_after)
        if 500 <= status <= 599:
            return ModelCallError("server_error", str(exc), status_code=status)
        if status in (400, 401, 402, 403, 404, 422):
            return ModelCallError("bad_request", str(exc), status_code=status)
    if "timeout" in name or isinstance(exc, TimeoutError):
        return ModelCallError("timeout", str(exc))
    if "connect" in name or "network" in name:
        return ModelCallError("connection", str(exc))
    return ModelCallError("other", f"{type(exc).__name__}: {exc}")