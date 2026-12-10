package org.smsprivato

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/** Pulsante della barra in alto. */
internal fun BaseActivity.barIcon(res: Int, desc: String, onClick: () -> Unit) = icon(res, pal.text).apply {
    contentDescription = desc
    setPadding(dp(12), dp(12), dp(12), dp(12))
    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
    background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
    setOnClickListener { onClick() }
}

/** Avatar delle liste: megafono su un cerchio tenue. */
internal fun ImageView.setListAvatar(pal: Palette) {
    clipCircle()
    scaleType = ImageView.ScaleType.CENTER_INSIDE
    setImageResource(R.drawable.ic_campaign)
    imageTintList = android.content.res.ColorStateList.valueOf(pal.onPrimaryContainer)
    background = oval(pal.primaryContainer)
    val p = context.dp(8)
    setPadding(p, p, p, p)
}

/** Disposizione a capo automatico, per i destinatari. */
class FlowLayout(ctx: Context, private val gap: Int) : ViewGroup(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        var x = 0; var y = 0; var lineH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            measureChild(c, MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), heightMeasureSpec)
            if (x > 0 && x + c.measuredWidth > maxW) { x = 0; y += lineH + gap; lineH = 0 }
            x += c.measuredWidth + gap
            lineH = maxOf(lineH, c.measuredHeight)
        }
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), y + lineH + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        var x = 0; var y = 0; var lineH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            if (x > 0 && x + c.measuredWidth > maxW) { x = 0; y += lineH + gap; lineH = 0 }
            c.layout(paddingLeft + x, paddingTop + y, paddingLeft + x + c.measuredWidth, paddingTop + y + c.measuredHeight)
            x += c.measuredWidth + gap
            lineH = maxOf(lineH, c.measuredHeight)
        }
    }
}

/**
 * Chat di una lista broadcast (sotto ogni messaggio lo stato "8 su 10 consegnati") oppure, con
 * [EXTRA_SEND], lo stato di consegna di un invio persona per persona.
 */
class BroadcastActivity : BaseActivity() {

