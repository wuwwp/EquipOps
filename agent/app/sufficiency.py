"""Pre-generation sufficiency judge contract shared by runtime and offline evaluations."""
from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from .tokenizer import normalize_text

JUDGE_PROMPT_VERSION = "judge-v2-2026-12-24"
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
{"verdict":"sufficient|partial|insufficient|conflict","reason":"简短依据","supporting_spans":[{"citation_id":"C1","quote":"资料原文片段"}]}
6. sufficient 至少给出 1 条 supporting_spans。
7. quote 必须从对应 citation_id 的正文中逐字、连续复制：不得改写、概括、增删字词、拼接多个不相邻句子或跨段合并；保持原文标点；建议只复制一个能直接支持结论的完整短句。citation_id 只能使用本次提供的编号。"""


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


def validate_judgment(payload: dict[str, Any], sent_with_ids: list[tuple[str, Any]]) -> tuple[JudgeVerdict | None, str | None, bool]:
    """Return parsed verdict, validation error, and whether schema/quote checks passed."""
    try:
        judgment = JudgeVerdict.model_validate(payload)
    except ValidationError as exc:
        return None, f"SCHEMA_ERROR: {exc.errors()[0].get('msg', 'invalid')}", False

    chunk_by_id = {cid: chunk for cid, chunk in sent_with_ids}
    if judgment.verdict == "sufficient" and not judgment.supporting_spans:
        return judgment, "SUFFICIENT_EMPTY_SPANS", False
    for span in judgment.supporting_spans:
        chunk = chunk_by_id.get(span.citation_id)
        if chunk is None:
            return judgment, f"INVALID_CITATION_ID: {span.citation_id}", False
        if normalize_text(span.quote) not in chunk.normalized_text:
            return judgment, f"QUOTE_NOT_FOUND: {span.citation_id}", False
    return judgment, None, True