"""Environment-driven application configuration."""

from __future__ import annotations

from typing import Literal

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Configuration loaded from EH_TRANSLATE_* environment variables and .env."""

    model_config = SettingsConfigDict(
        env_prefix="EH_TRANSLATE_",
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    host: str = "0.0.0.0"
    port: int = Field(default=5050, ge=1, le=65535)
    token: str = ""
    engine: Literal["mock", "mit"] = "mock"
    cache_dir: str = "./data/cache"
    cache_max_mb: int = Field(default=2048, ge=1)
    idle_unload_sec: float = Field(default=600.0, ge=0.0)
    max_queue: int = Field(default=8, ge=1)
    max_image_mb: int = Field(default=25, ge=1)
    webp_quality: int = Field(default=88, ge=1, le=100)
    mit_config: str = ""
    llm_base_url: str = "http://127.0.0.1:8080/v1"
    llm_model: str = "sakura-14b"
    sakura_version: str = "2.0"
    sakura_dict: str = "./data/sakura_dict.txt"
    glossary_dir: str = "./data/glossaries"
    glossary_model_path: str = "./models/Qwen3.5-9B-Q4_K_M.gguf"
    glossary_llm_port: int = Field(default=8081, ge=1, le=65535)
    glossary_max_pages: int = Field(default=25, ge=1, le=300)
    glossary_min_free_vram_gpu_mb: int = Field(default=5500, ge=0)
    glossary_aba_enabled: bool = True
    glossary_reasoning_budget: int = Field(default=256, ge=0, le=4096)
    glossary_draft_pages_per_chunk: int = Field(default=8, ge=1, le=20)
    inpaint_size: int = Field(default=1536, ge=256)
    font_path: str = ""
    preserve_small_kana: bool = True
    postprocess_text: bool = True
    mock_latency_ms: int = Field(default=0, ge=0)
