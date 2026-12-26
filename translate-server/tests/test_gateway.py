"""Comprehensive pytest suite for the EH Translate GPU gateway server."""

from __future__ import annotations

import asyncio
import io
import threading
import time
from pathlib import Path

import httpx
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw

from app.config import Settings
from app.engines.base import EngineResult, TranslationEngine
from app.glossary_store import GlossaryEntry
from app.main import create_app
from app.scheduler import GpuScheduler, QueueFullError


def _make_text_image_bytes(width: int = 320, height: int = 240, seed: int = 0) -> bytes:
    """Create a non-uniform RGB PNG image that triggers mock translation."""
    img = Image.new("RGB", (width, height), (245, 245, 240))
    draw = ImageDraw.Draw(img)
    draw.rectangle([20, 20, width - 20, height - 20], outline=(30, 30, 40), width=4)
    draw.ellipse([50, 50, 170, 170], fill=(40, 100 + (seed % 100), 190))
    draw.rectangle([180, 90, width - 40, height - 50], fill=(200, 60, 80))
    draw.text((60, 30), f"TEST PAGE {seed}", fill=(10, 10, 10))
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def _make_blank_image_bytes(width: int = 200, height: int = 200, color=(255, 255, 255)) -> bytes:
    """Create a solid-color uniform image representing a pure/blank page (204)."""
    img = Image.new("RGB", (width, height), color)
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def _make_settings(tmp_path: Path, **overrides) -> Settings:
    defaults = {
        "engine": "mock",
        "cache_dir": str(tmp_path / "cache"),
        "cache_max_mb": 64,
        "idle_unload_sec": 60.0,
        "max_queue": 8,
        "max_image_mb": 5,
        "token": "",
        "webp_quality": 85,
        "mock_latency_ms": 0,
    }
    defaults.update(overrides)
    return Settings(**defaults)


class RecordingEngine(TranslationEngine):
    """Test engine recording execution order, call count, and unload events."""

    def __init__(self, delay_sec: float = 0.0) -> None:
        self._delay_sec = delay_sec
        self._loaded = False
        self._lock = threading.Lock()
        self.order: list[str] = []
        self.call_count = 0
        self.unload_count = 0
        self.first_started = threading.Event()
        self.release_first = threading.Event()
        self.hold_first = False

    @property
    def name(self) -> str:
        return "mock"

    @property
    def is_loaded(self) -> bool:
        return self._loaded

    def translate(
        self,
        image_bytes: bytes,
        source_lang: str,
        target_lang: str,
        max_side: int,
        output_format: str,
        webp_quality: int,
        glossary_text: str = "",
    ) -> EngineResult:
        tag = source_lang
        with self._lock:
            self.call_count += 1
            idx = self.call_count
            self._loaded = True
            self.order.append(tag)

        if idx == 1 and self.hold_first:
            self.first_started.set()
            self.release_first.wait(timeout=5.0)
        elif self._delay_sec > 0:
            time.sleep(self._delay_sec)

        return EngineResult(image_bytes=b"RIFFmockwebp", text_regions=2)

    def unload(self) -> None:
        with self._lock:
            self._loaded = False
            self.unload_count += 1


class StubOcrEngine(TranslationEngine):
    """Test engine returning deterministic OCR lines per image."""

    def __init__(self) -> None:
        self._loaded = True
        self.calls = 0

    @property
    def name(self) -> str:
        return "mock"

    @property
    def is_loaded(self) -> bool:
        return self._loaded

    def translate(
        self,
        image_bytes: bytes,
        source_lang: str,
        target_lang: str,
        max_side: int,
        output_format: str,
        webp_quality: int,
        glossary_text: str = "",
    ) -> EngineResult:
        return EngineResult(image_bytes=b"RIFFmockwebp", text_regions=1)

    def extract_texts(self, image_bytes: bytes, max_side: int = 2048) -> list[str]:
        self.calls += 1
        return [f"line-{self.calls}"]

    def unload(self) -> None:
        self._loaded = False


