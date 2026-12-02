# HoatHinh3D AI Dubbing Worker (Tầng 2 — Python FastAPI)

Dịch và tạo giọng thuyết minh tiếng Việt theo phân đoạn (40 giây/chunk) cho phim hoạt hình 3D Hardsub hoặc Raw chưa có thuyết minh sẵn.

## 1. Yêu cầu hệ thống
- Python 3.10+
- `ffmpeg` có sẵn trên `PATH` (`ffmpeg -version`)
- API Key (có thể đặt qua biến môi trường hoặc nhập trực tiếp trên app tại **Cài đặt → 4. Tiện ích mở rộng → Cấu hình AI Worker & API Key**):
  - **Whisper ASR:** Groq API Key (`gsk_...`, miễn phí tốc độ rất nhanh với `whisper-large-v3-turbo`) hoặc OpenAI Key, hoặc cài thêm `faster-whisper` chạy offline.
  - **LLM Dịch ngữ cảnh Tu Tiên:** Gemini Key (`AIza...`), Groq Key (`gsk_...`) hoặc OpenAI-compatible API.
  - **TTS Giọng Tiếng Việt:** `edge-tts` (`vi-VN-HoaiMyNeural` / `vi-VN-NamMinhNeural`), hoàn toàn miễn phí.

## 2. Khởi chạy nhanh
```bash
cd ai-dub-worker
python -m venv .venv
.venv\Scripts\activate  # Linux/macOS: source .venv/bin/activate
pip install -r requirements.txt

uvicorn main:app --host 0.0.0.0 --port 8088
```

Kiểm tra nhanh tại trình duyệt: `http://<IP-MAY-CHU>:8088/health`, sau đó nhập `http://<IP-LAN-HOAC-VPS>:8088` vào app Android / MiTV4.
