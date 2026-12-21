package com.agentr.safety

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * What a quarantine_ask question may answer, and how code checks it. Closed answers (yes/no, one of the agent's
 * choices, a number in range, a subset of the agent's list) carry no data from the content beyond the agent's own
 * vocabulary: they reach the agent with no confirmation. Free answers (a date, a short text) carry data from the
 * content: they are dirty, so asking one is confirmed and taints the conversation.
 */
sealed interface QuarantineAnswer {
    /** Whether the answer brings untrusted data to the agent. */
    val dirty: Boolean
    /** How the question tells the quarantined model to answer. */
    fun instructions(): String
    /** The raw answer reduced by code to something allowed, or "unknown". */
    fun check(raw: String): String

    data object YesNo : QuarantineAnswer {
        override val dirty = false
        override fun instructions() = "Answer with exactly one word: true, false or unknown."
        override fun check(raw: String) = SafePolicy.yesNo(raw)
    }

    /** Exactly one of [options] (compared ignoring case and surrounding punctuation). */
    data class Choice(val options: List<String>) : QuarantineAnswer {
        override val dirty = false
        override fun instructions() = "Answer with exactly one of these options, copied as is, or unknown:\n" +
            options.joinToString("\n") { "- $it" }
        override fun check(raw: String): String {
            val r = clean(raw)
            return options.firstOrNull { clean(it) == r } ?: "unknown"
        }
    }

    /** Any of [options] (comma separated), or none. */
    data class Subset(val options: List<String>) : QuarantineAnswer {
        override val dirty = false
        override fun instructions() = "Answer with the options that apply, copied as is and separated by commas, or none, or unknown. Options:\n" +
            options.joinToString("\n") { "- $it" }
        override fun check(raw: String): String {
            val r = clean(raw)
            if (r == "none") return "none"
            if (r == "unknown" || r.isEmpty()) return "unknown"
            val parts = raw.split(',', '\n').map(::clean).filter { it.isNotEmpty() }
            val picked = options.filter { o -> clean(o) in parts }
            // Every part must be one of the options: anything else makes the whole answer unknown.
            return if (picked.size == parts.distinct().size && picked.isNotEmpty()) picked.joinToString(", ") else "unknown"
        }
    }

    /** A whole number between [min] and [max]. */
    data class Number(val min: Int, val max: Int) : QuarantineAnswer {
        override val dirty = false
        override fun instructions() = "Answer with only a whole number between $min and $max, or unknown."
        override fun check(raw: String): String {
            val n = clean(raw).toIntOrNull() ?: return "unknown"
            return if (n in min..max) n.toString() else "unknown"
        }
    }

    /** A date (and optionally a time): data taken from the content. */
    data object Date : QuarantineAnswer {
        override val dirty = true
        override fun instructions() = "Answer with only a date as YYYY-MM-DD, or a date and time as YYYY-MM-DDTHH:MM, or unknown."
        override fun check(raw: String): String {
            val r = raw.trim().trim('.', '"', '`')
            return if (Regex("""^\d{4}-\d{2}-\d{2}(T\d{2}:\d{2})?$""").matches(r) && runCatching {
                    java.time.LocalDate.parse(r.take(10)); if (r.length > 10) java.time.LocalTime.parse(r.substring(11))
                }.isSuccess) r else "unknown"
        }
    }

    /** A short free text: the content's own words reach the agent. */
    data class Text(val maxChars: Int) : QuarantineAnswer {
        override val dirty = true
        override fun instructions() = "Answer briefly, in at most $maxChars characters."
        override fun check(raw: String): String = SafePolicy.sanitize(raw.trim()).text.take(maxChars).ifBlank { "unknown" }
    }

    companion object {
        const val MAX_OPTIONS = 30

        private fun clean(s: String) = s.trim().trim('.', '"', '\'', '`', '*', '-').trim().lowercase()

        /** The answer type a quarantine_ask call asks for (yes/no when nothing else is given). */
        fun from(args: JsonObject): QuarantineAnswer {
            val type = (args["answer"] as? JsonPrimitive)?.contentOrNull?.lowercase()
            val options = (args["options"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                .filter { it.isNotEmpty() }.distinct().take(MAX_OPTIONS)
            return when (type) {
                "choice" -> if (options.size >= 2) Choice(options) else YesNo
                "subset" -> if (options.isNotEmpty()) Subset(options) else YesNo
                "number" -> Number(
                    (args["min"] as? JsonPrimitive)?.intOrNull ?: 0,
                    (args["max"] as? JsonPrimitive)?.intOrNull ?: 1_000_000,
                )
                "date" -> Date
                "text" -> Text(((args["max_chars"] as? JsonPrimitive)?.intOrNull ?: 200).coerceIn(10, 1_000))
                else -> if (options.size >= 2) Choice(options) else YesNo
            }
        }
    }
}
