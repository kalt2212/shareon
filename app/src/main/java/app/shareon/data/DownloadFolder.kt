package app.shareon.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import app.shareon.core.L
import java.io.FileNotFoundException

/** The phone folder that receives a group of downloads. It only adds documents. Call it off the main thread. */
class DownloadFolder(private val resolver: ContentResolver, private val tree: Uri) {
    private fun unavailable(): Nothing = throw FileNotFoundException(L.t("carpeta no disponible", "folder not available"))

    /** Lowercase, because shared storage ignores case. */
    fun takenNames(): MutableSet<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val names = mutableSetOf<String>()
        val cursor = resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null) ?: unavailable()
        cursor.use { c -> while (c.moveToNext()) if (!c.isNull(0)) names += c.getString(0).lowercase() }
        return names
    }

    /** Creates an empty document. If [name] appeared meanwhile, the provider picks another one instead of overwriting. */
    fun create(name: String): Uri {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        // A type that doesn't match the extension makes Android add a second one ("notes.log.txt").
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        return DocumentsContract.createDocument(resolver, parent, mime, name) ?: unavailable()
    }

    /** Removes a document made by [create] whose download failed. Best effort. */
    fun discard(document: Uri) { runCatching { DocumentsContract.deleteDocument(resolver, document) } }
}
