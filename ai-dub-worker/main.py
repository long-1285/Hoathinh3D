import asyncio
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional

import edge_tts
import httpx
from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

BASE_DIR = Path(__file__).resolve().parent
CACHE_DIR = Path(os.getenv("AI_DUB_CACHE_DIR", str(BASE_DIR / "cache" / "dub")))
CACHE_DIR.mkdir(parents=True, exist_ok=True)

DEFAULT_WHISPER_BASE_URL = os.getenv("WHISPER_BASE_URL", "https://api.groq.com/openai/v1").rstrip("/")
DEFAULT_WHISPER_MODEL = os.getenv("WHISPER_MODEL", "whisper-large-v3-turbo")
DEFAULT_LLM_BASE_URL = os.getenv("LLM_BASE_URL", "").rstrip("/")
DEFAULT_LLM_MODEL = os.getenv("LLM_MODEL", "")
EDGE_VOICE_FEMALE = os.getenv("EDGE_VOICE_FEMALE", "vi-VN-HoaiMyNeural")
EDGE_VOICE_MALE = os.getenv("EDGE_VOICE_MALE", "vi-VN-NamMinhNeural")
TTS_SEMAPHORE = asyncio.Semaphore(3)
CHUNK_LOCKS: Dict[str, asyncio.Lock] = {}

DONGHUA_TRANSLATION_PROMPT = """Bạn là biên dịch viên và đạo diễn lồng tiếng chuyên phim Hoạt Hình 3D Trung Quốc (Donghua Tu Tiên / Huyền Huyễn / Kiếm Hiệp).
Nhiệm vụ: Dịch danh sách các câu thoại dưới đây sang TIẾNG VIỆT tự nhiên, ngắn gọn, chuẩn văn phong thuyết minh phim hành động - tu tiên.

Quy tắc bắt buộc:
1. Dùng thuật ngữ tu tiên chuẩn Việt: Luyện Khí, Trúc Cơ, Kết Đan/Kim Đan, Nguyên Anh, Hóa Thần, Độ Kiếp, Tông Môn, Đạo Hữu, Tiền Bối, Vãn Bối, Bản Tọa, Tiểu Tử, Lão Quái.
2. Câu dịch phải súc tích để đọc thành tiếng kịp theo thời lượng thoại trên màn hình (tránh rườm rà).
3. Giữ nguyên số lượng phần tử và đúng trường "id" của từng câu.
4. CHỈ trả về JSON hợp lệ dạng mảng: [{"id": 0, "vi": "..."}, ...], không giải thích thêm, không markdown."""


app = FastAPI(title="HoatHinh3D AI Dubbing Worker", version="1.0.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


class DubChunkRequest(BaseModel):
    m3u8Url: str
    headers: Dict[str, str] = Field(default_factory=dict)
    movieSlug: str = "movie"
    episodeNum: int = 1
    startSec: int = Field(default=0, ge=0)
    durationSec: int = Field(default=40, ge=10, le=90)
    sourceLang: str = "zh"
    voice: str = "female"  # "female" | "male"
    speechRate: str = "+10%"
    whisperApiKey: str = ""
    whisperBaseUrl: str = ""
    whisperModel: str = ""
    llmApiKey: str = ""
    llmBaseUrl: str = ""
    llmModel: str = ""


class SubCueInput(BaseModel):
    id: int
    startMs: int
    endMs: int
    text: str


class TranslateSubRequest(BaseModel):
    cues: List[SubCueInput]
    sourceLang: str = "zh"
    voice: str = "female"
    synthesizeAudio: bool = False
    llmApiKey: str = ""
    llmBaseUrl: str = ""
    llmModel: str = ""


def resolve_edge_voice(voice: str) -> str:
    return EDGE_VOICE_MALE if voice.strip().lower() == "male" else EDGE_VOICE_FEMALE


def is_local_whisper_available() -> bool:
    try:
        import faster_whisper  # noqa: F401
        return True
    except Exception:
        return False


def compute_chunk_cache_key(
    movie_slug: str,
    m3u8_url: str,
    episode_num: int,
    start_sec: int,
    duration_sec: int,
    voice: str,
) -> str:
    slug_part = re.sub(r"[^a-zA-Z0-9_-]", "", movie_slug or "")[:40] or "stream"
    url_host = re.sub(r"^https?://", "", m3u8_url).split("/")[0].lower()
    raw = f"{slug_part}|{url_host}|ep={episode_num}|s={start_sec}|d={duration_sec}|v={resolve_edge_voice(voice)}"
    digest = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:20]
    return f"{slug_part}_ep{episode_num}_{start_sec}_{duration_sec}_{digest}"


