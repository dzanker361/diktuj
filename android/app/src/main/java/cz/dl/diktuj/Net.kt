package cz.dl.diktuj

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL

/**
 * Spojení do domácí sítě vždy přes Wi-Fi.
 *
 * Android (hlavně Xiaomi s „Wi-Fi asistentem“) někdy posílá provoz přes mobilní data, i když je Wi-Fi
 * připojená – třeba když Wi-Fi slabě signalizuje nebo „nemá internet“. Pak se počítač „nedá najít“,
 * přestože je ve stejné síti. Proto se spojení na počítač otevírá výslovně přes Wi-Fi síť.
 */
object Net {
    fun wifi(ctx: Context): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        cm.activeNetwork?.let { n ->
            if (cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) return n
        }
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    fun onWifi(ctx: Context): Boolean = wifi(ctx) != null

    /** IPv4 adresa telefonu ve Wi-Fi síti (s délkou prefixu). */
    fun wifiAddress(ctx: Context): LinkAddress? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        val n = wifi(ctx) ?: return null
        return cm.getLinkProperties(n)?.linkAddresses?.firstOrNull { it.address is Inet4Address }
    }

    fun open(ctx: Context, url: String, connectMs: Int, readMs: Int): HttpURLConnection {
        val u = URL(url)
        val conn = (wifi(ctx)?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        conn.connectTimeout = connectMs
        conn.readTimeout = readMs
        conn.useCaches = false
        return conn
    }
}
