# Agentr

Android AI agent (Kotlin, Jetpack Compose, minSdk 31) that chats with the user and operates the phone through tools. What it does and how it is laid out is in `README.md`; open work is in `TAREAS.md`.

## Build and install on the phone

The repo is developed on the phone itself, inside Alpine under proot (`/data/local/tmp/agentr`, launcher `./alpine '<cmd>'`). The phone-only Gradle settings (aapt2 for ARM, tmpdir, no daemon) live in `/root/.gradle/gradle.properties`, outside the repo.

When the user asks for changes, build and install the **debug** variant (`assembleDebug`, ~1 min, ~88 MB): it is for iterating. Build the **release** variant (`assembleRelease`, ~4 min, ~6 MB, R8-shrunk) only when the user asks for release or an optimized build; its APK is `app/build/outputs/apk/release/app-release.apk`. Both are signed with the same key, so either installs over the other.

1. Build in the background and follow the job until `BUILD` (swap the task for release):
   `cd /data/local/tmp/agentr && ./alpine 'cd /root/apps/agentr && export LD_PRELOAD=/usr/local/lib/libremovefix.so JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=/root/jtmp; ./gradlew --no-daemon --console=plain assembleDebug 2>&1 | grep -E "^e: |BUILD"'`
   Done when the output says `BUILD SUCCESSFUL` with no `e:` lines. If Agentr restarts meanwhile the job is lost, but Gradle may have finished: check the APK's timestamp.
2. Commit before installing (git runs inside Alpine).
3. Install with a detached script, because installing restarts Agentr and kills the run that launched it: copy the APK to `/data/local/tmp/agentr-update.apk` and start, with `setsid nohup … &`, a script that waits 3 s, runs `pm install --user 0 -r`, writes the result to `/data/local/tmp/install.log`, deletes the APK and relaunches `com.agentr`. On the next turn, read `install.log` (expect `Success`) and delete the script.

The APK is signed with the user's own `debug.keystore` (`/root/.android/`), so it updates the installed app in place and keeps its data. Background shell jobs die with the app: relaunch any you still need after installing.

The release stays small because of choices in `app/build.gradle.kts` and the version catalog; keep them when adding dependencies: only `arm64-v8a`, library strings limited to `es`/`en`, licences and metadata excluded from `META-INF`, and ML Kit OCR unbundled (`play-services-mlkit-text-recognition`, model downloaded by Play services). Before adding a heavy library, check the release APK size with `unzip -l`.

## Gotchas of this environment

- `LD_PRELOAD=libremovefix.so`: musl's `remove()` fails on directories under proot, which breaks Gradle's temp cleanup.
- `libsockfix.so` maps Unix socket files to the abstract namespace: SELinux forbids the shell user from creating socket files (tsx, Postgres, Node IPC).
- `libshmfix.so` emulates System V shared memory, which Android kernels lack (Postgres).
- Android denies hard links to apps and the shell. The launcher uses `proot-fast -l`, which emulates them with hidden symlinks (`.l2s.*`): move folders that contain them from inside Alpine, since moving them from outside breaks them. `./alpine-old` is the previous launcher, without hard links.
- `/sbin/apk` is apk-tools 2, from when apk-tools 3 could not write its database here (it needs hard links; version 3 works with `proot-fast`).
- The app cannot read `/data/local/tmp` itself: the file tools reach it through Shizuku (`tools/files/Fs.kt`), so edit with `edit_file`/`write_file` rather than `sed`.

## Conventions

