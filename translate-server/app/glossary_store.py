"""Thread-safe persistent per-gallery glossary store in Sakura v1.0 format."""

from __future__ import annotations

import hashlib
import json
import os
import re
import threading
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from pydantic import BaseModel, Field

_SAFE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,80}$")


def sanitize_gallery_id(gallery_id: str) -> str:
    """Return a filesystem-safe identifier for gallery_id, rejecting blanks."""
    raw = (gallery_id or "").strip()
    if not raw:
        raise ValueError("gallery_id must not be empty")
    if _SAFE_ID_RE.fullmatch(raw) and ".." not in raw:
        return raw
    digest = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:16]
    return f"g_{digest}"


def _clean_field(value: str) -> str:
    return " ".join((value or "").replace("\r", " ").replace("\n", " ").split()).strip()


def _is_comment_or_empty(line: str) -> bool:
    stripped = line.strip()
    return (
        not stripped
        or stripped.startswith("//")
        or stripped.startswith("\\\\")
        or stripped.startswith("#")
    )


class GlossaryEntryModel(BaseModel):
    """Pydantic schema for API glossary entries."""

    src: str = Field(..., min_length=1, max_length=64)
    dst: str = Field(..., min_length=1, max_length=64)
    info: str = Field(default="", max_length=128)


class GlossaryUpdateRequest(BaseModel):
    """Request body for PUT /v1/glossary/{gallery_id}."""

    entries: list[GlossaryEntryModel] = Field(default_factory=list)


@dataclass(frozen=True)
class GlossaryEntry:
    """A single terminology mapping entry."""

    src: str
    dst: str
    info: str = ""

    def to_dict(self) -> dict[str, str]:
        return {"src": self.src, "dst": self.dst, "info": self.info}

    def to_sakura_line(self) -> str:
        info = self.info.lstrip("#").strip()
        if info:
            return f"{self.src}->{self.dst} #{info}"
        return f"{self.src}->{self.dst}"


@dataclass(frozen=True)
class GalleryGlossary:
    """Persistent glossary record for a single gallery."""

    gallery_id: str
    version: str
    updated_at: str
    pages_scanned: int
    entries: list[GlossaryEntry]

    def to_dict(self) -> dict[str, Any]:
        return {
            "gallery_id": self.gallery_id,
            "version": self.version,
            "updated_at": self.updated_at,
            "pages_scanned": self.pages_scanned,
            "entries_count": len(self.entries),
            "entries": [entry.to_dict() for entry in self.entries],
        }


def compute_glossary_version(entries: list[GlossaryEntry]) -> str:
    """Compute a deterministic 8-char version hash for a list of entries."""
    if not entries:
        return "none"
    canonical = json.dumps(
        [e.to_dict() for e in entries],
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:8]


def _normalize_entries(entries: list[GlossaryEntry]) -> list[GlossaryEntry]:
    """Strip whitespace and deduplicate entries by src (preserving order)."""
    seen: set[str] = set()
    normalized: list[GlossaryEntry] = []
    for entry in entries:
        src = _clean_field(entry.src)
        dst = _clean_field(entry.dst)
        info = _clean_field(entry.info).lstrip("#").strip()
        if not src or not dst or src in seen:
            continue
        seen.add(src)
        normalized.append(GlossaryEntry(src=src, dst=dst, info=info))
    return normalized


def load_global_sakura_entries(global_dict_path: str) -> list[GlossaryEntry]:
    """Load standard Sakura v1.0 dict entries (`src->dst #info`) from disk."""
    raw_path = (global_dict_path or "").strip()
    if not raw_path:
        return []
    path = Path(raw_path).expanduser()
    if not path.is_file():
        return []

    entries: list[GlossaryEntry] = []
    seen: set[str] = set()
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError:
        return []

    for line in lines:
        if _is_comment_or_empty(line):
            continue
        parts = line.split("->", 1)
        if len(parts) < 2:
            continue
        src = _clean_field(parts[0])
        dst_info = parts[1].split("#", 1)
        dst = _clean_field(dst_info[0])
        info = _clean_field(dst_info[1]) if len(dst_info) > 1 else ""
        if not src or not dst or src in seen:
            continue
        seen.add(src)
        entries.append(GlossaryEntry(src=src, dst=dst, info=info))
    return entries


