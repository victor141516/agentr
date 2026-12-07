package com.agentr.tools.files

import com.agentr.device.PrivilegedShell
import com.agentr.tools.ToolContext
import java.io.File
import java.io.IOException

/** A file or folder as seen by an [Fs] backend. */
internal data class FsEntry(val path: String, val isDir: Boolean, val size: Long, val modified: Long) {
    val name: String get() = path.trimEnd('/').substringAfterLast('/')
    val parent: String get() = path.trimEnd('/').substringBeforeLast('/', "/").ifEmpty { "/" }
    val hidden: Boolean get() = name.startsWith(".")
}

/** File operations with the app's own permissions ([NativeFs]) or through the privileged shell ([ShellFs]). */
internal sealed interface Fs {
    val viaShell: Boolean
    suspend fun stat(path: String): FsEntry?
    /**
     * Entries below [dir] (not [dir] itself) up to [maxDepth] levels below it (0 = direct children). Hidden entries
     * (when [skipHidden]) and folders named in [skipDirs] are neither listed nor entered.
     */
    suspend fun walk(dir: String, maxDepth: Int, skipHidden: Boolean, skipDirs: Set<String> = emptySet()): List<FsEntry>
    suspend fun read(path: String): ByteArray
    /** Contents of several files; files that cannot be read are left out of the map. */
    suspend fun readMany(entries: List<FsEntry>): Map<String, ByteArray>
    /** Creates parent folders; without [append] the write is atomic (temporary file + rename). */
    suspend fun write(path: String, bytes: ByteArray, append: Boolean)
    suspend fun delete(path: String, recursive: Boolean)
    suspend fun move(from: String, to: String)
    suspend fun copy(from: String, to: String)
    suspend fun mkdirs(path: String)
}

internal object NativeFs : Fs {
    override val viaShell = false

    private fun entry(f: File) = FsEntry(f.absolutePath, f.isDirectory, if (f.isDirectory) 0 else f.length(), f.lastModified())

    override suspend fun stat(path: String): FsEntry? = File(path).takeIf { it.exists() }?.let(::entry)

    override suspend fun walk(dir: String, maxDepth: Int, skipHidden: Boolean, skipDirs: Set<String>): List<FsEntry> {
        val out = mutableListOf<FsEntry>()
        fun visit(folder: File, depth: Int) {
            val children = folder.listFiles() ?: return
            for (c in children.sortedBy { it.name }) {
                if (skipHidden && c.name.startsWith(".")) continue
                if (c.isDirectory && c.name in skipDirs) continue
                out += entry(c)
                if (c.isDirectory && depth < maxDepth) visit(c, depth + 1)
            }
        }
        visit(File(dir), 0)
        return out
    }

    override suspend fun read(path: String): ByteArray = File(path).readBytes()

    override suspend fun readMany(entries: List<FsEntry>): Map<String, ByteArray> =
        entries.mapNotNull { e -> runCatching { e.path to File(e.path).readBytes() }.getOrNull() }.toMap()

    override suspend fun write(path: String, bytes: ByteArray, append: Boolean) {
        val file = File(path)
        file.absoluteFile.parentFile?.mkdirs()
        if (append) { file.appendBytes(bytes); return }
        val tmp = File(file.absoluteFile.parentFile, ".${file.name}.agentr-tmp")
        try {
            tmp.writeBytes(bytes)
            if (file.exists()) runCatching { tmp.setExecutable(file.canExecute(), false) }
            if (!tmp.renameTo(file)) { file.writeBytes(bytes); tmp.delete() }
        } catch (e: IOException) {
            tmp.delete(); throw e
        }
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val f = File(path)
        val ok = if (recursive) f.deleteRecursively() else f.delete()
        if (!ok) throw IOException("could not delete (no permission or in use)")
    }

    override suspend fun move(from: String, to: String) {
        val src = File(from); val dst = File(to)
        dst.absoluteFile.parentFile?.mkdirs()
        if (src.renameTo(dst)) return
        if (!src.copyRecursively(dst, overwrite = true)) throw IOException("copy failed")
        src.deleteRecursively()
    }

    override suspend fun copy(from: String, to: String) {
        File(to).absoluteFile.parentFile?.mkdirs()
        if (!File(from).copyRecursively(File(to), overwrite = true)) throw IOException("copy failed")
    }

    override suspend fun mkdirs(path: String) {
        val f = File(path)
        if (!f.mkdirs() && !f.isDirectory) throw IOException("could not create folder")
    }
}

/** Runs coreutils/toybox commands through Shizuku (ADB shell user) or root. */
internal class ShellFs(private val shell: PrivilegedShell) : Fs {
    override val viaShell = true

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
    private fun parentOf(path: String) = path.trimEnd('/').substringBeforeLast('/', "/").ifEmpty { "/" }

    private suspend fun run(cmd: String, timeoutMs: Long = 60_000, input: ByteArray? = null): ByteArray =
        shell.execBytes(cmd, timeoutMs, input)

    private fun parse(out: ByteArray): List<FsEntry> = out.decodeToString().lineSequence().mapNotNull { line ->
        val p = line.split('|', limit = 4)
        if (p.size < 4) return@mapNotNull null
        val mode = p[0].toIntOrNull(16) ?: return@mapNotNull null
        val isDir = (mode and 0xF000) == 0x4000
        FsEntry(p[3], isDir, if (isDir) 0 else p[1].toLongOrNull() ?: 0, (p[2].toLongOrNull() ?: 0) * 1000)
    }.toList()

