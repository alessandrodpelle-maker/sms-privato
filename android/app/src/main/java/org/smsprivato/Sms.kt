package org.smsprivato

import android.app.Activity
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import android.util.Log

private const val TAG = "SmsPrivato"

/**
 * SMS in arrivo (solo per l'app SMS predefinita). I numeri bloccati nel telefono li scarta già
 * Android prima di arrivare qui; il filtro spam decide se il messaggio va nello Spam, senza notifica.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull()?.filterNotNull()
        if (parts.isNullOrEmpty()) return
        val address = parts[0].displayOriginatingAddress ?: parts[0].originatingAddress ?: ""
        val body = parts.joinToString("") { it.displayMessageBody ?: it.messageBody ?: "" }
        val subId = intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, -1)
        val pending = goAsync()
        Thread({
            try {
                Incoming.handle(ctx.applicationContext, address, body, System.currentTimeMillis(), subId)
            } catch (e: Exception) {
                Log.e(TAG, "messaggio in arrivo non salvato", e)
            } finally {
                pending.finish()
            }
        }, "sms-in").start()
    }
}

object Incoming {
    fun handle(ctx: Context, address: String, body: String, date: Long, subId: Int) {
        val spam = isSpam(ctx, address, body)
        val item = EmergencyQueue.Item(address, body, date, subId, spam)
        var saved: Pair<String, Boolean>? = null
        MsgStore.submit(ctx) { saved = store(ctx, item) }
        val (thread, notify) = saved ?: run {
            // archivio non disponibile: il messaggio va nella coda di emergenza cifrata e si avvisa
            val queued = EmergencyQueue.add(ctx, item)
            Notifier.storeError(ctx, queued)
            return
        }
        ThreadPrefs.onIncoming(ctx, thread)
        if (notify) Notifier.showThread(ctx, thread)
        runCatching { AutoReply.onIncoming(ctx, address, thread, subId, spam || !notify) }
            .onFailure { Log.e(TAG, "risposta automatica non inviata", it) }
    }

    /**
     * Salva un SMS in arrivo nell'archivio (dentro il thread dell'archivio). Restituisce la conversazione
     * e se va notificato, oppure null se il salvataggio non è riuscito.
     */
    fun store(ctx: Context, item: EmergencyQueue.Item): Pair<String, Boolean>? {
        val thread = NativeCore.threadKey(item.address, Country.code(ctx))
        // SMS cifrato end-to-end: si salva il testo in chiaro (l'archivio è comunque cifrato)
        val (text, flags) = E2e.incoming(thread, item.body)
        // un SMS cifrato ripetuto (replay) si conserva come prova ma senza notifica né "non letto"
        val replay = flags == E2e.FLAG_REPLAY
        val id = MsgStore.insert(
            ctx, item.address, text, item.date, if (item.spam) Folder.SPAM else Folder.INBOX, replay, item.subId, Status.NONE, flags,
        )
        if (id < 0) return null
        if (flags == E2e.FLAG_OK) NativeCore.storeSetRaw(id, item.body)
        return thread to (!item.spam && !replay)
    }

    /** Regole del filtro spam (in Rust). I contatti passano sempre se l'opzione è attiva. */
    /** Mittente (numero o nome) e, se c'è, testo: parole dell'elenco e link truffa. */
    fun isSpam(ctx: Context, address: String, body: String? = null): Boolean {
        val p = Prefs(ctx)
        if (!p.spamEnabled) return false
        val known = Contacts.inContacts(ctx, address)
        if (known && p.neverBlockContacts) return false
        if (NativeCore.spamVerdict(
                address, known, p.blockUnknown, p.blockForeign, p.blockTelemarketing,
                Country.code(ctx), p.spamList, p.spamAllow,
            ) != 0
        ) return true
        // il testo di un SMS cifrato end-to-end non dice nulla; i contatti non passano dal controllo del testo
        if (body == null || known || E2e.looksEncrypted(body)) return false
        if (p.spamWords.isBlank() && !p.spamSuspicious) return false
        return NativeCore.spamText(body, p.spamWords, p.spamSuspicious) != 0
    }
}

/** "Rispondi con un messaggio" dalla chiamata in arrivo (telefono o Dialer Privato). */
class RespondService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val number = intent?.data?.schemeSpecificPart?.substringBefore('?')
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT)
        if (intent?.action == "android.intent.action.RESPOND_VIA_MESSAGE" && !number.isNullOrBlank() && !text.isNullOrBlank()) {
            Thread({
                runCatching { SmsSender.send(applicationContext, number, text, -1) }
                stopSelf(startId)
            }, "sms-respond").start()
        } else stopSelf(startId)
        return START_NOT_STICKY
    }
}

/** Invio: il messaggio si salva subito ("In invio") e si aggiorna con l'esito della rete. */
object SmsSender {
    const val ACTION_SENT = "org.smsprivato.SENT"
    const val ACTION_DELIVERED = "org.smsprivato.DELIVERED"

