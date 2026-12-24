package org.smsprivato

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Cestino: una riga per conversazione con i messaggi eliminati; si ripristinano o si eliminano per sempre. */
class TrashActivity : BaseActivity() {

    /** Una conversazione nel cestino: l'ultimo messaggio eliminato e tutti gli id. */
    private class Group(val last: Msg, val ids: List<Long>, val name: String?, val photo: String?)

    private var groups: List<Group> = emptyList()
    private lateinit var adapter: RowAdapter<Group>
    private lateinit var empty: TextView
    private lateinit var info: TextView
    private lateinit var emptyBtn: View
    private var resumed = false
    private val onStoreChange = { if (resumed) reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val back = barIcon(R.drawable.ic_arrow_back, tr("Indietro")) { finish() }
        val heading = text(tr("Cestino"), 22f, pal.text).apply { setPadding(dp(12), 0, 0, 0) }
        emptyBtn = hbox(icon(R.drawable.ic_delete, pal.primary, 20), text(tr("Svuota"), 15f, pal.primary, medium = true)).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).leftMargin = dp(6)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = ripple(pal.ripple, null, roundRect(android.graphics.Color.WHITE, dpf(22f)))
            setOnClickListener { confirmEmpty() }
            visibility = View.GONE
        }
        val toolbar = hbox(back, heading, View(this).apply { layoutParams = lp(0, 1, 1f) }, emptyBtn)
            .apply { setPadding(dp(4), dp(12), dp(12), dp(8)) }
        info = text("", 13f, pal.textSecondary).apply { compoundDrawablePadding = dp(10) }
        val infoBox = hbox(icon(R.drawable.ic_auto_delete, pal.textSecondary, 18), info).apply {
            (info.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f; leftMargin = dp(10) }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = ripple(pal.ripple, roundRect(pal.surfaceVariant, dpf(14f)))
            // tocco: le impostazioni del cestino
            setOnClickListener {
                startActivity(Intent(this@TrashActivity, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, "messages"))
            }
        }
        adapter = RowAdapter(this, pal, emptyList()) { row, g ->
            row.avatar.background = null
            row.avatar.setPadding(0, 0, 0, 0)
            row.avatar.setAvatar(g.name, g.last.thread, g.photo)
            row.title.text = g.name ?: g.last.address
            val body = g.last.preview.ifBlank { "MMS" }.replace('\n', ' ')
            row.subtitle.text = if (g.ids.size > 1) tr("{0} messaggi · {1}", g.ids.size, body) else body
            row.subIcon.visibility = View.GONE
            row.action.setImageResource(R.drawable.ic_more_vert)
            row.action.setOnClickListener { menu(g) }
        }
        val list = ListView(this).apply {
            this.adapter = this@TrashActivity.adapter
            divider = null
            selector = android.graphics.drawable.ColorDrawable(0)
            setOnItemClickListener { _, _, pos, _ -> menu(groups[pos]) }
        }
        empty = text(tr("Il cestino è vuoto."), 16f, pal.textSecondary, gravity = Gravity.CENTER).apply {
            setPadding(dp(32), dp(48), dp(32), 0)
            visibility = View.GONE
        }
        val content = android.widget.FrameLayout(this).apply {
            addView(list)
            addView(empty, android.widget.FrameLayout.LayoutParams(MATCH, WRAP))
        }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(pal.screen))
        setContentView(vbox(toolbar, infoBox, content).apply {
            (infoBox.layoutParams as LinearLayout.LayoutParams).setMargins(dp(16), 0, dp(16), dp(8))
            content.layoutParams = lp(MATCH, 0, 1f)
        })
        styleSystemBars(pal.screen, pal.dark)
        MsgStore.addListener(onStoreChange)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        val p = Prefs(this)
        info.text = if (!p.trashEnabled) tr("Il cestino è disattivato: i messaggi eliminati non arrivano più qui.")
            else tr("Svuotamento automatico: {0}", trashLabel(p.trashDays))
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
            // le chat nascoste solo dopo averle sbloccate (⋮ › Chat nascoste)
            Trash.list().filter { !HiddenChats.isLocked(this, it.thread) }.groupBy { it.thread }.values.map { msgs ->
                val c = Contacts.lookup(this, msgs.first().address)
                // l'elenco arriva dal più recente nel cestino: il primo è l'ultimo eliminato
                Group(msgs.first(), msgs.map { it.id }, c?.first, c?.second)
            }
        }) { g ->
            if (isDestroyed) return@run
            groups = g
            adapter.update(g)
            empty.visibility = if (g.isEmpty()) View.VISIBLE else View.GONE
            emptyBtn.visibility = if (g.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun menu(g: Group) {
        val app = applicationContext
        iconMenu(g.name ?: g.last.address, listOf(
            MenuEntry(R.drawable.ic_refresh, tr("Ripristina")) {
                MsgStore.write(this, { g.ids.forEach { NativeCore.storeRestore(it) } }) {
                    toast(tr("Ripristinata"))
                    Thread { Scheduler.rearm(app) }.start()
                }
            },
            MenuEntry(R.drawable.ic_delete, tr("Elimina per sempre")) {
                AlertDialog.Builder(this)
                    .setMessage(tr("Eliminare per sempre questi messaggi? Non si può annullare."))
                    .setPositiveButton(tr("Elimina")) { _, _ -> MsgStore.write(this, { g.ids.forEach { NativeCore.storeDelete(it) } }) }
                    .setNegativeButton(tr("Annulla"), null).showSafe()
            },
        ))
    }

    private fun confirmEmpty() {
        AlertDialog.Builder(this)
            .setMessage(tr("Svuotare il cestino? I messaggi verranno eliminati per sempre."))
            .setPositiveButton(tr("Elimina")) { _, _ ->
                // si elimina solo ciò che si vede: i messaggi delle chat nascoste restano
                val ids = groups.flatMap { it.ids }
                MsgStore.write(this, {
                    if (Trash.list().size == ids.size) NativeCore.storeEmptyTrash(Long.MAX_VALUE)
                    else ids.forEach { NativeCore.storeDelete(it) }
                })
            }
            .setNegativeButton(tr("Annulla"), null).showSafe()
    }
}

/** "1 mese", "Non eliminare mai"... per lo svuotamento automatico del cestino. */
fun trashLabel(days: Int): String = when {
    days <= 0 -> tr("Non eliminare mai")
    days == 30 -> tr("1 mese")
    days == 90 -> tr("3 mesi")
    days % 30 == 0 -> tr("{0} mesi", days / 30)
    days % 7 == 0 -> tr("{0} settimane", days / 7)
    days == 1 -> tr("1 giorno")
    else -> tr("{0} giorni", days)
}
