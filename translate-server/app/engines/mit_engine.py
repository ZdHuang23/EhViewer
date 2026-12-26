"""Production GPU backend integrating manga-image-translator and SakuraLLM."""

from __future__ import annotations

import asyncio
import gc
import io
import json
import logging
import os
import re
import threading
from pathlib import Path
from typing import Any

from PIL import Image

from app.engines.base import (
    EngineResult,
    EngineUnavailableError,
    TranslationEngine,
    encode_pil_image,
)
from app.engines.postprocess import postprocess_manga_translation

logger = logging.getLogger(__name__)

_PROJECT_ROOT = Path(__file__).resolve().parents[2]
_IDENTITY_SMALL_KANA = staticmethod(lambda text, ignore="": text)
_THINK_BLOCK_RE = re.compile(r"<think>.*?</think>", re.DOTALL | re.IGNORECASE)
_UNCLOSED_THINK_RE = re.compile(r"<think>.*$", re.DOTALL | re.IGNORECASE)


def _strip_thinking_tags(text: str) -> str:
    cleaned = _THINK_BLOCK_RE.sub("", text or "")
    if "<think>" in cleaned.lower():
        cleaned = _UNCLOSED_THINK_RE.sub("", cleaned)
    return cleaned.strip()

_LANG_MAP = {
    "ja": "JPN",
    "jp": "JPN",
    "jpn": "JPN",
    "zh": "CHS",
    "zh-cn": "CHS",
    "zh-hans": "CHS",
    "chs": "CHS",
    "zh-tw": "CHT",
    "zh-hant": "CHT",
    "cht": "CHT",
    "en": "ENG",
    "eng": "ENG",
    "ko": "KOR",
    "kor": "KOR",
}


def _map_lang(lang: str) -> str:
    return _LANG_MAP.get(lang.strip().lower(), lang.strip().upper())


def _resolve_sakura_dict_path(sakura_dict: str) -> str:
    """Resolve Sakura dictionary path to an absolute path independent of cwd."""
    raw = (sakura_dict or "").strip()
    if not raw:
        return ""
    candidate = Path(raw).expanduser()
    if candidate.is_absolute():
        return str(candidate.resolve())
    root_candidate = _PROJECT_ROOT / candidate
    if root_candidate.exists():
        return str(root_candidate.resolve())
    return str(root_candidate.resolve())


def _default_cjk_font_path(mit_module: Any, font_path: str = "") -> str | None:
    """Resolve a CJK font path, preferring user config, bold YaHei, then regular YaHei."""
    configured = (font_path or "").strip()
    if configured:
        cfg_path = Path(configured).expanduser()
        if cfg_path.is_file():
            return str(cfg_path.resolve())
        logger.warning("Configured font_path not found: %s; falling back to default CJK font.", cfg_path)

    candidates: list[Path] = [
        Path(r"C:\Windows\Fonts\msyhbd.ttc"),
        Path(r"C:\Windows\Fonts\msyh.ttc"),
    ]
    base_path = getattr(mit_module, "BASE_PATH", None)
    if base_path:
        candidates.append(Path(base_path) / "fonts" / "msyh.ttc")
    for candidate in candidates:
        if candidate.is_file():
            return str(candidate)
    return None


def _is_dict_comment_or_empty(line: str) -> bool:
    stripped = line.strip()
    return (
        not stripped
        or stripped.startswith("//")
        or stripped.startswith("\\\\")
        or stripped.startswith("#")
    )


