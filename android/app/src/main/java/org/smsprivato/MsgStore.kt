package org.smsprivato

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Cartelle e stati, con gli stessi valori di `Telephony.Sms` (più SPAM, solo nostro). */
object Folder {
    const val INBOX = 1
    const val SENT = 2
    const val DRAFT = 3
    const val OUTBOX = 4
    const val FAILED = 5
    const val QUEUED = 6
    const val SPAM = 7
}

object Status {
    const val NONE = -1
    const val COMPLETE = 0
    const val PENDING = 32
    const val FAILED = 64
}

data class Msg(
    val id: Long,
    val thread: String,
    val address: String,
    val body: String,
    val date: Long,
    val folder: Int,
    val read: Boolean,
    val subId: Int,
    val status: Int,
    val attachments: List<Attachment> = emptyList(),
    val flags: Int = 0,
    /** SMS cifrato: il testo come viaggia in rete (vuoto se non salvato). */
    val raw: String = "",
) {
    /** Arrivato o partito con cifratura end-to-end. */
    val e2e get() = flags and E2e.FLAG_OK != 0
    /** SMS cifrato che non si è potuto leggere (manca la chiave giusta). */
    val e2eLocked get() = flags and (E2e.FLAG_FAILED or E2e.FLAG_SAME_ROLE) != 0
    /** Cifrato con il nostro stesso ruolo: entrambi hanno inserito la chiave. */
    val e2eSameRole get() = flags and E2e.FLAG_SAME_ROLE != 0
    /** SMS cifrato ripetuto o troppo vecchio: scartato. */
    val e2eReplay get() = flags and E2e.FLAG_REPLAY != 0
    /** In chiaro in una chat con chiave end-to-end. */
    val plainInE2e get() = flags and E2e.FLAG_PLAIN != 0
    /** Messaggio speciale (stella). */
    val starred get() = flags and FLAG_STAR != 0
    val outgoing get() = folder != Folder.INBOX && folder != Folder.SPAM
    val isMms get() = attachments.isNotEmpty() || address.contains(',')
    /** MMS arrivato ma non ancora scaricato. */
    val pendingMms get() = attachments.firstOrNull { it.mime == Attachment.PENDING }
    companion object {
        /** Stesso valore di FLAG_STAR in rust/src/store.rs. */
        const val FLAG_STAR = 32
    }

    /** Testo da mostrare in notifiche e anteprime anche quando il messaggio è solo una foto. */
    val preview: String get() = if (e2eReplay) tr("Messaggio ripetuto, scartato") else if (e2eLocked) tr("Messaggio cifrato") else body.ifBlank {
        when {
            pendingMms != null -> tr("MMS da scaricare")
            attachments.any { it.isImage } -> tr("Foto")
            attachments.isNotEmpty() -> tr("Allegato")
            else -> ""
        }
    }
}

/** Allegato MMS: il contenuto è un file cifrato (`file`), letto solo in memoria con [MsgStore.attachment]. */
data class Attachment(val mime: String, val name: String, val file: String, val size: Long) {
    val isImage get() = mime.startsWith("image/")
    companion object { const val PENDING = "application/x-mms-pending" }
}

data class ThreadInfo(
    val thread: String,
    val address: String,
    val snippet: String,
    val date: Long,
    val folder: Int,
    val unread: Int,
    val count: Int,
)

/**
 * Archivio cifrato dei messaggi (in Rust, vedi rust/src/store.rs). Tutte le operazioni passano da un
 * unico thread: nessuna lettura o scrittura sul thread principale e nessun accesso concorrente.
 */
