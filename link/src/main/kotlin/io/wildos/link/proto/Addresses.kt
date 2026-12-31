package io.wildos.link.proto

import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Where a device can be reached, and which way there leads. */
object Addresses {
    /** The most either side keeps of the other's. */
    const val MOST = 16

    // Containers and virtual machines, and mobile data, whose addresses nobody outside can dial.
    private val UNREACHABLE = Regex("^(docker|br-|veth|virbr|vnet|podman|lxc|waydroid|dummy|rmnet|r_rmnet|v4-|ccmni|seth|pdp|wwan)")
    private val VPN = Regex("^(tailscale|wg|tun|utun|ppp|ipsec|zt)")
    private val V4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val V6 = Regex("^[0-9a-fA-F:]*:[0-9a-fA-F:.]*$")

    fun isVpnName(name: String) = VPN.containsMatchIn(name)

    /** This device's own, best first: the local network, then a VPN, and IPv4 before IPv6. */
    fun own(): List<String> = try {
        order(NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }.flatMap { card -> card.inetAddresses.toList().map { card.name to it } })
    } catch (_: IOException) {
        emptyList()
    } catch (_: NullPointerException) {
        // What Java gives when there is no interface at all.
        emptyList()
    }

    fun order(found: List<Pair<String, InetAddress>>): List<String> = found
        .filter { (name, address) -> !UNREACHABLE.containsMatchIn(name) && usable(address) }
        .sortedBy { (name, address) -> (if (address is Inet4Address) 0 else 2) + (if (isVpnName(name)) 1 else 0) }
        .map { text(it.second) }.distinct().take(MOST)

    /** What a paired device says of itself. Names are left out: looking one up would tell a stranger. */
    fun parse(said: List<String>): List<String> = said.asSequence().take(64).mapNotNull(::literal).filter(::usable).map(::text).distinct().take(MOST).toList()

    /** An address written as numbers; null for anything that would have to be looked up. */
    fun literal(text: String): InetAddress? {
        if (text.length > 45 || !(V4.matches(text) || V6.matches(text))) return null
        return try {
            InetAddress.getByName(text)
        } catch (_: IOException) {
            null
        }
    }

    /** The order a lost device is dialled in: where it last answered, then what it said. */
    fun candidates(device: PairedDevice): List<String> =
        (listOf(device.address) + device.addresses).filter { it.isNotEmpty() }.distinct().take(MOST + 1)

    /** Whether a connection made from this address runs over a VPN. */
    fun overVpn(local: InetAddress?): Boolean = try {
        local != null && NetworkInterface.getByInetAddress(local)?.let { isVpnName(it.name) } == true
    } catch (_: IOException) {
        false
    }

    private fun usable(address: InetAddress) =
        !address.isLoopbackAddress && !address.isLinkLocalAddress && !address.isAnyLocalAddress && !address.isMulticastAddress

    private fun text(address: InetAddress): String = (address.hostAddress ?: "").substringBefore('%')
}

/** One route a network has: everything whose first `length` bits are those of `address`. */
class Prefix(private val address: InetAddress, private val length: Int) {
    val everything get() = length == 0

    fun contains(other: InetAddress): Boolean {
        if ((address is Inet6Address) != (other is Inet6Address)) return false
        val a = address.address
        val b = other.address
        return (0 until length.coerceAtMost(a.size * 8)).all { bit -> (a[bit / 8].toInt() xor b[bit / 8].toInt()) shr (7 - bit % 8) and 1 == 0 }
    }
}

/** A network the phone is on, as far as choosing between them goes. */
class Way<T>(val network: T, val vpn: Boolean, val routes: List<Prefix>)

/**
 * The networks to try for an address, best first. The PC's own network wins.
 * An address that is not on it may be behind the VPN, or a router further
 * along. Mobile data by itself is never one of these: a PC is not there, and
 * its address would only be shown to strangers.
 */
fun <T> waysTo(host: InetAddress, ways: List<Way<T>>): List<T> {
    val near = ways.filter { !it.vpn && it.routes.any { route -> !route.everything && route.contains(host) } }
    val vpn = ways.filter { it.vpn && it.routes.any { route -> route.contains(host) } }
    val far = ways.filter { !it.vpn && it !in near }
    return (near + vpn + far).map { it.network }
}

/**
 * How often to look for a PC that does not answer. On a local network that
 * costs next to nothing. Over a VPN each try wakes the mobile radio, so they
 * get further apart until something changes: a network, or the person opening the app.
 */
class Patience(private val first: Long = 30_000, private val longest: Long = 15 * 60_000) {
    private var wait = 0L
    private var next = 0L

    @Synchronized fun due(now: Long): Boolean {
        // A little early is on time: the clock behind this is not exact.
        if (now < next - 2_000) return false
        wait = if (wait == 0L) first else minOf(wait * 2, longest)
        next = now + wait
        return true
    }

    @Synchronized fun reset() {
        wait = 0
        next = 0
    }
}
