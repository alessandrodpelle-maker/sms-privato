package org.smsprivato

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.PersistableBundle
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText

/**
 * Cifratura end-to-end degli SMS (la crittografia è in Rust, vedi rust/src/e2e.rs).
 * Qui: decifratura all'arrivo, cifratura all'invio e le finestre per gestire le chiavi.
 */
object E2e {
    const val FLAG_OK = 1
    const val FLAG_FAILED = 2
    /** SMS cifrato già ricevuto o troppo vecchio (possibile replay): scartato, non si decifra. */
    const val FLAG_REPLAY = 4
    /** SMS in chiaro arrivato in una chat con chiave: potrebbe non venire davvero dal contatto. */
    const val FLAG_PLAIN = 8
    /** Cifrato con il nostro stesso ruolo: entrambi hanno inserito la chiave (si risolve cambiando ruolo). */
    const val FLAG_SAME_ROLE = 16
    const val PREFIX = "SPE1:"

    fun looksEncrypted(body: String) = body.trimStart().startsWith(PREFIX)

    /** Esito di [NativeCore.e2eDecrypt]/[NativeCore.e2eDecryptManual]: testo in chiaro (o null) e flag. */
    private fun parse(r: String?): Pair<String?, Int> = when (r?.firstOrNull()) {
        '0' -> r!!.substring(1) to FLAG_OK
        '2' -> null to FLAG_REPLAY
        '4' -> null to FLAG_SAME_ROLE
        else -> null to FLAG_FAILED
    }

    /** Per un SMS in arrivo: testo da salvare e flag. Dentro il thread dell'archivio. */
    fun incoming(thread: String, body: String): Pair<String, Int> {
        if (!looksEncrypted(body)) return body to (if (NativeCore.e2eStatus(thread) != 0) FLAG_PLAIN else 0)
        val (plain, flag) = parse(NativeCore.e2eDecrypt(thread, body))
        return (plain ?: body) to flag
    }

    /** Si invia cifrato? (chiave assegnata e invio cifrato attivo). Dentro il thread dell'archivio. */
    fun sendEncrypted(thread: String) = NativeCore.e2eStatus(thread) == 1

    /** Dopo aver assegnato una chiave: decifra i messaggi della conversazione rimasti illeggibili. */
    fun unlockThread(thread: String): Int {
        var n = 0
        MsgStore.messages(thread).filter { it.e2eLocked }.forEach { m ->
            val (plain, flag) = parse(NativeCore.e2eDecrypt(thread, m.body))
            if (plain != null && NativeCore.storeSetBody(m.id, plain, flag)) n++
            else if (flag == FLAG_REPLAY) NativeCore.storeSetBody(m.id, m.body, FLAG_REPLAY)
        }
        return n
    }

    /** SMS cifrati arrivati in questa chat e scartati come "ripetuti o troppo vecchi". Dentro il thread dell'archivio. */
    private fun discarded(thread: String) =
        MsgStore.messages(thread).filter { it.e2eReplay && !it.outgoing && looksEncrypted(it.body) }

    /**
     * Riprova a decifrare i messaggi scartati (dopo "Annulla il cambio di ruolo" o "Azzera il
     * controllo dell'ora"). Quelli davvero ripetuti restano rifiutati dal controllo dei nonce già
     * visti. Restituisce quanti ne ha decifrati. Dentro il thread dell'archivio.
     */
    fun retryDiscarded(thread: String): Int {
        var n = 0
        discarded(thread).forEach { m ->
            val (plain, _) = parse(NativeCore.e2eDecrypt(thread, m.body))
            // storeSetBody conserva il testo cifrato originale come "raw"
            if (plain != null && NativeCore.storeSetBody(m.id, plain, FLAG_OK)) n++
        }
        return n
    }

    /** Lunghezza del testo cifrato che partirà davvero (per il contatore degli SMS). */
    fun cipherLength(text: String): Int {
        // ora + testo riempiti fino a multipli di 16 byte (vedi rust/src/e2e.rs)
        val plain = (4 + text.toByteArray(Charsets.UTF_8).size + 15) / 16 * 16
        val bytes = 1 + 24 + 16 + plain
        return PREFIX.length + (bytes * 4 + 2) / 3
    }

    // ---------- finestre ----------

