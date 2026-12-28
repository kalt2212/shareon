package app.shareon.ui

import app.shareon.core.L
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PreviewScreen(vm: AppViewModel, s: Screen.Preview) {
    val managed by vm.managed.collectAsState()
    val export = managed.policy.allowExport
    val name = s.file.name
    val kind = previewKind(name)
    val openExternal = { vm.requestExternalOpen(s.file, name) }

    Scaffold(topBar = {
        TopAppBar(
            navigationIcon = { IconButton(onClick = { vm.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = L.t("Atrás", "Back")) } },
            title = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            actions = {
                if (export) {
                    IconButton(onClick = { vm.requestExternalOpen(s.file, name) }) { Icon(Icons.Outlined.OpenInNew, contentDescription = L.t("Abrir con otra app", "Open in another app")) }
                    IconButton(onClick = { vm.shareLocal(s.file, name) }) { Icon(Icons.Outlined.Share, contentDescription = L.t("Compartir", "Share")) }
                }
            },
        )
    }) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when (kind) {
                PreviewKind.IMAGE -> ImagePreview(s.file, export, openExternal)
                PreviewKind.TEXT -> TextPreview(s.file, selectable = export)
                PreviewKind.PDF -> PdfPreview(s.file, export, openExternal)
                PreviewKind.NONE -> NoPreview(export, openExternal)
            }
        }
    }
    if (kind == PreviewKind.NONE && export) LaunchedEffect(s.file) { vm.requestExternalOpen(s.file, name) }
}

@Composable
private fun Loading() = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

@Composable
private fun ImagePreview(f: File, export: Boolean, onOpen: () -> Unit) {
    // decodeFile returns null when it cannot decode: "finished without an image" must not look like "still loading".
    var loaded by remember(f) { mutableStateOf(false) }
    val bmp by produceState<Bitmap?>(null, f) {
        value = withContext(Dispatchers.IO) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            var sample = 1
            while (o.outWidth / sample > 2048 || o.outHeight / sample > 2048) sample *= 2
            BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
        }
        loaded = true
    }
    val b = bmp
    if (b == null) { if (loaded) NoPreview(export, onOpen) else Loading() } else Image(b.asImageBitmap(), contentDescription = f.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().background(Color.Black))
}

@Composable
private fun TextPreview(f: File, selectable: Boolean) {
    val text by produceState<String?>(null, f) {
        value = withContext(Dispatchers.IO) {
            val max = 512 * 1024
            val bytes = f.inputStream().use { it.readNBytesCompat(max) }
            decodePreviewText(bytes, f.length() > max)
        }
    }
    val t = text ?: return Loading()
    val body = @Composable {
        Text(t, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp))
    }
    // Copy/paste is a way out of the app: only allowed when export is allowed.
    if (selectable) SelectionContainer { body() } else body()
}

/** Strict UTF-8 (without BOM); if the bytes are not UTF-8, Windows-1252. A truncated preview drops a cut-off UTF-8 character and gets the 512 KB notice. */
internal fun decodePreviewText(bytes: ByteArray, truncated: Boolean): String {
    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(if (truncated) trimIncompleteUtf8Tail(bytes) else bytes))
            .toString().removePrefix("\uFEFF")
    } catch (e: CharacterCodingException) {
        String(bytes, Charset.forName("windows-1252"))
    }
    return text + if (truncated) L.t("\n\n… (vista previa limitada a 512 KB)", "\n\n… (preview limited to 512 KB)") else ""
}

/** Cuts a UTF-8 sequence that the 512 KB limit left incomplete at the end. */
private fun trimIncompleteUtf8Tail(bytes: ByteArray): ByteArray {
    for (back in 1..minOf(3, bytes.size)) {
        val b = bytes[bytes.size - back].toInt() and 0xFF
        if (b and 0xC0 == 0x80) continue // continuation byte: keep looking for the lead byte
        val len = when { b >= 0xF0 -> 4; b >= 0xE0 -> 3; b >= 0xC0 -> 2; else -> 1 }
        return if (len > back) bytes.copyOf(bytes.size - back) else bytes
    }
    return bytes
}

private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (out.size() < n) {
        val r = read(buf, 0, minOf(buf.size, n - out.size()))
        if (r < 0) break
        out.write(buf, 0, r)
    }
    return out.toByteArray()
}

@Composable
private fun PdfPreview(f: File, export: Boolean, onOpen: () -> Unit) {
    val holder = remember(f) {
        runCatching {
            val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            try { fd to PdfRenderer(fd) } catch (t: Throwable) { fd.close(); throw t }
        }.getOrNull()
    }
    DisposableEffect(holder) { onDispose { holder?.let { runCatching { it.second.close(); it.first.close() } } } }
    if (holder == null) { NoPreview(export, onOpen); return }
    val renderer = holder.second
    val lock = remember { Any() }
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant)) {
        val widthPx = with(LocalDensity.current) { maxWidth.toPx().toInt() }.coerceAtMost(2000)
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(renderer.pageCount) { i ->
                val ratio = remember(i) { synchronized(lock) { renderer.openPage(i).use { it.height.toFloat() / it.width } } }
                val page by produceState<Bitmap?>(null, i, widthPx) {
                    value = withContext(Dispatchers.IO) {
                        synchronized(lock) {
                            renderer.openPage(i).use { p ->
                                val h = (widthPx * p.height.toFloat() / p.width).toInt().coerceAtLeast(1)
                                Bitmap.createBitmap(widthPx, h, Bitmap.Config.ARGB_8888).also {
                                    it.eraseColor(AColor.WHITE)
                                    p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                }
                            }
                        }
                    }
                }
                val b = page
                Box(Modifier.fillMaxWidth().aspectRatio(1f / ratio).background(Color.White), contentAlignment = Alignment.Center) {
                    if (b == null) CircularProgressIndicator() else Image(b.asImageBitmap(), contentDescription = L.t("Página ${i + 1} de ${renderer.pageCount}", "Page ${i + 1} of ${renderer.pageCount}"), modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun NoPreview(export: Boolean, onOpen: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            if (export) L.t("No hay vista previa para este tipo de archivo. Ábrelo con otra app.", "No preview for this file type. Open it in another app.")
            else L.t("No hay vista previa para este tipo de archivo y tu empresa no permite abrirlo en otras apps.", "No preview for this file type, and your organization doesn't allow opening it in other apps."),
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge,
        )
        if (export) { Spacer(Modifier.height(16.dp)); Button(onClick = onOpen) { Text(L.t("Abrir con…", "Open with…")) } }
    }
}
