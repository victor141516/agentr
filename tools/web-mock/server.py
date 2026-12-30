#!/usr/bin/env python3
"""Mock of Agentr's web remote (docs/web-remote.md), to develop and test the web page without the phone.

Serves app/src/main/assets/web/ and fakes the same API and WebSocket as web/WebApi.kt, with in-memory
conversations and scripted agent runs. Standard library only.

    python3 tools/web-mock/server.py [--port 8099] [--approve auto|manual] [--seed]

Scripted replies (the message text decides, case-insensitive):
    herramienta  a tool call (device_info) with its result
    captura      a tool call that returns an image (take_screenshot)
    tareas       a task list (todo_write) that advances step by step
    permiso      a tool that needs approval (approve / deny from the page)
    pregunta     an ask_user question with buttons
    clave        a request_secret field (with "guardada": one is already saved with that name)
    error        the turn fails with an error
    largo        long Markdown (headings, list, table, code)
    lento        streams slowly (to test stop and the queue)
    anything else: a short echo reply
After every run a suggested reply is published.

Test hooks (no session needed): POST /mock/approve | /mock/reject | /mock/kick | /mock/mode {approve} | /mock/reset,
GET /mock/state.
"""
import argparse
import base64
import hashlib
import http.server
import json
import os
import socketserver
import struct
import threading
import time
import uuid
import zlib
from urllib.parse import parse_qs, urlparse

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
WEB = os.path.join(ROOT, "app", "src", "main", "assets", "web")
MEDIA = os.path.join(os.path.dirname(os.path.abspath(__file__)), "media")
COOKIE = "agentr_session"

lock = threading.RLock()
args = None


def now_ms():
    return int(time.time() * 1000)


def new_id():
    return str(uuid.uuid4())


# ---- Media -------------------------------------------------------------------------------------------------

def png(w, h, rgb):
    raw = b"".join(b"\x00" + bytes(rgb) * w for _ in range(h))
    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + \
        chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b"")


def media_file(name, data):
    os.makedirs(MEDIA, exist_ok=True)
    path = os.path.join(MEDIA, name)
    with open(path, "wb") as f:
        f.write(data)
    return path


# ---- State -------------------------------------------------------------------------------------------------

class Session:
    def __init__(self, token, ip, ua):
        self.token, self.ip, self.ua = token, ip, ua
        self.status = "pending"
        self.created = time.time()
        self.sockets = set()


sessions = {}
conversations = {}   # id -> dict (the conversation JSON without run/queued/suggestion)
runs = {}            # id -> run dict (live)
queued = {}          # id -> text
suggestions = {}     # id -> (after_message_id, text)
stop_flags = {}      # id -> threading.Event
waiters = {}         # id -> (threading.Event, holder dict) for approvals / questions


def text_part(t):
    return {"type": "text", "text": t}


def message(role, parts, **extra):
    m = {"id": new_id(), "role": role, "createdAt": now_ms(), "parts": parts}
    m.update(extra)
    return m


def tool_part(name, title, summary, arguments, result=None):
    return {"type": "tool", "id": new_id(), "name": name, "title": title, "summary": summary, "category": None,
            "arguments": json.dumps(arguments, ensure_ascii=False), **({"result": result} if result else {})}


def result(content, images=(), files=(), status="done", error=False, ms=420, shown=None):
    r = {"content": content, "status": status, "isError": error, "durationMs": ms, "images": list(images), "files": list(files)}
    if shown:
        r["shown"] = shown
    return r


def create(title="Nueva conversación", messages=(), pinned=False, todo=(), updated=None, safe=False, tainted=False):
    cid = new_id()
    conversations[cid] = {"id": cid, "title": title, "pinned": pinned, "draft": "", "workingDirectory": None,
                          "todo": list(todo), "messages": list(messages), "updatedAt": updated or now_ms(), "routine": False,
                          "safeMode": safe, "tainted": safe and tainted}
    return cid


# ---- Settings, memory, routines, tools ----------------------------------------------------------------------

settings = {}
memory = []
routines = []
tools = []


def seed_settings():
    settings.clear()
    settings.update({"authMethod": "CLAUDE_OAUTH", "model": "claude-sonnet-mock", "reasoning": "MEDIUM", "maxSteps": 50,
                     "yoloMode": False, "memoryEnabled": True, "userName": "Víctor", "customInstructions": "",
                     "voiceEngine": "CLAUDE", "ttsRatePercent": 100})
    memory[:] = [{"id": "m1", "text": "Vive en Las Palmas", "createdAt": now_ms()}]
    routines[:] = [{"id": "r1", "name": "Resumen matinal", "prompt": "Resúmeme las notificaciones", "kind": "daily",
                    "minuteOfDay": 480, "days": [1, 2, 3, 4, 5], "enabled": True, "notify": True, "nextRun": now_ms() + 3_600_000}]
    tools[:] = [{"category": "Sistema", "description": "Información y ajustes", "tools": [
        {"name": "device_info", "title": "Información del dispositivo", "enabled": True, "sensitive": False, "alwaysAllowed": False}]},
        {"category": "Comunicación", "description": "SMS y llamadas", "tools": [
            {"name": "send_sms", "title": "Enviar SMS", "enabled": True, "sensitive": True, "alwaysAllowed": False}]}]


