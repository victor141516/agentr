package com.agentr.safety

/**
 * Safe mode (docs/safe-mode.md): the pure rules, with no Android in them so they can be unit-tested. The agent that
 * holds the tools never reads untrusted content; that content lives in "boxes" the agent only knows by reference; a
 * quarantined model with no tools reads them; and every action that could send information out is checked here, in
 * code, never by asking a model.
 */
object SafePolicy {

    // ---- Tool classification -----------------------------------------------------------------------------------

    /** Whether a tool's result may carry untrusted content. */
    enum class Returns { CLEAN, DIRTY }

    /** READ: only reads. ACTION: changes things on the phone. OUTPUT: sends information out of the system. */
    enum class Kind { READ, ACTION, OUTPUT }

    data class Safety(
        val returns: Returns,
        val kind: Kind,
        /** Arguments that decide where an action goes: they can never come from a box. */
        val destinationArgs: List<String> = emptyList(),
        /** False for tools whose arguments must never carry box content (memory, other agents, skills…). */
        val acceptsBoxes: Boolean = true,
        /** Hidden from the model in safe mode: replaced by safer tools (screen_act…). */
        val hiddenInSafeMode: Boolean = false,
    )

    private fun clean(kind: Kind = Kind.READ) = Safety(Returns.CLEAN, kind)
    private fun dirty(kind: Kind = Kind.READ, dest: List<String> = emptyList()) = Safety(Returns.DIRTY, kind, dest)
    private fun output(vararg dest: String, returns: Returns = Returns.CLEAN) = Safety(returns, Kind.OUTPUT, dest.toList())
    private fun noBoxes(s: Safety) = s.copy(acceptsBoxes = false)
    private fun hidden(s: Safety) = s.copy(hiddenInSafeMode = true)

