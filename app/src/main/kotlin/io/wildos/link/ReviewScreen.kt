package io.wildos.link

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.wildos.link.proto.DiffLine
import io.wildos.link.proto.Job
import io.wildos.link.proto.Note
import io.wildos.link.proto.Review
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

private fun side(line: DiffLine) = if (line.kind == "del") "old" else "new"
private fun number(line: DiffLine) = (if (line.kind == "del") line.old else line.new) ?: 0

@Composable
fun ReviewScreen(id: String, jobs: Jobs, stage: Stage) {
    var last by remember(id) { mutableStateOf<Job?>(null) }
    val found = jobs.snapshot?.job(id)
    if (found != null && found != last) last = found
    val job = last
    var review by remember(id) { mutableStateOf<Review?>(null) }
    var failed by remember(id) { mutableStateOf(false) }
    val diffs = rememberDiffs(id)
    // The PC has news of it whenever its line in the list changes.
    LaunchedEffect(id, jobs.reach, found?.checks, found?.files, found?.state) {
        if (jobs.live) Agents.ask({ it.review(id) }) { got ->
            failed = got.isFailure
            val first = review == null
            review = got.getOrNull() ?: review
            if (first) review?.files?.firstOrNull()?.let { diffs.toggle(it.path) }
        }
    }
    val all by Agents.notes.collectAsState()
    val notes = all[id].orEmpty()
    val busy by Agents.busy.collectAsState()
    // Which line is being written on, as path, side and number.
    var writing by rememberSaveable(id) { mutableStateOf("") }
    val now = ticking(30_000)
    val shown = review
    val gone = job != null && jobs.live && jobs.reach == Reach.LIVE && (found == null || found.state != Job.REVIEW)

    Over {
        TopBar(
            job?.title.orEmpty(),
            job?.let { listOf(it.agentName, it.project, span(jobs.age(it.since, now))).filter(String::isNotEmpty).joinToString(", ") }, { stage.go("") },
        ) { if (job != null) IconButton(Icons.bubble, stringResource(R.string.chat)) { stage.go("job:$id") } }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp, 0.dp, 16.dp, 24.dp)) {
            if (shown == null) {
                item { if (failed && jobs.live) Empty(null, null, stringResource(R.string.fail_other)) else if (jobs.live) Loading() }
                return@LazyColumn
            }
            if (shown.summary.isNotEmpty()) item("summary") { Words(shown.summary, 16, modifier = Modifier.padding(4.dp, 4.dp, 4.dp, 14.dp)) }
            if (shown.checks.isNotEmpty()) item("checks") {
                Rows {
                    shown.checks.forEach { check ->
                        val state = stringResource(if (check.state == "passed") R.string.passed else if (check.state == "failed") R.string.failed else R.string.running)
                        Item(check.label, low = true, whole = true, start = {
                            when (check.state) {
                                "passed" -> Glyph(Icons.check, Wild.good, said = state)
                                "failed" -> Glyph(Icons.cross, Wild.danger, said = state)
                                else -> Orbit(22)
                            }
                        }) { if (check.detail.isNotEmpty()) Aside(check.detail) }
                    }
                }
            }
            if (shown.files.isEmpty()) return@LazyColumn
            item("files") {
                Words(pluralStringResource(R.plurals.files_changed, shown.files.size, shown.files.size), 14, 550, Modifier.padding(4.dp, 20.dp, 4.dp, 8.dp).semantics { heading() }, Wild.muted)
            }
            files(shown.files, diffs) { file, line ->
                val place = "${file.path}|${side(line)}|${number(line)}"
                val note = notes.firstOrNull { it.path == file.path && it.side == side(line) && it.line == number(line) }
                Column {
                    val label = stringResource(R.string.comment)
                    DiffRow(line, if (line.kind == "hunk") Modifier else Modifier.clickable(onClickLabel = label) { writing = if (writing == place) "" else place })
                    if (line.kind != "hunk" && writing == place) Writing(note?.text.orEmpty(), { writing = "" }) { text ->
                        writing = ""
                        Agents.note(id, Note(file.path, number(line), side(line), line.text.take(500), text))
                    } else if (note != null) Box(Modifier.padding(12.dp, 6.dp, 12.dp, 8.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Wild.control).padding(13.dp, 11.dp)) { Words(note.text, 15) }
                }
            }
            item("tap") { Words(stringResource(R.string.tap_line), 13, color = Wild.muted, modifier = Modifier.padding(4.dp, 10.dp)) }
        }
        AwayBar(jobs)
        // Merged or taken back on the PC meanwhile, or by a merge whose answer got lost.
        var tellGone by remember(id) { mutableStateOf(false) }
        LaunchedEffect(gone, busy) {
            tellGone = false
            if (gone && id !in busy) {
                delay(1_000)
                tellGone = true
            }
        }
        if (tellGone) Words(stringResource(if (found == null) R.string.fail_gone else R.string.fail_changed), 14, modifier = Modifier.fillMaxWidth().padding(16.dp, 8.dp), color = Wild.muted, align = TextAlign.Center)
        Box(Modifier.fillMaxWidth().height(1.dp).background(Wild.control))
        if (shown == null || job == null) return@Over
        val base = shown.base.ifEmpty { "main" }
        val title = stringResource(R.string.merge_title, base)
        val text = pluralStringResource(R.plurals.merge_text, shown.files.size, shown.files.size, job.project, job.agentName)
        val merging = id in busy
        Buttons(
            listOf(
                Act(
                    if (notes.isEmpty()) stringResource(R.string.send_back) else stringResource(R.string.send_back_count, notes.size),
                    enabled = notes.isNotEmpty() && jobs.live && !merging && !gone,
                ) { Agents.sendBack(job, notes) { stage.home(id) } },
                Act(stringResource(R.string.merge), primary = true, enabled = shown.canMerge && jobs.live && !gone, busy = merging) {
                    fun go() = Agents.merge(id) { stage.home(id) }
                    if (Guard.on) stage.prove(title, text) { go() } else go()
                },
            ),
            Modifier.padding(16.dp, 10.dp, 16.dp, 12.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun Writing(before: String, cancel: () -> Unit, add: (String) -> Unit) {
    // Android only keeps the line being typed above the keyboard, which leaves the buttons under it.
    val whole = remember { BringIntoViewRequester() }
    val keyboard = WindowInsets.ime
    val density = LocalDensity.current
    LaunchedEffect(Unit) {
        snapshotFlow { keyboard.getBottom(density) }.collectLatest {
            delay(150)
            whole.bringIntoView()
        }
    }
    WritingCard(before, cancel, add, Modifier.bringIntoViewRequester(whole))
}

@Composable
private fun WritingCard(before: String, cancel: () -> Unit, add: (String) -> Unit, modifier: Modifier) = Column(
    modifier.padding(12.dp, 6.dp, 12.dp, 8.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Wild.control).padding(13.dp, 11.dp),
) {
    var text by rememberSaveable { mutableStateOf(before) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Field(text, { text = it }, stringResource(R.string.comment_hint), Modifier.fillMaxWidth().focusRequester(focus), stringResource(R.string.comment), lines = 2, fill = Wild.ground)
    Buttons(
        listOf(Act(stringResource(R.string.cancel), press = cancel), Act(stringResource(R.string.add), primary = true) { add(text.trim()) }),
        Modifier.padding(top = 8.dp), fill = Wild.track,
    )
}
