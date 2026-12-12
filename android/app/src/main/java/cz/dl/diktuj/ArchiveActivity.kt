package cz.dl.diktuj

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity

import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Archiv: zpracované a ručně archivované nahrávky, po měsících, s hledáním v názvu a komentáři.
 * Klepnutím se otevře detail (název, komentář, přehrát, vrátit z archivu, smazat).
 */
class ArchiveActivity : Activity() {

    private lateinit var listBox: LinearLayout
    private lateinit var countView: TextView
    private var rows: List<Row> = emptyList()
    private var query = ""

    private val months = arrayOf("leden", "únor", "březen", "duben", "květen", "červen", "červenec",
        "srpen", "září", "říjen", "listopad", "prosinec")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = G.BG0
        window.navigationBarColor = G.BG0
        window.setBackgroundDrawable(ColorDrawable(G.BG0))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(32))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(label("‹", 28f, G.FG, G.MONO).apply {
            setPadding(0, 0, dp(14), dp(4))
            setOnClickListener { finish() }
        })
        head.addView(label("archiv", 24f, G.FG, G.MONO), lp(0, weight = 1f))
        countView = label("", 13f, G.FG4)
        head.addView(countView)
        col.addView(head)

        val search = input("Hledat v názvu a komentáři").apply {
            inputType = InputType.TYPE_CLASS_TEXT
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim()?.lowercase() ?: ""
                    render()
                }
            })
        }
        col.addView(search, lp(top = dp(18)))
        col.addView(label("Zvuk se z telefonu maže 14 dní po odeslání – na počítači zůstává. Název a komentář zůstanou tady.",
            12f, G.GRAY).apply { setLineSpacing(0f, 1.2f) }, lp(top = dp(8)))
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(listBox, lp(top = dp(8)))

        setContentView(ScrollView(this).apply {
            setBackgroundColor(G.BG0)
            isVerticalScrollBarEnabled = false
            addView(col)
        })
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        val app = applicationContext
        Thread {
            val r = Sessions.archived(app).map { Rows.toRow(app, it) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                rows = r
                render()
            }
        }.start()
    }

    private fun render() {
        listBox.removeAllViews()
        val shown = if (query.isEmpty()) rows else rows.filter {
            it.title.lowercase().contains(query) || it.note.lowercase().contains(query) || it.sub.lowercase().contains(query)
        }
        countView.text = if (query.isEmpty()) "${rows.size}" else "${shown.size} / ${rows.size}"
        if (shown.isEmpty()) {
            listBox.addView(label(if (rows.isEmpty()) "Archiv je zatím prázdný. Nahrávky se sem přesunou samy, když je počítač přepíše."
            else "Nic nenalezeno.", 13f, G.GRAY).apply { setLineSpacing(0f, 1.2f) }, lp(top = dp(16)))
            return
        }
        var lastMonth = ""
        shown.forEach { row ->
            val n = row.dir.name
            val month = try { "${months[n.substring(5, 7).toInt() - 1]} ${n.take(4)}" } catch (_: Exception) { "" }
            if (month != lastMonth) {
                lastMonth = month
                listBox.addView(label(month.uppercase(), 11f, G.FG4, G.SANS_MEDIUM).apply { letterSpacing = 0.08f },
                    lp(top = dp(20)))
            }
            listBox.addView(Rows.view(this, row) {
                Rows.openDetail(this, row, onChanged = { load() }, onSend = { UploadJobService.schedule(this) })
            }, lp(top = dp(8)))
        }
    }

}
