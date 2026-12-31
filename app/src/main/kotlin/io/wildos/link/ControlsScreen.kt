package io.wildos.link

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.wildos.link.proto.Limit
import io.wildos.link.proto.PastJob
import io.wildos.link.proto.Tell
import kotlinx.coroutines.delay

@Composable
fun ControlsScreen(jobs: Jobs, stage: Stage) = Over {
    TopBar(stringResource(R.string.controls), back = { stage.go("") })
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp, 0.dp, 16.dp, 24.dp)) {
        AwayBar(jobs)
        Column(Modifier.alpha(if (jobs.live) 1f else 0.5f)) {
            Rows {
                // Moves at once, and back if the PC did not take it.
                var wanted by remember(jobs.snapshot?.paused) { mutableStateOf(jobs.snapshot?.paused == true) }
                Flip(Icons.pause, stringResource(R.string.pause_new), stringResource(R.string.pause_new_text), wanted, jobs.live) { on ->
                    wanted = on
                    Agents.ask({ it.pause(on) }) { result ->
                        if (result.isFailure) wanted = !on
                        Agents.complain(result)
                    }
                }
                Item(stringResource(R.string.stop_all), press = if (jobs.live) ({ stage.sheet("stopall") }) else null, start = { Glyph(Icons.square, Wild.danger) }, ink = Wild.danger, whole = true)
            }
        }
        var limits by remember(jobs.pc) { mutableStateOf<List<Limit>>(emptyList()) }
        LaunchedEffect(jobs.pc, jobs.reach) { if (jobs.live) Agents.ask({ it.limits() }) { limits = it.getOrDefault(limits) } }
        val now = ticking(30_000)
        if (limits.isNotEmpty()) Group(stringResource(R.string.plan_limits)) {
            limits.forEach { limit ->
                Row(Modifier.clip(RowShape).background(Wild.card).fillMaxWidth().padding(16.dp, 14.dp), Arrangement.spacedBy(14.dp)) {
                    AgentMark(limit.agent, limit.name)
                    Column(Modifier.weight(1f)) {
                        Words(listOf(limit.name, limit.label).filter(String::isNotEmpty).joinToString(", "), 16, 480)
                        val left = if (limit.resetsAt == 0L) 0 else jobs.left(limit.resetsAt, now)
                        resets(if (limit.resetsAt == 0L) 0 else now + left, now)?.let { Words(it, 13, color = Wild.muted) }
                        Box(Modifier.padding(top = 9.dp).fillMaxWidth().height(7.dp).clip(RoundedCornerShape(3.dp)).background(Wild.track)) {
                            Box(Modifier.fillMaxWidth(limit.percent / 100f).fillMaxHeight().background(Wild.accent, RoundedCornerShape(3.dp)))
                        }
                    }
                    Aside(stringResource(R.string.percent, limit.percent))
                }
            }
        }
        Group(stringResource(R.string.notifications)) {
            var tell by remember { mutableStateOf(AgentAlerts.tell) }
            Column(Modifier.selectableGroup(), Arrangement.spacedBy(3.dp)) {
                listOf(Tell.NEEDS to R.string.tell_needs, Tell.DONE to R.string.tell_done, Tell.NONE to R.string.tell_never).forEach { (value, name) ->
                    Row(
                        Modifier.clip(RowShape).background(Wild.card).selectable(tell == value, role = Role.RadioButton) { tell = value; AgentAlerts.tell = value }
                            .fillMaxWidth().heightIn(min = 54.dp).padding(16.dp, 10.dp),
                        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
                    ) {
                        Words(stringResource(name), 16, modifier = Modifier.weight(1f))
                        if (tell == value) Glyph(Icons.check, Wild.accentText)
                    }
                }
            }
        }
        Group(stringResource(R.string.group_security)) {
            val finger = remember { Prove.byFinger() }
            var on by remember { mutableStateOf(Guard.on) }
            val title = stringResource(if (finger) R.string.finger_off_title else R.string.lock_off_title)
            val text = stringResource(R.string.finger_off_text)
            Flip(if (finger) Icons.fingerprint else Icons.lock, stringResource(if (finger) R.string.finger_merge else R.string.lock_merge), stringResource(R.string.finger_merge_text), on) { wanted ->
                if (wanted) {
                    Guard.turnOn()
                    on = true
                } else stage.prove(title, text) { Guard.turnOff(it); on = false }
            }
        }
        Group(stringResource(R.string.group_phone)) {
            Item(stringResource(R.string.add_home), stringResource(R.string.add_home_text), { HomeIcon.add() }, { Glyph(Icons.phone) }, whole = true)
        }
    }
}

