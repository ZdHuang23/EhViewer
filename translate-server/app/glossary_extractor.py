"""On-demand Qwen3.5-9B GGUF glossary extraction via llama-server."""

from __future__ import annotations

import json
import logging
import os
import re
import subprocess
import time
from abc import ABC, abstractmethod
from pathlib import Path
from typing import Any

import httpx

from app.engines.base import EngineUnavailableError, get_gpu_info
from app.glossary_store import GlossaryEntry

logger = logging.getLogger(__name__)

_PROJECT_ROOT = Path(__file__).resolve().parents[1]

_CODE_FENCE_RE = re.compile(r"```(?:json)?\s*(.*?)\s*```", re.DOTALL | re.IGNORECASE)
_THINK_BLOCK_RE = re.compile(r"<think>.*?</think>", re.DOTALL | re.IGNORECASE)
_UNCLOSED_THINK_RE = re.compile(r"<think>.*$", re.DOTALL | re.IGNORECASE)
_PURE_PUNCT_OR_DIGIT_RE = re.compile(
    r"^[\s0-9０-９!-/:-@\[-`{-~！？。、，．・「」『』【】（）()《》〈〉…―ー〜～♥❤♡★☆♪♫・,.]+$"
)
# General structural filter for unnamed appearance/demonstrative descriptor phrases
# (e.g., hair/clothing/unknown-person descriptions) without hardcoding specific traits.
_GENERIC_DESCRIPTOR_RE = re.compile(
    r"(?:(?:髪|瞳|服|眼鏡|メガネ|制服|スーツ|マスク|フード|さっき|昨日|隣|向こう)[^。、！？]{0,4}の(?:子|女|男|人|やつ|奴|方)|(?:見知らぬ|知らない|通りすがり)の?(?:子|女|男|人|やつ|奴|方))$"
)
# General OCR fragment filter for standalone or leading-particle pronouns.
_PARTICLE_PRONOUN_RE = re.compile(
    r"^(?:の|は|が|を|に|へ|と|で|も|って)?(?:僕|私|俺|わたし|ぼく|おれ|あたし|あなた|あんた|君|きみ|自分|みんな)$"
)
# General OCR fragment filter for proper nouns glued to trailing predicates/particles.
_GLUED_PREDICATE_SRC_RE = re.compile(
    r"(?:ずる|ずるい|すごい|やばい|うざ|うざい|かわいい|きれい|大好き|すき|きらい|嫌い|だめ|ダメ|ひどい|つらい|痛い|怖い|きた|来た|いく|行く|する|した|して|てる|てた|だよ|だね|かな|ってば|じゃん)$"
)
_CLAUSE_DST_RE = re.compile(
    r"(?:好狡猾|太狡猾|好烦|太烦|好讨厌|太讨厌|好厉害|好可爱|好可怕|好痛|不行|不要|来了|走了|去了|做了|说了|真的|太差劲|真棒|真厉害)[啊呀呢吧了哦嘛！!？?]*$"
)

# Common Japanese greetings, pronouns, fillers, and generic words that should
# never pollute a per-gallery proper-noun glossary.
_STOPWORDS: frozenset[str] = frozenset(
    {
        "おはよう",
        "おはようございます",
        "こんにちは",
        "こんばんは",
        "おやすみ",
        "ありがとう",
        "ありがとうございます",
        "ごめん",
        "ごめんなさい",
        "すみません",
        "うん",
        "ううん",
        "はい",
        "いいえ",
        "はぁ",
        "はあ",
        "あっ",
        "あー",
        "んっ",
        "えっ",
        "おっ",
        "ふぅ",
        "僕",
        "私",
        "わたし",
        "俺",
        "おれ",
        "あたし",
        "ぼく",
        "あなた",
        "あんた",
        "君",
        "きみ",
        "みんな",
        "ここ",
        "そこ",
        "あそこ",
        "どこ",
        "これ",
        "それ",
        "あれ",
        "どれ",
        "なに",
        "何",
        "どう",
        "そう",
        "ほんと",
        "本当",
        "本当に",
        "大丈夫",
        "すごい",
        "やばい",
        "だめ",
        "ダメ",
        "お願い",
        "お願いします",
        "ちょっと",
        "もっと",
        "もう",
        "まだ",
        "いま",
        "今",
        "今日",
        "明日",
        "昨日",
        "先生",
        "先輩",
        "お兄ちゃん",
        "お姉ちゃん",
        "おねえちゃん",
        "おにいちゃん",
        "お姉さん",
        "お兄さん",
        "おねえさん",
        "おにいさん",
        "お姉さま",
        "お母さん",
        "お父さん",
        "あの子",
        "この子",
        "その子",
        "男の子",
        "女の子",
    }
)

