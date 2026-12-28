package io.wildos.link

import android.Manifest
import android.app.AppOpsManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    // Permissions are given on Android's own screens; this has everything looked at again.
    private var visit by mutableIntStateOf(0)
    private var explain by mutableStateOf<Access?>(null)
    private var sendTo = ""

    // Android holds notifications, texts and accessibility back from an app that came from a
    // download, and refuses without a word. What was wanted waits here while
    // the person lifts that in App info.
    private var blocked by mutableStateOf(false)
    private var wanted: (() -> Unit)? = null
    private var lifting = false
    private var visiting: Access? = null

    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { given ->
        recheck()
        if (given.any { (name, yes) -> !yes && !shouldShowRequestPermissionRationale(name) } && wanted != null) blocked = true else wanted = null
    }
    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) Outgoing.files(sendTo, it) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        setContent {
            WildTheme {
                val pairing by Link.pairing.collectAsState()
                Box(Modifier.fillMaxSize().background(Wild.ground).safeDrawingPadding(), Alignment.TopCenter) {
                    Column(
                        Modifier.widthIn(max = 560.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                        Arrangement.spacedBy(12.dp),
                    ) { if (pairing == PairState.Idle) Home() else Linking(pairing) }
                }
                explain?.let { AccessDialog(it) }
                if (blocked) BlockedDialog()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Approvals.screen = this
        Link.wake()
        recheck()
        val again = wanted
        val visited = visiting
        if (visited != null) {
            visiting = null
            if (visited.allowed()) wanted = null else blocked = true
        } else if (lifting) {
            lifting = false
            // Where Android does not say, asking again is the way to find out.
            if (heldBack() != true && again != null) again()
        }
    }

    /** Whether Android holds this app back as one from a download; null where it does not say. */
    private fun heldBack(): Boolean? = try {
        when (getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow("android:access_restricted_settings", Process.myUid(), packageName)) {
            AppOpsManager.MODE_ALLOWED, AppOpsManager.MODE_DEFAULT -> false
            else -> true
        }
    } catch (_: RuntimeException) {
        null
    }

    private fun askFor(vararg permissions: String) {
        wanted = { askFor(*permissions) }
        ask.launch(arrayOf(*permissions))
    }

    /** What Android gives on a page of its Settings and not in a dialog. */
    private class Access(val title: Int, val text: Int, val page: Intent, val allowed: () -> Boolean)

    private val listener by lazy {
        Access(
            R.string.listener_title, R.string.listener_text,
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, PhoneNotifications.component(this).flattenToString()),
        ) { PhoneNotifications.allowed(this) }
    }
    private val homePicture by lazy {
        Access(R.string.screen_title, R.string.screen_how, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) { HomePicture.allowed(this) }
    }

    private fun visit(access: Access) {
        wanted = { visit(access) }
        visiting = access
        open(access.page)
    }

    override fun onPause() {
        Approvals.screen = null
        super.onPause()
    }

    private fun recheck() {
        visit++
        Link.recheck()
    }

    // Home

    @Composable
    private fun ColumnScope.Home() {
        val pcs by Link.pcs.collectAsState()
        var chosen by rememberSaveable { mutableStateOf("") }
        val pc = pcs.firstOrNull { it.device.id == chosen } ?: pcs.firstOrNull()
        Row(Modifier.padding(top = 20.dp, bottom = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Image(painterResource(R.drawable.brand), null, Modifier.size(32.dp))
            Words(stringResource(R.string.app_name), 26, 550, Modifier.weight(1f, fill = false).semantics { heading() })
            Box(Modifier.clip(RoundedCornerShape(8.dp)).background(Wild.control).padding(horizontal = 8.dp, vertical = 3.dp)) {
                Words(stringResource(R.string.alpha), 13, 480, color = Wild.accentText)
            }
        }
        if (pc == null) {
            Card {
                Words(stringResource(R.string.link_title), 20, 550)
                Words(stringResource(R.string.link_text), 15, color = Wild.muted)
                Spacer(Modifier.height(4.dp))
                WideButton(stringResource(R.string.link_a_pc), Modifier.fillMaxWidth(), primary = true, press = ::startLinking)
            }
            About()
            Spacer(Modifier.height(24.dp))
            return
        }
        if (pcs.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pcs.forEach { WideButton(it.device.name, Modifier.weight(1f), primary = it == pc) { chosen = it.device.id } }
        }
        PcCard(pc)
        val players by PcMedia.players.collectAsState()
        if (pc.reachable) players[pc.device.id].orEmpty().filter { it.title.isNotEmpty() }.forEach { Playing(it, pc.device.name) }
        // Read so a visit to Android's settings redraws the switches.
        val seen = visit
        Group(R.string.group_everyday) {
            Feature(pc, seen, R.string.notifications, R.string.notifications_text, "notifications") { explain = listener }
            Feature(pc, seen, R.string.texts, R.string.texts_text, "sms") { askFor(*Link.TEXT_PERMISSIONS, Manifest.permission.READ_CONTACTS) }
            Feature(pc, seen, R.string.calls, R.string.calls_text, "telephony") { askFor(*Link.CALL_PERMISSIONS, Manifest.permission.READ_CONTACTS) }
            Feature(pc, seen, R.string.clipboard, R.string.clipboard_text, "clipboard") {}
            Feature(pc, seen, R.string.files, R.string.files_text, "share") {}
            if ("share" !in pc.device.off) {
                Local(seen, R.string.browse, R.string.browse_text, Link.BROWSE)
                Local(seen, R.string.photos, R.string.photos_text, Link.PHOTOS)
            }
            Feature(pc, seen, R.string.media, R.string.media_text, "mpris") {}
            Feature(pc, seen, R.string.ring, R.string.ring_text, "findmyphone") {}
            Feature(pc, seen, R.string.screen, R.string.screen_text, HomePicture.FEATURE) { explain = homePicture }
        }
        Group(R.string.group_security) {
            Feature(pc, seen, R.string.approve, R.string.approve_text, "approve") {
                Toast.makeText(this@MainActivity, R.string.approve_needs_lock, Toast.LENGTH_LONG).show()
            }
        }
        val unrestricted = remember(seen) { getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) }
        if (!unrestricted) Group(R.string.group_phone) {
            Tappable(R.string.battery_title, R.string.battery_text, ::appInfo)
        }
        var unlinking by remember { mutableStateOf(false) }
        WideButton(stringResource(R.string.link_another), Modifier.fillMaxWidth(), press = ::startLinking)
        WideButton(stringResource(R.string.unpair, pc.device.name), Modifier.fillMaxWidth()) { unlinking = true }
        About()
        Spacer(Modifier.height(24.dp))
        if (unlinking) Question(
            stringResource(R.string.unpair_title, pc.device.name), stringResource(R.string.unpair_text), stringResource(R.string.unlink),
            { unlinking = false },
        ) { unlinking = false; Link.unpair(pc.device.id) }
    }

    @Composable
    private fun ColumnScope.About() = Group(R.string.group_about) {
        val version = remember { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() }
        Column(Modifier.padding(18.dp, 12.dp)) {
            Words(stringResource(R.string.version, version), 16, 480)
            Words(stringResource(R.string.alpha_text), 14, color = Wild.muted)
        }
        Tappable(R.string.new_versions, R.string.new_versions_text) { web("https://github.com/wildorigins/wildos-android/releases") }
        Tappable(R.string.report, R.string.report_text) { web("https://github.com/wildorigins/wildos-android/issues") }
    }

    private fun web(address: String) = open(Intent(Intent.ACTION_VIEW, Uri.parse(address)))

    @Composable
    private fun PcCard(pc: Pc) = Card {
        Words(pc.device.name, 20, 550)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(if (pc.reachable) Wild.accent else Wild.muted))
            Words(
                when {
                    pc.reachable -> stringResource(R.string.status_connected)
                    pc.device.lastSeen == 0L -> stringResource(R.string.status_never)
                    else -> stringResource(R.string.status_seen, DateUtils.getRelativeTimeSpanString(pc.device.lastSeen).toString().replaceFirstChar { it.lowercase() })
                },
                15, color = Wild.muted,
            )
        }
        if (!pc.reachable) Words(stringResource(R.string.not_connected_hint), 14, color = Wild.muted)
        if (pc.reachable) {
            fun can(feature: String) = feature in pc.offers && feature !in pc.device.off
            Buttons(
                Press(R.string.send_files, can("share")) {
                    sendTo = pc.device.id
                    pick.launch(arrayOf("*/*"))
                },
                Press(R.string.send_clipboard, can("clipboard")) {
                    Toast.makeText(this@MainActivity, Clip.send(this@MainActivity), Toast.LENGTH_SHORT).show()
                },
                Press(R.string.ring_pc, can("findmyphone")) {
                    Thread { Link.engine?.send(pc.device.id, "kdeconnect.findmyphone.request") }.start()
                },
            )
        }
    }

    @Composable
    private fun Playing(player: Player, pc: String) = Card {
        Words(stringResource(R.string.playing_on, pc), 13, color = Wild.muted)
        Words(player.title, 17, 550, lines = 2)
        if (player.artist.isNotEmpty()) Words(player.artist, 15, color = Wild.muted, lines = 1)
        Buttons(
            Press(R.string.previous, player.canPrevious) { PcMedia.press(player, "Previous") },
            Press(if (player.playing) R.string.pause else R.string.play, primary = true) { PcMedia.press(player, "PlayPause") },
            Press(R.string.next, player.canNext) { PcMedia.press(player, "Next") },
        )
    }

    /** A switch the link carries. One that still needs Android's permission is off, and asks when turned on. */
    @Composable
    private fun Feature(pc: Pc, visit: Int, title: Int, text: Int, feature: String, allow: () -> Unit) {
        val ready = remember(visit, feature) { Link.ready(feature) }
        Toggle(title, text, ready && feature !in pc.device.off) { on ->
            Link.setFeature(pc.device.id, feature, on)
            if (on && !ready) allow()
        }
    }

    @Composable
    private fun Local(visit: Int, title: Int, text: Int, key: String) {
        var on by remember(visit) { mutableStateOf(Link.local(key)) }
        Toggle(title, text, on) {
            Link.setLocal(key, it)
            on = Link.local(key)
            if (it && !on) open(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, ownPage()))
        }
    }

    private fun ownPage() = Uri.fromParts("package", packageName, null)
    private fun appInfo() = open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, ownPage()))

    private fun open(intent: Intent) = try {
        startActivity(intent)
    } catch (_: android.content.ActivityNotFoundException) {
        startActivity(Intent(Settings.ACTION_SETTINGS))
    }

    @Composable
    private fun AccessDialog(access: Access) = AlertDialog(
        onDismissRequest = { explain = null },
        containerColor = Wild.card,
        title = { Words(stringResource(access.title), 20, 550) },
        text = { Words(stringResource(access.text), 15, color = Wild.muted) },
        confirmButton = {
            WideButton(stringResource(R.string.go_on), primary = true) {
                explain = null
                visit(access)
            }
        },
        dismissButton = { WideButton(stringResource(R.string.cancel)) { explain = null } },
    )

    @Composable
    private fun BlockedDialog() = AlertDialog(
        onDismissRequest = { blocked = false },
        containerColor = Wild.card,
        title = { Words(stringResource(R.string.blocked_title), 20, 550) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Words(stringResource(R.string.blocked_text), 15, color = Wild.muted)
                Words(stringResource(R.string.blocked_step_1), 15)
                Words(stringResource(R.string.blocked_step_2), 15)
                Words(stringResource(R.string.blocked_step_3), 15)
                Words(stringResource(R.string.blocked_else), 14, color = Wild.muted)
            }
        },
        confirmButton = {
            WideButton(stringResource(R.string.open_app_info), primary = true) {
                blocked = false
                lifting = true
                appInfo()
            }
        },
        dismissButton = { WideButton(stringResource(R.string.cancel)) { blocked = false; wanted = null } },
    )

    // Linking

    private fun startLinking() {
        if (Build.VERSION.SDK_INT >= 33 && !Link.granted(Manifest.permission.POST_NOTIFICATIONS)) {
            ask.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
        Link.startPairing()
    }

    @Composable
    private fun ColumnScope.Linking(state: PairState) {
        BackHandler { Link.stopPairing() }
        Spacer(Modifier.height(40.dp))
        val middle = Modifier.fillMaxWidth()
        when (state) {
            PairState.Looking, PairState.Connecting -> Looking(state == PairState.Connecting)
            is PairState.Code -> {
                Words(state.name, 24, 550, middle, align = TextAlign.Center)
                Words(state.code, 46, 300, middle.padding(vertical = 20.dp), align = TextAlign.Center)
                Words(stringResource(if (state.confirmed) R.string.pair_waiting else R.string.pair_same_code), 16, modifier = middle, color = Wild.muted, align = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                WideButton(stringResource(R.string.pair_match), middle, primary = true, enabled = !state.confirmed, press = Link::confirmPairing)
                WideButton(stringResource(R.string.cancel), middle, press = Link::stopPairing)
            }
            is PairState.Failed -> {
                Words(stringResource(R.string.pair_failed), 24, 550, middle, align = TextAlign.Center)
                Words(
                    stringResource(
                        when (state.reason) {
                            "refused" -> R.string.pair_why_refused
                            "unreachable" -> R.string.pair_why_unreachable
                            "mismatch" -> R.string.pair_why_mismatch
                            "timeout" -> R.string.pair_why_timeout
                            else -> R.string.pair_why_other
                        },
                    ),
                    16, modifier = middle, color = Wild.muted, align = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                WideButton(stringResource(R.string.try_again), middle, primary = true, press = ::startLinking)
                WideButton(stringResource(R.string.close), middle, press = Link::stopPairing)
            }
            PairState.Idle -> {}
        }
    }

    @Composable
    private fun ColumnScope.Looking(connecting: Boolean) {
        val middle = Modifier.fillMaxWidth()
        val found by Link.nearby.collectAsState()
        var quiet by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            delay(12_000)
            quiet = true
            // Keeps looking for as long as this is open.
            while (true) {
                delay(90_000)
                Link.engine?.findNearby(120)
            }
        }
        Words(stringResource(if (connecting) R.string.pair_connecting else R.string.pair_looking), 24, 550, middle, align = TextAlign.Center)
        Words(stringResource(R.string.pair_how), 16, modifier = middle, color = Wild.muted, align = TextAlign.Center)
        if (connecting || found.isEmpty()) Box(middle.padding(20.dp), Alignment.Center) { CircularProgressIndicator(color = Wild.accent, strokeWidth = 3.dp) }
        if (connecting) return
        if (found.isNotEmpty()) Slab {
            found.sortedByDescending { it.pairing }.forEach { pc ->
                Column(Modifier.fillMaxWidth().clickable(pc.pairing, role = Role.Button) { Link.pair(pc.address) }.padding(18.dp, 14.dp)) {
                    Words(pc.name, 17, 480, color = if (pc.pairing) Wild.ink else Wild.muted)
                    Words(stringResource(if (pc.pairing) R.string.pair_ready else R.string.pair_not_open), 14, color = if (pc.pairing) Wild.accentText else Wild.muted)
                }
            }
        }
        if (quiet && found.none { it.pairing }) {
            Words(stringResource(R.string.pair_quiet), 15, modifier = middle, color = Wild.muted, align = TextAlign.Center)
            var address by rememberSaveable { mutableStateOf("") }
            val go = { if (address.isNotBlank()) Link.pair(address.trim()) }
            OutlinedTextField(
                address, { address = it.take(64) }, middle, singleLine = true, label = { Words(stringResource(R.string.pair_address), 14, color = Wild.muted) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go() }),
            )
            WideButton(stringResource(R.string.pair_by_address), middle, enabled = address.isNotBlank(), press = go)
        }
        WideButton(stringResource(R.string.cancel), middle, press = Link::stopPairing)
    }
}

