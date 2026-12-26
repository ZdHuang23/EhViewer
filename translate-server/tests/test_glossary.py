"""Unit and integration tests for per-gallery glossary unification."""

from __future__ import annotations

import io
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw

from app.config import Settings
from app.engines.mock_engine import MockTranslationEngine
from app.glossary_extractor import (
    GlossaryExtractor,
    LlamaCppGlossaryExtractor,
    adaptive_max_tokens,
    build_bilingual_transcript,
    build_page_chunks,
    build_page_transcript,
    choose_ngl_for_free_vram,
    merge_glossary_entries,
    partition_pages_into_batches,
    sanitize_glossary_payload,
)
from app.glossary_store import (
    GlossaryEntry,
    GlossaryStore,
    format_sakura_dict,
    load_global_sakura_entries,
    sanitize_gallery_id,
)
from app.main import create_app


def _make_text_image_bytes(seed: int = 0) -> bytes:
    img = Image.new("RGB", (320, 240), (245, 245, 240))
    draw = ImageDraw.Draw(img)
    draw.rectangle([20, 20, 300, 220], outline=(30, 30, 40), width=4)
    draw.ellipse([50, 50, 170, 170], fill=(40, 100 + (seed % 100), 190))
    draw.text((60, 30), f"PAGE {seed}", fill=(10, 10, 10))
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def _make_blank_image_bytes() -> bytes:
    img = Image.new("RGB", (200, 200), (255, 255, 255))
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def _make_settings(tmp_path: Path, **overrides) -> Settings:
    global_dict = tmp_path / "sakura_dict.txt"
    if not global_dict.exists():
        global_dict.write_text("// comment\nわたりん->瓦塔林 #global\n", encoding="utf-8")
    defaults = {
        "engine": "mock",
        "cache_dir": str(tmp_path / "cache"),
        "glossary_dir": str(tmp_path / "glossaries"),
        "sakura_dict": str(global_dict),
        "cache_max_mb": 64,
        "idle_unload_sec": 60.0,
        "max_queue": 8,
        "max_image_mb": 5,
        "token": "",
        "webp_quality": 85,
        "glossary_max_pages": 25,
        "glossary_min_free_vram_gpu_mb": 5500,
    }
    defaults.update(overrides)
    return Settings(**defaults)


class FakeGlossaryExtractor(GlossaryExtractor):
    """Deterministic fake extractor capturing page_texts and mode."""

    def __init__(self, entries: list[GlossaryEntry] | None = None) -> None:
        self.entries = (
            entries
            if entries is not None
            else [
                GlossaryEntry(src="わたりん", dst="渡伦", info="男主昵称"),
                GlossaryEntry(src="ゆき姉", dst="由纪姐", info="姐姐，女性"),
            ]
        )
        self.calls: list[tuple[list[list[str]], str, str, str | None]] = []
        self.last_mode: str = "ba"
        self.last_draft_ms: int = 0
        self.last_align_ms: int = 0
        self.last_ngl: int | None = None

    def extract(
        self,
        page_texts: list[list[str]],
        source_lang: str = "ja",
        target_lang: str = "zh-CN",
        mode: str | None = None,
    ) -> list[GlossaryEntry]:
        self.calls.append((page_texts, source_lang, target_lang, mode))
        self.last_mode = mode or "aba"
        return list(self.entries)