    private fun codeView(a: BaseActivity, code: String) = a.text(code, 18f, a.pal.text).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        setPadding(a.dp(24), a.dp(12), a.dp(24), a.dp(4))
        letterSpacing = 0.05f
    }

    fun copySensitive(ctx: Context, text: String) {
        val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(tr("Chiave"), text)
        // gli appunti non mostrano l'anteprima e le tastiere non la ricordano
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        cm.setPrimaryClip(clip)
        if (android.os.Build.VERSION.SDK_INT < 33) ctx.toast(tr("Copiato"))
    }

    /** Generatore: crea una chiave casuale a 256 bit e la mostra. [assignTo] = conversazione a cui assegnarla. */
    fun showGenerator(a: BaseActivity, thread: String?, name: String?, done: (() -> Unit)? = null) {
        val code = NativeCore.e2eGenerate() ?: run { a.toast(tr("Impossibile generare la chiave")); return }
        val info = a.text(
            if (name != null) tr("Dai questo codice solo a {0}, meglio di persona o a voce. Chi lo conosce può leggere i vostri messaggi cifrati.", name)
            else tr("Chiave casuale a 256 bit. Dalla solo a chi deve leggere i tuoi messaggi, meglio di persona o a voce."),
            14f, a.pal.textSecondary,
        ).apply { setPadding(a.dp(24), a.dp(4), a.dp(24), 0) }
        val d = AlertDialog.Builder(a)
            .setTitle(tr("Nuova chiave"))
            .setView(a.vbox(codeView(a, code), info))
            .setNeutralButton(tr("Copia"), null)
            .setNegativeButton(tr("Chiudi"), null)
            .apply {
                if (thread != null) setPositiveButton(tr("Usa per questa chat")) { _, _ ->
                    MsgStore.write(a, { NativeCore.e2eAssign(thread, code, true); unlockThread(thread) }) {
                        a.toast(tr("Chiave assegnata: i messaggi a {0} partiranno cifrati", name ?: ""))
                        done?.invoke()
                    }
                }
            }
            .showSafe(true)
        // "Copia" non chiude la finestra
        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { copySensitive(a, code) }
    }

    private fun codeField(a: BaseActivity) = EditText(a).apply {
        hint = tr("Codice della chiave")
        typeface = Typeface.MONOSPACE
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }

    /** Inserimento della chiave ricevuta dall'altra persona. */
    fun askAssign(a: BaseActivity, thread: String, name: String, done: (() -> Unit)? = null) {
        val field = codeField(a)
        AlertDialog.Builder(a)
            .setTitle(tr("Chiave per {0}", name))
            .setView(a.vbox(field).apply { setPadding(a.dp(20), a.dp(8), a.dp(20), 0) })
            .setPositiveButton(tr("Assegna")) { _, _ ->
                val code = field.text.toString()
                MsgStore.run(a, { if (NativeCore.e2eAssign(thread, code, false)) unlockThread(thread) else -1 }) { n ->
                    when {
                        n < 0 -> a.toast(tr("Codice non valido: controlla di averlo scritto bene"))
                        n > 0 -> a.toast(tr("Chiave assegnata. Messaggi decifrati: {0}", n))
                        else -> a.toast(tr("Chiave assegnata"))
                    }
                    MsgStore.changed()
                    done?.invoke()
                }
            }
            .setNegativeButton(tr("Annulla"), null)
            .showSafe(true)
    }

    /** Decifra a mano un SMS ricevuto; si può anche assegnare la chiave alla chat per le prossime volte. */
    fun askDecrypt(a: BaseActivity, m: Msg, name: String) {
        val field = codeField(a)
        val remember = CheckBox(a).apply {
            text = tr("Usa sempre questa chiave per {0}", name)
            isChecked = true
            setTextColor(a.pal.text)
        }
        AlertDialog.Builder(a)
            .setTitle(tr("Decifra il messaggio"))
            .setView(a.vbox(field, remember).apply { setPadding(a.dp(20), a.dp(8), a.dp(20), 0) })
            .setPositiveButton(tr("Decifra")) { _, _ ->
                val code = field.text.toString()
                val keep = remember.isChecked
                MsgStore.run(a, {
                    val (plain, flag) = parse(NativeCore.e2eDecryptManual(m.thread, code, m.body, keep))
                    when {
                        flag == FLAG_REPLAY -> { NativeCore.storeSetBody(m.id, m.body, FLAG_REPLAY); -2 }
                        plain == null -> -1
                        else -> { NativeCore.storeSetBody(m.id, plain, FLAG_OK); 1 + (if (keep) unlockThread(m.thread) else 0) }
                    }
                }) { n ->
                    when (n) {
                        -1 -> a.toast(tr("Chiave sbagliata o codice non valido"))
                        -2 -> { a.toast(tr("Messaggio ripetuto: scartato")); MsgStore.changed() }
                        else -> MsgStore.changed()
                    }
                }
            }
            .setNegativeButton(tr("Annulla"), null)
            .showSafe(true)
    }

    /** Gestione della chiave di una conversazione (dai dettagli della chat). */
    fun manage(a: BaseActivity, thread: String, name: String, changed: () -> Unit) {
        MsgStore.run(a, {
            Triple(NativeCore.e2eStatus(thread), NativeCore.e2eCanSwapRole(thread), NativeCore.e2eCanUndoSwapRole(thread))
        }) { (status, canSwap, canUndo) ->
            if (status == 0) {
                a.iconMenu(tr("Crittografia end-to-end"), listOf(
                    MenuEntry(R.drawable.ic_key, tr("Genera una chiave nuova")) { showGenerator(a, thread, name, changed) },
                    MenuEntry(R.drawable.ic_edit, tr("Inserisci la chiave ricevuta")) { askAssign(a, thread, name, changed) },
                ))
                return@run
            }
            a.iconMenu(tr("Crittografia end-to-end"), listOf(
                MenuEntry(R.drawable.ic_verified_user, tr("Codice di verifica")) { showFingerprint(a, thread, name) },
                // azioni che espongono o indeboliscono la chiave: prima lo sblocco del telefono
                MenuEntry(R.drawable.ic_key, tr("Mostra la chiave")) {
                    Security.requireUnlock(a, tr("Mostra la chiave")) { showCode(a, thread) }
                },
                MenuEntry(R.drawable.ic_lock, if (status == 1) tr("Sospendi l'invio cifrato") else tr("Riprendi l'invio cifrato")) {
                    val act = { MsgStore.write(a, { NativeCore.e2eSetSendEncrypted(thread, status != 1) }) { changed() } }
                    // riprendere l'invio cifrato non indebolisce nulla
                    if (status == 1) Security.requireUnlock(a, tr("Sospendi l'invio cifrato")) { act() } else act()
                },
            ) + listOfNotNull(
                // solo per chi ha inserito la chiave e non ha ancora ricevuto messaggi decifrati
                if (canSwap) MenuEntry(R.drawable.ic_refresh, tr("Cambia ruolo della chiave")) { askSwapRole(a, thread, name, changed) } else null,
                // finché non arriva un messaggio decifrato il cambio si può annullare
                if (canUndo) MenuEntry(R.drawable.ic_refresh, tr("Annulla il cambio di ruolo")) {
                    // annullato il cambio, si riprovano da soli i messaggi scartati nel frattempo
                    MsgStore.run(a, { if (NativeCore.e2eUndoSwapRole(thread)) retryDiscarded(thread) + unlockThread(thread) else -1 }) { n ->
                        a.toast(
                            when {
                                n < 0 -> tr("Operazione non riuscita")
                                n > 0 -> tr("Ruolo ripristinato. Messaggi decifrati: {0}", n)
                                else -> tr("Ruolo ripristinato")
                            },
                        )
                        MsgStore.changed()
                        changed()
                    }
                } else null,
                MenuEntry(R.drawable.ic_lock_clock, tr("Azzera il controllo dell'ora")) { askResetTime(a, thread, name, changed) },
            ) + listOf(
                MenuEntry(R.drawable.ic_delete, tr("Rimuovi la chiave")) {
                    Security.requireUnlock(a, tr("Rimuovi la chiave")) {
                        AlertDialog.Builder(a)
                            .setMessage(tr("Rimuovere la chiave? I messaggi già decifrati restano leggibili, i prossimi messaggi cifrati no."))
                            .setPositiveButton(tr("Rimuovi")) { _, _ -> MsgStore.write(a, { NativeCore.e2eRemove(thread) }) { changed() } }
                            .setNegativeButton(tr("Annulla"), null).showSafe(true)
                    }
                },
            ))
        }
    }

    /**
     * Se entrambi hanno inserito la stessa chiave (nessuno l'ha "creata"), i messaggi dell'altro
     * hanno il nostro stesso ruolo e non si leggono: uno dei due deve cambiare ruolo.
     */
    fun askSwapRole(a: BaseActivity, thread: String, name: String, done: (() -> Unit)? = null) {
        AlertDialog.Builder(a)
            .setTitle(tr("Cambia ruolo della chiave"))
            .setMessage(
                tr("Serve solo se tu e {0} avete inserito entrambi la stessa chiave (nessuno dei due l'ha generata nell'app). Fallo solo se {0} ti conferma di averla inserita anche sul suo telefono, e su uno solo dei due telefoni: un tuo vecchio messaggio rimandato indietro da altri può sembrare lo stesso caso. Finché non arriva un messaggio decifrato puoi annullare dal menu della chiave.", name),
            )
            .setPositiveButton(tr("Cambia ruolo")) { _, _ ->
                MsgStore.run(a, { if (NativeCore.e2eSwapRole(thread)) unlockThread(thread) else -1 }) { n ->
                    when {
                        n < 0 -> a.toast(tr("Il ruolo non si può cambiare: questa chiave l'hai generata tu o hai già ricevuto messaggi cifrati"))
                        n > 0 -> a.toast(tr("Ruolo cambiato. Messaggi decifrati: {0}", n))
                        else -> a.toast(tr("Ruolo cambiato"))
                    }
                    MsgStore.changed()
                    done?.invoke()
                }
            }
            .setNegativeButton(tr("Annulla"), null)
            .showSafe(true)
    }

    /**
     * Se il telefono dell'altra persona aveva la data molto avanti, i suoi messaggi successivi
     * potrebbero risultare "troppo vecchi": questo azzera il riferimento (i messaggi già visti restano rifiutati).
     */
    private fun askResetTime(a: BaseActivity, thread: String, name: String, done: () -> Unit) {
        AlertDialog.Builder(a)
            .setTitle(tr("Azzera il controllo dell'ora"))
            .setMessage(tr("Usalo se i messaggi di {0} vengono scartati come «troppo vecchi» dopo che il suo telefono ha avuto la data sbagliata. I messaggi già ricevuti restano comunque rifiutati se ripetuti.", name))
            .setPositiveButton(tr("Azzera")) { _, _ ->
                MsgStore.run(a, { if (NativeCore.e2eResetTime(thread)) discarded(thread).size else -1 }) { n ->
                    when {
                        n < 0 -> a.toast(tr("Operazione non riuscita"))
                        n == 0 -> a.toast(tr("Controllo dell'ora azzerato"))
                        // qui si chiede: un vecchio SMS davvero ripetuto, uscito dalla memoria dei nonce, passerebbe
                        else -> AlertDialog.Builder(a)
                            .setTitle(tr("Controllo dell'ora azzerato"))
                            .setMessage(tr("In questa chat ci sono {0} messaggi cifrati scartati. Vuoi riprovare a decifrarli? Fallo solo se erano messaggi recenti di {1}.", n, name))
                            .setPositiveButton(tr("Riprova")) { _, _ ->
                                MsgStore.run(a, { retryDiscarded(thread) }) { k ->
                                    a.toast(tr("Messaggi decifrati: {0}", k))
                                    MsgStore.changed()
                                }
                            }
                            .setNegativeButton(tr("No"), null)
                            .showSafe(true)
                    }
                    done()
                }
            }
            .setNegativeButton(tr("Annulla"), null)
            .showSafe(true)
    }

    private fun showFingerprint(a: BaseActivity, thread: String, name: String) {
        MsgStore.run(a, { NativeCore.e2eFingerprint(thread) ?: "" }) { fp ->
            AlertDialog.Builder(a)
                .setTitle(tr("Codice di verifica"))
                .setView(a.vbox(codeView(a, fp), a.text(
                    tr("Confrontalo con quello sul telefono di {0}: se è uguale, avete la stessa chiave.", name), 14f, a.pal.textSecondary,
                ).apply { setPadding(a.dp(24), a.dp(4), a.dp(24), 0) }))
                .setPositiveButton(tr("Chiudi"), null)
                .showSafe(true)
        }
    }

    private fun showCode(a: BaseActivity, thread: String) {
        MsgStore.run(a, { NativeCore.e2eCode(thread) ?: "" }) { code ->
            val d = AlertDialog.Builder(a)
                .setTitle(tr("Chiave"))
                .setView(codeView(a, code))
                .setNeutralButton(tr("Copia"), null)
                .setPositiveButton(tr("Chiudi"), null)
                .showSafe(true)
            d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { copySensitive(a, code) }
        }
    }
}