// Pieces

private class Press(val text: Int, val enabled: Boolean = true, val primary: Boolean = false, val press: () -> Unit)

/** Buttons side by side, or one under the other when a word would not fit its button whole. */
@Composable
private fun Buttons(vararg presses: Press) = BoxWithConstraints(Modifier.padding(top = 6.dp)) {
    val measurer = rememberTextMeasurer()
    val words = presses.map { stringResource(it.text) }
    val style = wordStyle(BUTTON_SIZE, BUTTON_WEIGHT)
    val density = LocalDensity.current
    val gaps = 8.dp * (presses.size - 1)
    val room = with(density) { ((maxWidth - gaps) / presses.size - BUTTON_SIDE * 2).toPx() }
    val fits = words.all { text -> text.split(' ').all { measurer.measure(it, style, maxLines = 1).size.width <= room } }
    if (fits) Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(8.dp)) {
        presses.forEachIndexed { i, it -> WideButton(words[i], Modifier.weight(1f).fillMaxHeight(), it.primary, it.enabled, it.press) }
    } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        presses.forEachIndexed { i, it -> WideButton(words[i], Modifier.fillMaxWidth(), it.primary, it.enabled, it.press) }
    }
}

@Composable
private fun Slab(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Wild.card), content = content)

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Wild.card).padding(18.dp), Arrangement.spacedBy(6.dp), content = content)

