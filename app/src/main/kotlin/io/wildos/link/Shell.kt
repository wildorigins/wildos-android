package io.wildos.link

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.wildos.link.proto.Proof
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Where in Ganger the app was asked to go: a page, or empty for the list. */
class Way(val pc: String, val page: String)

private const val BAR = 62

/** Link and Ganger beside each other, with Ganger's pages sliding over both. */
@OptIn(ExperimentalAnimationApi::class)
@Composable
fun Shell(way: MutableStateFlow<Way?>, prove: (String, String, (Proof) -> Unit) -> Unit, link: @Composable () -> Unit) {
    val pcs by Link.pcs.collectAsState()
    val jobs by Agents.jobs.collectAsState()
    val on = pcs.any { it.agents }
    var agents by rememberSaveable { mutableStateOf(false) }
    // The pages open over the list, the last one on top, one to a line.
    var open by rememberSaveable { mutableStateOf("") }
    var sheet by rememberSaveable { mutableStateOf("") }
    val pages = open.split('\n').filter(String::isNotEmpty)
    val focus = LocalFocusManager.current

    val stage = remember(prove) {
        object : Stage {
            override fun go(page: String) {
                val now = open.split('\n').filter(String::isNotEmpty)
                focus.clearFocus()
                sheet = ""
                open = (if (page.isEmpty()) now.dropLast(1) else if (page in now) now.take(now.indexOf(page) + 1) else now + page).joinToString("\n")
            }

            override fun home(job: String) {
                if (open.split('\n').any { it.substringAfter(':').substringBefore(':') == job }) {
                    focus.clearFocus()
                    open = ""
                }
            }

            override fun sheet(name: String) {
                focus.clearFocus()
                sheet = name
            }

            override fun prove(title: String, text: String, proven: (Proof) -> Unit) = prove(title, text, proven)
        }
    }

    val asked by way.collectAsState()
    LaunchedEffect(asked, on) {
        val to = asked ?: return@LaunchedEffect
        // Right after a start the PCs are not read in yet.
        if (!on) return@LaunchedEffect
        way.value = null
        if (to.pc.isNotEmpty() && pcs.any { it.device.id == to.pc && it.agents }) {
            Link.chosen.value = to.pc
            Agents.poke()
        }
        sheet = ""
        agents = true
        open = to.page
    }
    LaunchedEffect(on) { if (!on) { agents = false; open = ""; sheet = "" } }

    val state = remember { SeekableTransitionState(pages) }
    val moving = rememberTransition(state, "pages")
    val held = rememberSaveableStateHolder()
    val scope = rememberCoroutineScope()
    LaunchedEffect(pages) { if (state.currentState != pages || state.targetState != pages) state.animateTo(pages, tween(if (pages.size > state.currentState.size) 460 else 420, easing = Settle)) }
    PredictiveBackHandler(pages.isNotEmpty()) { back ->
        val under = pages.dropLast(1)
        try {
            back.collect { state.seekTo(it.progress * 0.35f, under) }
            open = under.joinToString("\n")
            focus.clearFocus()
        } catch (e: CancellationException) {
            scope.launch { state.animateTo(pages, tween(200)) }
            throw e
        }
    }
    val from = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val quiet = if (sheet.isEmpty()) Modifier else Modifier.clearAndSetSemantics {}
    Box(Modifier.fillMaxSize().background(Wild.ground)) {
        Box(Modifier.fillMaxSize().then(quiet)) {
            moving.AnimatedContent(
                transitionSpec = {
                    val deeper = targetState.size > initialState.size
                    if (deeper) (slideInHorizontally(tween(460, easing = Settle)) { it * from } togetherWith slideOutHorizontally(tween(460, easing = Settle)) { -it * from * 24 / 100 }).apply { targetContentZIndex = targetState.size.toFloat() }
                    else (slideInHorizontally(tween(420, easing = Settle)) { -it * from * 24 / 100 } togetherWith slideOutHorizontally(tween(420, easing = Settle)) { it * from }).apply { targetContentZIndex = targetState.size.toFloat() }
                },
                contentKey = { it.lastOrNull().orEmpty() },
            ) { shown ->
                val page = shown.lastOrNull().orEmpty()
                val now = jobs
                held.SaveableStateProvider(page) {
                    val parts = page.split(':')
                    when {
                        page.isEmpty() || now == null -> Base(on, agents && now != null, now, { agents = it }, link) { if (now != null) AgentsScreen(now, stage) }
                        parts[0] == "job" -> JobScreen(parts[1], parts.getOrNull(2) == "reply", now, stage)
                        parts[0] == "review" -> ReviewScreen(parts[1], now, stage)
                        parts[0] == "history" -> HistoryScreen(now, stage)
                        else -> ControlsScreen(now, stage)
                    }
                }
            }
        }
        // What was in it stays while it goes down.
        var last by remember { mutableStateOf(sheet) }
        if (sheet.isNotEmpty() && sheet != last) last = sheet
        val job = pages.lastOrNull().orEmpty().split(':').getOrNull(1).orEmpty()
        var about by remember { mutableStateOf(job) }
        if (job.isNotEmpty() && job != about) about = job
        Sheet(sheet.isNotEmpty(), stringResource(R.string.ganger), { stage.sheet("") }) { jobs?.let { SheetFor(last, about, it, stage) } }
    }
}