    /**
     * Every tool, by name. A tool missing here is treated as the most restrictive case: dirty and an output
     * ([UNDECLARED]); the registry test checks every tool is declared.
     */
    val CATALOG: Map<String, Safety> = mapOf(
        // Screen: reading it is reading untrusted content; acting on it goes through screen_act.
        // wait reads the screen only with until_text (SafeRuntime boxes it then; a plain wait is clean).
        "read_screen" to dirty(), "take_screenshot" to dirty(), "ocr_screen" to dirty(), "wait" to dirty(),
        "find_elements" to hidden(dirty()),
        "tap" to hidden(clean(Kind.ACTION)), "long_press" to hidden(clean(Kind.ACTION)), "double_tap" to hidden(clean(Kind.ACTION)),
        "type_text" to hidden(output()),
        "swipe" to clean(Kind.ACTION), "scroll" to clean(Kind.ACTION), "press_key" to clean(Kind.ACTION),
        "get_current_app" to clean(),
        "create_virtual_screen" to clean(Kind.ACTION), "remove_virtual_screen" to clean(Kind.ACTION), "move_app" to clean(Kind.ACTION),
        // Apps: opening a URL or an intent can carry data out in the URL.
        "list_apps" to clean(), "launch_app" to clean(Kind.ACTION), "app_info" to clean(),
        "list_app_shortcuts" to clean(), "run_app_shortcut" to clean(Kind.ACTION), "list_app_activities" to clean(),
        "open_url" to output("url"), "start_intent" to output("data", "extras", "component", "package"),
        "open_settings" to clean(Kind.ACTION), "share_text" to output("package"), "uninstall_app" to clean(Kind.ACTION),
        // Communication.
        "make_call" to output("to"), "send_sms" to output("to"), "read_sms" to dirty(),
        "search_contacts" to dirty(), "create_contact" to clean(Kind.ACTION), "read_call_log" to dirty(),
        "compose_email" to output("to", "cc"), "whatsapp_message" to output("to"),
        // Files: third parties' files are untrusted; free writing is an output (always confirmed).
        "list_files" to dirty(), "read_file" to dirty(), "search_files" to dirty(), "file_info" to dirty(),
        "write_file" to output("path"), "edit_file" to output("path"), "delete_file" to clean(Kind.ACTION),
        "move_file" to clean(Kind.ACTION), "copy_file" to clean(Kind.ACTION), "make_directory" to clean(Kind.ACTION),
        "share_file" to clean(Kind.ACTION), "view_image" to dirty(),
        // System.
        "device_info" to clean(), "get_datetime" to clean(), "get_volume" to clean(), "set_volume" to clean(Kind.ACTION),
        "set_ringer_mode" to clean(Kind.ACTION), "set_do_not_disturb" to clean(Kind.ACTION), "flashlight" to clean(Kind.ACTION),
        "set_brightness" to clean(Kind.ACTION), "clipboard_set" to clean(Kind.ACTION), "clipboard_get" to dirty(),
        "get_location" to clean(), "vibrate" to clean(Kind.ACTION), "keep_screen_on" to clean(Kind.ACTION),
        // Shell: reads anything and can send anything; its output is boxed and every call is confirmed.
        "run_shell" to output("command", returns = Returns.DIRTY), "shell_output" to dirty(), "shell_kill" to clean(Kind.ACTION),
        "shell_jobs" to clean(),
        // Productivity: the prompt of a routine runs later with every tool, so it never takes box content.
        "set_alarm" to clean(Kind.ACTION), "set_timer" to clean(Kind.ACTION), "show_alarms" to clean(Kind.ACTION),
        "list_calendar_events" to dirty(), "create_calendar_event" to clean(Kind.ACTION),
        "schedule_task" to noBoxes(clean(Kind.ACTION)), "list_scheduled_tasks" to clean(), "cancel_scheduled_task" to clean(Kind.ACTION),
        // Notifications: their text is written by others.
        "notify" to clean(Kind.ACTION), "read_notifications" to dirty(), "dismiss_notification" to clean(Kind.ACTION),
        "reply_to_notification" to output("key"), "notification_action" to clean(Kind.ACTION), "open_notification" to clean(Kind.ACTION),
        // Media.
        "media_control" to clean(Kind.ACTION), "now_playing" to dirty(), "speak" to clean(Kind.ACTION),
        "recent_photos" to clean(),
        // Web: the URL and the query are a way out too.
        "fetch_url" to output("url", returns = Returns.DIRTY), "web_search" to output("query", returns = Returns.DIRTY),
        "download_file" to output("url"),
        // Memory and skills persist into future conversations: never box content.
        "remember" to noBoxes(clean(Kind.ACTION)), "forget" to clean(Kind.ACTION), "list_memories" to clean(),
        "activate_skill" to clean(), "search_skills" to dirty(), "install_skill" to noBoxes(clean(Kind.ACTION)),
        "set_working_directory" to noBoxes(clean(Kind.ACTION)),
        // Interaction.
        "ask_user" to noBoxes(clean()), "todo_write" to noBoxes(clean()), "let_user_talk" to noBoxes(clean()), "hang_up" to clean(),
        "request_secret" to noBoxes(clean(Kind.ACTION)), "list_secrets" to clean(),
        // Other conversations: the tools themselves box what comes from not-clean ones (opened without safe mode, or
        // tainted) and hide their titles; clean ones are read as they are. Their agents have tools: no boxes in.
        "list_conversations" to clean(), "show_conversations" to noBoxes(clean()), "search_conversations" to clean(), "read_conversation" to clean(),
        "rename_conversation" to noBoxes(clean(Kind.ACTION)), "delete_conversation" to clean(Kind.ACTION),
        "create_conversation" to noBoxes(clean(Kind.ACTION)), "send_to_conversation" to noBoxes(clean(Kind.ACTION)),
        // Safe mode's own tools.
        "quarantine_transform" to clean(), "quarantine_ask" to clean(), "quarantine_fill" to clean(), "show_to_user" to clean(Kind.ACTION),
        "screen_act" to clean(Kind.ACTION), "propose_plan" to noBoxes(clean()),
        "list_boxes" to clean(),
        // The one way for the agent itself to read a box: confirmed by the user, and it taints the conversation.
        "read_box" to clean(),
    )

