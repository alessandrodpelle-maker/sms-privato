package org.smsprivato

import android.app.AlertDialog
import android.content.Context
import android.widget.CheckBox

/**
 * Blocco di un mittente. I numeri vanno nell'elenco di Android (vale anche per le chiamate); i nomi, e i
 * numeri quando l'elenco di Android non è disponibile, nell'elenco personale del filtro spam.
 */
object SenderBlock {
    fun isNumber(address: String) = address.none { it.isLetter() }

    /** I gruppi (più indirizzi separati da virgola) non si bloccano. */
    fun canBlock(address: String) = address.isNotBlank() && !address.contains(',')

    fun isBlocked(ctx: Context, address: String): Boolean {
        if (!canBlock(address)) return false
        if (isNumber(address) && Blocked.isBlocked(ctx, address)) return true
        val p = Prefs(ctx)
        return p.spamEnabled && p.spamList.lines().any { listed(it, address) }
    }

    fun block(ctx: Context, address: String) {
        if (!canBlock(address) || isBlocked(ctx, address)) return
        if (isNumber(address) && Blocked.available(ctx) && Blocked.add(ctx, address)) return
        val p = Prefs(ctx)
        if (p.spamList.lines().none { listed(it, address) }) p.spamList = p.spamList.trimEnd() + "\n" + address.trim()
        if (!p.spamEnabled) p.spamEnabled = true
    }

    /** Toglie il mittente da entrambi gli elenchi. Restituisce false se risulta ancora bloccato. */
    fun unblock(ctx: Context, address: String): Boolean {
        if (isNumber(address)) Blocked.unblock(ctx, address)
        val p = Prefs(ctx)
        val lines = p.spamList.lines()
        val kept = lines.filterNot { listed(it, address) }
        if (kept.size != lines.size) p.spamList = kept.joinToString("\n")
        return !isBlocked(ctx, address)
    }

    /** Mittenti (nomi o numeri interi, non gli schemi con * e ?) dell'elenco personale del filtro spam. */
    fun listedSenders(ctx: Context): List<String> =
        Prefs(ctx).spamList.lines().map { entry(it) }.filter { it.isNotEmpty() && !isPattern(it) }

    private fun entry(line: String) = line.substringBefore('#').trim()

    private fun isPattern(entry: String) = entry.contains('*') || entry.contains('?')

    private fun listed(line: String, address: String): Boolean {
        val e = entry(line)
        if (e.isEmpty() || isPattern(e)) return false
        return e.equals(address.trim(), ignoreCase = true) ||
            (isNumber(e) && isNumber(address) && NativeCore.sameNumber(e, address))
    }
}

/**
 * Blocco scelto dal menu o dai dettagli di una chat. Un mittente con nome finisce nello spam con i messaggi
 * già ricevuti; la chat di un numero resta dov'è.
 */
fun BaseActivity.blockSender(thread: String, address: String, movedToSpam: () -> Unit = {}) {
    blockWithToast(address)
    if (SenderBlock.isNumber(address)) return
    MsgStore.write(this, { NativeCore.storeSetThreadSpam(thread, true) }) { Notifier.cancel(this, thread); movedToSpam() }
}

/** Blocca con l'avviso di cosa succede da ora in poi. */
fun BaseActivity.blockWithToast(address: String) {
    SenderBlock.block(this, address)
    toast(
        if (Blocked.isBlocked(this, address)) tr("Numero bloccato: non riceverai più messaggi e chiamate")
        else tr("{0} bloccato: i suoi messaggi andranno nello spam", address),
    )
}

fun BaseActivity.unblockWithToast(address: String) {
    toast(if (SenderBlock.unblock(this, address)) tr("{0} sbloccato", address) else tr("Sblocco non riuscito"))
}

/** Voce di menu "Blocca" o "Sblocca" secondo lo stato del mittente; null per i gruppi. */
fun BaseActivity.blockEntry(thread: String, address: String, movedToSpam: () -> Unit = {}): MenuEntry? {
    if (!SenderBlock.canBlock(address)) return null
    val number = SenderBlock.isNumber(address)
    return if (SenderBlock.isBlocked(this, address)) {
        MenuEntry(R.drawable.ic_check_circle, if (number) tr("Sblocca numero") else tr("Sblocca mittente")) { unblockWithToast(address) }
    } else {
        MenuEntry(R.drawable.ic_block, if (number) tr("Blocca numero") else tr("Blocca mittente")) { blockSender(thread, address, movedToSpam) }
    }
}

/**
 * Sposta le conversazioni nello spam (o le toglie), chiedendo se bloccare (o sbloccare) anche i mittenti.
 * [chats]: conversazione e indirizzo. Se non c'è niente da bloccare o sbloccare non chiede nulla.
 */
fun BaseActivity.moveSpam(chats: List<Pair<String, String>>, spam: Boolean, done: () -> Unit = {}) {
    val senders = chats.map { it.second }.filter { SenderBlock.canBlock(it) && SenderBlock.isBlocked(this, it) != spam }.distinct()
    fun apply(alsoSenders: Boolean) {
        if (alsoSenders) {
            if (senders.size == 1) { if (spam) blockWithToast(senders[0]) else unblockWithToast(senders[0]) }
            else senders.forEach { if (spam) SenderBlock.block(this, it) else SenderBlock.unblock(this, it) }
        }
        MsgStore.write(this, { chats.forEach { NativeCore.storeSetThreadSpam(it.first, spam) } }) {
            if (spam) chats.forEach { Notifier.cancel(this, it.first) }
            done()
        }
    }
    if (senders.isEmpty()) { apply(false); return }
    val also = CheckBox(this).apply {
        text = when {
            senders.size > 1 -> if (spam) tr("Blocca anche i {0} mittenti", senders.size) else tr("Sblocca anche i {0} mittenti", senders.size)
            spam -> tr("Blocca anche {0}", senders[0])
            else -> tr("Sblocca anche {0}", senders[0])
        }
        textSize = 16f
        setTextColor(pal.text)
        // il blocco si sceglie; chi dice "non è spam" di solito vuole ricevere di nuovo i messaggi
        isChecked = !spam
    }
    val message = when {
        chats.size > 1 -> if (spam) tr("Spostare {0} conversazioni nello spam?", chats.size) else tr("Togliere {0} conversazioni dallo spam?", chats.size)
        spam -> tr("Spostare la conversazione nello spam?")
        else -> tr("Togliere la conversazione dallo spam?")
    }
    AlertDialog.Builder(this)
        .setMessage(message)
        .setView(vbox(also).apply { setPadding(dp(20), dp(12), dp(20), 0) })
        .setPositiveButton(if (spam) tr("Sposta nello spam") else tr("Non è spam")) { _, _ -> apply(also.isChecked) }
        .setNegativeButton(tr("Annulla"), null)
        .showSafe()
}
