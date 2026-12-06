package cz.dl.diktuj

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URLEncoder

/**
 * Odesílá nahrávky přes domácí síť na `diktuj receive` na vybraném počítači.
 * Segmenty jdou jednotlivě (PUT), po posledním potvrzení (POST /done) se seznamem velikostí.
 * Co už odešlo, si pamatuje souborem `<segment>.sent`; opakované volání je bezpečné.
 * Když počítač neodpovídá a změnila se mu IP, dohledá ho v síti a adresu opraví.
 */
object Uploader {
    enum class Result { DONE, NOTHING, NO_CONFIG, NO_WIFI, UNREACHABLE, AUTH_ERROR, ERROR }

    private const val CONNECT_MS = 4_000
    private const val READ_MS = 60_000
    private const val DEFAULT_PORT = 8765

    fun message(r: Result, pc: String? = null): String {
        val name = pc ?: "počítač"
        return when (r) {
            Result.DONE -> "Odesláno na $name ✓"
            Result.NOTHING -> "Není co odesílat"
            Result.NO_CONFIG -> "Přidej počítač (tlačítko +)"
            Result.NO_WIFI -> "Telefon není připojený k Wi-Fi"
            Result.UNREACHABLE -> "$name neodpovídá a v síti jsem ho nenašel – spí, nebo neběží diktuj-receiver?"
            Result.AUTH_ERROR -> "$name odmítl token"
            Result.ERROR -> "Odeslání se nepovedlo, zkusím znovu"
        }
    }

    fun baseUrl(pc: Pc): String? {
        val raw = pc.host.trim().removePrefix("http://").trimEnd('/')
        if (raw.isEmpty() || pc.token.isEmpty()) return null
        return "http://" + if (raw.contains(":")) raw else "$raw:$DEFAULT_PORT"
    }

    private fun open(ctx: Context, url: String, pc: Pc, connectMs: Int = CONNECT_MS): HttpURLConnection =
        Net.open(ctx, url, connectMs, READ_MS).apply { setRequestProperty("X-Token", pc.token) }