def test_glossary_store_crud_and_sanitization(tmp_path: Path) -> None:
    store = GlossaryStore(tmp_path / "glossaries")

    with pytest.raises(ValueError):
        sanitize_gallery_id("   ")

    # Path traversal is safely hashed and stays inside glossary_dir.
    evil_id = "../../etc/passwd"
    safe = sanitize_gallery_id(evil_id)
    assert ".." not in safe and "/" not in safe and "\\" not in safe

    empty = store.get("eh-100")
    assert empty.version == "none"
    assert empty.entries == []
    assert store.version_of("eh-100") == "none"

    entries = [
        GlossaryEntry(src="わたりん", dst="渡伦", info="男主昵称"),
        GlossaryEntry(src="春さん", dst="春姐", info="女性"),
    ]
    saved1 = store.save("eh-100", entries, pages_scanned=12)
    assert saved1.version != "none"
    assert len(saved1.version) == 8
    assert saved1.pages_scanned == 12

    # Deterministic version hash.
    saved2 = store.save("eh-100", entries, pages_scanned=20)
    assert saved2.version == saved1.version

    loaded = store.get("eh-100")
    assert loaded.version == saved1.version
    assert loaded.pages_scanned == 20
    assert [e.to_dict() for e in loaded.entries] == [e.to_dict() for e in entries]

    # Traversal save stays strictly inside glossary_dir.
    store.save(evil_id, entries, pages_scanned=1)
    assert (store.glossary_dir / f"{safe}.json").is_file()

    assert store.delete("eh-100") is True
    assert store.delete("eh-100") is False
    assert store.get("eh-100").version == "none"


def test_format_sakura_dict_merges_and_overrides(tmp_path: Path) -> None:
    global_path = tmp_path / "sakura_dict.txt"
    global_path.write_text(
        "\n".join(
            [
                "// comment line",
                "# another comment",
                "\\\\ backslash comment",
                "わたりん->旧译 #旧注释",
                "瑞穂->瑞穗 #女主",
            ]
        ),
        encoding="utf-8",
    )
    global_entries = load_global_sakura_entries(str(global_path))
    assert len(global_entries) == 2

    store = GlossaryStore(tmp_path / "glossaries")
    gallery = store.save(
        "eh-200",
        [
            GlossaryEntry(src="わたりん", dst="渡伦", info="男主昵称"),
            GlossaryEntry(src="ゆき姉", dst="由纪姐", info=""),
        ],
    )
    merged_text = format_sakura_dict(str(global_path), gallery)
    assert "わたりん->渡伦 #男主昵称" in merged_text
    assert "わたりん->旧译" not in merged_text
    assert "瑞穂->瑞穗 #女主" in merged_text
    assert "ゆき姉->由纪姐" in merged_text


def test_sanitize_glossary_payload_filtering() -> None:
    raw = """Here is the glossary:
```json
{
  "entries": [
    {"src": "わたりん", "dst": "渡伦", "info": "男主昵称"},
    {"src": "わたりん", "dst": "重复项", "info": "dup"},
    {"src": "おはよう", "dst": "早上好", "info": "stopword"},
    {"src": "私", "dst": "我", "info": "pronoun"},
    {"src": "123!!!", "dst": "123", "info": "punct"},
    {"src": "あ" , "dst": "a" , "info": "valid"},
    {"src": "x" , "dst": "y" , "info": "valid2"},
    {"src": "長すぎる文字列長すぎる文字列長すぎる文字列長すぎる", "dst": "太长", "info": "too long"},
    {"src": "ゆき姉", "dst": "由纪姐", "info": "#姐姐"},
    {"src": "", "dst": "空", "info": "empty"}
  ]
}
```
"""
    result = sanitize_glossary_payload(raw, max_entries=3)
    assert len(result) == 3
    assert result[0] == GlossaryEntry(src="わたりん", dst="渡伦", info="男主昵称")
    assert result[1].src == "あ"
    assert result[2].src == "x"

    # Also test capping higher so ゆき姉 appears with leading '#' stripped.
    result_all = sanitize_glossary_payload(raw, max_entries=40)
    srcs = [e.src for e in result_all]
    assert "わたりん" in srcs
    assert "ゆき姉" in srcs
    assert "おはよう" not in srcs
    assert "私" not in srcs
    assert "123!!!" not in srcs
    yuki = next(e for e in result_all if e.src == "ゆき姉")
    assert yuki.info == "姐姐"


