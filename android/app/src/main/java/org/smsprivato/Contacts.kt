package org.smsprivato

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.BlockedNumberContract
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone

data class Contact(
    val id: Long,
    val name: String,
    val number: String,
    val typeLabel: String,
    val photo: String?,
) {
    val nameLower: String by lazy { foldText(name) }
}

/** Minuscolo e senza accenti (stessa logica della ricerca in Rust). */
fun foldText(s: String): String =
    java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

/** Rubrica di sistema: solo lettura, solo sul telefono. */
object Contacts {
    private fun can(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Nome e foto per numero, in una piccola cache (svuotata quando la rubrica cambia). */
    private val cache = object : android.util.LruCache<String, Pair<String, String?>>(512) {}
    private val missing = java.util.Collections.synchronizedSet(HashSet<String>())

    fun clearCache() { cache.evictAll(); missing.clear() }

    /** (nome, foto) dal numero; null se non è in rubrica o è un mittente alfanumerico. */
    fun lookup(ctx: Context, number: String): Pair<String, String?>? {
        // gruppo (MMS): i nomi dei partecipanti
        if (number.contains(',')) {
            return number.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .joinToString(", ") { a -> lookup(ctx, a)?.first?.takeIf { it.isNotBlank() } ?: a } to null
        }
        if (number.isBlank() || number.any { it.isLetter() } || !can(ctx)) return null
        cache.get(number)?.let { return it }
        if (number in missing) return null
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        val r = runCatching {
            ctx.contentResolver.query(
                uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME, ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI),
                null, null, null,
            )?.use { c -> if (c.moveToFirst()) (c.getString(0) ?: "") to c.getString(1) else null }
        }.getOrNull()
        if (r == null) { if (missing.size < 2000) missing += number } else cache.put(number, r)
        return r
    }

    fun nameFor(ctx: Context, number: String): String? = lookup(ctx, number)?.first?.takeIf { it.isNotBlank() }

    fun inContacts(ctx: Context, number: String) = lookup(ctx, number) != null

    /** Tutti i numeri della rubrica, ordinati per nome (per scegliere il destinatario). */
    fun all(ctx: Context): List<Contact> {
        if (!can(ctx)) return emptyList()
        val nameCol = if (Prefs(ctx).nameLastFirst) Phone.DISPLAY_NAME_ALTERNATIVE else Phone.DISPLAY_NAME_PRIMARY
        val out = ArrayList<Contact>()
        runCatching {
            ctx.contentResolver.query(
                Phone.CONTENT_URI,
                arrayOf(Phone.CONTACT_ID, nameCol, Phone.NUMBER, Phone.TYPE, Phone.LABEL, Phone.PHOTO_THUMBNAIL_URI),
                null, null, "${Phone.SORT_KEY_PRIMARY} COLLATE LOCALIZED ASC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val label = Phone.getTypeLabel(ctx.resources, c.getInt(3), c.getString(4)).toString()
                    out += Contact(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", label, c.getString(5))
                }
            }
        }
        return out.distinctBy { it.id to NativeCore.normalize(it.number) }
    }

    /** Ricerca per nome (inizio, inizio di parola, contenuto) o per cifre del numero. */
    fun search(contacts: List<Contact>, query: String, limit: Int = 50): List<Contact> {
        val q = query.trim()
        if (q.isEmpty()) return contacts.take(limit * 10)
        val digits = q.filter { it.isDigit() }
        val numeric = digits.isNotEmpty() && q.all { it.isDigit() || it in "+ -()" }
        val low = foldText(q)
        return contacts.asSequence().map { c ->
            c to when {
                numeric -> if (c.number.filter { it.isDigit() }.contains(digits)) 1 else -1
                c.nameLower.startsWith(low) -> 3
                c.nameLower.split(' ').any { it.startsWith(low) } -> 2
                c.nameLower.contains(low) -> 1
                else -> -1
            }
        }.filter { it.second >= 0 }
            .sortedWith(compareByDescending<Pair<Contact, Int>> { it.second }.thenBy { it.first.nameLower })
            .map { it.first }
            .take(limit)
            .toList()
    }
}

/** Numeri bloccati di sistema (BlockedNumberContract): condivisi con il telefono e accessibili all'app SMS predefinita. */
object Blocked {
    data class Entry(val id: Long, val number: String)

    fun available(ctx: Context) = runCatching { BlockedNumberContract.canCurrentUserBlockNumbers(ctx) }.getOrDefault(false)

    fun list(ctx: Context): List<Entry> = runCatching {
        val out = ArrayList<Entry>()
        ctx.contentResolver.query(
            BlockedNumberContract.BlockedNumbers.CONTENT_URI,
            arrayOf(BlockedNumberContract.BlockedNumbers.COLUMN_ID, BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER),
            null, null, null,
        )?.use { c -> while (c.moveToNext()) out += Entry(c.getLong(0), c.getString(1) ?: "") }
        out
    }.getOrDefault(emptyList())

    fun add(ctx: Context, number: String): Boolean = runCatching {
        val v = ContentValues().apply { put(BlockedNumberContract.BlockedNumbers.COLUMN_ORIGINAL_NUMBER, number) }
        ctx.contentResolver.insert(BlockedNumberContract.BlockedNumbers.CONTENT_URI, v) != null
    }.getOrDefault(false)

    fun remove(ctx: Context, id: Long) {
        runCatching {
            ctx.contentResolver.delete(
                BlockedNumberContract.BlockedNumbers.CONTENT_URI,
                "${BlockedNumberContract.BlockedNumbers.COLUMN_ID} = ?", arrayOf(id.toString()),
            )
        }
    }

    /** Sblocca per numero, comunque sia scritto nell'elenco (con o senza prefisso internazionale). */
    fun unblock(ctx: Context, number: String) {
        runCatching { BlockedNumberContract.unblock(ctx, number) }
        list(ctx).filter { NativeCore.sameNumber(it.number, number) }.forEach { remove(ctx, it.id) }
    }

    fun isBlocked(ctx: Context, number: String) =
        runCatching { BlockedNumberContract.isBlocked(ctx, number) }.getOrDefault(false)
}
