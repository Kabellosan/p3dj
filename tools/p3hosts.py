"""Find every song in a P3 morning show, and the moment the hosts are back, from the audio itself.

Beta for P3 DJ Forfra. The song log (p3songlog.py) only knows when P3's song *info* changes,
which lags the audio and doesn't say when the hosts start talking again. This script downloads
the show from DR's own stream (DR keeps about a week of it), runs the free, open-source
speech/music detector inaSpeechSegmenter on it, and writes where the music is.

"Hosts are back" = the first clear speech after a song, so a host talking over the end of a
song counts as back (that's what the detector calls speech, even with music underneath).

Writes songlog/YYYY-MM-DD-audio.json:
  {"version": 1, "songs": [{"start": "...Z", "end": "...Z"}, ...], "made": "...Z"}
Times are DR-stream times (the same clock Forfra plays on), not P3's song-info times.

Usage: python tools/p3hosts.py [YYYY-MM-DD | catch-up] [HH:MM-HH:MM] [--out DIR]
       (no date = catch-up: every weekday show of the past 6 days that has no file yet)
"""
from __future__ import annotations

import concurrent.futures as cf
import datetime as dt
import json
import re
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path
from zoneinfo import ZoneInfo

BASE = "https://drliveradio2.akamaized.net/hls/live/2118698/p3/"
SEG = 1024 * 320 / 48000          # every DR segment is 6.8267 s
CPH = ZoneInfo("Europe/Copenhagen")
CHUNK = 527                       # segments per detector run (~1 hour)
MIN_SONG_S = 60                   # shorter music is a jingle or a bed, not a song
SPEECH_BLIP_S = 1.5               # shorter "speech" inside music is a sung line
DEFAULT_SPAN = "05:55-10:10"   # Copenhagen time
GAP_S = 3.0                       # silence/noise this short inside music is still the song


def iso(t: float) -> str:
    return dt.datetime.fromtimestamp(t, dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def get(url: str, tries: int = 4) -> bytes:
    for i in range(tries):
        try:
            return urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "p3dj-hosts"}), timeout=30).read()
        except Exception:
            if i == tries - 1:
                raise
    return b""


def anchor() -> tuple[float, int]:
    """A (time, segment number) pair from DR's live playlist, to work out where any second is."""
    pl = get(BASE + "playlist-96000.m3u8").decode()
    m = re.findall(r"#EXT-X-PROGRAM-DATE-TIME:(\S+)\s*\n(?:#[^\n]*\n)*?[^#\n]*seg_96000-0*(\d+)\.ts", pl)
    if not m:
        raise SystemExit("Couldn't read DR's stream.")
    t, s = m[-1]
    return dt.datetime.fromisoformat(t.replace("Z", "+00:00")).timestamp(), int(s)


def seg_url(s: int) -> str:
    return f"{BASE}{s // 2000 + 1:05d}/seg_96000-{s:08d}.ts"


def detect(wav: Path, seg) -> list[tuple[str, float, float]]:
    return [(lab, float(a), float(b)) for lab, a, b in seg(str(wav))]


def songs_from(parts: list[tuple[str, float, float]]) -> list[tuple[float, float]]:
    """Detector labels (music / speech / noise / noEnergy) -> song stretches."""
    parts = sorted(parts, key=lambda p: p[1])
    # Short speech between music is a sung line; short silence or noise inside music is the song.
    cleaned = []
    for i, (lab, a, b) in enumerate(parts):
        prev = parts[i - 1][0] if i else None
        nxt = parts[i + 1][0] if i + 1 < len(parts) else None
        short = (b - a) < (SPEECH_BLIP_S if lab == "speech" else GAP_S)
        if lab != "music" and short and prev == "music" and nxt == "music":
            lab = "music"
        cleaned.append((lab, a, b))
    out: list[list[float]] = []
    for lab, a, b in cleaned:
        if lab != "music":
            continue
        if out and a - out[-1][1] < 0.5:
            out[-1][1] = b
        else:
            out.append([a, b])
    return [(a, b) for a, b in out if b - a >= MIN_SONG_S]


def run(day: dt.date, span: str, out_dir: Path, seg) -> Path:
    a, b = (dt.datetime.combine(day, dt.time.fromisoformat(x), CPH).timestamp() for x in span.split("-"))
    b = min(b, dt.datetime.now(dt.timezone.utc).timestamp() - 30)
    t0, s0 = anchor()
    first, last = s0 + int((a - t0) // SEG), s0 + int((b - t0) // SEG)
    seg_time = lambda s: t0 + (s - s0) * SEG
    print(f"{day}: {span}, {last - first + 1} segments", flush=True)

    parts: list[tuple[str, float, float]] = []
    with tempfile.TemporaryDirectory() as tmp, cf.ThreadPoolExecutor(8) as pool:
        for c in range(first, last + 1, CHUNK):
            nums = range(c, min(c + CHUNK, last + 1))
            ts, wav = Path(tmp, "chunk.ts"), Path(tmp, "chunk.wav")
            ts.write_bytes(b"".join(pool.map(lambda s: get(seg_url(s)), nums)))
            subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", str(ts), "-ac", "1", "-ar", "16000", str(wav)], check=True)
            start = seg_time(c)
            parts += [(lab, start + x, start + y) for lab, x, y in detect(wav, seg)]
            print(f"  {dt.datetime.fromtimestamp(start, CPH):%H:%M} done", flush=True)

    songs = songs_from(parts)
    for x, y in songs:
        print(f"  song {dt.datetime.fromtimestamp(x, CPH):%H:%M:%S} - {dt.datetime.fromtimestamp(y, CPH):%H:%M:%S} ({y - x:.0f} s)")
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / f"{day.isoformat()}-audio.json"
    path.write_text(json.dumps({
        "version": 1,
        "made": iso(dt.datetime.now(dt.timezone.utc).timestamp()),
        "songs": [{"start": iso(x), "end": iso(y)} for x, y in songs],
    }, indent=0))
    print(f"{len(songs)} songs -> {path}", flush=True)
    return path


def main() -> None:
    args = sys.argv[1:]
    out_dir = Path("songlog")
    if "--out" in args:
        i = args.index("--out"); out_dir = Path(args[i + 1]); del args[i:i + 2]
    span = DEFAULT_SPAN
    if len(args) > 1:
        span = args[1]
    if args and args[0] != "catch-up":
        days = [dt.date.fromisoformat(args[0])]
    else:
        # Every weekday show from the past 6 days that's over and not done yet. GitHub can start
        # scheduled jobs many hours late; DR keeps about a week, so a late run still works.
        now = dt.datetime.now(CPH)
        end = dt.time.fromisoformat(span.split("-")[1])
        days = [d for d in (now.date() - dt.timedelta(n) for n in range(6, -1, -1))
                if d.weekday() < 5 and not (out_dir / f"{d.isoformat()}-audio.json").exists()
                and dt.datetime.combine(d, end, CPH) < now]
    if not days:
        print("Nothing to do."); return
    from inaSpeechSegmenter import Segmenter  # imported late: it's slow to load
    seg = Segmenter(vad_engine="smn", detect_gender=False)
    for d in days:
        run(d, span, out_dir, seg)


if __name__ == "__main__":
    main()
