package org.smsprivato

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch

/**
 * Impostazioni con lo stesso stile di Dialer Privato. Una sola activity: ogni pagina
 * è indicata dall'extra "page" e costruita da codice.
 */
class SettingsActivity : BaseActivity() {

    internal lateinit var body: LinearLayout
    internal lateinit var prefs: Prefs
    private val page by lazy { intent.getStringExtra(EXTRA_PAGE) ?: "main" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        body = vbox().apply {
            background = roundRect(pal.card, dpf(26f))
            clipToOutline = true
            setPadding(0, dp(8), 0, dp(8))
        }
        val back = icon(R.drawable.ic_arrow_back, pal.text).apply {
            contentDescription = tr("Indietro")
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
            setOnClickListener { finish() }
        }
        val toolbar = hbox(back, text(TITLES[page] ?: tr("Impostazioni"), 24f, pal.text).apply {
            setPadding(dp(12), 0, 0, 0)
        }).apply { setPadding(dp(4), dp(24), dp(16), dp(16)) }
        val scroll = ScrollView(this).apply {
            addView(body, android.widget.FrameLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(12), 0, dp(12), dp(16)) })
        }
        setContentView(vbox(toolbar, scroll).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply { height = 0; weight = 1f }
        })
    }

    override fun onResume() {
        super.onResume()
        build()
    }

    internal fun build() {
        body.removeAllViews()
        when (page) {
            "display" -> display()
            "messages" -> messages()
            "notifications" -> notifications()
            "security" -> security()
            "blocked" -> blocked()
            "spam" -> spam()
            "about" -> about()
            "backup" -> backupPage()
            "swipe" -> swipePage()
            else -> main()
        }
    }

    // ---------- elementi ----------

    internal fun header(t: String) {
        body.addView(text(t, 14f, pal.primary, medium = true).apply { setPadding(dp(72), dp(24), dp(16), dp(8)) })
    }

    internal fun note(t: String) {
        body.addView(text(t, 14f, pal.textSecondary).apply { setPadding(dp(72), dp(8), dp(16), dp(12)) })
    }

    internal fun row(title: String, summary: String? = null, iconRes: Int? = null, onClick: (() -> Unit)?) {
        val col = vbox(text(title, 16f, pal.text)).apply {
            if (!summary.isNullOrEmpty()) addView(text(summary, 14f, pal.textSecondary))
        }
        val r = hbox().apply {
            minimumHeight = dp(64)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            val ic = if (iconRes != null) icon(iconRes, pal.textSecondary) else View(this@SettingsActivity)
            addView(ic, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(32) })
            addView(col, lp(0, WRAP, 1f))
            if (onClick != null) {
                background = ripple(pal.ripple, null, android.graphics.drawable.ColorDrawable(0xFFFFFFFF.toInt()))
                setOnClickListener { onClick() }
            } else alpha = 0.6f
        }
        body.addView(r)
    }

    internal fun switchRow(title: String, summary: String?, get: () -> Boolean, enabled: Boolean = true, iconRes: Int? = null, set: (Boolean) -> Unit) {
        val sw = Switch(this).apply {
            isChecked = get(); isEnabled = enabled; isClickable = false
            // colori espliciti: in modalità notte acceso e spento devono distinguersi bene
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            val thumbOff = if (pal.dark) 0xFF9A9AA0.toInt() else 0xFFFFFFFF.toInt()
            val trackOff = if (pal.dark) 0xFF3A3A3E.toInt() else 0xFFC7C7CC.toInt()
            thumbTintList = android.content.res.ColorStateList(states, intArrayOf(pal.primary, thumbOff))
            trackTintList = android.content.res.ColorStateList(states, intArrayOf((pal.primary and 0x00FFFFFF) or 0x80000000.toInt(), trackOff))
        }
        val col = vbox(text(title, 16f, pal.text)).apply {
            if (!summary.isNullOrEmpty()) addView(text(summary, 14f, pal.textSecondary))
        }
        body.addView(hbox().apply {
            minimumHeight = dp(64)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            val ic = if (iconRes != null) icon(iconRes, pal.textSecondary) else View(this@SettingsActivity)
            addView(ic, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(32) })
            addView(col, lp(0, WRAP, 1f))
            addView(sw)
            alpha = if (enabled) 1f else 0.5f
            if (enabled) {
                background = ripple(pal.ripple, null, android.graphics.drawable.ColorDrawable(0xFFFFFFFF.toInt()))
                setOnClickListener { sw.isChecked = !sw.isChecked; set(sw.isChecked); build() }
            }
        })
    }

    internal fun <T> choice(title: String, options: List<Pair<T, String>>, current: T, iconRes: Int? = null, set: (T) -> Unit) {
        val idx = options.indexOfFirst { it.first == current }.coerceAtLeast(0)
        row(title, options.getOrNull(idx)?.second, iconRes) {
            AlertDialog.Builder(this).setTitle(title)
                .setSingleChoiceItems(options.map { it.second }.toTypedArray(), idx) { d, i ->
                    set(options[i].first); d.dismiss(); build()
                }.setNegativeButton(tr("Annulla"), null).showSafe()
        }
    }

    internal fun editText(title: String, current: String, multiline: Boolean, hint: String = "", save: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(current)
            this.hint = hint
            if (multiline) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 5
                gravity = Gravity.TOP
            }
        }
        AlertDialog.Builder(this).setTitle(title)
            .setView(LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input, lp()) })
            .setPositiveButton(tr("Salva")) { _, _ -> save(input.text.toString()); build() }
            .setNegativeButton(tr("Annulla"), null).showSafe()
    }

    internal fun open(p: String) = startActivity(Intent(this, SettingsActivity::class.java).putExtra(EXTRA_PAGE, p))

    // ---------- pagine ----------

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BACKUP_TREE) { backupTreeResult(if (resultCode == RESULT_OK) data?.data else null); return }
        if (requestCode == REQ_BACKUP_SAVE || requestCode == REQ_BACKUP_OPEN) {
            backupResult(requestCode, if (resultCode == RESULT_OK) data?.data else null)
        }
    }

    companion object {
        const val EXTRA_PAGE = "page"
        const val PROJECT_URL = "github.com/alessandrodpelle-maker/sms-privato"
        internal const val REQ_BACKUP_SAVE = 8
        internal const val REQ_BACKUP_OPEN = 9
        internal const val REQ_BACKUP_TREE = 10
        private val TITLES get() = mapOf(
            "main" to tr("Impostazioni"), "display" to tr("Aspetto"), "messages" to tr("Messaggi"), "notifications" to tr("Notifiche"),
            "security" to tr("Sicurezza e privacy"), "blocked" to tr("Numeri bloccati"), "spam" to tr("Filtro spam"),
            "about" to tr("Informazioni"), "backup" to tr("Backup cifrato"), "swipe" to tr("Scorrimento sulle chat"),
        )
    }
}
