# Agentr

AI agent for Android (OpenClaw style) that chats with you and operates the phone for you. Material You, Jetpack Compose, minSdk 31.

## What it does

- **Multiple conversations** in parallel: each one can answer with text and take actions; the agent keeps working in the background (foreground service) while it operates other apps.
- **83 tools** grouped by category (turned on/off in Settings › Tools):
  - **Screen control**: `read_screen` (accessibility tree with ids), `take_screenshot` (with numbered *set-of-marks* boxes), `ocr_screen` (ML Kit), `tap`/`long_press`/`double_tap`, `type_text`, `swipe`, `scroll`, `press_key`, `wait`, `find_elements`. Works with the accessibility service or with Shizuku/root (`uiautomator`, `input`, `screencap`).
  - **Apps and intents**: list/open apps, `start_intent`, `open_url`, settings pages, share, uninstall.
  - **Communication**: calls, SMS (send/read), contacts, call log, email, WhatsApp.
  - **Files**: list, read (images too), write, move, copy, delete, search.
  - **System**: device info, volume, ringer mode, Do Not Disturb, flashlight, brightness, clipboard, location, vibration.
  - **Productivity**: alarms, timers, calendar, **scheduled routines** (the agent can create them).
  - **Notifications**: show its own (`notify`), read, dismiss, open, **reply** (RemoteInput) and press actions.
  - **Media**: playback control, now playing, text to speech, recent photos, view images.
  - **Web**: `fetch_url`, `web_search`, `download_file`. **Shell** (Shizuku/root). Persistent **memory**.
  - **Interaction**: `ask_user` asks a question with 2–8 options shown as buttons in the chat, in the floating bubble and (up to 3) in the notification; optionally it accepts another typed or dictated answer. The agent waits with no time limit until you answer. `todo_write` keeps a task list for multi-step work: shown above the message box (current task, spinner and a thin progress bar; tap to see every item) and sent back to the model at the end of every request.
  - **Conversations**: `list_conversations`, `search_conversations` (case and accent insensitive, with snippets), `read_conversation` (paginated transcript, with or without tools), `rename_conversation` and `delete_conversation` (asks for confirmation).
