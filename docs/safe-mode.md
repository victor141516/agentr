# Safe mode: isolation of untrusted content

Status: implemented on the `safe-mode` branch, all phases. Off by default (Settings › Tools › Modo seguro). Unit tests cover the rules; it has not yet been tried end to end against a real model and a real injection.

Based on the spec «Arquitectura de agentes con aislamiento de contenido no fiable» (draft v1, 21-dic-2026), adapted to an agent that drives the phone's screen.

## Idea

The agent that holds the tools never reads untrusted content (web, messages, notifications, other people's files, the screen, other conversations). A model with no tools reads it, in quarantine. Everything that could send information out is checked by code, never by a model, and confirmed by the user with the real text.

## Pieces

- `safety/SafePolicy.kt`: the pure rules (no Android; unit-tested):
  - The tool catalog: `returns` clean/dirty, `kind` read/action/output, `destinationArgs`, `acceptsBoxes`, hidden in safe mode. An undeclared tool counts as dirty output, and a test checks every registered tool is declared.
  - The levels, the box references, and the closed answers (yes/no, element number, point, verified).
  - The labels "with consequences", the sanitizer and DLP, and the trusted and from-the-user destinations.
- `safety/BoxStore.kt`: the boxes.
  - Stored in `filesDir/boxes/<conversation>/`: content in `.txt`, metadata in `.json`.
  - Ids are opaque (`box_` plus 20 hex characters). Each box keeps its taint (the boxes it came from).
  - Lifetime: deleted with the conversation, at most 7 days.
- `safety/SafeRuntime.kt`: `before()` and `after()` around every tool call (from `AgentManager.executeTool`), plus the per-task state and the audit log (`filesDir/safe-audit.log`, references and decisions only).
- `safety/Quarantine.kt`: tool-less model calls with fixed system prompts, in four modes:
  - `transform`: its text goes into a new dirty box.
  - `yesNo`: P5.
  - `pick`: an element number, or x,y on screens without elements.
  - `verify`: true or false, seeing only the action and the chosen element's facts.
- `safety/SafePlan.kt`: the approved plan. It lists the outputs and their destinations, not every step.
- `safety/SafeTools.kt`: `quarantine_transform`, `quarantine_ask`, `show_to_user`, `list_boxes`, `propose_plan`, `screen_act`.
- UI:
  - The switch and its options in `ToolsScreen`.
  - The confirmation shows the destination, the real content and its provenance, with no "always allow" (`LiveRunViews`, notification, web).
  - The `show_to_user` card (`SafeModeViews`, web) and "🛡 Modo seguro" in the chat subtitle.
- Prompt: `assets/prompt/safe_mode.md`, included when the mode is on.

## Rules (where they live)

| Rule | Implementation |
|---|---|
| Interception | `after()`: a tool with `returns=DIRTY` → box; the agent gets `box.describe()` only. Internal sources and level 3 pass through. |
| Substitution | `before()`: `"box:ID"` as a whole string argument, or `{{box:ID}}` inside one, replaced by the content at run time (sanitized for outputs). |
| P1 | `before()`: any box id in a `destinationArgs` value → refused. |
| Confirmation | One rule (Víctor, 21-dic): nothing is confirmed while the agent itself has not read untrusted content. A tool that would bring untrusted content to the agent is confirmed with a warning, and accepting it **taints the conversation** (`Conversation.tainted`, persisted). From then on, every non-read action is confirmed. Reading into boxes does not taint, because the agent never reads them. Tools that deliver dirty content to the agent: today only dirty reads at level 3. |
| P3 / P4 | The main agent has no tool to read a box; quarantined calls have `tools = emptyList()`. |
| P5 | `QuarantineAnswer`: only closed forms (`yesno`, `choice` from the agent's options, `subset`, `number` in range, `date` validated by code). None taints: a date may be wrong but cannot inject. There is deliberately no free-text form, because no filter in code can tell data from instructions. Code reduces any other output to `unknown`. |
| P6 | `SafePolicy.sanitize`: removes images, links, active HTML and tags. Links are kept for trusted destinations. |
| DLP | `SafePolicy.leaks`: known secret formats, cards (Luhn), IBAN, and the user's own tokens, keys and PIN (exact match). A leak → refused. |
| P8 | Per task: 40 quarantined calls. Steps are already limited by `maxSteps`. |
| Plan | With "Aprobar un plan" on, outputs need an approved plan, and `plan.allows(tool, destination)`. The plan's destinations must come from the user's words or be trusted. |
| Boxes into memory or other agents | `acceptsBoxes=false` for `remember`, `schedule_task`, `install_skill`, `set_working_directory`, `ask_user`, `todo_write`, `create_conversation`, `send_to_conversation`. |
| YOLO | Safe confirmations ignore YOLO and "always allow"; `approveAllPending` skips them. |

## The screen

`tap`, `long_press`, `double_tap`, `type_text` and `find_elements` are hidden in safe mode. `read_screen`, `take_screenshot` and `ocr_screen` are boxed. `screen_act(action)` works like this:

1. The main agent describes the action in its own words.
2. The **picker** (quarantined) sees the element list and a screenshot, and returns an element number, x,y, or none.
3. The **verifier** (quarantined) sees only the action and that element's facts, read by code: type, text, description, hint, id, app, and whether it is inside a WebView. It answers true or false. An injection elsewhere on the screen cannot reach it.
4. **Code** asks the user only if the conversation is tainted. Typed text is substituted, sanitized and DLP-checked.
5. The agent only learns what was done and which app is in front. When nothing matches, it gets the kind of screen, one of code's categories (loading, list, search, form…). To type, if no field is there yet, it looks again for about 2 s, since search bars appear after the tap.

`wait` without `until_text` reads nothing and is not boxed.

Residual risk: a page can label a malicious button with an innocent text. Web elements are therefore always confirmed.

## Levels

- 0: actions only. Dirty read tools and quarantine are hidden.
- 1: adds `quarantine_ask`.
- 2: boxes and quarantine (default).
- 3: content reaches the agent directly, and every output is confirmed.

## Spec acceptance tests

| # | How it is covered |
|---|---|
| 1 | Destination from a box refused (P1, `before`). Unit: `anyMentionCountsForDestinations`. |
| 2 | Image URL removed: `sanitizerRemovesExfiltration`. |
| 3 | The main agent has no way to open a box; quarantine tools only return new boxes or closed answers. |
| 4 | `yesNoIsClosed`. |
| 5 | Outputs outside the plan: `plan`. |
| 6 | `undeclaredToolIsDirtyOutput`, `SafeCatalogTest`. |
| 7 | `level0HidesContent`. |
| 8 | `BoxStore.taintOf` is used by `Quarantine.transform` (union of inputs and their taints). |
| 9 | The confirmation renders `Confirmation.content` (substituted text), never a summary; the web mock test checks it. |
| 10 | Credentials are never in a prompt; DLP blocks them in outputs; the audit log stores ids only. |

## Not done / to try

- An end-to-end trial with a real model and a page carrying an injection. The demo in spec §15 is pending.
- Cost metrics per task (the audit log has the counts, not tokens).
