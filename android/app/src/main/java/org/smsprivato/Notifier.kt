package org.smsprivato

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.os.PersistableBundle
import android.widget.Toast

/**
 * Notifiche dei messaggi: una per conversazione, con risposta diretta, "Segna come letto" e
 * "Copia codice" per i codici di verifica. Sulla schermata di blocco, se scelto, solo "Nuovo messaggio".
 */
object Notifier {
    const val CH_MESSAGES = "messages"
    const val CH_FAILED = "failed"
    const val CH_INFO = "info"
    private const val KEY_REPLY = "reply"
    private const val ID_FAILED = 2
    private const val ID_INFO = 3

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CH_MESSAGES, tr("Messaggi"), NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
        nm.createNotificationChannel(NotificationChannel(CH_FAILED, tr("Messaggi non inviati"), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(
            NotificationChannel(CH_INFO, tr("Avvisi dell'app"), NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) },
        )
    }

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    /** Canale con suono e vibrazione propri di una chat (si regola nelle impostazioni di sistema). */
    fun chatChannelId(thread: String) = "chat_" + ThreadPrefs.hash(thread)

    /** Crea (se manca) il canale della chat, con le stesse regole del canale dei messaggi. */
    fun ensureChatChannel(ctx: Context, thread: String, name: String): String {
        val id = chatChannelId(thread)
        val nm = nm(ctx) ?: return id
        if (nm.getNotificationChannel(id) == null) {
            val base = nm.getNotificationChannel(CH_MESSAGES)
            nm.createNotificationChannel(
                NotificationChannel(id, tr("Messaggi da {0}", name), NotificationManager.IMPORTANCE_HIGH).apply {
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    if (base != null) {
                        setSound(base.sound, base.audioAttributes)
                        enableVibration(base.shouldVibrate())
                        base.vibrationPattern?.let { vibrationPattern = it }
                    }
                },
            )
        }
        return id
    }

    /** Torna al suono comune dei messaggi. */
    fun removeChatChannel(ctx: Context, thread: String) {
        runCatching { nm(ctx)?.deleteNotificationChannel(chatChannelId(thread)) }
    }

    /** Canali delle chat nascoste rimasti (nascoste con la 0.6.0 o da un backup): mostrano il nome del contatto. */
    fun removeHiddenChannels(ctx: Context) {
        ThreadPrefs.hiddenHashes(ctx).forEach { h -> runCatching { nm(ctx)?.deleteNotificationChannel("chat_$h") } }
    }

    fun notificationId(thread: String) = 1000 + (thread.hashCode() and 0x3FFFFFFF)

