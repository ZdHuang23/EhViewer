"""FastAPI entrypoint for the EhViewer GPU translation gateway server."""

from __future__ import annotations

import hmac
import logging
import os
import signal
import threading
import time
from contextlib import asynccontextmanager
from dataclasses import dataclass
from typing import Any, AsyncIterator

from fastapi import Depends, FastAPI, File, Form, Header, HTTPException, Request, UploadFile, status
from fastapi.responses import HTMLResponse, Response

from app.cache import TranslationCache, compute_cache_key, compute_profile_hash
from app.config import Settings
from app.dashboard import DASHBOARD_HTML, DashboardTracker, check_llm_ready, get_lan_urls
from app.engines.base import (
    EngineUnavailableError,
    TranslationEngine,
    normalize_output_format,
)
from app.engines.mit_engine import MangaImageTranslatorEngine
from app.engines.mock_engine import MockTranslationEngine
from app.glossary_extractor import GlossaryExtractor, LlamaCppGlossaryExtractor
from app.glossary_store import (
    GalleryGlossary,
    GlossaryEntry,
    GlossaryStore,
    GlossaryUpdateRequest,
    format_sakura_dict,
)
from app.scheduler import GpuScheduler, QueueFullError

logger = logging.getLogger(__name__)

_GLOSSARY_SESSION_TTL_SEC = 1800.0
_GLOSSARY_OCR_BATCH_MAX_IMAGES = 50


@dataclass
class _GlossarySession:
    gallery_id: str
    page_texts: list[list[str]]
    total_pages: int
    updated_at: float


def _build_engine(settings: Settings) -> TranslationEngine:
    if settings.engine == "mock":
        return MockTranslationEngine(latency_ms=settings.mock_latency_ms)
    if settings.engine == "mit":
        return MangaImageTranslatorEngine(
            mit_config=settings.mit_config,
            llm_base_url=settings.llm_base_url,
            llm_model=settings.llm_model,
            sakura_version=settings.sakura_version,
            sakura_dict=settings.sakura_dict,
            inpaint_size=settings.inpaint_size,
            font_path=settings.font_path,
            preserve_small_kana=settings.preserve_small_kana,
            postprocess_text=settings.postprocess_text,
        )
    raise ValueError(f"Unsupported engine: {settings.engine}")


def _parse_bool(raw: str) -> bool:
    return raw.strip().lower() in {"true", "1", "yes", "on"}


def _build_glossary_extractor(settings: Settings) -> GlossaryExtractor:
    return LlamaCppGlossaryExtractor(
        model_path=settings.glossary_model_path,
        port=settings.glossary_llm_port,
        reasoning_budget=settings.glossary_reasoning_budget,
        llm_base_url=settings.llm_base_url,
        llm_model=settings.llm_model,
        aba_enabled=settings.glossary_aba_enabled,
        draft_pages_per_chunk=settings.glossary_draft_pages_per_chunk,
    )


