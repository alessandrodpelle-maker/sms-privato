package org.smsprivato

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TAG = "SmsPrivato"

/**
 * MMS: Android si occupa solo del trasporto (HTTP verso il centro MMS del gestore, con la rete
 * dati mobile); la PDU la leggiamo e scriviamo in Rust e il contenuto finisce solo nell'archivio
 * cifrato. I file di scambio con il sistema stanno in una cartella privata e si cancellano subito.
 */
object Mms {
    const val ACTION_DOWNLOADED = "org.smsprivato.MMS_DOWNLOADED"
    const val ACTION_SENT = "org.smsprivato.MMS_SENT"
    const val ACTION_NOTIFY_RESP = "org.smsprivato.MMS_NOTIFY_RESP"

    /** Limite prudente per un MMS: quasi tutti i gestori accettano almeno 300 KB. */
    const val DEFAULT_MAX_BYTES = 300 * 1024

    fun exchangeDir(ctx: Context) = File(ctx.noBackupFilesDir, "mms").apply { mkdirs() }

    @Suppress("DEPRECATION")
    fun manager(ctx: Context, subId: Int): SmsManager {
        val sub = if (subId >= 0) subId else SubscriptionManager.getDefaultSmsSubscriptionId()
        return if (android.os.Build.VERSION.SDK_INT >= 31) {
            val base = ctx.getSystemService(SmsManager::class.java)
            if (sub >= 0) base.createForSubscriptionId(sub) else base
        } else {
            if (sub >= 0) SmsManager.getSmsManagerForSubscriptionId(sub) else SmsManager.getDefault()
        }
    }

