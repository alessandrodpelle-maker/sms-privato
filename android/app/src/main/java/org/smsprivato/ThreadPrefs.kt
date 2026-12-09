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
    const val FOREVER = Long.MAX_VALUE

    private fun p(ctx: Context) = ctx.getSharedPreferences("threads", Context.MODE_PRIVATE)

    private fun hash(thread: String): String =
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
