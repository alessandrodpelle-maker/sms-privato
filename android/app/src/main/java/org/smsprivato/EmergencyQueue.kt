package org.smsprivato

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Coda di emergenza per gli SMS in arrivo quando l'archivio cifrato non si apre (o la scrittura fallisce):
 * il messaggio non va perso. Ogni SMS è un record AES-GCM con una chiave dell'Android Keystore separata
 * da quella dell'archivio; la coda si svuota nell'archivio alla prima apertura riuscita.
 */
object EmergencyQueue {
    private const val TAG = "SmsPrivato"
    private const val ALIAS = "emergency_key"
    private const val FILE = "emergenza.bin"
    private const val MAX_RECORD = 64 * 1024

    class Item(val address: String, val body: String, val date: Long, val subId: Int, val spam: Boolean)

    private fun file(ctx: Context) = File(ctx.noBackupFilesDir, FILE)

    /** Marcatore all'inizio di ogni record: un record rovinato si salta cercando il successivo. */
    private val MAGIC = byteArrayOf(0x53, 0x50, 0x45, 0x51) // "SPEQ"

    private fun encode(item: Item): ByteArray {
        val plain = ByteArrayOutputStream().also { b ->
            DataOutputStream(b).apply {
                writeUTF(item.address); writeLong(item.date); writeInt(item.subId); writeBoolean(item.spam)
                val body = item.body.toByteArray(Charsets.UTF_8)
                writeInt(body.size); write(body)
                body.fill(0)
            }
        }.toByteArray()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val rec = c.iv + c.doFinal(plain)
        plain.fill(0)
        return ByteArrayOutputStream(8 + rec.size).also { b ->
            DataOutputStream(b).apply { write(MAGIC); writeInt(rec.size); write(rec) }
        }.toByteArray()
    }

    /** Salva un SMS in coda. Restituisce false se non è stato possibile neanche questo. */
    @Synchronized
    fun add(ctx: Context, item: Item): Boolean = try {
        val rec = encode(item)
        FileOutputStream(file(ctx), true).use { out ->
            out.write(rec)
            out.flush()
            out.fd.sync()
        }
        true
    } catch (e: Exception) {
        Log.e(TAG, "coda di emergenza non scritta", e)
        false
    }

    fun isEmpty(ctx: Context) = !file(ctx).exists()

    private fun decrypt(rec: ByteArray, off: Int, n: Int): Item? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, rec, off, 12))
        val plain = c.doFinal(rec, off + 12, n - 12)
        val d = DataInputStream(plain.inputStream())
        val address = d.readUTF(); val date = d.readLong(); val subId = d.readInt(); val spam = d.readBoolean()
        val body = ByteArray(d.readInt()).also { d.readFully(it) }
        Item(address, String(body, Charsets.UTF_8), date, subId, spam).also { plain.fill(0); body.fill(0) }
    }.onFailure { Log.e(TAG, "record della coda di emergenza illeggibile", it) }.getOrNull()

    private fun magicAt(b: ByteArray, i: Int) = i + 4 <= b.size && (0 until 4).all { b[i + it] == MAGIC[it] }

    /**
     * Legge la coda senza cancellarla. Un record rovinato (file troncato da uno spegnimento,
     * lunghezza alterata) si salta cercando il marcatore del successivo.
     * Da chiamare solo quando l'archivio è aperto e i messaggi si possono salvare subito.
     */
    /** Contenuto della coda: messaggi letti e record (cifrati, così come sono) che ora non si leggono. */
    class Taken(val items: List<Item>, val unreadable: List<ByteArray>)

    /** Record nel formato con marcatore, da ricopiare tale e quale. */
    private fun rawRecord(b: ByteArray, off: Int, n: Int): ByteArray =
        ByteArrayOutputStream(8 + n).also { o -> DataOutputStream(o).apply { write(MAGIC); writeInt(n); write(b, off, n) } }.toByteArray()

    @Synchronized
    fun take(ctx: Context): Taken {
        val f = file(ctx)
        if (!f.exists()) return Taken(emptyList(), emptyList())
        val all = runCatching { f.readBytes() }.getOrElse { Log.e(TAG, "coda di emergenza non letta", it); return Taken(emptyList(), emptyList()) }
        val out = ArrayList<Item>()
        val keep = ArrayList<ByteArray>()
        if (!magicAt(all, 0)) {
            // formato della 0.3.1 (senza marcatore): lettura in sequenza
            val d = DataInputStream(all.inputStream())
            while (true) {
                val n = runCatching { d.readInt() }.getOrNull() ?: break
                if (n !in 29..MAX_RECORD) break
                val rec = ByteArray(n)
                if (runCatching { d.readFully(rec) }.isFailure) break
                val item = decrypt(rec, 0, n)
                if (item != null) out += item else keep += rawRecord(rec, 0, n)
            }
        } else {
            var i = 0
            while (i < all.size) {
                if (!magicAt(all, i)) { i++; continue }
                val n = if (i + 8 <= all.size) java.nio.ByteBuffer.wrap(all, i + 4, 4).int else -1
                val whole = n in 29..MAX_RECORD && i + 8 + n <= all.size
                val item = if (whole) decrypt(all, i + 8, n) else null
                if (item != null) { out += item; i += 8 + n; continue }
                // non si legge ora (es. Keystore momentaneamente non disponibile): si conserva cifrato.
                // Si riprende a cercare dal byte dopo, nel caso la lunghezza fosse rovinata.
                if (whole) rawRecord(all, i + 8, n).let { r -> if (keep.none { it.contentEquals(r) }) keep += r }
                i++
            }
        }
        all.fill(0)
        return Taken(out, keep)
    }

    /**
     * Sostituisce la coda con [rest] (i messaggi non ancora entrati nell'archivio). Si scrive un
     * file nuovo e lo si rinomina: un'interruzione lascia la coda vecchia intera, mai una a metà.
     */
    @Synchronized
    fun replace(ctx: Context, rest: List<Item>, unreadable: List<ByteArray> = emptyList()) {
        val f = file(ctx)
        if (rest.isEmpty() && unreadable.isEmpty()) { f.delete(); return }
        val tmp = File(f.path + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                // prima i record illeggibili, ricopiati così come sono (si riproveranno la prossima volta)
                unreadable.forEach { out.write(it) }
                rest.forEach { out.write(encode(it)) }
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(f)) throw java.io.IOException("rinomina non riuscita")
        } catch (e: Exception) {
            // la coda vecchia resta: al massimo qualche doppione, nessun messaggio perso
            Log.e(TAG, "coda di emergenza non riscritta", e)
            tmp.delete()
        }
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }
}
