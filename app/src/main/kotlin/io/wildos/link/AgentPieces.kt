package io.wildos.link

import android.icu.text.ListFormatter
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.border
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle as DayStyle
import java.util.Date
import java.util.Locale

// The parts Ganger's screens are made of, beside those in Pieces.kt.

val Settle = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)

/** One line, or more when the letters are so large that one would hold next to nothing. */
@Composable
fun oneLine() = if (LocalDensity.current.fontScale > 1.3f) 3 else 1

/** An agent's mark, inside the turning wheel while it works. */
@Composable
fun AgentMark(agent: String, name: String, working: Boolean = false) {
    val shape = if (working) Modifier else Modifier.clip(RoundedCornerShape(11.dp)).background(Wild.control)
    Box(Modifier.size(38.dp).then(shape).semantics { contentDescription = name }, Alignment.Center) {
        if (working) Orbit(38, 0.073f, 0.073f)
        Glyph(Icons.agent(agent), size = 18)
    }
}

/** A row with anything at its start. The words are cut when they are too long, never the end. */
@Composable
fun Item(
    title: String, text: String? = null, press: (() -> Unit)? = null, start: @Composable () -> Unit = {}, ink: Color = Wild.ink,
    low: Boolean = false, whole: Boolean = false, modifier: Modifier = Modifier, end: @Composable () -> Unit = {},
) = Row(
    modifier.then(if (press != null) Modifier.pressable(RowShape, Wild.card, press = press) else Modifier.clip(RowShape).background(Wild.card))
        .fillMaxWidth().heightIn(min = if (low) 50.dp else 64.dp).padding(16.dp, 10.dp),
    Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
) {
    start()
    val lines = if (whole) Int.MAX_VALUE else oneLine()
    Column(Modifier.weight(1f)) {
        Words(title, 16, if (low) 400 else 480, color = ink, lines = lines)
        if (!text.isNullOrEmpty()) Words(text, 13, color = Wild.muted, lines = lines)
    }
    end()
}

@Composable
fun Aside(text: String) = Words(text, 13, color = Wild.muted, modifier = Modifier.widthIn(max = 150.dp), align = TextAlign.End)

/** An icon to press. [label] is what a screen reader says. */
@Composable
fun IconButton(icon: ImageVector, label: String, size: Int = 44, fill: Color = Color.Transparent, ink: Color = Wild.ink, enabled: Boolean = true, press: () -> Unit) = Box(
    Modifier.alpha(if (enabled) 1f else 0.4f).size(size.dp).pressable(RoundedCornerShape(if (size > 46) 14.dp else 12.dp), fill, enabled, press).semantics { contentDescription = label },
    Alignment.Center,
) { Glyph(icon, ink) }

class Act(val text: String, val primary: Boolean = false, val danger: Boolean = false, val enabled: Boolean = true, val busy: Boolean = false, val press: () -> Unit)

/** Buttons side by side, or one under the other when the words do not fit. */
@Composable
fun Buttons(acts: List<Act>, modifier: Modifier = Modifier, fill: Color = Wild.control) = BoxWithConstraints(modifier.fillMaxWidth()) {
    val measurer = rememberTextMeasurer()
    val room = with(LocalDensity.current) { ((maxWidth - 8.dp * (acts.size - 1)) / acts.size.coerceAtLeast(1) - 24.dp).toPx() }
    val fits = acts.all { measurer.measure(it.text, wordStyle(15, 550), maxLines = 1).size.width <= room }
    @Composable
    fun button(act: Act, modifier: Modifier) = Row(
        modifier.alpha(if (act.enabled) 1f else 0.45f).pressable(RoundedCornerShape(12.dp), if (act.primary) Wild.accent else fill, act.enabled && !act.busy, act.press)
            .heightIn(min = 46.dp).padding(12.dp, 10.dp),
        Arrangement.Center, Alignment.CenterVertically,
    ) {
        if (act.busy) Orbit(20) else Words(act.text, 15, if (act.primary) 550 else 480, color = if (act.primary) AccentInk else if (act.danger) Wild.danger else Wild.ink, align = TextAlign.Center)
    }
    if (fits) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { acts.forEach { button(it, Modifier.weight(1f)) } }
    else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { acts.forEach { button(it, Modifier.fillMaxWidth()) } }
}

