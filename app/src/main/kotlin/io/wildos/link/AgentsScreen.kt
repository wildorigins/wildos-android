package io.wildos.link

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.wildos.link.proto.GangerClient
import io.wildos.link.proto.Job
import io.wildos.link.proto.Proof

/** Where the screens can go, and the one thing only their window can do. */
interface Stage {
    /** `job:ID`, `review:ID`, `history` or `controls`; empty for the list. */
    fun go(page: String)

    /** Back to the list, if a page about [job] is still open. */
    fun home(job: String)
    fun sheet(name: String)
    fun prove(title: String, text: String, proven: (Proof) -> Unit)
}

/** Whether merging and new addresses ask for the fingerprint. */
object Guard {
    private const val KEY = "ganger-unguarded"
    val on get() = !Link.prefs.getBoolean(KEY, false)

    fun turnOn() = Link.prefs.edit().putBoolean(KEY, false).apply()
    fun turnOff(@Suppress("UNUSED_PARAMETER") proof: Proof) = Link.prefs.edit().putBoolean(KEY, true).apply()
}

/** The list of jobs, under the Ganger tab. */
@Composable
fun AgentsScreen(jobs: Jobs, stage: Stage) = Box(Modifier.fillMaxSize().background(Wild.ground).safeDrawingPadding(), Alignment.TopCenter) {
    val snapshot = jobs.snapshot
    val now = ticking(1000)
    val scroll = rememberScrollState()
    // Work that is being split shows at the top, where someone further down would miss it.
    val planned = Agents.plans.collectAsState().value.size
    var before by remember { mutableIntStateOf(planned) }
    LaunchedEffect(planned) {
        if (planned > before) scroll.animateScrollTo(0)
        before = planned
    }
    Column(Modifier.widthIn(max = 560.dp).fillMaxSize().verticalScroll(scroll).padding(horizontal = 16.dp)) {
        Row(Modifier.heightIn(min = 66.dp).padding(4.dp, 14.dp, 0.dp, 16.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Words(stringResource(R.string.ganger), 26, 550, Modifier.semantics { heading() })
                Words(status(jobs), 14, color = Wild.muted)
            }
            IconButton(Icons.history, stringResource(R.string.finished_jobs)) { stage.go("history") }
            IconButton(Icons.controls, stringResource(R.string.controls)) { stage.go("controls") }
        }
        val all by Link.pcs.collectAsState()
        val others = all.filter { it.agents }
        if (others.size > 1) Buttons(
            others.map { Act(it.device.name, primary = it.device.id == jobs.pc) { Link.chosen.value = it.device.id; Agents.poke() } }, Modifier.padding(bottom = 12.dp),
        )
        when (jobs.reach) {
            Reach.LIVE, Reach.JOINING -> if (snapshot != null) {
                Plans(jobs, stage)
                Sections(jobs, now, stage)
            }
            Reach.AWAY -> Empty(Icons.away, stringResource(R.string.cant_reach, jobs.name), stringResource(R.string.cant_reach_text))
            Reach.CLOSED -> Empty(Icons.away, stringResource(R.string.agents_closed, jobs.name), stringResource(R.string.agents_closed_text))
            Reach.REFUSED -> Empty(Icons.away, stringResource(R.string.agents_refused, jobs.name), stringResource(R.string.agents_refused_text))
        }
        if (!jobs.live && snapshot != null) {
            val last = snapshot.needsYou + snapshot.review + snapshot.active
            if (last.isNotEmpty()) Section(stringResource(R.string.as_of, clockOrDay(jobs.heard))) {
                Column(Modifier.alpha(0.5f)) {
                    Rows { last.forEach { job -> Item(job.title, lastState(job), start = { AgentMark(job.agent, job.agentName) }) } }
                }
            }
        }
        Spacer(Modifier.height(if (jobs.live) 96.dp else 24.dp))
    }
    if (jobs.live && snapshot != null) NewJobBar(Modifier.align(Alignment.BottomCenter)) { stage.sheet("new") }
}

@Composable
private fun clockOrDay(at: Long): String {
    val day = moment(at)
    val time = clock(at)
    return if (day == time) time else "$day $time"
}

@Composable
private fun status(jobs: Jobs): String {
    val snapshot = jobs.snapshot
    return when {
        !jobs.live -> jobs.name
        snapshot == null -> stringResource(R.string.agents_joining, jobs.name)
        snapshot.paused -> stringResource(R.string.agents_paused)
        snapshot.working > 0 -> pluralStringResource(R.plurals.agents_working, snapshot.working, snapshot.working, jobs.name)
        else -> stringResource(R.string.agents_none, jobs.name)
    }
}

