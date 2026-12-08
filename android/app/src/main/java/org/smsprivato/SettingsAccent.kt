package org.smsprivato

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

// Impostazioni › Aspetto › Colore d'accento: predefinito, colore di sistema, colori pronti, personalizza.

internal fun SettingsActivity.accentLabel(): String = when (val a = prefs.accent) {
    Accent.DEFAULT -> tr("Predefinito")
    Accent.SYSTEM -> tr("Colore di sistema")
    else -> Accent.PRESETS.firstOrNull { it.second == a }?.first ?: tr("Personalizzato ({0})", Accent.hex(a))
}

internal fun SettingsActivity.accentRow() {
    row(tr("Colore d'accento"), accentLabel(), R.drawable.ic_format_color_fill) { pickAccent() }
}

private fun SettingsActivity.applyAccent(value: Int) {
    if (value == prefs.accent) return
    prefs.accent = value
    recreate()
}

/** Cerchio colorato con il nome sotto; quello scelto ha un anello. */
private fun SettingsActivity.swatch(color: Int, label: String, selected: Boolean, onClick: () -> Unit): View {
    val dot = View(this).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            if (selected) setStroke(dp(3), pal.text)
        }
        contentDescription = label
    }
    return vbox().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(4), dp(8), dp(4), dp(8))
        addView(dot, LinearLayout.LayoutParams(dp(44), dp(44)))
        addView(text(label, 12f, pal.textSecondary, gravity = Gravity.CENTER).apply { maxLines = 2 }, lp(dp(72), WRAP))
        background = ripple(pal.ripple, null, android.graphics.drawable.ColorDrawable(Color.WHITE))
        setOnClickListener { onClick() }
    }
}

internal fun SettingsActivity.pickAccent() {
    val cur = prefs.accent
    val grid = GridLayout(this).apply { columnCount = 4; setPadding(dp(12), dp(8), dp(12), dp(8)) }
    var dialog: AlertDialog? = null
    fun add(color: Int, label: String, selected: Boolean, value: () -> Unit) {
        grid.addView(swatch(color, label, selected) { dialog?.dismiss(); value() })
    }
    val default = if (pal.dark) 0xFF5B9BFF.toInt() else 0xFF2F6FED.toInt()
    add(default, tr("Predefinito"), cur == Accent.DEFAULT) { applyAccent(Accent.DEFAULT) }
    if (Accent.systemAvailable) {
        val sys = runCatching { getColor(if (pal.dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600) }.getOrDefault(default)
        add(sys, tr("Colore di sistema"), cur == Accent.SYSTEM) { applyAccent(Accent.SYSTEM) }
    }
    Accent.PRESETS.forEach { (name, c) -> add(Accent.readable(c, pal.dark), name, cur == c) { applyAccent(c) } }
    val custom = cur != Accent.DEFAULT && cur != Accent.SYSTEM && Accent.PRESETS.none { it.second == cur }
    add(if (custom) Accent.readable(cur, pal.dark) else pal.divider, tr("Personalizza"), custom) { customAccent() }
    dialog = AlertDialog.Builder(this).setTitle(tr("Colore d'accento"))
        .setView(android.widget.ScrollView(this).apply { addView(grid) })
        .setNegativeButton(tr("Annulla"), null).showSafe()
}

/** Tavolozza completa: tinta, saturazione e luminosità, anteprima e codice esadecimale. */
private fun SettingsActivity.customAccent() {
    val hsl = FloatArray(3)
    val start = prefs.accent.takeIf { it != Accent.DEFAULT && it != Accent.SYSTEM } ?: 0xFF1A73E8.toInt()
    Accent.androidColorToHsl(start, hsl)
    val preview = TextView(this).apply {
        gravity = Gravity.CENTER
        textSize = 16f
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }
    val note = text("", 12f, pal.textSecondary, gravity = Gravity.CENTER)
    val hex = EditText(this).apply {
        hint = "#1A73E8"
        isSingleLine = true
        gravity = Gravity.CENTER
    }
    var updating = false
    fun chosen() = Accent.hslToColor(hsl)
    fun refresh(fromHex: Boolean = false) {
        val raw = chosen()
        val shown = Accent.readable(raw, pal.dark)
        preview.background = roundRect(shown, dpf(24f))
        preview.setTextColor(Accent.onColor(shown))
        preview.text = tr("Anteprima")
        note.text = if (shown != raw) tr("Corretto per restare leggibile: {0}", Accent.hex(shown)) else ""
        if (!fromHex) { updating = true; hex.setText(Accent.hex(raw)); updating = false }
    }
    fun slider(label: String, max: Int, value: Int, set: (Int) -> Unit): Pair<View, SeekBar> {
        val bar = SeekBar(this).apply {
            this.max = max
            progress = value
            contentDescription = label
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) { set(p); refresh() } }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        return vbox(text(label, 14f, pal.text), bar) to bar
    }
    val (hRow, hBar) = slider(tr("Tinta"), 359, hsl[0].toInt()) { hsl[0] = it.toFloat() }
    val (sRow, sBar) = slider(tr("Saturazione"), 100, (hsl[1] * 100).toInt()) { hsl[1] = it / 100f }
    val (lRow, lBar) = slider(tr("Luminosità"), 100, (hsl[2] * 100).toInt()) { hsl[2] = it / 100f }
    hBar.progressDrawable = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f, 1f, 1f)) },
    ).apply { cornerRadius = dpf(4f) }
    hex.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) {
            if (updating) return
            val c = Accent.parseHex(s?.toString() ?: "") ?: return
            Accent.androidColorToHsl(c, hsl)
            hBar.progress = hsl[0].toInt(); sBar.progress = (hsl[1] * 100).toInt(); lBar.progress = (hsl[2] * 100).toInt()
            refresh(fromHex = true)
        }
    })
    val box = vbox(preview, note, hRow, sRow, lRow, hex).apply {
        setPadding(dp(24), dp(16), dp(24), dp(8))
        for (i in 0 until childCount) (getChildAt(i).layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(12)
    }
    refresh()
    AlertDialog.Builder(this).setTitle(tr("Personalizza"))
        .setView(android.widget.ScrollView(this).apply { addView(box) })
        .setPositiveButton(tr("Applica")) { _, _ -> applyAccent(chosen() or 0xFF000000.toInt()) }
        .setNegativeButton(tr("Annulla"), null).showSafe()
}
