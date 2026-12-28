package io.wildos.link

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Wild OS Mobile's colours (wild-ui Theme.qml), with the Glacier accent. */
class Palette(
    val ground: Color, val card: Color, val control: Color, val ink: Color, val muted: Color,
    val accent: Color, val accentText: Color, val track: Color, val line: Color,
)

private val Dark = Palette(
    Color(0xff0f1115), Color(0xff1a1d23), Color(0x14ffffff), Color(0xffeef0f4), Color(0xffa4a9b4),
    Color(0xff8fb4ff), Color(0xffc1d6ff), Color(0xff2d3038), Color(0xff2d3038),
)
private val Light = Palette(
    Color(0xfff3f4f7), Color(0xffffffff), Color(0x0f0f1115), Color(0xff14161b), Color(0xff585e6a),
    Color(0xff8fb4ff), Color(0xff2d5cb8), Color(0xffbfc4cc), Color(0xffd5d8de),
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
    val track @Composable @ReadOnlyComposable get() = now.track
    val line @Composable @ReadOnlyComposable get() = now.line
}

@OptIn(ExperimentalTextApi::class)
private val Albert = FontFamily(
    listOf(300, 400, 480, 550).map {
        Font(R.font.albert_sans, FontWeight(it), variationSettings = FontVariation.Settings(FontVariation.weight(it)))
    },
)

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

const val BUTTON_SIZE = 15
const val BUTTON_WEIGHT = 480
val BUTTON_SIDE = 10.dp

@Composable
fun WideButton(text: String, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true, press: () -> Unit) = Box(
    modifier.clip(RoundedCornerShape(16.dp)).background(if (primary) Wild.accent else Wild.control)
        .clickable(enabled, role = Role.Button, onClick = press).alpha(if (enabled) 1f else 0.4f)
        .heightIn(min = 52.dp).padding(horizontal = BUTTON_SIDE, vertical = 12.dp),
    Alignment.Center,
) { Words(text, BUTTON_SIZE, BUTTON_WEIGHT, color = if (primary) AccentInk else Wild.ink, align = TextAlign.Center) }