def format_ffmpeg_headers(headers: Dict[str, str]) -> str:
    lines: List[str] = []
    for k, v in (headers or {}).items():
        clean_k = str(k).replace("\r", "").replace("\n", "").strip()
        clean_v = str(v).replace("\r", "").replace("\n", "").strip()
        if clean_k and clean_v:
            lines.append(f"{clean_k}: {clean_v}")
    return ("\r\n".join(lines) + "\r\n") if lines else ""


def extract_audio_chunk_ffmpeg(
    m3u8_url: str,
    headers: Dict[str, str],
    start_sec: int,
    duration_sec: int,
    out_wav_path: Path,
) -> None:
    ffmpeg_bin = shutil.which("ffmpeg")
    if not ffmpeg_bin:
        raise HTTPException(status_code=500, detail="ffmpeg chưa được cài đặt trên máy Worker!")

    cmd = [ffmpeg_bin, "-y", "-loglevel", "error"]
    header_str = format_ffmpeg_headers(headers)
    if header_str:
        cmd.extend(["-headers", header_str])
    cmd.extend([
        "-ss", str(start_sec),
        "-t", str(duration_sec),
        "-i", m3u8_url,
        "-vn",
        "-ac", "1",
        "-ar", "16000",
        "-c:a", "pcm_s16le",
        str(out_wav_path),
    ])
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=75)
    if proc.returncode != 0 or not out_wav_path.exists() or out_wav_path.stat().st_size < 1024:
        err = (proc.stderr or "").strip()[:300]
        raise HTTPException(status_code=502, detail=f"ffmpeg trích xuất âm thanh thất bại: {err}")


async def run_asr_whisper(
    wav_path: Path,
    source_lang: str,
    api_key: str,
    base_url: str,
    model_name: str,
) -> List[Dict[str, Any]]:
    eff_key = api_key.strip() or os.getenv("WHISPER_API_KEY", "").strip()
    if eff_key:
        eff_base = (base_url.strip() or DEFAULT_WHISPER_BASE_URL).rstrip("/")
        eff_model = model_name.strip() or DEFAULT_WHISPER_MODEL
        endpoint = f"{eff_base}/audio/transcriptions"
        async with httpx.AsyncClient(timeout=60.0) as client:
            with wav_path.open("rb") as fh:
                files = {"file": ("chunk.wav", fh, "audio/wav")}
                data = {
                    "model": eff_model,
                    "response_format": "verbose_json",
                    "temperature": "0",
                }
                if source_lang and source_lang.lower() != "auto":
                    data["language"] = source_lang
                resp = await client.post(
                    endpoint,
                    headers={"Authorization": f"Bearer {eff_key}"},
                    data=data,
                    files=files,
                )
        if resp.status_code >= 400:
            raise HTTPException(status_code=502, detail=f"Whisper API lỗi {resp.status_code}: {resp.text[:220]}")
        payload = resp.json()
        segments = payload.get("segments") or []
        out: List[Dict[str, Any]] = []
        for idx, seg in enumerate(segments):
            txt = str(seg.get("text", "")).strip()
            if not txt:
                continue
            out.append({
                "id": idx,
                "startMs": int(float(seg.get("start", 0.0)) * 1000),
                "endMs": int(float(seg.get("end", 0.0)) * 1000),
                "text": txt,
            })
        if not out and str(payload.get("text", "")).strip():
            out.append({"id": 0, "startMs": 0, "endMs": 8000, "text": str(payload["text"]).strip()})
        return out

    if not is_local_whisper_available():
        raise HTTPException(
            status_code=400,
            detail="Chưa có Whisper API Key và máy Worker chưa cài faster-whisper local!",
        )

    def _local_transcribe() -> List[Dict[str, Any]]:
        from faster_whisper import WhisperModel
        local_model_id = model_name.strip() or os.getenv("LOCAL_WHISPER_MODEL", "small")
        model = WhisperModel(local_model_id, device="auto", compute_type="int8")
        lang = None if (not source_lang or source_lang.lower() == "auto") else source_lang
        segs, _ = model.transcribe(str(wav_path), language=lang, vad_filter=True)
        res: List[Dict[str, Any]] = []
        for idx, seg in enumerate(segs):
            txt = seg.text.strip()
            if txt:
                res.append({
                    "id": idx,
                    "startMs": int(seg.start * 1000),
                    "endMs": int(seg.end * 1000),
                    "text": txt,
                })
        return res

    return await asyncio.to_thread(_local_transcribe)


def parse_llm_translation_json(raw_text: str, cues: List[Dict[str, Any]]) -> Dict[int, str]:
    clean = raw_text.strip()
    if clean.startswith("```"):
        clean = re.sub(r"^```(?:json)?\s*", "", clean)
        clean = re.sub(r"\s*```$", "", clean)
    start = clean.find("[")
    end = clean.rfind("]")
    if start >= 0 and end > start:
        clean = clean[start:end + 1]
    mapped: Dict[int, str] = {}
    try:
        arr = json.loads(clean)
        if isinstance(arr, list):
            for item in arr:
                if isinstance(item, dict) and "id" in item:
                    cid = int(item["id"])
                    vi = str(item.get("vi") or item.get("text") or "").strip()
                    if vi:
                        mapped[cid] = vi
    except Exception:
        pass
    for c in cues:
        cid = int(c["id"])
        if cid not in mapped:
            mapped[cid] = str(c.get("text", "")).strip()
    return mapped


