// P3 DJ: listen to P3 live, skip a song to Spotify, come back when the hosts do.
const VERSION = 29;   // bump together with the ?v= in index.html so phones fetch the new file
const CFG = window.P3DJ_CONFIG;
const REDIRECT = location.origin + location.pathname;
const SCOPES = "user-library-read playlist-read-private playlist-read-collaborative user-modify-playback-state user-read-playback-state";
const $ = (id) => document.getElementById(id);
const store = {
  get: (k) => { try { return localStorage.getItem(k); } catch { return null; } },
  set: (k, v) => { try { localStorage.setItem(k, v); } catch {} },
  del: (k) => { try { localStorage.removeItem(k); } catch {} },
};
function log(msg) {
  const line = new Date().toLocaleTimeString() + "  " + msg;
  console.log(line);
  const el = $("log"); el.textContent = (line + "\n" + el.textContent).slice(0, 3000);
}
// The channel the Live tab plays. Forfra is always P3.
if (store.get("channel") === "p5") store.set("channel", "p5kbh");   // v27 knew one P5
const ch = () => CFG.channels.find((c) => c.id === store.get("channel")) || CFG.channels[0];
const status = (m) => ($("status").textContent = m);

// ---------- Spotify login (PKCE: no server, no secret) ----------
const b64url = (buf) => btoa(String.fromCharCode(...new Uint8Array(buf))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
async function login() {
  const clientId = $("clientId").value.trim() || CFG.spotifyClientId || "";
  if (!clientId) return alert("Paste your Spotify Client ID first.");
  store.set("clientId", clientId);
  store.set("playlist", $("playlist").value.trim());
  const verifier = b64url(crypto.getRandomValues(new Uint8Array(48)));
  store.set("verifier", verifier);
  const challenge = b64url(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier)));
  location.href = "https://accounts.spotify.com/authorize?" + new URLSearchParams({
    client_id: clientId, response_type: "code", redirect_uri: REDIRECT, scope: SCOPES,
    code_challenge_method: "S256", code_challenge: challenge });
}
async function tokenRequest(params) {
  const r = await fetch("https://accounts.spotify.com/api/token", { method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ client_id: store.get("clientId"), ...params }) });
  if (!r.ok) throw new Error("Spotify login failed: " + (await r.text()));
  const t = await r.json();
  store.set("access", t.access_token);
  if (t.refresh_token) store.set("refresh", t.refresh_token);
  if (t.scope) store.set("scope", t.scope);
  store.set("expires", String(Date.now() + (t.expires_in - 120) * 1000));
}
async function token() {
  if (Date.now() > Number(store.get("expires") || 0) && store.get("refresh")) {
    await tokenRequest({ grant_type: "refresh_token", refresh_token: store.get("refresh") });
  }
  return store.get("access");
}
async function api(path, opts = {}) {
  const r = await fetch("https://api.spotify.com/v1" + path, { ...opts,
    headers: { Authorization: "Bearer " + (await token()), "Content-Type": "application/json" } });
  if (r.status === 204 || r.status === 202) return null;
  const body = await r.text();
  if (!r.ok) throw new Error(`Spotify ${r.status}: ${body.slice(0, 160)}`);
  try { return JSON.parse(body); } catch { return null; }
}

// ---------- Your music ----------
function isDJ() {
  const v = (store.get("playlist") || "").trim().toLowerCase();
  return v === "dj" || v.includes("37i9dqzf1eykqdzj48dyyq");
}
let pool = [];
let poolFrom = "your Liked Songs";
let poolIsPlaylist = false;   // the pool holds the chosen playlist's songs, not your Liked Songs instead of them
async function loadPool() {
  const link = store.get("playlist") || "";
  const m = isDJ() ? null : link.match(/playlist[/:]([A-Za-z0-9]+)/);
  const uris = [];
  const add = (t) => { if (t && t.uri && !t.is_local && t.type !== "episode") uris.push({ uri: t.uri, s: (t.duration_ms || 0) / 1000, name: t.name, artist: t.artists?.[0]?.name || "" }); };
  async function readAll(first) {
    let next = first;
    while (next && uris.length < 1000) {
      const page = await api(next.replace("https://api.spotify.com/v1", ""));
      for (const it of page.items || []) add(it.item || it.track);
      next = page.next;
    }
  }
  let from = "your Liked Songs";
  if (m) {
    // Spotify renamed the playlist songs endpoint to /items in 2026; try it first, then the old one.
    for (const path of [`/playlists/${m[1]}/items?limit=50`, `/playlists/${m[1]}/tracks?limit=100`]) {
      try { await readAll(path); from = "your playlist"; break; }
      catch (e) { uris.length = 0; log(`Playlist songs: ${e.message.slice(0, 60)}`); }
    }
    if (!uris.length) log("Spotify won't let the app read that playlist's songs. It still plays it, but song-length matching uses your Liked Songs.");
  }
  if (!uris.length) await readAll("/me/tracks?limit=50");
  pool = uris;
  poolIsPlaylist = from === "your playlist" && uris.length > 0;
  poolFrom = from === "your playlist" ? `"${store.get("playlistName") || "your playlist"}"` : from;
  log(`Loaded ${pool.length} songs from ${poolFrom}.`);
}

