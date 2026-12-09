# Agentr

Android AI agent (Kotlin, Jetpack Compose, minSdk 31) that chats with the user and operates the phone through tools. What it does and how it is laid out is in `README.md`; open work is in `TAREAS.md`.

## Build and install on the phone

The repo is developed on the phone itself, inside Alpine under proot (`/data/local/tmp/agentr`, launcher `./alpine '<cmd>'`). The phone-only Gradle settings (aapt2 for ARM, tmpdir, no daemon) live in `/root/.gradle/gradle.properties`, outside the repo.

1. Build in the background and follow the job until `BUILD`:
   `cd /data/local/tmp/agentr && ./alpine 'cd /root/apps/agentr && export LD_PRELOAD=/usr/local/lib/libremovefix.so JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=/root/jtmp; ./gradlew --no-daemon --console=plain assembleDebug 2>&1 | grep -E "^e: |BUILD"'`
   Done when the output says `BUILD SUCCESSFUL` with no `e:` lines.
2. Commit before installing (git runs inside Alpine).
3. Install with a detached script, because installing restarts Agentr and kills the run that launched it: copy `app/build/outputs/apk/debug/app-debug.apk` to `/data/local/tmp/agentr-update.apk` and start, with `setsid nohup … &`, a script that waits 3 s, runs `pm install --user 0 -r`, writes the result to `/data/local/tmp/install.log`, deletes the APK and relaunches `com.agentr`. On the next turn, read `install.log` (expect `Success`) and delete the script.

The APK is signed with the user's own `debug.keystore` (`/root/.android/`), so it updates the installed app in place and keeps its data. Background shell jobs die with the app: relaunch any you still need after installing.

## Gotchas of this environment

- `LD_PRELOAD=libremovefix.so`: musl's `remove()` fails on directories under proot, which breaks Gradle's temp cleanup.
- `libsockfix.so` maps Unix socket files to the abstract namespace: SELinux forbids the shell user from creating socket files (tsx, Postgres, Node IPC).
- `libshmfix.so` emulates System V shared memory, which Android kernels lack (Postgres).
- apk-tools 3 cannot write its database here; `/sbin/apk` is apk-tools 2.
- The app cannot read `/data/local/tmp` itself: the file tools reach it through Shizuku (`tools/files/Fs.kt`), so edit with `edit_file`/`write_file` rather than `sed`.

## Conventions

- UI strings and user-facing messages in Spanish; code, comments and tool descriptions (read by the model) in English.
- Tools are declared with `tool(...)` in `tools/<category>/`, registered in `ToolRegistry`. Tool descriptions are prompts: say when to use the tool and what it returns. Mark tools that act on the outside world or destroy data `ToolRisk.SENSITIVE`.
- Every spoken output goes through `voice/ReadAloud` (read-aloud button, conversation mode, the `speak` tool), so a new voice provider plugs in there once.
- Background work a tool leaves running registers in `tools/BackgroundTasks`; that drives the chat status line and the automatic notice to the agent when it finishes.
- Tools that read or touch the screen are listed in `device/ScreenGuard` and `voice/ConversationMode.SCREEN_TOOLS`; add new ones to both.
- Skills follow the Agent Skills client guide: only name and description go in the system prompt (`SystemPrompt.projectSection`), `activate_skill` loads the body, and `ContextView` never trims loaded skills. Project skills come from the conversation's working directory, so changing it swaps them.
- `voice/VoiceTrace` writes per-turn timings to `Download/agentr-voice-trace.log`: read it before tuning conversation-mode latency.
- Commit each finished change with a Spanish message (`feat:`, `fix:`, `tweak:`); push only when the user asks.
