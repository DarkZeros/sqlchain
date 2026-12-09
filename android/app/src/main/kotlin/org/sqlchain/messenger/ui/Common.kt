package org.sqlchain.messenger.ui

import android.graphics.Bitmap
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** A QR code of [text], black on white. */
fun qrCode(text: String, size: Int = 512): ImageBitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
    val px = IntArray(size * size) { i -> if (m[i % size, i / size]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** "03ab12…9f3e" */
fun short(hex: String, n: Int = 6) = if (hex.length <= 2 * n + 1) hex else hex.take(n) + "…" + hex.takeLast(n)

/** A full date and time (details). */
fun formatTime(ms: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))

/** Hours and minutes, as under a message. */
fun formatClock(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))

/** As in a chat list: the time today, "Yesterday", the weekday this week, else the date. */
fun formatWhen(ms: Long, now: Long = System.currentTimeMillis()): String {
    val days = daysBetween(ms, now)
    return when {
        days == 0 -> formatClock(ms)
        days == 1 -> "Yesterday"
        days in 2..6 -> SimpleDateFormat("EEEE", Locale.getDefault()).format(Date(ms))
        else -> DateFormat.getDateInstance(DateFormat.SHORT).format(Date(ms))
    }
}

/** A date chip in a conversation: "Today", "Yesterday", or the date. */
fun formatDay(ms: Long, now: Long = System.currentTimeMillis()): String = when (daysBetween(ms, now)) {
    0 -> "Today"
    1 -> "Yesterday"
    else -> DateUtils.formatDateTime(null, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL)
}

fun dayOf(ms: Long): Int = Calendar.getInstance().apply { timeInMillis = ms }.let { it.get(Calendar.YEAR) * 1000 + it.get(Calendar.DAY_OF_YEAR) }

private fun daysBetween(ms: Long, now: Long): Int {
    val a = Calendar.getInstance().apply { timeInMillis = ms; set(Calendar.HOUR_OF_DAY, 12) }
    val b = Calendar.getInstance().apply { timeInMillis = now; set(Calendar.HOUR_OF_DAY, 12) }
    return ((b.timeInMillis - a.timeInMillis) / DateUtils.DAY_IN_MILLIS).toInt()
}

/** A count: block heights, exact numbers of credits ("1,234,567"). */
fun formatCount(n: Long): String = "%,d".format(n)

private val PREFIXES = listOf("", "k", "M", "G", "T", "P", "E")

/**
 * Credits in the unit that keeps them short, with at most three significant digits: "950 cr",
 * "1.5 kcr", "12.3 Mcr", "999 Mcr", "1 Gcr". Rounded down, so a balance never shows more than
 * there is.
 */
fun formatCredits(c: Long): String {
    if (c < 0) return "-" + formatCredits(if (c == Long.MIN_VALUE) Long.MAX_VALUE else -c)
    var k = 0
    while (k < PREFIXES.size - 1 && c / pow1000(k + 1) > 0) k++
    if (k == 0) return "$c cr"
    val whole = c / pow1000(k)
    val decimals = when { whole >= 100 -> 0; whole >= 10 -> 1; else -> 2 }
    val v = java.math.BigDecimal.valueOf(c).movePointLeft(3 * k).setScale(decimals, java.math.RoundingMode.DOWN)
    return v.stripTrailingZeros().toPlainString() + " ${PREFIXES[k]}cr"
}

private fun pow1000(k: Int): Long = (1..k).fold(1L) { a, _ -> a * 1000 }

/** "512 B", "2.3 KiB", "1.5 MiB". */
fun formatBytes(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> "%.1f KiB".format(Locale.ROOT, n / 1024.0)
    else -> "%.1f MiB".format(Locale.ROOT, n / (1024.0 * 1024))
}

private const val DAY_MS = 86_400_000.0
private val DURATION_UNITS = listOf("y" to 365.25 * DAY_MS, "mo" to 365.25 / 12 * DAY_MS, "d" to DAY_MS,
    "h" to DAY_MS / 24, "min" to DAY_MS / 1440)

/** A time span in its largest unit, with one decimal, rounded down: "1.5y", "3.2mo", "12.0d",
 *  "5.5h", "40.0min" ("mo": months of 30.4 days; "y": 365.25 days). */
fun formatDuration(ms: Double): String {
    val (unit, len) = DURATION_UNITS.firstOrNull { ms >= it.second } ?: DURATION_UNITS.last()
    val v = java.math.BigDecimal(ms / len).setScale(1, java.math.RoundingMode.DOWN)
    return "%,.1f%s".format(java.util.Locale.ROOT, v, unit)
}

/** What the storage rent costs and how long [available] credits pay it, at [blockRateMs] per
 *  block (null: not known yet). */
data class Rent(val perBlock: Long, val perDay: Long?, val lasts: String?)

fun rentOf(available: Long, rentPerBlock: Long, blockRateMs: Long?): Rent {
    if (rentPerBlock <= 0 || blockRateMs == null || blockRateMs <= 0) return Rent(rentPerBlock, null, null)
    val perDay = (rentPerBlock.toDouble() * DAY_MS / blockRateMs).toLong()
    return Rent(rentPerBlock, perDay, formatDuration((available / rentPerBlock).toDouble() * blockRateMs))
}

/** "Ana Lopez" → "AL"; "Account #42" → "42". */
fun initials(name: String): String {
    Regex("^Account #(\\d+)$").find(name)?.let { return it.groupValues[1].takeLast(3) }
    val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return words.take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "?" }
}