// Smart shuffle: songs you haven't heard yet come first, then the ones heard longest ago, and not an
// artist you just had. What you've heard is kept on the phone, so a restart doesn't start it over.
let heard = (store.get("heard") || "").split("\n").filter(Boolean);   // the latest is last
function markHeard(uri) {
  if (!uri || heard[heard.length - 1] === uri) return;
  heard = [...heard.filter((u) => u !== uri), uri].slice(-1000);
  store.set("heard", heard.join("\n"));
}
const justHeard = (uri) => heard.slice(-20).includes(uri);
function shuffled(songs, n) {
  const left = [...new Map(songs.map((t) => [t.uri, t])).values()];
  const last = new Map(heard.map((u, i) => [u, i]));
  const artists = heard.slice(-3).map((u) => left.find((t) => t.uri === u)?.artist);
  const out = [];
  while (out.length < n && left.length) {
    let some = left.filter((t) => !last.has(t.uri));
    if (!some.length) some = [...left].sort((a, b) => last.get(a.uri) - last.get(b.uri)).slice(0, Math.ceil(left.length / 2));
    const avoid = artists.slice(-3).filter(Boolean);
    const others = some.filter((t) => !avoid.includes(t.artist));
    if (others.length) some = others;
    const pick = some[Math.floor(Math.random() * some.length)];
    out.push(pick); left.splice(left.indexOf(pick), 1); artists.push(pick.artist);
  }
  return out;
}
const nextSongs = (n = 10, not = null) => shuffled(pool.filter((t) => t.uri !== not), n).map((t) => t.uri);

// Pick a song that ends ~10 s before P3's song does, so P3 fades back in for its last seconds.
const MATCH_GAP_S = 20;       // your song ends this long before P3's song would
function songForLength(target) {
  const fits = pool.filter((t) => t.s && t.s <= target && t.s >= target - 25);
  const [pick] = shuffled(fits.length ? fits
    : pool.filter((t) => t.s && t.s <= target).sort((a, b) => b.s - a.s).slice(0, 10), 1);
  return pick || null;
}
// Which Spotify device plays your skips. Default: this phone (type Smartphone), never just
// "whatever was active", which is often a computer. You can pick one in the list.
async function phoneDevice() {
  const { devices } = await api("/me/player/devices");
  const usable = devices.filter((d) => !d.is_restricted);
  const chosen = store.get("deviceName");
  const dev = (chosen && usable.find((d) => d.name === chosen))
      || usable.find((d) => d.type === "Smartphone" && d.is_active)
      || usable.find((d) => d.type === "Smartphone")
      || null;
  if (dev && dev.type === "Smartphone") { store.set("phoneId", dev.id); store.set("phoneName", dev.name); }
  return dev;
}

// Android often puts Spotify to sleep, and then it drops off Spotify's device list.
// 1. Try the phone's remembered device id anyway: Spotify can often wake it.
// 2. Otherwise open the Spotify app (that's what wakes it), wait for the phone to show up,
//    then start the music there. You land in Spotify; P3 DJ keeps running behind it.
async function startOnPhone(target, start = (id) => startMusic(id, target)) {
  let dev = await phoneDevice();
  if (dev) return { name: dev.name, len: await start(dev.id) };
  const known = store.get("phoneId");
  if (known) {
    try { const len = await start(known); log("Woke Spotify on your phone."); return { name: store.get("phoneName") || "your phone", len }; }
    catch (e) { log("Spotify on your phone is asleep, opening it…"); }
  }
  location.href = "intent:#Intent;action=android.intent.action.MAIN;category=android.intent.category.LAUNCHER;package=com.spotify.music;end";
  for (let i = 0; i < 20; i++) {
    await new Promise((r) => setTimeout(r, 1000));
    try { dev = await phoneDevice(); } catch { dev = null; }
    if (dev) return { name: dev.name, len: await start(dev.id) };
  }
  throw new Error("Spotify didn't show up on your phone. Open Spotify, play anything for a second, then skip again.");
}

async function fillDevices() {
  const sel = $("device");
  try {
    const { devices } = await api("/me/player/devices");
    const chosen = store.get("deviceName") || "";
    const names = devices.filter((d) => !d.is_restricted).map((d) => d.name);
    if (chosen && !names.includes(chosen)) names.push(chosen);
    sel.innerHTML = `<option value="">This phone (automatic)</option>` +
      names.map((n) => `<option ${n === chosen ? "selected" : ""}>${n.replace(/</g, "&lt;")}</option>`).join("");
  } catch (e) { log("Couldn't list Spotify devices: " + e.message); }
}

// ---------- What P3 is playing ----------
// P3's now-playing text announces a song ("/ Artist - Title") when it starts, but it can switch
// to the show description or go blank while the song is still playing. So the text only tells
// us when a song STARTS. When it ends comes from the song's real length on Spotify.
const OUTRO_S = 14;             // come back this long before P3's song ends (hosts talk over outros)
const UNKNOWN_SONG_S = 210;     // skip length when we can't tell what's playing
let song = null;                // { title, artist, track, start, end, startKnown }
let lastTitle = null, firstPoll = true;
const durations = {};

async function songLength(artist, track) {
  const key = artist + "|" + track;
  if (key in durations) return durations[key];
  try {
    const q = track ? `track:${track} artist:${artist}` : artist;
    const r = await api(`/search?type=track&limit=5&q=${encodeURIComponent(q)}`);
    const items = r.tracks.items;
    const hit = items.find((t) => t.name.toLowerCase().startsWith((track || "").toLowerCase().slice(0, 12))) || items[0];
    durations[key] = hit ? hit.duration_ms / 1000 : null;
  } catch (e) { log("Couldn't look up song length: " + e.message); durations[key] = null; }
  return durations[key];
}

