import html, http.server, re, sys, threading, urllib.parse
CAPS = b'''<?xml version="1.0" encoding="UTF-8"?><caps><server title="Fixture"/><limits default="50" max="100"/>
<searching><search available="yes" supportedParams="q"/><tv-search available="no" supportedParams="q"/><movie-search available="no" supportedParams="q"/><music-search available="no" supportedParams="q"/><audio-search available="no" supportedParams="q"/><book-search available="no" supportedParams="q"/></searching>
<categories><category id="2000" name="Movies"/><category id="5000" name="TV"/><category id="8000" name="Other"/></categories></caps>'''
# A unique saved query gets one baseline, then a stable new publication.
watched = set()
lock = threading.Lock()
def search(q):
    item = 1
    if re.fullmatch(r"chunkswatch[a-f0-9]{16}", q):
        with lock:
            if q in watched:
                item = 2
            watched.add(q)
    h = ("c" if item == 1 else "d") * 40
    magnet = f'<torznab:attr name="magneturl" value="magnet:?xt=urn:btih:{h}"/>' if item == 2 else ""
    link = f"magnet:?xt=urn:btih:{h}" if item == 2 else "https://fixture.example/dl/1.torrent"
    q = html.escape(q)
    return f'''<?xml version="1.0" encoding="UTF-8"?><rss version="2.0" xmlns:torznab="http://torznab.com/schemas/2015/feed"><channel><title>Fixture</title>
<item><title>Fixture Linux {q} ISO</title><guid>fixture-{item}</guid><link>{link}</link><size>1048576</size>
<pubDate>Fri, 04 Dec 2026 10:00:00 +0000</pubDate><category>8000</category><enclosure url="{link}" length="1048576" type="application/x-bittorrent"/>
{magnet}<torznab:attr name="seeders" value="12"/><torznab:attr name="peers" value="15"/><torznab:attr name="infohash" value="{h}"/><torznab:attr name="category" value="8000"/></item>
</channel></rss>'''.encode()
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        u = urllib.parse.urlparse(self.path); qs = urllib.parse.parse_qs(u.query)
        if qs.get("apikey", [""])[0] != "fixturekey":
            self.send_response(401); self.end_headers(); return
        t = qs.get("t", [""])[0]
        body = CAPS if t == "caps" else search(qs.get("q", ["test"])[0])
        self.send_response(200); self.send_header("Content-Type", "application/xml"); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    def log_message(self, *a): sys.stderr.write("TZ " + self.path.split("apikey")[0] + "\n")
http.server.ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
