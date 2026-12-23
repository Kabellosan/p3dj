// Returns what a DR channel is playing right now (?channel=p4kbh; P3 without it), read from the
// public stream's ICY metadata. The answer names the channel, so the app knows it was understood.
// Songs look like "/ Artist - Title"; talk segments carry the show description.
// Browsers can't read this themselves: the stream's CORS rules block the Icy-MetaData header.
// Only these streams can be asked for. Same list as config.js.
const STREAMS = new Map(Object.entries({
  p3: "A05H", p1: "A03H", p2: "A04H", p6: "A29H", p8: "A22H",
  p4kbh: "A08H", p4sjaelland: "A11H", p4fyn: "A07H", p4aarhus: "A14H", p4vest: "A09H",
  p4nord: "A10H", p4trekanten: "A13H", p4syd: "A12H", p4esbjerg: "A15H", p4bornholm: "A06H",
  p5kbh: "A28H", p5sjaelland: "A19H", p5fyn: "A02H", p5aarhus: "A24H", p5vest: "A17H",
  p5nord: "A18H", p5trekanten: "A23H", p5syd: "A20H", p5esbjerg: "A26H", p5bornholm: "A30H",
  p5: "A28H",   // web app v27 knew one P5
}));
const cors = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "*", "Cache-Control": "no-store" };

async function readTitle(code: string): Promise<string> {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), 8000);
  try {
    const r = await fetch(`https://live-icy.dr.dk/A/${code}.mp3`, { headers: { "Icy-MetaData": "1", "User-Agent": "p3dj" }, signal: ctrl.signal });
    const metaint = Number(r.headers.get("icy-metaint"));
    if (!metaint || !r.body) throw new Error("no icy metadata");
    const reader = r.body.getReader();
    let buf = new Uint8Array(0);
    const need = async (n: number) => {
      while (buf.length < n) {
        const { value, done } = await reader.read();
        if (done) throw new Error("stream ended");
        const b = new Uint8Array(buf.length + value.length);
        b.set(buf); b.set(value, buf.length); buf = b;
      }
    };
    await need(metaint + 1);
    const len = buf[metaint] * 16;
    await need(metaint + 1 + len);
    const raw = new TextDecoder().decode(buf.slice(metaint + 1, metaint + 1 + len)).replace(/\0+$/, "");
    reader.cancel().catch(() => {});
    const m = raw.match(/StreamTitle='([\s\S]*?)';/);
    return m ? m[1] : raw;
  } finally {
    clearTimeout(timer);
    ctrl.abort();
  }
}

export function parse(title: string) {
  const t = title.trim();
  const song = t.startsWith("/");
  let artist: string | null = null, track: string | null = null;
  if (song) {
    const s = t.replace(/^\/\s*/, "");
    const i = s.indexOf(" - ");
    artist = i >= 0 ? s.slice(0, i) : s;
    track = i >= 0 ? s.slice(i + 3) : null;
  }
  return { song, artist, track, title: song ? t : t.slice(0, 200) };
}

// Spotify's Android share links (spotify.link/…) hide the playlist id behind a redirect the
// browser can't follow. ?link=<short link> returns { id } for spotify.link hosts only.
const SHORT_HOSTS = new Set(["spotify.link", "spotify.app.link"]);
async function resolveLink(link: string) {
  const u = new URL(link);
  if (!SHORT_HOSTS.has(u.hostname)) throw new Error("not a spotify short link");
  const r = await fetch(u, { redirect: "follow", headers: { "User-Agent": "Mozilla/5.0 (p3dj)" } });
  const text = r.url + " " + (await r.text()).slice(0, 200000);
  const m = text.match(/open\.spotify\.com\/(?:intl-[a-z]+\/)?playlist\/([A-Za-z0-9]{22})/) || text.match(/spotify:playlist:([A-Za-z0-9]{22})/);
  if (!m) throw new Error("no playlist found in that link");
  return { id: m[1] };
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { headers: cors });
  const link = new URL(req.url).searchParams.get("link");
  if (link) {
    try { return Response.json(await resolveLink(link), { headers: cors }); }
    catch (e) { return Response.json({ error: String(e) }, { status: 400, headers: cors }); }
  }
  const channel = new URL(req.url).searchParams.get("channel") || "p3";
  const code = STREAMS.get(channel);
  if (!code) return Response.json({ error: "unknown channel" }, { status: 400, headers: cors });
  try {
    return Response.json({ ...parse(await readTitle(code)), channel, at: Date.now() }, { headers: cors });
  } catch (e) {
    return Response.json({ error: String(e) }, { status: 502, headers: cors });
  }
});
