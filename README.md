# P3 DJ

Listen to DR P3 live, and when a song is bad, skip it: P3 goes quiet, your own Spotify music plays,
and when P3's song ends (the hosts are back) Spotify pauses and you're back on live P3.
Your song gets cut off when the hosts return. That's on purpose: it's radio.

Open it on your Android phone in Chrome: **https://kabellosan.github.io/p3dj/**
(Chrome menu → "Add to Home screen" makes it feel like an app.)

## One-time setup (about 2 minutes)

1. Go to https://developer.spotify.com/dashboard, log in, and click **Create app**.
   - App name/description: anything, e.g. "P3 DJ".
   - Redirect URI: `https://kabellosan.github.io/p3dj/` (exactly, with the trailing slash).
   - APIs used: tick **Web API**.
2. Open the app's **Settings** and copy the **Client ID**.
3. Open P3 DJ on your phone, paste the Client ID (you can pick a playlist later by tapping "Music for skips"; or paste a link here
   (empty = your Liked Songs, or type `dj` for Spotify's DJ), and tap **Connect Spotify**.
4. Open the Spotify app on your phone once so it shows up as a Spotify device. To keep it reachable, set Spotify's battery use to Unrestricted (Android Settings → Apps → Spotify → Battery). If it falls asleep anyway, Skip opens Spotify for you and starts the music. Skips play on your phone by default; Settings → "Play my music on" lets you pick another device.

## Using it

- Tap **Play P3**. While a song is on, tap **Skip song**, or press "next track" on your car,
  headphones or the lock screen.
- **Back to P3 now** returns early. "Keep skipping if P3 plays two songs in a row" does what it says.

- **Channel** (Live tab) picks another DR channel: P1, P2, P4 or P5 in your region, P6 Beat or P8 Jazz. The Android app has the same list, also in the car.
- **Forfra** plays a P3 show from the start: this morning's, Friday's Lange Fredag, or any P3 show from
  the past week. The morning show and Lange Fredag get their song times a few minutes behind live,
  other shows whenever the song job next runs.

## How it works

- Audio: P3's public live stream, played in Chrome.
- "Is a song playing?": P3's stream carries now-playing text. Songs look like `/ Artist - Title`;
  talk carries the show description. Browsers can't read that text directly, so a tiny function
  (`supabase/functions/p3-nowplaying`) reads it and returns JSON. It's configured in `config.js`.
- Spotify: the app tells your phone's Spotify app what to play using the Spotify Web API (Premium needed).

For personal listening only.

## Android app

`android/` is the same thing as a real app, called Radio DJ - Px (package `io.github.kabellosan.radiodj`). It keeps running with the
screen off, and wakes the Spotify app in the background instead of opening it.

- The Spotify dashboard needs the redirect URI `p3dj://callback`, and under Android packages the package name
  with the SHA-1 of Play's **app signing key** (Play Console → Protected with Play → Manage Play app signing).
  Without the package entry Spotify refuses the background connection.
- `.github/workflows/android.yml` builds it, runs the unit tests, and plays P3 on an emulator with the screen
  off (`android/screen-off-test.sh`). Spotify isn't on the emulator, so test that half on a phone.
- A P3 song you skip is remembered on the phone (`Skips.kt`) and skipped by itself the next time, in Live and in
  Forfra. Going back to P3 within 75 seconds takes it back, and "Songs you've skipped" lists them all.
- The **Shows** tab plays about 45 DR podcasts from DR's open feeds (`Catalogue` in `ShowLogic.kt`). Browse them, ask by
  mood or name, or take a suggestion. What it learns stays on the phone, and can be seen and cleared in the app. DR's
  sound only plays in Denmark, so `android/shows-test.sh` uses a made-up podcast for the playing part.
- Play takes a bundle signed with the upload key: set `P3DJ_KEYSTORE`, `P3DJ_KEYSTORE_PASSWORD` and a higher
  `VERSION_CODE` than the last upload, then `gradle -p android bundleRelease`. The key is not in this repo.

## Day-behind version

`day-behind/` holds an earlier version that downloads yesterday's show, finds the songs with
speech/music detection, and fills them with Spotify in a desktop browser. See `python -m p3dj --help`
inside that folder.

## Letting friends use it

With your Client ID filled in as `spotifyClientId` in `config.js`, a friend just opens the link and
taps **Connect Spotify**. They don't need their own Spotify app.

Spotify keeps apps in "development mode" limited to people you add by hand:
open your app on https://developer.spotify.com/dashboard → **User Management** → add the friend's
name and the email they use for Spotify. Until you do, their login is refused. Friends need Premium
too, since the app controls Spotify playback.

## Android test versions

A change under `android/` that lands on `main` is built, signed and sent to the internal testers on
Google Play by itself (`.github/workflows/play.yml`, `tools/play.py`). `tools/play-setup.sh` is the
one-time Google setup.
