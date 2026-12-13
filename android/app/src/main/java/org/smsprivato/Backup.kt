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
 * Backup cifrato `.spbk`: messaggi (con gli allegati), impostazioni, numeri bloccati, chat archiviate e
 * silenziate e, a scelta, le chiavi E2E, in un file protetto da password.
 * Chiave: PBKDF2-HMAC-SHA256 (600.000 iterazioni, sale casuale) → AES-256-GCM; l'intestazione è
 * autenticata. Serve anche per passare a un nuovo telefono, senza cloud e senza permessi di archiviazione.
 *
 * ```
 * "SPBK" | versione (1 o 2) | iterazioni (4) | sale (16) | nonce (12) | testo cifrato + tag
 * ```
 * Dentro: blocchi [u32 lunghezza][dati]: messaggi, impostazioni, bloccati; dalla versione 2 anche
 * chiavi E2E (vuoto se non incluse) e preferenze delle chat.
 */
object Backup {
    private val MAGIC = "SPBK".toByteArray()
    private const val VERSION: Byte = 2
    private const val ITERATIONS = 600_000
    private const val HEADER = 4 + 1 + 4 + 16 + 12
    /** Impostazioni che restano solo su questo telefono (PIN, stato interno). */
    private val LOCAL_KEYS = setOf("lock_pin", "lock_mode", "import_offered", "country_auto", "send_sub",
        // attive solo su questo telefono: il backup automatico ha cartella e password sue, la risposta automatica si riaccende a mano
        "auto_backup", "auto_reply", "auto_reply_until")

    /**
     * Backup decifrato. I messaggi restano dentro [plain] (da [msgOff], lunghi [msgLen]) per non copiarli
     * un'altra volta in memoria; [wipe] lo azzera.
     */
    class Content(
        private val plain: ByteArray,
        private val msgOff: Int,
        private val msgLen: Int,
        val prefs: JSONObject,
        val blocked: List<String>,
        private val keyOff: Int = 0,
        private val keyLen: Int = 0,
        val threadPrefs: JSONObject = JSONObject(),
    ) {
        val messageCount: Int get() = countIn(plain, msgOff, msgLen)
        /** Il backup contiene le chiavi di crittografia end-to-end. */
        val hasKeys: Boolean get() = keyLen > 0

        /** Passa i messaggi a Rust senza copie intermedie. */
        internal fun importMessages(): Int = NativeCore.storeImport(plain, msgOff, msgLen)
        internal fun importKeys(): Int = if (keyLen > 0) NativeCore.e2eImport(plain, keyOff, keyLen) else 0

        fun wipe() = plain.fill(0)
    }

    /** Numero di messaggi in un'esportazione di Rust (formato 1: u32 n; formati 2 e 3: u32::MAX, versione, u32 n). */
    private fun countIn(b: ByteArray, off: Int, len: Int): Int {
        if (len < 4) return 0
        val bb = java.nio.ByteBuffer.wrap(b, off, len).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val n = bb.int
        return if (n == -1 && len >= 9) { bb.get(); bb.int } else n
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
    fun export(ctx: Context, uri: Uri, password: CharArray, withKeys: Boolean): Int {
        var messages: ByteArray? = null
        var keys: ByteArray? = null
        MsgStore.submit(ctx) {
            messages = NativeCore.storeExport()
            if (withKeys) keys = NativeCore.e2eExport()
        }
        val msgs = messages ?: throw IOException(MsgStore.lastError ?: "archivio non disponibile")
        val count = countIn(msgs, 0, msgs.size)
        val prefs = JSONObject()
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).all.forEach { (k, v) ->
            if (k !in LOCAL_KEYS && v != null) prefs.put(k, JSONArray().put(v.javaClass.simpleName).put(v))
        }
        val blocked = JSONArray(Blocked.list(ctx).map { it.number })
        val threads = JSONObject()
        ctx.getSharedPreferences("threads", Context.MODE_PRIVATE).all.forEach { (k, v) ->
            when (v) {
                is Set<*> -> threads.put(k, JSONArray().put("Set").put(JSONArray(v.filterIsInstance<String>())))
                null -> {}
                else -> threads.put(k, JSONArray().put(v.javaClass.simpleName).put(v))
            }
        }
        val rnd = SecureRandom()
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val nonce = ByteArray(12).also { rnd.nextBytes(it) }
        val header = ByteArrayOutputStream(HEADER).also { bo ->
            DataOutputStream(bo).apply { write(MAGIC); writeByte(VERSION.toInt()); writeInt(ITERATIONS); write(salt); write(nonce) }
        }.toByteArray()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(password, salt, ITERATIONS), GCMParameterSpec(128, nonce))
        c.updateAAD(header)
        // cifratura a flusso verso il file: stesso formato di prima, ma senza altre copie complete in memoria
        try {
            (ctx.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("file non scrivibile")).use { out ->
                out.write(header)
                val chunk = ByteArray(64 * 1024)
                fun enc(b: ByteArray, off: Int = 0, len: Int = b.size) {
                    var p = off
                    while (p < off + len) {
                        val n = minOf(chunk.size, off + len - p)
                        c.update(b, p, n)?.let { out.write(it); it.fill(0) }
                        p += n
                    }
                }
                fun blob(b: ByteArray) {
                    val n = b.size
                    enc(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
                    enc(b)
                }
                blob(msgs)
                blob(prefs.toString().toByteArray())
                blob(blocked.toString().toByteArray())
                blob(keys ?: ByteArray(0))
                blob(threads.toString().toByteArray())
                out.write(c.doFinal())
            }
        } finally {
            msgs.fill(0)
            keys?.fill(0)
        }
        return count
    }

