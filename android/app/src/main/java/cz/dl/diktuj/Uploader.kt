package cz.dl.diktuj

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Odesílá nahrávky přes domácí síť na `diktuj receive` na vybraném počítači.
 * Segmenty jdou jednotlivě (PUT), po posledním potvrzení (POST /done) se seznamem velikostí.
 * Co už odešlo, si pamatuje souborem `<segment>.sent`; opakované volání je bezpečné.
 * Když počítač neodpovídá a změnila se mu IP, dohledá ho v síti a adresu opraví.
 */
object Uploader {
    enum class Result { DONE, NOTHING, NO_CONFIG, UNREACHABLE, AUTH_ERROR, ERROR }

    private const val CONNECT_MS = 4_000
    private const val READ_MS = 60_000
    private const val DEFAULT_PORT = 8765

    fun message(r: Result, pc: String? = null): String {
        val name = pc ?: "počítač"
        return when (r) {
            Result.DONE -> "Odesláno na $name ✓"
            Result.NOTHING -> "Není co odesílat"
            Result.NO_CONFIG -> "Přidej počítač (tlačítko +)"
            Result.UNREACHABLE -> "$name neodpovídá – je zapnutý, na stejné Wi-Fi a běží diktuj-receiver?"
            Result.AUTH_ERROR -> "$name odmítl token"
            Result.ERROR -> "Odeslání se nepovedlo, zkusím znovu"
        }
    }

    fun baseUrl(pc: Pc): String? {
        val raw = pc.host.trim().removePrefix("http://").trimEnd('/')
        if (raw.isEmpty() || pc.token.isEmpty()) return null
        return "http://" + if (raw.contains(":")) raw else "$raw:$DEFAULT_PORT"
    }

    private fun open(url: String, pc: Pc): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_MS
            readTimeout = READ_MS
            setRequestProperty("X-Token", pc.token)
        }

    /** Ověří, že počítač odpovídá a token sedí. */
    fun ping(pc: Pc): Result {
        val base = baseUrl(pc) ?: return Result.NO_CONFIG
        val conn = open("$base/ping", pc)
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

    /** Ping, a když počítač neodpovídá, zkusí ho najít v síti pod novou IP. Vrací (výsledek, aktuální profil). */
    fun pingOrFind(ctx: Context, pc: Pc): Pair<Result, Pc> {
        val r = ping(pc)
        if (r != Result.UNREACHABLE) return r to pc
        val moved = Discovery.refresh(ctx, pc) ?: return r to pc
        return ping(moved) to moved
    }

    /** Stav přepisu na počítači pro dané relace (waiting/queued/running/done/failed…), null = nedostupný. */
    fun status(pc: Pc, names: List<String>): Map<String, String>? {
        if (names.isEmpty()) return emptyMap()
        val base = baseUrl(pc) ?: return null
        val q = URLEncoder.encode(names.joinToString(","), "UTF-8")
        val conn = open("$base/status?s=$q", pc)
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
            val states = status(pc, dirs.map { it.name }) ?: return@forEach
            for (d in dirs) states[d.name]?.let { Sessions.setRemoteState(d, it) }
        }
    }

    fun uploadAll(ctx: Context, cancelled: () -> Boolean): Result {
        val sessions = Sessions.unsent(ctx)
        if (sessions.isEmpty()) return Result.NOTHING
        var worst = Result.DONE
        val failing = HashSet<String>()
        for (dir in sessions) {
            if (cancelled()) return Result.ERROR
            var pc = Sessions.target(ctx, dir) ?: return Result.NO_CONFIG
            if (pc.id in failing) continue
            var r = uploadSession(pc, dir, cancelled)
            if (r == Result.UNREACHABLE) {
                Discovery.refresh(ctx, pc)?.let { moved ->
                    pc = moved
                    r = uploadSession(moved, dir, cancelled)
                }
            }
            if (r != Result.DONE) {
                failing += pc.id // další nahrávky pro tentýž počítač teď nemá smysl zkoušet
                if (worst == Result.DONE || r == Result.AUTH_ERROR) worst = r
            }
        }
        return worst
    }

    private fun uploadSession(pc: Pc, dir: File, cancelled: () -> Boolean): Result {
        val base = baseUrl(pc) ?: return Result.NO_CONFIG
        val segs = Sessions.segments(dir).filter { it.length() >= Sessions.MIN_BYTES }
        for (seg in segs) {
            if (cancelled()) return Result.ERROR
            val sent = File(dir, seg.name + ".sent")
            if (sent.exists()) continue
            Sessions.pin(dir, pc.id)
            val r = putSegment(base, pc, dir.name, seg)
            if (r != Result.DONE) return r
            sent.createNewFile()
        }
        return postDone(base, pc, dir, segs)
    }

    private fun putSegment(base: String, pc: Pc, session: String, seg: File): Result {
        val conn = open("$base/upload/$session/${seg.name}", pc)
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

    private fun postDone(base: String, pc: Pc, dir: File, segs: List<File>): Result {
        val body = JSONObject()
            .put("session", dir.name)
            .put("segments", JSONArray().apply {
                segs.forEach { put(JSONObject().put("name", it.name).put("size", it.length())) }
            })
            .toString().toByteArray(Charsets.UTF_8)
        val conn = open("$base/done", pc)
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
