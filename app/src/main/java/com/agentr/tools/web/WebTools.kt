package com.agentr.tools.web

import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.agentr.device.DeviceCapabilities
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatBytes
import com.agentr.tools.int
import com.agentr.tools.bool
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.reqStr
import com.agentr.tools.schema
import com.agentr.tools.sharedStorageRoot
import com.agentr.tools.str
import com.agentr.tools.tool
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.nio.charset.Charset
import java.text.Normalizer
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

fun webTools(): List<AgentTool> = listOf(fetchUrl, webSearch, downloadFile)

private val WEB = ToolCategory.WEB

private const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Mobile Safari/537.36"
private const val MAX_BODY_BYTES = 4L * 1024 * 1024

// ---- HTTP -------------------------------------------------------------------------------------

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}

private fun request(url: String): Request {
    val parsed = (if (Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(url)) url else "https://$url").toHttpUrlOrNull()
        ?: fail("Invalid URL '$url'.")
    return Request.Builder()
        .url(parsed)
        .header("User-Agent", USER_AGENT)
        .header("Accept-Language", "${Locale.getDefault().toLanguageTag()},en;q=0.8")
        .build()
}

/** Executes [request]; network failures and HTTP errors become tool errors. */
private suspend fun ToolContext.execute(request: Request): Response {
    val response = try {
        graph.http.newCall(request).await()
    } catch (e: IOException) {
        fail("Network error fetching ${request.url}: ${e.message ?: e.javaClass.simpleName}")
    }
    if (!response.isSuccessful) {
        val snippet = runCatching { response.peekBody(2000).string() }.getOrDefault("")
        response.close()
        fail("HTTP ${response.code} for ${request.url}${if (snippet.isNotBlank()) ": ${htmlToText(snippet).second.ellipsize(500)}" else ""}")
    }
    return response
}

/** Body text (up to [MAX_BODY_BYTES]) and whether it was cut. */
private fun ResponseBody.readText(): Pair<String, Boolean> {
    val source = source()
    val complete = !source.request(MAX_BODY_BYTES + 1)
    val bytes = if (complete) source.readByteArray() else source.readByteArray(MAX_BODY_BYTES)
    val charset = contentType()?.charset() ?: sniffCharset(bytes) ?: Charsets.UTF_8
    return String(bytes, charset) to !complete
}

private fun sniffCharset(bytes: ByteArray): Charset? {
    val head = String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1)
    val name = Regex("<meta[^>]+charset=[\"']?([A-Za-z0-9_\\-]+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1) ?: return null
    return runCatching { Charset.forName(name) }.getOrNull()
}

// ---- HTML → text ------------------------------------------------------------------------------

private val namedEntities: Map<String, String> = buildMap {
    putAll(
        mapOf(
            "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "shy" to "",
            "ndash" to "–", "mdash" to "—", "hellip" to "…", "laquo" to "«", "raquo" to "»", "lsquo" to "‘",
            "rsquo" to "’", "ldquo" to "“", "rdquo" to "”", "bull" to "•", "middot" to "·", "copy" to "©",
            "reg" to "®", "trade" to "™", "euro" to "€", "pound" to "£", "yen" to "¥", "cent" to "¢", "deg" to "°",
            "times" to "×", "divide" to "÷", "iquest" to "¿", "iexcl" to "¡", "ordf" to "ª", "ordm" to "º",
            "sect" to "§", "para" to "¶", "plusmn" to "±", "frac12" to "½", "szlig" to "ß", "rarr" to "→", "larr" to "←",
            "aelig" to "æ", "AElig" to "Æ", "oslash" to "ø", "Oslash" to "Ø", "aring" to "å", "Aring" to "Å",
        ),
    )
    val marks = mapOf("acute" to '\u0301', "grave" to '\u0300', "circ" to '\u0302', "uml" to '\u0308', "tilde" to '\u0303', "cedil" to '\u0327')
    for (letter in "aeiouycnAEIOUYCN") for ((name, mark) in marks) {
        val composed = Normalizer.normalize("$letter$mark", Normalizer.Form.NFC)
        if (composed.length == 1) put("$letter$name", composed)
    }
}

private val entityRegex = Regex("&(#\\d{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z][a-zA-Z0-9]{1,31});")

internal fun decodeEntities(s: String): String = entityRegex.replace(s) { m ->
    val e = m.groupValues[1]
    val code = when {
        e.startsWith("#x") || e.startsWith("#X") -> e.drop(2).toIntOrNull(16)
        e.startsWith("#") -> e.drop(1).toIntOrNull()
        else -> return@replace namedEntities[e] ?: m.value
    }
    if (code != null && Character.isValidCodePoint(code) && code != 0) String(Character.toChars(code)) else m.value
}

