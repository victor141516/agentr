#!/usr/bin/env python3
"""
Mock LLM + OAuth server for testing Agentr without real accounts.

Emulates:
  - OpenAI Responses API (SSE)        POST /v1/responses, POST /backend-api/codex/responses
  - Anthropic Messages API (SSE)      POST /v1/messages
  - Model lists                       GET  /v1/models, GET /backend-api/codex/models
  - Codex OAuth (PKCE + loopback)     GET  /oauth/authorize, POST /oauth/token
  - Codex device code                 POST /api/accounts/deviceauth/usercode|token, GET /codex/device
  - Claude OAuth (code paste)         GET  /oauth/authorize (claude client id), POST /v1/oauth/token
  - Claude Code dictation (WebSocket) GET  /api/ws/speech_to_text/voice_stream
  - Codex/ChatGPT dictation           POST /backend-api/transcribe (multipart "file")

Scripted "brain" (works for both APIs). In the app chat, type:
  /tool NAME {json args}          call one tool, then summarize its result
  /tools [{"name":..,"args":{}}]  call tools one after another
  /parallel [{"name":..}, ...]    call several tools in a single turn
  /think <text>                   stream reasoning, then answer
  /long                           long markdown answer (streaming test)
  /error 429|500|401              fail the request with that HTTP status
  /fill N                         report N input tokens, so the next message triggers context compaction
  /overflow                       fail with "context exceeded" until the history starts with a summary
  (a message containing "sin-nativa" makes Codex native compaction fail → generic summary fallback)
Summary requests (system prompt contains "conversation compactor") get a fixed summary; the next
normal request must start with that summary (OpenAI user message / Codex `compaction` item /
Anthropic first user block), otherwise the mock answers 400.

Run:  python tools/mock_server.py [--port 8787]
App:  Ajustes › Avanzado › Servidor simulado = http://10.0.2.2:8787 (emulator)
"""
import argparse
import base64
import hashlib
import json
import os
import re
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CODEX_CLIENT = "app_EMoamEEZ73f0CkXaXp7hrann"
SUMMARY_PREFIX = "Summary of the earlier part of this conversation"
CLAUDE_CLIENT = "9d1c250a-e61b-44d9-88ed-5944d1962f5e"
LOG_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "mock_logs")
os.makedirs(LOG_DIR, exist_ok=True)

STATE = {"device_polls": 0, "codex_codes": {}, "error_once": set(), "counter": 0}
LOCK = threading.Lock()


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def fake_jwt(claims: dict) -> str:
    header = b64url(json.dumps({"alg": "none", "typ": "JWT"}).encode())
    return f"{header}.{b64url(json.dumps(claims).encode())}.sig"


def next_id(prefix: str) -> str:
    with LOCK:
        STATE["counter"] += 1
        return f"{prefix}_{STATE['counter']:05d}"


# ----------------------------------------------------------------------------------------------
# History normalisation
# ----------------------------------------------------------------------------------------------

def events_from_openai(body: dict) -> list:
    ev = []
    for item in body.get("input", []):
        t = item.get("type")
        role = item.get("role")
        if role == "user" and t in (None, "message"):
            content = item.get("content")
            if isinstance(content, str):
                ev.append(("user_text", content))
                continue
            texts = [c.get("text", "") for c in content if c.get("type") == "input_text"]
            imgs = [c for c in content if c.get("type") == "input_image"]
            joined = "\n".join(texts)
            if joined.startswith("Image(s) returned by tool"):
                ev.append(("tool_images", len(imgs)))
            elif joined.startswith(SUMMARY_PREFIX):
                ev.append(("summary", joined))
            else:
                if joined:
                    ev.append(("user_text", joined))
                for _ in imgs:
                    ev.append(("user_image", None))
        elif t == "function_call":
            ev.append(("tool_call", item["call_id"], item["name"], item.get("arguments", "{}")))
        elif t == "function_call_output":
            ev.append(("tool_result", item["call_id"], item.get("output", "")))
        elif t == "message" and role == "assistant":
            ev.append(("assistant_text", "".join(c.get("text", "") for c in item.get("content", []))))
        elif t == "reasoning":
            ev.append(("reasoning", None))
        elif t == "compaction":
            ev.append(("summary", "native:" + item.get("encrypted_content", "")))
        elif t == "compaction_trigger":
            ev.append(("compaction_trigger", None))
    return ev