@Composable
private fun Group(title: Int, content: @Composable ColumnScope.() -> Unit) {
    Words(stringResource(title), 15, 550, Modifier.padding(start = 4.dp, top = 12.dp).semantics { heading() }, Wild.muted)
    Slab(content)
}

@Composable
private fun Toggle(title: Int, text: Int, on: Boolean, change: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = change).padding(18.dp, 12.dp),
    Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Words(stringResource(title), 16, 480)
        Words(stringResource(text), 14, color = Wild.muted)
    }
    Switch(
        on, null,
        colors = SwitchDefaults.colors(
            checkedTrackColor = Wild.accent, checkedThumbColor = AccentInk, uncheckedTrackColor = Wild.track,
            uncheckedThumbColor = Color.White, uncheckedBorderColor = Color.Transparent,
        ),
    )
}

@Composable
private fun Tappable(title: Int, text: Int, press: () -> Unit) =
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = press).padding(18.dp, 12.dp)) {
        Words(stringResource(title), 16, 480)
        Words(stringResource(text), 14, color = Wild.muted)
    }

@Composable
private fun Question(title: String, text: String, yes: String, dismiss: () -> Unit, confirm: () -> Unit) = AlertDialog(
    onDismissRequest = dismiss, containerColor = Wild.card,
    title = { Words(title, 20, 550) }, text = { Words(text, 15, color = Wild.muted) },
    confirmButton = { WideButton(yes, primary = true, press = confirm) },
    dismissButton = { WideButton(stringResource(R.string.cancel), press = dismiss) },
)