private val ci = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
private val titleRegex = Regex("<title[^>]*>(.*?)</title>", ci)
private val commentRegex = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
private val invisibleRegex = Regex("<(script|style|noscript|svg|template|head|iframe)\\b.*?</\\1\\s*>", ci)
private val breakRegex = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val listItemRegex = Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE)
private val cellRegex = Regex("</t[dh]\\s*>", RegexOption.IGNORE_CASE)
private val blockRegex = Regex(
    "</?(p|div|section|article|header|footer|nav|aside|main|h[1-6]|tr|table|ul|ol|blockquote|pre|form|dl|dt|dd|figure|figcaption|hr)\\b[^>]*>",
    RegexOption.IGNORE_CASE,
)
private val tagRegex = Regex("<[^>]*>")
private val spacesRegex = Regex("[ \\t\\u00A0\\u200B\\r\\f]+")

/** Title (if any) and readable text of an HTML document. */
internal fun htmlToText(html: String): Pair<String?, String> {
    val title = titleRegex.find(html)?.groupValues?.get(1)?.let { decodeEntities(tagRegex.replace(it, "")).trim() }?.takeIf { it.isNotEmpty() }
    var s = commentRegex.replace(html, " ")
    s = invisibleRegex.replace(s, " ")
    s = breakRegex.replace(s, "\n")
    s = listItemRegex.replace(s, "\n• ")
    s = cellRegex.replace(s, " | ")
    s = blockRegex.replace(s, "\n")
    s = tagRegex.replace(s, "")
    s = decodeEntities(s)
    val text = buildString {
        var blank = true
        for (raw in s.lineSequence()) {
            val line = spacesRegex.replace(raw, " ").trim()
            if (line.isEmpty()) {
                if (!blank) append('\n')
                blank = true
            } else {
                append(line).append('\n')
                blank = false
            }
        }
    }.trim()
    return title to text
}

// ---- Tools ------------------------------------------------------------------------------------

private val fetchUrl = tool(
    name = "fetch_url",
    title = "Leer página web",
    category = WEB,
    description = "Download a web page or API response (HTTP GET, follows redirects). HTML is converted to readable text with its title; JSON and plain text are returned as-is. Use it to read articles, documentation or results found with web_search.",
    parameters = schema {
        string("url", "URL to fetch", required = true)
        integer("max_chars", "Maximum characters returned (default 20000)")
        integer("offset", "Skip this many characters of the extracted text (to continue a long page)")
        boolean("raw", "Return the raw HTML instead of extracted text")
    },
    summary = { a -> "Leer ${a.str("url")}" },
) { args ->
    val maxChars = (args.int("max_chars") ?: 20_000).coerceIn(500, 200_000)
    val offset = (args.int("offset") ?: 0).coerceAtLeast(0)
    val raw = args.bool("raw") ?: false
    val request = request(args.reqStr("url"))
    io {
        execute(request).use { response ->
            val body = response.body
            val type = body.contentType()
            val mime = type?.let { "${it.type}/${it.subtype}" }.orEmpty()
            val textual = type == null || type.type == "text" || mime.contains("json") || mime.contains("xml") || mime.contains("javascript")
            if (!textual) {
                return@io ok("${response.request.url} is $mime (${body.contentLength().takeIf { it >= 0 }?.let(::formatBytes) ?: "unknown size"}), not text. Use download_file to save it.")
            }
            val (content, cut) = try {
                body.readText()
            } catch (e: IOException) {
                fail("Network error reading ${request.url}: ${e.message}")
            }
            val isHtml = !raw && (mime.contains("html") || (type == null && content.trimStart().startsWith("<")))
            val (title, text) = if (isHtml) htmlToText(content) else null to content
            val slice = text.drop(offset)
            val shown = slice.take(maxChars)
            ok(buildString {
                append("URL: ${response.request.url}\n")
                title?.let { append("Title: $it\n") }
                append("\n").append(shown)
                if (slice.length > maxChars) append("\n\n… truncated: ${text.length} characters total; call again with offset=${offset + maxChars} to continue.")
                if (cut) append("\n\n(The response exceeded ${formatBytes(MAX_BODY_BYTES)} and was cut.)")
            })
        }
    }
}

private val resultLinkRegex = Regex("<a([^>]*class=\"[^\"]*\\bresult__a\\b[^\"]*\"[^>]*)>(.*?)</a>", ci)
private val hrefRegex = Regex("href=\"([^\"]*)\"")
private val snippetRegex = Regex("<(a|div|td)[^>]*class=\"[^\"]*\\bresult__snippet\\b[^\"]*\"[^>]*>(.*?)</\\1>", ci)

private fun inlineText(html: String) = spacesRegex.replace(decodeEntities(tagRegex.replace(html, "")), " ").trim()

/** Real target of a DuckDuckGo result link (`//duckduckgo.com/l/?uddg=<encoded>`). */
private fun resultUrl(href: String): String? {
    val decoded = decodeEntities(href)
    val absolute = if (decoded.startsWith("//")) "https:$decoded" else decoded
    val url = absolute.toHttpUrlOrNull() ?: return null
    if (url.host.endsWith("duckduckgo.com") && url.encodedPath == "/y.js") return null // ad
    return url.queryParameter("uddg") ?: absolute
}