    /** Ověří, že počítač odpovídá a token sedí. */
    fun ping(ctx: Context, pc: Pc, connectMs: Int = CONNECT_MS): Result {
        val base = baseUrl(pc) ?: return Result.NO_CONFIG
        if (!Net.onWifi(ctx)) return Result.NO_WIFI
        val conn = try { open(ctx, "$base/ping", pc, connectMs) } catch (e: IOException) { return Result.UNREACHABLE }
        return try {
            when (conn.responseCode) {
                200 -> Result.DONE
                401 -> Result.AUTH_ERROR
                else -> Result.ERROR
            }
        } catch (e: IOException) {
            Result.UNREACHABLE
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Ping; když počítač neodpovídá, zkusí to ještě jednou s delším čekáním (Wi-Fi v telefonu se po probuzení
     * chvíli „rozjíždí“) a pak ho hledá v síti pod novou IP. Po úspěchu si zapamatuje otisk počítače,
     * aby ho příště po změně IP našel sám. Vrací (výsledek, aktuální profil).
     */
    fun pingOrFind(ctx: Context, pc: Pc, persist: Boolean = true, quick: Boolean = false): Pair<Result, Pc> {
        var cur = pc
        var r = ping(ctx, cur)
        if (r == Result.UNREACHABLE && !quick) r = ping(ctx, cur, connectMs = 8_000)
        if (r == Result.UNREACHABLE && cur.machineId.isNotEmpty()) {
            Discovery.search(ctx, maxAgeMs = if (quick) 60_000 else 0).firstOrNull { it.machineId == cur.machineId && it.host != cur.host }?.let { hit ->
                cur = cur.copy(host = hit.host)
                r = ping(ctx, cur)
            }
        }
        if (r == Result.DONE && cur.machineId.isEmpty()) {
            Discovery.hello(ctx, cur.host.removePrefix("http://").let { if (it.contains(":")) it else "$it:$DEFAULT_PORT" })
                ?.takeIf { it.machineId.isNotEmpty() }
                ?.let { cur = cur.copy(machineId = it.machineId) }
        }
        if (persist && cur != pc && Profiles.byId(ctx, pc.id) != null) Profiles.upsert(ctx, cur)
        return r to cur
    }

    /** Stav přepisu na počítači pro dané relace (waiting/queued/running/done/failed…), null = nedostupný. */
    fun status(ctx: Context, pc: Pc, names: List<String>): Map<String, String>? {
        if (names.isEmpty()) return emptyMap()
        val base = baseUrl(pc) ?: return null
        val q = URLEncoder.encode(names.joinToString(","), "UTF-8")
        val conn = try { open(ctx, "$base/status?s=$q", pc) } catch (e: IOException) { return null }
        return try {
            if (conn.responseCode != 200) return null
            val o = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            o.keys().asSequence().associateWith { o.getString(it) }
        } catch (e: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** Zeptá se počítačů na stav odeslaných nahrávek a uloží ho k relacím. */
    fun pollStates(ctx: Context) {
        Sessions.toPoll(ctx).groupBy { File(it, "uploaded").readText().trim() }.forEach { (pcId, dirs) ->
            val pc = Profiles.byId(ctx, pcId) ?: return@forEach
            val states = status(ctx, pc, dirs.map { it.name }) ?: return@forEach
            for (d in dirs) states[d.name]?.let { Sessions.setRemoteState(d, it) }
        }
    }

    data class Paired(val token: String, val name: String, val machineId: String)
    enum class PairError { DENIED, BUSY, UNSUPPORTED, NO_WIFI, UNREACHABLE, ERROR }

    /**
     * Párování bez tokenu: pošle počítači jméno telefonu a kód, počítač ukáže okénko se stejným kódem.
     * Čeká až 2 minuty, než uživatel na počítači klikne Povolit / Odmítnout.
     */
    fun pair(ctx: Context, host: String, code: String): Pair<Paired?, PairError?> {
        if (!Net.onWifi(ctx)) return null to PairError.NO_WIFI
        val raw = host.trim().removePrefix("http://").trimEnd('/')
        val base = "http://" + if (raw.contains(":")) raw else "$raw:$DEFAULT_PORT"
        val phone = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .filter { it.isNotBlank() }.distinct().joinToString(" ").take(40).ifEmpty { "telefon" }
        val body = JSONObject().put("name", phone).put("code", code).toString().toByteArray(Charsets.UTF_8)
        val conn = try { Net.open(ctx, "$base/pair", CONNECT_MS, 130_000) } catch (e: IOException) { return null to PairError.UNREACHABLE }
        return try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body) }
            when (conn.responseCode) {
                200 -> {
                    val o = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                    val token = o.optString("token")
                    if (token.isEmpty()) null to PairError.ERROR
                    else Paired(token, o.optString("name"), o.optString("id")) to null
                }
                403 -> null to PairError.DENIED
                429 -> null to PairError.BUSY
                401, 404 -> null to PairError.UNSUPPORTED // starší program na počítači
                else -> null to PairError.ERROR
            }
        } catch (e: IOException) {
            null to PairError.UNREACHABLE
        } catch (e: Exception) {
            null to PairError.ERROR
        } finally {
            conn.disconnect()
        }
    }

    fun uploadAll(ctx: Context, cancelled: () -> Boolean): Result {
        val sessions = Sessions.unsent(ctx)
        if (sessions.isEmpty()) return Result.NOTHING
        if (!Net.onWifi(ctx)) return Result.NO_WIFI
        var worst = Result.DONE
        val failing = HashSet<String>()
        for (dir in sessions) {
            if (cancelled()) return Result.ERROR
            var pc = Sessions.target(ctx, dir) ?: return Result.NO_CONFIG
            if (pc.id in failing) continue
            var r = uploadSession(ctx, pc, dir, cancelled)
            if (r == Result.UNREACHABLE) {
                val (pr, moved) = pingOrFind(ctx, pc) // delší čekání, případně nová IP
                if (pr == Result.DONE) {
                    pc = moved
                    r = uploadSession(ctx, moved, dir, cancelled)
                }
            }
            if (r != Result.DONE) {
                failing += pc.id // další nahrávky pro tentýž počítač teď nemá smysl zkoušet
                if (worst == Result.DONE || r == Result.AUTH_ERROR) worst = r
            }
        }
        return worst
    }

    private fun uploadSession(ctx: Context, pc: Pc, dir: File, cancelled: () -> Boolean): Result {
        val base = baseUrl(pc) ?: return Result.NO_CONFIG
        val segs = Sessions.segments(dir).filter { it.length() >= Sessions.MIN_BYTES }
        for (seg in segs) {
            if (cancelled()) return Result.ERROR
            val sent = File(dir, seg.name + ".sent")
            if (sent.exists()) continue
            Sessions.pin(dir, pc.id)
            val r = putSegment(ctx, base, pc, dir.name, seg)
            if (r != Result.DONE) return r
            sent.createNewFile()
        }
        return postDone(ctx, base, pc, dir, segs)
    }

    private fun putSegment(ctx: Context, base: String, pc: Pc, session: String, seg: File): Result {
        val conn = try { open(ctx, "$base/upload/$session/${seg.name}", pc) } catch (e: IOException) { return Result.UNREACHABLE }
        return try {
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(seg.length())
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.outputStream.use { out -> seg.inputStream().use { it.copyTo(out) } }
            when (conn.responseCode) {
                200 -> Result.DONE
                401 -> Result.AUTH_ERROR
                else -> Result.ERROR
            }
        } catch (e: IOException) {
            Result.UNREACHABLE
        } finally {
            conn.disconnect()
        }
    }

    private fun postDone(ctx: Context, base: String, pc: Pc, dir: File, segs: List<File>): Result {
        val body = JSONObject()
            .put("session", dir.name)
            .put("segments", JSONArray().apply {
                segs.forEach { put(JSONObject().put("name", it.name).put("size", it.length())) }
            })
            .toString().toByteArray(Charsets.UTF_8)
        val conn = try { open(ctx, "$base/done", pc) } catch (e: IOException) { return Result.UNREACHABLE }
        return try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body) }
            when (conn.responseCode) {
                200 -> {
                    File(dir, "uploaded").writeText(pc.id)
                    Sessions.setRemoteState(dir, "waiting")
                    Result.DONE
                }
                401 -> Result.AUTH_ERROR
                409 -> {
                    // počítač něco nemá celé: smažeme značky "odesláno", ať se ty segmenty pošlou znovu
                    val txt = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    try {
                        val missing = JSONObject(txt).getJSONArray("missing")
                        for (i in 0 until missing.length()) File(dir, missing.getString(i) + ".sent").delete()
                    } catch (e: Exception) {
                        segs.forEach { File(dir, it.name + ".sent").delete() }
                    }
                    Result.ERROR
                }
                else -> Result.ERROR
            }
        } catch (e: IOException) {
            Result.UNREACHABLE
        } finally {
            conn.disconnect()
        }
    }
}