def events_from_anthropic(body: dict) -> list:
    ev = []
    for msg in body.get("messages", []):
        content = msg["content"]
        if isinstance(content, str):
            content = [{"type": "text", "text": content}]
        for c in content:
            t = c.get("type")
            if msg["role"] == "user":
                if t == "text":
                    ev.append(("summary", c["text"]) if c["text"].startswith(SUMMARY_PREFIX) else ("user_text", c["text"]))
                elif t == "image":
                    ev.append(("user_image", None))
                elif t == "tool_result":
                    inner = c.get("content", "")
                    if isinstance(inner, list):
                        text = "\n".join(x.get("text", "") for x in inner if x.get("type") == "text")
                        n_img = sum(1 for x in inner if x.get("type") == "image")
                        if n_img:
                            ev.append(("tool_images", n_img))
                    else:
                        text = inner
                    ev.append(("tool_result", c["tool_use_id"], text))
            else:
                if t == "text":
                    ev.append(("assistant_text", c["text"]))
                elif t == "tool_use":
                    name = c["name"].removeprefix("mcp__phone__")
                    ev.append(("tool_call", c["id"], name, json.dumps(c.get("input", {}))))
                elif t in ("thinking", "redacted_thinking"):
                    ev.append(("reasoning", None))
    return ev


def validate(events: list) -> str | None:
    """Every tool call must be answered before the next user text."""
    pending = {}
    for e in events:
        if e[0] == "tool_call":
            pending[e[1]] = e[2]
        elif e[0] == "tool_result":
            if e[1] not in pending:
                return f"tool result for unknown call id {e[1]}"
            pending.pop(e[1])
        elif e[0] == "user_text" and pending:
            return f"tool calls without results before a new user message: {list(pending.values())}"
    if pending:
        return f"tool calls without results: {list(pending.values())}"
    summaries = [i for i, e in enumerate(events) if e[0] == "summary"]
    if any(i != 0 for i in summaries) or len(summaries) > 1:
        return f"the summary must be the first and only summary item (found at {summaries})"
    return None


def anthropic_roles_problem(body: dict) -> str | None:
    roles = [m["role"] for m in body.get("messages", [])]
    if not roles or roles[0] != "user":
        return "the first message must be a user message"
    for a, b in zip(roles, roles[1:]):
        if a == b:
            return "roles must alternate between user and assistant"
    return None


def is_summary_request(system_text: str) -> bool:
    return "conversation compactor" in system_text


SUMMARY_TEXT = """## Objetivo del usuario
- Probar la compactación de contexto de Agentr con el servidor simulado.

## Datos relevantes
- Token de prueba: AGENTR-42.

## Estado
- La conversación anterior se resumió correctamente.

## Pendiente
- Continuar con la siguiente petición del usuario."""


# ----------------------------------------------------------------------------------------------
# Scripted brain
# ----------------------------------------------------------------------------------------------

KEYWORDS = [
    (r"bater", [("device_info", {})]),
    (r"notificaci", [("read_notifications", {"limit": 10})]),
    (r"captura|screenshot", [("take_screenshot", {})]),
    (r"pantalla", [("read_screen", {})]),
    (r"alarma", [("set_alarm", {"hour": 7, "minute": 30, "label": "Despertar"})]),
    (r"aplicaciones|apps", [("list_apps", {})]),
    (r"ajustes", [("open_settings", {"page": "wifi"})]),
    (r"archivo|fichero", [
        ("write_file", {"path": "Documents/agentr-test.txt", "content": "Hola desde el servidor simulado\n"}),
        ("read_file", {"path": "Documents/agentr-test.txt"}),
    ]),
    (r"hora|fecha", [("get_datetime", {})]),
    (r"recuerda", [("remember", {"text": "Al usuario le gusta el café solo"})]),
    (r"llama", [("make_call", {"number": "+34600000000"})]),
    (r"busca en internet|busca en la web", [("web_search", {"query": "Agentr Android agent"})]),
]


def parse_command(text: str):
    text = text.strip()
    m = re.match(r"^/tool\s+(\S+)\s*(.*)$", text, re.S)
    if m:
        args = json.loads(m.group(2)) if m.group(2).strip() else {}
        return "seq", [(m.group(1), args)]
    m = re.match(r"^/(tools|parallel)\s+(.*)$", text, re.S)
    if m:
        items = json.loads(m.group(2))
        return ("par" if m.group(1) == "parallel" else "seq"), [(i["name"], i.get("args", {})) for i in items]
    lowered = text.lower()
    for pattern, calls in KEYWORDS:
        if re.search(pattern, lowered):
            return "seq", calls
    return None, []


LONG_MD = """# Prueba de Markdown

Este es un **texto largo** con *cursiva*, ~~tachado~~ y `código en línea`.

## Lista
- Primer elemento
- Segundo elemento con [un enlace](https://example.com)
  - Subelemento anidado
1. Paso uno
2. Paso dos

> Una cita para comprobar el estilo de los bloques.

```kotlin
fun main() {
    println("Hola, Agentr")
}
```

| Columna | Valor |
|---|---|
| Batería | 87 % |
| Red | Wi-Fi |

---
Fin de la prueba.
"""