class RecordingGlossaryExtractor:
    """Test glossary extractor recording received page texts."""

    def __init__(self) -> None:
        self.last_page_texts: list[list[str]] = []
        self.last_mode = "aba"
        self.last_draft_ms = 12
        self.last_align_ms = 34
        self.last_ngl = 16

    def extract(
        self,
        page_texts: list[list[str]],
        source_lang: str = "ja",
        target_lang: str = "zh-CN",
        mode: str | None = None,
    ) -> list[GlossaryEntry]:
        self.last_page_texts = [list(p) for p in page_texts]
        if mode:
            self.last_mode = mode
        return [GlossaryEntry(src="テスト", dst="测试", info=f"{len(page_texts)} pages")]


def test_health_schema(tmp_path: Path) -> None:
    app = create_app(settings=_make_settings(tmp_path))
    with TestClient(app) as client:
        resp = client.get("/v1/health")
        assert resp.status_code == 200
        body = resp.json()
        expected_keys = {
            "status",
            "engine",
            "model_loaded",
            "gpu_name",
            "vram_used_mb",
            "vram_total_mb",
            "queue_depth",
            "cache_entries",
        }
        assert expected_keys.issubset(body.keys())
        assert body["status"] == "ok"
        assert body["engine"] == "mock"
        assert isinstance(body["model_loaded"], bool)
        assert body["queue_depth"] == 0
        assert body["cache_entries"] == 0


def test_bearer_auth(tmp_path: Path) -> None:
    app = create_app(settings=_make_settings(tmp_path, token="secret-token-123"))
    img_bytes = _make_text_image_bytes()
    with TestClient(app) as client:
        assert client.get("/v1/health").status_code == 401
        assert (
            client.get("/v1/health", headers={"Authorization": "Bearer wrong"}).status_code == 401
        )
        assert (
            client.post(
                "/v1/translate/page",
                files={"image": ("page.png", img_bytes, "image/png")},
            ).status_code
            == 401
        )

        auth_headers = {"Authorization": "Bearer secret-token-123"}
        assert client.get("/v1/health", headers=auth_headers).status_code == 200
        ok = client.post(
            "/v1/translate/page",
            headers=auth_headers,
            files={"image": ("page.png", img_bytes, "image/png")},
        )
        assert ok.status_code == 200


def test_translate_webp_cache_miss_then_hit(tmp_path: Path) -> None:
    app = create_app(settings=_make_settings(tmp_path))
    img_bytes = _make_text_image_bytes(400, 300, seed=7)
    with TestClient(app) as client:
        r1 = client.post(
            "/v1/translate/page",
            files={"image": ("page.png", img_bytes, "image/png")},
            data={"source_lang": "ja", "target_lang": "zh-CN", "output_format": "webp"},
        )
        assert r1.status_code == 200
        assert r1.headers["content-type"] == "image/webp"
        assert r1.headers["x-cache"] == "MISS"
        assert int(r1.headers["x-elapsed-ms"]) >= 0
        assert int(r1.headers["x-text-regions"]) > 0
        assert r1.content[:4] == b"RIFF"

        # Verify output is valid WebP image.
        with Image.open(io.BytesIO(r1.content)) as out_img:
            assert out_img.format == "WEBP"
            assert out_img.size == (400, 300)

        r2 = client.post(
            "/v1/translate/page",
            files={"image": ("page.png", img_bytes, "image/png")},
            data={"source_lang": "ja", "target_lang": "zh-CN", "output_format": "webp"},
        )
        assert r2.status_code == 200
        assert r2.headers["x-cache"] == "HIT"
        assert r2.headers["x-text-regions"] == r1.headers["x-text-regions"]
        assert r2.content == r1.content

        health = client.get("/v1/health").json()
        assert health["cache_entries"] == 1