def test_sanitize_glossary_payload_strips_think_and_stopwords() -> None:
    raw = (
        "<think>\n"
        'Considering {"entries":[{"src":"wrong","dst":"错","info":"inside think"}]}\n'
        "Checking proper nouns and generic descriptors...\n"
        "</think>\n"
        '{"entries":['
        '{"src":"アルト","dst":"阿尔托","info":"人名"},'
        '{"src":"おねえちゃん","dst":"姐姐","info":"泛称"},'
        '{"src":"赤髪の子","dst":"红发小孩","info":"外貌描述"},'
        '{"src":"黒服の男","dst":"黑衣男子","info":"外貌描述"},'
        '{"src":"見知らぬ人","dst":"陌生人","info":"泛称"},'
        '{"src":"星見学園","dst":"星见学园","info":"地名"},'
        '{"src":"美咲","dst":"美咲","info":"人名"},'
        '{"src":"星の子","dst":"星之子","info":"术语"}'
        "]}"
    )
    entries = sanitize_glossary_payload(raw)
    assert entries == [
        GlossaryEntry(src="アルト", dst="阿尔托", info="人名"),
        GlossaryEntry(src="星見学園", dst="星见学园", info="地名"),
        GlossaryEntry(src="美咲", dst="美咲", info="人名"),
        GlossaryEntry(src="星の子", dst="星之子", info="术语"),
    ]

    # Also handle an unclosed <think> tag safely (returns empty list instead of crashing).
    assert sanitize_glossary_payload("<think>truncated reasoning without close") == []


def test_prompt_and_template_have_no_sample_specific_terms() -> None:
    root = Path(__file__).resolve().parents[1]
    extractor_src = (root / "app" / "glossary_extractor.py").read_text(encoding="utf-8")
    dict_src = (root / "data" / "sakura_dict.txt").read_text(encoding="utf-8")
    banned = ("わたりん", "瑞穂", "ゆき姉", "ゆっきー", "春さん", "金髪の子", "女子寮", "管理人")
    for term in banned:
        assert term not in extractor_src, f"Sample-specific term leaked into extractor: {term}"
        assert term not in dict_src, f"Sample-specific term leaked into sakura_dict: {term}"


def test_choose_ngl_and_transcript() -> None:
    assert choose_ngl_for_free_vram(8000, 16376) == 99
    assert choose_ngl_for_free_vram(7200, 16376) == 99
    assert choose_ngl_for_free_vram(6000, 16376) == 28
    assert choose_ngl_for_free_vram(5000, 16376) == 28
    assert choose_ngl_for_free_vram(4000, 16376) == 16
    assert choose_ngl_for_free_vram(1500, 16376) == 0
    assert choose_ngl_for_free_vram(0, 0) == 0

    transcript = build_page_transcript([["line1", "line2"], [], ["line3"]], max_chars=200)
    assert "[Page 1]\nline1\nline2" in transcript
    assert "[Page 3]\nline3" in transcript
    assert "[Page 2]" not in transcript


