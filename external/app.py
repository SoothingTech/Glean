"""拾零 Glean 本地 AI 识别服务：RapidOCR（图片文字识别）+ sherpa-onnx SenseVoice（语音转写）。"""

from __future__ import annotations

import io
import os
import pathlib
import re
import time
from contextlib import asynccontextmanager
from typing import Any

import av
import numpy as np
import sherpa_onnx
from fastapi import FastAPI, File, HTTPException, UploadFile
from PIL import Image, ImageOps
from rapidocr import RapidOCR

ROOT_DIR = pathlib.Path(__file__).resolve().parent
DEFAULT_ASR_DIR = ROOT_DIR / "models" / "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
ASR_MODEL_DIR = pathlib.Path(os.environ.get("GLEAN_ASR_MODEL_DIR", str(DEFAULT_ASR_DIR)))
TARGET_SAMPLE_RATE = 16000
CHUNK_SECONDS = 28
MAX_IMAGE_BYTES = 10 * 1024 * 1024
MAX_AUDIO_BYTES = 20 * 1024 * 1024

_TAG_PATTERN = re.compile(r"<\|[^|>]+\|>")

_ocr_engine: RapidOCR | None = None
_asr_recognizer: sherpa_onnx.OfflineRecognizer | None = None


def _init_ocr() -> RapidOCR:
    # 手机长截图通常有 2400–3000px 长边，默认 max_side_len=2000 会把整张图缩小，
    # 浅色气泡里的小字号文字容易漏识别；这里保留接近原始分辨率，并略微放宽文本置信度。
    return RapidOCR(params={
        "Global.max_side_len": 3200,
        "Global.text_score": 0.4,
    })


def _init_asr() -> sherpa_onnx.OfflineRecognizer | None:
    model_path = ASR_MODEL_DIR / "model.int8.onnx"
    tokens_path = ASR_MODEL_DIR / "tokens.txt"
    if not (model_path.exists() and tokens_path.exists()):
        return None
    threads = max(1, min(4, os.cpu_count() or 2))
    return sherpa_onnx.OfflineRecognizer.from_sense_voice(
        model=str(model_path),
        tokens=str(tokens_path),
        num_threads=threads,
        use_itn=True,
        provider="cpu",
        language="auto",
        debug=False,
    )


@asynccontextmanager
async def lifespan(_app: FastAPI):
    global _ocr_engine, _asr_recognizer
    _ocr_engine = _init_ocr()
    _asr_recognizer = _init_asr()
    yield


app = FastAPI(
    title="Glean Media AI",
    description="本地轻量级 CPU 图片 OCR（RapidOCR）与音频转写（SenseVoice）服务",
    version="1.0.0",
    lifespan=lifespan,
)


def _decode_audio_to_mono_16k(raw_bytes: bytes) -> np.ndarray:
    """使用 PyAV 在内存中解码常见音频（mp3/wav/m4a 等）并重采样为 16kHz 单声道 float32 PCM。"""
    chunks: list[np.ndarray] = []
    resampler = av.AudioResampler(format="flt", layout="mono", rate=TARGET_SAMPLE_RATE)
    with av.open(io.BytesIO(raw_bytes)) as container:
        audio_streams = [s for s in container.streams if s.type == "audio"]
        if not audio_streams:
            raise HTTPException(status_code=400, detail="音频文件不包含有效音轨")
        stream = audio_streams[0]
        for frame in container.decode(stream):
            for resampled in resampler.resample(frame):
                arr = resampled.to_ndarray()
                chunks.append(arr.reshape(-1))
        for resampled in resampler.resample(None):
            arr = resampled.to_ndarray()
            chunks.append(arr.reshape(-1))

    if not chunks:
        raise HTTPException(status_code=400, detail="未能从音频中解码出语音采样")

    samples = np.concatenate(chunks).astype(np.float32, copy=False)
    return np.clip(samples, -1.0, 1.0)


def _clean_sensevoice_text(raw: str) -> str:
    cleaned = _TAG_PATTERN.sub("", raw or "").strip()
    return re.sub(r"\s+", " ", cleaned)


def _recognize_pcm_windowed(recognizer: sherpa_onnx.OfflineRecognizer, samples: np.ndarray) -> str:
    window_size = CHUNK_SECONDS * TARGET_SAMPLE_RATE
    if len(samples) <= window_size:
        stream = recognizer.create_stream()
        stream.accept_waveform(TARGET_SAMPLE_RATE, samples)
        recognizer.decode_stream(stream)
        return _clean_sensevoice_text(stream.result.text)

    segments: list[str] = []
    for start in range(0, len(samples), window_size):
        chunk = samples[start : start + window_size]
        if len(chunk) < int(0.1 * TARGET_SAMPLE_RATE):
            continue
        stream = recognizer.create_stream()
        stream.accept_waveform(TARGET_SAMPLE_RATE, chunk)
        recognizer.decode_stream(stream)
        piece = _clean_sensevoice_text(stream.result.text)
        if piece:
            segments.append(piece)
    return " ".join(segments).strip()


