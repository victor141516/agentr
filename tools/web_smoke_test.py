# Smoke test of the web remote (docs/web-remote.md): asks to connect, waits for approval on the phone,
# opens the WebSocket, lists conversations, sends a message in a new one and follows it live, then deletes it.
# Usage: python3 tools/web_smoke_test.py https://PHONE_IP:8443   (turn the web access on first)
import base64, http.cookiejar, json, os, socket, ssl, sys, time, urllib.request

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8080"
ctx = ssl._create_unverified_context()
jar = http.cookiejar.CookieJar()
opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar), urllib.request.HTTPSHandler(context=ctx))

def call(path, body=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(BASE + path, data=data, method="GET" if body is None else "POST",
                                 headers={"Content-Type": "application/json", "User-Agent": "Mozilla/5.0 (X11; Linux x86_64) Chrome/140 webtest"})
    try:
        with opener.open(req, timeout=10) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")

t0 = time.time()
while True:
    try:
        st, r = call("/api/hello", {})
    except (urllib.error.URLError, ConnectionError, OSError):
        if time.time() - t0 > 90: sys.exit("server never came up")
        time.sleep(0.5); continue
    print(f"{time.time()-t0:5.1f}s hello {st} {r}", flush=True)
    if r.get("status") != "pending":
        break
    time.sleep(1.5)
if r.get("status") != "approved":
    sys.exit(1)

# WebSocket, as the page does
host = BASE.split("://")[1]
h, p = host.split(":")
raw = socket.create_connection((h, int(p)))
s = ctx.wrap_socket(raw, server_hostname=h) if BASE.startswith("https") else raw
cookie = "; ".join(f"{c.name}={c.value}" for c in jar)
key = base64.b64encode(os.urandom(16)).decode()
s.sendall(f"GET /ws HTTP/1.1\r\nHost: {host}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\nCookie: {cookie}\r\n\r\n".encode())
resp = b""
while b"\r\n\r\n" not in resp:
    resp += s.recv(1)
print("ws:", resp.split(b"\r\n")[0].decode(), flush=True)

def send_text(t):
    data = t.encode(); mask = os.urandom(4)
    s.sendall(bytes([0x81, 0x80 | len(data)]) + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))

def recv_frame():
    b0, b1 = s.recv(1)[0], s.recv(1)[0]
    n = b1 & 0x7f
    if n == 126: n = int.from_bytes(s.recv(2), "big")
    elif n == 127: n = int.from_bytes(s.recv(8), "big")
    data = b""
    while len(data) < n: data += s.recv(n - len(data))
    return data.decode(errors="replace")

send_text("ping")
print("ws <-", recv_frame(), flush=True)

st, convs = call("/api/conversations")
print("conversations", st, len(convs), [c["title"] for c in convs[:3]], flush=True)
st, c = call("/api/conversations/" + convs[0]["id"])
print("conversation", st, c.get("title"), "messages:", len(c.get("messages", [])), "run:", bool(c.get("run")), flush=True)
st, new = call("/api/conversations", {})
print("new", st, new, flush=True)
st, r = call(f"/api/conversations/{new['id']}/send", {"text": "Responde solo con la palabra: pong"})
print("send", st, r, flush=True)
end = time.time() + 40
s.settimeout(2)
while time.time() < end:
    try:
        ev = json.loads(recv_frame())
    except socket.timeout:
        send_text("ping"); continue
    if ev.get("id") == new["id"] and ev["type"] in ("delta", "run"):
        print("ws <-", ev["type"], ev.get("text") or (ev.get("run") or {}).get("status"), flush=True)
        if ev["type"] == "run" and ev.get("run") is None:
            break
st, c = call("/api/conversations/" + new["id"])
print("final:", [m["parts"][0].get("text") for m in c["messages"] if m["parts"]], flush=True)
call(f"/api/conversations/{new['id']}/delete", {})
print("held open; idle", flush=True)
time.sleep(5)
