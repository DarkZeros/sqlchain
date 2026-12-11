package org.sqlchain.messenger.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.sqlchain.core.Document
import org.sqlchain.messenger.OCTET_STREAM
import org.sqlchain.messenger.b64
import org.sqlchain.messenger.fileDocument
import org.sqlchain.messenger.fitPicture
import org.sqlchain.messenger.renamed
import org.sqlchain.messenger.textDocument
import org.sqlchain.messenger.tooBig
import org.sqlchain.messenger.unb64
import java.io.ByteArrayOutputStream

/** A picked picture or file read into a document of at most [budget] bytes of data. Slow: not on
 *  the main thread. Throws IllegalArgumentException, with what to tell the person. */
object Picked {
    /** Pictures are decoded at most this large before they are made to fit. */
    private const val DECODE_SIDE = 1600

    /** A picture, shrunk to fit as WebP (about 800 pixels): its metadata (where it was taken)
     *  is left out. */
    fun picture(ctx: Context, uri: Uri, budget: Int): Document {
        val bitmap = decode(ctx, uri) ?: throw IllegalArgumentException("This picture cannot be read.")
        @Suppress("DEPRECATION")
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        try {
            val bytes = fitPicture(bitmap.width, bitmap.height, budget) { w, h, q ->
                val scaled = if (w == bitmap.width && h == bitmap.height) bitmap else Bitmap.createScaledBitmap(bitmap, w, h, true)
                try {
                    ByteArrayOutputStream().also { scaled.compress(format, q, it) }.toByteArray()
                } finally {
                    if (scaled !== bitmap) scaled.recycle()
                }
            } ?: throw IllegalArgumentException("This picture does not fit in ${formatBytes(budget.toLong())}, even made small.")
            return fileDocument("image/webp", renamed(nameOf(ctx, uri), "webp"), bytes)
        } finally {
            bitmap.recycle()
        }
    }

    /** A file as it is, if it fits; a picture that does not is shrunk; text stays text. */
    fun file(ctx: Context, uri: Uri, budget: Int): Document {
        val name = nameOf(ctx, uri)
        val type = ctx.contentResolver.getType(uri) ?: OCTET_STREAM
        val picture = type.startsWith("image/") && type != "image/svg+xml"
        val size = sizeOf(ctx, uri)
        if (size != null && size > budget) {
            if (picture) return picture(ctx, uri, budget)
            throw IllegalArgumentException(tooBig(name, size, budget))
        }
        val data = readUpTo(ctx, uri, budget)
            ?: if (picture) return picture(ctx, uri, budget) else throw IllegalArgumentException(tooBig(name, null, budget))
        return if (type == Document.TEXT) textDocument(String(data, Charsets.UTF_8), name) else fileDocument(type, name, data)
    }

    private fun decode(ctx: Context, uri: Uri): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= 28) {
            // Turned as the camera says (EXIF orientation).
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > DECODE_SIDE) {
                    val f = DECODE_SIDE.toDouble() / longest
                    d.setTargetSize(maxOf(1, (info.size.width * f).toInt()), maxOf(1, (info.size.height * f).toInt()))
                }
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= DECODE_SIDE) sample *= 2
            ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        }
    }.getOrNull()

    /** Its bytes; null if there are more than [limit]. */
    private fun readUpTo(ctx: Context, uri: Uri, limit: Int): ByteArray? {
        val input = ctx.contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("The file cannot be read.")
        input.use {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > limit) return null
            }
            return out.toByteArray()
        }
    }

    private fun nameOf(ctx: Context, uri: Uri): String =
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"

    private fun sizeOf(ctx: Context, uri: Uri): Long? =
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
        }.getOrNull()
}

/** What a document holds while it is edited: text, or a picture or file. Kept when the screen
 *  turns ([rememberDocDraft]). */
class DocDraft internal constructor(
    private val textState: MutableState<String>,
    private val nameState: MutableState<String>,
    private val fileState: MutableState<String>,        // a picture or file: the document, base64
) {
    var text: String by textState
    var error: String? by mutableStateOf(null)
    var reading: Boolean by mutableStateOf(false)
    private var cached: Pair<String, Document>? = null

    /** The picture or file it holds instead of text, if any. */
    val file: Document?
        get() {
            val f = fileState.value
            if (f.isEmpty()) return null
            cached?.let { if (it.first == f) return it.second }
            return runCatching { Document.decode(unb64(f)) }.getOrNull()?.also { cached = f to it }
        }

    /** Hold [d] (null: empty text). */
    fun take(d: Document?) {
        error = null
        if (d == null || d.isText) {
            textState.value = d?.text ?: ""
            nameState.value = d?.name ?: ""
            fileState.value = ""
        } else {
            fileState.value = b64(d.encode())
        }
    }

    /** Back to the text, leaving the picture or file. */
    fun toText() {
        fileState.value = ""
        error = null
    }

    fun document(): Document = file ?: textDocument(text, nameState.value)
}

