package org.smsprivato

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
        val toolbar = hbox(back, text(tr("Nuovo messaggio"), 20f, pal.text, medium = true).apply { setPadding(dp(12), 0, 0, 0) })
            .apply { setPadding(dp(4), dp(12), dp(16), dp(8)) }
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
            setOnEditorActionListener { _, _, _ -> typedNumber()?.let { openThread(it) }; true }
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
            row.avatar.setAvatar(c.name.takeIf { c.id >= 0 }, c.id.toString(), c.photo)
            row.title.text = c.name
            row.subtitle.text = if (c.typeLabel.isNotEmpty()) "${c.typeLabel} · ${c.number}" else c.number
            row.subIcon.visibility = View.GONE
            row.action.setImageResource(R.drawable.ic_message)
        }
        val list = ListView(this).apply {
            this.adapter = this@NewMessageActivity.adapter
            divider = null
            selector = android.graphics.drawable.ColorDrawable(0)
            isFastScrollEnabled = true
            setOnItemClickListener { _, _, pos, _ -> openThread(this@NewMessageActivity.adapter.items[pos].number) }
        }
        val card = FrameLayout(this).apply { addView(list) }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.screen))
        setContentView(vbox(toolbar, searchBox, card).apply {
            (searchBox.layoutParams as LinearLayout.LayoutParams).setMargins(dp(16), 0, dp(16), dp(8))
            card.layoutParams = lp(MATCH, 0, 1f)
        })
        styleSystemBars(pal.screen, pal.dark)
        // tastiera subito aperta sul campo destinatario
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        query.requestFocus()
        query.postDelayed({
            if (!isDestroyed) getSystemService(InputMethodManager::class.java)?.showSoftInput(query, InputMethodManager.SHOW_IMPLICIT)
        }, 150)
        Thread {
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
        adapter.update(if (number != null) listOf(Contact(-1, tr("Invia a {0}", number), number, "", null)) + found else found)
    }

    private fun openThread(number: String) {
        val thread = NativeCore.threadKey(number, Country.code(this))
        startActivity(
            Intent(this, ConversationActivity::class.java)
                .putExtra(ConversationActivity.EXTRA_THREAD, thread)
                .putExtra(ConversationActivity.EXTRA_ADDRESS, number)
                .putExtra(ConversationActivity.EXTRA_COMPOSE, true)
                .apply { shared?.let { putExtra(ConversationActivity.EXTRA_TEXT, it) } },
        )
        finish()
    }
}
