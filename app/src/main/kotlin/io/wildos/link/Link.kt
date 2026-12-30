package io.wildos.link

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import io.wildos.link.proto.ApprovalRequest
import io.wildos.link.proto.Engine
import io.wildos.link.proto.LinkEvents
import io.wildos.link.proto.NearbyPc
import io.wildos.link.proto.NetworkBinder
import io.wildos.link.proto.Packet
import io.wildos.link.proto.PairedDevice
import io.wildos.link.proto.Pairing
import io.wildos.link.proto.Store
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.net.DatagramSocket
import java.net.Socket

class LinkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Link.init(this)
    }
}

/** A paired PC as the screens show it. */
data class Pc(val device: PairedDevice, val reachable: Boolean, val offers: Set<String>)

sealed interface PairState {
    data object Idle : PairState
    data object Looking : PairState
    data object Connecting : PairState
    data class Code(val code: String, val name: String, val confirmed: Boolean) : PairState
    data class Failed(val reason: String) : PairState
}

/** The one link this app runs: the engine while the service is up, and what the screens watch. */
object Link : LinkEvents, NetworkBinder {
    lateinit var context: Context
        private set
    lateinit var store: Store
        private set
    lateinit var prefs: SharedPreferences
        private set

    val main = Handler(Looper.getMainLooper())
    val pcs = MutableStateFlow<List<Pc>>(emptyList())
    val nearby = MutableStateFlow<List<NearbyPc>>(emptyList())
    val pairing = MutableStateFlow<PairState>(PairState.Idle)

    @Volatile var engine: Engine? = null
        private set
    @Volatile private var lan: Network? = null
    private var lanAddresses = emptySet<String>()
    private var underWay: Pairing? = null

    fun init(app: Context) {
        context = app
        prefs = app.getSharedPreferences("link", Context.MODE_PRIVATE)
        store = Store(File(app.filesDir, "link"), KeystoreSealer())
        refresh()
        Notices.createChannels(app)
    }

    val deviceName: String
        get() = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    // The service

    /** Runs the link while there is a PC to talk to, or one being linked. */
    fun wake() {
        val needed = store.all().isNotEmpty() || pairing.value != PairState.Idle
        val service = Intent(context, LinkService::class.java)
        if (!needed) {
            context.stopService(service)
        } else if (engine == null) {
            try {
                context.startForegroundService(service)
            } catch (e: IllegalStateException) {
                // Android refuses this now and then from the background; opening the app starts it.
                Log.w(TAG, "The link could not start from the background", e)
            }
        }
    }

