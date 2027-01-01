package io.wildos.link

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.wildos.link.proto.GANGER
import io.wildos.link.proto.Proof
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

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
        if (state == null) follow(intent)
        setContent {
            WildTheme {
                val pairing by Link.pairing.collectAsState()
                if (pairing == PairState.Idle) Shell(way, ::prove) { Screen { Home() } } else Linking(pairing)
                explain?.let { AccessDialog(it) }
                if (blocked) BlockedDialog()
            }
        }
    }

    private val way = MutableStateFlow<Way?>(null)
    private var prompt: CancellationSignal? = null

    /** To the agents, from a notification or the icon on the home screen. */
    private fun follow(intent: Intent) {
        if (intent.action == AGENTS) way.value = Way(intent.getStringExtra(PC).orEmpty(), intent.getStringExtra(PAGE).orEmpty().takeIf(PAGES::matches).orEmpty())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        follow(intent)
    }

    private fun prove(title: String, text: String, proven: (Proof) -> Unit) {
        prompt?.cancel()
        prompt = Prove.ask(this, title, text, proven)
    }

    override fun onStart() {
        super.onStart()
        Agents.shown()
    }

    override fun onStop() {
        Agents.hidden()
        super.onStop()
    }

    companion object {
        const val AGENTS = "io.wildos.link.AGENTS"
        private const val PC = "pc"
        private const val PAGE = "page"
        private val PAGES = Regex("(job|review):[^:\n]+(:reply)?")

        fun toJob(context: Context, pc: String, job: String, review: Boolean, reply: Boolean): Intent {
            val page = (if (review) "review:" else "job:") + job + if (reply) ":reply" else ""
            // The address only tells one notification's intent from another's.
            return Intent(AGENTS, Uri.fromParts("wildos-agents", "$pc/$page", null), context, MainActivity::class.java)
                .putExtra(PC, pc).putExtra(PAGE, page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
        val chosen by Link.chosen.collectAsState()
        val pc = pcs.firstOrNull { it.device.id == chosen } ?: pcs.firstOrNull()
        Row(Modifier.padding(4.dp, 14.dp, 4.dp, 18.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Image(painterResource(R.drawable.brand), null, Modifier.size(32.dp))
            Words(stringResource(R.string.app_name), 26, 550, Modifier.semantics { heading() })
        }
        if (pc == null) {
            Card {
                Badge(Icons.pc, 52)
                Words(stringResource(R.string.link_title), 22, 550)
                Words(stringResource(R.string.link_text), 15, color = Wild.muted)
                WideButton(stringResource(R.string.link_a_pc), Modifier.fillMaxWidth(), primary = true, press = ::startLinking)
            }
            About()
            Spacer(Modifier.height(24.dp))
            return
        }
        if (pcs.size > 1) Row(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(8.dp)) {
            pcs.forEach { WideButton(it.device.name, Modifier.weight(1f), primary = it == pc) { Link.chosen.value = it.device.id; Agents.poke() } }
        }
        // Read so a visit to Android's settings redraws the switches.
        val seen = visit
        PcCard(pc, seen)
        val players by PcMedia.players.collectAsState()
        if (pc.reachable) players[pc.device.id].orEmpty().filter { it.title.isNotEmpty() }.forEach { Playing(it, pc.device.name) }
        val name = pc.device.name
        if (pc.device.ganger) Group(stringResource(R.string.group_on_pc, name)) {
            Line(
                Modifier.clip(RowShape).background(Wild.card).toggleable(pc.device.wants(GANGER), role = Role.Switch) { on ->
                    if (on && Build.VERSION.SDK_INT >= 33 && !Link.granted(Manifest.permission.POST_NOTIFICATIONS)) askFor(Manifest.permission.POST_NOTIFICATIONS)
                    Link.setFeature(pc.device.id, GANGER, on)
                },
                { Image(painterResource(R.drawable.ganger), null, Modifier.size(30.dp)) }, stringResource(R.string.ganger), stringResource(R.string.ganger_text),
            ) { Switch(pc.device.wants(GANGER)) }
        }
        Group(stringResource(R.string.group_everyday, name)) {
            Feature(pc, seen, Icons.message, R.string.notifications, R.string.notifications_text, "notifications") { explain = listener }
            if (Link.prefs.getBoolean(PhoneNotifications.CODES_HIDDEN, false) && "notifications" !in pc.device.off) {
                Line(Icons.info, stringResource(R.string.codes_hidden), stringResource(R.string.codes_hidden_text), press = { open(Intent("android.settings.NOTIFICATION_SETTINGS")) })
            }
            Feature(pc, seen, Icons.bubble, R.string.texts, R.string.texts_text, "sms") { askFor(*Link.TEXT_PERMISSIONS, Link.READ_TEXTS, Manifest.permission.READ_CONTACTS) }
            // Turned on before the PC had Messages, or allowed only in part.
            if ("sms" !in pc.device.off && Link.ready("sms") && !Link.granted(Link.READ_TEXTS)) {
                Line(Icons.bubble, stringResource(R.string.earlier_texts), stringResource(R.string.earlier_texts_text), press = { askFor(Link.READ_TEXTS, Manifest.permission.READ_CONTACTS) }) {
                    Words(stringResource(R.string.allow), 14, 550, color = Wild.accent)
                }
            }
            Feature(pc, seen, Icons.call, R.string.calls, R.string.calls_text, "telephony") { askFor(*Link.CALL_PERMISSIONS, Manifest.permission.READ_CONTACTS) }
            Feature(pc, seen, Icons.clipboard, R.string.clipboard, R.string.clipboard_text, "clipboard") {}
            Feature(pc, seen, Icons.download, R.string.files, R.string.files_text, "share") {}
            if ("share" !in pc.device.off) {
                Local(seen, Icons.grid, R.string.browse, R.string.browse_text, Link.BROWSE)
                Local(seen, Icons.photo, R.string.photos, R.string.photos_text, Link.PHOTOS)
            }
            Feature(pc, seen, Icons.play, R.string.media, R.string.media_text, "mpris") {}
            Feature(pc, seen, Icons.find, R.string.ring, R.string.ring_text, "findmyphone") {}
            Feature(pc, seen, Icons.phone, R.string.live, R.string.live_text, Live.FEATURE) {
                if (Build.VERSION.SDK_INT >= 33) askFor(Manifest.permission.POST_NOTIFICATIONS)
            }
            Feature(pc, seen, Icons.phone, R.string.screen, R.string.screen_text, HomePicture.FEATURE) { explain = homePicture }
        }
        Group(stringResource(R.string.group_security)) {
            Feature(pc, seen, Icons.fingerprint, R.string.approve, R.string.approve_text, "approve") {
                Toast.makeText(this@MainActivity, R.string.approve_needs_lock, Toast.LENGTH_LONG).show()
            }
        }
        Words(stringResource(R.string.approve_also), 13, color = Wild.muted, modifier = Modifier.padding(4.dp, 8.dp, 4.dp, 0.dp))
        var unlinking by remember { mutableStateOf(false) }
        Group(stringResource(R.string.group_phone)) {
            val free = remember(seen) { getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) }
            Line(
                Icons.battery, stringResource(R.string.battery_title), stringResource(if (free) R.string.battery_free else R.string.battery_held),
                tint = if (free) Wild.ink else Wild.warn, press = ::appInfo,
            ) {
                if (free) Words(stringResource(R.string.battery_unrestricted), 14, color = Wild.muted)
                else Box(Modifier.clip(RoundedCornerShape(10.dp)).background(Wild.accent).padding(14.dp, 8.dp)) {
                    Words(stringResource(R.string.battery_fix), 14, 550, color = AccentInk)
                }
            }
            Line(Icons.plus, stringResource(R.string.link_another), press = ::startLinking)
            Line(Icons.unlink, stringResource(R.string.unpair, name), tint = Wild.danger, ink = Wild.danger, press = { unlinking = true })
        }
        About()
        Spacer(Modifier.height(24.dp))
        if (unlinking) Question(
            stringResource(R.string.unpair_title, name), stringResource(R.string.unpair_text), stringResource(R.string.unlink),
            { unlinking = false },
        ) { unlinking = false; Link.unpair(pc.device.id) }
    }

    @Composable
    private fun About() = Group(stringResource(R.string.group_about)) {
        val version = remember { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty().replace('-', ' ') }
        Line(Icons.info, stringResource(R.string.version, version), stringResource(R.string.alpha_text))
        Line(Icons.again, stringResource(R.string.new_versions), stringResource(R.string.new_versions_text), press = { web("https://github.com/wildorigins/wildos-android/releases") })
        Line(Icons.bug, stringResource(R.string.report), stringResource(R.string.report_text), press = { web("https://github.com/wildorigins/wildos-android/issues") })
    }

    private fun web(address: String) = open(Intent(Intent.ACTION_VIEW, Uri.parse(address)))

    /** Not said of a phone on a cable alone. */
    @Suppress("DEPRECATION")
    private fun onWifi() = getSystemService(ConnectivityManager::class.java).run {
        allNetworks.any { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    @Composable
    private fun PcCard(pc: Pc, visit: Int) = Card {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Badge(if (pc.reachable) Icons.pc else null, 52)
            Column {
                Words(pc.device.name, 22, 550)
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(if (pc.reachable) Wild.good else Wild.off))
                    val wifi = remember(pc.reachable, visit) { onWifi() }
                    Words(
                        stringResource(if (!pc.reachable) R.string.status_away else if (pc.via == "vpn") R.string.status_vpn else if (wifi) R.string.status_wifi else R.string.status_connected),
                        14, color = Wild.muted,
                    )
                }
            }
        }
        if (!pc.reachable) Words(stringResource(R.string.not_connected_hint), 14, color = Wild.muted)
        fun can(feature: String) = pc.reachable && feature in pc.offers && feature !in pc.device.off
        Tiles(
            Press(Icons.folder, R.string.send_files, can("share")) {
                sendTo = pc.device.id
                pick.launch(arrayOf("*/*"))
            },
            Press(Icons.clipboard, R.string.clipboard, can("clipboard"), R.string.send_clipboard) {
                Toast.makeText(this@MainActivity, Clip.send(this@MainActivity), Toast.LENGTH_SHORT).show()
            },
            Press(Icons.bell, R.string.ring_pc, can("findmyphone")) {
                Thread { Link.engine?.send(pc.device.id, "kdeconnect.findmyphone.request") }.start()
            },
        )
    }

    @Composable
    private fun Playing(player: Player, pc: String) = Card(Modifier.padding(top = 12.dp)) {
        Column {
            Words(stringResource(R.string.playing_on, pc), 13, color = Wild.muted)
            Words(player.title, 17, 550, lines = 2)
            if (player.artist.isNotEmpty()) Words(player.artist, 14, color = Wild.muted, lines = 1)
        }
        Tiles(
            Press(Icons.previous, R.string.previous, player.canPrevious) { PcMedia.press(player, "Previous") },
            Press(if (player.playing) Icons.pause else Icons.play, if (player.playing) R.string.pause else R.string.play) { PcMedia.press(player, "PlayPause") },
            Press(Icons.next, R.string.next, player.canNext) { PcMedia.press(player, "Next") },
        )
    }

    /** A switch the link carries. One that still needs Android's permission is off, and asks when turned on. */
    @Composable
    private fun Feature(pc: Pc, visit: Int, icon: ImageVector, title: Int, text: Int, feature: String, allow: () -> Unit) {
        val ready = remember(visit, feature) { Link.ready(feature) }
        Toggle(icon, title, text, ready && feature !in pc.device.off) { on ->
            Link.setFeature(pc.device.id, feature, on)
            if (on && !ready) allow()
        }
    }

    @Composable
    private fun Local(visit: Int, icon: ImageVector, title: Int, text: Int, key: String) {
        var on by remember(visit) { mutableStateOf(Link.local(key)) }
        Toggle(icon, title, text, on) {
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
    private fun Linking(state: PairState) {
        BackHandler { Link.stopPairing() }
        when (state) {
            PairState.Looking, PairState.Connecting -> Screen { Looking(state == PairState.Connecting) }
            is PairState.Code -> Page(
                middle = {
                    Badge(Icons.pc, 64)
                    Words(state.name, 16, color = Wild.muted)
                    Words(state.code, 44, 300)
                    Words(stringResource(if (state.confirmed) R.string.pair_waiting else R.string.pair_same_code), 15, color = Wild.muted, align = TextAlign.Center)
                },
            ) {
                WideButton(stringResource(R.string.pair_match), Modifier.fillMaxWidth(), primary = true, enabled = !state.confirmed, press = Link::confirmPairing)
                WideButton(stringResource(if (state.confirmed) R.string.cancel else R.string.pair_differs), Modifier.fillMaxWidth(), press = Link::stopPairing)
            }
            is PairState.Failed -> Page(
                middle = {
                    Badge(Icons.unlink, 64)
                    Words(stringResource(R.string.pair_failed), 26, 550, align = TextAlign.Center)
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
                        15, color = Wild.muted, align = TextAlign.Center,
                    )
                },
            ) {
                WideButton(stringResource(R.string.try_again), Modifier.fillMaxWidth(), primary = true, press = ::startLinking)
                WideButton(stringResource(R.string.close), Modifier.fillMaxWidth(), press = Link::stopPairing)
            }
            PairState.Idle -> {}
        }
    }

    @Composable
    private fun Looking(connecting: Boolean) {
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
        SmallBrand()
        Words(stringResource(R.string.pair_title), 28, 550, Modifier.padding(4.dp, 36.dp, 4.dp, 8.dp).semantics { heading() })
        Words(stringResource(R.string.pair_how), 15, modifier = Modifier.padding(4.dp, 0.dp, 4.dp, 22.dp), color = Wild.muted)
        Row(Modifier.padding(4.dp, 0.dp, 4.dp, 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Orbit(18)
            Words(stringResource(if (connecting) R.string.pair_connecting else R.string.pair_looking), 14, 550, color = Wild.muted)
        }
        if (connecting) return
        Rows {
            found.sortedByDescending { it.pairing }.forEach { pc ->
                Line(
                    Icons.pc, pc.name, stringResource(if (pc.pairing) R.string.pair_ready else R.string.pair_not_open),
                    tint = if (pc.pairing) Wild.ink else Wild.muted, ink = if (pc.pairing) Wild.ink else Wild.muted,
                    press = if (pc.pairing) ({ Link.pair(pc.address) }) else null,
                )
            }
        }
        if (quiet && found.none { it.pairing }) Column(Modifier.padding(top = 16.dp), Arrangement.spacedBy(12.dp)) {
            Words(stringResource(R.string.pair_quiet), 14, modifier = Modifier.padding(horizontal = 4.dp), color = Wild.muted)
            var address by rememberSaveable { mutableStateOf("") }
            val go = { if (address.isNotBlank()) Link.pair(address.trim()) }
            OutlinedTextField(
                address, { address = it.take(64) }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(14.dp),
                label = { Words(stringResource(R.string.pair_address), 14, color = Wild.muted) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go() }),
            )
            WideButton(stringResource(R.string.pair_by_address), Modifier.fillMaxWidth(), enabled = address.isNotBlank(), press = go)
        }
        Spacer(Modifier.height(16.dp))
        WideButton(stringResource(R.string.cancel), Modifier.fillMaxWidth(), press = Link::stopPairing)
        Spacer(Modifier.height(24.dp))
    }
}
