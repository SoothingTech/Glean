# media-ai 本地媒体识别服务

独立轻量级 CPU 推理微服务，为 Java 主后端提供：
- **图片 OCR**（`POST /ocr`）：基于 `RapidOCR`（PP-OCRv4 中英文模型 + `onnxruntime`）
- **语音转写**（`POST /asr`）：基于 `sherpa-onnx` + `SenseVoice int8`（`use_itn=True` 自动输出标点与规范数字），通过 `av`（PyAV）在内存中解码重采样 MP3/WAV/M4A 为 16kHz 单声道 PCM，超 30 秒音频自动按 28 秒窗口分段识别并拼接。

## 环境与启动（建议 Python 3.10–3.12）

```bash
cd media-ai
python -m venv .venv
# Windows:
.venv\Scripts\activate
# Linux/macOS:
# source .venv/bin/activate

pip install -r requirements.txt
python download_models.py
uvicorn app:app --host 0.0.0.0 --port 8001
```

## 接口说明

- `GET /health`：返回 OCR 与 ASR 模型就绪状态（`ocr_ready`、`asr_ready`）
- `POST /ocr`：`multipart/form-data` 上传 `file`，返回 `{ text, width, height, lines, elapsed_ms }`
- `POST /asr`：`multipart/form-data` 上传 `file`，返回 `{ text, elapsed_ms, duration_seconds }`
