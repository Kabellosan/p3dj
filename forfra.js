// P3 DJ Forfra: a P3 show from the start (this morning's, Lange Fredag, or any from the past week),
// with the P3 songs you don't like swapped for your Spotify.
// The show audio comes from DR's own P3 stream, which keeps many hours of past audio. A GitHub
// job notes the time of every song P3 announces (songlog branch), so we know where songs are.
const FF = {
  BASE: "https://drliveradio2.akamaized.net/hls/live/2118698/p3/",
  SEG: (1024 * 320) / 48000,          // every DR segment is 6.8267 s of audio
  LOG: "https://raw.githubusercontent.com/Kabellosan/p3dj/songlog/songlog/",
  ICY_DELAY_S: 6,                     // P3's song info is heard ~6 s after the same audio in DR's stream
};
const ff = {
  state: "off",       // off | show | spotify | paused
  hls: null, baseT: 0, anchor: null,
  pick: null,         // the chosen show: { date, start, title }, or null for this morning's show
  shows: [],          // P3's shows of the past week (songlog/shows.json)
  songs: [], logDate: null, logAt: 0, events: 0,
  fromAudio: false, audioUntil: 0,   // beta: song times found in the show's audio (tools/p3hosts.py) instead of P3's song info
  song: null,         // the P3 song being replaced
  returnAt: 0, resumeAt: 0, spotifyTrack: null, handled: new Set(),
};
const ffAudio = $("ffAudio");
const beta = () => store.get("ffBeta") !== "0";   // on unless switched off
// Swap every P3 song for yours by itself? Off by default: P3's songs play, and the back button
// (or the big button) swaps the one that's on for yours. Your song ends, the hosts come back.
const autoSwap = () => store.get("ffAuto") === "1";
// Extra seconds to switch early. P3's song info lags, so that needs 15 s; times found in the audio are
// exact, so the beta only comes back 1 s before the hosts' first word. Separate keys, separate nudges.
const leadKey = () => (beta() ? "ffBetaLeadS" : "ffLeadS");
const lead = () => Number(store.get(leadKey()) ?? (beta() ? "1" : "15"));
const cphDate = () => new Intl.DateTimeFormat("sv-SE", { timeZone: "Europe/Copenhagen" }).format(new Date());
const clock = (t) => new Date(t * 1000).toLocaleTimeString("da-DK", { timeZone: "Europe/Copenhagen", hour: "2-digit", minute: "2-digit" });

