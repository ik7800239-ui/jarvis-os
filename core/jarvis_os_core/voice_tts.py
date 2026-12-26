"""Zero-dependency Neural Voice Engine for JarvisOS Desktop, Linux .deb & CLI.

Supports:
  1. ElevenLabs Studio Hindi/Hinglish Voices (Viraj / Bunty / Laksh) when API key exists
  2. Free Zero-Key Microsoft Edge Online Neural TTS v2 (Sec-MS-GEC v2 CS64 + SHA-256)
     streaming MP3 + exact WordBoundary timestamps using pure Python stdlib.
"""

from __future__ import annotations

import base64
import hashlib
import http.client
import io
import json
import os
import re
import shutil
import socket
import ssl
import struct
import subprocess
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
import uuid
import wave
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
CHROMIUM_FULL_VERSION = "143.0.3650.75"
SEC_MS_GEC_VERSION = f"2-{CHROMIUM_FULL_VERSION}"
WIN_EPOCH_SEC = 11644473600.0

ELEVENLABS_VOICES: dict[str, dict[str, str]] = {
    "K24eC7JpUgk8zMtQYrpV": {"name": "Viraj AI Narration", "role": "Deep Suspense / Cinema Hindi & Hinglish (Default)"},
    "7b9mYhmnp0y2qSH1FnBL": {"name": "Bunty AI Characters", "role": "Energetic Desi Promo / Comedy & Banter"},
    "nwuvEDGFwpyogO4zlBHp": {"name": "Laksh AI Storyteller", "role": "Warm Emotional Hindi Narrative"},
}
DEFAULT_ELEVENLABS_VOICE_ID = "K24eC7JpUgk8zMtQYrpV"
DEFAULT_EDGE_VOICE = "hi-IN-MadhurNeural"

SHERPA_BASE_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/"
OFFLINE_VOICE_PACKS: dict[str, dict[str, Any]] = {
    "piper_rohan": {
        "label": "Piper Hindi Rohan (Male INT8)",
        "archive": "vits-piper-hi_IN-rohan-medium-int8.tar.bz2",
        "dir": "vits-piper-hi_IN-rohan-medium-int8",
        "model": "hi_IN-rohan-medium.onnx",
        "voices": "",
        "engine": "piper",
        "sid": 0,
        "female": False,
        "size_mb": 20,
    },
    "piper_priyamvada": {
        "label": "Piper Hindi Priyamvada (Female INT8)",
        "archive": "vits-piper-hi_IN-priyamvada-medium-int8.tar.bz2",
        "dir": "vits-piper-hi_IN-priyamvada-medium-int8",
        "model": "hi_IN-priyamvada-medium.onnx",
        "voices": "",
        "engine": "piper",
        "sid": 0,
        "female": True,
        "size_mb": 20,
    },
    "piper_pratham": {
        "label": "Piper Hindi Pratham (Fast INT8)",
        "archive": "vits-piper-hi_IN-pratham-medium-int8.tar.bz2",
        "dir": "vits-piper-hi_IN-pratham-medium-int8",
        "model": "hi_IN-pratham-medium.onnx",
        "voices": "",
        "engine": "piper",
        "sid": 0,
        "female": False,
        "size_mb": 20,
    },
    "kokoro_omega": {
        "label": "Kokoro-82M Hindi Male (hm_omega)",
        "archive": "kokoro-int8-multi-lang-v1_1.tar.bz2",
        "dir": "kokoro-int8-multi-lang-v1_1",
        "model": "model.int8.onnx",
        "voices": "voices.bin",
        "engine": "kokoro",
        "sid": 33,
        "female": False,
        "size_mb": 140,
    },
    "kokoro_alpha": {
        "label": "Kokoro-82M Hindi Female (hf_alpha)",
        "archive": "kokoro-int8-multi-lang-v1_1.tar.bz2",
        "dir": "kokoro-int8-multi-lang-v1_1",
        "model": "model.int8.onnx",
        "voices": "voices.bin",
        "engine": "kokoro",
        "sid": 31,
        "female": True,
        "size_mb": 140,
    },
}

