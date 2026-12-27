"""Universal Video Watermark Detector & Remover (HeyGen + Any Company Logo).

Uses pure-stdlib P6 PPM frame sampling + temporal-stability / spatial-edge detection
and `ffmpeg` `delogo` perimeter interpolation (preserving original audio tracks cleanly).
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import time
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

# Normalized (x_frac, y_frac, w_frac, h_frac) corner/edge search zones
_ZONES: dict[str, tuple[float, float, float, float]] = {
    "bottom-left": (0.01, 0.80, 0.34, 0.18),
    "bottom-right": (0.65, 0.80, 0.34, 0.18),
    "top-left": (0.01, 0.02, 0.34, 0.17),
    "top-right": (0.65, 0.02, 0.34, 0.17),
    "bottom-center": (0.28, 0.83, 0.44, 0.15),
    "top-center": (0.28, 0.02, 0.44, 0.15),
}

# Known company default watermark boxes when temporal variance alone is subtle (e.g. near-static shot)
_COMPANY_ZONES: dict[str, list[tuple[float, float, float, float]]] = {
    "heygen": [(0.014, 0.80, 0.30, 0.17), (0.72, 0.85, 0.26, 0.12)],
    "invideo": [(0.68, 0.84, 0.30, 0.13), (0.02, 0.84, 0.29, 0.13)],
    "runway": [(0.70, 0.87, 0.27, 0.10)],
    "kling": [(0.72, 0.87, 0.25, 0.10), (0.02, 0.02, 0.26, 0.09)],
    "luma": [(0.68, 0.87, 0.29, 0.10)],
    "sora": [(0.68, 0.86, 0.29, 0.11), (0.02, 0.86, 0.29, 0.11)],
    "capcut": [(0.70, 0.86, 0.28, 0.11)],
    "tiktok": [(0.02, 0.04, 0.26, 0.11), (0.70, 0.85, 0.28, 0.11)],
    "ghostviral": [(0.68, 0.86, 0.29, 0.11)],
    "pictory": [(0.70, 0.86, 0.27, 0.11)],
    "varg": [(0.70, 0.86, 0.27, 0.11)],
}


def detect_company_hint(text: str = "") -> str:
    low = (text or "").lower()
    for name in _COMPANY_ZONES:
        if name in low:
            return name
    return "auto"


def probe_video_info(video_path: Path) -> tuple[int, int, float]:
    """Return (width, height, duration_sec) using ffprobe."""
    w, h, dur = 720, 1280, 6.0
    if not shutil.which("ffprobe") or not video_path.is_file():
        return w, h, dur
    try:
        r = subprocess.run(
            [
                "ffprobe", "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream=width,height:format=duration",
                "-of", "json", str(video_path),
            ],
            capture_output=True, text=True, timeout=10,
        )
        if r.returncode == 0 and r.stdout.strip():
            data = json.loads(r.stdout)
            streams = data.get("streams") or []
            if streams:
                w = max(64, int(streams[0].get("width") or w))
                h = max(64, int(streams[0].get("height") or h))
            fmt = data.get("format") or {}
            if fmt.get("duration"):
                dur = max(0.5, float(fmt["duration"]))
    except Exception:
        pass
    return w, h, dur


def _parse_ppm_frames(raw: bytes) -> list[tuple[int, int, bytes]]:
    """Parse concatenated binary P6 PPM images emitted by ffmpeg image2pipe."""
    frames: list[tuple[int, int, bytes]] = []
    pos = 0
    n = len(raw)
    while pos < n:
        if raw[pos:pos + 2] != b"P6":
            nxt = raw.find(b"P6", pos)
            if nxt < 0:
                break
            pos = nxt
        p = pos + 2
        tokens: list[bytes] = []
        while len(tokens) < 3 and p < n:
            while p < n and raw[p] in b" \t\r\n":
                p += 1
            if p < n and raw[p] == ord("#"):
                nl = raw.find(b"\n", p)
                p = (nl + 1) if nl >= 0 else n
                continue
            s = p
            while p < n and raw[p] not in b" \t\r\n#":
                p += 1
            if p > s:
                tokens.append(raw[s:p])
        if len(tokens) < 3:
            break
        # Exactly one whitespace byte separates maxval from raw RGB pixels
        if p < n and raw[p] in b" \t\r\n":
            p += 1
        try:
            fw = int(tokens[0])
            fh = int(tokens[1])
            need = fw * fh * 3
        except Exception:
            break
        if fw <= 0 or fh <= 0 or p + need > n:
            break
        frames.append((fw, fh, raw[p:p + need]))
        pos = p + need
    return frames


def _clamp_box(x: int, y: int, bw: int, bh: int, vid_w: int, vid_h: int) -> dict[str, int] | None:
    if vid_w < 24 or vid_h < 24:
        return None
    cx = max(2, min(vid_w - 14, int(x)))
    cy = max(2, min(vid_h - 14, int(y)))
    cw = max(10, min(vid_w - cx - 2, int(bw)))
    ch = max(10, min(vid_h - cy - 2, int(bh)))
    if cw < 10 or ch < 10 or cx + cw >= vid_w or cy + ch >= vid_h:
        return None
    return {"x": cx, "y": cy, "w": cw, "h": ch}


def _parse_custom_regions(regions: str, vid_w: int, vid_h: int) -> list[dict[str, int]]:
    out: list[dict[str, int]] = []
    if not regions or not regions.strip():
        return out
    low = regions.strip().lower()
    if low in _ZONES:
        zx, zy, zw, zh = _ZONES[low]
        box = _clamp_box(int(zx * vid_w), int(zy * vid_h), int(zw * vid_w), int(zh * vid_h), vid_w, vid_h)
        return [box] if box else []
    if low in _COMPANY_ZONES:
        for zx, zy, zw, zh in _COMPANY_ZONES[low]:
            box = _clamp_box(int(zx * vid_w), int(zy * vid_h), int(zw * vid_w), int(zh * vid_h), vid_w, vid_h)
            if box:
                out.append(box)
        return out
    for part in re.split(r"[;|]+", regions.strip()):
        nums = [p.strip() for p in part.split(",") if p.strip()]
        if len(nums) == 4:
            try:
                vals = [float(v) for v in nums]
                if all(0.0 <= v <= 1.0 for v in vals) and (vals[2] < 1.0 or vals[3] < 1.0):
                    box = _clamp_box(int(vals[0] * vid_w), int(vals[1] * vid_h), int(vals[2] * vid_w), int(vals[3] * vid_h), vid_w, vid_h)
                else:
                    box = _clamp_box(int(vals[0]), int(vals[1]), int(vals[2]), int(vals[3]), vid_w, vid_h)
                if box:
                    out.append(box)
            except Exception:
                pass
    return out


def _sample_analysis_frames(video_path: Path, dur: float, count: int = 6) -> list[tuple[int, int, bytes]]:
    if not shutil.which("ffmpeg"):
        return []
    fps_val = max(0.25, count / max(0.8, dur))
    try:
        r = subprocess.run(
            [
                "ffmpeg", "-v", "error", "-threads", "2", "-i", str(video_path),
                "-vf", f"fps={fps_val:.3f},scale=320:-2",
                "-vframes", str(count),
                "-vcodec", "ppm", "-f", "image2pipe", "pipe:1",
            ],
            capture_output=True, timeout=18,
        )
        if r.returncode == 0 and r.stdout:
            return _parse_ppm_frames(r.stdout)
    except Exception:
        pass
    return []


def detect_watermark_regions(
    video_path: Path,
    company: str = "auto",
    regions: str = "",
) -> tuple[int, int, list[dict[str, int]]]:
    """Detect static logo/watermark bounding boxes (x, y, w, h) across video frames."""
    vid_w, vid_h, dur = probe_video_info(video_path)
    custom = _parse_custom_regions(regions, vid_w, vid_h)
    if custom:
        return vid_w, vid_h, custom

    comp = detect_company_hint(company or str(video_path))
    frames = _sample_analysis_frames(video_path, dur, count=6)
    detected: list[dict[str, int]] = []

    if len(frames) >= 2:
        fw, fh, _ = frames[0]
        nf = len(frames)
        for zname, (zx, zy, zw, zh) in _ZONES.items():
            x0 = max(1, int(zx * fw))
            y0 = max(1, int(zy * fh))
            x1 = min(fw - 2, int((zx + zw) * fw))
            y1 = min(fh - 2, int((zy + zh) * fh))
            if x1 <= x0 + 6 or y1 <= y0 + 6:
                continue

            min_x, min_y = fw, fh
            max_x, max_y = -1, -1
            hits = 0
            f0 = frames[0][2]
            for py in range(y0, y1):
                row_off = py * fw * 3
                for px in range(x0, x1):
                    idx = row_off + px * 3
                    r0, g0, b0 = f0[idx], f0[idx + 1], f0[idx + 2]
                    l0 = (r0 * 77 + g0 * 150 + b0 * 29) >> 8
                    # Spatial edge inside frame 0 (logos/text always have sharp text strokes vs neighbors)
                    idx_l = idx - 3
                    idx_u = idx - fw * 3
                    ll = (f0[idx_l] * 77 + f0[idx_l + 1] * 150 + f0[idx_l + 2] * 29) >> 8
                    lu = (f0[idx_u] * 77 + f0[idx_u + 1] * 150 + f0[idx_u + 2] * 29) >> 8
                    edge0 = abs(l0 - ll) + abs(l0 - lu)
                    if edge0 < 24 and l0 < 185:
                        continue
                    max_t_diff = 0
                    min_edge_all = edge0
                    for k in range(1, nf):
                        fk = frames[k][2]
                        rk, gk, bk = fk[idx], fk[idx + 1], fk[idx + 2]
                        td = abs(rk - r0) + abs(gk - g0) + abs(bk - b0)
                        if td > max_t_diff:
                            max_t_diff = td
                        lk = (rk * 77 + gk * 150 + bk * 29) >> 8
                        lkl = (fk[idx_l] * 77 + fk[idx_l + 1] * 150 + fk[idx_l + 2] * 29) >> 8
                        lku = (fk[idx_u] * 77 + fk[idx_u + 1] * 150 + fk[idx_u + 2] * 29) >> 8
                        ek = abs(lk - lkl) + abs(lk - lku)
                        if ek < min_edge_all:
                            min_edge_all = ek
                    # Pixel stays stable & sharp/bright across ALL sampled timestamps -> static watermark stroke
                    if max_t_diff <= 34 and (min_edge_all >= 20 or (l0 >= 190 and max_t_diff <= 20)):
                        hits += 1
                        if px < min_x:
                            min_x = px
                        if px > max_x:
                            max_x = px
                        if py < min_y:
                            min_y = py
                        if py > max_y:
                            max_y = py

            zone_area = max(1, (x1 - x0) * (y1 - y0))
            min_hits = max(24, int(zone_area * 0.008))
            # Avoid false triggers on sparse noise or completely static solid borders
            if hits >= min_hits and hits <= int(zone_area * 0.72) and max_x > min_x + 4 and max_y > min_y + 3:
                pad_x = max(6, int((max_x - min_x) * 0.14))
                pad_y = max(5, int((max_y - min_y) * 0.22))
                sx = vid_w / float(fw)
                sy = vid_h / float(fh)
                bx = int((min_x - pad_x) * sx)
                by = int((min_y - pad_y) * sy)
                bw = int(((max_x - min_x) + pad_x * 2) * sx)
                bh = int(((max_y - min_y) + pad_y * 2) * sy)
                # Ensure minimum realistic badge width/height and cap giant accidental whole-quadrant matches
                if bw <= int(vid_w * 0.48) and bh <= int(vid_h * 0.28):
                    box = _clamp_box(bx, by, max(bw, int(vid_w * 0.08)), max(bh, int(vid_h * 0.035)), vid_w, vid_h)
                    if box:
                        detected.append(box)

    if comp in _COMPANY_ZONES:
        # Ensure primary known watermark zone for explicit providers (e.g. HeyGen/InVideo) is covered cleanly
        zx0, zy0, zw0, zh0 = _COMPANY_ZONES[comp][0]
        pbox = _clamp_box(int(zx0 * vid_w), int(zy0 * vid_h), int(zw0 * vid_w), int(zh0 * vid_h), vid_w, vid_h)
        if pbox:
            has_overlap = any(
                min(b["x"] + b["w"], pbox["x"] + pbox["w"]) > max(b["x"], pbox["x"])
                and min(b["y"] + b["h"], pbox["y"] + pbox["h"]) > max(b["y"], pbox["y"])
                for b in detected
            )
            if not has_overlap:
                detected.append(pbox)

    if not detected and comp in _COMPANY_ZONES:
        # When company is explicitly HeyGen/InVideo/etc. and scene was stationary, pick highest-edge preset
        scored: list[tuple[int, dict[str, int]]] = []
        for zx, zy, zw, zh in _COMPANY_ZONES[comp]:
            box = _clamp_box(int(zx * vid_w), int(zy * vid_h), int(zw * vid_w), int(zh * vid_h), vid_w, vid_h)
            if not box:
                continue
            energy = 1
            if frames:
                fw, fh, f0 = frames[0]
                x0 = max(1, int(zx * fw))
                y0 = max(1, int(zy * fh))
                x1 = min(fw - 2, int((zx + zw) * fw))
                y1 = min(fh - 2, int((zy + zh) * fh))
                e_sum = 0
                for py in range(y0, y1):
                    row = py * fw * 3
                    for px in range(x0, x1):
                        idx = row + px * 3
                        e_sum += abs(f0[idx] - f0[idx - 3]) + abs(f0[idx + 1] - f0[idx - 2])
                energy = e_sum
            scored.append((energy, box))
        if scored:
            scored.sort(key=lambda kv: -kv[0])
            detected.append(scored[0][1])

    # Deduplicate overlapping boxes cleanly
    merged: list[dict[str, int]] = []
    for b in detected:
        dup = False
        for m in merged:
            ix0, iy0 = max(b["x"], m["x"]), max(b["y"], m["y"])
            ix1, iy1 = min(b["x"] + b["w"], m["x"] + m["w"]), min(b["y"] + b["h"], m["y"] + m["h"])
            if ix1 > ix0 and iy1 > iy0:
                inter = (ix1 - ix0) * (iy1 - iy0)
                if inter >= 0.4 * min(b["w"] * b["h"], m["w"] * m["h"]):
                    nx0, ny0 = min(b["x"], m["x"]), min(b["y"], m["y"])
                    nx1, ny1 = max(b["x"] + b["w"], m["x"] + m["w"]), max(b["y"] + b["h"], m["y"] + m["h"])
                    clamped = _clamp_box(nx0, ny0, nx1 - nx0, ny1 - ny0, vid_w, vid_h)
                    if clamped:
                        m.update(clamped)
                    dup = True
                    break
        if not dup:
            merged.append(b)
    return vid_w, vid_h, merged[:6]


def remove_video_watermark(
    video_path_or_url: str,
    out_dir: Path | None = None,
    company: str = "auto",
    regions: str = "",
    extra_headers: dict[str, str] | None = None,
) -> dict[str, Any]:
    """Download remote video if needed, detect watermark boxes, and remove them with ffmpeg delogo."""
    raw_in = str(video_path_or_url or "").strip()
    if not raw_in:
        return {"ok": False, "error": "video_path_or_url is required"}

    dest_dir = out_dir or (Path(os.environ.get("JARVIS_OS_HOME", str(Path.home() / ".jarvis-os"))) / "media_vault")
    dest_dir.mkdir(parents=True, exist_ok=True)
    comp = detect_company_hint(f"{company} {raw_in}")

    src_path: Path
    if raw_in.startswith(("http://", "https://")):
        stamp = int(time.time())
        parsed_u = urllib.parse.urlparse(raw_in)
        base_n = Path(parsed_u.path or "video.mp4").name or f"vid_{stamp}.mp4"
        safe_n = re.sub(r"[^a-zA-Z0-9._-]", "_", base_n)
        if not safe_n.lower().endswith((".mp4", ".mov", ".webm", ".m4v")):
            safe_n += ".mp4"
        dl_path = dest_dir / f"src_{stamp}_{safe_n}"
        hdrs = {"User-Agent": "JarvisOS/8.4.0", **(extra_headers or {})}
        try:
            with urllib.request.urlopen(urllib.request.Request(raw_in, headers=hdrs), timeout=65) as r:
                blob = r.read()
            if len(blob) < 4096:
                return {"ok": False, "error": "Downloaded video too small"}
            dl_path.write_bytes(blob)
            src_path = dl_path
        except Exception as exc:
            return {"ok": False, "error": f"Failed to download video: {exc}"}
    else:
        src_path = Path(os.path.expanduser(raw_in))
        if not src_path.is_file():
            return {"ok": False, "error": f"Video file not found: {raw_in}"}

    if not shutil.which("ffmpeg"):
        return {"ok": False, "error": "ffmpeg not installed on PATH", "original_path": str(src_path)}

    vid_w, vid_h, boxes = detect_watermark_regions(src_path, company=comp, regions=regions)
    stem = re.sub(r"_clean$", "", src_path.stem)
    out_path = dest_dir / f"{stem}_clean.mp4"
    if out_path.resolve() == src_path.resolve():
        out_path = dest_dir / f"{stem}_clean_{int(time.time())}.mp4"

    if not boxes:
        # Fallback: copy cleanly into media_vault if downloaded, reporting zero watermark regions
        if out_path != src_path:
            shutil.copy2(src_path, out_path)
        return {
            "ok": True,
            "cleaned": False,
            "no_watermark_detected": True,
            "video_path": str(out_path),
            "original_path": str(src_path),
            "regions": [],
            "company_hint": comp,
            "width": vid_w,
            "height": vid_h,
        }

    delogo_chain = ",".join(f"delogo=x={b['x']}:y={b['y']}:w={b['w']}:h={b['h']}:show=0" for b in boxes)
    cmd_copy = [
        "ffmpeg", "-y", "-threads", "2", "-i", str(src_path),
        "-vf", delogo_chain,
        "-c:v", "libx264", "-preset", "veryfast", "-crf", "19", "-pix_fmt", "yuv420p",
        "-c:a", "copy", "-movflags", "+faststart",
        str(out_path),
    ]
    res = subprocess.run(cmd_copy, capture_output=True, text=True, timeout=180)
    if res.returncode != 0 or not out_path.is_file() or out_path.stat().st_size < 4096:
        cmd_aac = [
            "ffmpeg", "-y", "-threads", "2", "-i", str(src_path),
            "-vf", delogo_chain,
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "19", "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart",
            str(out_path),
        ]
        res2 = subprocess.run(cmd_aac, capture_output=True, text=True, timeout=180)
        if res2.returncode != 0 or not out_path.is_file():
            return {
                "ok": False,
                "error": (res2.stderr or res.stderr or "ffmpeg delogo failed")[-500:],
                "original_path": str(src_path),
                "regions": boxes,
            }

    thumb_path = dest_dir / f"{out_path.stem}_thumb.jpg"
    try:
        subprocess.run(
            ["ffmpeg", "-y", "-threads", "2", "-ss", "0.5", "-i", str(out_path), "-vframes", "1", "-q:v", "3", str(thumb_path)],
            capture_output=True, timeout=12,
        )
    except Exception:
        pass

    return {
        "ok": True,
        "cleaned": True,
        "video_path": str(out_path),
        "thumb_path": str(thumb_path) if thumb_path.is_file() else "",
        "original_path": str(src_path),
        "regions": boxes,
        "company_hint": comp,
        "width": vid_w,
        "height": vid_h,
    }
