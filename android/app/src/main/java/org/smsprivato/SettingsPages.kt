package org.smsprivato

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.telephony.SubscriptionManager
import android.text.InputType
import android.view.Gravity
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast

// Pagine delle impostazioni. Stessi elementi e stesso aspetto del dialer.

internal fun SettingsActivity.main() {
    val theme = listOf(tr("tema di sistema"), tr("tema chiaro"), tr("tema scuro")).getOrElse(prefs.theme) { tr("tema di sistema") }
    val anim = listOf(tr("animazioni complete"), tr("animazioni limitate"), tr("animazioni disattivate")).getOrElse(prefs.animations) { "" }
    row(tr("Aspetto"), "${theme.replaceFirstChar { it.uppercase() }} · $anim", R.drawable.ic_palette) { open("display") }
    row(
        tr("Messaggi"),
        (if (prefs.deliveryReports) tr("Conferme di consegna attive") else tr("Senza conferme di consegna")) +
            " · " + (if (prefs.retentionDays > 0) retentionLabel(prefs.retentionDays) else tr("conservati per sempre")),
        R.drawable.ic_message,
    ) { open("messages") }
    row(
        tr("Notifiche"),
        if (!prefs.notify) tr("Disattivate") else if (prefs.notifyPreview) tr("Con anteprima del testo") else tr("Senza anteprima del testo"),
        R.drawable.ic_notifications,
    ) { open("notifications") }
    row(
        tr("Sicurezza e privacy"),
        tr("Spam: ") + (if (prefs.spamEnabled) tr("attivo") else tr("spento")) + tr(" · Blocco app: ") + (if (prefs.lockMode == AppLock.OFF) tr("spento") else tr("attivo")),
        R.drawable.ic_shield,
    ) { open("security") }
    row(tr("Backup cifrato"), tr("Esporta o importa messaggi e impostazioni"), R.drawable.ic_backup) { open("backup") }
    val v = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
    row(tr("Informazioni"), tr("Versione {0} · licenze", v), R.drawable.ic_info) { open("about") }
}

internal fun SettingsActivity.display() {
    header(tr("Tema e animazioni"))
    choice(tr("Tema"), listOf(0 to tr("Predefinito di sistema"), 1 to tr("Chiaro"), 2 to tr("Scuro")), prefs.theme, iconRes = R.drawable.ic_brightness) {
        prefs.theme = it; recreate()
    }
    choice(tr("Animazioni"), listOf(0 to tr("Complete"), 1 to tr("Limitate (più reattiva)"), 2 to tr("Disattivate (massima reattività)")), prefs.animations, iconRes = R.drawable.ic_animation) {
        prefs.animations = it; recreate()
    }
    accentRow()
    choice(tr("Dimensione del testo"), listOf(0 to tr("Piccolo"), 1 to tr("Normale"), 2 to tr("Grande")), prefs.textSize, iconRes = R.drawable.ic_font) { prefs.textSize = it }
    row(tr("Scorrimento sulle chat"), tr("Destra: {0} · Sinistra: {1}", SwipeActions.label(prefs.swipeRight), SwipeActions.label(prefs.swipeLeft)),
        R.drawable.ic_forward) { open("swipe") }
    header(tr("Lingua"))
    val cur = prefs.language
    val langs = listOf("" to tr("Automatica (lingua del telefono)")) + I18n.LANGS
    choice(tr("Lingua dell'app"), langs, cur, iconRes = R.drawable.ic_translate) { code ->
        if (code == cur) return@choice
        prefs.language = code
        I18n.ensure(this)
        Notifier.createChannels(this)
        startActivities(arrayOf(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            Intent(this, SettingsActivity::class.java),
            Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, "display"),
        ))
    }
    if (I18n.experimental) note(tr("Traduzione sperimentale: se trovi errori, segnalali da Informazioni › Segnala un bug."))
    header(tr("Contatti"))
    choice(tr("Formato nome"), listOf(false to tr("Prima il nome"), true to tr("Prima il cognome")), prefs.nameLastFirst, iconRes = R.drawable.ic_badge) { prefs.nameLastFirst = it }
}

private fun retentionLabel(days: Int) = when {
    days <= 0 -> tr("Non eliminare mai")
    days == 1 -> tr("1 giorno")
    days == 7 -> tr("1 settimana")
    days == 30 -> tr("1 mese")
    days == 90 -> tr("3 mesi")
    days == 365 -> tr("1 anno")
    days % 365 == 0 -> tr("{0} anni", days / 365)
    days % 30 == 0 -> tr("{0} mesi", days / 30)
    days % 7 == 0 -> tr("{0} settimane", days / 7)
    else -> tr("{0} giorni", days)
}