async function pollNowPlaying() {
  let d;
  const asked = ch().id;
  try {
    const r = await fetch(`${CFG.nowPlayingUrl}?channel=${asked}`, { cache: "no-store" });
    d = await r.json();
    if (d.error) throw new Error(d.error);
    if ((d.channel || "p3") !== asked) throw new Error("answer is for another channel");   // an older function only knows P3
    if (asked !== ch().id) return;   // you changed channel while we asked
  } catch (e) { status(`Can't see what ${ch().name} is playing right now.`); console.warn(e); return; }
  status("");
  const isNew = d.song && d.title !== lastTitle && (!song || song.title !== d.title);
  if (d.song) lastTitle = d.title;
  if (isNew) {
    const now = Date.now() / 1000;
    const startKnown = !firstPoll;   // seen the change happen, not opened mid-song
    const len = await songLength(d.artist, d.track);
    if (asked !== ch().id) return;
    const start = startKnown ? now - 3 : now - 45;
    const prev = song;
    song = { title: d.title, artist: d.artist, track: d.track, start, startKnown,
             end: start + (len || UNKNOWN_SONG_S) - OUTRO_S, len };
    log(`${ch().name} song: ${d.artist} - ${d.track || ""} (${len ? Math.round(len) + " s" : "length unknown"})`);
    onNewSong(prev);
  }
  // The show description coming back usually means the hosts are back (P3 often cuts songs short).
  // It has also been seen flipping early, so only trust it once most of the song has played.
  // A blank title tells us nothing and is ignored.
  if (!d.song && d.title && d.title.trim() && mode === "spotify" && skipping) {
    const played = Date.now() / 1000 - skipping.start;
    const enough = skipping.len ? played >= 0.6 * skipping.len : played >= 90;
    if (enough && sinceSkip() >= MIN_HOLD_S) backToP3(`${ch().name}'s now-playing says the show is back, back to ${ch().name}.`);
  }
  firstPoll = false;
  render();
}
const songPlaying = () => song && Date.now() / 1000 < song.end;

// ---------- The radio ----------
const p3 = $("p3");
let mode = "off";          // off | p3 | spotify
let skipping = null;       // the song being skipped
let returnAt = 0;
let skipStartedAt = 0;     // when the current skip began (seconds)
let matchedReturn = false; // return time comes from a length-matched song of yours
const MIN_HOLD_S = 30;     // never bounce back to P3 sooner than this on its own
let pollTimer = null;

function setPoll(ms) { clearInterval(pollTimer); pollTimer = setInterval(pollNowPlaying, ms); pollNowPlaying(); }

function render() {
  const pp = $("playPause");
  const playing = mode !== "off" && !paused;
  pp.textContent = playing ? "⏸" : "▶";
  pp.setAttribute("aria-label", playing ? "Pause" : "Play");
  $("nextSong").disabled = mode !== "spotify";
  const btn = $("skip");
  btn.classList.toggle("back", mode === "spotify");
  $("source").classList.toggle("spotify", mode === "spotify");
  if (mode === "off") { btn.disabled = false; btn.textContent = `Play ${ch().name}`; $("source").textContent = `${ch().name} live`; }
  else if (mode === "p3") {
    $("source").textContent = `${ch().name} live`;
    $("now").textContent = songPlaying() ? `${song.artist} · ${song.track || ""}` : `${ch().name} live`;
    btn.disabled = false;
    btn.textContent = "Skip song";
  } else if (manual) {
    $("source").textContent = "Your Spotify";
    $("now").textContent = (spState && spState.name ? spState.name : "Your music") + ` · back button: ${ch().name}`;
    btn.disabled = false;
    btn.textContent = `Back to ${ch().name}`;
  } else {
    const left = Math.max(0, Math.round(returnAt - Date.now() / 1000));
    $("source").textContent = "Your Spotify";
    $("now").textContent = skipping ? `Skipping: ${skipping.artist} · ${skipping.track || ""}` : "Skipping";
    btn.disabled = false;
    btn.textContent = `Back to ${ch().name} (${Math.floor(left / 60)}:${String(left % 60).padStart(2, "0")})`;
  }
  if ("mediaSession" in navigator) {
    const s = mode === "p3" && songPlaying();
    navigator.mediaSession.metadata = new MediaMetadata({
      title: s ? `${song.artist} - ${song.track}` : `${ch().name} live`,
      artist: s ? "Next: skip this song · Back: your Spotify" : "P3 DJ · Back: your Spotify",
      artwork: [{ src: "icon.svg", sizes: "512x512", type: "image/svg+xml" }],
    });
  }
}
setInterval(() => {
  if (mode === "spotify" && Date.now() / 1000 >= returnAt) {
    if (paused) { mode = "p3"; skipping = null; log(`${ch().name}'s song ended while paused. Play resumes ${ch().name}.`); }
    else backToP3(`${ch().name}'s song should be over, back to ${ch().name}.`);
  }
  if (mode !== "off") render();
}, 1000);

