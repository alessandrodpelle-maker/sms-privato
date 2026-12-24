package org.smsprivato

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
    override val chatThread get() = thread
    override fun onChatUnlocked() { if (resumed) { Notifier.cancel(this, thread); reload() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // l'app può essere chiusa mentre la fotocamera è aperta: il file dello scatto si ritrova
        cameraFile = savedInstanceState?.getString(STATE_CAMERA)?.let { java.io.File(it) }
        if (!readIntent(intent)) { finish(); return }
        val prefs = Prefs(this)

        val back = toolbarIcon(R.drawable.ic_arrow_back, tr("Indietro")) { finish() }
        avatar = ImageView(this)
        nameView = text("", 18f, pal.text, medium = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val call = toolbarIcon(R.drawable.ic_call, tr("Chiama")) {
            launch(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", address, null)))
        }
        callBtn = call
        addContact = toolbarIcon(R.drawable.ic_person_add, tr("Aggiungi ai contatti")) { addToContacts() }.apply {
            visibility = View.GONE
        }
        val more = toolbarIcon(R.drawable.ic_more_vert, tr("Altre opzioni")) { menu() }
        toolbar = hbox(back, avatar, nameView, call, addContact, more).apply {
            setPadding(dp(4), dp(12), dp(4), dp(12))
            avatar.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(4); rightMargin = dp(12) }
            nameView.layoutParams = lp(0, WRAP, 1f)
            if (address.any { it.isLetter() }) call.visibility = View.GONE
        }
        // nome e foto aprono i dettagli della conversazione
        listOf(avatar, nameView).forEach { v ->
            v.setOnClickListener {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(this, ContactDetailsActivity::class.java)
                    .putExtra(EXTRA_THREAD, thread).putExtra(EXTRA_ADDRESS, address), REQ_DETAILS)
            }
        }
        nameView.background = ripple(pal.ripple, null, roundRect(0xFFFFFFFF.toInt(), dpf(8f)))

        adapter = MsgAdapter()
        list = ListView(this).apply {
            this.adapter = this@ConversationActivity.adapter
            divider = null
            selector = android.graphics.drawable.ColorDrawable(0)
            isStackFromBottom = true
            transcriptMode = AbsListView.TRANSCRIPT_MODE_NORMAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            clipToPadding = false
            // tieni premuto: selezione (come nelle altre app); i pianificati hanno il loro menu
            setOnItemLongClickListener { _, v, pos, _ ->
                val m = msgs[pos]
                if (m.folder == Folder.QUEUED && selected.isEmpty()) { if (m.id != undoId) queuedMenu(m) }
                else { v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); toggleSelected(m) }
                true
            }
            setOnItemClickListener { _, _, pos, _ ->
                val m = msgs[pos]
                if (selected.isNotEmpty()) toggleSelected(m) else onMessageTap(m)
            }
        }
        recipientHint = text("", 13f, pal.textSecondary, gravity = Gravity.CENTER).apply {
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }

        input = EditText(this).apply {
            hint = tr("Messaggio")
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.text)
            textSize = 16f
            background = null
            maxLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = if (prefs.incognitoKeyboard) EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0
            setPadding(dp(4), dp(12), dp(4), dp(12))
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
        // contatore ("Cifrato · 1 SMS") sulla stessa riga del testo: con una riga la barra resta alta una riga
        counter = text("", 12f, pal.textSecondary, gravity = Gravity.END or Gravity.CENTER_VERTICAL).apply {
            setPadding(dp(6), 0, dp(6), 0)
            maxLines = 1
            visibility = View.GONE
        }
        simChip = text("", 12f, pal.primary, medium = true, gravity = Gravity.CENTER).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = ripple(pal.ripple, roundRect(if (pal.dark) 0x26FFFFFF else 0x14000000, dpf(12f)))
            visibility = View.GONE
            setOnClickListener { pickSim() }
        }
        infoRow = hbox(simChip, View(this)).apply {
            // spazio vuoto tra SIM e contatore: altezza 0, altrimenti una View vuota "wrap_content"
            // prende tutta l'altezza disponibile e la barra di scrittura riempie lo schermo
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply { width = 0; height = 0; weight = 1f }
            setPadding(dp(12), 0, 0, 0)
            visibility = View.GONE
        }
        // barra a pillola su una riga: [+] Messaggio [foto], cresce solo con il testo (max 6 righe).
        // [+] = menu con le altre azioni; [foto] = apre subito la galleria
        attachBtn = toolbarIcon(R.drawable.ic_add_circle, tr("Altre opzioni")) { plusMenu() }.apply {
            imageTintList = android.content.res.ColorStateList.valueOf(pal.textSecondary)
        }
        val galleryBtn = toolbarIcon(R.drawable.ic_image, tr("Allega una foto")) { pickAttachment() }.apply {
            imageTintList = android.content.res.ColorStateList.valueOf(pal.textSecondary)
        }
        // senza MMS niente foto, ma il [+] resta per contatto, pianificazione e cifratura
        if (!prefs.mmsEnabled) galleryBtn.visibility = View.GONE
        val line = hbox(input, counter).apply {
            // niente allineamento sulla linea di base: il contatore (alto 48dp, testo centrato) spingeva
            // in basso il testo e la barra diventava più alta appena si scriveva la prima lettera
            isBaselineAligned = false
            gravity = Gravity.BOTTOM
            input.layoutParams = lp(0, WRAP, 1f)
            counter.layoutParams = LinearLayout.LayoutParams(WRAP, dp(48))
        }
        val field = vbox(line, infoRow)
        val pill = hbox(attachBtn, field, galleryBtn).apply {
            gravity = Gravity.BOTTOM
            background = roundRect(pal.surfaceVariant, dpf(28f))
            minimumHeight = dp(56)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            field.layoutParams = lp(0, WRAP, 1f).apply { gravity = Gravity.CENTER_VERTICAL }
        }
        val sendBtn = fab(R.drawable.ic_send, pal.primaryContainer, pal.onPrimaryContainer, sizeDp = 56, iconDp = 24) { send() }.apply {
            contentDescription = tr("Invia")
            elevation = 0f
            // tieni premuto: invio pianificato
            setOnLongClickListener { scheduleMenu() }
        }
        val compose = hbox(pill, sendBtn).apply {
            gravity = Gravity.BOTTOM
            pill.layoutParams = lp(0, WRAP, 1f).apply { rightMargin = dp(8) }
            sendBtn.layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            setPadding(dp(8), dp(4), dp(8), dp(8))
        }

        previewList = hbox().apply { setPadding(dp(16), dp(4), dp(8), dp(4)) }
        previewRow = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(previewList)
            visibility = View.GONE
        }
        undoBar = UndoBar(this)
        // contenuto su un pannello chiaro con gli angoli superiori arrotondati
        val panel = vbox(list, undoBar, recipientHint, previewRow, compose).apply {
            (undoBar.layoutParams as LinearLayout.LayoutParams).setMargins(dp(12), dp(4), dp(12), dp(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(pal.screen)
                val r = dpf(28f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            clipToOutline = true
            list.layoutParams = lp(MATCH, 0, 1f)
        }

        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.chrome))
        // tastiera chiusa finché non si tocca il campo di scrittura
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        searchBar = buildSearchBar()
        selectBar = buildSelectBar()
        setContentView(vbox(toolbar, searchBar, selectBar, panel).apply {
            panel.layoutParams = lp(MATCH, 0, 1f)
        })
        styleSystemBars(pal.chrome, pal.dark)
        @Suppress("DEPRECATION")
        window.navigationBarColor = pal.screen
        loadSims()
        showHeader()
        MsgStore.addListener(onStoreChange)
        restoreDraft()
    }

    private fun addToContacts() {
        launch(Intent(Intent.ACTION_INSERT, android.provider.ContactsContract.Contacts.CONTENT_URI)
            .putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, address))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        undoBar.dismiss()
        clearSelection()
        closeSearch()
        saveDraft()
        input.setText("")
        if (readIntent(intent)) {
            // via subito i messaggi della chat di prima (potrebbe essere nascosta)
            msgs = emptyList()
            adapter.notifyDataSetChanged()
            showHeader(); restoreDraft(); reload()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (!HiddenChats.isLocked(this, thread)) Notifier.cancel(this, thread)
        reload()
        if (contactName.isNotEmpty()) refreshE2e()
    }

    override fun onPause() {
        resumed = false
        // uscendo dalla chat l'invio in attesa parte subito
        if (::undoBar.isInitialized) undoBar.dismiss()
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
        return address.isNotBlank()
    }

    private var pendingText: String? = null
    private lateinit var toolbar: LinearLayout
    private lateinit var searchBar: LinearLayout
    private lateinit var selectBar: LinearLayout
    private lateinit var undoBar: UndoBar
    private lateinit var infoRow: LinearLayout
    private lateinit var addContact: ImageView
    private lateinit var callBtn: View
    private lateinit var recipientHint: TextView
    /** Invio cifrato end-to-end attivo per questa chat. */
    private var e2eOn = false
    /** Vista "operatore": i messaggi cifrati si mostrano come viaggiano in rete. */
    private var showRaw = false

    private fun setShowRaw(on: Boolean) {
        showRaw = on
        adapter.notifyDataSetChanged()
        if (on) toast(tr("Vista dell'operatore: il testo cifrato che passa in rete"))
        refreshE2e()
    }
    private var contactName = ""
    private lateinit var previewRow: android.widget.HorizontalScrollView
    private lateinit var previewList: LinearLayout
    /** Foto scelta per il prossimo MMS (già ridotta e senza EXIF). */
    /** Foto, video e audio da inviare con il prossimo MMS. */
    private val picked = ArrayList<MmsPart>()
    private val isGroup get() = address.contains(',')

    private fun showHeader() {
        if (isGroup) {
            Thread {
                val names = address.split(',').map { a -> Contacts.lookup(this, a)?.first?.takeIf { it.isNotBlank() } ?: a }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    nameView.text = names.joinToString(", ")
                    avatar.setAvatar(null, thread, null, 40)
                    addContact.visibility = View.GONE
                    callBtn.visibility = View.GONE
                    recipientHint.text = tr("Invio di MMS (sperimentale) a {0}", names.joinToString(", ") { it.substringBefore(' ') })
                    recipientHint.visibility = View.VISIBLE
                }
            }.start()
            return
        }
        Thread {
            val c = Contacts.lookup(this, address)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val name = c?.first?.takeIf { it.isNotBlank() } ?: address
                nameView.text = name
                avatar.setAvatar(c?.first, thread, c?.second, 40)
                addContact.visibility = if (c == null && address.none { it.isLetter() }) View.VISIBLE else View.GONE
                recipientHint.text = tr("Invio di SMS a {0}", name.substringBefore(' '))
                contactName = name
                refreshE2e()
                // ai mittenti alfanumerici (banche, corrieri) non si può rispondere
                recipientHint.visibility = if (address.any { it.isLetter() }) View.GONE else View.VISIBLE
            }
        }.start()
    }

    private fun reload() {
        val t = thread
        // chat nascosta non ancora sbloccata: niente lettura né "segna come letto"
        if (HiddenChats.isLocked(this, t)) return
        MsgStore.run(this, {
            NativeCore.storeMarkThreadRead(t)
            MsgStore.messages(t).filter { it.folder != Folder.DRAFT }
        }) { result ->
            if (isDestroyed || t != thread) return@run
            val grew = result.size > msgs.size
            msgs = result
            adapter.notifyDataSetChanged()
            if (selected.isNotEmpty()) refreshSelection()
            if (searchQuery.isNotEmpty()) runSearch(jump = false)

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

    /** [at] = orario dell'invio pianificato, null = subito. */
    private fun send(at: Long? = null, confirmed: Boolean = false) {
        val text = input.text.toString()
        val media = picked.toList()
        // mai messaggi vuoti o di soli spazi
        if (text.isBlank() && media.isEmpty()) { if (text.isNotEmpty()) toast(tr("Scrivi prima il messaggio")); return }
        if (at == null && !confirmed && Prefs(this).confirmSend) { confirmSend(text, media.size); return }
        if (!App.isDefaultSmsApp(this)) {
            AlertDialog.Builder(this)
                .setMessage(tr("Per inviare SMS, SMS Privato deve essere l'app SMS predefinita."))
                .setPositiveButton(tr("Imposta")) { _, _ ->
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
                }
                .setNegativeButton(tr("Annulla"), null).showSafe()
            return
        }
        if (subs.size > 1 && subId < 0 && Prefs(this).sendSubId < 0) { pickSim { send(at, confirmed) }; return }
        input.setText("")
        clearPicked()
        val a = address
        val sub = if (subId >= 0) subId else Prefs(this).sendSubId
        if (at != null) {
            val app = applicationContext
            Thread({
                Scheduler.schedule(app, a, text, media, at, sub)
                runOnUiThread { MsgStore.changed(); toast(tr("Invio pianificato: {0}", whenLabel(at))) }
            }, "sms-schedule").start()
            if (!Scheduler.canExact(this)) offerExactAlarms()
            return
        }
        val undoSec = Prefs(this).undoSendSec
        if (undoSec > 0) { sendWithUndo(a, text, media, sub, undoSec); return }
        if (media.isNotEmpty() || isGroup) {
            val parts = media + listOfNotNull(text.takeIf { it.isNotBlank() }?.let { MmsPart.text(it) })
            Thread({ Mms.send(applicationContext, a, parts, sub); runOnUiThread { MsgStore.changed() } }, "mms-send").start()
            return
        }
        Thread({ SmsSender.send(applicationContext, a, text, sub); runOnUiThread { MsgStore.changed() } }, "sms-send").start()
    }

    // ---------- annulla invio ----------

    /** Messaggio in attesa di partire (si può ancora annullare): id nell'archivio. */
    private var undoId = -1L

    /**
     * Il messaggio si salva come pianificato tra [sec] secondi (così non si perde neanche se l'app si chiude)
     * e parte allo scadere della barra "Annulla", o subito se si esce dalla chat. "Annulla" lo toglie
     * dall'archivio e rimette testo e allegati nella barra di scrittura.
     */
    private fun sendWithUndo(a: String, text: String, media: List<MmsPart>, sub: Int, sec: Int) {
        undoBar.dismiss()
        val app = applicationContext
        Thread({
            val id = Scheduler.schedule(app, a, text, media, System.currentTimeMillis() + sec * 1000L, sub)
            runOnUiThread {
                MsgStore.changed()
                if (id < 0) { toast(tr("Messaggio non salvato")); return@runOnUiThread }
                val send = { undoId = -1L; Thread({ Scheduler.sendNow(app, id); Scheduler.rearm(app) }, "sms-send").start(); Unit }
                if (isDestroyed || !resumed) { send(); return@runOnUiThread }
                undoId = id
                adapter.notifyDataSetChanged()
                undoBar.show(tr("Invio in corso…"), sec * 1000L, commit = send) {
                    undoId = -1L
                    MsgStore.run(this, {
                        // solo se non è già partito
                        val still = Scheduler.queued().any { it.id == id }
                        if (still) NativeCore.storeDelete(id)
                        still
                    }) { removed ->
                        MsgStore.changed()
                        Thread({ Scheduler.rearm(app) }, "sms-rearm").start()
                        if (!removed || isDestroyed) return@run
                        if (input.text.isEmpty()) { input.setText(text); input.setSelection(text.length) }
                        if (media.isNotEmpty() && picked.isEmpty()) { picked += media; renderPicked() }
                    }
                }
            }
        }, "sms-undo").start()
    }

    /** Conferma prima dell'invio (opzione nelle impostazioni): evita invii per errore. */
    private fun confirmSend(body: String, attachments: Int) {
        hideKeyboard()
        val to = contactName.ifBlank { address.replace(",", ", ") }
        val preview = body.trim().let { if (it.length > 300) it.take(300) + "…" else it }
        val extra = if (attachments > 0) tr("{0} allegati", attachments) else null
        var dialog: AlertDialog? = null
        val actions = dialogActions(tr("Invia"), R.drawable.ic_send, { dialog?.dismiss() }) {
            dialog?.dismiss()
            send(null, confirmed = true)
        }
        val quote = text(listOfNotNull(preview.ifEmpty { null }, extra).joinToString("\n"), 16f, pal.text).apply {
            background = roundRect(pal.surfaceVariant, dpf(16f))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxLines = 8
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val content = vbox(
            text(tr("Inviare il messaggio?"), 22f, pal.text),
            text(tr("A: {0}", to), 14f, pal.textSecondary).apply { setPadding(0, dp(6), 0, dp(14)) },
            quote,
            actions,
        ).apply { setPadding(dp(24), dp(24), dp(24), dp(16)) }
        dialog = AlertDialog.Builder(this).setView(content).showSafe()
    }

    // ---------- invio pianificato ----------

    private fun whenLabel(t: Long): String = DateUtils.formatDateTime(
        this, t,
        DateUtils.FORMAT_SHOW_TIME or (if (DateUtils.isToday(t)) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL),
    )

    /** Tenendo premuto Invia o dal menu +: si sceglie subito data e ora. */
    private fun scheduleMenu(): Boolean {
        if (input.text.isBlank() && picked.isEmpty()) { toast(tr("Scrivi prima il messaggio")); return true }
        hideKeyboard()
        pickDateTime(tr("Pianifica l'invio"), defaultScheduleTime(System.currentTimeMillis()), tr("Pianifica"), R.drawable.ic_schedule_send) { send(it) }
        return true
    }

    /** Orario proposto: il minuto successivo (22:51:40 → 22:52); l'utente lo regola. */
    private fun defaultScheduleTime(now: Long): Long = (now / 60_000L + 1) * 60_000L

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(input.windowToken, 0)
    }

    /** Senza "Sveglie e promemoria" Android può ritardare l'invio di qualche minuto: lo si propone una volta. */
    private fun offerExactAlarms() {
        val p = getSharedPreferences("threads", MODE_PRIVATE)
        if (p.getBoolean("exact_offered", false) || android.os.Build.VERSION.SDK_INT < 31) return
        p.edit().putBoolean("exact_offered", true).apply()
        AlertDialog.Builder(this)
            .setMessage(tr("Per inviare all'orario esatto, consenti a SMS Privato \"Sveglie e promemoria\". Senza, Android può ritardare l'invio di qualche minuto."))
            .setPositiveButton(tr("Consenti")) { _, _ ->
                launch(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
            }
            .setNegativeButton(tr("Non ora"), null)
            .showSafe()
    }

    /** Tocco o pressione lunga su un messaggio pianificato: invia ora, modifica, cambia orario, elimina. */
    private fun queuedMenu(m: Msg) {
        val app = applicationContext
        val entries = mutableListOf(
            MenuEntry(R.drawable.ic_send, tr("Invia ora")) { Thread { Scheduler.sendNow(app, m); Scheduler.rearm(app) }.start() },
        )
        if (!m.e2eLocked) entries += MenuEntry(R.drawable.ic_edit, tr("Modifica il testo")) { editQueued(m) }
        entries += MenuEntry(R.drawable.ic_schedule_send, tr("Cambia data e ora")) {
            pickDateTime(tr("Cambia data e ora"), m.date, tr("Salva"), R.drawable.ic_check) { t ->
                Thread { Scheduler.reschedule(app, m.id, t); runOnUiThread { MsgStore.changed() } }.start()
            }
        }
        entries += MenuEntry(R.drawable.ic_delete, tr("Elimina")) {
            AlertDialog.Builder(this).setMessage(tr("Eliminare questo messaggio pianificato? Non verrà inviato."))
                .setPositiveButton(tr("Elimina")) { _, _ ->
                    MsgStore.write(this, { Trash.deleteMessage(app, m.id) }) { Thread { Scheduler.rearm(app) }.start() }
                }
                .setNegativeButton(tr("Annulla"), null).showSafe()
        }
        iconMenu(tr("Pianificato: {0}", whenLabel(m.date)), entries)
    }

    /** Cambia il testo di un messaggio pianificato (resta uguale l'orario). */
    private fun editQueued(m: Msg) {
        val field = EditText(this).apply {
            setText(m.body)
            setSelection(text.length)
            setTextColor(pal.text)
            textSize = 16f
            minLines = 2
            maxLines = 8
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = if (Prefs(this@ConversationActivity).incognitoKeyboard) EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0
            background = roundRect(pal.surfaceVariant, dpf(12f))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        var dialog: AlertDialog? = null
        val actions = dialogActions(tr("Salva"), R.drawable.ic_check, { dialog?.dismiss() }) {
            val body = field.text.toString()
            if (body.isBlank() && m.attachments.isEmpty()) { toast(tr("Scrivi prima il messaggio")); return@dialogActions }
            dialog?.dismiss()
            MsgStore.write(this, { NativeCore.storeSetBody(m.id, body, m.flags) })
        }
        val content = vbox(text(tr("Modifica il testo"), 22f, pal.text), field, actions).apply {
            setPadding(dp(24), dp(24), dp(24), dp(16))
            (field.layoutParams as LinearLayout.LayoutParams).topMargin = dp(16)
        }
        dialog = AlertDialog.Builder(this).setView(content).showSafe()
        dialog?.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        field.requestFocus()
    }

    private fun retry(m: Msg) {
        AlertDialog.Builder(this)
            .setMessage(tr("Messaggio non inviato. Riprovare?"))
            .setPositiveButton(tr("Riprova")) { _, _ ->
                Thread {
                    if (m.isMms) Mms.retry(applicationContext, m) else SmsSender.retry(applicationContext, m)
                    runOnUiThread { MsgStore.changed() }
                }.start()
            }
            .setNegativeButton(tr("Annulla"), null).showSafe()
    }

    private fun updateCounter() {
        val text = input.text.toString()
        // cifrato: si contano gli SMS del testo che parte davvero (più lungo, solo caratteri base)
        val c = if (text.isEmpty()) null else if (e2eOn) NativeCore.smsCount("A".repeat(E2e.cipherLength(text))) else NativeCore.smsCount(text)
        counter.text = when {
            picked.isNotEmpty() || isGroup -> tr("MMS (sperimentale)")
            e2eOn && c != null -> tr("Cifrato · {0} SMS", c[0])
            c == null -> ""
            c[0] > 1 -> tr("{0} SMS · {1}", c[0], c[1])
            c[1] <= 20 -> c[1].toString()
            else -> ""
        }
        updateInfoRow()
    }

    private fun updateInfoRow() {
        counter.visibility = if (counter.text.isNotEmpty()) View.VISIBLE else View.GONE
        infoRow.visibility = if (simChip.visibility == View.VISIBLE) View.VISIBLE else View.GONE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        cameraFile?.let { outState.putString(STATE_CAMERA, it.path) }
    }

    /** Menu del tasto [+]: le azioni che non sono "scegli una foto" (quella ha il suo tasto). */
    private fun plusMenu() {
        val mms = Prefs(this).mmsEnabled
        val entries = mutableListOf<MenuEntry>()
        if (mms) {
            entries += MenuEntry(R.drawable.ic_photo_camera, tr("Scatta una foto")) { takePhoto() }
            entries += MenuEntry(R.drawable.ic_image, tr("Galleria")) { pickAttachment() }
            entries += MenuEntry(R.drawable.ic_audio, tr("Audio")) { pickAudio() }
        }
        entries += MenuEntry(R.drawable.ic_quickreply, tr("Risposte rapide")) {
            QuickReplies.choose(this) { r ->
                val start = input.selectionStart.coerceAtLeast(0)
                val end = input.selectionEnd.coerceAtLeast(start)
                input.text.replace(start, end, r)
            }
        }
        entries += MenuEntry(R.drawable.ic_person, tr("Condividi un contatto")) { pickContact() }
        entries += MenuEntry(R.drawable.ic_schedule_send, tr("Pianifica l'invio")) { scheduleMenu() }
        if (!isGroup && contactName.isNotEmpty()) {
            entries += MenuEntry(R.drawable.ic_lock, tr("Crittografia end-to-end")) {
                E2e.manage(this, thread, contactName.ifBlank { address }) { refreshE2e() }
            }
        }
        iconMenu(null, entries)
    }

    /** File in cui la fotocamera salva lo scatto (cartella privata dell'app, passato con un permesso temporaneo). */
    private var cameraFile: java.io.File? = null

    /** Fotocamera di sistema: nessun permesso CAMERA, la foto arriva in un file nostro. */
    private fun takePhoto() {
        val f = java.io.File(Mms.exchangeDir(this), "cam-${System.currentTimeMillis()}.pdu")
        val uri = MmsFileProvider.uriFor(f)
        val i = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = android.content.ClipData.newRawUri("", uri)
        cameraFile = f
        runCatching { @Suppress("DEPRECATION") startActivityForResult(i, REQ_CAMERA) }
            .onFailure { cameraFile = null; toast(tr("Nessuna app fotocamera")) }
    }

    /** Selettore dei contatti di sistema: il nome e il numero scelti finiscono nel testo. */
    private fun pickContact() {
        val i = Intent(Intent.ACTION_PICK, android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI)
        runCatching { @Suppress("DEPRECATION") startActivityForResult(i, REQ_CONTACT) }
            .onFailure { toast(tr("Nessuna app per scegliere i contatti")) }
    }

    private fun insertContact(uri: android.net.Uri) {
        val cols = arrayOf(
            android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        val (name, number) = runCatching {
            contentResolver.query(uri, cols, null, null, null)?.use { c ->
                if (c.moveToFirst()) (c.getString(0) ?: "") to (c.getString(1) ?: "") else null
            }
        }.getOrNull() ?: run { toast(tr("Contatto non leggibile")); return }
        val text = listOf(name, number).filter { it.isNotBlank() }.joinToString(": ")
        if (text.isEmpty()) return
        val start = input.selectionStart.coerceAtLeast(0)
        val end = input.selectionEnd.coerceAtLeast(start)
        input.text.replace(start, end, text)
    }

    /** Scelta di una foto: selettore di sistema, nessun permesso di accesso alla galleria. */
    /** Foto e video dalla galleria (anche più di uno). */
    private fun pickAttachment() {
        val i = if (android.os.Build.VERSION.SDK_INT >= 33) {
            Intent(android.provider.MediaStore.ACTION_PICK_IMAGES)
                .putExtra(android.provider.MediaStore.EXTRA_PICK_IMAGES_MAX, 10)
        } else {
            Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        runCatching { @Suppress("DEPRECATION") startActivityForResult(i, REQ_PICK_IMAGE) }
            .onFailure { toast(tr("Nessuna app per scegliere le foto")) }
    }

    private fun pickAudio() {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("audio/*").addCategory(Intent.CATEGORY_OPENABLE)
        runCatching { @Suppress("DEPRECATION") startActivityForResult(i, REQ_PICK_AUDIO) }
            .onFailure { toast(tr("Nessuna app per scegliere un audio")) }
    }

    @Deprecated("API di sistema")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (ChatExport.onResult(this, requestCode, resultCode, data)) return
        if (requestCode == REQ_DETAILS) {
            when (resultCode) {
                ContactDetailsActivity.RESULT_CLOSE_CHAT -> finish()
                ContactDetailsActivity.RESULT_SEARCH -> openSearch()
                ContactDetailsActivity.RESULT_FOCUS -> { focusId = data?.getLongExtra(EXTRA_FOCUS_ID, -1) ?: -1; reload() }
            }
            return
        }
        if (requestCode == REQ_CONTACT) {
            data?.data?.takeIf { resultCode == RESULT_OK }?.let { insertContact(it) }
            return
        }
        if (requestCode == REQ_CAMERA) {
            val f = cameraFile
            cameraFile = null
            if (f == null) return
            if (resultCode != RESULT_OK || !f.exists() || f.length() == 0L) { f.delete(); return }
            loadMedia(listOf(MmsFileProvider.uriFor(f)), "image/jpeg") { f.delete() }
            return
        }
        if ((requestCode != REQ_PICK_IMAGE && requestCode != REQ_PICK_AUDIO) || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<android.net.Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { uris += it } }
        if (uris.isEmpty()) data.data?.let { uris += it }
        loadMedia(uris) {}
    }

    /**
     * Prepara foto, video e audio per l'MMS fuori dal thread principale. Le foto si riducono per
     * stare nello spazio rimasto; video e audio si inviano così come sono, se ci stanno.
     */
    private fun loadMedia(uris: List<android.net.Uri>, forcedMime: String? = null, after: () -> Unit) {
        val sub = if (subId >= 0) subId else Prefs(this).sendSubId
        val app = applicationContext
        val used = picked.sumOf { it.data.size }
        Thread({
            val max = Mms.maxBytes(app, sub)
            // margine per il testo e le intestazioni dell'MMS
            var left = max - used - 8 * 1024
            val parts = ArrayList<MmsPart>()
            val problems = LinkedHashSet<String>()
            for (uri in uris.take(10)) {
                if (left < 16 * 1024) { problems += tr("Spazio dell'MMS esaurito ({0} KB al massimo)", max / 1024); break }
                val mime = forcedMime ?: runCatching { app.contentResolver.getType(uri) }.getOrNull().orEmpty()
                val part = try {
                    when {
                        mime.startsWith("image/") || mime.isEmpty() -> MmsPart.photo(app, uri, left)
                        Media.isVideo(mime) || Media.isAudio(mime) ->
                            MmsPart(mime, Media.displayName(app, uri), Media.readLimited(app, uri, left))
                        else -> null
                    }
                } catch (e: Media.TooBig) {
                    problems += tr("File troppo grande per un MMS ({0} KB al massimo)", left / 1024); null
                } catch (e: Exception) {
                    null
                }
                if (part == null) { if (problems.isEmpty()) problems += tr("Impossibile aprire il file"); continue }
                parts += part
                left -= part.data.size
            }
            after()
            runOnUiThread {
                if (isDestroyed) { parts.forEach { it.data.fill(0) }; return@runOnUiThread }
                problems.forEach { toast(it) }
                if (parts.isNotEmpty()) { picked += parts; renderPicked() }
            }
        }, "mms-media").start()
    }

    private fun clearPicked() {
        picked.clear()
        renderPicked()
    }

    /** Anteprime di ciò che partirà con l'MMS, ognuna con la sua ✕. */
    private fun renderPicked() {
        previewList.removeAllViews()
        previewRow.visibility = if (picked.isEmpty()) View.GONE else View.VISIBLE
        for (p in picked.toList()) {
            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundRect(pal.surfaceVariant, dpf(16f))
                clipToOutline = true
            }
            val size = dp(96)
            when {
                p.mime.startsWith("image/") -> {
                    thumb.contentDescription = tr("Foto")
                    thumb.setImageBitmap(decodeSampled(p.data, size))
                }
                Media.isVideo(p.mime) -> {
                    thumb.contentDescription = tr("Video")
                    thumb.setImageBitmap(Media.videoFrame(p.data, size))
                }
                else -> {
                    thumb.contentDescription = p.name.ifBlank { tr("Audio") }
                    thumb.scaleType = ImageView.ScaleType.CENTER
                    thumb.setImageResource(R.drawable.ic_audio)
                    thumb.imageTintList = android.content.res.ColorStateList.valueOf(pal.textSecondary)
                }
            }
            val badge = if (Media.isVideo(p.mime)) icon(R.drawable.ic_play, 0xFFFFFFFF.toInt(), 28) else null
            val remove = icon(R.drawable.ic_close, pal.text, 18).apply {
                contentDescription = tr("Rimuovi")
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = oval(pal.surfaceVariant)
                setOnClickListener { picked.remove(p); p.data.fill(0); renderPicked() }
            }
            val tile = FrameLayout(this).apply {
                addView(thumb, FrameLayout.LayoutParams(size, size))
                badge?.let { addView(it, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)) }
                addView(remove, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(4), dp(4), 0) })
            }
            previewList.addView(tile, LinearLayout.LayoutParams(size, size).apply { rightMargin = dp(8) })
        }
        updateCounter()
    }

    /** Stato della cifratura: suggerimento nel campo, riga sopra la barra e contatore. */
    private fun refreshE2e() {
        if (isGroup) return
        val t = thread
        MsgStore.run(this, { NativeCore.e2eStatus(t) }) { st ->
            if (isDestroyed || t != thread) return@run
            e2eOn = st == 1
            input.hint = if (e2eOn) tr("Messaggio cifrato") else tr("Messaggio")
            recipientHint.text = if (showRaw) "👁 " + tr("Vista dell'operatore · tocca ⋮ per tornare al testo decifrato")
            else if (e2eOn) "🔒 " + tr("SMS cifrati end-to-end con {0}", contactName.substringBefore(' '))
            else tr("Invio di SMS a {0}", contactName.substringBefore(' '))
            updateCounter()
        }
    }

    private fun onMessageTap(m: Msg) {
        val pending = m.pendingMms
        when {
            m.id == undoId -> Unit
            m.e2eSameRole -> E2e.askSwapRole(this, m.thread, contactName.ifBlank { address }) { refreshE2e() }
            m.e2eLocked -> E2e.askDecrypt(this, m, contactName.ifBlank { address })
            m.folder == Folder.FAILED -> retry(m)
            m.folder == Folder.QUEUED -> queuedMenu(m)
            pending != null -> {
                toast(tr("Scaricamento in corso"))
                val app = applicationContext
                Thread { Mms.download(app, m.id, pending.file, pending.name, m.subId) }.start()
            }
            Media.viewable(m.attachments).isNotEmpty() -> openMedia(Media.viewable(m.attachments), 0)
        }
    }

    // ---------- selezione di più messaggi ----------

    private val selected = LinkedHashSet<Long>()
    private lateinit var selectCount: TextView
    private lateinit var selectStar: ImageView

    private fun buildSelectBar(): LinearLayout {
        selectCount = text("", 20f, pal.text).apply { maxLines = 1 }
        selectStar = toolbarIcon(R.drawable.ic_star_border, tr("Messaggio speciale")) { starSelected() }
        return hbox(
            toolbarIcon(R.drawable.ic_close, tr("Annulla la selezione")) { clearSelection() },
            selectCount,
            toolbarIcon(R.drawable.ic_copy, tr("Copia testo")) { copySelected() },
            selectStar,
            toolbarIcon(R.drawable.ic_delete, tr("Elimina")) { deleteSelected() },
            toolbarIcon(R.drawable.ic_more_vert, tr("Altre opzioni")) { selectedMenu() },
        ).apply {
            selectCount.layoutParams = lp(0, WRAP, 1f).apply { leftMargin = dp(12) }
            setPadding(dp(4), dp(12), dp(4), dp(12))
            visibility = View.GONE
        }
    }

    private fun selectedMsgs() = msgs.filter { it.id in selected }

    private fun toggleSelected(m: Msg) {
        if (m.id == undoId) return
        if (!selected.remove(m.id)) selected += m.id
        refreshSelection()
    }

    private fun clearSelection() {
        if (selected.isEmpty()) return
        selected.clear()
        refreshSelection()
    }

    private fun refreshSelection() {
        // messaggi spariti nel frattempo (eliminati, partiti) escono dalla selezione
        selected.retainAll(msgs.map { it.id }.toSet())
        val on = selected.isNotEmpty()
        if (on) closeSearch()
        selectBar.visibility = if (on) View.VISIBLE else View.GONE
        toolbar.visibility = if (on || searchBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        selectCount.text = selected.size.toString()
        val allStarred = on && selectedMsgs().all { it.starred }
        selectStar.setImageResource(if (allStarred) R.drawable.ic_star else R.drawable.ic_star_border)
        selectStar.contentDescription = if (allStarred) tr("Togli la stella") else tr("Messaggio speciale")
        adapter.notifyDataSetChanged()
    }

    private fun copySelected() {
        val list = selectedMsgs()
        copy(list.joinToString("\n") { it.body }, true)
        clearSelection()
    }

    private fun starSelected() {
        val list = selectedMsgs()
        val on = !list.all { it.starred }
        MsgStore.write(this, { list.forEach { NativeCore.storeSetStarred(it.id, on) } })
        toast(if (on) tr("Aggiunto ai messaggi speciali") else tr("Tolto dai messaggi speciali"))
        clearSelection()
    }

    private fun deleteSelected() {
        val ids = selectedMsgs().map { it.id }
        if (ids.isEmpty()) return
        val app = applicationContext
        val trash = Prefs(this).trashEnabled
        val question = when {
            ids.size == 1 && trash -> tr("Spostare questo messaggio nel cestino?")
            ids.size == 1 -> tr("Eliminare questo messaggio?")
            trash -> tr("Spostare {0} messaggi nel cestino?", ids.size)
            else -> tr("Eliminare {0} messaggi? Non si può annullare.", ids.size)
        }
        AlertDialog.Builder(this).setMessage(question)
            .setPositiveButton(tr("Elimina")) { _, _ ->
                MsgStore.write(this, { ids.forEach { Trash.deleteMessage(app, it) } }) { Thread { Scheduler.rearm(app) }.start() }
                clearSelection()
            }
            .setNegativeButton(tr("Annulla"), null).showSafe()
    }

    /** ⋮ della selezione: con un solo messaggio tutte le sue azioni, con più messaggi l'inoltro. */
    private fun selectedMenu() {
        val list = selectedMsgs()
        if (list.size == 1) { val m = list[0]; clearSelection(); messageMenu(m); return }
        iconMenu(null, listOf(
            MenuEntry(R.drawable.ic_forward, tr("Inoltra")) {
                startActivity(Intent(this, NewMessageActivity::class.java).putExtra(EXTRA_TEXT, list.joinToString("\n") { it.body }))
                clearSelection()
            },
        ))
    }

    // ---------- cerca nella chat ----------

    private lateinit var searchField: EditText
    private lateinit var searchCount: TextView
    /** Testo cercato (già senza maiuscole e accenti) e posizioni dei messaggi trovati. */
    private var searchQuery = ""
    private var searchHits: List<Int> = emptyList()
    private var searchIndex = -1

    private fun buildSearchBar(): LinearLayout {
        searchField = EditText(this).apply {
            hint = tr("Cerca nella conversazione")
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.text)
            textSize = 16f
            background = null
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH or
                (if (Prefs(this@ConversationActivity).incognitoKeyboard) EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = runSearch(jump = true)
            })
            setOnEditorActionListener { _, _, _ -> hideKeyboard(); stepSearch(-1); true }
        }
        searchCount = text("", 13f, pal.textSecondary).apply { setPadding(dp(4), 0, dp(4), 0) }
        return hbox(
            toolbarIcon(R.drawable.ic_arrow_back, tr("Chiudi la ricerca")) { closeSearch() },
            searchField,
            searchCount,
            toolbarIcon(R.drawable.ic_chevron_up, tr("Precedente")) { stepSearch(-1) },
            toolbarIcon(R.drawable.ic_chevron_down, tr("Successivo")) { stepSearch(1) },
        ).apply {
            searchField.layoutParams = lp(0, WRAP, 1f)
            setPadding(dp(4), dp(12), dp(4), dp(12))
            visibility = View.GONE
        }
    }

    fun openSearch() {
        clearSelection()
        searchBar.visibility = View.VISIBLE
        toolbar.visibility = View.GONE
        searchField.requestFocus()
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(searchField, 0)
    }

    private fun closeSearch() {
        if (!::searchBar.isInitialized || searchBar.visibility != View.VISIBLE) return
        searchBar.visibility = View.GONE
        if (selected.isEmpty()) toolbar.visibility = View.VISIBLE
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(searchField.windowToken, 0)
        searchField.setText("")
        searchQuery = ""
        searchHits = emptyList()
        adapter.notifyDataSetChanged()
    }

    /** Ricalcola i risultati; con [jump] va al più recente. */
    private fun runSearch(jump: Boolean) {
        searchQuery = foldText(searchField.text.toString().trim())
        searchHits = if (searchQuery.isEmpty()) emptyList()
        else msgs.indices.filter { i -> foldText(msgs[i].body).contains(searchQuery) }
        if (jump || searchIndex !in searchHits.indices) searchIndex = searchHits.size - 1
        showSearchPosition(scroll = jump)
        adapter.notifyDataSetChanged()
    }

    private fun stepSearch(dir: Int) {
        if (searchHits.isEmpty()) return
        searchIndex = (searchIndex + dir).coerceIn(0, searchHits.size - 1)
        showSearchPosition()
    }

    private fun showSearchPosition(scroll: Boolean = true) {
        searchCount.text = when {
            searchQuery.isEmpty() -> ""
            searchHits.isEmpty() -> tr("Nessun risultato")
            else -> tr("{0} di {1}", searchIndex + 1, searchHits.size)
        }
        if (scroll) searchHits.getOrNull(searchIndex)?.let { list.setSelectionFromTop(it, dp(48)) }
    }

    /** Evidenzia nel testo le parti che corrispondono alla ricerca (senza maiuscole; accenti al meglio). */
    private fun highlight(s: String): CharSequence {
        if (searchQuery.isEmpty()) return s
        val folded = foldText(s)
        // la piegatura degli accenti cambia la lunghezza solo in casi rari: lì niente evidenziazione
        if (folded.length != s.length || !folded.contains(searchQuery)) return s
        val out = android.text.SpannableString(s)
        var i = folded.indexOf(searchQuery)
        while (i >= 0) {
            out.setSpan(android.text.style.BackgroundColorSpan(if (pal.dark) 0x99B8860B.toInt() else 0x99FFD54F.toInt()),
                i, i + searchQuery.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i = folded.indexOf(searchQuery, i + searchQuery.length)
        }
        return out
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            selected.isNotEmpty() -> clearSelection()
            searchBar.visibility == View.VISIBLE -> closeSearch()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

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
            .setNegativeButton(tr("Annulla"), null).showSafe()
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
        // chat cifrata: si può vedere il testo come lo vede l'operatore, e tornare al testo decifrato
        if (e2eOn || msgs.any { it.e2e }) {
            entries += if (!showRaw) MenuEntry(R.drawable.ic_visibility_off, tr("Mostra come lo vede l'operatore")) { setShowRaw(true) }
            else MenuEntry(R.drawable.ic_lock, tr("Mostra il testo decifrato")) { setShowRaw(false) }
        }
        entries += MenuEntry(R.drawable.ic_search, tr("Cerca nella conversazione")) { openSearch() }
        entries += MenuEntry(R.drawable.ic_copy, tr("Copia numero")) { copy(address, false) }
        entries += MenuEntry(R.drawable.ic_description, tr("Esporta la chat")) {
            ChatExport.start(this, thread, contactName.ifBlank { nameView.text.toString().ifBlank { address } })
        }
        entries += MenuEntry(R.drawable.ic_report, tr("Sposta nello spam")) {
            MsgStore.write(this, { NativeCore.storeSetThreadSpam(thread, true) }) { finish() }
        }
        if (numeric && Blocked.available(this)) entries += MenuEntry(R.drawable.ic_block, tr("Blocca numero")) {
            if (Blocked.add(this, address)) toast(tr("Numero bloccato: non riceverai più messaggi e chiamate"))
        }
        // mittenti con nome: Android non li blocca, se ne occupa il filtro spam dell'app
        if (!numeric && !isGroup) entries += MenuEntry(R.drawable.ic_block, tr("Blocca mittente")) {
            val p = Prefs(this)
            val name = address.trim()
            if (p.spamList.lines().none { it.trim().equals(name, ignoreCase = true) }) p.spamList = p.spamList.trimEnd() + "\n" + name
            if (!p.spamEnabled) p.spamEnabled = true
            MsgStore.write(this, { NativeCore.storeSetThreadSpam(thread, true) }) {
                toast(tr("{0} bloccato: i suoi messaggi andranno nello spam", name))
                finish()
            }
        }
        entries += MenuEntry(R.drawable.ic_delete, tr("Elimina conversazione")) { confirmDeleteThread(this, thread) { finish() } }
        iconMenu(null, entries)
    }

    private fun messageMenu(m: Msg) {
        val entries = mutableListOf(MenuEntry(R.drawable.ic_copy, tr("Copia testo")) { copy(m.body, true) })
        NativeCore.otpCode(m.body)?.let { code -> entries += MenuEntry(R.drawable.ic_key, tr("Copia codice {0}", code)) { copy(code, true) } }
        if (m.folder == Folder.FAILED) entries += MenuEntry(R.drawable.ic_refresh, tr("Riprova")) { retry(m) }
        entries += if (m.starred) MenuEntry(R.drawable.ic_star_border, tr("Togli la stella")) {
            MsgStore.write(this, { NativeCore.storeSetStarred(m.id, false) })
        } else MenuEntry(R.drawable.ic_star, tr("Messaggio speciale")) {
            MsgStore.write(this, { NativeCore.storeSetStarred(m.id, true) })
            toast(tr("Aggiunto ai messaggi speciali"))
        }
        entries += MenuEntry(R.drawable.ic_check_circle, tr("Seleziona")) { toggleSelected(m) }
        entries += MenuEntry(R.drawable.ic_forward, tr("Inoltra")) {
            startActivity(Intent(this, NewMessageActivity::class.java).putExtra(EXTRA_TEXT, m.body))
        }
        entries += MenuEntry(R.drawable.ic_info, tr("Dettagli")) { details(m) }
        entries += MenuEntry(R.drawable.ic_delete, tr("Elimina")) {
            val app = applicationContext
            AlertDialog.Builder(this).setMessage(if (Prefs(this).trashEnabled) tr("Spostare questo messaggio nel cestino?") else tr("Eliminare questo messaggio?"))
                .setPositiveButton(tr("Elimina")) { _, _ -> MsgStore.write(this, { Trash.deleteMessage(app, m.id) }) }
                .setNegativeButton(tr("Annulla"), null).showSafe()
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
            .setPositiveButton(tr("Chiudi"), null).showSafe()
    }

    private fun copy(text: String, sensitive: Boolean) {
        val clip = ClipData.newPlainText("sms", text)
        if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        if (android.os.Build.VERSION.SDK_INT < 33) toast(tr("Copiato"))
    }

    private fun statusLabel(m: Msg): String? = when {
        m.id == undoId -> tr("In invio…")
        m.folder == Folder.QUEUED -> tr("Pianificato: {0}", whenLabel(m.date))
        m.folder == Folder.OUTBOX -> tr("In invio…")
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
        /** Foto e video del messaggio: fino a 4 riquadri, l'ultimo con "+N" se ce ne sono altri. */
        private val mediaBox = LinearLayout(this@ConversationActivity).apply { orientation = VERTICAL }
        private val tiles = ArrayList<Tile>()

        private inner class Tile {
            val image = ImageView(this@ConversationActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                background = roundRect(pal.surfaceVariant, dpf(20f))
            }
            val play = icon(R.drawable.ic_play, 0xFFFFFFFF.toInt(), 40).apply {
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = oval(0x66000000)
            }
            val more = text("", 28f, 0xFFFFFFFF.toInt(), medium = true, gravity = Gravity.CENTER).apply {
                background = roundRect(0x88000000.toInt(), dpf(20f))
            }
            val frame = FrameLayout(this@ConversationActivity).apply {
                addView(image, FrameLayout.LayoutParams(MATCH, MATCH))
                addView(play, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
                addView(more, FrameLayout.LayoutParams(MATCH, MATCH))
            }
            var file: String? = null
        }
        private val meta = text("", 11f, pal.textSecondary)

        init {
            orientation = VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
            day.setPadding(0, dp(12), 0, dp(8))
            addView(day, lp(MATCH, WRAP))
            addView(mediaBox, lp(WRAP, WRAP))
            body.setPadding(dp(14), dp(9), dp(14), dp(9))
            body.setTextIsSelectable(false)
            body.autoLinkMask = Linkify.WEB_URLS or Linkify.PHONE_NUMBERS or Linkify.EMAIL_ADDRESSES
            body.linksClickable = true
            addView(body, lp(WRAP, WRAP))
            meta.setPadding(dp(8), dp(2), dp(8), dp(4))
            addView(meta, lp(WRAP, WRAP))
        }

        private fun bindMedia(list: List<Attachment>) {
            val shown = list.take(4)
            while (tiles.size < shown.size) tiles += Tile().also { mediaBox.addView(it.frame) }
            mediaBox.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
            val w = dp(240)
            val h = if (shown.size == 1) dp(240) else dp(150)
            tiles.forEachIndexed { i, t ->
                val a = shown.getOrNull(i)
                t.frame.visibility = if (a == null) View.GONE else View.VISIBLE
                t.file = a?.file
                if (a == null) { t.image.setImageDrawable(null); return@forEachIndexed }
                t.frame.layoutParams = LayoutParams(w, h).apply { bottomMargin = dp(2) }
                t.play.visibility = if (Media.isVideo(a.mime)) View.VISIBLE else View.GONE
                val extra = list.size - shown.size
                t.more.visibility = if (i == shown.size - 1 && extra > 0) View.VISIBLE else View.GONE
                t.more.text = "+$extra"
                t.image.contentDescription = if (a.isImage) tr("Foto") else tr("Video")
                val file = a.file
                thumbs.get(file)?.let { t.image.setImageBitmap(it); return@forEachIndexed }
                t.image.setImageDrawable(null)
                val video = Media.isVideo(a.mime)
                MsgStore.run(this@ConversationActivity, {
                    listOfNotNull(MsgStore.attachment(file)?.let { b ->
                        (if (video) Media.videoFrame(b, w) else decodeSampled(b, w)).also { b.fill(0) }
                    })
                }) { result ->
                    val bmp = result.firstOrNull() ?: return@run
                    thumbs.put(file, bmp)
                    if (t.file == file) t.image.setImageBitmap(bmp)
                }
            }
        }

        fun bind(m: Msg, newDay: Boolean, joinedAbove: Boolean, joinedBelow: Boolean) {
            day.visibility = if (newDay) View.VISIBLE else View.GONE
            if (newDay) day.text = DateUtils.formatDateTime(context, m.date, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY)
            val pending = m.pendingMms
            val visual = m.attachments.filter { Media.isVisual(it) }
            val others = m.attachments.filter { !Media.isVisual(it) && it.mime != Attachment.PENDING }
            body.text = when {
                showRaw && m.e2e -> m.raw.ifEmpty { tr("(testo cifrato non salvato per questo messaggio)") }
                (m.e2eLocked || m.e2eReplay) && showRaw -> m.body
                m.e2eReplay -> "⚠ " + tr("Messaggio ripetuto o troppo vecchio: scartato per sicurezza")
                m.e2eSameRole -> "🔒 " + tr("Avete inserito entrambi la stessa chiave: tocca per risolvere")
                m.e2eLocked -> "🔒 " + tr("Messaggio cifrato: tocca per decifrarlo con la chiave")
                pending != null && m.status == Status.FAILED -> tr("Scaricamento dell'MMS non riuscito ({0} KB): tocca per riprovare", (pending.size + 1023) / 1024)
                pending != null -> tr("MMS da scaricare ({0} KB): tocca per scaricare", (pending.size + 1023) / 1024)
                others.isNotEmpty() -> (listOf(m.body).filter { it.isNotBlank() } + others.map {
                    (if (Media.isAudio(it.mime)) "🎵 " + tr("Audio") + " · " + tr("tocca per ascoltare") else "📎 " + it.name.ifBlank { it.mime })
                }).joinToString("\n")
                else -> highlight(m.body)
            }
            body.visibility = if (body.text.isEmpty() && visual.isNotEmpty()) View.GONE else View.VISIBLE
            body.typeface = if (showRaw && (m.e2e || m.e2eLocked || m.e2eReplay)) android.graphics.Typeface.MONOSPACE else android.graphics.Typeface.DEFAULT
            bindMedia(visual)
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
            val shown = status?.let { "$time · $it" } ?: time
            val star = if (m.starred) "★ " else ""
            meta.text = star + when {
                m.e2e -> "🔒 $shown"
                m.plainInE2e -> "⚠ " + tr("Non cifrato: potrebbe non essere di {0}", contactName.ifBlank { address }.substringBefore(' ')) + " · $shown"
                else -> shown
            }
            meta.setTextColor(if (failed || m.plainInE2e) pal.red else pal.textSecondary)
            if (m.plainInE2e) meta.visibility = View.VISIBLE
            setPadding(dp(4), if (joinedAbove) dp(1) else dp(4), dp(4), if (joinedBelow) dp(1) else dp(2))
            // messaggio selezionato: fondo dell'accento, tenue
            setBackgroundColor(if (m.id in selected) (pal.primary and 0x00FFFFFF) or 0x33000000 else 0)
            if (m.starred) meta.visibility = View.VISIBLE
            val g = if (mine) Gravity.END else Gravity.START
            (body.layoutParams as LayoutParams).gravity = g
            (mediaBox.layoutParams as LayoutParams).gravity = g
            (meta.layoutParams as LayoutParams).gravity = g
            body.requestLayout()
        }
    }

    private fun textSizeSp() = when (Prefs(this).textSize) { 0 -> 14f; 2 -> 19f; else -> 16f }

    companion object {
        private const val REQ_PICK_IMAGE = 21
        private const val REQ_DETAILS = 22
        private const val REQ_CAMERA = 23
        private const val REQ_CONTACT = 24
        private const val REQ_PICK_AUDIO = 25
        private const val STATE_CAMERA = "camera_file"
        /** Miniature decifrate, solo in memoria. */
        private val thumbs = object : android.util.LruCache<String, Bitmap>(8 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }

        /** Decodifica ridotta (lato lungo ≈ [max] pixel) per non sprecare memoria. */
        fun decodeSampled(bytes: ByteArray, max: Int): Bitmap? {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            var sample = 1
            while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= max) sample *= 2
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }

        const val EXTRA_THREAD = "thread"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_FOCUS_ID = "focus_id"
        const val EXTRA_TEXT = "text"
    }
}