def decide(events: list) -> dict:
    """Returns {"reasoning": str|None, "text": str|None, "calls": [(name, args)]}."""
    last_user = max((i for i, e in enumerate(events) if e[0] == "user_text"), default=-1)
    if last_user < 0:
        return {"text": "Hola, soy el servidor simulado de Agentr."}
    user_text = events[last_user][1]
    after = events[last_user + 1:]
    results = [e for e in after if e[0] == "tool_result"]
    images_in_user = sum(1 for e in events if e[0] == "user_image")
    tool_images = sum(e[1] for e in after if e[0] == "tool_images")

    has_summary = bool(events) and events[0][0] == "summary"
    if user_text.startswith("/fill"):
        return {"text": f"Contexto inflado a {fill_tokens(events)} tokens (simulado). El siguiente mensaje debería compactar."}
    if user_text.startswith("/overflow"):
        return {"text": "Contexto recuperado tras la compactación de emergencia." if has_summary else "Sin resumen."}
    if user_text.startswith("/think"):
        topic = user_text[6:].strip() or "la pregunta"
        return {"reasoning": f"El usuario quiere que piense sobre {topic}. Voy a razonar paso a paso antes de responder.",
                "text": f"He pensado sobre **{topic}**. Conclusión: todo funciona."}
    if user_text.startswith("/long"):
        return {"text": LONG_MD}

    mode, calls = parse_command(user_text)
    if calls:
        if mode == "par":
            if not results:
                return {"reasoning": "Ejecuto varias herramientas a la vez.", "calls": calls}
        elif len(results) < len(calls):
            name, args = calls[len(results)]
            return {"reasoning": f"Paso {len(results) + 1}: usar {name}.", "text": None, "calls": [(name, args)]}
        lines = ["He terminado. Resultados:"]
        for r in results:
            call_name = next((e[2] for e in after if e[0] == "tool_call" and e[1] == r[1]), "?")
            out = r[2] if len(r[2]) < 1200 else r[2][:1200] + "…"
            lines.append(f"\n**{call_name}**\n```\n{out}\n```")
        if tool_images:
            lines.append(f"\nRecibí {tool_images} imagen(es) de las herramientas.")
        return {"text": "\n".join(lines)}

    extra = f" Veo {images_in_user} imagen(es) adjunta(s)." if images_in_user else ""
    if has_summary:
        extra += " Tengo el resumen del contexto anterior."
    return {"text": f"Recibido: «{user_text[:200]}».{extra}\n\nPrueba `/tool device_info {{}}` o `/long` para ver más."}


def last_user_text(events: list) -> str:
    return next((e[1] for e in reversed(events) if e[0] == "user_text"), "")


def fill_tokens(events: list) -> int | None:
    m = re.match(r"^/fill\s+(\d+)", last_user_text(events).strip())
    return int(m.group(1)) if m else None


# ----------------------------------------------------------------------------------------------
# HTTP handler
# ----------------------------------------------------------------------------------------------

def chunks(text: str, size: int = 12):
    for i in range(0, len(text), size):
        yield text[i:i + size]


