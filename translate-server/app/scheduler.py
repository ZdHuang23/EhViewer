"""Single-GPU priority queue scheduler with SingleFlight dedup and idle unload."""

from __future__ import annotations

import asyncio
import logging
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from typing import Callable, TypeVar

from app.engines.base import EngineResult, TranslationEngine

T = TypeVar("T")

logger = logging.getLogger(__name__)


class QueueFullError(RuntimeError):
    """Raised when a translation request cannot be queued or is evicted."""


@dataclass
class _TaskItem:
    cache_key: str
    priority: int
    seq: int
    image_bytes: bytes
    source_lang: str
    target_lang: str
    max_side: int
    output_format: str
    webp_quality: int
    future: asyncio.Future[EngineResult] = field(repr=False)
    glossary_text: str = ""


class GpuScheduler:
    """Serializes GPU inference with P0/P1 priority, eviction, dedup, and idle unload."""

    def __init__(
        self,
        engine: TranslationEngine,
        max_queue: int = 8,
        idle_unload_sec: float = 600.0,
    ) -> None:
        self._engine = engine
        self._max_queue = max(1, int(max_queue))
        self._idle_unload_sec = max(0.0, float(idle_unload_sec))
        self._executor = ThreadPoolExecutor(
            max_workers=1,
            thread_name_prefix="eh-gpu-worker",
        )
        self._pending: list[_TaskItem] = []
        self._inflight: dict[str, _TaskItem] = {}
        self._current_task: _TaskItem | None = None
        self._seq = 0
        self._wake = asyncio.Event()
        self._stop_event = asyncio.Event()
        self._worker_task: asyncio.Task[None] | None = None
        self._watchdog_task: asyncio.Task[None] | None = None
        self._last_activity = time.monotonic()
        self._gpu_lock = asyncio.Lock()
        self._unloading = False
        self._started = False

    @property
    def queue_depth(self) -> int:
        """Number of tasks waiting in the pending priority queue."""
        return len(self._pending)

    @property
    def inflight_count(self) -> int:
        """Total number of deduplicated in-flight keys (pending + running)."""
        return len(self._inflight)

    async def start(self) -> None:
        if self._started:
            return
        self._started = True
        self._stop_event.clear()
        self._last_activity = time.monotonic()
        self._worker_task = asyncio.create_task(self._worker_loop(), name="gpu-scheduler-worker")
        if self._idle_unload_sec > 0:
            self._watchdog_task = asyncio.create_task(
                self._idle_watchdog_loop(), name="gpu-scheduler-watchdog"
            )

    async def stop(self) -> None:
        if not self._started:
            return
        self._started = False
        self._stop_event.set()
        self._wake.set()

        while self._pending:
            item = self._pending.pop(0)
            self._inflight.pop(item.cache_key, None)
            if not item.future.done():
                item.future.set_exception(QueueFullError("Server is shutting down."))

        if self._watchdog_task is not None:
            self._watchdog_task.cancel()
            try:
                await self._watchdog_task
            except asyncio.CancelledError:
                pass
            self._watchdog_task = None

        if self._worker_task is not None:
            try:
                await self._worker_task
            except asyncio.CancelledError:
                pass
            self._worker_task = None

        self._executor.shutdown(wait=True, cancel_futures=False)

    def _pop_next(self) -> _TaskItem | None:
        if not self._pending:
            return None
        best_idx = 0
        best = self._pending[0]
        for idx in range(1, len(self._pending)):
            candidate = self._pending[idx]
            if (candidate.priority, candidate.seq) < (best.priority, best.seq):
                best = candidate
                best_idx = idx
        return self._pending.pop(best_idx)

    def _evict_oldest_prefetch(self) -> bool:
        evict_idx: int | None = None
        evict_seq: int | None = None
        for idx, item in enumerate(self._pending):
            if item.priority >= 1:
                if evict_seq is None or item.seq < evict_seq:
                    evict_seq = item.seq
                    evict_idx = idx
        if evict_idx is None:
            return False
        evicted = self._pending.pop(evict_idx)
        self._inflight.pop(evicted.cache_key, None)
        if not evicted.future.done():
            evicted.future.set_exception(
                QueueFullError("Queue full: oldest prefetch task evicted.")
            )
        logger.warning(
            "Evicted queued prefetch task key=%s seq=%d to make room.",
            evicted.cache_key[:16],
            evicted.seq,
        )
        return True

    async def submit(
        self,
        cache_key: str,
        image_bytes: bytes,
        priority: int = 0,
        source_lang: str = "ja",
        target_lang: str = "zh-CN",
        max_side: int = 2048,
        output_format: str = "webp",
        webp_quality: int = 88,
        glossary_text: str = "",
    ) -> EngineResult:
        """Enqueue a translation task with SingleFlight deduplication."""
        if not self._started or self._stop_event.is_set():
            raise QueueFullError("Scheduler is not running.")

        norm_priority = 0 if priority <= 0 else 1

        existing = self._inflight.get(cache_key)
        if existing is not None:
            if norm_priority < existing.priority:
                existing.priority = norm_priority
            return await asyncio.shield(existing.future)

        if len(self._pending) >= self._max_queue:
            if not self._evict_oldest_prefetch():
                raise QueueFullError("Translation queue is full.")

        loop = asyncio.get_running_loop()
        self._seq += 1
        item = _TaskItem(
            cache_key=cache_key,
            priority=norm_priority,
            seq=self._seq,
            image_bytes=image_bytes,
            source_lang=source_lang,
            target_lang=target_lang,
            max_side=max_side,
            output_format=output_format,
            webp_quality=webp_quality,
            glossary_text=glossary_text,
            future=loop.create_future(),
        )
        self._pending.append(item)
        self._inflight[cache_key] = item
        self._wake.set()
        return await asyncio.shield(item.future)

    async def run_exclusive(self, fn: Callable[[], T]) -> T:
        """Run a callable exclusively on the GPU worker without racing page translations."""
        if not self._started or self._stop_event.is_set():
            raise QueueFullError("Scheduler is not running.")
        loop = asyncio.get_running_loop()
        async with self._gpu_lock:
            try:
                return await loop.run_in_executor(self._executor, fn)
            finally:
                self._last_activity = time.monotonic()

    async def _worker_loop(self) -> None:
        loop = asyncio.get_running_loop()
        while True:
            item = self._pop_next()
            if item is None:
                if self._stop_event.is_set():
                    return
                self._wake.clear()
                # Re-check after clearing to avoid missed wakeups.
                if self._pending or self._stop_event.is_set():
                    continue
                await self._wake.wait()
                continue

            self._current_task = item
            try:
                async with self._gpu_lock:
                    result = await loop.run_in_executor(
                        self._executor,
                        self._engine.translate,
                        item.image_bytes,
                        item.source_lang,
                        item.target_lang,
                        item.max_side,
                        item.output_format,
                        item.webp_quality,
                        item.glossary_text,
                    )
                if not item.future.done():
                    item.future.set_result(result)
            except Exception as exc:
                if not item.future.done():
                    item.future.set_exception(exc)
            finally:
                self._current_task = None
                self._inflight.pop(item.cache_key, None)
                self._last_activity = time.monotonic()

    async def _idle_watchdog_loop(self) -> None:
        loop = asyncio.get_running_loop()
        poll_sec = min(1.0, max(0.02, self._idle_unload_sec / 4.0))
        while not self._stop_event.is_set():
            await asyncio.sleep(poll_sec)
            if self._stop_event.is_set():
                break
            if (
                not self._unloading
                and not self._gpu_lock.locked()
                and self._engine.is_loaded
                and self._current_task is None
                and not self._pending
                and (time.monotonic() - self._last_activity) >= self._idle_unload_sec
            ):
                self._unloading = True
                try:
                    async with self._gpu_lock:
                        await loop.run_in_executor(self._executor, self._engine.unload)
                        self._last_activity = time.monotonic()
                except Exception:
                    logger.exception("Idle engine unload failed")
                finally:
                    self._unloading = False
