package cz.dl.diktuj

import android.app.Activity
import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import android.media.MediaPlayer
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * Detail nahrávky: vlastní název a komentář (jen v tomto telefonu – neodesílá se ani nepromítá do přepisu),
 * přehrání, odeslání a smazání.
 */
class RecDialog(
    private val act: Activity,
    private val dir: File,
    private val info: String,
    private val stateText: String,
    private val stateColor: Int,
    private val unsent: Boolean,
    private val archived: Boolean,
    private val onChanged: () -> Unit,
    private val onSend: () -> Unit,
) {
    private val d = Dialog(act)
    private var player: MediaPlayer? = null

    fun show() {
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(act.dp(22), act.dp(22), act.dp(22), act.dp(18))
            background = rounded(G.BG, act.dpf(24f))
        }
        val head = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(act.label("Nahrávka", 20f, G.FG, G.MONO), lp(0, weight = 1f))
        head.addView(act.label(stateText, 12f, stateColor, G.SANS_MEDIUM).apply {
            setPadding(act.dp(10), act.dp(5), act.dp(10), act.dp(5))
            background = rounded((stateColor and 0x00FFFFFF) or 0x26000000, act.dpf(999f))
        })
        root.addView(head)
        root.addView(act.label(info, 13f, G.GRAY).apply { setLineSpacing(0f, 1.2f) }, lp(top = act.dp(8)))

        val lbl = Sessions.label(dir)
        val title = act.input("Např. Schůzka s klientem").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(lbl.title)
        }
        val note = act.input("Poznámka jen pro tebe…").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(false)
            minLines = 3
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            setText(lbl.note)
        }
        root.addView(act.label("NÁZEV", 11f, G.FG4, G.SANS_MEDIUM), lp(top = act.dp(18)))
        root.addView(title, lp(top = act.dp(6)))
        root.addView(act.label("KOMENTÁŘ", 11f, G.FG4, G.SANS_MEDIUM), lp(top = act.dp(14)))
        root.addView(note, lp(top = act.dp(6)))
        root.addView(act.label("Název a komentář zůstávají jen v tomto telefonu – nikam se neposílají.", 12f, G.GRAY)
            .apply { setLineSpacing(0f, 1.2f) }, lp(top = act.dp(8)))

        // akce s nahrávkou
        val actions = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        val hasAudio = Sessions.hasAudioNow(dir)
        if (hasAudio) {
            lateinit var playBtn: TextView
            playBtn = act.pill("▶  Přehrát", G.BG1, G.FG, {
                if (player != null) stop(playBtn) else play(playBtn)
            })
            actions.addView(playBtn, lp(LinearLayout.LayoutParams.WRAP_CONTENT, end = act.dp(8)))
        }
        if (unsent && hasAudio) {
            actions.addView(act.pill("Odeslat teď", G.BG1, G.YELLOW, {
                save(title.text.toString(), note.text.toString())
                d.dismiss()
                onSend()
            }), lp(LinearLayout.LayoutParams.WRAP_CONTENT, end = act.dp(8)))
        }
        actions.addView(act.pill(if (archived) "Vrátit z archivu" else "Archivovat", G.BG1, G.FG4, {
            save(title.text.toString(), note.text.toString())
            if (archived) Sessions.unarchive(dir) else Sessions.archive(dir)
            releasePlayer()
            d.dismiss()
            toast(if (archived) "Vráceno mezi nezpracované" else "Přesunuto do archivu")
            onChanged()
        }), lp(LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(android.widget.HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            addView(actions)
        }, lp(top = act.dp(16)))
        if (!hasAudio) {
            root.addView(act.label("Zvuk už byl z telefonu smazán (je na počítači).", 12f, G.FG4), lp(top = act.dp(12)))
        }

        val buttons = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        var confirmDelete = false
        val del = act.label("Smazat", 14f, G.RED, G.SANS_MEDIUM).apply {
            setPadding(0, act.dp(10), act.dp(12), act.dp(10))
        }
        del.setOnClickListener {
            if (!confirmDelete) {
                confirmDelete = true
                del.text = "Opravdu smazat?"
                toast(if (unsent) "Nahrávka ještě není na počítači – smazáním se ztratí." else "Smaže se jen z telefonu, na počítači zůstane.")
                return@setOnClickListener
            }
            releasePlayer()
            Sessions.delete(dir)
            d.dismiss()
            onChanged()
        }
        buttons.addView(del)
        buttons.addView(TextView(act), lp(0, weight = 1f))
        buttons.addView(act.pill("Zavřít", G.BG1, G.FG, { d.dismiss() }), lp(LinearLayout.LayoutParams.WRAP_CONTENT, end = act.dp(8)))
        buttons.addView(act.pill("Uložit", G.ORANGE, G.BG0, {
            save(title.text.toString(), note.text.toString())
            d.dismiss()
            onChanged()
        }), lp(LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(buttons, lp(top = act.dp(20)))

        d.setContentView(ScrollView(act).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        })
        d.setOnDismissListener { releasePlayer() }
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            setLayout((act.resources.displayMetrics.widthPixels * 0.92).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        d.show()
    }

    private fun save(title: String, note: String) {
        try {
            Sessions.setLabel(dir, title, note)
        } catch (e: Exception) {
            toast("Uložení se nepovedlo: ${e.message}")
        }
    }

    /** Přehraje všechny části nahrávky za sebou. */
    private fun play(btn: TextView) {
        val segs = Sessions.segments(dir).filter { it.length() >= Sessions.MIN_BYTES }
        if (segs.isEmpty()) return
        btn.text = "■  Zastavit"
        playFrom(segs, 0, btn)
    }

    private fun playFrom(segs: List<File>, i: Int, btn: TextView) {
        releasePlayer()
        if (i >= segs.size) {
            btn.text = "▶  Přehrát"
            return
        }
        try {
            player = MediaPlayer().apply {
                setDataSource(segs[i].absolutePath)
                setOnCompletionListener { playFrom(segs, i + 1, btn) }
                prepare()
                start()
            }
        } catch (e: Exception) {
            btn.text = "▶  Přehrát"
            toast("Nahrávku nejde přehrát")
        }
    }

    private fun stop(btn: TextView) {
        releasePlayer()
        btn.text = "▶  Přehrát"
    }

    private fun releasePlayer() {
        player?.let {
            try { it.stop() } catch (_: Exception) { }
            it.release()
        }
        player = null
    }

    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_LONG).show()
}
