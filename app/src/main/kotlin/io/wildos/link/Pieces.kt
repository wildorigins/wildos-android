package io.wildos.link

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** A page that scrolls when it is taller than the phone. */
@Composable
fun Screen(content: @Composable ColumnScope.() -> Unit) =
    Box(Modifier.fillMaxSize().background(Wild.ground).safeDrawingPadding(), Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 560.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), content = content)
    }

/** The brand at the top, one thing in the middle and what to do about it at the bottom. */
@Composable
fun Page(middle: @Composable ColumnScope.() -> Unit, bottom: @Composable ColumnScope.() -> Unit) =
    Box(Modifier.fillMaxSize().background(Wild.ground).safeDrawingPadding(), Alignment.TopCenter) {
        BoxWithConstraints(Modifier.widthIn(max = 560.dp).fillMaxSize()) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 16.dp),
                Arrangement.SpaceBetween,
            ) {
                SmallBrand()
                Column(Modifier.fillMaxWidth().padding(8.dp, 24.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally, middle)
                Column(Modifier.fillMaxWidth().padding(bottom = 12.dp), Arrangement.spacedBy(8.dp), content = bottom)
            }
        }
    }

@Composable
fun SmallBrand() = Row(Modifier.padding(4.dp, 22.dp, 4.dp, 0.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
    Image(painterResource(R.drawable.brand), null, Modifier.size(28.dp))
    Words(stringResource(R.string.app_name), 16, 480, color = Wild.muted)
}

@Composable
fun Glyph(icon: ImageVector, tint: Color = Wild.ink, size: Int = 22, said: String? = null) = Image(icon, said, Modifier.size(size.dp), colorFilter = ColorFilter.tint(tint))

/** An icon on its soft square, or the turning ring while something is being looked for. */
@Composable
fun Badge(icon: ImageVector?, size: Int) = Box(Modifier.size(size.dp).clip(RoundedCornerShape(if (size > 60) 18.dp else 16.dp)).background(Wild.soft), Alignment.Center) {
    if (icon == null) Orbit(size / 2) else Glyph(icon, Wild.accentText, if (size > 60) 30 else 26)
}

/** [edge] is the room around it and [line] how thick it is, both in parts of its size. */
@Composable
fun Orbit(size: Int, edge: Float = 0.1f, line: Float = 0.11f) {
    val moving = rememberInfiniteTransition(label = "orbit")
    val turn by moving.animateFloat(0f, 360f, infiniteRepeatable(tween(1900, easing = LinearEasing)), label = "turn")
    val sweep by moving.animateFloat(27f, 60f, infiniteRepeatable(tween(1500), RepeatMode.Reverse), label = "sweep")
    val colour = Wild.accentText
    Canvas(Modifier.size(size.dp).padding((size * edge).dp)) {
        val stroke = Stroke(this.size.width * line, cap = StrokeCap.Round)
        drawCircle(colour, alpha = 0.22f, style = stroke)
        drawArc(colour, turn, sweep, false, style = stroke)
        drawArc(colour, turn + 180f, sweep, false, style = stroke)
    }
}

/** Gives a little under the finger. */
@Composable
fun Modifier.pressable(shape: Shape, fill: Color, enabled: Boolean = true, press: () -> Unit): Modifier {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, tween(120), label = "press")
    return graphicsLayer { scaleX = scale; scaleY = scale }.clip(shape).background(fill).clickable(touch, ripple(), enabled, role = Role.Button, onClick = press)
}

@Composable
fun WideButton(text: String, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true, icon: ImageVector? = null, press: () -> Unit) {
    val ink = if (primary) AccentInk else Wild.ink
    Row(
        modifier.alpha(if (enabled) 1f else 0.4f).pressable(RoundedCornerShape(14.dp), if (primary) Wild.accent else Wild.control, enabled, press)
            .heightIn(min = 54.dp).padding(horizontal = 14.dp, vertical = 12.dp),
        Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
    ) {
        if (icon != null) Glyph(icon, ink)
        Words(text, 16, if (primary) 550 else 480, color = ink, align = TextAlign.Center)
    }
}

/** [spoken] is for a screen reader, where the word on the tile alone would not say what it does. */
class Press(val icon: ImageVector, val text: Int, val enabled: Boolean = true, val spoken: Int? = null, val press: () -> Unit)

