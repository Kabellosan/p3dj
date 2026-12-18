"""Find every song in a P3 morning show, and the moment the hosts are back, from the audio itself.

For P3 DJ Forfra. P3's song info lags the audio and doesn't say when the hosts start talking
again. This script reads the show from DR's own stream (DR keeps about a week of it), runs the
free, open-source speech/music detector inaSpeechSegmenter on it, and writes where the music is.

"Hosts are back" = the first clear speech after a song, so a host talking over the end of a
song counts as back (the detector calls that speech, even with music underneath).

Writes songlog/YYYY-MM-DD-audio.json:
  {"version": 1, "until": "...Z", "done": bool, "made": "...Z",
   "songs": [{"start": "...Z", "end": "...Z" or null}, ...]}
Times are DR-stream times (the clock Forfra plays on). "until" is how far the audio has been
checked; a song still playing at that point has end null. While the show is on, the file is
updated every few minutes, a few minutes behind live.

Usage:
  python tools/p3hosts.py              # auto: follow today's show live, and catch up on missed days
  python tools/p3hosts.py YYYY-MM-DD [HH:MM-HH:MM] [--out DIR] [--no-push]
"""
from __future__ import annotations

import concurrent.futures as cf
import datetime as dt
import json
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path
from zoneinfo import ZoneInfo

BASE = "https://drliveradio2.akamaized.net/hls/live/2118698/p3/"
SEG = 1024 * 320 / 48000          # every DR segment is 6.8267 s
CPH = ZoneInfo("Europe/Copenhagen")
SHOW = ("05:55", "10:10")         # Copenhagen time
CHUNK = 527                       # segments per detector run (~1 hour)
OVERLAP_S = 60                    # each round re-checks this much before where the last one stopped
ROUND_S = 150                     # while live: check new audio this often
LIVE_LAG_S = 25                   # DR's newest segments may not exist yet
MIN_SONG_S = 60                   # shorter music is a jingle or a bed, not a song
SPEECH_BLIP_S = 1.5               # shorter "speech" inside music is a sung line
GAP_S = 3.0                       # silence/noise this short inside music is still the song
WAIT_MAX_S = 90 * 60              # GitHub jobs stop after 6 h; the show takes 4 h 15
RELAY_FROM_S = 14 * 3600          # a run this close to the next show keeps a chain of runs going until it
RELAY_NAP_S = int(5.5 * 3600)     # each link runs at most this long in all (catching up counts)
STARTED = time.time()
RELAY_EXIT = 75                   # exit code: "start a fresh run of me"


def iso(t: float) -> str:
    return dt.datetime.fromtimestamp(t, dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def ts(s: str) -> float:
    return dt.datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp()


def hm(t: float) -> str:
    return f"{dt.datetime.fromtimestamp(t, CPH):%H:%M:%S}"


def get(url: str, tries: int = 4) -> bytes:
    for i in range(tries):
        try:
            return urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "p3dj-hosts"}), timeout=30).read()
        except Exception:
            if i == tries - 1:
                raise
            time.sleep(2)
    return b""