def settings_json():
    s = settings
    opt = lambda pairs: [{"value": v, "label": l} for v, l in pairs]
    return {"sections": [
        {"title": "Modelo", "fields": [
            {"key": "authMethod", "label": "Cuenta", "type": "select", "value": s["authMethod"],
             "options": opt([("CLAUDE_OAUTH", "Cuenta de Claude"), ("CODEX_OAUTH", "Cuenta de ChatGPT")])},
            {"key": "model", "label": "Modelo", "type": "select", "value": s["model"],
             "options": opt([("claude-sonnet-mock", "Sonnet (mock)"), ("claude-opus-mock", "Opus (mock)")])},
            {"key": "reasoning", "label": "Razonamiento", "type": "select", "value": s["reasoning"],
             "options": opt([("OFF", "Desactivado"), ("LOW", "Bajo"), ("MEDIUM", "Medio"), ("HIGH", "Alto")])},
            {"key": "maxSteps", "label": "Pasos máximos", "type": "int", "value": s["maxSteps"], "min": 1, "max": 500}]},
        {"title": "Comportamiento", "fields": [
            {"key": "yoloMode", "label": "Modo YOLO", "help": "El agente nunca pide permiso.", "type": "bool", "value": s["yoloMode"]},
            {"key": "memoryEnabled", "label": "Memoria", "type": "bool", "value": s["memoryEnabled"]},
            {"key": "userName", "label": "Tu nombre", "type": "text", "value": s["userName"]},
            {"key": "customInstructions", "label": "Instrucciones personalizadas", "type": "textarea", "value": s["customInstructions"]}]},
        {"title": "Voz", "fields": [
            {"key": "voiceEngine", "label": "Motor de dictado", "type": "select", "value": s["voiceEngine"],
             "options": opt([("CLAUDE", "Claude"), ("CODEX", "ChatGPT")])},
            {"key": "ttsRatePercent", "label": "Velocidad", "type": "int", "value": s["ttsRatePercent"], "min": 50, "max": 250}]}],
        "accounts": [{"id": "CLAUDE_OAUTH", "label": "Cuenta de Claude", "connected": True},
                     {"id": "GEMINI_API_KEY", "label": "Clave de Gemini", "connected": False}]}


