package org.sqlchain.messenger.ui

import android.graphics.Bitmap
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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

fun formatCredits(c: Long): String = "%,d".format(c)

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