_SHA256_K = (
    0x428A2F98, 0x71374491, 0xB5C0FBCF, 0xE9B5DBA5, 0x3956C25B, 0x59F111F1, 0x923F82A4, 0xAB1C5ED5,
    0xD807AA98, 0x12835B01, 0x243185BE, 0x550C7DC3, 0x72BE5D74, 0x80DEB1FE, 0x9BDC06A7, 0xC19BF174,
    0xE49B69C1, 0xEFBE4786, 0x0FC19DC6, 0x240CA1CC, 0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
    0x983E5152, 0xA831C66D, 0xB00327C8, 0xBF597FC7, 0xC6E00BF3, 0xD5A79147, 0x06CA6351, 0x14292967,
    0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13, 0x650A7354, 0x766A0ABB, 0x81C2C92E, 0x92722C85,
    0xA2BFE8A1, 0xA81A664B, 0xC24B8B70, 0xC76C51A3, 0xD192E819, 0xD6990624, 0xF40E3585, 0x106AA070,
    0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5, 0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
    0x748F82EE, 0x78A5636F, 0x84C87814, 0x8CC70208, 0x90BEFFFA, 0xA4506CEB, 0xBEF9A3F7, 0xC67178F2,
)
_SHA256_INIT_H = (
    0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A,
    0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19,
)
_SHA256_SALT_STATE = (
    0xFD9FBEA2, 0x91243CE7, 0xBE499094, 0xCD2E1E0A,
    0x6C006F49, 0x04BD35AB, 0xFEB0A7E4, 0x03EFFBD2,
)
_SHA256_SALT_SCHED = (
    0xEB24BF9E, 0x1558691F, 0xA0C09EE2, 0x0CFA32BA, 0xA622EE8C, 0xD1DD9491, 0xC0DD25A0,
    0xF9E70AB6, 0xF0C31573, 0x7058CE4E, 0x7188E606, 0x00E5AB33, 0xD258B060, 0x72766564,
)
_SHA256_ADJUST = 0xC9DC06A7
_SHA256_SIG0_ADJ = 0x059C0B80
_SHA256_SIG1_ADJ = 0x000B92C0
_CS64_COEFF = (
    0xE82E91B1, 0x44DE24C6, 0x3BEB65BC, 0xC89C5933, 0x8D1EC211, 0x314EF5D5, 0xE92491B1,
    0xF0A5B9D5, 0x06064CF3, 0xDA79FA60, 0xBED20560, 0x89F9C9F8, 0x35FA38C6, 0xCB49E3C6,
)
_CS64_OFFSET = (
    0xB32700D0, 0x88DFF51D, 0x29514038, 0xB328CBDF, 0xD405B4D5, 0x26E55F3C, 0x607801C6,
    0x82B2C1FB, 0xFA51A3DA, 0x207CC464, 0x3C3C74F3, 0xD2D14B61, 0xBB04A2C1, 0xC5626167,
)
_CS64_FACTOR = 0x82893933
_CS64_ADJ0 = 0xF2F90B1A
_CS64_ADJ1 = 0x0B1A0000
_M32 = 0xFFFFFFFF


def _rotr(v: int, n: int) -> int:
    v &= _M32
    return ((v >> n) | (v << (32 - n))) & _M32


def _rol16(v: int) -> int:
    v &= _M32
    return ((v << 16) | (v >> 16)) & _M32


def _sigma0(v: int) -> int:
    v &= _M32
    return (_rotr(v, 7) ^ _rotr(v, 18) ^ (v >> 3)) & _M32


def _sigma1(v: int) -> int:
    v &= _M32
    return (_rotr(v, 17) ^ _rotr(v, 19) ^ (v >> 10)) & _M32


def _expand_schedule(w: list[int], first_word: int) -> None:
    for i in range(first_word, 64):
        w[i] = (_sigma1(w[i - 2]) + w[i - 7] + _sigma0(w[i - 15]) + w[i - 16]) & _M32


def _sha256_rounds(state: list[int] | tuple[int, ...], w: list[int], first_round: int) -> list[int]:
    a, b, c, d, e, f, g, h = [x & _M32 for x in state]
    for i in range(first_round, 64):
        k = _SHA256_ADJUST if (i == 14 and first_round == 14) else _SHA256_K[i]
        s1 = _rotr(e, 6) ^ _rotr(e, 11) ^ _rotr(e, 25)
        ch = (e & f) ^ ((~e) & g)
        t1 = (h + s1 + ch + k + w[i]) & _M32
        s0 = _rotr(a, 2) ^ _rotr(a, 13) ^ _rotr(a, 22)
        maj = (a & b) ^ (a & c) ^ (b & c)
        t2 = (s0 + maj) & _M32
        h, g, f, e, d, c, b, a = g, f, e, (d + t1) & _M32, c, b, a, (t1 + t2) & _M32
    return [a, b, c, d, e, f, g, h]