// ---------- DR's stream: which segment holds which second ----------
async function ffLoadAnchor() {
  const pl = await (await fetch(FF.BASE + "playlist-96000.m3u8", { cache: "no-store" })).text();
  const m = [...pl.matchAll(/#EXT-X-PROGRAM-DATE-TIME:(\S+)\s*\n(?:#[^\n]*\n)*?[^#\n]*seg_96000-0*(\d+)\.ts/g)].pop();
  if (!m) throw new Error("Couldn't read DR's stream.");
  ff.anchor = { t: Date.parse(m[1]) / 1000, seq: Number(m[2]) };
}
const segAt = (t) => ff.anchor.seq + Math.floor((t - ff.anchor.t) / FF.SEG);
const segTime = (s) => ff.anchor.t + (s - ff.anchor.seq) * FF.SEG;
const segUrl = (s) => `${FF.BASE}${String(Math.floor(s / 2000) + 1).padStart(5, "0")}/seg_96000-${String(s).padStart(8, "0")}.ts`;
const MAX_SEGS = 3200;   // about 6 hours per playlist; at its end the show carries on in a new one
const liveEdge = () => Date.now() / 1000 - 20;

// A playlist from time t up to (almost) live, played like a recording.
function ffPlaylist(t) {
  const first = segAt(t), last = Math.min(segAt(liveEdge()), first + MAX_SEGS);
  const lines = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:7", `#EXT-X-MEDIA-SEQUENCE:${first}`, "#EXT-X-PLAYLIST-TYPE:VOD"];
  for (let s = first; s <= last; s++) lines.push(`#EXTINF:${FF.SEG.toFixed(5)},`, segUrl(s));
  lines.push("#EXT-X-ENDLIST");
  return { text: lines.join("\n") + "\n", baseT: segTime(first) };
}
const showTime = () => ff.baseT + ffAudio.currentTime;

async function ffPlayFrom(t) {
  t = Math.min(t, liveEdge() - 10);
  ff.loading = true;
  try { await ffLoad(t); } finally { ff.loading = false; }
}
async function ffLoad(t) {
  if (!ff.anchor) await ffLoadAnchor();
  const { text, baseT } = ffPlaylist(t);
  ff.baseT = baseT;
  const url = URL.createObjectURL(new Blob([text], { type: "application/vnd.apple.mpegurl" }));
  if (ff.hls) { ff.hls.destroy(); ff.hls = null; }
  ffAudio.volume = Number(store.get("volume") || "100") / 100;
  const offset = t - baseT;
  if (window.Hls && Hls.isSupported()) {
    ff.hls = new Hls({ startPosition: offset, maxBufferLength: 60 });
    ff.hls.on(Hls.Events.ERROR, (_, d) => { if (d.fatal) { log("Stream trouble: " + d.details + ", retrying."); setTimeout(() => ff.state === "show" && ffPlayFrom(showTime()), 3000); } });
    ff.hls.loadSource(url);
    ff.hls.attachMedia(ffAudio);
  } else {
    ffAudio.src = url;
    ffAudio.addEventListener("loadedmetadata", () => { ffAudio.currentTime = offset; }, { once: true });
  }
  ff.state = "show";
  await ffAudio.play();
  ffAwake();
  ffRender();
}

// ---------- The song list ----------
function parseSong(title) {
  const s = title.replace(/^\/\s*/, ""), i = s.indexOf(" - ");
  return { artist: i >= 0 ? s.slice(0, i) : s, track: i >= 0 ? s.slice(i + 3) : "" };
}
// Turns "P3 said X at time T" into songs with a start and end in DR-stream time.
function ffSongsFrom(events) {
  const out = [];
  let cur = null;
  const shift = FF.ICY_DELAY_S + lead();
  for (const e of events) {
    const title = (e.title || "").trim();
    if (!title) continue;                        // blank: tells us nothing
    const t = Date.parse(e.t) / 1000 - shift;
    if (title.startsWith("/")) {
      if (cur && cur.title === title) continue;
      if (cur) { cur.end = t; out.push(cur); }
      cur = { title, start: t, end: null, ...parseSong(title) };
    } else if (cur) { cur.end = t; out.push(cur); cur = null; }
  }
  if (cur) out.push(cur);
  return out;
}
// Beta: songs found in the audio after the show. Exact times, so no lag to make up for: start at the
// music, come back just before the hosts' first word. Titles come from P3's song info when we have it.
// While the show is on, the audio has been checked up to `until` (a few minutes behind live): a song
// still playing there has no end yet, and past it P3's song info is used.
function ffSongsFromAudio(found, icy) {
  const until = Date.parse(found.until) / 1000 || Infinity;
  const songs = found.songs.map((x) => {
    const start = Date.parse(x.start) / 1000, end = x.end ? Date.parse(x.end) / 1000 : null;
    const named = icy.find((s) => s.start + lead() >= start - 30 && s.start + lead() < (end ?? until));   // icy times already moved by lead()
    return { title: "audio " + x.start, start, end: end == null ? null : end - lead(), ...(named ? parseSong(named.title) : { artist: "P3's song", track: "" }) };
  });
  return songs.concat(icy.filter((s) => s.start > until));
}
async function ffLoadLog(force) {
  const date = ff.pick ? ff.pick.date : cphDate();
  if (!force && ff.logDate === date && Date.now() - ff.logAt < 60000) return;
  ff.logAt = Date.now();
  const getJson = async (name) => {
    const r = await fetch(`${FF.LOG}${name}.json?t=${Date.now()}`, { cache: "no-store" });
    return r.status === 404 ? null : r.json();
  };
  try {
    const [events, morning, rest] = await Promise.all([getJson(date).then((x) => x || []),
      beta() ? getJson(date + "-audio").catch(() => null) : null,
      beta() ? getJson(date + "-day-audio").catch(() => null) : null]);
    if (date !== (ff.pick ? ff.pick.date : cphDate())) return;   // another show was picked meanwhile
    const found = ffJoin(morning, rest);
    ff.events = events.length; ff.logDate = date;
    ff.fromAudio = !!(found && found.songs && found.songs.length);
    ff.audioUntil = ff.fromAudio ? (found.done ? Infinity : Date.parse(found.until) / 1000) : 0;
    ff.songs = ff.fromAudio ? ffSongsFromAudio(found, ffSongsFrom(events)) : ffSongsFrom(events);
    if (ff.fromAudio) ff.events = ff.events || ff.songs.length;
  } catch (e) { log("Couldn't load today's song list: " + e.message); }
  ffRender();
}
// The morning show and the rest of the day are checked separately and overlap by a few minutes:
// one list, with a song found in both kept once.
function ffJoin(morning, rest) {
  const files = [morning, rest].filter((f) => f && f.songs);
  if (!files.length) return null;
  const songs = [];
  for (const f of files) for (const s of f.songs) {
    const last = songs.at(-1);
    // Music still on where a finished (or earlier) check stopped: that's as far as we know it.
    const x = { start: s.start, end: s.end || (f.done || f !== files.at(-1) ? f.until : null) };
    if (last && (last.end == null || x.start < last.end)) { if (last.end && (!x.end || x.end > last.end)) last.end = x.end; }
    else songs.push(x);
  }
  return { songs, until: files.at(-1).until, done: !!(rest && rest.done) };
}
const songAt = (t) => ff.songs.find((s) => s.start <= t + 0.5 && (s.end == null || t < s.end - 2));

// ---------- Swapping songs ----------
setInterval(ffTick, 500);
async function ffTick() {
  if (ff.state === "off" || ff.state === "paused") return;
  const now = Date.now() / 1000;
  if (ff.state === "show") {
    const t = showTime();
    const s = songAt(t);
    if (s && autoSwap() && !ff.handled.has(s.title + s.start)) return ffSwap(s);
    const key = s ? s.title + s.start : null;
    if (key !== ff.onAir) { ff.onAir = key; if (s && !autoSwap()) log(`P3 plays ${s.artist}${s.track ? " - " + s.track : ""}. Press back for your music instead.`); }
    if (ffAudio.ended || (ffAudio.paused && !ff.busy && !ff.loading)) ffPlayFrom(t);   // reached the end of the playlist
    if (ff.songs.length && (ff.songs.at(-1).end == null || t > ff.songs.at(-1).start)) ffLoadLog();
    else if (beta() && (!ff.fromAudio || t > ff.audioUntil - 240)) ffLoadLog();   // the audio check is a few minutes behind live
  } else if (ff.state === "spotify" && now >= ff.returnAt && !ff.busy) {
    ff.busy = true;
    try { await ffAfterYourSong(); } finally { ff.busy = false; }
  }
  if (Math.round(now * 2) % 2 === 0) ffRender();
}

async function ffSwap(s, from = s.start) {
  ff.handled.add(s.title + s.start);
  ffAudio.pause();
  ff.state = "spotify"; ff.song = s; ff.busy = true; ff.spotifyName = null; spState = null;
  ff.returnAt = Date.now() / 1000 + 180;
  ffRender();
  try {
    const p3len = s.end != null ? s.end - Math.max(s.start, from) : 0;   // what's left of P3's song
    const target = $("ffFit").checked && p3len > 60 ? p3len : 0;
    const { name } = await startOnPhone(target);
    log(`P3 plays ${s.artist} - ${s.track}${p3len ? ` (${fmtLen(p3len)})` : ""}. Your Spotify on ${name} instead.`);
    await ffWatchSpotify(true);
  } catch (e) {
    log(e.message); status(e.message);
    ff.state = "show"; ffAudio.play().catch(() => {});
  } finally { ff.busy = false; }
  ffRender();
}

// Ask Spotify how long your song has left; come back to the show when it ends.
// If you skip a song in Spotify, the next check sees the new song and waits for that one instead.
async function ffWatchSpotify(first) {
  for (let i = 0; i < (first ? 6 : 1); i++) {
    if (first) await new Promise((r) => setTimeout(r, 1200));
    try {
      const r = await api("/me/player");
      if (r && r.item && r.is_playing) {
        ff.spotifyTrack = r.item.id;
        ff.returnAt = Date.now() / 1000 + (r.item.duration_ms - r.progress_ms) / 1000 - 0.8;
        ff.spotifyName = `${r.item.artists?.[0]?.name || ""} - ${r.item.name}`;
        return;
      }
    } catch (e) { console.warn(e); }
  }
  if (first) ff.returnAt = Date.now() / 1000 + 180;   // Spotify didn't say; guess 3 minutes
}
setInterval(() => { if (ff.state === "spotify" && !ff.busy) ffWatchSpotify(false); }, 10000);

async function ffAfterYourSong() {
  await ffLoadLog(true);
  const s = ff.songs.find((x) => x.title + x.start === ff.song.title + ff.song.start)
    || ff.songs.find((x) => Math.abs(x.start - ff.song.start) < 30 && x.title.startsWith("audio") === ff.song.title.startsWith("audio")) || ff.song;
  if (ff.fromAudio && s === ff.song && ff.song.title.startsWith("audio")) {
    // A newer check says that wasn't a song after all (e.g. a jingle): go back to where we left the show.
    return ffBackToShow(ff.song.start, "That was only a jingle, back to the show.");
  }
  if (s.end == null) {   // you're close to live and P3's song isn't over yet: one more of yours
    log("P3's song is still on, playing another of yours.");
    await ffWatchSpotify(true);
    return;
  }
  await ffBackToShow(s.end, "Your song is over, back to the show.");
}
async function ffBackToShow(t, why, point) {
  log(why);
  spState = null;
  try { await api("/me/player/pause", { method: "PUT" }); } catch (e) { log("Couldn't pause Spotify: " + e.message); }
  // Remember your song and the spot, so the back button can pick it up again.
  try { resumePoint = point || spotifyPoint(await api("/me/player")) || resumePoint; } catch {}
  ff.song = null;
  await ffPlayFrom(t);
}

// ---------- Controls ----------
async function ffStart() {
  if (mode !== "off") await stopAll();
  await ffLoadLog(true);
  const [h, m] = ($("ffStartAt").value || "06:00").split(":").map(Number);
  const start = Date.parse(`${ff.pick ? ff.pick.date : cphDate()}T00:00:00Z`) / 1000 + h * 3600 + m * 60 - cphOffset();
  if (start > liveEdge()) return log("That hasn't been on yet.");
  ff.handled.clear();
  if (!pool.length) loadPool().catch((e) => log(e.message));
  if (beta() && ff.fromAudio) log(`Beta: that day's ${ff.songs.length} songs were found in the show's audio, so you come back as the hosts start talking.`);
  else if (beta()) log("Beta: this show hasn't been checked for songs yet, so using P3's song info for now.");
  if (!ff.events) log("No song list for this show yet. P3's songs play, and back still swaps one for yours.");
  else if (!ff.fromAudio) log(`The song list has ${ff.songs.length} songs.`);
  await ffPlayFrom(start);
  ffMediaHandlers();
}
function cphOffset() {   // Copenhagen's offset from UTC right now, in seconds
  const p = new Intl.DateTimeFormat("en-US", { timeZone: "Europe/Copenhagen", timeZoneName: "shortOffset" }).formatToParts(new Date());
  const o = (p.find((x) => x.type === "timeZoneName")?.value || "GMT+1").match(/([+-]\d+)/);
  return (o ? Number(o[1]) : 1) * 3600;
}
async function ffPause() {
  if (ff.state === "spotify") { try { await api("/me/player/pause", { method: "PUT" }); } catch (e) { log(e.message); } ff.pausedFrom = "spotify"; ff.leftAt = ff.returnAt - Date.now() / 1000; }
  else if (ff.state === "show") { ffAudio.pause(); ff.pausedFrom = "show"; }
  else return;
  ff.state = "paused"; ffRender();
}
async function ffResume() {
  if (ff.state === "off") return ffStart();
  if (ff.state !== "paused") return;
  if (ff.pausedFrom === "spotify") {
    try { await api("/me/player/play", { method: "PUT" }); } catch (e) { log(e.message); }
    ff.state = "spotify"; ff.returnAt = Date.now() / 1000 + ff.leftAt; ffWatchSpotify(true);
  } else { ff.state = "show"; await ffAudio.play().catch(() => ffPlayFrom(showTime())); }
  ffRender();
}
async function ffStop() {
  if (ff.state === "spotify" || (ff.state === "paused" && ff.pausedFrom === "spotify")) { try { await api("/me/player/pause", { method: "PUT" }); } catch {} }
  if (ff.hls) { ff.hls.destroy(); ff.hls = null; }
  ffAudio.pause(); ffAudio.removeAttribute("src");
  ff.state = "off"; ff.song = null;
  if (ffWake) { ffWake.release().catch(() => {}); ffWake = null; }
  ffRender();
}
function ffSeek(d) {
  if (ff.state !== "show") return;
  const t = showTime() + d;
  if (d < 0) for (const s of ff.songs) if (s.start >= t - 1) ff.handled.delete(s.title + s.start);
  if (t < ff.baseT || t > liveEdge() - 10) ffPlayFrom(t); else ffAudio.currentTime += d;
}

let ffWake = null;
async function ffAwake() {
  if (!$("awake").checked || !("wakeLock" in navigator)) return;
  try { if (!ffWake || ffWake.released) ffWake = await navigator.wakeLock.request("screen"); } catch {}
}
document.addEventListener("visibilitychange", () => {
  if (document.hidden || ff.state === "off") return;
  ffAwake();
  if (ff.state === "spotify" && Date.now() / 1000 >= ff.returnAt) log("Catching up after the screen was off.");
});

function ffRender() {
  if (ff.state === "off") {
    $("ffSource").textContent = `${ff.pick ? ff.pick.title : "The morning show"} from the start`;
    const inShow = ff.pick ? ff.songs.filter((s) => s.start >= ff.pick.start && s.start < ff.pick.end).length : ff.songs.length;
    $("ffNow").textContent = inShow ? `${inShow} P3 songs${autoSwap() ? " swapped for yours" : ", press back to swap one for yours"}${ff.fromAudio ? " (beta: found in the audio)" : ""}` : "No song list for this show yet";
    $("ffBig").textContent = `Play from ${$("ffStartAt").value || "06:00"}`;
    $("ffBig").className = "go";
  } else if (ff.state === "spotify" || (ff.state === "paused" && ff.pausedFrom === "spotify")) {
    const left = Math.max(0, Math.round(ff.returnAt - Date.now() / 1000));
    $("ffSource").textContent = "Your Spotify";
    $("ffNow").textContent = (ff.spotifyName ? ff.spotifyName : "Your music") + (ff.song ? `\ninstead of ${ff.song.artist} - ${ff.song.track}` : "");
    $("ffBig").textContent = ff.state === "paused" ? "Paused" : `Back to the show (${fmtLen(left)})`;
    $("ffBig").className = "back";
  } else {
    const t = showTime(), behind = Math.max(0, Date.now() / 1000 - t);
    $("ffSource").textContent = "P3 · the show";
    $("ffNow").textContent = behind > 86400 ? `On air ${dayName(t)} at ${clock(t)}` : `On air at ${clock(t)} · ${Math.floor(behind / 3600)} h ${Math.floor((behind % 3600) / 60)} min behind live`;
    const s = songAt(t);
    if (s && s.end != null) $("ffNow").textContent += `\nP3 plays ${s.artist}${s.track ? " - " + s.track : ""}`;
    $("ffBig").textContent = ff.state === "paused" ? "Paused" : s && s.end != null ? "My music instead of this song" : "Skip to my music";
    $("ffBig").className = "";
  }
  const playing = ff.state === "show" || ff.state === "spotify";
  $("ffPlayPause").textContent = playing ? "⏸" : "▶";
  $("ffNext").disabled = ff.state !== "spotify";
  $("ffP3Song").classList.toggle("hidden", ff.state !== "spotify" || !ff.song);
  $("ffLeadVal").textContent = beta() ? `back ${lead()} s before the hosts talk` : `${lead()} s early`;
  if ("mediaSession" in navigator && ff.state !== "off") {
    navigator.mediaSession.metadata = new MediaMetadata({ title: $("ffNow").textContent.split("\n")[0], artist: "P3 DJ Forfra",
      artwork: [{ src: "icon.svg", sizes: "512x512", type: "image/svg+xml" }] });
  }
}
function ffMediaHandlers() {
  if (!("mediaSession" in navigator)) return;
  navigator.mediaSession.setActionHandler("play", ffResume);
  navigator.mediaSession.setActionHandler("pause", ffPause);
  navigator.mediaSession.setActionHandler("stop", ffStop);
  navigator.mediaSession.setActionHandler("previoustrack", () => ffBack());
  navigator.mediaSession.setActionHandler("nexttrack", () => ff.state === "spotify" ? api("/me/player/next", { method: "POST" }).then(() => setTimeout(() => ffWatchSpotify(true), 500)) : ffSkipNow());
}
// Back button flips: show -> your Spotify -> back to the hosts.
// - During the show: your music now, in place of the rest of P3's song (see ffSkipNow).
// - During your Spotify song: stop it and carry on with the show where P3's song ended.
// A back press while Spotify plays lands in Spotify; app.js spots it and calls this.
async function ffBack() {
  if (ff.state === "spotify" && !ff.busy) {
    return ffBackToShow(ff.song ? (ff.song.end ?? showTime()) : showTime(), "Back button: back to the hosts.");
  }
  if (ff.state === "show" && !ff.busy) return ffSkipNow("Back button");
}
// Your music right away. During a P3 song it takes the rest of that song, and the show carries on
// where the song ends. Between songs (a song P3 didn't announce, a dull bit) it takes the time up
// to P3's next song, at most 4 minutes.
async function ffSkipNow(who) {
  if (ff.state !== "show" || ff.busy) return;
  const t = showTime();
  const s = songAt(t);
  if (s && s.end != null) {
    if (who) log(`${who}: your music instead of the rest of ${s.artist}${s.track ? " - " + s.track : ""}.`);
    return ffSwap(s, t);
  }
  const next = ff.songs.find((x) => x.start > t);
  ffSwap({ title: "manual", start: t, end: next ? Math.min(next.start, t + 240) : t + 210, artist: "this bit", track: "of the show" });
}

// ---------- Which show ----------
const dayName = (t) => new Date(t * 1000).toLocaleDateString("en-GB", { timeZone: "Europe/Copenhagen", weekday: "long", day: "numeric", month: "short" });
const isFredag = (s) => /^lange\s?fredag/i.test(s.title);
async function ffLoadShows() {
  try {
    const r = await fetch(`${FF.LOG}shows.json?t=${Date.now()}`, { cache: "no-store" });
    if (r.ok) ff.shows = (await r.json()).shows.map((s) => ({ title: s.title, episode: s.episode, start: Date.parse(s.start) / 1000, end: Date.parse(s.end) / 1000 }));
  } catch (e) { log("Couldn't load P3's list of shows: " + e.message); }
  ffShowMenu();
}
// This morning's show and the latest Lange Fredag first, then every show of the past week by day.
function ffShowMenu() {
  const sel = $("ffShow"), aired = ff.shows.filter((s) => s.start < liveEdge() - 60).reverse();
  const opt = (s, name) => `<option value="${s.start}">${esc(name)}</option>`;
  const fredag = aired.find(isFredag);
  let html = `<option value="">This morning's show</option>`;
  if (fredag) html += opt(fredag, `Lange Fredag, ${dayName(fredag.start)}`);
  const days = new Map();
  for (const s of aired) { const d = dayName(s.start); days.set(d, [...(days.get(d) || []), s]); }
  for (const [d, list] of days) html += `<optgroup label="${esc(d)}">${list.reverse().map((s) => opt(s, `${clock(s.start)} ${s.title}`)).join("")}</optgroup>`;
  sel.innerHTML = html;
  sel.value = ff.pick ? String(ff.pick.start) : "";
}
async function ffPick(value) {
  const s = ff.shows.find((x) => String(x.start) === value);
  const playing = ff.state !== "off";
  if (playing) await ffStop();
  ff.pick = s ? { ...s, date: new Intl.DateTimeFormat("sv-SE", { timeZone: "Europe/Copenhagen" }).format(new Date(s.start * 1000)) } : null;
  $("ffStartAt").value = s ? clock(s.start).replace(".", ":") : store.get("ffStartAt") || "06:00";
  ff.songs = []; ff.events = 0; ff.fromAudio = false;
  if (playing) await ffStart(); else await ffLoadLog(true);
}

function ffInit() {
  $("ffStartAt").value = store.get("ffStartAt") || "06:00";
  $("ffStartAt").onchange = () => { if (!ff.pick) store.set("ffStartAt", $("ffStartAt").value); ffRender(); };
  $("ffShow").onchange = () => ffPick($("ffShow").value);
  $("ffShow").onfocus = () => { if (ff.shows.length) ffShowMenu(); };
  ffLoadShows();
  $("ffFit").checked = store.get("ffFit") !== "0";
  $("ffFit").onchange = () => store.set("ffFit", $("ffFit").checked ? "1" : "0");
  $("ffBig").onclick = () => ff.state === "off" ? ffStart() : ff.state === "show" ? ffSkipNow()
    : ff.state === "spotify" && ff.song ? ffBackToShow(ff.song.end ?? showTime(), "You went back to the show.") : ffResume();
  $("ffPlayPause").onclick = () => (ff.state === "show" || ff.state === "spotify" ? ffPause() : ffResume());
  $("ffStop").onclick = ffStop;
  $("ffBack").onclick = () => ffSeek(-30);
  $("ffFwd").onclick = () => ffSeek(30);
  $("ffNext").onclick = async () => {
    try { await api("/me/player/next", { method: "POST" }); log("Next song on Spotify."); setTimeout(() => ffWatchSpotify(true), 500); }
    catch (e) { log("Couldn't skip on Spotify: " + e.message); }
  };
  $("ffP3Song").onclick = () => ff.song && ffBackToShow(ff.song.start, "Playing P3's song after all.");
  const nudge = (d) => { store.set(leadKey(), String(Math.max(-10, Math.min(30, lead() + d)))); ff.songs = []; ffLoadLog(true); ffRender(); };
  $("ffEarlier").onclick = () => nudge(beta() ? 1 : 3);
  $("ffLater").onclick = () => nudge(beta() ? -1 : -3);
  $("ffAuto").checked = autoSwap();
  $("ffAuto").onchange = () => {
    store.set("ffAuto", $("ffAuto").checked ? "1" : "0");
    log($("ffAuto").checked ? "Every P3 song is swapped for yours." : "P3's songs play. Press back for your music, and back again for the hosts.");
    ffRender();
  };
  $("ffBeta").checked = beta();
  $("ffBeta").onchange = () => {
    store.set("ffBeta", $("ffBeta").checked ? "1" : "0");
    log($("ffBeta").checked ? "Beta on: song times found in the show's audio, when today's show has been checked." : "Beta off: song times from P3's song info.");
    ff.songs = []; ff.handled.clear(); ffLoadLog(true);
  };
  ffLoadLog(true);
  ffRender();
}
