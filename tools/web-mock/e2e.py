#!/usr/bin/env python3
"""End-to-end tests of the web remote page, against the mock server, in headless Chromium driven over DevTools.

    sh tools/web-mock/test.sh            # starts the mock and runs everything
    python3 tools/web-mock/e2e.py [-k name] [--keep]   (mock already running on :8099)

Each test gets a fresh browser profile (new session) and a re-seeded mock. Screenshots of failures (and of every test
with --shots) go to /tmp/web-e2e/. Standard library only.
"""
import argparse
import base64
import json
import os
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import traceback
import urllib.request

MOCK = "http://127.0.0.1:8099"
OUT = "/root/web-e2e"
CHROME_ENV = dict(os.environ, LD_PRELOAD="/usr/local/lib/libsockfix.so /usr/local/lib/libremovefix.so")


# ---- Minimal DevTools client ---------------------------------------------------------------------------------

class CDP:
    def __init__(self, ws_url):
        host_port, path = ws_url[len("ws://"):].split("/", 1)
        host, port = host_port.split(":")
        self.sock = socket.create_connection((host, int(port)), timeout=30)
        key = base64.b64encode(os.urandom(16)).decode()
        self.sock.sendall((f"GET /{path} HTTP/1.1\r\nHost: {host_port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                           f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            buf += self.sock.recv(1)
        self.next_id = 0
        self.events = []

    def _send(self, obj):
        data = json.dumps(obj).encode()
        mask = os.urandom(4)
        n = len(data)
        head = bytes([0x81]) + (bytes([0x80 | n]) if n < 126 else bytes([0x80 | 126]) + struct.pack(">H", n) if n < 65536
                                else bytes([0x80 | 127]) + struct.pack(">Q", n))
        self.sock.sendall(head + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))

    def _read(self, n):
        buf = b""
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise ConnectionError("devtools closed")
            buf += chunk
        return buf

    def _recv(self):
        msg = b""
        while True:
            b0, b1 = self._read(2)
            n = b1 & 0x7F
            if n == 126:
                n = struct.unpack(">H", self._read(2))[0]
            elif n == 127:
                n = struct.unpack(">Q", self._read(8))[0]
            msg += self._read(n)
            if b0 & 0x80:
                return json.loads(msg)

    def call(self, method, **params):
        self.next_id += 1
        mid = self.next_id
        self._send({"id": mid, "method": method, "params": params})
        while True:
            m = self._recv()
            if m.get("id") == mid:
                if "error" in m:
                    raise RuntimeError(f"{method}: {m['error']}")
                return m.get("result", {})
            self.events.append(m)


class Browser:
    def __init__(self, width=1280, height=820):
        self.profile = tempfile.mkdtemp(prefix="chrome-e2e-")
        self.proc = subprocess.Popen(
            ["chromium", "--headless=new", "--no-sandbox", "--disable-gpu", "--disable-dev-shm-usage", "--no-zygote",
             "--no-first-run", "--remote-debugging-port=0",
             # A fake microphone (a tone) granted without asking, and audio that may play without a click.
             "--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream", "--autoplay-policy=no-user-gesture-required", f"--user-data-dir={self.profile}", f"--window-size={width},{height}",
             "about:blank"],
            env=CHROME_ENV, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        port_file = os.path.join(self.profile, "DevToolsActivePort")
        for _ in range(150):
            if os.path.exists(port_file) and open(port_file).read().strip():
                break
            time.sleep(0.1)
        port = open(port_file).read().split()[0]
        pages = json.load(urllib.request.urlopen(f"http://127.0.0.1:{port}/json"))
        page = next(p for p in pages if p["type"] == "page")
        self.cdp = CDP(page["webSocketDebuggerUrl"])
        self.cdp.call("Page.enable")
        self.cdp.call("Runtime.enable")
        self.cdp.call("Emulation.setDeviceMetricsOverride", width=width, height=height, deviceScaleFactor=1, mobile=width < 700)

    def close(self):
        try:
            self.proc.terminate()
            self.proc.wait(5)
        except Exception:
            self.proc.kill()
        shutil.rmtree(self.profile, ignore_errors=True)

    # page helpers
    def go(self, url):
        self.cdp.call("Page.navigate", url=url)

    def js(self, expr):
        r = self.cdp.call("Runtime.evaluate", expression=expr, returnByValue=True, awaitPromise=True)
        if "exceptionDetails" in r:
            raise RuntimeError("JS error: " + json.dumps(r["exceptionDetails"])[:400])
        return r["result"].get("value")

    def wait(self, expr, timeout=8, what=None):
        end = time.time() + timeout
        last = None
        while time.time() < end:
            try:
                last = self.js(expr)
                if last:
                    return last
            except RuntimeError:
                pass
            time.sleep(0.1)
        raise AssertionError(f"timed out waiting for {what or expr} (last: {last!r})")

    def text(self, selector):
        return self.js(f"(document.querySelector({json.dumps(selector)})||{{}}).innerText||''")

    def visible(self, selector):
        return self.js(f"""(() => {{ const e = document.querySelector({json.dumps(selector)});
            return !!e && !e.closest('.hidden') && e.offsetParent !== null; }})()""")

    def click(self, selector):
        ok = self.js(f"(() => {{ const e = document.querySelector({json.dumps(selector)}); if (!e) return false; e.click(); return true; }})()")
        assert ok, f"no element {selector}"

    def click_text(self, selector, text):
        ok = self.js(f"""(() => {{ const e = [...document.querySelectorAll({json.dumps(selector)})].find(x => x.innerText.trim().includes({json.dumps(text)}));
            if (!e) return false; e.click(); return true; }})()""")
        assert ok, f"no {selector} with text {text!r}"

    def type(self, selector, text):
        self.js(f"(() => {{ const e = document.querySelector({json.dumps(selector)}); e.focus(); e.value = {json.dumps(text)}; e.dispatchEvent(new Event('input')); }})()")

    def key(self, selector, key, shift=False):
        self.js(f"document.querySelector({json.dumps(selector)}).dispatchEvent(new KeyboardEvent('keydown', {{key: {json.dumps(key)}, shiftKey: {str(shift).lower()}, bubbles: true}}))")

    def dblclick(self, selector):
        self.js(f"document.querySelector({json.dumps(selector)}).dispatchEvent(new MouseEvent('dblclick', {{bubbles: true}}))")

    def screenshot(self, path):
        data = self.cdp.call("Page.captureScreenshot", format="png")["data"]
        with open(path, "wb") as f:
            f.write(base64.b64decode(data))

    def console_errors(self):
        out = []
        for e in self.cdp.events:
            if e.get("method") == "Runtime.exceptionThrown":
                out.append(e["params"]["exceptionDetails"].get("exception", {}).get("description") or e["params"]["exceptionDetails"].get("text"))
            if e.get("method") == "Runtime.consoleAPICalled" and e["params"]["type"] == "error":
                out.append(" ".join(str(a.get("value", a.get("description", ""))) for a in e["params"]["args"]))
        return out


# ---- Mock control ------------------------------------------------------------------------------------------

def mock(path, body=None):
    req = urllib.request.Request(MOCK + path, data=None if body is None else json.dumps(body).encode(),
                                 method="GET" if body is None else "POST", headers={"Content-Type": "application/json"})
    return json.load(urllib.request.urlopen(req, timeout=5))


def open_app(b):
    b.go(MOCK + "/")
    b.wait("!document.getElementById('app').classList.contains('hidden')", what="app shown after approval")
    b.wait("document.querySelectorAll('#list .item').length >= 3", what="conversation list")


def open_conv(b, title):
    b.click_text("#list .item", title)
    b.wait(f"document.getElementById('chat-title').innerText === {json.dumps(title)}", what=f"open {title}")


def new_chat_and_send(b, text):
    b.click("#new-chat")
    b.wait("!document.getElementById('composer').classList.contains('hidden') && document.getElementById('chat-title').innerText === 'Nueva conversación'",
           what="new conversation")
    b.type("#input", text)
    b.key("#input", "Enter")
    b.wait(f"[...document.querySelectorAll('.msg.user .bubble')].some(x => x.innerText.includes({json.dumps(text)}))", what="user message shown")


def idle(b, timeout=15):
    b.wait("document.getElementById('status').innerText.trim() === ''", timeout, what="run finished")


# ---- Tests -------------------------------------------------------------------------------------------------

def test_gate_waits_for_approval(b):
    mock("/mock/kick", {})
    b.go(MOCK + "/")
    # The mock approves automatically after ~0.8 s: the gate shows first.
    b.wait("document.getElementById('gate-text').innerText.includes('aprobación')", 4, "waiting-for-approval gate")
    b.wait("!document.getElementById('app').classList.contains('hidden')", 6, "app after approval")
    b.wait("document.getElementById('conn').classList.contains('on')", 6, "live connection")


def test_list_and_sections(b):
    open_app(b)
    sections = b.js("[...document.querySelectorAll('#list .section')].map(x => x.innerText)")
    assert sections == ["FIJADAS", "RECIENTES"] or sections == ["Fijadas", "Recientes"], sections
    first = b.js("document.querySelector('#list .item .t span:not(.muted)').innerText")
    assert first == "Batería y pantalla", first
    b.type("#search", "markdown")
    b.wait("document.querySelectorAll('#list .item').length === 1", what="search filters")


def test_history_tools_and_images(b):
    open_app(b)
    open_conv(b, "Batería y pantalla")
    assert b.js("document.querySelectorAll('.tool').length") == 2
    assert "64 %" in b.text("#messages")
    b.wait("[...document.querySelectorAll('img.att')].some(i => i.complete && i.naturalWidth > 0)", what="screenshot image loads")
    b.click(".tool summary")
    b.wait("document.querySelector('.tool').open && document.querySelector('.tool .body').innerText.includes('Battery: 64%')", what="tool details")


def test_markdown_is_rendered_and_safe(b):
    open_app(b)
    open_conv(b, "Markdown variado")
    assert b.js("document.querySelectorAll('#messages table tr').length") == 3
    assert b.js("document.querySelectorAll('#messages pre code').length") == 1
    code = b.js("document.querySelector('#messages pre code').innerText")
    assert "<hola> & adiós" in code, code
    assert b.js("document.querySelectorAll('#messages ul li').length") == 2
    assert b.js("document.querySelector('#messages a').href") == "https://example.com/"


def test_send_streams_and_suggestion(b):
    open_app(b)
    new_chat_and_send(b, "hola mock")
    b.wait("document.getElementById('status').innerText.includes('Escribiendo') || document.getElementById('live').innerText.length > 0",
           what="live text or status")
    idle(b)
    b.wait("[...document.querySelectorAll('.msg.assistant .text')].some(x => x.innerText.includes('respuesta simulada'))", what="final reply")
    b.wait("document.getElementById('input').placeholder.includes('Sí, hazlo')", what="suggestion placeholder")
    b.dblclick("#input")
    assert b.js("document.getElementById('input').value") == "", "double click must not write it"
    b.key("#input", "Tab")
    assert b.js("document.getElementById('input').value") == "Sí, hazlo"
    b.type("#input", "")
    b.key("#input", "ArrowRight")
    assert b.js("document.getElementById('input').value") == "Sí, hazlo"
    # With text already written, the keys keep their usual meaning.
    b.type("#input", "otra cosa")
    b.key("#input", "Tab")
    assert b.js("document.getElementById('input').value") == "otra cosa"
    b.type("#input", "")
    # The list shows the new title.
    b.wait("[...document.querySelectorAll('#list .item')].some(x => x.innerText.includes('hola mock'))", what="list updated")


def test_tool_run_live(b):
    open_app(b)
    new_chat_and_send(b, "usa una herramienta")
    b.wait("document.querySelectorAll('.tool').length === 1", what="tool card appears")
    idle(b)
    b.wait("document.querySelector('.tool .st') && !document.querySelector('.tool .spin')", what="tool finished")
    b.wait("document.getElementById('messages').innerText.includes('64 %')", what="final reply")


def test_todo_card(b):
    open_app(b)
    new_chat_and_send(b, "haz las tareas")
    b.wait("!document.getElementById('todo').classList.contains('hidden')", what="todo card")
    b.wait("document.querySelector('#todo .bar div').style.width !== '0%'", what="progress moves")
    idle(b, 25)
    b.wait("document.getElementById('todo').innerText.includes('3/3')", what="todo done")
    b.click("#todo")
    b.wait("document.querySelectorAll('#todo .it.done').length === 3", what="todo expands")


def test_approval(b):
    open_app(b)
    new_chat_and_send(b, "pide permiso")
    b.wait("!document.getElementById('prompt').classList.contains('hidden') && document.getElementById('prompt').innerText.includes('Enviar SMS')",
           what="approval prompt")
    b.click_text("#prompt button", "Permitir")
    idle(b)
    b.wait("document.getElementById('messages').innerText.includes('Enviado.')", what="approved reply")
    assert b.js("document.getElementById('prompt').classList.contains('hidden')")


def test_safe_mode_shown_and_confirmation(b):
    open_app(b)
    new_chat_and_send(b, "modo seguro")
    b.wait("!!document.querySelector('.shown') && document.querySelector('.shown').innerText.includes('Nepal')", what="shown card")
    b.wait("document.getElementById('prompt').innerText.includes('Modo seguro')", what="safe confirmation")
    assert "Permitir siempre" not in b.text("#prompt"), "safe confirmations must not offer always-allow"
    assert "Nepal: resumen" in b.text("#prompt"), "the confirmation shows the real content"
    b.click_text("#prompt button", "Permitir")
    idle(b)


def test_denial(b):
    open_app(b)
    new_chat_and_send(b, "pide permiso")
    b.wait("document.getElementById('prompt').innerText.includes('Denegar')", what="approval prompt")
    b.click_text("#prompt button", "Denegar")
    idle(b)
    b.wait("document.getElementById('messages').innerText.includes('no lo envío')", what="denied reply")


def test_question_buttons(b):
    open_app(b)
    new_chat_and_send(b, "hazme una pregunta")
    b.wait("document.getElementById('prompt').innerText.includes('¿Qué color prefieres?')", what="question")
    b.click_text("#prompt button", "Verde")
    idle(b)
    b.wait("document.getElementById('messages').innerText.includes('Apuntado: Verde')", what="answer used")


def test_secret_field(b):
    open_app(b)
    new_chat_and_send(b, "necesitas una clave")
    b.wait("document.getElementById('prompt').innerText.includes('EJEMPLO_KEY')", what="secret field")
    b.type("#secret-value", "sk-prueba-123")
    b.click("#secret-save")
    idle(b)
    b.wait("document.getElementById('messages').innerText.includes('Guardada (13).')", what="value received")
    assert not b.js("document.body.innerHTML.includes('sk-prueba-123')"), "the value stayed in the page"


def test_secret_declined(b):
    open_app(b)
    new_chat_and_send(b, "necesitas una clave")
    b.wait("document.getElementById('prompt').innerText.includes('EJEMPLO_KEY')", what="secret field")
    b.click("#secret-no")
    idle(b)
    b.wait("document.getElementById('messages').innerText.includes('Vale, sin clave.')", what="declined")


def test_secret_replace_or_delete(b):
    open_app(b)
    new_chat_and_send(b, "necesitas una clave guardada")
    b.wait("document.getElementById('secret-save')?.innerText === 'Borrar la guardada'", what="empty field deletes")
    b.type("#secret-value", "sk-nueva")
    b.wait("document.getElementById('secret-save').innerText === 'Sustituir'", what="typed value replaces")
    b.js("document.getElementById('secret-value').value = ''")
    b.click("#secret-save")
    idle(b)
    b.wait("document.getElementById('messages').innerText.includes('Borrada.')", what="empty value sent")


def test_question_typed_answer(b):
    open_app(b)
    new_chat_and_send(b, "hazme una pregunta")
    b.wait("document.getElementById('prompt').innerText.includes('¿Qué color prefieres?')", what="question")
    b.type("#input", "Morado")
    b.key("#input", "Enter")
    idle(b)
    b.wait("document.getElementById('messages').innerText.includes('Apuntado: Morado')", what="typed answer used")


def test_queue_and_stop(b):
    open_app(b)
    new_chat_and_send(b, "responde lento")
    b.wait("document.getElementById('status').innerText.includes('Detener')", what="running")
    b.type("#input", "y luego esto")
    b.key("#input", "Enter")
    b.wait("!document.getElementById('queued').classList.contains('hidden') && document.getElementById('queued').innerText.includes('y luego esto')",
           what="queued message shown")
    b.wait("document.getElementById('stop').innerText.includes('enviar')", what="stop sends queued")
    b.click("#stop")
    b.wait("[...document.querySelectorAll('.msg.user .bubble')].some(x => x.innerText.includes('y luego esto'))", 10, "queued message sent")
    idle(b, 30)


def test_error_shown(b):
    open_app(b)
    new_chat_and_send(b, "provoca un error")
    idle(b)
    b.wait("document.querySelector('.msg .err') && document.querySelector('.msg .err').innerText.includes('529')", what="error under message")


def test_long_markdown_live(b):
    open_app(b)
    new_chat_and_send(b, "algo largo")
    idle(b)
    b.wait("document.querySelectorAll('#messages table').length === 1", what="one rendered table")


def test_rename_pin_delete(b):
    open_app(b)
    open_conv(b, "Con lista de tareas")
    b.js("window.prompt = () => 'Renombrada'; window.confirm = () => true")
    b.click("#act-rename")
    b.wait("document.getElementById('chat-title').innerText === 'Renombrada'", what="renamed")
    b.click("#act-pin")
    b.wait("document.getElementById('act-pin').innerText === 'Desfijar'", what="pinned")
    b.wait("[...document.querySelectorAll('#list .item')].slice(0, 2).some(x => x.innerText.includes('Renombrada'))", what="moved to pinned")
    b.click("#act-delete")
    b.wait("![...document.querySelectorAll('#list .item')].some(x => x.innerText.includes('Renombrada'))", what="deleted")


def test_search_in_messages(b):
    open_app(b)
    b.type("#search", "no está cargando")
    b.wait("document.querySelectorAll('#list .item').length === 1 && document.querySelector('#list .item').innerText.includes('Batería y pantalla')", what="found by an old message")
    b.wait("document.querySelector('#list .item .p').innerText.includes('cargando')", what="shows where it matched")
    b.js("document.getElementById('search').value = ''")
    b.type("#search", "Android 17")
    b.wait("document.getElementById('list').innerText.includes('Sin resultados')", what="tool results are not searched")


def test_conversation_cards(b):
    open_app(b)
    open_conv(b, "Con tarjetas")
    b.wait("document.querySelectorAll('#messages > .msg > .conv-link').length === 1", what="card shown by the agent")
    assert b.js("document.querySelector('details.tool .conv-link') !== null"), "found conversations are cards too"
    assert not b.js("document.getElementById('messages').textContent.includes('texto para el modelo')"), "cards replace the text"
    b.click("#messages > .msg > .conv-link")
    b.wait("document.getElementById('messages').innerText.includes('Hecho a medias.')", what="the other conversation opens")


def test_safe_mode_marks(b):
    open_app(b)
    item = "[...document.querySelectorAll('#list .item')].find(x => x.innerText.includes('%s'))"
    b.wait("!!" + (item % "Segura y limpia") + "?.querySelector('.safe:not(.tainted)')", what="shield on the clean one")
    b.wait("!!" + (item % "Segura contaminada") + "?.querySelector('.safe.tainted')", what="warning on the tainted one")
    b.wait("!" + (item % "Markdown variado") + "?.querySelector('.safe')", what="nothing on a normal one")
    open_conv(b, "Segura contaminada")
    b.wait("document.getElementById('chat-sub').innerText.includes('Contaminada')", what="tainted subtitle")
    # A box value in the agent's text: yellow, and as plain text (no Markdown or HTML from it).
    b.wait("document.querySelector('#messages mark.dirty')?.innerText === '**ACME** <b>Corp</b>'", what="dirty value marked as plain text")
    b.wait("!document.querySelector('#messages mark.dirty b, #messages mark.dirty strong')", what="no markup from the value")


def test_draft_saved(b):
    open_app(b)
    open_conv(b, "Markdown variado")
    b.type("#input", "borrador sin enviar")
    time.sleep(0.8)
    convs = urllib.request.urlopen(MOCK + "/mock/state").read()
    b.go(MOCK + "/")
    open_app(b)
    open_conv(b, "Markdown variado")
    assert b.js("document.getElementById('input').value") == "borrador sin enviar", convs


def test_attach_image(b):
    open_app(b)
    new_chat_and_send(b, "antes")
    idle(b)
    img = "data:image/png;base64," + base64.b64encode(open(os.path.join(os.path.dirname(__file__), "media", "screen.png"), "rb").read()).decode()
    b.js(f"state.attachments.push({json.dumps(img)}); renderAttachments()")
    assert b.visible("#attachments img")
    b.type("#input", "mira esto")
    b.key("#input", "Enter")
    b.wait("[...document.querySelectorAll('.msg.user img.att')].some(i => i.complete && i.naturalWidth > 0)", what="sent image shown")


def test_reconnects(b):
    open_app(b)
    open_conv(b, "Markdown variado")
    b.js("state.ws.close()")
    b.wait("!document.getElementById('conn').classList.contains('on')", 3, "shows disconnected")
    b.wait("document.getElementById('conn').classList.contains('on')", 8, "reconnected")


def test_rejected(b):
    mock("/mock/kick", {})
    mock("/mock/mode", {"approve": "manual"})
    b.go(MOCK + "/")
    b.wait("document.getElementById('gate-text').innerText.includes('aprobación')", 4, "waiting gate")
    mock("/mock/reject", {})
    b.wait("document.getElementById('gate-text').innerText.includes('rechazado')", 6, "rejected gate")
    # A rejected page stays out: no polling, no app.
    time.sleep(2)
    assert b.js("document.getElementById('app').classList.contains('hidden')")


def test_manual_approval(b):
    mock("/mock/kick", {})
    mock("/mock/mode", {"approve": "manual"})
    b.go(MOCK + "/")
    b.wait("document.getElementById('gate-text').innerText.includes('aprobación')", 4, "waiting gate")
    time.sleep(2)
    assert b.js("document.getElementById('app').classList.contains('hidden')"), "entered without approval"
    mock("/mock/approve", {})
    b.wait("!document.getElementById('app').classList.contains('hidden')", 6, "app after approval")


def test_mobile_layout(b):
    b.cdp.call("Emulation.setDeviceMetricsOverride", width=390, height=800, deviceScaleFactor=1, mobile=True)
    open_app(b)
    assert b.visible("#toggle-side")
    assert not b.js("document.getElementById('sidebar').classList.contains('open')")
    b.click("#toggle-side")
    b.wait("document.getElementById('sidebar').classList.contains('open')", what="drawer opens")
    open_conv(b, "Markdown variado")
    b.wait("!document.getElementById('sidebar').classList.contains('open')", what="drawer closes after choosing")


def test_no_js_errors(b):
    open_app(b)
    for t in ("Batería y pantalla", "Markdown variado", "Con lista de tareas"):
        open_conv(b, t)
    errs = b.console_errors()
    assert not errs, errs


def test_dictation(b):
    open_app(b)
    open_conv(b, "Markdown variado")
    b.type("#input", "antes:")
    b.click("#mic")
    b.wait("document.getElementById('mic').classList.contains('active')", 6, "mic active")
    b.wait("document.getElementById('input').value.includes('hola esto')", 8, "partial transcript in the box")
    assert b.js("document.getElementById('input').value").startswith("antes: "), b.js("document.getElementById('input').value")
    b.click("#mic")
    b.wait("!document.getElementById('mic').classList.contains('active') && document.getElementById('input').value.endsWith('.')", 6, "final transcript")
    assert mock("/mock/state")["voiceBytes"] > 3_000, "no audio reached the server"


def test_conversation_mode(b):
    open_app(b)
    new_chat_and_send(b, "hola")
    idle(b)
    b.click("#talk")
    b.wait("document.getElementById('talk').classList.contains('active')", 6, "conversation mode on")
    # The mock 'hears' a phrase every 1.5 s of audio: it is sent, answered and read aloud.
    b.wait("[...document.querySelectorAll('.msg.user .bubble')].some(x => x.innerText.includes('frase de voz'))", 10, "spoken phrase sent")
    end = time.time() + 15
    while time.time() < end and not mock("/mock/state")["tts"]:
        time.sleep(0.3)
    spoken = mock("/mock/state")["tts"]
    assert spoken and any("respuesta simulada" in t or "Has dicho" in t for t in spoken), spoken
    b.click("#talk")
    b.wait("!document.getElementById('talk').classList.contains('active') && document.getElementById('voice-bar').classList.contains('hidden')", 4, "mode off")


def test_read_aloud_button(b):
    open_app(b)
    open_conv(b, "Markdown variado")
    b.wait("!!document.querySelector('.msg.assistant .speak')", what="speak button")
    b.click(".msg.assistant .speak")
    end = time.time() + 6
    while time.time() < end and not mock("/mock/state")["tts"]:
        time.sleep(0.2)
    spoken = mock("/mock/state")["tts"]
    assert spoken and "Resumen" in spoken[0], spoken


def test_speech_never_overlaps(b):
    open_app(b)
    open_conv(b, "Markdown variado")
    # Count audios playing at the same time while several sentences arrive back to back.
    b.js("""(() => { window.__now = 0; window.__max = 0; window.__played = 0;
        const play = HTMLMediaElement.prototype.play;
        HTMLMediaElement.prototype.play = function () {
            window.__now++; window.__played++; window.__max = Math.max(window.__max, window.__now);
            const done = () => { window.__now--; this.removeEventListener('ended', done); this.removeEventListener('pause', done); };
            this.addEventListener('ended', done); this.addEventListener('pause', done);
            return play.call(this);
        }; })()""")
    b.js("sayQueued('Primera frase.'); sayQueued('Segunda frase.'); setTimeout(() => sayQueued('Tercera frase.'), 30)")
    b.wait("window.__played === 3 && !voice.playing", 10, "three sentences played")
    assert b.js("window.__max") == 1, f"{b.js('window.__max')} audios at once"
    spoken = mock("/mock/state")["tts"]
    assert spoken == ["Primera frase.", "Segunda frase.", "Tercera frase."], spoken


def test_settings_general(b):
    open_app(b)
    b.click("#open-settings")
    b.wait("document.getElementById('main').classList.contains('in-settings') && document.querySelectorAll('.field').length > 5", what="settings shown")
    b.js("(() => { const e = document.querySelector('[data-key=yoloMode]'); e.checked = true; e.dispatchEvent(new Event('input')) })()")
    b.js("(() => { const e = document.querySelector('[data-key=reasoning]'); e.value = 'HIGH'; e.dispatchEvent(new Event('input')) })()")
    b.js("(() => { const e = document.querySelector('[data-key=userName]'); e.value = 'Otro'; e.dispatchEvent(new Event('change')) })()")
    end = time.time() + 4
    while time.time() < end:
        s = mock("/mock/state")["settings"]
        if s["yoloMode"] is True and s["reasoning"] == "HIGH" and s["userName"] == "Otro":
            break
        time.sleep(0.2)
    assert s["yoloMode"] is True and s["reasoning"] == "HIGH" and s["userName"] == "Otro", s
    assert "conectada" in b.text("#set-body")
    b.click("#set-back")
    b.wait("!document.getElementById('main').classList.contains('in-settings')", what="back to chat")


def test_settings_memory(b):
    open_app(b)
    b.click("#open-settings")
    b.click_text(".tab", "Memoria")
    b.wait("document.getElementById('set-body').innerText.includes('Las Palmas')", what="memory list")
    b.type("#mem-new", "Le gusta el café")
    b.click("#mem-add")
    b.wait("document.getElementById('set-body').innerText.includes('Le gusta el café')", what="memory added")
    b.js("window.confirm = () => true")
    b.js("[...document.querySelectorAll('#set-body .row')].find(r => r.innerText.includes('Las Palmas')).querySelector('[data-a=delete]').click()")
    b.wait("!document.getElementById('set-body').innerText.includes('Las Palmas')", what="memory deleted")


def test_settings_routines(b):
    open_app(b)
    b.click("#open-settings")
    b.click_text(".tab", "Rutinas")
    b.wait("document.getElementById('set-body').innerText.includes('Resumen matinal')", what="routine list")
    b.click("#rt-new")
    b.js("const f = document.querySelector('#set-body form'); f.name.value = 'Regar'; f.prompt.value = 'Recuérdame regar'; f.time.value = '19:30'; f.d6.checked = true")
    b.js("document.querySelector('#set-body form').requestSubmit()")
    b.wait("document.getElementById('set-body').innerText.includes('Regar') && document.getElementById('set-body').innerText.includes('S a las 19:30')", what="routine saved")
    b.js("[...document.querySelectorAll('#set-body .card')].find(c => c.innerText.includes('Resumen matinal')).querySelector('[data-a=run]').click()")
    b.wait("!document.getElementById('main').classList.contains('in-settings') && document.getElementById('chat-title').innerText === 'Resumen matinal'", 6, "run opens the conversation")


def test_settings_tools(b):
    open_app(b)
    b.click("#open-settings")
    b.click_text(".tab", "Herramientas")
    b.wait("!!document.querySelector('[data-tool=send_sms]')", what="tools list")
    b.js("(() => { const e = document.querySelector('[data-tool=send_sms]'); e.checked = false; e.dispatchEvent(new Event('change')) })()")
    b.js("(() => { const e = document.querySelector('[data-always=send_sms]'); e.checked = true; e.dispatchEvent(new Event('change')) })()")
    time.sleep(0.6)
    b.go(MOCK + "/#ajustes")
    b.wait("document.getElementById('main').classList.contains('in-settings')", what="#ajustes opens settings")
    b.click_text(".tab", "Herramientas")
    b.wait("document.querySelector('[data-tool=send_sms]') && !document.querySelector('[data-tool=send_sms]').checked && document.querySelector('[data-always=send_sms]').checked",
           what="tool changes kept")


TESTS = [v for k, v in list(globals().items()) if k.startswith("test_")]


def main():
    p = argparse.ArgumentParser()
    p.add_argument("-k", help="only tests whose name contains this")
    p.add_argument("--shots", action="store_true", help="screenshot every test")
    args = p.parse_args()
    os.makedirs(OUT, exist_ok=True)
    tests = [t for t in TESTS if not args.k or args.k in t.__name__]
    failed = []
    for t in tests:
        mock("/mock/reset", {})
        b = Browser()
        start = time.time()
        try:
            t(b)
            print(f"  ok    {t.__name__} ({time.time() - start:.1f}s)", flush=True)
            if args.shots:
                b.screenshot(f"{OUT}/{t.__name__}.png")
        except Exception as e:
            failed.append(t.__name__)
            print(f"  FAIL  {t.__name__}: {e}", flush=True)
            if not isinstance(e, AssertionError):
                traceback.print_exc()
            try:
                b.screenshot(f"{OUT}/FAIL-{t.__name__}.png")
                errs = b.console_errors()
                if errs:
                    print("        console:", errs[:3], flush=True)
            except Exception:
                pass
        finally:
            b.close()
    print(f"\n{len(tests) - len(failed)}/{len(tests)} passed" + (f"; failed: {', '.join(failed)}" if failed else ""))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
