package org.smsprivato

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.ListView
import android.widget.TextView

/** Messaggi speciali (stella) di tutte le chat, dal più recente. Le chat nascoste non compaiono. */
class StarredActivity : BaseActivity() {

    private class Item(val msg: Msg, val name: String?, val photo: String?)

    private var items: List<Item> = emptyList()
    private lateinit var adapter: RowAdapter<Item>
    private lateinit var empty: TextView
    private var resumed = false
    private val onStoreChange = { if (resumed) reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val back = barIcon(R.drawable.ic_arrow_back, tr("Indietro")) { finish() }
        val heading = text(tr("Messaggi speciali"), 22f, pal.text).apply { setPadding(dp(12), 0, 0, 0) }
        val toolbar = hbox(back, heading).apply { setPadding(dp(4), dp(12), dp(12), dp(8)) }
        adapter = RowAdapter(this, pal, emptyList()) { row, it ->
            val m = it.msg
            row.avatar.background = null
            row.avatar.setPadding(0, 0, 0, 0)
            row.avatar.setAvatar(it.name, m.thread, it.photo)
            val who = if (m.outgoing) tr("Tu") else (it.name ?: m.address)
            row.title.text = who + " · " + DateUtils.formatDateTime(this, m.date, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
            row.subtitle.text = m.preview.ifBlank { "MMS" }.replace('\n', ' ')
            row.subtitle.maxLines = 3
            row.subIcon.visibility = View.GONE
            row.action.setImageResource(R.drawable.ic_star)
            row.action.imageTintList = android.content.res.ColorStateList.valueOf(pal.primary)
            row.action.contentDescription = tr("Togli la stella")
            row.action.setOnClickListener { unstar(m) }
        }
        val list = ListView(this).apply {
            this.adapter = this@StarredActivity.adapter
            divider = null
            selector = android.graphics.drawable.ColorDrawable(0)
            setOnItemClickListener { _, _, pos, _ -> open(items[pos].msg) }
            setOnItemLongClickListener { _, _, pos, _ -> menu(items[pos].msg); true }
        }
        empty = text(tr("Nessun messaggio speciale.\nTieni premuto un messaggio in una chat e tocca la stella per ritrovarlo qui."),
            16f, pal.textSecondary, gravity = Gravity.CENTER).apply {
            setPadding(dp(32), dp(48), dp(32), 0)
            visibility = View.GONE
        }
        val content = android.widget.FrameLayout(this).apply {
            addView(list)
            addView(empty, android.widget.FrameLayout.LayoutParams(MATCH, WRAP))
        }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.screen))
        setContentView(vbox(toolbar, content).apply { content.layoutParams = lp(MATCH, 0, 1f) })
        styleSystemBars(pal.screen, pal.dark)
        MsgStore.addListener(onStoreChange)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        reload()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        MsgStore.removeListener(onStoreChange)
        super.onDestroy()
    }

    private fun reload() {
        MsgStore.run(this, {
            MsgStore.starred().filter { !ThreadPrefs.isHidden(this, it.thread) }.map { m ->
                val c = Contacts.lookup(this, m.address)
                Item(m, c?.first?.takeIf { it.isNotBlank() }, c?.second)
            }
        }) { list ->
            if (isDestroyed) return@run
            items = list
            adapter.update(list)
            empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun open(m: Msg) {
        // per i gruppi l'indirizzo della chat è l'elenco dei partecipanti (come nelle notifiche)
        startActivity(Intent(this, ConversationActivity::class.java)
            .putExtra(ConversationActivity.EXTRA_THREAD, m.thread)
            .putExtra(ConversationActivity.EXTRA_ADDRESS, if (m.thread.contains(',')) m.thread else m.address)
            .putExtra(ConversationActivity.EXTRA_FOCUS_ID, m.id))
    }

    private fun unstar(m: Msg) {
        MsgStore.write(this, { NativeCore.storeSetStarred(m.id, false) })
    }

    private fun menu(m: Msg) {
        iconMenu(null, listOf(
            MenuEntry(R.drawable.ic_message, tr("Apri nella chat")) { open(m) },
            MenuEntry(R.drawable.ic_copy, tr("Copia testo")) {
                val clip = android.content.ClipData.newPlainText("sms", m.body)
                clip.description.extras = android.os.PersistableBundle().apply { putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true) }
                getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(clip)
                if (android.os.Build.VERSION.SDK_INT < 33) toast(tr("Copiato"))
            },
            MenuEntry(R.drawable.ic_star_border, tr("Togli la stella")) { unstar(m) },
        ))
    }
}