    /** Da chiamare fuori dal thread principale. Restituisce l'id del messaggio o -1. */
    fun send(ctx: Context, address: String, body: String, subId: Int): Long {
        var id = -1L
        var flags = 0
        val thread = NativeCore.threadKey(address, Country.code(ctx))
        MsgStore.submit(ctx) {
            flags = if (E2e.sendEncrypted(thread)) E2e.FLAG_OK else 0
            id = MsgStore.insert(ctx, address, body, System.currentTimeMillis(), Folder.OUTBOX, true, subId, Status.PENDING, flags)
        }
        if (id < 0) return -1
        transmit(ctx, id, address, body, subId, thread, flags != 0)
        return id
    }

    /** Nuovo tentativo per un messaggio non inviato. */
    fun retry(ctx: Context, m: Msg) {
        MsgStore.submit(ctx) { NativeCore.storeSetStatus(m.id, Folder.OUTBOX, Status.PENDING) }
        transmit(ctx, m.id, m.address, m.body, m.subId, m.thread, m.e2e)
    }

    /**
     * La cifratura si decide qui, al momento dell'invio vero (anche per i nuovi tentativi e gli invii
     * pianificati): un messaggio nato cifrato ([wasE2e]) parte solo cifrato; uno nato in chiaro parte
     * cifrato se nel frattempo la chat ha una chiave con l'invio cifrato attivo. Nonce nuovo a ogni tentativo.
     */
    private fun transmit(ctx: Context, id: Long, address: String, plain: String, subId: Int, thread: String, wasE2e: Boolean) {
        try {
            var enc: String? = null
            var encrypt = wasE2e
            MsgStore.submit(ctx) {
                if (!encrypt && !address.contains(',')) encrypt = E2e.sendEncrypted(thread)
                if (encrypt) {
                    enc = NativeCore.e2eEncrypt(thread, plain)?.also {
                        if (!wasE2e) NativeCore.storeSetBody(id, plain, E2e.FLAG_OK)
                        NativeCore.storeSetRaw(id, it)
                    }
                }
            }
            // chiave rimossa nel frattempo: meglio non inviare che inviare in chiaro
            if (encrypt && enc == null) throw IllegalStateException("chiave end-to-end non disponibile")
            val body = enc ?: plain
            val sm = Mms.manager(ctx, subId)
            val parts = sm.divideMessage(body)
            val reports = Prefs(ctx).deliveryReports
            val sent = ArrayList<PendingIntent>(parts.size)
            val delivered = if (reports) ArrayList<PendingIntent>(parts.size) else null
            parts.indices.forEach { i ->
                sent += pending(ctx, ACTION_SENT, id, i, parts.size)
                delivered?.add(pending(ctx, ACTION_DELIVERED, id, i, parts.size))
            }
            if (parts.size <= 1) sm.sendTextMessage(address, null, body, sent.firstOrNull(), delivered?.firstOrNull())
            else sm.sendMultipartTextMessage(address, null, parts, sent, delivered)
        } catch (e: Exception) {
            Log.e(TAG, "invio non riuscito", e)
            MsgStore.submit(ctx) { NativeCore.storeSetStatus(id, Folder.FAILED, Status.FAILED) }
            Notifier.sendFailed(ctx, address)
        }
    }

    private fun pending(ctx: Context, action: String, id: Long, part: Int, total: Int): PendingIntent {
        val i = Intent(ctx, SentReceiver::class.java).setAction(action)
            .putExtra("id", id).putExtra("part", part).putExtra("total", total)
            // dati univoci: ogni parte ha il suo PendingIntent
            .setData(android.net.Uri.parse("smsprivato://$action/$id/$part"))
        return PendingIntent.getBroadcast(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
    }
}

/** Esito dell'invio e conferme di consegna (non esportato: lo chiama solo il sistema tramite i nostri PendingIntent). */
class SentReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra("id", -1)
        if (id < 0) return
        val part = intent.getIntExtra("part", 0)
        val total = intent.getIntExtra("total", 1)
        val ok = resultCode == Activity.RESULT_OK
        val action = intent.action
        val pdu = intent.getByteArrayExtra("pdu")
        val format = intent.getStringExtra("format")
        val pending = goAsync()
        Thread({
            try {
                when (action) {
                    SmsSender.ACTION_SENT -> {
                        if (!ok) {
                            MsgStore.submit(ctx) { NativeCore.storeSetStatus(id, Folder.FAILED, Status.FAILED) }
                            Notifier.sendFailed(ctx, null)
                        } else if (part == total - 1) {
                            val status = if (Prefs(ctx).deliveryReports) Status.PENDING else Status.NONE
                            MsgStore.submit(ctx) { NativeCore.storeSetStatus(id, Folder.SENT, status) }
                        }
                    }
                    SmsSender.ACTION_DELIVERED -> if (part == total - 1) {
                        val st = runCatching { SmsMessage.createFromPdu(pdu, format).status }.getOrDefault(0)
                        // 0x00-0x1F consegnato, 0x20-0x3F in attesa, oltre: fallito (3GPP TS 23.040)
                        val status = when {
                            st < 0x20 -> Status.COMPLETE
                            st < 0x40 -> Status.PENDING
                            else -> Status.FAILED
                        }
                        MsgStore.submit(ctx) { NativeCore.storeSetStatus(id, Folder.SENT, status) }
                    }
                }
            } finally {
                pending.finish()
            }
        }, "sms-status").start()
    }
}