def _sha256_init(d7: bytes) -> list[int]:
    w = [0] * 64
    w[14] = ((d7[0] << 16) | (d7[1] << 8) | d7[2]) & _M32
    w[15] = ((d7[3] << 24) | (d7[4] << 16) | (d7[5] << 8) | d7[6]) & _M32
    for i in range(16, 30):
        val = _SHA256_SALT_SCHED[i - 16]
        if i - 2 >= 14:
            val = (val + ((_sigma1(w[i - 2]) ^ _SHA256_SIG1_ADJ) if i == 16 else _sigma1(w[i - 2]))) & _M32
        if i - 7 >= 14:
            val = (val + w[i - 7]) & _M32
        if i - 15 >= 14:
            val = (val + ((_sigma0(w[i - 15]) ^ _SHA256_SIG0_ADJ) if i == 29 else _sigma0(w[i - 15]))) & _M32
        w[i] = val
    w[30] = (_sigma1(w[28]) + w[23] + _sigma0(w[15]) + w[14] + _SHA256_ADJUST - _SHA256_K[14]) & _M32
    _expand_schedule(w, 31)
    working = _sha256_rounds(_SHA256_SALT_STATE, w, 14)
    return [(_SHA256_INIT_H[i] + working[i]) & _M32 for i in range(8)]


def _custom_sha256(data: bytes) -> bytes:
    total_len = 57 + len(data)
    pad_zeros = (((55 - total_len) % 64) + 64) % 64
    padded = bytearray(data[7:])
    padded.append(0x80)
    padded.extend(b"\x00" * pad_zeros)
    padded.extend(struct.pack(">Q", total_len * 8))
    state = _sha256_init(data)
    w = [0] * 64
    for off in range(0, len(padded), 64):
        for i in range(16):
            w[i] = struct.unpack_from(">I", padded, off + i * 4)[0]
        _expand_schedule(w, 16)
        working = _sha256_rounds(state, w, 0)
        state = [(state[i] + working[i]) & _M32 for i in range(8)]
    return struct.pack(">8I", *state)


def _cs64_digest(data: bytes, digest: bytes) -> tuple[int, int]:
    k_a, k_b = struct.unpack_from("<II", digest, 0)
    key_a = (k_a | 1) & _M32
    key_b = (k_b | 1) & _M32
    fac_a = (key_a * _CS64_FACTOR) & _M32
    fac_b = (key_b * _CS64_FACTOR) & _M32

    tmp = b"\x00" + data
    pad_len = (-len(tmp)) % 4
    tmp += b"\x00" * pad_len
    word_cnt = len(tmp) // 4
    if word_cnt % 2 != 0:
        tmp += b"\x00\x00\x00\x00"
        word_cnt += 1
    d_words = list(struct.unpack(f"<{word_cnt}I", tmp))

    terms: list[int] = []
    offsets: list[int] = []
    for i in range(14):
        terms.append((_CS64_COEFF[i] * (fac_a if (i & 1) == 0 else fac_b)) & _M32)
        offsets.append(_CS64_OFFSET[i])
    for i, w in enumerate(d_words):
        term = (w * (key_a if (i & 1) == 0 else key_b)) & _M32
        off = (_rol16(w) * (0xEF0569FB if (i & 1) == 0 else 0xC31713DB)) & _M32
        if i == 0:
            term = (term + _CS64_ADJ0 * fac_a) & _M32
            off = (off + _CS64_ADJ1) & _M32
        terms.append(term)
        offsets.append(off)

    swap_acc = swap_last = state = acc = 0
    for i in range(0, len(terms), 2):
        x, y = terms[i], terms[i + 1]
        t = _rol16(offsets[i] + x)
        q = (t * 0x76F50F34) & _M32
        swap_acc = (swap_acc + _rol16(q) * 0xC3EFEA97 + q) & _M32

        t = _rol16(offsets[i + 1] + y)
        q = (t * 0x1881CE3C) & _M32
        swap_last = (_rol16(q) * 0x35BD1EC9 + q) & _M32
        swap_acc = (swap_acc + swap_last) & _M32

        state = (state * key_a + x) & _M32
        state = (_rol16(state) * 0xCF98B111) & _M32
        state = (_rol16(state) * 0x87085B9F) & _M32
        state = (_rol16(state) * 0x12CEB96D) & _M32
        state = (_rol16(state) * 0x257E1D83) & _M32
        acc = (acc + state) & _M32

        t = (state * key_b + y) & _M32
        t = (_rol16(t) * 0xA27416F5) & _M32
        t = (_rol16(t) * 0xD38396FF) & _M32
        state = (_rol16(_rol16(t) * 0x7C932B89) * 0xBFA49F69) & _M32
        acc = (acc + state) & _M32
    return (swap_last ^ state) & _M32, (swap_acc ^ acc) & _M32


