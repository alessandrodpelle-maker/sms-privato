package org.smsprivato

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Outline
import android.graphics.Typeface
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Helper per costruire la UI da codice, senza AndroidX. */
/** Avvia un'app esterna (messaggi, rubrica...) senza chiudersi se sul telefono non ce n'è una adatta. */
fun Context.launch(i: android.content.Intent) {
    runCatching { startActivity(i) }.onFailure {
        android.widget.Toast.makeText(this, tr("Nessuna app disponibile per questa azione"), android.widget.Toast.LENGTH_LONG).show()
    }
}

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()
fun Context.dpf(v: Float) = v * resources.displayMetrics.density

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun lp(w: Int = MATCH, h: Int = WRAP, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

fun Context.vbox(vararg children: View) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    children.forEach { addView(it) }
}

fun Context.hbox(vararg children: View) = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    children.forEach { addView(it) }
}

fun Context.text(
    s: CharSequence = "",
    size: Float = 16f,
    color: Int,
    medium: Boolean = false,
    gravity: Int = Gravity.START,
) = TextView(this).apply {
    text = s
    setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
    setTextColor(color)
    this.gravity = gravity
    typeface = if (medium) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.create("sans-serif", Typeface.NORMAL)
}

fun Context.icon(res: Int, tint: Int, sizeDp: Int = 24) = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(tint)
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

/** Pulsante tondo con icona, stile FAB. */
fun Context.fab(res: Int, bg: Int, fg: Int, sizeDp: Int = 56, iconDp: Int = 24, onClick: () -> Unit) =
    FrameLayout(this).apply {
        background = ripple(0x33FFFFFF, oval(bg))
        elevation = dpf(6f)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        addView(icon(res, fg, iconDp), FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER))
        layoutParams = FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

fun View.clipCircle() {
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
    }
    clipToOutline = true
}

/** Avatar: foto della rubrica se c'è, altrimenti iniziale colorata. */
fun ImageView.setAvatar(name: String?, key: String, photo: String?, sizeDp: Int = 40) {
    clipCircle()
    scaleType = ImageView.ScaleType.CENTER_CROP
    imageTintList = null
    val bmp = photo?.let { Avatars.get(context, it, context.dp(sizeDp)) }
    if (bmp != null) setImageBitmap(bmp) else setImageDrawable(LetterTile(name, key))
}

/**
 * Foto dei contatti ridotte alla misura in cui vengono mostrate e tenute in una piccola cache (max ~1,5 MB):
 * alcuni telefoni salvano "miniature" grandi anche diversi megapixel.
 */
object Avatars {
    private val cache = object : android.util.LruCache<String, android.graphics.Bitmap>(1536 * 1024) {
        override fun sizeOf(k: String, v: android.graphics.Bitmap) = v.allocationByteCount
    }
    /** Foto non leggibili: non si riprova a ogni scorrimento. */
    private val missing = HashSet<String>()

    fun get(ctx: Context, uri: String, sizePx: Int): android.graphics.Bitmap? {
        val size = sizePx.coerceIn(48, 512)
        val ck = "$size|$uri"
        cache.get(ck)?.let { return it }
        if (uri in missing) return null
        val bmp = runCatching {
            val src = android.graphics.ImageDecoder.createSource(ctx.contentResolver, Uri.parse(uri))
            android.graphics.ImageDecoder.decodeBitmap(src) { d, info, _ ->
                val w = info.size.width; val h = info.size.height
                val scale = minOf(1f, size.toFloat() / maxOf(1, minOf(w, h)))
                d.setTargetSize(maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()))
                d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                d.memorySizePolicy = android.graphics.ImageDecoder.MEMORY_POLICY_LOW_RAM
            }
        }.getOrNull()
        if (bmp == null) { if (missing.size < 500) missing += uri } else cache.put(ck, bmp)
        return bmp
    }

    fun clear() {
        cache.evictAll()
        missing.clear()
    }
}

/** Riga di elenco stile AOSP: avatar, titolo, sottotitolo con icona, azione a destra. */
class ListRow(ctx: Context, pal: Palette) : LinearLayout(ctx) {
    val avatar = ImageView(ctx)
    val title = ctx.text(size = 16f, color = pal.text)
    val subIcon = ctx.icon(R.drawable.ic_call_received, pal.textSecondary, 16)
    val subtitle = ctx.text(size = 14f, color = pal.textSecondary)
    val action = ctx.icon(R.drawable.ic_call, pal.textSecondary, 24)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ctx.dp(72)
        setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(8), ctx.dp(8))
        background = ripple(pal.ripple, null, android.graphics.drawable.ColorDrawable(0xFFFFFFFF.toInt()))
        addView(avatar, LayoutParams(ctx.dp(40), ctx.dp(40)))
        title.maxLines = 1
        title.ellipsize = android.text.TextUtils.TruncateAt.END
        subtitle.maxLines = 1
        subtitle.ellipsize = android.text.TextUtils.TruncateAt.END
        val subRow = ctx.hbox(subIcon, subtitle).apply {
            (subIcon.layoutParams as LayoutParams).rightMargin = ctx.dp(6)
        }
        addView(ctx.vbox(title, subRow).apply { setPadding(ctx.dp(16), 0, ctx.dp(8), 0) }, lp(0, WRAP, 1f))
        action.setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
        action.background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
        addView(action, LayoutParams(ctx.dp(48), ctx.dp(48)))
    }
}