def format_sakura_dict(
    global_dict_path: str,
    gallery_glossary: GalleryGlossary | None,
) -> str:
    """Merge global + gallery glossaries (gallery overrides global by src)."""
    merged: dict[str, GlossaryEntry] = {}
    for entry in load_global_sakura_entries(global_dict_path):
        merged[entry.src] = entry
    if gallery_glossary is not None:
        for entry in gallery_glossary.entries:
            src = _clean_field(entry.src)
            dst = _clean_field(entry.dst)
            info = _clean_field(entry.info).lstrip("#").strip()
            if src and dst:
                merged[src] = GlossaryEntry(src=src, dst=dst, info=info)
    if not merged:
        return ""
    return "\n".join(entry.to_sakura_line() for entry in merged.values())


class GlossaryStore:
    """Thread-safe persistent JSON store for per-gallery glossaries."""

    def __init__(self, glossary_dir: str | Path) -> None:
        self._dir = Path(glossary_dir)
        self._dir.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()

    @property
    def glossary_dir(self) -> Path:
        return self._dir

    def _path_for(self, gallery_id: str) -> tuple[str, Path]:
        safe_id = sanitize_gallery_id(gallery_id)
        target = (self._dir / f"{safe_id}.json").resolve()
        root = self._dir.resolve()
        if target.parent != root:
            raise ValueError("Invalid gallery_id path resolution")
        return safe_id, target

    def _atomic_write(self, path: Path, content: bytes) -> None:
        tmp = self._dir / f".{path.name}.{uuid.uuid4().hex}.tmp"
        try:
            with open(tmp, "wb") as fh:
                fh.write(content)
                fh.flush()
            os.replace(tmp, path)
        except Exception:
            if tmp.exists():
                try:
                    tmp.unlink()
                except OSError:
                    pass
            raise

    def get(self, gallery_id: str) -> GalleryGlossary:
        """Load a gallery glossary, returning an empty version='none' record if absent."""
        safe_id, path = self._path_for(gallery_id)
        raw_id = (gallery_id or "").strip() or safe_id
        with self._lock:
            if not path.is_file():
                return GalleryGlossary(
                    gallery_id=raw_id,
                    version="none",
                    updated_at="",
                    pages_scanned=0,
                    entries=[],
                )
            try:
                payload = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError):
                return GalleryGlossary(
                    gallery_id=raw_id,
                    version="none",
                    updated_at="",
                    pages_scanned=0,
                    entries=[],
                )

        raw_entries = payload.get("entries") or []
        entries: list[GlossaryEntry] = []
        if isinstance(raw_entries, list):
            for item in raw_entries:
                if not isinstance(item, dict):
                    continue
                src = _clean_field(str(item.get("src", "")))
                dst = _clean_field(str(item.get("dst", "")))
                info = _clean_field(str(item.get("info", ""))).lstrip("#").strip()
                if src and dst:
                    entries.append(GlossaryEntry(src=src, dst=dst, info=info))
        entries = _normalize_entries(entries)
        version = compute_glossary_version(entries)
        stored_id = str(payload.get("gallery_id") or raw_id)
        updated_at = str(payload.get("updated_at") or "")
        try:
            pages_scanned = max(0, int(payload.get("pages_scanned", 0)))
        except (ValueError, TypeError):
            pages_scanned = 0
        return GalleryGlossary(
            gallery_id=stored_id,
            version=version,
            updated_at=updated_at,
            pages_scanned=pages_scanned,
            entries=entries,
        )

    def save(
        self,
        gallery_id: str,
        entries: list[GlossaryEntry],
        pages_scanned: int = 0,
    ) -> GalleryGlossary:
        """Persist a gallery glossary atomically and return the saved record."""
        _, path = self._path_for(gallery_id)
        clean_id = (gallery_id or "").strip()
        normalized = _normalize_entries(entries)
        version = compute_glossary_version(normalized)
        updated_at = datetime.now(timezone.utc).isoformat()
        record = GalleryGlossary(
            gallery_id=clean_id,
            version=version,
            updated_at=updated_at,
            pages_scanned=max(0, int(pages_scanned)),
            entries=normalized,
        )
        encoded = json.dumps(record.to_dict(), ensure_ascii=False, indent=2).encode("utf-8")
        with self._lock:
            self._dir.mkdir(parents=True, exist_ok=True)
            self._atomic_write(path, encoded)
        return record

    def delete(self, gallery_id: str) -> bool:
        """Delete a gallery glossary file if present. Returns True if deleted."""
        _, path = self._path_for(gallery_id)
        with self._lock:
            if not path.is_file():
                return False
            try:
                path.unlink()
                return True
            except OSError:
                return False

    def version_of(self, gallery_id: str) -> str:
        """Return the 8-char version hash for gallery_id, or 'none' if absent/empty."""
        if not (gallery_id or "").strip():
            return "none"
        return self.get(gallery_id).version