@Composable
private fun lastState(job: Job) = when (job.state) {
    Job.NEEDS_YOU -> stringResource(R.string.needs_you)
    Job.REVIEW -> stringResource(R.string.ready_to_review)
    else -> job.line.ifEmpty { stringResource(R.string.working) }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Words(title, 14, 550, Modifier.padding(4.dp, 20.dp, 4.dp, 8.dp).semantics { heading() }, Wild.muted)
    content()
}

@Composable
private fun Sections(jobs: Jobs, now: Long, stage: Stage) {
    val snapshot = jobs.snapshot ?: return
    val answered by Agents.answered.collectAsState()
    if (snapshot.needsYou.any { !done(it, answered) }) Words(stringResource(R.string.needs_you), 14, 550, Modifier.padding(4.dp, 4.dp, 4.dp, 8.dp).semantics { heading() }, Wild.muted)
    snapshot.needsYou.forEach { job ->
        key(job.id) {
            AnimatedVisibility(!done(job, answered), exit = fadeOut(tween(200)) + scaleOut(tween(340), 0.94f) + shrinkVertically(tween(340, easing = Settle))) {
                Column(Modifier.padding(bottom = 8.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Wild.card).padding(16.dp, 15.dp)) {
                    Row(
                        Modifier.clickable(role = Role.Button) { stage.go("job:${job.id}") }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                    ) {
                        AgentMark(job.agent, job.agentName)
                        Column(Modifier.weight(1f)) {
                            Words(job.title, 16, 480, lines = oneLine())
                            Words(job.project, 13, color = Wild.muted, lines = 1)
                        }
                        Words(span(jobs.age(job.since, now)), 13, color = Wild.muted)
                    }
                    Asking(job, jobs, now, stage, inChat = false)
                }
            }
        }
    }
    if (snapshot.review.isNotEmpty()) Section(stringResource(R.string.ready_to_review)) {
        Rows {
            snapshot.review.forEach { job ->
                Item(job.title, reviewLine(job), { stage.go("review:${job.id}") }, { AgentMark(job.agent, job.agentName) }) { Glyph(Icons.forward) }
            }
        }
    }
    if (snapshot.active.isNotEmpty()) Section(stringResource(R.string.working)) {
        Rows {
            snapshot.active.forEach { job ->
                key(job.id) { WorkingRow(job, span(jobs.age(job.since, now))) { stage.go("job:${job.id}") } }
            }
        }
    }
    if (snapshot.chats.isNotEmpty()) Section(stringResource(R.string.chats)) {
        Rows { snapshot.chats.forEach { job -> Item(job.title, job.project.ifEmpty { job.agentName }, { stage.go("job:${job.id}") }, { AgentMark(job.agent, job.agentName) }) { Aside(span(jobs.age(job.since, now))) } } }
    }
    if (snapshot.upNext.isNotEmpty()) Section(stringResource(R.string.up_next)) {
        Rows { snapshot.upNext.forEach { job -> Item(job.title, waiting(job, snapshot.paused), { stage.go("job:${job.id}") }, { AgentMark(job.agent, job.agentName) }) } }
    }
}

private fun done(job: Job, answered: Set<String>) = (job.question?.requestId ?: job.network?.requestId) in answered

