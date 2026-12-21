package com.agentr.tools

import com.agentr.core.settings.AppSettings
import com.agentr.tools.apps.appTools
import com.agentr.tools.comm.communicationTools
import com.agentr.tools.files.fileTools
import com.agentr.tools.media.mediaTools
import com.agentr.tools.history.conversationTools
import com.agentr.tools.interaction.interactionTools
import com.agentr.tools.memory.memoryTools
import com.agentr.tools.notifications.notificationTools
import com.agentr.tools.productivity.productivityTools
import com.agentr.tools.screen.screenTools
import com.agentr.tools.shell.shellTools
import com.agentr.tools.system.systemTools
import com.agentr.tools.web.webTools

/** Every tool the agent can use, in category order. Tools get the graph at run time through [ToolContext]. */
class ToolRegistry {
    val all: List<AgentTool> = (
        screenTools() + com.agentr.tools.screen.virtualScreenTools() + appTools() + communicationTools() + fileTools() + systemTools() + shellTools() +
            productivityTools() + notificationTools() + mediaTools() + webTools() + memoryTools() + interactionTools() + com.agentr.tools.skills.skillTools() +
            conversationTools() + com.agentr.safety.safeTools()
        ).also { tools ->
        val duplicates = tools.groupBy { it.name }.filterValues { it.size > 1 }.keys
        check(duplicates.isEmpty()) { "Duplicate tool names: $duplicates" }
        tools.forEach { check(NAME.matches(it.name)) { "Tool name '${it.name}' is not snake_case" } }
    }

    private val index = all.associateBy { it.name }

    fun byName(name: String): AgentTool? = index[name]

    /** The tools sent to the model: the user's choice, then safe mode's (its own tools only when it is on). */
    fun enabled(settings: AppSettings): List<AgentTool> = all.filter {
        settings.isToolEnabled(it.name) && (settings.memoryEnabled || it.category != ToolCategory.MEMORY) &&
            if (settings.safeMode) com.agentr.safety.SafePolicy.visible(it.name, settings.safeModeLevel) &&
                (it.name != "propose_plan" || settings.safeModePlan)
            else it.name !in com.agentr.safety.SafePolicy.SAFE_ONLY
    }

    private companion object {
        val NAME = Regex("^[a-z][a-z0-9_]*$")
    }
}
