package com.agentr.safety

/**
 * The approved plan (spec §7, adapted to an agent that drives apps): instead of fixing every step, which cannot be
 * known before seeing the screen, it fixes what matters for safety: which outputs may happen and to which
 * destinations. The user approves it once; afterwards the runtime refuses any output that does not fit.
 */
object SafePlan {
    data class Output(val tool: String, val destination: String)

    data class Plan(val summary: String, val outputs: List<Output>) {
        /** An output fits when the tool matches and the destination matches one the plan names ("" = no destination). */
        fun allows(tool: String, destination: String): Boolean = outputs.any { o ->
            o.tool == tool && (o.destination.isBlank() && destination.isBlank() ||
                SafePolicy.normalizeDestination(o.destination) == SafePolicy.normalizeDestination(destination) ||
                destination.isNotBlank() && SafePolicy.trusted(destination, listOf(o.destination)))
        }

        /** The plain-language text the user approves (written by code from the plan's fields). */
        fun describe(): String = buildString {
            append(summary.trim())
            if (outputs.isEmpty()) append("\n\nNo enviará nada fuera del móvil.")
            else {
                append("\n\nSolo podrá:")
                outputs.forEach { append("\n• ").append(it.tool).append(if (it.destination.isNotBlank()) " → ${it.destination}" else "") }
            }
        }
    }

    /**
     * Validates a proposed plan: every output must be a real output tool, and every destination must come from the
     * user's own words (or a trusted destination): a plan cannot introduce destinations from anywhere else.
     */
    fun validate(plan: Plan, userTexts: List<String>, trusted: List<String>): String? {
        if (plan.summary.isBlank()) return "The plan needs a summary of what will be done."
        plan.outputs.forEach { o ->
            val s = SafePolicy.safety(o.tool)
            if (s.kind != SafePolicy.Kind.OUTPUT) return "'${o.tool}' is not an output tool; list only tools that send information out."
            if (o.destination.isNotBlank() && SafePolicy.mentionsBox(o.destination)) return "A destination cannot be a box."
            if (o.destination.isNotBlank() && !SafePolicy.fromUser(o.destination, userTexts) && !SafePolicy.trusted(o.destination, trusted)) {
                return "The destination '${o.destination}' does not come from the user's request; destinations must be given by the user."
            }
        }
        return null
    }
}
