#!/usr/bin/env python3
"""Audio or video to text with the Claude subscription signed in to Agentr (Claude Code's dictation service).

    transcribe FILE [-l es] [-o out.txt] [-t]

Prints the text on stdout and the progress on stderr. The account's access token comes in the environment variable
CLAUDE_TOKEN (docs/transcribe.md). Needs ffmpeg; Python's standard library only.
"""
import argparse
import array
import base64
import concurrent.futures
import json
import os
import select
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import urllib.parse

RATE = 16000
BYTES_PER_S = RATE * 2
CHUNK = BYTES_PER_S // 10
FRAME_S = 0.05
SERVICE = "wss://api.anthropic.com/api/ws/speech_to_text/voice_stream"
# The Claude Code version it identifies as, like the app (auth/ClaudeCodeVersion.kt).
CLAUDE_CODE = "2.1.358"


class Failure(Exception):
    pass


class Retry(Failure):
    """Worth another attempt: the connection dropped or the service is busy."""


def log(text):
    print(text, file=sys.stderr, flush=True)


# ---- Session -----------------------------------------------------------------------------------------------------

def session_headers():
    # Taken out of the environment, so ffmpeg does not inherit it.
    token = os.environ.pop("CLAUDE_TOKEN", "").strip()
    os.environ.pop("AGENTR_SECRET_CLAUDE_TOKEN", None)
    if not token:
        raise Failure("CLAUDE_TOKEN is empty. In Agentr's run_shell: CLAUDE_TOKEN={{secret:CLAUDE_TOKEN}} sh /data/local/tmp/transcribe FILE")
    return {"Authorization": "Bearer " + token, "User-Agent": f"claude-cli/{CLAUDE_CODE} (external, cli)", "x-app": "cli"}


# ---- WebSocket ---------------------------------------------------------------------------------------------------

