package com.agentr.backup

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.app.backup.FullBackupDataOutput
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Android's backup to the user's Google account (Auto Backup), restored when the app is installed on a new phone or
 * reinstalled. Chooses what goes in so it fits the 25 MB quota:
 * - conversations, zipped together (JSON compresses several times); if they still do not fit, the oldest are left out;
 * - memory, routines, skills, edited agent instructions and settings;
 * - never: credentials (tokens, API keys, PIN: `no_backup/`, encrypted with a Keystore key that does not leave the
 *   phone), attached images and delivered files (`media/`, `shared/`), caches, shell logs, WorkManager's database.
 * After a restore the user signs in again; conversations show their text, images that were not copied are missing.
 */
class AgentrBackupAgent : BackupAgent() {

    // Key/value backup is not used (fullBackupOnly in the manifest).
    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput?, newState: ParcelFileDescriptor?) = Unit
    override fun onRestore(data: BackupDataInput?, appVersionCode: Int, newState: ParcelFileDescriptor?) = Unit

    override fun onFullBackup(data: FullBackupDataOutput) {
        val staging = File(filesDir, STAGING).apply { deleteRecursively(); mkdirs() }
        try {
            val small = buildList {
                File(filesDir, "memory.json").takeIf { it.isFile }?.let(::add)
                File(filesDir, "routines.json").takeIf { it.isFile }?.let(::add)
                File(filesDir, "datastore").listFiles()?.filter { it.isFile }?.let(::addAll)
                File(filesDir, "prompt").walkTopDown().filter { it.isFile }.forEach(::add)
                File(filesDir, "skills").walkTopDown().filter { it.isFile }.forEach(::add)
                File(dataDir, "shared_prefs/agent_overlay.xml").takeIf { it.isFile }?.let(::add)
            }
            val smallBytes = small.sumOf { it.length() }
            // Leave room for the archive's own overhead.
            val budget = (data.quota - smallBytes - MARGIN).coerceAtLeast(0)
            val conversations = File(filesDir, "conversations").listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty().toList()
            val zip = File(staging, ARCHIVE)
            val kept = writeConversations(conversations, zip, budget)
            Log.i(TAG, "Backup: ${kept}/${conversations.size} conversations (${zip.length() / 1024} KB zipped), ${small.size} other files")
            if (kept > 0) fullBackupFile(zip, data)
            small.forEach { fullBackupFile(it, data) }
        } catch (e: Exception) {
            Log.w(TAG, "Backup failed", e)
            throw e
        }
    }

    /**
     * Zips the newest conversations that fit in [budget] bytes compressed, dropping the oldest when needed. Returns how
     * many went in.
     */
    private fun writeConversations(files: List<File>, zip: File, budget: Long): Int {
        val newestFirst = files.sortedByDescending { it.lastModified() }
        var count = newestFirst.size
        while (count > 0) {
            zip.delete()
            ZipOutputStream(zip.outputStream().buffered()).use { out ->
                out.setLevel(9)
                newestFirst.take(count).forEach { f ->
                    out.putNextEntry(ZipEntry(f.name).apply { time = f.lastModified() })
                    f.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
            if (zip.length() <= budget) return count
            // Over the quota: drop the oldest tenth (at least one) and try again.
            count -= (count / 10).coerceAtLeast(1)
        }
        zip.delete()
        return 0
    }

    /** The restored archive becomes the conversation files again (without replacing newer ones already there). */
    override fun onRestoreFinished() {
        val staging = File(filesDir, STAGING)
        val zip = File(staging, ARCHIVE)
        if (zip.isFile) {
            val dir = File(filesDir, "conversations").apply { mkdirs() }
            var restored = 0
            runCatching {
                ZipInputStream(zip.inputStream().buffered()).use { input ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        val name = File(entry.name).name
                        if (entry.isDirectory || !name.endsWith(".json")) continue
                        val target = File(dir, name)
                        if (target.exists() && target.lastModified() >= entry.time) continue
                        target.outputStream().use { input.copyTo(it) }
                        if (entry.time > 0) target.setLastModified(entry.time)
                        restored++
                    }
                }
            }.onFailure { Log.w(TAG, "Restoring conversations failed", it) }
            Log.i(TAG, "Restore: $restored conversations")
        }
        staging.deleteRecursively()
    }

    private companion object {
        const val TAG = "AgentrBackup"
        const val STAGING = "backup-staging"
        const val ARCHIVE = "conversations.zip"
        /** Headroom under the quota for the other files' tar headers. */
        const val MARGIN = 512 * 1024L
    }
}