@Composable
fun TopBar(title: String, text: String? = null, back: () -> Unit, end: @Composable () -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(8.dp, 6.dp, 8.dp, 8.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
        IconButton(Icons.back, stringResource(R.string.back), press = back)
        Column(Modifier.weight(1f)) {
            Words(title, 17, 550, Modifier.semantics { heading() }, lines = oneLine())
            if (text != null) Words(text, 13, color = Wild.muted, lines = oneLine())
        }
        end()
    }

@Composable
fun Segments(names: List<String>, chosen: Int, choose: (Int) -> Unit) = Row(
    Modifier.padding(16.dp, 0.dp, 16.dp, 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Wild.card).padding(4.dp).selectableGroup(), Arrangement.spacedBy(2.dp),
) {
    names.forEachIndexed { i, name ->
        Box(
            Modifier.weight(1f).clip(RoundedCornerShape(9.dp)).background(if (i == chosen) Wild.control else Color.Transparent)
                .selectable(i == chosen, role = Role.Tab) { choose(i) }.heightIn(min = 40.dp).padding(4.dp, 8.dp),
            Alignment.Center,
        ) { Words(name, 14, 480, color = if (i == chosen) Wild.ink else Wild.muted, align = TextAlign.Center, lines = 2) }
    }
}

/** A field to write in. [label] is for a screen reader, once the hint has gone. */
@Composable
fun Field(
    value: String, change: (String) -> Unit, hint: String, modifier: Modifier = Modifier, label: String = hint, lines: Int = 1, most: Int = 6,
    fill: Color = Wild.card, enabled: Boolean = true,
) {
    var focused by remember { mutableStateOf(false) }
    BasicTextField(
        value, change,
        modifier.onFocusChanged { focused = it.isFocused }.clip(RoundedCornerShape(14.dp)).background(fill)
            .border(1.5.dp, if (focused) Wild.accent else Color.Transparent, RoundedCornerShape(14.dp)).heightIn(min = 48.dp).padding(15.dp, 13.dp)
            .semantics { contentDescription = label },
        enabled = enabled, textStyle = wordStyle(16, 400).copy(color = Wild.ink), minLines = lines, maxLines = most, singleLine = most == 1, cursorBrush = SolidColor(Wild.accentText),
    ) { field ->
        Box {
            if (value.isEmpty()) Words(hint, 16, color = Wild.muted, lines = if (lines == 1) 1 else most, modifier = Modifier.clearAndSetSemantics {})
            field()
        }
    }
}

/** An address or a path: always read from the left. */
@Composable
fun Code(text: String, size: Float = 14f, modifier: Modifier = Modifier, color: Color = Wild.ink, lines: Int = Int.MAX_VALUE) = LeftToRight {
    androidx.compose.material3.Text(text, modifier, color, style = codeStyle(size), maxLines = lines, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
}

fun codeStyle(size: Float) = TextStyle(fontFamily = Mono, fontSize = size.sp, lineHeight = (size * 1.6f).sp)

@Composable
fun LeftToRight(content: @Composable () -> Unit) = CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, content = content)

/** Something is missing, and what to do about it. */
@Composable
fun Empty(icon: ImageVector?, title: String?, text: String?, ink: Color = Wild.muted) = Column(Modifier.fillMaxWidth().padding(20.dp, 26.dp, 20.dp, 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    if (icon != null) Box(Modifier.padding(bottom = 14.dp).size(64.dp).clip(RoundedCornerShape(18.dp)).background(Wild.card), Alignment.Center) { Glyph(icon, Wild.muted) }
    if (title != null) Words(title, 20, 550, align = TextAlign.Center)
    if (text != null) Words(text, 15, color = ink, align = TextAlign.Center, modifier = Modifier.padding(top = 5.dp))
}

/** Rises from the bottom over what is there, which cannot be reached until it goes. */
@Composable
fun Sheet(open: Boolean, name: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val up by animateFloatAsState(if (open) 1f else 0f, tween(if (open) 440 else 340, easing = Settle), label = "sheet")
    if (up == 0f && !open) return
    val shut = stringResource(R.string.close)
    BackHandler(open, close)
    Box(Modifier.fillMaxSize(), Alignment.BottomCenter) {
        Box(
            Modifier.fillMaxSize().graphicsLayer { alpha = up }.background(Color.Black.copy(alpha = 0.5f)).pointerInput(Unit) { detectTapGestures { close() } }
                .semantics { contentDescription = shut; onClick { close(); true } },
        )
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth().fillMaxHeight(0.88f).graphicsLayer { translationY = (1 - up) * size.height }, Arrangement.Bottom,
        ) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp, 24.dp)).background(Wild.ground).pointerInput(Unit) { detectTapGestures {} }.semantics { paneTitle = name }
                    .verticalScroll(rememberScrollState()).imePadding().windowInsetsPadding(WindowInsets.navigationBars).padding(16.dp, 22.dp, 16.dp, 14.dp),
                content = content,
            )
        }
    }
}

