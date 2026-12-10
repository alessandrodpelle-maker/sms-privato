package org.smsprivato

import android.content.Context

/**
 * Cestino: i messaggi eliminati restano nell'archivio cifrato, nascosti da chat, elenco e ricerca,
 * finché non si ripristinano o si svuota il cestino. Le funzioni vanno chiamate sul thread
 * dell'archivio (MsgStore.run / write).
 */
object Trash {
    /** Elimina una conversazione: nel cestino se è attivo. Restituisce l'istante usato (per annullare) o -1. */
    fun deleteThread(ctx: Context, thread: String): Long {
        if (!Prefs(ctx).trashEnabled) { NativeCore.storeDeleteThread(thread); return -1 }
        val at = System.currentTimeMillis()
        NativeCore.storeTrashThread(thread, at)
        return at
    }

    fun deleteMessage(ctx: Context, id: Long) {
        if (Prefs(ctx).trashEnabled) NativeCore.storeTrash(id, System.currentTimeMillis()) else NativeCore.storeDelete(id)
    }

    fun list(): List<Msg> = MsgStore.decodeMessages(NativeCore.storeTrashList())

    /** Svuotamento automatico (Impostazioni › Messaggi): via quello che è nel cestino da più di N giorni. */
    fun autoEmpty(ctx: Context) {
        val days = Prefs(ctx).trashDays
        if (days > 0) NativeCore.storeEmptyTrash(System.currentTimeMillis() - days * 86_400_000L)
    }
}
