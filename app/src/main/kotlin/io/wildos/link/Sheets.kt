package io.wildos.link

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.wildos.link.proto.Checkpoint
import io.wildos.link.proto.Job

/** Whichever sheet is up. [id] is the job of the page under it. */
@Composable
fun ColumnScope.SheetFor(name: String, id: String, jobs: Jobs, stage: Stage) {
    // A job can leave the list while its sheet is up.
    var last by remember(id) { mutableStateOf<Job?>(null) }
    (jobs.snapshot?.job(id) ?: Agents.chat.collectAsState().value?.open?.job?.takeIf { it.id == id })?.let { if (it != last) last = it }
    val job = last
    when {
        name == "new" -> NewJob(jobs, stage)
        name == "stopall" -> {
            SheetTitle(stringResource(R.string.stop_all_title), stringResource(R.string.stop_all_text))
            Buttons(
                listOf(
                    Act(stringResource(R.string.cancel)) { stage.sheet("") },
                    Act(stringResource(R.string.stop_them), danger = true) {
                        stage.sheet("")
                        Agents.act(R.string.all_stopped) { it.stopAll() }
                    },
                ),
            )
        }
        name.startsWith("plan:") -> PlanSheet(name.removePrefix("plan:"), stage)
        job == null -> SheetTitle(stringResource(R.string.fail_gone))
        name == "more" -> More(job, stage)
        name == "who" -> Who(job, jobs, stage)
        name == "checkpoints" -> Checkpoints(job, stage)
    }
}

@Composable
private fun More(job: Job, stage: Stage) {
    SheetTitle(job.title)
    Rows {
        Item(stringResource(R.string.hand_off), press = { stage.sheet("who") }, start = { Glyph(Icons.agents) }, whole = true)
        if (!job.chat) Item(stringResource(R.string.checkpoints), press = { stage.sheet("checkpoints") }, start = { Glyph(Icons.history) }, whole = true)
        val waiting = job.state == Job.UP_NEXT || job.state == Job.STOPPED
        if (job.state != Job.IDLE) Item(stringResource(if (waiting) R.string.remove_job else if (job.chat) R.string.stop_chat else R.string.stop_job), press = {
            stage.sheet("")
            Agents.act(if (waiting) R.string.removed else R.string.stopped, { stage.home(job.id) }) { if (waiting) it.remove(job.id) else it.stop(job.id) }
        }, start = { Glyph(Icons.square, Wild.danger) }, ink = Wild.danger, whole = true)
    }
}

@Composable
private fun Who(job: Job, jobs: Jobs, stage: Stage) {
    SheetTitle(stringResource(R.string.hand_off), stringResource(R.string.hand_off_text))
    Rows {
        jobs.snapshot?.agents.orEmpty().filter { it.id != job.agent }.forEach { agent ->
            Item(agent.name, press = {
                stage.sheet("")
                Agents.act(Link.context.getString(R.string.handed, agent.name)) { it.handOff(job.id, agent.id) }
            }, start = { AgentMark(agent.id, agent.name) }, whole = true)
        }
    }
}

@Composable
private fun Checkpoints(job: Job, stage: Stage) {
    var list by remember(job.id) { mutableStateOf<List<Checkpoint>?>(null) }
    LaunchedEffect(job.id) {
        Agents.ask({ it.checkpoints(job.id) }) { got ->
            list = got.getOrNull()
            if (got.isFailure) {
                stage.sheet("")
                Agents.complain(got)
            }
        }
    }
    SheetTitle(stringResource(R.string.checkpoints), stringResource(R.string.checkpoints_text))
    val shown = list ?: return Loading()
    if (shown.isEmpty()) return Words(stringResource(R.string.no_checkpoints), 16, modifier = Modifier.padding(4.dp))
    Rows {
        shown.forEach { point ->
            val time = moment(point.at)
            val name = point.label.ifEmpty { stringResource(if (point.kind == "start") R.string.checkpoint_start else if (point.kind == "restore") R.string.checkpoint_restore else R.string.checkpoint_turn) }
            Item(name, press = {
                stage.sheet("")
                Agents.act(Link.context.getString(R.string.back_to, time)) { it.restore(job.id, point.id) }
            }, whole = true) { Aside(time) }
        }
    }
}

