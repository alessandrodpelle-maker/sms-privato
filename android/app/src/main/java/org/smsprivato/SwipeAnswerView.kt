package org.smsprivato

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import kotlin.math.abs

/**
 * Risposta a scorrimento come il dialer AOSP: il cerchio con la cornetta
 * si trascina verso l'alto per rispondere e verso il basso per rifiutare.
 * Un tocco singolo non fa nulla (niente risposte accidentali in tasca).
 */
class SwipeAnswerView(
    ctx: Context,
    private val onAnswer: () -> Unit,
    private val onDecline: () -> Unit,
    /** true = destra risponde, sinistra rifiuta; false = su risponde, giù rifiuta. */
    private val horizontal: Boolean = false,
    answerHint: String? = null,
    declineHint: String? = null,
    iconRes: Int = R.drawable.ic_call,
    /** false = gesto solo verso "rispondi" (per lo sblocco). */
    private val allowDecline: Boolean = true,
    description: String = tr("Scorri per rispondere"),
) : FrameLayout(ctx) {

    private val neutral = 0xFFFFFFFF.toInt()
    private val green = 0xFF1E8E3E.toInt()
    private val red = 0xFFD93025.toInt()
    private val iconNeutral = 0xFF1E8E3E.toInt()

    private val circleBg = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(neutral) }
    private val phone = ImageView(ctx).apply {
        setImageResource(iconRes)
        imageTintList = ColorStateList.valueOf(iconNeutral)
    }
    private val circle = FrameLayout(ctx).apply {
        background = circleBg
        elevation = ctx.dpf(8f)
        addView(phone, LayoutParams(ctx.dp(36), ctx.dp(36), Gravity.CENTER))
    }
    private val upHint: TextView = ctx.text(
        answerHint ?: if (horizontal) tr("Scorri a destra per rispondere") else tr("Scorri verso l'alto per rispondere"),
        14f, 0xFFE8EAED.toInt(), gravity = Gravity.CENTER,
    )
    private val downHint: TextView = ctx.text(
        declineHint ?: if (horizontal) tr("Scorri a sinistra per rifiutare") else tr("Scorri verso il basso per rifiutare"),
        14f, 0xFF9AA0A6.toInt(), gravity = Gravity.CENTER,
    )

    private var downPos = 0f

    /** Spostamento del cerchio: negativo = verso "rispondi" (in alto o a destra). */
    private var offset: Float
        get() = if (horizontal) -circle.translationX else circle.translationY
        set(v) { if (horizontal) circle.translationX = -v else circle.translationY = v }

    private fun pos(e: MotionEvent) = if (horizontal) -e.x else e.y
    private var dragging = false
    private var done = false
    private var hapticSent = false
    private var hint: ValueAnimator? = null
    private val argb = ArgbEvaluator()

    /** Distanza (px) oltre cui il gesto vale come risposta o rifiuto. */
    private val threshold get() = dp(90).toFloat()
    private val maxTravel get() = dp(120).toFloat()

    init {
        clipChildren = false
        clipToPadding = false
        val size = ctx.dp(80)
        addView(upHint, LayoutParams(MATCH, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(circle, LayoutParams(size, size, Gravity.CENTER))
        addView(downHint, LayoutParams(MATCH, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        contentDescription = description
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        circle.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startHint()
    }

    override fun onDetachedFromWindow() {
        hint?.cancel()
        super.onDetachedFromWindow()
    }

    /** Pronto per una nuova chiamata in arrivo. */
    fun reset() {
        done = false
        dragging = false
        apply(0f)
        startHint()
    }

    /** Piccolo saltello verso l'alto ripetuto, come suggerimento del gesto. */
    private fun startHint() {
        hint?.cancel()
        hint = null
        // animazioni disattivate: nessun saltello (e nessun lavoro continuo mentre squilla)
        if (Anim.level >= 2) return
        hint = ValueAnimator.ofFloat(0f, -dpf(28f), 0f, -dpf(12f), 0f, 0f, 0f).apply {
            duration = 2200
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { if (!dragging && !done) offset = it.animatedValue as Float }
            start()
        }
    }

    private fun apply(dy: Float) {
        val t = dy.coerceIn(-maxTravel, maxTravel)
        offset = t
        val f = (abs(t) / threshold).coerceIn(0f, 1f)
        val target = if (t < 0) green else red
        circleBg.setColor(argb.evaluate(f, neutral, target) as Int)
        phone.imageTintList = ColorStateList.valueOf(argb.evaluate(f, iconNeutral, neutral) as Int)
        phone.rotation = if (t > 0) 135f * f else 0f
        upHint.alpha = if (t > 0) 1f - f else 1f
        downHint.alpha = if (t < 0) 1f - f else 1f
        if (f >= 1f && !hapticSent) {
            hapticSent = true
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        } else if (f < 1f) hapticSent = false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (done) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // il gesto parte solo dal cerchio (con un po' di margine)
                val cx = circle.left + circle.width / 2f + circle.translationX
                val cy = circle.top + circle.height / 2f + circle.translationY
                val r = circle.width / 2f + dp(32)
                if (abs(e.x - cx) > r || abs(e.y - cy) > r) return false
                dragging = true
                downPos = pos(e) - offset
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (dragging) apply(pos(e) - downPos)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                dragging = false
                val dy = pos(e) - downPos
                when {
                    e.actionMasked == MotionEvent.ACTION_UP && dy <= -threshold -> finishGesture(-maxTravel, onAnswer)
                    allowDecline && e.actionMasked == MotionEvent.ACTION_UP && dy >= threshold -> finishGesture(maxTravel, onDecline)
                    else -> springBack()
                }
            }
        }
        return true
    }

    private fun finishGesture(to: Float, action: () -> Unit) {
        done = true
        hint?.cancel()
        apply(to)
        action()
    }

    private fun springBack() {
        val from = offset
        if (Anim.level >= 2) { apply(0f); return }
        ValueAnimator.ofFloat(from, 0f).apply {
            duration = Anim.duration(250)
            interpolator = DecelerateInterpolator()
            addUpdateListener { apply(it.animatedValue as Float) }
            start()
        }
    }

    // ----- accessibilità: con TalkBack il gesto è sostituito da due azioni -----

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (done) return
        // doppio tocco di TalkBack = rispondi (o apri, nello sblocco); rifiuta tra le azioni
        val main = if (allowDecline) tr("Rispondi") else tr("Apri")
        info.isClickable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, main))
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_ANSWER, main))
        if (allowDecline) info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_DECLINE, tr("Rifiuta")))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_CLICK, ACTION_ANSWER -> { if (!done) finishGesture(-maxTravel, onAnswer); true }
        ACTION_DECLINE -> { if (!done && allowDecline) finishGesture(maxTravel, onDecline); allowDecline }
        else -> super.performAccessibilityAction(action, arguments)
    }

    private fun dp(v: Int) = context.dp(v)
    private fun dpf(v: Float) = context.dpf(v)

    companion object {
        private val ACTION_ANSWER = R.id.swipe_answer
        private val ACTION_DECLINE = R.id.swipe_decline
    }
}

