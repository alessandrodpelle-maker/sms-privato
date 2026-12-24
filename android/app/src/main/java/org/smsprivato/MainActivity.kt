package org.smsprivato

import android.Manifest
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Una riga dell'elenco: conversazione (o messaggio trovato dalla ricerca) con nome già risolto. */
class ThreadItem(val info: ThreadInfo, val name: String?, val photo: String?, val match: Msg? = null)

/**
 * Schermata principale in stile Material: barra di ricerca in alto, un solo elenco di conversazioni
 * e il pulsante "Avvia chat". Non letti e Spam sono filtri nel menu, mostrati da una pillola chiudibile.
 */
class MainActivity : BaseActivity() {

    private lateinit var search: EditText
    private lateinit var filterChip: TextView
    private lateinit var searchFilters: View
    private lateinit var contactChip: TextView
    private lateinit var dateChip: TextView
    /** Filtri della ricerca: conversazione ("" = tutte) e intervallo di date (0..MAX = sempre). */
    private var filterThread = ""
    private var filterLabel = ""
    private var dateChoice = 0
    private var fromMs = 0L
    private var toMs = Long.MAX_VALUE
    private lateinit var startChat: LinearLayout
    private lateinit var startChatLabel: TextView
    private lateinit var adapter: ThreadAdapter
    private lateinit var empty: TextView
    private lateinit var banner: LinearLayout
    /** 0 tutte, 1 solo non lette, 2 spam. */
    private var currentTab = 0
    private var items: List<ThreadItem> = emptyList()
    private var createdAnim = Anim.level
    private var resumed = false
    private var roleAsked = false
    private var permsAsked = false
    private val onStoreChange = { if (resumed) reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.screen))
        val root = FrameLayout(this).apply { isFocusableInTouchMode = true }
        val column = vbox()
        searchBox = searchBar()
        column.addView(searchBox, lp(MATCH, WRAP).apply { setMargins(dp(16), dp(8), dp(16), dp(8)) })
        selectBar = selectionBar()
        column.addView(selectBar, lp(MATCH, WRAP).apply { setMargins(dp(4), dp(8), dp(4), dp(8)) })
        searchFilters = filterRow()
        column.addView(searchFilters, lp(MATCH, WRAP).apply { setMargins(dp(16), 0, dp(16), dp(6)) })
        filterChip = text("", 14f, pal.onPrimaryContainer, medium = true).apply {
            background = ripple(pal.ripple, roundRect(pal.primaryContainer, dpf(16f)))
            setPadding(dp(14), dp(6), dp(14), dp(6))
            compoundDrawablePadding = dp(6)
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_close, 0)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(pal.onPrimaryContainer)
            visibility = View.GONE
            setOnClickListener { setFilter(0) }
        }
        column.addView(filterChip, lp(WRAP, WRAP).apply { setMargins(dp(20), 0, dp(16), dp(4)) })
        // risposta automatica accesa: si vede sempre e si spegne con un tocco
        autoReplyChip = text(tr("Risposta automatica attiva"), 14f, pal.onPrimaryContainer, medium = true).apply {
            background = ripple(pal.ripple, roundRect(pal.primaryContainer, dpf(16f)))
            setPadding(dp(14), dp(6), dp(14), dp(6))
            compoundDrawablePadding = dp(6)
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_quickreply, 0, R.drawable.ic_close, 0)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(pal.onPrimaryContainer)
            visibility = View.GONE
            setOnClickListener {
                AutoReply.enable(this@MainActivity, false, 0)
                visibility = View.GONE
                toast(tr("Risposta automatica disattivata"))
            }
        }
        column.addView(autoReplyChip, lp(WRAP, WRAP).apply { setMargins(dp(20), 0, dp(16), dp(4)) })
        banner = roleBanner()
        column.addView(banner, lp(MATCH, WRAP).apply { setMargins(dp(16), dp(4), dp(16), dp(8)) })

        adapter = ThreadAdapter()
        val list = ListView(this).apply {
            this.adapter = this@MainActivity.adapter
            divider = null
            selector = android.graphics.drawable.ColorDrawable(0)
            setPadding(0, 0, 0, dp(96))
            clipToPadding = false
            setOnItemClickListener { _, _, pos, _ -> if (selectedThreads.isNotEmpty()) toggleThread(items[pos]) else open(items[pos]) }
            setOnTouchListener(SwipeTouch(this, { swipeHaptic }) { pos, act -> items.getOrNull(pos)?.let { swipeAction(it, act) } })
            // tieni premuto: selezione di una o più chat
            setOnItemLongClickListener { _, v, pos, _ ->
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                toggleThread(items[pos]); true
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                private var lastFirst = 0
                override fun onScrollStateChanged(view: AbsListView?, state: Int) {
                    if (state != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) hideKeyboard()
                }
                // come nelle app Material: il pulsante si riduce all'icona mentre si scorre verso il basso
                override fun onScroll(v: AbsListView?, first: Int, visible: Int, total: Int) {
                    if (first != lastFirst) { setFabExpanded(first < lastFirst || first == 0); lastFirst = first }
                }
            })
        }
        empty = text("", 16f, pal.textSecondary, gravity = Gravity.CENTER).apply { setPadding(dp(32), 0, dp(32), dp(80)) }
        val content = FrameLayout(this).apply {
            addView(list)
            addView(empty, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        column.addView(content, lp(MATCH, 0, 1f))
        root.addView(column)
        startChatLabel = text(tr("Avvia chat"), 15f, pal.onPrimaryContainer, medium = true).apply { setPadding(dp(12), 0, dp(4), 0) }
        startChat = hbox(icon(R.drawable.ic_message, pal.onPrimaryContainer), startChatLabel).apply {
            contentDescription = tr("Avvia chat")
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(20), 0)
            minimumHeight = dp(56)
            minimumWidth = dp(56)
            background = ripple(pal.ripple, roundRect(pal.primaryContainer, dpf(16f)))
            elevation = dpf(3f)
            isClickable = true
            setOnClickListener { newMessage() }
        }
        root.addView(startChat, FrameLayout.LayoutParams(WRAP, dp(56), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(16), dp(16))
        })
        undoBar = undoBar()
        root.addView(undoBar, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(12)) })
        setContentView(root)
        styleSystemBars(pal.screen, pal.dark)
        setFilter(0)
        MsgStore.addListener(onStoreChange)
        CrashReporter.showIfAny(this)
    }

    private var fabExpanded = true
    private lateinit var searchBox: View
    private lateinit var selectBar: LinearLayout
    private lateinit var selectCount: TextView
    private lateinit var autoReplyChip: TextView
    /** Chat selezionate (tieni premuto). */
    private val selectedThreads = LinkedHashSet<String>()
    private var swipeRight = SwipeActions.NONE
    private var swipeLeft = SwipeActions.NONE
    private var swipeHaptic = true
    private lateinit var undoBar: LinearLayout
    private lateinit var undoText: TextView
    private var undoAction: (() -> Unit)? = null
    /** Seconda azione della barra "Annulla" (es. "Blocca" dopo lo spostamento nello spam). */
    private lateinit var undoExtra: TextView
    private val hideUndo = Runnable { hideUndoBar() }

    private fun setFabExpanded(expanded: Boolean) {
        if (expanded == fabExpanded) return
        fabExpanded = expanded
        startChatLabel.visibility = if (expanded) View.VISIBLE else View.GONE
        startChat.setPadding(if (expanded) dp(16) else 0, 0, if (expanded) dp(20) else 0, 0)
    }

    override fun onResume() {
        super.onResume()
        if (createdAnim != Anim.level) { recreate(); return }
        resumed = true
        // tornando da una chat la schermata principale riparte pulita: niente ricerca né filtri
        if (leftForChat) {
            leftForChat = false
            if (search.text.isNotEmpty()) search.setText("")
            if (filtersActive()) { filterThread = ""; dateChoice = 0; fromMs = 0L; toMs = Long.MAX_VALUE; refreshChips() }
            closeSearch()
        }
        Prefs(this).let { swipeRight = it.swipeRight; swipeLeft = it.swipeLeft; swipeHaptic = it.swipeHaptic }
        autoReplyChip.visibility = if (AutoReply.active(this)) View.VISIBLE else View.GONE
        // le chat nascoste si richiudono quando l'app va in secondo piano: per rivederle serve di nuovo lo sblocco
        if (currentTab == 4 && !HiddenChats.open) setFilter(0)
        ensureRoleAndPermissions()
        reload()
    }

    override fun onPause() {
        // uscendo dall'app le azioni in sospeso diventano definitive
        if (undoBar.visibility == View.VISIBLE) hideUndoBar()

        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        MsgStore.removeListener(onStoreChange)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            selectedThreads.isNotEmpty() -> clearThreadSelection()
            search.text.isNotEmpty() -> search.setText("")
            filtersActive() -> clearFilters()
            search.hasFocus() -> closeSearch()
            currentTab != 0 -> setFilter(0)
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    // ---------- dati ----------

    private var loadSeq = 0

    private fun reload() {
        val seq = ++loadSeq
        val q = search.text.toString().trim()
        val tab = currentTab
        val searching = q.isNotEmpty() || filtersActive()
        val hidden = hiddenThreads.toSet()
        MsgStore.run(this, {
            if (searching) searchItems(q) else {
                val list = MsgStore.threads(spam = tab == 2).let { all ->
                    // le nascoste si vedono solo nel loro filtro, dopo lo sblocco
                    val t = if (tab == 4) all.filter { ThreadPrefs.isHidden(this, it.thread) }
                    else all.filter { !ThreadPrefs.isHidden(this, it.thread) }
                    when (tab) {
                        // le archiviate si vedono solo nel loro filtro
                        1 -> t.filter { it.unread > 0 && !ThreadPrefs.isArchived(this, it.thread) }
                        0 -> t.filter { !ThreadPrefs.isArchived(this, it.thread) }
                        3 -> t.filter { ThreadPrefs.isArchived(this, it.thread) }
                        else -> t
                    }
                }
                // le fissate in alto prima, nello stesso ordine
                list.filter { it.thread !in hidden }.sortedByDescending { ThreadPrefs.isPinned(this, it.thread) }
                    .map { t -> Contacts.lookup(this, t.address).let { c -> ThreadItem(t, c?.first, c?.second) } }
            }
        }, failed = { if (seq == loadSeq && !isDestroyed) show(emptyList(), searching, tab) }) { result ->
            if (seq == loadSeq && !isDestroyed) {
                show(result, searching, tab)
                // scorciatoie dell'icona: le chat fissate in alto (mai le nascoste)
                if (tab == 0 && !searching) Shortcuts.update(this, result.filter { ThreadPrefs.isPinned(this, it.info.thread) })
            }
        }
    }

    private fun show(result: List<ThreadItem>, searching: Boolean, tab: Int) {
        items = result
        adapter.notifyDataSetChanged()
        empty.text = when {
            MsgStore.lastError != null -> tr("L'archivio cifrato non si è aperto: {0}", MsgStore.lastError)
            searching -> tr("Nessun risultato")
            tab == 1 -> tr("Nessun messaggio da leggere")
            tab == 3 -> tr("Nessuna conversazione archiviata")
            tab == 4 -> tr("Nessuna chat nascosta.\nTieni premuta una chat e scegli Nascondi dal menu ⋮.")
            tab == 2 -> tr("Nessun messaggio nello spam.\nQui finiscono i messaggi fermati dal filtro.")
            else -> tr("Nessuna conversazione.\nTocca \"Avvia chat\" per scrivere un messaggio.")
        }
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    /**
     * Ricerca: conversazioni il cui contatto corrisponde, poi i messaggi che contengono il testo (in Rust).
     * Con un filtro attivo (contatto o data) si cercano solo i messaggi, anche a testo vuoto.
     */
    private fun searchItems(q: String): List<ThreadItem> {
        val low = foldText(q)
        // la ricerca non mostra le chat nascoste, se non quando sono aperte
        val threads = (MsgStore.threads(false) + MsgStore.threads(true))
            .filter { (currentTab == 4) == ThreadPrefs.isHidden(this, it.thread) }.associateBy { it.thread }
        val filtered = filtersActive()
        val byName = if (filtered || q.isEmpty()) emptyList() else threads.values.mapNotNull { t ->
            val c = Contacts.lookup(this, t.address)
            val name = c?.first
            if ((name != null && foldText(name).contains(low)) || t.address.contains(q)) ThreadItem(t, name, c?.second) else null
        }
        val found = if (filtered) MsgStore.searchFiltered(q, filterThread, fromMs, toMs) else MsgStore.search(q)
        val byText = found.mapNotNull { m ->
            val t = threads[m.thread] ?: return@mapNotNull null
            val c = Contacts.lookup(this, m.address)
            ThreadItem(t, c?.first, c?.second, match = m)
        }
        return byName + byText
    }

    // ---------- filtri della ricerca ----------

    private fun filtersActive() = filterThread.isNotEmpty() || dateChoice != 0

    private fun searchChip(onClick: () -> Unit) = text("", 14f, pal.text, medium = true).apply {
        setPadding(dp(14), dp(7), dp(12), dp(7))
        compoundDrawablePadding = dp(6)
        setOnClickListener { onClick() }
    }

    private fun styleChip(chip: TextView, label: String, active: Boolean, icon: Int) {
        chip.text = label
        val fg = if (active) pal.onPrimaryContainer else pal.text
        chip.setTextColor(fg)
        chip.background = ripple(pal.ripple, if (active) roundRect(pal.primaryContainer, dpf(8f))
            else GradientDrawable().apply { cornerRadius = dpf(8f); setStroke(dp(1), pal.textSecondary) })
        chip.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, if (active) R.drawable.ic_close else 0, 0)
        chip.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(fg)
    }

    private fun filterRow(): View {
        contactChip = searchChip { if (filterThread.isNotEmpty()) { filterThread = ""; refreshFilters() } else pickContact() }
        dateChip = searchChip { if (dateChoice != 0) { setDate(0) } else pickDate() }
        val row = hbox(contactChip, dateChip).apply {
            (dateChip.layoutParams as LinearLayout.LayoutParams).leftMargin = dp(8)
        }
        refreshChips()
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
            visibility = View.GONE
        }
    }

    private fun dateLabels() = listOf(
        tr("Data"), tr("Oggi"), tr("Ultimi 7 giorni"), tr("Ultimi 30 giorni"),
        tr("Ultimi 3 mesi"), tr("Ultimo anno"), tr("Più vecchi di un anno"),
    )

    private fun refreshChips() {
        styleChip(contactChip, if (filterThread.isEmpty()) tr("Contatto") else filterLabel, filterThread.isNotEmpty(), R.drawable.ic_person)
        styleChip(dateChip, dateLabels()[dateChoice], dateChoice != 0, R.drawable.ic_schedule_send)
    }

    private fun updateFilterRow() {
        if (!::searchFilters.isInitialized) return
        val show = search.hasFocus() || search.text.isNotEmpty() || filtersActive()
        searchFilters.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun refreshFilters() {
        refreshChips()
        updateFilterRow()
        reload()
    }

    private fun clearFilters() {
        filterThread = ""
        setDate(0)
    }

    private fun pickContact() {
        hideKeyboard()
        MsgStore.run(this, {
            (MsgStore.threads(false) + MsgStore.threads(true)).map { t -> t to (Contacts.lookup(this, t.address)?.first ?: t.address) }
        }) { list ->
            if (isDestroyed || list.isEmpty()) return@run
            iconMenu(tr("Cerca nella conversazione con"), list.map { (t, name) ->
                MenuEntry(R.drawable.ic_person, name) { filterThread = t.thread; filterLabel = name; refreshFilters() }
            })
        }
    }

    private fun pickDate() {
        hideKeyboard()
        val labels = dateLabels()
        iconMenu(tr("Messaggi di quando?"), (1 until labels.size).map { i -> MenuEntry(R.drawable.ic_schedule_send, labels[i]) { setDate(i) } })
    }

    private fun setDate(choice: Int) {
        dateChoice = choice
        val day = 86_400_000L
        val midnight = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val now = System.currentTimeMillis()
        fromMs = when (choice) {
            1 -> midnight
            2 -> midnight - 6 * day
            3 -> midnight - 29 * day
            4 -> now - 91 * day
            5 -> now - 365 * day
            else -> 0L
        }
        toMs = if (choice == 6) now - 365 * day else Long.MAX_VALUE
        refreshFilters()
    }

    private var leftForChat = false

    /** Chiude la ricerca: via il cursore e la tastiera, e con loro la riga dei filtri. */
    private fun closeSearch() {
        hideKeyboard()
        search.clearFocus()
        updateFilterRow()
    }

    private fun open(item: ThreadItem) {
        leftForChat = true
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
        entries += if (spam) MenuEntry(R.drawable.ic_verified_user, tr("Non è spam")) { moveSpam(listOf(t.thread to t.address), false) }
        else MenuEntry(R.drawable.ic_report, tr("Sposta nello spam")) { moveSpam(listOf(t.thread to t.address), true) }
        blockEntry(t.thread, t.address)?.let { entries += it }
        entries += if (ThreadPrefs.isPinned(this, t.thread)) MenuEntry(R.drawable.ic_pin, tr("Non fissare in alto")) {
            ThreadPrefs.setPinned(this, t.thread, false); reload()
        } else MenuEntry(R.drawable.ic_pin, tr("Fissa in alto")) { ThreadPrefs.setPinned(this, t.thread, true); reload() }
        entries += if (ThreadPrefs.isHidden(this, t.thread)) MenuEntry(R.drawable.ic_visibility, tr("Mostra la chat nell'elenco")) {
            setHidden(listOf(t.thread), false)
        } else MenuEntry(R.drawable.ic_visibility_off, tr("Nascondi la chat")) { setHidden(listOf(t.thread), true) }
        entries += MenuEntry(R.drawable.ic_delete, tr("Elimina conversazione")) { confirmDeleteThread(this, t.thread) { reload() } }
        iconMenu(item.name ?: t.address, entries)
    }

    // ---------- chat nascoste ----------

    /** Le chat nascoste si aprono solo con lo sblocco del telefono (impronta, volto o PIN). */
    private fun openHidden() {
        val km = getSystemService(android.app.KeyguardManager::class.java)
        if (km == null || !km.isDeviceSecure) {
            AlertDialog.Builder(this)
                .setMessage(tr("Per proteggere le chat nascoste imposta un blocco schermo sul telefono (PIN, sequenza o impronta). Senza, si aprono senza sblocco."))
                .setPositiveButton(tr("Apri")) { _, _ -> showHidden() }
                .setNegativeButton(tr("Annulla"), null).showSafe()
            return
        }
        Security.requireUnlock(this, tr("Chat nascoste")) { showHidden() }
    }

    private fun showHidden() {
        HiddenChats.markOpen()
        setFilter(4)
    }

    private fun setHidden(threads: List<String>, hide: Boolean) {
        threads.forEach { t ->
            ThreadPrefs.setHidden(this, t, hide)
            if (hide) {
                ThreadPrefs.setPinned(this, t, false)
                Notifier.cancel(this, t)
                Shortcuts.remove(this, t)
            }
        }
        reload()
        if (hide) toast(tr("Chat nascosta: la ritrovi in ⋮ › Chat nascoste"))
    }

    // ---------- selezione di più chat ----------

    private fun selectionBar(): LinearLayout {
        fun barIcon(res: Int, desc: String, onClick: () -> Unit) = icon(res, pal.text).apply {
            contentDescription = desc
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
            setOnClickListener { onClick() }
        }
        selectCount = text("", 20f, pal.text)
        return hbox(
            barIcon(R.drawable.ic_close, tr("Annulla la selezione")) { clearThreadSelection() },
            selectCount,
            barIcon(R.drawable.ic_archive, tr("Archivia")) { archiveSelected() },
            barIcon(R.drawable.ic_check, tr("Segna come letto")) { readSelected() },
            barIcon(R.drawable.ic_delete, tr("Elimina")) { deleteSelected() },
            barIcon(R.drawable.ic_more_vert, tr("Altre opzioni")) { selectedMenu() },
        ).apply {
            selectCount.layoutParams = lp(0, WRAP, 1f).apply { leftMargin = dp(12) }
            minimumHeight = dp(56)
            visibility = View.GONE
        }
    }

    private fun selectedItems() = items.filter { it.info.thread in selectedThreads }

    private fun toggleThread(item: ThreadItem) {
        val t = item.info.thread
        if (!selectedThreads.remove(t)) selectedThreads += t
        refreshThreadSelection()
    }

    private fun clearThreadSelection() {
        selectedThreads.clear()
        refreshThreadSelection()
    }

    private fun refreshThreadSelection() {
        val on = selectedThreads.isNotEmpty()
        selectBar.visibility = if (on) View.VISIBLE else View.GONE
        searchBox.visibility = if (on) View.GONE else View.VISIBLE
        selectCount.text = selectedThreads.size.toString()
        if (on) hideKeyboard()
        adapter.notifyDataSetChanged()
    }

    private fun archiveSelected() {
        val list = selectedThreads.toList()
        val archive = currentTab != 3
        list.forEach { ThreadPrefs.setArchived(this, it, archive) }
        clearThreadSelection()
        reload()
        showUndo(if (archive) tr("{0} conversazioni archiviate", list.size) else tr("{0} conversazioni ripristinate", list.size)) {
            list.forEach { ThreadPrefs.setArchived(this, it, !archive) }; reload()
        }
    }

    private fun readSelected() {
        val list = selectedThreads.toList()
        MsgStore.write(this, { list.forEach { NativeCore.storeMarkThreadRead(it) } }) { list.forEach { Notifier.cancel(this, it) } }
        clearThreadSelection()
    }

    private fun deleteSelected() {
        val list = selectedThreads.toList()
        clearThreadSelection()
        val app = applicationContext
        if (Prefs(this).trashEnabled) {
            MsgStore.run(this, { list.map { it to Trash.deleteThread(app, it) } }) { done ->
                list.forEach { Notifier.cancel(this, it) }
                MsgStore.changed()
                showUndo(tr("{0} conversazioni spostate nel cestino", list.size)) {
                    MsgStore.write(this, { done.forEach { (t, at) -> NativeCore.storeRestoreThread(t, at) } })
                }
            }
        } else {
            // senza cestino l'eliminazione vera parte solo quando sparisce "Annulla"
            list.forEach { hiddenThreads += it }
            reload()
            showUndo(tr("{0} conversazioni eliminate", list.size), commit = {
                MsgStore.write(this, { list.forEach { NativeCore.storeDeleteThread(it) } }) {
                    list.forEach { Notifier.cancel(this, it); unhideThread(it) }
                }
            }) { list.forEach { unhideThread(it) } }
        }
    }

    /** ⋮ della selezione: con una sola chat il suo menu completo, con più chat le azioni comuni. */
    private fun selectedMenu() {
        val sel = selectedItems()
        if (sel.size == 1) { clearThreadSelection(); threadMenu(sel[0]); return }
        val list = sel.map { it.info.thread }
        val allPinned = list.all { ThreadPrefs.isPinned(this, it) }
        val hidden = currentTab == 4
        iconMenu(null, listOf(
            MenuEntry(R.drawable.ic_pin, if (allPinned) tr("Non fissare in alto") else tr("Fissa in alto")) {
                list.forEach { ThreadPrefs.setPinned(this, it, !allPinned) }; clearThreadSelection(); reload()
            },
            MenuEntry(R.drawable.ic_notifications, tr("Silenzia le notifiche")) {
                list.forEach { ThreadPrefs.setMuted(this, it, ThreadPrefs.FOREVER); Notifier.cancel(this, it) }
                clearThreadSelection(); toast(tr("Notifiche disattivate"))
            },
            MenuEntry(if (hidden) R.drawable.ic_visibility else R.drawable.ic_visibility_off,
                if (hidden) tr("Mostra la chat nell'elenco") else tr("Nascondi la chat")) {
                clearThreadSelection(); setHidden(list, !hidden)
            },
            MenuEntry(R.drawable.ic_report, if (currentTab == 2) tr("Non è spam") else tr("Sposta nello spam")) {
                moveSpam(sel.map { it.info.thread to it.info.address }, currentTab != 2)
                clearThreadSelection()
            },
        ))
    }

    // ---------- scorrimento sulle chat ----------

    private fun swipeAction(item: ThreadItem, act: Int) {
        val t = item.info
        val name = item.name ?: t.address
        val spam = currentTab == 2
        when (act) {
            SwipeActions.ARCHIVE -> {
                val was = ThreadPrefs.isArchived(this, t.thread)
                ThreadPrefs.setArchived(this, t.thread, !was)
                reload()
                showUndo(if (was) tr("Conversazione ripristinata") else tr("Conversazione archiviata")) {
                    ThreadPrefs.setArchived(this, t.thread, was); reload()
                }
            }
            SwipeActions.DELETE -> {
                val app = applicationContext
                if (Prefs(this).trashEnabled) {
                    MsgStore.run(this, { Trash.deleteThread(app, t.thread) }) { at ->
                        Notifier.cancel(this, t.thread)
                        MsgStore.changed()
                        showUndo(tr("Conversazione spostata nel cestino")) {
                            MsgStore.write(this, { NativeCore.storeRestoreThread(t.thread, at) })
                        }
                    }
                } else {
                    // senza cestino l'eliminazione vera parte solo quando sparisce "Annulla"
                    hideThread(t.thread)
                    showUndo(tr("Conversazione eliminata"), commit = {
                        MsgStore.write(this, { NativeCore.storeDeleteThread(t.thread) }) { Notifier.cancel(this, t.thread); unhideThread(t.thread) }
                    }) { unhideThread(t.thread) }
                }
            }
            SwipeActions.READ -> MsgStore.run(this, {
                val msgs = MsgStore.messages(t.thread)
                val unread = msgs.filter { !it.read && !it.outgoing }.map { it.id }
                if (unread.isNotEmpty()) NativeCore.storeMarkThreadRead(t.thread)
                else msgs.lastOrNull { !it.outgoing }?.let { NativeCore.storeSetRead(it.id, false) }
                unread to (if (unread.isEmpty()) msgs.lastOrNull { !it.outgoing }?.id ?: -1L else -1L)
            }) { (wasUnread, markedUnread) ->
                MsgStore.changed()
                if (wasUnread.isNotEmpty()) Notifier.cancel(this, t.thread)
                showUndo(if (wasUnread.isNotEmpty()) tr("Segnata come letta") else tr("Segnata come non letta")) {
                    MsgStore.write(this, {
                        wasUnread.forEach { NativeCore.storeSetRead(it, false) }
                        if (markedUnread >= 0) NativeCore.storeSetRead(markedUnread, true)
                    })
                }
            }
            SwipeActions.MUTE -> {
                val until = ThreadPrefs.mutedUntil(this, t.thread)
                ThreadPrefs.setMuted(this, t.thread, if (until > 0) 0 else ThreadPrefs.FOREVER)
                reload()
                showUndo(if (until > 0) tr("Notifiche riattivate") else tr("Notifiche disattivate")) {
                    ThreadPrefs.setMuted(this, t.thread, until); reload()
                }
            }
            SwipeActions.PIN -> {
                val was = ThreadPrefs.isPinned(this, t.thread)
                ThreadPrefs.setPinned(this, t.thread, !was)
                reload()
                showUndo(if (was) tr("Non più fissata in alto") else tr("Fissata in alto")) {
                    ThreadPrefs.setPinned(this, t.thread, was); reload()
                }
            }
            SwipeActions.SPAM -> {
                MsgStore.write(this, { NativeCore.storeSetThreadSpam(t.thread, !spam) }) { if (!spam) Notifier.cancel(this, t.thread) }
                // niente popup nello scorrimento: la barra propone anche di bloccare (o sbloccare) il mittente
                val ask = SenderBlock.canBlock(t.address) && SenderBlock.isBlocked(this, t.address) == spam
                showUndo(
                    if (spam) tr("Tolta dallo spam") else tr("Spostata nello spam"),
                    extra = if (!ask) null else (if (spam) tr("Sblocca") else tr("Blocca")) to {
                        if (spam) SenderBlock.unblock(this, t.address) else SenderBlock.block(this, t.address)
                        // "Annulla" ora riporta indietro sia il blocco sia lo spostamento
                        showUndo(if (spam) tr("{0} sbloccato", name) else tr("{0} bloccato", name)) {
                            if (spam) SenderBlock.block(this, t.address) else SenderBlock.unblock(this, t.address)
                            MsgStore.write(this, { NativeCore.storeSetThreadSpam(t.thread, spam) })
                        }
                    },
                ) {
                    MsgStore.write(this, { NativeCore.storeSetThreadSpam(t.thread, spam) })
                }
            }
            SwipeActions.BLOCK -> if (SenderBlock.isBlocked(this, t.address)) {
                SenderBlock.unblock(this, t.address)
                showUndo(tr("{0} sbloccato", name)) { SenderBlock.block(this, t.address) }
            } else {
                // il blocco vero (elenco di Android o filtro spam) parte quando sparisce "Annulla"
                // (i gruppi non si bloccano: vanno solo nello spam)
                hideThread(t.thread)
                showUndo(if (SenderBlock.canBlock(t.address)) tr("{0} bloccato", name) else tr("Spostata nello spam"), commit = {
                    SenderBlock.block(this, t.address)
                    MsgStore.write(this, { NativeCore.storeSetThreadSpam(t.thread, true) }) { Notifier.cancel(this, t.thread); unhideThread(t.thread) }
                }) { unhideThread(t.thread) }
            }
        }
    }

    /** Conversazioni nascoste in attesa che l'azione diventi definitiva (finché c'è "Annulla"). */
    private val hiddenThreads = HashSet<String>()

    private fun hideThread(thread: String) { hiddenThreads += thread; reload() }

    private fun unhideThread(thread: String) { if (hiddenThreads.remove(thread)) reload() }

    private fun undoBar(): LinearLayout {
        undoText = text("", 14f, if (pal.dark) 0xFF1B1B1F.toInt() else 0xFFF2F2F2.toInt())
        val fg = if (pal.dark) 0xFF1B1B1F.toInt() else 0xFFF2F2F2.toInt()
        val undo = hbox(icon(R.drawable.ic_refresh, fg, 18), text(tr("Annulla"), 14f, fg, medium = true)).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = ripple(pal.ripple, null, roundRect(android.graphics.Color.WHITE, dpf(18f)))
            setOnClickListener { val a = undoAction; undoCommit = null; hideUndoBar(); a?.invoke() }
        }
        undoExtra = text("", 14f, fg, medium = true).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = ripple(pal.ripple, null, roundRect(android.graphics.Color.WHITE, dpf(18f)))
        }
        return hbox(undoText, undoExtra, undo).apply {
            undoText.layoutParams = lp(0, WRAP, 1f)
            setPadding(dp(16), dp(4), dp(4), dp(4))
            minimumHeight = dp(48)
            background = roundRect(if (pal.dark) 0xFFE4E4E8.toInt() else 0xFF303034.toInt(), dpf(8f))
            elevation = dpf(6f)
            visibility = View.GONE
        }
    }

    /** Azione da rendere definitiva quando la barra sparisce senza "Annulla" (eliminazione senza cestino, blocco). */
    private var undoCommit: (() -> Unit)? = null

    private fun showUndo(message: String, commit: (() -> Unit)? = null, extra: Pair<String, () -> Unit>? = null, undo: () -> Unit) {
        // una nuova azione rende definitiva quella prima
        commitPending()
        undoText.text = message
        undoAction = undo
        undoCommit = commit
        undoExtra.text = extra?.first ?: ""
        undoExtra.visibility = if (extra == null) View.GONE else View.VISIBLE
        undoExtra.setOnClickListener { extra?.second?.invoke() }
        undoBar.visibility = View.VISIBLE
        startChat.visibility = View.GONE
        undoBar.removeCallbacks(hideUndo)
        undoBar.postDelayed(hideUndo, 5000)
    }

    private fun commitPending() {
        val c = undoCommit
        undoCommit = null
        c?.invoke()
    }

    private fun hideUndoBar() {
        undoBar.removeCallbacks(hideUndo)
        undoAction = null
        commitPending()
        undoBar.visibility = View.GONE
        startChat.visibility = if (currentTab == 2) View.GONE else View.VISIBLE
    }

    // ---------- barra di ricerca ----------

    private fun searchBar(): View {
        search = EditText(this).apply {
            hint = tr("Cerca nelle conversazioni")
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
                override fun afterTextChanged(s: Editable?) { updateFilterRow(); reload() }
            })
            setOnFocusChangeListener { _, _ -> updateFilterRow() }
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
            minimumHeight = dp(56)
            background = roundRect(pal.surfaceVariant, dpf(28f))
        }
    }

    private fun overflow() {
        iconMenu(null, listOf(
            MenuEntry(R.drawable.ic_settings, tr("Impostazioni")) { startActivity(Intent(this, SettingsActivity::class.java)) },
            MenuEntry(R.drawable.ic_check_circle, tr("Segna tutto come letto")) {
                MsgStore.write(this, { MsgStore.threads(false).filter { it.unread > 0 }.forEach { NativeCore.storeMarkThreadRead(it.thread) } }) {
                    getSystemService(android.app.NotificationManager::class.java)?.cancelAll()
                }
            },
            MenuEntry(R.drawable.ic_notifications, tr("Solo non letti")) { setFilter(1) },
            MenuEntry(R.drawable.ic_report, tr("Spam")) { setFilter(2) },
            MenuEntry(R.drawable.ic_archive, tr("Archiviate")) { setFilter(3) },
            MenuEntry(R.drawable.ic_star, tr("Messaggi speciali")) { startActivity(Intent(this, StarredActivity::class.java)) },
            MenuEntry(R.drawable.ic_visibility_off, tr("Chat nascoste")) { openHidden() },
            MenuEntry(R.drawable.ic_delete, tr("Cestino")) { startActivity(Intent(this, TrashActivity::class.java)) },
            MenuEntry(R.drawable.ic_file_download, tr("Importa gli SMS del telefono")) { ImportSms.offer(this, force = true) },
        ))
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
    }

    // ---------- filtri (al posto delle schede) ----------

    private fun setFilter(i: Int) {
        currentTab = i
        filterChip.text = when (i) { 1 -> tr("Non letti"); 2 -> tr("Spam"); 3 -> tr("Archiviate"); 4 -> tr("Chat nascoste"); else -> "" }
        if (selectedThreads.isNotEmpty()) clearThreadSelection()
        filterChip.visibility = if (i == 0) View.GONE else View.VISIBLE
        startChat.visibility = if (i == 2) View.GONE else View.VISIBLE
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
            background = roundRect(pal.surfaceVariant, dpf(20f))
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
            val row = (convertView as? SwipeLayout) ?: SwipeLayout(this@MainActivity, ThreadRow(this@MainActivity, pal), pal.screen)
            row.reset()
            // durante la selezione niente scorrimento
            val selecting = selectedThreads.isNotEmpty()
            row.rightAction = if (selecting) SwipeActions.NONE else swipeRight
            row.leftAction = if (selecting) SwipeActions.NONE else swipeLeft
            (row.content as ThreadRow).bind(items[p], items[p].info.thread in selectedThreads)
            return row
        }
    }

    companion object {
        private const val REQ_ROLE = 1
        private const val REQ_PERMS = 2
    }
}