async function playP3() {
  if (typeof ff !== "undefined" && ff.state !== "off") await ffStop();
  p3.src = `${CFG.streamBase}${ch().code}.mp3?t=` + Date.now();   // fresh connection = live edge, no backlog
  p3.volume = volume();
  try { await p3.play(); mode = "p3"; paused = false; setPoll(5000); keepAwake(); }
  catch (e) { mode = "off"; status(`Tap Play ${ch().name} to start.`); log(`Couldn't start ${ch().name} automatically: ` + e.message); }
  render();
}

// Another channel: forget the old one's song. If the radio is on, carry on with the new channel.
async function changeChannel(id) {
  store.set("channel", id);
  song = null; lastTitle = null; firstPoll = true;
  status("");
  log("Channel: " + ch().name);
  if (mode === "spotify") await backToP3(`Changed to ${ch().name}.`);
  else if (mode === "p3") await playP3();
  else if (mode === "off") { $("now").textContent = "Tap play to start"; pollNowPlaying(); }
  render();
}

async function skip() {
  if (mode !== "p3") return;
  paused = false;
  const now = Date.now() / 1000;
  skipStartedAt = now;
  matchedReturn = false;
  manual = false; spState = null;
  skipping = songPlaying() ? song : null;
  returnAt = Math.max(skipping ? skipping.end : now + UNKNOWN_SONG_S, now + MIN_HOLD_S);
  if (skipping && !skipping.startKnown) log("Opened mid-song, so the return time is a guess.");
  if (!skipping) log(`Can't tell which song is on, so skipping for 3:30. Tap Back to ${ch().name} any time.`);
  mode = "spotify"; render();
  try {
    p3.pause();
    // Match the length when we know when P3's song started and how long it is.
    let target = 0;
    if (skipping && skipping.len && skipping.startKnown) {
      target = skipping.start + skipping.len - Date.now() / 1000 - MATCH_GAP_S;
      if (target < 45) target = 0;   // too little left to bother
    }
    const t0 = Date.now() / 1000;
    const { name, len } = await startOnPhone(target);
    if (len) { returnAt = t0 + len - 1; matchedReturn = true; }
    log(`Skipped → Spotify on ${name}, back in ${Math.round(returnAt - Date.now() / 1000)} s`);
    setPoll(5000);
  } catch (e) {
    log(e.message); status(e.message);
    mode = "p3"; if (p3.paused) p3.play().catch(() => {}); render();
  }
}

// "dj" in the playlist box = Spotify's DJ. Spotify doesn't officially support starting it from
// other apps, so if it refuses we fall back to your Liked Songs.
const DJ_ID = "37i9dQZF1EYkqdzj48dyYq";
const DJ_URI = "spotify:playlist:" + DJ_ID;
async function startMusic(deviceId, target = 0) {
  const url = `/me/player/play?device_id=${deviceId}`;
  // Length-matched song (Liked Songs, or a playlist whose songs we could list).
  if (target && !isDJ()) {
    if (!pool.length) await loadPool();
    const pick = songForLength(target);
    if (pick) {
      await api(url, { method: "PUT", body: JSON.stringify({ uris: [pick.uri, ...nextSongs(5, pick.uri)] }) });
      markHeard(pick.uri);
      log(`Picked "${pick.name}" (${fmtLen(pick.s)}) from ${poolFrom} to fit ${ch().name}'s song.`);
      return pick.s;
    }
    log("No song of yours is short enough to fit, playing as usual.");
  }
  if (isDJ()) {
    try { await api(url, { method: "PUT", body: JSON.stringify({ context_uri: DJ_URI }) }); log("Started Spotify's DJ."); return; }
    catch (e) {
      if (/\b404\b|device/i.test(e.message)) throw e;
      log("Spotify wouldn't start the DJ (" + e.message + "), playing your Liked Songs instead.");
    }
  }
  // A playlist plays as itself (shuffled, see playPlaylist), so Spotify shows it as the source
  // and it works even for playlists the app isn't allowed to list.
  const m = (store.get("playlist") || "").match(/playlist[/:]([A-Za-z0-9]+)/);
  if (m && !(target && pool.length)) {
    try {
      await playPlaylist(deviceId, m[1]);
      log(`Spotify accepted it: playing from "${store.get("playlistName") || "your playlist"}".`);
      return;
    } catch (e) {
      if (/\b404\b|device/i.test(e.message)) throw e;   // the phone is asleep, not the playlist's fault
      log("Couldn't play that playlist (" + e.message + "), using your songs list instead.");
    }
  }
  if (!pool.length) await loadPool();
  const next = nextSongs();
  await api(url, { method: "PUT", body: JSON.stringify({ uris: next }) });
  markHeard(next[0]);
  return null;
}
// Spotify always begins a playlist at its top song, even with shuffle on, so we name the song to begin
// with. When Spotify won't list the playlist's songs we can't, and go one song on from the top one
// instead: with shuffle on, that one is random.
async function playPlaylist(deviceId, id) {
  const url = `/me/player/play?device_id=${deviceId}`;
  const context_uri = "spotify:playlist:" + id;
  const shuffleOn = () => api(`/me/player/shuffle?state=true&device_id=${deviceId}`, { method: "PUT" }).catch(() => {});
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  if (!pool.length) await loadPool().catch((e) => log(e.message));
  const [pick] = poolIsPlaylist ? shuffled(pool, 1) : [];
  if (pick) {
    try {
      await api(url, { method: "PUT", body: JSON.stringify({ context_uri, offset: { uri: pick.uri } }) });
      await shuffleOn();
      markHeard(pick.uri);
      return;
    } catch (e) {   // the song may have left the playlist since we read it
      if (/\b404\b|device/i.test(e.message)) throw e;
      pool = [];
    }
  }
  await api(url, { method: "PUT", body: JSON.stringify({ context_uri }) });
  for (let i = 0; i < 6; i++) {   // Spotify takes a moment to get there
    await wait(400);
    const r = await api("/me/player").catch(() => null);
    if (r?.context?.uri === context_uri) break;
  }
  await shuffleOn();
  for (let i = 0; i < 3; i++) {
    try { await api("/me/player/next", { method: "POST" }); } catch (e) { log("Couldn't shuffle that playlist: " + e.message); return; }
    await wait(800);
    const on = (await api("/me/player").catch(() => null))?.item?.uri;
    if (!on) return;
    if (!justHeard(on)) { markHeard(on); return; }
  }
}
const fmtLen = (s) => `${Math.floor(s / 60)}:${String(Math.round(s % 60)).padStart(2, "0")}`;

