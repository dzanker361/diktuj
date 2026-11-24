package cz.dl.diktuj

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    companion object {
        const val EXTRA_AUTOSTART = "autostart"
        private const val REQ_PERMS = 1
        private const val POLL_MS = 4_000L
    }

    /** Stav nahrávky, jak ho vidí uživatel. */
    private enum class St(val text: String, val color: Int) {
        UNSENT("čeká na odeslání", G.YELLOW),
        SENT("odesláno", G.BLUE),
        WAITING("potvrď na počítači", G.ORANGE),
        POSTPONED("odloženo", G.FG4),
        QUEUED("ve frontě", G.BLUE),
        RUNNING("přepisuje se", G.AQUA),
        DONE("hotovo", G.GREEN),
        FAILED("chyba", G.RED),
    }

    private data class Row(val title: String, val sub: String, val st: St, val dir: File)

    private val handler = Handler(Looper.getMainLooper())
    private var closeAfterStart = false

    private lateinit var recBtn: RecordButton
    private lateinit var timer: TextView
    private lateinit var hint: TextView
    private lateinit var chips: LinearLayout
    private lateinit var pcDot: View
    private lateinit var pcState: TextView
    private lateinit var sendBtn: TextView
    private lateinit var listBox: LinearLayout
    private lateinit var listHead: TextView
    private lateinit var setupBox: LinearLayout
    private lateinit var pcList: LinearLayout

    @Volatile private var polling = false
    private var lastPoll = 0L
    /** Dostupnost počítačů podle id: true / false / null = zatím neověřeno. */
    private val reach = HashMap<String, Result0>()

    private data class Result0(val ok: Boolean, val text: String)

    private val reachable: Boolean?
        get() = Profiles.selected(this)?.let { reach[it.id]?.ok }

    /** Při připojení k (jiné) Wi-Fi hned ověřit počítače a případně opravit jejich adresy. */
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread { lastPoll = 0L }
        }

        override fun onLost(network: Network) {
            runOnUiThread { lastPoll = 0L }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            refreshRecording()
            if (SystemClock.elapsedRealtime() - lastPoll >= POLL_MS) poll()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = G.BG0
        window.navigationBarColor = G.BG0
        window.setBackgroundDrawable(ColorDrawable(G.BG0))
        buildUi()
        Thread { Sessions.cleanup(this) }.start()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_AUTOSTART, false) == true) {
            i.removeExtra(EXTRA_AUTOSTART)
            if (!RecorderService.recording) {
                closeAfterStart = true
                tryStart()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderChips()
        lastPoll = 0L
        handler.post(tick)
        try {
            getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), netCallback,
            )
        } catch (_: Exception) {
        }
        // neodeslané nahrávky (např. po pádu nebo mimo domov) se pošlou, jakmile je Wi-Fi
        if (Sessions.unsent(this).isNotEmpty() && Profiles.selected(this) != null) UploadJobService.schedule(this)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCallback) } catch (_: Exception) { }
        super.onPause()
    }

    // ------------------------------------------------------------------ UI

    private fun section(text: String) = label(text.uppercase(), 11f, G.FG4, G.SANS_MEDIUM).apply {
        letterSpacing = 0.08f
    }

    private fun buildUi() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(32))
        }

        // hlavička: název + stav vybraného počítače
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(label("diktuj", 24f, G.FG, G.MONO), lp(0, weight = 1f))
        pcDot = View(this).apply { background = rounded(G.GRAY, dpf(5f)) }
        head.addView(pcDot, lp(dp(10), dp(10), end = dp(8)))
        pcState = label("", 13f, G.FG4)
        head.addView(pcState, lp(LinearLayout.LayoutParams.WRAP_CONTENT))
        col.addView(head)

        // výběr počítače
        col.addView(section("Posílat na"), lp(top = dp(22)))
        chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }, lp(top = dp(8)))

        // velké tlačítko
        recBtn = RecordButton(this).apply {
            setOnClickListener { if (RecorderService.recording) stopRec() else tryStart() }
        }
        col.addView(recBtn, lp(h = dp(210), top = dp(20)))
        timer = label("00:00", 40f, G.FG, G.MONO).apply { gravity = Gravity.CENTER }
        col.addView(timer, lp(top = dp(8)))
        hint = label("", 14f, G.FG4).apply { gravity = Gravity.CENTER }
        col.addView(hint, lp(top = dp(8)))

        sendBtn = pill("", G.BG1, G.YELLOW, { sendNow() }).apply { visibility = View.GONE }
        col.addView(sendBtn, lp(LinearLayout.LayoutParams.WRAP_CONTENT, top = dp(16)).apply { gravity = Gravity.CENTER_HORIZONTAL })

        // nahrávky
        listHead = section("Nahrávky")
        col.addView(listHead, lp(top = dp(28)))
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(listBox, lp(top = dp(8)))

        // správa počítačů
        col.addView(section("Počítače"), lp(top = dp(28)))
        pcList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(pcList, lp(top = dp(8)))
        val pcActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pcActions.addView(pill("Najít v síti", G.BG1, G.AQUA, { findInNetwork() }), lp(LinearLayout.LayoutParams.WRAP_CONTENT, end = dp(8)))
        pcActions.addView(pill("+  Přidat", G.BG1, G.FG, { PcDialog(this, null, ::onProfilesChanged).show() }), lp(LinearLayout.LayoutParams.WRAP_CONTENT))
        col.addView(pcActions, lp(top = dp(10)))

        // nastavení (sbalené)
        val setupHead = label("Nastavení telefonu  ›", 13f, G.FG4, G.SANS_MEDIUM).apply {
            setPadding(0, dp(12), 0, dp(12))
        }
        col.addView(setupHead, lp(top = dp(20)))
        setupBox = card().apply { visibility = View.GONE }
        setupBox.addView(label("Aby nahrávání přežilo zamčení obrazovky (hlavně Xiaomi):", 13f, G.FG4))
        setupBox.addView(pill("Výjimka z úspory baterie", G.BG2, G.FG, { openBatterySettings() }, 14f), lp(top = dp(12)))
        setupBox.addView(pill("Autostart (Xiaomi)", G.BG2, G.FG, { openAutostart() }, 14f), lp(top = dp(8)))
        setupBox.addView(label(
            "Kartu Diktuj můžeš v přehledu aplikací zamknout (přidržet → zámek). " +
                "Nahrávku z jiné aplikace pošleš přes Sdílet → Diktuj.",
            12f, G.GRAY,
        ).apply { setLineSpacing(0f, 1.2f) }, lp(top = dp(12)))
        col.addView(setupBox)
        setupHead.setOnClickListener {
            val open = setupBox.visibility != View.VISIBLE
            setupBox.visibility = if (open) View.VISIBLE else View.GONE
            setupHead.text = if (open) "Nastavení telefonu  ⌄" else "Nastavení telefonu  ›"
        }

        setContentView(ScrollView(this).apply {
            setBackgroundColor(G.BG0)
            isVerticalScrollBarEnabled = false
            addView(col)
        })
        refreshRecording()
    }

    private fun renderChips() {
        chips.removeAllViews()
        val sel = Profiles.selected(this)
        for (pc in Profiles.all(this)) {
            val on = pc.id == sel?.id
            val chip = pill(pc.name, if (on) G.ORANGE else G.BG1, if (on) G.BG0 else G.FG, {
                Profiles.select(this, pc.id)
                renderChips()
                lastPoll = 0L
            })
            chip.setOnLongClickListener { PcDialog(this, pc, ::onProfilesChanged).show(); true }
            chips.addView(chip, lp(LinearLayout.LayoutParams.WRAP_CONTENT, end = dp(8)))
        }
        if (sel == null) {
            chips.addView(pill("+  Přidat počítač", G.BG1, G.FG4, {
                PcDialog(this, null, ::onProfilesChanged).show()
            }), lp(LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        renderPcState()
        renderPcList()
    }

    private fun onProfilesChanged() {
        reach.clear()
        renderChips()
        lastPoll = 0L
    }

    /** Karty uložených počítačů: stav spojení, adresa; klepnutí = upravit. */
    private fun renderPcList() {
        pcList.removeAllViews()
        val sel = Profiles.selected(this)?.id
        val all = Profiles.all(this)
        if (all.isEmpty()) {
            pcList.addView(label("Zatím žádný. Klepni na Najít v síti – počítač musí mít spuštěný diktuj-receiver.", 13f, G.GRAY)
                .apply { setLineSpacing(0f, 1.2f) })
            return
        }
        all.forEachIndexed { i, pc ->
            val st = reach[pc.id]
            val item = card().apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(12), dp(12))
                background = ripple(rounded(G.BG1, dpf(18f)), dpf(18f))
                setOnClickListener { PcDialog(this@MainActivity, pc, ::onProfilesChanged).show() }
            }
            val dot = View(this).apply {
                background = rounded(when (st?.ok) { true -> G.GREEN; false -> G.RED; null -> G.GRAY }, dpf(5f))
            }
            item.addView(dot, lp(dp(10), dp(10), end = dp(12)))
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(label(pc.name + if (pc.id == sel) "  ·  cíl" else "", 15f, G.FG, G.SANS_MEDIUM))
            texts.addView(label(listOf(pc.host, st?.text ?: "ověřuji…").joinToString("  ·  "), 12f,
                if (st?.ok == false) G.RED else G.GRAY), lp(top = dp(4)))
            item.addView(texts, lp(0, weight = 1f))
            item.addView(label("Upravit", 13f, G.FG4, G.SANS_MEDIUM))
            pcList.addView(item, lp(top = if (i == 0) 0 else dp(8)))
        }
    }

    /** Projde Wi-Fi síť: opraví adresy uložených počítačů a nabídne přidání nových. */
    private fun findInNetwork() {
        if (!Net.onWifi(this)) {
            toast("Telefon není připojený k Wi-Fi")
            return
        }
        toast("Hledám počítače v síti…")
        val app = applicationContext
        Thread {
            val (updated, fresh) = Discovery.refreshAll(app)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    fresh.isNotEmpty() -> {
                        toast("Nalezen nový počítač – vyber ho a vlož token")
                        PcDialog(this, null, ::onProfilesChanged).show()
                    }
                    updated > 0 -> toast("Adresa aktualizována ($updated) ✓")
                    else -> toast("Hotovo – žádný nový počítač ani změna adresy")
                }
                onProfilesChanged()
            }
        }.start()
    }

    private fun renderPcState() {
        val pc = Profiles.selected(this)
        val (color, text) = when {
            pc == null -> G.GRAY to "žádný počítač"
            reachable == true -> G.GREEN to "${pc.name} připojen"
            reachable == false -> G.RED to "${pc.name}: ${reach[pc.id]?.text ?: "nedostupný"}"
            else -> G.GRAY to pc.name
        }
        pcDot.background = rounded(color, dpf(5f))
        pcState.text = text
    }

    private fun refreshRecording() {
        val rec = RecorderService.recording
        recBtn.recording = rec
        if (rec) {
            val s = (SystemClock.elapsedRealtime() - RecorderService.recordingSince) / 1000
            timer.text = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
            timer.setTextColor(G.RED)
            hint.text = "klepni pro zastavení – nahrávka se sama pošle"
        } else {
            timer.text = "00:00"
            timer.setTextColor(G.BG2)
            hint.text = RecorderService.status.ifEmpty {
                if (Profiles.selected(this) == null) "nejdřív přidej počítač (+)" else "klepni a mluv"
            }
        }
    }

    // ------------------------------------------------------------------ stav na počítači

    private fun poll() {
        if (polling) return
        polling = true
        lastPoll = SystemClock.elapsedRealtime()
        val app = applicationContext
        val knownBad = reach.filterValues { !it.ok }.keys.toSet() // kopie pro vlákno
        Thread {
            val states = HashMap<String, Result0>()
            for (pc in Profiles.all(app)) {
                // počítač, který už je hlášený jako nedostupný, se ověřuje rychle (síť se prohledá max. 1× za minutu)
                val (r, _) = Uploader.pingOrFind(app, pc, quick = pc.id in knownBad)
                states[pc.id] = when (r) {
                    Uploader.Result.DONE -> Result0(true, "připojen")
                    Uploader.Result.AUTH_ERROR -> Result0(false, "špatný token")
                    Uploader.Result.NO_WIFI -> Result0(false, "telefon není na Wi-Fi")
                    Uploader.Result.NO_CONFIG -> Result0(false, "chybí adresa nebo token")
                    else -> Result0(false, "nedostupný (spí / jiná síť?)")
                }
            }
            Uploader.pollStates(app)
            val rows = Sessions.recent(app).map { toRow(it) }
            val unsent = Sessions.unsent(app).size
            runOnUiThread {
                polling = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                reach.clear()
                reach.putAll(states)
                renderPcState()
                renderPcList()
                renderList(rows)
                sendBtn.visibility = if (unsent > 0 && !RecorderService.recording) View.VISIBLE else View.GONE
                sendBtn.text = if (unsent == 1) "Odeslat teď" else "Odeslat teď ($unsent)"
            }
        }.start()
    }

    private fun toRow(dir: File): Row {
        val n = dir.name // yyyy-MM-dd_HH-mm-ss
        val title = try {
            "${n.substring(8, 10).toInt()}. ${n.substring(5, 7).toInt()}.  ${n.substring(11, 13)}:${n.substring(14, 16)}"
        } catch (_: Exception) {
            n
        }
        val ms = Sessions.durationMs(dir)
        val dur = when {
            ms <= 0 -> ""
            ms < 60_000 -> "${ms / 1000} s"
            else -> "${(ms + 30_000) / 60_000} min"
        }
        val shared = File(dir, "shared").takeIf { it.exists() }?.readText()?.let { "sdíleno" }
        val pcName = (File(dir, "uploaded").takeIf { it.exists() }?.readText()?.trim() ?: Sessions.pinnedId(dir))
            ?.let { Profiles.byId(this, it)?.name }
        val sub = listOfNotNull(dur.ifEmpty { null }, shared, pcName?.let { "→ $it" }).joinToString("  ·  ")
        val st = if (!Sessions.isUploaded(dir)) St.UNSENT else when (Sessions.remoteState(dir)) {
            "waiting", "received" -> St.WAITING
            "postponed" -> St.POSTPONED
            "queued" -> St.QUEUED
            "running" -> St.RUNNING
            "done" -> St.DONE
            "failed" -> St.FAILED
            else -> St.SENT
        }
        return Row(title, sub, st, dir)
    }

    private fun renderList(rows: List<Row>) {
        listBox.removeAllViews()
        listHead.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
        rows.forEachIndexed { i, row ->
            val item = card().apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(12), dp(12))
            }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(label(row.title, 15f, G.FG, G.SANS_MEDIUM))
            if (row.sub.isNotEmpty()) texts.addView(label(row.sub, 12f, G.GRAY), lp(top = dp(4)))
            item.addView(texts, lp(0, weight = 1f))
            val chip = label(row.st.text, 12f, row.st.color, G.SANS_MEDIUM).apply {
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = rounded((row.st.color and 0x00FFFFFF) or 0x26000000, dpf(999f))
            }
            item.addView(chip, lp(LinearLayout.LayoutParams.WRAP_CONTENT))
            if (row.st == St.UNSENT) {
                item.background = ripple(rounded(G.BG1, dpf(18f)), dpf(18f))
                item.setOnClickListener { sendNow() }
            }
            listBox.addView(item, lp(top = if (i == 0) 0 else dp(8)))
        }
    }

    // ------------------------------------------------------------------ akce

    private fun tryStart() {
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), REQ_PERMS)
            return
        }
        startRec()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startRec()
        } else {
            closeAfterStart = false
            toast("Bez oprávnění k mikrofonu to nejde")
        }
    }

    private fun startRec() {
        startForegroundService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_START))
        if (closeAfterStart) {
            closeAfterStart = false
            finish() // appka se zavře, nahrávání běží dál ve službě
        }
    }

    private fun stopRec() {
        startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
        lastPoll = SystemClock.elapsedRealtime() - POLL_MS + 1500 // seznam obnovit brzy po zastavení
    }

    private fun sendNow() {
        val pc = Profiles.selected(this)
        if (pc == null) {
            PcDialog(this, null, ::onProfilesChanged).show()
            return
        }
        toast("Odesílám na ${pc.name}…")
        val app = applicationContext
        Thread {
            val r = Uploader.uploadAll(app) { false }
            runOnUiThread {
                toast(if (r == Uploader.Result.DONE) "Odesláno – na počítači jen potvrď přepis" else Uploader.message(r, pc.name))
                lastPoll = 0L
            }
            if (r == Uploader.Result.UNREACHABLE || r == Uploader.Result.ERROR) UploadJobService.schedule(app, 60_000L)
        }.start()
    }

    private fun openBatterySettings() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Výjimka už je nastavená ✓")
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun openAutostart() {
        try {
            startActivity(
                Intent().setComponent(
                    ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                )
            )
        } catch (e: Exception) {
            toast("Otevírám nastavení aplikace – povol Autostart a Bez omezení baterie")
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