    private var listId = ""
    private var sendIndex = -1
    private lateinit var titleView: TextView
    private lateinit var subtitle: TextView
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private var input: EditText? = null
    private var counter: TextView? = null
    private var resumed = false
    private var firstRender = true
    private val onStoreChange = { if (resumed) refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        listId = intent.getStringExtra(EXTRA_ID) ?: run { finish(); return }
        sendIndex = intent.getIntExtra(EXTRA_SEND, -1)
        val list = Broadcast.get(this, listId) ?: run { finish(); return }

        val back = barIcon(R.drawable.ic_arrow_back, tr("Indietro")) { finish() }
        titleView = text("", 18f, pal.text, medium = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        subtitle = text("", 13f, pal.textSecondary).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val head = vbox(titleView, subtitle)
        val toolbar = hbox(back).apply { setPadding(dp(4), dp(12), dp(4), dp(12)) }
        if (sendIndex < 0) {
            val avatar = ImageView(this).apply { setListAvatar(pal) }
            toolbar.addView(avatar, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(4); rightMargin = dp(12) })
        } else head.setPadding(dp(8), 0, 0, 0)
        toolbar.addView(head, lp(0, WRAP, 1f))
        if (sendIndex < 0) toolbar.addView(barIcon(R.drawable.ic_more_vert, tr("Altre opzioni")) { menu() })

        content = vbox().apply { setPadding(dp(8), dp(8), dp(8), dp(16)) }
        scroll = ScrollView(this).apply { addView(content); isFillViewport = true }
        val panel = vbox(scroll).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(pal.screen)
                val r = dpf(28f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            clipToOutline = true
            scroll.layoutParams = lp(MATCH, 0, 1f)
        }
        if (sendIndex < 0) panel.addView(composer())
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.chrome))
        setContentView(vbox(toolbar, panel).apply { panel.layoutParams = lp(MATCH, 0, 1f) })
        styleSystemBars(pal.chrome, pal.dark)
        @Suppress("DEPRECATION")
        window.navigationBarColor = pal.screen
        showHeader(list)
        MsgStore.addListener(onStoreChange)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        val list = Broadcast.get(this, listId) ?: run { finish(); return }
        showHeader(list)
        refresh()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        MsgStore.removeListener(onStoreChange)
        super.onDestroy()
    }

    private fun showHeader(list: BroadcastList) {
        if (sendIndex < 0) {
            titleView.text = list.name
            subtitle.text = tr("Lista broadcast · {0} persone", list.members.size)
        } else {
            titleView.text = tr("Stato di consegna")
            val s = list.sends.getOrNull(sendIndex)
            subtitle.text = if (s == null) "" else "\"" + s.text.take(30).replace('\n', ' ') + (if (s.text.length > 30) "…" else "") + "\" · " + whenLabel(s.at)
        }
    }

    private fun whenLabel(t: Long): String = DateUtils.formatDateTime(
        this, t,
        DateUtils.FORMAT_SHOW_TIME or (if (DateUtils.isToday(t)) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL),
    )

    // ---------- dati ----------

    private fun refresh() {
        val list = Broadcast.get(this, listId) ?: run { finish(); return }
        MsgStore.run(this, {
            if (sendIndex >= 0) listOfNotNull(list.sends.getOrNull(sendIndex)).map { it to Broadcast.status(this, it) }
            else list.sends.map { it to Broadcast.status(this, it) }
        }) { rows ->
            if (isDestroyed) return@run
            if (sendIndex >= 0) renderStatus(list, rows.firstOrNull()) else renderChat(rows)
        }
    }

    /** "8 su 10 consegnati · 1 in attesa · 1 non riuscito" (o "inviati" senza conferme di consegna). */
    private fun summary(st: List<BroadcastStatus>): CharSequence {
        val n = st.size
        val delivered = st.count { it.delivered }
        val sent = st.count { it.sent } + delivered
        val waiting = st.count { it.waiting }
        val failed = st.count { it.failed }
        val parts = ArrayList<Pair<String, Int>>()
        parts += if (delivered > 0 || Prefs(this).deliveryReports) tr("✓✓ {0} su {1} consegnati", delivered, n) to pal.green
            else tr("✓ {0} su {1} inviati", sent, n) to pal.green
        if (waiting > 0) parts += tr("{0} in attesa", waiting) to pal.textSecondary
        if (failed > 0) parts += tr("{0} non riusciti", failed) to pal.missed
        val sb = android.text.SpannableStringBuilder()
        parts.forEachIndexed { i, (t, c) ->
            if (i > 0) sb.append(" · ")
            val start = sb.length
            sb.append(t)
            sb.setSpan(android.text.style.ForegroundColorSpan(c), start, sb.length, 0)
        }
        return sb
    }

    private fun renderChat(rows: List<Pair<BroadcastSend, List<BroadcastStatus>>>) {
        content.removeAllViews()
        content.addView(hbox(icon(R.drawable.ic_campaign, pal.textSecondary, 18),
            text(tr("Ognuno riceve un SMS singolo e ti risponde nella sua chat. Nessuno vede gli altri."), 13f, pal.textSecondary)).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f; leftMargin = dp(10) }
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundRect(pal.surfaceVariant, dpf(14f))
        }, lp(MATCH, WRAP).apply { setMargins(dp(8), 0, dp(8), dp(12)) })
        val now = System.currentTimeMillis()
        rows.forEachIndexed { i, (s, st) ->
            val scheduled = st.isNotEmpty() && st.all { it.msg?.folder == Folder.QUEUED } && s.at > now + 30_000
            val bubble = text(s.text, 16f, pal.onPrimaryContainer).apply {
                setPadding(dp(16), dp(10), dp(16), dp(10))
                maxWidth = (resources.displayMetrics.widthPixels * 0.75f).toInt()
                background = ripple(pal.ripple, if (scheduled) android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dpf(20f); setColor(pal.screen); setStroke(dp(1), pal.primary, dpf(6f), dpf(4f))
                } else roundRect(pal.primaryContainer, dpf(20f)))
                setOnClickListener { openStatus(i) }
            }
            content.addView(bubble, lp(WRAP, WRAP).apply { gravity = Gravity.END; topMargin = dp(8); rightMargin = dp(6) })
            val meta = text("", 12f, pal.textSecondary, gravity = Gravity.END)
            if (scheduled) meta.text = tr("Pianificato: {0} · {1} persone", whenLabel(s.at), st.size)
            else meta.text = android.text.SpannableStringBuilder(whenLabel(s.at) + " · ").append(summary(st))
            meta.setOnClickListener { openStatus(i) }
            content.addView(meta, lp(MATCH, WRAP).apply { setMargins(dp(8), dp(4), dp(8), 0) })
            val waiting = st.count { it.waiting }
            if (!scheduled && waiting > 0 && waiting < st.size) content.addView(progress((st.size - waiting).toFloat() / st.size),
                lp(MATCH, dp(5)).apply { setMargins(dp(8), dp(6), dp(8), 0) })
        }
        if (rows.isEmpty()) content.addView(text(tr("Scrivi il primo messaggio: partirà a tutte le persone della lista."), 14f, pal.textSecondary, gravity = Gravity.CENTER)
            .apply { setPadding(dp(24), dp(32), dp(24), 0) })
        if (firstRender) { firstRender = false; scroll.post { scroll.fullScroll(View.FOCUS_DOWN) } }
    }

    private fun progress(f: Float) = hbox(View(this).apply { background = roundRect(pal.green, dpf(3f)) }, View(this)).apply {
        background = roundRect(pal.surfaceVariant, dpf(3f))
        getChildAt(0).layoutParams = lp(0, MATCH, f.coerceIn(0.01f, 1f))
        getChildAt(1).layoutParams = lp(0, MATCH, (1f - f).coerceAtLeast(0.001f))
    }

    private fun renderStatus(list: BroadcastList, row: Pair<BroadcastSend, List<BroadcastStatus>>?) {
        content.removeAllViews()
        if (row == null) return
        val (s, st) = row
        content.addView(text(summary(st), 14f, pal.text).apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = roundRect(pal.surfaceVariant, dpf(14f))
        }, lp(MATCH, WRAP).apply { setMargins(dp(8), 0, dp(8), dp(8)) })
        for (p in st) {
            val c = Contacts.lookup(this, p.address)
            val name = c?.first ?: p.address
            val m = p.msg
            val (label, color, iconRes) = when {
                m == null -> Triple(tr("Messaggio eliminato"), pal.textSecondary, R.drawable.ic_delete)
                p.delivered -> Triple(tr("Consegnato {0}", whenLabel(m.date)), pal.green, R.drawable.ic_check_circle)
                p.failed -> Triple(tr("Non riuscito"), pal.missed, R.drawable.ic_warning)
                m.folder == Folder.QUEUED -> Triple(tr("In coda: {0}", whenLabel(m.date)), pal.textSecondary, R.drawable.ic_schedule_send)
                m.folder == Folder.OUTBOX -> Triple(tr("In invio…"), pal.textSecondary, R.drawable.ic_send)
                else -> Triple(tr("Inviato, in attesa di conferma"), pal.textSecondary, R.drawable.ic_check)
            }
            val avatar = ImageView(this).apply { setAvatar(c?.first, NativeCore.threadKey(p.address, Country.code(this@BroadcastActivity)), c?.second) }
            val nameRow = hbox(text(name, 15f, pal.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            if (m?.e2e == true) nameRow.addView(icon(R.drawable.ic_lock, pal.green, 14), LinearLayout.LayoutParams(dp(14), dp(14)).apply { leftMargin = dp(6) })
            val col = vbox(nameRow, text(label, 13f, color))
            content.addView(hbox(avatar, col, icon(iconRes, color, 20)).apply {
                avatar.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                col.layoutParams = lp(0, WRAP, 1f).apply { leftMargin = dp(14) }
                setPadding(dp(12), dp(10), dp(12), dp(10))
                // tocco: apre la chat di quella persona
                background = ripple(pal.ripple, null, android.graphics.drawable.ColorDrawable(0xFFFFFFFF.toInt()))
                setOnClickListener {
                    startActivity(Intent(this@BroadcastActivity, ConversationActivity::class.java)
                        .putExtra(ConversationActivity.EXTRA_THREAD, NativeCore.threadKey(p.address, Country.code(this@BroadcastActivity)))
                        .putExtra(ConversationActivity.EXTRA_ADDRESS, p.address)
                        .putExtra(ConversationActivity.EXTRA_FOCUS_ID, m?.id ?: -1L))
                }
            })
        }
        if (st.any { it.failed }) {
            content.addView(hbox(icon(R.drawable.ic_refresh, pal.primary, 20), text(tr("Riprova i non riusciti"), 15f, pal.primary, medium = true)).apply {
                (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = ripple(pal.ripple, null, roundRect(android.graphics.Color.WHITE, dpf(22f)))
                setOnClickListener {
                    val app = applicationContext
                    MsgStore.run(this@BroadcastActivity, { Broadcast.retryFailed(app, list, s) }) { n ->
                        Thread({ Scheduler.sendDue(app) }, "broadcast-retry").start()
                        toast(tr("Nuovo invio a {0} persone", n))
                    }
                }
            }, lp(WRAP, WRAP).apply { gravity = Gravity.END; setMargins(0, dp(12), dp(8), 0) })
        }
    }

    private fun openStatus(i: Int) = startActivity(Intent(this, BroadcastActivity::class.java).putExtra(EXTRA_ID, listId).putExtra(EXTRA_SEND, i))

    // ---------- scrittura e invio ----------

    private fun composer(): View {
        val prefs = Prefs(this)
        val field = EditText(this).apply {
            hint = tr("Messaggio a tutta la lista")
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.text)
            textSize = 16f
            background = null
            maxLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = if (prefs.incognitoKeyboard) EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0
            setPadding(dp(16), dp(12), dp(4), dp(12))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = updateCounter()
            })
        }
        input = field
        val count = text("", 12f, pal.textSecondary, gravity = Gravity.END or Gravity.CENTER_VERTICAL).apply {
            setPadding(dp(6), 0, dp(12), 0)
            visibility = View.GONE
        }
        counter = count
        val pill = hbox(field, count).apply {
            isBaselineAligned = false
            gravity = Gravity.BOTTOM
            background = roundRect(pal.surfaceVariant, dpf(28f))
            minimumHeight = dp(56)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            field.layoutParams = lp(0, WRAP, 1f)
            count.layoutParams = LinearLayout.LayoutParams(WRAP, dp(48))
        }
        val sendBtn = fab(R.drawable.ic_send, pal.primaryContainer, pal.onPrimaryContainer, sizeDp = 56, iconDp = 24) { trySend(null) }.apply {
            contentDescription = tr("Invia")
            elevation = 0f
            setOnLongClickListener {
                if (field.text.isBlank()) toast(tr("Scrivi prima il messaggio"))
                else pickDateTime(tr("Pianifica l'invio"), (System.currentTimeMillis() / 60_000L + 1) * 60_000L, tr("Pianifica"), R.drawable.ic_schedule_send) { trySend(it) }
                true
            }
        }
        return hbox(pill, sendBtn).apply {
            gravity = Gravity.BOTTOM
            pill.layoutParams = lp(0, WRAP, 1f).apply { rightMargin = dp(8) }
            sendBtn.layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            setPadding(dp(8), dp(4), dp(8), dp(8))
        }
    }

    private fun updateCounter() {
        val t = input?.text?.toString().orEmpty()
        val c = if (t.isEmpty()) null else NativeCore.smsCount(t)
        counter?.visibility = if (c == null) View.GONE else View.VISIBLE
        if (c != null) counter?.text = if (c[0] > 1) tr("{0} SMS · {1}", c[0], c[1]) else c[1].toString()
    }

    /** Riepilogo sempre prima dell'invio: quanti cifrati, quanti in chiaro, quanto ci vorrà. */
    private fun trySend(at: Long?) {
        val body = input?.text?.toString()?.trim().orEmpty()
        if (body.isEmpty()) return
        val list = Broadcast.get(this, listId) ?: return
        val members = list.members.toList()
        MsgStore.run(this, { Broadcast.encrypted(this, members) }) { enc ->
            if (isDestroyed) return@run
            val targets = if (list.e2eOnly) members.filter { it in enc } else members
            if (targets.isEmpty()) { toast(tr("Nessuno nella lista ha una chiave E2E")); return@run }
            val encCount = targets.count { it in enc }
            val plain = targets.size - encCount
            val plainParts = NativeCore.smsCount(body)?.get(0) ?: 1
            val encParts = NativeCore.smsCount("A".repeat(E2e.cipherLength(body)))?.get(0) ?: 1
            val total = plain * plainParts + encCount * encParts
            val seconds = (targets.size - 1) * list.pauseSec
            fun line(iconRes: Int, color: Int, t: String) = hbox(icon(iconRes, color, 20), text(t, 15f, pal.text)).apply {
                (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f; leftMargin = dp(14) }
                setPadding(dp(4), dp(7), dp(4), dp(7))
            }
            val box = vbox(text(tr("Inviare a {0} persone?", targets.size), 20f, pal.text).apply { setPadding(dp(4), 0, 0, dp(10)) }).apply {
                setPadding(dp(20), dp(24), dp(20), dp(16))
            }
            if (encCount > 0) box.addView(line(R.drawable.ic_lock, pal.green, tr("{0} cifrati end-to-end", encCount)))
            if (plain > 0) box.addView(line(R.drawable.ic_lock, 0xFFE0A100.toInt(), tr("{0} in chiaro (senza chiave)", plain)))
            if (list.e2eOnly && targets.size < members.size)
                box.addView(line(R.drawable.ic_close, pal.textSecondary, tr("{0} saltati: senza chiave E2E", members.size - targets.size)))
            if (targets.size > 1) box.addView(line(R.drawable.ic_schedule_send, pal.textSecondary,
                tr("Una pausa di {0} s tra gli SMS: circa {1} in tutto", list.pauseSec, durationLabel(seconds))))
            box.addView(line(R.drawable.ic_send, pal.textSecondary, tr("{0} SMS in tutto", total)))
            if (at != null) box.addView(line(R.drawable.ic_schedule_send, pal.primary, tr("Partenza: {0}", whenLabel(at))))
            lateinit var d: AlertDialog
            box.addView(dialogActions(if (at == null) tr("Invia") else tr("Pianifica"), if (at == null) R.drawable.ic_send else R.drawable.ic_schedule_send,
                { d.dismiss() }) { d.dismiss(); doSend(list, body, at) })
            d = AlertDialog.Builder(this).setView(box).showSafe()
        }
    }

    private fun durationLabel(sec: Int) = if (sec < 90) tr("{0} s", sec) else tr("{0} min", (sec + 59) / 60)

    private fun doSend(list: BroadcastList, body: String, at: Long?) {
        val app = applicationContext
        val start = at ?: System.currentTimeMillis()
        val sub = Prefs(this).sendSubId
        MsgStore.run(this, { Broadcast.queue(app, list, body, start, sub) }) { n ->
            if (n <= 0) { toast(tr("Invio non riuscito")); return@run }
            input?.setText("")
            firstRender = true
            Thread({ if (at == null) Scheduler.sendDue(app) else Scheduler.rearm(app) }, "broadcast-send").start()
            if (at != null) toast(tr("Invio pianificato: {0}", whenLabel(at)))
            MsgStore.changed()
        }
    }

    private fun menu() {
        iconMenu(null, listOf(
            MenuEntry(R.drawable.ic_edit, tr("Modifica la lista")) {
                startActivity(Intent(this, BroadcastEditActivity::class.java).putExtra(EXTRA_ID, listId))
            },
            MenuEntry(R.drawable.ic_delete, tr("Elimina la lista")) {
                AlertDialog.Builder(this)
                    .setMessage(tr("Eliminare la lista? I messaggi già inviati restano nelle chat di ognuno."))
                    .setPositiveButton(tr("Elimina")) { _, _ ->
                        Broadcast.update(this) { lists -> lists.removeAll { it.id == listId } }
                        finish()
                    }
                    .setNegativeButton(tr("Annulla"), null).showSafe()
            },
        ))
    }

    companion object {
        const val EXTRA_ID = "broadcast_id"
        const val EXTRA_SEND = "broadcast_send"
    }
}