@Composable
private fun Flip(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, text: String, on: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) = Item(
    title, text, start = { Glyph(icon) }, whole = true, modifier = Modifier.clip(RowShape).toggleable(on, enabled, Role.Switch, change),
) { Switch(on) }

/** Ganger's own icon on the home screen, which opens the agents. */
object HomeIcon {
    fun add() {
        val context = Link.context
        val shortcuts = context.getSystemService(ShortcutManager::class.java)
        if (!shortcuts.isRequestPinShortcutSupported) return Agents.say(context.getString(R.string.add_home_cannot))
        val icon = ShortcutInfo.Builder(context, "agents")
            .setShortLabel(context.getString(R.string.ganger))
            .setIcon(Icon.createWithResource(context, R.mipmap.ic_agents))
            .setIntent(Intent(MainActivity.AGENTS, null, context, MainActivity::class.java))
            .build()
        val added = PendingIntent.getBroadcast(context, 0, Intent(context, HomeIconAdded::class.java), PendingIntent.FLAG_IMMUTABLE)
        shortcuts.requestPinShortcut(icon, added.intentSender)
    }
}

class HomeIconAdded : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Agents.say(context.getString(R.string.added_home))
}

@Composable
fun HistoryScreen(jobs: Jobs, stage: Stage) = Over {
    var query by rememberSaveable { mutableStateOf("") }
    var found by remember { mutableStateOf<List<PastJob>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(query, jobs.reach) {
        if (found != null) delay(250)
        val asked = query
        if (jobs.live) Agents.ask({ it.history(asked.trim(), 100) }) { got ->
            // An answer to what was typed before would only flicker by.
            if (asked == query) {
                found = got.getOrNull() ?: found
                failed = got.isFailure
            }
        }
    }
    TopBar(stringResource(R.string.finished_jobs), back = { stage.go("") })
    Field(query, { query = it.take(200) }, stringResource(R.string.search_jobs), Modifier.padding(16.dp, 0.dp, 16.dp, 12.dp).fillMaxWidth(), stringResource(R.string.search), most = 1)
    val names = jobs.snapshot?.agents.orEmpty().associate { it.id to it.name }
    val shown = found
    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp, 0.dp, 16.dp, 24.dp)) {
        if (shown == null) item { if (failed) Empty(null, null, stringResource(R.string.fail_other)) else if (jobs.live) Loading() }
        else if (shown.isEmpty()) item { Rows { Item(stringResource(R.string.nothing_found)) } }
        else itemsIndexed(shown, key = { i, it -> "${it.id}:$i" }) { i, job ->
            val top = if (i == 0) 16.dp else 0.dp
            val bottom = if (i == shown.lastIndex) 16.dp else 0.dp
            Box(Modifier.padding(top = if (i > 0) 3.dp else 0.dp).clip(RoundedCornerShape(top, top, bottom, bottom))) {
                Item(job.title, listOf(job.project, outcome(job.outcome)).filter(String::isNotEmpty).joinToString(", "), start = { AgentMark(job.agent, names[job.agent] ?: job.agent) }) { Aside(moment(job.finishedAt)) }
            }
        }
    }
    AwayBar(jobs)
}

@Composable
private fun outcome(outcome: String): String = when (outcome) {
    "merged" -> stringResource(R.string.done_merged)
    "merged_after_changes" -> stringResource(R.string.done_changed)
    "not_kept" -> stringResource(R.string.done_not_kept)
    "thrown_away" -> stringResource(R.string.done_thrown)
    "stopped" -> stringResource(R.string.done_stopped)
    "stopped_at_limit" -> stringResource(R.string.done_limit)
    "finished" -> stringResource(R.string.done_finished)
    else -> ""
}
