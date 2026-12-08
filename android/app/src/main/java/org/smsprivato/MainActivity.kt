package org.smsprivato

import android.Manifest
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Una riga dell'elenco: conversazione (o messaggio trovato dalla ricerca) con nome già risolto. */
class ThreadItem(val info: ThreadInfo, val name: String?, val photo: String?, val match: Msg? = null)

/**
 * Schermata principale, con lo stesso stile del dialer: titolo grande, barra di ricerca,
 * schede Conversazioni / Non letti / Spam e pulsante per scrivere un nuovo messaggio.
 */
class MainActivity : BaseActivity() {

    private lateinit var search: EditText
    private lateinit var title: TextView
    private lateinit var tabs: List<LinearLayout>
    private lateinit var adapter: ThreadAdapter
    private lateinit var empty: TextView
    private lateinit var banner: LinearLayout
    private var currentTab = 0
    private var items: List<ThreadItem> = emptyList()
    private var createdAnim = Anim.level
    private var resumed = false
    private var roleAsked = false
    private var permsAsked = false
    private val onStoreChange = { if (resumed) reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        val column = vbox()
        title = text(tr("Messaggi"), 34f, pal.text, gravity = Gravity.CENTER)
        column.addView(title, lp(MATCH, dp(150)))
        column.addView(searchBar(), lp(MATCH, WRAP).apply { setMargins(dp(16), dp(12), dp(16), dp(8)) })
        banner = roleBanner()
        column.addView(banner, lp(MATCH, WRAP).apply { setMargins(dp(12), dp(4), dp(12), dp(4)) })

        adapter = ThreadAdapter()
        val list = ListView(this).apply {
            this.adapter = this@MainActivity.adapter
            divider = null
            selector = android.graphics.drawable.ColorDrawable(0)
            setPadding(0, dp(4), 0, dp(88))
            clipToPadding = false
            setOnItemClickListener { _, _, pos, _ -> open(items[pos]) }
            setOnItemLongClickListener { _, v, pos, _ ->
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                threadMenu(items[pos]); true
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, state: Int) {
                    if (state != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) hideKeyboard()
                }
                override fun onScroll(v: AbsListView?, a: Int, b: Int, c: Int) {}
            })
        }
        empty = text("", 16f, pal.textSecondary, gravity = Gravity.CENTER).apply { setPadding(dp(32), 0, dp(32), dp(80)) }
        val content = FrameLayout(this).apply {
            background = roundRect(pal.card, dpf(26f))
            clipToOutline = true
            addView(list)
            addView(empty, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        column.addView(content, lp(MATCH, 0, 1f).apply { setMargins(dp(12), dp(4), dp(12), dp(8)) })
        column.addView(bottomNavigation())
        root.addView(column)
        root.addView(fab(R.drawable.ic_edit, pal.primary, pal.onPrimary) { newMessage() }.apply {
            contentDescription = tr("Nuovo messaggio")
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, dp(16), dp(88))
            }
        })
        setContentView(root)
        selectTab(0)
        MsgStore.addListener(onStoreChange)
        CrashReporter.showIfAny(this)
    }

    override fun onResume() {
        super.onResume()
        if (createdAnim != Anim.level) { recreate(); return }
        resumed = true
        ensureRoleAndPermissions()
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

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (search.text.isNotEmpty()) search.setText("") else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------- dati ----------

    private var loadSeq = 0

    private fun reload() {
        val seq = ++loadSeq
        val q = search.text.toString().trim()
        val tab = currentTab
        MsgStore.run(this, {
            if (q.isNotEmpty()) searchItems(q) else {
                val list = MsgStore.threads(spam = tab == 2).let { t -> if (tab == 1) t.filter { it.unread > 0 } else t }
                list.map { t -> Contacts.lookup(this, t.address).let { c -> ThreadItem(t, c?.first, c?.second) } }
            }
        }, failed = { if (seq == loadSeq && !isDestroyed) show(emptyList(), q, tab) }) { result ->
            if (seq == loadSeq && !isDestroyed) show(result, q, tab)
        }
    }

    private fun show(result: List<ThreadItem>, q: String, tab: Int) {
        items = result
        adapter.notifyDataSetChanged()
        empty.text = when {
            MsgStore.lastError != null -> tr("L'archivio cifrato non si è aperto: {0}", MsgStore.lastError)
            q.isNotEmpty() -> tr("Nessun risultato")
            tab == 1 -> tr("Nessun messaggio da leggere")
            tab == 2 -> tr("Nessun messaggio nello spam.\nQui finiscono i messaggi fermati dal filtro.")
            else -> tr("Nessuna conversazione.\nTocca la matita per scrivere un messaggio.")
        }
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    /** Ricerca: conversazioni il cui contatto corrisponde, poi i messaggi che contengono il testo (in Rust). */
    private fun searchItems(q: String): List<ThreadItem> {
        val low = foldText(q)
        val threads = (MsgStore.threads(false) + MsgStore.threads(true)).associateBy { it.thread }
        val byName = threads.values.mapNotNull { t ->
            val c = Contacts.lookup(this, t.address)
            val name = c?.first
            if ((name != null && foldText(name).contains(low)) || t.address.contains(q)) ThreadItem(t, name, c?.second) else null
        }
        val byText = MsgStore.search(q).mapNotNull { m ->
            val t = threads[m.thread] ?: return@mapNotNull null
            val c = Contacts.lookup(this, m.address)
            ThreadItem(t, c?.first, c?.second, match = m)
        }
        return byName + byText
    }

    private fun open(item: ThreadItem) {
        hideKeyboard()
        startActivity(
            Intent(this, ConversationActivity::class.java)
                .putExtra(ConversationActivity.EXTRA_THREAD, item.info.thread)
                .putExtra(ConversationActivity.EXTRA_ADDRESS, item.info.address)
                .putExtra(ConversationActivity.EXTRA_FOCUS_ID, item.match?.id ?: -1L),
        )
    }

    private fun newMessage() = startActivity(Intent(this, NewMessageActivity::class.java))

    private fun threadMenu(item: ThreadItem) {
        val t = item.info
        val spam = currentTab == 2
        val entries = mutableListOf<MenuEntry>()
        if (t.unread > 0) entries += MenuEntry(R.drawable.ic_check, tr("Segna come letto")) {
            MsgStore.write(this, { NativeCore.storeMarkThreadRead(t.thread) }) { Notifier.cancel(this, t.thread) }
        }
        entries += if (spam) MenuEntry(R.drawable.ic_verified_user, tr("Non è spam")) {
            MsgStore.write(this, { NativeCore.storeSetThreadSpam(t.thread, false) })
        } else MenuEntry(R.drawable.ic_report, tr("Sposta nello spam")) {
            MsgStore.write(this, { NativeCore.storeSetThreadSpam(t.thread, true) }) { Notifier.cancel(this, t.thread) }
        }
        if (Blocked.available(this) && t.address.none { it.isLetter() }) entries += MenuEntry(R.drawable.ic_block, tr("Blocca numero")) {
            if (Blocked.add(this, t.address)) toast(tr("Numero bloccato: non riceverai più messaggi e chiamate"))
        }
        entries += MenuEntry(R.drawable.ic_delete, tr("Elimina conversazione")) { confirmDeleteThread(this, t.thread) { reload() } }
        iconMenu(item.name ?: t.address, entries)
    }

    // ---------- barra di ricerca ----------

    private fun searchBar(): View {
        search = EditText(this).apply {
            hint = tr("Cerca nei messaggi")
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.text)
            textSize = 16f
            background = null
            isSingleLine = true
            setPadding(dp(12), 0, dp(4), 0)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or
                (if (Prefs(this@MainActivity).incognitoKeyboard) android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = reload()
            })
        }
        val more = icon(R.drawable.ic_more_vert, pal.textSecondary).apply {
            contentDescription = tr("Altre opzioni")
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
            setOnClickListener { overflow() }
        }
        return hbox(icon(R.drawable.ic_search, pal.textSecondary), search, more).apply {
            search.layoutParams = lp(0, WRAP, 1f)
            setPadding(dp(16), 0, dp(4), 0)
            minimumHeight = dp(48)
            background = roundRect(pal.surface, dpf(24f))
        }
    }

    private fun overflow() {
        iconMenu(null, listOf(
            MenuEntry(R.drawable.ic_check_circle, tr("Segna tutto come letto")) {
                MsgStore.write(this, { MsgStore.threads(false).filter { it.unread > 0 }.forEach { NativeCore.storeMarkThreadRead(it.thread) } }) {
                    getSystemService(android.app.NotificationManager::class.java)?.cancelAll()
                }
            },
            MenuEntry(R.drawable.ic_file_download, tr("Importa gli SMS del telefono")) { ImportSms.offer(this, force = true) },
            MenuEntry(R.drawable.ic_settings, tr("Impostazioni")) { startActivity(Intent(this, SettingsActivity::class.java)) },
        ))
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
    }

    // ---------- schede ----------

    private fun bottomNavigation(): LinearLayout {
        val labels = listOf(tr("Conversazioni"), tr("Non letti"), tr("Spam"))
        tabs = labels.mapIndexed { i, label ->
            vbox(text(label, 15f, pal.textSecondary, medium = true, gravity = Gravity.CENTER).apply {
                setPadding(dp(16), dp(6), dp(16), dp(6))
            }).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(14))
                setOnClickListener { selectTab(i) }
            }
        }
        return hbox().apply {
            tabs.forEach { addView(it, lp(0, WRAP, 1f)) }
            setBackgroundColor(pal.bg)
        }
    }

    private fun selectTab(i: Int) {
        currentTab = i
        title.text = listOf(tr("Messaggi"), tr("Non letti"), tr("Spam"))[i]
        tabs.forEachIndexed { idx, tab ->
            (tab.getChildAt(0) as TextView).apply {
                setTextColor(if (idx == i) pal.text else pal.textSecondary)
                typeface = Typeface.create("sans-serif-medium", if (idx == i) Typeface.BOLD else Typeface.NORMAL)
                background = if (idx == i) roundRect(if (pal.dark) 0x26FFFFFF else 0x14000000, dpf(18f)) else null
            }
        }
        if (::adapter.isInitialized) reload()
    }

    // ---------- app SMS predefinita e permessi ----------

    private fun roleBanner(): LinearLayout {
        val msg = text(tr("Per ricevere e inviare SMS, imposta SMS Privato come app SMS predefinita."), 14f, pal.text)
        val btn = text(tr("Imposta"), 14f, pal.onPrimary, medium = true, gravity = Gravity.CENTER).apply {
            background = ripple(pal.ripple, roundRect(pal.primary, dpf(18f)))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { requestRole() }
        }
        return hbox(msg, btn).apply {
            (msg.layoutParams as? LinearLayout.LayoutParams)?.weight = 1f
            msg.layoutParams = lp(0, WRAP, 1f).apply { rightMargin = dp(12) }
            setPadding(dp(16), dp(12), dp(12), dp(12))
            background = roundRect(pal.card, dpf(20f))
            visibility = View.GONE
        }
    }

    private fun requestRole() {
        val rm = getSystemService(RoleManager::class.java) ?: return
        if (rm.isRoleAvailable(RoleManager.ROLE_SMS) && !rm.isRoleHeld(RoleManager.ROLE_SMS)) {
            @Suppress("DEPRECATION")
            startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_SMS), REQ_ROLE)
        }
    }

    private fun ensureRoleAndPermissions() {
        val isDefault = App.isDefaultSmsApp(this)
        banner.visibility = if (isDefault) View.GONE else View.VISIBLE
        if (!isDefault && !roleAsked) { roleAsked = true; requestRole(); return }
        val wanted = buildList {
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.READ_PHONE_STATE)
            if (android.os.Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty() && !permsAsked) { permsAsked = true; requestPermissions(wanted.toTypedArray(), REQ_PERMS); return }
        if (isDefault) ImportSms.offer(this, force = false)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ROLE) ensureRoleAndPermissions()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Contacts.clearCache()
        reload()
    }

    // ---------- elenco ----------

    private inner class ThreadAdapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(p: Int) = items[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? ThreadRow) ?: ThreadRow(this@MainActivity, pal)
            row.bind(items[p])
            return row
        }
    }

    companion object {
        private const val REQ_ROLE = 1
        private const val REQ_PERMS = 2
    }
}