@Composable
fun SheetTitle(title: String, text: String? = null) {
    Words(title, 20, 550, Modifier.padding(4.dp, 0.dp, 4.dp, if (text == null) 14.dp else 6.dp).semantics { heading() })
    if (text != null) Words(text, 15, color = Wild.muted, modifier = Modifier.padding(4.dp, 0.dp, 4.dp, 14.dp))
}

/** This phone's time, moving. */
@Composable
fun ticking(every: Long): Long {
    val now by produceState(System.currentTimeMillis(), every) {
        while (true) {
            value = System.currentTimeMillis()
            delay(every)
        }
    }
    return now
}

// Words for times and states

@Composable
fun span(ms: Long): String {
    val minutes = (ms / 60_000).toInt()
    return when {
        minutes < 1 -> stringResource(R.string.now)
        minutes < 60 -> stringResource(R.string.minutes, minutes)
        minutes < 48 * 60 -> stringResource(R.string.hours, minutes / 60)
        else -> pluralStringResource(R.plurals.days, minutes / 1440, minutes / 1440)
    }
}

private fun day(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate()
private fun weekday(at: Long): String = day(at).dayOfWeek.getDisplayName(DayStyle.FULL_STANDALONE, Locale.getDefault())
private fun date(at: Long): String = day(at).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))

@Composable
fun clock(at: Long): String = DateFormat.getTimeFormat(LocalContext.current).format(Date(at))

/** The time today, and the day for anything before. */
@Composable
fun moment(at: Long): String {
    val ago = LocalDate.now().toEpochDay() - day(at).toEpochDay()
    return when {
        at == 0L -> ""
        ago <= 0L -> clock(at)
        ago == 1L -> stringResource(R.string.yesterday)
        ago < 7 -> weekday(at)
        else -> date(at)
    }
}

@Composable
fun resets(at: Long, now: Long): String? {
    val minutes = ((at - now) / 60_000).toInt()
    return when {
        at == 0L || minutes < 0 -> null
        minutes < 60 -> stringResource(R.string.resets_in, stringResource(R.string.minutes, minutes.coerceAtLeast(1)))
        minutes < 24 * 60 -> stringResource(R.string.resets_in, stringResource(R.string.hours_minutes, minutes / 60, minutes % 60))
        minutes < 7 * 24 * 60 -> stringResource(R.string.resets_on, weekday(at))
        else -> stringResource(R.string.resets_on, date(at))
    }
}

@Composable
fun waitsFor(parts: List<Int>): String {
    val sorted = parts.distinct().sorted()
    return when {
        sorted.isEmpty() -> stringResource(R.string.waits_turn)
        sorted.size == 1 -> stringResource(R.string.waits_part, sorted[0])
        sorted.size > 2 && sorted.last() - sorted.first() == sorted.size - 1 -> stringResource(R.string.waits_range, sorted.first(), sorted.last())
        else -> stringResource(R.string.waits_parts, ListFormatter.getInstance().format(sorted))
    }
}
