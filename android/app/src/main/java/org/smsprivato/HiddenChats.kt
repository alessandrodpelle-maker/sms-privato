package org.smsprivato

import android.app.KeyguardManager
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Sblocco delle chat nascoste: vale finché l'app resta in primo piano. Serve da qualunque parte si apra
 * una chat nascosta (elenco, "Nuovo messaggio", link sms:, liste) e quando si torna all'app.
 */
object HiddenChats {
    private const val TAG = "hidden_chat_overlay"
    /** AppLock.backgroundCount al momento dello sblocco. */
    @Volatile private var openedAt = -1

    val open get() = openedAt == AppLock.backgroundCount && !AppLock.isAway()
    fun markOpen() { AppLock.notAway(); openedAt = AppLock.backgroundCount }

    private fun secure(ctx: Context) = ctx.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    /**
     * true se [thread] è nascosta e in questo momento non si può mostrare. Senza blocco schermo non c'è nulla
     * da chiedere (lo si dice aprendo ⋮ › Chat nascoste).
     */
    fun isLocked(ctx: Context, thread: String) = ThreadPrefs.isHidden(ctx, thread) && !open && secure(ctx)

    /**
     * Copre la schermata se la sua chat ([BaseActivity.chatThread]) è nascosta e non sbloccata, e chiede lo
     * sblocco del telefono. Con "Indietro" si esce senza vedere nulla.
     */
    fun check(a: BaseActivity) {
        val decor = a.window.decorView as ViewGroup
        val shown = decor.findViewWithTag<View>(TAG)
        val thread = a.chatThread
        if (thread == null || !isLocked(a, thread)) { shown?.let { decor.removeView(it) }; return }
        if (shown != null) return
        val ask = {
            Security.requireUnlock(a, tr("Chat nascoste")) {
                markOpen()
                check(a)
                a.onChatUnlocked()
            }
            Unit
        }
        val pal = a.pal
        val button = a.text(tr("Sblocca"), 16f, pal.onPrimary, medium = true, gravity = Gravity.CENTER).apply {
            background = ripple(pal.ripple, roundRect(pal.primary, a.dpf(24f)))
            setPadding(a.dp(24), a.dp(12), a.dp(24), a.dp(12))
            setOnClickListener { ask() }
        }
        val box = a.vbox(
            a.text(tr("Chat nascoste"), 28f, pal.text, gravity = Gravity.CENTER),
            a.text(tr("Sblocca con impronta, volto o PIN del telefono"), 15f, pal.textSecondary, gravity = Gravity.CENTER),
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(a.dp(32), a.dp(96), a.dp(32), a.dp(32))
            addView(button, lp(WRAP, WRAP).apply { topMargin = a.dp(32); gravity = Gravity.CENTER_HORIZONTAL })
        }
        decor.addView(FrameLayout(a).apply {
            tag = TAG
            setBackgroundColor(pal.bg)
            isClickable = true // blocca i tocchi verso la chat sotto
            isFocusable = true
            addView(box, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
        }, ViewGroup.LayoutParams(MATCH, MATCH))
        ask()
    }
}