/** A [DocDraft] that starts with [initial], afresh for each [key]. */
@Composable
fun rememberDocDraft(key: Any?, initial: Document?): DocDraft {
    val text = rememberSaveable(key) { mutableStateOf(initial?.takeIf { it.isText }?.text ?: "") }
    val name = rememberSaveable(key) { mutableStateOf(initial?.takeIf { it.isText }?.name ?: "") }
    val file = rememberSaveable(key) { mutableStateOf(initial?.takeIf { !it.isText }?.let { b64(it.encode()) } ?: "") }
    return remember(key, text, name, file) { DocDraft(text, name, file) }
}

/**
 * Edit a document: its text, or a picture or file in its place (at most [budget] bytes). [size]
 * of [max]: how much the whole document takes, shown as it nears the limit. [textField]: the text
 * field's own modifier (to fill a screen).
 */
@Composable
fun ColumnScope.DocEditor(
    draft: DocDraft, budget: Int, size: Int, max: Int, label: String,
    minLines: Int = 6, maxLines: Int = 14, textField: Modifier = Modifier.fillMaxWidth(),
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    fun read(uri: Uri?, how: (Context, Uri, Int) -> Document) {
        if (uri == null) return
        draft.reading = true
        draft.error = null
        scope.launch {
            try {
                draft.take(withContext(Dispatchers.IO) { how(ctx, uri, budget) })
            } catch (e: Exception) {
                draft.error = e.message ?: "The file cannot be read."
            } finally {
                draft.reading = false
            }
        }
    }
    val pickPicture = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { read(it, Picked::picture) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { read(it, Picked::file) }
    val over = size > max
    val file = draft.file
    if (file == null) {
        OutlinedTextField(
            draft.text, { draft.text = it }, label = { Text(label) }, minLines = minLines, maxLines = maxLines, modifier = textField,
            supportingText = {
                if (size > max * 3 / 4) {
                    Text("$size / $max bytes", color = if (over) MaterialTheme.colorScheme.error else Color.Unspecified)
                }
            },
        )
    } else {
        Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(8.dp)) { DocumentView(file, pictureHeight = 220) }
        }
        if (over) Text("$size / $max bytes", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = { pickPicture.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            enabled = !draft.reading,
        ) { Icon(AppIcons.Image, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Picture") }
        TextButton(onClick = { pickFile.launch(arrayOf("*/*")) }, enabled = !draft.reading) {
            Icon(AppIcons.Attach, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("File")
        }
        if (file != null) TextButton(onClick = draft::toText, enabled = !draft.reading) { Text("Text") }
        if (draft.reading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
    }
    draft.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
}

/** Save to a file the person chooses: input (file name, MIME type). */
private class SaveAs : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(input.second)
            .putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data?.takeIf { resultCode == Activity.RESULT_OK }
}

/** What a document holds: its text, its picture, or its file; a picture or file can be saved
 *  on the phone. [fallbackName]: the file name to suggest when it has none. */
@Composable
fun DocumentView(
    doc: Document, fallbackName: String = "document", pictureHeight: Int = 420,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
) {
    if (doc.isText) {
        SelectionContainer { Text(doc.text, style = textStyle) }
        return
    }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val save = rememberLauncherForActivityResult(SaveAs()) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { ctx.contentResolver.openOutputStream(uri)?.use { it.write(doc.data) } != null }.getOrDefault(false)
                }
                Toast.makeText(ctx, if (ok) "Saved." else "It could not be saved.", Toast.LENGTH_SHORT).show()
            }
        }
    }
    Column {
        if (doc.isImage) {
            val bitmap = remember(doc) {
                runCatching { BitmapFactory.decodeByteArray(doc.data, 0, doc.data.size)?.asImageBitmap() }.getOrNull()
            }
            if (bitmap != null) {
                Image(bitmap, doc.name.ifEmpty { "Picture" }, Modifier.fillMaxWidth().heightIn(max = pictureHeight.dp),
                    contentScale = ContentScale.Fit)
                Spacer(Modifier.size(4.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (doc.isImage) AppIcons.Image else AppIcons.File, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(doc.name.ifEmpty { if (doc.isImage) "Picture" else "File" }, style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${doc.type} · ${formatBytes(doc.data.size.toLong())}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { save.launch(doc.name.ifEmpty { fallbackName } to doc.type) }) {
                Icon(AppIcons.Download, "Save on the phone")
            }
        }
    }
}
