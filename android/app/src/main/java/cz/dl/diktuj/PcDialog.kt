package cz.dl.diktuj

import android.app.Activity
import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Přidání / úprava počítače. „Najít v síti“ vyplní jméno a adresu samo, ručně se vkládá jen token
 * (jednou – pak si ho aplikace pamatuje).
 */
class PcDialog(private val act: Activity, private val existing: Pc?, private val onChanged: () -> Unit) {

    private val d = Dialog(act)
    private var machineId = existing?.machineId ?: ""

    fun show() {
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(act.dp(22), act.dp(22), act.dp(22), act.dp(18))
            background = rounded(G.BG, act.dpf(24f))
        }
        root.addView(act.label(if (existing == null) "Nový počítač" else "Počítač", 20f, G.FG, G.MONO))

        val name = act.input("Jméno, např. Stolní").apply { setText(existing?.name ?: "") }
        val host = act.input("Adresa, např. 192.168.1.50:8765").apply { setText(existing?.host ?: "") }
        val token = act.input("Token (příkaz: diktuj token)", password = true).apply { setText(existing?.token ?: "") }

        val foundRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        val foundInfo = act.label("", 12f, G.FG4)

        fun search() {
            foundInfo.text = "Hledám počítače v síti (až 5 s)…"
            foundRow.removeAllViews()
            Thread {
                val found = Discovery.search(act)
                act.runOnUiThread {
                    if (!d.isShowing) return@runOnUiThread
                    foundInfo.text = when {
                        found.isEmpty() -> "Nic nenalezeno – běží na počítači diktuj-receiver? Adresu jde zadat ručně."
                        else -> "Nalezeno – klepni na počítač:"
                    }
                    found.forEach { f ->
                        foundRow.addView(act.pill("${f.name}  ${f.host.substringBefore(':')}", G.BG1, G.AQUA, {
                            if (name.text.isBlank()) name.setText(f.name)
                            host.setText(f.host)
                            machineId = f.machineId
                            token.requestFocus()
                        }), lp(LinearLayout.LayoutParams.WRAP_CONTENT, end = act.dp(8)))
                    }
                }
            }.start()
        }

        root.addView(act.label("JMÉNO", 11f, G.FG4, G.SANS_MEDIUM), lp(top = act.dp(18)))
        root.addView(name, lp(top = act.dp(6)))
        val hostHead = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(act.label("ADRESA", 11f, G.FG4, G.SANS_MEDIUM), lp(0, weight = 1f))
            addView(act.label("Najít v síti", 13f, G.AQUA, G.SANS_MEDIUM).apply {
                setPadding(act.dp(8), act.dp(4), 0, act.dp(4))
                setOnClickListener { search() }
            })
        }
        root.addView(hostHead, lp(top = act.dp(14)))
        root.addView(host, lp(top = act.dp(6)))
        root.addView(foundInfo, lp(top = act.dp(8)))
        root.addView(HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            addView(foundRow)
        }, lp(top = act.dp(6)))
        root.addView(act.label("TOKEN", 11f, G.FG4, G.SANS_MEDIUM), lp(top = act.dp(14)))
        root.addView(token, lp(top = act.dp(6)))

        fun current(): Pc = Pc(
            existing?.id ?: Pc.newId(),
            name.text.toString().trim().ifEmpty { host.text.toString().substringBefore(':').ifEmpty { "Počítač" } },
            host.text.toString().trim(),
            token.text.toString().trim(),
            machineId,
        )

        val buttons = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (existing != null) {
            buttons.addView(act.label("Smazat", 14f, G.RED, G.SANS_MEDIUM).apply {
                setPadding(0, act.dp(10), act.dp(12), act.dp(10))
                setOnClickListener {
                    Profiles.delete(act, existing.id)
                    onChanged()
                    d.dismiss()
                }
            })
        }
        buttons.addView(TextView(act), lp(0, weight = 1f))
        buttons.addView(act.pill("Otestovat", G.BG1, G.FG, {
            val pc = current()
            toast("Zkouším spojení…")
            Thread {
                val (r, found) = Uploader.pingOrFind(act, pc, persist = false)
                act.runOnUiThread {
                    if (found.machineId.isNotEmpty()) machineId = found.machineId
                    if (found.host != pc.host) host.setText(found.host) // počítač má novou adresu
                    toast(if (r == Uploader.Result.DONE) "${pc.name}: spojení funguje ✓" else Uploader.message(r, pc.name))
                }
            }.start()
        }), lp(LinearLayout.LayoutParams.WRAP_CONTENT, end = act.dp(8)))
        buttons.addView(act.pill("Uložit", G.ORANGE, G.BG0, {
            val pc = current()
            if (pc.host.isEmpty() || pc.token.isEmpty()) {
                toast("Vyplň adresu (nebo Najít v síti) a token")
                return@pill
            }
            Profiles.upsert(act, pc)
            if (existing == null) Profiles.select(act, pc.id)
            onChanged()
            d.dismiss()
            if (pc.machineId.isEmpty()) Thread { Uploader.pingOrFind(act.applicationContext, pc) }.start() // naučit otisk
            if (Sessions.unsent(act).isNotEmpty()) UploadJobService.schedule(act)
        }), lp(LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(buttons, lp(top = act.dp(22)))

        d.setContentView(root)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            setLayout((act.resources.displayMetrics.widthPixels * 0.92).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        d.show()
        if (existing == null) search() // nový počítač: rovnou hledat v síti
    }

    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_LONG).show()
}