def create_app(
    settings: Settings | None = None,
    engine: TranslationEngine | None = None,
    glossary_extractor: GlossaryExtractor | None = None,
) -> FastAPI:
    """Create and configure a FastAPI application instance."""
    cfg = settings if settings is not None else Settings()

    @asynccontextmanager
    async def lifespan(app_instance: FastAPI) -> AsyncIterator[None]:
        cache = TranslationCache(cfg.cache_dir, max_mb=cfg.cache_max_mb)
        glossary_store = GlossaryStore(cfg.glossary_dir)
        active_engine = engine if engine is not None else _build_engine(cfg)
        active_extractor = (
            glossary_extractor
            if glossary_extractor is not None
            else _build_glossary_extractor(cfg)
        )
        dashboard = DashboardTracker()
        dashboard.attach_logger("app")
        scheduler = GpuScheduler(
            engine=active_engine,
            max_queue=cfg.max_queue,
            idle_unload_sec=cfg.idle_unload_sec,
        )
        app_instance.state.settings = cfg
        app_instance.state.cache = cache
        app_instance.state.glossary_store = glossary_store
        app_instance.state.glossary_extractor = active_extractor
        app_instance.state.glossary_sessions = {}
        app_instance.state.glossary_sessions_lock = threading.Lock()
        app_instance.state.dashboard = dashboard
        app_instance.state.engine = active_engine
        app_instance.state.scheduler = scheduler
        await scheduler.start()
        try:
            yield
        finally:
            await scheduler.stop()
            dashboard.detach_logger("app")

    app_instance = FastAPI(
        title="EH Translate Server",
        version="0.1.0",
        lifespan=lifespan,
    )

    def verify_auth(
        request: Request,
        authorization: str | None = Header(default=None),
    ) -> None:
        expected = request.app.state.settings.token
        if not expected:
            return
        if not authorization:
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED,
                detail="Missing Authorization header",
                headers={"WWW-Authenticate": "Bearer"},
            )
        scheme, _, token = authorization.partition(" ")
        if scheme.lower() != "bearer" or not token or not hmac.compare_digest(token, expected):
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED,
                detail="Invalid Bearer token",
                headers={"WWW-Authenticate": "Bearer"},
            )

    @app_instance.get("/", response_class=HTMLResponse)
    async def dashboard_home() -> HTMLResponse:
        return HTMLResponse(content=DASHBOARD_HTML)

    @app_instance.get("/v1/dashboard/status")
    async def dashboard_status(request: Request) -> dict[str, Any]:
        active_cfg: Settings = request.app.state.settings
        active_engine: TranslationEngine = request.app.state.engine
        scheduler: GpuScheduler = request.app.state.scheduler
        cache: TranslationCache = request.app.state.cache
        dashboard: DashboardTracker = request.app.state.dashboard
        gpu = active_engine.gpu_info()
        return dashboard.snapshot(
            engine_name=active_engine.name,
            model_loaded=bool(active_engine.is_loaded),
            gpu=gpu,
            queue_depth=scheduler.queue_depth,
            cache_entries=cache.count(),
            lan_urls=get_lan_urls(active_cfg.port),
            llm_ready=check_llm_ready(active_cfg.llm_base_url) if active_cfg.engine == "mit" else True,
            llm_model=active_cfg.llm_model,
        )

    @app_instance.post("/v1/dashboard/unload")
    async def dashboard_unload(request: Request) -> dict[str, Any]:
        active_engine: TranslationEngine = request.app.state.engine
        scheduler: GpuScheduler = request.app.state.scheduler
        await scheduler.run_exclusive(active_engine.unload)
        return {"ok": True, "model_loaded": bool(active_engine.is_loaded)}

    @app_instance.post("/v1/dashboard/clear")
    async def dashboard_clear(request: Request) -> dict[str, Any]:
        dashboard: DashboardTracker = request.app.state.dashboard
        dashboard.clear_history()
        return {"ok": True}

    @app_instance.post("/v1/dashboard/shutdown")
    async def dashboard_shutdown(request: Request) -> dict[str, Any]:
        active_engine: TranslationEngine = request.app.state.engine
        scheduler: GpuScheduler = request.app.state.scheduler
        dashboard: DashboardTracker = request.app.state.dashboard
        dashboard.append_log("Shutdown requested from WebUI; unloading engine and exiting cleanly...")
        try:
            await scheduler.run_exclusive(active_engine.unload)
        except Exception as exc:
            logger.warning("Engine unload during shutdown failed: %s", exc)

        def _terminate() -> None:
            try:
                os.kill(os.getpid(), signal.SIGTERM)
            except Exception:
                os._exit(0)

        threading.Timer(0.25, _terminate).start()
        return {"ok": True, "message": "Shutting down gracefully"}

    @app_instance.get("/v1/health", dependencies=[Depends(verify_auth)])
    async def health(request: Request) -> dict[str, Any]:
        active_engine: TranslationEngine = request.app.state.engine
        scheduler: GpuScheduler = request.app.state.scheduler
        dashboard: DashboardTracker = request.app.state.dashboard
        cache: TranslationCache = request.app.state.cache
        gpu = active_engine.gpu_info()
        return {
            "status": "ok",
            "engine": active_engine.name,
            "model_loaded": bool(active_engine.is_loaded),
            "gpu_name": str(gpu.get("gpu_name", "unavailable")),
            "vram_used_mb": int(gpu.get("vram_used_mb", 0)),
            "vram_total_mb": int(gpu.get("vram_total_mb", 0)),
            "queue_depth": scheduler.queue_depth,
            "cache_entries": cache.count(),
        }

    @app_instance.post("/v1/translate/page", dependencies=[Depends(verify_auth)])
    async def translate_page(
        request: Request,
        image: UploadFile = File(...),
        priority: int = Form(0),
        source_lang: str = Form("ja"),
        target_lang: str = Form("zh-CN"),
        output_format: str = Form("webp"),
        max_side: int = Form(2048),
        bypass_cache: str = Form("false"),
        gallery_id: str = Form(""),
    ) -> Response:
        started = time.perf_counter()
        active_cfg: Settings = request.app.state.settings
        cache: TranslationCache = request.app.state.cache
        glossary_store: GlossaryStore = request.app.state.glossary_store
        active_engine: TranslationEngine = request.app.state.engine
        scheduler: GpuScheduler = request.app.state.scheduler
        dashboard: DashboardTracker = request.app.state.dashboard

        try:
            canonical_fmt, mime_type, _ = normalize_output_format(output_format)
        except ValueError as exc:
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc)) from exc

        if max_side < 1:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="max_side must be >= 1",
            )

        max_bytes = active_cfg.max_image_mb * 1024 * 1024
        image_bytes = await image.read(max_bytes + 1)
        if len(image_bytes) > max_bytes:
            raise HTTPException(
                status_code=413,
                detail=f"Image exceeds max size of {active_cfg.max_image_mb} MB",
            )
        if not image_bytes:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="Uploaded image is empty",
            )

        clean_gallery_id = gallery_id.strip()
        gallery_glossary: GalleryGlossary | None = None
        glossary_version = "none"
        if clean_gallery_id:
            gallery_glossary = glossary_store.get(clean_gallery_id)
            glossary_version = gallery_glossary.version
        glossary_text = format_sakura_dict(active_cfg.sakura_dict, gallery_glossary)

        bypass = _parse_bool(bypass_cache)
        profile_hash = compute_profile_hash(
            engine=active_engine.name,
            source_lang=source_lang,
            target_lang=target_lang,
            output_format=canonical_fmt,
            max_side=max_side,
            webp_quality=active_cfg.webp_quality,
            glossary_version=glossary_version,
        )
        cache_key = compute_cache_key(image_bytes, profile_hash)

        if not bypass:
            cached = cache.get(cache_key, output_format=canonical_fmt)
            if cached is not None:
                elapsed_ms = int((time.perf_counter() - started) * 1000)
                if cached.is_notext:
                    dashboard.record_event(
                        kind="page",
                        gallery_id=clean_gallery_id,
                        detail="无字页 (缓存)",
                        status="notext",
                        elapsed_ms=elapsed_ms,
                        cache="HIT",
                    )
                    return Response(
                        status_code=status.HTTP_204_NO_CONTENT,
                        headers={
                            "X-Cache": "HIT",
                            "X-Elapsed-Ms": str(elapsed_ms),
                            "X-Text-Regions": "0",
                            "X-Glossary-Version": glossary_version,
                        },
                    )
                dashboard.record_event(
                    kind="page",
                    gallery_id=clean_gallery_id,
                    detail=f"缓存命中 ({cached.text_regions} 处)",
                    status="ok",
                    elapsed_ms=elapsed_ms,
                    cache="HIT",
                    regions=cached.text_regions,
                )
                return Response(
                    content=cached.image_bytes or b"",
                    status_code=status.HTTP_200_OK,
                    media_type=cached.content_type or mime_type,
                    headers={
                        "X-Cache": "HIT",
                        "X-Elapsed-Ms": str(elapsed_ms),
                        "X-Text-Regions": str(cached.text_regions),
                        "X-Glossary-Version": glossary_version,
                    },
                )

        dashboard.start_task(
            kind="page",
            gallery_id=clean_gallery_id,
            stage="正在检测与翻译…",
            current=0,
            total=1,
        )
        try:
            result = await scheduler.submit(
                cache_key=cache_key,
                image_bytes=image_bytes,
                priority=priority,
                source_lang=source_lang,
                target_lang=target_lang,
                max_side=max_side,
                output_format=canonical_fmt,
                webp_quality=active_cfg.webp_quality,
                glossary_text=glossary_text,
            )
        except QueueFullError as exc:
            dashboard.finish_task(
                kind="page",
                gallery_id=clean_gallery_id,
                detail="队列已满",
                status="error",
                elapsed_ms=int((time.perf_counter() - started) * 1000),
            )
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(exc),
            ) from exc
        except EngineUnavailableError as exc:
            dashboard.finish_task(
                kind="page",
                gallery_id=clean_gallery_id,
                detail="引擎不可用",
                status="error",
                elapsed_ms=int((time.perf_counter() - started) * 1000),
            )
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(exc),
            ) from exc
        except Exception as exc:
            dashboard.finish_task(
                kind="page",
                gallery_id=clean_gallery_id,
                detail=f"失败: {str(exc)[:30]}",
                status="error",
                elapsed_ms=int((time.perf_counter() - started) * 1000),
            )
            logger.exception("Unhandled translation failure")
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=f"Backend failure: {exc}",
            ) from exc

        elapsed_ms = int((time.perf_counter() - started) * 1000)
        if result.text_regions == 0 or result.image_bytes is None:
            cache.put_notext(cache_key)
            dashboard.finish_task(
                kind="page",
                gallery_id=clean_gallery_id,
                detail="无字页",
                status="notext",
                elapsed_ms=elapsed_ms,
                cache="MISS",
            )
            return Response(
                status_code=status.HTTP_204_NO_CONTENT,
                headers={
                    "X-Cache": "MISS",
                    "X-Elapsed-Ms": str(elapsed_ms),
                    "X-Text-Regions": "0",
                    "X-Glossary-Version": glossary_version,
                },
            )

        cache.put_image(
            cache_key,
            result.image_bytes,
            output_format=canonical_fmt,
            text_regions=result.text_regions,
        )
        dashboard.finish_task(
            kind="page",
            gallery_id=clean_gallery_id,
            detail=f"已译 ({result.text_regions} 处)",
            status="ok",
            elapsed_ms=elapsed_ms,
            cache="MISS",
            regions=result.text_regions,
        )
        return Response(
            content=result.image_bytes,
            status_code=status.HTTP_200_OK,
            media_type=mime_type,
            headers={
                "X-Cache": "MISS",
                "X-Elapsed-Ms": str(elapsed_ms),
                "X-Text-Regions": str(result.text_regions),
                "X-Glossary-Version": glossary_version,
            },
        )

    def _prune_glossary_sessions(ttl_sec: float = _GLOSSARY_SESSION_TTL_SEC) -> None:
        sessions: dict[str, _GlossarySession] = app_instance.state.glossary_sessions
        lock: threading.Lock = app_instance.state.glossary_sessions_lock
        cutoff = time.monotonic() - ttl_sec
        with lock:
            expired = [gid for gid, sess in sessions.items() if sess.updated_at < cutoff]
            for gid in expired:
                sessions.pop(gid, None)

    def _run_glossary_llm_and_save(
        *,
        clean_gallery_id: str,
        page_texts: list[list[str]],
        source_lang: str,
        target_lang: str,
        normalized_mode: str,
        active_cfg: Settings,
        active_engine: TranslationEngine,
        extractor: GlossaryExtractor,
        glossary_store: GlossaryStore,
        dashboard: DashboardTracker,
    ) -> GalleryGlossary:
        gpu_before = active_engine.gpu_info()
        total_vram = int(gpu_before.get("vram_total_mb", 0))
        used_vram = int(gpu_before.get("vram_used_mb", 0))
        free_vram = max(0, total_vram - used_vram) if total_vram > 0 else 0

        if total_vram > 0 and free_vram < active_cfg.glossary_min_free_vram_gpu_mb:
            logger.info(
                "Free VRAM (%d MiB) < threshold (%d MiB); unloading vision engine before glossary LLM.",
                free_vram,
                active_cfg.glossary_min_free_vram_gpu_mb,
            )
            active_engine.unload()

        llm_started = time.perf_counter()
        dashboard.update_task(
            stage="LLM A→B→A 术语对齐中…",
            current=len(page_texts),
            total=len(page_texts),
        )
        entries = extractor.extract(
            page_texts,
            source_lang=source_lang,
            target_lang=target_lang,
            mode=normalized_mode or None,
        )
        llm_ms = int((time.perf_counter() - llm_started) * 1000)
        logger.info(
            "GLOSSARY_LLM_DONE gallery=%s mode=%s entries=%d llm_ms=%d draft_ms=%d align_ms=%d ngl=%s",
            clean_gallery_id,
            getattr(extractor, "last_mode", normalized_mode or "ba"),
            len(entries),
            llm_ms,
            int(getattr(extractor, "last_draft_ms", 0)),
            int(getattr(extractor, "last_align_ms", 0)),
            getattr(extractor, "last_ngl", None),
        )
        return glossary_store.save(
            clean_gallery_id,
            entries=entries,
            pages_scanned=len(page_texts),
        )

    @app_instance.post("/v1/glossary/ocr_batch", dependencies=[Depends(verify_auth)])
    async def glossary_ocr_batch(
        request: Request,
        gallery_id: str = Form(...),
        images: list[UploadFile] = File(...),
        reset: str = Form("false"),
        total_pages: int = Form(0),
    ) -> dict[str, Any]:
        started = time.perf_counter()
        active_cfg: Settings = request.app.state.settings
        active_engine: TranslationEngine = request.app.state.engine
        scheduler: GpuScheduler = request.app.state.scheduler
        dashboard: DashboardTracker = request.app.state.dashboard
        sessions: dict[str, _GlossarySession] = request.app.state.glossary_sessions
        sessions_lock: threading.Lock = request.app.state.glossary_sessions_lock

        clean_gallery_id = gallery_id.strip()
        if not clean_gallery_id:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="gallery_id must not be empty",
            )
        if not images or len(images) > _GLOSSARY_OCR_BATCH_MAX_IMAGES:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail=f"images must contain between 1 and {_GLOSSARY_OCR_BATCH_MAX_IMAGES} files",
            )

        max_bytes = active_cfg.max_image_mb * 1024 * 1024
        batch_images: list[bytes] = []
        for upload in images:
            data = await upload.read(max_bytes + 1)
            if len(data) > max_bytes:
                raise HTTPException(
                    status_code=413,
                    detail=f"Image exceeds max size of {active_cfg.max_image_mb} MB",
                )
            if not data:
                raise HTTPException(
                    status_code=status.HTTP_400_BAD_REQUEST,
                    detail=f"Uploaded image '{upload.filename or ''}' is empty",
                )
            batch_images.append(data)

        do_reset = _parse_bool(reset)
        max_pages_cap = active_cfg.glossary_max_pages

        def _run_ocr_batch() -> tuple[int, int, int]:
            _prune_glossary_sessions()
            with sessions_lock:
                session = sessions.get(clean_gallery_id)
                is_new = do_reset or session is None
                if is_new:
                    expected_total = max(total_pages, len(batch_images))
                    if max_pages_cap > 0:
                        expected_total = min(expected_total, max_pages_cap)
                    session = _GlossarySession(
                        gallery_id=clean_gallery_id,
                        page_texts=[],
                        total_pages=expected_total,
                        updated_at=time.monotonic(),
                    )
                    sessions[clean_gallery_id] = session
                elif total_pages > session.total_pages:
                    session.total_pages = min(total_pages, max_pages_cap) if max_pages_cap > 0 else total_pages

                existing_count = len(session.page_texts)
                remaining = max(0, max_pages_cap - existing_count) if max_pages_cap > 0 else len(batch_images)
                to_process = batch_images[:remaining]
                expected_total = max(session.total_pages, existing_count + len(to_process))
                session.total_pages = expected_total
                session.updated_at = time.monotonic()

            if is_new or existing_count == 0:
                dashboard.start_task(
                    kind="glossary",
                    gallery_id=clean_gallery_id,
                    stage=f"OCR 扫描中 ({existing_count}/{expected_total})",
                    current=existing_count,
                    total=expected_total,
                )

            batch_texts: list[list[str]] = []
            for offset, img_bytes in enumerate(to_process, start=1):
                lines = active_engine.extract_texts(img_bytes, max_side=2048)
                batch_texts.append(lines)
                done = existing_count + offset
                dashboard.update_task(
                    stage=f"OCR 扫描中 ({done}/{expected_total})",
                    current=done,
                    total=expected_total,
                )
                logger.info(
                    "GLOSSARY_OCR_BATCH gallery=%s page=%d/%d regions=%d",
                    clean_gallery_id,
                    done,
                    expected_total,
                    len(lines),
                )

            with sessions_lock:
                session = sessions.get(clean_gallery_id)
                if session is None:
                    session = _GlossarySession(
                        gallery_id=clean_gallery_id,
                        page_texts=[],
                        total_pages=expected_total,
                        updated_at=time.monotonic(),
                    )
                    sessions[clean_gallery_id] = session
                session.page_texts.extend(batch_texts)
                session.updated_at = time.monotonic()
                accumulated_pages = len(session.page_texts)

            batch_lines = sum(len(lines) for lines in batch_texts)
            return len(batch_texts), accumulated_pages, batch_lines

        try:
            batch_pages, accumulated_pages, batch_lines = await scheduler.run_exclusive(_run_ocr_batch)
        except QueueFullError as exc:
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(exc),
            ) from exc
        except EngineUnavailableError as exc:
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(exc),
            ) from exc
        except Exception as exc:
            logger.exception("Unhandled glossary OCR batch failure")
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=f"Glossary OCR batch failed: {exc}",
            ) from exc

        elapsed_ms = int((time.perf_counter() - started) * 1000)
        return {
            "gallery_id": clean_gallery_id,
            "batch_pages": batch_pages,
            "accumulated_pages": accumulated_pages,
            "batch_lines": batch_lines,
            "elapsed_ms": elapsed_ms,
        }

    @app_instance.post("/v1/glossary/finalize", dependencies=[Depends(verify_auth)])
    async def glossary_finalize(
        request: Request,
        gallery_id: str = Form(...),
        source_lang: str = Form("ja"),
        target_lang: str = Form("zh-CN"),
        overwrite: str = Form("true"),
        mode: str = Form(""),
    ) -> dict[str, Any]:
        started = time.perf_counter()
        active_cfg: Settings = request.app.state.settings
        glossary_store: GlossaryStore = request.app.state.glossary_store
        active_engine: TranslationEngine = request.app.state.engine
        extractor: GlossaryExtractor = request.app.state.glossary_extractor
        scheduler: GpuScheduler = request.app.state.scheduler
        dashboard: DashboardTracker = request.app.state.dashboard
        sessions: dict[str, _GlossarySession] = request.app.state.glossary_sessions
        sessions_lock: threading.Lock = request.app.state.glossary_sessions_lock

        clean_gallery_id = gallery_id.strip()
        if not clean_gallery_id:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="gallery_id must not be empty",
            )
        normalized_mode = mode.strip().lower()
        if normalized_mode and normalized_mode not in {"aba", "ba"}:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="mode must be 'aba', 'ba', or empty",
            )

        _prune_glossary_sessions()
        do_overwrite = _parse_bool(overwrite)
        if not do_overwrite:
            existing = glossary_store.get(clean_gallery_id)
            if existing.entries:
                with sessions_lock:
                    sessions.pop(clean_gallery_id, None)
                elapsed_ms = int((time.perf_counter() - started) * 1000)
                return {
                    "gallery_id": existing.gallery_id,
                    "version": existing.version,
                    "pages_scanned": existing.pages_scanned,
                    "entries_count": len(existing.entries),
                    "elapsed_ms": elapsed_ms,
                    "entries": [entry.to_dict() for entry in existing.entries],
                }

        with sessions_lock:
            session = sessions.pop(clean_gallery_id, None)
        if session is None or not session.page_texts:
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail=f"No OCR session found for gallery_id '{clean_gallery_id}'",
            )

        page_texts = session.page_texts

        def _run_finalize() -> GalleryGlossary:
            return _run_glossary_llm_and_save(
                clean_gallery_id=clean_gallery_id,
                page_texts=page_texts,
                source_lang=source_lang,
                target_lang=target_lang,
                normalized_mode=normalized_mode,
                active_cfg=active_cfg,
                active_engine=active_engine,
                extractor=extractor,
                glossary_store=glossary_store,
                dashboard=dashboard,
            )

        try:
            saved = await scheduler.run_exclusive(_run_finalize)
        except QueueFullError as exc:
            dashboard.finish_task(
                kind="glossary",
                gallery_id=clean_gallery_id,
                detail="队列已满",
                status="error",
                elapsed_ms=int((time.perf_counter() - started) * 1000),
            )
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(exc),
            ) from exc
        except EngineUnavailableError as exc:
            dashboard.finish_task(
                kind="glossary",
                gallery_id=clean_gallery_id,
                detail="引擎不可用",
                status="error",
                elapsed_ms=int((time.perf_counter() - started) * 1000),
            )
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(exc),
            ) from exc
        except Exception as exc:
            dashboard.finish_task(
                kind="glossary",
                gallery_id=clean_gallery_id,
                detail=f"失败: {str(exc)[:30]}",
                status="error",
                elapsed_ms=int((time.perf_counter() - started) * 1000),
            )
            logger.exception("Unhandled glossary finalize failure")
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=f"Glossary finalize failed: {exc}",
            ) from exc

        elapsed_ms = int((time.perf_counter() - started) * 1000)
        dashboard.finish_task(
            kind="glossary",
            gallery_id=clean_gallery_id,
            detail=f"统一 {len(saved.entries)} 条 ({saved.pages_scanned} 页)",
            status="ok",
            elapsed_ms=elapsed_ms,
        )
        return {
            "gallery_id": saved.gallery_id,
            "version": saved.version,
            "pages_scanned": saved.pages_scanned,
            "entries_count": len(saved.entries),
            "elapsed_ms": elapsed_ms,
            "mode": str(getattr(extractor, "last_mode", normalized_mode or "ba")),
            "draft_ms": int(getattr(extractor, "last_draft_ms", 0)),
            "align_ms": int(getattr(extractor, "last_align_ms", 0)),
            "ngl": getattr(extractor, "last_ngl", None),
            "entries": [entry.to_dict() for entry in saved.entries],
        }

    @app_instance.post("/v1/glossary/build", dependencies=[Depends(verify_auth)])
    async def build_glossary(
        request: Request,
        gallery_id: str = Form(...),
        images: list[UploadFile] = File(...),
        source_lang: str = Form("ja"),
        target_lang: str = Form("zh-CN"),
        max_pages: int = Form(25),
        overwrite: str = Form("true"),
        mode: str = Form(""),
    ) -> dict[str, Any]:
        started = time.perf_counter()
        active_cfg: Settings = request.app.state.settings
        glossary_store: GlossaryStore = request.app.state.glossary_store
        active_engine: TranslationEngine = request.app.state.engine
        extractor: GlossaryExtractor = request.app.state.glossary_extractor
        scheduler: GpuScheduler = request.app.state.scheduler
        dashboard: DashboardTracker = request.app.state.dashboard

        clean_gallery_id = gallery_id.strip()
        if not clean_gallery_id:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="gallery_id must not be empty",
            )
        if not images or len(images) > 300:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="images must contain between 1 and 300 files",
            )
        if max_pages < 1:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="max_pages must be >= 1",
            )
        normalized_mode = mode.strip().lower()
        if normalized_mode and normalized_mode not in {"aba", "ba"}:
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST,
                detail="mode must be 'aba', 'ba', or empty",
            )

        do_overwrite = _parse_bool(overwrite)
        if not do_overwrite:
            existing = glossary_store.get(clean_gallery_id)
            if existing.entries:
                elapsed_ms = int((time.perf_counter() - started) * 1000)
                return {
                    "gallery_id": existing.gallery_id,
                    "version": existing.version,
                    "pages_scanned": existing.pages_scanned,
                    "entries_count": len(existing.entries),
                    "elapsed_ms": elapsed_ms,
                    "entries": [entry.to_dict() for entry in existing.entries],
                }

        page_limit = min(len(images), max_pages, active_cfg.glossary_max_pages)
        max_bytes = active_cfg.max_image_mb * 1024 * 1024
        selected_images: list[bytes] = []
        for upload in images[:page_limit]:
            data = await upload.read(max_bytes + 1)
            if len(data) > max_bytes:
                raise HTTPException(
                    status_code=413,
                    detail=f"Image exceeds max size of {active_cfg.max_image_mb} MB",
                )
            if not data:
                raise HTTPException(
                    status_code=status.HTTP_400_BAD_REQUEST,
                    detail=f"Uploaded image '{upload.filename or ''}' is empty",
                )
            selected_images.append(data)

        def _run_build() -> GalleryGlossary:
            ocr_started = time.perf_counter()
            dashboard.start_task(
                kind="glossary",
                gallery_id=clean_gallery_id,
                stage="OCR 扫描中…",
                current=0,
                total=len(selected_images),
            )
            page_texts: list[list[str]] = []
            for idx, img_bytes in enumerate(selected_images, start=1):
                lines = active_engine.extract_texts(img_bytes, max_side=2048)
                page_texts.append(lines)
                dashboard.update_task(
                    stage=f"OCR 扫描中 ({idx}/{len(selected_images)})",
                    current=idx,
                    total=len(selected_images),
                )
                logger.info(
                    "GLOSSARY_OCR gallery=%s page=%d/%d regions=%d",
                    clean_gallery_id,
                    idx,
                    len(selected_images),
                    len(lines),
                )
            ocr_ms = int((time.perf_counter() - ocr_started) * 1000)
            total_lines = sum(len(lines) for lines in page_texts)

            gpu_before = active_engine.gpu_info()
            total_vram = int(gpu_before.get("vram_total_mb", 0))
            used_vram = int(gpu_before.get("vram_used_mb", 0))
            free_vram = max(0, total_vram - used_vram) if total_vram > 0 else 0
            logger.info(
                "GLOSSARY_OCR_DONE gallery=%s pages=%d lines=%d ocr_ms=%d vram_used=%d vram_free=%d",
                clean_gallery_id,
                len(selected_images),
                total_lines,
                ocr_ms,
                used_vram,
                free_vram,
            )

            return _run_glossary_llm_and_save(
                clean_gallery_id=clean_gallery_id,
                page_texts=page_texts,
                source_lang=source_lang,
                target_lang=target_lang,
                normalized_mode=normalized_mode,
                active_cfg=active_cfg,
                active_engine=active_engine,
                extractor=extractor,
                glossary_store=glossary_store,
                dashboard=dashboard,
            )

        try:
            saved = await scheduler.run_exclusive(_run_build)
        except QueueFullError as exc:
            dashboard.finish_task(
                kind="glossary",
                gallery_id=clean_gallery_id,
                detail="队列已满",
                status="error",
                elapsed_ms=int((time.perf_counter() - started) * 1000),
            )
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(exc),
            ) from exc
        except EngineUnavailableError as exc:
            dashboard.finish_task(
                kind="glossary",
                gallery_id=clean_gallery_id,
                detail="引擎不可用",
                status="error",
                elapsed_ms=int((time.perf_counter() - started) * 1000),
            )
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=str(exc),
            ) from exc
        except Exception as exc:
            dashboard.finish_task(
                kind="glossary",
                gallery_id=clean_gallery_id,
                detail=f"失败: {str(exc)[:30]}",
                status="error",
                elapsed_ms=int((time.perf_counter() - started) * 1000),
            )
            logger.exception("Unhandled glossary build failure")
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail=f"Glossary build failed: {exc}",
            ) from exc

        elapsed_ms = int((time.perf_counter() - started) * 1000)
        dashboard.finish_task(
            kind="glossary",
            gallery_id=clean_gallery_id,
            detail=f"统一 {len(saved.entries)} 条 ({saved.pages_scanned} 页)",
            status="ok",
            elapsed_ms=elapsed_ms,
        )
        return {
            "gallery_id": saved.gallery_id,
            "version": saved.version,
            "pages_scanned": saved.pages_scanned,
            "entries_count": len(saved.entries),
            "elapsed_ms": elapsed_ms,
            "mode": str(getattr(extractor, "last_mode", normalized_mode or "ba")),
            "draft_ms": int(getattr(extractor, "last_draft_ms", 0)),
            "align_ms": int(getattr(extractor, "last_align_ms", 0)),
            "ngl": getattr(extractor, "last_ngl", None),
            "entries": [entry.to_dict() for entry in saved.entries],
        }

    @app_instance.get("/v1/glossary/{gallery_id}", dependencies=[Depends(verify_auth)])
    async def get_glossary(request: Request, gallery_id: str) -> dict[str, Any]:
        glossary_store: GlossaryStore = request.app.state.glossary_store
        try:
            record = glossary_store.get(gallery_id)
        except ValueError as exc:
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc)) from exc
        return record.to_dict()

    @app_instance.put("/v1/glossary/{gallery_id}", dependencies=[Depends(verify_auth)])
    async def put_glossary(
        request: Request,
        gallery_id: str,
        payload: GlossaryUpdateRequest,
    ) -> dict[str, Any]:
        glossary_store: GlossaryStore = request.app.state.glossary_store
        try:
            existing = glossary_store.get(gallery_id)
            entries = [
                GlossaryEntry(src=item.src, dst=item.dst, info=item.info)
                for item in payload.entries
            ]
            saved = glossary_store.save(
                gallery_id,
                entries=entries,
                pages_scanned=existing.pages_scanned,
            )
        except ValueError as exc:
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc)) from exc
        return saved.to_dict()

    @app_instance.delete("/v1/glossary/{gallery_id}", dependencies=[Depends(verify_auth)])
    async def delete_glossary(request: Request, gallery_id: str) -> dict[str, Any]:
        glossary_store: GlossaryStore = request.app.state.glossary_store
        try:
            deleted = glossary_store.delete(gallery_id)
        except ValueError as exc:
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc)) from exc
        return {"deleted": deleted, "gallery_id": gallery_id.strip()}

    return app_instance


app = create_app()
