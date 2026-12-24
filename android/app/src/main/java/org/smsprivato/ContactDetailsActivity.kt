package org.smsprivato

import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Dettagli della conversazione: si apre toccando nome o foto nella chat. */
class ContactDetailsActivity : BaseActivity() {

    private var thread = ""
    private var address = ""
    private val isGroup get() = address.contains(',')
    private val numeric get() = address.none { it.isLetter() }
    private lateinit var notifySubtitle: TextView
    private lateinit var e2eSubtitle: TextView
    private var displayName = ""
    override val chatThread get() = thread
    private lateinit var archiveLabel: TextView
    private lateinit var hiddenLabel: TextView
    private lateinit var soundSubtitle: TextView
    private lateinit var soundRow: View
    private lateinit var contactAction: Pair<ImageView, TextView>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        thread = intent.getStringExtra(ConversationActivity.EXTRA_THREAD) ?: run { finish(); return }
        address = intent.getStringExtra(ConversationActivity.EXTRA_ADDRESS) ?: thread
        val people = address.split(',').map { it.trim() }.filter { it.isNotEmpty() }

        val back = ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_back)
            imageTintList = ColorStateList.valueOf(pal.text)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ripple(pal.ripple, null, oval(0xFFFFFFFF.toInt()))
            contentDescription = tr("Indietro")
            setOnClickListener { finish() }
        }
        val avatar = ImageView(this)
        val name = text("", 26f, pal.text, gravity = Gravity.CENTER)
        val number = text(if (isGroup) "" else address, 16f, pal.textSecondary, gravity = Gravity.CENTER)

        val call = action(R.drawable.ic_call, tr("Chiama")) { launch(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", address, null))) }
        contactAction = actionParts(R.drawable.ic_person, tr("Dati di contatto"))
        val contact = actionBox(contactAction) { openContact(people.first()) }
        val search = action(R.drawable.ic_search, tr("Cerca")) { searchInThread() }
        val actions = hbox().apply {
            gravity = Gravity.TOP
            val list = if (isGroup) listOf(search) else if (numeric) listOf(call, contact, search) else listOf(search)
            list.forEach { addView(it, lp(0, WRAP, 1f)) }
            setPadding(dp(8), dp(20), dp(8), dp(20))
        }

        e2eSubtitle = text("", 13f, pal.textSecondary)
        val e2eRow = option(R.drawable.ic_lock, text(tr("Crittografia end-to-end"), 16f, pal.text), e2eSubtitle) {
            E2e.manage(this, thread, displayName.ifBlank { address }) { refresh() }
        }
        if (isGroup) e2eRow.visibility = View.GONE
        notifySubtitle = text("", 13f, pal.textSecondary)
        val notify = option(R.drawable.ic_notifications, text(tr("Notifiche"), 16f, pal.text), notifySubtitle) { chooseNotifications() }
        soundSubtitle = text("", 13f, pal.textSecondary)
        soundRow = option(R.drawable.ic_ringtone, text(tr("Suono e vibrazione"), 16f, pal.text), soundSubtitle) { chooseSound() }
        archiveLabel = text("", 16f, pal.text)
        val archive = option(R.drawable.ic_archive, archiveLabel, null) { toggleArchive() }
        hiddenLabel = text("", 16f, pal.text)
        val hidden = option(R.drawable.ic_visibility_off, hiddenLabel, null) { toggleHidden() }
        val export = option(R.drawable.ic_description, text(tr("Esporta la chat"), 16f, pal.text), null) {
            ChatExport.start(this, thread, displayName.ifBlank { address })
        }
        val delete = option(R.drawable.ic_delete, text(tr("Elimina conversazione"), 16f, pal.text), null) {
            confirmDeleteThread(this, thread) { setResult(RESULT_CLOSE_CHAT); finish() }
        }
        val block = option(R.drawable.ic_block, text(tr("Blocca e segnala come spam"), 16f, pal.red), null, tint = pal.red) { blockAndReport() }
        if (isGroup || !numeric) (block.getChildAt(1) as? LinearLayout)?.let { ((it.getChildAt(0)) as TextView).text = tr("Segnala come spam") }

        val participants = vbox().apply {
            background = roundRect(pal.screen, dpf(20f))
            setPadding(dp(4), dp(8), dp(4), dp(8))
            addView(text(if (people.size == 1) tr("1 altra persona") else tr("{0} altre persone", people.size), 14f, pal.textSecondary).apply {
                setPadding(dp(16), dp(8), dp(16), dp(8))
            })
        }

        val content = vbox(
            hbox(back).apply { setPadding(dp(4), dp(8), 0, 0) },
            avatar, name, number, actions,
            e2eRow, notify, soundRow, archive, hidden, export, delete, block, participants,
        ).apply {
            avatar.layoutParams = lp(dp(96), dp(96)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) }
            name.setPadding(dp(24), dp(16), dp(24), dp(2))
            for (i in 5 until childCount) {
                (getChildAt(i).layoutParams as LinearLayout.LayoutParams).setMargins(dp(16), 0, dp(16), dp(4))
            }
            (participants.layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
            setPadding(0, 0, 0, dp(24))
        }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.chrome))
        setContentView(ScrollView(this).apply { addView(content) })
        styleSystemBars(pal.chrome, pal.dark)

        Thread {
            val found = people.map { a -> a to Contacts.lookup(this, a) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val first = found.first().second
                name.text = if (isGroup) found.joinToString(", ") { (a, c) -> c?.first?.takeIf { it.isNotBlank() } ?: a }
                else first?.first?.takeIf { it.isNotBlank() } ?: address
                displayName = name.text.toString()
                avatar.setAvatar(if (isGroup) null else first?.first, thread, if (isGroup) null else first?.second, 96)
                if (!isGroup && first == null) contactAction.second.text = tr("Aggiungi contatto")
                if (!isGroup && first == null) number.visibility = View.GONE
                found.forEach { (a, c) -> participants.addView(participantRow(a, c)) }
            }
        }.start()
        refresh()
    }

    private fun refresh() {
        val until = ThreadPrefs.mutedUntil(this, thread)
        notifySubtitle.text = when {
            until == 0L -> tr("Attive")
            until == ThreadPrefs.FOREVER -> tr("Disattivate")
            else -> tr("Disattivate fino alle {0}", DateUtils.formatDateTime(this, until, DateUtils.FORMAT_SHOW_TIME or
                (if (DateUtils.isToday(until)) 0 else DateUtils.FORMAT_SHOW_WEEKDAY)))
        }
        val t = thread
        MsgStore.run(this, { NativeCore.e2eStatus(t) }) { st ->
            e2eSubtitle.text = when (st) {
                1 -> tr("Attiva: i messaggi partono cifrati")
                2 -> tr("Chiave assegnata, invio cifrato sospeso")
                else -> tr("Non attiva")
            }
        }
        archiveLabel.text = if (ThreadPrefs.isArchived(this, thread)) tr("Ripristina dall'archivio") else tr("Archivia")
        hiddenLabel.text = if (ThreadPrefs.isHidden(this, thread)) tr("Mostra la chat nell'elenco") else tr("Nascondi la chat")
        // una chat nascosta usa sempre le notifiche comuni, senza nome: niente suono proprio
        soundRow.visibility = if (ThreadPrefs.isHidden(this, thread)) View.GONE else View.VISIBLE
        soundSubtitle.text = if (ThreadPrefs.hasOwnSound(this, thread)) tr("Personalizzati per questa chat") else tr("Come tutti i messaggi")
    }

    // ---------- azioni ----------

    private fun actionParts(icon: Int, label: String): Pair<ImageView, TextView> {
        val iv = ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(pal.onPrimaryContainer)
            scaleType = ImageView.ScaleType.CENTER
            background = ripple(pal.ripple, roundRect(pal.primaryContainer, dpf(28f)))
        }
        return iv to text(label, 13f, pal.text, gravity = Gravity.CENTER)
    }

    private fun actionBox(parts: Pair<ImageView, TextView>, onClick: () -> Unit) = vbox(parts.first, parts.second).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        parts.first.layoutParams = lp(MATCH, dp(56)).apply { setMargins(dp(6), 0, dp(6), dp(8)) }
        parts.first.contentDescription = parts.second.text
        parts.first.setOnClickListener { onClick() }
    }

    private fun action(icon: Int, label: String, onClick: () -> Unit) = actionBox(actionParts(icon, label), onClick)

    private fun option(icon: Int, title: TextView, subtitle: TextView?, tint: Int = pal.text, onClick: () -> Unit) =
        hbox(ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(tint)
        }, vbox(*listOfNotNull(title, subtitle).toTypedArray())).apply {
            (getChildAt(0).layoutParams as LinearLayout.LayoutParams).apply { width = dp(24); height = dp(24) }
            getChildAt(1).layoutParams = lp(0, WRAP, 1f).apply { leftMargin = dp(20) }
            minimumHeight = dp(64)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = ripple(pal.ripple, roundRect(pal.screen, dpf(20f)))
            setOnClickListener { onClick() }
        }

    private fun participantRow(a: String, c: Pair<String, String?>?): View {
        val av = ImageView(this).apply { setAvatar(c?.first, a, c?.second, 40) }
        val n = text(c?.first?.takeIf { it.isNotBlank() } ?: a, 16f, pal.text)
        val sub = text(if (c != null) a else "", 13f, pal.textSecondary).apply { if (c == null) visibility = View.GONE }
        return hbox(av, vbox(n, sub)).apply {
            av.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            getChildAt(1).layoutParams = lp(0, WRAP, 1f).apply { leftMargin = dp(16) }
            setPadding(dp(16), dp(8), dp(16), dp(8))
            if (isGroup) {
                // nel gruppo: tocca un partecipante per scrivergli da solo
                background = ripple(pal.ripple, null, roundRect(0xFFFFFFFF.toInt(), dpf(12f)))
                setOnClickListener {
                    startActivity(Intent(this@ContactDetailsActivity, ConversationActivity::class.java)
                        .putExtra(ConversationActivity.EXTRA_THREAD, NativeCore.threadKey(a, Country.code(this@ContactDetailsActivity)))
                        .putExtra(ConversationActivity.EXTRA_ADDRESS, a))
                }
            }
        }
    }

    /** Apre la scheda del contatto nella rubrica, oppure propone di aggiungerlo. */
    private fun openContact(number: String) {
        Thread {
            val uri = runCatching {
                contentResolver.query(
                    Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                    arrayOf(ContactsContract.PhoneLookup._ID, ContactsContract.PhoneLookup.LOOKUP_KEY), null, null, null,
                )?.use { c -> if (c.moveToFirst()) ContactsContract.Contacts.getLookupUri(c.getLong(0), c.getString(1)) else null }
            }.getOrNull()
            runOnUiThread {
                if (uri != null) launch(Intent(Intent.ACTION_VIEW, uri))
                else launch(Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI)
                    .putExtra(ContactsContract.Intents.Insert.PHONE, number))
            }
        }.start()
    }

    private fun chooseNotifications() {
        val hour = 3_600_000L
        val options = listOf(
            tr("Attive") to 0L,
            tr("Disattiva per 1 ora") to hour,
            tr("Disattiva per 8 ore") to 8 * hour,
            tr("Disattiva per 24 ore") to 24 * hour,
            tr("Disattiva sempre") to -1L,
        )
        AlertDialog.Builder(this)
            .setTitle(tr("Notifiche"))
            .setItems(options.map { it.first }.toTypedArray()) { _, i ->
                val d = options[i].second
                val until = when { d == 0L -> 0L; d < 0 -> ThreadPrefs.FOREVER; else -> System.currentTimeMillis() + d }
                ThreadPrefs.setMuted(this, thread, until)
                if (until != 0L) Notifier.cancel(this, thread)
                refresh()
            }
            .setNegativeButton(tr("Annulla"), null)
            .showSafe()
    }

    private fun toggleArchive() {
        val archive = !ThreadPrefs.isArchived(this, thread)
        ThreadPrefs.setArchived(this, thread, archive)
        MsgStore.changed()
        if (archive) {
            toast(tr("Conversazione archiviata"))
            setResult(RESULT_CLOSE_CHAT)
            finish()
        } else refresh()
    }

    private fun blockAndReport() {
        val canBlock = !isGroup && numeric && Blocked.available(this)
        AlertDialog.Builder(this)
            .setMessage(if (canBlock) tr("Bloccare {0} e spostare la conversazione nello spam?", address)
                else tr("Spostare la conversazione nello spam?"))
            .setPositiveButton(if (canBlock) tr("Blocca") else tr("Sposta nello spam")) { _, _ ->
                if (canBlock) Blocked.add(this, address)
                MsgStore.write(this, { NativeCore.storeSetThreadSpam(thread, true) }) {
                    Notifier.cancel(this, thread)
                    setResult(RESULT_CLOSE_CHAT)
                    finish()
                }
            }
            .setNegativeButton(tr("Annulla"), null)
            .showSafe()
    }

    /** "Cerca": la ricerca si apre nella chat, con i risultati evidenziati. */
    private fun searchInThread() {
        setResult(RESULT_SEARCH)
        finish()
    }

    // ---------- suono, chat nascosta, esportazione ----------

    private fun chooseSound() {
        val name = displayName.ifBlank { address }
        if (!ThreadPrefs.hasOwnSound(this, thread)) {
            ThreadPrefs.setOwnSound(this, thread, true)
            Notifier.ensureChatChannel(this, thread, name)
            openChannelSettings()
            refresh()
            return
        }
        iconMenu(tr("Suono e vibrazione"), listOf(
            MenuEntry(R.drawable.ic_ringtone, tr("Cambia suono e vibrazione")) {
                Notifier.ensureChatChannel(this, thread, name)
                openChannelSettings()
            },
            MenuEntry(R.drawable.ic_refresh, tr("Usa il suono di tutti i messaggi")) {
                ThreadPrefs.setOwnSound(this, thread, false)
                Notifier.removeChatChannel(this, thread)
                refresh()
            },
        ))
    }

    private fun openChannelSettings() {
        launch(Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
            .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, Notifier.chatChannelId(thread)))
    }

    private fun toggleHidden() {
        val hide = !ThreadPrefs.isHidden(this, thread)
        if (!hide) { ThreadPrefs.setHidden(this, thread, false); MsgStore.changed(); refresh(); return }
        ThreadPrefs.setHidden(this, thread, true)
        ThreadPrefs.setPinned(this, thread, false)
        Notifier.cancel(this, thread)
        Shortcuts.remove(this, thread)
        MsgStore.changed()
        toast(tr("Chat nascosta: la ritrovi in ⋮ › Chat nascoste"))
        setResult(RESULT_CLOSE_CHAT)
        finish()
    }

    @Deprecated("API di sistema")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        ChatExport.onResult(this, requestCode, resultCode, data)
    }

    companion object {
        const val RESULT_CLOSE_CHAT = android.app.Activity.RESULT_FIRST_USER
        const val RESULT_FOCUS = android.app.Activity.RESULT_FIRST_USER + 1
        const val RESULT_SEARCH = android.app.Activity.RESULT_FIRST_USER + 2
    }
}
