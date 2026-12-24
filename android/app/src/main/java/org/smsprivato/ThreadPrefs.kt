package org.smsprivato

import android.content.Context
import java.security.MessageDigest

/**
 * Impostazioni per conversazione (archiviata, fissata in alto, notifiche disattivate). I numeri restano solo
 * nell'archivio cifrato: qui si salva un'impronta SHA-256 della conversazione, non il numero.
 */
object ThreadPrefs {
    private const val ARCHIVED = "archived_threads"
    private const val MUTED = "muted_threads"
    private const val PINNED = "pinned_threads"
    private const val HIDDEN = "hidden_threads"
    private const val SOUND = "sound_threads"
    const val FOREVER = Long.MAX_VALUE

    private fun p(ctx: Context) = ctx.getSharedPreferences("threads", Context.MODE_PRIVATE)

    /** Impronta della conversazione (anche per gli id dei canali di notifica e delle scorciatoie). */
    fun hash(thread: String): String =
        MessageDigest.getInstance("SHA-256").digest(("smsprivato:" + thread).toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }

    fun isArchived(ctx: Context, thread: String) = hash(thread) in p(ctx).getStringSet(ARCHIVED, emptySet()).orEmpty()

    fun setArchived(ctx: Context, thread: String, archived: Boolean) {
        val h = hash(thread)
        val set = p(ctx).getStringSet(ARCHIVED, emptySet()).orEmpty().toMutableSet()
        if (if (archived) set.add(h) else set.remove(h)) p(ctx).edit().putStringSet(ARCHIVED, set).apply()
    }

    fun isPinned(ctx: Context, thread: String) = hash(thread) in p(ctx).getStringSet(PINNED, emptySet()).orEmpty()

    fun setPinned(ctx: Context, thread: String, pinned: Boolean) {
        val h = hash(thread)
        val set = p(ctx).getStringSet(PINNED, emptySet()).orEmpty().toMutableSet()
        if (if (pinned) set.add(h) else set.remove(h)) p(ctx).edit().putStringSet(PINNED, set).apply()
    }

    private fun inSet(ctx: Context, key: String, thread: String) = hash(thread) in p(ctx).getStringSet(key, emptySet()).orEmpty()

    private fun setIn(ctx: Context, key: String, thread: String, on: Boolean) {
        val h = hash(thread)
        val set = p(ctx).getStringSet(key, emptySet()).orEmpty().toMutableSet()
        if (if (on) set.add(h) else set.remove(h)) p(ctx).edit().putStringSet(key, set).apply()
    }

    /** Chat nascoste: fuori da elenco, ricerca e scorciatoie; si vedono solo dopo lo sblocco. */
    fun isHidden(ctx: Context, thread: String) = inSet(ctx, HIDDEN, thread)
    fun setHidden(ctx: Context, thread: String, hidden: Boolean) {
        setIn(ctx, HIDDEN, thread, hidden)
        // il canale con il suono proprio porta il nome del contatto nelle impostazioni di Android: via finché è
        // nascosta. Tornando visibile si ricrea al primo messaggio, con il suono scelto (lo ricorda Android)
        if (hidden) Notifier.removeChatChannel(ctx, thread)
    }
    /** Impronte ([hash]) delle chat nascoste. */
    fun hiddenHashes(ctx: Context): Set<String> = p(ctx).getStringSet(HIDDEN, emptySet()).orEmpty()
    fun hasHidden(ctx: Context) = p(ctx).getStringSet(HIDDEN, emptySet()).orEmpty().isNotEmpty()

    /** Suono e vibrazione propri (canale di notifica della chat). */
    fun hasOwnSound(ctx: Context, thread: String) = inSet(ctx, SOUND, thread)
    fun setOwnSound(ctx: Context, thread: String, on: Boolean) = setIn(ctx, SOUND, thread, on)

    /** Fino a quando (ms) le notifiche sono disattivate; 0 = attive. */
    fun mutedUntil(ctx: Context, thread: String): Long {
        val h = hash(thread) + ":"
        val until = p(ctx).getStringSet(MUTED, emptySet()).orEmpty().firstOrNull { it.startsWith(h) }
            ?.substringAfter(':')?.toLongOrNull() ?: return 0
        return if (until > System.currentTimeMillis()) until else 0
    }

    fun setMuted(ctx: Context, thread: String, until: Long) {
        val h = hash(thread) + ":"
        val now = System.currentTimeMillis()
        // via anche le scadute
        val set = p(ctx).getStringSet(MUTED, emptySet()).orEmpty()
            .filter { !it.startsWith(h) && (it.substringAfter(':').toLongOrNull() ?: 0) > now }.toMutableSet()
        if (until > now) set += h + until
        p(ctx).edit().putStringSet(MUTED, set).apply()
    }

    /** Un nuovo messaggio riporta la conversazione fuori dall'archivio, come nelle altre app. */
    fun onIncoming(ctx: Context, thread: String) = setArchived(ctx, thread, false)
}
