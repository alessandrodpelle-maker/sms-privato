package org.smsprivato

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.format.DateUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Calendar

/**
 * Scelta di data e ora in un'unica finestra, in stile Material 3: in alto il riepilogo,
 * poi il calendario del mese (giorni passati spenti, oggi cerchiato, scelto pieno) e
 * ore/minuti che si cambiano trascinando il dito in su o in giù (o toccando sopra/sotto).
 * Accetta solo orari futuri.
 */
@SuppressLint("ClickableViewAccessibility")
fun BaseActivity.pickDateTime(title: String, initial: Long, confirm: String, confirmIcon: Int, done: (Long) -> Unit) {
    val pal = this.pal
    val is24 = android.text.format.DateFormat.is24HourFormat(this)
    val sel = Calendar.getInstance().apply {
        timeInMillis = maxOf(initial, System.currentTimeMillis() + 60_000L)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    // mese mostrato nel calendario
    val shown = (sel.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }

    fun summary(): String = DateUtils.formatDateTime(
        this, sel.timeInMillis,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL or
            DateUtils.FORMAT_NO_YEAR or DateUtils.FORMAT_SHOW_TIME,
    )

    val label = text(title, 14f, pal.textSecondary).apply { setPadding(dp(4), 0, dp(4), 0) }
    val head = text(summary(), 28f, pal.text).apply { setPadding(dp(4), dp(6), dp(4), dp(2)) }
    /** "Partirà tra 4 minuti": l'orario scelto letto in relativo, per non sbagliare l'ora. */
    fun relative(): String {
        val now = System.currentTimeMillis()
        if (sel.timeInMillis <= now) return tr("Orario già passato")
        val rel = DateUtils.getRelativeTimeSpanString(sel.timeInMillis, now, DateUtils.MINUTE_IN_MILLIS).toString()
        return tr("Partirà {0}", rel)
    }
    val rel = text(relative(), 13f, pal.primary).apply { setPadding(dp(4), 0, dp(4), dp(12)) }
    val rule = View(this).apply {
        setBackgroundColor(pal.divider)
        layoutParams = lp(MATCH, dp(1)).apply { leftMargin = -dp(20); rightMargin = -dp(20); bottomMargin = dp(8) }
    }

    fun arrow(s: String, desc: String) = text(s, 24f, pal.textSecondary, gravity = Gravity.CENTER).apply {
        layoutParams = lp(dp(48), dp(48))
        contentDescription = desc
        background = ripple(pal.ripple, null, oval(android.graphics.Color.WHITE))
        isClickable = true
    }
    val prev = arrow("‹", tr("Mese precedente"))
    val next = arrow("›", tr("Mese successivo"))
    val month = text("", 15f, pal.text, medium = true, gravity = Gravity.CENTER).apply { layoutParams = lp(0, WRAP, 1f) }
    val monthRow = hbox(prev, month, next)

    val grid = GridLayout(this).apply { columnCount = 7 }
    val cell = dp(44)

    // intestazione dei giorni della settimana, dal primo giorno locale
    val firstDow = Calendar.getInstance().firstDayOfWeek
    val names = java.text.DateFormatSymbols.getInstance().shortWeekdays
    val weekRow = LinearLayout(this)
    for (i in 0 until 7) {
        val dow = (firstDow - 1 + i) % 7 + 1
        weekRow.addView(text(names[dow].take(1).uppercase(), 13f, pal.textSecondary, gravity = Gravity.CENTER).apply {
            layoutParams = lp(0, dp(32), 1f)
        })
    }

    // ---------- ora ----------
    var hourBox: TextView? = null
    var minBox: TextView? = null
    var ampmBox: TextView? = null
    var active = 0 // 0 ore, 1 minuti: solo evidenziazione

    fun refresh() {
        head.text = summary()
        rel.text = relative()
        rel.setTextColor(if (sel.timeInMillis <= System.currentTimeMillis()) pal.red else pal.primary)
        val h = sel.get(Calendar.HOUR_OF_DAY)
        hourBox?.text = if (is24) "%02d".format(h) else (if (h % 12 == 0) 12 else h % 12).toString()
        minBox?.text = "%02d".format(sel.get(Calendar.MINUTE))
        ampmBox?.text = java.text.DateFormatSymbols.getInstance().amPmStrings[if (h < 12) 0 else 1]
        listOfNotNull(hourBox, minBox).forEachIndexed { i, b ->
            val on = i == active
            b.background = if (on) GradientDrawable().apply {
                cornerRadius = dpf(12f)
                setColor(pal.primaryContainer)
                setStroke(dp(2), pal.primary)
            } else roundRect(pal.surfaceVariant, dpf(12f))
            b.setTextColor(pal.text)
        }
    }

    fun buildMonth() {
        grid.removeAllViews()
        month.text = DateUtils.formatDateTime(
            this, shown.timeInMillis,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NO_MONTH_DAY or DateUtils.FORMAT_SHOW_YEAR,
        )
        val today = Calendar.getInstance()
        val now = Calendar.getInstance()
        val curMonth = now.get(Calendar.YEAR) * 12 + now.get(Calendar.MONTH)
        val shownMonth = shown.get(Calendar.YEAR) * 12 + shown.get(Calendar.MONTH)
        prev.alpha = if (shownMonth > curMonth) 1f else 0.3f
        prev.isEnabled = shownMonth > curMonth
        val lead = (shown.get(Calendar.DAY_OF_WEEK) - firstDow + 7) % 7
        val days = shown.getActualMaximum(Calendar.DAY_OF_MONTH)
        for (i in 0 until lead) grid.addView(View(this), GridLayout.LayoutParams().apply { width = cell; height = cell })
        for (d in 1..days) {
            val c = (shown.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, d) }
            val past = c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR) <
                today.get(Calendar.YEAR) * 400 + today.get(Calendar.DAY_OF_YEAR)
            val isToday = DateUtils.isToday(c.timeInMillis)
            val isSel = c.get(Calendar.YEAR) == sel.get(Calendar.YEAR) && c.get(Calendar.DAY_OF_YEAR) == sel.get(Calendar.DAY_OF_YEAR)
            val v = text(d.toString(), 15f, when {
                isSel -> pal.onPrimary
                past -> (pal.textSecondary and 0x00FFFFFF) or 0x80000000.toInt()
                isToday -> pal.primary
                else -> pal.text
            }, medium = isSel, gravity = Gravity.CENTER)
            v.background = when {
                isSel -> oval(pal.primary)
                isToday -> GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(1), pal.primary) }
                else -> null
            }
            v.contentDescription = DateUtils.formatDateTime(this, c.timeInMillis, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY)
            v.isSelected = isSel
            if (!past) v.setOnClickListener {
                sel.set(c.get(Calendar.YEAR), c.get(Calendar.MONTH), d)
                buildMonth(); refresh()
            }
            grid.addView(v, GridLayout.LayoutParams().apply {
                width = cell - dp(4); height = cell - dp(4); setMargins(dp(2), dp(2), dp(2), dp(2))
            })
        }
    }
    prev.setOnClickListener { shown.add(Calendar.MONTH, -1); buildMonth() }
    next.setOnClickListener { shown.add(Calendar.MONTH, 1); buildMonth() }

    /** Casella che cambia valore trascinando (un passo ogni 20dp) o toccando la metà alta/bassa. */
    fun spinBox(index: Int, desc: String, step: (Int) -> Unit) = text("", 40f, pal.text, gravity = Gravity.CENTER).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        layoutParams = lp(dp(88), dp(72))
        contentDescription = desc
        isFocusable = true
        val stepPx = dpf(20f)
        var startY = 0f
        var applied = 0
        var moved = false
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startY = e.y; applied = 0; moved = false; active = index; refresh(); v.parent.requestDisallowInterceptTouchEvent(true) }
                MotionEvent.ACTION_MOVE -> {
                    val n = ((startY - e.y) / stepPx).toInt()
                    if (n != applied) { step(n - applied); applied = n; moved = true; refresh() }
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) { step(if (e.y < v.height / 2f) 1 else -1); refresh() }
                    v.parent.requestDisallowInterceptTouchEvent(false)
                }
            }
            true
        }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            }
            override fun performAccessibilityAction(host: View, action: Int, args: android.os.Bundle?): Boolean = when (action) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { step(1); refresh(); true }
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { step(-1); refresh(); true }
                else -> super.performAccessibilityAction(host, action, args)
            }
        }
    }

    /** Cambia ore o minuti restando nello stesso giorno. */
    fun roll(field: Int, delta: Int) {
        val max = if (field == Calendar.HOUR_OF_DAY) 24 else 60
        sel.set(field, ((sel.get(field) + delta) % max + max) % max)
    }
    hourBox = spinBox(0, tr("Ore")) { roll(Calendar.HOUR_OF_DAY, it) }
    minBox = spinBox(1, tr("Minuti")) { roll(Calendar.MINUTE, it) }
    /** Freccia ˄ o ˅ sopra/sotto una casella: un passo per tocco. */
    fun stepArrow(up: Boolean, desc: String, step: (Int) -> Unit) = icon(R.drawable.ic_chevron_up, pal.text, 28).apply {
        rotation = if (up) 0f else 180f
        contentDescription = desc
        setPadding(dp(30), dp(4), dp(30), dp(4))
        layoutParams = LinearLayout.LayoutParams(dp(88), dp(36))
        background = ripple(pal.ripple, null, roundRect(android.graphics.Color.WHITE, dpf(18f)))
        setOnClickListener { step(if (up) 1 else -1); refresh() }
    }
    fun column(box: View, name: String, step: (Int) -> Unit) = vbox(
        stepArrow(true, tr("Aumenta {0}", name), step),
        box,
        stepArrow(false, tr("Diminuisci {0}", name), step),
        text(name, 12f, pal.textSecondary, gravity = Gravity.CENTER).apply { layoutParams = lp(dp(88), WRAP) },
    ).apply { gravity = Gravity.CENTER_HORIZONTAL }
    val colon = text(":", 40f, pal.text, gravity = Gravity.CENTER).apply { setPadding(dp(10), 0, dp(10), dp(20)) }
    val timeRow = hbox(
        column(hourBox!!, tr("Ore")) { roll(Calendar.HOUR_OF_DAY, it) },
        colon,
        column(minBox!!, tr("Minuti")) { roll(Calendar.MINUTE, it) },
    ).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(4)) }
    if (!is24) {
        ampmBox = text("", 18f, pal.text, gravity = Gravity.CENTER).apply {
            layoutParams = lp(dp(64), dp(72)).apply { leftMargin = dp(10); bottomMargin = dp(20) }
            background = ripple(pal.ripple, roundRect(pal.surfaceVariant, dpf(12f)))
            setOnClickListener { roll(Calendar.HOUR_OF_DAY, 12); refresh() }
        }
        timeRow.addView(ampmBox)
    }

    var dialog: android.app.AlertDialog? = null
    val actions = dialogActions(confirm, confirmIcon, { dialog?.dismiss() }) {
        // la finestra resta aperta se l'orario è già passato
        if (sel.timeInMillis <= System.currentTimeMillis()) toast(tr("Scegli un orario futuro"))
        else { dialog?.dismiss(); done(sel.timeInMillis) }
    }
    val content = vbox(label, head, rel, rule, monthRow, weekRow, grid, timeRow, actions).apply {
        setPadding(dp(20), dp(24), dp(20), dp(16))
        grid.layoutParams = lp(WRAP, WRAP).apply { gravity = Gravity.CENTER_HORIZONTAL }
    }
    buildMonth(); refresh()

    dialog = android.app.AlertDialog.Builder(this)
        .setView(ScrollView(this).apply { addView(content) })
        .showSafe()
}
