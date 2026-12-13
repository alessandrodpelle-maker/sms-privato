package org.smsprivato

import android.content.Context

/** Impostazioni locali (nessuna sincronizzazione, nessun backup di sistema). */
class Prefs(private val ctx: Context) {
    private val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun bool(key: String, def: Boolean) = p.getBoolean(key, def)
    private fun setBool(key: String, v: Boolean) = p.edit().putBoolean(key, v).apply()
    private fun int(key: String, def: Int) = p.getInt(key, def)
    private fun setInt(key: String, v: Int) = p.edit().putInt(key, v).apply()
    private fun str(key: String, def: String) = p.getString(key, def) ?: def
    private fun setStr(key: String, v: String) = p.edit().putString(key, v).apply()

    // --- Aspetto ---
    /** 0 sistema, 1 chiaro, 2 scuro */
    var theme get() = int("theme", 0); set(v) = setInt("theme", v)
    /** Colore d'accento: 0 predefinito, 1 colore di sistema, altrimenti il colore (ARGB). */
    var accent get() = int("accent", Accent.DEFAULT); set(v) = setInt("accent", v)
    /** true = mostra "Cognome, Nome" */
    var nameLastFirst get() = bool("name_last_first", false); set(v) = setBool("name_last_first", v)
    /** Animazioni: 0 complete, 1 limitate (predefinito), 2 disattivate. */
    var animations get() = int("animations", 1); set(v) { setInt("animations", v); Anim.level = v }
    /** Lingua dell'interfaccia (codice), vuoto = quella del telefono. */
    var language get() = str("language", ""); set(v) = setStr("language", v)
    /** Dimensione del testo nei messaggi: 0 piccolo, 1 normale, 2 grande. */
    var textSize get() = int("text_size", 1); set(v) = setInt("text_size", v)

    // --- Messaggi ---
    /** Chiede alla rete la conferma di consegna (spenta di default: alcuni operatori la fanno pagare). */
    var deliveryReports get() = bool("delivery_reports", false); set(v) = setBool("delivery_reports", v)
    /** Tasto Invio della tastiera = invia (spento: Invio va a capo). */
    /** MMS (sperimentali): foto, gruppi, scaricamento automatico. */
    var mmsEnabled get() = bool("mms_enabled", true); set(v) = setBool("mms_enabled", v)
    var enterSends get() = bool("enter_sends", false); set(v) = setBool("enter_sends", v)
    /** SIM per inviare: -1 = chiedi ogni volta (con due SIM) o predefinita di sistema. */
    var sendSubId get() = int("send_sub", -1); set(v) = setInt("send_sub", v)
    /** Giorni dopo cui i messaggi si eliminano, 0 = mai (spento di default). */
    var retentionDays get() = int("retention_days", 0); set(v) = setInt("retention_days", v)
    /** I messaggi con codici di verifica si eliminano dopo un giorno (spento di default). */
    var autoDeleteOtp get() = bool("auto_delete_otp", false); set(v) = setBool("auto_delete_otp", v)

    // --- Notifiche ---
    var notify get() = bool("notify", true); set(v) = setBool("notify", v)
    /** Mostra il testo del messaggio nella notifica (con lo schermo sbloccato). */
    var notifyPreview get() = bool("notify_preview", true); set(v) = setBool("notify_preview", v)
    /** Anteprima anche per gli SMS cifrati end-to-end (spenta di default: la notifica dice solo "Messaggio cifrato"). */
    var notifyPreviewE2e get() = bool("notify_preview_e2e", false); set(v) = setBool("notify_preview_e2e", v)
    /** Sulla schermata di blocco le notifiche non mostrano mittente e testo (attivo di default). */
    var discreetLock get() = bool("discreet_lock", true); set(v) = setBool("discreet_lock", v)

    // --- Blocco app (spento di default) ---
    var lockMode get() = int("lock_mode", AppLock.OFF); set(v) = setInt("lock_mode", v)
    var lockTimeoutSec get() = int("lock_timeout", 30); set(v) = setInt("lock_timeout", v)
    var lockPinHash get() = str("lock_pin", ""); set(v) = setStr("lock_pin", v)

    // --- Privacy dello schermo ---
    /** Blocca screenshot, registrazioni dello schermo e anteprima nelle app recenti (attivo di default: sono messaggi privati). */
    var blockScreenshots get() = bool("no_screenshots", true); set(v) = setBool("no_screenshots", v)
    /** La tastiera non impara le parole scritte (flag "nessun apprendimento personalizzato"). */
    /** Chiede conferma prima di ogni invio (contro gli invii per errore). */
    /** Cestino: i messaggi eliminati restano recuperabili; [trashDays] 0 = non svuotare mai. */
    var trashEnabled get() = bool("trash_on", true); set(v) = setBool("trash_on", v)
    var trashDays get() = int("trash_days", 0); set(v) = setInt("trash_days", v)
    /** Secondi in cui si può annullare un invio appena fatto (0 = invio immediato). */
    var undoSendSec get() = int("undo_send", 5); set(v) = setInt("undo_send", v)
    /** Risposte rapide, una per riga (anche nella risposta dalla notifica). */
    var quickReplies get() = str("quick_replies", DEFAULT_REPLIES); set(v) = setStr("quick_replies", v)
    val quickReplyList get() = quickReplies.lines().map { it.trim() }.filter { it.isNotEmpty() }.take(20)

