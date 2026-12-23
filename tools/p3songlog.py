"""Log every now-playing change on P3 with exact UTC times.

P3 DJ Forfra plays the morning show from the start using DR's own stream, and
needs to know when each song starts and ends. P3's stream announces songs as
"/ Artist - Title" and switches back to the show text when the hosts return.

The hosts detector (tools/p3hosts.py) runs this alongside itself during the morning show.

Writes songlog/YYYY-MM-DD.json (Copenhagen date) as a list of
{"t": "2026-12-04T05:03:12.345Z", "title": "..."} and commits it every few
minutes so the app can read it while the show is still on.
"""
from __future__ import annotations

import datetime as dt
import json
import subprocess
import sys
import time
import urllib.request
from pathlib import Path
from zoneinfo import ZoneInfo

STREAM = "https://live-icy.dr.dk/A/A05H.mp3"
CPH = ZoneInfo("Europe/Copenhagen")


def utc_now() -> str:
    return dt.datetime.now(dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def commit(path: Path, msg: str) -> None:
    subprocess.run(["git", "add", str(path)], check=True)
    if subprocess.run(["git", "diff", "--cached", "--quiet"]).returncode == 0:
        return
    subprocess.run(["git", "commit", "-q", "-m", msg], check=True)
    for _ in range(4):
        if subprocess.run(["git", "push", "-q"]).returncode == 0:
            return
        time.sleep(5)


def save(path: Path, events: list[dict]) -> None:
    """In one go, so whoever commits or reads the file never gets half of it."""
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(events, ensure_ascii=False, indent=0))
    tmp.replace(path)


def main(start_local: str, end_local: str, out_dir: str = "songlog", push: bool = True) -> None:
    today = dt.datetime.now(CPH).date()
    start = dt.datetime.combine(today, dt.time.fromisoformat(start_local), CPH)
    end = dt.datetime.combine(today, dt.time.fromisoformat(end_local), CPH)
    now = dt.datetime.now(CPH)
    if now >= end:
        print("Show window already over, nothing to do."); return
    if (start - now).total_seconds() > 3600:
        print("Too early (this is the other daylight-saving run), exiting."); return
    while dt.datetime.now(CPH) < start:
        time.sleep(5)

    path = Path(out_dir) / f"{today.isoformat()}.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    events = json.loads(path.read_text()) if path.exists() else []
    last = events[-1]["title"] if events else None
    last_commit = time.time()
    print(f"Logging P3 until {end:%H:%M} into {path}", flush=True)

    while dt.datetime.now(CPH) < end:
        try:
            req = urllib.request.Request(STREAM, headers={"Icy-MetaData": "1", "User-Agent": "p3dj-songlog"})
            r = urllib.request.urlopen(req, timeout=20)
            metaint = int(r.headers["icy-metaint"])
            while dt.datetime.now(CPH) < end:
                if len(r.read(metaint)) < metaint:
                    raise IOError("stream ended")
                n = r.read(1)[0] * 16
                if n:
                    raw = r.read(n).rstrip(b"\0").decode("utf-8", "replace")
                    title = raw.split("StreamTitle='", 1)[-1].rsplit("';", 1)[0].strip()
                    if title != last:
                        events.append({"t": utc_now(), "title": title})
                        print(events[-1]["t"], title[:80], flush=True)
                        last = title
                        save(path, events)
                if push and time.time() - last_commit > 120:
                    commit(path, f"P3 song log {today}")
                    last_commit = time.time()
        except Exception as e:
            print(f"stream error: {e}, reconnecting", file=sys.stderr, flush=True)
            time.sleep(3)
    save(path, events)
    if push:
        commit(path, f"P3 song log {today} (final)")


if __name__ == "__main__":
    main(*sys.argv[1:3], push="--no-push" not in sys.argv)