@Composable
private fun WorkingRow(job: Job, time: String, press: () -> Unit) = Row(
    Modifier.pressable(RowShape, Wild.card, press = press).fillMaxWidth().heightIn(min = 64.dp).padding(16.dp, 10.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
) {
    AgentMark(job.agent, job.agentName, working = true)
    Column(Modifier.weight(1f)) {
        Words(job.title, 16, 480, lines = oneLine())
        Doing(job, 13)
    }
    Aside(time)
}

/** What it is doing now, each new thing rising into place. */
@Composable
fun Doing(job: Job, size: Int) = AnimatedContent(
    job.line, transitionSpec = {
        ContentTransform(fadeIn(tween(350)) + slideInVertically(tween(350, easing = Settle)) { it / 2 }, fadeOut(tween(90)), sizeTransform = SizeTransform(clip = false))
    }, label = "doing",
) { Words(it.ifEmpty { stringResource(R.string.getting_started) }, size, color = Wild.muted, lines = oneLine()) }

@Composable
private fun reviewLine(job: Job): String = listOfNotNull(
    job.project.ifEmpty { null },
    job.files?.let { pluralStringResource(R.plurals.files_count, it, it) },
    when (job.checks) {
        "passed" -> stringResource(R.string.checks_passed)
        "failed" -> stringResource(R.string.checks_failed)
        "running" -> stringResource(R.string.checks_running)
        else -> null
    },
).joinToString(", ")

@Composable
fun waiting(job: Job, paused: Boolean): String = when {
    job.state == Job.STOPPED -> job.error.ifEmpty { stringResource(R.string.stopped_by_you) }
    job.waitsFor.isNotEmpty() -> waitsFor(job.waitsFor)
    paused -> stringResource(R.string.paused)
    else -> job.line.ifEmpty { waitsFor(emptyList()) }
}

/** What an agent asks and the buttons to answer it with. */
@Composable
fun Asking(job: Job, jobs: Jobs, now: Long, stage: Stage, inChat: Boolean) {
    val network = job.network
    val question = job.question
    val top = if (inChat) Modifier else Modifier.padding(top = 9.dp)
    when {
        network != null -> {
            Words(stringResource(R.string.net_ask), 16, modifier = top)
            Code(network.host, 14f, Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Wild.control).padding(10.dp, 7.dp))
            fun answer(how: (GangerClient) -> Unit) = Agents.answer(network.requestId, how)
            val title = stringResource(R.string.net_always_title)
            val text = stringResource(R.string.net_always_text, network.host)
            Buttons(
                listOf(
                    Act(stringResource(R.string.net_no)) { answer { it.network(job.id, network.requestId, once = false) } },
                    // Always the fingerprint, whatever the switch in Controls says: this one lasts.
                    Act(stringResource(R.string.net_always)) { stage.prove(title, text) { proof -> answer { it.networkAlways(job.id, network.requestId, proof) } } },
                    Act(stringResource(R.string.net_once), primary = true) { answer { it.network(job.id, network.requestId, once = true) } },
                ),
                Modifier.padding(top = 12.dp),
            )
            val left = ((jobs.left(network.holdUntil, now) + 999) / 1000).toInt()
            Words(
                if (network.holdUntil > 0 && left > 0) pluralStringResource(R.plurals.net_waiting, left, left) else stringResource(R.string.net_passed),
                13, color = Wild.muted, modifier = Modifier.padding(top = 10.dp),
            )
        }
        question != null -> {
            if (!inChat) Words(question.text, 16, modifier = top)
            else if (question.options.isNotEmpty()) Words(stringResource(if (question.freeText) R.string.choose_or_type else R.string.choose_one), 16)
            val options = question.options.sortedBy { it.primary }.map { option ->
                Act(option.label, option.primary) { Agents.answer(question.requestId, { it.answer(job.id, question.requestId, option.id, null) }) }
            }
            if (options.isNotEmpty()) Buttons(options, Modifier.padding(top = 12.dp))
            else if (!inChat) Buttons(listOf(Act(stringResource(R.string.reply), primary = true) { stage.go("job:${job.id}:reply") }), Modifier.padding(top = 12.dp))
        }
        job.error.isNotEmpty() -> Words(job.error, 16, modifier = top)
    }
}

// Work being split into jobs, until its plan is started or thrown away.
@Composable
private fun Plans(jobs: Jobs, stage: Stage) {
    val plans by Agents.plans.collectAsState()
    val here = plans.filter { it.pc == jobs.pc }
    if (here.isEmpty()) return
    Column(Modifier.padding(top = 4.dp, bottom = 8.dp)) {
        Rows {
            here.forEach { planned ->
                val plan = planned.plan
                val name = jobs.snapshot?.agents?.firstOrNull { it.id == planned.agent }?.name ?: planned.agent
                val failed = planned.lost || plan?.error?.isNotEmpty() == true
                val said = when {
                    planned.lost -> stringResource(R.string.plan_lost)
                    plan == null -> stringResource(R.string.planning)
                    failed -> stringResource(R.string.plan_failed)
                    else -> stringResource(R.string.plan_ready)
                }
                val look = if (plan != null && !failed) ({ stage.sheet("plan:${planned.id}") }) else null
                Item(plan?.title?.ifEmpty { null } ?: planned.text, said, look, { AgentMark(planned.agent, name, working = plan == null && !failed) }) {
                    if (failed) IconButton(Icons.cross, stringResource(R.string.close)) { Agents.dropPlan(planned.id) } else if (look != null) Glyph(Icons.forward)
                }
            }
        }
    }
}

@Composable
private fun NewJobBar(modifier: Modifier, press: () -> Unit) = Box(
    modifier.fillMaxWidth().background(Brush.verticalGradient(0f to Wild.ground.copy(alpha = 0f), 0.55f to Wild.ground)).padding(16.dp, 26.dp, 16.dp, 12.dp), Alignment.Center,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier.widthIn(max = 528.dp).pressable(shape, Wild.control, press = press).border(1.dp, Wild.track, shape).fillMaxWidth().heightIn(min = 54.dp).padding(18.dp, 8.dp, 8.dp, 8.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
    ) {
        Words(stringResource(R.string.what_needs_doing), 16, color = Wild.muted, modifier = Modifier.weight(1f))
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(Wild.accent), Alignment.Center) { Glyph(Icons.plus, AccentInk) }
    }
}