    // --- Risposta automatica (solo ai contatti, al massimo una ogni [autoReplyGapH] ore per persona) ---
    var autoReply get() = bool("auto_reply", false); set(v) = setBool("auto_reply", v)
    var autoReplyText get() = str("auto_reply_text", tr("Sto guidando, ti rispondo appena posso.")); set(v) = setStr("auto_reply_text", v)
    /** Fino a quando (ms) resta attiva; 0 = finché non la spegni. */
    var autoReplyUntil get() = p.getLong("auto_reply_until", 0L); set(v) = p.edit().putLong("auto_reply_until", v).apply()
    var autoReplyGapH get() = int("auto_reply_gap", 6); set(v) = setInt("auto_reply_gap", v)

    // --- Backup automatico ---
    var autoBackup get() = bool("auto_backup", false); set(v) = setBool("auto_backup", v)
    /** Giorni tra un backup e l'altro (1, 7, 30). */
    var autoBackupDays get() = int("auto_backup_days", 7); set(v) = setInt("auto_backup_days", v)
    var autoBackupKeys get() = bool("auto_backup_keys", true); set(v) = setBool("auto_backup_keys", v)
    /** Quanti file tenere nella cartella (i più vecchi si eliminano). */
    var autoBackupKeep get() = int("auto_backup_keep", 3); set(v) = setInt("auto_backup_keep", v)
    var confirmSend get() = bool("confirm_send", false); set(v) = setBool("confirm_send", v)
    /** Scorrimento sulle chat: azione verso destra e verso sinistra ([SwipeActions]). */
    var swipeRight get() = int("swipe_right", SwipeActions.ARCHIVE); set(v) = setInt("swipe_right", v)
    var swipeLeft get() = int("swipe_left", SwipeActions.DELETE); set(v) = setInt("swipe_left", v)
    var swipeHaptic get() = bool("swipe_haptic", true); set(v) = setBool("swipe_haptic", v)
    var incognitoKeyboard get() = bool("incognito_keyboard", true); set(v) = setBool("incognito_keyboard", v)

    // --- Filtro spam ---
    var spamEnabled get() = bool("spam_on", true); set(v) = setBool("spam_on", v)
    /** Mittenti non in rubrica finiscono nello Spam (spento di default). */
    var blockUnknown get() = bool("spam_unknown", false); set(v) = setBool("spam_unknown", v)
    var blockForeign get() = bool("spam_foreign", false); set(v) = setBool("spam_foreign", v)
    /** Call center italiani: prefissi 0843 e 0844 (attivo di default). */
    var blockTelemarketing get() = bool("spam_callcenter", true); set(v) = setBool("spam_callcenter", v)
    /** I numeri in rubrica passano sempre, prima di qualunque regola (attivo di default). */
    var neverBlockContacts get() = bool("spam_contacts_pass", true); set(v) = setBool("spam_contacts_pass", v)
    var spamList get() = str("spam_list", DEFAULT_SPAM); set(v) = setStr("spam_list", v)
    var spamAllow get() = str("spam_allow", ""); set(v) = setStr("spam_allow", v)
    /** Parole o frasi che mandano il messaggio nello spam, una per riga. */
    var spamWords get() = str("spam_words", ""); set(v) = setStr("spam_words", v)
    /** Link truffa (phishing): link insieme a segnali sospetti. */
    var spamSuspicious get() = bool("spam_suspicious", true); set(v) = setBool("spam_suspicious", v)

    // --- Paese ---
    /** Paese scelto a mano (codice ISO); vuoto = automatico dalla SIM. */
    var country get() = str("country", ""); set(v) = setStr("country", v)
    /** Ultimo paese rilevato dalla SIM, usato se la SIM manca. */
    var lastAutoCountry get() = str("country_auto", "it"); set(v) = setStr("country_auto", v)
    /** Prefisso internazionale in uso (senza +). */
    val countryCode get() = Country.code(ctx)

    // --- Stato ---
    /** Importazione dei vecchi SMS già proposta. */
    var importOffered get() = bool("import_offered", false); set(v) = setBool("import_offered", v)

    companion object {
        val DEFAULT_REPLIES get() = tr("Ok, grazie!\nSto arrivando\nTi richiamo più tardi\nSono in riunione, ti scrivo dopo")
        val DEFAULT_SPAM get() = tr("# Uno schema per riga. * = qualsiasi seguito, ? = una cifra\n+39899*   # numeri a sovrapprezzo\n+39895*\n+39892*\n+39893*\n+39894*\n")
    }
}
