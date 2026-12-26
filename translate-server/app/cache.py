"""Persistent disk cache with LRU eviction and .notext sentinel support."""

from __future__ import annotations

import hashlib
import json
import os
import threading
import uuid
from dataclasses import dataclass
from pathlib import Path

from app.engines.base import normalize_output_format

_IMAGE_EXTS = {".webp", ".png", ".jpg"}
_NOTEXT_EXT = ".notext"
_META_EXT = ".meta"
_ENTRY_EXTS = _IMAGE_EXTS | {_NOTEXT_EXT}


def compute_profile_hash(
    engine: str,
    source_lang: str,
    target_lang: str,
    output_format: str,
    max_side: int,
    webp_quality: int,
    glossary_version: str = "none",
) -> str:
    """Compute a deterministic hash for translation/encoding parameters."""
    canonical_fmt, _, _ = normalize_output_format(output_format)
    payload = json.dumps(
        {
            "engine": engine,
            "source_lang": source_lang,
            "target_lang": target_lang,
            "output_format": canonical_fmt,
            "max_side": int(max_side),
            "webp_quality": int(webp_quality),
            "glossary_version": glossary_version or "none",
        },
        sort_keys=True,
        separators=(",", ":"),
    ).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()[:16]


def compute_cache_key(image_bytes: bytes, profile_hash: str) -> str:
    """Compute a filesystem-safe cache key from image SHA-256 and profile hash."""
    image_hash = hashlib.sha256(image_bytes).hexdigest()
    return f"{image_hash}_{profile_hash}"


@dataclass(frozen=True)
class CacheEntry:
    """Represents a cached translation result or zero-text sentinel."""

    is_notext: bool
    image_bytes: bytes | None
    content_type: str
    text_regions: int