/** Crea o modifica una lista: nome, destinatari (col lucchetto chi riceve cifrato), pausa, solo E2E. */
class BroadcastEditActivity : BaseActivity() {

    private var editId: String? = null
    private val members = ArrayList<String>()
    private var pauseSec = 5
    private var e2eOnly = false
    private var enc: Set<String> = emptySet()
    private lateinit var name: EditText
    private lateinit var label: TextView
    private lateinit var chips: FlowLayout
    private lateinit var summary: TextView
    private lateinit var pauseValue: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        editId = intent.getStringExtra(BroadcastActivity.EXTRA_ID)
        val existing = editId?.let { Broadcast.get(this, it) }
        if (editId != null && existing == null) { finish(); return }
        if (existing != null) {
            members += existing.members; pauseSec = existing.pauseSec; e2eOnly = existing.e2eOnly
        } else intent.getStringArrayExtra(EXTRA_MEMBERS)?.let { members += it }
        savedInstanceState?.getStringArray(EXTRA_MEMBERS)?.let { members.clear(); members += it }

        val back = barIcon(R.drawable.ic_arrow_back, tr("Indietro")) { finish() }
        val toolbar = hbox(back, text(if (existing == null) tr("Nuova lista broadcast") else tr("Modifica la lista"), 20f, pal.text, medium = true)
            .apply { setPadding(dp(12), 0, 0, 0) }).apply { setPadding(dp(4), dp(12), dp(16), dp(8)) }

