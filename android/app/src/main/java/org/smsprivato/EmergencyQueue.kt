package org.smsprivato

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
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

    /** Salva un SMS in coda. Restituisce false se non è stato possibile neanche questo. */
    @Synchronized
    fun add(ctx: Context, item: Item): Boolean = try {
        val plain = ByteArrayOutputStream().also { b ->
            DataOutputStream(b).apply {
                writeUTF(item.address); writeLong(item.date); writeInt(item.subId); writeBoolean(item.spam)
                val body = item.body.toByteArray(Charsets.UTF_8)
                writeInt(body.size); write(body)
            }
        }.toByteArray()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val rec = c.iv + c.doFinal(plain)
        plain.fill(0)
        FileOutputStream(file(ctx), true).use { out ->
            DataOutputStream(out).apply { writeInt(rec.size); write(rec); flush() }
            out.fd.sync()
        }
        true
    } catch (e: Exception) {
        Log.e(TAG, "coda di emergenza non scritta", e)
        false
    }

    fun isEmpty(ctx: Context) = !file(ctx).exists()

    /**
     * Legge e cancella la coda. Un record illeggibile (file troncato da uno spegnimento) si salta.
     * Da chiamare solo quando l'archivio è aperto e i messaggi si possono salvare subito.
     */
    @Synchronized
    fun take(ctx: Context): List<Item> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        val out = ArrayList<Item>()
        try {
            DataInputStream(f.inputStream().buffered()).use { inp ->
                while (true) {
                    val n = try { inp.readInt() } catch (e: EOFException) { break }
                    if (n !in 29..MAX_RECORD) break
                    val rec = ByteArray(n)
                    try { inp.readFully(rec) } catch (e: EOFException) { break }
                    val item = runCatching {
                        val c = Cipher.getInstance("AES/GCM/NoPadding")
                        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, rec, 0, 12))
                        val plain = c.doFinal(rec, 12, rec.size - 12)
                        val d = DataInputStream(plain.inputStream())
                        val address = d.readUTF(); val date = d.readLong(); val subId = d.readInt(); val spam = d.readBoolean()
                        val body = ByteArray(d.readInt()).also { d.readFully(it) }
                        Item(address, String(body, Charsets.UTF_8), date, subId, spam).also { plain.fill(0); body.fill(0) }
                    }.onFailure { Log.e(TAG, "record della coda di emergenza illeggibile", it) }.getOrNull()
                    if (item != null) out += item
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "coda di emergenza non letta", e)
        }
        return out
    }

    /** Da chiamare dopo aver salvato nell'archivio tutto ciò che [take] ha restituito. */
    @Synchronized
    fun clear(ctx: Context) {
        file(ctx).delete()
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
