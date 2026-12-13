package org.smsprivato

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Invio pianificato. I messaggi pianificati stanno nell'archivio cifrato (cartella "In coda"),
 * con la data dell'invio; c'è sempre una sola sveglia di sistema, per il più vicino.
 */
object Scheduler {
    private const val TAG = "SmsPrivato"
    const val ACTION_FIRE = "org.smsprivato.SCHEDULED_SEND"

    fun queued(): List<Msg> = MsgStore.decodeMessages(NativeCore.storeQueued())

    /** Salva un messaggio pianificato (testo e, per gli MMS, allegati). Fuori dal thread principale. */
    fun schedule(ctx: Context, address: String, text: String, media: List<MmsPart>, at: Long, subId: Int): Long {
        var id = -1L
        MsgStore.submit(ctx) {
            id = if (media.isNotEmpty() || address.contains(',')) {
                val parts = media + listOfNotNull(text.takeIf { it.isNotBlank() }?.let { MmsPart.text(it) })
                NativeCore.storeInsertMms(address, MmsPart.encode(parts), at, Folder.QUEUED, subId, Status.PENDING, Country.code(ctx))
            } else {
                val flags = if (E2e.sendEncrypted(NativeCore.threadKey(address, Country.code(ctx)))) E2e.FLAG_OK else 0
                MsgStore.insert(ctx, address, text, at, Folder.QUEUED, true, subId, Status.PENDING, flags)
            }
        }
        rearm(ctx)
        return id
    }

    fun reschedule(ctx: Context, id: Long, at: Long) {
        MsgStore.submit(ctx) { NativeCore.storeSetDate(id, at) }
        rearm(ctx)
    }

    /** Sveglia per il prossimo messaggio pianificato (o nessuna). */
    fun rearm(ctx: Context) {
        var next: Long? = null
        MsgStore.submit(ctx) { next = queued().firstOrNull()?.date }
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, ScheduledReceiver::class.java).setAction(ACTION_FIRE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val at = next ?: run { am.cancel(pi); return }
        try {
            if (canExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            // senza il permesso per le sveglie precise Android può ritardare di qualche minuto
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    fun canExact(ctx: Context): Boolean =
        android.os.Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

    /**
     * Invia i messaggi arrivati all'orario (margine di 2 secondi: la sveglia esatta non scatta in
     * anticipo). Margine piccolo perché gli SMS delle liste broadcast sono distanziati di pochi
     * secondi e devono partire uno alla volta, ognuno con la sua sveglia.
     */
    fun sendDue(ctx: Context) {
        var due: List<Msg> = emptyList()
        MsgStore.submit(ctx) { due = queued().filter { it.date <= System.currentTimeMillis() + 2_000 } }
        for (m in due) sendNow(ctx, m)
        rearm(ctx)
    }

    /**
     * Invia subito un messaggio pianificato. Fuori dal thread principale. Il messaggio si "prende" nel
     * thread dell'archivio: se è già partito (sveglia e "Annulla invio" insieme) o è stato eliminato,
     * non succede nulla. Si invia la versione salvata, anche se modificata dopo.
     */
    fun sendNow(ctx: Context, m: Msg) = sendNow(ctx, m.id)

    fun sendNow(ctx: Context, id: Long) {
        try {
            var claimed: Msg? = null
            MsgStore.submit(ctx) {
                claimed = queued().firstOrNull { it.id == id }?.also {
                    // la data diventa quella dell'invio reale; "In invio" subito, così nessun altro lo riprende
                    NativeCore.storeSetDate(it.id, System.currentTimeMillis())
                    NativeCore.storeSetStatus(it.id, Folder.OUTBOX, Status.PENDING)
                }
            }
            val msg = claimed ?: return
            if (!App.isDefaultSmsApp(ctx)) {
                MsgStore.submit(ctx) { NativeCore.storeSetStatus(msg.id, Folder.FAILED, Status.FAILED) }
                Notifier.sendFailed(ctx, msg.address)
                return
            }
            if (msg.isMms) Mms.retry(ctx, msg) else SmsSender.retry(ctx, msg)
        } catch (e: Exception) {
            Log.e(TAG, "invio pianificato non riuscito", e)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post { MsgStore.changed() }
    }
}

/** Sveglia dell'invio pianificato. Non esportato: la manda solo AlarmManager per conto dell'app. */
class ScheduledReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Scheduler.ACTION_FIRE) return
        val app = ctx.applicationContext
        val pending = goAsync()
        Thread({
            try {
                Scheduler.sendDue(app)
            } finally {
                pending.finish()
            }
        }, "sms-scheduled").start()
    }
}

/**
 * Riavvio del telefono o aggiornamento dell'app: le sveglie non sopravvivono, si riarma quella del
 * prossimo invio (se è già passata scatta subito e l'invio lo fa [ScheduledReceiver]).
 * Esportato solo per ricevere azioni protette, che le altre app non possono inviare.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = ctx.applicationContext
        val pending = goAsync()
        Thread({
            try {
                Scheduler.rearm(app)
            } finally {
                pending.finish()
            }
        }, "sms-boot").start()
    }
}