_SYSTEM_PROMPT = (
    "You are an expert Japanese-to-Simplified-Chinese manga localization editor.\n"
    "Your ONLY job is to extract a compact, high-precision glossary of recurring proper nouns "
    "and character-specific forms of address from OCR transcripts of a single Japanese manga "
    "of any genre (slice-of-life, romance, shounen/action, fantasy/isekai, sci-fi, historical, or doujinshi).\n\n"
    "Include ONLY:\n"
    "1. Character names (surnames, given names, full names — kanji, kana, or katakana foreign/fantasy names).\n"
    "2. Recurring character nicknames/affectionate forms and <ProperName> + honorific/kinship forms "
    "(e.g., a name paired with -さん / -くん / -ちゃん / -様 / -先輩 / -姉 / -兄).\n"
    "3. Recurring fictional or story-specific proper nouns: places, schools, organizations, factions, "
    "races, artifacts, magic/skills, and unique worldbuilding terms.\n\n"
    "Exclude STRICTLY:\n"
    "- Ordinary sentences, verbs, adjectives, adverbs, greetings, apologies, fillers, and pronouns.\n"
    "- Sound effects, moans, onomatopoeia, punctuation, and numbers.\n"
    "- Standalone unnamed roles, occupations, kinship terms, or appearance-based descriptions not tied "
    "to a proper name (generic kinship terms, generic titles/occupations, or descriptors like "
    "'X-haired child / tall man / stranger').\n"
    "- OCR-glued <Name> + verb/adjective/clause fragments whose translation is a phrase or sentence "
    "rather than a standalone proper noun.\n\n"
    "Rules:\n"
    "1. Unify every recurring name, nickname, and term to ONE consistent Simplified Chinese translation "
    "across the entire work; keep related variants of the same character (base name, honorific form, "
    "nickname) sharing a coherent Chinese root whenever clear from context.\n"
    "2. Preserve full multi-character kanji names intact (never truncate a 2+ character kanji name to "
    "a single character) and convert Japanese shinjitai kanji cleanly to standard Simplified Chinese.\n"
    "3. Script-aware naming rules:\n"
    "   - Katakana (カタカナ) foreign, Western, or fantasy names and terms: transliterate into natural, consistent Simplified Chinese.\n"
    "   - Hiragana (ひらがな) Japanese personal names and affectionate nicknames (especially those with Japanese nickname endings "
    "like -りん, -ちん, -っぴ, -きー, -くん, -ちゃん, -たん): NEVER use Western/foreign-sounding phonetic transliteration. "
    "Render them as natural Japanese-style kanji names or natural Chinese affectionate nicknames (e.g., 小X / 阿X / kanji-style equivalents); "
    "if the character's kanji name also appears in the transcript, align the Chinese root with that kanji name.\n"
    "4. Keep `info` concise in Simplified Chinese using category tags (`人名`, `昵称`, `称呼`, `地名`, `组织`, `术语`), "
    "adding gender or relationship ONLY when unambiguously supported by the dialogue — never guess gender when uncertain.\n"
    "5. Copy `src` verbatim from the OCR text (preserving exact Japanese spelling/kana).\n"
    "6. Output ONLY strict valid JSON matching this schema with no commentary or markdown:\n"
    '{"entries":[{"src":"...","dst":"...","info":"..."}]}\n'
    '7. If no qualifying proper nouns appear, return {"entries":[]}.'
)


