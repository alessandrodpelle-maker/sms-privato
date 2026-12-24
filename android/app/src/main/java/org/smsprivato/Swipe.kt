package org.smsprivato

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import kotlin.math.abs

/**
 * Azioni dello scorrimento sulle chat, una per lato, scelte nelle impostazioni.
 * Come in Google Messaggi: mentre scorri compare un fondo tenue con l'icona dell'azione.
 */
object SwipeActions {
    const val NONE = 0
    const val ARCHIVE = 1
    const val DELETE = 2
    const val READ = 3
    const val MUTE = 4
    const val PIN = 5
    const val SPAM = 6
    const val BLOCK = 7
    val ALL = listOf(NONE, ARCHIVE, DELETE, READ, MUTE, PIN, SPAM, BLOCK)

    fun label(a: Int): String = when (a) {
        ARCHIVE -> tr("Archivia / Ripristina")
        DELETE -> tr("Elimina")
        READ -> tr("Segna come letto / non letto")
        MUTE -> tr("Silenzia / Riattiva le notifiche")
        PIN -> tr("Fissa in alto / Sblocca")
        SPAM -> tr("Sposta nello spam / Non è spam")
        BLOCK -> tr("Blocca / Sblocca il numero")
        else -> tr("Nessuna")
    }

    fun icon(a: Int): Int = when (a) {
        ARCHIVE -> R.drawable.ic_archive
        DELETE -> R.drawable.ic_delete
        READ -> R.drawable.ic_check
        MUTE -> R.drawable.ic_notifications
        PIN -> R.drawable.ic_pin
        SPAM -> R.drawable.ic_report
        BLOCK -> R.drawable.ic_block
        else -> R.drawable.ic_close
    }

    /** Fondo tenue e icona scura dello stesso colore (uguali nel tema chiaro e scuro, come Google). */
    fun colors(a: Int): Pair<Int, Int> = when (a) {
        ARCHIVE -> 0xFFC8E6C9.toInt() to 0xFF1B5E20.toInt()
        DELETE -> 0xFFFFDAD6.toInt() to 0xFF8C1D18.toInt()
        READ -> 0xFFD3E3FD.toInt() to 0xFF0B3D91.toInt()
        MUTE -> 0xFFE8D7F5.toInt() to 0xFF4A148C.toInt()
        PIN -> 0xFFC9F0F2.toInt() to 0xFF005F66.toInt()
        SPAM -> 0xFFFFE0C2.toInt() to 0xFF8A3B00.toInt()
        BLOCK -> 0xFFE0E0E0.toInt() to 0xFF303030.toInt()
        else -> 0 to 0
    }

    /** Scelta dell'azione: voci semplici con la loro icona, Annulla a sinistra e Salva a destra. */
    fun choose(a: BaseActivity, title: String, current: Int, done: (Int) -> Unit) {
        var sel = current
        val radios = ArrayList<RadioButton>()
        val list = a.vbox()
        for (act in ALL) {
            val rb = RadioButton(a).apply {
                isChecked = act == current
                isClickable = false
                buttonTintList = android.content.res.ColorStateList.valueOf(a.pal.primary)
            }
            radios += rb
            val row = a.hbox(rb, a.icon(icon(act), a.pal.textSecondary, 22), a.text(label(act), 16f, a.pal.text)).apply {
                (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply { leftMargin = a.dp(8); rightMargin = a.dp(16) }
                minimumHeight = a.dp(48)
                setPadding(a.dp(8), 0, a.dp(8), 0)
                background = ripple(a.pal.ripple, null, ColorDrawable(0xFFFFFFFF.toInt()))
                setOnClickListener { sel = act; radios.forEachIndexed { i, r -> r.isChecked = ALL[i] == act } }
            }
            list.addView(row)
        }
        val box = a.vbox(a.text(title, 20f, a.pal.text).apply { setPadding(a.dp(8), 0, 0, a.dp(12)) }, list).apply {
            setPadding(a.dp(16), a.dp(24), a.dp(16), a.dp(16))
        }
        lateinit var d: android.app.AlertDialog
        box.addView(a.dialogActions(tr("Salva"), R.drawable.ic_check, { d.dismiss() }) { d.dismiss(); done(sel) })
        d = android.app.AlertDialog.Builder(a).setView(android.widget.ScrollView(a).apply { addView(box) }).showSafe()
    }
}

/** Riga che si può far scorrere: sotto c'è il fondo dell'azione, sopra il contenuto. */
class SwipeLayout(ctx: Context, val content: View, private val screen: Int) : FrameLayout(ctx) {
    private val bg = ColorDrawable(0)
    private val iconView = ImageView(ctx)
    var rightAction = SwipeActions.NONE
    var leftAction = SwipeActions.NONE
    private var armed = false
    private var anim: ValueAnimator? = null

