package cz.dl.diktuj

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Cíl „Sdílet“: nahrávku z jiné aplikace (diktafon, WhatsApp…) zkopíruje jako novou relaci
 * a hned ji pošle na vybraný počítač. Bez vlastního okna.
 */
class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = sharedUris(intent)
        if (uris.isEmpty()) {
            toast("Nic ke sdílení")
            finish()
            return
        }
        val app = applicationContext
        toast("Kopíruji nahrávku…")
        Thread {
            var ok = 0
            var skipped = 0
            uris.forEachIndexed { i, uri -> if (importOne(uri, i)) ok++ else skipped++ }
            if (ok > 0) UploadJobService.schedule(app)
            val pc = Profiles.selected(app)?.name ?: "počítač"
            val msg = when {
                ok == 0 -> "Tenhle formát neumím (zkus mp3, m4a, ogg, wav, flac)"
                skipped > 0 -> "Posílám $ok na $pc, $skipped přeskočeno (neznámý formát)"
                Profiles.selected(app) == null -> "Uloženo – přidej v aplikaci počítač"
                else -> "Posílám na $pc – na počítači jen potvrď přepis"
            }
            runOnUiThread { toast(msg) }
        }.start()
        finish()
    }

    private fun sharedUris(i: Intent?): List<Uri> {
        if (i == null) return emptyList()
        @Suppress("DEPRECATION")
        return when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
            else -> emptyList()
        }
    }

    private fun importOne(uri: Uri, index: Int): Boolean {
        val display = displayName(uri)
        val ext = extensionFor(display, contentResolver.getType(uri)) ?: return false
        val stamp = Date(System.currentTimeMillis() + index * 1000L) // vlastní relace pro každý soubor
        val name = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(stamp)
        val dir = File(Sessions.root(this), name).apply { mkdirs() }
        val tmp = File(dir, "import.part")
        return try {
            contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                ?: return false.also { dir.deleteRecursively() }
            if (tmp.length() < Sessions.MIN_BYTES) {
                dir.deleteRecursively()
                return false
            }
            tmp.renameTo(File(dir, "seg_000.$ext"))
            if (display != null) File(dir, "shared").writeText(display)
            true
        } catch (e: Exception) {
            dir.deleteRecursively()
            false
        }
    }

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    } ?: uri.lastPathSegment

    private fun extensionFor(name: String?, mime: String?): String? {
        name?.substringAfterLast('.', "")?.lowercase()?.let { if (it in Sessions.AUDIO_EXTS) return it }
        return when (mime?.lowercase()?.substringBefore(';')) {
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/mp4", "audio/x-m4a", "audio/m4a", "audio/aac-adts" -> "m4a"
            "audio/aac" -> "aac"
            "audio/ogg", "application/ogg" -> "ogg"
            "audio/opus" -> "opus"
            "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave" -> "wav"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/3gpp", "audio/3gp" -> "3gp"
            "audio/amr", "audio/amr-wb" -> "amr"
            "audio/webm" -> "webm"
            else -> null
        }
    }

    private fun toast(s: String) = Toast.makeText(applicationContext, s, Toast.LENGTH_LONG).show()
}