/** Durata scelta dall'utente: un numero e l'unità (giorni, settimane, mesi). */
private fun SettingsActivity.askCustomRetention(title: String, done: (Int) -> Unit) {
    val units = listOf(1 to tr("giorni"), 7 to tr("settimane"), 30 to tr("mesi"))
    var unit = 30
    val number = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        setText("6")
        setSelection(text.length)
        textSize = 20f
        setTextColor(pal.text)
        gravity = Gravity.CENTER
        background = roundRect(pal.surfaceVariant, dpf(12f))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        filters = arrayOf(android.text.InputFilter.LengthFilter(4))
    }
    val chips = hbox()
    fun renderChips() {
        chips.removeAllViews()
        for ((u, label) in units) {
            val on = u == unit
            chips.addView(text(label, 14f, if (on) pal.onPrimary else pal.text, medium = on, gravity = Gravity.CENTER).apply {
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = ripple(pal.ripple, roundRect(if (on) pal.primary else pal.surfaceVariant, dpf(18f)))
                setOnClickListener { unit = u; renderChips() }
            }, LinearLayout.LayoutParams(WRAP, WRAP).apply { rightMargin = dp(8) })
        }
    }
    renderChips()
    var dialog: AlertDialog? = null
    val actions = dialogActions(tr("Conferma"), R.drawable.ic_check, { dialog?.dismiss() }) {
        val n = number.text.toString().toIntOrNull() ?: 0
        val days = n * unit
        if (n <= 0 || days > 3650) { toast(tr("Scegli una durata tra 1 giorno e 10 anni")); return@dialogActions }
        dialog?.dismiss()
        done(days)
    }
    val content = vbox(
        text(title, 20f, pal.text),
        hbox(number, chips).apply {
            number.layoutParams = LinearLayout.LayoutParams(dp(80), WRAP).apply { rightMargin = dp(12) }
            setPadding(0, dp(16), 0, 0)
        },
        actions,
    ).apply { setPadding(dp(24), dp(24), dp(24), dp(16)) }
    dialog = AlertDialog.Builder(this).setView(content).showSafe()
}