def test_bypass_cache_forces_miss(tmp_path: Path) -> None:
    engine = RecordingEngine()
    app = create_app(settings=_make_settings(tmp_path), engine=engine)
    img_bytes = _make_text_image_bytes(seed=42)
    with TestClient(app) as client:
        r1 = client.post(
            "/v1/translate/page",
            files={"image": ("page.png", img_bytes, "image/png")},
        )
        assert r1.status_code == 200
        assert r1.headers["x-cache"] == "MISS"
        assert engine.call_count == 1

        r2 = client.post(
            "/v1/translate/page",
            files={"image": ("page.png", img_bytes, "image/png")},
        )
        assert r2.status_code == 200
        assert r2.headers["x-cache"] == "HIT"
        assert engine.call_count == 1

        r3 = client.post(
            "/v1/translate/page",
            files={"image": ("page.png", img_bytes, "image/png")},
            data={"bypass_cache": "true"},
        )
        assert r3.status_code == 200
        assert r3.headers["x-cache"] == "MISS"
        assert engine.call_count == 2


def test_blank_image_returns_204_and_caches_notext(tmp_path: Path) -> None:
    app = create_app(settings=_make_settings(tmp_path))
    blank = _make_blank_image_bytes()
    with TestClient(app) as client:
        r1 = client.post(
            "/v1/translate/page",
            files={"image": ("blank.png", blank, "image/png")},
        )
        assert r1.status_code == 204
        assert r1.content == b""
        assert r1.headers["x-cache"] == "MISS"
        assert r1.headers["x-text-regions"] == "0"
        assert int(r1.headers["x-elapsed-ms"]) >= 0

        r2 = client.post(
            "/v1/translate/page",
            files={"image": ("blank.png", blank, "image/png")},
        )
        assert r2.status_code == 204
        assert r2.content == b""
        assert r2.headers["x-cache"] == "HIT"
        assert r2.headers["x-text-regions"] == "0"

        health = client.get("/v1/health").json()
        assert health["cache_entries"] == 1
        assert list((tmp_path / "cache").glob("*.notext"))


def test_priority_ordering_p0_before_p1() -> None:
    async def run() -> None:
        engine = RecordingEngine(delay_sec=0.02)
        engine.hold_first = True
        scheduler = GpuScheduler(engine=engine, max_queue=8, idle_unload_sec=0)
        await scheduler.start()
        try:
            blocker = asyncio.create_task(
                scheduler.submit("blocker", b"0", priority=1, source_lang="blocker")
            )
            while not engine.first_started.is_set():
                await asyncio.sleep(0.01)

            p1_a = asyncio.create_task(
                scheduler.submit("p1_a", b"1", priority=1, source_lang="p1_a")
            )
            p1_b = asyncio.create_task(
                scheduler.submit("p1_b", b"2", priority=1, source_lang="p1_b")
            )
            p0_high = asyncio.create_task(
                scheduler.submit("p0_high", b"3", priority=0, source_lang="p0_high")
            )
            await asyncio.sleep(0.02)
            engine.release_first.set()

            await asyncio.gather(blocker, p1_a, p1_b, p0_high)
            assert engine.order == ["blocker", "p0_high", "p1_a", "p1_b"]
        finally:
            await scheduler.stop()

    asyncio.run(run())


def test_queue_overflow_evicts_oldest_p1() -> None:
    async def run() -> None:
        engine = RecordingEngine(delay_sec=0.01)
        engine.hold_first = True
        scheduler = GpuScheduler(engine=engine, max_queue=2, idle_unload_sec=0)
        await scheduler.start()
        try:
            blocker = asyncio.create_task(
                scheduler.submit("blocker", b"0", priority=1, source_lang="blocker")
            )
            while not engine.first_started.is_set():
                await asyncio.sleep(0.01)

            p1_old = asyncio.create_task(
                scheduler.submit("p1_old", b"1", priority=1, source_lang="p1_old")
            )
            p1_new = asyncio.create_task(
                scheduler.submit("p1_new", b"2", priority=1, source_lang="p1_new")
            )
            await asyncio.sleep(0.02)

            # Queue is now full (2 pending P1 tasks); incoming P0 must evict p1_old.
            p0_new = asyncio.create_task(
                scheduler.submit("p0_new", b"3", priority=0, source_lang="p0_new")
            )
            await asyncio.sleep(0.02)
            engine.release_first.set()

            evicted_error = None
            try:
                await p1_old
            except QueueFullError as exc:
                evicted_error = exc
            assert evicted_error is not None

            await asyncio.gather(blocker, p1_new, p0_new)
            assert engine.order == ["blocker", "p0_new", "p1_new"]
        finally:
            await scheduler.stop()

    asyncio.run(run())