async function backToP3(reason, point) {
  if (mode !== "spotify") return;
  mode = "returning";
  manual = false; spState = null;
  log(reason);
  try { await api("/me/player/pause", { method: "PUT" }); } catch (e) { log("Couldn't pause Spotify: " + e.message); }
  // Remember the song and the spot, so the back button can pick it up again later.
  try { resumePoint = point || spotifyPoint(await api("/me/player")) || resumePoint; } catch {}
  skipping = null;
  await playP3();
}

// P3's now-playing text often lags a few seconds behind the music. A song announced shortly
// after you skip is almost always the one you were actually skipping, so adopt it instead of
// treating it as "the next song started".
const ADOPT_WINDOW_S = 30;
const sinceSkip = () => Date.now() / 1000 - skipStartedAt;
function onNewSong(prev) {
  if (mode !== "spotify" || manual || (skipping && song.title === skipping.title)) return;
  if (sinceSkip() < ADOPT_WINDOW_S) {
    skipping = song;
    returnAt = Math.max(song.end, skipStartedAt + MIN_HOLD_S);
    log(`${ch().name}'s song info caught up: you're skipping ${song.artist} - ${song.track || ""}.`);
    render();
    return;
  }
  // A different song announced later means P3 went straight into the next song.
  if ($("chain").checked) {
    skipping = song; returnAt = song.end; matchedReturn = false;
    log(`${ch().name} went straight into another song, still skipping: ${song.artist} - ${song.track || ""}`);
  } else {
    backToP3(`${ch().name} started a new song, back to ${ch().name}.`);
  }
}

// ---------- Back button: flip between P3 and your Spotify ----------
// The car's back button switches between live P3 and your Spotify, as often as you like.
// Spotify picks up the same song where you left it, so flipping never skips a song of yours.
// While P3 plays, Chrome gets the car's buttons. While Spotify plays, Spotify gets them, so the
// back press lands in Spotify (which restarts the song or goes to the one before). We watch
// Spotify for that, put the song back where it was, and switch to P3.
let manual = false;       // on Spotify by choice: stays there until you flip back
let resumePoint = null;   // { uri, context, ms, name }: where your Spotify was when you left it
let spState = null;       // last look at Spotify while it plays: { uri, ms, len, at, playing, name, context }
let spBefore = null;      // the song Spotify played before the current one
let spBusy = false;
const spotifyPoint = (r) => r && r.item ? { uri: r.item.uri, context: r.context?.uri || null, ms: r.progress_ms || 0,
  len: r.item.duration_ms || 0, name: `${r.item.artists?.[0]?.name || ""} - ${r.item.name}` } : null;

async function flip() {
  if (mode === "off") return playP3();
  if (mode === "spotify") return backToP3(`Back button: ${ch().name} live. Your Spotify song waits where it was.`);
  if (mode !== "p3") return;
  paused = false;
  mode = "spotify"; manual = true; skipping = null; returnAt = Infinity; spState = null;
  p3.pause();
  render();
  const pt = resumePoint;
  try {
    const { name } = await startOnPhone(0, pt ? (id) => resumeSpotify(id, pt) : undefined);
    log(pt ? `Back button: your Spotify, picking up ${pt.name} at ${fmtLen(pt.ms / 1000)} on ${name}.`
           : `Back button: your Spotify on ${name}.`);
  } catch (e) {
    log(e.message); status(e.message);
    mode = "p3"; manual = false; if (p3.paused) p3.play().catch(() => {}); render();
  }
}

// Carry on with the song you left, at the same spot. If Spotify still has it loaded (paused),
// a plain play does it. Otherwise start it again from the playlist it came from.
async function resumeSpotify(deviceId, pt) {
  const url = `/me/player/play?device_id=${deviceId}`;
  let r = null;
  try { r = await api("/me/player"); } catch {}
  if (r && r.item && r.item.uri === pt.uri && r.device && r.device.id === deviceId) {
    if (Math.abs((r.progress_ms || 0) - pt.ms) > 3000)
      await api(`/me/player/seek?position_ms=${Math.round(pt.ms)}&device_id=${deviceId}`, { method: "PUT" }).catch(() => {});
    await api(url, { method: "PUT" });
    return null;
  }
  if (pt.context && /^spotify:(playlist|album):/.test(pt.context)) {
    try {
      await api(url, { method: "PUT", body: JSON.stringify({ context_uri: pt.context, offset: { uri: pt.uri }, position_ms: Math.round(pt.ms) }) });
      return null;
    } catch (e) { if (/\b404\b|device/i.test(e.message)) throw e; }
  }
  if (!pool.length) await loadPool().catch(() => {});
  await api(url, { method: "PUT", body: JSON.stringify({ uris: [pt.uri, ...nextSongs(9, pt.uri)], position_ms: Math.round(pt.ms) }) });
  return null;
}