private val webSearch = tool(
    name = "web_search",
    title = "Buscar en la web",
    category = WEB,
    description = "Search the web (DuckDuckGo) and get a list of results with title, URL and snippet. Then use fetch_url to read the most relevant pages.",
    parameters = schema {
        string("query", "Search query", required = true)
        integer("max_results", "Maximum results (default 8, max 25)")
        string("region", "Optional DuckDuckGo region code, e.g. es-es, us-en, mx-es")
    },
    summary = { a -> "Buscar en la web: ${a.str("query")}" },
) { args ->
    val query = args.reqStr("query")
    val max = (args.int("max_results") ?: 8).coerceIn(1, 25)
    val url = okhttp3.HttpUrl.Builder().scheme("https").host("html.duckduckgo.com").addPathSegment("html").addPathSegment("")
        .addQueryParameter("q", query)
        .apply { args.str("region")?.takeIf { it.isNotBlank() }?.let { addQueryParameter("kl", it) } }
        .build()
    io {
        val html = execute(request(url.toString())).use { r ->
            try { r.body.readText().first } catch (e: IOException) { fail("Network error reading search results: ${e.message}") }
        }
        val links = resultLinkRegex.findAll(html).toList()
        val results = links.mapIndexedNotNull { i, link ->
            val href = hrefRegex.find(link.groupValues[1])?.groupValues?.get(1) ?: return@mapIndexedNotNull null
            val target = resultUrl(href) ?: return@mapIndexedNotNull null
            val end = links.getOrNull(i + 1)?.range?.first ?: html.length
            val snippet = snippetRegex.find(html.substring(link.range.last + 1, end))?.groupValues?.get(2)?.let(::inlineText).orEmpty()
            Triple(inlineText(link.groupValues[2]), target, snippet)
        }.distinctBy { it.second }.take(max)
        if (results.isEmpty()) {
            if (html.contains("anomaly", ignoreCase = true) || html.contains("captcha", ignoreCase = true)) {
                fail("DuckDuckGo blocked the automated search (captcha). Try again later, or open https://duckduckgo.com/?q=${Uri.encode(query)} with open_url and read it with the screen tools.")
            }
            return@io ok("No results for '$query'.")
        }
        ok(results.mapIndexed { i, (title, link, snippet) ->
            "${i + 1}. $title\n   $link" + if (snippet.isNotEmpty()) "\n   $snippet" else ""
        }.joinToString("\n"))
    }
}

// ---- Download ---------------------------------------------------------------------------------

private fun fileNameFor(response: Response, explicit: String?): String {
    val fromHeader = response.header("Content-Disposition")?.let { cd ->
        Regex("filename\\*=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?: Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)
    }
    var name = (explicit?.takeIf { it.isNotBlank() } ?: fromHeader ?: response.request.url.pathSegments.lastOrNull { it.isNotBlank() } ?: "download")
        .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().take(150).ifEmpty { "download" }
    if (!name.contains('.')) {
        val type = response.body.contentType()
        MimeTypeMap.getSingleton().getExtensionFromMimeType(type?.let { "${it.type}/${it.subtype}" })?.let { name += ".$it" }
    }
    return name
}

private suspend fun copyStream(input: InputStream, output: OutputStream): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buffer)
        if (n < 0) break
        output.write(buffer, 0, n)
        total += n
    }
    return total
}

private fun uniqueFile(dir: File, name: String): File {
    var file = File(dir, name)
    val base = name.substringBeforeLast('.')
    val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
    var i = 1
    while (file.exists()) file = File(dir, "$base (${i++})$ext")
    return file
}

private val downloadFile = tool(
    name = "download_file",
    title = "Descargar archivo",
    category = WEB,
    description = "Download a file from a URL into the phone's public Download folder and return its path (usable with the file tools, view_image or open_url with a file viewer).",
    parameters = schema {
        string("url", "URL to download", required = true)
        string("filename", "File name to save as (default: from the server or URL)")
    },
    summary = { a -> "Descargar ${a.str("url")}" },
) { args ->
    val request = request(args.reqStr("url"))
    io {
        execute(request).use { response ->
            val name = fileNameFor(response, args.str("filename"))
            val body = response.body
            val mime = body.contentType()?.let { "${it.type}/${it.subtype}" } ?: "application/octet-stream"
            try {
                if (DeviceCapabilities.hasAllFilesAccess()) {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                    val file = uniqueFile(dir, name)
                    val size = try {
                        file.outputStream().use { copyStream(body.byteStream(), it) }
                    } catch (e: Throwable) {
                        file.delete()
                        throw e
                    }
                    return@io ok("Downloaded ${formatBytes(size)} to ${file.path}")
                }
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: fail("Android refused to create the download entry.")
                val size = try {
                    val out = resolver.openOutputStream(uri) ?: fail("Could not open the download file for writing.")
                    out.use { copyStream(body.byteStream(), it) }
                } catch (e: Throwable) {
                    resolver.delete(uri, null, null)
                    throw e
                }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                val finalName = resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: name
                ok("Downloaded ${formatBytes(size)} to ${File(File(sharedStorageRoot, Environment.DIRECTORY_DOWNLOADS), finalName).path} ($uri)")
            } catch (e: IOException) {
                fail("Download failed: ${e.message}")
            }
        }
    }
}