        name = EditText(this).apply {
            hint = tr("Nome della lista")
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.text)
            textSize = 16f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            if (Prefs(this@BroadcastEditActivity).incognitoKeyboard) imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            background = roundRect(pal.surfaceVariant, dpf(12f))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setText(existing?.name.orEmpty())
        }
        label = text("", 13f, pal.textSecondary).apply { setPadding(dp(4), dp(16), 0, dp(8)) }
        chips = FlowLayout(this, dp(8))
        summary = text("", 14f, pal.text).apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundRect(pal.surfaceVariant, dpf(14f))
        }
        pauseValue = text("", 14f, pal.textSecondary)
        val pauseRow = hbox(icon(R.drawable.ic_schedule_send, pal.textSecondary), vbox(text(tr("Pausa tra un SMS e l'altro"), 16f, pal.text), pauseValue)).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(16)
            setPadding(dp(4), dp(14), dp(4), dp(14))
            background = ripple(pal.ripple, null, android.graphics.drawable.ColorDrawable(0xFFFFFFFF.toInt()))
            setOnClickListener { choosePause() }
        }
        val sw = Switch(this).apply {
            isChecked = e2eOnly; isClickable = false
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = android.content.res.ColorStateList(states, intArrayOf(pal.primary, if (pal.dark) 0xFF9A9AA0.toInt() else 0xFFFFFFFF.toInt()))
            trackTintList = android.content.res.ColorStateList(states, intArrayOf((pal.primary and 0x00FFFFFF) or 0x80000000.toInt(), if (pal.dark) 0xFF3A3A3E.toInt() else 0xFFC7C7CC.toInt()))
        }
        val e2eRow = hbox(icon(R.drawable.ic_lock, pal.textSecondary), vbox(text(tr("Invia solo a chi ha la chiave E2E"), 16f, pal.text),
            text(tr("Gli altri vengono saltati"), 14f, pal.textSecondary)), sw).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f; leftMargin = dp(16) }
            setPadding(dp(4), dp(14), dp(4), dp(14))
            background = ripple(pal.ripple, null, android.graphics.drawable.ColorDrawable(0xFFFFFFFF.toInt()))
            setOnClickListener { e2eOnly = !e2eOnly; sw.isChecked = e2eOnly; render() }
        }
        val body = vbox(name, label, chips, summary, pauseRow, e2eRow).apply {
            setPadding(dp(16), dp(8), dp(16), dp(16))
            (summary.layoutParams as LinearLayout.LayoutParams).topMargin = dp(16)
            (pauseRow.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        }
        val actions = dialogActions(if (existing == null) tr("Crea lista") else tr("Salva"), R.drawable.ic_check, { finish() }) { save() }
            .apply { setPadding(dp(16), dp(8), dp(16), dp(12)) }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.screen))
        val sc = ScrollView(this).apply { addView(body) }
        setContentView(vbox(toolbar, sc, actions).apply { sc.layoutParams = lp(MATCH, 0, 1f) })
        styleSystemBars(pal.screen, pal.dark)
        render()
        loadEncryption()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArray(EXTRA_MEMBERS, members.toTypedArray())
    }

    private fun loadEncryption() {
        val list = members.toList()
        MsgStore.run(this, { Broadcast.encrypted(this, list) }) { e -> if (!isDestroyed) { enc = e; render() } }
    }

    private fun displayName(address: String) = Contacts.lookup(this, address)?.first ?: address

    private fun render() {
        label.text = tr("Destinatari ({0}) · tocca + per aggiungere", members.size)
        chips.removeAllViews()
        for (m in members.toList()) {
            val shown = displayName(m)
            val chip = hbox(text(shown, 14f, pal.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = dp(180) })
            if (m in enc) chip.addView(icon(R.drawable.ic_lock, pal.green, 14), LinearLayout.LayoutParams(dp(14), dp(14)).apply { leftMargin = dp(6) })
            chip.addView(icon(R.drawable.ic_close, pal.textSecondary, 16).apply { contentDescription = tr("Rimuovi {0}", shown) },
                LinearLayout.LayoutParams(dp(16), dp(16)).apply { leftMargin = dp(6) })
            chip.setPadding(dp(12), dp(6), dp(8), dp(6))
            chip.background = ripple(pal.ripple, roundRect(pal.surfaceVariant, dpf(16f)))
            chip.setOnClickListener { members.remove(m); render() }
            chips.addView(chip, ViewGroup.LayoutParams(WRAP, WRAP))
        }
        val add = hbox(icon(R.drawable.ic_person_add, pal.primary, 18), text(tr("Aggiungi"), 14f, pal.primary, medium = true)).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6)
            setPadding(dp(12), dp(6), dp(14), dp(6))
            background = ripple(pal.ripple, null, roundRect(android.graphics.Color.WHITE, dpf(16f)))
            setOnClickListener { addMembers() }
        }
        chips.addView(add, ViewGroup.LayoutParams(WRAP, WRAP))
        val e = members.count { it in enc }
        val plain = members.filter { it !in enc }
        summary.text = when {
            members.isEmpty() -> tr("Aggiungi almeno una persona.")
            plain.isEmpty() -> tr("Tutti e {0} riceveranno il messaggio cifrato end-to-end.", e)
            e2eOnly -> tr("{0} cifrati end-to-end. {1} senza chiave verranno saltati: {2}", e, plain.size, plain.take(4).joinToString(", ") { displayName(it) } + if (plain.size > 4) "…" else "")
            else -> tr("{0} cifrati end-to-end, {1} in chiaro: {2}", e, plain.size, plain.take(4).joinToString(", ") { displayName(it) } + if (plain.size > 4) "…" else "")
        }
        pauseValue.text = tr("{0} secondi (evita i blocchi dell'operatore)", pauseSec)
    }

    private fun choosePause() {
        val opts = Broadcast.PAUSES
        AlertDialog.Builder(this).setTitle(tr("Pausa tra un SMS e l'altro"))
            .setSingleChoiceItems(opts.map { tr("{0} secondi", it) }.toTypedArray(), opts.indexOf(pauseSec).coerceAtLeast(0)) { d, i ->
                pauseSec = opts[i]; d.dismiss(); render()
            }
            .setNegativeButton(tr("Annulla"), null).showSafe()
    }

    private fun addMembers() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(this, NewMessageActivity::class.java)
            .putExtra(EXTRA_PICK, true).putExtra(EXTRA_MEMBERS, members.toTypedArray()), REQ_PICK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val picked = data?.getStringArrayExtra(EXTRA_MEMBERS) ?: return
        members.clear(); members += picked.take(Broadcast.MAX_MEMBERS)
        render()
        loadEncryption()
    }

    private fun save() {
        val n = name.text.toString().trim()
        if (n.isEmpty()) { toast(tr("Dai un nome alla lista")); return }
        if (members.isEmpty()) { toast(tr("Aggiungi almeno una persona.")); return }
        val id = editId ?: Broadcast.newId()
        val ok = Broadcast.update(this) { lists ->
            val l = lists.firstOrNull { it.id == id }
            if (l == null) lists += BroadcastList(id, n, members.toMutableList(), pauseSec, e2eOnly, mutableListOf())
            else { l.name = n; l.members.clear(); l.members += members; l.pauseSec = pauseSec; l.e2eOnly = e2eOnly }
        }
        if (!ok) { toast(tr("Lista non salvata")); return }
        if (editId == null) startActivity(Intent(this, BroadcastActivity::class.java).putExtra(BroadcastActivity.EXTRA_ID, id))
        finish()
    }

    companion object {
        const val EXTRA_MEMBERS = "broadcast_members"
        const val EXTRA_PICK = "broadcast_pick"
        private const val REQ_PICK = 31
    }
}