// While your Spotify plays, look every 2 s for a back press: the same song jumping to its start,
// or Spotify going to the song before. Next presses (a new song) are left alone.
// Works for both tabs: Live (mode) and Forfra (ff.state, forfra.js).
const liveOnSpotify = () => mode === "spotify" && !paused;
const ffOnSpotify = () => typeof ff !== "undefined" && ff.state === "spotify" && !ff.busy;
async function watchSpotify() {
  if (!(liveOnSpotify() || ffOnSpotify()) || spBusy) return;
  spBusy = true;
  try {
    const r = await api("/me/player");
    if (!(liveOnSpotify() || ffOnSpotify()) || !r || !r.item) return;
    const cur = { ...spotifyPoint(r), at: Date.now(), playing: r.is_playing };
    if (cur.playing) markHeard(cur.uri);
    const prev = spState;
    if (prev && prev.playing && cur.playing) {
      const expect = prev.ms + (cur.at - prev.at);   // where the song should be now
      const midSong = expect < prev.len - 4000;      // not just the song ending (or repeating)
      const restarted = cur.uri === prev.uri && cur.ms < 6000 && expect > cur.ms + 8000 && midSong;
      const wentBack = cur.uri !== prev.uri && cur.uri === spBefore && midSong;
      if (restarted || wentBack) {
        spState = null;
        const pt = { ...prev, ms: Math.max(0, Math.min(expect, prev.len - 2000)) };
        if (liveOnSpotify()) await backToP3(`Back button (pressed in Spotify): ${ch().name} live. Your song waits where it was.`, pt);
        else await ffBack();
        return;
      }
    }
    if (prev && cur.uri !== prev.uri) spBefore = prev.uri;
    spState = cur;
    if (manual) render();
  } catch (e) { console.warn("spotify watch", e); }
  finally { spBusy = false; }
}
setInterval(watchSpotify, 2000);

// ---------- Staying awake ----------
// Android freezes Chrome tabs in the background once they stop playing sound, and during a
// skip Chrome is silent (Spotify is playing). A frozen tab can't switch back to P3 on time.
// Keeping the screen on with P3 DJ showing keeps the tab running.
let wakeLock = null;
async function keepAwake() {
  if (!$("awake").checked || !("wakeLock" in navigator) || mode === "off") return;
  try {
    if (!wakeLock || wakeLock.released) wakeLock = await navigator.wakeLock.request("screen");
  } catch (e) { console.warn("wake lock", e); }
}
function releaseAwake() { if (wakeLock) { wakeLock.release().catch(() => {}); wakeLock = null; } }
let hiddenSince = 0;
document.addEventListener("visibilitychange", () => {
  if (document.hidden) { hiddenSince = Date.now(); return; }
  keepAwake();
  const away = (Date.now() - hiddenSince) / 1000;
  if (hiddenSince && away > 30) log(`Phone screen was off or P3 DJ was in the background for ${Math.round(away)} s. Android may have paused the app.`);
  if (mode === "spotify" && Date.now() / 1000 >= returnAt) backToP3(`Catching up: ${ch().name}'s song is over, back to ${ch().name}.`);
  else if (mode !== "off") pollNowPlaying();
});

