package com.agentr.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import com.agentr.AppGraph
import com.agentr.BuildConfig
import com.agentr.core.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File

/**
 * Updates from GitHub releases (victor141516/agentr): the latest release's tag is compared with this build's version,
 * and its .apk asset is downloaded and handed to Android's package installer (the system asks the user to confirm).
 *
 * GitHub's REST API allows 60 unauthenticated requests per hour per IP; checks happen at most every [MIN_INTERVAL_MS]
 * (5 min, 12 per hour) and send the last ETag, so an unchanged release answers 304, which does not count.
 */
class AppUpdater(private val graph: AppGraph) {
    data class Release(val version: String, val tag: String, val notes: String, val apkUrl: String, val apkSize: Long, val htmlUrl: String)

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data class Available(val release: Release) : State
        data object UpToDate : State
        data class Downloading(val release: Release, val progress: Float) : State
        /** Installing through Shizuku: the app will be replaced and restarted in a few seconds. */
        data class Installing(val release: Release) : State
        data class Failed(val message: String) : State
    }

    /** A downloaded APK waiting to be handed to the system installer by the foreground screen ([UpdateHost]). */
    private val _readyApk = MutableStateFlow<File?>(null)
    val readyApk: StateFlow<File?> = _readyApk.asStateFlow()

    fun apkHandled() { _readyApk.value = null }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** The release to offer in the pop-up (null when nothing to show); cleared by "Not now" / "Skip". */
    private val _prompt = MutableStateFlow<Release?>(null)
    val prompt: StateFlow<Release?> = _prompt.asStateFlow()

    private val prefs get() = graph.app.getSharedPreferences("updates", Context.MODE_PRIVATE)

    /**
     * Checks GitHub unless it was checked less than 5 minutes ago ([force] ignores that, for the settings button).
     * Shows the pop-up when a newer version exists and the user did not skip it (a manual check shows it even then).
     */
    suspend fun check(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(KEY_LAST_CHECK, 0) < MIN_INTERVAL_MS) return
        if (_state.value is State.Checking || _state.value is State.Downloading) return
        _state.value = State.Checking
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
        val release = try {
            fetchLatest()
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed", e)
            _state.value = State.Failed(e.message ?: "No se pudo consultar GitHub.")
            return
        }
        if (release == null || !isNewer(release.version, BuildConfig.VERSION_NAME)) {
            _state.value = State.UpToDate
            return
        }
        _state.value = State.Available(release)
        if (force || prefs.getString(KEY_SKIPPED, null) != release.version) _prompt.value = release
    }

    /** "No ahora": hide it until the next check. */
    fun dismiss() {
        _prompt.value = null
    }

    /** "Saltar esta versión": do not offer this version again automatically (a manual check still does). */
    fun skip(release: Release) {
        prefs.edit().putString(KEY_SKIPPED, release.version).apply()
        _prompt.value = null
    }

    /** The latest release, or null when it has no APK. Uses the stored ETag; a 304 reuses the stored body. */
    private suspend fun fetchLatest(): Release? = withContext(Dispatchers.IO) {
        val etag = prefs.getString(KEY_ETAG, null)
        val req = Request.Builder().url(LATEST_URL)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "Agentr/${BuildConfig.VERSION_NAME}")
            .apply { if (etag != null && prefs.contains(KEY_BODY)) header("If-None-Match", etag) }
            .build()
        val body = graph.http.newCall(req).execute().use { r ->
            when {
                r.code == 304 -> prefs.getString(KEY_BODY, null) ?: error("Respuesta en caché perdida")
                r.code == 403 || r.code == 429 -> error("GitHub limita las consultas ahora mismo; se reintentará más tarde.")
                r.code == 404 -> return@withContext null
                !r.isSuccessful -> error("GitHub respondió ${r.code}.")
                else -> r.body!!.string().also { text ->
                    prefs.edit().putString(KEY_BODY, text).putString(KEY_ETAG, r.header("ETag")).apply()
                }
            }
        }
        parse(AppJson.parseToJsonElement(body).jsonObject)
    }

    private fun parse(o: JsonObject): Release? {
        if (o["draft"]?.jsonPrimitive?.contentOrNull == "true" || o["prerelease"]?.jsonPrimitive?.contentOrNull == "true") return null
        val tag = o["tag_name"]?.jsonPrimitive?.contentOrNull ?: return null
        val apk = (o["assets"] as? JsonArray).orEmpty().map { it.jsonObject }
            .firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull?.endsWith(".apk") == true } ?: return null
        return Release(
            version = tag.removePrefix("v").trim(),
            tag = tag,
            notes = o["body"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            apkUrl = apk["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return null,
            apkSize = apk["size"]?.jsonPrimitive?.longOrNull ?: 0,
            htmlUrl = o["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    /**
     * Downloads [release]'s APK (progress in [state]) and opens the system install confirmation. Android asks the
     * user once to allow Agentr to install apps; afterwards it only asks to confirm each update.
     */
    suspend fun install(release: Release) {
        _prompt.value = null
        _state.value = State.Downloading(release, 0f)
        try {
            val file = withContext(Dispatchers.IO) { download(release) }
            // With Shizuku, install silently (no confirmation); otherwise, or if that fails, the system installer.
            if (withContext(Dispatchers.IO) { installWithShizuku(file) }) {
                _state.value = State.Installing(release)
                return
            }
            // Opened by the visible activity: Android 14+ blocks starting the install screen from the background (a
            // PackageInstaller session's receiver), which left the update downloaded but never installed.
            _readyApk.value = file
            _state.value = State.Available(release)
        } catch (e: Exception) {
            Log.w(TAG, "Update failed", e)
            _state.value = State.Failed(e.message ?: "No se pudo descargar la actualización.")
        }
    }

    /**
     * Installs [apk] through Shizuku (ADB shell), with no confirmation. Installing replaces and kills this process, so
     * a detached script does it: copies the APK where the shell can read it, waits a moment, runs `pm install`,
     * relaunches Agentr and logs the result. Returns false when Shizuku is not available or the script could not start.
     */
    private suspend fun installWithShizuku(apk: File): Boolean {
        val shell = com.agentr.device.PrivilegedShell.available(graph.app) ?: return false
        return runCatching {
            val target = "/data/local/tmp/agentr-selfupdate.apk"
            shell.execBytes("cat > $target && chmod 644 $target", 60_000, apk.readBytes())
            // The copy must be whole before installing it.
            val size = shell.exec("stat -c %s $target", 5_000).stdout.trim().toLongOrNull()
            if (size != apk.length()) return false
            val pkg = graph.app.packageName
            val script = "/data/local/tmp/agentr-selfupdate.sh"
            val body = "sleep 1\n" +
                "pm install --user 0 -r $target > /data/local/tmp/agentr-selfupdate.log 2>&1\n" +
                "rm -f $target\n" +
                "monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1\n" +
                "rm -f $script\n"
            shell.execBytes("cat > $script", 10_000, body.toByteArray())
            shell.exec("setsid nohup sh $script >/dev/null 2>&1 &", 10_000).exitCode == 0
        }.onFailure { Log.w(TAG, "Shizuku install failed", it) }.getOrDefault(false)
    }

    /** [install] in the app's scope, so it outlives the screen or dialog that started it. */
    fun installInBackground(release: Release) {
        graph.scope.launch { install(release) }
    }

    private fun download(release: Release): File {
        val dir = File(graph.app.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "agentr-${release.version}.apk")
        graph.http.newCall(Request.Builder().url(release.apkUrl).header("User-Agent", "Agentr/${BuildConfig.VERSION_NAME}").build()).execute().use { r ->
            if (!r.isSuccessful) error("La descarga respondió ${r.code}.")
            val body = r.body!!
            val total = body.contentLength().takeIf { it > 0 } ?: release.apkSize
            body.byteStream().use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var read = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        if (total > 0) _state.value = State.Downloading(release, (read.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
        return file
    }

    /** The system installer for [apk] (it asks to allow Agentr to install apps the first time, then to confirm). */
    fun installIntent(apk: File): Intent {
        val uri = androidx.core.content.FileProvider.getUriForFile(graph.app, "${graph.app.packageName}.files", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** A PackageInstaller session; Android shows its own "Update this app?" dialog through [InstallReceiver]. */
    @Suppress("unused")
    private fun commit(apk: File) {
        val installer = graph.app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(graph.app.packageName)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("agentr.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; session.fsync(out) }
            val intent = Intent(graph.app, InstallReceiver::class.java)
            val pending = PendingIntent.getBroadcast(graph.app, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            session.commit(pending.intentSender)
        }
    }

    /** Receives the installer's status; when it needs the user's confirmation, opens the system dialog. */
    class InstallReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> Unit // the app restarts as the new version
                else -> Log.w(TAG, "Install failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
            }
        }
    }

    companion object {
        private const val TAG = "AppUpdater"
        const val LATEST_URL = "https://api.github.com/repos/victor141516/agentr/releases/latest"
        /** 5 minutes: below GitHub's 60 unauthenticated requests per hour (and 304s do not count). */
        const val MIN_INTERVAL_MS = 5 * 60_000L
        private const val KEY_LAST_CHECK = "last_check"
        private const val KEY_SKIPPED = "skipped_version"
        private const val KEY_ETAG = "etag"
        private const val KEY_BODY = "body"

        /** Compares dotted versions numerically ("0.10.0" > "0.9.1"); a missing part counts as 0. */
        fun isNewer(candidate: String, current: String): Boolean {
            fun parts(v: String) = v.substringBefore('-').split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
            val a = parts(candidate)
            val b = parts(current)
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }
    }
}