def test_glossary_api_lifecycle_and_cache_invalidation(tmp_path: Path) -> None:
    engine = MockTranslationEngine()
    extractor = FakeGlossaryExtractor()
    app = create_app(
        settings=_make_settings(tmp_path),
        engine=engine,
        glossary_extractor=extractor,
    )
    img_bytes = _make_text_image_bytes(seed=1)
    blank_bytes = _make_blank_image_bytes()

    with TestClient(app) as client:
        # Initially empty glossary.
        g0 = client.get("/v1/glossary/eh-123456")
        assert g0.status_code == 200
        assert g0.json()["version"] == "none"
        assert g0.json()["entries"] == []

        # Build glossary from 2 images.
        build = client.post(
            "/v1/glossary/build",
            data={
                "gallery_id": "eh-123456",
                "source_lang": "ja",
                "target_lang": "zh-CN",
                "max_pages": "10",
                "overwrite": "true",
            },
            files=[
                ("images", ("01.png", img_bytes, "image/png")),
                ("images", ("02.png", blank_bytes, "image/png")),
            ],
        )
        assert build.status_code == 200
        body = build.json()
        assert body["gallery_id"] == "eh-123456"
        assert body["pages_scanned"] == 2
        assert body["entries_count"] == 2
        assert len(body["version"]) == 8
        assert body["elapsed_ms"] >= 0
        assert body["entries"][0]["src"] == "わたりん"
        assert len(extractor.calls) == 1
        assert extractor.calls[0][0][0]  # non-blank page produced OCR lines
        assert extractor.calls[0][0][1] == []  # blank page produced no lines
        v1 = body["version"]

        # overwrite=false returns cached glossary without calling extractor again.
        build_skip = client.post(
            "/v1/glossary/build",
            data={"gallery_id": "eh-123456", "overwrite": "false"},
            files=[("images", ("01.png", img_bytes, "image/png"))],
        )
        assert build_skip.status_code == 200
        assert build_skip.json()["version"] == v1
        assert len(extractor.calls) == 1

        # GET returns saved glossary.
        g1 = client.get("/v1/glossary/eh-123456")
        assert g1.status_code == 200
        assert g1.json()["version"] == v1
        assert g1.json()["entries_count"] == 2

        # Translate page with gallery_id -> MISS, X-Glossary-Version=v1, merged dict injected.
        r1 = client.post(
            "/v1/translate/page",
            files={"image": ("p1.png", img_bytes, "image/png")},
            data={"gallery_id": "eh-123456"},
        )
        assert r1.status_code == 200
        assert r1.headers["x-cache"] == "MISS"
        assert r1.headers["x-glossary-version"] == v1
        assert "わたりん->渡伦 #男主昵称" in engine.last_glossary_text
        assert "わたりん->瓦塔林" not in engine.last_glossary_text

        # Repeat -> HIT with same X-Glossary-Version.
        r2 = client.post(
            "/v1/translate/page",
            files={"image": ("p1.png", img_bytes, "image/png")},
            data={"gallery_id": "eh-123456"},
        )
        assert r2.status_code == 200
        assert r2.headers["x-cache"] == "HIT"
        assert r2.headers["x-glossary-version"] == v1

        # 204 blank page also includes X-Glossary-Version on MISS and HIT.
        b1 = client.post(
            "/v1/translate/page",
            files={"image": ("b.png", blank_bytes, "image/png")},
            data={"gallery_id": "eh-123456"},
        )
        assert b1.status_code == 204
        assert b1.headers["x-glossary-version"] == v1
        b2 = client.post(
            "/v1/translate/page",
            files={"image": ("b.png", blank_bytes, "image/png")},
            data={"gallery_id": "eh-123456"},
        )
        assert b2.status_code == 204
        assert b2.headers["x-cache"] == "HIT"
        assert b2.headers["x-glossary-version"] == v1

        # PUT updates glossary -> new version invalidates translation cache cleanly.
        put_resp = client.put(
            "/v1/glossary/eh-123456",
            json={"entries": [{"src": "わたりん", "dst": "渡凛", "info": "改译"}]},
        )
        assert put_resp.status_code == 200
        v2 = put_resp.json()["version"]
        assert v2 != v1

        r3 = client.post(
            "/v1/translate/page",
            files={"image": ("p1.png", img_bytes, "image/png")},
            data={"gallery_id": "eh-123456"},
        )
        assert r3.status_code == 200
        assert r3.headers["x-cache"] == "MISS"
        assert r3.headers["x-glossary-version"] == v2
        assert "わたりん->渡凛 #改译" in engine.last_glossary_text

        # DELETE removes glossary.
        del_resp = client.delete("/v1/glossary/eh-123456")
        assert del_resp.status_code == 200
        assert del_resp.json() == {"deleted": True, "gallery_id": "eh-123456"}
        del_again = client.delete("/v1/glossary/eh-123456")
        assert del_again.json() == {"deleted": False, "gallery_id": "eh-123456"}
        assert client.get("/v1/glossary/eh-123456").json()["version"] == "none"


