package com.agentr.skills

import android.content.Context
import java.io.File

/**
 * Skills that come with the app (assets/skills/<name>/SKILL.md), copied to the global ones. A new version replaces the
 * copy only while the user has not touched it: an edited skill stays as it is, and a deleted one does not come back.
 */
object BundledSkills {
    private const val ASSETS = "skills"

    fun install(context: Context) {
        // Last text installed of each one, by name.
        val installed = context.getSharedPreferences("bundled_skills", Context.MODE_PRIVATE)
        for (name in context.assets.list(ASSETS).orEmpty()) {
            val bundled = context.assets.open("$ASSETS/$name/SKILL.md").use { it.readBytes().decodeToString() }
            val current = File(Skills.globalDir(context), "$name/SKILL.md").takeIf { it.isFile }?.readText()
            if (!shouldWrite(bundled, current, installed.getString(name, null))) continue
            Skills.saveGlobal(context, name, bundled)
            installed.edit().putString(name, bundled).apply()
        }
    }

    /** [current]: the text on the phone, null when there is none; [last]: what the app installed the last time, null if never. */
    fun shouldWrite(bundled: String, current: String?, last: String?): Boolean =
        if (last == null) current == null else current == last && bundled != last
}