def generate_sec_ms_gec_v2(unix_ts_sec: float | None = None) -> str:
    ts = float(unix_ts_sec if unix_ts_sec is not None else time.time())
    ticks = ts + WIN_EPOCH_SEC
    ticks -= ticks % 300.0
    ticks_100ns = int(round(ticks * 1e7))
    data = f"{ticks_100ns}{TRUSTED_CLIENT_TOKEN}".encode("ascii")
    digest = _custom_sha256(data)
    c0, c1 = _cs64_digest(data, digest)
    cs_bytes = struct.pack("<II", c0, c1)
    return f"{cs_bytes.hex().upper()}-{digest.hex().upper()}"


def _xml_esc(s: str) -> str:
    return (
        str(s)
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace('"', "&quot;")
        .replace("'", "&apos;")
    )


def _ws_recv_frame(sock: ssl.SSLSocket) -> tuple[int, bytes]:
    hdr = b""
    while len(hdr) < 2:
        chunk = sock.recv(2 - len(hdr))
        if not chunk:
            raise EOFError("WS EOF")
        hdr += chunk
    op = hdr[0] & 0x0F
    masked = (hdr[1] & 0x80) != 0
    length = hdr[1] & 0x7F
    if length == 126:
        ext = b""
        while len(ext) < 2:
            ext += sock.recv(2 - len(ext))
        length = struct.unpack(">H", ext)[0]
    elif length == 127:
        ext = b""
        while len(ext) < 8:
            ext += sock.recv(8 - len(ext))
        length = struct.unpack(">Q", ext)[0]
    mask = b""
    if masked:
        while len(mask) < 4:
            mask += sock.recv(4 - len(mask))
    payload = bytearray()
    while len(payload) < length:
        chunk = sock.recv(length - len(payload))
        if not chunk:
            raise EOFError("WS payload EOF")
        payload.extend(chunk)
    if masked:
        for i in range(length):
            payload[i] ^= mask[i & 3]
    return op, bytes(payload)


def _ws_send_text(sock: ssl.SSLSocket, text: str) -> None:
    data = text.encode("utf-8")
    mask = os.urandom(4)
    hdr = bytearray([0x81])
    n = len(data)
    if n < 126:
        hdr.append(0x80 | n)
    elif n < 65536:
        hdr.append(0x80 | 126)
        hdr.extend(struct.pack(">H", n))
    else:
        hdr.append(0x80 | 127)
        hdr.extend(struct.pack(">Q", n))
    hdr.extend(mask)
    masked = bytes(b ^ mask[i & 3] for i, b in enumerate(data))
    sock.sendall(bytes(hdr) + masked)


