package app.shareon.data

import app.shareon.core.L
import java.io.File

data class OfflineFile(val connId: String, val connName: String, val remotePath: String, val file: File)

/** Copies kept inside the app sandbox (files/offline/<connId>/<path>). Not visible to other apps. */
class OfflineStore(private val root: File) {

    /**
     * Local file for a remote path. The remote path comes from the server; even though the core layer drops
     * ".." segments, the result is checked to stay under [root] (defence in depth against path traversal).
     */
    fun fileFor(connId: String, remotePath: String): File = SafeFiles.under(File(root, safe(connId)), remotePath)

    fun has(connId: String, remotePath: String) = runCatching { fileFor(connId, remotePath).isFile }.getOrDefault(false)

    fun list(names: Map<String, String>): List<OfflineFile> =
        root.listFiles().orEmpty().filter { it.isDirectory }.flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") }.map { f ->
                OfflineFile(dir.name, names[dir.name] ?: dir.name, f.relativeTo(dir).invariantSeparatorsPath, f)
            }
        }.sortedBy { it.remotePath.lowercase() }

    fun delete(f: OfflineFile) {
        f.file.delete()
        var p = f.file.parentFile
        while (p != null && p != root && p.listFiles().isNullOrEmpty()) { p.delete(); p = p.parentFile }
    }

    fun deleteConnection(connId: String) = File(root, safe(connId)).deleteRecursively()

    companion object {
        fun safe(id: String) = id.replace(Regex("[^A-Za-z0-9._-]"), "_").let { if (it == "." || it == "..") "_" else it }
    }
}

object SafeFiles {
    /** [base]/[relative] guaranteed to stay inside [base]; throws IllegalArgumentException otherwise. */
    fun under(base: File, relative: String): File {
        val clean = app.shareon.core.Paths.normalize(relative)
        val f = File(base, clean)
        val b = base.canonicalPath + File.separator
        require(f.canonicalPath.startsWith(b) || f.canonicalPath == base.canonicalPath) { L.t("Ruta no válida", "Invalid path") }
        return f
    }
}
