package org.smsprivato

/** Ponte JNI verso la libreria Rust `libsms_core.so` (cartella rust/). */
object NativeCore {
    init {
        System.loadLibrary("sms_core")
    }

    // --- archivio cifrato ---
    /** Apre l'archivio. null se riuscito, altrimenti l'errore. */
    @JvmStatic external fun storeOpen(path: String, key: ByteArray): String?
    @JvmStatic external fun storeIsOpen(): Boolean
    /** Salva un messaggio; restituisce l'id o -1. */
    @JvmStatic external fun storeInsert(
        address: String, body: String, dateMs: Long, folder: Int, read: Boolean, subId: Int, status: Int, homeCc: String, flags: Int,
    ): Long
    @JvmStatic external fun storeSetStatus(id: Long, folder: Int, status: Int): Boolean
    @JvmStatic external fun storeSetRead(id: Long, read: Boolean): Boolean
    @JvmStatic external fun storeMarkThreadRead(thread: String): Boolean
    @JvmStatic external fun storeSetThreadSpam(thread: String, spam: Boolean): Boolean
    @JvmStatic external fun storeDelete(id: Long): Boolean
    @JvmStatic external fun storeDeleteThread(thread: String): Boolean
    /** Cestino: [atMs] = quando ci entrano (serve per lo svuotamento automatico e per annullare). */
    @JvmStatic external fun storeTrash(id: Long, atMs: Long): Boolean
    @JvmStatic external fun storeTrashThread(thread: String, atMs: Long): Int
    @JvmStatic external fun storeRestore(id: Long): Boolean
    @JvmStatic external fun storeRestoreThread(thread: String, atMs: Long): Int
    @JvmStatic external fun storeTrashList(): ByteArray?
    /** Messaggi speciali (stella). */
    @JvmStatic external fun storeSetStarred(id: Long, on: Boolean): Boolean
    @JvmStatic external fun storeStarred(): ByteArray?
    @JvmStatic external fun storeEmptyTrash(beforeMs: Long): Int
    @JvmStatic external fun storeDeleteOlderThan(beforeMs: Long): Int
    @JvmStatic external fun storeThreads(spam: Boolean): ByteArray?
    @JvmStatic external fun storeMessages(thread: String): ByteArray?
    @JvmStatic external fun storeSearch(query: String, limit: Int): ByteArray?
    @JvmStatic external fun storeSearchFiltered(query: String, thread: String, fromMs: Long, toMs: Long, limit: Int): ByteArray?
    @JvmStatic external fun storeExport(): ByteArray?
    /** Importa un'esportazione; restituisce i messaggi nuovi o -1. */
    /** Importa i messaggi di un backup: solo [len] byte da [off] (il resto del buffer non passa a Rust). */
    @JvmStatic external fun storeImport(data: ByteArray, off: Int, len: Int): Int
    /** Blocco di SMS dall'importazione (formato in rust/src/jni_bridge.rs), una sola scrittura su disco. */
    @JvmStatic external fun storeInsertBatch(data: ByteArray, homeCc: String): Int

    // --- numeri e testo ---
    @JvmStatic external fun threadKey(address: String, homeCc: String): String
    /** [parti, caratteri rimasti, 1 se Unicode]. */
    @JvmStatic external fun smsCount(text: String): IntArray?
    /** Codice di verifica (OTP) nel testo, null se non c'è. */
    @JvmStatic external fun otpCode(body: String): String?
    @JvmStatic external fun normalize(raw: String): String
    @JvmStatic external fun sameNumber(a: String, b: String): Boolean

    // --- filtro spam ---
    /** 0 consenti, 2 sconosciuto, 3 in elenco, 4 estero, 5 call center. */
    @JvmStatic external fun spamVerdict(
        number: String,
        inContacts: Boolean,
        blockUnknown: Boolean,
        blockForeign: Boolean,
        blockTelemarketing: Boolean,
        homeCc: String,
        blockList: String,
        allowList: String,
    ): Int
    /** Testo del messaggio: 0 passa, 1 parola dell'elenco, 2 link truffa. */
    @JvmStatic external fun spamText(body: String, words: String, heuristics: Boolean): Int
    @JvmStatic external fun matchesPattern(pattern: String, number: String, homeCc: String): Boolean