async def translate_cues_with_llm(
    cues: List[Dict[str, Any]],
    api_key: str,
    base_url: str,
    model_name: str,
) -> Dict[int, str]:
    if not cues:
        return {}
    eff_key = api_key.strip() or os.getenv("LLM_API_KEY", "").strip()
    if not eff_key:
        raise HTTPException(
            status_code=400,
            detail="Chưa cấu hình LLM API Key (Gemini / Groq / OpenAI) trên Worker hoặc App!",
        )

    compact_input = [{"id": c["id"], "text": c["text"]} for c in cues]
    user_prompt = json.dumps(compact_input, ensure_ascii=False)

    is_gemini = eff_key.startswith("AIza") or "generativelanguage.googleapis.com" in base_url
    async with httpx.AsyncClient(timeout=45.0) as client:
        if is_gemini:
            gem_model = model_name.strip() or DEFAULT_LLM_MODEL or "gemini-2.0-flash"
            gem_url = f"https://generativelanguage.googleapis.com/v1beta/models/{gem_model}:generateContent?key={eff_key}"
            body = {
                "systemInstruction": {"parts": [{"text": DONGHUA_TRANSLATION_PROMPT}]},
                "contents": [{"role": "user", "parts": [{"text": user_prompt}]}],
                "generationConfig": {"temperature": 0.25},
            }
            resp = await client.post(gem_url, json=body)
            if resp.status_code >= 400:
                raise HTTPException(status_code=502, detail=f"Gemini API lỗi {resp.status_code}: {resp.text[:220]}")
            data = resp.json()
            raw_out = (
                data.get("candidates", [{}])[0]
                .get("content", {})
                .get("parts", [{}])[0]
                .get("text", "")
            )
            return parse_llm_translation_json(raw_out, cues)

        eff_base = base_url.strip() or DEFAULT_LLM_BASE_URL
        if not eff_base:
            eff_base = "https://api.groq.com/openai/v1" if eff_key.startswith("gsk_") else "https://api.openai.com/v1"
        eff_base = eff_base.rstrip("/")
        eff_model = model_name.strip() or DEFAULT_LLM_MODEL or (
            "llama-3.3-70b-versatile" if "groq" in eff_base else "gpt-4o-mini"
        )
        resp = await client.post(
            f"{eff_base}/chat/completions",
            headers={"Authorization": f"Bearer {eff_key}"},
            json={
                "model": eff_model,
                "temperature": 0.25,
                "messages": [
                    {"role": "system", "content": DONGHUA_TRANSLATION_PROMPT},
                    {"role": "user", "content": user_prompt},
                ],
            },
        )
        if resp.status_code >= 400:
            raise HTTPException(status_code=502, detail=f"LLM API lỗi {resp.status_code}: {resp.text[:220]}")
        data = resp.json()
        raw_out = data.get("choices", [{}])[0].get("message", {}).get("content", "")
        return parse_llm_translation_json(raw_out, cues)


async def synthesize_edge_tts_clip(text: str, voice_name: str, rate: str, out_mp3: Path) -> None:
    clean = re.sub(r"\s+", " ", text).strip()
    if not clean:
        return
    async with TTS_SEMAPHORE:
        comm = edge_tts.Communicate(clean, voice_name, rate=rate or "+10%")
        await comm.save(str(out_mp3))


@app.get("/health")
def health() -> Dict[str, Any]:
    return {
        "ok": True,
        "ffmpegAvailable": shutil.which("ffmpeg") is not None,
        "localWhisperAvailable": is_local_whisper_available(),
        "defaultWhisperModel": DEFAULT_WHISPER_MODEL,
        "defaultLlmModel": DEFAULT_LLM_MODEL or "auto",
        "voices": {"female": EDGE_VOICE_FEMALE, "male": EDGE_VOICE_MALE},
    }


