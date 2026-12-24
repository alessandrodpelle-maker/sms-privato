package org.smsprivato

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.View
import android.view.WindowInsetsController

/** Colori dell'unico tema, moderno: sfondo grigio chiaro o nero, schede arrotondate. */
class Palette(val dark: Boolean, accent: Int = if (dark) 0xFF5B9BFF.toInt() else 0xFF2F6FED.toInt()) {
    val bg = if (dark) 0xFF000000.toInt() else 0xFFF3F3F6.toInt()
    /** Schede e barra di ricerca. */
    val card = if (dark) 0xFF1A1A1C.toInt() else Color.WHITE
    val surface = card
    val text = if (dark) 0xFFF2F2F2.toInt() else 0xFF111111.toInt()
    val textSecondary = if (dark) 0xFF8E8E93.toInt() else 0xFF7A7A80.toInt()
    /** Colore d'accento (scelto in Aspetto, già corretto per la leggibilità). */
    val primary = accent
    val onPrimary = if (accent == 0xFF5B9BFF.toInt() || accent == 0xFF2F6FED.toInt()) Color.WHITE else Accent.onColor(accent)
    val divider = if (dark) 0xFF2C2C2E.toInt() else 0xFFE5E5EA.toInt()
    val green = 0xFF23A55A.toInt()
    val red = 0xFFD93025.toInt()
    val missed = if (dark) 0xFFFF6B6B.toInt() else 0xFFD93025.toInt()
    val ripple = if (dark) 0x33FFFFFF else 0x1F000000
    /** Superficie delle schermate in stile Material (elenco e chat). */
    val screen = if (dark) 0xFF121214.toInt() else blend(accent, Color.WHITE, 0.025f)
    /** Fondo dietro la barra in alto della chat; il contenuto sta su un pannello arrotondato `screen`. */
    val chrome = if (dark) 0xFF1E1F23.toInt() else blend(accent, 0xFFEEF1F5.toInt(), 0.05f)
    /** Barra di ricerca, campo di scrittura e fumetti ricevuti. */
    val surfaceVariant = if (dark) 0xFF2A2A2E.toInt() else 0xFFEEF0F4.toInt()
    /** Fumetti inviati e pulsante "Avvia chat": l'accento schiarito (o scurito) sulla superficie. */
    val primaryContainer = blend(accent, screen, if (dark) 0.32f else 0.16f)
    val onPrimaryContainer = text
    /** Finestre di dialogo e menu: superficie appena tinta dall'accento, come in Material 3. */
    val dialog = if (dark) blend(accent, 0xFF232830.toInt(), 0.06f) else blend(accent, 0xFFF7F7FA.toInt(), 0.06f)