    private fun openThread(ctx: Context, thread: String, address: String): PendingIntent {
        val i = Intent(ctx, ConversationActivity::class.java)
            .putExtra(ConversationActivity.EXTRA_THREAD, thread)
            .putExtra(ConversationActivity.EXTRA_ADDRESS, address)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .setData(android.net.Uri.parse("smsprivato://thread/" + android.net.Uri.encode(thread)))
        return PendingIntent.getActivity(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun action(ctx: Context, action: String, thread: String, address: String, extra: String? = null, mutable: Boolean = false, subId: Int = -1): PendingIntent {
        val i = Intent(ctx, NotificationActionReceiver::class.java).setAction(action)
            .putExtra("thread", thread).putExtra("address", address).putExtra("extra", extra).putExtra("sub", subId)
            .setData(android.net.Uri.parse("smsprivato://$action/" + android.net.Uri.encode(thread)))
        val flags = if (mutable) PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        else PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getBroadcast(ctx, 0, i, flags)
    }

    /** (Ri)costruisce la notifica di una conversazione con i messaggi non letti. Fuori dal thread principale. */
    fun showThread(ctx: Context, thread: String) {
        val p = Prefs(ctx)
        if (!p.notify) return
        // notifiche disattivate per questa conversazione (dai dettagli della chat)
        if (ThreadPrefs.mutedUntil(ctx, thread) != 0L) return
        var unread: List<Msg> = emptyList()
        MsgStore.submit(ctx) { unread = MsgStore.messages(thread).filter { it.folder == Folder.INBOX && !it.read && !it.e2eReplay } }
        if (unread.isEmpty()) { cancel(ctx, thread); return }
        val last = unread.last()
        // chat nascosta: nessun nome, nessun testo, nessuna risposta; il tocco apre l'elenco (che chiede lo sblocco)
        if (ThreadPrefs.isHidden(ctx, thread)) { showHidden(ctx, thread, unread.size, last.date); return }
        val contact = Contacts.lookup(ctx, last.address)
        val name = contact?.first?.takeIf { it.isNotBlank() } ?: last.address
        val channel = if (ThreadPrefs.hasOwnSound(ctx, thread)) ensureChatChannel(ctx, thread, name) else CH_MESSAGES
        val sender = Person.Builder().setName(name).setKey(thread)
            .setIcon(Icon.createWithBitmap(avatar(ctx, name, thread, contact?.second))).build()
        val me = Person.Builder().setName(tr("Tu")).build()
        val style = Notification.MessagingStyle(me)
        // SMS cifrati end-to-end: senza l'opzione apposita la notifica non mostra il testo decifrato
        fun shown(m: Msg) = p.notifyPreview && (!m.e2e || p.notifyPreviewE2e)
        unread.takeLast(6).forEach { m ->
            style.addMessage(
                when { shown(m) -> m.preview; m.e2e || m.e2eLocked -> tr("Messaggio cifrato"); else -> tr("Nuovo messaggio") },
                m.date, sender,
            )
        }
        val otp = if (!last.e2e || shown(last)) NativeCore.otpCode(last.body) else null
        val publicVersion = Notification.Builder(ctx, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_message)
            .setContentTitle(tr("SMS Privato"))
            .setContentText(if (unread.size == 1) tr("Nuovo messaggio") else tr("{0} nuovi messaggi", unread.size))
            .build()
        // gruppo: la risposta va a tutti (MMS) e non solo a chi ha scritto; parte dalla SIM della chat
        val group = thread.contains(',')
        val reply = if (group && !p.mmsEnabled) null else Notification.Action.Builder(
            Icon.createWithResource(ctx, R.drawable.ic_send), tr("Rispondi"),
            action(ctx, NotificationActionReceiver.REPLY, thread, if (group) thread else last.address, mutable = true, subId = last.subId),
        ).addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel(tr("Scrivi un messaggio"))
            // risposte rapide come pulsanti sotto il campo
            .setChoices(p.quickReplyList.take(5).map<String, CharSequence> { it }.toTypedArray()).build())
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(false)
            .build()
        val markRead = Notification.Action.Builder(
            Icon.createWithResource(ctx, R.drawable.ic_check), tr("Segna come letto"),
            action(ctx, NotificationActionReceiver.MARK_READ, thread, last.address),
        ).setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ).build()
        val b = Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_message)
            .setStyle(style)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(openThread(ctx, thread, last.address))
            .setDeleteIntent(action(ctx, NotificationActionReceiver.DISMISS, thread, last.address))
            .setAutoCancel(true)
            .setWhen(last.date)
            .setShowWhen(true)
            .setNumber(unread.size)
            .setVisibility(if (p.discreetLock) Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_PUBLIC)
            .setPublicVersion(publicVersion)
        if (reply != null) b.addAction(reply)
        if (otp != null) {
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, R.drawable.ic_copy), tr("Copia {0}", otp),
                    action(ctx, NotificationActionReceiver.COPY, thread, last.address, otp),
                ).build(),
            )
        }
        b.addAction(markRead)
        runCatching { nm(ctx)?.notify(notificationId(thread), b.build()) }
    }

    private fun showHidden(ctx: Context, thread: String, count: Int, date: Long) {
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(ctx, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_message)
            .setContentTitle(tr("SMS Privato"))
            .setContentText(if (count == 1) tr("Nuovo messaggio") else tr("{0} nuovi messaggi", count))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setWhen(date)
            .setShowWhen(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        runCatching { nm(ctx)?.notify(notificationId(thread), n) }
    }

    fun cancel(ctx: Context, thread: String) {
        runCatching { nm(ctx)?.cancel(notificationId(thread)) }
    }

    fun sendFailed(ctx: Context, address: String?) {
        // chat nascosta: la notifica non dice a chi era il messaggio
        val name = address?.takeUnless { ThreadPrefs.isHidden(ctx, NativeCore.threadKey(it, Country.code(ctx))) }
            ?.substringBefore(',')?.let { Contacts.nameFor(ctx, it) ?: it }
        val n = Notification.Builder(ctx, CH_FAILED)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle(tr("Messaggio non inviato"))
            .setContentText(if (name != null) tr("A {0}. Tocca per riprovare", name) else tr("Tocca per riprovare"))
            .setContentIntent(
                PendingIntent.getActivity(
                    ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .build()
        runCatching { nm(ctx)?.notify(ID_FAILED, n) }
    }

    fun info(ctx: Context, title: String, text: String) {
        val n = Notification.Builder(ctx, CH_INFO)
            .setSmallIcon(R.drawable.ic_info)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        runCatching { nm(ctx)?.notify(ID_INFO, n) }
    }

    fun storeError(ctx: Context, queued: Boolean) = info(
        ctx, if (queued) tr("Nuovo messaggio in attesa") else tr("Messaggio non salvato"),
        if (queued) tr("L'archivio cifrato non si è aperto: il messaggio è al sicuro e comparirà appena l'archivio sarà disponibile.")
        else tr("L'archivio cifrato non si è aperto. Apri l'app per i dettagli."),
    )

    /** Avatar per la notifica: foto della rubrica o iniziale colorata. */
    private fun avatar(ctx: Context, name: String, key: String, photo: String?): Bitmap {
        val size = ctx.resources.getDimensionPixelSize(android.R.dimen.notification_large_icon_width).coerceAtLeast(96)
        photo?.let { Avatars.get(ctx, it, size) }?.let { return it }
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        LetterTile(name.takeIf { n -> n.any { it.isLetter() } }, key).apply { setBounds(0, 0, size, size) }.draw(Canvas(bmp))
        return bmp
    }
}

/** Azioni delle notifiche: rispondi, segna come letto, copia codice. Non esportato. */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val thread = intent.getStringExtra("thread") ?: return
        val address = intent.getStringExtra("address") ?: return
        when (intent.action) {
            COPY -> {
                val code = intent.getStringExtra("extra") ?: return
                val clip = ClipData.newPlainText(tr("Codice"), code)
                // Android 13+: il codice non compare nell'anteprima degli appunti
                clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
                ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
                if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, tr("Codice copiato"), Toast.LENGTH_SHORT).show()
                return
            }
        }
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("reply")?.toString()
        val action = intent.action
        val pending = goAsync()
        Thread({
            try {
                when (action) {
                    REPLY -> if (!text.isNullOrBlank()) {
                        val app = ctx.applicationContext
                        val sub = intent.getIntExtra("sub", -1)
                        if (address.contains(',')) Mms.send(app, address, listOf(MmsPart.text(text)), sub)
                        else SmsSender.send(app, address, text, sub)
                        MsgStore.submit(ctx) { NativeCore.storeMarkThreadRead(thread) }
                        Notifier.cancel(ctx, thread)
                    }
                    MARK_READ -> {
                        MsgStore.submit(ctx) { NativeCore.storeMarkThreadRead(thread) }
                        Notifier.cancel(ctx, thread)
                    }
                    DISMISS -> Unit
                }
            } finally {
                pending.finish()
            }
        }, "notif-action").start()
    }

    companion object {
        const val REPLY = "org.smsprivato.REPLY"
        const val MARK_READ = "org.smsprivato.MARK_READ"
        const val COPY = "org.smsprivato.COPY"
        const val DISMISS = "org.smsprivato.DISMISS"
    }
}