/** Riga stile dialer: avatar, nome, anteprima, ora e contatore dei non letti. */
class ThreadRow(ctx: Context, private val pal: Palette) : LinearLayout(ctx) {
    private val avatar = ImageView(ctx)
    private val name = ctx.text(size = 16f, color = pal.text)
    private val snippet = ctx.text(size = 14f, color = pal.textSecondary)
    private val time = ctx.text(size = 12f, color = pal.textSecondary)
    private val badge = ctx.text(size = 12f, color = pal.onPrimary, medium = true, gravity = Gravity.CENTER)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ctx.dp(76)
        setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
        background = ripple(pal.ripple, null, android.graphics.drawable.ColorDrawable(0xFFFFFFFF.toInt()))
        addView(avatar, LayoutParams(ctx.dp(44), ctx.dp(44)))
        name.maxLines = 1; name.ellipsize = android.text.TextUtils.TruncateAt.END
        snippet.maxLines = 2; snippet.ellipsize = android.text.TextUtils.TruncateAt.END
        addView(ctx.vbox(name, snippet).apply { setPadding(ctx.dp(16), 0, ctx.dp(8), 0) }, lp(0, WRAP, 1f))
        badge.background = roundRect(pal.primary, ctx.dpf(10f))
        badge.minWidth = ctx.dp(20)
        badge.setPadding(ctx.dp(6), ctx.dp(1), ctx.dp(6), ctx.dp(1))
        addView(ctx.vbox(time, badge).apply {
            gravity = Gravity.END
            (badge.layoutParams as LayoutParams).apply { topMargin = ctx.dp(6); gravity = Gravity.END }
        }, lp(WRAP, WRAP))
    }

    fun bind(item: ThreadItem) {
        val t = item.info
        val display = item.name ?: t.address
        avatar.setAvatar(item.name, t.thread, item.photo, 44)
        name.text = display
        val unread = t.unread > 0 && item.match == null
        name.typeface = android.graphics.Typeface.create("sans-serif", if (unread) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        val m = item.match
        val body = m?.body ?: t.snippet
        val mine = if (m != null) m.outgoing else (t.folder != Folder.INBOX && t.folder != Folder.SPAM)
        val prefix = when {
            !mine -> ""
            (m?.folder ?: t.folder) == Folder.FAILED -> tr("Non inviato: ")
            (m?.folder ?: t.folder) == Folder.DRAFT -> tr("Bozza: ")
            else -> tr("Tu: ")
        }
        snippet.text = prefix + body.replace('\n', ' ')
        snippet.setTextColor(if (unread) pal.text else pal.textSecondary)
        time.text = shortTime(context, m?.date ?: t.date)
        badge.text = if (t.unread > 99) "99+" else t.unread.toString()
        badge.visibility = if (unread) View.VISIBLE else View.GONE
    }
}

/** Ora per oggi, giorno della settimana negli ultimi 6 giorni, altrimenti la data. */
fun shortTime(ctx: Context, ms: Long): String {
    val now = System.currentTimeMillis()
    return when {
        DateUtils.isToday(ms) -> DateUtils.formatDateTime(ctx, ms, DateUtils.FORMAT_SHOW_TIME)
        now - ms < 6 * DateUtils.DAY_IN_MILLIS && ms <= now -> DateUtils.formatDateTime(ctx, ms, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
        else -> DateUtils.formatDateTime(ctx, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    }
}

fun Context.toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

fun confirmDeleteThread(a: BaseActivity, thread: String, done: () -> Unit) {
    AlertDialog.Builder(a)
        .setMessage(tr("Eliminare tutta la conversazione? Non si può annullare."))
        .setPositiveButton(tr("Elimina")) { _, _ ->
            MsgStore.write(a, { NativeCore.storeDeleteThread(thread) }) { Notifier.cancel(a, thread); done() }
        }
        .setNegativeButton(tr("Annulla"), null).show()
}