    init {
        val under = FrameLayout(ctx).apply { background = bg }
        under.addView(iconView, LayoutParams(ctx.dp(24), ctx.dp(24), Gravity.CENTER_VERTICAL or Gravity.START).apply {
            marginStart = ctx.dp(28); marginEnd = ctx.dp(28)
        })
        addView(under, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // il contenuto deve essere opaco, altrimenti il fondo dell'azione si vedrebbe sempre
        content.background = content.background?.let { android.graphics.drawable.LayerDrawable(arrayOf(ColorDrawable(screen), it)) }
            ?: ColorDrawable(screen)
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        under.visibility = INVISIBLE
    }

    private val under get() = getChildAt(0)

    fun actionFor(dx: Float) = if (dx > 0) rightAction else leftAction

    /** Sposta il contenuto; restituisce false se da quel lato non c'è nessuna azione. */
    fun drag(dx: Float, haptic: Boolean): Boolean {
        val act = actionFor(dx)
        if (act == SwipeActions.NONE) { content.translationX = 0f; under.visibility = INVISIBLE; return false }
        anim?.cancel()
        content.translationX = dx
        val (back, fore) = SwipeActions.colors(act)
        bg.color = back
        iconView.setImageResource(SwipeActions.icon(act))
        iconView.imageTintList = android.content.res.ColorStateList.valueOf(fore)
        (iconView.layoutParams as LayoutParams).gravity = Gravity.CENTER_VERTICAL or (if (dx > 0) Gravity.START else Gravity.END)
        iconView.requestLayout()
        under.visibility = VISIBLE
        val nowArmed = abs(dx) > width * THRESHOLD
        if (nowArmed != armed) {
            armed = nowArmed
            iconView.animate().scaleX(if (armed) 1.2f else 1f).scaleY(if (armed) 1.2f else 1f).setDuration(120).start()
            if (armed && haptic) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        return true
    }

    /** Fine del gesto: oltre la soglia la riga esce dallo schermo e parte l'azione, altrimenti torna. */
    fun release(onAction: (Int) -> Unit) {
        val dx = content.translationX
        val act = actionFor(dx)
        val go = act != SwipeActions.NONE && abs(dx) > width * THRESHOLD
        armed = false
        iconView.scaleX = 1f; iconView.scaleY = 1f
        animateTo(if (go) (if (dx > 0) width.toFloat() else -width.toFloat()) else 0f) {
            if (go) onAction(act)
        }
    }

    fun reset() {
        anim?.cancel()
        content.translationX = 0f
        under.visibility = INVISIBLE
    }

    private fun animateTo(target: Float, end: () -> Unit) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(content.translationX, target).apply {
            duration = if (Anim.level >= 2) 0 else 180
            addUpdateListener { content.translationX = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (target == 0f) under.visibility = INVISIBLE
                    if (!cancelled) end()
                }
            })
            start()
        }
    }

    companion object {
        const val THRESHOLD = 0.33f
    }
}

/**
 * Gesto orizzontale su una ListView di [SwipeLayout]: finché il dito va in verticale la lista
 * scorre e i tocchi funzionano come sempre; quando va chiaramente di lato la riga segue il dito.
 */
class SwipeTouch(
    private val list: ListView,
    private val haptic: () -> Boolean,
    private val onAction: (position: Int, action: Int) -> Unit,
) : View.OnTouchListener {
    private val slop = ViewConfiguration.get(list.context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var row: SwipeLayout? = null
    private var position = -1
    private var swiping = false

    override fun onTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; swiping = false
                position = list.pointToPosition(e.x.toInt(), e.y.toInt())
                row = if (position >= 0) list.getChildAt(position - list.firstVisiblePosition) as? SwipeLayout else null
            }
            MotionEvent.ACTION_MOVE -> {
                val r = row ?: return false
                val dx = e.x - downX
                val dy = e.y - downY
                if (!swiping && abs(dx) > slop * 1.5f && abs(dx) > abs(dy) * 2f && r.actionFor(dx) != SwipeActions.NONE) {
                    swiping = true
                    list.requestDisallowInterceptTouchEvent(true)
                    // annulla tocco e pressione lunga già avviati dalla lista
                    val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                    list.onTouchEvent(cancel)
                    cancel.recycle()
                }
                if (swiping) { r.drag(dx, haptic()); return true }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (swiping) {
                    val p = position
                    row?.release { act -> onAction(p, act) }
                    swiping = false; row = null
                    return true
                }
                row = null
            }
        }
        return false
    }
}

/** Riga di prova nelle impostazioni: scorre come in elenco, ma non fa nulla. */
fun BaseActivity.swipeDemo(prefs: Prefs): View {
    val avatar = ImageView(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        setAvatar(tr("Esempio"), "demo", null, 36)
    }
    val content = hbox(avatar, text(tr("Esempio"), 16f, pal.text)).apply {
        (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(16)
        minimumHeight = dp(64)
        setPadding(dp(16), 0, dp(16), 0)
        background = roundRect(pal.surfaceVariant, dpf(16f))
    }
    val row = SwipeLayout(this, content, pal.screen).apply {
        rightAction = prefs.swipeRight; leftAction = prefs.swipeLeft
        background = roundRect(0, dpf(16f))
        clipToOutline = true
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) =
                outline.setRoundRect(0, 0, view.width, view.height, dpf(16f))
        }
    }
    var downX = 0f
    row.setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; v.parent?.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_MOVE -> row.drag(e.x - downX, prefs.swipeHaptic)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> row.release { v.postDelayed({ row.reset() }, 350) }
        }
        true
    }
    return row
}
