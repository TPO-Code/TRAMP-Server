package dev.tramp.service

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Chooses the interface addresses the network binding listens on.
 *
 * The server deliberately does not listen on the wildcard address: cellular (`rmnet*`, `ccmni*`,
 * `pdp*`) and loopback interfaces are never exposed. What it *does* listen on is every site-local
 * IPv4 address that is up, which matters when the phone is both a Wi-Fi client and a hotspot. A
 * hotspot uses a private address on a tether interface (`ap0`, `swlan0`, `softap0`, `wlan1`,
 * `rndis0`, `bt-pan`); a phone connected to a home network uses `wlan0`. Restricting the listener
 * to whichever address the system happened to enumerate first is what previously made the phone
 * reachable over Bluetooth but not over its own hotspot.
 */
object LanAddress {
    /** One enabled, non-cellular, site-local IPv4 address. */
    data class Candidate(val address: InetAddress, val interfaceName: String, val tether: Boolean) {
        val hostAddress: String get() = address.hostAddress ?: ""
    }

    private val cellularPrefixes = listOf("rmnet", "ccmni", "pdp", "clat", "v4-rmnet")
    private val tetherPrefixes = listOf("ap", "swlan", "softap", "wlan1", "rndis", "bt-pan", "usb")

    /**
     * Every address the network listener should bind, most useful first.
     *
     * A tether interface is preferred over a Wi-Fi client interface because a hotspot is the
     * interface a nearby computer can actually reach when the phone is offline; the others are
     * still bound so a home-network client keeps working.
     */
    fun candidates(): List<Candidate> {
        val found = ArrayList<Candidate>()
        try {
            for (networkInterface in NetworkInterface.getNetworkInterfaces()) {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val name = networkInterface.name ?: ""
                val lowered = name.lowercase()
                if (cellularPrefixes.any { lowered.startsWith(it) }) continue
                val tether = tetherPrefixes.any { lowered.startsWith(it) }
                for (address in networkInterface.inetAddresses) {
                    if (address !is Inet4Address) continue
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                    if (!address.isSiteLocalAddress) continue
                    found.add(Candidate(address, name, tether))
                }
            }
        } catch (e: Exception) {
            return emptyList()
        }
        return found
            .distinctBy { it.hostAddress }
            .sortedWith(
                compareByDescending<Candidate> { it.tether }
                    .thenBy { if (it.interfaceName.lowercase().startsWith("wlan0")) 1 else 0 }
                    .thenBy { it.interfaceName },
            )
    }

    /** The single address used for display; the listener binds every candidate. */
    fun pick(): InetAddress? = candidates().firstOrNull()?.address
}
