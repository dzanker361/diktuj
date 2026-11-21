package cz.dl.diktuj

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Najde počítače s běžícím `diktuj receive` v domácí síti (UDP broadcast "DIKTUJ?").
 * Počítač odpoví jménem, portem a otiskem stroje – token se sítí neposílá.
 */
object Discovery {
    data class Found(val name: String, val host: String, val machineId: String)

    private const val PORT = 8765
    private val MAGIC = "DIKTUJ?".toByteArray()

    /** Volat mimo hlavní vlákno. */
    fun search(ctx: Context, timeoutMs: Long = 1500): List<Found> {
        val found = LinkedHashMap<String, Found>()
        val targets = LinkedHashSet<InetAddress>()
        targets += InetAddress.getByName("255.255.255.255")
        wifiBroadcast(ctx)?.let { targets += it }
        val ports = (Profiles.all(ctx).mapNotNull { it.host.substringAfterLast(':', "").toIntOrNull() } + PORT).toSet()
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 250
                for (round in 0 until 2) { // UDP se může ztratit, pošle se dvakrát
                    for (t in targets) for (p in ports) {
                        try { s.send(DatagramPacket(MAGIC, MAGIC.size, t, p)) } catch (_: Exception) { }
                    }
                    val deadline = System.currentTimeMillis() + timeoutMs / 2
                    val buf = ByteArray(1024)
                    while (System.currentTimeMillis() < deadline) {
                        val pkt = DatagramPacket(buf, buf.size)
                        try {
                            s.receive(pkt)
                        } catch (_: SocketTimeoutException) {
                            continue
                        }
                        try {
                            val o = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                            if (o.optInt("diktuj") != 1) continue
                            val ip = pkt.address.hostAddress ?: continue
                            val id = o.optString("id")
                            found[id.ifEmpty { ip }] = Found(o.optString("name", ip), "$ip:${o.optInt("port", PORT)}", id)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return found.values.toList()
    }

    /** Když se počítači změní IP adresa, najde ho podle otisku a adresu v profilu opraví. */
    fun refresh(ctx: Context, pc: Pc): Pc? {
        if (pc.machineId.isEmpty()) return null
        val hit = search(ctx).firstOrNull { it.machineId == pc.machineId } ?: return null
        if (hit.host == pc.host) return null
        val updated = pc.copy(host = hit.host)
        Profiles.upsert(ctx, updated)
        return updated
    }

    private fun wifiBroadcast(ctx: Context): InetAddress? = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val lp = cm.getLinkProperties(cm.activeNetwork)
        val la = lp?.linkAddresses?.firstOrNull { it.address is Inet4Address }
        if (la == null) null else {
            val ip = la.address.address
            val prefix = la.prefixLength
            val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
            val addr = ((ip[0].toInt() and 255) shl 24) or ((ip[1].toInt() and 255) shl 16) or
                ((ip[2].toInt() and 255) shl 8) or (ip[3].toInt() and 255)
            val b = addr or mask.inv()
            InetAddress.getByAddress(byteArrayOf((b ushr 24).toByte(), (b ushr 16).toByte(), (b ushr 8).toByte(), b.toByte()))
        }
    } catch (_: Exception) {
        null
    }
}
