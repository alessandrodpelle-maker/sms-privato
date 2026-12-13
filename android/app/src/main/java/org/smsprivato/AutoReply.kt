package org.smsprivato

import android.content.Context

/**
 * Risposta automatica (es. mentre si guida). Parte solo verso i contatti in rubrica, mai verso
 * gruppi, mittenti con nome o spam, e al massimo una volta ogni [Prefs.autoReplyGapH] ore per persona:
 * così due risponditori automatici non si rimbalzano messaggi all'infinito.
 */
object AutoReply {
    private fun state(ctx: Context) = ctx.getSharedPreferences("auto_reply", Context.MODE_PRIVATE)

    /** Attiva adesso (e spenta da sola se il tempo scelto è passato). */
    fun active(ctx: Context): Boolean {
        val p = Prefs(ctx)
        if (!p.autoReply) return false
        val until = p.autoReplyUntil
        if (until > 0 && System.currentTimeMillis() >= until) { p.autoReply = false; return false }
        return true
    }

    /** Accende (per [hours] ore, 0 = finché non si spegne) e azzera i destinatari già serviti. */
    fun enable(ctx: Context, on: Boolean, hours: Int) {
        val p = Prefs(ctx)
        p.autoReply = on
        p.autoReplyUntil = if (on && hours > 0) System.currentTimeMillis() + hours * 3_600_000L else 0L
        state(ctx).edit().clear().apply()
    }

    /** Dopo un SMS in arrivo già salvato. Fuori dal thread principale. */
    fun onIncoming(ctx: Context, address: String, thread: String, subId: Int, spam: Boolean) {
        if (spam || !active(ctx)) return
        if (address.contains(',') || address.any { it.isLetter() } || !Contacts.inContacts(ctx, address)) return
        val text = Prefs(ctx).autoReplyText.trim()
        if (text.isEmpty()) return
        val key = ThreadPrefs.hash(thread)
        val now = System.currentTimeMillis()
        val last = state(ctx).getLong(key, 0L)
        if (now - last < Prefs(ctx).autoReplyGapH * 3_600_000L && last <= now) return
        state(ctx).edit().putLong(key, now).apply()
        SmsSender.send(ctx, address, text, subId)
    }
}