def synthesize_edge_mp3(
    text: str,
    voice: str = DEFAULT_EDGE_VOICE,
    rate_pct: int = 104,
    pitch_pct: int = 100,
    timeout: int = 14,
) -> tuple[bytes, list[dict[str, Any]], str]:
    clean = re.sub(r"\s+", " ", re.sub(r"https?://\S+", " ", str(text or ""))).strip()[:1200]
    if not clean:
        return b"", [], "empty_text"
    rate_off = max(-40, min(50, int(rate_pct) - 100))
    pitch_off = max(-30, min(30, int(pitch_pct) - 100))
    rate_str = f"+{rate_off}%" if rate_off >= 0 else f"{rate_off}%"
    pitch_str = f"+{pitch_off}Hz" if pitch_off >= 0 else f"{pitch_off}Hz"

    req_id = uuid.uuid4().hex
    muid = os.urandom(16).hex().upper()
    gec = generate_sec_ms_gec_v2()
    ws_path = (
        f"/consumer/speech/synthesize/readaloud/edge/v1"
        f"?TrustedClientToken={TRUSTED_CLIENT_TOKEN}"
        f"&ConnectionId={req_id}"
        f"&Sec-MS-GEC={gec}"
        f"&Sec-MS-GEC-Version={SEC_MS_GEC_VERSION}"
    )
    ws_key = base64.b64encode(os.urandom(16)).decode("ascii")
    ctx = ssl.create_default_context()
    try:
        raw_sock = socket.create_connection(("speech.platform.bing.com", 443), timeout=timeout)
        sock = ctx.wrap_socket(raw_sock, server_hostname="speech.platform.bing.com")
        sock.settimeout(timeout)
        try:
            hs = (
                f"GET {ws_path} HTTP/1.1\r\n"
                "Host: speech.platform.bing.com\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                f"Sec-WebSocket-Key: {ws_key}\r\n"
                "Sec-WebSocket-Version: 13\r\n"
                "Origin: chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold\r\n"
                f"Cookie: muid={muid};\r\n"
                f"User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/{CHROMIUM_FULL_VERSION} Safari/537.36 Edg/{CHROMIUM_FULL_VERSION}\r\n\r\n"
            )
            sock.sendall(hs.encode("ascii"))
            buf = b""
            while b"\r\n\r\n" not in buf and len(buf) < 16384:
                buf += sock.recv(2048)
            if b"101 " not in buf.split(b"\r\n", 1)[0]:
                return b"", [], buf[:120].decode("latin1", errors="replace")

            ts_str = datetime.now(timezone.utc).strftime("%a %b %d %Y %H:%M:%S GMT+0000 (Coordinated Universal Time)")
            cfg = (
                f"X-Timestamp:{ts_str}\r\n"
                "Content-Type:application/json; charset=utf-8\r\n"
                "Path:speech.config\r\n\r\n"
                '{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"true"},'
                '"outputFormat":"audio-24khz-96kbitrate-mono-mp3"}}}}\r\n'
            )
            _ws_send_text(sock, cfg)

            lang_match = re.match(r"^([a-z]{2}-[A-Z]{2})-", voice)
            xml_lang = lang_match.group(1) if lang_match else "hi-IN"
            ssml = (
                f"<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='{xml_lang}'>"
                f"<voice name='{_xml_esc(voice)}'><prosody pitch='{pitch_str}' rate='{rate_str}'>"
                f"{_xml_esc(clean)}</prosody></voice></speak>"
            )
            _ws_send_text(
                sock,
                f"X-RequestId:{req_id}\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:{ts_str}\r\nPath:ssml\r\n\r\n{ssml}",
            )

            mp3 = bytearray()
            words: list[dict[str, Any]] = []
            while True:
                op, pl = _ws_recv_frame(sock)
                if op == 8:
                    break
                if op == 1:
                    msg_s = pl.decode("utf-8", errors="replace")
                    if "Path:audio.metadata" in msg_s and "\r\n\r\n" in msg_s:
                        try:
                            meta_obj = json.loads(msg_s.split("\r\n\r\n", 1)[1])
                            for item in meta_obj.get("Metadata", []):
                                if item.get("Type") != "WordBoundary":
                                    continue
                                d = item.get("Data") or {}
                                word = str((d.get("text") or {}).get("Text") or "").strip()
                                if not word:
                                    continue
                                off = float(d.get("Offset", 0)) / 1e7
                                dur = max(0.08, float(d.get("Duration", 2500000)) / 1e7)
                                words.append({"word": word, "start": off, "end": off + dur})
                        except Exception:
                            pass
                    elif "Path:turn.end" in msg_s:
                        break
                elif op == 2 and len(pl) >= 2:
                    hlen = struct.unpack(">H", pl[:2])[0]
                    if 2 + hlen < len(pl):
                        mp3.extend(pl[2 + hlen :])
            return bytes(mp3), words, "" if mp3 else "no_audio"
        finally:
            try:
                sock.close()
            except Exception:
                pass
    except Exception as exc:
        return b"", [], str(exc)


