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
                    .showSafe()
            }
        }.start()
    }

    private const val BATCH = 500

    /** Un blocco di SMS nel formato di NativeCore.storeInsertBatch. */
    private class Batch {
        private val buf = java.io.ByteArrayOutputStream(64 * 1024)
        private val out = java.io.DataOutputStream(buf)
        var count = 0
            private set

        private fun str(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            out.writeInt(Integer.reverseBytes(b.size)); out.write(b)
        }

        fun add(address: String, body: String, date: Long, folder: Int, read: Boolean, subId: Int, status: Int) {
            str(address); str(body)
            out.writeLong(java.lang.Long.reverseBytes(date))
            out.writeByte(folder); out.writeByte(if (read) 1 else 0)
            out.writeInt(Integer.reverseBytes(subId)); out.writeInt(Integer.reverseBytes(status))
            count++
        }

        /** Dati pronti (u32 n little endian in testa); il buffer interno si azzera. */
        fun take(): ByteArray {
            val body = buf.toByteArray()
            val n = count
            val r = ByteArray(4 + body.size)
            r[0] = n.toByte(); r[1] = (n shr 8).toByte(); r[2] = (n shr 16).toByte(); r[3] = (n shr 24).toByte()
            System.arraycopy(body, 0, r, 4, body.size)
            body.fill(0)
            buf.reset(); count = 0
            return r
        }
    }

    @Suppress("DEPRECATION")
    private fun run(a: BaseActivity, delete: Boolean) {
        val progress = ProgressDialog(a).apply {
            setMessage(tr("Importazione in corso…"))
            setCancelable(false)
            show()
        }
        val app = a.applicationContext
        Thread({
            val cc = Country.code(app)
            // doppioni (importazione ripetuta): stessa conversazione, data, cartella e testo
            var existing: HashSet<String>? = null
            MsgStore.submit(app) {
                val set = HashSet<String>()
                MsgStore.threads(false).plus(MsgStore.threads(true)).forEach { t ->
                    MsgStore.messages(t.thread).forEach { m -> set += "${m.thread}|${m.date}|${m.folder}|${m.body.hashCode()}" }
                }
                existing = set
            }
            val seen = existing
            if (seen == null) {
                a.runOnUiThread {
                    runCatching { progress.dismiss() }
                    a.toast(tr("L'archivio cifrato non si è aperto: {0}", MsgStore.lastError))
                }
                return@Thread
            }
            var added = 0
            var ok = true
            val batch = Batch()
            // ogni blocco è un'operazione a sé sull'archivio: gli SMS in arrivo intanto non aspettano
            fun flush() {
                if (batch.count == 0) return
                val data = batch.take()
                var r = -1
                MsgStore.submit(app) { r = NativeCore.storeInsertBatch(data, cc) }
                data.fill(0)
                if (r < 0) ok = false else added += r
            }
            runCatching {
                app.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ, Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.STATUS),
                    null, null, "${Telephony.Sms.DATE} ASC",
                )?.use { c ->
                    while (ok && c.moveToNext()) {
                        val address = c.getString(0) ?: continue
                        val body = c.getString(1) ?: ""
                        val date = c.getLong(2)
                        val folder = c.getInt(3).takeIf { it in 1..6 } ?: Folder.INBOX
                        val key = "${NativeCore.threadKey(address, cc)}|$date|$folder|${body.hashCode()}"
                        if (!seen.add(key)) continue
                        batch.add(address, body, date, folder, c.getInt(4) != 0, c.getInt(5), c.getInt(6))
                        if (batch.count >= BATCH) flush()
                    }
                }
                if (ok) flush()
            }.onFailure { ok = false }
            // si cancella dal sistema solo se tutto è stato salvato nell'archivio cifrato
            val deleted = if (delete && ok) runCatching { app.contentResolver.delete(Telephony.Sms.CONTENT_URI, null, null) }.getOrDefault(0) else 0
            a.runOnUiThread {
                runCatching { progress.dismiss() }
                MsgStore.changed()
                if (a.isDestroyed) return@runOnUiThread
                val msg = when {
                    !ok -> tr("Importazione interrotta: {0} messaggi importati, nulla cancellato dal telefono", added)
                    delete -> tr("{0} messaggi importati, {1} cancellati dal telefono", added, deleted)
                    else -> tr("{0} messaggi importati", added)
                }
                AlertDialog.Builder(a).setMessage(msg).setPositiveButton(tr("OK"), null).showSafe()
            }
        }, "sms-import").start()
    }
}