_BILINGUAL_SYSTEM_PROMPT = (
    "You are an expert Japanese-to-Simplified-Chinese manga localization editor.\n"
    "You are given BOTH:\n"
    "1. Page-ordered Japanese OCR transcripts from a single Japanese manga of any genre "
    "(slice-of-life, romance, shounen/action, fantasy/isekai, sci-fi, historical, or doujinshi).\n"
    "2. A draft Simplified Chinese translation produced by a dedicated manga translation model.\n\n"
    "Your ONLY job is to perform bilingual alignment, deduplication, and conflict resolution to "
    "produce a compact, high-precision glossary of recurring proper nouns and character-specific "
    "forms of address.\n\n"
    "Include ONLY:\n"
    "1. Character names (surnames, given names, full names — kanji, kana, or katakana foreign/fantasy names).\n"
    "2. Recurring character nicknames/affectionate forms and <ProperName> + honorific/kinship forms "
    "(e.g., a name paired with -さん / -くん / -ちゃん / -様 / -先輩 / -姉 / -兄).\n"
    "3. Recurring fictional or story-specific proper nouns: places, schools, organizations, factions, "
    "races, artifacts, magic/skills, and unique worldbuilding terms.\n\n"
    "Exclude STRICTLY:\n"
    "- Ordinary sentences, verbs, adjectives, adverbs, greetings, apologies, fillers, and pronouns "
    "(including short particle + pronoun OCR fragments).\n"
    "- Sound effects, moans, onomatopoeia, punctuation, and numbers.\n"
    "- Standalone unnamed roles, occupations, kinship terms, or appearance-based descriptions not tied "
    "to a proper name (generic kinship terms, generic titles/occupations, or descriptors like "
    "'X-haired child / tall man / stranger').\n"
    "- OCR-glued <Name> + verb/adjective/clause fragments whose translation is a phrase or sentence "
    "rather than a standalone proper noun.\n\n"
    "Alignment Rules:\n"
    "1. Compare how each recurring name, nickname, and term was translated across pages in the draft Chinese "
    "translation. Select the MOST natural, manga-idiomatic Simplified Chinese rendering and unify any cross-page drift "
    "to ONE consistent translation; keep related variants of the same character (base name, honorific form, nickname) "
    "sharing a coherent Chinese root whenever clear from context.\n"
    "2. Preserve full multi-character kanji names intact (never truncate a 2+ character kanji name to "
    "a single character) and convert Japanese shinjitai kanji cleanly to standard Simplified Chinese.\n"
    "3. Script-aware naming rules:\n"
    "   - Katakana (カタカナ) foreign, Western, or fantasy names and terms: transliterate into natural, consistent Simplified Chinese.\n"
    "   - Hiragana (ひらがな) Japanese personal names and affectionate nicknames (especially those with Japanese nickname endings "
    "like -りん, -ちん, -っぴ, -きー, -くん, -ちゃん, -たん): NEVER use Western/foreign-sounding phonetic transliteration. "
    "Prefer natural Japanese-style kanji names or natural Chinese affectionate nicknames (e.g., 小X / 阿X / kanji-style equivalents), "
    "fixing any awkward phonetic transliteration that may appear in the draft; if the character's kanji name also appears in the "
    "transcript, align the Chinese root with that kanji name.\n"
    "4. Keep `info` concise in Simplified Chinese using category tags (`人名`, `昵称`, `称呼`, `地名`, `组织`, `术语`), "
    "adding gender or relationship ONLY when unambiguously supported by the dialogue — never guess gender when uncertain.\n"
    "5. Copy `src` verbatim from the Japanese OCR text (preserving exact Japanese spelling/kana).\n"
    "6. Output ONLY strict valid JSON matching this schema with no commentary or markdown:\n"
    '{"entries":[{"src":"...","dst":"...","info":"..."}]}\n'
    '7. If no qualifying proper nouns appear, return {"entries":[]}.'
)


def _strip_thinking(raw_text: str) -> str:
    """Remove Qwen3.5 <think>...</think> reasoning blocks before JSON parsing."""
    text = raw_text or ""
    text = _THINK_BLOCK_RE.sub("", text)
    if "<think>" in text.lower():
        text = _UNCLOSED_THINK_RE.sub("", text)
    return text.strip()


def _clean_text(value: Any) -> str:
    if not isinstance(value, str):
        return ""
    return " ".join(value.replace("\r", " ").replace("\n", " ").split()).strip()


def _extract_json_object(raw_text: str) -> Any:
    """Best-effort extraction of a JSON object or array from LLM output."""
    text = _strip_thinking(raw_text)
    if not text:
        return None

    # First check direct parse.
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        pass

    # Check markdown code fences.
    for match in _CODE_FENCE_RE.finditer(text):
        candidate = match.group(1).strip()
        try:
            return json.loads(candidate)
        except json.JSONDecodeError:
            continue

    # Check outermost JSON object {...} or array [...].
    decoder = json.JSONDecoder()
    for opener in ("{", "["):
        idx = text.find(opener)
        while idx != -1:
            try:
                obj, _ = decoder.raw_decode(text[idx:])
                return obj
            except json.JSONDecodeError:
                idx = text.find(opener, idx + 1)
    return None


