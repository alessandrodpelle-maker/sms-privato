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
        address: String, body: String, dateMs: Long, folder: Int, read: Boolean, subId: Int, status: Int, homeCc: String,
    ): Long
    @JvmStatic external fun storeSetStatus(id: Long, folder: Int, status: Int): Boolean
    @JvmStatic external fun storeSetRead(id: Long, read: Boolean): Boolean
    @JvmStatic external fun storeMarkThreadRead(thread: String): Boolean
    @JvmStatic external fun storeSetThreadSpam(thread: String, spam: Boolean): Boolean
    @JvmStatic external fun storeDelete(id: Long): Boolean
    @JvmStatic external fun storeDeleteThread(thread: String): Boolean
    @JvmStatic external fun storeDeleteOlderThan(beforeMs: Long): Int
    @JvmStatic external fun storeThreads(spam: Boolean): ByteArray?
    @JvmStatic external fun storeMessages(thread: String): ByteArray?
    @JvmStatic external fun storeSearch(query: String, limit: Int): ByteArray?
    @JvmStatic external fun storeExport(): ByteArray?
    /** Importa un'esportazione; restituisce i messaggi nuovi o -1. */
    @JvmStatic external fun storeImport(data: ByteArray): Int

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

    // --- invio pianificato ---
    @JvmStatic external fun storeQueued(): ByteArray?
    @JvmStatic external fun storeSetDate(id: Long, dateMs: Long): Boolean
}