class Handler(BaseHTTPRequestHandler):
    server_version = "AgentrMock/1.0"

    def log_message(self, fmt, *args):
        sys.stderr.write("[mock] " + fmt % args + "\n")

    # -- helpers --
    def body_json(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b""
        ctype = self.headers.get("Content-Type", "")
        if "x-www-form-urlencoded" in ctype:
            return dict(urllib.parse.parse_qsl(raw.decode()))
        return json.loads(raw or b"{}")

    def send_json(self, obj, status=200):
        data = json.dumps(obj).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def send_html(self, html, status=200):
        data = html.encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def start_sse(self, extra_headers=None):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        for k, v in (extra_headers or {}).items():
            self.send_header(k, v)
        self.end_headers()

    def sse(self, event, data):
        self.wfile.write(f"event: {event}\ndata: {json.dumps(data)}\n\n".encode())
        self.wfile.flush()

    def save(self, name, body):
        with open(os.path.join(LOG_DIR, name), "w", encoding="utf-8") as f:
            json.dump({"headers": dict(self.headers), "body": body}, f, ensure_ascii=False, indent=1)

    def auth_check(self, kind):
        auth = self.headers.get("Authorization", "")
        if kind == "anthropic":
            if not (self.headers.get("x-api-key") or auth.startswith("Bearer ")):
                return "missing x-api-key/Authorization"
            if auth.startswith("Bearer ") and "oauth-2025-04-20" not in self.headers.get("anthropic-beta", ""):
                return "OAuth requests need anthropic-beta oauth-2025-04-20"
        else:
            if not auth.startswith("Bearer "):
                return "missing Authorization"
            if "/codex/" in self.path and not self.headers.get("ChatGPT-Account-Id"):
                return "missing ChatGPT-Account-Id"
        if "expired" in auth:
            return "401"
        return None

    def forced_error(self, events):
        last_user = next((e[1] for e in reversed(events) if e[0] == "user_text"), "")
        m = re.match(r"^/error\s+(\d{3})", last_user.strip())
        if not m:
            return None
        key = (m.group(1), last_user)
        with LOCK:
            # Fail once per message so the app's retry recovers (429/500), 401 always fails.
            if key in STATE["error_once"] and m.group(1) != "401":
                return None
            STATE["error_once"].add(key)
        return int(m.group(1))

    # -- routes --
    def do_GET(self):
        url = urllib.parse.urlparse(self.path)
        q = dict(urllib.parse.parse_qsl(url.query))
        if url.path == "/api/ws/speech_to_text/voice_stream":
            return self.voice_stream(q)
        if url.path == "/oauth/authorize":
            if q.get("client_id") == CODEX_CLIENT:
                code = "mock-codex-code"
                STATE["codex_codes"][code] = q.get("code_challenge")
                target = f"{q['redirect_uri']}?code={code}&state={urllib.parse.quote(q.get('state', ''))}"
                self.send_response(302)
                self.send_header("Location", target)
                self.end_headers()
                return
            if q.get("client_id") == CLAUDE_CLIENT:
                code = f"mock-claude-code#{q.get('state', '')}"
                self.send_html(f"<html><body style='font-family:sans-serif;padding:24px'><h2>Mock Claude</h2>"
                               f"<p>Copia este código y pégalo en Agentr:</p><pre id='code' style='font-size:18px'>{code}</pre></body></html>")
                return
            self.send_json({"error": "unknown client"}, 400)
            return
        if url.path == "/codex/device":
            self.send_html("<html><body><h2>Mock: dispositivo aprobado automáticamente</h2></body></html>")
            return
        if url.path == "/backend-api/codex/models":
            self.send_json({"models": [
                {"slug": "gpt-mock-codex", "display_name": "GPT Mock Codex", "description": "Modelo simulado",
                 "default_reasoning_level": "medium", "priority": 1, "context_window": 272000,
                 "supported_reasoning_levels": [{"effort": e} for e in ("low", "medium", "high", "xhigh")]},
                {"slug": "gpt-mock-mini", "display_name": "GPT Mock Mini", "priority": 2,
                 "supported_reasoning_levels": [{"effort": "low"}, {"effort": "medium"}]},
                {"slug": "hidden-model", "visibility": "hide"},
            ]})
            return
        if url.path == "/v1/models":
            if self.headers.get("anthropic-version"):
                self.send_json({"data": [
                    {"id": "claude-mock-sonnet-4-5", "display_name": "Claude Mock Sonnet"},
                    {"id": "claude-opus-4-6", "display_name": "Claude Opus 4.6 (mock)"},
                ]})
            else:
                self.send_json({"data": [{"id": "gpt-5.2"}, {"id": "gpt-5-mini"}, {"id": "gpt-4.1"},
                                         {"id": "text-embedding-3-small"}, {"id": "whisper-1"}]})
            return
        self.send_json({"error": "not found"}, 404)

    def do_POST(self):
        url = urllib.parse.urlparse(self.path)
        if url.path == "/oauth/token":
            return self.codex_token()
        if url.path == "/v1/oauth/token":
            return self.claude_token()
        if url.path == "/api/accounts/deviceauth/usercode":
            STATE["device_polls"] = 0
            return self.send_json({"user_code": "MOCK-1234", "device_auth_id": "dev_mock", "interval": "2"})
        if url.path == "/api/accounts/deviceauth/token":
            STATE["device_polls"] += 1
            if STATE["device_polls"] < 2:
                return self.send_json({"error": "pending"}, 403)
            STATE["codex_codes"]["mock-device-code"] = None
            return self.send_json({"authorization_code": "mock-device-code", "code_verifier": "mock-verifier"})
        if url.path in ("/v1/responses", "/backend-api/codex/responses"):
            return self.openai_responses(codex="/codex/" in url.path)
        if url.path == "/v1/messages":
            return self.anthropic_messages()
        if url.path == "/backend-api/transcribe":
            return self.transcribe()
        self.send_json({"error": "not found"}, 404)

    # -- dictation --
    def transcribe(self):
        """Codex dictation: multipart upload with a WAV in field "file"; answers {"text": ...}."""
        auth = self.headers.get("Authorization", "")
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b""
        fields = re.findall(rb'name="([^"]+)"', raw)
        riff = raw.find(b"RIFF")
        seconds = 0.0
        if riff >= 0 and raw[riff + 8:riff + 12] == b"WAVE":
            data = raw.find(b"data", riff)
            size = int.from_bytes(raw[data + 4:data + 8], "little") if data >= 0 else 0
            rate = int.from_bytes(raw[riff + 24:riff + 28], "little") or 16000
            seconds = size / (rate * 2)
        self.save("last_transcribe.json", {"fields": [f.decode() for f in fields], "bytes": len(raw), "audio_seconds": seconds})
        if not auth.startswith("Bearer ") or not self.headers.get("ChatGPT-Account-Id"):
            return self.send_json({"detail": "missing Authorization/ChatGPT-Account-Id"}, 401)
        if "expired" in auth:
            return self.send_json({"detail": "token expired"}, 401)
        if b'name="file"' not in raw or riff < 0:
            return self.send_json({"detail": "file field with a WAV is required"}, 400)
        self.send_json({"text": f"Transcripción simulada de ChatGPT ({seconds:.1f} s de audio)"})

    def voice_stream(self, q):
        """Claude Code dictation: WebSocket, binary PCM frames in, TranscriptText/TranscriptEndpoint out."""
        auth = self.headers.get("Authorization", "")
        problem = None
        if "websocket" not in self.headers.get("Upgrade", "").lower():
            problem = (400, "expected a WebSocket upgrade")
        elif not auth.startswith("Bearer "):
            problem = (401, "missing Authorization")
        elif "expired" in auth:
            problem = (401, "token expired")
        elif self.headers.get("x-app") != "cli" or "claude-cli/" not in self.headers.get("User-Agent", ""):
            problem = (403, "not Claude Code")
        elif q.get("encoding") != "linear16" or q.get("sample_rate") != "16000":
            problem = (400, "unsupported audio format")
        if problem:
            self.save("last_voice_stream.json", {"query": q, "rejected": problem[1]})
            return self.send_json({"error": {"message": problem[1]}}, problem[0])
        accept = base64.b64encode(hashlib.sha1(
            (self.headers["Sec-WebSocket-Key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        self.wfile.flush()

        words = "hola agentr esto es una transcripción simulada de claude".split()
        received, sent_words, keepalives = 0, 0, 0

        def send(obj):
            payload = json.dumps(obj).encode()
            header = bytes([0x81])
            n = len(payload)
            header += bytes([n]) if n < 126 else bytes([126]) + n.to_bytes(2, "big")
            self.wfile.write(header + payload)
            self.wfile.flush()

        def read_frame():
            head = self.rfile.read(2)
            if len(head) < 2:
                return None, b""
            opcode, n = head[0] & 0x0F, head[1] & 0x7F
            if n == 126:
                n = int.from_bytes(self.rfile.read(2), "big")
            elif n == 127:
                n = int.from_bytes(self.rfile.read(8), "big")
            mask = self.rfile.read(4) if head[1] & 0x80 else b"\0\0\0\0"
            data = bytes(b ^ mask[i % 4] for i, b in enumerate(self.rfile.read(n)))
            return opcode, data

        try:
            while True:
                opcode, data = read_frame()
                if opcode is None or opcode == 0x8:
                    break
                if opcode == 0x9:
                    self.wfile.write(bytes([0x8A, len(data)]) + data)
                    continue
                if opcode == 0x2:
                    received += len(data)
                    # The conversation engine streams one more word for every half second of audio (cumulative
                    # interim text); the classic stream, like the real one, only answers at the end.
                    due = min(len(words), received // 16000)
                    if due > sent_words:
                        sent_words = due
                        if q.get("use_conversation_engine") == "true":
                            send({"type": "TranscriptText", "data": " ".join(words[:sent_words])})
                    continue
                msg = json.loads(data or b"{}")
                if msg.get("type") == "KeepAlive":
                    keepalives += 1
                elif msg.get("type") == "CloseStream":
                    send({"type": "TranscriptText", "data": " ".join(words[:max(sent_words, 3)])})
                    send({"type": "TranscriptEndpoint"})
                    self.wfile.write(bytes([0x88, 2]) + (1000).to_bytes(2, "big"))
                    self.wfile.flush()
                    break
        except (ConnectionError, OSError):
            pass
        self.save("last_voice_stream.json", {"query": q, "audio_bytes": received, "keepalives": keepalives, "words": sent_words})
        self.close_connection = True

    def codex_token(self):
        body = self.body_json()
        now = int(time.time())
        if body.get("grant_type") == "refresh_token" and body.get("refresh_token") == "revoked":
            return self.send_json({"error": "invalid_grant"}, 400)
        if body.get("grant_type") == "authorization_code":
            code = body.get("code")
            challenge = STATE["codex_codes"].get(code, "missing")
            if challenge == "missing":
                return self.send_json({"error": "invalid_grant", "error_description": "unknown code"}, 400)
            if challenge is not None:
                expected = b64url(hashlib.sha256(body.get("code_verifier", "").encode()).digest())
                if expected != challenge:
                    return self.send_json({"error": "invalid_grant", "error_description": "PKCE mismatch"}, 400)
        auth = {"chatgpt_account_id": "acct_mock_123", "chatgpt_plan_type": "plus"}
        self.send_json({
            "access_token": fake_jwt({"exp": now + 3600, "https://api.openai.com/auth": auth,
                                      "https://api.openai.com/profile": {"email": "mock@example.com"}}),
            "refresh_token": f"mock-refresh-{now}",
            "id_token": fake_jwt({"email": "mock@example.com", "https://api.openai.com/auth": auth}),
            "expires_in": 3600,
        })

    def claude_token(self):
        body = self.body_json()
        if body.get("client_id") != CLAUDE_CLIENT:
            return self.send_json({"error": "invalid_client"}, 400)
        if body.get("grant_type") == "authorization_code" and body.get("code") != "mock-claude-code":
            return self.send_json({"error": "invalid_grant"}, 400)
        self.send_json({
            "token_type": "Bearer", "access_token": f"sk-ant-oat01-mock-{int(time.time())}",
            "refresh_token": "sk-ant-ort01-mock", "expires_in": 28800,
            "account": {"uuid": "acc-mock", "email_address": "claude-mock@example.com"},
            "organization": {"uuid": "org-mock", "name": "Claude Max (mock)"},
        })

    # -- inference --
    def openai_responses(self, codex):
        body = self.body_json()
        self.save("last_openai.json", body)
        err = self.auth_check("openai")
        if err == "401":
            return self.send_json({"error": {"message": "token expired"}}, 401)
        if err:
            return self.send_json({"error": {"message": err}}, 400)
        if codex and (not body.get("instructions") or body.get("store") is not False):
            return self.send_json({"detail": "Instructions are required and store must be false"}, 400)
        events = events_from_openai(body)
        if events and events[-1][0] == "compaction_trigger":
            return self.codex_compaction(events[:-1])
        problem = validate(events)
        if problem:
            return self.send_json({"error": {"message": f"Invalid history: {problem}"}}, 400)
        input_tokens = 1200
        if is_summary_request(body.get("instructions", "")):
            STATE["expect_summary"] = True
            plan = {"text": SUMMARY_TEXT}
        else:
            problem = self.summary_expectation(events)
            if problem:
                return self.send_json({"error": {"message": problem}}, 400)
            if self.overflowing(events):
                return self.send_json({"error": {"message": "Your input exceeds the context window of this model.",
                                                 "code": "context_length_exceeded"}}, 400)
            status = self.forced_error(events)
            if status:
                return self.send_json({"error": {"message": f"Forced error {status}", "code": "mock"}}, status)
            plan = decide(events)
            input_tokens = fill_tokens(events) or input_tokens
        headers = {"x-codex-primary-used-percent": "42.5", "x-codex-primary-window-minutes": "300",
                   "x-codex-primary-reset-at": str(int(time.time()) + 3600),
                   "x-codex-secondary-used-percent": "12", "x-codex-secondary-window-minutes": "10080"} if codex else {}
        self.start_sse(headers)
        rid = next_id("resp")
        self.sse("response.created", {"type": "response.created", "response": {"id": rid}})
        out_index = 0
        reasoning_on = bool(body.get("reasoning"))
        if plan.get("reasoning") and reasoning_on:
            item = {"type": "reasoning", "id": next_id("rs"), "summary": []}
            self.sse("response.output_item.added", {"type": "response.output_item.added", "output_index": out_index, "item": item})
            for c in chunks(plan["reasoning"], 16):
                self.sse("response.reasoning_summary_text.delta",
                         {"type": "response.reasoning_summary_text.delta", "summary_index": 0, "delta": c})
                time.sleep(0.02)
            item = dict(item, summary=[{"type": "summary_text", "text": plan["reasoning"]}],
                        encrypted_content="gAAAAmock-encrypted")
            self.sse("response.output_item.done", {"type": "response.output_item.done", "output_index": out_index, "item": item})
            out_index += 1
        if plan.get("text"):
            mid = next_id("msg")
            self.sse("response.output_item.added", {"type": "response.output_item.added", "output_index": out_index,
                                                    "item": {"type": "message", "id": mid, "role": "assistant", "content": []}})
            for c in chunks(plan["text"]):
                self.sse("response.output_text.delta", {"type": "response.output_text.delta", "delta": c})
                time.sleep(0.015)
            self.sse("response.output_item.done", {"type": "response.output_item.done", "output_index": out_index, "item": {
                "type": "message", "id": mid, "role": "assistant", "status": "completed",
                "content": [{"type": "output_text", "text": plan["text"], "annotations": []}]}})
            out_index += 1
        for name, args in plan.get("calls", []):
            item = {"type": "function_call", "id": next_id("fc"), "call_id": next_id("call"), "name": name,
                    "arguments": json.dumps(args), "status": "completed"}
            self.sse("response.output_item.done", {"type": "response.output_item.done", "output_index": out_index, "item": item})
            out_index += 1
        self.sse("response.completed", {"type": "response.completed", "response": {
            "id": rid, "status": "completed",
            "usage": {"input_tokens": input_tokens, "output_tokens": 80, "input_tokens_details": {"cached_tokens": 1000}}}})

    # -- compaction helpers --
    def summary_expectation(self, events):
        """After a summary was produced, the next normal request must start with it."""
        has = bool(events) and events[0][0] == "summary"
        with LOCK:
            if STATE.get("expect_summary") and not has:
                return "Expected the history to start with the conversation summary"
            if has:
                STATE["expect_summary"] = False
        return None

    def overflowing(self, events):
        has = bool(events) and events[0][0] == "summary"
        return last_user_text(events).strip().startswith("/overflow") and not has

    def codex_compaction(self, events):
        problem = validate(events)
        if problem:
            return self.send_json({"error": {"message": f"Invalid history: {problem}"}}, 400)
        if any(e[0] == "user_text" and "sin-nativa" in e[1] for e in events):
            return self.send_json({"error": {"message": "Remote compaction is not available for this account"}}, 400)
        STATE["expect_summary"] = True
        self.start_sse()
        rid = next_id("resp")
        self.sse("response.created", {"type": "response.created", "response": {"id": rid}})
        self.sse("response.output_item.done", {"type": "response.output_item.done", "output_index": 0, "item": {
            "type": "compaction", "id": next_id("cmp"), "encrypted_content": f"enc_mock_{len(events)}"}})
        self.sse("response.completed", {"type": "response.completed", "response": {
            "id": rid, "status": "completed", "usage": {"input_tokens": 5000, "output_tokens": 300}}})

    def anthropic_messages(self):
        body = self.body_json()
        self.save("last_anthropic.json", body)
        err = self.auth_check("anthropic")
        if err == "401":
            return self.send_json({"type": "error", "error": {"type": "authentication_error", "message": "expired"}}, 401)
        if err:
            return self.send_json({"type": "error", "error": {"type": "invalid_request_error", "message": err}}, 400)
        if self.headers.get("Authorization", "").startswith("Bearer "):
            system = body.get("system", [])
            if len(system) < 2 or system[1].get("text") != "You are Claude Code, Anthropic's official CLI for Claude.":
                return self.send_json({"type": "error", "error": {"type": "invalid_request_error",
                                                                  "message": "OAuth requires the Claude Code identity"}}, 400)
            problem = billing_problem(body, self.headers.get("User-Agent", ""))
            if problem:
                return self.send_json({"type": "error", "error": {"type": "invalid_request_error", "message": problem}}, 400)
        thinking = body.get("thinking")
        if thinking and thinking.get("type") == "enabled" and body["max_tokens"] <= thinking.get("budget_tokens", 0):
            return self.send_json({"type": "error", "error": {"type": "invalid_request_error",
                                                              "message": "max_tokens must be greater than thinking.budget_tokens"}}, 400)
        problem = anthropic_roles_problem(body)
        if problem:
            return self.send_json({"type": "error", "error": {"type": "invalid_request_error", "message": problem}}, 400)
        events = events_from_anthropic(body)
        problem = validate(events)
        if problem:
            return self.send_json({"type": "error", "error": {"type": "invalid_request_error", "message": f"Invalid history: {problem}"}}, 400)
        system_text = " ".join(b.get("text", "") for b in body.get("system", []) if isinstance(b, dict))
        input_tokens = 300
        if is_summary_request(system_text):
            STATE["expect_summary"] = True
            plan = {"text": SUMMARY_TEXT}
        else:
            problem = self.summary_expectation(events)
            if problem:
                return self.send_json({"type": "error", "error": {"type": "invalid_request_error", "message": problem}}, 400)
            if self.overflowing(events):
                return self.send_json({"type": "error", "error": {"type": "invalid_request_error",
                                                                  "message": "prompt is too long: 210000 tokens > 200000 maximum"}}, 400)
            status = self.forced_error(events)
            if status:
                return self.send_json({"type": "error", "error": {"type": "overloaded_error" if status >= 500 else "rate_limit_error",
                                                                  "message": f"Forced error {status}"}}, status)
            plan = decide(events)
            input_tokens = fill_tokens(events) or input_tokens
        self.start_sse()
        self.sse("message_start", {"type": "message_start", "message": {
            "id": next_id("msg"), "type": "message", "role": "assistant", "content": [], "model": body.get("model"),
            "usage": {"input_tokens": input_tokens, "cache_read_input_tokens": 0, "output_tokens": 1}}})
        idx = 0
        if plan.get("reasoning") and thinking:
            self.sse("content_block_start", {"type": "content_block_start", "index": idx, "content_block": {"type": "thinking", "thinking": ""}})
            for c in chunks(plan["reasoning"], 16):
                self.sse("content_block_delta", {"type": "content_block_delta", "index": idx, "delta": {"type": "thinking_delta", "thinking": c}})
                time.sleep(0.02)
            self.sse("content_block_delta", {"type": "content_block_delta", "index": idx, "delta": {"type": "signature_delta", "signature": "mocksig=="}})
            self.sse("content_block_stop", {"type": "content_block_stop", "index": idx})
            idx += 1
        if plan.get("text"):
            self.sse("content_block_start", {"type": "content_block_start", "index": idx, "content_block": {"type": "text", "text": ""}})
            for c in chunks(plan["text"]):
                self.sse("content_block_delta", {"type": "content_block_delta", "index": idx, "delta": {"type": "text_delta", "text": c}})
                time.sleep(0.015)
            self.sse("content_block_stop", {"type": "content_block_stop", "index": idx})
            idx += 1
        prefix = "mcp__phone__" if self.headers.get("Authorization", "").startswith("Bearer ") else ""
        for name, args in plan.get("calls", []):
            self.sse("content_block_start", {"type": "content_block_start", "index": idx, "content_block": {
                "type": "tool_use", "id": next_id("toolu"), "name": prefix + name, "input": {}}})
            raw = json.dumps(args)
            for c in chunks(raw, 10):
                self.sse("content_block_delta", {"type": "content_block_delta", "index": idx, "delta": {"type": "input_json_delta", "partial_json": c}})
            self.sse("content_block_stop", {"type": "content_block_stop", "index": idx})
            idx += 1
        stop = "tool_use" if plan.get("calls") else "end_turn"
        self.sse("message_delta", {"type": "message_delta", "delta": {"stop_reason": stop}, "usage": {"output_tokens": 75}})
        self.sse("message_stop", {"type": "message_stop"})


def version_tuple(v: str):
    return tuple(int(x) for x in v.split("."))


def billing_problem(body: dict, user_agent: str) -> str | None:
    """Checks Claude Code's billing block (cc_version hash, cch) and the minimum version."""
    header = body["system"][0].get("text", "")
    m = re.match(r"^x-anthropic-billing-header: cc_version=(\d+\.\d+\.\d+)\.([0-9a-f]{3}); cc_entrypoint=cli; cch=([0-9a-f]{5});$", header)
    if not m:
        return f"malformed billing header: {header!r}"
    version, suffix, cch = m.groups()
    first = next((msg for msg in body.get("messages", []) if msg["role"] == "user"), None)
    content = first["content"] if first else ""
    text = content if isinstance(content, str) else next((b["text"] for b in content if b.get("type") == "text"), "")
    sampled = "".join(text[i] if i < len(text) else "0" for i in (4, 7, 20))
    if hashlib.sha256(f"59cf53e54c78{sampled}{version}".encode()).hexdigest()[:3] != suffix:
        return "billing header cc_version hash mismatch"
    if hashlib.sha256(text.encode()).hexdigest()[:5] != cch:
        return "billing header cch mismatch"
    if f"claude-cli/{version} " not in user_agent:
        return f"User-Agent {user_agent!r} does not match cc_version {version}"
    minimum = STATE.get("min_claude_version")
    if minimum and version_tuple(version) < version_tuple(minimum):
        return (f"Claude Code {version} does not support the selected model. "
                f"Please update Claude Code to version {minimum} or later.")
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8787)
    ap.add_argument("--min-claude-version", default="", help="reject Claude OAuth requests identifying as an older Claude Code")
    args = ap.parse_args()
    STATE["min_claude_version"] = args.min_claude_version
    server = ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    print(f"Agentr mock server on http://0.0.0.0:{args.port} (emulator: http://10.0.2.2:{args.port})", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