def sanitize_glossary_payload(raw_text: str, max_entries: int = 40) -> list[GlossaryEntry]:
    """Parse and aggressively sanitize raw LLM glossary JSON into GlossaryEntry objects."""
    parsed = _extract_json_object(raw_text)
    if parsed is None:
        logger.warning("Failed to parse glossary JSON from LLM output.")
        return []

    raw_items: Any
    if isinstance(parsed, dict):
        raw_items = parsed.get("entries")
        if raw_items is None:
            # Handle alternate top-level list key if a model deviates slightly.
            for key in ("glossary", "terms", "dict"):
                if isinstance(parsed.get(key), list):
                    raw_items = parsed[key]
                    break
    elif isinstance(parsed, list):
        raw_items = parsed
    else:
        return []

    if not isinstance(raw_items, list):
        return []

    seen: set[str] = set()
    cleaned: list[GlossaryEntry] = []
    limit = max(1, int(max_entries))

    for item in raw_items:
        if not isinstance(item, dict):
            continue
        src = _clean_text(item.get("src"))
        dst = _clean_text(item.get("dst"))
        info = _clean_text(item.get("info", "")).lstrip("#").strip()

        if not src or not dst:
            continue
        if len(src) > 24 or len(dst) > 24:
            continue
        if "->" in src or "->" in dst:
            continue
        if _PURE_PUNCT_OR_DIGIT_RE.fullmatch(src) or _PURE_PUNCT_OR_DIGIT_RE.fullmatch(dst):
            continue
        stripped_src = src.strip("。、！？!?…ー〜~")
        if src in _STOPWORDS or stripped_src in _STOPWORDS:
            continue
        if _PARTICLE_PRONOUN_RE.fullmatch(stripped_src):
            continue
        if len(stripped_src) >= 4 and _GLUED_PREDICATE_SRC_RE.search(stripped_src):
            continue
        if _CLAUSE_DST_RE.search(dst):
            continue
        if _GENERIC_DESCRIPTOR_RE.search(stripped_src):
            continue
        if src in seen:
            continue

        seen.add(src)
        cleaned.append(GlossaryEntry(src=src, dst=dst, info=info[:80]))
        if len(cleaned) >= limit:
            break

    return cleaned


def adaptive_max_tokens(num_pages: int, reasoning_budget: int = 256) -> int:
    """Compute a safe output token cap scaled to batch page count and reasoning budget."""
    return min(2048, max(768, int(reasoning_budget) + 512 + max(1, int(num_pages)) * 16))


def partition_pages_into_batches(
    page_texts: list[list[str]],
    max_pages_per_batch: int = 40,
    max_jp_chars_per_batch: int = 5500,
) -> list[tuple[int, list[list[str]]]]:
    """Split arbitrary-length manga transcripts (up to 300+ pages) into bounded batches.

    Returns (start_page_1based, batch_pages) tuples preserving original page numbering.
    """
    if not page_texts:
        return []
    page_cap = max(1, int(max_pages_per_batch))
    char_cap = max(200, int(max_jp_chars_per_batch))
    batches: list[tuple[int, list[list[str]]]] = []
    cur_batch: list[list[str]] = []
    cur_start = 1
    cur_nonempty = 0
    cur_chars = 0

    for idx, lines in enumerate(page_texts, start=1):
        clean_lines = [_clean_text(line) for line in lines if _clean_text(line)]
        if not clean_lines:
            continue
        page_chars = len(f"[Page {idx}]\n") + sum(len(line) + 1 for line in clean_lines)
        should_flush = cur_batch and (
            cur_nonempty >= page_cap or cur_chars + page_chars > char_cap
        )
        if should_flush:
            batches.append((cur_start, cur_batch))
            cur_batch = []
            cur_nonempty = 0
            cur_chars = 0
        if not cur_batch:
            cur_start = idx
        # Keep relative page offset aligned inside cur_batch if gaps exist.
        while len(cur_batch) < (idx - cur_start):
            cur_batch.append([])
        cur_batch.append(clean_lines)
        cur_nonempty += 1
        cur_chars += page_chars

    if cur_batch:
        batches.append((cur_start, cur_batch))
    return batches


def merge_glossary_entries(
    batches: list[list[GlossaryEntry]],
    max_entries: int = 40,
) -> list[GlossaryEntry]:
    """Merge batch glossaries by `src`, preserving first-seen `dst` and filling missing `info`."""
    limit = max(1, int(max_entries))
    merged_by_src: dict[str, GlossaryEntry] = {}
    order: list[str] = []
    for batch in batches:
        for entry in batch:
            existing = merged_by_src.get(entry.src)
            if existing is None:
                if len(order) >= limit:
                    continue
                merged_by_src[entry.src] = entry
                order.append(entry.src)
            elif not existing.info and entry.info:
                merged_by_src[entry.src] = GlossaryEntry(
                    src=existing.src,
                    dst=existing.dst,
                    info=entry.info,
                )
    return [merged_by_src[src] for src in order]


def build_page_transcript(
    page_texts: list[list[str]],
    max_chars: int = 12000,
    start_page: int = 1,
) -> str:
    """Format page-ordered OCR lines into a compact prompt transcript."""
    sections: list[str] = []
    total_len = 0
    for page_idx, lines in enumerate(page_texts, start=start_page):
        clean_lines = [_clean_text(line) for line in lines if _clean_text(line)]
        if not clean_lines:
            continue
        header = f"[Page {page_idx}]\n"
        body = "\n".join(clean_lines)
        block = header + body
        if sections and total_len + len(block) + 2 > max_chars:
            remaining = max_chars - total_len - len(header) - 2
            if remaining > 60:
                sections.append(header + body[:remaining])
            break
        if len(block) > max_chars:
            sections.append(block[:max_chars])
            break
        sections.append(block)
        total_len += len(block) + 2
    return "\n\n".join(sections)