    private fun blend(fg: Int, bg: Int, a: Float): Int {
        fun ch(shift: Int) = (((fg shr shift) and 0xFF) * a + ((bg shr shift) and 0xFF) * (1 - a)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
}

fun Context.isDarkTheme(): Boolean = when (Prefs(this).theme) {
    1 -> false
    2 -> true
    else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
}

/** Base comune: tema chiaro/scuro scelto dall'utente e barre di sistema intonate. */
open class BaseActivity : Activity() {
    lateinit var pal: Palette

    /** false per la schermata di chiamata: le chiamate non si bloccano mai. */
    open val lockable = true

    /** Tema e colore d'accento con cui la schermata è stata costruita. */
    private var createdLook = ""

    private fun look() = "${Prefs(this).theme}/${Prefs(this).accent}/${isDarkTheme()}"

    override fun onResume() {
        super.onResume()
        // tema o colore d'accento cambiati nelle impostazioni: la schermata si ricostruisce
        if (createdLook.isNotEmpty() && createdLook != look()) { recreate(); return }
        // screenshot e anteprima nelle app recenti: bloccati solo se l'utente lo sceglie
        if (Prefs(this).blockScreenshots) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        if (lockable && AppLock.needsUnlock(this)) AppLock.showOverlay(this)
        else { AppLock.hideOverlay(this); HiddenChats.check(this) }
    }

    /** Conversazione mostrata da questa schermata: se è nascosta serve lo sblocco (vedi [HiddenChats]). */
    open val chatThread: String? get() = null

    /** La chat nascosta è stata appena sbloccata: si possono caricare i messaggi. */
    open fun onChatUnlocked() {}

    override fun onCreate(savedInstanceState: Bundle?) {
        val dark = isDarkTheme()
        setTheme(
            // Material e non DeviceDefault: stesso aspetto su ogni marca (One UI, MIUI...) e versione
            if (dark) android.R.style.Theme_Material_NoActionBar
            else android.R.style.Theme_Material_Light_NoActionBar
        )
        pal = Palette(dark, Accent.primary(this, dark))
        createdLook = look()
        I18n.ensure(this)
        super.onCreate(savedInstanceState)
        if (!Anim.full) noTransition()
        window.setBackgroundDrawable(ColorDrawable(pal.bg))
        // niente "modalità scura forzata" dei produttori (es. Samsung): i colori li sceglie l'app
        window.decorView.isForceDarkAllowed = false
    }

    // ---------- finestre di dialogo ----------
    // Una finestra di dialogo è una finestra a sé: FLAG_SECURE dell'activity non la copre e il blocco
    // dell'app non la nasconde. Per questo si tengono qui e si chiudono quando l'app va in secondo piano.

    private val dialogs = ArrayList<java.lang.ref.WeakReference<android.app.Dialog>>()

    /** Protegge [d] dagli screenshot (sempre con [always], altrimenti secondo le impostazioni) e la registra. */
    fun protect(d: android.app.Dialog, always: Boolean) {
        if (always || Prefs(this).blockScreenshots) d.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialogs.removeAll { it.get()?.isShowing != true && it.get() !== d }
        dialogs += java.lang.ref.WeakReference(d)
    }

    override fun onStop() {
        super.onStop()
        // con il blocco attivo (o in una chat nascosta) nessuna finestra resta aperta sopra la schermata di sblocco
        val hidden = chatThread?.let { ThreadPrefs.isHidden(this, it) } == true
        if (lockable && (hidden || Prefs(this).lockMode != AppLock.OFF)) {
            dialogs.forEach { ref -> ref.get()?.let { if (it.isShowing) runCatching { it.dismiss() } } }
            dialogs.clear()
        }
    }

    override fun finish() {
        super.finish()
        if (!Anim.full) noTransition()
    }

    /** Niente animazione di apertura/chiusura della schermata. */
    private fun noTransition() {
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    /** Colore e contrasto delle barre di sistema: va fatto quando la finestra ha già la sua vista. */
    open fun styleSystemBars(color: Int, darkBars: Boolean) {
        runCatching {
            @Suppress("DEPRECATION")
            window.statusBarColor = color
            @Suppress("DEPRECATION")
            window.navigationBarColor = color
            val decor = window.decorView
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                decor.windowInsetsController?.setSystemBarsAppearance(if (darkBars) 0 else light, light)
            } else {
                @Suppress("DEPRECATION")
                decor.systemUiVisibility = if (darkBars) 0
                else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }
    }

    /** Il contenuto evita barra di stato, barra di navigazione e tastiera (anche con l'edge-to-edge di Android 15). */
    override fun setContentView(view: View) {
        super.setContentView(view)
        view.setOnApplyWindowInsetsListener { v, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        view.requestApplyInsets()
        styleSystemBars(pal.bg, pal.dark)
    }
}

fun roundRect(color: Int, radius: Float) = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = radius
    setColor(color)
}

fun oval(color: Int) = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setColor(color)
}

/**
 * Livello delle animazioni scelto dall'utente: 0 complete, 1 limitate, 2 disattivate.
 * Limitate e disattivate: niente ripple né transizioni tra schermate, solo
 * un'evidenziazione istantanea alla pressione (nessun lavoro di animazione).
 */
object Anim {
    @Volatile var level = 1
    val full get() = level == 0
    /** Durata di un'animazione utile: accorciata se limitate, 0 se disattivate. */
    fun duration(ms: Long): Long = when (level) { 0 -> ms; 1 -> ms / 2; else -> 0L }
}

/** Sfondo con effetto ripple; `content` null = solo ripple su sfondo trasparente. */
fun ripple(rippleColor: Int, content: Drawable?, mask: Drawable? = null): Drawable {
    if (Anim.full) return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask ?: content ?: ColorDrawable(Color.WHITE))
    // evidenziazione statica, con la stessa forma della maschera (tonda per i pulsanti tondi)
    val shape = (mask ?: content)?.constantState?.newDrawable()?.mutate()
    val pressed: Drawable = when (shape) {
        is GradientDrawable -> shape.apply { setColor(rippleColor) }
        else -> ColorDrawable(rippleColor)
    }
    val pressedLayer = if (content != null) android.graphics.drawable.LayerDrawable(arrayOf(content.constantState?.newDrawable()?.mutate() ?: content, pressed)) else pressed
    return android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), pressedLayer)
        addState(intArrayOf(), content ?: ColorDrawable(Color.TRANSPARENT))
    }
}