def test_queue_overflow_http_503(tmp_path: Path) -> None:
    async def run() -> None:
        engine = RecordingEngine(delay_sec=0.02)
        engine.hold_first = True
        app = create_app(settings=_make_settings(tmp_path, max_queue=1), engine=engine)
        async with app.router.lifespan_context(app):
            transport = httpx.ASGITransport(app=app)
            async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
                img0 = _make_text_image_bytes(seed=1)
                img1 = _make_text_image_bytes(seed=2)
                img2 = _make_text_image_bytes(seed=3)

                t0 = asyncio.create_task(
                    client.post(
                        "/v1/translate/page",
                        files={"image": ("0.png", img0, "image/png")},
                        data={"priority": "0"},
                    )
                )
                while not engine.first_started.is_set():
                    await asyncio.sleep(0.01)

                t1 = asyncio.create_task(
                    client.post(
                        "/v1/translate/page",
                        files={"image": ("1.png", img1, "image/png")},
                        data={"priority": "0"},
                    )
                )
                await asyncio.sleep(0.02)

                # Queue is full with a P0 task -> incoming request must get 503.
                r2 = await client.post(
                    "/v1/translate/page",
                    files={"image": ("2.png", img2, "image/png")},
                    data={"priority": "0"},
                )
                assert r2.status_code == 503

                engine.release_first.set()
                r0, r1 = await asyncio.gather(t0, t1)
                assert r0.status_code == 200
                assert r1.status_code == 200

    asyncio.run(run())


def test_singleflight_deduplication(tmp_path: Path) -> None:
    async def run() -> None:
        engine = RecordingEngine(delay_sec=0.1)
        app = create_app(settings=_make_settings(tmp_path), engine=engine)
        async with app.router.lifespan_context(app):
            transport = httpx.ASGITransport(app=app)
            async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
                img = _make_text_image_bytes(seed=99)

                async def send_one(prio: str) -> httpx.Response:
                    return await client.post(
                        "/v1/translate/page",
                        files={"image": ("dup.png", img, "image/png")},
                        data={"priority": prio},
                    )

                responses = await asyncio.gather(send_one("1"), send_one("0"), send_one("1"))
                assert all(r.status_code == 200 for r in responses)
                assert engine.call_count == 1

    asyncio.run(run())


def test_idle_unload_calls_engine_unload() -> None:
    async def run() -> None:
        engine = RecordingEngine(delay_sec=0.0)
        scheduler = GpuScheduler(engine=engine, max_queue=4, idle_unload_sec=0.15)
        await scheduler.start()
        try:
            await scheduler.submit("k1", b"img", priority=0)
            assert engine.is_loaded is True
            assert engine.unload_count == 0

            await asyncio.sleep(0.45)
            assert engine.is_loaded is False
            assert engine.unload_count >= 1
        finally:
            await scheduler.stop()

    asyncio.run(run())


def test_oversized_image_returns_413(tmp_path: Path) -> None:
    app = create_app(settings=_make_settings(tmp_path, max_image_mb=1))
    oversized = b"\x00" * (1024 * 1024 + 1024)
    with TestClient(app) as client:
        resp = client.post(
            "/v1/translate/page",
            files={"image": ("huge.bin", oversized, "application/octet-stream")},
        )
        assert resp.status_code == 413


def test_dashboard_html_status_and_clear(tmp_path: Path) -> None:
    app = create_app(settings=_make_settings(tmp_path))
    img = _make_text_image_bytes(seed=42)
    with TestClient(app) as client:
        html_resp = client.get("/")
        assert html_resp.status_code == 200
        assert "EhTranslate" in html_resp.text

        tr = client.post(
            "/v1/translate/page",
            files={"image": ("p1.png", img, "image/png")},
            data={"gallery_id": "eh-dash-test"},
        )
        assert tr.status_code == 200

        st = client.get("/v1/dashboard/status")
        assert st.status_code == 200
        body = st.json()
        assert body["status"] == "ok"
        assert body["stats"]["total_pages_translated"] == 1
        assert len(body["history"]) >= 1
        assert isinstance(body["lan_urls"], list)

        clr = client.post("/v1/dashboard/clear")
        assert clr.status_code == 200
        assert clr.json() == {"ok": True}
        st2 = client.get("/v1/dashboard/status").json()
        assert st2["history"] == []