def test_glossary_routes_require_bearer_auth(tmp_path: Path) -> None:
    app = create_app(
        settings=_make_settings(tmp_path, token="top-secret"),
        glossary_extractor=FakeGlossaryExtractor(),
    )
    img_bytes = _make_text_image_bytes(seed=3)
    with TestClient(app) as client:
        assert client.get("/v1/glossary/eh-1").status_code == 401
        assert client.put("/v1/glossary/eh-1", json={"entries": []}).status_code == 401
        assert client.delete("/v1/glossary/eh-1").status_code == 401
        assert (
            client.post(
                "/v1/glossary/build",
                data={"gallery_id": "eh-1"},
                files=[("images", ("p.png", img_bytes, "image/png"))],
            ).status_code
            == 401
        )

        headers = {"Authorization": "Bearer top-secret"}
        assert client.get("/v1/glossary/eh-1", headers=headers).status_code == 200
        assert (
            client.put("/v1/glossary/eh-1", json={"entries": []}, headers=headers).status_code == 200
        )
        assert client.delete("/v1/glossary/eh-1", headers=headers).status_code == 200


def test_sanitize_drops_particle_pronoun_fragments() -> None:
    raw = (
        '{"entries":['
        '{"src":"の僕","dst":"我","info":"OCR片段"},'
        '{"src":"の私","dst":"我","info":"OCR片段"},'
        '{"src":"は俺","dst":"我","info":"OCR片段"},'
        '{"src":"があなた","dst":"你","info":"OCR片段"},'
        '{"src":"美咲","dst":"美咲","info":"人名"},'
        '{"src":"アルト","dst":"阿尔托","info":"人名"}'
        "]}"
    )
    entries = sanitize_glossary_payload(raw)
    assert [e.src for e in entries] == ["美咲", "アルト"]


def test_build_page_chunks_and_bilingual_transcript() -> None:
    pages = [[f"page-{i}-dialogue"] for i in range(1, 11)]
    chunks = build_page_chunks(pages, pages_per_chunk=4, max_chunk_chars=500, max_total_chars=2000)
    assert len(chunks) == 3
    assert "[Page 1]\npage-1-dialogue" in chunks[0]
    assert "[Page 4]\npage-4-dialogue" in chunks[0]
    assert "[Page 5]\npage-5-dialogue" in chunks[1]
    assert "[Page 9]\npage-9-dialogue" in chunks[2]

    combined = build_bilingual_transcript("[Page 1]\nおはよう", "[Page 1]\n早上好")
    assert "=== Japanese OCR Transcript ===" in combined
    assert "=== Sakura Draft Chinese Translation ===" in combined
    assert "[Page 1]\nおはよう" in combined
    assert "[Page 1]\n早上好" in combined