// ---------- Library picker ----------
let playlists = null;
const esc = (t) => String(t || "").replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
function currentSource() {
  if (isDJ()) return { name: "Spotify DJ", art: null, icon: "🎧" };
  const m = (store.get("playlist") || "").match(/playlist[/:]([A-Za-z0-9]+)/);
  if (!m) return { name: "Liked Songs", art: null, icon: "♥" };
  return { name: store.get("playlistName") || "Playlist", art: store.get("playlistArt") };
}
function showSource() {
  const s = currentSource();
  $("musicName").textContent = s.name;
  $("musicArt").outerHTML = s.art ? `<img id="musicArt" src="${esc(s.art)}" alt="">` : `<span class="ph" id="musicArt">${s.icon || "♪"}</span>`;
}
async function openLibrary() {
  const box = $("library");
  box.classList.toggle("hidden");
  if (box.classList.contains("hidden")) return;
  if (!playlists) {
    if (!(store.get("scope") || "").includes("playlist-read-collaborative"))
      log("To see shared playlists you're part of, tap Settings → Connect Spotify once more.");
    $("liblist").textContent = "Loading your playlists…";
    playlists = [];
    let next = "/me/playlists?limit=50";
    try {
      while (next && playlists.length < 500) {
        const page = await api(next.replace("https://api.spotify.com/v1", ""));
        for (const p of page.items) if (p) playlists.push({ id: p.id, name: p.name, owner: p.owner?.display_name,
          count: p.items?.total ?? p.tracks?.total, collab: p.collaborative, art: p.images?.slice(-1)[0]?.url || p.images?.[0]?.url });
        next = page.next;
      }
    } catch (e) {
      log("Couldn't load playlists: " + e.message);
      if (/40[13]/.test(e.message)) log("Tip: tap Settings → Connect Spotify again to allow reading your playlists.");
    }
  }
  if (playlists.length && !$("library").dataset.counted) {
    $("library").dataset.counted = "1";
    log(`Found ${playlists.length} playlists. Spotify hides Blends and other Spotify-made playlists from apps; paste their link under Settings instead.`);
  }
  drawLibrary();
}
function drawLibrary() {
  const f = $("libsearch").value.trim().toLowerCase();
  const v = (store.get("playlist") || "").toLowerCase();
  const items = [
    { key: "", name: "Liked Songs", sub: "Your saved songs, shuffled", icon: "♥" },
    { key: "dj", name: "Spotify DJ", sub: "If Spotify allows it, else Liked Songs", icon: "🎧" },
    ...playlists.map((p) => ({ key: "https://open.spotify.com/playlist/" + p.id, name: p.name, art: p.art, count: p.count,
      sub: [p.collab ? "Shared" : "", p.owner, p.count != null ? p.count + " songs" : ""].filter(Boolean).join(" · ") })),
  ].filter((i) => !f || i.name.toLowerCase().includes(f));
  $("liblist").innerHTML = items.map((i, n) => `<button class="tile ${(i.key.toLowerCase() === v || (i.key && v.includes(i.key.split("/").pop().toLowerCase()))) ? "on" : ""}" data-n="${n}">
      ${i.art ? `<img src="${esc(i.art)}" alt="" loading="lazy">` : `<span class="ph">${i.icon || "♪"}</span>`}
      <span>${esc(i.name)}<small>${esc(i.sub)}</small></span></button>`).join("");
  $("liblist").querySelectorAll(".tile").forEach((b) => (b.onclick = () => choose(items[Number(b.dataset.n)])));
}
async function choose(item) {
  store.set("playlist", item.key);
  store.set("playlistName", item.name);
  store.set("playlistArt", item.art || "");
  $("playlist").value = item.key;
  $("library").classList.add("hidden");
  showSource();
  pool = [];
  log("Music for skips: " + item.name);
  try { await loadPool(); } catch (e) { log(e.message); }
}

// ---------- Play / pause / stop / volume ----------
// P3 is live radio, so pausing and playing again jumps back to what's on air now.
let paused = false;
const volume = () => Number($("volume").value) / 100;
async function pauseAll() {
  if (mode === "off" || paused) return;
  paused = true;
  spState = null;
  if (mode === "spotify") { try { await api("/me/player/pause", { method: "PUT" }); } catch (e) { log(e.message); } }
  else p3.pause();
  render();
}
async function resumeAll() {
  if (mode === "off") return playP3();
  if (!paused) return;
  paused = false;
  spState = null;
  if (mode === "spotify") { try { await api("/me/player/play", { method: "PUT" }); } catch (e) { log(e.message); } }
  else await playP3();
  render();
}
async function stopAll() {
  if (mode === "spotify") { try { await api("/me/player/pause", { method: "PUT" }); } catch (e) { log(e.message); } }
  p3.pause(); p3.removeAttribute("src"); p3.load();
  clearInterval(pollTimer);
  mode = "off"; paused = false; skipping = null; manual = false; spState = null;
  releaseAwake();
  $("now").textContent = "Stopped";
  render();
}
let volTimer = null;
function onVolume() {
  store.set("volume", $("volume").value);
  p3.volume = volume();
  clearTimeout(volTimer);
  if (mode === "spotify") volTimer = setTimeout(() =>
    api(`/me/player/volume?volume_percent=${$("volume").value}`, { method: "PUT" })
      .catch(() => log("Spotify won't take volume from the app on this device; use the phone's buttons.")), 300);
}

// ---------- Pasted links ----------
// The Settings box takes "dj", empty (Liked Songs), an open.spotify.com playlist link, or the
// spotify.link short links Android's Share button makes (resolved by the helper function).
async function applyPasted(raw) {
  const v = raw.trim();
  let key = v, name = "Liked Songs";
  if (!v) key = "";
  else if (v.toLowerCase() === "dj") name = "Spotify DJ";
  else {
    let id = (v.match(/playlist[/:]([A-Za-z0-9]{22})/) || [])[1];
    if (!id && /spotify(\.app)?\.link\//.test(v)) {
      try {
        const d = await (await fetch(CFG.nowPlayingUrl + "?link=" + encodeURIComponent(v), { cache: "no-store" })).json();
        id = d.id;
        if (!id) throw new Error(d.error || "unknown");
      } catch (e) { log("Couldn't open that share link (" + e.message + "). Try Share → Copy link to playlist."); return; }
    }
    if (!id) { log("That doesn't look like a Spotify playlist link."); return; }
    key = "https://open.spotify.com/playlist/" + id;
    name = "Pasted playlist";
    try { const p = await api(`/playlists/${id}?fields=name`); if (p?.name) name = p.name; } catch {}
  }
  await choose({ key, name, art: "", count: 0 });
  $("playlist").value = key;
}

