package org.smsprivato

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Backup cifrato `.spbk`: messaggi, impostazioni e numeri bloccati in un file protetto da password.
 * Chiave: PBKDF2-HMAC-SHA256 (600.000 iterazioni, sale casuale) → AES-256-GCM; l'intestazione è
 * autenticata. Serve anche per passare a un nuovo telefono, senza cloud e senza permessi di archiviazione.
 *
 * ```
 * "SPBK" | versione (1) | iterazioni (4) | sale (16) | nonce (12) | testo cifrato + tag
 * ```
 */
object Backup {
    private val MAGIC = "SPBK".toByteArray()
    private const val VERSION: Byte = 1
    private const val ITERATIONS = 600_000
    private const val HEADER = 4 + 1 + 4 + 16 + 12
    /** Impostazioni che restano solo su questo telefono (PIN, stato interno). */
    private val LOCAL_KEYS = setOf("lock_pin", "lock_mode", "import_offered", "country_auto", "send_sub")

    class Content(val messages: ByteArray, val prefs: JSONObject, val blocked: List<String>) {
        val messageCount: Int get() = if (messages.size >= 4) java.nio.ByteBuffer.wrap(messages).order(java.nio.ByteOrder.LITTLE_ENDIAN).int else 0
    }

    class WrongPassword : IOException("password errata o file danneggiato")

    private fun key(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(raw, "AES").also { raw.fill(0) }
        } finally {
            spec.clearPassword()
        }
    }

    /** Da chiamare fuori dal thread principale. Restituisce quanti messaggi ha salvato. */
    fun export(ctx: Context, uri: Uri, password: CharArray): Int {
        var messages: ByteArray? = null
        MsgStore.submit(ctx) { messages = NativeCore.storeExport() }
        val msgs = messages ?: throw IOException(MsgStore.lastError ?: "archivio non disponibile")
        val count = Content(msgs, JSONObject(), emptyList()).messageCount
        val prefs = JSONObject()
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).all.forEach { (k, v) ->
            if (k !in LOCAL_KEYS && v != null) prefs.put(k, JSONArray().put(v.javaClass.simpleName).put(v))
        }
        val blocked = JSONArray(Blocked.list(ctx).map { it.number })
        val plain = ByteArrayOutputStream(msgs.size + 4096).also { bo ->
            DataOutputStream(bo).use { d ->
                fun blob(b: ByteArray) { d.writeInt(b.size); d.write(b) }
                blob(msgs)
                blob(prefs.toString().toByteArray())
                blob(blocked.toString().toByteArray())
            }
        }.toByteArray()
        msgs.fill(0)
        val rnd = SecureRandom()
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val nonce = ByteArray(12).also { rnd.nextBytes(it) }
        val header = ByteArrayOutputStream(HEADER).also { bo ->
            DataOutputStream(bo).apply { write(MAGIC); writeByte(VERSION.toInt()); writeInt(ITERATIONS); write(salt); write(nonce) }
        }.toByteArray()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(password, salt, ITERATIONS), GCMParameterSpec(128, nonce))
        c.updateAAD(header)
        val ct = c.doFinal(plain)
        plain.fill(0)
        (ctx.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("file non scrivibile")).use { out ->
            out.write(header); out.write(ct)
        }
        return count
    }

    /** Legge e decifra un backup senza modificare nulla (per mostrarne il contenuto). */
    fun read(ctx: Context, uri: Uri, password: CharArray): Content {
        val all = (ctx.contentResolver.openInputStream(uri) ?: throw IOException("file non leggibile")).use { it.readBytes() }
        if (all.size < HEADER + 16 || !all.copyOfRange(0, 4).contentEquals(MAGIC)) throw IOException("file non riconosciuto")
        val d = DataInputStream(all.inputStream(4, HEADER - 4))
        if (d.readByte() != VERSION) throw IOException("versione del backup non supportata")
        val iterations = d.readInt()
        if (iterations !in 100_000..10_000_000) throw IOException("file non riconosciuto")
        val salt = ByteArray(16).also { d.readFully(it) }
        val nonce = ByteArray(12).also { d.readFully(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(password, salt, iterations), GCMParameterSpec(128, nonce))
        c.updateAAD(all, 0, HEADER)
        val plain = try { c.doFinal(all, HEADER, all.size - HEADER) } catch (e: AEADBadTagException) { throw WrongPassword() }
        val p = DataInputStream(plain.inputStream())
        fun blob(): ByteArray {
            val n = p.readInt()
            if (n < 0 || n > plain.size) throw IOException("file danneggiato")
            return ByteArray(n).also { p.readFully(it) }
        }
        val messages = blob()
        val prefs = JSONObject(String(blob()))
        val blockedArr = JSONArray(String(blob()))
        plain.fill(0)
        return Content(messages, prefs, (0 until blockedArr.length()).map { blockedArr.getString(it) })
    }

    /** Applica un backup letto: unisce i messaggi (senza doppioni) e, a scelta, impostazioni e bloccati. */
    fun apply(ctx: Context, content: Content, withPrefs: Boolean): Int {
        var added = -1
        MsgStore.submit(ctx) { added = NativeCore.storeImport(content.messages) }
        content.messages.fill(0)
        if (withPrefs) {
            val e = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            content.prefs.keys().forEach { k ->
                if (k in LOCAL_KEYS) return@forEach
                val arr = content.prefs.optJSONArray(k) ?: return@forEach
                when (arr.optString(0)) {
                    "Boolean" -> e.putBoolean(k, arr.getBoolean(1))
                    "Integer" -> e.putInt(k, arr.getInt(1))
                    "Long" -> e.putLong(k, arr.getLong(1))
                    "Float" -> e.putFloat(k, arr.getDouble(1).toFloat())
                    "String" -> e.putString(k, arr.getString(1))
                }
            }
            e.apply()
            val have = Blocked.list(ctx).map { it.number }
            content.blocked.filter { b -> have.none { NativeCore.sameNumber(it, b) } }.forEach { Blocked.add(ctx, it) }
        }
        return added
    }
}