@Composable
private fun NewJob(jobs: Jobs, stage: Stage) {
    val snapshot = jobs.snapshot ?: return
    val drafts by Agents.drafts.collectAsState()
    val text = drafts[NEW].orEmpty()
    var project by rememberSaveable(jobs.pc) { mutableStateOf(snapshot.project) }
    var agent by rememberSaveable(jobs.pc) { mutableStateOf(snapshot.agent) }
    var split by rememberSaveable { mutableStateOf(false) }
    var picking by rememberSaveable { mutableStateOf("") }
    val inProject = snapshot.projects.firstOrNull { it.id == project } ?: snapshot.projects.firstOrNull()
    val by = snapshot.agents.firstOrNull { it.id == agent } ?: snapshot.agents.firstOrNull()
    if (picking.isNotEmpty()) {
        val projects = picking == "project"
        SheetTitle(stringResource(if (projects) R.string.project else R.string.agent))
        Rows {
            (if (projects) snapshot.projects else snapshot.agents).forEach { one ->
                val chosen = one == if (projects) inProject else by
                Item(one.name, press = {
                    if (projects) project = one.id else agent = one.id
                    picking = ""
                }, start = { if (projects) Glyph(Icons.folder) else AgentMark(one.id, one.name) }, whole = true) { if (chosen) Glyph(Icons.check, Wild.accentText) }
            }
        }
        androidx.activity.compose.BackHandler { picking = "" }
        return
    }
    SheetTitle(stringResource(R.string.new_job))
    Field(text, { Agents.draft(NEW, it) }, stringResource(R.string.what_needs_doing), Modifier.fillMaxWidth(), lines = 3, most = 8)
    Column(Modifier.padding(top = 10.dp)) {
        Rows {
            if (inProject != null) Item(inProject.name, press = { picking = "project" }, start = { Glyph(Icons.folder) }) { Glyph(Icons.choose) }
            if (by != null) Item(by.name, press = { picking = "agent" }, start = { Glyph(Icons.agent(by.id)) }) { Glyph(Icons.choose) }
            Row(
                Modifier.clip(RowShape).background(Wild.card).toggleable(split, role = Role.Switch) { split = it }.fillMaxWidth().heightIn(min = 64.dp).padding(16.dp, 10.dp),
                Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
            ) {
                Glyph(Icons.split)
                Column(Modifier.weight(1f)) {
                    Words(stringResource(R.string.split), 16, 480)
                    Words(stringResource(R.string.split_text), 13, color = Wild.muted)
                }
                Switch(split)
            }
        }
    }
    val ready = text.isNotBlank() && inProject != null && by != null && jobs.live
    Buttons(
        listOf(Act(stringResource(if (split) R.string.plan_it else R.string.start), primary = true, enabled = ready) {
            stage.sheet("")
            Agents.start(jobs.pc, text.trim(), inProject!!.id, by!!.id, split)
        }),
        Modifier.padding(top = 12.dp),
    )
}

@Composable
private fun PlanSheet(id: String, stage: Stage) {
    val plans by Agents.plans.collectAsState()
    // Kept while the sheet leaves, when the plan itself has already gone.
    val planned = remember(id) { plans.firstOrNull { it.id == id } }
    val plan = planned?.plan ?: return SheetTitle(stringResource(R.string.plan_lost))
    SheetTitle(plan.title.ifEmpty { planned.text })
    Rows {
        plan.jobs.forEachIndexed { i, job ->
            Item("${i + 1}. ${job.title}", listOfNotNull(job.description.ifEmpty { null }, if (job.after.isEmpty()) null else waitsFor(job.after)).joinToString("\n"), whole = true)
        }
    }
    Buttons(
        listOf(
            Act(stringResource(R.string.discard)) { stage.sheet(""); Agents.discard(id) },
            Act(stringResource(R.string.plan_start), primary = true) { stage.sheet(""); Agents.startPlan(id) },
        ),
        Modifier.padding(top = 12.dp),
    )
}

/** Where the text of a job that is not started yet is kept. */
const val NEW = "new"