def test_aba_extract_uses_bilingual_prompt_and_falls_back_on_pass1_error(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake_bin = tmp_path / "llama-server.exe"
    fake_model = tmp_path / "qwen.gguf"
    fake_bin.write_bytes(b"stub")
    fake_model.write_bytes(b"stub")

    class _DummyStderr:
        def read(self) -> str:
            return ""

        def close(self) -> None:
            return None

    class _DummyProc:
        def __init__(self, *args, **kwargs) -> None:
            self.pid = 12345
            self.returncode = 0
            self.stderr = _DummyStderr()

        def poll(self):
            return None

        def terminate(self) -> None:
            return None

        def wait(self, timeout: float = 5.0) -> int:
            return 0

        def kill(self) -> None:
            return None

    captured_drafts: list[str | None] = []
    monkeypatch.setattr("app.glossary_extractor.subprocess.Popen", _DummyProc)
    monkeypatch.setattr(
        "app.glossary_extractor.get_gpu_info",
        lambda: {"vram_total_mb": 16376, "vram_used_mb": 11700},
    )
    monkeypatch.setattr(LlamaCppGlossaryExtractor, "_wait_until_ready", lambda self, c, p: None)

    def _fake_request(
        self, client, transcript, source_lang, target_lang, bilingual_draft=None, max_tokens=1024
    ):
        captured_drafts.append(bilingual_draft)
        return '{"entries":[{"src":"美咲","dst":"美咲","info":"人名"}]}'

    monkeypatch.setattr(LlamaCppGlossaryExtractor, "_request_completion", _fake_request)

    extractor = LlamaCppGlossaryExtractor(
        model_path=str(fake_model),
        llama_server_bin=str(fake_bin),
        llm_base_url="http://127.0.0.1:8080/v1",
        llm_model="sakura-14b",
        aba_enabled=True,
    )

    # 1) Normal A->B->A: Pass 1 succeeds, Pass 2 receives bilingual draft.
    monkeypatch.setattr(
        "app.glossary_extractor.translate_transcript_with_sakura",
        lambda **kwargs: "[Page 1]\n美咲来了。",
    )
    res_aba = extractor.extract([["美咲が来た。"]], mode="aba")
    assert len(res_aba) == 1
    assert extractor.last_mode == "aba"
    assert extractor.last_ngl == 16
    assert captured_drafts[-1] == "[Page 1]\n美咲来了。"

    # 2) Fallback: Pass 1 returns None -> gracefully falls back to B->A.
    monkeypatch.setattr(
        "app.glossary_extractor.translate_transcript_with_sakura",
        lambda **kwargs: None,
    )
    res_fb = extractor.extract([["美咲が来た。"]], mode="aba")
    assert len(res_fb) == 1
    assert extractor.last_mode == "ba_fallback"
    assert captured_drafts[-1] is None


def test_glossary_build_mode_validation(tmp_path: Path) -> None:
    extractor = FakeGlossaryExtractor()
    app = create_app(
        settings=_make_settings(tmp_path),
        engine=MockTranslationEngine(),
        glossary_extractor=extractor,
    )
    img_bytes = _make_text_image_bytes(seed=7)
    with TestClient(app) as client:
        r_ba = client.post(
            "/v1/glossary/build",
            data={"gallery_id": "eh-m1", "mode": "ba"},
            files=[("images", ("01.png", img_bytes, "image/png"))],
        )
        assert r_ba.status_code == 200
        assert r_ba.json()["mode"] == "ba"
        assert extractor.calls[-1][3] == "ba"

        r_aba = client.post(
            "/v1/glossary/build",
            data={"gallery_id": "eh-m2", "mode": "aba"},
            files=[("images", ("01.png", img_bytes, "image/png"))],
        )
        assert r_aba.status_code == 200
        assert r_aba.json()["mode"] == "aba"
        assert extractor.calls[-1][3] == "aba"

        r_bad = client.post(
            "/v1/glossary/build",
            data={"gallery_id": "eh-m3", "mode": "xyz"},
            files=[("images", ("01.png", img_bytes, "image/png"))],
        )
        assert r_bad.status_code == 400


def test_sanitize_drops_glued_predicate_fragments() -> None:
    raw = (
        '{"entries":['
        '{"src":"美咲ずる","dst":"美咲好狡猾","info":"称呼"},'
        '{"src":"アルトすごい","dst":"阿尔托好厉害","info":"人名"},'
        '{"src":"美咲だよ","dst":"美咲哦","info":"人名"},'
        '{"src":"美咲","dst":"美咲","info":"人名"},'
        '{"src":"アルト","dst":"阿尔托","info":"人名"},'
        '{"src":"星見学園","dst":"星见学园","info":"地名"},'
        '{"src":"かな","dst":"佳奈","info":"人名"}'
        "]}"
    )
    entries = sanitize_glossary_payload(raw)
    assert [e.src for e in entries] == ["美咲", "アルト", "星見学園", "かな"]


def test_300_page_adaptive_batching_and_merge(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    pages = [[f"ページ{i}の会話: 美咲とアルト"] for i in range(1, 301)]
    batches = partition_pages_into_batches(pages, max_pages_per_batch=40, max_jp_chars_per_batch=5500)
    assert len(batches) == 8  # ceil(300 / 40)
    assert batches[0][0] == 1
    assert batches[-1][0] == 281
    assert adaptive_max_tokens(1, 256) >= 768
    assert adaptive_max_tokens(40, 256) <= 2048
    assert adaptive_max_tokens(300, 256) == 2048

    merged = merge_glossary_entries(
        [
            [GlossaryEntry(src="美咲", dst="美咲", info=""), GlossaryEntry(src="アルト", dst="阿尔托", info="人名")],
            [GlossaryEntry(src="美咲", dst="美咲酱", info="人名"), GlossaryEntry(src="星見学園", dst="星见学园", info="地名")],
        ],
        max_entries=10,
    )
    assert merged == [
        GlossaryEntry(src="美咲", dst="美咲", info="人名"),
        GlossaryEntry(src="アルト", dst="阿尔托", info="人名"),
        GlossaryEntry(src="星見学園", dst="星见学园", info="地名"),
    ]

    fake_bin = tmp_path / "llama-server.exe"
    fake_model = tmp_path / "qwen.gguf"
    fake_bin.write_bytes(b"stub")
    fake_model.write_bytes(b"stub")

    class _DummyStderr:
        def read(self) -> str:
            return ""

        def close(self) -> None:
            return None

    popen_calls = 0

    class _DummyProc:
        def __init__(self, *args, **kwargs) -> None:
            nonlocal popen_calls
            popen_calls += 1
            self.pid = 54321
            self.returncode = 0
            self.stderr = _DummyStderr()

        def poll(self):
            return None

        def terminate(self) -> None:
            return None

        def wait(self, timeout: float = 5.0) -> int:
            return 0

        def kill(self) -> None:
            return None

    req_count = 0
    seen_max_tokens: list[int] = []

    def _fake_request(
        self, client, transcript, source_lang, target_lang, bilingual_draft=None, max_tokens=1024
    ):
        nonlocal req_count
        req_count += 1
        seen_max_tokens.append(max_tokens)
        return (
            f'{{"entries":[{{"src":"美咲","dst":"美咲","info":"人名"}},'
            f'{{"src":"キャラ{req_count}","dst":"角色{req_count}","info":"人名"}}]}}'
        )

    monkeypatch.setattr("app.glossary_extractor.subprocess.Popen", _DummyProc)
    monkeypatch.setattr(
        "app.glossary_extractor.get_gpu_info",
        lambda: {"vram_total_mb": 16376, "vram_used_mb": 11700},
    )
    monkeypatch.setattr(LlamaCppGlossaryExtractor, "_wait_until_ready", lambda self, c, p: None)
    monkeypatch.setattr(LlamaCppGlossaryExtractor, "_request_completion", _fake_request)
    monkeypatch.setattr(
        "app.glossary_extractor.translate_transcript_with_sakura",
        lambda **kwargs: "[Page 1]\n美咲和阿尔托。",
    )

    extractor = LlamaCppGlossaryExtractor(
        model_path=str(fake_model),
        llama_server_bin=str(fake_bin),
        llm_base_url="http://127.0.0.1:8080/v1",
        llm_model="sakura-14b",
        aba_enabled=True,
    )
    res = extractor.extract(pages, mode="aba")
    assert popen_calls == 1  # Single Qwen3.5-9B startup reused across all 8 batches
    assert req_count == 8
    assert all(768 <= t <= 2048 for t in seen_max_tokens)
    assert len(res) == 9  # 美咲 + キャラ1..8
    assert extractor.last_mode == "aba"
