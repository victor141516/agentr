package com.agentr.skills

import android.content.Context
import com.agentr.AppGraph
import com.agentr.core.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * The public skills.sh directory: `GET /api/search?q=` lists skills (id "owner/repo/skill", installs) and
 * `GET /api/download/<id>` returns every file of the skill as JSON ({"files":[{"path","contents"}]}).
 */
object SkillsSh {
    private const val BASE = "https://skills.sh"

    data class Result(val id: String, val name: String, val source: String, val installs: Long)

    suspend fun search(graph: AppGraph, query: String, limit: Int = 20): List<Result> = withContext(Dispatchers.IO) {
        val url = "$BASE/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query).addQueryParameter("limit", limit.coerceIn(1, 50).toString()).build()
        val json = get(graph, url.toString())
        (json["skills"] as? JsonArray).orEmpty().mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
            val id = s("id") ?: return@mapNotNull null
            Result(id, s("name") ?: s("skillId") ?: id.substringAfterLast('/'), s("source").orEmpty(), (o["installs"] as? JsonPrimitive)?.longOrNull ?: 0)
        }
    }

    /** Downloads [id] ("owner/repo/skill") into the global skills folder. Returns the installed skill's name. */
    suspend fun install(context: Context, graph: AppGraph, id: String): String = withContext(Dispatchers.IO) {
        val clean = id.trim().removePrefix("$BASE/").trim('/')
        require(Regex("^[^/\\s]+/[^/\\s]+/[^/\\s]+$").matches(clean) || Regex("^[^/\\s]+/[^/\\s]+$").matches(clean)) {
            "El identificador debe ser propietario/repositorio/skill, por ejemplo vercel-labs/agent-skills/web-design-guidelines"
        }
        val json = get(graph, "$BASE/api/download/$clean")
        val files = (json["files"] as? JsonArray).orEmpty().mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val path = (o["path"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val contents = (o["contents"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            path to contents
        }
        val skillMd = files.firstOrNull { it.first == "SKILL.md" } ?: throw IOException("La skill no tiene SKILL.md.")
        val fm = Skills.parseFrontmatter(skillMd.second)
        val name = fm["name"]?.takeIf { Skills.validName(it) } ?: Skills.slug(clean.substringAfterLast('/'))
        val dir = File(Skills.globalDir(context), name)
        dir.deleteRecursively()
        for ((path, contents) in files) {
            val target = File(dir, path).canonicalFile
            if (!target.path.startsWith(dir.canonicalPath + File.separator)) continue // no escaping the folder
            target.parentFile?.mkdirs()
            target.writeText(contents)
        }
        File(dir, ".source").writeText(clean)
        name
    }

    private fun get(graph: AppGraph, url: String): JsonObject {
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        graph.http.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) throw IOException("skills.sh respondió ${response.code}")
            return runCatching { AppJson.parseToJsonElement(body).jsonObject }.getOrElse {
                throw IOException("Respuesta inesperada de skills.sh")
            }
        }
    }
}
