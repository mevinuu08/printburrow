package app.printburrow

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import phoneprint.mdns.Link
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException

/** Finds the home network. Mobile data and VPNs are never used: the printer must not be reachable from outside. */
object Net {
    private val local = Regex("(wlan|swlan|ap|softap|wifi|eth|br-lan)[-_]?\\d*|ap_br_.*|wlan\\d+.*")

    fun links(context: Context): List<Link> {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val good = HashSet<String>(); val bad = HashSet<String>()
        try {
            @Suppress("DEPRECATION")
            for (n in manager.allNetworks) {
                val name = manager.getLinkProperties(n)?.interfaceName ?: continue
                val c = manager.getNetworkCapabilities(n) ?: continue
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) || c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) bad += name
                else if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) good += name
            }
        } catch (e: SecurityException) { }
        return try {
            // The phone's own hotspot is not in the list above, so it is recognised by its name.
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && it.supportsMulticast() && it.name !in bad && (it.name in good || local.matches(it.name)) }
                .map { nic -> Link(nic, nic.inetAddresses.toList().filter { !it.isLoopbackAddress && !it.isMulticastAddress }) }
                .filter { l -> l.addresses.any { it is Inet4Address } }
        } catch (e: SocketException) { emptyList() }
    }

    fun same(a: List<Link>, b: List<Link>) = key(a) == key(b)
    private fun key(l: List<Link>) = l.map { it.nic.name to it.addresses.map { a -> a.hostAddress }.toSet() }.toSet()
}
