"""Find every song in P3's shows, and the moment the hosts are back, from the audio itself.

For P3 DJ Forfra. P3's song info lags the audio and doesn't say when the hosts start talking
again. This script reads the show from DR's own stream (DR keeps about a week of it), runs the
free, open-source speech/music detector inaSpeechSegmenter on it, and writes where the music is.

"Hosts are back" = the first clear speech after a song, so a host talking over the end of a
song counts as back (the detector calls that speech, even with music underneath).

Writes songlog/YYYY-MM-DD-audio.json (the weekday morning show) and YYYY-MM-DD-day-audio.json
(the rest of the day, weekends included):
  {"version": 1, "until": "...Z", "done": bool, "made": "...Z",
   "songs": [{"start": "...Z", "end": "...Z" or null}, ...]}
Times are DR-stream times (the clock Forfra plays on). "until" is how far the audio has been
checked; a song still playing at that point has end null. The morning show and Friday's Lange
Fredag are followed live, a few minutes behind. The rest is caught up on whenever a run is awake.

While the morning show is on, P3's song titles are noted too (tools/p3songlog.py, YYYY-MM-DD.json), so
the app knows which song is which and can skip the ones you've skipped before.

Also writes songlog/shows.json: P3's shows of the past week and tomorrow, from DR's public
schedule page, so the app can offer them by name.

Usage:
  python tools/p3hosts.py              # auto: follow the live shows, and catch up on the past week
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
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path
from zoneinfo import ZoneInfo

import p3songlog

BASE = "https://drliveradio2.akamaized.net/hls/live/2118698/p3/"
SEG = 1024 * 320 / 48000          # every DR segment is 6.8267 s
CPH = ZoneInfo("Europe/Copenhagen")
SHOW = ("05:55", "10:10")         # weekday mornings, Copenhagen time
DAY = ("10:05", "22:05")          # the rest of a weekday (starts early so a song across 10:10 is whole)
WEEKEND = ("06:00", "22:05")
FREDAG = ("15:55", "18:05")       # Lange Fredag, Fridays: followed live inside the DAY file
SCHEDULE = "https://www.dr.dk/lyd/p3/"
NOT_SHOWS = {"P3 Musik", "P3 Nyheder", "Nyhedsoverblik"}   # music only, or a few minutes of news
CHUNK = 527                       # segments per detector run (~1 hour)
OVERLAP_S = 60                    # each round re-checks this much before where the last one stopped
ROUND_S = 150                     # while live: check new audio this often
LIVE_LAG_S = 25                   # DR's newest segments may not exist yet
MIN_SONG_S = 60                   # shorter music is a jingle or a bed, not a song
SPEECH_BLIP_S = 1.5               # shorter "speech" inside music is a sung line
GAP_S = 3.0                       # silence/noise this short inside music is still the song
BATCH_S = 2 * 3600                # when catching up: save after this much audio
WAIT_MAX_S = 90 * 60              # GitHub jobs stop after 6 h; the show takes 4 h 15
CATCH_UP_EVERY_S = 3600           # while waiting for the next live show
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


def push(path: Path, msg: str, *also: Path) -> None:
    subprocess.run(["git", "add", str(path), *(str(p) for p in also if p.exists())], check=True)
    if subprocess.run(["git", "diff", "--cached", "--quiet"]).returncode == 0:
        return
    subprocess.run(["git", "commit", "-q", "-m", msg], check=True)
    for _ in range(5):
        if subprocess.run(["git", "push", "-q"]).returncode == 0:
            return
        subprocess.run(["git", "pull", "-q", "--rebase"])
        time.sleep(3)
    print("Couldn't push, will try again next round.", file=sys.stderr)


def at(day: dt.date, hhmm: str) -> float:
    return dt.datetime.combine(day, dt.time.fromisoformat(hhmm), CPH).timestamp()


def run_day(day: dt.date, span: tuple[str, str], out_dir: Path, seg, live: bool, do_push: bool,
            name: str = "audio", live_to: float = 0, stop_at: float = float("inf")) -> None:
    """Check one file's span. live: keep following until its end (or live_to). stop_at: leave the rest for later."""
    a, b = at(day, span[0]), at(day, span[1])
    path = out_dir / f"{day.isoformat()}-{name}.json"
    out_dir.mkdir(parents=True, exist_ok=True)
    stream = Stream()
    titles = out_dir / f"{day.isoformat()}.json"
    if live and name == "audio":     # the titles are only on air once, so note them alongside. push() below saves them
        threading.Thread(target=p3songlog.main, args=(*span, str(out_dir), False), daemon=True).start()
    parts: list[tuple[str, float, float]] = []
    done_to = a
    # Picking up after an earlier run: keep its finished songs, re-check from the last open one.
    if path.exists():
        old = json.loads(path.read_text())
        if old.get("done"):
            print(f"{day}: already done."); return
        keep = [s for s in old["songs"] if s["end"]]
        parts = [("music", ts(s["start"]), ts(s["end"])) for s in keep]
        # A song may have begun just before the edge without counting yet, so step back 5 minutes.
        still_on = [ts(s["start"]) - 5 for s in old["songs"] if not s["end"]]
        done_to = max([a, min([ts(old["until"]) - 300] + still_on)] + [ts(s["end"]) + 1 for s in keep])
    print(f"{day} {name}: {span[0]}-{span[1]}, from {hm(done_to)}{' (live)' if live else ''}", flush=True)

    while True:
        now = time.time()
        if now >= stop_at:
            print("  Stopping here, the rest comes later."); return
        upto = min(b, now - LIVE_LAG_S, done_to + BATCH_S)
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
                push(path, f"P3 songs found in the audio {day}", titles)
            if finished:
                for s in songs:
                    print(f"  song {hm(ts(s['start']))} - {hm(ts(s['end'])) if s['end'] else '?'}")
                return
            if done_to < (b - SEG if b < now - 60 else now - 600):
                continue               # still catching up
        if not live or (live_to and done_to >= live_to - SEG):
            return
        time.sleep(ROUND_S)