def patch_sakura_dict(mit_sakura: Any) -> None:
    """Patch SakuraDict to handle comment-only/empty files without infinite recursion."""
    sakura_dict_cls = getattr(mit_sakura, "SakuraDict", None)
    if sakura_dict_cls is None or getattr(sakura_dict_cls, "_eh_dict_patched", False):
        return

    def _safe_detect_type(self: Any, dic_path: str) -> str:
        with open(dic_path, encoding="utf-8") as fh:
            lines = fh.readlines()
        active_lines = [line for line in lines if not _is_dict_comment_or_empty(line)]
        if not active_lines:
            return "empty"
        if all(("->" in line) for line in active_lines):
            return "sakura"
        if all(("\t" in line or "    " in line) for line in active_lines):
            return "galtransl"
        return "unknown"

    def _safe_load_sakura_dict(self: Any, dic_path: str) -> None:
        with open(dic_path, encoding="utf-8") as fh:
            dic_lines = fh.readlines()
        entries: list[str] = []
        for line in dic_lines:
            if _is_dict_comment_or_empty(line):
                continue
            sp = line.rstrip("\r\n").split("->", 1)
            if len(sp) < 2:
                continue
            src = sp[0].strip()
            dst_info = sp[1].split("#", 1)
            dst = dst_info[0].strip()
            info = dst_info[1].strip() if len(dst_info) > 1 else ""
            if not src or not dst:
                continue
            entries.append(f"{src}->{dst} #{info}" if info else f"{src}->{dst}")
        self.dict_str = "\n".join(entries)
        self.logger.info("Loaded Sakura dict: %s (%d entries)", os.path.basename(dic_path), len(entries))

    def _safe_load_galtransl_dic(self: Any, dic_path: str) -> None:
        with open(dic_path, encoding="utf-8") as fh:
            dic_lines = fh.readlines()
        entries: list[str] = []
        for line in dic_lines:
            if _is_dict_comment_or_empty(line):
                continue
            sp = line.replace("    ", "\t").rstrip("\r\n").split("\t")
            if len(sp) < 2:
                continue
            src = sp[0].strip()
            dst = sp[1].strip()
            info = sp[2].strip() if len(sp) > 2 else ""
            if not src or not dst:
                continue
            entries.append(f"{src}->{dst} #{info}" if info else f"{src}->{dst}")
        self.dict_str = "\n".join(entries)
        self.logger.info("Loaded Galtransl dict: %s (%d entries)", os.path.basename(dic_path), len(entries))

    def _safe_get_dict_from_file(self: Any, dic_path: str) -> str:
        dic_type = self.detect_type(dic_path)
        self.dict_str = ""
        if dic_type == "empty":
            self.logger.info("Sakura dict %s has no active entries (empty/comment-only).", dic_path)
        elif dic_type == "galtransl":
            self.load_galtransl_dic(dic_path)
        elif dic_type == "sakura":
            self.load_sakura_dict(dic_path)
        else:
            self.logger.warning("Unknown Sakura dict format: %s", dic_path)
        self._eh_dict_loaded = True
        return self.dict_str

    def _safe_get_dict_str(self: Any) -> str:
        if self.version == "0.9":
            return ""
        override = getattr(type(self), "_eh_active_dict_str", None)
        if override is not None:
            self.dict_str = override
            self._eh_dict_loaded = True
            return self.dict_str
        if getattr(self, "_eh_dict_loaded", False):
            return self.dict_str
        dict_path = getattr(self, "path", None)
        if not dict_path or not os.path.exists(dict_path):
            self._eh_dict_loaded = True
            return self.dict_str
        try:
            self.dict_str = self.get_dict_from_file(dict_path)
        except Exception as exc:
            self.logger.warning("Failed to load Sakura dict '%s': %s", dict_path, exc)
            self._eh_dict_loaded = True
            self.dict_str = ""
        return self.dict_str

    sakura_dict_cls.detect_type = _safe_detect_type
    sakura_dict_cls.load_sakura_dict = _safe_load_sakura_dict
    sakura_dict_cls.load_galtransl_dic = _safe_load_galtransl_dic
    sakura_dict_cls.get_dict_from_file = _safe_get_dict_from_file
    sakura_dict_cls.get_dict_str = _safe_get_dict_str
    sakura_dict_cls._eh_active_dict_str = None
    sakura_dict_cls._eh_dict_patched = True


