# transcribe: audio or video to text from the command line

`sh /data/local/tmp/transcribe FILE [-l es] [-o out.txt] [-t]` transcribes with Claude Code's dictation service and the Claude account signed in to Agentr. For the agents on this phone: it needs the ADB shell (Shizuku) or root, and the Alpine environment. The text goes to stdout, the progress and errors to stderr.

## Pieces

- `device/ShellBridge.kt`: a content provider that answers only the ADB shell and root. `content://com.agentr.shell/claude-voice` gives the service's address and headers with the current access token, never the refresh token; `?refresh=1` renews it first. The app keeps the only copy of the credential and is the only one that renews it. The token is hidden in tool results and in requests to the AI provider (`SecretStore.alsoHide`).
- `tools/transcribe/transcribe.sh`: the launcher. It reads the session outside Alpine (Android's `content` does not run under proot), pipes it to the program and retries once with a renewed one if Claude refuses it (exit code 75).
- `tools/transcribe/transcribe.py`: ffmpeg decodes any audio or video to 16 kHz mono; it is cut at pauses into pieces of about a minute, sent over several connections at once, faster than real time. Same WebSocket protocol as `voice/CloudDictation`: change both together.

The launcher in `/data/local/tmp/transcribe` is a copy: after changing `transcribe.sh`, copy it again. The Python program runs straight from the repository.

## Limits

- Every app the user has granted Shizuku runs as the ADB shell, so it could ask the bridge for the token too.
- The service is made for dictation and is not a documented API: it may change or limit long use.
- It does not tell speakers apart. For a call recorded in several tracks, transcribe each one with `-t`.