// ---------- Wiring ----------
async function init() {
  const q = new URLSearchParams(location.search);
  if (q.get("code")) {
    await tokenRequest({ grant_type: "authorization_code", code: q.get("code"),
      redirect_uri: REDIRECT, code_verifier: store.get("verifier") });
    history.replaceState(null, "", REDIRECT);
  }
  $("clientId").value = store.get("clientId") || "";
  if (CFG.spotifyClientId) {   // shared app: friends just tap Connect
    $("clientIdBox").classList.add("hidden");
    $("clientIdToggle").classList.remove("hidden");
    $("clientIdToggle").onclick = (e) => { e.preventDefault(); $("clientIdBox").classList.toggle("hidden"); };
  }
  $("playlist").value = store.get("playlist") || "";
  $("playlist").addEventListener("change", () => applyPasted($("playlist").value));
  $("chain").checked = store.get("chain") === "1";
  $("chain").onchange = () => store.set("chain", $("chain").checked ? "1" : "0");
  $("awake").checked = store.get("awake") !== "0";
  $("awake").onchange = () => { store.set("awake", $("awake").checked ? "1" : "0"); $("awake").checked ? keepAwake() : releaseAwake(); };
  $("connect").onclick = login;
  $("settings").onclick = () => { $("devicebox").classList.toggle("hidden"); $("setup").classList.toggle("hidden"); fillDevices(); };
  $("device").onchange = () => { store.set("deviceName", $("device").value); log("Skips will play on: " + ($("device").value || "this phone")); };
  $("refreshDevices").onclick = fillDevices;
  if (!store.get("access")) return;

  $("setup").classList.add("hidden");
  $("radio").classList.remove("hidden");
  $("tabs").classList.remove("hidden");
  $("tabLive").onclick = () => showTab("live");
  $("tabForfra").onclick = () => showTab("forfra");
  if (typeof ffInit === "function") ffInit();
  showTab(store.get("tab") || "live");
  render();
  loadPool().catch((e) => log(e.message));
  showSource();
  $("music").onclick = openLibrary;
  const option = (c) => `<option value="${c.id}">${esc(c.name)}</option>`;
  const family = (c) => c.id.slice(0, 2);
  $("channel").innerHTML = [...new Set(CFG.channels.map(family))].map((f) => {
    const list = CFG.channels.filter((c) => family(c) === f);
    return list.length > 1 ? `<optgroup label="${f.toUpperCase()}">${list.map(option).join("")}</optgroup>` : option(list[0]);
  }).join("");
  $("channel").value = ch().id;
  $("channel").onchange = () => changeChannel($("channel").value);
  $("volume").value = store.get("volume") || "100";
  $("volume").oninput = onVolume;
  $("playPause").onclick = () => (mode !== "off" && !paused ? pauseAll() : resumeAll());
  $("stop").onclick = stopAll;
  $("nextSong").onclick = async () => {
    if (mode !== "spotify") return;
    try { await api("/me/player/next", { method: "POST" }); log("Next song on Spotify."); }
    catch (e) { log("Couldn't skip on Spotify: " + e.message); }
  };
  $("libsearch").oninput = drawLibrary;
  pollNowPlaying();

  $("skip").onclick = () => {
    if (mode === "off") playP3();
    else if (mode === "p3") skip();
    else backToP3(`You went back to ${ch().name}.`);
  };
  p3.addEventListener("pause", () => { if (mode === "p3" && !p3.ended) log(`${ch().name} paused.`); });
  liveMediaHandlers();
}
function liveMediaHandlers() {
  if (!("mediaSession" in navigator)) return;
  navigator.mediaSession.setActionHandler("nexttrack", () => skip());
  navigator.mediaSession.setActionHandler("previoustrack", () => flip());
  navigator.mediaSession.setActionHandler("play", () => resumeAll());
  navigator.mediaSession.setActionHandler("pause", () => pauseAll());
  navigator.mediaSession.setActionHandler("stop", () => stopAll());
}
// Live = a DR channel as it airs. Forfra = a P3 show from the start (forfra.js).
async function showTab(tab) {
  store.set("tab", tab);
  const ffTab = tab === "forfra";
  $("tabLive").classList.toggle("on", !ffTab);
  $("tabForfra").classList.toggle("on", ffTab);
  $("liveTop").classList.toggle("hidden", ffTab);
  $("chainBox").classList.toggle("hidden", ffTab);
  $("forfra").classList.toggle("hidden", !ffTab);
  if (ffTab && mode !== "off") await stopAll();
  if (!ffTab && typeof ffStop === "function" && ff.state !== "off") await ffStop();
  if (!ffTab) liveMediaHandlers();
}
log(`P3 DJ version ${VERSION}`);
$("ver").textContent = "v" + VERSION;

// ---------- Updates ----------
// Installed (home-screen) copies can hold on to an old page. Check for a newer one now and then.
async function checkForUpdate() {
  try {
    const html = await (await fetch("index.html?check=" + Date.now(), { cache: "no-store" })).text();
    const latest = Number((html.match(/app\.js\?v=(\d+)/) || [])[1] || 0);
    if (latest > VERSION) {
      const b = $("update");
      b.textContent = `Update to version ${latest}`;
      b.classList.remove("hidden");
      if (mode === "off") location.replace(location.pathname + "?v=" + latest);
    }
  } catch {}
}
$("update").onclick = () => location.replace(location.pathname + "?v=" + Date.now());
checkForUpdate();
setInterval(checkForUpdate, 10 * 60 * 1000);
document.addEventListener("visibilitychange", () => { if (!document.hidden) checkForUpdate(); });
window.addEventListener("DOMContentLoaded", () => init().catch((e) => { log(e.message); status(e.message); }));