def patch_mask_refinement(mask_refinement_module: Any) -> None:
    """Idempotently patch mask_refinement.dispatch to solidly fill textline polygons.

    MIT's DenseCRF2D(srgb=7) + complete_mask fragments low-contrast/greyscale text strokes
    so LaMa leaves ghost residues behind rendered Chinese text. Unioning the detected
    textline polygons into the final mask ensures clean erasure of greyscale strokes.
    """
    if getattr(mask_refinement_module, "_eh_mask_patched", False):
        return
    orig_dispatch = getattr(mask_refinement_module, "dispatch", None)
    if orig_dispatch is None:
        return

    async def _wrapped_dispatch(
        text_regions: Any,
        raw_image: Any,
        raw_mask: Any,
        *args: Any,
        **kwargs: Any,
    ) -> Any:
        final_mask = await orig_dispatch(text_regions, raw_image, raw_mask, *args, **kwargs)
        if not text_regions or final_mask is None:
            return final_mask
        try:
            import cv2  # type: ignore[import-not-found]
            import numpy as np  # type: ignore[import-not-found]

            poly_mask = np.zeros(final_mask.shape[:2], dtype=np.uint8)
            h, w = poly_mask.shape[:2]
            for region in text_regions:
                for line in getattr(region, "lines", None) or ():
                    pts = np.asarray(line, dtype=np.int32).reshape((-1, 2))
                    if pts.shape[0] < 3:
                        continue
                    pts[:, 0] = np.clip(pts[:, 0], 0, max(0, w - 1))
                    pts[:, 1] = np.clip(pts[:, 1], 0, max(0, h - 1))
                    cv2.fillPoly(poly_mask, [pts], 255)
            if np.any(poly_mask):
                kernel = np.ones((3, 3), dtype=np.uint8)
                poly_mask = cv2.dilate(poly_mask, kernel, iterations=1)
                final_mask = cv2.bitwise_or(final_mask, poly_mask)
        except Exception as exc:
            logger.debug("Solid textline mask union skipped: %s", exc)
        return final_mask

    mask_refinement_module.dispatch = _wrapped_dispatch
    mask_refinement_module._eh_mask_patched = True


def patch_sakura_translator(
    mit_sakura: Any,
    preserve_small_kana: bool = True,
    postprocess_text: bool = True,
) -> None:
    """Idempotently patch SakuraTranslator to preserve small kana and post-process outputs."""
    patch_sakura_dict(mit_sakura)
    translator_cls = getattr(mit_sakura, "SakuraTranslator", None)
    if translator_cls is None:
        return

    if not hasattr(translator_cls, "_eh_orig_enlarge_small_kana"):
        translator_cls._eh_orig_enlarge_small_kana = translator_cls.enlarge_small_kana

    if preserve_small_kana:
        translator_cls.enlarge_small_kana = _IDENTITY_SMALL_KANA
    else:
        translator_cls.enlarge_small_kana = translator_cls._eh_orig_enlarge_small_kana

    if not hasattr(translator_cls, "_eh_orig_translate"):
        orig_translate = translator_cls._translate
        translator_cls._eh_orig_translate = orig_translate

        async def _wrapped_translate(
            self: Any,
            from_lang: str,
            to_lang: str,
            queries: list[str],
        ) -> list[str]:
            orig_queries = list(queries)
            dict_obj = getattr(self, "sakura_dict", None)
            active_dict = dict_obj.get_dict_str() if dict_obj is not None else ""
            logger.info(
                "SAKURA_CALL ver=%s dict_len=%d queries=%d",
                getattr(mit_sakura, "SAKURA_VERSION", "?"),
                len(active_dict),
                len(orig_queries),
            )
            results = await orig_translate(self, from_lang, to_lang, queries)
            if not getattr(translator_cls, "_eh_postprocess_enabled", False):
                return results
            if len(results) == len(orig_queries):
                processed = [
                    postprocess_manga_translation(src, dst)
                    for src, dst in zip(orig_queries, results)
                ]
                for src, dst in zip(orig_queries, processed):
                    logger.debug("SAKURA_PAIR src=%r -> dst=%r", src, dst)
                return processed
            return [postprocess_manga_translation("", dst) for dst in results]

        translator_cls._translate = _wrapped_translate

    translator_cls._eh_postprocess_enabled = bool(postprocess_text)

    # Support Sakura v2.0 official user-only prompt format (no system prompt).
    if hasattr(translator_cls, "_request_translation") and not hasattr(
        translator_cls, "_eh_orig_request_translation"
    ):
        orig_request_translation = translator_cls._request_translation
        translator_cls._eh_orig_request_translation = orig_request_translation

        async def _wrapped_request_translation(self: Any, input_text_list: Any) -> str:
            active_ver = str(getattr(mit_sakura, "SAKURA_VERSION", "0.10")).strip()
            if active_ver != "2.0":
                return await orig_request_translation(self, input_text_list)

            if isinstance(input_text_list, list):
                raw_text = "\n".join(input_text_list)
            else:
                raw_text = str(input_text_list)
            max_token_num = max(len(raw_text) * 2, 512)
            extra_query = {
                "do_sample": False,
                "num_beams": 1,
                "repetition_penalty": 1.0,
            }
            dict_obj = getattr(self, "sakura_dict", None)
            gpt_dict_raw_text = (dict_obj.get_dict_str() if dict_obj is not None else "").strip()
            if gpt_dict_raw_text:
                user_prompt = (
                    f"根据以下术语表（可以为空）：\n{gpt_dict_raw_text}\n"
                    f"将下面的日文文本根据对应关系和备注翻译成中文：{raw_text}"
                )
            else:
                user_prompt = f"将下面的日文文本翻译成中文：{raw_text}"

            messages = [{"role": "user", "content": user_prompt}]
            response = await self.client.chat.completions.create(
                model="sukinishiro",
                messages=messages,
                temperature=self.temperature,
                top_p=self.top_p,
                max_tokens=max_token_num,
                frequency_penalty=self.frequency_penalty,
                seed=-1,
                extra_query=extra_query,
            )
            for choice in response.choices:
                text_attr = getattr(choice, "text", None)
                if text_attr is not None:
                    return _strip_thinking_tags(str(text_attr))
            return _strip_thinking_tags(str(response.choices[0].message.content or ""))

        translator_cls._request_translation = _wrapped_request_translation