    // --- MMS (vedi rust/src/mms.rs) ---
    @JvmStatic external fun storeAttachment(file: String): ByteArray?
    @JvmStatic external fun storeCleanAttachments(): Int
    /** parts: [u32 n][mime, nome, u32 len, dati]... (vedi MmsParts). */
    @JvmStatic external fun storeInsertMms(
        addresses: String, parts: ByteArray, dateMs: Long, folder: Int, subId: Int, status: Int, homeCc: String,
    ): Long
    /** [id i64][transaction id][content location][mittente], vuoto se non valida o doppione. */
    @JvmStatic external fun mmsOnNotification(pdu: ByteArray, dateMs: Long, subId: Int, homeCc: String): ByteArray?
    /** [thread][mittente][testo][u32 allegati], vuoto se la PDU non è valida. */
    @JvmStatic external fun mmsOnRetrieved(pendingId: Long, pdu: ByteArray, myNumber: String, homeCc: String): ByteArray?
    @JvmStatic external fun mmsEncodeSend(addresses: String, parts: ByteArray, deliveryReport: Boolean): ByteArray?
    @JvmStatic external fun mmsSendConfStatus(pdu: ByteArray): Int
    @JvmStatic external fun mmsEncodeNotifyResp(transactionId: String, retrieved: Boolean): ByteArray?

    // --- cifratura end-to-end (vedi rust/src/e2e.rs) ---
    /** 0 nessuna chiave, 1 chiave e invio cifrato, 2 chiave ma invio in chiaro. */
    @JvmStatic external fun e2eStatus(thread: String): Int
    /** Chiavi E2E per il backup (cifrato con password). */
    @JvmStatic external fun e2eExport(): ByteArray?
    /** Chiavi E2E da un backup ([len] byte da [off]): solo per le chat senza chiave. Quante aggiunte, -1 se errore. */
    @JvmStatic external fun e2eImport(data: ByteArray, off: Int, len: Int): Int
    @JvmStatic external fun e2eGenerate(): String?
    @JvmStatic external fun e2eAssign(thread: String, code: String, created: Boolean): Boolean
    @JvmStatic external fun e2eRemove(thread: String): Boolean
    @JvmStatic external fun e2eSetSendEncrypted(thread: String, on: Boolean): Boolean
    @JvmStatic external fun e2eCode(thread: String): String?
    @JvmStatic external fun e2eFingerprint(thread: String): String?
    @JvmStatic external fun e2eEncrypt(thread: String, text: String): String?
    /** Primo carattere = esito: '0' + testo, '1' chiave mancante o sbagliata, '2' ripetuto (replay), '3' non valido. */
    @JvmStatic external fun e2eDecrypt(thread: String, sms: String): String?
    /** Come [e2eDecrypt] con una chiave scritta a mano; con [remember] la chiave resta assegnata alla chat. */
    @JvmStatic external fun e2eDecryptManual(thread: String, code: String, sms: String, remember: Boolean): String?
    /** Inverte il ruolo della chiave (quando entrambi l'hanno inserita). */
    @JvmStatic external fun e2eSwapRole(thread: String): Boolean
    @JvmStatic external fun e2eCanSwapRole(thread: String): Boolean
    @JvmStatic external fun e2eUndoSwapRole(thread: String): Boolean
    @JvmStatic external fun e2eCanUndoSwapRole(thread: String): Boolean
    /** Azzera il controllo dell'ora della chat (dopo SMS con la data sbagliata). */
    @JvmStatic external fun e2eResetTime(thread: String): Boolean
    @JvmStatic external fun storeSetBody(id: Long, body: String, flags: Int): Boolean
    @JvmStatic external fun storeSetRaw(id: Long, raw: String): Boolean

    // --- invio pianificato ---
    @JvmStatic external fun storeQueued(): ByteArray?
    @JvmStatic external fun storeSetDate(id: Long, dateMs: Long): Boolean
}