    /** Dimensione massima di un MMS per il gestore (dalla configurazione di Android). */
    fun maxBytes(ctx: Context, subId: Int): Int = runCatching {
        @Suppress("DEPRECATION")
        manager(ctx, subId).carrierConfigValues.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, DEFAULT_MAX_BYTES)
    }.getOrDefault(DEFAULT_MAX_BYTES).coerceIn(100 * 1024, 2 * 1024 * 1024)

    private fun pending(ctx: Context, action: String, id: Long, extras: Bundle? = null): PendingIntent {
        val i = Intent(ctx, MmsResultReceiver::class.java).setAction(action).putExtra("id", id)
            .setData(Uri.parse("smsprivato://$action/$id/${System.nanoTime()}"))
        extras?.let { i.putExtras(it) }
        // mutabile: il sistema aggiunge all'intent la risposta del centro MMS (EXTRA_MMS_DATA)
        return PendingIntent.getBroadcast(ctx, 0, i, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
    }

    // ---------- ricezione ----------

    /** Notifica WAP push ricevuta: salva il segnaposto e avvia lo scaricamento. Fuori dal thread principale. */
    fun onNotification(ctx: Context, pdu: ByteArray, subId: Int) {
        var info: ByteArray? = null
        MsgStore.submit(ctx) { info = NativeCore.mmsOnNotification(pdu, System.currentTimeMillis(), subId, Country.code(ctx)) }
        val b = info?.takeIf { it.size > 8 } ?: return
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val id = bb.long
        val tid = bb.str()
        val location = bb.str()
        val from = bb.str()
        val spam = Incoming.isSpam(ctx, from)
        if (spam) {
            MsgStore.submit(ctx) { NativeCore.storeSetStatus(id, Folder.SPAM, Status.PENDING) }
        }
        // si scarica da solo solo da un contatto in rubrica; spam, sconosciuti e MMS disattivati
        // restano "MMS da scaricare" e si scaricano toccandoli (nessun contenuto aperto senza volerlo)
        when {
            Prefs(ctx).mmsEnabled && !spam && Contacts.inContacts(ctx, from) -> download(ctx, id, tid, location, subId)
            !spam -> Notifier.showThread(ctx, NativeCore.threadKey(from, Country.code(ctx)))
        }
    }

    /** Scarica (o riscarica) un MMS. */
    fun download(ctx: Context, id: Long, transactionId: String, location: String, subId: Int) {
        MsgStore.submit(ctx) { NativeCore.storeSetStatus(id, -1, Status.PENDING) }
        try {
            val file = File(exchangeDir(ctx), "in-$id.pdu")
            file.delete()
            file.createNewFile()
            val uri = MmsFileProvider.uriFor(file)
            val extras = Bundle().apply {
                putString("tid", transactionId)
                putString("file", file.name)
                putInt("sub", subId)
            }
            manager(ctx, subId).downloadMultimediaMessage(ctx, location, uri, null, pending(ctx, ACTION_DOWNLOADED, id, extras))
        } catch (e: Exception) {
            Log.e(TAG, "scaricamento MMS non avviato", e)
            MsgStore.submit(ctx) { NativeCore.storeSetStatus(id, -1, Status.FAILED) }
        }
    }

    fun onDownloaded(ctx: Context, id: Long, ok: Boolean, intent: Intent) {
        val file = File(exchangeDir(ctx), intent.getStringExtra("file") ?: return)
        val pdu = runCatching { if (ok) file.readBytes() else null }.getOrNull()
        file.delete()
        val subId = intent.getIntExtra("sub", -1)
        if (pdu == null || pdu.isEmpty()) {
            // resta il segnaposto, segnato come non riuscito: si riprova toccandolo
            MsgStore.submit(ctx) { NativeCore.storeSetStatus(id, -1, Status.FAILED) }
            return
        }
        var res: ByteArray? = null
        MsgStore.submit(ctx) { res = NativeCore.mmsOnRetrieved(id, pdu, myNumber(ctx, subId), Country.code(ctx)) }
        pdu.fill(0)
        val b = res?.takeIf { it.size > 4 } ?: return
        val thread = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).str()
        b.fill(0)
        // al centro MMS: ricevuto (e nessun rapporto di lettura)
        intent.getStringExtra("tid")?.let { tid -> sendResponse(ctx, NativeCore.mmsEncodeNotifyResp(tid, true), subId) }
        var spam = false
        MsgStore.submit(ctx) { spam = MsgStore.messages(thread).any { it.id == id && it.folder == Folder.SPAM } }
        ThreadPrefs.onIncoming(ctx, thread)
        if (!spam) Notifier.showThread(ctx, thread)
    }

    private fun sendResponse(ctx: Context, pdu: ByteArray?, subId: Int) {
        if (pdu == null || pdu.isEmpty()) return
        runCatching {
            val file = File(exchangeDir(ctx), "resp-${System.nanoTime()}.pdu").apply { writeBytes(pdu) }
            val extras = Bundle().apply { putString("file", file.name) }
            manager(ctx, subId).sendMultimediaMessage(ctx, MmsFileProvider.uriFor(file), null, null, pending(ctx, ACTION_NOTIFY_RESP, -1, extras))
        }.onFailure { Log.w(TAG, "risposta MMS non inviata", it) }
    }

    /** Il nostro numero, se Android lo conosce: serve a non mettere noi stessi nei gruppi. */
    @Suppress("DEPRECATION", "MissingPermission")
    private fun myNumber(ctx: Context, subId: Int): String = runCatching {
        val sm = ctx.getSystemService(SubscriptionManager::class.java)
        val sub = if (subId >= 0) subId else SubscriptionManager.getDefaultSmsSubscriptionId()
        if (android.os.Build.VERSION.SDK_INT >= 33) sm.getPhoneNumber(sub)
        else sm.activeSubscriptionInfoList?.firstOrNull { it.subscriptionId == sub }?.number.orEmpty()
    }.getOrNull().orEmpty()

    // ---------- invio ----------

    /** Salva e invia un MMS (foto e/o testo, uno o più destinatari). Fuori dal thread principale. */
    fun send(ctx: Context, addresses: String, parts: List<MmsPart>, subId: Int): Long {
        var id = -1L
        val enc = MmsPart.encode(parts)
        MsgStore.submit(ctx) {
            id = NativeCore.storeInsertMms(addresses, enc, System.currentTimeMillis(), Folder.OUTBOX, subId, Status.PENDING, Country.code(ctx))
        }
        enc.fill(0)
        if (id < 0) return -1
        transmit(ctx, id, addresses, parts, subId)
        return id
    }

    /** Nuovo tentativo: le parti si rileggono dall'archivio cifrato. */
    fun retry(ctx: Context, m: Msg) {
        val parts = ArrayList<MmsPart>()
        MsgStore.submit(ctx) {
            NativeCore.storeSetStatus(m.id, Folder.OUTBOX, Status.PENDING)
            m.attachments.forEach { a -> MsgStore.attachment(a.file)?.let { parts += MmsPart(a.mime, a.name, it) } }
        }
        if (m.body.isNotBlank()) parts += MmsPart.text(m.body)
        transmit(ctx, m.id, m.address, parts, m.subId)
    }

    private fun transmit(ctx: Context, id: Long, addresses: String, parts: List<MmsPart>, subId: Int) {
        try {
            val enc = MmsPart.encode(parts)
            val pdu = NativeCore.mmsEncodeSend(addresses, enc, Prefs(ctx).deliveryReports)
            enc.fill(0)
            if (pdu == null || pdu.isEmpty()) throw IllegalStateException("PDU vuota")
            val file = File(exchangeDir(ctx), "out-$id.pdu").apply { writeBytes(pdu) }
            pdu.fill(0)
            val extras = Bundle().apply { putString("file", file.name) }
            manager(ctx, subId).sendMultimediaMessage(ctx, MmsFileProvider.uriFor(file), null, null, pending(ctx, ACTION_SENT, id, extras))
        } catch (e: Exception) {
            Log.e(TAG, "invio MMS non riuscito", e)
            MsgStore.submit(ctx) { NativeCore.storeSetStatus(id, Folder.FAILED, Status.FAILED) }
            Notifier.sendFailed(ctx, addresses.substringBefore(','))
        }
    }

    fun onSent(ctx: Context, id: Long, ok: Boolean, intent: Intent) {
        intent.getStringExtra("file")?.let { File(exchangeDir(ctx), it).delete() }
        val conf = intent.getByteArrayExtra(SmsManager.EXTRA_MMS_DATA)
        val status = conf?.let { NativeCore.mmsSendConfStatus(it) } ?: -1
        // senza conferma leggibile ci si fida dell'esito della rete
        val accepted = ok && (status == 0x80 || status == -1)
        MsgStore.submit(ctx) {
            NativeCore.storeSetStatus(id, if (accepted) Folder.SENT else Folder.FAILED, if (accepted) Status.NONE else Status.FAILED)
        }
        if (!accepted) Notifier.sendFailed(ctx, null)
    }

    /** Elimina file di scambio rimasti (es. dopo un riavvio a metà scaricamento). */
    fun cleanup(ctx: Context) {
        val old = System.currentTimeMillis() - 3_600_000L
        exchangeDir(ctx).listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
    }

    private fun ByteBuffer.str(): String {
        val n = int
        val s = String(array(), arrayOffset() + position(), n, Charsets.UTF_8)
        position(position() + n)
        return s
    }
}