def synthesize_elevenlabs_mp3(
    api_key: str,
    text: str,
    voice_id: str = DEFAULT_ELEVENLABS_VOICE_ID,
    timeout: int = 20,
) -> tuple[bytes, str]:
    vid = (voice_id or DEFAULT_ELEVENLABS_VOICE_ID).strip()
    key = (api_key or "").strip()
    if not key:
        return b"", "no_key"
    for model_id in ("eleven_multilingual_v2", "eleven_flash_v2_5"):
        url = f"https://api.elevenlabs.io/v1/text-to-speech/{vid}?output_format=mp3_44100_128"
        body = json.dumps({
            "text": str(text)[:1600],
            "model_id": model_id,
            "voice_settings": {"stability": 0.42, "similarity_boost": 0.80, "style": 0.32, "use_speaker_boost": True},
        }).encode("utf-8")
        req = urllib.request.Request(
            url, data=body, method="POST",
            headers={"xi-api-key": key, "Content-Type": "application/json", "Accept": "audio/mpeg"},
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                data = r.read()
                if len(data) > 512:
                    return data, ""
        except Exception as exc:
            last_err = str(exc)
    return b"", last_err if "last_err" in locals() else "elevenlabs_failed"


def estimate_word_timings(text: str, total_dur: float) -> list[dict[str, Any]]:
    toks = [w for w in re.split(r"\s+", str(text or "").strip()) if w]
    if not toks or total_dur <= 0.1:
        return []
    weights = [max(2.0, len(t) + 1.2) for t in toks]
    tot = sum(weights)
    usable = max(0.2, total_dur - 0.12)
    cur = 0.05
    out = []
    for t, w in zip(toks, weights):
        wd = usable * (w / tot)
        out.append({"word": t, "start": cur, "end": cur + wd})
        cur += wd
    return out


def offline_tts_root() -> Path:
    base = Path(os.environ.get("JARVIS_OS_HOME", Path.home() / ".jarvis-os"))
    return base / "offline_tts"


def _find_pack_dir(pack_id: str) -> Path | None:
    spec = OFFLINE_VOICE_PACKS.get(pack_id)
    if not spec:
        return None
    for parent in (
        offline_tts_root(),
        Path.home() / ".jarvis-os" / "offline_tts",
        Path("/sdcard/Download/jarvis_offline_tts"),
    ):
        cand = parent / spec["dir"]
        if (cand / spec["model"]).is_file() and (cand / "tokens.txt").is_file():
            if spec["engine"] == "kokoro" and not (cand / spec["voices"]).is_file():
                continue
            return cand
    return None


def get_offline_voice_status() -> dict[str, Any]:
    packs = []
    any_inst = False
    for pid, spec in OFFLINE_VOICE_PACKS.items():
        pdir = _find_pack_dir(pid)
        inst = pdir is not None
        if inst:
            any_inst = True
        packs.append({
            "id": pid,
            "label": spec["label"],
            "engine": spec["engine"],
            "size_mb": spec["size_mb"],
            "female": spec["female"],
            "installed": inst,
            "path": str(pdir) if pdir else "",
        })
    return {"ok": True, "any_installed": any_inst, "packs": packs}


def download_offline_voice_pack(pack_id: str = "piper_rohan") -> dict[str, Any]:
    spec = OFFLINE_VOICE_PACKS.get(pack_id) or OFFLINE_VOICE_PACKS["piper_rohan"]
    existing = _find_pack_dir(pack_id if pack_id in OFFLINE_VOICE_PACKS else "piper_rohan")
    if existing:
        return {"ok": True, "pack_id": pack_id, "path": str(existing), "cached": True}
    root = offline_tts_root()
    root.mkdir(parents=True, exist_ok=True)
    url = SHERPA_BASE_URL + spec["archive"]
    with tempfile.TemporaryDirectory() as td:
        arc = Path(td) / spec["archive"]
        req = urllib.request.Request(url, headers={"User-Agent": "JarvisOS/8.0"})
        with urllib.request.urlopen(req, timeout=180) as resp:
            arc.write_bytes(resp.read())
        stage = Path(td) / "stage"
        stage.mkdir(parents=True, exist_ok=True)
        with tarfile.open(arc, "r:bz2") as tf:
            # Guard against path traversal before extracting cleanly
            base_resolved = stage.resolve()
            for member in tf.getmembers():
                target = (stage / member.name).resolve()
                if not str(target).startswith(str(base_resolved)):
                    raise ValueError(f"Unsafe tar member path: {member.name}")
            tf.extractall(stage)
        extracted = stage / spec["dir"]
        if not extracted.is_dir():
            kids = [k for k in stage.iterdir() if k.is_dir()]
            if kids:
                extracted = kids[0]
        dest = root / spec["dir"]
        if dest.exists():
            shutil.rmtree(dest, ignore_errors=True)
        shutil.move(str(extracted), str(dest))
    return {"ok": (dest / spec["model"]).is_file(), "pack_id": pack_id, "path": str(dest)}


def _float_pcm_to_wav_bytes(samples: list[float] | Any, sample_rate: int) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(int(sample_rate or 22050))
        frames = bytearray()
        for v in samples:
            iv = max(-32767, min(32767, int(round(float(v) * 32767.0))))
            frames.extend(struct.pack("<h", iv))
        wf.writeframes(bytes(frames))
    return buf.getvalue()


def synthesize_local_neural(
    text: str,
    provider_hint: str = "",
    edge_voice: str = DEFAULT_EDGE_VOICE,
) -> tuple[bytes, list[dict[str, Any]], str]:
    clean = re.sub(r"\s+", " ", str(text or "")).strip()[:1600]
    if not clean:
        return b"", [], "empty"
    hint = (provider_hint or "").lower()
    female = any(k in (edge_voice or "").lower() for k in ("swara", "neerja", "kore", "aoede", "female", "priyamvada", "alpha"))

    # 1. Local Kokoro FastAPI HTTP daemon on 127.0.0.1:8880 if running
    if "kokoro" in hint or not hint:
        try:
            k_voice = "hf_alpha" if female else "hm_omega"
            req = urllib.request.Request(
                "http://127.0.0.1:8880/v1/audio/speech",
                data=json.dumps({"model": "kokoro", "input": clean, "voice": k_voice, "response_format": "mp3"}).encode("utf-8"),
                method="POST",
                headers={"Content-Type": "application/json"},
            )
            with urllib.request.urlopen(req, timeout=2.0) as resp:
                data = resp.read()
                if len(data) > 512:
                    return data, estimate_word_timings(clean, max(1.0, len(clean) / 13.0)), "kokoro_local_http"
        except Exception:
            pass

    # Choose best installed offline Sherpa-ONNX / Piper / Kokoro pack
    pref_order = (
        ["kokoro_alpha", "kokoro_omega"] if "kokoro" in hint else
        (["piper_priyamvada", "piper_rohan", "piper_pratham"] if female else ["piper_rohan", "piper_pratham", "piper_priyamvada"])
    )
    for pid in list(OFFLINE_VOICE_PACKS.keys()):
        if pid not in pref_order:
            pref_order.append(pid)

    chosen_id = ""
    chosen_dir: Path | None = None
    for pid in pref_order:
        pdir = _find_pack_dir(pid)
        if pdir:
            chosen_id = pid
            chosen_dir = pdir
            break

    # 2. sherpa_onnx Python module (CPU, 2 threads for Core 2 Duo / 2GB RAM safety)
    if chosen_dir is not None and chosen_id:
        spec = OFFLINE_VOICE_PACKS[chosen_id]
        espeak_dir = str(chosen_dir / "espeak-ng-data") if (chosen_dir / "espeak-ng-data").is_dir() else ""
        try:
            import sherpa_onnx  # type: ignore

            if spec["engine"] == "kokoro":
                lexs = ",".join(str(p) for p in sorted(chosen_dir.glob("lexicon*.txt")))
                mcfg = sherpa_onnx.OfflineTtsModelConfig(
                    kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(
                        model=str(chosen_dir / spec["model"]),
                        voices=str(chosen_dir / spec["voices"]),
                        tokens=str(chosen_dir / "tokens.txt"),
                        data_dir=espeak_dir,
                        lexicon=lexs,
                        lang="hi",
                    ),
                    num_threads=2,
                    provider="cpu",
                )
            else:
                mcfg = sherpa_onnx.OfflineTtsModelConfig(
                    vits=sherpa_onnx.OfflineTtsVitsModelConfig(
                        model=str(chosen_dir / spec["model"]),
                        tokens=str(chosen_dir / "tokens.txt"),
                        data_dir=espeak_dir,
                    ),
                    num_threads=2,
                    provider="cpu",
                )
            tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=mcfg, max_num_sentences=2))
            ga = tts.generate(clean, sid=int(spec["sid"]), speed=1.0)
            if ga and len(ga.samples) > 400:
                wav_b = _float_pcm_to_wav_bytes(ga.samples, ga.sample_rate)
                dur = len(ga.samples) / float(max(8000, ga.sample_rate))
                return wav_b, estimate_word_timings(clean, dur), f"sherpa_{chosen_id}"
        except Exception:
            pass

        # 3. sherpa-onnx-offline-tts CLI binary fallback
        sherpa_cli = shutil.which("sherpa-onnx-offline-tts")
        if sherpa_cli:
            try:
                with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as tf:
                    out_wav = Path(tf.name)
                cmd = [sherpa_cli, f"--num-threads=2", f"--sid={spec['sid']}", f"--output-filename={out_wav}"]
                if spec["engine"] == "kokoro":
                    cmd += [
                        f"--kokoro-model={chosen_dir / spec['model']}",
                        f"--kokoro-voices={chosen_dir / spec['voices']}",
                        f"--kokoro-tokens={chosen_dir / 'tokens.txt'}",
                    ]
                    if espeak_dir:
                        cmd.append(f"--kokoro-data-dir={espeak_dir}")
                else:
                    cmd += [
                        f"--vits-model={chosen_dir / spec['model']}",
                        f"--vits-tokens={chosen_dir / 'tokens.txt'}",
                    ]
                    if espeak_dir:
                        cmd.append(f"--vits-data-dir={espeak_dir}")
                cmd.append(clean)
                subprocess.run(cmd, capture_output=True, timeout=25, check=False)
                if out_wav.is_file() and out_wav.stat().st_size > 1000:
                    data = out_wav.read_bytes()
                    out_wav.unlink(missing_ok=True)
                    return data, estimate_word_timings(clean, max(1.0, len(data) / 44100.0)), f"sherpa_cli_{chosen_id}"
                out_wav.unlink(missing_ok=True)
            except Exception:
                pass

        # 4. piper CLI binary fallback for Piper .onnx
        piper_cli = shutil.which("piper")
        if piper_cli and spec["engine"] == "piper":
            try:
                with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as tf:
                    out_wav = Path(tf.name)
                subprocess.run(
                    [piper_cli, "--model", str(chosen_dir / spec["model"]), "--output_file", str(out_wav)],
                    input=clean.encode("utf-8"),
                    capture_output=True,
                    timeout=20,
                    check=False,
                )
                if out_wav.is_file() and out_wav.stat().st_size > 1000:
                    data = out_wav.read_bytes()
                    out_wav.unlink(missing_ok=True)
                    return data, estimate_word_timings(clean, max(1.0, len(data) / 44100.0)), f"piper_{chosen_id}"
                out_wav.unlink(missing_ok=True)
            except Exception:
                pass

    return b"", [], "local_neural_unavailable"


