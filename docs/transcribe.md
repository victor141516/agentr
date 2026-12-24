# transcribe: audio or video to text from the command line

    CLAUDE_TOKEN={{secret:CLAUDE_TOKEN}} sh /data/local/tmp/transcribe FILE [-l es] [-o out.txt] [-t]

For Agentr's agents, in `run_shell`: it transcribes with Claude Code's dictation service and the Claude account signed in to Agentr. The text goes to stdout, the progress and errors to stderr.

## Pieces

- `CLAUDE_TOKEN` is a secret the app provides (`SecretStore.Live`, declared in `AppGraph`): the account's access token, renewed when it is close to expiry, never the refresh token. It is not stored with the user's secrets, works only in `run_shell`, and is hidden in results like the others (docs/secrets.md). Agentr stays the only one that renews the session.
- `tools/transcribe/transcribe.sh`: the launcher into Alpine. `/data/local/tmp/transcribe` is a copy: after changing it, copy it again.
- `tools/transcribe/transcribe.py`, run straight from the repository: ffmpeg decodes any audio or video to 16 kHz mono; it is cut at pauses into pieces of about a minute, sent over several connections at once, faster than real time. Same WebSocket protocol as `voice/CloudDictation`: change both together.

Audio is sent at 8 times its speed per connection, three connections at once. Measured on a 13-minute call (24-dic-2026): 79 s at 4x, 45 s at 8x, 35 s at 16x; 4x and 8x gave the same text and 16x the same number of words.

## Limits

- While the program runs, other processes of the ADB shell (apps granted Shizuku) could read the token from its environment.
- The service is made for dictation and is not a documented API: it may change or limit long use.
- It does not tell speakers apart. For a call recorded in several tracks, transcribe each one with `-t`.