    fun startEngine() {
        if (engine != null) return
        engine = Engine(store, { deviceName }, ::available, this, this).also { it.start() }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        context.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, network)
        if (pairing.value == PairState.Looking) engine?.findNearby(120)
    }

    fun stopEngine() {
        context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        lan = null
        lanAddresses = emptySet()
        val old = engine
        engine = null
        // Closing sockets counts as network work.
        Thread { old?.stop(); refresh() }.start()
    }

    // The PC is on this network even when the phone's internet comes from
    // mobile data, so the link's sockets are tied to it.
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(changed: Network, properties: LinkProperties) {
            val addresses = properties.linkAddresses.map { it.address.hostAddress ?: "" }.toSet()
            if (changed == lan && addresses == lanAddresses) return
            lan = changed
            lanAddresses = addresses
            engine?.networkChanged()
        }

        override fun onLost(lost: Network) {
            if (lost != lan) return
            lan = null
            lanAddresses = emptySet()
            engine?.networkChanged()
        }
    }

    override fun bind(socket: Socket) {
        lan?.bindSocket(socket)
    }

    override fun bind(socket: DatagramSocket) {
        lan?.bindSocket(socket)
    }

    // What this phone can offer

    fun granted(vararg permissions: String) =
        permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun ready(feature: String): Boolean = when (feature) {
        "notifications" -> PhoneNotifications.allowed(context)
        HomePicture.FEATURE -> HomePicture.allowed(context)
        "sms" -> granted(*TEXT_PERMISSIONS)
        "telephony" -> granted(*CALL_PERMISSIONS)
        "approve" -> context.getSystemService(KeyguardManager::class.java).isDeviceSecure
        else -> true
    }

    private fun available(): Set<String> = FEATURES.filter(::ready).toSet()

    val allFiles: Boolean get() = Environment.isExternalStorageManager()

    /** A switch that is this app's own and not the link's. Both start off: they open up the phone's storage. */
    fun local(key: String) = prefs.getBoolean(key, false) && allFiles

    fun setLocal(key: String, on: Boolean) {
        prefs.edit().putBoolean(key, on).apply()
        if (key == PHOTOS && on) Photos.startFromNow()
    }

    /** Permissions may have changed while the app was away. */
    fun recheck() {
        Thread { engine?.featuresChanged(); Texts.recheck(); refresh() }.start()
    }

    fun setFeature(pc: String, feature: String, on: Boolean) {
        Thread {
            engine?.setFeature(pc, feature, on)
                ?: store.update(pc) { it.copy(off = if (on) it.off - feature else it.off + feature) }
            refresh()
        }.start()
    }

    fun unpair(pc: String) {
        Thread {
            engine?.unpair(pc) ?: store.remove(pc)
            removed(pc)
            refresh()
        }.start()
    }

    // Linking a PC

    fun startPairing() {
        pairing.value = PairState.Looking
        wake()
        engine?.findNearby(120)
    }

    fun pair(address: String) {
        if (pairing.value != PairState.Looking) return
        pairing.value = PairState.Connecting
        Thread {
            // The service may still be on its way up.
            var running = engine
            repeat(30) { if (running == null) { Thread.sleep(100); running = engine } }
            try {
                (running ?: throw Pairing.Failed("closed")).pair(address, { underWay = it }) { code, name ->
                    pairing.value = PairState.Code(code, name, false)
                }
                pairing.value = PairState.Idle
            } catch (e: Pairing.Failed) {
                if (pairing.value != PairState.Idle) pairing.value = PairState.Failed(e.reason)
            } finally {
                underWay = null
                running?.findNearby(0)
                refresh()
            }
        }.start()
    }

    fun confirmPairing() {
        val code = pairing.value as? PairState.Code ?: return
        pairing.value = code.copy(confirmed = true)
        Thread { underWay?.confirm(true) }.start()
    }

    fun stopPairing() {
        val under = underWay
        val shown = pairing.value is PairState.Code
        pairing.value = PairState.Idle
        Thread {
            if (shown) under?.confirm(false) else under?.cancel()
            engine?.findNearby(0)
            main.post(::wake)
        }.start()
    }

    // From the engine

    private fun refresh() {
        val running = engine
        pcs.value = store.all().map { Pc(it, running?.reachable(it.id) == true, running?.peerFeatures(it.id) ?: emptySet()) }
        LinkService.refresh()
    }

    override fun changed() = refresh()

    override fun nearby(pcs: List<NearbyPc>) {
        nearby.value = pcs
    }

    override fun connected(deviceId: String) {
        val running = engine ?: return
        Status.connected(running, deviceId)
        Calls.connected(running, deviceId)
        Texts.connected(running, deviceId)
        PcMedia.connected(running, deviceId)
        PhoneNotifications.connected(deviceId)
        Photos.sendNew()
    }

    override fun removed(deviceId: String) {
        PhoneNotifications.forget(deviceId)
        PcMedia.forget(deviceId)
        Photos.forget(deviceId)
        Texts.forget(deviceId)
        main.post(::wake)
    }

    override fun approval(request: ApprovalRequest) = Approvals.ask(request)

    override fun packet(deviceId: String, packet: Packet) {
        val running = engine ?: return
        when {
            packet.type.startsWith("kdeconnect.notification.") -> PhoneNotifications.received(packet)
            packet.type.startsWith("kdeconnect.clipboard") -> Clip.received(deviceId, packet)
            packet.type == "kdeconnect.share.request" -> Incoming.received(running, deviceId, packet)
            packet.type.startsWith("wildos.files.") -> Browse.received(running, deviceId, packet)
            packet.type.startsWith("kdeconnect.sms.") || packet.type.startsWith("wildos.sms.") -> Texts.received(running, deviceId, packet)
            packet.type == "wildos.call.control" -> Calls.control(packet)
            packet.type == "kdeconnect.findmyphone.request" -> Ring.start(nameOf(deviceId))
            packet.type == "kdeconnect.mpris" -> PcMedia.received(running, deviceId, packet)
            packet.type == "wildos.screen.request" -> HomePicture.asked(deviceId)
            packet.type == "kdeconnect.battery.request" -> Status.connected(running, deviceId)
        }
    }

    fun nameOf(deviceId: String) = store.get(deviceId)?.name ?: "PC"

    /** The connected PCs that take this feature now. */
    fun takers(feature: String): List<String> {
        val running = engine ?: return emptyList()
        return store.all().map { it.id }.filter { running.usable(it, feature) }
    }

    /** Keeps the phone awake for the length of a transfer. */
    fun <T> awake(what: () -> T): T {
        val lock = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wildos-link:transfer")
        lock.acquire(30 * 60 * 1000L)
        try {
            return what()
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    const val TAG = "WildLink"
    const val BROWSE = "browse"
    const val PHOTOS = "photos"
    val FEATURES = listOf("notifications", "sms", "telephony", "clipboard", "share", "findmyphone", "mpris", "battery", "approve", HomePicture.FEATURE)
    val TEXT_PERMISSIONS = arrayOf(android.Manifest.permission.RECEIVE_SMS, android.Manifest.permission.SEND_SMS)
    const val READ_TEXTS = android.Manifest.permission.READ_SMS
    val CALL_PERMISSIONS = arrayOf(
        android.Manifest.permission.READ_PHONE_STATE, android.Manifest.permission.READ_CALL_LOG, android.Manifest.permission.ANSWER_PHONE_CALLS,
    )
}
