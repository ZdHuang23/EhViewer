"""Base translation engine interface and shared image/GPU helpers."""

from __future__ import annotations

import io
import subprocess
from abc import ABC, abstractmethod
from dataclasses import dataclass
from typing import Any

from PIL import Image

_FORMAT_MAP: dict[str, tuple[str, str, str]] = {
    "webp": ("webp", "image/webp", ".webp"),
    "png": ("png", "image/png", ".png"),
    "jpeg": ("jpeg", "image/jpeg", ".jpg"),
    "jpg": ("jpeg", "image/jpeg", ".jpg"),
}


class EngineUnavailableError(RuntimeError):
    """Raised when a translation engine cannot run (e.g. missing GPU dependencies)."""


@dataclass(frozen=True)
class EngineResult:
    """Result returned by a translation engine."""

    image_bytes: bytes | None
    text_regions: int


def normalize_output_format(output_format: str) -> tuple[str, str, str]:
    """Return (canonical_format, mime_type, file_ext) or raise ValueError."""
    key = output_format.strip().lower()
    if key not in _FORMAT_MAP:
        raise ValueError(
            f"Unsupported output_format '{output_format}'. Expected one of: webp, png, jpeg."
        )
    return _FORMAT_MAP[key]


def encode_pil_image(
    image: Image.Image,
    output_format: str = "webp",
    max_side: int = 2048,
    webp_quality: int = 88,
) -> bytes:
    """Resize if max(w, h) > max_side and encode a PIL image to the target format."""
    canonical_fmt, _, _ = normalize_output_format(output_format)

    img = image
    w, h = img.size
    if max_side > 0 and max(w, h) > max_side:
        scale = max_side / float(max(w, h))
        new_size = (max(1, int(round(w * scale))), max(1, int(round(h * scale))))
        img = img.resize(new_size, Image.Resampling.LANCZOS)

    buf = io.BytesIO()
    if canonical_fmt == "webp":
        if img.mode not in ("RGB", "RGBA"):
            img = img.convert("RGBA" if "A" in img.mode else "RGB")
        img.save(buf, format="WEBP", quality=int(webp_quality), method=4)
    elif canonical_fmt == "png":
        if img.mode not in ("RGB", "RGBA", "L", "LA"):
            img = img.convert("RGBA" if "A" in img.mode else "RGB")
        img.save(buf, format="PNG")
    elif canonical_fmt == "jpeg":
        if img.mode != "RGB":
            img = img.convert("RGB")
        img.save(buf, format="JPEG", quality=int(webp_quality), optimize=True)
    return buf.getvalue()


def get_gpu_info() -> dict[str, Any]:
    """Query GPU name and VRAM via nvidia-smi with graceful fallback."""
    fallback = {
        "gpu_name": "unavailable",
        "vram_used_mb": 0,
        "vram_total_mb": 0,
    }
    try:
        completed = subprocess.run(
            [
                "nvidia-smi",
                "--query-gpu=name,memory.used,memory.total",
                "--format=csv,noheader,nounits",
            ],
            capture_output=True,
            text=True,
            timeout=3,
            check=False,
        )
        if completed.returncode != 0:
            return fallback
        line = completed.stdout.strip().splitlines()[0]
        parts = [p.strip() for p in line.split(",")]
        if len(parts) < 3:
            return fallback
        return {
            "gpu_name": parts[0],
            "vram_used_mb": int(float(parts[1])),
            "vram_total_mb": int(float(parts[2])),
        }
    except Exception:
        return fallback


class TranslationEngine(ABC):
    """Abstract base class for page translation backends."""

    @property
    @abstractmethod
    def name(self) -> str:
        """Short engine identifier (e.g. 'mock', 'mit')."""

    @property
    @abstractmethod
    def is_loaded(self) -> bool:
        """Whether model weights/resources are currently loaded."""

    @abstractmethod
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
        """Translate a manga/comic page image synchronously."""

    def extract_texts(
        self,
        image_bytes: bytes,
        max_side: int = 2048,
    ) -> list[str]:
        """Run fast OCR-only extraction on a page image (override in subclasses)."""
        return []

    @abstractmethod
    def unload(self) -> None:
        """Release model weights/GPU memory when idle."""

    def gpu_info(self) -> dict[str, Any]:
        """Return GPU telemetry dict for /v1/health."""
        return get_gpu_info()
