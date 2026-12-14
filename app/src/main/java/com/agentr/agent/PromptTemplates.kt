package com.agentr.agent

import android.content.Context
import android.util.Log
import com.samskivert.mustache.Mustache
import com.samskivert.mustache.MustacheException
import java.io.File
import java.io.StringReader

/**
 * The agent's instructions as editable text files. The defaults ship in the APK (the .md files of assets/prompt); a file with the
 * same name in the app's private storage (filesDir/prompt/) overrides it, so the user or the agent can edit the
 * instructions without rebuilding. Private storage on purpose: other apps must not be able to rewrite them.
 *
 * The files are Mustache templates, rendered by JMustache without HTML escaping:
 * - `{{name}}` inserts a value (empty when missing or null).
 * - `{{> file}}` inserts the file `file.md` of this folder, itself rendered as a template.
 * - `{{#flag}}…{{/flag}}` keeps its content when `flag` is true or a non-empty string; `{{^flag}}…{{/flag}}` when it is not.
 * - `{{! …}}` is a comment.
 * A line holding only a block, comment or include tag is dropped (Mustache "standalone" tags), so templates are laid out
 * one tag per line; an include alone on its line becomes the whole file. Every included file is read as ending in exactly
 * one line break, whatever the file ends with, so an include never runs into the next line nor leaves a blank one.
 */
object PromptTemplates {
    const val DIR = "prompt"
    private const val LOG_TAG = "PromptTemplates"

    /** Includes loaded by one render; a file that includes itself would otherwise recurse until the stack overflows. */
    private const val MAX_INCLUDES = 64

    fun userDir(context: Context) = File(context.filesDir, DIR)

    /** Names (without .md) of every template, from the APK. */
    fun names(context: Context): List<String> =
        context.assets.list(DIR).orEmpty().filter { it.endsWith(".md") }.map { it.removeSuffix(".md") }.sorted()

    fun default(context: Context, name: String): String? =
        runCatching { context.assets.open("$DIR/$name.md").bufferedReader().use { it.readText() } }.getOrNull()

    fun isOverridden(context: Context, name: String) = File(userDir(context), "$name.md").isFile

    /** The user's copy when there is one, else the default. */
    fun read(context: Context, name: String): String =
        File(userDir(context), "$name.md").takeIf { it.isFile }?.readText() ?: default(context, name).orEmpty()

    fun save(context: Context, name: String, text: String) {
        userDir(context).mkdirs()
        File(userDir(context), "$name.md").writeText(text)
    }

    /** Back to the text shipped with the app. */
    fun reset(context: Context, name: String) = File(userDir(context), "$name.md").delete()

    /**
     * Renders the template [name] with [values]. An edited copy that does not parse falls back to the texts shipped with
     * the app, so a bad edit cannot leave the agent unable to answer.
     */
    fun render(context: Context, name: String, values: Map<String, Any?>): String = try {
        render(name, values) { read(context, it) }
    } catch (e: MustacheException) {
        Log.w(LOG_TAG, "Template '$name' failed with the edited files, using the defaults: ${e.message}")
        render(name, values) { default(context, it).orEmpty() }
    }

    /** Renders [name] reading every file, the template and its includes, through [load]. */
    internal fun render(name: String, values: Map<String, Any?>, load: (String) -> String): String {
        var includes = 0
        val compiler = Mustache.compiler()
            .escapeHTML(false)
            .emptyStringIsFalse(true)
            .defaultValue("")
            .withLoader { include ->
                if (++includes > MAX_INCLUDES) throw MustacheException("More than $MAX_INCLUDES includes: does '$include' include itself?")
                StringReader(load(include).trimEnd('\n') + "\n")
            }
        return compiler.compile(load(name)).execute(values).trim()
    }
}