class MangaImageTranslatorEngine(TranslationEngine):
    """Lazy-loading GPU engine wrapping manga-image-translator + SakuraLLM/llama-server."""

    def __init__(
        self,
        mit_config: str = "",
        llm_base_url: str = "http://127.0.0.1:8080/v1",
        llm_model: str = "sakura-7b",
        sakura_version: str = "0.10",
        sakura_dict: str = "./data/sakura_dict.txt",
        inpaint_size: int = 1536,
        font_path: str = "",
        preserve_small_kana: bool = True,
        postprocess_text: bool = True,
    ) -> None:
        self._mit_config = mit_config
        self._llm_base_url = llm_base_url.rstrip("/")
        self._llm_model = llm_model
        self._sakura_version = sakura_version
        self._sakura_dict = _resolve_sakura_dict_path(sakura_dict)
        self._inpaint_size = inpaint_size
        self._font_path = font_path
        self._preserve_small_kana = preserve_small_kana
        self._postprocess_text = postprocess_text
        self._translator: Any = None
        self._loaded = False
        self._lock = threading.RLock()

    @property
    def name(self) -> str:
        return "mit"

    @property
    def is_loaded(self) -> bool:
        return self._loaded

    def _load_extra_config(self) -> dict[str, Any]:
        if not self._mit_config:
            return {}
        cfg_path = Path(self._mit_config)
        if not cfg_path.is_file():
            raise EngineUnavailableError(
                f"Configured EH_TRANSLATE_MIT_CONFIG file not found: {cfg_path}"
            )
        try:
            data = json.loads(cfg_path.read_text(encoding="utf-8"))
        except Exception as exc:
            raise EngineUnavailableError(
                f"Failed to parse EH_TRANSLATE_MIT_CONFIG '{cfg_path}': {exc}"
            ) from exc
        if not isinstance(data, dict):
            raise EngineUnavailableError(
                "EH_TRANSLATE_MIT_CONFIG must contain a JSON object."
            )
        return data

    def _configure_llm_env(self) -> None:
        """Set env vars before importing manga_translator (keys.py reads them at import time)."""
        os.environ["SAKURA_API_BASE"] = self._llm_base_url
        os.environ["SAKURA_VERSION"] = self._sakura_version
        if self._sakura_dict:
            os.environ["SAKURA_DICT_PATH"] = self._sakura_dict
        os.environ["CUSTOM_OPENAI_API_BASE"] = self._llm_base_url
        os.environ.setdefault("CUSTOM_OPENAI_API_KEY", "sk-no-key-required")
        os.environ["CUSTOM_OPENAI_MODEL"] = self._llm_model
        os.environ["OPENAI_API_BASE"] = self._llm_base_url
        os.environ.setdefault("OPENAI_API_KEY", "sk-no-key-required")
        # Ensure local llama-server requests bypass any Windows system HTTP proxy.
        no_proxy_parts = [p.strip() for p in os.environ.get("NO_PROXY", "").split(",") if p.strip()]
        for host in ("127.0.0.1", "localhost"):
            if host not in no_proxy_parts:
                no_proxy_parts.append(host)
        os.environ["NO_PROXY"] = ",".join(no_proxy_parts)
        os.environ["no_proxy"] = os.environ["NO_PROXY"]

    def _patch_loaded_translator_keys(self) -> None:
        """Ensure runtime LLM endpoint, Sakura version/dict, and quality patches match settings."""
        try:
            import manga_translator.translators.keys as mit_keys  # type: ignore[import-not-found]
            import manga_translator.translators.sakura as mit_sakura  # type: ignore[import-not-found]
            import manga_translator.translators.custom_openai as mit_custom_oai  # type: ignore[import-not-found]
            from manga_translator.translators import translator_cache  # type: ignore[import-not-found]

            mit_keys.SAKURA_API_BASE = self._llm_base_url
            mit_keys.SAKURA_VERSION = self._sakura_version
            if self._sakura_dict:
                mit_keys.SAKURA_DICT_PATH = self._sakura_dict
            mit_keys.CUSTOM_OPENAI_API_BASE = self._llm_base_url
            mit_keys.CUSTOM_OPENAI_MODEL = self._llm_model

            mit_sakura.SAKURA_API_BASE = self._llm_base_url
            mit_sakura.SAKURA_VERSION = self._sakura_version
            if self._sakura_dict:
                mit_sakura.SAKURA_DICT_PATH = self._sakura_dict
            mit_custom_oai.CUSTOM_OPENAI_API_BASE = self._llm_base_url

            patch_sakura_translator(
                mit_sakura,
                preserve_small_kana=self._preserve_small_kana,
                postprocess_text=self._postprocess_text,
            )

            # Update cached translator instances if they already exist.
            for inst in translator_cache.values():
                client = getattr(inst, "client", None)
                if client is not None and hasattr(client, "base_url"):
                    client.base_url = self._llm_base_url
                if isinstance(inst, mit_sakura.SakuraTranslator):
                    cur_dict = getattr(inst, "sakura_dict", None)
                    cur_version = getattr(cur_dict, "version", None)
                    cur_path = getattr(cur_dict, "path", "")
                    if cur_version != self._sakura_version or cur_path != self._sakura_dict:
                        inst.sakura_dict = mit_sakura.SakuraDict(
                            self._sakura_dict,
                            inst.logger,
                            self._sakura_version,
                        )
        except Exception as exc:
            logger.debug("Could not patch manga_translator key modules: %s", exc)

    def _ensure_loaded(self) -> tuple[Any, Any]:
        """Import and lazily initialize MangaTranslator and its config classes."""
        with self._lock:
            self._configure_llm_env()
            try:
                import manga_translator  # type: ignore[import-not-found]
                from manga_translator import MangaTranslator  # type: ignore[import-not-found]
            except ImportError as exc:
                raise EngineUnavailableError(
                    "manga-image-translator is not installed in this Python environment. "
                    "Run scripts/setup_gpu_engine.ps1 to set up the GPU backend, "
                    "or set EH_TRANSLATE_ENGINE=mock."
                ) from exc

            self._patch_loaded_translator_keys()
            try:
                import manga_translator.mask_refinement as mit_mask_refinement  # type: ignore[import-not-found]

                patch_mask_refinement(mit_mask_refinement)
            except Exception as exc:
                logger.debug("Could not patch manga_translator.mask_refinement: %s", exc)

            if self._translator is None:
                params: dict[str, Any] = {
                    "use_gpu": True,
                    "verbose": False,
                    "ignore_errors": False,
                    # Required by MangaTranslator.parse_init_params: int(params.get('kernel_size'))
                    "kernel_size": 5,
                    "models_ttl": 0,
                }
                default_font = _default_cjk_font_path(manga_translator, self._font_path)
                if default_font:
                    params["font_path"] = default_font
                    logger.info("Using CJK font: %s", default_font)
                extra = self._load_extra_config()
                if "translator_params" in extra and isinstance(extra["translator_params"], dict):
                    params.update(extra["translator_params"])
                logger.info("Loading manga-image-translator GPU pipeline (LLM: %s)...", self._llm_base_url)
                self._translator = MangaTranslator(params=params)
                self._loaded = True

            return self._translator, manga_translator

    def _build_mit_config(
        self,
        mit_module: Any,
        source_lang: str,
        target_lang: str,
    ) -> Any:
        from manga_translator.config import (  # type: ignore[import-not-found]
            Alignment,
            Config,
            Detector,
            DetectorConfig,
            Direction,
            Inpainter,
            InpainterConfig,
            InpaintPrecision,
            Ocr,
            OcrConfig,
            RenderConfig,
            Renderer,
            Translator,
            TranslatorConfig,
        )

        extra = self._load_extra_config()
        config_data: dict[str, Any] = {}
        if isinstance(extra.get("config"), dict):
            config_data.update(extra["config"])
        elif extra and "translator_params" not in extra:
            config_data.update(extra)

        target_code = _map_lang(target_lang)
        _ = _map_lang(source_lang)

        translator_cfg = dict(config_data.get("translator") or {})
        translator_cfg.setdefault("translator", Translator.sakura.value)
        translator_cfg.setdefault("target_lang", target_code)
        # Note: cloned TranslatorConfig does not accept `source_lang`.
        translator_cfg.pop("source_lang", None)

        detector_cfg = dict(config_data.get("detector") or {})
        detector_cfg.setdefault("detector", Detector.default.value)
        detector_cfg.setdefault("box_threshold", 0.50)
        detector_cfg.setdefault("text_threshold", 0.35)
        detector_cfg.setdefault("unclip_ratio", 2.8)

        ocr_cfg = dict(config_data.get("ocr") or {})
        ocr_cfg.setdefault("ocr", Ocr.ocr48px.value)

        inpainter_cfg = dict(config_data.get("inpainter") or {})
        inpainter_cfg.setdefault("inpainter", Inpainter.lama_large.value)
        inpainter_cfg.setdefault("inpainting_size", self._inpaint_size)
        inpainter_cfg.setdefault("inpainting_precision", InpaintPrecision.bf16.value)

        render_cfg = dict(config_data.get("render") or {})
        render_cfg.setdefault("renderer", Renderer.default.value)
        render_cfg.setdefault("alignment", Alignment.auto.value)
        render_cfg.setdefault("direction", Direction.auto.value)
        render_cfg.setdefault("rtl", True)

        merged: dict[str, Any] = {
            **config_data,
            "translator": TranslatorConfig(**translator_cfg),
            "detector": DetectorConfig(**detector_cfg),
            "ocr": OcrConfig(**ocr_cfg),
            "inpainter": InpainterConfig(**inpainter_cfg),
            "render": RenderConfig(**render_cfg),
        }
        merged.setdefault("mask_dilation_offset", 60)
        merged.setdefault("kernel_size", 5)
        return Config(**merged)

    def _apply_active_glossary(self, glossary_text: str) -> None:
        """Dynamically inject merged Sakura glossary into SakuraDict/SakuraTranslator."""
        try:
            import manga_translator.translators.keys as mit_keys  # type: ignore[import-not-found]
            import manga_translator.translators.sakura as mit_sakura  # type: ignore[import-not-found]
            from manga_translator.translators import translator_cache  # type: ignore[import-not-found]

            mit_keys.SAKURA_VERSION = self._sakura_version
            mit_sakura.SAKURA_VERSION = self._sakura_version

            dict_cls = getattr(mit_sakura, "SakuraDict", None)
            if dict_cls is not None:
                dict_cls._eh_active_dict_str = glossary_text

            for inst in translator_cache.values():
                if isinstance(inst, mit_sakura.SakuraTranslator):
                    cur_dict = getattr(inst, "sakura_dict", None)
                    if cur_dict is not None:
                        cur_dict.version = self._sakura_version
                        cur_dict.dict_str = glossary_text
                        cur_dict._eh_dict_loaded = True
        except Exception as exc:
            logger.debug("Could not apply active Sakura glossary: %s", exc)

    def _clear_active_glossary(self) -> None:
        try:
            import manga_translator.translators.sakura as mit_sakura  # type: ignore[import-not-found]

            dict_cls = getattr(mit_sakura, "SakuraDict", None)
            if dict_cls is not None:
                dict_cls._eh_active_dict_str = None
        except Exception:
            pass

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
        with self._lock:
            translator, mit_module = self._ensure_loaded()
            config = self._build_mit_config(mit_module, source_lang, target_lang)
            self._apply_active_glossary(glossary_text)

            with Image.open(io.BytesIO(image_bytes)) as src:
                pil_img = src.convert("RGB")

            try:
                ctx = asyncio.run(translator.translate(pil_img, config))
            except EngineUnavailableError:
                raise
            except Exception as exc:
                logger.exception("manga-image-translator inference failed")
                raise EngineUnavailableError(f"Translation backend failed: {exc}") from exc
            finally:
                self._clear_active_glossary()
                # asyncio.run() closes its event loop, so clear the stale background task ref.
                if getattr(translator, "_detector_cleanup_task", None) is not None:
                    translator._detector_cleanup_task = None

        text_regions = 0
        regions = getattr(ctx, "text_regions", None)
        if regions is not None:
            text_regions = len(regions)

        result_img = getattr(ctx, "result", None)
        if text_regions == 0 or result_img is None:
            return EngineResult(image_bytes=None, text_regions=0)

        if not isinstance(result_img, Image.Image):
            result_img = Image.fromarray(result_img)

        encoded = encode_pil_image(
            result_img,
            output_format=output_format,
            max_side=max_side,
            webp_quality=webp_quality,
        )
        return EngineResult(image_bytes=encoded, text_regions=text_regions)

    def extract_texts(
        self,
        image_bytes: bytes,
        max_side: int = 2048,
    ) -> list[str]:
        """Run detection + OCR + textline merge only (no inpainting, translation, or rendering)."""
        with self._lock:
            translator, mit_module = self._ensure_loaded()
            config = self._build_mit_config(mit_module, source_lang="ja", target_lang="zh-CN")

            with Image.open(io.BytesIO(image_bytes)) as src:
                pil_img = src.convert("RGB")

            if max_side > 0 and max(pil_img.size) > max_side:
                w, h = pil_img.size
                scale = max_side / float(max(w, h))
                pil_img = pil_img.resize(
                    (max(1, int(round(w * scale))), max(1, int(round(h * scale)))),
                    Image.Resampling.LANCZOS,
                )

            from manga_translator.utils import Context, load_image  # type: ignore[import-not-found]

            async def _run_ocr_only() -> list[str]:
                ctx = Context()
                ctx.input = pil_img
                ctx.upscaled = pil_img
                ctx.img_rgb, ctx.img_alpha = load_image(pil_img)

                ctx.textlines, ctx.mask_raw, ctx.mask = await translator._run_detection(config, ctx)
                if not ctx.textlines:
                    return []

                ctx.textlines = await translator._run_ocr(config, ctx)
                if not ctx.textlines:
                    return []

                try:
                    ctx.text_regions = await translator._run_textline_merge(config, ctx)
                except Exception as merge_exc:
                    logger.warning(
                        "Textline merge failed during OCR-only pass (%s); falling back to raw textlines.",
                        merge_exc,
                    )
                    return [
                        ln.text.strip()
                        for ln in ctx.textlines
                        if getattr(ln, "text", "").strip()
                    ]

                return [
                    r.text.strip()
                    for r in (ctx.text_regions or [])
                    if getattr(r, "text", "").strip()
                ]

            try:
                return asyncio.run(_run_ocr_only())
            except EngineUnavailableError:
                raise
            except Exception as exc:
                logger.exception("manga-image-translator OCR-only extraction failed")
                raise EngineUnavailableError(f"OCR extraction backend failed: {exc}") from exc
            finally:
                if getattr(translator, "_detector_cleanup_task", None) is not None:
                    translator._detector_cleanup_task = None

    def unload(self) -> None:
        with self._lock:
            if self._translator is not None:
                self._translator._detector_cleanup_task = None
            self._translator = None
            self._loaded = False

            # Clear module-level model caches inside manga_translator to actually free VRAM.
            for mod_name, attr_name in (
                ("manga_translator.detection", "detector_cache"),
                ("manga_translator.ocr", "ocr_cache"),
                ("manga_translator.inpainting", "inpainter_cache"),
                ("manga_translator.translators", "translator_cache"),
                ("manga_translator.upscaling", "upscaler_cache"),
                ("manga_translator.colorization", "colorizer_cache"),
            ):
                try:
                    mod = __import__(mod_name, fromlist=[attr_name])
                    cache = getattr(mod, attr_name, None)
                    if isinstance(cache, dict):
                        cache.clear()
                except Exception:
                    pass

        gc.collect()
        try:
            import torch  # type: ignore[import-not-found]

            if torch.cuda.is_available():
                torch.cuda.empty_cache()
        except ImportError:
            pass
        logger.info("Unloaded manga-image-translator models and released GPU cache.")
