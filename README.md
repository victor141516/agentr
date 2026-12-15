<p align="center">
  <img src="assets/agentr-icon.svg" alt="Agentr icon" width="128" height="128">
</p>

<h1 align="center">Agentr</h1>

<p align="center">
  <strong>An AI agent that lives on your Android phone.</strong>
</p>

<p align="center">
  Ask in words or by voice, and it taps, types and runs things for you.
</p>

## Your Phone, Hands Free

Assistants answer questions. Agentr uses the phone: it opens apps, reads the screen, sends the message, sets the alarm, and tells you when it is done.

## Features

- 🤖 Real control. Reads the screen, taps, types and swipes in any app, through the accessibility service or Shizuku.
- 🧰 83 tools. Calls, SMS, WhatsApp, files, calendar, alarms, notifications, web, shell and more.
- 🔑 Your own accounts. Claude, ChatGPT or Gemini subscriptions, or API keys. Tokens stay encrypted on the phone.
- 🎙️ Conversation mode. Talk to it hands free; it answers aloud as it writes, and stops when you talk over it.
- 🫧 Floating bubble. Follow what it does over other apps, and reply by voice from there.
- 🖥️ Web remote. Use it from any browser on your network; the phone does all the work.
- ⏰ Routines. Scheduled tasks that run on their own, even with the phone locked.
- 🧠 Memory, task lists and suggested replies, so long jobs stay on track.

## How It Looks

![The web remote: conversations on the left, a chat with tool calls and a screenshot](assets/web-remote.png)

## Web Remote

Tap the computer icon on the home screen and open the address it shows (`https://PHONE_IP:8443`, or `http://…:8080` without microphone). Approve the browser on the phone. Chats, voice and settings work from the browser, but every request, model call and transcription stays on the phone. It turns itself off 15 seconds after the last browser leaves. Design: [docs/web-remote.md](docs/web-remote.md).

## Build

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug for iterating; `assembleRelease` for the small R8-shrunk APK. Both are signed with the same key, so either installs over the other.

## Testing

- **Agent and accounts:** `python tools/mock_server.py --port 8787`, then in the app Settings › Advanced › Mock server = `http://10.0.2.2:8787`. It fakes the OpenAI, Anthropic and Codex APIs, OAuth and dictation, and chat commands like `/tool device_info {}`, `/long` or `/error 429` script the replies.
- **Web remote:** `sh tools/web-mock/test.sh` runs end-to-end browser tests against a mock of the phone. See [tools/web-mock/README.md](tools/web-mock/README.md).

## Structure

```
app/src/main/java/com/agentr/
  agent/    agent loop, prompt, notifications, routines, suggestions
  auth/     OAuth (Codex, Claude, Google), API keys, encrypted store
  llm/      OpenAI, Anthropic and Gemini providers, model catalog
  tools/    tools by category + registry
  device/   accessibility, screen control, Shizuku/root, virtual screen, overlay
  voice/    microphone, dictation, read-aloud, conversation mode
  web/      web remote server, API and voice
  core/     models, settings, storage
  ui/       Compose screens
```

## Note

Signing in with a subscription reuses the official OAuth clients of Codex CLI, Claude Code and Gemini CLI. Providers may restrict that use, and Google says it can suspend accounts that use Gemini CLI access from third-party software. An API key is the safe route.
