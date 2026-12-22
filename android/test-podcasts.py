"""Serves a made-up podcast feed for every show, with 5 minutes of tone, for the emulator test."""
import http.server, io, math, struct, wave
from datetime import datetime, timedelta, timezone
from email.utils import format_datetime

HOST, SECONDS, RATE = "http://10.0.2.2:8000", 300, 8000
buf = io.BytesIO()
with wave.open(buf, "wb") as w:
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(RATE)
    w.writeframes(b"".join(struct.pack("<h", int(3000 * math.sin(i * 0.3))) for i in range(RATE)) * SECONDS)
SOUND = buf.getvalue()

def feed(slug):
    now = datetime.now(timezone.utc)
    items = "".join(f"""<item><guid>{n}</guid><title>Episode {n}</title><description>About {slug}</description>
<pubDate>{format_datetime(now - timedelta(days=4 - n))}</pubDate><itunes:duration>00:05:00</itunes:duration>
<enclosure url="{HOST}/{slug}-{n}.wav" type="audio/wav"/></item>""" for n in (3, 2, 1))
    return f"""<?xml version="1.0" encoding="utf-8"?><rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
<channel><title>{slug}</title><description>Test show</description>{items}</channel></rss>""".encode()

class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        wav = self.path.endswith(".wav")
        body = SOUND if wav else feed(self.path.strip("/"))
        start = int(self.headers.get("Range", "bytes=0-")[6:].split("-")[0]) if wav else 0
        self.send_response(206 if start else 200)
        self.send_header("Content-Type", "audio/wav" if wav else "application/rss+xml")
        self.send_header("Content-Length", str(len(body) - start))
        if start: self.send_header("Content-Range", f"bytes {start}-{len(body) - 1}/{len(body)}")
        self.end_headers()
        try: self.wfile.write(body[start:])
        except (BrokenPipeError, ConnectionResetError): pass
    def log_message(self, *a): pass

if __name__ == "__main__":
    http.server.ThreadingHTTPServer(("0.0.0.0", 8000), H).serve_forever()