class Stream:
    """DR's stream: which segment holds which second."""

    def __init__(self) -> None:
        pl = get(BASE + "playlist-96000.m3u8").decode()
        m = re.findall(r"#EXT-X-PROGRAM-DATE-TIME:(\S+)\s*\n(?:#[^\n]*\n)*?[^#\n]*seg_96000-0*(\d+)\.ts", pl)
        if not m:
            raise SystemExit("Couldn't read DR's stream.")
        self.t0, self.s0 = ts(m[-1][0]), int(m[-1][1])
        self.pool = cf.ThreadPoolExecutor(8)

    def seg_at(self, t: float) -> int:
        return self.s0 + int((t - self.t0) // SEG)

    def seg_time(self, s: int) -> float:
        return self.t0 + (s - self.s0) * SEG

    @staticmethod
    def url(s: int) -> str:
        return f"{BASE}{s // 2000 + 1:05d}/seg_96000-{s:08d}.ts"

    def fetch(self, s: int) -> bytes:
        try:
            return get(self.url(s))
        except urllib.error.HTTPError as e:
            if e.code != 404:
                raise
            print(f"  segment {s} missing in DR's archive", flush=True)
            return b""

    def detect(self, a: float, b: float, seg) -> tuple[list[tuple[str, float, float]], float, float]:
        """Run the detector on [a, b). Returns labelled parts and the exact span covered."""
        first, last = self.seg_at(a), self.seg_at(b) - 1
        parts: list[tuple[str, float, float]] = []
        with tempfile.TemporaryDirectory() as tmp:
            for c in range(first, last + 1, CHUNK):
                nums = range(c, min(c + CHUNK, last + 1))
                ts_file, wav = Path(tmp, "chunk.ts"), Path(tmp, "chunk.wav")
                data = list(self.pool.map(self.fetch, nums))
                # DR's archive has the odd missing segment: stand in a neighbour so the times stay right.
                if not any(data):
                    raise IOError("DR's stream has no audio here")
                for i in range(len(data)):
                    if not data[i]:
                        data[i] = data[i - 1] if i and data[i - 1] else next(x for x in data[i:] if x)
                ts_file.write_bytes(b"".join(data))
                subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", str(ts_file), "-ac", "1", "-ar", "16000", str(wav)], check=True)
                start = self.seg_time(c)
                parts += [(lab, start + float(x), start + float(y)) for lab, x, y in seg(str(wav))]
        return parts, self.seg_time(first), self.seg_time(last + 1)


def songs_from(parts: list[tuple[str, float, float]], until: float) -> list[dict]:
    """Detector labels (music / speech / noise / noEnergy) -> songs. A song still on at `until` has end None."""
    parts = sorted(parts, key=lambda p: p[1])
    cleaned = []
    for i, (lab, a, b) in enumerate(parts):
        prev = parts[i - 1][0] if i else None
        nxt = parts[i + 1][0] if i + 1 < len(parts) else None
        short = (b - a) < (SPEECH_BLIP_S if lab == "speech" else GAP_S)
        if lab != "music" and short and prev == "music" and nxt in ("music", None):
            lab = "music"   # a sung line, or a short gap inside the song
        cleaned.append((lab, a, b))
    runs: list[list[float]] = []
    for lab, a, b in cleaned:
        if lab != "music":
            continue
        if runs and a - runs[-1][1] < 0.5:
            runs[-1][1] = b
        else:
            runs.append([a, b])
    out = []
    for a, b in runs:
        open_end = b >= until - GAP_S
        # Music still playing at the checked edge only counts once it has run a full minute, so a
        # jingle after the ads isn't mistaken for a song before the hosts come in.
        if b - a >= MIN_SONG_S:
            out.append({"start": iso(a), "end": None if open_end else iso(b)})
    return out


def push(path: Path, msg: str) -> None:
    subprocess.run(["git", "add", str(path)], check=True)
    if subprocess.run(["git", "diff", "--cached", "--quiet"]).returncode == 0:
        return
    subprocess.run(["git", "commit", "-q", "-m", msg], check=True)
    for _ in range(5):
        if subprocess.run(["git", "push", "-q"]).returncode == 0:
            return
        subprocess.run(["git", "pull", "-q", "--rebase"])
        time.sleep(3)
    print("Couldn't push, will try again next round.", file=sys.stderr)


def run_day(day: dt.date, span: tuple[str, str], out_dir: Path, seg, live: bool, do_push: bool) -> None:
    a, b = (dt.datetime.combine(day, dt.time.fromisoformat(x), CPH).timestamp() for x in span)
    path = out_dir / f"{day.isoformat()}-audio.json"
    out_dir.mkdir(parents=True, exist_ok=True)
    stream = Stream()
    parts: list[tuple[str, float, float]] = []
    done_to = a
    # Picking up after an earlier run: keep its finished songs, re-check from the last open one.
    if path.exists():
        old = json.loads(path.read_text())
        if old.get("done"):
            print(f"{day}: already done."); return
        keep = [s for s in old["songs"] if s["end"]]
        if keep:
            done_to = ts(keep[-1]["end"]) + 1
            parts = [("music", ts(s["start"]), ts(s["end"])) for s in keep]
    print(f"{day}: {span[0]}-{span[1]}, from {hm(done_to)}{' (live)' if live else ''}", flush=True)

    while True:
        now = time.time()
        upto = min(b, now - LIVE_LAG_S)
        if upto - done_to > 20:
            cut = max(a, done_to - OVERLAP_S) if done_to > a else a
            new, x, y = stream.detect(cut, upto, seg)
            parts = [(lab, p, min(q, x)) for lab, p, q in parts if p < x] + new
            done_to = y
            finished = done_to >= b - SEG
            songs = songs_from(parts, done_to)
            path.write_text(json.dumps({"version": 1, "until": iso(done_to), "done": finished,
                                        "made": iso(time.time()), "songs": songs}, indent=0))
            last = songs[-1] if songs else None
            print(f"  checked to {hm(done_to)}: {len(songs)} songs"
                  + (f", last {hm(ts(last['start']))}-{hm(ts(last['end'])) if last['end'] else 'still on'}" if last else ""), flush=True)
            if do_push:
                push(path, f"P3 songs found in the audio {day}")
            if finished:
                for s in songs:
                    print(f"  song {hm(ts(s['start']))} - {hm(ts(s['end'])) if s['end'] else '?'}")
                return
        if not live:
            return
        time.sleep(ROUND_S)


def main() -> None:
    args = sys.argv[1:]
    out_dir = Path("songlog")
    if "--out" in args:
        i = args.index("--out"); out_dir = Path(args[i + 1]); del args[i:i + 2]
    do_push = "--no-push" not in args
    args = [x for x in args if x != "--no-push"]
    span = tuple(args[1].split("-")) if len(args) > 1 else SHOW

    holder: list = []
    def seg():   # the detector is slow to load, so only once there's work
        if not holder:
            from inaSpeechSegmenter import Segmenter
            holder.append(Segmenter(vad_engine="smn", detect_gender=False))
        return holder[0]

    if args:
        day = dt.date.fromisoformat(args[0])
        now = dt.datetime.now(CPH)
        live = day == now.date() and now < dt.datetime.combine(day, dt.time.fromisoformat(span[1]), CPH)
        return run_day(day, span, out_dir, seg(), live, do_push)

    # Auto. GitHub starts scheduled jobs here hours late, so runs come hourly and the script decides.
    def pending(d: dt.date) -> bool:
        p = out_dir / f"{d.isoformat()}-audio.json"
        return not p.exists() or not json.loads(p.read_text()).get("done")

    now = dt.datetime.now(CPH)
    today = now.date()
    show_end = lambda d: dt.datetime.combine(d, dt.time.fromisoformat(SHOW[1]), CPH)
    # 1. Shows that are over and not done: the past 6 days (DR keeps about a week) and today.
    for n in range(6, -1, -1):
        d = today - dt.timedelta(n)
        if d.weekday() < 5 and pending(d) and show_end(d) <= now:
            try:
                run_day(d, SHOW, out_dir, seg(), False, do_push)
            except Exception as e:   # one bad day mustn't stop the live run for the next show
                print(f"{d}: failed ({e}), will retry next run.", flush=True)
    # 2. The next show (today's if it isn't over): follow it if it's on or close, else hand over.
    day = today if now < show_end(today) else today + dt.timedelta(1)
    while day.weekday() >= 5:
        day += dt.timedelta(1)
    if not pending(day):
        print("Nothing more to do."); return
    start = dt.datetime.combine(day, dt.time.fromisoformat(SHOW[0]), CPH)
    end = dt.datetime.combine(day, dt.time.fromisoformat(SHOW[1]), CPH)
    wait = (start - dt.datetime.now(CPH)).total_seconds()
    if wait > WAIT_MAX_S:
        if wait > RELAY_FROM_S:
            print(f"Next show ({day}) starts in {wait / 3600:.1f} h. A later run will pick it up."); return
        nap = max(0, min(wait - WAIT_MAX_S, RELAY_NAP_S - (time.time() - STARTED)))
        print(f"Next show ({day}) starts in {wait / 3600:.1f} h. Sleeping {nap / 3600:.1f} h, then handing over to a fresh run.", flush=True)
        time.sleep(nap)
        sys.exit(RELAY_EXIT)   # the workflow starts a new run (GitHub ends any job after 6 h)
    if wait > 0:
        print(f"Waiting {wait / 60:.0f} min for the show.", flush=True)
        time.sleep(wait)
    run_day(day, SHOW, out_dir, seg(), dt.datetime.now(CPH) < end, do_push)
    print("Nothing more to do.")


if __name__ == "__main__":
    main()