/** Una parte di MMS da inviare. */
class MmsPart(val mime: String, val name: String, val data: ByteArray) {
    companion object {
        fun text(s: String) = MmsPart("text/plain", "", s.toByteArray(Charsets.UTF_8))

        /** [u32 n][mime, nome, u32 len, dati]... little endian, come lo legge Rust. */
        fun encode(parts: List<MmsPart>): ByteArray {
            val out = ByteArrayOutputStream()
            fun u32(v: Int) = out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
            fun str(s: String) { val b = s.toByteArray(Charsets.UTF_8); u32(b.size); out.write(b) }
            u32(parts.size)
            parts.forEach { p -> str(p.mime); str(p.name); u32(p.data.size); out.write(p.data) }
            return out.toByteArray()
        }

        /**
         * Prepara una foto per l'MMS: ridimensionata e ricompressa in JPEG finché sta nel limite.
         * La ricodifica elimina anche i metadati EXIF (posizione GPS, modello del telefono...).
         */
        fun photo(ctx: Context, uri: Uri, maxBytes: Int): MmsPart? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var side = 1600
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= side) sample *= 2
            val decoded = ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return null
            val rotated = rotateByExif(ctx, uri, decoded)
            var quality = 85
            while (true) {
                val scale = minOf(1f, side.toFloat() / maxOf(rotated.width, rotated.height))
                val bmp = if (scale < 1f) Bitmap.createScaledBitmap(rotated, (rotated.width * scale).toInt().coerceAtLeast(1), (rotated.height * scale).toInt().coerceAtLeast(1), true) else rotated
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
                if (bmp !== rotated) bmp.recycle()
                // spazio per testo e intestazioni
                if (out.size() <= maxBytes - 8 * 1024 || side <= 320) {
                    rotated.recycle()
                    return MmsPart("image/jpeg", "foto_${System.currentTimeMillis() / 1000}.jpg", out.toByteArray())
                }
                if (quality > 60) quality -= 10 else side = (side * 0.75f).toInt()
            }
        }

        private fun rotateByExif(ctx: Context, uri: Uri, bmp: Bitmap): Bitmap {
            val deg = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use {
                    when (android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                }
            }.getOrNull() ?: 0f
            if (deg == 0f) return bmp
            val m = android.graphics.Matrix().apply { postRotate(deg) }
            return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).also { if (it !== bmp) bmp.recycle() }
        }
    }
}

