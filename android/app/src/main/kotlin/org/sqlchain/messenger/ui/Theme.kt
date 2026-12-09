package org.sqlchain.messenger.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Colours of the chat screens, beside Material's scheme. */
@Immutable
data class ChatColors(
    val bar: Color,             // top bars
    val onBar: Color,
    val bubbleOut: Color,
    val bubbleIn: Color,
    val onBubble: Color,
    val meta: Color,            // time under a message
    val wallpaper: Color,
    val doodle: Color,          // the wallpaper's pattern
    val tick: Color,            // "in a block"
    val unread: Color,          // unread counts, the send button
    val chip: Color,            // date chips
)

internal val Teal = Color(0xFF0B6E5F)
internal val Mint = Color(0xFF1FAE84)

private val Light = lightColorScheme(
    primary = Teal, onPrimary = Color.White,
    primaryContainer = Color(0xFFBDEFE2), onPrimaryContainer = Color(0xFF00201B),
    secondary = Mint, onSecondary = Color.White,
    secondaryContainer = Color(0xFFD5F6E7), onSecondaryContainer = Color(0xFF00210F),
    tertiary = Color(0xFF2F7FC1), onTertiary = Color.White,
    background = Color(0xFFF7F9F8), onBackground = Color(0xFF111B21),
    surface = Color.White, onSurface = Color(0xFF111B21),
    surfaceVariant = Color(0xFFEDF2F0), onSurfaceVariant = Color(0xFF54656F),
    surfaceContainer = Color(0xFFF1F5F3), surfaceContainerHigh = Color(0xFFEBF0EE),
    surfaceContainerLow = Color(0xFFF7F9F8), surfaceContainerHighest = Color(0xFFE4EBE8),
    outline = Color(0xFF8696A0), outlineVariant = Color(0xFFDCE3E0),
    error = Color(0xFFC62828), errorContainer = Color(0xFFFDE2E1), onErrorContainer = Color(0xFF5F1412),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF5FD9BC), onPrimary = Color(0xFF00382F),
    primaryContainer = Color(0xFF13564A), onPrimaryContainer = Color(0xFFBDEFE2),
    secondary = Color(0xFF3CCB97), onSecondary = Color(0xFF003824),
    secondaryContainer = Color(0xFF14513A), onSecondaryContainer = Color(0xFFD5F6E7),
    tertiary = Color(0xFF7CC4F5), onTertiary = Color(0xFF00344F),
    background = Color(0xFF0B1418), onBackground = Color(0xFFE6ECEA),
    surface = Color(0xFF111B21), onSurface = Color(0xFFE6ECEA),
    surfaceVariant = Color(0xFF1F2C33), onSurfaceVariant = Color(0xFF8D9DA6),
    surfaceContainer = Color(0xFF16222A), surfaceContainerHigh = Color(0xFF1C2A32),
    surfaceContainerLow = Color(0xFF111B21), surfaceContainerHighest = Color(0xFF233239),
    outline = Color(0xFF6B7C85), outlineVariant = Color(0xFF26353D),
    error = Color(0xFFFF8A80), errorContainer = Color(0xFF5F1412), onErrorContainer = Color(0xFFFDE2E1),
)

private val LightChat = ChatColors(
    bar = Teal, onBar = Color.White,
    bubbleOut = Color(0xFFD7F7E6), bubbleIn = Color.White, onBubble = Color(0xFF111B21),
    meta = Color(0xFF667781), wallpaper = Color(0xFFEAF0EC), doodle = Color(0x140B6E5F),
    tick = Color(0xFF2F9BD6), unread = Mint, chip = Color(0xFFFFFFFF),
)

private val DarkChat = ChatColors(
    bar = Color(0xFF1A262D), onBar = Color(0xFFE6ECEA),
    bubbleOut = Color(0xFF0E5446), bubbleIn = Color(0xFF1F2C33), onBubble = Color(0xFFE9EDEF),
    meta = Color(0xFF8D9DA6), wallpaper = Color(0xFF0B1418), doodle = Color(0x0AFFFFFF),
    tick = Color(0xFF53BDEB), unread = Color(0xFF3CCB97), chip = Color(0xFF1C2A32),
)

val LocalChatColors = staticCompositionLocalOf { LightChat }

private val Type = Typography().let { t ->
    t.copy(
        titleLarge = t.titleLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 21.sp),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        headlineMedium = t.headlineMedium.copy(fontWeight = FontWeight.Bold),
    )
}

/** The app's own palette, the same on every phone (not the wallpaper's colours). */
@Composable
fun SqlchainTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    CompositionLocalProvider(LocalChatColors provides if (dark) DarkChat else LightChat) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, typography = Type, content = content)
    }
}

/** Colours for avatars: an account always gets the same one. */
val AvatarColors = listOf(
    Color(0xFF1FAE84), Color(0xFF2F7FC1), Color(0xFF8E5CC4), Color(0xFFE0864A),
    Color(0xFFD0527B), Color(0xFF3A9FA8), Color(0xFF6D8A2E), Color(0xFFB2583F),
)