@app.post("/v1/dub/chunk")
async def dub_chunk(req: DubChunkRequest) -> Dict[str, Any]:
    if not req.m3u8Url.strip().lower().startswith(("http://", "https://")):
        raise HTTPException(status_code=400, detail="m3u8Url phải bắt đầu bằng http:// hoặc https://")

    cache_key = compute_chunk_cache_key(
        req.movieSlug,
        req.m3u8Url,
        req.episodeNum,
        req.startSec,
        req.durationSec,
        req.voice,
    )
    chunk_dir = CACHE_DIR / cache_key
    manifest_path = chunk_dir / "manifest.json"
    if manifest_path.exists():
        cached_payload = json.loads(manifest_path.read_text(encoding="utf-8"))
        cached_payload["cached"] = True
        return cached_payload

    lock = CHUNK_LOCKS.setdefault(cache_key, asyncio.Lock())
    async with lock:
        if manifest_path.exists():
            cached_payload = json.loads(manifest_path.read_text(encoding="utf-8"))
            cached_payload["cached"] = True
            return cached_payload

        with tempfile.TemporaryDirectory(prefix="hh3d_dub_") as tmpdir:
            wav_path = Path(tmpdir) / "chunk.wav"
            await asyncio.to_thread(
                extract_audio_chunk_ffmpeg,
                req.m3u8Url,
                req.headers,
                req.startSec,
                req.durationSec,
                wav_path,
            )
            asr_cues = await run_asr_whisper(
                wav_path=wav_path,
                source_lang=req.sourceLang,
                api_key=req.whisperApiKey,
                base_url=req.whisperBaseUrl,
                model_name=req.whisperModel,
            )

        if not asr_cues:
            empty_res = {
                "status": "ok",
                "cached": False,
                "chunkStartSec": req.startSec,
                "chunkDurationSec": req.durationSec,
                "cues": [],
            }
            chunk_dir.mkdir(parents=True, exist_ok=True)
            manifest_path.write_text(json.dumps(empty_res, ensure_ascii=False), encoding="utf-8")
            return empty_res

        translated_map = await translate_cues_with_llm(
            cues=asr_cues,
            api_key=req.llmApiKey,
            base_url=req.llmBaseUrl,
            model_name=req.llmModel,
        )

        chunk_dir.mkdir(parents=True, exist_ok=True)
        voice_name = resolve_edge_voice(req.voice)
        offset_ms = req.startSec * 1000
        out_cues: List[Dict[str, Any]] = []

        async def _build_cue(cue: Dict[str, Any]) -> Dict[str, Any]:
            cid = int(cue["id"])
            vi_text = translated_map.get(cid, cue["text"]).strip()
            clip_filename = f"cue_{cid}.mp3"
            clip_path = chunk_dir / clip_filename
            if vi_text:
                await synthesize_edge_tts_clip(vi_text, voice_name, req.speechRate, clip_path)
            return {
                "id": cid,
                "startMs": offset_ms + int(cue["startMs"]),
                "endMs": offset_ms + int(cue["endMs"]),
                "sourceText": cue["text"],
                "viText": vi_text,
                "audioUrl": f"/v1/dub/audio/{cache_key}/{clip_filename}" if clip_path.exists() else "",
            }

        out_cues = await asyncio.gather(*(_build_cue(c) for c in asr_cues))
        out_cues.sort(key=lambda item: item["startMs"])

        result_payload = {
            "status": "ok",
            "cached": False,
            "chunkStartSec": req.startSec,
            "chunkDurationSec": req.durationSec,
            "cues": out_cues,
        }
        manifest_path.write_text(json.dumps(result_payload, ensure_ascii=False, indent=2), encoding="utf-8")
        return result_payload


@app.post("/v1/sub/translate")
async def translate_subtitles(req: TranslateSubRequest) -> Dict[str, Any]:
    raw_cues = [{"id": c.id, "startMs": c.startMs, "endMs": c.endMs, "text": c.text} for c in req.cues]
    translated_map: Dict[int, str] = {}
    for i in range(0, len(raw_cues), 35):
        batch = raw_cues[i:i + 35]
        translated_map.update(
            await translate_cues_with_llm(
                cues=batch,
                api_key=req.llmApiKey,
                base_url=req.llmBaseUrl,
                model_name=req.llmModel,
            )
        )
    out = [
        {
            "id": c["id"],
            "startMs": c["startMs"],
            "endMs": c["endMs"],
            "sourceText": c["text"],
            "viText": translated_map.get(c["id"], c["text"]),
        }
        for c in raw_cues
    ]
    return {"status": "ok", "cues": out}


@app.get("/v1/dub/audio/{cache_key}/{filename}")
def get_dub_audio(cache_key: str, filename: str) -> FileResponse:
    if not re.fullmatch(r"[a-zA-Z0-9_-]{4,96}", cache_key):
        raise HTTPException(status_code=400, detail="cache_key không hợp lệ")
    if not re.fullmatch(r"cue_\d+\.mp3", filename):
        raise HTTPException(status_code=400, detail="filename không hợp lệ")
    target = (CACHE_DIR / cache_key / filename).resolve()
    if not str(target).startswith(str(CACHE_DIR.resolve())) or not target.exists():
        raise HTTPException(status_code=404, detail="Không tìm thấy đoạn âm thanh")
    return FileResponse(target, media_type="audio/mpeg", filename=filename)