object MsgStore {
    private const val TAG = "SmsPrivato"
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "msg-store") }
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile var lastError: String? = null
        private set

    /** Esegue [work] sul thread dell'archivio (aperto se serve) e passa il risultato a [done] sul thread principale. */
    fun <T : Any> run(ctx: Context, work: () -> T, failed: (() -> Unit)? = null, done: ((T) -> Unit)? = null) {
        val app = ctx.applicationContext
        io.execute {
            val r = runCatching { if (open(app)) work() else null }
                .onFailure { Log.e(TAG, "archivio", it) }.getOrNull()
            if (r != null) { if (done != null) main.post { done(r) } }
            else if (failed != null) main.post { failed() }
        }
    }

    /** Come [run], senza risultato; avvisa chi osserva l'archivio. */
    fun write(ctx: Context, work: () -> Unit, done: (() -> Unit)? = null) {
        run(ctx, { work(); true }, done = { done?.invoke(); changed() })
    }

    /** Esegue [work] sul thread dell'archivio e aspetta (solo fuori dal thread principale, es. ricevitori con goAsync). */
    fun submit(ctx: Context, work: () -> Unit) {
        val app = ctx.applicationContext
        io.submit(Callable { runCatching { if (open(app)) work() }.onFailure { Log.e(TAG, "archivio", it) }; true }).get()
        main.post { changed() }
    }

    @Synchronized
    private fun open(ctx: Context): Boolean {
        if (NativeCore.storeIsOpen()) return true
        val key = KeyVault.dataKey(ctx)
        val err = try {
            NativeCore.storeOpen(File(ctx.noBackupFilesDir, "messaggi.store").absolutePath, key)
        } finally {
            key.fill(0)
        }
        lastError = err
        if (err != null) Log.e(TAG, "archivio non aperto: $err")
        else drainEmergency(ctx)
        return err == null
    }

    /** SMS arrivati mentre l'archivio non si apriva: si salvano ora (siamo nel thread dell'archivio). */
    private fun drainEmergency(ctx: Context) {
        if (EmergencyQueue.isEmpty(ctx)) return
        val notify = LinkedHashSet<String>()
        // stesso lock dei metodi della coda: un SMS messo in coda proprio ora non va perso
        synchronized(EmergencyQueue) {
            val taken = EmergencyQueue.take(ctx)
            val items = taken.items
            // nulla di leggibile (es. Keystore non disponibile ora): la coda resta per il prossimo tentativo
            if (items.isEmpty()) return@synchronized
            var saved = 0
            for (item in items) {
                val r = runCatching { Incoming.store(ctx, item) }.getOrNull() ?: break
                saved++
                ThreadPrefs.onIncoming(ctx, r.first)
                if (r.second) notify += r.first
            }
            // in coda resta solo ciò che non è entrato nell'archivio (riscritta in modo atomico)
            EmergencyQueue.replace(ctx, items.drop(saved), taken.unreadable)
        }
        main.post { changed() }
        // le notifiche leggono l'archivio: fuori da questo thread
        if (notify.isNotEmpty()) Thread({ notify.forEach { Notifier.showThread(ctx, it) } }, "sms-emergenza").start()
    }

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    fun changed() = listeners.forEach { it() }

    // --- decodifica dei dati che arrivano da Rust (little endian, stringhe u32 + UTF-8) ---

    private fun ByteBuffer.str(): String {
        val n = int
        val s = String(array(), arrayOffset() + position(), n, Charsets.UTF_8)
        position(position() + n)
        return s
    }

    fun decodeMessages(b: ByteArray?): List<Msg> {
        if (b == null || b.size < 4) return emptyList()
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val n = bb.int
        val out = ArrayList<Msg>(n)
        repeat(n) {
            out += Msg(
                id = bb.long, thread = bb.str(), address = bb.str(), body = bb.str(), date = bb.long,
                folder = bb.get().toInt(), read = bb.get().toInt() != 0, subId = bb.int, status = bb.int,
                attachments = List(bb.int) { Attachment(bb.str(), bb.str(), bb.str(), bb.long) },
                flags = bb.get().toInt(),
                raw = bb.str(),
            )
        }
        b.fill(0)
        return out
    }

    fun decodeThreads(b: ByteArray?): List<ThreadInfo> {
        if (b == null || b.size < 4) return emptyList()
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val n = bb.int
        val out = ArrayList<ThreadInfo>(n)
        repeat(n) {
            out += ThreadInfo(
                thread = bb.str(), address = bb.str(), snippet = bb.str(), date = bb.long,
                folder = bb.get().toInt(), unread = bb.int, count = bb.int,
            )
        }
        b.fill(0)
        return out
    }

    // --- operazioni comode (da chiamare dentro run/write) ---

    fun threads(spam: Boolean = false) = decodeThreads(NativeCore.storeThreads(spam))
    fun messages(thread: String) = decodeMessages(NativeCore.storeMessages(thread))
    fun starred() = decodeMessages(NativeCore.storeStarred())
    fun search(q: String, limit: Int = 200) = decodeMessages(NativeCore.storeSearch(q, limit))
    /** Ricerca con filtri: [thread] vuoto = tutte le conversazioni; date in millisecondi, estremi inclusi. */
    fun searchFiltered(q: String, thread: String, fromMs: Long, toMs: Long, limit: Int = 300) =
        decodeMessages(NativeCore.storeSearchFiltered(q, thread, fromMs, toMs, limit))

    /** Contenuto in chiaro di un allegato (solo in memoria). Dentro run/write. */
    fun attachment(file: String): ByteArray? = NativeCore.storeAttachment(file)

    fun insert(ctx: Context, address: String, body: String, date: Long, folder: Int, read: Boolean, subId: Int, status: Int, flags: Int = 0): Long =
        NativeCore.storeInsert(address, body, date, folder, read, subId, status, Country.code(ctx), flags)

    /** Eliminazione automatica dei messaggi vecchi, se attiva. */
    fun applyRetention(ctx: Context) {
        val days = Prefs(ctx).retentionDays
        val trashDays = Prefs(ctx).trashDays
        if (days <= 0 && trashDays <= 0) return
        write(ctx, {
            if (days > 0) NativeCore.storeDeleteOlderThan(System.currentTimeMillis() - days * 86_400_000L)
            Trash.autoEmpty(ctx)
        })
    }
}
