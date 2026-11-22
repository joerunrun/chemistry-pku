from __future__ import annotations

import sys
import time
from pathlib import Path
from typing import Any, Generator

DEFAULT_VLM_PROVIDER = "ali"
DEFAULT_VLM_MODEL = "qwen3.8-flash"
ANALYSIS_MODEL = "qwen4-max"

PARENT_DIR = str(Path(__file__).resolve().parent.parent.parent)
if PARENT_DIR not in sys.path:
    sys.path.insert(0, PARENT_DIR)

from client_factory import create_chat_client
from openrouter_client import (
    OpenRouterError,
    build_image_part,
    build_text_part,
    prepare_image_part,
)


SYSTEM_PROMPT = "你是化学实验图像分析与纠错助手。你擅长对比两张标注了彩色检测框的实验装置图片，找出装置差异并判断错误。"

# 每个 provider 可用的模型列表
PROVIDER_MODELS = {"ali": [
    {"value": DEFAULT_VLM_MODEL, "label": "Qwen 3.8 Flash"},
    {"value": ANALYSIS_MODEL, "label": "Qwen 4 Max"},
]}


def create_vlm(provider: str, model: str | None = None) -> Any:
    # Older APKs and queued jobs can still carry a legacy provider/model.
    client = create_chat_client(DEFAULT_VLM_PROVIDER)
    client.config.model = model if model in {DEFAULT_VLM_MODEL, ANALYSIS_MODEL} else ANALYSIS_MODEL
    client.config.enable_thinking = client.config.model == ANALYSIS_MODEL
    return client


def build_image_part_from_bytes(image_bytes: bytes, client: Any) -> dict[str, Any]:
    part, _metrics = prepare_image_part(image_bytes, config=client.config)
    return part


def call_vlm(
    client: Any,
    messages: list[dict[str, Any]],
    *,
    temperature: float = 0.2,
) -> tuple[str, float]:
    started_at = time.perf_counter()
    result = client.chat(messages, temperature=temperature)
    elapsed_ms = (time.perf_counter() - started_at) * 1000
    return result, round(elapsed_ms, 1)


def stream_vlm(
    client: Any,
    messages: list[dict[str, Any]],
    *,
    temperature: float = 0.2,
) -> Generator[str, None, None]:
    yield from client.stream_chat(messages, temperature=temperature)