/** Adattatore generico che riusa le righe. */
class RowAdapter<T>(
    private val ctx: Context,
    private val pal: Palette,
    var items: List<T>,
    private val bind: (ListRow, T) -> Unit,
) : BaseAdapter() {
    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val row = (convertView as? ListRow) ?: ListRow(ctx, pal)
        bind(row, items[position])
        return row
    }

    fun update(newItems: List<T>) {
        items = newItems
        notifyDataSetChanged()
    }
}

/** Voce di un menu con icona. */
class MenuEntry(val icon: Int, val label: String, val action: () -> Unit)

/** Menu a elenco con un'icona per voce, al posto delle liste di sola testo. */
fun BaseActivity.iconMenu(title: String?, entries: List<MenuEntry>) {
    val adapter = object : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val e = entries[position]
            return hbox(icon(e.icon, pal.textSecondary), text(e.label, 16f, pal.text)).apply {
                minimumHeight = dp(52)
                setPadding(dp(24), dp(8), dp(24), dp(8))
                (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(24)
            }
        }
    }
    val b = android.app.AlertDialog.Builder(this).setAdapter(adapter) { _, i -> entries[i].action() }
    if (title != null) b.setTitle(title)
    b.showSafe()
}

/**
 * Pulsanti in fondo a una finestra: "Annulla" con la ✕ tutto a sinistra, l'azione principale
 * con la sua icona tutto a destra: solo testo e icona, senza fondo colorato.
 */
fun BaseActivity.dialogActions(confirm: String, confirmIcon: Int, onCancel: () -> Unit, onConfirm: () -> Unit): LinearLayout {
    val cancel = hbox(icon(R.drawable.ic_close, pal.primary, 20), text(tr("Annulla"), 15f, pal.primary, medium = true)).apply {
        (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        setPadding(dp(12), dp(10), dp(16), dp(10))
        minimumHeight = dp(44)
        background = ripple(pal.ripple, null, roundRect(android.graphics.Color.WHITE, dpf(22f)))
        setOnClickListener { onCancel() }
    }
    val ok = hbox(icon(confirmIcon, pal.primary, 20), text(confirm, 15f, pal.primary, medium = true)).apply {
        (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        setPadding(dp(16), dp(10), dp(12), dp(10))
        minimumHeight = dp(44)
        background = ripple(pal.ripple, null, roundRect(android.graphics.Color.WHITE, dpf(22f)))
        setOnClickListener { onConfirm() }
    }
    return hbox(cancel, View(this).apply { layoutParams = lp(0, 1, 1f) }, ok).apply { setPadding(0, dp(16), 0, 0) }
}

/**
 * Barra "Annulla" in basso, stile Gmail: messaggio a sinistra e "Annulla" a destra. Se sparisce senza
 * "Annulla" (tempo scaduto, nuova azione, uscita dalla schermata) parte [commit].
 */
class UndoBar(private val a: BaseActivity) : LinearLayout(a) {
    private val fg = if (a.pal.dark) 0xFF1B1B1F.toInt() else 0xFFF2F2F2.toInt()
    private val message = a.text("", 14f, fg)
    private var undo: (() -> Unit)? = null
    private var commit: (() -> Unit)? = null
    private val timeout = Runnable { dismiss() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val btn = a.hbox(a.icon(R.drawable.ic_refresh, fg, 18), a.text(tr("Annulla"), 14f, fg, medium = true)).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = a.dp(6)
            setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8))
            background = ripple(a.pal.ripple, null, roundRect(android.graphics.Color.WHITE, a.dpf(18f)))
            setOnClickListener { val u = undo; commit = null; dismiss(); u?.invoke() }
        }
        addView(message, lp(0, WRAP, 1f))
        addView(btn)
        setPadding(a.dp(16), a.dp(4), a.dp(4), a.dp(4))
        minimumHeight = a.dp(48)
        background = roundRect(if (a.pal.dark) 0xFFE4E4E8.toInt() else 0xFF303034.toInt(), a.dpf(8f))
        elevation = a.dpf(6f)
        visibility = View.GONE
    }

    val showing get() = visibility == View.VISIBLE

    fun show(text: String, ms: Long = 5000, commit: (() -> Unit)? = null, undo: () -> Unit) {
        // una nuova azione rende definitiva quella prima
        dismiss()
        message.text = text
        this.undo = undo
        this.commit = commit
        visibility = View.VISIBLE
        removeCallbacks(timeout)
        postDelayed(timeout, ms)
    }

    /** Chiude la barra: l'azione in sospeso diventa definitiva. */
    fun dismiss() {
        removeCallbacks(timeout)
        undo = null
        val c = commit
        commit = null
        visibility = View.GONE
        c?.invoke()
    }
}
