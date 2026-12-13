package org.smsprivato

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon

/**
 * Scorciatoie dell'icona (tieni premuta l'icona dell'app): "Avvia chat" e le chat fissate in alto,
 * mai quelle nascoste. Si aggiornano solo quando l'elenco cambia.
 */
object Shortcuts {
    private const val MAX = 4
    private var lastKey: String? = null

    /** [pinned]: conversazioni fissate, nell'ordine dell'elenco. Sul thread principale. */
    fun update(ctx: Context, pinned: List<ThreadItem>) {
        val sm = ctx.getSystemService(ShortcutManager::class.java) ?: return
        val list = pinned.filter { !ThreadPrefs.isHidden(ctx, it.info.thread) }.take(MAX - 1)
        val key = list.joinToString("|") { it.info.thread + "=" + (it.name ?: it.info.address) + "=" + (it.photo ?: "") }
        if (key == lastKey) return
        lastKey = key
        val shortcuts = ArrayList<ShortcutInfo>()
        shortcuts += ShortcutInfo.Builder(ctx, "new_chat")
            .setShortLabel(tr("Avvia chat"))
            .setIcon(Icon.createWithResource(ctx, R.drawable.ic_message))
            .setIntent(Intent(ctx, NewMessageActivity::class.java).setAction(Intent.ACTION_VIEW))
            .setRank(0)
            .build()
        list.forEachIndexed { i, item ->
            val name = item.name ?: item.info.address
            val intent = Intent(ctx, ConversationActivity::class.java).setAction(Intent.ACTION_VIEW)
                .putExtra(ConversationActivity.EXTRA_THREAD, item.info.thread)
                .putExtra(ConversationActivity.EXTRA_ADDRESS, item.info.address)
            shortcuts += ShortcutInfo.Builder(ctx, "t_" + ThreadPrefs.hash(item.info.thread))
                .setShortLabel(name.take(24))
                .setLongLabel(name)
                .setIcon(Icon.createWithBitmap(avatar(ctx, item)))
                .setIntent(intent)
                .setRank(i + 1)
                .build()
        }
        runCatching { sm.dynamicShortcuts = shortcuts }
    }

    /** Toglie la scorciatoia di una chat (nascosta o eliminata). */
    fun remove(ctx: Context, thread: String) {
        lastKey = null
        runCatching { ctx.getSystemService(ShortcutManager::class.java)?.removeDynamicShortcuts(listOf("t_" + ThreadPrefs.hash(thread))) }
    }

    private fun avatar(ctx: Context, item: ThreadItem): Bitmap {
        val size = ctx.dp(96)
        item.photo?.let { Avatars.get(ctx, it, size) }?.let { return it }
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        LetterTile(item.name, item.info.thread).apply { setBounds(0, 0, size, size) }.draw(Canvas(bmp))
        return bmp
    }
}
