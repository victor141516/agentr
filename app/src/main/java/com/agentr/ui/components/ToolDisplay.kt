package com.agentr.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PermMedia
import androidx.compose.material.icons.rounded.QuestionAnswer
import androidx.compose.material.icons.rounded.SettingsSuggest
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.ui.graphics.vector.ImageVector
import com.agentr.AppGraph
import com.agentr.core.AppJson
import com.agentr.tools.ToolCategory
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** How a tool call is presented to the user. */
data class ToolDisplay(val title: String, val summary: String, val category: ToolCategory?)

/** Resolves the Spanish title and one-line summary of a call through the tool registry. */
fun toolDisplay(graph: AppGraph, name: String, argumentsJson: String): ToolDisplay {
    val tool = graph.tools.byName(name)
    val args = runCatching { AppJson.parseToJsonElement(argumentsJson).jsonObject }.getOrDefault(JsonObject(emptyMap()))
    val title = tool?.title ?: name.replace('_', ' ').replaceFirstChar { it.uppercase() }
    val summary = tool?.let { runCatching { it.summarize(args) }.getOrNull() }?.takeIf { it.isNotBlank() && it != title } ?: ""
    return ToolDisplay(title, summary, tool?.category)
}

fun categoryIcon(category: ToolCategory?): ImageVector = when (category) {
    ToolCategory.SCREEN -> Icons.Rounded.TouchApp
    ToolCategory.APPS -> Icons.Rounded.Apps
    ToolCategory.COMMUNICATION -> Icons.Rounded.Call
    ToolCategory.FILES -> Icons.Rounded.Folder
    ToolCategory.SYSTEM -> Icons.Rounded.SettingsSuggest
    ToolCategory.SHELL -> Icons.Rounded.Terminal
    ToolCategory.PRODUCTIVITY -> Icons.Rounded.Event
    ToolCategory.NOTIFICATIONS -> Icons.Rounded.Notifications
    ToolCategory.MEDIA -> Icons.Rounded.PermMedia
    ToolCategory.WEB -> Icons.Rounded.Language
    ToolCategory.MEMORY -> Icons.Rounded.Lightbulb
    ToolCategory.INTERACTION -> Icons.Rounded.QuestionAnswer
    ToolCategory.CONVERSATIONS -> Icons.Rounded.Forum
    null -> Icons.Rounded.Build
}

private val PrettyJson = kotlinx.serialization.json.Json { prettyPrint = true }

/** Pretty-printed JSON, or the input unchanged when it is not valid JSON. */
fun prettyJson(raw: String): String = runCatching {
    PrettyJson.encodeToString(JsonElement.serializer(), AppJson.parseToJsonElement(raw))
}.getOrDefault(raw)