    override suspend fun stat(path: String): FsEntry? =
        parse(run("stat -L -c '%f|%s|%Y|%n' ${q(path)} 2>/dev/null; exit 0", 20_000)).firstOrNull()

    override suspend fun walk(dir: String, maxDepth: Int, skipHidden: Boolean, skipDirs: Set<String>): List<FsEntry> {
        val prunes = buildList {
            if (skipHidden) add("-name '.*'")
            if (skipDirs.isNotEmpty()) add("-type d \\( " + skipDirs.joinToString(" -o ") { "-name ${q(it)}" } + " \\)")
        }
        val prune = if (prunes.isEmpty()) "" else "\\( " + prunes.joinToString(" -o ") + " \\) -prune -o"
        val cmd = "find ${q(dir.trimEnd('/').ifEmpty { "/" })}/ -mindepth 1 -maxdepth ${maxDepth + 1} $prune " +
            "-exec stat -c '%f|%s|%Y|%n' {} + 2>/dev/null; exit 0"
        return parse(run(cmd, 180_000)).map { it.copy(path = it.path.replace("//", "/")) }.sortedBy { it.path }
    }

    override suspend fun read(path: String): ByteArray = run("cat ${q(path)}")

    override suspend fun readMany(entries: List<FsEntry>): Map<String, ByteArray> {
        val result = HashMap<String, ByteArray>()
        var batch = mutableListOf<FsEntry>()
        suspend fun flush() {
            if (batch.isEmpty()) return
            val bytes = runCatching { run("cat " + batch.joinToString(" ") { q(it.path) }, 120_000) }.getOrNull()
            if (bytes != null && bytes.size.toLong() == batch.sumOf { it.size }) {
                var off = 0
                for (e in batch) { result[e.path] = bytes.copyOfRange(off, off + e.size.toInt()); off += e.size.toInt() }
            } else {
                for (e in batch) runCatching { result[e.path] = read(e.path) }
            }
            batch = mutableListOf()
        }
        var chars = 0; var size = 0L
        for (e in entries) {
            if (batch.isNotEmpty() && (chars + e.path.length > 60_000 || size + e.size > 16L * 1024 * 1024)) { flush(); chars = 0; size = 0 }
            batch += e; chars += e.path.length + 3; size += e.size
        }
        flush()
        return result
    }

    override suspend fun write(path: String, bytes: ByteArray, append: Boolean) {
        val mk = "mkdir -p ${q(parentOf(path))}"
        if (append) { run("$mk && cat >> ${q(path)}", input = bytes); return }
        val tmp = parentOf(path).trimEnd('/') + "/." + path.substringAfterLast('/') + ".agentr-tmp"
        run("$mk && cat > ${q(tmp)} && { [ -x ${q(path)} ] && chmod +x ${q(tmp)}; mv -f ${q(tmp)} ${q(path)}; } || { rm -f ${q(tmp)}; exit 1; }", input = bytes)
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        run(if (recursive) "rm -rf ${q(path)}" else "if [ -d ${q(path)} ]; then rmdir ${q(path)}; else rm -f ${q(path)}; fi")
    }

    override suspend fun move(from: String, to: String) { run("mkdir -p ${q(parentOf(to))} && mv -f ${q(from)} ${q(to)}", 300_000) }

    override suspend fun copy(from: String, to: String) { run("mkdir -p ${q(parentOf(to))} && cp -rf ${q(from)} ${q(to)}", 300_000) }

    override suspend fun mkdirs(path: String) { run("mkdir -p ${q(path)}") }
}

/**
 * Picks the backend for [file]: the app's own access when it works, else the privileged shell (Shizuku/root) for
 * paths the app cannot see or write, e.g. /data/local/tmp. Without Shizuku or root it always returns [NativeFs].
 */
internal suspend fun ToolContext.fsFor(file: File, forWrite: Boolean = false): Fs {
    val shell = PrivilegedShell.available(context) ?: return NativeFs
    val f = file.absoluteFile
    if (f.exists()) {
        val readable = if (f.isDirectory) f.list() != null else f.canRead()
        return if (readable && (!forWrite || f.canWrite())) NativeFs else ShellFs(shell)
    }
    var p = f.parentFile
    while (p != null && !p.exists()) p = p.parentFile
    val ancestorOk = p != null && p.list() != null && (!forWrite || p.canWrite())
    if (ancestorOk) return NativeFs
    return ShellFs(shell)
}

/** Shell backend when available (for retrying a native failure), else null. */
internal fun ToolContext.shellFs(): Fs? = PrivilegedShell.available(context)?.let(::ShellFs)

/** Heuristic: NUL bytes or many control characters in the first 8 KB. */
internal fun looksBinary(bytes: ByteArray): Boolean {
    val n = minOf(bytes.size, 8192)
    if (n == 0) return false
    var control = 0
    for (i in 0 until n) {
        val b = bytes[i].toInt() and 0xFF
        if (b == 0) return true
        if (b < 9 || b in 14..31) control++
    }
    return control > n / 10
}
