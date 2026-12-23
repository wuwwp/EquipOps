"""Deterministic, dependency-free Chinese/English tokenizer for SQLite FTS5.

SQLite's unicode61 tokenizer does not segment Chinese text, so documents and
queries are pre-tokenized here and stored space-separated.  For Chinese runs we
emit domain max-match words plus overlapping bigrams, which keeps exact terms
strong while preserving partial recall for unseen compounds.  ASCII fault codes
and part codes are kept as single exact tokens.
"""
from __future__ import annotations

import re
import unicodedata

TOKENIZER_VERSION = "zh-domain-v2"

# Domain terms (versioned with TOKENIZER_VERSION).  Longer terms win in max-match.
DOMAIN_TERMS = sorted(
    {
        "排气温度高", "排气温度", "排气压力低", "排气压力", "压力不足", "供气不足",
        "润滑油", "油气桶", "油气分离芯", "油气分离器", "油位", "油滤", "油滤压差",
        "空气滤芯", "空滤", "进气阀", "进气阻力", "控制电磁阀", "电磁阀", "控制气管",
        "最小压力阀", "安全阀", "压力传感器", "温度传感器", "压力开关", "压力表",
        "冷却器", "散热器", "冷却风扇", "风扇皮带", "冷却水", "进水温度", "进出水",
        "油冷却器", "油温控制阀", "温控阀", "视油镜", "排污阀", "自动排水器",
        "储气罐", "加卸载", "加载压力", "卸载压力", "保压", "管路泄漏", "泄漏",
        "轴承", "滚动轴承", "外圈", "内圈", "滚动体", "保持架", "特征频率", "转频",
        "联轴器", "同轴度", "皮带", "张紧度", "地脚螺栓", "减振垫", "共振", "振动",
        "振动速度", "异常噪声", "金属敲击", "啸叫", "包络分析", "频谱", "时域",
        "润滑脂", "润滑油泄漏", "渗油", "漏油", "乳化", "积碳", "油泥", "换油",
        "停机", "断电", "挂牌上锁", "泄压", "安全许可", "防护罩", "急停", "试运行",
        "空载", "加载", "巡检", "交接班", "维修工单", "故障类型", "备件目录",
        "可用数量", "零库存", "预占", "发料", "保养周期", "更换", "验收",
        "电机", "主机", "转子", "变频器", "电控柜", "过温", "散热风扇", "滤网",
        "冷却水系统", "清洗", "结垢", "水质", "pH", "氯离子",
        "超温", "高温", "过热", "压力低", "漏油", "渗漏", "振动大", "异响",
        "噪声", "停机检查", "备件建议", "手动盘车", "点动", "空载试运行",
    },
    key=lambda s: (-len(s), s),
)

# Chinese/English synonym groups used for query expansion and retrieval.
SYNONYM_GROUPS: list[list[str]] = [
    ["超温", "高温", "过热", "排气温度高", "排温高", "温度高"],
    ["压力低", "低压", "排气压力低", "压力不足", "供气不足", "压力上不去"],
    ["漏油", "渗油", "渗漏", "润滑油泄漏", "油泄漏"],
    ["振动大", "振动异常", "振动", "抖动", "振动速度"],
    ["异响", "异常噪声", "噪声", "敲击声", "金属敲击", "啸叫"],
    ["轴承", "bearing", "滚动轴承"],
    ["外圈", "outer race", "outer", "race"],
    ["内圈", "inner race", "inner"],
    ["滚动体", "滚珠", "ball", "滚子"],
    ["特征频率", "characteristic frequency", "fault frequency", "频率"],
    ["振动分析", "vibration analysis", "vibration"],
    ["润滑", "lubrication", "润滑脂", "grease"],
    ["温度监测", "temperature monitoring", "温度", "temperature", "温升"],
    ["油滤", "机油滤芯", "油过滤器"],
    ["空滤", "空气滤芯", "空气过滤器", "air filter"],
    ["冷却器", "散热器", "cooler", "radiator"],
    ["温控阀", "油温控制阀", "油温阀"],
    ["进气阀", "蝶阀", "进气阀芯"],
    ["最小压力阀", "最小压力阀芯"],["安全阀", "安全泄放阀"],
    ["挂牌上锁", "LOTO", "lockout", "上锁挂牌", "断电挂牌"],
    ["变频器", "逆变器", "VFD", "inverter"],
    ["电控柜", "电气柜", "控制柜"],
    ["冷却水", "水冷", "cooling water"],
    ["压力传感器", "压力开关", "pressure sensor", "pressure switch"],
    ["温度传感器", "temperature sensor", "PT100", "PT1000"],
    ["油分芯", "油气分离芯", "油气分离器", "oil separator"],
    ["保养周期", "维护周期", "更换周期", "运行小时"],
    ["备件", "备件目录", "备件代码", "part"],
    ["频谱", "FFT", "spectrum"],
    ["包络分析", "envelope analysis", "envelope"],
    ["时域", "time domain", "RMS", "peak"],
    ["组成", "consist", "components", "composed"],
    ["部件", "component", "components", "parts"],
    ["试运行", "空载运行", "加载运行", "test run"],
]