class TranslationCache:
    """Thread-safe persistent disk cache with mtime/atime-based LRU eviction."""

    def __init__(self, cache_dir: str | Path, max_mb: int = 2048) -> None:
        self._dir = Path(cache_dir)
        self._dir.mkdir(parents=True, exist_ok=True)
        self._max_bytes = max(1, int(max_mb)) * 1024 * 1024
        self._lock = threading.RLock()

    @property
    def cache_dir(self) -> Path:
        return self._dir

    def _entry_path(self, key: str, ext: str) -> Path:
        return self._dir / f"{key}{ext}"

    def _meta_path(self, key: str) -> Path:
        return self._dir / f"{key}{_META_EXT}"

    def _atomic_write(self, path: Path, data: bytes) -> None:
        tmp = self._dir / f".{path.name}.{uuid.uuid4().hex}.tmp"
        try:
            with open(tmp, "wb") as f:
                f.write(data)
                f.flush()
            os.replace(tmp, path)
        except Exception:
            if tmp.exists():
                try:
                    tmp.unlink()
                except OSError:
                    pass
            raise

    def _touch(self, path: Path) -> None:
        try:
            os.utime(path, None)
        except OSError:
            pass

    def _remove_entry_files(self, path: Path) -> None:
        stem = path.stem
        try:
            path.unlink(missing_ok=True)
        except OSError:
            pass
        if path.suffix in _IMAGE_EXTS:
            meta = self._dir / f"{stem}{_META_EXT}"
            try:
                meta.unlink(missing_ok=True)
            except OSError:
                pass

    def _read_text_regions(self, key: str) -> int:
        meta = self._meta_path(key)
        if not meta.exists():
            return 1
        try:
            data = json.loads(meta.read_text(encoding="utf-8"))
            val = int(data.get("text_regions", 1))
            return max(0, val)
        except (OSError, ValueError, TypeError, json.JSONDecodeError):
            return 1

    def get(self, key: str, output_format: str = "webp") -> CacheEntry | None:
        """Retrieve a cached entry by key and update its LRU timestamp."""
        _, mime_type, ext = normalize_output_format(output_format)
        with self._lock:
            notext_path = self._entry_path(key, _NOTEXT_EXT)
            if notext_path.is_file():
                self._touch(notext_path)
                return CacheEntry(
                    is_notext=True,
                    image_bytes=None,
                    content_type="",
                    text_regions=0,
                )

            img_path = self._entry_path(key, ext)
            if img_path.is_file():
                try:
                    data = img_path.read_bytes()
                except OSError:
                    return None
                self._touch(img_path)
                meta_path = self._meta_path(key)
                if meta_path.is_file():
                    self._touch(meta_path)
                text_regions = self._read_text_regions(key)
                return CacheEntry(
                    is_notext=False,
                    image_bytes=data,
                    content_type=mime_type,
                    text_regions=text_regions,
                )
            return None

    def put_image(
        self,
        key: str,
        image_bytes: bytes,
        output_format: str = "webp",
        text_regions: int = 1,
    ) -> None:
        """Persist translated image bytes and evict oldest entries if over budget."""
        _, _, ext = normalize_output_format(output_format)
        with self._lock:
            # Remove stale .notext sentinel if overwriting with translated image.
            notext_path = self._entry_path(key, _NOTEXT_EXT)
            notext_path.unlink(missing_ok=True)

            img_path = self._entry_path(key, ext)
            self._atomic_write(img_path, image_bytes)
            meta_bytes = json.dumps(
                {"text_regions": int(text_regions)},
                separators=(",", ":"),
            ).encode("utf-8")
            self._atomic_write(self._meta_path(key), meta_bytes)
            self._touch(img_path)
            self._evict_if_needed(protected_stem=key)

    def put_notext(self, key: str) -> None:
        """Persist a .notext sentinel file for zero-text pages."""
        with self._lock:
            # Remove any stale image files for this key.
            for ext in _IMAGE_EXTS:
                self._entry_path(key, ext).unlink(missing_ok=True)
            self._meta_path(key).unlink(missing_ok=True)

            notext_path = self._entry_path(key, _NOTEXT_EXT)
            self._atomic_write(notext_path, b"0")
            self._touch(notext_path)
            self._evict_if_needed(protected_stem=key)

    def _evict_if_needed(self, protected_stem: str | None = None) -> None:
        entries: list[tuple[float, int, Path]] = []
        total = 0
        for p in self._dir.iterdir():
            if not p.is_file():
                continue
            try:
                st = p.stat()
            except OSError:
                continue
            total += st.st_size
            if p.suffix in _ENTRY_EXTS:
                lru_ts = max(st.st_mtime, st.st_atime)
                entries.append((lru_ts, st.st_size, p))

        if total <= self._max_bytes:
            return

        # Oldest first.
        entries.sort(key=lambda item: item[0])
        for _, size, path in entries:
            if total <= self._max_bytes:
                break
            if protected_stem is not None and path.stem == protected_stem:
                continue
            meta_size = 0
            if path.suffix in _IMAGE_EXTS:
                meta = self._dir / f"{path.stem}{_META_EXT}"
                try:
                    if meta.is_file():
                        meta_size = meta.stat().st_size
                except OSError:
                    meta_size = 0
            self._remove_entry_files(path)
            total -= size + meta_size

    def count(self) -> int:
        """Return number of logical cache entries (images + .notext sentinels)."""
        with self._lock:
            if not self._dir.exists():
                return 0
            return sum(
                1
                for p in self._dir.iterdir()
                if p.is_file() and p.suffix in _ENTRY_EXTS
            )

    def total_bytes(self) -> int:
        """Return total size in bytes of all files stored in cache_dir."""
        with self._lock:
            if not self._dir.exists():
                return 0
            total = 0
            for p in self._dir.iterdir():
                if not p.is_file():
                    continue
                try:
                    total += p.stat().st_size
                except OSError:
                    continue
            return total

    def clear(self) -> None:
        """Remove all cache entries and metadata files."""
        with self._lock:
            if not self._dir.exists():
                return
            for p in self._dir.iterdir():
                if p.is_file() and (
                    p.suffix in _ENTRY_EXTS
                    or p.suffix == _META_EXT
                    or p.name.endswith(".tmp")
                ):
                    try:
                        p.unlink(missing_ok=True)
                    except OSError:
                        pass