class WebSocket:
    def __init__(self, url, headers):
        u = urllib.parse.urlsplit(url)
        port = u.port or (443 if u.scheme == "wss" else 80)
        raw = socket.create_connection((u.hostname, port), timeout=20)
        raw.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.sock = ssl.create_default_context().wrap_socket(raw, server_hostname=u.hostname) if u.scheme == "wss" else raw
        self.buf = b""
        self.closed = False
        key = base64.b64encode(os.urandom(16)).decode()
        lines = [f"GET {u.path}?{u.query} HTTP/1.1", f"Host: {u.netloc}", "Upgrade: websocket", "Connection: Upgrade",
                 f"Sec-WebSocket-Key: {key}", "Sec-WebSocket-Version: 13"] + [f"{k}: {v}" for k, v in headers.items()]
        self.sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode())
        while b"\r\n\r\n" not in self.buf:
            part = self.sock.recv(4096)
            if not part:
                raise Retry("the service closed the connection")
            self.buf += part
        head, self.buf = self.buf.split(b"\r\n\r\n", 1)
        status = int(head.split(b" ", 2)[1])
        if status != 101:
            body = self.buf[:300].decode("utf-8", "replace").strip()
            if status == 401:
                raise Failure("Claude refused the token (401). Run the command again: Agentr puts the current one in each time")
            if status == 429 or status >= 500:
                raise Retry(f"the service answered {status}: {body}")
            raise Failure(f"the service answered {status}: {body}")

    def send(self, data, text=False):
        mask = os.urandom(4)
        n = len(data)
        head = bytes([0x80 | (1 if text else 2)])
        head += bytes([0x80 | n]) if n < 126 else bytes([0xFE]) + struct.pack(">H", n) if n < 65536 else bytes([0xFF]) + struct.pack(">Q", n)
        key = (mask * (n // 4 + 1))[:n]
        self.sock.sendall(head + mask + (int.from_bytes(data, "big") ^ int.from_bytes(key, "big")).to_bytes(n, "big"))

    def frame(self):
        """One frame from the buffer (opcode, payload), or None when it is not complete."""
        b = self.buf
        if len(b) < 2:
            return None
        n, at = b[1] & 0x7F, 2
        if n == 126:
            if len(b) < 4:
                return None
            n, at = struct.unpack(">H", b[2:4])[0], 4
        elif n == 127:
            if len(b) < 10:
                return None
            n, at = struct.unpack(">Q", b[2:10])[0], 10
        if len(b) < at + n:
            return None
        self.buf = b[at + n:]
        return b[0] & 0x0F, b[at:at + n]

    def receive(self, wait):
        """The text messages that arrive within [wait] seconds (returns as soon as there is any)."""
        out = []
        while True:
            f = self.frame()
            if f is not None:
                op, payload = f
                if op == 1:
                    out.append(payload.decode("utf-8", "replace"))
                elif op == 8:
                    self.closed = True
                    return out
                continue
            if out:
                return out
            pending = self.sock.pending() if isinstance(self.sock, ssl.SSLSocket) else 0
            if not pending and not select.select([self.sock], [], [], wait)[0]:
                return out
            part = self.sock.recv(65536)
            if not part:
                self.closed = True
                return out
            self.buf += part

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


# ---- Audio -------------------------------------------------------------------------------------------------------

def decode(path):
    p = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", path, "-vn", "-ac", "1", "-ar", str(RATE), "-f", "s16le", "-"],
                       capture_output=True)
    if not p.stdout:
        lines = p.stderr.decode("utf-8", "replace").strip().splitlines()
        raise Failure("ffmpeg could not read any audio: " + (lines[-1] if lines else "it has no audio track"))
    return p.stdout[:len(p.stdout) // 2 * 2]


def split(pcm, target_s, search_s=20):
    """Cuts [pcm] in pieces of about [target_s], each cut in the quietest half second near its place: (start, bytes)."""
    samples = array.array("h", pcm)
    if sys.byteorder == "big":
        samples.byteswap()
    step = int(RATE * FRAME_S)
    # Loudness every 50 ms, from one sample in eight: enough to find pauses.
    level = [sum(map(abs, samples[i:i + step:8])) for i in range(0, len(samples), step)]
    window = int(0.5 / FRAME_S)
    cuts, at = [0], 0
    while len(level) - at > (target_s + search_s) / FRAME_S:
        middle = at + int(target_s / FRAME_S)
        lo = max(at + window, middle - int(search_s / FRAME_S))
        hi = min(len(level) - window, middle + int(search_s / FRAME_S))
        best = min(range(lo, hi), key=lambda i: sum(level[i:i + window]))
        at = best + window // 2
        cuts.append(at)
    ends = cuts[1:] + [len(level)]
    return [(a * FRAME_S, pcm[a * step * 2:b * step * 2]) for a, b in zip(cuts, ends)]


# ---- Transcription -----------------------------------------------------------------------------------------------

def transcribe_piece(session, pcm, a, progress):
    """One piece over its own connection: [(seconds of audio sent when it ended, text)]."""
    query = urllib.parse.urlencode({
        "encoding": "linear16", "sample_rate": RATE, "channels": 1, "endpointing_ms": 300, "utterance_end_ms": 1000,
        "language": a.language, "use_conversation_engine": "true", "stt_provider": "deepgram-nova3",
    })
    ws = WebSocket(SERVICE + "?" + query, session)
    done, current, sent, closing, ended = [], "", 0, False, False
    error = None

    def handle(messages):
        nonlocal current, ended, error
        for m in messages:
            if a.debug:
                log(f"  {time.time() - began:7.2f}s sent={sent / BYTES_PER_S:6.1f}s {m[:300]}")
            try:
                msg = json.loads(m)
            except ValueError:
                continue
            kind = msg.get("type")
            # Each TranscriptText is the whole text of the open segment so far; an endpoint closes the segment.
            if kind == "TranscriptText":
                current = msg.get("data") or current
            elif kind == "TranscriptEndpoint":
                if current.strip():
                    done.append((sent / BYTES_PER_S, current.strip()))
                current = ""
                ended = closing
            elif kind in ("TranscriptError", "error"):
                error = msg.get("description") or msg.get("message") or msg.get("error_code") or "unknown error"

    began = time.time()
    try:
        ws.send(b'{"type":"KeepAlive"}', text=True)
        while sent < len(pcm) and not ws.closed and not error:
            chunk = pcm[sent:sent + CHUNK]
            ws.send(chunk)
            sent += len(chunk)
            progress(len(chunk))
            ahead = sent / BYTES_PER_S / a.speed - (time.time() - began)
            handle(ws.receive(max(0, ahead)))
            # receive() returns at the first message: keep the pace.
            ahead = sent / BYTES_PER_S / a.speed - (time.time() - began)
            if ahead > 0:
                time.sleep(ahead)
        if not ws.closed and not error:
            closing = True
            ws.send(b'{"type":"CloseStream"}', text=True)
            last = time.time()
            while not ended and not ws.closed and time.time() - last < a.tail:
                got = ws.receive(0.5)
                if got:
                    last = time.time()
                    handle(got)
    except OSError as e:
        error = error or f"connection lost: {e}"
    finally:
        ws.close()
    if current.strip():
        done.append((sent / BYTES_PER_S, current.strip()))
    if sent < len(pcm):
        raise Retry(error or "the service closed the connection early")
    if error and not done:
        raise Retry(error)
    return done


def with_retries(session, pcm, a, progress):
    for attempt in range(4):
        counted = 0

        def count(n):
            nonlocal counted
            counted += n
            progress(n)
        try:
            return transcribe_piece(session, pcm, a, count)
        except (Retry, OSError) as e:
            progress(-counted)
            if attempt == 3:
                raise Failure(str(e))
            log(f"Retrying a piece: {e}")
            time.sleep(3 * 2 ** attempt)


def clock(s):
    s = int(s)
    return f"{s // 3600}:{s // 60 % 60:02d}:{s % 60:02d}" if s >= 3600 else f"{s // 60:02d}:{s % 60:02d}"


def main():
    p = argparse.ArgumentParser(prog="transcribe", description="Audio or video to text with Agentr's Claude subscription.")
    p.add_argument("file", help="audio or video file (anything ffmpeg reads)")
    p.add_argument("-l", "--language", default="es", help="language spoken, e.g. es, en (default: es)")
    p.add_argument("-o", "--output", help="write the text to this file instead of stdout")
    p.add_argument("-t", "--timestamps", action="store_true", help="one line per piece, starting with its time")
    p.add_argument("--piece", type=float, default=60, help=argparse.SUPPRESS)
    p.add_argument("--speed", type=float, default=8, help=argparse.SUPPRESS)
    p.add_argument("--jobs", type=int, default=3, help=argparse.SUPPRESS)
    p.add_argument("--tail", type=float, default=15, help=argparse.SUPPRESS)
    p.add_argument("--debug", action="store_true", help=argparse.SUPPRESS)
    a = p.parse_args()
    if not os.path.isfile(a.file):
        raise Failure(f"no such file: {a.file}")
    began = time.time()
    session = session_headers()
    pcm = decode(a.file)
    total = len(pcm)
    pieces = split(pcm, a.piece)
    log(f"{clock(total / BYTES_PER_S)} of audio in {len(pieces)} piece(s)")
    lock, sent, shown = threading.Lock(), 0, 0

    def progress(n):
        nonlocal sent, shown
        with lock:
            sent += n
            if sent * 10 // total > shown:
                shown = sent * 10 // total
                log(f"{shown * 10} %")

    with concurrent.futures.ThreadPoolExecutor(a.jobs) as pool:
        results = list(pool.map(lambda piece: with_retries(session, piece[1], a, progress), pieces))
    if a.timestamps:
        lines = [f"[{clock(start)}] " + " ".join(t for _, t in r) for (start, _), r in zip(pieces, results) if r]
        text = "\n".join(lines)
    else:
        text = " ".join(t for r in results for _, t in r)
    log(f"Done in {time.time() - began:.0f} s")
    if not text:
        log("No speech recognised (silence, or another language: see -l)")
    if a.output:
        with open(a.output, "w", encoding="utf-8") as f:
            f.write(text + "\n")
    else:
        print(text)


if __name__ == "__main__":
    try:
        main()
    except Failure as e:
        log(f"transcribe: {e}")
        sys.exit(1)
    except KeyboardInterrupt:
        sys.exit(130)