internal fun SettingsActivity.messages() {
    header(tr("Invio"))
    switchRow(
        tr("Conferme di consegna"),
        tr("Chiede alla rete di avvisare quando il messaggio arriva. Alcuni operatori le fanno pagare"),
        { prefs.deliveryReports }, iconRes = R.drawable.ic_check_circle,
    ) { prefs.deliveryReports = it }
    switchRow(tr("MMS (sperimentale)"), tr("Foto e messaggi di gruppo. Funzione nuova e non ancora provata con tutti gli operatori: se dà problemi, disattivala"), { prefs.mmsEnabled }, iconRes = R.drawable.ic_image) { prefs.mmsEnabled = it }
    choice(tr("Annulla invio"), listOf(0 to tr("Disattivato: invio immediato"), 5 to tr("5 secondi"), 10 to tr("10 secondi")),
        prefs.undoSendSec, iconRes = R.drawable.ic_schedule_send) { prefs.undoSendSec = it }
    row(tr("Risposte rapide"), tr("{0} testi pronti · anche nella risposta dalla notifica", prefs.quickReplyList.size), R.drawable.ic_quickreply) {
        QuickReplies.edit(this) { build() }
    }
    switchRow(tr("Chiedi conferma prima di inviare"), tr("Prima di ogni invio mostra destinatario e testo, per evitare messaggi partiti per errore"), { prefs.confirmSend }, iconRes = R.drawable.ic_send) { prefs.confirmSend = it }
    switchRow(tr("Invio con il tasto Invio"), tr("Il tasto Invio della tastiera manda il messaggio invece di andare a capo"), { prefs.enterSends }, iconRes = R.drawable.ic_quickreply) { prefs.enterSends = it }
    val subs = if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED)
        runCatching { getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty() }.getOrDefault(emptyList()) else emptyList()
    if (subs.size > 1) {
        val opts = listOf(-1 to tr("Chiedi ogni volta")) + subs.map { it.subscriptionId to "SIM ${it.simSlotIndex + 1} · ${it.displayName}" }
        choice(tr("Invia con"), opts, prefs.sendSubId, iconRes = R.drawable.ic_sim_card) { prefs.sendSubId = it }
    }
    row(tr("Paese di utilizzo"), countryLabel(), R.drawable.ic_globe) { pickCountry() }

    header(tr("Risposta automatica"))
    note(tr("Quando non puoi rispondere (es. alla guida) SMS Privato risponde da solo. Solo ai contatti in rubrica, mai a gruppi, spam o mittenti con nome, e al massimo una volta ogni {0} ore per persona.", prefs.autoReplyGapH))
    val hoursOpts = listOf(0 to tr("Finché non la spengo"), 1 to tr("1 ora"), 2 to tr("2 ore"), 8 to tr("8 ore"))
    val autoOn = AutoReply.active(this)
    val until = prefs.autoReplyUntil
    switchRow(
        tr("Risposta automatica"),
        if (!autoOn) tr("Spenta") else if (until > 0) tr("Attiva fino alle {0}", android.text.format.DateUtils.formatDateTime(this, until, android.text.format.DateUtils.FORMAT_SHOW_TIME)) else tr("Attiva"),
        { autoOn }, iconRes = R.drawable.ic_quickreply,
    ) { on ->
        if (!on) { AutoReply.enable(this, false, 0); return@switchRow }
        AlertDialog.Builder(this).setTitle(tr("Per quanto tempo?"))
            .setItems(hoursOpts.map { it.second }.toTypedArray()) { _, i -> AutoReply.enable(this, true, hoursOpts[i].first); build() }
            .setNegativeButton(tr("Annulla")) { _, _ -> build() }
            .showSafe()
    }
    row(tr("Testo della risposta"), prefs.autoReplyText, R.drawable.ic_edit) {
        editText(tr("Testo della risposta"), prefs.autoReplyText, multiline = true) { t ->
            if (t.isNotBlank()) prefs.autoReplyText = t.trim()
        }
    }

    header(tr("Conservazione"))
    note(tr("Meno messaggi conservi, meno dati personali restano sul telefono."))
    // "Non eliminare mai" in fondo e predefinito; "Personalizzato" chiede numero e unità
    val custom = -1
    val opts = listOf(30 to tr("1 mese"), 90 to tr("3 mesi"), custom to tr("Personalizzato"), 365 to tr("1 anno"), 0 to tr("Non eliminare mai"))
    fun setRetention(d: Int) {
        if (d == 0 || d >= prefs.retentionDays && prefs.retentionDays != 0) { prefs.retentionDays = d; MsgStore.applyRetention(this); build(); return }
        AlertDialog.Builder(this)
            .setMessage(tr("I messaggi più vecchi di {0} verranno eliminati subito e poi ogni giorno. Continuare?", retentionLabel(d)))
            .setPositiveButton(tr("Elimina")) { _, _ -> prefs.retentionDays = d; MsgStore.applyRetention(this); build() }
            .setNegativeButton(tr("Annulla"), null).showSafe()
    }
    row(tr("Elimina i messaggi più vecchi di"), retentionLabel(prefs.retentionDays), R.drawable.ic_auto_delete) {
        val cur = opts.indexOfFirst { it.first == prefs.retentionDays }.let { if (it < 0) 2 else it }
        AlertDialog.Builder(this).setTitle(tr("Elimina i messaggi più vecchi di"))
            .setSingleChoiceItems(opts.map { it.second }.toTypedArray(), cur) { d, i ->
                d.dismiss()
                val v = opts[i].first
                if (v == custom) askCustomRetention(tr("Elimina i messaggi più vecchi di")) { setRetention(it) } else setRetention(v)
            }.setNegativeButton(tr("Annulla"), null).showSafe()
    }
    header(tr("Cestino"))
    switchRow(tr("Usa il cestino"), tr("I messaggi eliminati restano recuperabili"), { prefs.trashEnabled }, iconRes = R.drawable.ic_delete) {
        prefs.trashEnabled = it
    }
    // ordine voluto: 1 mese, 3 mesi, Personalizzato, Non eliminare mai (predefinito)
    val trashOpts = listOf(30 to tr("1 mese"), 90 to tr("3 mesi"), custom to tr("Personalizzato"), 0 to tr("Non eliminare mai"))
    row(tr("Svuota automaticamente il cestino"), trashLabel(prefs.trashDays), R.drawable.ic_auto_delete) {
        val cur = trashOpts.indexOfFirst { it.first == prefs.trashDays }.let { if (it < 0) 2 else it }
        AlertDialog.Builder(this).setTitle(tr("Svuota automaticamente il cestino"))
            .setSingleChoiceItems(trashOpts.map { it.second }.toTypedArray(), cur) { d, i ->
                d.dismiss()
                val v = trashOpts[i].first
                fun set(days: Int) { prefs.trashDays = days; MsgStore.applyRetention(this); build() }
                if (v == custom) askCustomRetention(tr("Svuota il cestino dopo")) { set(it) } else set(v)
            }.setNegativeButton(tr("Annulla"), null).showSafe()
    }
    row(tr("Apri il cestino"), null, R.drawable.ic_delete) { startActivity(android.content.Intent(this, TrashActivity::class.java)) }

    header(tr("Importazione"))
    row(tr("Importa gli SMS del telefono"), tr("Porta nell'archivio cifrato i messaggi della app precedente"), R.drawable.ic_file_download) {
        ImportSms.offer(this, force = true)
    }
}

internal fun SettingsActivity.notifications() {
    switchRow(tr("Notifiche dei messaggi"), null, { prefs.notify }, iconRes = R.drawable.ic_notifications) { prefs.notify = it }
    switchRow(tr("Anteprima del testo"), tr("Mostra il testo del messaggio nella notifica"), { prefs.notifyPreview }, prefs.notify, iconRes = R.drawable.ic_speaker_notes) { prefs.notifyPreview = it }
    switchRow(
        tr("Anteprima dei messaggi cifrati"),
        tr("Mostra nella notifica anche il testo decifrato degli SMS cifrati end-to-end"),
        { prefs.notifyPreviewE2e }, prefs.notify, iconRes = R.drawable.ic_lock,
    ) { prefs.notifyPreviewE2e = it }
    switchRow(
        tr("Notifiche discrete sulla schermata di blocco"),
        tr("A telefono bloccato si vede solo \"Nuovo messaggio\", senza mittente né testo"),
        { prefs.discreetLock }, prefs.notify, iconRes = R.drawable.ic_lock_screen,
    ) { prefs.discreetLock = it }
    row(tr("Suono e vibrazione"), tr("Impostazioni di sistema per le notifiche dei messaggi"), R.drawable.ic_ringtone) {
        launch(
            Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, Notifier.CH_MESSAGES),
        )
    }
}

