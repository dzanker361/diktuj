package cz.dl.diktuj

import android.content.Context
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Najde počítače s `diktuj receive` ve stejné Wi-Fi síti. Dvě cesty najednou:
 *  1) UDP broadcast "DIKTUJ?" (rychlé, ale některé routery/firewally ho zahodí),
 *  2) projde adresy v síti (x.x.x.1–254) a zeptá se na http://IP:port/hello – funguje i bez UDP.
 * Počítač odpoví jménem, portem a otiskem stroje – token se sítí neposílá.
 */
object Discovery {
    data class Found(val name: String, val host: String, val machineId: String)

    private val DEFAULT_PORTS = listOf(8765, 8766)
    private val MAGIC = "DIKTUJ?".toByteArray()

    private fun ports(ctx: Context): Set<Int> =
        (DEFAULT_PORTS + Profiles.all(ctx).mapNotNull { it.host.substringAfterLast(':', "").toIntOrNull() }).toSet()

    @Volatile
    private var last: Pair<Long, List<Found>>? = null

    /** Volat mimo hlavní vlákno. Trvá nejvýš ~5 s; maxAgeMs > 0 = smí vrátit nedávný výsledek. */
    fun search(ctx: Context, maxAgeMs: Long = 0): List<Found> {
        last?.let { (t, res) -> if (maxAgeMs > 0 && System.currentTimeMillis() - t < maxAgeMs) return res }
        val res = searchNow(ctx)
        last = System.currentTimeMillis() to res
        return res
    }

    private fun searchNow(ctx: Context): List<Found> {
        val found = LinkedHashMap<String, Found>()
        val pool = Executors.newFixedThreadPool(48)
        try {
            val scan = scanTasks(ctx).map { pool.submit(it) }
            udp(ctx).forEach { found[it.machineId.ifEmpty { it.host }] = it }
            for (f in scan) {
                val hit = try { f.get(6, TimeUnit.SECONDS) } catch (_: Exception) { null } ?: continue
                found.putIfAbsent(hit.machineId.ifEmpty { hit.host }, hit)
            }
        } finally {
            pool.shutdownNow()
        }
        return found.values.toList()
    }

    /** Zeptá se jednoho počítače na jméno a otisk (bez tokenu). */
    fun hello(ctx: Context, host: String, connectMs: Int = 2_000): Found? {
        val conn = try {
            Net.open(ctx, "http://$host/hello", connectMs, 2_000)
        } catch (_: Exception) {
            return null
        }
        return try {
            if (conn.responseCode != 200) return null
            val o = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            if (o.optInt("diktuj") != 1) null
            else Found(o.optString("name", host), host, o.optString("id"))
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** Když se počítači změnila IP adresa, najde ho podle otisku a adresu v profilu opraví. */
    fun refresh(ctx: Context, pc: Pc): Pc? {
        if (pc.machineId.isEmpty()) return null
        val hit = search(ctx).firstOrNull { it.machineId == pc.machineId } ?: return null
        return applyHit(ctx, pc, hit)
    }

    /**
     * Projde síť a opraví adresy všech uložených počítačů. Vrací nalezené počítače, které ještě nejsou
     * uložené (aplikace je nabídne k přidání).
     */
    fun refreshAll(ctx: Context): Pair<Int, List<Found>> {
        val hits = search(ctx)
        var updated = 0
        val known = HashSet<String>()
        for (pc in Profiles.all(ctx)) {
            val hit = hits.firstOrNull { it.machineId.isNotEmpty() && it.machineId == pc.machineId }
                ?: hits.firstOrNull { pc.machineId.isEmpty() && it.host == pc.host }
                ?: continue
            known += hit.machineId.ifEmpty { hit.host }
            if (applyHit(ctx, pc, hit) != null) updated++
        }
        return updated to hits.filter { it.machineId.ifEmpty { it.host } !in known }
    }

    private fun applyHit(ctx: Context, pc: Pc, hit: Found): Pc? {
        val updated = pc.copy(host = hit.host, machineId = hit.machineId.ifEmpty { pc.machineId })
        if (updated == pc) return null
        Profiles.upsert(ctx, updated)
        return updated
    }

    private fun udp(ctx: Context): List<Found> {
        val out = ArrayList<Found>()
        val targets = LinkedHashSet<InetAddress>()
        targets += InetAddress.getByName("255.255.255.255")
        broadcastAddress(ctx)?.let { targets += it }
        val ports = ports(ctx)
        try {
            DatagramSocket().use { s ->
                Net.wifi(ctx)?.let { try { it.bindSocket(s) } catch (_: Exception) { } }
                s.broadcast = true
                s.soTimeout = 250
                repeat(2) { // UDP se může ztratit, pošle se dvakrát
                    for (t in targets) for (p in ports) {
                        try { s.send(DatagramPacket(MAGIC, MAGIC.size, t, p)) } catch (_: Exception) { }
                    }
                    val deadline = System.currentTimeMillis() + 750
                    val buf = ByteArray(1024)
                    while (System.currentTimeMillis() < deadline) {
                        val pkt = DatagramPacket(buf, buf.size)
                        try { s.receive(pkt) } catch (_: SocketTimeoutException) { continue }
                        try {
                            val o = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                            val ip = pkt.address.hostAddress ?: continue
                            if (o.optInt("diktuj") == 1) {
                                out += Found(o.optString("name", ip), "$ip:${o.optInt("port", 8765)}", o.optString("id"))
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** Úkoly „zeptej se x.x.x.N:port/hello“ pro celou /24 síť telefonu. */
    private fun scanTasks(ctx: Context): List<Callable<Found?>> {
        val la = Net.wifiAddress(ctx) ?: return emptyList()
        val ip = la.address.address
        val own = ip[3].toInt() and 255
        val prefix = "${ip[0].toInt() and 255}.${ip[1].toInt() and 255}.${ip[2].toInt() and 255}."
        val ports = ports(ctx)
        val tasks = ArrayList<Callable<Found?>>()
        for (n in 1..254) {
            if (n == own) continue
            for (p in ports) tasks += Callable { hello(ctx, "$prefix$n:$p", connectMs = 450) }
        }
        return tasks
    }

    private fun broadcastAddress(ctx: Context): InetAddress? = try {
        val la = Net.wifiAddress(ctx)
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