def synthesize_best_voice(
    text: str,
    vault: Any = None,
    db: Any = None,
    voice_id: str = "",
    edge_voice: str = "",
) -> tuple[bytes, list[dict[str, Any]], str]:
    el_key = ""
    if vault is not None:
        try:
            for plat in ("elevenlabs", "mcp:elevenlabs"):
                sec = vault.get_platform_secret(plat) or {}
                if sec.get("token"):
                    el_key = str(sec["token"]).strip()
                    break
        except Exception:
            pass
    t_prov = str(db.get_setting("tts_provider", "auto_neural") if db else "auto_neural").strip().lower()
    vid = voice_id or (db.get_setting("elevenlabs_voice_id", DEFAULT_ELEVENLABS_VOICE_ID) if db else DEFAULT_ELEVENLABS_VOICE_ID)
    ev = edge_voice or (db.get_setting("jarvis_voice_name", DEFAULT_EDGE_VOICE) if db else DEFAULT_EDGE_VOICE)
    if not str(ev).endswith("Neural"):
        ev = DEFAULT_EDGE_VOICE

    if any(t_prov.startswith(p) for p in ("sherpa", "piper", "kokoro", "offline_neural")):
        loc_b, loc_w, loc_p = synthesize_local_neural(text, provider_hint=t_prov, edge_voice=ev)
        if len(loc_b) > 512:
            return loc_b, loc_w, loc_p

    if el_key and ("auto" in t_prov or "elevenlabs" in t_prov):
        mp3, err = synthesize_elevenlabs_mp3(el_key, text, vid)
        if len(mp3) > 512:
            return mp3, [], "elevenlabs"

    mp3, words, err = synthesize_edge_mp3(text, voice=ev)
    if len(mp3) > 256:
        return mp3, words, "edge_neural"

    loc_b, loc_w, loc_p = synthesize_local_neural(text, provider_hint=t_prov, edge_voice=ev)
    if len(loc_b) > 512:
        return loc_b, loc_w, loc_p
    return b"", [], err or "offline"
