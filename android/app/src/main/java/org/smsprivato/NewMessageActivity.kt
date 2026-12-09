package org.smsprivato

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView

/** Nuovo messaggio: scegli un contatto o scrivi un numero. Riceve anche i testi condivisi da altre app. */
class NewMessageActivity : BaseActivity() {

    private lateinit var query: EditText
    private lateinit var adapter: RowAdapter<Contact>
    private var all: List<Contact> = emptyList()
    private var shared: String? = null
    /** Modalità gruppo: destinatari scelti finora (numero → nome da mostrare). */
    private var groupMode = false
    /** Modalità lista broadcast: si scelgono le persone e poi si dà il nome alla lista. */
    private var broadcastMode = false
    /** Aperta dalla modifica di una lista: restituisce le persone scelte. */
    private var pickForList = false
    private var lists: List<BroadcastList> = emptyList()
    private lateinit var broadcastBtn: View
    private val members = LinkedHashMap<String, String>()
    private lateinit var chipRow: android.widget.HorizontalScrollView
    private lateinit var chips: LinearLayout
    private lateinit var titleView: android.widget.TextView
    private lateinit var groupBtn: View
    private lateinit var nextBtn: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shared = intent.getStringExtra(ConversationActivity.EXTRA_TEXT)
            ?: intent.takeIf { it.action == Intent.ACTION_SEND }?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()

