package org.smsprivato

import android.Manifest
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.pm.PackageManager
import android.provider.Telephony

/**
 * Porta nell'archivio cifrato gli SMS già presenti nel telefono (quelli della vecchia app) e,
 * se l'utente lo sceglie, li cancella dall'archivio di sistema, dove ogni app col permesso SMS può leggerli.
 */
object ImportSms {

    fun offer(a: BaseActivity, force: Boolean) {
        val prefs = Prefs(a)
        if (!force && prefs.importOffered) return
        if (a.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            if (force) a.toast(tr("Serve che SMS Privato sia l'app SMS predefinita"))
            return
        }
        Thread {
            val n = runCatching {
                a.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID), null, null, null)?.use { it.count } ?: 0
            }.getOrDefault(0)
            a.runOnUiThread {
                if (a.isDestroyed) return@runOnUiThread
                prefs.importOffered = true
                if (n == 0) { if (force) a.toast(tr("Nessun SMS da importare")); return@runOnUiThread }
                AlertDialog.Builder(a)
                    .setTitle(tr("Importa gli SMS del telefono"))
                    .setMessage(
                        tr("Nel telefono ci sono {0} SMS salvati dalla app precedente, leggibili da qualsiasi app col permesso SMS. Vuoi portarli nell'archivio cifrato di SMS Privato?", n),
                    )
                    .setPositiveButton(tr("Importa e cancella dal telefono")) { _, _ -> run(a, delete = true) }
                    .setNeutralButton(tr("Importa e lascia una copia")) { _, _ -> run(a, delete = false) }
                    .setNegativeButton(tr("Non ora"), null)
                    .show()
            }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun run(a: BaseActivity, delete: Boolean) {
        val progress = ProgressDialog(a).apply {
            setMessage(tr("Importazione in corso…"))
            setCancelable(false)
            show()
        }
        MsgStore.run(a, {
            val cc = Country.code(a)
            // doppioni (importazione ripetuta): stessa conversazione, data, cartella e testo
            val existing = HashSet<String>()
            MsgStore.threads(false).plus(MsgStore.threads(true)).forEach { t ->
                MsgStore.messages(t.thread).forEach { m -> existing += "${m.thread}|${m.date}|${m.folder}|${m.body.hashCode()}" }
            }
            var added = 0
            var ok = true
            a.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ, Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.STATUS),
                null, null, "${Telephony.Sms.DATE} ASC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val address = c.getString(0) ?: continue
                    val body = c.getString(1) ?: ""
                    val date = c.getLong(2)
                    val folder = c.getInt(3).takeIf { it in 1..6 } ?: Folder.INBOX
                    val key = "${NativeCore.threadKey(address, cc)}|$date|$folder|${body.hashCode()}"
                    if (!existing.add(key)) continue
                    val id = NativeCore.storeInsert(address, body, date, folder, c.getInt(4) != 0, c.getInt(5), c.getInt(6), cc, 0)
                    if (id < 0) { ok = false; break }
                    added++
                }
            }
            // si cancella dal sistema solo se tutto è stato salvato nell'archivio cifrato
            val deleted = if (delete && ok) runCatching { a.contentResolver.delete(Telephony.Sms.CONTENT_URI, null, null) }.getOrDefault(0) else 0
            Triple(added, ok, deleted)
        }, failed = {
            runCatching { progress.dismiss() }
            a.toast(tr("L'archivio cifrato non si è aperto: {0}", MsgStore.lastError))
        }) { (added, ok, deleted) ->
            runCatching { progress.dismiss() }
            MsgStore.changed()
            val msg = when {
                !ok -> tr("Importazione interrotta: {0} messaggi importati, nulla cancellato dal telefono", added)
                delete -> tr("{0} messaggi importati, {1} cancellati dal telefono", added, deleted)
                else -> tr("{0} messaggi importati", added)
            }
            AlertDialog.Builder(a).setMessage(msg).setPositiveButton(tr("OK"), null).show()
        }
    }
}