@Composable
private fun Base(on: Boolean, agents: Boolean, jobs: Jobs?, choose: (Boolean) -> Unit, link: @Composable () -> Unit, list: @Composable () -> Unit) = Column(Modifier.fillMaxSize()) {
    val held = rememberSaveableStateHolder()
    androidx.activity.compose.BackHandler(agents) { choose(false) }
    Box(Modifier.weight(1f).then(if (on) Modifier.consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)) else Modifier)) {
        held.SaveableStateProvider(agents) { if (agents) list() else link() }
    }
    AnimatedVisibility(on, enter = slideInVertically(tween(500, easing = Settle)) { it }, exit = slideOutVertically(tween(300)) { it }) {
        Column(Modifier.fillMaxWidth().background(Wild.ground), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Wild.control))
            Row(
                Modifier.windowInsetsPadding(WindowInsets.navigationBars).widthIn(max = 440.dp).fillMaxWidth().heightIn(min = BAR.dp).padding(horizontal = 60.dp).selectableGroup(),
                Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
            ) {
                Tab(Icons.linked, stringResource(R.string.tab_link), 0, !agents, Modifier.weight(1f)) { choose(false) }
                val answered by Agents.answered.collectAsState()
                val count = if (jobs?.live == true) jobs.snapshot?.needsYou.orEmpty().count { (it.question?.requestId ?: it.network?.requestId) !in answered } else 0
                Tab(Icons.agents, stringResource(R.string.ganger), count, agents, Modifier.weight(1f)) { choose(true) }
            }
        }
    }
}

@Composable
private fun Tab(icon: ImageVector, name: String, count: Int, on: Boolean, modifier: Modifier, press: () -> Unit) {
    val waiting = if (count > 0) pluralStringResource(R.plurals.tab_waiting, count, count) else ""
    Column(
        modifier.selectable(on, remember { MutableInteractionSource() }, null, role = Role.Tab, onClick = press).padding(vertical = 6.dp)
            .semantics(mergeDescendants = true) { if (count > 0) contentDescription = "$name, $waiting" },
        Arrangement.spacedBy(3.dp), Alignment.CenterHorizontally,
    ) {
        Box {
            Box(Modifier.size(56.dp, 30.dp).clip(RoundedCornerShape(9.dp)).background(if (on) Wild.soft else Color.Transparent), Alignment.Center) { Glyph(icon, if (on) Wild.accentText else Wild.muted) }
            if (count > 0) Box(
                Modifier.align(Alignment.TopEnd).offset(1.dp, (-2).dp).clip(RoundedCornerShape(8.dp)).background(Wild.ground).padding(2.dp)
                    .clip(RoundedCornerShape(6.dp)).background(Wild.accent).heightIn(min = 18.dp).widthIn(min = 18.dp).padding(horizontal = 5.dp),
                Alignment.Center,
            ) { Words("$count", 11, 550, color = AccentInk, modifier = Modifier.clearAndSetSemantics {}) }
        }
        Words(name, 13, 480, color = if (on) Wild.ink else Wild.muted, lines = 1)
    }
}
