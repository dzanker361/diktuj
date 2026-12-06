package cz.dl.diktuj

import android.app.Activity
import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.security.SecureRandom

/**
 * Přidání / úprava počítače.
 * Nový počítač: aplikace ho sama najde v síti, klepnutím na něj se spustí párování – na počítači se jen
 * potvrdí stejný kód a token se přenese sám. Ruční zadání tokenu zůstává jako záloha.
 */
class PcDialog(private val act: Activity, private val existing: Pc?, private val onChanged: () -> Unit) {

    private val d = Dialog(act)
    private var machineId = existing?.machineId ?: ""
    @Volatile private var pairing = false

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
        val token = act.input("Token (z okna Diktuj na počítači)", password = true).apply { setText(existing?.token ?: "") }

        val foundRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        val foundInfo = act.label("", 12f, G.FG4)
        val pairInfo = act.label("", 14f, G.FG).apply { visibility = View.GONE; setLineSpacing(0f, 1.2f) }
        val codeView = act.label("", 34f, G.ORANGE, G.MONO).apply { gravity = Gravity.CENTER; visibility = View.GONE }

        fun current(): Pc = Pc(
            existing?.id ?: Pc.newId(),
            name.text.toString().trim().ifEmpty { host.text.toString().substringBefore(':').ifEmpty { "Počítač" } },
            host.text.toString().trim(),
            token.text.toString().trim(),
            machineId,
        )

        fun saveAndClose(pc: Pc, msg: String) {
            Profiles.upsert(act, pc)
            if (existing == null) Profiles.select(act, pc.id)
            onChanged()
            d.dismiss()
            toast(msg)
            if (Sessions.unsent(act).isNotEmpty()) UploadJobService.schedule(act)
        }

        /** Párování: telefon vymyslí kód, počítač ukáže okénko se stejným kódem, po potvrzení pošle token. */
        fun pair() {
            val h = host.text.toString().trim()
            if (h.isEmpty()) {
                toast("Nejdřív vyber počítač (Najít v síti) nebo zadej adresu")
                return
            }
            if (pairing) return
            pairing = true
            val code = "%04d".format(SecureRandom().nextInt(10000))
            pairInfo.text = "Na počítači se objevilo okénko – zkontroluj, že ukazuje stejný kód, a klikni Povolit:"
            pairInfo.setTextColor(G.FG)
            pairInfo.visibility = View.VISIBLE
            codeView.text = code.toCharArray().joinToString(" ")
            codeView.visibility = View.VISIBLE
            Thread {
                val (ok, err) = Uploader.pair(act, h, code)
                act.runOnUiThread {
                    pairing = false
                    if (!d.isShowing) return@runOnUiThread
                    codeView.visibility = View.GONE
                    if (ok != null) {
                        machineId = ok.machineId.ifEmpty { machineId }
                        val pc = current().copy(
                            name = name.text.toString().trim().ifEmpty { ok.name.ifEmpty { "Počítač" } },
                            host = h, token = ok.token, machineId = machineId,
                        )
                        saveAndClose(pc, "Spárováno s ${pc.name} ✓")
                    } else {
                        pairInfo.setTextColor(G.RED)
                        pairInfo.text = when (err) {
                            Uploader.PairError.DENIED -> "Na počítači bylo párování odmítnuto (nebo vypršelo). Zkus to znovu."
                            Uploader.PairError.BUSY -> "Na počítači už čeká jiné párování – dokonči ho a zkus znovu."
                            Uploader.PairError.UNSUPPORTED -> "Program na počítači párování ještě neumí – aktualizuj ho, nebo zadej token ručně."
                            Uploader.PairError.NO_WIFI -> "Telefon není připojený k Wi-Fi."
                            Uploader.PairError.UNREACHABLE -> "Počítač neodpovídá – běží na něm Diktuj a je na stejné Wi-Fi?"
                            else -> "Párování se nepovedlo, zkus to znovu."
                        }
                    }
                }
            }.start()
        }

        fun search() {
            foundInfo.text = "Hledám počítače v síti (až 5 s)…"
            foundRow.removeAllViews()
            Thread {
                val found = Discovery.search(act)
                act.runOnUiThread {
                    if (!d.isShowing) return@runOnUiThread
                    foundInfo.text = when {
                        found.isEmpty() -> "Nic nenalezeno – běží na počítači Diktuj a je na stejné Wi-Fi? Adresu jde zadat ručně."
                        else -> "Nalezeno – klepni na počítač a potvrď kód na jeho obrazovce:"
                    }
                    found.forEach { f ->
                        foundRow.addView(act.pill("${f.name}  ${f.host.substringBefore(':')}", G.BG1, G.AQUA, {
                            if (name.text.isBlank()) name.setText(f.name)
                            host.setText(f.host)
                            machineId = f.machineId
                            if (token.text.isBlank()) pair() // nový počítač → rovnou spárovat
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

        root.addView(act.pill("Spárovat s počítačem", G.ORANGE, G.BG0, { pair() }, 14f), lp(top = act.dp(14)))
        root.addView(pairInfo, lp(top = act.dp(12)))
        root.addView(codeView, lp(top = act.dp(6)))

        // ruční token jako záloha (sbalené)
        val tokenHead = act.label("Zadat token ručně  ›", 13f, G.FG4, G.SANS_MEDIUM).apply {
            setPadding(0, act.dp(10), 0, act.dp(4))
        }
        val tokenBox = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (existing != null && existing.token.isNotEmpty()) View.VISIBLE else View.GONE
            addView(token, lp(top = act.dp(6)))
        }
        if (tokenBox.visibility == View.VISIBLE) tokenHead.text = "Token  ⌄"
        tokenHead.setOnClickListener {
            val open = tokenBox.visibility != View.VISIBLE
            tokenBox.visibility = if (open) View.VISIBLE else View.GONE
            tokenHead.text = if (open) "Token  ⌄" else "Zadat token ručně  ›"
        }
        root.addView(tokenHead, lp(top = act.dp(12)))
        root.addView(tokenBox)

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
        buttons.addView(act.pill("Uložit", G.BG1, G.FG, {
            val pc = current()
            if (pc.host.isEmpty() || pc.token.isEmpty()) {
                toast("Klepni na Spárovat s počítačem (nebo vyplň adresu a token ručně)")
                return@pill
            }
            saveAndClose(pc, "Uloženo")
            if (pc.machineId.isEmpty()) Thread { Uploader.pingOrFind(act.applicationContext, pc) }.start() // naučit otisk
        }), lp(LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(buttons, lp(top = act.dp(18)))

        d.setContentView(android.widget.ScrollView(act).apply {
            isVerticalScrollBarEnabled = false
            addView(root)
        })
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            setLayout((act.resources.displayMetrics.widthPixels * 0.92).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        d.show()
        if (existing == null) search() // nový počítač: rovnou hledat v síti
    }

    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_LONG).show()
}