/** Notifica di MMS in arrivo (WAP push): solo per l'app SMS predefinita. */
class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        val pdu = intent.getByteArrayExtra("data") ?: return
        val subId = intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, intent.getIntExtra("subscription", -1))
        val pending = goAsync()
        Thread({
            try {
                Mms.onNotification(ctx.applicationContext, pdu, subId)
            } catch (e: Exception) {
                Log.e(TAG, "notifica MMS non gestita", e)
            } finally {
                pending.finish()
            }
        }, "mms-in").start()
    }
}

/** Esiti di scaricamento e invio (non esportato: lo chiama il sistema tramite i nostri PendingIntent). */
class MmsResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val ok = resultCode == Activity.RESULT_OK
        val id = intent.getLongExtra("id", -1)
        val app = ctx.applicationContext
        val pending = goAsync()
        Thread({
            try {
                when (intent.action) {
                    Mms.ACTION_DOWNLOADED -> if (id >= 0) Mms.onDownloaded(app, id, ok, intent)
                    Mms.ACTION_SENT -> if (id >= 0) Mms.onSent(app, id, ok, intent)
                    Mms.ACTION_NOTIFY_RESP -> intent.getStringExtra("file")?.let { File(Mms.exchangeDir(app), it).delete() }
                }
            } catch (e: Exception) {
                Log.e(TAG, "esito MMS non gestito", e)
            } finally {
                pending.finish()
            }
        }, "mms-result").start()
    }
}

/**
 * Passa al servizio MMS di Android i file di scambio (PDU da inviare o da riempire con lo
 * scaricamento). Non esportato: il sistema riceve un permesso temporaneo solo per quel file.
 */
class MmsFileProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "org.smsprivato.mms"
        fun uriFor(f: File): Uri = Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(f.name).build()
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        // solo file della nostra cartella di scambio, niente percorsi
        if (!name.matches(Regex("[a-z]+-[0-9]+\\.pdu"))) return null
        val f = File(Mms.exchangeDir(ctx), name)
        val m = if (mode.contains('w')) {
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
        } else ParcelFileDescriptor.MODE_READ_ONLY
        return ParcelFileDescriptor.open(f, m)
    }

    override fun getType(uri: Uri): String = "application/vnd.wap.mms-message"
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