internal fun SettingsActivity.security() {
    header(tr("Messaggi indesiderati"))
    row(tr("Filtro spam"), if (prefs.spamEnabled) tr("Attivo") else tr("Disattivato"), R.drawable.ic_report) { open("spam") }
    val blocked = if (Blocked.available(this)) Blocked.list(this).size + (if (prefs.spamEnabled) SenderBlock.listedSenders(this).size else 0) else -1
    row(
        tr("Numeri bloccati"),
        if (blocked < 0) tr("Disponibile quando SMS Privato è l'app SMS predefinita") else if (blocked == 1) tr("1 numero") else tr("{0} numeri", blocked),
        R.drawable.ic_block,
    ) { open("blocked") }

    header(tr("Archivio"))
    note(tr("I messaggi sono salvati solo in un archivio cifrato (XChaCha20-Poly1305) dentro l'app. La chiave è protetta dal chip di sicurezza del telefono: nessun'altra app può leggerli, nemmeno con il permesso SMS."))

    header(tr("Crittografia end-to-end"))
    note(tr("Per cifrare gli SMS con una persona: apri la chat, tocca il suo nome e scegli \"Crittografia end-to-end\". Anche l'altra persona deve usare SMS Privato con la stessa chiave. Il gestore vede ancora chi scrive a chi e quando, non il testo."))
    row(tr("Generatore di chiavi"), tr("Crea una chiave casuale a 256 bit da condividere"), R.drawable.ic_key) {
        E2e.showGenerator(this, null, null)
    }

    header(tr("Blocco app"))
    lock()

    header(tr("Schermo e tastiera"))
    switchRow(
        tr("Blocca gli screenshot"),
        tr("Niente screenshot o registrazioni dello schermo nell'app, e anteprima nascosta tra le app recenti"),
        { prefs.blockScreenshots }, iconRes = R.drawable.ic_screenshot_block,
    ) { prefs.blockScreenshots = it; recreate() }
    switchRow(
        tr("Tastiera in incognito"),
        tr("Chiede alla tastiera di non imparare le parole che scrivi nei messaggi"),
        { prefs.incognitoKeyboard }, iconRes = R.drawable.ic_visibility_off,
    ) { prefs.incognitoKeyboard = it }
}

internal fun SettingsActivity.blocked() {
    if (Blocked.available(this)) {
        note(tr("Non riceverai messaggi né chiamate da questi numeri. L'elenco è quello di sistema, condiviso con l'app Telefono."))
        row(tr("Aggiungi un numero"), null, R.drawable.ic_block) {
            editText(tr("Blocca numero"), "", false, tr("Numero di telefono")) { if (it.isNotBlank()) Blocked.add(this, it.trim()) }
        }
        Blocked.list(this).forEach { e ->
            row(e.number, tr("Tocca per sbloccare"), R.drawable.ic_phone_locked) {
                confirmUnblock(e.number) { Blocked.remove(this, e.id) }
            }
        }
    } else note(tr("Per gestire i numeri bloccati SMS Privato deve essere l'app SMS predefinita."))
    // mittenti con nome: Android non li blocca, li ferma il filtro spam
    val senders = if (prefs.spamEnabled) SenderBlock.listedSenders(this) else emptyList()
    if (senders.isEmpty()) return
    header(tr("Mittenti bloccati dal filtro spam"))
    senders.forEach { s ->
        row(s, tr("Tocca per sbloccare"), R.drawable.ic_block) { confirmUnblock(s) { SenderBlock.unblock(this, s) } }
    }
}

private fun SettingsActivity.confirmUnblock(name: String, unblock: () -> Unit) {
    AlertDialog.Builder(this).setMessage(tr("Sbloccare {0}?", name))
        .setPositiveButton(tr("Sblocca")) { _, _ -> unblock(); build() }
        .setNegativeButton(tr("Annulla"), null).showSafe()
}

