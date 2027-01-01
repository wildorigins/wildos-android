package io.wildos.link

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.wildos.link.proto.ChangedFile
import io.wildos.link.proto.Entry
import io.wildos.link.proto.Job
import io.wildos.link.proto.ToolUse

/** A page over the list: a bar at the top, what scrolls, and what stays at the bottom. */
@Composable
fun Over(content: @Composable ColumnScope.() -> Unit) =
    Box(Modifier.fillMaxSize().background(Wild.ground).safeDrawingPadding(), Alignment.TopCenter) { Column(Modifier.widthIn(max = 560.dp).fillMaxSize(), content = content) }

/** Said on a page that stays open while the PC is out of reach. */
@Composable
fun AwayBar(jobs: Jobs) {
    if (jobs.live) return
    Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        Glyph(Icons.away, Wild.muted, 18)
        Words(stringResource(if (jobs.reach == Reach.CLOSED) R.string.agents_closed else R.string.cant_reach, jobs.name), 14, color = Wild.muted)
    }
}

@Composable
fun JobScreen(id: String, reply: Boolean, jobs: Jobs, stage: Stage) {
    val chat by Agents.chat.collectAsState()
    DisposableEffect(id) {
        Agents.openChat(id)
        onDispose { Agents.closeChat() }
    }
    val open = chat?.takeIf { it.id == id }
    var last by remember(id) { mutableStateOf<Job?>(null) }
    val found = jobs.snapshot?.job(id) ?: open?.open?.job
    if (found != null && found != last) last = found
    val job = last
    var part by rememberSaveable(id) { mutableIntStateOf(0) }
    Over {
        if (job == null) {
            TopBar("", back = { stage.go("") })
            if (open?.failed == true) Empty(null, null, stringResource(R.string.fail_gone))
            return@Over
        }
        val pieces = job.part?.let { stringResource(R.string.job_part, it.index, it.total) }
        TopBar(job.title, listOfNotNull(job.agentName, job.project.ifEmpty { null }, pieces).joinToString(", "), { stage.go("") }) {
            IconButton(Icons.dots, stringResource(R.string.more), enabled = jobs.live) { stage.sheet("more") }
        }
        // A chat is only a conversation: there is nothing of its own to compare or preview.
        if (!job.chat) Segments(listOf(stringResource(R.string.chat), stringResource(R.string.changes), stringResource(R.string.preview)), part) { part = it }
        when (if (job.chat) 0 else part) {
            0 -> Chat(job, open, jobs, reply, stage)
            1 -> Changes(job, jobs)
            else -> PreviewPart(job, open?.open?.preview, open?.open != null, jobs)
        }
    }
}

@Composable
private fun ColumnScope.Chat(job: Job, chat: OpenChat?, jobs: Jobs, reply: Boolean, stage: Stage) {
    val list = rememberLazyListState()
    val entries = chat?.entries.orEmpty()
    val answered by Agents.answered.collectAsState()
    val now = ticking(1000)
    val asked = job.question?.requestId ?: job.network?.requestId
    val asking = asked != null && asked !in answered
    // Follows what is said, unless someone has scrolled up to read.
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(list.isScrollInProgress) { if (!list.isScrollInProgress) follow = !list.canScrollForward }
    LaunchedEffect(entries, chat?.sending, asking, job.state, list.layoutInfo.viewportSize.height) {
        if (follow && list.layoutInfo.totalItemsCount > 0) list.scrollToItem(list.layoutInfo.totalItemsCount - 1)
    }
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, PaddingValues(16.dp, 0.dp, 16.dp, 12.dp)) {
        items(entries, key = { it.key }) { Said(it) }
        if (!chat?.sending.isNullOrEmpty()) item("sending") { Column(Modifier.alpha(0.6f)) { You(chat!!.sending) } }
        if (chat?.nextStep == true && job.state == Job.WORKING && entries.lastOrNull()?.kind != "note") item("next") { Quiet(stringResource(R.string.next_step)) }
        if (asking) item("asking") {
            Column(Modifier.padding(top = 14.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Wild.card).padding(16.dp, 15.dp)) { Asking(job, jobs, now, stage, inChat = true) }
        }
        when {
            job.state == Job.WORKING || (asked != null && !asking) -> item("doing") {
                Row(Modifier.padding(2.dp, 16.dp).heightIn(min = 24.dp), Arrangement.spacedBy(11.dp), Alignment.CenterVertically) {
                    Orbit(20)
                    if (asking || asked == null) Doing(job, 14) else Words(stringResource(R.string.working), 14, color = Wild.muted)
                }
            }
            job.state == Job.UP_NEXT || job.state == Job.STOPPED -> item("waiting") {
                Words(waiting(job, jobs.snapshot?.paused == true), 14, color = Wild.muted, modifier = Modifier.padding(2.dp, 16.dp))
            }
            job.state == Job.REVIEW -> item("review") {
                Column(Modifier.padding(top = 14.dp)) { Rows { Item(stringResource(R.string.ready_to_review), press = { stage.go("review:${job.id}") }, start = { Glyph(Icons.eye) }) { Glyph(Icons.forward) } } }
            }
            job.error.isNotEmpty() && !asking -> item("error") { Words(job.error, 14, color = Wild.danger, modifier = Modifier.padding(2.dp, 16.dp)) }
        }
        item("end") { Spacer(Modifier.height(1.dp)) }
    }
    AwayBar(jobs)
    if (chat?.open?.canMessage == true || job.question?.freeText == true) Composer(job, jobs, reply)
}

