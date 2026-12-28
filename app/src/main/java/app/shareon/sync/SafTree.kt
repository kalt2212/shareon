package app.shareon.sync

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.shareon.core.verifyCopySize
import androidx.documentfile.provider.DocumentFile
import app.shareon.core.L
import app.shareon.core.LocalTree
import app.shareon.core.LocalReplacementException
import app.shareon.core.Paths
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** A folder the user picked with the system picker (Storage Access Framework), seen as a [LocalTree]. */
class SafTree(private val context: Context, treeUri: Uri) : LocalTree {
    override val stateIdentity: String = treeUri.toString()
    private val root = DocumentFile.fromTreeUri(context, treeUri) ?: throw FileNotFoundException(L.t("carpeta no disponible", "folder not available"))
    private val cache = HashMap<String, DocumentFile>()

    private fun find(path: String): DocumentFile? {
        val p = Paths.normalize(path)
        if (p.isEmpty()) return root
        cache[p]?.let { return it }
        val parent = find(Paths.parent(p)) ?: return null
        return parent.findFile(Paths.name(p))?.also { cache[p] = it }
    }

    override fun list(path: String): List<LocalTree.Item> = (find(path) ?: throw FileNotFoundException(path)).listFiles()
        .mapNotNull { f ->
            val name = f.name ?: return@mapNotNull null
            if (!Paths.isValidName(name)) return@mapNotNull null
            // Reserved recovery/staging documents are never mirrored back to a server.
            if (name.startsWith(".shareon-sync-")) return@mapNotNull null
            cache[Paths.join(path, name)] = f
            LocalTree.Item(name, f.isDirectory, if (f.isDirectory) 0 else f.length(), f.lastModified())
        }

    override fun open(path: String): InputStream =
        context.contentResolver.openInputStream((find(path) ?: throw FileNotFoundException(path)).uri) ?: throw FileNotFoundException(path)

    override fun create(path: String): OutputStream {
        val p = Paths.normalize(path)
        val file = find(p) ?: (find(Paths.parent(p)) ?: throw FileNotFoundException(Paths.parent(p)))
            .createFile("application/octet-stream", Paths.name(p))?.also { cache[p] = it }
            ?: throw FileNotFoundException(p)
        return context.contentResolver.openOutputStream(file.uri, "wt") ?: throw FileNotFoundException(p)
    }

    /** Provider renames are not a transaction: retain the old document until the new one is in place. */
    override fun replace(path: String, write: (OutputStream) -> Unit) = replaceChecked(path, null, write)

    override fun replaceChecked(path: String, expected: Long?, write: (OutputStream) -> Unit) {
        val p = Paths.normalize(path)
        val name = Paths.name(p)
        val parent = find(Paths.parent(p)) ?: throw FileNotFoundException(Paths.parent(p))
        val staged = parent.createFile("application/octet-stream", ".shareon-sync-part-${UUID.randomUUID()}")
            ?: throw LocalReplacementException(L.t("No se pudo crear el temporal; original sin tocar", "Couldn't create staging; original untouched"))
        var backup: DocumentFile? = null
        var committed = false
        try {
            (context.contentResolver.openOutputStream(staged.uri, "wt") ?: throw FileNotFoundException(p)).use(write)
            if (expected != null) {
                // DocumentFile.length() conflates unavailable metadata and a genuine empty file.
                val size = context.contentResolver.query(staged.uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                    val column = it.getColumnIndex(OpenableColumns.SIZE)
                    if (column >= 0 && it.moveToFirst() && !it.isNull(column)) it.getLong(column) else null
                }
                verifyCopySize(expected, size)
            }
            parent.findFile(name)?.let { original ->
                val recovery = ".shareon-sync-backup-${UUID.randomUUID()}"
                if (!original.renameTo(recovery) || original.name != recovery) {
                    throw LocalReplacementException(L.t("El proveedor no permite conservar el original; retenido como ${original.name ?: name}", "Provider can't preserve the original; retained as ${original.name ?: name}"))
                }
                backup = original
                cache.clear() // renameTo may change the URI.
            }
            try {
                if (!staged.renameTo(name) || staged.name != name) {
                    throw LocalReplacementException(L.t("El proveedor no permite completar la sustitución", "Provider can't complete replacement"))
                }
                committed = true
            } catch (failure: Exception) {
                backup?.let { original ->
                    if (!original.renameTo(name) || original.name != name) {
                        throw LocalReplacementException(L.t("Recupera el original conservado en ${original.name}", "Recover the original retained in ${original.name}"), failure)
                    }
                    backup = null
                }
                throw failure
            }
            backup?.let { original ->
                if (!original.delete()) throw LocalReplacementException(L.t("Copia nueva guardada; respaldo conservado en ${original.name}", "New copy saved; backup retained in ${original.name}"))
                backup = null
            }
        } finally {
            cache.clear()
            if (!committed) staged.delete()
        }
    }

    override fun mkdir(path: String) {
        val p = Paths.normalize(path)
        if (find(p) != null) return
        (find(Paths.parent(p)) ?: throw FileNotFoundException(Paths.parent(p))).createDirectory(Paths.name(p))?.also { cache[p] = it }
            ?: throw FileNotFoundException(p)
    }

    override fun stat(path: String): LocalTree.Item? {
        cache.remove(Paths.normalize(path))   // sizes/dates must be fresh after a write
        val f = find(path) ?: return null
        return LocalTree.Item(f.name ?: Paths.name(path), f.isDirectory, if (f.isDirectory) 0 else f.length(), f.lastModified())
    }
}