internal fun SettingsActivity.spam() {
    note(tr("Il filtro funziona solo sul telefono: nessun numero o testo viene inviato a servizi esterni. I messaggi fermati finiscono nella scheda Spam, senza notifica."))
    switchRow(tr("Filtra i messaggi spam"), null, { prefs.spamEnabled }, iconRes = R.drawable.ic_report) { prefs.spamEnabled = it }
    val on = prefs.spamEnabled
    header(tr("Regole"))
    switchRow(tr("Non filtrare mai i contatti"), tr("I numeri in rubrica passano sempre, anche se sono esteri o in elenco"), { prefs.neverBlockContacts }, on, iconRes = R.drawable.ic_verified_user) { prefs.neverBlockContacts = it }
    switchRow(tr("Call center"), tr("Numeri che iniziano con 0843 (sondaggi) o 0844 (telemarketing)"), { prefs.blockTelemarketing }, on, iconRes = R.drawable.ic_report) { prefs.blockTelemarketing = it }
    switchRow(tr("Mittenti non in rubrica"), tr("Solo i tuoi contatti arrivano tra le conversazioni. I mittenti con nome (banche, corrieri) passano sempre"), { prefs.blockUnknown }, on, iconRes = R.drawable.ic_person_off) { prefs.blockUnknown = it }
    switchRow(tr("Numeri esteri"), tr("Numeri con prefisso diverso da +{0}", prefs.countryCode), { prefs.blockForeign }, on, iconRes = R.drawable.ic_public) { prefs.blockForeign = it }
    header(tr("Testo"))
    switchRow(tr("Link truffa"), tr("Link accorciati, indirizzi IP o domini insoliti insieme a frasi tipiche del phishing (pacco in giacenza, conto bloccato…). I contatti passano sempre"), { prefs.spamSuspicious }, on, iconRes = R.drawable.ic_shield) { prefs.spamSuspicious = it }
    val wordCount = prefs.spamWords.lines().count { it.substringBefore('#').isNotBlank() }
    row(tr("Parole bloccate"), tr("{0} parole o frasi · i messaggi che le contengono vanno nello spam", wordCount), iconRes = R.drawable.ic_block) {
        editText(tr("Parole bloccate (una per riga)"), prefs.spamWords, true, tr("es. criptovalute")) { prefs.spamWords = it }
    }
    header(tr("Elenchi"))
    val listCount = prefs.spamList.lines().count { it.substringBefore('#').isNotBlank() }
    row(tr("Elenco personale"), tr("{0} voci · numeri, schemi come +39899* o nomi del mittente (es. PromoShop)", listCount), iconRes = R.drawable.ic_rule) {
        editText(tr("Elenco spam (uno per riga)"), prefs.spamList, true) { prefs.spamList = it }
    }
    val allowCount = prefs.spamAllow.lines().count { it.substringBefore('#').isNotBlank() }
    row(tr("Eccezioni"), tr("{0} numeri sempre consentiti", allowCount), iconRes = R.drawable.ic_check_circle) {
        editText(tr("Sempre consentiti (uno per riga)"), prefs.spamAllow, true) { prefs.spamAllow = it }
    }
}

internal fun SettingsActivity.countryLabel(): String {
    val iso = Country.currentIso(this)
    val base = "${Country.name(iso)} (+${Country.codeOf(iso) ?: "?"})"
    return if (prefs.country.isEmpty()) tr("Automatico (da SIM): {0}", base) else base
}

/** Paese di utilizzo: decide il prefisso di casa, come si raggruppano le conversazioni e i numeri "esteri". */
internal fun SettingsActivity.pickCountry() {
    val sim = Country.simIso(this)
    val auto = tr("Automatico (da SIM)") + (sim?.let { ": ${Country.name(it)} (+${Country.codeOf(it)})" } ?: "")
    val list = Country.all()
    val labels = listOf(auto) + list.map { "${it.second} (+${it.third})" }
    val idx = if (prefs.country.isEmpty()) 0 else list.indexOfFirst { it.first == prefs.country } + 1
    AlertDialog.Builder(this).setTitle(tr("Paese di utilizzo"))
        .setSingleChoiceItems(labels.toTypedArray(), idx.coerceAtLeast(0)) { d, i ->
            prefs.country = if (i == 0) "" else list[i - 1].first
            d.dismiss(); build()
        }.setNegativeButton(tr("Annulla"), null).showSafe()
}

internal fun SettingsActivity.lock() {
    note(tr("Chiede di sbloccare l'app quando la apri. Le notifiche arrivano lo stesso, e dal blocco puoi chiamare il 112."))
    choice(
        tr("Metodo di sblocco"),
        listOf(
            AppLock.OFF to tr("Nessuno"),
            AppLock.SYSTEM to tr("Impronta, volto o PIN del telefono"),
            AppLock.PIN to tr("PIN dell'app"),
            AppLock.SWIPE to tr("Scorrimento (contro le aperture accidentali)"),
        ),
        prefs.lockMode, iconRes = R.drawable.ic_lock,
    ) { m ->
        when (m) {
            AppLock.PIN -> askNewPin { prefs.lockMode = AppLock.PIN; AppLock.markUnlocked(); build() }
            AppLock.SYSTEM -> {
                val km = getSystemService(android.app.KeyguardManager::class.java)
                if (km?.isDeviceSecure != true) {
                    Toast.makeText(this, tr("Imposta prima un blocco schermo nel telefono"), Toast.LENGTH_LONG).show()
                } else Security.requireUnlock(this, tr("Conferma")) { prefs.lockMode = m; AppLock.markUnlocked(); build() }
            }
            else -> { prefs.lockMode = m; AppLock.markUnlocked() }
        }
    }
    if (prefs.lockMode == AppLock.PIN) row(tr("Cambia PIN"), null, iconRes = R.drawable.ic_pin) { askNewPin { build() } }
    val presets = listOf(0 to tr("Subito"), 15 to tr("15 secondi"), 30 to tr("30 secondi"), 60 to tr("1 minuto"), 300 to tr("5 minuti"))
    choice(tr("Blocca di nuovo dopo"), presets, prefs.lockTimeoutSec, iconRes = R.drawable.ic_lock_clock) { prefs.lockTimeoutSec = it }
}