@Composable
private fun Composer(job: Job, jobs: Jobs, reply: Boolean) {
    val drafts by Agents.drafts.collectAsState()
    val text = drafts[job.id].orEmpty()
    val focus = remember { FocusRequester() }
    if (reply) LaunchedEffect(job.id) { focus.requestFocus() }
    Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp, 12.dp, 12.dp), Arrangement.spacedBy(8.dp), Alignment.Bottom) {
        Field(text, { Agents.draft(job.id, it) }, stringResource(R.string.tell_agent, job.agentName), Modifier.weight(1f).focusRequester(focus), stringResource(R.string.message))
        IconButton(Icons.up, stringResource(R.string.send), 48, Wild.accent, AccentInk, enabled = jobs.live && text.isNotBlank()) { Agents.say(job, text.trim()) }
    }
}

@Composable
private fun Said(entry: Entry) = when (entry.kind) {
    "user" -> You(entry.text)
    "tools" -> Column(Modifier.padding(vertical = 10.dp)) { Rows { entry.tools.forEach { Used(it) } } }
    "note" -> Quiet(entry.text)
    else -> SelectionContainer(Modifier.padding(2.dp, 14.dp)) {
        val code = Wild.control
        Text(remember(entry.text, code) { marked(entry.text, code) }, color = Wild.ink, style = wordStyle(16, 400))
    }
}

@Composable
private fun You(text: String) = Box(Modifier.fillMaxWidth().padding(start = 56.dp, top = 14.dp, bottom = 4.dp), Alignment.CenterEnd) {
    SelectionContainer { Words(text, 16, modifier = Modifier.clip(RoundedCornerShape(14.dp, 14.dp, 4.dp, 14.dp)).background(Wild.soft).padding(14.dp, 10.dp)) }
}

@Composable
private fun Quiet(text: String) = Box(Modifier.fillMaxWidth().padding(2.dp, 2.dp), Alignment.CenterEnd) { Words(text, 13, color = Wild.muted) }

@Composable
private fun Used(tool: ToolUse) = Row(
    Modifier.clip(RowShape).background(Wild.card).fillMaxWidth().heightIn(min = 46.dp).padding(14.dp, 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    val icon = if (tool.failed) Icons.cross else when (tool.icon) {
        "read" -> Icons.eye
        "edit" -> Icons.pencil
        "run" -> Icons.terminal
        "search" -> Icons.search
        "web" -> Icons.globe
        else -> Icons.tool
    }
    Glyph(icon, Wild.muted, 18)
    Words(tool.text, 14, modifier = Modifier.weight(1f), lines = 3)
    if (tool.result.isNotEmpty()) Aside(tool.result)
}

// Changes

@Composable
private fun ColumnScope.Changes(job: Job, jobs: Jobs) {
    var files by remember(job.id) { mutableStateOf<List<ChangedFile>?>(null) }
    var failed by remember(job.id) { mutableStateOf(false) }
    // Looked at again whenever the agent has moved on.
    LaunchedEffect(job.id, job.line, job.state, jobs.reach) {
        if (jobs.live) Agents.ask({ it.changes(job.id) }) { got ->
            files = got.getOrNull() ?: files
            failed = got.isFailure
        }
    }
    val shown = files
    val diffs = rememberDiffs(job.id)
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp, 0.dp, 16.dp, 24.dp)) {
        if (shown == null) item { if (failed) Empty(null, null, stringResource(R.string.fail_other)) else Loading() }
        else if (shown.isEmpty()) item { Empty(null, null, stringResource(R.string.no_changes)) }
        else files(shown, diffs, coloured = true)
    }
    AwayBar(jobs)
}