    val UNDECLARED = Safety(Returns.DIRTY, Kind.OUTPUT)

    fun safety(tool: String): Safety = CATALOG[tool] ?: UNDECLARED

    /** Tools that only exist in safe mode. */
    val SAFE_ONLY = setOf("quarantine_transform", "quarantine_ask", "quarantine_fill", "show_to_user", "screen_act", "propose_plan", "list_boxes", "read_box")

    /** Whether a tool is offered to the model: in safe mode, raw screen tools are replaced by screen_act. */
    fun visible(tool: String, safeMode: Boolean): Boolean =
        if (safeMode) !safety(tool).hiddenInSafeMode else tool !in SAFE_ONLY

    // ---- Box references ----------------------------------------------------------------------------------------

    /** Box ids are opaque: "box_" and 20 random hex characters. */
    val BOX_ID = Regex("""box_[0-9a-f]{20}""")
    /** A whole argument "box:ID", or "{{box:ID}}" anywhere inside a longer text. */
    private val WHOLE_REF = Regex("""^box:(box_[0-9a-f]{20})$""")
    private val INLINE_REF = Regex("""\{\{box:(box_[0-9a-f]{20})\}\}""")

    /** Box ids referenced in [value]. */
    fun refs(value: String): List<String> {
        WHOLE_REF.find(value.trim())?.let { return listOf(it.groupValues[1]) }
        return INLINE_REF.findAll(value).map { it.groupValues[1] }.toList()
    }

    /** [value] with each reference replaced by [content] of that box (left as is when unknown). */
    fun substitute(value: String, content: (String) -> String?): String {
        WHOLE_REF.find(value.trim())?.let { return content(it.groupValues[1]) ?: value }
        return INLINE_REF.replace(value) { m -> content(m.groupValues[1]) ?: m.value }
    }

    /** Whether a raw JSON value text mentions a box at all (any form, even malformed: counts as a reference). */
    fun mentionsBox(text: String): Boolean = BOX_ID.containsMatchIn(text)

    /**
     * Tools that work with box ids themselves: their arguments keep the references. Substituting them would put the
     * content where an id or the agent's own task goes (and quote it back in an "unknown box" error).
     */
    val TAKES_REFS = setOf("quarantine_transform", "quarantine_ask", "quarantine_fill", "show_to_user", "read_box", "screen_act")

    fun substitutes(tool: String): Boolean = tool !in TAKES_REFS

    /**
     * Whether what [tool] says back (its result or its error) may hold untrusted text and must be boxed: it reads
     * untrusted content, or it ran with box content in its arguments and could quote it.
     */
    fun answerIsDirty(tool: String, args: String, isError: Boolean): Boolean = when {
        safety(tool).returns == Returns.DIRTY -> true
        !mentionsBox(args) -> false
        // It substitutes the typed text itself; its results are code's words, but a failed command may quote the text.
        tool == "screen_act" -> isError
        else -> substitutes(tool)
    }

    // ---- Slots (quarantine_fill) -------------------------------------------------------------------------------

    private val SLOT_NAME = Regex("""^[A-Za-z][A-Za-z0-9_]{0,39}$""")
    private val TEMPLATE_SLOT = Regex("""\{\{([A-Za-z][A-Za-z0-9_]{0,39})\}\}""")
    const val MAX_SLOT_CHARS = 600

    fun validSlotName(name: String) = SLOT_NAME.matches(name)

    /** Slot names used in a template as {{name}} (box references are not slots). */
    fun templateSlots(template: String): List<String> = TEMPLATE_SLOT.findAll(template).map { it.groupValues[1] }.distinct().toList()

    /** [template] with each {{name}} replaced by the inline reference of its box. */
    fun fillTemplate(template: String, boxes: Map<String, String>): String =
        TEMPLATE_SLOT.replace(template) { m -> boxes[m.groupValues[1]]?.let { "{{box:$it}}" } ?: m.value }

