"""Pre-generation sufficiency judge contract shared by runtime and offline evaluations."""
from __future__ import annotations

import re
from difflib import SequenceMatcher
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from .tokenizer import normalize_text

JUDGE_PROMPT_VERSION = "judge-v3-2026-12-24"
FAULT_CODES = {"overheat", "low_pressure", "oil_leak", "vibration", "noise", "other"}

JUDGE_SYSTEM_PROMPT = """你是设备维修知识库的“资料充分性裁判”，只判断给定资料能否直接回答用户问题，不回答用户问题，不提供维修建议。
判定规则：
1. 只能依据【可引用资料】判断，不得使用资料外的常识、经验或猜测补齐信息。
2. 必须同时满足以下条件才可判 sufficient：
   - 设备/对象一致；
   - 资料直接覆盖问题所问的具体部件、动作或作业阶段，而不是只提到同一设备或相邻故障；
   - 问题限定的场景和条件（例如“某处理之后”“恢复运行后”“除了某部件之外”）在资料中有直接对应依据；
   - 问题要求的步骤、检查项、参数、数值或单位在资料中完整给出，不能只覆盖其中一部分。
3. 以下情况不得判 sufficient，应判 partial 或 insufficient：
   - 资料只给泛化步骤、通用巡检项或相邻故障步骤，没有回答问题的具体场景或限定条件；
   - 资料只提到问题中的部分部件或关键词，但没有给出问题所问的动作、检查项或结论；
   - 只能靠常识、推断或补全清单才能回答。
   资料只支持问题的一部分时判 partial；完全未覆盖或只能泛化回答时判 insufficient。
4. 资料之间互相矛盾时判 conflict。
5. 输出一个 JSON 对象，不要 Markdown 或解释文字：
{"verdict":"sufficient|partial|insufficient|conflict","reason":"简短依据","supporting_spans":[{"citation_id":"C1","quote":"资料原文短句"}]}
6. sufficient 必须且只能给出 1 条 supporting_spans；非 sufficient 可返回空数组。
7. quote 必须从对应 citation_id 的正文中逐字、连续复制一个最短完整句子：不得改写、概括、增删字词、跨句拼接或使用省略号；保持原文标点；只复制直接支持结论的那一句，不要返回多条证据。citation_id 只能使用本次提供的编号。"""


class JudgeSpan(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    citation_id: str = Field(min_length=1)
    quote: str = Field(min_length=1)


class JudgeVerdict(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    verdict: Literal["sufficient", "partial", "insufficient", "conflict"]
    reason: str = Field(min_length=1, max_length=300)
    supporting_spans: list[JudgeSpan] = Field(default_factory=list)


def build_judge_user_prompt(question: str, fault: str, sent_with_ids: list[tuple[str, Any]]) -> str:
    fault_code = fault if fault in FAULT_CODES else "other"
    lines = [
        "【用户问题】",
        question,
        "",
        "【业务背景】",
        "设备类型：air_compressor",
        f"故障类型：{fault_code}",
        "",
        "【可引用资料】",
    ]
    for citation_id, chunk in sent_with_ids:
        lines.append(f"[{citation_id}] 《{chunk.title}》 第{chunk.page}页 | {chunk.section}")
        lines.append(chunk.normalized_text)
        lines.append("")
    lines.append("请严格按系统提示的 JSON 对象输出。")
    return "\n".join(lines)


def _repair_quote(quote: str, chunk_text: str) -> str | None:
    """Find a conservative verbatim window for a slightly altered model quote.

    This is only used on the fallback judge path. A quote is accepted only when it
    is long enough, shares a substantial contiguous anchor with the chunk, and the
    aligned chunk window has high similarity. Small numeric or semantic rewrites
    still fail closed.
    """
    normalized_quote = normalize_text(quote)
    quote_clean = normalized_quote.strip(' "\'“”‘’「」『』')
    if not quote_clean:
        return None
    if quote_clean in chunk_text:
        return quote_clean
    if len(quote_clean) < 6:
        return None

    matcher = SequenceMatcher(None, quote_clean, chunk_text, autojunk=False)
    blocks = sorted(matcher.get_matching_blocks(), key=lambda block: block.size, reverse=True)
    min_anchor = max(6, int(len(quote_clean) * 0.4))
    for block in blocks:
        if block.size < min_anchor:
            continue
        start = max(0, block.b - block.a)
        end = min(len(chunk_text), start + len(quote_clean))
        start = max(0, end - len(quote_clean))
        candidate = chunk_text[start:end].strip()
        if not candidate:
            continue
        if _alnum_tokens(quote_clean) != _alnum_tokens(candidate):
            continue
        similarity = SequenceMatcher(None, quote_clean, candidate, autojunk=False).ratio()
        if similarity >= 0.8:
            return candidate.strip(' "\'“”‘’「」『』,，。；;')
    return None


def _alnum_tokens(text: str) -> set[str]:
    return {token.casefold() for token in re.findall(r"[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*", text)}


def validate_judgment(
    payload: dict[str, Any],
    sent_with_ids: list[tuple[str, Any]],
    *,
    repair_quote: bool = False,
) -> tuple[JudgeVerdict | None, str | None, bool, bool]:
    """Return parsed verdict, validation error, valid flag, and whether quote was repaired."""
    try:
        judgment = JudgeVerdict.model_validate(payload)
    except ValidationError as exc:
        return None, f"SCHEMA_ERROR: {exc.errors()[0].get('msg', 'invalid')}", False, False

    chunk_by_id = {cid: chunk for cid, chunk in sent_with_ids}
    if judgment.verdict == "sufficient" and not judgment.supporting_spans:
        return judgment, "SUFFICIENT_EMPTY_SPANS", False, False
    repaired = False
    for span in judgment.supporting_spans:
        chunk = chunk_by_id.get(span.citation_id)
        if chunk is None:
            return judgment, f"INVALID_CITATION_ID: {span.citation_id}", False, repaired
        if normalize_text(span.quote) in chunk.normalized_text:
            continue
        if repair_quote:
            fixed = _repair_quote(span.quote, chunk.normalized_text)
            if fixed is not None:
                span.quote = fixed
                repaired = True
                continue
        return judgment, f"QUOTE_NOT_FOUND: {span.citation_id}", False, repaired
    return judgment, None, True, repaired