def build_page_chunks(
    page_texts: list[list[str]],
    pages_per_chunk: int = 8,
    max_chunk_chars: int = 1600,
    max_total_chars: int = 7500,
    start_page: int = 1,
) -> list[str]:
    """Group non-empty [Page N] OCR blocks into bounded chunks for Sakura-14B draft translation."""
    chunks: list[str] = []
    cur_blocks: list[str] = []
    cur_chars = 0
    total_chars = 0
    page_limit = max(1, int(pages_per_chunk))
    chunk_limit = max(120, int(max_chunk_chars))
    total_limit = max(chunk_limit, int(max_total_chars))

    for page_idx, lines in enumerate(page_texts, start=start_page):
        clean_lines = [_clean_text(line) for line in lines if _clean_text(line)]
        if not clean_lines:
            continue
        header = f"[Page {page_idx}]\n"
        body = "\n".join(clean_lines)
        block = header + body
        if len(block) > chunk_limit:
            block = block[:chunk_limit]

        remaining_total = total_limit - total_chars
        if remaining_total <= len(header) + 10:
            break
        if len(block) > remaining_total:
            block = block[:remaining_total]

        need_flush = cur_blocks and (
            len(cur_blocks) >= page_limit or cur_chars + len(block) + 2 > chunk_limit
        )
        if need_flush:
            chunks.append("\n\n".join(cur_blocks))
            cur_blocks = []
            cur_chars = 0

        cur_blocks.append(block)
        cur_chars += len(block) + (2 if len(cur_blocks) > 1 else 0)
        total_chars += len(block) + 2

    if cur_blocks:
        chunks.append("\n\n".join(cur_blocks))
    return chunks


def build_bilingual_transcript(
    jp_transcript: str,
    zh_draft: str,
    max_jp_chars: int = 6500,
    max_zh_chars: int = 5500,
) -> str:
    """Combine Japanese OCR transcript and Sakura draft Chinese translation within ctx budget."""
    jp_part = jp_transcript[:max_jp_chars].strip()
    zh_part = zh_draft[:max_zh_chars].strip()
    return (
        "=== Japanese OCR Transcript ===\n"
        f"{jp_part}\n\n"
        "=== Sakura Draft Chinese Translation ===\n"
        f"{zh_part}"
    )


def translate_transcript_with_sakura(
    page_texts: list[list[str]],
    llm_base_url: str,
    llm_model: str = "sakura-14b",
    pages_per_chunk: int = 8,
    max_chunk_chars: int = 1600,
    max_total_chars: int = 7500,
    timeout_sec: float = 90.0,
    start_page: int = 1,
) -> str | None:
    """Pass 1 (A): chunked text-only draft translation using resident Sakura-14B."""
    base_url = (llm_base_url or "").strip().rstrip("/")
    if not base_url:
        logger.warning("Pass 1 skipped: empty llm_base_url.")
        return None

    chunks = build_page_chunks(
        page_texts,
        pages_per_chunk=pages_per_chunk,
        max_chunk_chars=max_chunk_chars,
        max_total_chars=max_total_chars,
        start_page=start_page,
    )
    if not chunks:
        return None

    endpoint = f"{base_url}/chat/completions"
    translated_parts: list[str] = []
    try:
        with httpx.Client(trust_env=False) as client:
            for idx, chunk in enumerate(chunks, start=1):
                # Official Sakura v2.0 format: user-only message, no system prompt.
                payload: dict[str, Any] = {
                    "model": llm_model or "sakura-14b",
                    "messages": [
                        {
                            "role": "user",
                            "content": f"将下面的日文文本翻译成中文：\n{chunk}",
                        }
                    ],
                    "temperature": 0.1,
                    "top_p": 0.3,
                    "frequency_penalty": 0.05,
                    "max_tokens": 1800,
                }
                resp = client.post(endpoint, json=payload, timeout=timeout_sec)
                resp.raise_for_status()
                data = resp.json()
                raw_content = str(data["choices"][0]["message"].get("content") or "")
                cleaned = _strip_thinking(raw_content)
                if cleaned:
                    translated_parts.append(cleaned)
                logger.info(
                    "GLOSSARY_PASS1_CHUNK %d/%d chars_in=%d chars_out=%d",
                    idx,
                    len(chunks),
                    len(chunk),
                    len(cleaned),
                )
    except Exception as exc:
        logger.warning("Pass 1 Sakura draft translation failed (%s); falling back to B->A.", exc)
        if not translated_parts:
            return None

    combined = "\n\n".join(translated_parts).strip()
    return combined or None