- UI strings and user-facing messages in Spanish; code, comments and tool descriptions (read by the model) in English.
- The agent's instructions are text, not code: `app/src/main/assets/prompt/system.md` is the outline and the other `.md` files there are its fixed texts (Mustache, rendered by the JMustache library without HTML escaping: values, `>` includes, `#`/`^` blocks, `!` comments). `agent/SystemPrompt` only computes the values and `agent/PromptTemplates` renders them; a copy in the app's private `files/prompt/` overrides a file (edited in Ajustes › Instrucciones del agente), and an edited copy that fails to render falls back to the defaults. Put each block and include tag on its own line (standard Mustache drops that line; an included file always ends in one line break). Edit the assets to change the defaults; never put braces in a `{{! }}` comment, it ends at the first `}}`.
- Tools are declared with `tool(...)` in `tools/<category>/`, registered in `ToolRegistry`. Tool descriptions are prompts: say when to use the tool and what it returns. Mark tools that act on the outside world or destroy data `ToolRisk.SENSITIVE`.
- The user's secrets (`secrets/`, `docs/secrets.md`) are used by name, `{{secret:NAME}}`. A tool that may take one goes in `SecretStore.TAKES_SECRETS`; every request to an AI provider goes through `ProviderFactory.create`, which hides their values. In the prompt files write literal double braces as `{{open}}name}}`.
- Every microphone use goes through `voice/VoiceInput` (one session at a time: the chat's dictation, or the conversation mode's always-on listening that emits finished phrases); nothing else creates a `CloudDictation`. `ConversationMode` handles each phrase by one rule on its phase: idle → send, speaking → stop the voice and send, thinking → queue for after the current step. With a `TalkHold` (the agent's `let_user_talk`, offered only in this mode) the phrases are joined first and the whole message goes through that rule. `hang_up`, also only in this mode, ends it once the turn has been read, unless the user speaks first.
- During the conversation mode the phone stays in call mode and the microphone open from start to end (`AudioRoute.enterCall`, `VoiceInput.keepMicOpen`), and every sound (voice, beep, `AmbientMusic`) is call audio: reopening or switching any of them silences a Bluetooth headset for a moment.
- The audio device (microphone, and the voice in the conversation mode) comes from `voice/AudioDevices`, which remembers per device whether the user wants it; the rules are in `DeviceMemory` (unit-tested). Do not decide a route from `AudioManager.communicationDevice`: it answers the earpiece while a Bluetooth link opens.
- Every spoken output goes through `voice/ReadAloud` (read-aloud button, conversation mode, the `speak` tool), so a new voice provider plugs in there once.
- Background work a tool leaves running registers in `tools/BackgroundTasks`; that drives the chat status line and the automatic notice to the agent when it finishes.
- Tools that read or touch the screen are listed in `device/ScreenGuard` (wakes and unlocks the phone before them) and `voice/ConversationMode.SCREEN_TOOLS` (moves the assistant overlay aside); add new ones to both.
- Each conversation has its own virtual screen (`device/VirtualScreen`, keyed by conversation id): a display created by `assets/vdisp.dex` (source in `tools/vdisplay/VDisp.java`, rebuild with javac + d8 when it changes) run through Shizuku; screen tools take `screen='virtual'` and then use `VirtualScreenController` (input with `input -d`, screenshots with `screencap -d <SurfaceFlinger id>`), never waking or unlocking the phone; it freezes while the phone's screen is off (same power group), so its tools fail with an explanation then and the agent uses keep_screen_on for long work. A new screen tool must accept that argument too (`screenParam()` in `ScreenTools`).
- The hands-free conversation mode (`voice/ConversationMode`) has three entry points: the chat's headset button, `ui/voice/AssistantActivity` (the assistant gesture and a tap on the floating bubble) and `car/CarAssistantService` (Android Auto, as a media app). While Agentr is in the foreground the mode belongs to its chat: `ConversationModeFocus` in `AppNavigation` opens it and stops the mode when the user leaves it.
- The floating bubble (`device/overlay`) and its callout are two separate windows: the bubble keeps a fixed size and is placed on its own (draggable, docks to the nearest side edge and remembers the spot); the callout is placed beside it, towards the screen centre, so a long text never resizes or moves the bubble. The callout is off by default (`overlayMessages`); then a tap on the bubble while the agent waits for an answer opens the app. It shows whole messages only, never streamed text, and fades without animating its size.
- Skills follow the Agent Skills client guide: only name and description go in the system prompt (`SystemPrompt.projectSection`), `activate_skill` loads the body, and `ContextView` never trims loaded skills. Project skills come from the conversation's working directory, so changing it swaps them.
- Skills that ship with the app are in `app/src/main/assets/skills/<name>/SKILL.md`; `skills/BundledSkills` copies them to the global ones on start, and never over a copy the user edited or deleted. `linux-env` sets up Alpine on any phone: after changing its script, run it from scratch.
- `voice/VoiceTrace` writes per-turn timings to `Download/agentr-voice-trace.log`: read it before tuning conversation-mode latency.
- Conversations inside a chat are cards that open them (`ui/chat/ConversationLinkViews`): `tools/history/ConversationLinks` reads them from the stored calls, so it depends on the text of `ToolContext.headline`; change both together. The user's search boxes (home, web) use `core/ConversationSearch`: titles, folder names and what was said, never tool calls.
- The web remote (`web/`, page in `assets/web/`, design in `docs/web-remote.md`) has a mock of its API and end-to-end browser tests in `tools/web-mock/` (see its README): change the page and the mock together, and run `sh tools/web-mock/test.sh` before installing.
- Commit each finished change with a Spanish message (`feat:`, `fix:`, `tweak:`); push only when the user asks.