- **Automatic context compaction**: using each response's `inputTokens` and the model's window (catalog, or 200k Claude / 400k GPT-5 / 128k by default), once the threshold is exceeded (75 % by default) it first shortens old tool results (all but those of the last 3 steps) and, if that is not enough, summarizes everything before the last user message (Codex native compaction when available; otherwise a structured summary by the same model). If the API answers "context exceeded", it compacts as an emergency and retries once. The chat shows an expandable "Context summarized" divider and the full history; "Compact now" menu and settings in Settings › Model.
- **Efficient strategy**: the system prompt favours direct tools → intents/deep links → accessibility tree → screenshots/OCR only when needed.
- **Confirmations** for sensitive actions (calling, SMS, deleting, shell…), also from the notification; "Always allow" per tool. **YOLO mode** (Settings › Tools): the agent never asks for permission, neither in the app nor in its replies, and accepts the system confirmation dialogs for what you asked.
- **Floating bubble** over other apps: while the agent works, a callout shows each step (it hides by itself after a few seconds), with a stop button and inline approvals. It stays visible when done: tap it to dictate by voice and send the message to the same conversation (if the agent is still working, it is queued). Drag it to move it or drop it on ✕ to hide it. Uses the accessibility service or, if that is off, the "Display over other apps" permission. Notification when it finishes if you are in another app.
- **Digital assistant**: Agentr appears in Android Settings › Default apps › "Digital assistant app" (shortcut in Settings › Phone control). When invoked (long-press the power button if the phone assigns it to the assistant, swipe from a bottom corner, or the assistant button) a panel opens over the app you are in and starts listening; with the keyboard icon you can type or correct the text. Each request creates a new conversation and the bubble shows the progress.
- **Hands-free conversation mode**: from the chat's headset button, the assistant gesture, the floating bubble or Android Auto. It listens continuously, sends each finished phrase, and reads the reply aloud while it is being written, sentence by sentence (including the sentence that comes with tool calls). Talking over it stops the voice; phrases said while the agent works are queued into a single message.
- **Input**: attached images, voice dictation, sharing text/images to Agentr, Quick Settings tile, `agentr://new`.
- **Dictation engine** (Settings › Personalization › Voice dictation), for the chat microphone and the bubble: Android speech recognition; **Claude** (Claude Code's `voice_stream` WebSocket with the Nova 3 conversational engine and the Claude account: the text appears word by word while you speak; if the server does not accept it, the classic flow is used); **ChatGPT (Codex)** (`/backend-api/transcribe` with the ChatGPT account: the recording is cut at each pause and each phrase is transcribed while you keep talking); or **Gemini** (each phrase is sent as audio to `gemini-2.5-flash`, with the Google account or an API key; like Codex, phrase by phrase at each pause). In the chat, with Claude or ChatGPT the text is written straight into the message box and the recording continues through pauses: ⏹ stops it and leaves the text for review, Send stops it and sends the message, ✕ cancels it. In the bubble it is shown in the voice panel and sent with "Send".

## Authentication

| Method | How |
|---|---|
| ChatGPT account (Codex) | OAuth PKCE with a local server on `localhost:1455` (returns to the app by itself), device code, or importing `~/.codex/auth.json`. Uses `chatgpt.com/backend-api/codex/responses`. |
| Claude account (Claude Code) | OAuth PKCE by pasting the `code#state`, or a token from `claude setup-token`. Requests use the Claude Code identity. |
| Google account (Gemini · Google One) | Gemini CLI login: OAuth PKCE with a local server on `127.0.0.1:<port>/oauth2callback`, Gemini Code Assist onboarding (`cloudcode-pa.googleapis.com/v1internal`, Google AI Pro/Ultra plan) and Gemini 2.5/3.x models. **Google forbids this for third-party software and may suspend the account**: the app shows the warning and requires accepting it before starting. |
| Gemini API key | Gemini Developer API (`generativelanguage.googleapis.com`), the allowed route; the model list is downloaded from the API. |
| OpenAI / Anthropic API key | Official Responses API / Messages API (with a configurable base URL for compatible proxies). |

Tokens are encrypted with an AES-GCM key from the Android Keystore and refreshed automatically. Subscription sign-ins reuse the official OAuth clients of Codex CLI and Claude Code; the provider may restrict that use.

Settings let you choose the model (list downloaded from the provider or a custom id), reasoning level, maximum steps, output tokens, tools, control mode, vision, memory, custom instructions, routines, theme (dynamic colour, pure black) and endpoints.

## Build

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Testing without real accounts: mock server

`tools/mock_server.py` emulates the Responses API (OpenAI and Codex), Anthropic's Messages API, the model lists, the OAuth flows (Codex PKCE + loopback, device code, Claude with pasted code) and dictation (Claude's `voice_stream` WebSocket, which returns one word per half second of audio, and Codex's `/backend-api/transcribe`, which answers with the duration of the received WAV). It validates the history format (every tool call with its result, Claude Code identity on OAuth, `instructions` and `store:false` on Codex) and saves the last request in `tools/mock_logs/`.

```bash
python tools/mock_server.py --port 8787
```

In the app: Settings › Advanced › Mock server = `http://10.0.2.2:8787` (emulator). Then sign in with any method and type in the chat:

- `/tool NAME {json}` — runs a tool and summarizes the result (e.g. `/tool device_info {}`).
- `/tools [{"name":"launch_app","args":{"app":"Settings"}},{"name":"tap","args":{"text":"Network"}}]` — several tools in sequence.
- `/parallel [...]` — several in the same turn. `/think topic` — streamed reasoning. `/long` — long Markdown. `/error 429|500|401` — errors to test retries and token refresh.
- `/fill N` — the mock reports N input tokens, so the next message triggers compaction (`/fill 250000` with Codex, `/fill 190000` with Claude). `/overflow` — answers "context exceeded" until the history starts with a summary (tests emergency compaction). A message containing `sin-nativa` makes Codex native compaction fail to test the generic summary. After a summary is generated, the mock rejects the next request unless it starts with it.

Quick permissions on the emulator:

```bash
adb shell settings put secure enabled_accessibility_services com.agentr/com.agentr.device.AgentAccessibilityService
adb shell settings put secure accessibility_enabled 1
adb shell cmd notification allow_listener com.agentr/com.agentr.device.AgentNotificationListener
adb shell appops set com.agentr MANAGE_EXTERNAL_STORAGE allow
```

## Structure

```
app/src/main/java/com/agentr/
  agent/    agent loop, foreground service, notifications, routines (WorkManager), system prompt
  auth/     Codex/Claude OAuth, API keys, encrypted store
  llm/      OpenAI Responses and Anthropic Messages providers (SSE), model catalog, endpoints
  tools/    tools by category + registry
  device/   accessibility service, screen controllers, Shizuku/root, OCR, notification listener
  voice/    microphone (VoiceInput), dictation engines, read-aloud, conversation mode
  core/     models, settings, repositories (conversations, memory, routines)
  ui/       Compose: home, chat, settings, onboarding, theme
tools/mock_server.py  mock server for testing
```
