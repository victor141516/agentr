# Web remote test environment

A mock of the phone side of the web remote (docs/web-remote.md) and end-to-end tests of the page, so the web can be developed and checked without installing the app.

- `server.py`: fakes the same API and WebSocket as `web/WebApi.kt` (approval, conversations, live runs, tools, task list, approvals, questions, queue, stop, suggestions, drafts, media). It serves the real page from `app/src/main/assets/web/`, so edits show on reload. Standard library only.
- `run.sh [port] [options]`: (re)starts the mock in the background and waits for it (log in `/tmp/web-mock.log`).
- `e2e.py`: headless Chromium driven over DevTools; each test gets a fresh browser profile and a re-seeded mock.
- `test.sh [e2e options]`: starts the mock and runs every test.

## Use

Inside Alpine (`cd /data/local/tmp/agentr && ./alpine '…'`):

```sh
cd /root/apps/agentr
sh tools/web-mock/test.sh                 # all tests (~3 min)
sh tools/web-mock/test.sh -k approval     # tests whose name contains "approval"
sh tools/web-mock/test.sh --shots         # also a screenshot per test, in /root/web-e2e/
```

Failures always leave a screenshot in `/root/web-e2e/FAIL-<test>.png` (real path `/data/local/tmp/agentr/rootfs/root/web-e2e/`).

To try the page by hand: `sh tools/web-mock/run.sh 8099` and open `http://127.0.0.1:8099` in the phone's browser (it approves new browsers by itself after 0.8 s; `--approve manual` to approve with `POST /mock/approve`).

## What the mock does

The message text picks the scripted reply: `herramienta` (tool call), `captura` (tool returning an image), `tareas` (task list advancing), `permiso` (approval), `pregunta` (ask_user), `error`, `largo` (long Markdown), `lento` (slow streaming, to test stop and the queue); anything else gets an echo. Each run ends with a suggested reply.

Test hooks, no session needed: `POST /mock/approve`, `/mock/reject`, `/mock/kick` (drops every session), `/mock/mode {"approve": "auto"|"manual"}`, `/mock/reset` (re-seeds and restores the mode), `GET /mock/state`.

## Keeping it honest

The mock must answer like `WebApi.kt`. When the API changes, change both, and check against the phone with `tools/web_smoke_test.py https://PHONE_IP:8443` (turn the web access on, approve on the phone).

## Environment notes

- Chromium: `apk add chromium font-noto`. It needs `LD_PRELOAD=/usr/local/lib/libsockfix.so` (Android forbids socket files; `e2e.py` sets it).
- Every `./alpine '…'` call ends its child processes: start the mock and run the tests in the same call (as `test.sh` does).
- Do not `pkill -f` a pattern contained in your own command line: it kills the shell running it. `run.sh` uses a pid file.
