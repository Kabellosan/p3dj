#!/usr/bin/env python3
"""Sends the Android app to Google Play's internal testing track (used by .github/workflows/play.yml).

    play.py next                      prints the next free version number
    play.py check                     tries every permission it can without changing anything on Play
    play.py upload FILE.aab [NOTES]   uploads the file and rolls it out to the internal testers

Needs PLAY_TOKEN, an access token with the androidpublisher scope. Nothing changes on Play until the
last step, the commit, so a run that fails halfway leaves the current test version alone.
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

PACKAGE = "io.github.kabellosan.radiodj"
TRACK = "internal"
HOST = os.environ.get("PLAY_HOST", "https://androidpublisher.googleapis.com")
APP = f"/androidpublisher/v3/applications/{PACKAGE}"


class PlayError(Exception):
    pass


def call(method, path, body=None, data=None):
    headers = {"Authorization": "Bearer " + os.environ["PLAY_TOKEN"]}
    if data is not None:
        headers["Content-Type"] = "application/octet-stream"
    elif body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    elif method == "POST":
        data = b""
    request = urllib.request.Request(HOST + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=300) as response:
            return json.loads(response.read() or b"{}")
    except urllib.error.HTTPError as e:
        text = e.read().decode(errors="replace")
        try:
            text = json.loads(text)["error"]["message"]
        except (ValueError, KeyError, TypeError):
            pass
        raise PlayError(f"Google Play said {e.code}: {text} ({method} {path.split(PACKAGE)[1]})") from None


def open_edit():
    return f"{APP}/edits/" + call("POST", f"{APP}/edits", {})["id"]


def discard(edit):
    try:
        call("DELETE", edit)
    except PlayError:
        pass   # it expires by itself


def next_version(edit):
    used = [int(b["versionCode"]) for b in call("GET", f"{edit}/bundles").get("bundles", [])]
    for track in call("GET", f"{edit}/tracks").get("tracks", []):
        for release in track.get("releases", []):
            used += [int(v) for v in release.get("versionCodes", [])]
    if not used:
        raise PlayError("found no earlier version of the app, so the next number can't be worked out")
    return max(used) + 1


def check():
    """Puts the current test release back as it is, inside edits that are never committed. A new edit
    each time, in case Google settles what the robot may do when an edit is opened."""
    deadline = time.time() + 60 * float(os.environ.get("PLAY_WAIT_MINUTES", "0"))
    while True:
        edit = open_edit()
        try:
            problems = try_all(edit, call("GET", f"{edit}/tracks/{TRACK}"))
        finally:
            discard(edit)
        if not problems:
            return
        if time.time() > deadline:
            raise PlayError("; ".join(problems))
        print("Not allowed yet, trying again in a minute:", "; ".join(problems), flush=True)
        time.sleep(60)


def try_all(edit, current):
    print("Internal testing now:", json.dumps(current))
    problems = []
    for name, args in {
        "read the app's details": ("GET", f"{edit}/details"),
        "change the test track": ("PUT", f"{edit}/tracks/{TRACK}", current),
        "check the change": ("POST", f"{edit}:validate"),
    }.items():
        try:
            call(*args)
            print("OK:", name)
        except PlayError as e:
            problems.append(f"can't {name}: {e}")
    return problems


def upload(edit, path, notes):
    with open(path, "rb") as f:
        version = call("POST", f"/upload{edit}/bundles?uploadType=media", data=f.read())["versionCode"]
    language = call("GET", f"{edit}/details").get("defaultLanguage", "en-US")

    def release(status):
        entry = {"versionCodes": [str(version)], "status": status}
        if notes:
            entry["releaseNotes"] = [{"language": language, "text": notes[:500]}]
        call("PUT", f"{edit}/tracks/{TRACK}", {"track": TRACK, "releases": [entry]})
        call("POST", f"{edit}:validate")

    status = "completed"
    try:
        release(status)
    except PlayError as e:
        # Until an app has been through Google's review, Play may only accept drafts from robots.
        if "draft app" not in str(e):
            raise
        status = "draft"
        release(status)
    call("POST", f"{edit}:commit")
    return version, status


def main():
    command = sys.argv[1]
    if command == "check":
        return check()
    edit = open_edit()
    committed = False
    try:
        if command == "next":
            print(next_version(edit))
        elif command == "upload":
            version, status = upload(edit, sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else "")
            committed = True
            if status == "completed":
                print(f"::notice::Version {version} is out to the internal testers.")
            else:
                print(f"::warning::Version {version} is uploaded as a draft. Google won't let a robot roll it "
                      "out yet: open Internal testing in Play Console and roll it out there.")
        else:
            sys.exit(__doc__)
    finally:
        if not committed:
            discard(edit)


if __name__ == "__main__":
    try:
        main()
    except PlayError as e:
        print(f"::error::{e}", file=sys.stderr)
        sys.exit(1)