        val back = icon(R.drawable.ic_arrow_back, pal.text).apply {
            contentDescription = tr("Indietro")
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
            setOnClickListener { finish() }
        }
        titleView = text(tr("Nuovo messaggio"), 20f, pal.text, medium = true).apply { setPadding(dp(12), 0, 0, 0) }
        groupBtn = icon(R.drawable.ic_group_add, pal.text).apply {
            contentDescription = tr("Crea gruppo")
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
            setOnClickListener { setGroupMode(true) }
            visibility = if (Prefs(this@NewMessageActivity).mmsEnabled) View.VISIBLE else View.GONE
        }
        broadcastBtn = icon(R.drawable.ic_campaign, pal.text).apply {
            contentDescription = tr("Nuova lista broadcast")
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
            setOnClickListener { setBroadcastMode(true) }
        }
        nextBtn = text(tr("Avanti"), 15f, pal.onPrimary, medium = true, gravity = android.view.Gravity.CENTER).apply {
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = ripple(pal.ripple, roundRect(pal.primary, dpf(20f)))
            setOnClickListener { if (broadcastMode) finishBroadcast() else openGroup() }
            visibility = View.GONE
        }
        val toolbar = hbox(back, titleView, View(this).apply { layoutParams = lp(0, 1, 1f) }, broadcastBtn, groupBtn, nextBtn)
            .apply { setPadding(dp(4), dp(12), dp(16), dp(8)) }
        chips = hbox().apply { setPadding(dp(16), 0, dp(16), dp(8)) }
        chipRow = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
            visibility = View.GONE
        }
        query = EditText(this).apply {
            hint = tr("Nome o numero")
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.text)
            textSize = 16f
            background = null
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            imeOptions = EditorInfo.IME_ACTION_GO or
                (if (Prefs(this@NewMessageActivity).incognitoKeyboard) EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0)
            setPadding(dp(12), 0, dp(4), 0)
            setOnEditorActionListener { _, _, _ -> typedNumber()?.let { pick(it, it) }; true }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = filter()
            })
        }
        val searchBox = hbox(icon(R.drawable.ic_person, pal.textSecondary), query).apply {
            query.layoutParams = lp(0, WRAP, 1f)
            setPadding(dp(16), 0, dp(4), 0)
            minimumHeight = dp(52)
            background = roundRect(pal.surfaceVariant, dpf(28f))
        }
        adapter = RowAdapter(this, pal, emptyList()) { row, c ->
            if (c.id == LIST_ROW) {
                row.avatar.setListAvatar(pal)
                row.title.text = c.name
                row.subtitle.text = c.typeLabel
                row.action.setImageResource(R.drawable.ic_campaign)
            } else {
                row.avatar.background = null
                row.avatar.setPadding(0, 0, 0, 0)
                row.avatar.setAvatar(c.name.takeIf { c.id >= 0 }, c.id.toString(), c.photo)
                row.title.text = c.name
                row.subtitle.text = if (c.typeLabel.isNotEmpty()) "${c.typeLabel} · ${c.number}" else c.number
                row.action.setImageResource(R.drawable.ic_message)
            }
            row.subIcon.visibility = View.GONE
        }
        val list = ListView(this).apply {
            this.adapter = this@NewMessageActivity.adapter
            divider = null
            selector = android.graphics.drawable.ColorDrawable(0)
            isFastScrollEnabled = true
            setOnItemClickListener { _, _, pos, _ ->
                val c = this@NewMessageActivity.adapter.items[pos]
                if (c.id == LIST_ROW) openList(c.number)
                else pick(c.number, if (c.id >= 0) c.name else c.number)
            }
        }
        val card = FrameLayout(this).apply { addView(list) }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.screen))
        setContentView(vbox(toolbar, chipRow, searchBox, card).apply {
            (searchBox.layoutParams as LinearLayout.LayoutParams).setMargins(dp(16), 0, dp(16), dp(8))
            card.layoutParams = lp(MATCH, 0, 1f)
        })
        styleSystemBars(pal.screen, pal.dark)
        // tastiera chiusa finché non si tocca il campo destinatario
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        pickForList = intent.getBooleanExtra(BroadcastEditActivity.EXTRA_PICK, false)
        if (pickForList) {
            intent.getStringArrayExtra(BroadcastEditActivity.EXTRA_MEMBERS)?.forEach { members[it] = Contacts.lookup(this, it)?.first ?: it }
            setBroadcastMode(true)
        }
        Thread {
            lists = Broadcast.all(this)
            val loaded = Contacts.all(this)
            runOnUiThread { if (!isDestroyed) { all = loaded; filter() } }
        }.start()
    }

    /** Il testo è un numero di telefono (almeno 3 cifre, solo cifre e simboli di numerazione)? */
    private fun typedNumber(): String? {
        val q = query.text.toString().trim()
        val digits = q.count { it.isDigit() }
        return q.takeIf { digits >= 3 && it.all { c -> c.isDigit() || c in "+ -()./" } }
    }

    private fun filter() {
        val found = Contacts.search(all, query.text.toString())
        val number = typedNumber()
        // le liste broadcast in cima, solo nel messaggio normale
        val q = foldText(query.text.toString().trim())
        val listRows = if (groupMode || broadcastMode) emptyList() else lists.filter { q.isEmpty() || foldText(it.name).contains(q) }
            .map { Contact(LIST_ROW, it.name, it.id, tr("Lista broadcast · {0} persone", it.members.size), null) }
        adapter.update(listRows + (if (number != null) listOf(Contact(-1, tr("Invia a {0}", number), number, "", null)) + found else found))
    }

    /** Tocco su un contatto o numero: apre la chat, oppure in modalità gruppo o lista lo aggiunge. */
    private fun pick(number: String, label: String) {
        if (!groupMode && !broadcastMode) { openThread(number); return }
        val key = NativeCore.threadKey(number, Country.code(this))
        if (members.keys.any { NativeCore.threadKey(it, Country.code(this)) == key }) return
        val max = if (broadcastMode) Broadcast.MAX_MEMBERS else 20
        if (members.size >= max) { toast(tr("Massimo {0} destinatari", max)); return }
        members[number] = label
        query.setText("")
        renderChips()
    }

    private fun setGroupMode(on: Boolean) {
        groupMode = on
        if (!on) members.clear()
        titleView.text = if (on) tr("Nuovo gruppo") else tr("Nuovo messaggio")
        groupBtn.visibility = if (on || !Prefs(this).mmsEnabled) View.GONE else View.VISIBLE
        broadcastBtn.visibility = if (on) View.GONE else View.VISIBLE
        renderChips()
        filter()
    }

    private fun setBroadcastMode(on: Boolean) {
        broadcastMode = on
        if (!on) members.clear()
        titleView.text = if (on) tr("Lista broadcast") else tr("Nuovo messaggio")
        groupBtn.visibility = if (on || !Prefs(this).mmsEnabled) View.GONE else View.VISIBLE
        broadcastBtn.visibility = if (on) View.GONE else View.VISIBLE
        renderChips()
        filter()
    }

    /** Persone scelte: alla modifica della lista, oppure alla creazione (nome, pausa, solo E2E). */
    private fun finishBroadcast() {
        if (members.isEmpty()) return
        val picked = members.keys.toTypedArray()
        if (pickForList) {
            setResult(RESULT_OK, Intent().putExtra(BroadcastEditActivity.EXTRA_MEMBERS, picked))
        } else {
            startActivity(Intent(this, BroadcastEditActivity::class.java).putExtra(BroadcastEditActivity.EXTRA_MEMBERS, picked))
        }
        finish()
    }

    private fun openList(id: String) {
        startActivity(Intent(this, BroadcastActivity::class.java).putExtra(BroadcastActivity.EXTRA_ID, id))
        finish()
    }

    private fun renderChips() {
        chips.removeAllViews()
        chipRow.visibility = if (groupMode || broadcastMode) View.VISIBLE else View.GONE
        nextBtn.visibility = if ((groupMode && members.size >= 2) || (broadcastMode && members.isNotEmpty())) View.VISIBLE else View.GONE
        if (groupMode && members.isEmpty()) {
            chips.addView(text(tr("Scegli almeno due destinatari"), 14f, pal.textSecondary))
        }
        if (broadcastMode && members.isEmpty()) {
            chips.addView(text(tr("Scegli le persone della lista"), 14f, pal.textSecondary))
        }
        for ((number, label) in members) {
            val chip = hbox(
                text(label, 14f, pal.text),
                icon(R.drawable.ic_close, pal.textSecondary, 18).apply { contentDescription = tr("Rimuovi {0}", label) },
            ).apply {
                setPadding(dp(14), dp(6), dp(10), dp(6))
                (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6)
                background = ripple(pal.ripple, roundRect(pal.surfaceVariant, dpf(16f)))
                setOnClickListener { members.remove(number); renderChips() }
            }
            chips.addView(chip, LinearLayout.LayoutParams(WRAP, WRAP).apply { rightMargin = dp(8) })
        }
        chipRow.post { chipRow.fullScroll(View.FOCUS_RIGHT) }
    }

    /** Apre la chat del gruppo: i messaggi partono come MMS a tutti i destinatari. */
    private fun openGroup() {
        if (members.size < 2) return
        val address = members.keys.joinToString(",")
        startActivity(
            Intent(this, ConversationActivity::class.java)
                .putExtra(ConversationActivity.EXTRA_THREAD, NativeCore.threadKey(address, Country.code(this)))
                .putExtra(ConversationActivity.EXTRA_ADDRESS, address)
                .apply { shared?.let { putExtra(ConversationActivity.EXTRA_TEXT, it) } },
        )
        finish()
    }

    @Deprecated("API di sistema")
    override fun onBackPressed() {
        when {
            pickForList -> @Suppress("DEPRECATION") super.onBackPressed()
            groupMode -> setGroupMode(false)
            broadcastMode -> setBroadcastMode(false)
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    companion object {
        /** Riga dell'elenco che rappresenta una lista broadcast (number = id della lista). */
        private const val LIST_ROW = -2L
    }

    private fun openThread(number: String) {
        val thread = NativeCore.threadKey(number, Country.code(this))
        startActivity(
            Intent(this, ConversationActivity::class.java)
                .putExtra(ConversationActivity.EXTRA_THREAD, thread)
                .putExtra(ConversationActivity.EXTRA_ADDRESS, number)
                .apply { shared?.let { putExtra(ConversationActivity.EXTRA_TEXT, it) } },
        )
        finish()
    }
}
