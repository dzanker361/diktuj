package cz.dl.diktuj

import android.app.Activity
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import java.io.File

/** Stav nahrávky, jak ho vidí uživatel. */
enum class St(val text: String, val color: Int) {
    UNSENT("čeká na odeslání", G.YELLOW),
    SENT("odesláno", G.BLUE),
    WAITING("potvrď na počítači", G.ORANGE),
    POSTPONED("odloženo", G.FG4),
    QUEUED("ve frontě", G.BLUE),
    RUNNING("přepisuje se", G.AQUA),
    DONE("hotovo", G.GREEN),
    FAILED("chyba", G.RED),
}

data class Row(
    val title: String, val sub: String, val st: St, val dir: File,
    val note: String = "", val info: String = "", val archived: Boolean = false,
)

/** Řádek seznamu nahrávek – společný pro úvodní obrazovku a archiv. */
object Rows {
    fun shortDate(n: String): String = try {
        "${n.substring(8, 10).toInt()}. ${n.substring(5, 7).toInt()}.  ${n.substring(11, 13)}:${n.substring(14, 16)}"
    } catch (_: Exception) {
        n
    }

    fun state(dir: File): St = if (!Sessions.isUploaded(dir)) St.UNSENT else when (Sessions.remoteState(dir)) {
        "waiting", "received" -> St.WAITING
        "postponed" -> St.POSTPONED
        "queued" -> St.QUEUED
        "running" -> St.RUNNING
        "done" -> St.DONE
        "failed" -> St.FAILED
        else -> St.SENT
    }

    /** Volat mimo hlavní vlákno (délka nahrávky se poprvé čte ze souborů). */
    fun toRow(ctx: Context, dir: File): Row {
        val n = dir.name // yyyy-MM-dd_HH-mm-ss
        val date = shortDate(n)
        val ms = Sessions.durationMs(dir)
        val dur = when {
            ms <= 0 -> ""
            ms < 60_000 -> "${ms / 1000} s"
            else -> "${(ms + 30_000) / 60_000} min"
        }
        val shared = File(dir, "shared").takeIf { it.exists() }?.let { "sdíleno" }
        val pcName = (File(dir, "uploaded").takeIf { it.exists() }?.readText()?.trim() ?: Sessions.pinnedId(dir))
            ?.let { Profiles.byId(ctx, it)?.name }
        val lbl = Sessions.label(dir)
        val named = lbl.title.isNotBlank()
        val sub = listOfNotNull(if (named) date else null, dur.ifEmpty { null }, shared, pcName?.let { "→ $it" })
            .joinToString("  ·  ")
        val info = listOfNotNull("$date  ${n.take(4)}", dur.ifEmpty { null },
            pcName?.let { "odesláno na $it" } ?: "zatím neodesláno").joinToString("  ·  ")
        return Row(if (named) lbl.title else date, sub, state(dir), dir, lbl.note, info, Sessions.isArchived(dir))
    }

    fun view(act: Activity, row: Row, onClick: () -> Unit): View {
        val item = act.card().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(act.dp(16), act.dp(12), act.dp(12), act.dp(12))
        }
        val texts = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(act.label(row.title, 15f, G.FG, G.SANS_MEDIUM))
        if (row.sub.isNotEmpty()) texts.addView(act.label(row.sub, 12f, G.GRAY), lp(top = act.dp(4)))
        if (row.note.isNotBlank()) {
            val n = row.note.replace('\n', ' ')
            texts.addView(act.label(if (n.length > 70) n.take(68) + "…" else n, 12f, G.FG4), lp(top = act.dp(4)))
        }
        item.addView(texts, lp(0, weight = 1f))
        val chip = act.label(row.st.text, 12f, row.st.color, G.SANS_MEDIUM).apply {
            setPadding(act.dp(10), act.dp(5), act.dp(10), act.dp(5))
            background = rounded((row.st.color and 0x00FFFFFF) or 0x26000000, act.dpf(999f))
        }
        item.addView(chip, lp(LinearLayout.LayoutParams.WRAP_CONTENT))
        item.background = ripple(rounded(G.BG1, act.dpf(18f)), act.dpf(18f))
        item.setOnClickListener { onClick() }
        return item
    }

    fun openDetail(act: Activity, row: Row, onChanged: () -> Unit, onSend: () -> Unit) {
        RecDialog(act, row.dir, row.info, row.st.text, row.st.color, row.st == St.UNSENT, row.archived,
            onChanged = onChanged, onSend = onSend).show()
    }
}
