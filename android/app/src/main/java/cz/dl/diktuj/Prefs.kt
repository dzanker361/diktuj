package cz.dl.diktuj

import android.content.Context
import android.media.MediaMetadataRetriever
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Uložený počítač: jméno, adresa (IP:port), token a otisk stroje pro dohledání po změně IP. */
data class Pc(
    val id: String,
    val name: String,
    val host: String,
    val token: String,
    val machineId: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("host", host).put("token", token).put("machineId", machineId)

    companion object {
        fun fromJson(o: JSONObject) = Pc(
            o.optString("id"), o.optString("name"), o.optString("host"),
            o.optString("token"), o.optString("machineId"),
        )

        fun newId(): String = UUID.randomUUID().toString().take(8)
    }
}

/** Seznam počítačů (typicky 2) a který je vybraný. Nic se nemusí psát znovu. */
object Profiles {
    private fun sp(c: Context) = c.getSharedPreferences("diktuj", Context.MODE_PRIVATE)

    @Synchronized
    fun all(c: Context): List<Pc> {
        migrate(c)
        val raw = sp(c).getString("profiles", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { Pc.fromJson(arr.getJSONObject(it)) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    private fun saveAll(c: Context, list: List<Pc>) {
        sp(c).edit().putString("profiles", JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()).apply()
    }

    fun byId(c: Context, id: String?): Pc? = if (id == null) null else all(c).firstOrNull { it.id == id }

    fun selected(c: Context): Pc? {
        val list = all(c)
        val id = sp(c).getString("selected", null)
        return list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    fun select(c: Context, id: String) = sp(c).edit().putString("selected", id).apply()

    @Synchronized
    fun upsert(c: Context, pc: Pc) {
        val list = all(c).toMutableList()
        val i = list.indexOfFirst { it.id == pc.id }
        if (i >= 0) list[i] = pc else list += pc
        saveAll(c, list)
        if (list.size == 1 || sp(c).getString("selected", null) == null) select(c, pc.id)
    }

    @Synchronized
    fun delete(c: Context, id: String) {
        val list = all(c).filter { it.id != id }
        saveAll(c, list)
        if (sp(c).getString("selected", null) == id) {
            sp(c).edit().apply { if (list.isEmpty()) remove("selected") else putString("selected", list[0].id) }.apply()
        }
    }

    /** Starší verze měla jen jednu adresu a token – převedou se na první počítač. */
    private fun migrate(c: Context) {
        val p = sp(c)
        if (p.contains("profiles")) return
        val host = p.getString("host", "") ?: ""
        val token = p.getString("token", "") ?: ""
        val list = JSONArray()
        var sel: String? = null
        if (host.isNotBlank() || token.isNotBlank()) {
            val pc = Pc(Pc.newId(), "Počítač", host.trim(), token.trim())
            list.put(pc.toJson())
            sel = pc.id
        }
        p.edit().putString("profiles", list.toString()).apply { if (sel != null) putString("selected", sel) }
            .remove("host").remove("token").apply()
    }
}

object Sessions {
    /** Minimální velikost segmentu, který má smysl odesílat. */
    const val MIN_BYTES = 600L

    /** Přípony, které přijímač na počítači přijme (musí sedět s AUDIO_EXTS v arch/diktuj). */
    val AUDIO_EXTS = setOf("ogg", "m4a", "mp3", "wav", "opus", "flac", "aac", "3gp", "amr", "webm")

    /** Stavy, u kterých se už nemá smysl ptát počítače. */
    private val FINAL = setOf("done")

    /** Název složky právě nahrávané relace (ta se neodesílá). */
    @Volatile
    var activeName: String? = null

    fun root(ctx: Context): File = File(ctx.filesDir, "sessions").apply { mkdirs() }

    fun segments(dir: File): List<File> =
        (dir.listFiles { f -> f.name.startsWith("seg_") && f.extension.lowercase() in AUDIO_EXTS }
            ?: emptyArray()).sortedBy { it.name }

    private fun hasAudio(d: File) = segments(d).any { it.length() >= MIN_BYTES }

    fun isUploaded(dir: File) = File(dir, "uploaded").exists()

    /** Relace, které ještě nebyly kompletně odeslány. */
    fun unsent(ctx: Context): List<File> =
        (root(ctx).listFiles() ?: emptyArray())
            .filter { it.isDirectory && it.name != activeName && !isUploaded(it) && hasAudio(it) }
            .sortedBy { it.name }

    /** Posledních n relací pro seznam v aplikaci (nejnovější nahoře). */
    /** Nezpracované nahrávky pro úvodní obrazovku (nejnovější nahoře). */
    fun pending(ctx: Context): List<File> =
        (root(ctx).listFiles() ?: emptyArray())
            .filter { it.isDirectory && it.name != activeName && !isArchived(it) && (hasAudio(it) || hasLabel(it)) }
            .sortedByDescending { it.name }

    /** Archiv: zpracované a ručně archivované nahrávky (nejnovější nahoře). */
    fun archived(ctx: Context): List<File> =
        (root(ctx).listFiles() ?: emptyArray())
            .filter { it.isDirectory && it.name != activeName && isArchived(it) }
            .sortedByDescending { it.name }

    // --- archiv: automaticky po dokončení přepisu (stav „done“ z počítače), ručně tlačítkem, jde vrátit zpět
    fun isArchived(dir: File): Boolean =
        File(dir, "archived").exists() || (remoteState(dir) == "done" && !File(dir, "keep").exists())

    fun archive(dir: File) {
        File(dir, "archived").createNewFile()
        File(dir, "keep").delete()
    }

    fun unarchive(dir: File) {
        File(dir, "archived").delete()
        File(dir, "keep").createNewFile()
    }

    // --- vlastní označení nahrávky (název, komentář): jen v tomto telefonu, nikdy se neodesílá
    data class Label(val title: String, val note: String)

    private const val LABEL_FILE = "label.json"

    fun label(dir: File): Label = try {
        val o = JSONObject(File(dir, LABEL_FILE).readText())
        Label(o.optString("title"), o.optString("note"))
    } catch (_: Exception) {
        Label("", "")
    }

    fun hasLabel(dir: File): Boolean = label(dir).let { it.title.isNotBlank() || it.note.isNotBlank() }

    fun setLabel(dir: File, title: String, note: String) {
        val f = File(dir, LABEL_FILE)
        if (title.isBlank() && note.isBlank()) {
            f.delete()
            return
        }
        val tmp = File(dir, "$LABEL_FILE.tmp")
        tmp.writeText(JSONObject().put("title", title.trim()).put("note", note.trim()).toString())
        tmp.renameTo(f)
    }

    fun hasAudioNow(dir: File) = hasAudio(dir)

    fun delete(dir: File) {
        dir.deleteRecursively()
    }

    /** Na který počítač relace patří. Připne se při prvním odeslaném segmentu; do té doby jde na vybraný. */
    fun target(ctx: Context, dir: File): Pc? {
        val f = File(dir, "target")
        if (!f.exists()) return Profiles.selected(ctx)
        val pc = Profiles.byId(ctx, f.readText().trim())
        if (pc == null) { // počítač byl smazán: poslat znovu celé na vybraný
            f.delete()
            dir.listFiles { x -> x.name.endsWith(".sent") }?.forEach { it.delete() }
            return Profiles.selected(ctx)
        }
        return pc
    }

    fun pin(dir: File, pcId: String) {
        val f = File(dir, "target")
        if (!f.exists()) f.writeText(pcId)
    }

    fun pinnedId(dir: File): String? = File(dir, "target").takeIf { it.exists() }?.readText()?.trim()

    fun remoteState(dir: File): String? = File(dir, "remote").takeIf { it.exists() }?.readText()?.trim()

    fun setRemoteState(dir: File, state: String) {
        if (remoteState(dir) != state) File(dir, "remote").writeText(state)
    }

    /** Odeslané relace z posledních 3 dnů, u kterých počítač ještě nehlásil hotovo. */
    fun toPoll(ctx: Context): List<File> {
        val limit = System.currentTimeMillis() - 3L * 24 * 3600 * 1000
        return (root(ctx).listFiles() ?: emptyArray()).filter {
            it.isDirectory && isUploaded(it) && File(it, "uploaded").lastModified() > limit &&
                remoteState(it) !in FINAL
        }
    }

    /** Délka nahrávky v ms (spočítá se jednou a uloží). */
    fun durationMs(dir: File): Long {
        val cache = File(dir, "dur")
        if (cache.exists()) cache.readText().trim().toLongOrNull()?.let { return it }
        var total = 0L
        for (seg in segments(dir)) {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(seg.absolutePath)
                total += r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
            } finally {
                try { r.release() } catch (_: Exception) { }
            }
        }
        if (total > 0) cache.writeText(total.toString())
        return total
    }

    /**
     * Zvuk odeslaných nahrávek se z telefonu maže po 14 dnech (na počítači zůstává); záznam s názvem,
     * komentářem a délkou zůstane v archivu. Prázdné (nepovedené) nahrávky se mažou po jednom dni.
     */
    fun cleanup(ctx: Context) {
        val now = System.currentTimeMillis()
        (root(ctx).listFiles() ?: emptyArray()).filter { it.isDirectory && it.name != activeName }.forEach { d ->
            val up = File(d, "uploaded")
            if (up.exists()) {
                if (up.lastModified() < now - 14L * 24 * 3600 * 1000 && hasAudio(d)) {
                    durationMs(d) // délku si uložit, než zvuk zmizí
                    segments(d).forEach { it.delete() }
                    d.listFiles { f -> f.name.endsWith(".sent") }?.forEach { it.delete() }
                    if (!isArchived(d)) archive(d)
                }
            } else if (!hasAudio(d) && !hasLabel(d) && d.lastModified() < now - 24L * 3600 * 1000) {
                d.deleteRecursively()
            }
        }
    }
}
