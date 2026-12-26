"""Post-processing utilities for manga dialogue translations."""

from __future__ import annotations

import re

# Map short Japanese gasp/panting units to natural Chinese equivalents.
# Order longer keys before shorter keys so matching is greedy.
_GASP_UNITS: dict[str, str] = {
    "はっ": "哈",
    "はぁ": "哈",
    "はあ": "哈",
    "ハッ": "哈",
    "ハァ": "哈",
    "ハア": "哈",
    "は": "哈",
    "あっ": "啊",
    "あぁ": "啊",
    "ああ": "啊",
    "アッ": "啊",
    "ァッ": "啊",
    "アァ": "啊",
    "あ": "啊",
    "んっ": "嗯",
    "んぅ": "嗯",
    "んあ": "嗯",
    "ンッ": "嗯",
    "ンゥ": "嗯",
    "ん": "嗯",
    "ふっ": "呼",
    "ふぅ": "呼",
    "ふあ": "呼",
    "フッ": "呼",
    "フゥ": "呼",
    "ふ": "呼",
    "くっ": "唔",
    "ぐっ": "唔",
    "うっ": "唔",
    "うぅ": "唔",
    "むっ": "唔",
    "クッ": "唔",
    "グッ": "唔",
    "ウッ": "唔",
    "ムッ": "唔",
    "ひっ": "嘻",
    "ひぃ": "嘻",
    "ヒッ": "嘻",
    "ヒィ": "嘻",
}

_GASP_UNIT_PATTERN = "|".join(
    re.escape(k) for k in sorted(_GASP_UNITS, key=len, reverse=True)
)
_GASP_SEP_CLASS = r"[\s…⋯・･.。、!！?？ー〜～~—―♥♡゛ッっ]*"
_PURE_GASP_RE = re.compile(
    rf"^{_GASP_SEP_CLASS}(?:(?:{_GASP_UNIT_PATTERN}){_GASP_SEP_CLASS}){{1,3}}$"
)
_FIND_GASP_UNIT_RE = re.compile(_GASP_UNIT_PATTERN)

_GENERIC_FILLER_CHARS = frozenset({"哦", "噢", "喂", "呃", "诶", "唉", "哎", "嗯", "啊", "唔", "呜"})

_HAS_CJK_RE = re.compile(r"[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff]")

_ELLIPSIS_CLUSTER_RE = re.compile(r"(?:…+|⋯+|\.{3,}|・{2,}|･{2,})")
_H_SPACE_RE = re.compile(r"[ \t\u3000]+")

_EXCL_QUEST_RE = re.compile(r"(?:!\?|！\?|!？)")
_QUEST_EXCL_RE = re.compile(r"(?:\?!|？!|\?！)")
_DOUBLE_EXCL_RE = re.compile(r"[!！]{2,}")
_DOUBLE_QUEST_RE = re.compile(r"[?？]{2,}")


def _extract_gasp_units(src_text: str) -> list[str] | None:
    """Return mapped Chinese gasp chars if src_text is a pure short gasp bubble."""
    stripped = src_text.strip()
    if not stripped or not _PURE_GASP_RE.match(stripped):
        return None
    units = _FIND_GASP_UNIT_RE.findall(stripped)
    if not units:
        return None
    return [_GASP_UNITS[u] for u in units]


def _gasp_suffix(src_text: str) -> str:
    stripped = src_text.rstrip()
    if stripped.endswith(("！？", "!?")):
        return "！？"
    if stripped.endswith(("？！", "?!")):
        return "？！"
    if stripped.endswith(("！", "!")):
        return "！"
    if stripped.endswith(("？", "?")):
        return "？"
    return "…"


def _fix_gasp_if_mismatched(src_text: str, dst_text: str) -> str:
    expected = _extract_gasp_units(src_text)
    if expected is None:
        return dst_text

    dst_core = re.sub(r"[\s…⋯・･.。、,，!！?？ー〜～~—―♥♡]+", "", dst_text)
    expected_set = set(expected)

    is_empty = dst_core == ""
    is_mismatched_filler = (
        len(dst_core) == 1
        and dst_core in _GENERIC_FILLER_CHARS
        and dst_core not in expected_set
    )
    if not (is_empty or is_mismatched_filler):
        return dst_text

    # Deduplicate consecutive identical gasps if separated by punctuation or single unit.
    if len(expected) == 1:
        return f"{expected[0]}{_gasp_suffix(src_text)}"
    suffix = _gasp_suffix(src_text)
    if suffix == "…":
        return "…".join(expected) + "…"
    return "…".join(expected) + suffix


def _normalize_punctuation(text: str) -> str:
    text = _ELLIPSIS_CLUSTER_RE.sub("……", text)
    text = _EXCL_QUEST_RE.sub("！？", text)
    text = _QUEST_EXCL_RE.sub("？！", text)
    text = _DOUBLE_EXCL_RE.sub("！！", text)
    text = _DOUBLE_QUEST_RE.sub("？？", text)
    if _HAS_CJK_RE.search(text):
        text = text.replace("!", "！").replace("?", "？")
    return text


def _strip_trailing_period(text: str) -> str:
    """Strip a single redundant trailing Chinese period from dialogue bubbles."""
    if text.endswith("。") and not text.endswith("。。"):
        trimmed = text[:-1].rstrip()
        if trimmed:
            return trimmed
    return text


def postprocess_manga_translation(src_text: str, dst_text: str) -> str:
    """Clean punctuation, whitespace, and short gasp mismatches in manga dialogue."""
    if not dst_text:
        return ""

    # Normalize newlines and collapse redundant horizontal whitespace per line.
    lines = [_H_SPACE_RE.sub(" ", line).strip() for line in dst_text.replace("\r\n", "\n").replace("\r", "\n").split("\n")]
    text = "\n".join(line for line in lines if line)
    if not text:
        return _fix_gasp_if_mismatched(src_text, "")

    text = _normalize_punctuation(text)
    text = _strip_trailing_period(text)
    text = _fix_gasp_if_mismatched(src_text, text)
    return text
