package org.smsprivato

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PersistableBundle
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.util.Linkify
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Una conversazione: messaggi a fumetto e campo per scrivere, con contatore delle parti SMS. */
class ConversationActivity : BaseActivity() {

    private var thread = ""
    private var address = ""
    private var focusId = -1L
    private var msgs: List<Msg> = emptyList()
    private lateinit var adapter: MsgAdapter
    private lateinit var list: ListView
    private lateinit var input: EditText
    private lateinit var counter: TextView
    private lateinit var simChip: TextView
    private lateinit var attachBtn: View
    private lateinit var nameView: TextView
    private lateinit var avatar: ImageView
    private var subs: List<SubscriptionInfo> = emptyList()
    private var subId = -1
    private var resumed = false
    private val onStoreChange = { if (resumed) reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!readIntent(intent)) { finish(); return }
        val prefs = Prefs(this)

        val back = toolbarIcon(R.drawable.ic_arrow_back, tr("Indietro")) { finish() }
        avatar = ImageView(this)
        nameView = text("", 18f, pal.text, medium = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val call = toolbarIcon(R.drawable.ic_call, tr("Chiama")) {
            launch(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", address, null)))
        }
        val more = toolbarIcon(R.drawable.ic_more_vert, tr("Altre opzioni")) { menu() }
        val toolbar = hbox(back, avatar, nameView, call, more).apply {
            setPadding(dp(4), dp(12), dp(4), dp(8))
            avatar.layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { leftMargin = dp(4); rightMargin = dp(12) }
            nameView.layoutParams = lp(0, WRAP, 1f)
            if (address.any { it.isLetter() }) call.visibility = View.GONE
        }

        adapter = MsgAdapter()
        list = ListView(this).apply {
            this.adapter = this@ConversationActivity.adapter
            divider = null
            selector = android.graphics.drawable.ColorDrawable(0)
            isStackFromBottom = true
            transcriptMode = AbsListView.TRANSCRIPT_MODE_NORMAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            clipToPadding = false
            setOnItemLongClickListener { _, _, pos, _ -> messageMenu(msgs[pos]); true }
            setOnItemClickListener { _, _, pos, _ -> msgs[pos].takeIf { it.folder == Folder.FAILED }?.let { retry(it) } }
        }
        val card = FrameLayout(this).apply { addView(list) }

        input = EditText(this).apply {
            hint = tr("Messaggio SMS")
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.text)
            textSize = 16f
            background = null
            maxLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = if (prefs.incognitoKeyboard) EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0
            setPadding(dp(16), dp(10), dp(8), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = updateCounter()
            })
            if (prefs.enterSends) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                imeOptions = imeOptions or EditorInfo.IME_ACTION_SEND
                setOnEditorActionListener { _, action, ev ->
                    if (action == EditorInfo.IME_ACTION_SEND || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { send(); true } else false
                }
            }
        }
        counter = text("", 12f, pal.textSecondary, gravity = Gravity.END).apply { setPadding(dp(16), 0, dp(8), dp(4)) }
        simChip = text("", 12f, pal.primary, medium = true, gravity = Gravity.CENTER).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = ripple(pal.ripple, roundRect(if (pal.dark) 0x26FFFFFF else 0x14000000, dpf(12f)))
            visibility = View.GONE
            setOnClickListener { pickSim() }
        }
        infoRow = hbox(simChip, View(this), counter).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
            setPadding(dp(12), 0, 0, 0)
            visibility = View.GONE
        }
        // barra compatta su una riga: cresce solo con il testo (max 6 righe)
        val field = vbox(input, infoRow).apply {
            background = roundRect(pal.surfaceVariant, dpf(24f))
            minimumHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
        }
        val sendBtn = fab(R.drawable.ic_send, pal.primary, pal.onPrimary, sizeDp = 48, iconDp = 22) { send() }.apply {
            contentDescription = tr("Invia")
            elevation = 0f
        }
        attachBtn = toolbarIcon(R.drawable.ic_image, tr("Allega una foto")) { pickAttachment() }.apply {
            visibility = View.GONE
        }
        val compose = hbox(attachBtn, field, sendBtn).apply {
            gravity = Gravity.BOTTOM
            field.layoutParams = lp(0, WRAP, 1f).apply { rightMargin = dp(8) }
            sendBtn.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }

        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.screen))
        setContentView(vbox(toolbar, card, compose).apply {
            card.layoutParams = lp(MATCH, 0, 1f)
        })
        styleSystemBars(pal.screen, pal.dark)
        loadSims()
        showHeader()
        MsgStore.addListener(onStoreChange)
        restoreDraft()
        if (composeRequested) showKeyboard()
    }

    /** Tastiera aperta subito con il cursore nel campo (nuovo messaggio o conversazione vuota). */
    private fun showKeyboard() {
        input.requestFocus()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        input.postDelayed({
            if (!isDestroyed && input.hasFocus()) {
                getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }, 150)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        saveDraft()
        input.setText("")
        if (readIntent(intent)) { showHeader(); restoreDraft(); reload(); if (composeRequested) showKeyboard() }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Notifier.cancel(this, thread)
        reload()
    }

    override fun onPause() {
        resumed = false
        saveDraft()
        super.onPause()
    }

    override fun onDestroy() {
        MsgStore.removeListener(onStoreChange)
        super.onDestroy()
    }

    /** Conversazione da notifica/elenco, oppure da un link sms:/smsto: di un'altra app. */
    private fun readIntent(i: Intent): Boolean {
        val data = i.data
        val fromLink = data?.scheme in setOf("sms", "smsto", "mms", "mmsto")
        if (fromLink) {
            // più destinatari (separati da , o ;) non sono ancora supportati: si usa il primo
            address = Uri.decode(data!!.schemeSpecificPart.substringBefore('?')).split(',', ';').firstOrNull()?.trim().orEmpty()
            thread = NativeCore.threadKey(address, Country.code(this))
            val body = i.getStringExtra("sms_body") ?: i.getStringExtra(Intent.EXTRA_TEXT)
                ?: data.query?.removePrefix("body=")?.let { Uri.decode(it) }
            if (!body.isNullOrEmpty()) pendingText = body
        } else {
            thread = i.getStringExtra(EXTRA_THREAD) ?: return false
            address = i.getStringExtra(EXTRA_ADDRESS) ?: thread
            i.getStringExtra(EXTRA_TEXT)?.let { pendingText = it }
        }
        focusId = i.getLongExtra(EXTRA_FOCUS_ID, -1)
        composeRequested = fromLink || i.getBooleanExtra(EXTRA_COMPOSE, false) || pendingText != null
        return address.isNotBlank()
    }

    private var pendingText: String? = null
    private var composeRequested = false
    private var keyboardShownForEmpty = false
    private lateinit var infoRow: LinearLayout

    private fun showHeader() {
        Thread {
            val c = Contacts.lookup(this, address)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                nameView.text = c?.first?.takeIf { it.isNotBlank() } ?: address
                avatar.setAvatar(c?.first, thread, c?.second, 36)
            }
        }.start()
    }

    private fun reload() {
        val t = thread
        MsgStore.run(this, {
            NativeCore.storeMarkThreadRead(t)
            MsgStore.messages(t).filter { it.folder != Folder.DRAFT }
        }) { result ->
            if (isDestroyed || t != thread) return@run
            val grew = result.size > msgs.size
            msgs = result
            adapter.notifyDataSetChanged()
            // conversazione ancora vuota: si scrive subito
            if (result.isEmpty() && !keyboardShownForEmpty) { keyboardShownForEmpty = true; showKeyboard() }
            if (focusId >= 0) {
                val pos = msgs.indexOfFirst { it.id == focusId }
                if (pos >= 0) list.setSelection(pos)
                focusId = -1
            } else if (grew) list.setSelection(msgs.size - 1)
        }
    }

    // ---------- bozze (anche loro nell'archivio cifrato) ----------

    private fun restoreDraft() {
        val t = thread
        val preset = pendingText
        pendingText = null
        MsgStore.run(this, {
            MsgStore.messages(t).lastOrNull { it.folder == Folder.DRAFT }?.body ?: ""
        }) { draft ->
            val text = preset ?: draft
            if (text.isNotEmpty() && input.text.isEmpty()) { input.setText(text); input.setSelection(text.length) }
        }
    }

    /** La bozza sostituisce quella precedente; campo vuoto = nessuna bozza. */
    private fun saveDraft() {
        if (!::input.isInitialized) return
        val text = input.text.toString()
        val a = address
        val t = thread
        val sub = subId
        MsgStore.write(this, {
            MsgStore.messages(t).filter { it.folder == Folder.DRAFT }.forEach { NativeCore.storeDelete(it.id) }
            if (text.isNotBlank()) MsgStore.insert(this, a, text, System.currentTimeMillis(), Folder.DRAFT, true, sub, Status.NONE)
        })
    }

    // ---------- invio ----------

    private fun send() {
        val text = input.text.toString()
        if (text.isBlank()) return
        if (!App.isDefaultSmsApp(this)) {
            AlertDialog.Builder(this)
                .setMessage(tr("Per inviare SMS, SMS Privato deve essere l'app SMS predefinita."))
                .setPositiveButton(tr("Imposta")) { _, _ ->
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                }
                .setNegativeButton(tr("Annulla"), null).show()
            return
        }
        if (subs.size > 1 && subId < 0 && Prefs(this).sendSubId < 0) { pickSim { send() }; return }
        input.setText("")
        val a = address
        val sub = if (subId >= 0) subId else Prefs(this).sendSubId
        Thread({ SmsSender.send(applicationContext, a, text, sub); runOnUiThread { MsgStore.changed() } }, "sms-send").start()
    }

    private fun retry(m: Msg) {
        AlertDialog.Builder(this)
            .setMessage(tr("Messaggio non inviato. Riprovare?"))
            .setPositiveButton(tr("Riprova")) { _, _ -> Thread { SmsSender.retry(applicationContext, m); runOnUiThread { MsgStore.changed() } }.start() }
            .setNegativeButton(tr("Annulla"), null).show()
    }

    private fun updateCounter() {
        val text = input.text.toString()
        val c = if (text.isEmpty()) null else NativeCore.smsCount(text)
        counter.text = when {
            c == null -> ""
            c[0] > 1 -> tr("{0} SMS · {1}", c[0], c[1])
            c[1] <= 20 -> c[1].toString()
            else -> ""
        }
        updateInfoRow()
    }

    private fun updateInfoRow() {
        infoRow.visibility = if (simChip.visibility == View.VISIBLE || counter.text.isNotEmpty()) View.VISIBLE else View.GONE
    }

    /** Allegati (MMS): attivato quando il supporto MMS è disponibile. */
    private fun pickAttachment() = Unit

    // ---------- doppia SIM ----------

    private fun loadSims() {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
        subs = runCatching { getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty() }.getOrDefault(emptyList())
        if (subs.size > 1) {
            simChip.visibility = View.VISIBLE
            val pref = Prefs(this).sendSubId
            subId = subs.firstOrNull { it.subscriptionId == pref }?.subscriptionId ?: -1
            updateSimChip()
            updateInfoRow()
        }
    }

    private fun updateSimChip() {
        val s = subs.firstOrNull { it.subscriptionId == subId }
        simChip.text = s?.let { "SIM ${it.simSlotIndex + 1} · ${it.displayName}" } ?: tr("Scegli SIM")
    }

    private fun pickSim(then: (() -> Unit)? = null) {
        val labels = subs.map { "SIM ${it.simSlotIndex + 1} · ${it.displayName}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle(tr("Invia con"))
            .setItems(labels) { _, i -> subId = subs[i].subscriptionId; updateSimChip(); then?.invoke() }
            .setNegativeButton(tr("Annulla"), null).show()
    }

    // ---------- menu ----------

    private fun toolbarIcon(res: Int, desc: String, onClick: () -> Unit) = icon(res, pal.text).apply {
        contentDescription = desc
        setPadding(dp(12), dp(12), dp(12), dp(12))
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
        setOnClickListener { onClick() }
    }

    private fun menu() {
        val entries = mutableListOf<MenuEntry>()
        val numeric = address.none { it.isLetter() }
        if (numeric && Contacts.lookup(this, address) == null) entries += MenuEntry(R.drawable.ic_person_add, tr("Aggiungi ai contatti")) {
            launch(Intent(Intent.ACTION_INSERT, android.provider.ContactsContract.Contacts.CONTENT_URI)
                .putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, address))
        }
        entries += MenuEntry(R.drawable.ic_copy, tr("Copia numero")) { copy(address, false) }
        entries += MenuEntry(R.drawable.ic_report, tr("Sposta nello spam")) {
            MsgStore.write(this, { NativeCore.storeSetThreadSpam(thread, true) }) { finish() }
        }
        if (numeric && Blocked.available(this)) entries += MenuEntry(R.drawable.ic_block, tr("Blocca numero")) {
            if (Blocked.add(this, address)) toast(tr("Numero bloccato: non riceverai più messaggi e chiamate"))
        }
        entries += MenuEntry(R.drawable.ic_delete, tr("Elimina conversazione")) { confirmDeleteThread(this, thread) { finish() } }
        iconMenu(null, entries)
    }

    private fun messageMenu(m: Msg) {
        val entries = mutableListOf(MenuEntry(R.drawable.ic_copy, tr("Copia testo")) { copy(m.body, false) })
        NativeCore.otpCode(m.body)?.let { code -> entries += MenuEntry(R.drawable.ic_key, tr("Copia codice {0}", code)) { copy(code, true) } }
        if (m.folder == Folder.FAILED) entries += MenuEntry(R.drawable.ic_refresh, tr("Riprova")) { retry(m) }
        entries += MenuEntry(R.drawable.ic_forward, tr("Inoltra")) {
            startActivity(Intent(this, NewMessageActivity::class.java).putExtra(EXTRA_TEXT, m.body))
        }
        entries += MenuEntry(R.drawable.ic_info, tr("Dettagli")) { details(m) }
        entries += MenuEntry(R.drawable.ic_delete, tr("Elimina")) {
            AlertDialog.Builder(this).setMessage(tr("Eliminare questo messaggio?"))
                .setPositiveButton(tr("Elimina")) { _, _ -> MsgStore.write(this, { NativeCore.storeDelete(m.id) }) }
                .setNegativeButton(tr("Annulla"), null).show()
        }
        iconMenu(null, entries)
    }

    private fun details(m: Msg) {
        val date = DateUtils.formatDateTime(this, m.date, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR)
        val parts = NativeCore.smsCount(m.body)?.get(0) ?: 1
        val sim = subs.firstOrNull { it.subscriptionId == m.subId }?.let { "\n" + tr("SIM: {0}", it.simSlotIndex + 1) } ?: ""
        val status = statusLabel(m)?.let { "\n" + tr("Stato: {0}", it) } ?: ""
        AlertDialog.Builder(this).setTitle(tr("Dettagli"))
            .setMessage((if (m.outgoing) tr("A: {0}", m.address) else tr("Da: {0}", m.address)) + "\n" + date + "\n" + tr("Parti SMS: {0}", parts) + sim + status)
            .setPositiveButton(tr("Chiudi"), null).show()
    }

    private fun copy(text: String, sensitive: Boolean) {
        val clip = ClipData.newPlainText("sms", text)
        if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        if (android.os.Build.VERSION.SDK_INT < 33) toast(tr("Copiato"))
    }

    private fun statusLabel(m: Msg): String? = when {
        m.folder == Folder.OUTBOX || m.folder == Folder.QUEUED -> tr("In invio…")
        m.folder == Folder.FAILED -> tr("Non inviato · tocca per riprovare")
        m.folder == Folder.SENT && m.status == Status.COMPLETE -> tr("Consegnato")
        m.folder == Folder.SENT && m.status == Status.FAILED -> tr("Consegna non riuscita")
        else -> null
    }

    // ---------- fumetti ----------

    private inner class MsgAdapter : BaseAdapter() {
        override fun getCount() = msgs.size
        override fun getItem(p: Int) = msgs[p]
        override fun getItemId(p: Int) = msgs[p].id
        override fun getView(p: Int, convertView: View?, parent: ViewGroup?): View {
            val v = (convertView as? Bubble) ?: Bubble()
            val m = msgs[p]
            val prev = msgs.getOrNull(p - 1)
            val next = msgs.getOrNull(p + 1)
            val newDay = prev == null || !sameDay(prev.date, m.date)
            // fumetti dello stesso mittente a meno di 2 minuti l'uno dall'altro formano un gruppo
            fun joined(a: Msg?, b: Msg?) = a != null && b != null && a.outgoing == b.outgoing &&
                kotlin.math.abs(b.date - a.date) < 120_000 && sameDay(a.date, b.date)
            v.bind(m, newDay, joinedAbove = !newDay && joined(prev, m), joinedBelow = joined(m, next))
            return v
        }
    }

    private fun sameDay(a: Long, b: Long): Boolean {
        val ca = java.util.Calendar.getInstance().apply { timeInMillis = a }
        val cb = java.util.Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR) &&
            ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR)
    }

    private inner class Bubble : LinearLayout(this@ConversationActivity) {
        private val day = text("", 12f, pal.textSecondary, medium = true, gravity = Gravity.CENTER)
        private val body = text("", textSizeSp(), pal.text)
        private val meta = text("", 11f, pal.textSecondary)

        init {
            orientation = VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
            day.setPadding(0, dp(12), 0, dp(8))
            addView(day, lp(MATCH, WRAP))
            body.setPadding(dp(14), dp(9), dp(14), dp(9))
            body.setTextIsSelectable(false)
            body.autoLinkMask = Linkify.WEB_URLS or Linkify.PHONE_NUMBERS or Linkify.EMAIL_ADDRESSES
            body.linksClickable = true
            addView(body, lp(WRAP, WRAP))
            meta.setPadding(dp(8), dp(2), dp(8), dp(4))
            addView(meta, lp(WRAP, WRAP))
        }

        fun bind(m: Msg, newDay: Boolean, joinedAbove: Boolean, joinedBelow: Boolean) {
            day.visibility = if (newDay) View.VISIBLE else View.GONE
            if (newDay) day.text = DateUtils.formatDateTime(context, m.date, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY)
            body.text = m.body
            val mine = m.outgoing
            val failed = m.folder == Folder.FAILED
            val fg = when {
                failed -> 0xFFFFFFFF.toInt()
                mine -> pal.onPrimaryContainer
                else -> pal.text
            }
            body.setTextColor(fg)
            body.setLinkTextColor(fg)
            // angoli come nelle app Material: più stretti sul lato del mittente dove il gruppo continua
            val big = dpf(20f); val small = dpf(4f)
            val top = if (joinedAbove) small else big
            val bottom = if (joinedBelow) small else big
            val radii = if (mine) floatArrayOf(big, big, top, top, bottom, bottom, big, big)
            else floatArrayOf(top, top, big, big, big, big, bottom, bottom)
            body.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadii = radii
                setColor(when {
                    failed -> pal.red
                    mine -> pal.primaryContainer
                    else -> pal.surfaceVariant
                })
            }
            body.maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
            val status = statusLabel(m)
            val time = DateUtils.formatDateTime(context, m.date, DateUtils.FORMAT_SHOW_TIME)
            meta.visibility = if (!joinedBelow || status != null) View.VISIBLE else View.GONE
            meta.text = status?.let { "$time · $it" } ?: time
            meta.setTextColor(if (failed) pal.red else pal.textSecondary)
            setPadding(dp(4), if (joinedAbove) dp(1) else dp(4), dp(4), if (joinedBelow) dp(1) else dp(2))
            val g = if (mine) Gravity.END else Gravity.START
            (body.layoutParams as LayoutParams).gravity = g
            (meta.layoutParams as LayoutParams).gravity = g
            body.requestLayout()
        }
    }

    private fun textSizeSp() = when (Prefs(this).textSize) { 0 -> 14f; 2 -> 19f; else -> 16f }

    companion object {
        const val EXTRA_THREAD = "thread"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_FOCUS_ID = "focus_id"
        const val EXTRA_TEXT = "text"
        const val EXTRA_COMPOSE = "compose"
    }
}