@Composable
fun Loading() = Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { Orbit(24) }

/** The changes of files that were opened. */
class Diffs(private val job: String) {
    val open = androidx.compose.runtime.mutableStateMapOf<String, io.wildos.link.proto.Diff?>()

    fun toggle(path: String) {
        if (path in open) {
            open.remove(path)
            return
        }
        open[path] = null
        Agents.ask({ it.diff(job, path) }) { got ->
            if (got.isFailure) {
                open.remove(path)
                Agents.complain(got)
            } else if (path in open) open[path] = got.getOrNull()
        }
    }
}

@Composable
fun rememberDiffs(job: String) = remember(job) { Diffs(job) }

/** Files as rows, and the lines under each one that is open. */
fun LazyListScope.files(files: List<ChangedFile>, diffs: Diffs, coloured: Boolean = false, line: @Composable (ChangedFile, io.wildos.link.proto.DiffLine) -> Unit = { _, it -> DiffRow(it) }) {
    files.forEachIndexed { i, file ->
        val opened = file.path in diffs.open
        val last = i == files.lastIndex
        item("file:${file.path}") { Rounded(i == 0, last && !opened, gap = i > 0) { FileRow(file, coloured) { diffs.toggle(file.path) } } }
        if (!opened) return@forEachIndexed
        val diff = diffs.open[file.path]
        if (diff == null) {
            item("wait:${file.path}") { Rounded(false, last) { Box(Modifier.background(Wild.card)) { Loading() } } }
            return@forEachIndexed
        }
        itemsIndexed(diff.lines, key = { at, _ -> "line:${file.path}:$at" }) { at, it ->
            Rounded(false, last && !diff.truncated && at == diff.lines.lastIndex, gap = at == 0) {
                Column(Modifier.background(Wild.card).padding(top = if (at == 0) 6.dp else 0.dp, bottom = if (at == diff.lines.lastIndex) 10.dp else 0.dp)) { line(file, it) }
            }
        }
        if (diff.truncated || diff.lines.isEmpty()) item("cut:${file.path}") {
            Rounded(false, last) { Words(stringResource(R.string.diff_cut), 13, color = Wild.muted, modifier = Modifier.fillMaxWidth().background(Wild.card).padding(16.dp, 8.dp, 16.dp, 12.dp)) }
        }
    }
}

@Composable
private fun Rounded(first: Boolean, last: Boolean, gap: Boolean = false, content: @Composable () -> Unit) {
    val top = if (first) 16.dp else 0.dp
    val bottom = if (last) 16.dp else 0.dp
    Box(Modifier.padding(top = if (gap) 3.dp else 0.dp).fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom))) { content() }
}

@Composable
private fun FileRow(file: ChangedFile, coloured: Boolean, press: () -> Unit) {
    val said = stringResource(R.string.file_changes, file.added, file.removed)
    Item(file.path.substringAfterLast('/'), file.path.substringBeforeLast('/', "").ifEmpty { null }, press, { Glyph(Icons.file) }, low = !coloured) {
        LeftToRight {
            Row(Modifier.semantics { contentDescription = said }, Arrangement.spacedBy(6.dp)) {
                Words("+${file.added}", 13, color = if (coloured) Wild.good else Wild.muted)
                Words("-${file.removed}", 13, color = if (coloured) Wild.danger else Wild.muted)
            }
        }
    }
}

@Composable
fun DiffRow(line: io.wildos.link.proto.DiffLine, modifier: Modifier = Modifier) = LeftToRight {
    val back = when (line.kind) {
        "add" -> Added
        "del" -> Taken
        else -> Wild.card
    }
    Row(Modifier.fillMaxWidth().background(back).then(modifier).padding(end = 12.dp, top = 1.dp, bottom = 1.dp)) {
        val number = if (line.kind == "del") line.old else line.new
        Text(
            number?.toString().orEmpty(), Modifier.widthIn(min = 36.dp).padding(end = 9.dp), Wild.muted, textAlign = androidx.compose.ui.text.style.TextAlign.End, style = codeStyle(12.5f),
        )
        Text(line.text.ifEmpty { " " }, Modifier.weight(1f), if (line.kind == "hunk") Wild.muted else Wild.ink, style = codeStyle(12.5f))
    }
}