internal fun SettingsActivity.askNewPin(onSet: () -> Unit) {
    fun field(h: String) = EditText(this).apply {
        hint = h
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }
    val a = field(tr("Nuovo PIN (almeno {0} cifre)", AppLock.MIN_PIN))
    val b = field(tr("Ripeti il PIN"))
    AlertDialog.Builder(this).setTitle(tr("PIN dell'app"))
        .setView(vbox(a, b).apply { setPadding(dp(20), dp(8), dp(20), 0) })
        .setPositiveButton(tr("Salva")) { _, _ ->
            val p = a.text.toString()
            when {
                p.length < AppLock.MIN_PIN -> Toast.makeText(this, tr("Il PIN deve avere almeno {0} cifre", AppLock.MIN_PIN), Toast.LENGTH_LONG).show()
                p != b.text.toString() -> Toast.makeText(this, tr("I due PIN non coincidono"), Toast.LENGTH_LONG).show()
                else -> { AppLock.setPin(this, p); onSet() }
            }
        }
        .setNegativeButton(tr("Annulla"), null).showSafe()
}

// ---------- backup ----------

private const val MIN_PASSWORD = 8

private object Pending {
    var password: CharArray? = null
    var withKeys = true
    fun clear() { password?.fill('\u0000'); password = null }
}

private fun SettingsActivity.passwordField(hint: String) = EditText(this).apply {
    this.hint = hint
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    isSingleLine = true
}

internal fun SettingsActivity.backupPage() {
    note(tr("Il file è protetto da una password scelta da te: senza, nessuno può leggerlo. L'app non lo invia da nessuna parte, decidi tu dove salvarlo. Serve anche per passare a un nuovo telefono."))
    row(tr("Esporta backup"), tr("Messaggi, impostazioni e numeri bloccati in un file cifrato"), R.drawable.ic_file_upload) { exportDialog() }
    row(tr("Importa backup"), tr("I messaggi si uniscono a quelli presenti, senza doppioni"), R.drawable.ic_file_download) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        runCatching { @Suppress("DEPRECATION") startActivityForResult(i, SettingsActivity.REQ_BACKUP_OPEN) }
            .onFailure { toast(tr("Nessuna app per scegliere i file")) }
    }

    header(tr("Backup automatico"))
    note(tr("Lo stesso file cifrato, salvato da solo nella cartella che scegli (anche una scheda SD o la cartella di un'app di sincronizzazione). La password resta sul telefono, protetta dal chip di sicurezza."))
    val ready = AutoBackup.ready(this)
    switchRow(tr("Backup automatico"), if (ready) tr("Cartella: {0}", AutoBackup.folderName(this)) else tr("Scegli una cartella e una password"),
        { prefs.autoBackup && ready }, iconRes = R.drawable.ic_backup) { on ->
        if (!on) { prefs.autoBackup = false; AutoBackup.schedule(this); return@switchRow }
        if (ready) { prefs.autoBackup = true; AutoBackup.schedule(this) } else pickBackupFolder()
    }
    if (!prefs.autoBackup || !ready) return
    val freq = listOf(1 to tr("Ogni giorno"), 7 to tr("Ogni settimana"), 30 to tr("Ogni mese"))
    choice(tr("Frequenza"), freq, prefs.autoBackupDays, iconRes = R.drawable.ic_schedule_send) { prefs.autoBackupDays = it }
    choice(tr("Copie da tenere"), listOf(1 to "1", 3 to "3", 5 to "5", 10 to "10"), prefs.autoBackupKeep, iconRes = R.drawable.ic_auto_delete) {
        prefs.autoBackupKeep = it
    }
    switchRow(tr("Includi le chiavi di crittografia end-to-end"), null, { prefs.autoBackupKeys }, iconRes = R.drawable.ic_key) { prefs.autoBackupKeys = it }
    row(tr("Cambia cartella"), AutoBackup.folderName(this), R.drawable.ic_file_upload) { pickBackupFolder() }
    row(tr("Cambia password"), null, R.drawable.ic_lock) { askAutoBackupPassword() }
    val last = AutoBackup.lastOk(this)
    val err = AutoBackup.lastError(this)
    row(
        tr("Esegui ora"),
        listOfNotNull(
            if (last > 0) tr("Ultimo backup: {0}", android.text.format.DateUtils.formatDateTime(this, last,
                android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME)) else tr("Nessun backup ancora"),
            err.takeIf { it.isNotEmpty() }?.let { tr("Ultimo errore: {0}", it) },
        ).joinToString("\n"),
        R.drawable.ic_refresh,
    ) { runAutoBackupNow() }
    row(tr("Disattiva e dimentica cartella e password"), null, R.drawable.ic_delete) {
        AutoBackup.forget(this); build()
    }
}

private fun SettingsActivity.pickBackupFolder() {
    val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
    runCatching { @Suppress("DEPRECATION") startActivityForResult(i, SettingsActivity.REQ_BACKUP_TREE) }
        .onFailure { toast(tr("Nessuna app per scegliere i file")) }
}