/** Tiles side by side, or one under the other when a word would not fit its tile whole. */
@Composable
fun Tiles(vararg presses: Press) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val measurer = rememberTextMeasurer()
    val style = wordStyle(14, 480)
    val words = presses.map { stringResource(it.text) }
    val room = with(LocalDensity.current) { ((maxWidth - 3.dp * (presses.size - 1)) / presses.size - 12.dp).toPx() }
    val fits = words.all { measurer.measure(it, style, maxLines = 1).size.width <= room }
    val last = presses.lastIndex
    @Composable
    fun tile(i: Int, modifier: Modifier, shape: Shape, content: @Composable () -> Unit) {
        val spoken = presses[i].spoken?.let { stringResource(it) }
        Box(
            modifier.alpha(if (presses[i].enabled) 1f else 0.35f).pressable(shape, Wild.control, presses[i].enabled, presses[i].press)
                .then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier),
            Alignment.Center,
        ) { content() }
    }
    if (fits) Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        presses.forEachIndexed { i, it ->
            val start = if (i == 0) 14.dp else 4.dp
            val end = if (i == last) 14.dp else 4.dp
            tile(i, Modifier.weight(1f).heightIn(min = 76.dp), RoundedCornerShape(start, end, end, start)) {
                Column(Modifier.padding(vertical = 10.dp), Arrangement.spacedBy(5.dp), Alignment.CenterHorizontally) {
                    Glyph(it.icon)
                    Words(words[i], 14, 480, lines = 1)
                }
            }
        }
    } else Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        presses.forEachIndexed { i, it ->
            val top = if (i == 0) 14.dp else 4.dp
            val bottom = if (i == last) 14.dp else 4.dp
            tile(i, Modifier.fillMaxWidth().heightIn(min = 56.dp), RoundedCornerShape(top, top, bottom, bottom)) {
                Row(Modifier.fillMaxWidth().padding(16.dp, 10.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                    Glyph(it.icon)
                    Words(words[i], 14, 480)
                }
            }
        }
    }
}

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Wild.card).padding(16.dp), Arrangement.spacedBy(14.dp), content = content)

/** Rows a sliver apart, rounded as one. */
@Composable
fun Rows(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)), Arrangement.spacedBy(3.dp), content = content)

@Composable
fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Words(title, 14, 550, Modifier.padding(4.dp, 22.dp, 4.dp, 8.dp).semantics { heading() }, Wild.muted)
    Rows(content)
}

val RowShape = RoundedCornerShape(4.dp)

@Composable
fun Line(
    icon: ImageVector, title: String, text: String? = null, tint: Color = Wild.ink, ink: Color = Wild.ink,
    press: (() -> Unit)? = null, end: @Composable () -> Unit = {},
) = Line(if (press != null) Modifier.pressable(RowShape, Wild.card, press = press) else Modifier.clip(RowShape).background(Wild.card), { Glyph(icon, tint) }, title, text, ink, end)

@Composable
fun Line(modifier: Modifier, start: @Composable () -> Unit, title: String, text: String?, ink: Color = Wild.ink, end: @Composable () -> Unit) = Row(
    modifier.fillMaxWidth().heightIn(min = 64.dp).padding(16.dp, 10.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
) {
    start()
    Column(Modifier.weight(1f)) {
        Words(title, 16, 480, color = ink)
        if (text != null) Words(text, 13, color = Wild.muted)
    }
    end()
}

@Composable
fun Toggle(icon: ImageVector, title: Int, text: Int, on: Boolean, change: (Boolean) -> Unit) = Line(
    Modifier.clip(RowShape).background(Wild.card).toggleable(on, role = Role.Switch, onValueChange = change),
    { Glyph(icon) }, stringResource(title), stringResource(text),
) { Switch(on) }

/** Only the look of one: the row it is in is what is pressed and read out. */
@Composable
fun Switch(on: Boolean) {
    val at by animateDpAsState(if (on) 24.dp else 4.dp, spring(0.72f, 420f), label = "knob")
    val track by animateColorAsState(if (on) Wild.accent else Wild.track, tween(200), label = "track")
    val block by animateColorAsState(if (on) AccentInk else Color.White, tween(200), label = "block")
    Box(Modifier.size(52.dp, 32.dp).clip(RoundedCornerShape(9.dp)).background(track)) {
        Box(Modifier.offset(at, 4.dp).size(24.dp).clip(RoundedCornerShape(6.dp)).background(block))
    }
}

/** A name and its value, for the approval's details. */
@Composable
fun Detail(name: Int, value: String) = Row(
    Modifier.fillMaxWidth().clip(RowShape).background(Wild.card).padding(16.dp, 13.dp), Arrangement.spacedBy(16.dp),
) {
    Words(stringResource(name), 15, color = Wild.muted)
    Words(value, 15, modifier = Modifier.weight(1f), align = TextAlign.End)
}

@Composable
fun Question(title: String, text: String, yes: String, dismiss: () -> Unit, confirm: () -> Unit) = AlertDialog(
    onDismissRequest = dismiss, containerColor = Wild.card,
    title = { Words(title, 20, 550) }, text = { Words(text, 15, color = Wild.muted) },
    confirmButton = { WideButton(yes, primary = true, press = confirm) },
    dismissButton = { WideButton(stringResource(R.string.cancel), press = dismiss) },
)