def write_shows(out_dir: Path, do_push: bool) -> None:
    """P3's shows from a week ago to tomorrow, from the data in DR's public schedule pages."""
    path = out_dir / "shows.json"
    today = dt.datetime.now(CPH).date()
    shows: dict[str, dict] = {}
    if path.exists():
        shows = {s["start"]: s for s in json.loads(path.read_text())["shows"]}
    for n in range(-6, 2):
        day = today + dt.timedelta(n)
        try:
            page = get(SCHEDULE + day.isoformat(), tries=2).decode()
            data = json.loads(re.search(r'<script id="__NEXT_DATA__"[^>]*>(.*?)</script>', page, re.S).group(1))
            items = data["props"]["pageProps"]["schedule"]["items"]
            new = {}
            for x in items:
                title = ((x.get("series") or {}).get("title") or x["title"]).strip()
                if title in NOT_SHOWS:
                    continue
                start, end = iso(ts(x["startTime"])), iso(ts(x["endTime"]))
                new[start] = {"title": title, "episode": x["title"].strip(), "start": start, "end": end}
        except Exception as e:
            print(f"No schedule for {day} ({e!r}).", flush=True)
            continue
        lo, hi = at(day, "05:00"), at(day + dt.timedelta(1), "05:00")   # DR's radio day; the new page replaces it
        shows = {k: v for k, v in shows.items() if not lo <= ts(k) < hi} | new
    oldest = at(today - dt.timedelta(6), "00:00")
    keep = [s for _, s in sorted(shows.items()) if ts(s["start"]) >= oldest]
    if not keep or (path.exists() and json.loads(path.read_text())["shows"] == keep):
        return
    path.write_text(json.dumps({"version": 1, "made": iso(time.time()), "shows": keep}, ensure_ascii=False, indent=0))
    if do_push:
        push(path, f"P3's shows {today}")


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
    def saved(d: dt.date, name: str) -> dict:
        p = out_dir / f"{d.isoformat()}-{name}.json"
        return json.loads(p.read_text()) if p.exists() else {}

    def next_live() -> tuple[dt.date, tuple[str, str], str, float, float]:
        """The live show that's on or comes next: (date, file span, file name, start, end)."""
        day = dt.datetime.now(CPH).date()
        while True:
            options = [(SHOW, "audio", SHOW)] if day.weekday() < 5 else []
            if day.weekday() == 4:
                options.append((DAY, "day-audio", FREDAG))
            for span, name, on in options:
                start, end = at(day, on[0]), at(day, on[1])
                old = saved(day, name)
                if end > time.time() and not old.get("done") and (not old or ts(old["until"]) < end - 2 * SEG):
                    return day, span, name, start, end
            day += dt.timedelta(1)

    def catch_up(stop_at: float) -> None:
        """Check what's been on in the past week and isn't done, newest first (DR keeps about a week)."""
        today = dt.datetime.now(CPH).date()
        for n in range(7):
            d = today - dt.timedelta(n)
            files = [(SHOW, "audio"), (DAY, "day-audio")] if d.weekday() < 5 else [(WEEKEND, "day-audio")]
            for span, name in files:
                old = saved(d, name)
                have = ts(old["until"]) if old else at(d, span[0])
                over = at(d, span[1]) < time.time() - 60
                if old.get("done") or (not over and time.time() - have < 600):
                    continue
                if time.time() >= stop_at:
                    return
                try:
                    run_day(d, span, out_dir, seg(), False, do_push, name, stop_at=stop_at)
                except Exception as e:   # one bad day mustn't stop the live run for the next show
                    print(f"{d} {name}: failed ({e}), will retry next run.", flush=True)

    try:
        out_dir.mkdir(parents=True, exist_ok=True)
        write_shows(out_dir, do_push)
    except Exception as e:
        print(f"Couldn't update the list of shows: {e!r}", flush=True)

    hand_over = STARTED + RELAY_NAP_S
    while True:
        day, span, name, start, end = next_live()
        # Leave 10 minutes before a live show; a batch takes a few minutes.
        catch_up(min(start - 600, hand_over))
        wait = start - time.time()
        if wait <= WAIT_MAX_S and (wait > 0 or end > time.time()):
            break
        if wait > RELAY_FROM_S:
            print(f"Next live show ({day}) starts in {wait / 3600:.1f} h. A later run will pick it up."); return
        left = min(wait - WAIT_MAX_S, hand_over - time.time())
        if left <= 0:
            print("Handing over to a fresh run.", flush=True)
            sys.exit(RELAY_EXIT)   # the workflow starts a new run (GitHub ends any job after 6 h)
        print(f"Next live show ({day}) starts in {wait / 3600:.1f} h. Sleeping up to an hour.", flush=True)
        time.sleep(min(left + 1, CATCH_UP_EVERY_S))
    if end - STARTED > 5.8 * 3600:   # this run is too old to see the show through
        print("Handing over to a fresh run for the show.", flush=True)
        sys.exit(RELAY_EXIT)
    if wait > 0:
        print(f"Waiting {wait / 60:.0f} min for the show.", flush=True)
        time.sleep(wait)
    run_day(day, span, out_dir, seg(), True, do_push, name, live_to=end)
    # Friday: the morning show is over and Lange Fredag is still to come.
    if next_live()[3] - time.time() < RELAY_FROM_S:
        sys.exit(RELAY_EXIT)
    print("Nothing more to do.")


if __name__ == "__main__":
    main()