/** Cartella scelta: permesso permanente, poi la password (se manca). */
internal fun SettingsActivity.backupTreeResult(uri: Uri?) {
    if (uri == null) { build(); return }
    runCatching {
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }.onFailure { toast(tr("Cartella non utilizzabile: scegline un'altra")); build(); return }
    // la cartella precedente non serve più
    AutoBackup.tree(this).takeIf { it.isNotEmpty() && it != uri.toString() }?.let { old ->
        runCatching { contentResolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
    }
    AutoBackup.setTree(this, uri.toString())
    if (AutoBackup.hasPassword(this)) { prefs.autoBackup = true; AutoBackup.schedule(this); build() } else askAutoBackupPassword()
}

private fun SettingsActivity.askAutoBackupPassword() {
    val pw = passwordField(tr("Password (almeno {0} caratteri)", MIN_PASSWORD))
    val pw2 = passwordField(tr("Ripeti la password"))
    AlertDialog.Builder(this).setTitle(tr("Password del backup automatico"))
        .setView(vbox(
            text(tr("Servirà per aprire i backup su un altro telefono: annotala in un posto sicuro."), 14f, pal.textSecondary),
            pw, pw2,
        ).apply { setPadding(dp(20), dp(8), dp(20), 0) })
        .setPositiveButton(tr("Salva")) { _, _ ->
            val p = pw.text.toString()
            when {
                p.length < MIN_PASSWORD -> toast(tr("La password deve avere almeno {0} caratteri", MIN_PASSWORD))
                p != pw2.text.toString() -> toast(tr("Le due password non coincidono"))
                else -> {
                    val chars = p.toCharArray()
                    AutoBackup.setPassword(this, chars)
                    chars.fill('\u0000')
                    prefs.autoBackup = true
                    AutoBackup.schedule(this)
                    runAutoBackupNow()
                }
            }
            build()
        }
        .setNegativeButton(tr("Annulla")) { _, _ -> build() }
        .showSafe()
}

private fun SettingsActivity.runAutoBackupNow() {
    toast(tr("Backup in corso…"))
    val app = applicationContext
    Thread({
        val r = runCatching { AutoBackup.run(app) }
        runOnUiThread {
            r.onSuccess { n -> toast(tr("Backup salvato: {0} messaggi.", n)) }
                .onFailure { toast(tr("Backup non riuscito: {0}", it.message)) }
            if (!isDestroyed) build()
        }
    }, "auto-backup-now").start()
}

private fun SettingsActivity.exportDialog() {
    val pw = passwordField(tr("Password (almeno {0} caratteri)", MIN_PASSWORD))
    val pw2 = passwordField(tr("Ripeti la password"))
    val keys = CheckBox(this).apply {
        text = tr("Includi le chiavi di crittografia end-to-end")
        isChecked = true
    }
    val keysNote = text(tr("Servono per continuare le chat cifrate su un nuovo telefono. Il file resta protetto dalla password: sceglila lunga."), 13f, pal.textSecondary)
    AlertDialog.Builder(this).setTitle(tr("Esporta backup"))
        .setView(vbox(pw, pw2, keys, keysNote).apply { setPadding(dp(20), dp(8), dp(20), 0) })
        .setPositiveButton(tr("Scegli dove salvare")) { _, _ ->
            val p = pw.text.toString()
            when {
                p.length < MIN_PASSWORD -> toast(tr("La password deve avere almeno {0} caratteri", MIN_PASSWORD))
                p != pw2.text.toString() -> toast(tr("Le due password non coincidono"))
                else -> {
                    Pending.clear(); Pending.password = p.toCharArray(); Pending.withKeys = keys.isChecked
                    val name = "sms-privato-" + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date()) + ".spbk"
                    val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name)
                    runCatching { @Suppress("DEPRECATION") startActivityForResult(i, SettingsActivity.REQ_BACKUP_SAVE) }
                        .onFailure { Pending.clear(); toast(tr("Nessuna app per scegliere i file")) }
                }
            }
        }
        .setNegativeButton(tr("Annulla"), null).showSafe()
}

internal fun SettingsActivity.backupResult(requestCode: Int, uri: Uri?) {
    if (uri == null) { Pending.clear(); return }
    if (requestCode == SettingsActivity.REQ_BACKUP_SAVE) {
        val password = Pending.password ?: return
        Pending.password = null
        toast(tr("Esportazione in corso…"))
        Thread {
            val withKeys = Pending.withKeys
            val r = runCatching { Backup.export(applicationContext, uri, password, withKeys) }
            password.fill('\u0000')
            runOnUiThread {
                r.onSuccess { n -> AlertDialog.Builder(this).setMessage(tr("Backup salvato: {0} messaggi.", n)).setPositiveButton(tr("OK"), null).showSafe() }
                    .onFailure { toast(tr("Esportazione non riuscita: {0}", it.message)) }
            }
        }.start()
        return
    }
    val pw = passwordField(tr("Password del backup"))
    AlertDialog.Builder(this).setTitle(tr("Importa backup"))
        .setView(vbox(pw).apply { setPadding(dp(20), dp(8), dp(20), 0) })
        .setPositiveButton(tr("Apri")) { _, _ ->
            val password = pw.text.toString().toCharArray()
            toast(tr("Lettura del backup…"))
            Thread {
                val r = runCatching { Backup.read(applicationContext, uri, password) }
                password.fill('\u0000')
                runOnUiThread {
                    r.onSuccess { confirmImport(it) }.onFailure {
                        toast(if (it is Backup.WrongPassword) tr("Password errata o file danneggiato") else tr("Importazione non riuscita: {0}", it.message))
                    }
                }
            }.start()
        }
        .setNegativeButton(tr("Annulla"), null).showSafe()
}