/** L'activity dietro un contesto (anche quello "a tema" di AlertDialog.Builder). */
private fun android.content.Context.baseActivity(): BaseActivity? {
    var c: android.content.Context? = this
    while (c is android.content.ContextWrapper) {
        if (c is BaseActivity) return c
        c = c.baseContext
    }
    return null
}

/** Come show(), ma la finestra è protetta dagli screenshot e si chiude col blocco dell'app. */
fun <D : android.app.Dialog> D.showSafe(always: Boolean = false): D {
    val a = context.baseActivity()
    if (a != null) a.protect(this, always)
    else if (always) window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    show()
    if (a != null && this is android.app.AlertDialog) styleDialog(a, this)
    return this
}

/** Aspetto Material 3: angoli molto arrotondati, superficie del tema, pulsanti nel colore d'accento. */
private fun styleDialog(a: BaseActivity, d: android.app.AlertDialog) {
    val pal = a.pal
    d.window?.setBackgroundDrawable(
        android.graphics.drawable.InsetDrawable(roundRect(pal.dialog, a.dpf(28f)), a.dp(16), a.dp(24), a.dp(16), a.dp(24))
    )
    // regola dell'app: annulla tutto a sinistra con la ✕, conferma tutto a destra con la sua icona
    val neg = d.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.takeIf { it.visibility == View.VISIBLE && it.text.isNotEmpty() }
    val pos = d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.takeIf { it.visibility == View.VISIBLE && it.text.isNotEmpty() }
    val neu = d.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)?.takeIf { it.visibility == View.VISIBLE && it.text.isNotEmpty() }
    fun android.widget.Button.look(fg: Int, bg: Int?, icon: Int?) {
        setTextColor(fg)
        isAllCaps = false
        textSize = 15f
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        background = if (bg != null) ripple(pal.ripple, roundRect(bg, a.dpf(22f))) else ripple(pal.ripple, null, roundRect(Color.WHITE, a.dpf(22f)))
        setPadding(a.dp(14), 0, a.dp(if (bg != null) 22 else 16), 0)
        minHeight = a.dp(44)
        minimumHeight = a.dp(44)
        if (icon != null) {
            setCompoundDrawablesRelative(a.getDrawable(icon)?.mutate()?.apply {
                setBounds(0, 0, a.dp(20), a.dp(20))
            }, null, null, null)
            compoundDrawablePadding = a.dp(8)
            compoundDrawableTintList = ColorStateList.valueOf(fg)
        }
    }
    neg?.look(pal.primary, null, R.drawable.ic_close)
    neu?.look(pal.primary, null, null)
    pos?.let { p ->
        val label = p.text.toString()
        val destructive = label.startsWith(tr("Elimina")) || label.startsWith(tr("Rimuovi"))
        val icon = when {
            destructive -> R.drawable.ic_delete
            label == tr("Invia") -> R.drawable.ic_send
            else -> R.drawable.ic_check
        }
        // scelta dell'utente: solo testo e icona, nessun fondo colorato (anche per Elimina)
        p.look(pal.primary, null, icon)
    }
    if (neg != null) (neg.parent as? android.view.ViewGroup)?.let { bar ->
        bar.removeView(neg)
        bar.addView(neg, 0)
    }
    d.findViewById<android.widget.TextView>(android.R.id.message)
        ?.setTextColor(if (pal.dark) 0xFFD0D3DA.toInt() else 0xFF44474E.toInt())
}

fun android.app.AlertDialog.Builder.showSafe(always: Boolean = false): android.app.AlertDialog = create().showSafe(always)