def wav_tone(seconds=0.4):
    rate, n = 16000, int(16000 * seconds)
    data = b"".join(struct.pack("<h", int(3000 * ((i // 20) % 2 * 2 - 1))) for i in range(n))
    return b"RIFF" + struct.pack("<I", 36 + len(data)) + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16) + \
        b"data" + struct.pack("<I", len(data)) + data


tts_log = []   # texts the page asked to speak (for tests)
voice_bytes = [0]  # PCM bytes received on voice sockets


def seed():
    seed_settings()
    shot = media_file("screen.png", png(90, 160, (217, 119, 87)))
    create("Batería y pantalla", [
        message("user", [text_part("¿Cuánta batería me queda?")]),
        message("assistant", [text_part("Lo miro."), tool_part("device_info", "Información del dispositivo", "Leer el estado del móvil", {},
                                                                 result("Battery: 64%, charging: no\nAndroid 17"))], model="claude-sonnet-mock"),
        message("assistant", [text_part("Te queda un **64 %** de batería y no está cargando.")], model="claude-sonnet-mock"),
        message("user", [text_part("Haz una captura")]),
        message("assistant", [tool_part("take_screenshot", "Captura de pantalla", "Ver la pantalla", {"annotate": True},
                                        result("Screenshot 1440x3168", images=[shot]))]),
        message("assistant", [text_part("Ahí la tienes.")]),
    ], pinned=True, updated=now_ms() - 3_600_000)
    create("Segura y limpia", [message("user", [text_part("Hola")])], updated=now_ms() - 7_000_000, safe=True)
    # The phone sends box values in the agent's text between U+E000 and U+E001 (rendered in yellow, as plain text).
    create("Segura contaminada", [message("user", [text_part("Lee la web")]),
                                  message("assistant", [text_part("Tienes un correo de \ue000**ACME** <b>Corp</b>\ue001 sobre obras.")])],
           updated=now_ms() - 7_100_000, safe=True, tainted=True)
    create("Markdown variado", [
        message("user", [text_part("Enséñame una tabla y código")]),
        message("assistant", [text_part(LONG)]),
    ], updated=now_ms() - 86_400_000)
    target = create("Con lista de tareas", [message("user", [text_part("Compila e instala")]),
                                   message("assistant", [text_part("Hecho a medias.")])],
           todo=[{"text": "Compilar", "status": "done"}, {"text": "Instalar", "status": "in_progress"},
                 {"text": "Probar", "status": "pending"}], updated=now_ms() - 7_200_000)
    card = {"id": target, "title": "Con lista de tareas", "updatedAt": now_ms() - 7_200_000}
    create("Con tarjetas", [message("user", [text_part("Busca la de compilar")]), message("assistant", [
        tool_part("search_conversations", "Buscar en conversaciones", "Buscar «compila»", {"query": "compila"},
                  {**result("[id] texto para el modelo"), "cardsOnly": True, "conversations": [{**card, "detail": "Compila e instala"}]}),
        tool_part("show_conversations", "Mostrar conversación", "1 conversación", {},
                  {**result("The user sees 1 card(s)."), "cardsOnly": False, "conversations": [{**card, "detail": "Compilar e instalar la app"}]}),
        text_part("Es esta.")])], updated=now_ms() - 90_000_000)


LONG = """## Resumen

Esto es un texto **largo** con *énfasis*, `código en línea` y un [enlace](https://example.com).

- Primer punto
- Segundo punto con `detalle`

1. Paso uno
2. Paso dos

| Opción | Coste | Notas |
|---|---|---|
| Piper | Gratis | Rápido |
| Gemini | Barato | Natural |

```kotlin
fun main() {
    println("<hola> & adiós")
}
```

Y un párrafo final para cerrar."""


# ---- JSON views --------------------------------------------------------------------------------------------

def preview(c):
    for m in reversed(c["messages"]):
        t = " ".join(p["text"] for p in m["parts"] if p["type"] == "text").strip()
        if t:
            return ("Tú: " if m["role"] == "user" else "") + " ".join(t.split())[:160]
    return ""


def listing():
    items = sorted(conversations.values(), key=lambda c: (not c["pinned"], -c["updatedAt"]))
    return [{"id": c["id"], "title": c["title"], "pinned": c["pinned"], "updatedAt": c["updatedAt"],
             "running": c["id"] in runs, "preview": preview(c), "routine": c["routine"],
             "safeMode": c["safeMode"], "tainted": c["tainted"]} for c in items]


def full(cid):
    c = conversations[cid]
    s = suggestions.get(cid)
    last = c["messages"][-1]["id"] if c["messages"] else None
    return dict(c, run=runs.get(cid), queued=queued.get(cid), suggestion=s[1] if s and s[0] == last else None)


# ---- WebSocket ---------------------------------------------------------------------------------------------

class WS:
    def __init__(self, sock):
        self.sock, self.lock, self.closed = sock, threading.Lock(), False

    def send(self, text):
        data = text.encode()
        head = bytearray([0x81])
        n = len(data)
        if n < 126:
            head.append(n)
        elif n < 65536:
            head += bytes([126]) + struct.pack(">H", n)
        else:
            head += bytes([127]) + struct.pack(">Q", n)
        try:
            with self.lock:
                self.sock.sendall(bytes(head) + data)
        except OSError:
            self.closed = True

    def recv(self):
        def read(n):
            buf = b""
            while len(buf) < n:
                chunk = self.sock.recv(n - len(buf))
                if not chunk:
                    raise ConnectionError
                buf += chunk
            return buf
        b0, b1 = read(2)
        n = b1 & 0x7F
        if n == 126:
            n = struct.unpack(">H", read(2))[0]
        elif n == 127:
            n = struct.unpack(">Q", read(8))[0]
        mask = read(4) if b1 & 0x80 else None
        data = bytearray(read(n))
        if mask:
            for i in range(len(data)):
                data[i] ^= mask[i % 4]
        return b0 & 0x0F, bytes(data)


def broadcast(event):
    text = json.dumps(event, ensure_ascii=False)
    for s in list(sessions.values()):
        if s.status == "approved":
            for ws in list(s.sockets):
                ws.send(text)


def changed(cid):
    conversations[cid]["updatedAt"] = now_ms()
    broadcast({"type": "conversation", "id": cid})
    broadcast({"type": "conversations"})


def push_run(cid):
    broadcast({"type": "run", "id": cid, "run": runs.get(cid)})
    broadcast({"type": "conversations"})


# ---- Scripted agent ----------------------------------------------------------------------------------------

class Stopped(Exception):
    pass


def run_agent(cid, text):
    stop = stop_flags.setdefault(cid, threading.Event())
    stop.clear()
    with lock:
        runs[cid] = {"phase": "thinking", "status": "Pensando…", "step": 1, "draftText": "", "draftReasoning": "",
                     "activeTool": None, "startedAt": now_ms()}
        suggestions.pop(cid, None)
    push_run(cid)
    try:
        script(cid, text.lower(), stop)
    except Stopped:
        with lock:
            add_assistant(cid, [text_part("(detenido)")]) if not runs[cid]["draftText"] else None
    finally:
        with lock:
            runs.pop(cid, None)
            nxt = queued.pop(cid, None)
        push_run(cid)
        broadcast({"type": "queued", "queued": dict(queued)})
    if nxt:
        # A message queued meanwhile goes out now, as the phone does.
        with lock:
            conversations[cid]["messages"].append(message("user", [text_part(nxt)]))
            changed(cid)
        run_agent(cid, nxt)
        return
    if cid not in conversations:
        return
    with lock:
        last = conversations[cid]["messages"][-1]["id"]
        suggestions[cid] = (last, suggestion_for(text))
    broadcast({"type": "suggestion", "id": cid, "text": suggestions[cid][1]})


def suggestion_for(text):
    if "permiso" in text or "tareas" in text:
        return "Perfecto, gracias"
    return "Sí, hazlo"


def check(stop):
    if stop.is_set():
        raise Stopped


def stream(cid, text, stop, delay):
    with lock:
        runs[cid].update(phase="writing", status="Escribiendo…")
    push_run(cid)
    for word in text.split(" "):
        check(stop)
        piece = word + " "
        with lock:
            runs[cid]["draftText"] += piece
        broadcast({"type": "delta", "id": cid, "text": piece})
        time.sleep(delay)


def add_assistant(cid, parts, **extra):
    conversations[cid]["messages"].append(message("assistant", parts, model="claude-sonnet-mock", **extra))
    runs.get(cid, {}).update(draftText="", draftReasoning="")
    changed(cid)


def tool_step(cid, stop, intro, name, title, summary, arguments, res, delay):
    stream(cid, intro, stop, delay)
    part = tool_part(name, title, summary, arguments)
    with lock:
        add_assistant(cid, [text_part(intro), part])
        runs[cid].update(phase="tool", status=summary, activeTool=name, step=runs[cid]["step"] + 1)
    push_run(cid)
    time.sleep(0.6)
    check(stop)
    with lock:
        part["result"] = res
        runs[cid].update(activeTool=None, phase="thinking", status="Pensando…")
        changed(cid)
    push_run(cid)


def wait_for_user(cid, stop, kind, payload):
    ev, holder = threading.Event(), {}
    with lock:
        waiters[cid] = (ev, holder)
        runs[cid].update(phase="waiting_approval" if kind == "approval" else "waiting_answer",
                         status="Esperando tu respuesta", **{kind: payload})
    push_run(cid)
    while not ev.wait(0.2):
        check(stop)
    with lock:
        waiters.pop(cid, None)
        runs[cid].pop(kind, None)
        runs[cid].update(phase="tool", status="Pensando…")
    push_run(cid)
    return holder.get("value")


def script(cid, t, stop):
    delay = 0.25 if "lento" in t else 0.03
    time.sleep(0.3)
    if "error" in t:
        stream(cid, "Voy a intentarlo…", stop, delay)
        with lock:
            add_assistant(cid, [text_part("Voy a intentarlo…")], error="LlmException: 529 Overloaded (simulado)")
        return
    if "herramienta" in t:
        tool_step(cid, stop, "Vale, miro el móvil.", "device_info", "Información del dispositivo", "Leer el estado del móvil", {},
                  result("Battery: 64%\nAndroid 17\nWifi: casa"), delay)
        stream(cid, "Te queda un **64 %** de batería.", stop, delay)
        with lock:
            add_assistant(cid, [text_part("Te queda un **64 %** de batería.")])
        return
    if "captura" in t:
        shot = media_file(f"shot-{int(time.time())}.png", png(90, 160, (90, 140, 220)))
        tool_step(cid, stop, "Hago una captura.", "take_screenshot", "Captura de pantalla", "Ver la pantalla", {"annotate": True},
                  result("Screenshot 1440x3168", images=[shot]), delay)
        stream(cid, "Lista.", stop, delay)
        with lock:
            add_assistant(cid, [text_part("Lista.")])
        return
    if "tareas" in t:
        items = [{"text": x, "status": "pending"} for x in ("Leer el código", "Escribir la función", "Probar")]
        for i in range(len(items) + 1):
            check(stop)
            for j, it in enumerate(items):
                it["status"] = "done" if j < i else "in_progress" if j == i else "pending"
            with lock:
                conversations[cid]["todo"] = [dict(x) for x in items]
            tool_step(cid, stop, f"Paso {i + 1}.", "todo_write", "Lista de tareas", f"Lista de tareas: {i}/3",
                      {"items": items}, result(f"Task list ({i}/3 done)"), delay)
            time.sleep(0.4)
        stream(cid, "Todo hecho.", stop, delay)
        with lock:
            add_assistant(cid, [text_part("Todo hecho.")])
        return
    if "seguro" in t:
        # Safe mode: a box shown to the user, then an output confirmed with its real content.
        part = tool_part("show_to_user", "Mostrar al usuario", "Informe", {"box": "box_0123456789abcdef0123"},
                         result("Shown to the user (120 chars).", shown={"title": "Informe", "text": "**Nepal**: resumen sin enlaces."}))
        with lock:
            add_assistant(cid, [part])
        sms = tool_part("send_sms", "Enviar SMS", "SMS", {"to": "+34600112233", "body": "box:box_0123456789abcdef0123"})
        with lock:
            add_assistant(cid, [sms])
        ok = wait_for_user(cid, stop, "approval", {"tool": "send_sms", "summary": "+34600112233", "safe": True,
                                                    "arguments": "Destino: +34600112233\n\nbody:\nNepal: resumen sin enlaces."})
        with lock:
            sms["result"] = result("Sent." if ok else "The user did not allow this action.", status="done" if ok else "denied")
            changed(cid)
        stream(cid, "Hecho.", stop, delay)
        with lock:
            add_assistant(cid, [text_part("Hecho.")])
        return
    if "permiso" in t:
        stream(cid, "Necesito mandar un SMS.", stop, delay)
        part = tool_part("send_sms", "Enviar SMS", "SMS a Mamá: «Llego tarde»", {"to": "Mamá", "body": "Llego tarde"})
        with lock:
            add_assistant(cid, [text_part("Necesito mandar un SMS."), part])
        ok = wait_for_user(cid, stop, "approval", {"tool": "Enviar SMS", "summary": "SMS a Mamá: «Llego tarde»",
                                                    "arguments": part["arguments"]})
        with lock:
            part["result"] = result("Sent." if ok else "The user did not allow this action.", status="done" if ok else "denied")
            changed(cid)
        reply = "Enviado." if ok else "Vale, no lo envío."
        stream(cid, reply, stop, delay)
        with lock:
            add_assistant(cid, [text_part(reply)])
        return
    if "clave" in t:
        part = tool_part("request_secret", "Pedir una clave", "Pedir EJEMPLO_KEY", {"name": "EJEMPLO_KEY"})
        with lock:
            add_assistant(cid, [part])
        value = wait_for_user(cid, stop, "secret", {"id": part["id"], "name": "EJEMPLO_KEY", "purpose": "Para mirar tu saldo",
                                                     "exists": "guardada" in t})
        with lock:
            part["result"] = result("EJEMPLO_KEY saved." if value else "The user did not give EJEMPLO_KEY.")
            changed(cid)
        # The phone never sends the value back; the mock tells its length so the test can check it arrived whole.
        reply = f"Guardada ({len(value)})." if value else "Borrada." if value == "" else "Vale, sin clave."
        stream(cid, reply, stop, delay)
        with lock:
            add_assistant(cid, [text_part(reply)])
        return
    if "pregunta" in t:
        stream(cid, "Tengo una duda.", stop, delay)
        part = tool_part("ask_user", "Preguntar al usuario", "¿Qué color prefieres?", {"question": "¿Qué color prefieres?"})
        with lock:
            add_assistant(cid, [text_part("Tengo una duda."), part])
        answer = wait_for_user(cid, stop, "question", {"question": "¿Qué color prefieres?", "options": ["Rojo", "Verde", "Azul"],
                                                        "allowOther": True})
        with lock:
            part["result"] = result("The user answered: " + str(answer))
            changed(cid)
        reply = f"Apuntado: {answer}."
        stream(cid, reply, stop, delay)
        with lock:
            add_assistant(cid, [text_part(reply)])
        return
    reply = LONG if "largo" in t else f"Has dicho: «{t.strip()[:200]}». Esto es una respuesta simulada del mock."
    with lock:
        runs[cid]["draftReasoning"] = "Pensando qué contestar…"
    push_run(cid)
    stream(cid, reply, stop, delay)
    with lock:
        add_assistant(cid, [text_part(reply)])


# ---- HTTP --------------------------------------------------------------------------------------------------

MIME = {"html": "text/html; charset=utf-8", "js": "application/javascript; charset=utf-8", "css": "text/css; charset=utf-8",
        "png": "image/png", "svg": "image/svg+xml", "json": "application/json"}


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *a):
        if args.verbose:
            super().log_message(fmt, *a)

    # helpers
    def reply(self, status, body, ctype="application/json; charset=utf-8", headers=None):
        data = body if isinstance(body, bytes) else (json.dumps(body, ensure_ascii=False) if not isinstance(body, str) else body).encode()
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def session(self):
        cookie = self.headers.get("Cookie", "")
        for part in cookie.split(";"):
            k, _, v = part.strip().partition("=")
            if k == COOKIE:
                return sessions.get(v)
        return None

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n else b""
        try:
            return json.loads(raw or b"{}")
        except ValueError:
            return {}

    # routes
    def do_GET(self):
        u = urlparse(self.path)
        if u.path in ("/", "/index.html"):
            return self.static("index.html")
        if u.path.startswith("/static/"):
            return self.static(u.path[len("/static/"):])
        if u.path == "/ws":
            return self.websocket()
        if u.path == "/ws/voice":
            return self.voice_socket("continuous=1" in (u.query or ""))
        if u.path == "/mock/state":
            with lock:
                return self.reply(200, {"sessions": [{"token": s.token[:8], "status": s.status, "sockets": len(s.sockets)} for s in sessions.values()],
                                        "conversations": len(conversations), "runs": list(runs), "queued": queued,
                                        "settings": settings, "tts": tts_log, "voiceBytes": voice_bytes[0]})
        if not self.approved():
            return
        if u.path == "/api/conversations":
            with lock:
                return self.reply(200, listing())
        if u.path == "/api/search":
            q = parse_qs(u.query).get("q", [""])[0].strip().lower()
            hits = []
            with lock:
                for c in conversations.values():
                    texts = [p["text"] for m in c["messages"] for p in m["parts"] if p["type"] == "text"]
                    said = next((t for t in reversed(texts) if q in t.lower()), None)
                    if q and (said or q in c["title"].lower()):
                        hits.append({"id": c["id"], "snippet": (said or "")[:160]})
            return self.reply(200, hits)
        if u.path.startswith("/api/conversations/"):
            cid = u.path.split("/")[3]
            with lock:
                if cid not in conversations:
                    return self.reply(404, {"error": "not_found"})
                return self.reply(200, full(cid))
        if u.path == "/api/settings":
            with lock:
                return self.reply(200, settings_json())
        if u.path == "/api/memory":
            return self.reply(200, memory)
        if u.path == "/api/routines":
            return self.reply(200, routines)
        if u.path == "/api/tools":
            return self.reply(200, tools)
        if u.path == "/api/voice":
            return self.reply(200, {"engine": "Claude", "secure": False})
        if u.path == "/api/media":
            path = parse_qs(u.query).get("path", [""])[0]
            if not os.path.abspath(path).startswith(MEDIA) or not os.path.isfile(path):
                return self.reply(404, "Not found", "text/plain")
            with open(path, "rb") as f:
                return self.reply(200, f.read(), MIME.get(path.rsplit(".", 1)[-1], "application/octet-stream"))
        self.reply(404, {"error": "not_found"})

    def do_POST(self):
        u = urlparse(self.path)
        data = self.body()
        if u.path == "/api/hello":
            return self.hello()
        if u.path.startswith("/mock/"):
            return self.mock(u.path[len("/mock/"):], data)
        if not self.approved():
            return
        if u.path == "/api/conversations":
            with lock:
                cid = create()
            broadcast({"type": "conversations"})
            return self.reply(200, {"id": cid})
        if u.path == "/api/logout":
            s = self.session()
            if s:
                sessions.pop(s.token, None)
                for ws in list(s.sockets):
                    ws.closed = True
            return self.reply(200, {})
        parts = u.path.split("/")
        if len(parts) == 5 and parts[2] == "conversations":
            return self.action(parts[3], parts[4], data)
        with lock:
            if u.path == "/api/settings":
                if data.get("key") not in settings:
                    return self.reply(400, {"error": "unknown_setting"})
                settings[data["key"]] = data.get("value")
                return self.reply(200, settings_json())
            if u.path.startswith("/api/memory/"):
                a = parts[3]
                if a == "add" and data.get("text"):
                    memory.append({"id": new_id(), "text": data["text"], "createdAt": now_ms()})
                elif a == "edit":
                    for m in memory:
                        if m["id"] == data.get("id"):
                            m["text"] = data.get("text", m["text"])
                elif a == "delete":
                    memory[:] = [m for m in memory if m["id"] != data.get("id")]
                else:
                    return self.reply(400, {"error": "invalid"})
                return self.reply(200, memory)
            if u.path.startswith("/api/routines/"):
                a, rid = parts[3], data.get("id")
                extra = {}
                if a == "save":
                    if not data.get("name") or not data.get("prompt"):
                        return self.reply(400, {"error": "invalid"})
                    r = next((x for x in routines if x["id"] == rid), None)
                    if not r:
                        r = {"id": new_id(), "enabled": True}
                        routines.append(r)
                    r.update({k: data[k] for k in ("name", "prompt", "kind", "minuteOfDay", "days", "at", "intervalMinutes", "notify") if k in data})
                    r["nextRun"] = now_ms() + 3_600_000
                elif a == "toggle":
                    for r in routines:
                        if r["id"] == rid:
                            r["enabled"] = not r["enabled"]
                elif a == "delete":
                    routines[:] = [r for r in routines if r["id"] != rid]
                elif a == "run":
                    r = next(x for x in routines if x["id"] == rid)
                    cid = create(r["name"], [message("user", [text_part(r["prompt"])])])
                    r["lastConversationId"], r["lastRunAt"] = cid, now_ms()
                    threading.Thread(target=run_agent, args=(cid, r["prompt"]), daemon=True).start()
                    extra["conversationId"] = cid
                else:
                    return self.reply(400, {"error": "invalid"})
                return self.reply(200, dict(routines=routines, **extra))
            if u.path == "/api/tools":
                for g in tools:
                    for t in g["tools"]:
                        if t["name"] == data.get("name"):
                            if "enabled" in data:
                                t["enabled"] = bool(data["enabled"])
                            if "alwaysAllowed" in data:
                                t["alwaysAllowed"] = bool(data["alwaysAllowed"])
                return self.reply(200, tools)
            if u.path == "/api/tts":
                tts_log.append(data.get("text", ""))
                return self.reply(200, wav_tone(), "audio/wav")
        self.reply(404, {"error": "not_found"})

    def approved(self):
        s = self.session()
        if not s or s.status != "approved":
            self.reply(401, {"error": "not_approved"})
            return False
        return True

    def hello(self):
        s = self.session()
        if s:
            return self.reply(200, {"status": s.status, "secure": False, "httpsPort": 8443})
        token = os.urandom(32).hex()
        s = Session(token, self.client_address[0], self.headers.get("User-Agent", ""))
        sessions[token] = s
        if args.approve == "auto":
            threading.Timer(args.approve_delay, lambda: setattr(s, "status", "approved")).start()
        print(f"[mock] new browser {s.ip}: {'approves in %.1fs' % args.approve_delay if args.approve == 'auto' else 'POST /mock/approve to let it in'}", flush=True)
        self.reply(200, {"status": "pending", "secure": False, "httpsPort": 8443},
                   headers={"Set-Cookie": f"{COOKIE}={token}; Path=/; HttpOnly; SameSite=Strict"})

    def mock(self, what, data):
        with lock:
            pending = [s for s in sessions.values() if s.status == "pending"]
            if what == "approve":
                for s in pending:
                    s.status = "approved"
                return self.reply(200, {"approved": len(pending)})
            if what == "reject":
                for s in pending:
                    s.status = "rejected"
                return self.reply(200, {"rejected": len(pending)})
            if what == "kick":
                for s in list(sessions.values()):
                    for ws in list(s.sockets):
                        ws.closed = True
                        try:
                            ws.sock.shutdown(2)
                        except OSError:
                            pass
                sessions.clear()
                return self.reply(200, {})
            if what == "mode":
                # Approval mode for new browsers: {"approve": "auto" | "manual"}.
                args.approve = data.get("approve", args.approve)
                return self.reply(200, {"approve": args.approve})
            if what == "reset":
                args.approve = default_approve
                conversations.clear(); runs.clear(); queued.clear(); suggestions.clear(); tts_log.clear(); voice_bytes[0] = 0
                if data.get("seed", True):
                    seed()
                broadcast({"type": "conversations"})
                return self.reply(200, {})
        self.reply(404, {"error": "unknown"})

    def action(self, cid, action, data):
        with lock:
            if cid not in conversations:
                return self.reply(404, {"error": "not_found"})
            c = conversations[cid]
            if action == "send":
                text = (data.get("text") or "").strip()
                images = data.get("images") or []
                if not text and not images:
                    return self.reply(400, {"error": "empty"})
                w = waiters.get(cid)
                if w and runs.get(cid, {}).get("question") and not images:
                    w[1]["value"] = text
                    w[0].set()
                    return self.reply(200, {"ok": True})
                if cid in runs:
                    queued[cid] = text if cid not in queued else queued[cid] + "\n\n" + text
                    broadcast({"type": "queued", "queued": dict(queued)})
                    return self.reply(200, {"queued": True})
                parts = [{"type": "image", "path": media_file(f"up-{int(time.time()*1000)}.png", base64.b64decode(i.split(",", 1)[1]))} for i in images]
                if text:
                    parts.append(text_part(text))
                c["messages"].append(message("user", parts))
                c["draft"] = ""
                if c["title"] == "Nueva conversación" and text:
                    c["title"] = text[:40]
                changed(cid)
                threading.Thread(target=run_agent, args=(cid, text), daemon=True).start()
            elif action == "stop":
                if cid in stop_flags:
                    stop_flags[cid].set()
            elif action == "queue":
                queued[cid] = data.get("text", "")
                broadcast({"type": "queued", "queued": dict(queued)})
            elif action == "unqueue":
                t = queued.pop(cid, None)
                broadcast({"type": "queued", "queued": dict(queued)})
                return self.reply(200, {"text": t})
            elif action in ("approve", "answer"):
                w = waiters.get(cid)
                if w:
                    w[1]["value"] = bool(data.get("approved")) if action == "approve" else data.get("answer")
                    w[0].set()
            elif action == "secret":
                w = waiters.get(cid)
                if w:
                    w[1]["value"] = data.get("value")
                    w[0].set()
            elif action == "rename":
                c["title"] = data.get("title") or c["title"]
                changed(cid)
            elif action == "pin":
                c["pinned"] = bool(data.get("pinned"))
                changed(cid)
            elif action == "delete":
                if cid in stop_flags:
                    stop_flags[cid].set()
                conversations.pop(cid)
                broadcast({"type": "conversations"})
            elif action == "draft":
                c["draft"] = data.get("text", "")
            else:
                return self.reply(404, {"error": "unknown_action"})
        self.reply(200, {"ok": True})

    def voice_socket(self, continuous):
        """Fake transcription: counts the PCM it receives and 'hears' a scripted text. Dictation: partials while audio
        arrives, final on 'stop'. Continuous: a phrase every ~1.5 s of audio (32 KB/s at 16 kHz mono PCM16)."""
        s = self.session()
        if not s or s.status != "approved":
            return self.reply(403, "Forbidden", "text/plain")
        key = self.headers.get("Sec-WebSocket-Key", "")
        accept = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        self.send_response(101)
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        self.wfile.flush()
        ws = WS(self.connection)
        ws.send(json.dumps({"type": "ready", "engine": "Claude (mock)"}))
        words = "hola esto es una prueba de voz".split()
        got, said, phrase_n = 0, 0, 0
        try:
            while not ws.closed:
                op, data = ws.recv()
                if op == 8:
                    break
                if op == 2:
                    got += len(data)
                    voice_bytes[0] += len(data)
                    n = min(len(words), got // 9600 + 1)  # a word every 0.3 s of audio
                    if n > said:
                        said = n
                        ws.send(json.dumps({"type": "partial", "text": " ".join(words[:said])}))
                    if continuous and got >= 48000:
                        phrase_n += 1
                        ws.send(json.dumps({"type": "phrase", "text": f"frase de voz {phrase_n}"}))
                        got, said = 0, 0
                if op == 1 and data == b"stop":
                    ws.send(json.dumps({"type": "final", "text": " ".join(words[:max(said, 1)]) + "."}))
                    break
        except (ConnectionError, OSError):
            pass
        finally:
            try:
                ws.sock.shutdown(2)
            except OSError:
                pass
            self.close_connection = True

    def static(self, name):
        path = os.path.normpath(os.path.join(WEB, name))
        if not path.startswith(WEB) or not os.path.isfile(path):
            return self.reply(404, "Not found", "text/plain")
        with open(path, "rb") as f:
            self.reply(200, f.read(), MIME.get(name.rsplit(".", 1)[-1], "application/octet-stream"))

    def websocket(self):
        s = self.session()
        if not s or s.status != "approved":
            return self.reply(403, "Forbidden", "text/plain")
        key = self.headers.get("Sec-WebSocket-Key", "")
        accept = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        self.send_response(101)
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        self.wfile.flush()
        ws = WS(self.connection)
        s.sockets.add(ws)
        try:
            while not ws.closed:
                op, data = ws.recv()
                if op == 8:
                    break
                if op == 1 and data == b"ping":
                    ws.send('{"type":"pong"}')
        except (ConnectionError, OSError):
            pass
        finally:
            s.sockets.discard(ws)
            self.close_connection = True


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    global args
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, default=8099)
    p.add_argument("--host", default="0.0.0.0")
    p.add_argument("--approve", choices=["auto", "manual"], default="auto")
    p.add_argument("--approve-delay", type=float, default=0.8)
    p.add_argument("--no-seed", action="store_true")
    p.add_argument("-v", "--verbose", action="store_true")
    args = p.parse_args()
    global default_approve
    default_approve = args.approve
    if not args.no_seed:
        seed()
    print(f"[mock] Agentr web remote mock on http://{args.host}:{args.port}  (web files: {WEB})", flush=True)
    Server((args.host, args.port), Handler).serve_forever()


if __name__ == "__main__":
    main()
