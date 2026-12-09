package org.smsprivato

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.TextView
import java.io.File

/**
 * Rapporto errori solo locale: se l'app si chiude per un errore, il dettaglio
 * viene salvato nella memoria privata e mostrato al successivo avvio, con un
 * pulsante per copiarlo. Nulla viene inviato in rete.
 */
object CrashReporter {
    private fun file(ctx: Context) = File(ctx.filesDir, "ultimo_errore.txt")

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                val v = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
                file(app).writeText(
                    "SMS Privato ${v?.versionName} (build ${v?.longVersionCode})\n" +
                        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}\n" +
                        "Thread: ${thread.name}\n\n" + e.stackTraceToString().take(12_000)
                )
            }
            previous?.uncaughtException(thread, e)
        }
    }

    fun showIfAny(a: Activity) {
        val f = file(a)
        if (!f.exists()) return
        val report = runCatching { f.readText() }.getOrDefault("")
        f.delete()
        if (report.isBlank()) return
        AlertDialog.Builder(a)
            .setTitle(tr("L'app si è chiusa per un errore"))
            .setMessage(report)
            .setPositiveButton(tr("Copia")) { _, _ ->
                a.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("errore", report))
            }
            .setNegativeButton(tr("Chiudi"), null)
            .showSafe()
            .findViewById<TextView>(android.R.id.message)?.apply { setTextIsSelectable(true); textSize = 11f }
    }
}