def _box_to_rect(box: Any) -> tuple[int, int, int, int]:
    xs = [int(round(float(pt[0]))) for pt in box]
    ys = [int(round(float(pt[1]))) for pt in box]
    min_x, max_x = min(xs), max(xs)
    min_y, max_y = min(ys), max(ys)
    return min_x, min_y, max(1, max_x - min_x), max(1, max_y - min_y)


@app.get("/health")
def health() -> dict[str, Any]:
    return {
        "status": "ok" if (_ocr_engine is not None and _asr_recognizer is not None) else "degraded",
        "ocr_ready": _ocr_engine is not None,
        "asr_ready": _asr_recognizer is not None,
        "asr_model_dir": str(ASR_MODEL_DIR),
    }


@app.post("/ocr")
async def ocr_endpoint(file: UploadFile = File(...)) -> dict[str, Any]:
    if _ocr_engine is None:
        raise HTTPException(status_code=503, detail="RapidOCR 引擎尚未初始化完成")

    raw_bytes = await file.read()
    if not raw_bytes:
        raise HTTPException(status_code=400, detail="上传图片为空")
    if len(raw_bytes) > MAX_IMAGE_BYTES:
        raise HTTPException(status_code=413, detail="图片超过 10 MB 限制")

    t0 = time.perf_counter()
    try:
        with Image.open(io.BytesIO(raw_bytes)) as im:
            im = ImageOps.exif_transpose(im).convert("RGB")
            orig_w, orig_h = im.size
            scale = 2 if 0 < orig_w < 900 else 1
            if scale > 1:
                im = im.resize((orig_w * scale, orig_h * scale), Image.Resampling.BICUBIC)
            work_w, work_h = im.size
            np_img = np.array(im)
    except Exception as exc:
        raise HTTPException(status_code=400, detail=f"无法解析图片格式: {exc}") from exc

    result = _ocr_engine(np_img)
    lines: list[dict[str, Any]] = []
    boxes = getattr(result, "boxes", None)
    txts = getattr(result, "txts", None)
    scores = getattr(result, "scores", None)

    if boxes is not None and txts is not None:
        for idx, txt in enumerate(txts):
            clean_txt = str(txt).strip()
            if not clean_txt:
                continue
            box = boxes[idx] if idx < len(boxes) else [[0, 0], [1, 0], [1, 1], [0, 1]]
            x, y, w, h = _box_to_rect(box)
            score = float(scores[idx]) if scores is not None and idx < len(scores) else 1.0
            lines.append({
                "text": clean_txt,
                "x": x,
                "y": y,
                "width": w,
                "height": h,
                "score": round(score, 4),
            })

    lines.sort(key=lambda item: (item["y"], item["x"]))
    joined_text = "\n".join(item["text"] for item in lines)
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)

    return {
        "text": joined_text,
        "width": work_w,
        "height": work_h,
        "lines": lines,
        "elapsed_ms": elapsed_ms,
    }


@app.post("/asr")
async def asr_endpoint(file: UploadFile = File(...)) -> dict[str, Any]:
    if _asr_recognizer is None:
        raise HTTPException(
            status_code=503,
            detail="SenseVoice 语音模型尚未下载，请先运行 python download_models.py",
        )

    raw_bytes = await file.read()
    if not raw_bytes:
        raise HTTPException(status_code=400, detail="上传音频为空")
    if len(raw_bytes) > MAX_AUDIO_BYTES:
        raise HTTPException(status_code=413, detail="音频文件超过 20 MB 限制")

    t0 = time.perf_counter()
    try:
        samples = _decode_audio_to_mono_16k(raw_bytes)
    except HTTPException:
        raise
    except Exception as exc:
        raise HTTPException(status_code=400, detail=f"音频解码失败，请确认文件格式有效: {exc}") from exc

    duration_seconds = round(len(samples) / float(TARGET_SAMPLE_RATE), 2)
    text = _recognize_pcm_windowed(_asr_recognizer, samples)
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)

    return {
        "text": text,
        "elapsed_ms": elapsed_ms,
        "duration_seconds": duration_seconds,
    }