private fun SettingsActivity.confirmImport(c: Backup.Content) {
    val withPrefs = CheckBox(this).apply { text = tr("Importa anche impostazioni, chat archiviate e numeri bloccati ({0})", c.blocked.size) }
    val withKeys = CheckBox(this).apply {
        text = tr("Importa le chiavi di crittografia end-to-end")
        isChecked = c.hasKeys
        visibility = if (c.hasKeys) android.view.View.VISIBLE else android.view.View.GONE
    }
    AlertDialog.Builder(this).setTitle(tr("Contenuto del backup"))
        .setMessage(tr("{0} messaggi. Quelli già presenti non vengono duplicati.", c.messageCount))
        .setView(vbox(withPrefs, withKeys).apply { setPadding(dp(20), dp(8), dp(20), 0) })
        .setPositiveButton(tr("Importa")) { _, _ ->
            val prefsToo = withPrefs.isChecked
            val keysToo = withKeys.isChecked
            Thread {
                val n = runCatching { Backup.apply(applicationContext, c, prefsToo, keysToo) }.getOrDefault(-1)
                runOnUiThread {
                    MsgStore.changed()
                    if (n < 0) toast(tr("Importazione non riuscita: {0}", MsgStore.lastError ?: "?"))
                    else AlertDialog.Builder(this).setMessage(tr("{0} messaggi importati", n)).setPositiveButton(tr("OK")) { _, _ -> recreate() }.showSafe()
                }
            }.start()
        }
        .setNegativeButton(tr("Annulla")) { _, _ -> c.wipe() }
        .showSafe()
}

// ---------- informazioni ----------

internal fun SettingsActivity.about() {
    val v = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
    header(tr("SMS Privato"))
    row(tr("Versione"), tr("{0} (build {1})", v?.versionName, v?.longVersionCode), R.drawable.ic_info, null)
    row(tr("Progetto"), SettingsActivity.PROJECT_URL + "\n" + tr("Codice sorgente e versioni · si apre nel browser"), R.drawable.ic_link) {
        launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://${SettingsActivity.PROJECT_URL}")))
    }
    row(tr("Segnala un bug"), tr("Apre nel browser un modulo già compilato con versione e telefono. Nulla viene inviato senza la tua conferma"), R.drawable.ic_bug) {
        val body = tr("**Cosa è successo**\n\n\n**Cosa ti aspettavi**\n\n\n**Come riprodurlo**\n1. \n\n---\nApp: {0} (build {1})\nAndroid: {2} (API {3})\nTelefono: {4} {5}\n", v?.versionName, v?.longVersionCode, android.os.Build.VERSION.RELEASE, android.os.Build.VERSION.SDK_INT, android.os.Build.MANUFACTURER, android.os.Build.MODEL)
        val uri = Uri.parse("https://${SettingsActivity.PROJECT_URL}/issues/new").buildUpon()
            .appendQueryParameter("title", "Bug: ").appendQueryParameter("body", body).build()
        launch(Intent(Intent.ACTION_VIEW, uri))
    }
    header(tr("Licenze e privacy"))
    row(tr("Licenza"), tr("GNU GPL v3 o successiva. Software libero, senza alcuna garanzia."), R.drawable.ic_description, null)
    row(tr("Privacy"), tr("Nessun permesso Internet, nessuna telemetria, nessun servizio Google. I messaggi restano solo sul telefono, cifrati."), R.drawable.ic_privacy, null)
    row(tr("Componenti"), tr("Logica in Rust (sms_core): archivio cifrato, ricerca, filtro spam, conteggio SMS. Interfaccia ripresa da Dialer Privato."), R.drawable.ic_code, null)
}

/** Scorrimento sulle chat: un'azione per lato e una riga di prova. */
internal fun SettingsActivity.swipePage() {
    header(tr("Azioni"))
    row(tr("Scorri verso destra"), SwipeActions.label(prefs.swipeRight), SwipeActions.icon(prefs.swipeRight)) {
        SwipeActions.choose(this, tr("Scorri verso destra"), prefs.swipeRight) { prefs.swipeRight = it; build() }
    }
    row(tr("Scorri verso sinistra"), SwipeActions.label(prefs.swipeLeft), SwipeActions.icon(prefs.swipeLeft)) {
        SwipeActions.choose(this, tr("Scorri verso sinistra"), prefs.swipeLeft) { prefs.swipeLeft = it; build() }
    }
    note(tr("Nessuna conferma: dopo ogni azione compare \"Annulla\" per qualche secondo."))
    header(tr("Prova"))
    body.addView(swipeDemo(prefs), lp(MATCH, WRAP).apply { setMargins(dp(16), dp(4), dp(16), dp(8)) })
    switchRow(tr("Vibrazione allo scatto"), tr("Una vibrazione breve quando l'azione è pronta"), { prefs.swipeHaptic }, iconRes = R.drawable.ic_notifications) {
        prefs.swipeHaptic = it
    }
}
