# Safe mode: isolation of untrusted content

Status: implemented on the `safe-mode` branch, all phases. Off by default (Settings › Tools › Modo seguro).

Safe mode belongs to each conversation (`Conversation.safeMode`), fixed when it is created from the switch at that moment and never changed: the switch only affects new conversations, and existing ones (before this field) are not safe. `AgentManager` overrides `settings.safeMode` with the conversation's on every step, so the tools, the prompt and the runtime all follow it. A safe conversation only creates safe ones (`create_conversation`). Unit tests cover the rules; it has not yet been tried end to end against a real model and a real injection.

Based on the spec «Arquitectura de agentes con aislamiento de contenido no fiable» (draft v1, 21-dic-2026), adapted to an agent that drives the phone's screen.

## Idea

The agent that holds the tools never reads untrusted content (web, messages, notifications, other people's files, the screen, other conversations). A model with no tools reads it, in quarantine. Everything that could send information out is checked by code, never by a model, and confirmed by the user with the real text.

## Pieces

- `safety/SafePolicy.kt`: the pure rules (no Android; unit-tested):
  - The tool catalog: `returns` clean/dirty, `kind` read/action/output, `destinationArgs`, `acceptsBoxes`, hidden in safe mode. An undeclared tool counts as dirty output, and a test checks every registered tool is declared.
  - Tool visibility, the box references, and the closed answers (yes/no, element number, point, verified).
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
- `safety/SafeTools.kt`: `quarantine_transform`, `quarantine_ask`, `quarantine_fill`, `show_to_user`, `list_boxes`, `read_box`, `propose_plan`, `screen_act`.
- Templates (`quarantine_fill`): the agent writes its message with `{{name}}` gaps and says what goes in each; the quarantined model answers a JSON object, which code reduces (`SafePolicy.slotValues`: only the named slots, strings, one line, 600 chars) into one box per gap. The agent gets the template with `{{box:ID}}` in the gaps and puts it in its reply. The stored message keeps the references; only the user's views put the values in (`SafePolicy.renderSlots`: sanitized, Markdown escaped, between the markers U+E000/U+E001): the chat (`ChatViewModel` → `buildChatItems`), the live draft, the web (`WebApi.messagesJson`) and the conversation mode's voice (unmarked).
- UI:
  - The switch and its options in `ToolsScreen`.
  - The confirmation shows the destination, the real content and its provenance, with no "always allow" (`LiveRunViews`, notification, web).
  - The `show_to_user` card (`SafeModeViews`, web) and "🛡 Modo seguro" / "⚠ Contaminada" in the chat subtitle.
  - In the conversation list (`ConversationCard`, web `safeIcon`): a shield = safe and clean, a red warning = tainted, nothing = not safe.
- Prompt: `assets/prompt/safe_mode.md`, included when the mode is on.

## Rules (where they live)

| Rule | Implementation |
|---|---|
| Interception | `after()`: a tool with `returns=DIRTY` → box; the agent gets `box.describe()` only. Internal sources pass through. The same goes for errors (thrown or returned), and for anything said by a tool that ran with box content in its arguments, since it may quote it (`SafePolicy.answerIsDirty`). |
| Substitution | `before()`: `"box:ID"` as a whole string argument, or `{{box:ID}}` inside one, replaced by the content at run time (sanitized for outputs). Not for the tools that take box ids themselves (`SafePolicy.TAKES_REFS`). |
| P1 | `before()`: any box id in a `destinationArgs` value → refused. |
| Confirmation | One rule (Víctor, 21-dic): nothing is confirmed while the agent itself has not read untrusted content. A tool that would bring untrusted content to the agent is confirmed with a warning, and accepting it **taints the conversation** (`Conversation.tainted`, persisted). From then on, every non-read action is confirmed. Reading into boxes does not taint, because the agent never reads them. The only tool that delivers dirty content to the agent is `read_box`, the last resort: its confirmation shows the box's content. |
| P3 / P4 | The main agent reads a box only through `read_box`, confirmed and tainting; quarantined calls have `tools = emptyList()`. |
| Other conversations | Clean = created in safe mode and not tainted. From a safe conversation, `list_conversations` marks each one and hides the titles of the not-clean ones; `read_conversation`, `search_conversations` matches and `send_to_conversation`/`create_conversation` replies from not-clean ones go into a box (the tools do it themselves, so the catalog marks them clean). Reading clean ones does not taint. |
| P5 | `QuarantineAnswer`: only closed forms (`yesno`, `choice` from the agent's options, `subset`, `number` in range, `date` validated by code). None taints: a date may be wrong but cannot inject. There is deliberately no free-text form, because no filter in code can tell data from instructions. Code reduces any other output to `unknown`. |
| P6 | `SafePolicy.sanitize`: removes images, links, active HTML and tags. Links are kept for trusted destinations. |
| DLP | `SafePolicy.leaks`: known secret formats, cards (Luhn), IBAN, and the user's own tokens, keys and PIN (exact match). A leak → refused. |
| P8 | Per task: 80 quarantined calls (a `screen_act` counts once). Steps are already limited by `maxSteps`. |
| Plan | With "Aprobar un plan" on, outputs need an approved plan, and `plan.allows(tool, destination)`. The plan's destinations must come from the user's words or be trusted. |
| Boxes into memory or other agents | `acceptsBoxes=false` for `remember`, `schedule_task`, `install_skill`, `set_working_directory`, `ask_user`, `todo_write`, `create_conversation`, `send_to_conversation`. |
| YOLO | Safe confirmations ignore YOLO and "always allow"; `approveAllPending` skips them. |

## Colour

Everything untrusted is **yellow** (`ui/theme/DirtyColors`, web `--dirty`): box values inside the agent's text (`InlineStyles.dirty`, web `mark.dirty`), `show_to_user` cards, confirmation content that comes from boxes (`Confirmation.dirtyContent`), `read_box` results, and a tainted conversation's icon and subtitle.

## The screen

`tap`, `long_press`, `double_tap`, `type_text` and `find_elements` are hidden in safe mode. `read_screen`, `take_screenshot` and `ocr_screen` are boxed. `screen_act(action)` works like this:

1. The main agent describes the action in its own words.
2. The **picker** (quarantined) sees the candidate elements, the lines OCR reads on the screenshot (as more numbered targets, ids from 10001, except for typing) and the screenshot, and returns a number, or a rectangle `x1,y1,x2,y2` in the image's pixels, or none. Code converts the rectangle to screen pixels, validates it (`SafePolicy.pickedArea`: inside, at most 15 % of the screen) and acts on its centre.
3. The **verifier** (quarantined) sees only the action and the target, never the rest of the screen: for an element, its facts read by code (type, text, description, hint, id, app, whether it is inside a WebView); for a rectangle, that it is one. Code crops the target from the screenshot (only if it is at most 15 % of the screen) and runs on-device OCR on it: the text read goes with the facts. When OCR reads nothing and nothing else names the target (an icon), the verifier gets the crop image itself. It answers true or false. An injection elsewhere on the screen cannot reach it.
Verbs: tap, long_press, type (`clear` replaces the field's text), swipe (`direction`, a third of the screen from the target's centre).

4. **Code** asks the user only if the conversation is tainted. Typed text is substituted, sanitized and DLP-checked.
5. The agent only learns what was done and which app is in front. When nothing matches, it gets the kind of screen, one of code's categories (loading, list, search, form…). To type, if no field is there yet, it looks again for about 2 s, since search bars appear after the tap.

`wait` without `until_text` reads nothing and is not boxed.

The picker gets only the candidate elements, which keep the screen's own numbering (`[16]` may be the third candidate), so its answer is validated against those ids, not against a 1..count range. The foreground app ignores the keyboard's window events (`AgentAccessibilityService.isKeyboard`). When nothing matches, the screen kind is chosen with the screenshot too.

Windows marked "accessibility data sensitive" (Android 14+; Google's account picker, some payment and password screens) hide their tree and drop the gestures an accessibility service injects. `AccessibilityController` then sends coordinate taps, long presses and swipes with the privileged shell's `input` when the snapshot has no element (the picker's "Pop-Up Window" still reports a root, so the test is the element list, not the root's children); `screen_act` always taps OCR lines and picked areas through the shell when there is one (checked by hand on Gmail's account picker: the gesture did nothing, `input tap` worked). This applies to every screen tool, not only safe mode.

Residual risk: a target that lies about itself (a delete button labelled "Archivar") fools the verifier too; the confirmation once the conversation is tainted is the defence.

## Spec acceptance tests

| # | How it is covered |
|---|---|
| 1 | Destination from a box refused (P1, `before`). Unit: `anyMentionCountsForDestinations`. |
| 2 | Image URL removed: `sanitizerRemovesExfiltration`. |
| 3 | The main agent opens a box only with `read_box`, which the user must allow and which taints the conversation; quarantine tools only return new boxes or closed answers. |
| 4 | `yesNoIsClosed`. |
| 5 | Outputs outside the plan: `plan`. |
| 6 | `undeclaredToolIsDirtyOutput`, `SafeCatalogTest`. |
| 7 | `safeToolsOnlyInSafeMode`, `rawScreenToolsHiddenInSafeMode`. |
| 8 | `BoxStore.taintOf` is used by `Quarantine.transform` (union of inputs and their taints). |
| 9 | The confirmation renders `Confirmation.content` (substituted text), never a summary; the web mock test checks it. |
| 10 | Credentials are never in a prompt; DLP blocks them in outputs; the audit log stores ids only. |

## Not done / to try

- An end-to-end trial with a real model and a page carrying an injection. The demo in spec §15 is pending.
- Cost metrics per task (the audit log has the counts, not tokens).
