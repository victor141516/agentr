# Secrets: keys and passwords the agent uses without seeing them

The agent knows only a secret's name. It writes `{{secret:NAME}}`; code puts the value in when a tool runs and takes it out of everything the agent, the conversation file or the AI provider could get.

## Path of a value

1. `request_secret(name, purpose)` pauses the run (`AgentManager.askSecret`, `LiveRun.pendingSecret`). The user types the value in its own field: the chat's `SecretCard`, or the web page (only in a secure context, so never over plain HTTP). It is not a message. The user can also add it in Ajustes › Claves y contraseñas. A name that already exists is always asked for again and replaced; saving the field empty deletes the saved one, declining keeps it. The agent can delete one with `delete=true`.
2. `secrets/SecretStore` keeps it in `no_backup/secrets.bin`, encrypted with an Android Keystore key (`core/store/KeystoreFile`, shared with the credentials). No screen shows a value again.
3. The value goes in after every check and confirmation, which show the name:
   - `SecretStore.resolveArgs`, called by `AgentManager.executeTool`, for the tools in `TAKES_SECRETS`.
   - `screen_act` resolves the text it types.
   - `run_shell`: `SecretStore.forShell` turns each reference into an environment variable, quoted for its place, and `ShellJobs` sends the definitions through the shell's standard input. The value is not in the command, but a program that gets it as an argument (`curl -H …`) shows it to processes of the same user. References inside or after a here-document are refused.
4. The value comes out of:
   - Every tool result and error (`executeTool`), before it is cut, stored or boxed.
   - The shell's output as it arrives (`StreamHider`), so the log file does not hold it either.
   - What the user writes in the chat, if it is an already saved secret.
   - Every request to the AI provider: `ProviderFactory.create` wraps the provider, and the compactor's native call hides it itself.

The app can also provide secrets of its own (`SecretStore.Live`), with their value of the moment: today `CLAUDE_TOKEN`, for the transcribe program (docs/transcribe.md). They work only in `run_shell`, are listed by `list_secrets`, and their names cannot be asked for, replaced or deleted.

`SecretText` holds the pure rules and `SecretTextTest` their tests.

## What it does not cover

- **Destinations are not checked** (Víctor's decision, 21-dic-2026): an agent fooled by an injection could send `{{secret:X}}` to a wrong place without seeing it. Safe mode is the defence: the agent does not read untrusted content, and text from a box cannot bring a reference in (`SecretText.defuse`).
- **Transformed values**: only the value itself and its base64, URL and JSON forms are recognised. The instructions tell the agent not to read a secret that way; printing it as it is (`echo`) is fine and they say so, because agents refused harmless commands.
- **The user's choice**: a secret pasted in the chat is used, and a saved one is read if the user insists after a warning. The agent then tells them to rotate it and to use `request_secret` next time.
- **Images**: a value visible in a screenshot reaches the model.
- **Values shorter than 8 characters** are not looked for, since they would match ordinary text. The user is warned.
- A value pasted in the chat before it was saved stays in that conversation's file; the provider filter hides it from then on.
