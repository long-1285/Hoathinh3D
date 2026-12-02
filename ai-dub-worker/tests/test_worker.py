from fastapi.testclient import TestClient
import main


def test_compute_chunk_cache_key_and_headers():
    key1 = main.compute_chunk_cache_key("tien-nghich", "https://cdn.site/master.m3u8", 12, 40, 40, "female")
    key2 = main.compute_chunk_cache_key("tien-nghich", "https://cdn.site/master.m3u8", 12, 40, 40, "female")
    key3 = main.compute_chunk_cache_key("tien-nghich", "https://cdn.site/master.m3u8", 12, 40, 40, "male")
    assert key1 == key2
    assert key1 != key3
    assert "tien-nghich_ep12_40_40_" in key1

    hdrs = main.format_ffmpeg_headers({"Referer": "https://yanhh3d.you/", "User-Agent": "Test\r\nBad"})
    assert "Referer: https://yanhh3d.you/\r\n" in hdrs
    assert "User-Agent: TestBad\r\n" in hdrs


def test_parse_llm_translation_json_handles_fenced_and_missing():
    cues = [
        {"id": 0, "text": "Dao huu xin dung buoc"},
        {"id": 1, "text": "Fallback line"},
    ]
    raw = '```json\n[{"id": 0, "vi": "Đạo hữu xin dừng bước!"}]\n```'
    parsed = main.parse_llm_translation_json(raw, cues)
    assert parsed[0] == "Đạo hữu xin dừng bước!"
    assert parsed[1] == "Fallback line"


def test_health_and_audio_path_traversal_blocked():
    client = TestClient(main.app)
    res = client.get("/health")
    assert res.status_code == 200
    body = res.json()
    assert body["ok"] is True
    assert body["voices"]["female"] == main.EDGE_VOICE_FEMALE

    bad_key = client.get("/v1/dub/audio/..bad/cue_0.mp3")
    assert bad_key.status_code == 400
    bad_file = client.get("/v1/dub/audio/valid_key_1234/secret.txt")
    assert bad_file.status_code == 400
