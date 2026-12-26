"""Pillow-based mock translation engine for offline testing and verification."""

from __future__ import annotations

import io
import time

from PIL import Image, ImageDraw, ImageFont, ImageStat

from app.engines.base import EngineResult, TranslationEngine, encode_pil_image


class MockTranslationEngine(TranslationEngine):
    """Lightweight CPU engine that exercises caching, 204, overlays, and lifecycle."""

    def __init__(self, latency_ms: int = 0) -> None:
        self._latency_ms = max(0, int(latency_ms))
        self._loaded = False
        self.call_count = 0
        self.last_glossary_text = ""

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
        self.call_count += 1
        self._loaded = True
        self.last_glossary_text = glossary_text

        if self._latency_ms > 0:
            time.sleep(self._latency_ms / 1000.0)

        with Image.open(io.BytesIO(image_bytes)) as src:
            rgb = src.convert("RGB")

        # Treat solid/near-uniform images as having zero text regions (HTTP 204).
        stat = ImageStat.Stat(rgb)
        if max(stat.stddev) < 1.5:
            return EngineResult(image_bytes=None, text_regions=0)

        # Downscale first so badge text remains legible at the output resolution.
        w, h = rgb.size
        if max_side > 0 and max(w, h) > max_side:
            scale = max_side / float(max(w, h))
            new_size = (max(1, int(round(w * scale))), max(1, int(round(h * scale))))
            rgb = rgb.resize(new_size, Image.Resampling.LANCZOS)

        out_w, out_h = rgb.size
        rgba = rgb.convert("RGBA")
        overlay = Image.new("RGBA", rgba.size, (0, 0, 0, 0))
        draw = ImageDraw.Draw(overlay)

        label = f"[MOCK {source_lang.upper()}->{target_lang.upper()}] {out_w}x{out_h}"
        font = ImageFont.load_default()
        bbox = draw.textbbox((0, 0), label, font=font)
        text_w = bbox[2] - bbox[0]
        text_h = bbox[3] - bbox[1]

        pad_x = max(8, min(16, out_w // 40))
        pad_y = max(6, min(12, out_h // 50))
        margin = max(6, min(16, min(out_w, out_h) // 30))
        box_x0 = margin
        box_y0 = margin
        box_x1 = min(out_w - margin, box_x0 + text_w + pad_x * 2)
        box_y1 = min(out_h - margin, box_y0 + text_h + pad_y * 2)

        if box_x1 > box_x0 and box_y1 > box_y0:
            draw.rounded_rectangle(
                [box_x0, box_y0, box_x1, box_y1],
                radius=6,
                fill=(18, 24, 38, 190),
                outline=(96, 165, 250, 220),
                width=2,
            )
            draw.text(
                (box_x0 + pad_x, box_y0 + pad_y),
                label,
                fill=(248, 250, 252, 255),
                font=font,
            )

        composited = Image.alpha_composite(rgba, overlay)
        encoded = encode_pil_image(
            composited,
            output_format=output_format,
            max_side=max_side,
            webp_quality=webp_quality,
        )
        return EngineResult(image_bytes=encoded, text_regions=3)

    def extract_texts(self, image_bytes: bytes, max_side: int = 2048) -> list[str]:
        with Image.open(io.BytesIO(image_bytes)) as src:
            rgb = src.convert("RGB")
        stat = ImageStat.Stat(rgb)
        if max(stat.stddev) < 1.5:
            return []
        return ["わたりん、おはよう", "ゆき姉も行くの？", "春さんに聞いてみよう"]

    def unload(self) -> None:
        self._loaded = False