_FAULT_TERMS = {
    "overheat": ["超温", "高温", "过热", "排气温度高", "排温高", "温度高", "temperature"],
    "low_pressure": ["压力低", "低压", "排气压力低", "压力不足", "供气不足", "pressure"],
    "oil_leak": ["漏油", "渗油", "润滑油泄漏", "油泄漏", "oil leak"],
    "noise": ["异响", "异常噪声", "噪声", "敲击声", "noise"],
    "vibration": ["振动异常", "振动大", "振动", "振动速度", "vibration", "bearing"],
    "other": ["异常", "故障"],
}

_ASCII_RE = re.compile(r"[a-zA-Z0-9]+(?:[-_./][a-zA-Z0-9]+)*")
_CJK_RUN_RE = re.compile(r"[\u3400-\u9fff]+")
_DOMAIN_BY_FIRST: dict[str, list[str]] = {}
for _term in DOMAIN_TERMS:
    _DOMAIN_BY_FIRST.setdefault(_term[0], []).append(_term)


def normalize_text(text: str | None) -> str:
    """Unicode NFKC, trim, collapse all whitespace to single spaces."""
    if not text:
        return ""
    value = unicodedata.normalize("NFKC", text)
    return re.sub(r"\s+", " ", value).strip()


def _tokenize_cjk(run: str) -> list[str]:
    tokens: list[str] = []
    i = 0
    n = len(run)
    while i < n:
        matched = None
        for term in _DOMAIN_BY_FIRST.get(run[i], []):
            if run.startswith(term, i):
                matched = term
                break
        if matched:
            tokens.append(matched)
            i += len(matched)
        else:
            # Keep unknown single characters as unigrams; bigrams are added below.
            tokens.append(run[i])
            i += 1
    if len(run) >= 2:
        for j in range(len(run) - 1):
            tokens.append(run[j : j + 2])
    return tokens


def tokenize(text: str | None) -> list[str]:
    """Return ordered unique lowercase tokens for indexing/querying."""
    normalized = normalize_text(text)
    if not normalized:
        return []
    result: list[str] = []
    seen: set[str] = set()

    numeric_only = re.compile(r"[\d.,:/%+\-]+")

    def add(token: str) -> None:
        token = token.strip().lower()
        # Numbers/decimals/units (e.g. 108.5, 0 MPa, 100) never enter MATCH;
        # alphanumeric codes such as E057 or SP-OIL-001 stay intact.
        if not token or token in seen or numeric_only.fullmatch(token):
            return
        seen.add(token)
        result.append(token)

    pos = 0
    pattern = re.compile(r"[\u3400-\u9fff]+|[a-zA-Z0-9]+(?:[-_./][a-zA-Z0-9]+)*")
    for match in pattern.finditer(normalized):
        chunk = match.group(0)
        if _CJK_RUN_RE.fullmatch(chunk):
            for token in _tokenize_cjk(chunk):
                add(token)
        else:
            add(chunk)
        pos = match.end()
    # Separate single-character tokens are noisy for FTS; drop them if richer tokens exist.
    rich = [t for t in result if len(t) > 1]
    return rich or result


def pre_tokenize(text: str | None) -> str:
    return " ".join(tokenize(text))


def expand_query_text(query: str, fault_type_code: str | None = None) -> str:
    """Append controlled synonyms/fault terms that occur in the query."""
    normalized = normalize_text(query)
    lowered = normalized.lower()
    extra: list[str] = []
    for group in SYNONYM_GROUPS:
        if any(term.lower() in lowered for term in group):
            extra.extend(group)
    if fault_type_code:
        extra.extend(_FAULT_TERMS.get(fault_type_code, []))
    return normalized + " " + " ".join(extra)


def build_fts_query(query: str, fault_type_code: str | None = None, max_terms: int = 48) -> str:
    """Build a safe FTS5 MATCH expression from controlled tokens (OR semantics)."""
    tokens = tokenize(expand_query_text(query, fault_type_code))
    unique = list(dict.fromkeys(tokens))[:max_terms]
    if not unique:
        return ""
    return " OR ".join('"' + token.replace('"', '""') + '"' for token in unique)