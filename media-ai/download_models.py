"""下载并初始化 media-ai 所需开源模型（RapidOCR PP-OCRv4 与 SenseVoice int8）。"""

from __future__ import annotations

import pathlib
import sys
import tarfile

import requests
from rapidocr import RapidOCR

ROOT_DIR = pathlib.Path(__file__).resolve().parent
MODELS_DIR = ROOT_DIR / "models"
SENSE_VOICE_DIR_NAME = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
SENSE_VOICE_DIR = MODELS_DIR / SENSE_VOICE_DIR_NAME
ARCHIVE_PATH = MODELS_DIR / f"{SENSE_VOICE_DIR_NAME}.tar.bz2"

DOWNLOAD_URLS = [
    f"https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{SENSE_VOICE_DIR_NAME}.tar.bz2",
    f"https://hf-mirror.com/csukuangfj/{SENSE_VOICE_DIR_NAME}/resolve/main/model.int8.onnx",
]


def download_file(url: str, target: pathlib.Path) -> None:
    print(f"正在下载：{url}")
    with requests.get(url, stream=True, timeout=120) as resp:
        resp.raise_for_status()
        total = int(resp.headers.get("content-length", 0))
        downloaded = 0
        tmp = target.with_suffix(target.suffix + ".part")
        with tmp.open("wb") as f:
            for chunk in resp.iter_content(chunk_size=1024 * 512):
                if not chunk:
                    continue
                f.write(chunk)
                downloaded += len(chunk)
                if total > 0:
                    pct = downloaded * 100 // total
                    mb = downloaded / (1024 * 1024)
                    total_mb = total / (1024 * 1024)
                    print(f"\r进度: {pct:3d}% ({mb:.1f} / {total_mb:.1f} MB)", end="", flush=True)
        print()
        tmp.replace(target)


def ensure_sense_voice() -> None:
    model_file = SENSE_VOICE_DIR / "model.int8.onnx"
    tokens_file = SENSE_VOICE_DIR / "tokens.txt"
    if model_file.exists() and tokens_file.exists():
        print(f"SenseVoice 模型已就绪：{SENSE_VOICE_DIR}")
        return

    MODELS_DIR.mkdir(parents=True, exist_ok=True)
    archive_url = DOWNLOAD_URLS[0]
    try:
        if not ARCHIVE_PATH.exists():
            download_file(archive_url, ARCHIVE_PATH)
        print(f"正在解压：{ARCHIVE_PATH.name}")
        with tarfile.open(ARCHIVE_PATH, "r:bz2") as tar:
            tar.extractall(MODELS_DIR)
        if ARCHIVE_PATH.exists():
            ARCHIVE_PATH.unlink()
    except Exception as exc:
        print(f"GitHub 压缩包下载失败，尝试从 HuggingFace 镜像单独拉取文件: {exc}", file=sys.stderr)
        SENSE_VOICE_DIR.mkdir(parents=True, exist_ok=True)
        if not model_file.exists():
            download_file(
                f"https://hf-mirror.com/csukuangfj/{SENSE_VOICE_DIR_NAME}/resolve/main/model.int8.onnx",
                model_file,
            )
        if not tokens_file.exists():
            download_file(
                f"https://hf-mirror.com/csukuangfj/{SENSE_VOICE_DIR_NAME}/resolve/main/tokens.txt",
                tokens_file,
            )

    if not (model_file.exists() and tokens_file.exists()):
        raise RuntimeError(f"模型文件缺失，请确认目录中存在 {model_file} 与 {tokens_file}")
    print(f"SenseVoice int8 模型准备完成：{SENSE_VOICE_DIR}")


def warmup_rapidocr() -> None:
    print("正在预热 RapidOCR（自动校验本地 ONNX 模型）...")
    import numpy as np
    from PIL import Image, ImageDraw

    engine = RapidOCR()
    img = Image.new("RGB", (200, 80), "white")
    ImageDraw.Draw(img).text((20, 25), "Glean 123", fill="black")
    engine(np.array(img))
    print("RapidOCR 模型已就绪")


if __name__ == "__main__":
    ensure_sense_voice()
    warmup_rapidocr()
