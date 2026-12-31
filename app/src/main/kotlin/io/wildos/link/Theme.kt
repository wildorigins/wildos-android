package io.wildos.link

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp

/** Wild OS Mobile's colours (wild-ui Theme.qml), with the Glacier accent. */
class Palette(
    val ground: Color, val card: Color, val control: Color, val ink: Color, val muted: Color,
    val accent: Color, val accentText: Color, val soft: Color, val track: Color,
    val good: Color, val off: Color, val warn: Color, val danger: Color,
)

private val Dark = Palette(
    Color(0xff0f1115), Color(0xff1a1d23), Color(0xff24272d), Color(0xffffffff), Color(0xffa4a9b4),
    Color(0xff8fb4ff), Color(0xff8fb4ff), Color(0x248fb4ff), Color(0xff2d3038),
    Color(0xff2fbf62), Color(0x4dffffff), Color(0xffffcf7a), Color(0xffff8b84),
)
private val Light = Palette(
    Color(0xfff3f4f7), Color(0xffffffff), Color(0xffeceef2), Color(0xff14161b), Color(0xff585e6a),
    Color(0xff8fb4ff), Color(0xff2d5cb8), Color(0x388fb4ff), Color(0xffbfc4cc),
    Color(0xff1f9d4d), Color(0x4d0f1115), Color(0xff8a5a00), Color(0xffb3261e),
)
private val Current = staticCompositionLocalOf { Dark }
val AccentInk = Color(0xff0f1530)

object Wild {
    private val now @Composable @ReadOnlyComposable get() = Current.current
    val ground @Composable @ReadOnlyComposable get() = now.ground
    val card @Composable @ReadOnlyComposable get() = now.card
    val control @Composable @ReadOnlyComposable get() = now.control
    val ink @Composable @ReadOnlyComposable get() = now.ink
    val muted @Composable @ReadOnlyComposable get() = now.muted
    val accent @Composable @ReadOnlyComposable get() = now.accent
    val accentText @Composable @ReadOnlyComposable get() = now.accentText
    val soft @Composable @ReadOnlyComposable get() = now.soft
    val track @Composable @ReadOnlyComposable get() = now.track
    val good @Composable @ReadOnlyComposable get() = now.good
    val off @Composable @ReadOnlyComposable get() = now.off
    val warn @Composable @ReadOnlyComposable get() = now.warn
    val danger @Composable @ReadOnlyComposable get() = now.danger
}

@OptIn(ExperimentalTextApi::class)
private val Albert = FontFamily(
    listOf(300, 400, 480, 550).map {
        Font(R.font.albert_sans, FontWeight(it), variationSettings = FontVariation.Settings(FontVariation.weight(it)))
    },
)

/** For code and addresses. */
val Mono = FontFamily(Font(R.font.jetbrains_mono))

/** What an agent added and took away. */
val Added = Color(0x262fbf62)
val Taken = Color(0x24ff8b84)

@Composable
fun WildTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val p = if (dark) Dark else Light
    val scheme = if (dark) darkColorScheme(primary = p.accent, onPrimary = AccentInk, surface = p.card, background = p.ground, onSurface = p.ink, surfaceContainerHigh = p.card)
    else lightColorScheme(primary = p.accentText, surface = p.card, background = p.ground, onSurface = p.ink, surfaceContainerHigh = p.card)
    MaterialTheme(scheme) { CompositionLocalProvider(Current provides p, content = content) }
}

@Composable
fun Words(text: String, size: Int = 16, weight: Int = 400, modifier: Modifier = Modifier, color: Color = Wild.ink, align: TextAlign? = null, lines: Int = Int.MAX_VALUE) =
    Text(
        text, modifier, color, textAlign = align, maxLines = lines, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        style = wordStyle(size, weight),
    )

fun wordStyle(size: Int, weight: Int) =
    TextStyle(fontFamily = Albert, fontSize = size.sp, fontWeight = FontWeight(weight), lineHeight = (size * 1.35f).sp, fontFeatureSettings = "tnum")
