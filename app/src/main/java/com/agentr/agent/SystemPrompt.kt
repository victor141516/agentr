package com.agentr.agent

import android.os.Build
import com.agentr.AppGraph
import com.agentr.core.settings.AppSettings
import com.agentr.device.DeviceCapabilities
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.interaction.AskUserTool
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Builds the system prompt from the templates in assets/prompt (outline in system.md, fixed texts in the other
 * files; the user can override any of them, see [PromptTemplates]). This class only computes the values.
 */
object SystemPrompt {

    fun build(
        graph: AppGraph,
        settings: AppSettings,
        tools: List<AgentTool>,
        workDir: String? = null,
        project: com.agentr.skills.Skills.ProjectContext? = null,
        globalSkills: List<com.agentr.skills.Skill> = emptyList(),
    ): String {
        val ctx = graph.app
        val now = ZonedDateTime.now()
        val locale = Locale.getDefault()
        val categories = tools.map { it.category }.toSet()
        val memories = if (settings.memoryEnabled) graph.memory.items.value else emptyList()
        val skills = com.agentr.skills.Skills.catalog(globalSkills, project)
        val projectInstructions = project?.instructions?.takeIf { project.instructionsFile != null && it.isNotBlank() }?.trim()

        val values = mapOf(
            "device" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "android" to Build.VERSION.RELEASE,
            "now" to now.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", locale)),
            "timezone" to now.zone.id,
            "locale" to locale.toLanguageTag(),
            "userName" to settings.userName.trim(),
            "screen" to (ToolCategory.SCREEN in categories),
            "yolo" to settings.yoloMode,
            "askUser" to tools.any { it.name == AskUserTool.NAME },
            "todo" to tools.any { it.name == com.agentr.tools.interaction.TODO_TOOL },
            "secrets" to tools.any { it.name == com.agentr.tools.interaction.RequestSecretTool.name },
            // Two literal braces: the templates would take them for a tag.
            "open" to "{{",
            "safeMode" to settings.safeMode,
            "safePlan" to (settings.safeMode && settings.safeModePlan),
            "capabilities" to capabilities(graph, settings),
            "memoryEnabled" to settings.memoryEnabled,
            "memories" to if (memories.isEmpty()) "(empty)" else memories.joinToString("\n") { "- [${it.id}] ${it.text}" },
            "customInstructions" to settings.customInstructions.trim(),
            "workDir" to workDir,
            "projectInstructions" to projectInstructions,
            "projectFile" to project?.instructionsFile,
            "projectFileName" to project?.instructionsFile?.substringAfterLast('/'),
            "skills" to skills.joinToString("\n") { s ->
                val scope = if (s.source == com.agentr.skills.Skill.Source.PROJECT) "project" else "global"
                "<skill><name>${s.name}</name><scope>$scope</scope><description>${s.description.take(1024)}</description></skill>"
            },
            "voice" to (com.agentr.voice.ConversationMode.state.value != null),
            "car" to com.agentr.car.CarMode.active,
        )
        return PromptTemplates.render(ctx, "system", values)
    }

    /** Reminder appended to the user's last message in voice mode (request only). */
    /** The task list as a reminder after the last message (empty list: no reminder). */
    fun todoReminder(graph: AppGraph, items: List<com.agentr.core.model.TodoItem>): String = PromptTemplates.render(
        graph.app, "todo_reminder",
        mapOf(
            "done" to items.count { it.status == com.agentr.core.model.TodoStatus.DONE },
            "total" to items.size,
            "items" to com.agentr.tools.interaction.renderTodo(items),
        ),
    )

    fun voiceReminder(graph: AppGraph): String = PromptTemplates.render(graph.app, "voice_reminder", emptyMap())

    private fun capabilities(graph: AppGraph, settings: AppSettings): String {
        val ctx = graph.app
        return listOf(
            "- Accessibility service (screen reading/control): ${onOff(DeviceCapabilities.isAccessibilityEnabled(ctx))}",
            "- Shizuku (ADB-level shell): ${DeviceCapabilities.shizukuState(ctx).name.lowercase()}",
            "- Notification access: ${onOff(DeviceCapabilities.isNotificationListenerEnabled(ctx))}",
            "- All-files storage access: ${onOff(DeviceCapabilities.hasAllFilesAccess())}",
            "- Preferred screen control: ${settings.controlMode.name.lowercase()}; vision (screenshots sent to you): ${onOff(settings.visionEnabled)}",
        ).joinToString("\n")
    }

    private fun onOff(b: Boolean) = if (b) "enabled" else "disabled"
}
