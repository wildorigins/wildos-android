package io.wildos.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import io.wildos.link.proto.NetworkBinder
import io.wildos.link.proto.Prefix
import io.wildos.link.proto.Way
import io.wildos.link.proto.waysTo
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * The networks a PC can be on: the local one, which is not always where the
 * phone's internet comes from, and the person's own VPN. Every socket of the
 * link is tied to one of them, so mobile data by itself is never tried.
 */
object Networks : NetworkBinder {
    private class Known(val way: Way<Network>, val addresses: Set<String>, val routes: Set<String>)

    private val known = ConcurrentHashMap<Network, Known>()
    private val watching = ArrayList<Watcher>()
    private var changed: () -> Unit = {}

    fun start(whenChanged: () -> Unit) {
        changed = whenChanged
        val local = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val vpn = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        for ((request, isVpn) in listOf(local to false, vpn to true)) {
            Watcher(isVpn).also {
                manager().registerNetworkCallback(request, it)
                watching.add(it)
            }
        }
    }

    fun stop() {
        watching.forEach { manager().unregisterNetworkCallback(it) }
        watching.clear()
        known.clear()
    }

    private fun manager() = Link.context.getSystemService(ConnectivityManager::class.java)

    private class Watcher(private val vpn: Boolean) : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val now = Known(
                Way(network, vpn, properties.routes.map { Prefix(it.destination.address, it.destination.prefixLength) }),
                properties.linkAddresses.map { it.address.hostAddress ?: "" }.toSet(), properties.routes.map { it.destination.toString() }.toSet(),
            )
            val before = known.put(network, now)
            if (before == null || before.addresses != now.addresses || before.routes != now.routes) changed()
        }

        override fun onLost(network: Network) {
            if (known.remove(network) != null) changed()
        }
    }

    override fun ways(host: InetAddress): List<(Socket) -> Unit> =
        waysTo(host, known.values.map { it.way }).map { network -> { socket -> network.bindSocket(socket) } }

    override fun bind(socket: DatagramSocket) {
        known.values.firstOrNull { !it.way.vpn }?.way?.network?.bindSocket(socket)
    }

    override val local get() = known.values.any { !it.way.vpn }

    /** Whether the way out is a VPN, for what to say when a PC is out of reach. */
    val vpn get() = known.values.any { it.way.vpn }
}