def test_glossary_ocr_batch_and_finalize_flow(tmp_path: Path) -> None:
    engine = StubOcrEngine()
    extractor = RecordingGlossaryExtractor()
    app = create_app(
        settings=_make_settings(tmp_path, token="tok"),
        engine=engine,
        glossary_extractor=extractor,
    )
    img1 = _make_text_image_bytes(seed=1)
    img2 = _make_text_image_bytes(seed=2)
    img3 = _make_text_image_bytes(seed=3)
    headers = {"Authorization": "Bearer tok"}
    with TestClient(app) as client:
        assert client.post("/v1/glossary/finalize", data={"gallery_id": "g1"}).status_code == 401
        assert (
            client.post("/v1/glossary/ocr_batch", files={"images": ("1.png", img1, "image/png")}, data={"gallery_id": "g1"}).status_code
            == 401
        )

        # Finalize without session -> 404
        missing = client.post("/v1/glossary/finalize", headers=headers, data={"gallery_id": "g1"})
        assert missing.status_code == 404

        b1 = client.post(
            "/v1/glossary/ocr_batch",
            headers=headers,
            files=[
                ("images", ("1.png", img1, "image/png")),
                ("images", ("2.png", img2, "image/png")),
            ],
            data={"gallery_id": "g1", "reset": "true", "total_pages": "3"},
        )
        assert b1.status_code == 200
        j1 = b1.json()
        assert j1["batch_pages"] == 2
        assert j1["accumulated_pages"] == 2
        assert j1["batch_lines"] == 2

        b2 = client.post(
            "/v1/glossary/ocr_batch",
            headers=headers,
            files=[("images", ("3.png", img3, "image/png"))],
            data={"gallery_id": "g1", "reset": "false", "total_pages": "3"},
        )
        assert b2.status_code == 200
        j2 = b2.json()
        assert j2["batch_pages"] == 1
        assert j2["accumulated_pages"] == 3

        fin = client.post(
            "/v1/glossary/finalize",
            headers=headers,
            data={"gallery_id": "g1", "mode": "aba"},
        )
        assert fin.status_code == 200
        fj = fin.json()
        assert fj["gallery_id"] == "g1"
        assert fj["pages_scanned"] == 3
        assert fj["entries_count"] == 1
        assert extractor.last_page_texts == [["line-1"], ["line-2"], ["line-3"]]

        # Session should be cleared after finalize
        fin2 = client.post("/v1/glossary/finalize", headers=headers, data={"gallery_id": "g1"})
        assert fin2.status_code == 404


def test_glossary_ocr_batch_reset_clears_previous_pages(tmp_path: Path) -> None:
    engine = StubOcrEngine()
    extractor = RecordingGlossaryExtractor()
    app = create_app(
        settings=_make_settings(tmp_path),
        engine=engine,
        glossary_extractor=extractor,
    )
    img = _make_text_image_bytes(seed=5)
    with TestClient(app) as client:
        r1 = client.post(
            "/v1/glossary/ocr_batch",
            files=[("images", ("1.png", img, "image/png"))],
            data={"gallery_id": "g2", "reset": "true"},
        )
        assert r1.status_code == 200
        assert r1.json()["accumulated_pages"] == 1

        r2 = client.post(
            "/v1/glossary/ocr_batch",
            files=[("images", ("2.png", img, "image/png"))],
            data={"gallery_id": "g2", "reset": "true"},
        )
        assert r2.status_code == 200
        assert r2.json()["accumulated_pages"] == 1

        fin = client.post("/v1/glossary/finalize", data={"gallery_id": "g2"})
        assert fin.status_code == 200
        assert fin.json()["pages_scanned"] == 1
        assert extractor.last_page_texts == [["line-2"]]