    /**
     * The filler's answer, a JSON object slot → text, reduced by code: only the expected [names], strings only,
     * single line and capped. A malformed answer leaves every slot empty.
     */
    fun slotValues(raw: String, names: List<String>): Map<String, String> {
        val body = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val start = body.indexOf('{')
        val end = body.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyMap()
        val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(body.substring(start, end + 1)) as? kotlinx.serialization.json.JsonObject }
            .getOrNull() ?: return emptyMap()
        return names.associateWith { n ->
            val v = obj[n] as? kotlinx.serialization.json.JsonPrimitive
            if (v == null || !v.isString) "" else v.content.replace(Regex("""\s+"""), " ").trim().take(MAX_SLOT_CHARS)
        }
    }

    /** Markers around a box's content inlined for the user's eyes (rendered in the "untrusted" colour). */
    const val DIRTY_START = '\uE000'
    const val DIRTY_END = '\uE001'

    /** [text] wrapped in the untrusted markers (for display). */
    fun markDirty(text: String): String = "$DIRTY_START${text.filter { it != DIRTY_START && it != DIRTY_END }}$DIRTY_END"

    /** [text] without the markers (notifications, copies). */
    fun unmark(text: String): String = text.filter { it != DIRTY_START && it != DIRTY_END }

    /**
     * The agent's reply as the user sees it: each {{box:ID}} (or a whole "box:ID" reply) replaced by the box's
     * sanitized content, on one line, between [DIRTY_START] and [DIRTY_END] when [marked]. Unknown boxes are shown
     * as such. The model never gets this text: the stored message keeps the references.
     */
    fun renderSlots(text: String, marked: Boolean, escapeMarkdown: Boolean = marked, content: (String) -> String?): String {
        if (!mentionsBox(text)) return text
        fun value(id: String): String {
            val v = content(id)?.let { sanitize(it).text.replace(Regex("""\s+"""), " ").trim() }
            val shown = when {
                v == null -> "(caja desconocida)"
                v.isEmpty() -> "(sin dato)"
                // Meant for short values (quarantine_fill); a whole box is for show_to_user.
                v.length > 2_000 -> v.take(2_000) + "…"
                else -> v
            }.filter { it != DIRTY_START && it != DIRTY_END }.replace('|', '¦')
            // Untrusted text must not turn into Markdown (emphasis, links, code) around it.
            val safe = if (escapeMarkdown) shown.replace(Regex("""([\\`*_\[\]<>~#])"""), "\\\\$1") else shown
            return if (marked) "$DIRTY_START$safe$DIRTY_END" else safe
        }
        WHOLE_REF.find(text.trim())?.let { return value(it.groupValues[1]) }
        return INLINE_REF.replace(text) { m -> value(m.groupValues[1]) }
    }

    // ---- Quarantined answers -----------------------------------------------------------------------------------

    /** P5: a yes/no answer is exactly true, false or unknown; anything else becomes unknown. */
    fun yesNo(raw: String): String = when (raw.trim().trim('.', '"', '\'', '`').lowercase()) {
        "true" -> "true"
        "false" -> "false"
        else -> "unknown"
    }

    /** The element picker answers an element number or "none"; anything else is "none" (null). */
    fun pickedElement(raw: String, ids: Set<Int>): Int? {
        // "12", "[12]", "12." are fine; anything with more text is not.
        val m = Regex("""^\s*\[?\s*(\d{1,5})\s*]?\s*$""").find(raw.trim().trim('.', '"', '`', '*')) ?: return null
        return m.groupValues[1].toInt().takeIf { it in ids }
    }

    /** Coordinates "x,y" from the picker when the screen has no elements; null when malformed or outside. */
    /** A rectangle on the screen, in screen pixels (right/bottom exclusive). Code taps its centre. */
    data class Area(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
        val centerX get() = (left + right) / 2
        val centerY get() = (top + bottom) / 2
    }

    /** Largest area the picker may name, as a fraction of the screen: the verifier must see only the target. */
    const val MAX_AREA_FRACTION = 0.15

    /**
     * The picker's area "x1,y1,x2,y2" on screens without elements; null when malformed, outside the screen, empty or
     * larger than [MAX_AREA_FRACTION] of it (a big area would show the verifier the rest of the screen).
     */
    fun pickedArea(raw: String, width: Int, height: Int): Area? {
        val m = Regex("""^\s*(\d{1,5})\s*,\s*(\d{1,5})\s*,\s*(\d{1,5})\s*,\s*(\d{1,5})\s*$""")
            .find(raw.trim().trim('.', '"', '`', '(', ')', '[', ']')) ?: return null
        val (a, b, c, d) = m.groupValues.drop(1).map { it.toInt() }
        val area = Area(minOf(a, c), minOf(b, d), maxOf(a, c), maxOf(b, d))
        if (area.left < 0 || area.top < 0 || area.right > width || area.bottom > height) return null
        if (area.width < 4 || area.height < 4) return null
        if (area.width.toLong() * area.height > MAX_AREA_FRACTION * width * height) return null
        return area
    }

    /** Whether an element's own bounds are small enough to show the verifier a crop of them. */
    fun croppable(w: Int, h: Int, screenW: Int, screenH: Int): Boolean =
        w > 0 && h > 0 && w.toLong() * h <= MAX_AREA_FRACTION * screenW * screenH

    /** The verifier answers true or false; anything else is false (do not act). */
    fun verified(raw: String): Boolean = yesNo(raw) == "true"

    // ---- Screen actions ----------------------------------------------------------------------------------------

    private val CONSEQUENTIAL = Regex(
        "(?i)\\b(send|enviar|env[ií]a|submit|pay|pagar|paga|comprar|buy|purchase|order|pedido|confirm|confirmar|accept|aceptar|" +
            "allow|permitir|autorizar|delete|borrar|eliminar|remove|quitar|publish|publicar|post|share|compartir|call|llamar|" +
            "transfer|transferir|install|instalar|subscribe|suscrib|sign|firmar|login|log in|iniciar sesi[oó]n|continue|continuar|" +
            "ok|yes|s[ií]|agree|acepto|unlock|desbloquear|reset|restablecer|format|formatear)\\b",
    )

    /** Whether an element's own text reads like an action with consequences: confirmed even when verified. */
    fun consequential(label: String): Boolean = CONSEQUENTIAL.containsMatchIn(label)

    // ---- Sanitising and DLP (P6) -------------------------------------------------------------------------------

    private val MD_IMAGE = Regex("""!\[([^\]]*)]\([^)]*\)""")
    private val MD_LINK = Regex("""\[([^\]]*)]\((?:https?|ftp|data|javascript):[^)]*\)""", RegexOption.IGNORE_CASE)
    private val URL = Regex("""\b(?:https?|ftp|data|javascript):[^\s<>"')\]]+""", RegexOption.IGNORE_CASE)
    private val BARE_DOMAIN_URL = Regex("""\bwww\.[^\s<>"')\]]+""", RegexOption.IGNORE_CASE)
    private val HTML_ACTIVE = Regex("""<\s*(script|style|iframe|object|embed|form)\b[^>]*>.*?<\s*/\s*\1\s*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val HTML_TAG = Regex("""<\s*/?\s*[a-zA-Z][^>]*>""")

    data class Sanitized(val text: String, val removedLinks: Int)

    /**
     * Strips what could leak data or act on its own: images, links (unless [keepLinks], for trusted destinations),
     * active HTML and any remaining tags.
     */
    fun sanitize(text: String, keepLinks: Boolean = false): Sanitized {
        var removed = 0
        var t = HTML_ACTIVE.replace(text) { removed++; "" }
        t = MD_IMAGE.replace(t) { removed++; it.groupValues[1] }
        t = HTML_TAG.replace(t, "")
        if (!keepLinks) {
            t = MD_LINK.replace(t) { removed++; it.groupValues[1] }
            t = URL.replace(t) { removed++; "[enlace quitado]" }
            t = BARE_DOMAIN_URL.replace(t) { removed++; "[enlace quitado]" }
        }
        return Sanitized(t, removed)
    }

    /** What DLP found, with no secret in it (names only). */
    data class Leak(val kind: String)

    private val SECRET_PATTERNS = listOf(
        "clave de API de OpenAI" to Regex("""\bsk-(?:proj-|ant-)?[A-Za-z0-9_-]{20,}"""),
        "clave de API de Google" to Regex("""\bAIza[0-9A-Za-z_-]{35}\b"""),
        "token de GitHub" to Regex("""\b(?:ghp|gho|ghs|ghu|github_pat)_[A-Za-z0-9_]{20,}"""),
        "clave de AWS" to Regex("""\bAKIA[0-9A-Z]{16}\b"""),
        "token de Slack" to Regex("""\bxox[abposr]-[A-Za-z0-9-]{10,}"""),
        "token JWT" to Regex("""\beyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"""),
        "clave privada" to Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
        "IBAN" to Regex("""\b[A-Z]{2}\d{2}(?: ?[A-Z0-9]{4}){3,7}(?: ?[A-Z0-9]{1,4})?\b"""),
    )

    private val CARD = Regex("""\b(?:\d[ -]?){13,19}\b""")

    /**
     * Data that must not leave: well-known secret formats, card numbers (Luhn), and any of [known] secrets (the
     * user's own tokens, keys and PIN, matched exactly; short ones only as whole words).
     */
    fun leaks(text: String, known: Collection<String> = emptyList()): List<Leak> {
        val found = mutableListOf<Leak>()
        SECRET_PATTERNS.forEach { (name, re) -> if (re.containsMatchIn(text)) found += Leak(name) }
        CARD.findAll(text).forEach { m ->
            val digits = m.value.filter(Char::isDigit)
            if (digits.length in 13..19 && luhn(digits)) found += Leak("número de tarjeta")
        }
        known.filter { it.length >= 4 }.forEach { secret ->
            val hit = if (secret.length >= 12) secret in text else Regex("""(?<![0-9A-Za-z])${Regex.escape(secret)}(?![0-9A-Za-z])""").containsMatchIn(text)
            if (hit) found += Leak("una credencial guardada en Agentr")
        }
        return found.distinct()
    }

    private fun luhn(digits: String): Boolean {
        var sum = 0
        digits.reversed().forEachIndexed { i, c ->
            var d = c - '0'
            if (i % 2 == 1) { d *= 2; if (d > 9) d -= 9 }
            sum += d
        }
        return sum % 10 == 0
    }

    // ---- Destinations ------------------------------------------------------------------------------------------

    /**
     * For comparing destinations: lower-case, no "mailto:"; phone numbers lose spaces, dashes, dots and brackets
     * ("+34 600 11 22 33" = "+34600112233"); anything else only loses spaces.
     */
    fun normalizeDestination(v: String): String {
        val t = v.trim().lowercase().removePrefix("mailto:")
        val phone = t.isNotEmpty() && t.all { it.isDigit() || it in "+ -()." } && t.count(Char::isDigit) >= 3
        return if (phone) t.filter { it.isDigit() || it == '+' } else t.replace(Regex("""\s"""), "")
    }

    /** Whether [value] matches a trusted destination: equal, or a URL/e-mail of a trusted domain. */
    fun trusted(value: String, trustedList: Collection<String>): Boolean {
        val v = normalizeDestination(value)
        if (v.isEmpty()) return false
        val host = Regex("""^[a-z]+://([^/:?#]+)""").find(v)?.groupValues?.get(1) ?: v.substringAfter('@', "").ifEmpty { null }
        return trustedList.map(::normalizeDestination).filter { it.isNotEmpty() }.any { t ->
            v == t || (host != null && (host == t || host.endsWith(".$t")))
        }
    }

    /** Whether [value] appears in what the user wrote (a destination must come from the user's own request). */
    fun fromUser(value: String, userTexts: Collection<String>): Boolean {
        val v = normalizeDestination(value)
        if (v.length < 2) return false
        return userTexts.any { normalizeDestination(it).contains(v) }
    }
}