    /** Legge e decifra un backup senza modificare nulla (per mostrarne il contenuto). */
    fun read(ctx: Context, uri: Uri, password: CharArray): Content {
        val input = ctx.contentResolver.openInputStream(uri) ?: throw IOException("file non leggibile")
        return input.use { read(it, password) }
    }

    private fun read(input: java.io.InputStream, password: CharArray): Content {
        val head = ByteArray(HEADER)
        try { DataInputStream(input).readFully(head) } catch (e: java.io.EOFException) { throw IOException("file non riconosciuto") }
        if (!head.copyOfRange(0, 4).contentEquals(MAGIC)) throw IOException("file non riconosciuto")
        val d = DataInputStream(head.inputStream(4, HEADER - 4))
        val version = d.readByte()
        if (version < 1 || version > VERSION) throw IOException("versione del backup non supportata")
        val iterations = d.readInt()
        if (iterations !in 100_000..10_000_000) throw IOException("file non riconosciuto")
        val salt = ByteArray(16).also { d.readFully(it) }
        val nonce = ByteArray(12).also { d.readFully(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(password, salt, iterations), GCMParameterSpec(128, nonce))
        c.updateAAD(head)
        // il file arriva a pezzi (niente copia intera del file cifrato); GCM restituisce il testo in chiaro
        // solo dopo aver verificato il tag, quindi il risultato si raccoglie in un unico buffer
        val plain = try {
            val buf = ByteArray(64 * 1024)
            val acc = ByteArrayOutputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                c.update(buf, 0, n)?.let { acc.write(it); it.fill(0) }
            }
            val last = c.doFinal()
            if (acc.size() == 0) last else { acc.write(last); last.fill(0); acc.toByteArray() }
        } catch (e: AEADBadTagException) { throw WrongPassword() }
        var pos = 0
        fun blob(): Pair<Int, Int> {
            if (pos + 4 > plain.size) throw IOException("file danneggiato")
            val n = ((plain[pos].toInt() and 0xFF) shl 24) or ((plain[pos + 1].toInt() and 0xFF) shl 16) or
                ((plain[pos + 2].toInt() and 0xFF) shl 8) or (plain[pos + 3].toInt() and 0xFF)
            pos += 4
            if (n < 0 || n > plain.size - pos) throw IOException("file danneggiato")
            return (pos to n).also { pos += n }
        }
        try {
            val (mo, ml) = blob()
            val (po, pl) = blob()
            val (bo, bl) = blob()
            val prefs = JSONObject(String(plain, po, pl))
            val blockedArr = JSONArray(String(plain, bo, bl))
            val blocked = (0 until blockedArr.length()).map { blockedArr.getString(it) }
            if (version < 2) return Content(plain, mo, ml, prefs, blocked)
            val (ko, kl) = blob()
            val (to, tl) = blob()
            return Content(plain, mo, ml, prefs, blocked, ko, kl, JSONObject(String(plain, to, tl)))
        } catch (e: Exception) {
            plain.fill(0)
            throw if (e is IOException) e else IOException("file danneggiato")
        }
    }

    /** Applica un backup letto: unisce i messaggi (senza doppioni) e, a scelta, impostazioni e bloccati. */
    fun apply(ctx: Context, content: Content, withPrefs: Boolean, withKeys: Boolean): Int {
        var added = -1
        MsgStore.submit(ctx) {
            added = content.importMessages()
            if (withKeys) content.importKeys()
        }
        content.wipe()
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
            // chat archiviate e silenziate: si uniscono a quelle già presenti
            val tp = ctx.getSharedPreferences("threads", Context.MODE_PRIVATE)
            val te = tp.edit()
            content.threadPrefs.keys().forEach { k ->
                val arr = content.threadPrefs.optJSONArray(k) ?: return@forEach
                when (arr.optString(0)) {
                    "Set" -> {
                        val list = arr.optJSONArray(1) ?: return@forEach
                        te.putStringSet(k, tp.getStringSet(k, emptySet()).orEmpty() + (0 until list.length()).map { list.getString(it) })
                    }
                    "Boolean" -> te.putBoolean(k, arr.getBoolean(1))
                    "Long" -> te.putLong(k, arr.getLong(1))
                    "Integer" -> te.putInt(k, arr.getInt(1))
                    "String" -> te.putString(k, arr.getString(1))
                }
            }
            te.apply()
            val have = Blocked.list(ctx).map { it.number }
            content.blocked.filter { b -> have.none { NativeCore.sameNumber(it, b) } }.forEach { Blocked.add(ctx, it) }
        }
        return added
    }
}