/** Riga in stile Material: avatar, nome, anteprima su una riga, ora; i non letti in grassetto con il contatore. */
class ThreadRow(ctx: Context, private val pal: Palette) : LinearLayout(ctx) {
    private val avatar = ImageView(ctx)
    private val name = ctx.text(size = 16f, color = pal.text)
    private val snippet = ctx.text(size = 14f, color = pal.textSecondary)
    private val time = ctx.text(size = 12f, color = pal.textSecondary)
    private val badge = ctx.text(size = 12f, color = pal.onPrimary, medium = true, gravity = Gravity.CENTER)
    private val pin = ctx.icon(R.drawable.ic_pin, pal.textSecondary, 14)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ctx.dp(72)
        setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(20), ctx.dp(10))
        background = ripple(pal.ripple, null, android.graphics.drawable.ColorDrawable(0xFFFFFFFF.toInt()))
        addView(avatar, LayoutParams(ctx.dp(48), ctx.dp(48)))
        name.maxLines = 1; name.ellipsize = android.text.TextUtils.TruncateAt.END
        snippet.maxLines = 1; snippet.ellipsize = android.text.TextUtils.TruncateAt.END
        addView(ctx.vbox(name, snippet).apply { setPadding(ctx.dp(16), 0, ctx.dp(8), 0) }, lp(0, WRAP, 1f))
        badge.background = roundRect(pal.primary, ctx.dpf(10f))
        badge.minWidth = ctx.dp(20)
        badge.setPadding(ctx.dp(6), ctx.dp(1), ctx.dp(6), ctx.dp(1))
        val top = ctx.hbox(pin, time).apply { (pin.layoutParams as LayoutParams).rightMargin = ctx.dp(4) }
        addView(ctx.vbox(top, badge).apply {
            gravity = Gravity.END
            (badge.layoutParams as LayoutParams).apply { topMargin = ctx.dp(6); gravity = Gravity.END }
        }, lp(WRAP, WRAP))
    }

    fun bind(item: ThreadItem, selected: Boolean = false) {
        val t = item.info
        // chat selezionata: velo dell'accento sopra la riga
        foreground = if (selected) android.graphics.drawable.ColorDrawable((pal.primary and 0x00FFFFFF) or 0x33000000) else null
        val display = item.name ?: t.address
        avatar.setAvatar(item.name, t.thread, item.photo, 48)
        name.text = display
        val unread = t.unread > 0 && item.match == null
        name.typeface = android.graphics.Typeface.create("sans-serif", if (unread) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        val m = item.match
        val body = (m?.preview ?: t.snippet).ifBlank { "MMS" }
        val mine = if (m != null) m.outgoing else (t.folder != Folder.INBOX && t.folder != Folder.SPAM)
        val prefix = when {
            !mine -> ""
            (m?.folder ?: t.folder) == Folder.FAILED -> tr("Non inviato: ")
            (m?.folder ?: t.folder) == Folder.DRAFT -> tr("Bozza: ")
            (m?.folder ?: t.folder) == Folder.QUEUED -> tr("Pianificato: ")
            else -> tr("Tu: ")
        }
        snippet.text = prefix + body.replace('\n', ' ')
        snippet.setTextColor(if (unread) pal.text else pal.textSecondary)
        time.text = shortTime(context, m?.date ?: t.date)
        time.setTextColor(if (unread) pal.text else pal.textSecondary)
        time.typeface = name.typeface
        badge.text = if (t.unread > 99) "99+" else t.unread.toString()
        badge.visibility = if (unread) View.VISIBLE else View.GONE
        pin.visibility = if (item.match == null && ThreadPrefs.isPinned(context, t.thread)) View.VISIBLE else View.GONE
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
    val app = a.applicationContext
    AlertDialog.Builder(a)
        .setMessage(if (Prefs(a).trashEnabled) tr("Spostare tutta la conversazione nel cestino?") else tr("Eliminare tutta la conversazione? Non si può annullare."))
        .setPositiveButton(tr("Elimina")) { _, _ ->
            MsgStore.write(a, { Trash.deleteThread(app, thread) }) { Notifier.cancel(a, thread); done() }
        }
        .setNegativeButton(tr("Annulla"), null).showSafe()
}