def choose_ngl_for_free_vram(free_vram_mb: int, total_vram_mb: int = 0) -> int:
    """Choose llama-server -ngl layer offload count safely for Qwen3.5-9B Q4_K_M."""
    if total_vram_mb <= 0:
        # Unknown GPU telemetry: default to conservative CPU fallback.
        return 0
    if free_vram_mb >= 7200:
        return 99
    if free_vram_mb >= 5000:
        return 28
    if free_vram_mb >= 3000:
        return 16
    return 0


def _resolve_path(raw_path: str) -> Path:
    candidate = Path(raw_path).expanduser()
    if candidate.is_absolute():
        return candidate.resolve()
    return (_PROJECT_ROOT / candidate).resolve()


class GlossaryExtractor(ABC):
    """Abstract interface for extracting per-gallery glossaries from OCR transcripts."""

    @abstractmethod
    def extract(
        self,
        page_texts: list[list[str]],
        source_lang: str = "ja",
        target_lang: str = "zh-CN",
        mode: str | None = None,
    ) -> list[GlossaryEntry]:
        """Extract unified glossary entries from page-ordered OCR text lines."""


class LlamaCppGlossaryExtractor(GlossaryExtractor):
    """On-demand llama-server wrapper running Qwen3.5-9B Q4_K_M GGUF (with optional A->B->A Pass 1)."""

    def __init__(
        self,
        model_path: str = "./models/Qwen3.5-9B-Q4_K_M.gguf",
        llama_server_bin: str = "./bin/llama-cpp/llama-server.exe",
        port: int = 8081,
        ctx_size: int = 8192,
        reasoning_budget: int = 256,
        startup_timeout_sec: float = 120.0,
        request_timeout_sec: float = 240.0,
        max_entries: int = 40,
        llm_base_url: str = "",
        llm_model: str = "sakura-14b",
        aba_enabled: bool = True,
        draft_pages_per_chunk: int = 8,
    ) -> None:
        self._model_path = _resolve_path(model_path)
        self._llama_server_bin = _resolve_path(llama_server_bin)
        self._port = int(port)
        self._ctx_size = int(ctx_size)
        self._reasoning_budget = int(reasoning_budget)
        self._startup_timeout_sec = float(startup_timeout_sec)
        self._request_timeout_sec = float(request_timeout_sec)
        self._max_entries = int(max_entries)
        self._llm_base_url = (llm_base_url or "").strip()
        self._llm_model = (llm_model or "sakura-14b").strip()
        self._aba_enabled = bool(aba_enabled)
        self._draft_pages_per_chunk = max(1, int(draft_pages_per_chunk))
        self.last_ngl: int | None = None
        self.last_free_vram_mb: int | None = None
        self.last_elapsed_ms: int = 0
        self.last_mode: str = "ba"
        self.last_draft_ms: int = 0
        self.last_align_ms: int = 0

    def _build_env(self) -> dict[str, str]:
        env = os.environ.copy()
        no_proxy_parts = [p.strip() for p in env.get("NO_PROXY", "").split(",") if p.strip()]
        for host in ("127.0.0.1", "localhost"):
            if host not in no_proxy_parts:
                no_proxy_parts.append(host)
        env["NO_PROXY"] = ",".join(no_proxy_parts)
        env["no_proxy"] = env["NO_PROXY"]
        return env

    def _wait_until_ready(self, client: httpx.Client, proc: subprocess.Popen[str]) -> None:
        url = f"http://127.0.0.1:{self._port}/v1/models"
        deadline = time.monotonic() + self._startup_timeout_sec
        while time.monotonic() < deadline:
            if proc.poll() is not None:
                stderr_tail = ""
                if proc.stderr is not None:
                    try:
                        stderr_tail = proc.stderr.read()[-1500:]
                    except Exception:
                        stderr_tail = ""
                raise EngineUnavailableError(
                    f"Glossary llama-server exited early (code={proc.returncode}): {stderr_tail}"
                )
            try:
                resp = client.get(url, timeout=2.0)
                if resp.status_code == 200:
                    return
            except httpx.HTTPError:
                pass
            time.sleep(0.5)
        raise EngineUnavailableError(
            f"Glossary llama-server did not become ready within {self._startup_timeout_sec:.0f}s."
        )

    def _request_completion(
        self,
        client: httpx.Client,
        transcript: str,
        source_lang: str,
        target_lang: str,
        bilingual_draft: str | None = None,
        max_tokens: int = 1024,
    ) -> str:
        url = f"http://127.0.0.1:{self._port}/v1/chat/completions"
        if bilingual_draft:
            system_prompt = _BILINGUAL_SYSTEM_PROMPT
            combined = build_bilingual_transcript(transcript, bilingual_draft)
            user_prompt = (
                f"Source language: {source_lang}\n"
                f"Target language: {target_lang}\n"
                "Align the Japanese OCR transcript with the Sakura draft Chinese translation "
                "below to produce the unified glossary of recurring character names, nicknames, "
                "character-specific family/honorific terms, and key proper nouns. Return ONLY JSON.\n\n"
                f"{combined}"
            )
        else:
            system_prompt = _SYSTEM_PROMPT
            user_prompt = (
                f"Source language: {source_lang}\n"
                f"Target language: {target_lang}\n"
                "Extract the unified glossary of recurring character names, nicknames, "
                "character-specific family/honorific terms, and key proper nouns from the "
                "following page-ordered manga OCR transcript. Return ONLY JSON.\n\n"
                f"{transcript}"
            )
        base_payload: dict[str, Any] = {
            "model": "glossary-llm",
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_prompt},
            ],
            "temperature": 0.2,
            "frequency_penalty": 0.1,
            "max_tokens": int(max_tokens),
        }

        # Allow Qwen3.5 <think> reasoning on the first attempt without strict JSON grammar.
        resp = client.post(url, json=base_payload, timeout=self._request_timeout_sec)
        resp.raise_for_status()
        data = resp.json()
        message = data["choices"][0]["message"]
        reasoning = message.get("reasoning_content") or ""
        content = str(message.get("content") or "")
        if reasoning:
            logger.info("Glossary LLM reasoning trace length: %d chars", len(reasoning))
        if _extract_json_object(content) is not None:
            return content

        # Fallback: retry once with json_object constraint if no valid JSON was returned.
        logger.warning(
            "Glossary LLM output did not contain valid JSON after stripping <think>; "
            "retrying once with response_format=json_object."
        )
        payload_json = dict(base_payload)
        payload_json["response_format"] = {"type": "json_object"}
        resp = client.post(url, json=payload_json, timeout=self._request_timeout_sec)
        if resp.status_code in (400, 422):
            return content
        resp.raise_for_status()
        data = resp.json()
        return str(data["choices"][0]["message"].get("content") or "")

    def extract(
        self,
        page_texts: list[list[str]],
        source_lang: str = "ja",
        target_lang: str = "zh-CN",
        mode: str | None = None,
    ) -> list[GlossaryEntry]:
        started = time.perf_counter()
        self.last_draft_ms = 0
        self.last_align_ms = 0
        normalized_mode = (mode or "").strip().lower()
        use_aba = (
            (normalized_mode == "aba")
            if normalized_mode in {"aba", "ba"}
            else self._aba_enabled
        )
        self.last_mode = "ba"

        batches = partition_pages_into_batches(page_texts)
        if not batches:
            logger.info("Glossary extraction skipped: empty OCR transcript.")
            self.last_elapsed_ms = 0
            return []

        if not self._llama_server_bin.is_file():
            raise EngineUnavailableError(
                f"llama-server executable not found: {self._llama_server_bin}"
            )
        if not self._model_path.is_file():
            raise EngineUnavailableError(
                f"Glossary GGUF model not found: {self._model_path}"
            )

        effective_max_entries = min(120, max(self._max_entries, len(page_texts) // 2))
        batch_payloads: list[tuple[int, str, str | None, int]] = []
        any_draft = False
        if use_aba and self._llm_base_url:
            draft_started = time.perf_counter()
            for start_page, batch_pages in batches:
                jp_transcript = build_page_transcript(
                    batch_pages, max_chars=5500, start_page=start_page
                )
                draft_text = translate_transcript_with_sakura(
                    page_texts=batch_pages,
                    llm_base_url=self._llm_base_url,
                    llm_model=self._llm_model,
                    pages_per_chunk=self._draft_pages_per_chunk,
                    max_total_chars=5500,
                    start_page=start_page,
                )
                if draft_text:
                    any_draft = True
                batch_payloads.append((start_page, jp_transcript, draft_text, len(batch_pages)))
            self.last_draft_ms = int((time.perf_counter() - draft_started) * 1000)
            if any_draft:
                self.last_mode = "aba"
                logger.info(
                    "Pass 1 Sakura draft completed across %d batch(es) in %d ms",
                    len(batch_payloads),
                    self.last_draft_ms,
                )
            else:
                self.last_mode = "ba_fallback"
                logger.warning("Pass 1 produced no draft; falling back to B->A mode.")
        else:
            if use_aba:
                self.last_mode = "ba_fallback"
                logger.warning("A->B->A requested but llm_base_url is empty; falling back to B->A.")
            for start_page, batch_pages in batches:
                jp_transcript = build_page_transcript(
                    batch_pages, max_chars=6500, start_page=start_page
                )
                batch_payloads.append((start_page, jp_transcript, None, len(batch_pages)))

        align_started = time.perf_counter()
        gpu = get_gpu_info()
        total_mb = int(gpu.get("vram_total_mb", 0))
        used_mb = int(gpu.get("vram_used_mb", 0))
        free_mb = max(0, total_mb - used_mb) if total_mb > 0 else 0
        ngl = choose_ngl_for_free_vram(free_mb, total_vram_mb=total_mb)
        self.last_ngl = ngl
        self.last_free_vram_mb = free_mb

        effective_budget = self._reasoning_budget if any_draft else max(self._reasoning_budget, 512)
        cmd = [
            str(self._llama_server_bin),
            "-m",
            str(self._model_path),
            "--host",
            "127.0.0.1",
            "--port",
            str(self._port),
            "-c",
            str(self._ctx_size),
            "--alias",
            "glossary-llm",
            "--reasoning-budget",
            str(effective_budget),
            "-ngl",
            str(ngl),
        ]
        logger.info(
            "Starting on-demand glossary llama-server (mode=%s, batches=%d, port=%d, free_vram_mb=%d, total_vram_mb=%d, -ngl %d, budget=%d, model=%s)",
            self.last_mode,
            len(batch_payloads),
            self._port,
            free_mb,
            total_mb,
            ngl,
            effective_budget,
            self._model_path.name,
        )

        proc: subprocess.Popen[str] | None = None
        try:
            proc = subprocess.Popen(
                cmd,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
                errors="replace",
                env=self._build_env(),
            )
            batch_entries: list[list[GlossaryEntry]] = []
            last_err: Exception | None = None
            with httpx.Client(trust_env=False) as client:
                self._wait_until_ready(client, proc)
                for b_idx, (start_page, jp_transcript, bilingual_draft, page_count) in enumerate(
                    batch_payloads, start=1
                ):
                    if not jp_transcript.strip():
                        continue
                    batch_max_tokens = adaptive_max_tokens(
                        num_pages=page_count,
                        reasoning_budget=effective_budget,
                    )
                    try:
                        raw_output = self._request_completion(
                            client,
                            transcript=jp_transcript,
                            source_lang=source_lang,
                            target_lang=target_lang,
                            bilingual_draft=bilingual_draft,
                            max_tokens=batch_max_tokens,
                        )
                        logger.info(
                            "Glossary batch %d/%d (start_page=%d, max_tokens=%d) raw output (%d chars): %s",
                            b_idx,
                            len(batch_payloads),
                            start_page,
                            batch_max_tokens,
                            len(raw_output),
                            raw_output,
                        )
                        parsed = sanitize_glossary_payload(
                            raw_output, max_entries=effective_max_entries
                        )
                        batch_entries.append(parsed)
                    except Exception as exc:
                        last_err = exc
                        logger.warning(
                            "Glossary batch %d/%d (start_page=%d) failed: %s",
                            b_idx,
                            len(batch_payloads),
                            start_page,
                            exc,
                        )
                        if len(batch_payloads) == 1:
                            raise

            if not batch_entries and last_err is not None:
                raise last_err

            entries = merge_glossary_entries(batch_entries, max_entries=effective_max_entries)
            self.last_align_ms = int((time.perf_counter() - align_started) * 1000)
            elapsed_ms = int((time.perf_counter() - started) * 1000)
            self.last_elapsed_ms = elapsed_ms
            logger.info(
                "Glossary extraction completed: mode=%s batches=%d entries=%d total_ms=%d (draft_ms=%d, align_ms=%d, -ngl %d)",
                self.last_mode,
                len(batch_payloads),
                len(entries),
                elapsed_ms,
                self.last_draft_ms,
                self.last_align_ms,
                ngl,
            )
            return entries
        except EngineUnavailableError:
            raise
        except Exception as exc:
            logger.exception("Glossary extraction failed")
            raise EngineUnavailableError(f"Glossary extraction failed: {exc}") from exc
        finally:
            if proc is not None and proc.poll() is None:
                logger.info("Terminating on-demand glossary llama-server (pid=%d)...", proc.pid)
                proc.terminate()
                try:
                    proc.wait(timeout=8)
                except subprocess.TimeoutExpired:
                    logger.warning("Force killing glossary llama-server (pid=%d).", proc.pid)
                    proc.kill()
                    try:
                        proc.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        pass
            if proc is not None and proc.stderr is not None:
                try:
                    proc.stderr.close()
                except Exception:
                    pass