fun avatarColor(seed: Long): Color = AvatarColors[(abs(seed) % AvatarColors.size).toInt()]

/** A round avatar with initials, coloured by [seed] (an account number). */
@Composable
fun Avatar(name: String, seed: Long, size: Dp = 48.dp, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).clip(CircleShape).background(avatarColor(seed)),
        contentAlignment = Alignment.Center,
    ) {
        val text = initials(name)
        Text(
            text, color = Color.White, fontWeight = FontWeight.SemiBold,
            fontSize = (size.value * if (text.length > 2) 0.30f else 0.38f).sp, maxLines = 1,
        )
    }
}

/** A round icon on a tinted disc. */
@Composable
fun IconDisc(icon: ImageVector, tint: Color, size: Dp = 40.dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(CircleShape).background(tint.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(size * 0.55f))
    }
}

/** An empty list: an icon, a title, a line of help, and optionally an action under them. */
@Composable
fun EmptyState(icon: ImageVector, title: String, text: String, action: (@Composable () -> Unit)? = null) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            IconDisc(icon, MaterialTheme.colorScheme.primary, size = 88.dp)
            Spacer(Modifier.height(20.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(
                text, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (action != null) {
                Spacer(Modifier.height(20.dp))
                action()
            }
        }
    }
}

/** A section title in a settings-like list. */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 6.dp),
    )
}

/** The chat wallpaper: a quiet pattern of speech bubbles and chained blocks. */
fun Modifier.wallpaper(base: Color, doodle: Color): Modifier = this.background(base).drawBehind {
    val tile = 96.dp.toPx()
    val stroke = Stroke(width = 1.4.dp.toPx())
    val u = 1.dp.toPx()
    var row = 0
    var y = 0f
    while (y < size.height + tile) {
        var x = if (row % 2 == 0) 0f else tile / 2
        while (x < size.width + tile) {
            // a bubble
            drawRoundRect(doodle, Offset(x + 10 * u, y + 12 * u), Size(26 * u, 18 * u), CornerRadius(6 * u), style = stroke)
            drawLine(doodle, Offset(x + 16 * u, y + 30 * u), Offset(x + 13 * u, y + 36 * u), strokeWidth = stroke.width)
            // three chained blocks
            for (i in 0..2) {
                drawRect(doodle, Offset(x + 50 * u + i * 12 * u, y + 52 * u), Size(8 * u, 8 * u), style = stroke)
            }
            drawLine(doodle, Offset(x + 58 * u, y + 56 * u), Offset(x + 62 * u, y + 56 * u), strokeWidth = stroke.width)
            drawLine(doodle, Offset(x + 70 * u, y + 56 * u), Offset(x + 74 * u, y + 56 * u), strokeWidth = stroke.width)
            // a key-ish circle and a dot
            drawCircle(doodle, 5 * u, Offset(x + 22 * u, y + 70 * u), style = stroke)
            drawCircle(doodle, 1.6f * u, Offset(x + 70 * u, y + 20 * u))
            x += tile
        }
        y += tile * 0.75f
        row++
    }
}

/** A small rounded label. */
@Composable
fun Pill(text: String, color: Color, onColor: Color, modifier: Modifier = Modifier) {
    Box(
        modifier.clip(RoundedCornerShape(50)).background(color).padding(horizontal = 10.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = onColor, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

/** Longest notes kept for a contact or for yourself: they fit in one record (Vault.MAX_CONTENT). */
const val MAX_NOTES = 4000

/** A name and notes: a contact's, or your own. They are kept on the chain, encrypted. */
@Composable
fun EditDetailsDialog(
    title: String, name: String, notes: String, help: String,
    onSave: (name: String, notes: String) -> Unit, close: () -> Unit,
) {
    var n by remember { mutableStateOf(name) }
    var o by remember { mutableStateOf(notes) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(n, { n = it.take(100) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    o, { o = it.take(MAX_NOTES) }, label = { Text("Notes") }, minLines = 3, maxLines = 8,
                    modifier = Modifier.fillMaxWidth(), supportingText = { Text(help) },
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(n, o); close() }) { Text("Save") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

/** How much later than a check is due the node may answer before the top line says so. */
const val LATE_MS = 10_000L

/** Online: the last check of the node succeeded, and a newer one is not over [LATE_MS] late. */
fun isOnline(lastOkMs: Long?, failed: Boolean, checkEveryMs: Long, now: Long): Boolean =
    lastOkMs != null && !failed && now - lastOkMs <= checkEveryMs + LATE_MS

/** The top line's word on the connection: "online", or when the node last answered. */
fun connectionLabel(lastOkMs: Long?, failed: Boolean, checkEveryMs: Long, now: Long): String = when {
    isOnline(lastOkMs, failed, checkEveryMs, now) -> "online"
    lastOkMs == null -> if (failed) "not connected" else "connecting…"
    else -> "last connected ${formatAgo(now - lastOkMs)}"
}

/** "25 s ago", "3 min ago", "2 h ago", "4 d ago": whole units, rounded down. */
fun formatAgo(ms: Long): String {
    val s = maxOf(0L, ms / 1000)
    return when {
        s < 60 -> "$s s ago"
        s < 3600 -> "${s / 60} min ago"
        s < 86_400 -> "${s / 3600} h ago"
        else -> "${s / 86_400} d ago"
    }
}
