package org.smsprivato

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Un invio a una lista: per ogni destinatario l'id del suo SMS (nella sua chat). */
class BroadcastSend(val at: Long, val text: String, val addresses: List<String>, val ids: List<Long>)

/** Lista broadcast: ognuno riceve un SMS singolo e risponde nella sua chat. */
class BroadcastList(
    val id: String,
    var name: String,
    val members: MutableList<String>,
    var pauseSec: Int,
    var e2eOnly: Boolean,
    val sends: MutableList<BroadcastSend>,
)

/** Stato di un invio, persona per persona. */
class BroadcastStatus(val address: String, val msg: Msg?) {
    val delivered get() = msg != null && msg.folder == Folder.SENT && msg.status == Status.COMPLETE
    val failed get() = msg != null && (msg.folder == Folder.FAILED || (msg.folder == Folder.SENT && msg.status == Status.FAILED))
    val sent get() = msg != null && msg.folder == Folder.SENT && !delivered && !failed
    val waiting get() = msg != null && (msg.folder == Folder.QUEUED || msg.folder == Folder.OUTBOX)
}

/**
 * Archivio delle liste: un file cifrato (AES-GCM con una chiave dell'Android Keystore), fuori dal
 * backup di sistema. I numeri non finiscono mai nelle preferenze in chiaro.
 */
object Broadcast {
    private const val FILE = "broadcast.bin"
    private const val ALIAS = "broadcast_key"
    const val MAX_MEMBERS = 50
    val PAUSES = listOf(2, 5, 10, 30)
    private var cache: MutableList<BroadcastList>? = null

    @Synchronized
    fun all(ctx: Context): List<BroadcastList> = load(ctx).toList()

    @Synchronized
    fun get(ctx: Context, id: String): BroadcastList? = load(ctx).firstOrNull { it.id == id }

    /** Modifica e salva; false se il file non si è potuto scrivere. */
    @Synchronized
    fun update(ctx: Context, change: (MutableList<BroadcastList>) -> Unit): Boolean {
        val lists = load(ctx)
        change(lists)
        return runCatching { save(ctx, lists) }.isSuccess
    }

    fun newId(): String = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun file(ctx: Context) = File(ctx.noBackupFilesDir, FILE)

    private fun load(ctx: Context): MutableList<BroadcastList> {
        cache?.let { return it }
        val f = file(ctx)
        val lists = if (!f.exists()) mutableListOf() else runCatching {
            val raw = f.readBytes()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            decode(String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8))
        }.getOrElse { mutableListOf() }
        cache = lists
        return lists
    }

    private fun save(ctx: Context, lists: List<BroadcastList>) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val data = c.iv + c.doFinal(encode(lists).toByteArray(Charsets.UTF_8))
        val f = file(ctx)
        val tmp = File(f.parentFile, "$FILE.tmp")
        java.io.FileOutputStream(tmp).use { it.write(data); it.fd.sync() }
        if (!tmp.renameTo(f)) { tmp.delete(); throw java.io.IOException("liste non salvate") }
    }

    private fun encode(lists: List<BroadcastList>): String = JSONArray().apply {
        for (l in lists) put(JSONObject().apply {
            put("id", l.id); put("name", l.name); put("pause", l.pauseSec); put("e2eOnly", l.e2eOnly)
            put("members", JSONArray(l.members))
            put("sends", JSONArray().apply {
                for (s in l.sends) put(JSONObject().apply {
                    put("at", s.at); put("text", s.text)
                    put("addresses", JSONArray(s.addresses)); put("ids", JSONArray(s.ids))
                })
            })
        })
    }.toString()

    private fun decode(json: String): MutableList<BroadcastList> {
        val arr = JSONArray(json)
        fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val sends = o.optJSONArray("sends") ?: JSONArray()
            BroadcastList(
                o.getString("id"), o.getString("name"), strings(o.getJSONArray("members")).toMutableList(),
                o.optInt("pause", 5), o.optBoolean("e2eOnly", false),
                (0 until sends.length()).map { j ->
                    val s = sends.getJSONObject(j)
                    val ids = s.getJSONArray("ids")
                    BroadcastSend(s.getLong("at"), s.getString("text"), strings(s.getJSONArray("addresses")),
                        (0 until ids.length()).map { ids.getLong(it) })
                }.toMutableList(),
            )
        }.toMutableList()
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
                .build()
        )
        return gen.generateKey()
    }

    // ---------- invio ----------

    /** Chi ha una chiave E2E con l'invio cifrato attivo. Sul thread dell'archivio. */
    fun encrypted(ctx: Context, members: List<String>): Set<String> =
        members.filter { E2e.sendEncrypted(NativeCore.threadKey(it, Country.code(ctx))) }.toSet()

    /**
     * Mette in coda un SMS per persona, a [pauseSec] secondi l'uno dall'altro a partire da [at]:
     * li manda lo stesso meccanismo dei pianificati, anche con l'app chiusa o dopo un riavvio.
     * Sul thread dell'archivio (MsgStore.run). Restituisce quanti ne ha messi in coda.
     */
    fun queue(ctx: Context, list: BroadcastList, text: String, at: Long, subId: Int): Int {
        val enc = encrypted(ctx, list.members)
        val targets = if (list.e2eOnly) list.members.filter { it in enc } else list.members.toList()
        val addresses = ArrayList<String>()
        val ids = ArrayList<Long>()
        targets.forEachIndexed { i, address ->
            val flags = if (address in enc) E2e.FLAG_OK else 0
            val id = MsgStore.insert(ctx, address, text, at + i * list.pauseSec * 1000L, Folder.QUEUED, true, subId, Status.PENDING, flags)
            if (id >= 0) { addresses += address; ids += id }
        }
        if (ids.isNotEmpty()) update(ctx) { lists ->
            lists.firstOrNull { it.id == list.id }?.sends?.add(BroadcastSend(at, text, addresses, ids))
        }
        return ids.size
    }

    /** Stato di ogni destinatario: una sola lettura per chat. Sul thread dell'archivio. */
    fun status(ctx: Context, send: BroadcastSend): List<BroadcastStatus> {
        val cc = Country.code(ctx)
        val byThread = HashMap<String, Map<Long, Msg>>()
        return send.addresses.mapIndexed { i, address ->
            val thread = NativeCore.threadKey(address, cc)
            val msgs = byThread.getOrPut(thread) { MsgStore.messages(thread).associateBy { it.id } }
            BroadcastStatus(address, msgs[send.ids[i]])
        }
    }

    /** Rimette in coda i non riusciti, sempre con la pausa tra uno e l'altro. Sul thread dell'archivio. */
    fun retryFailed(ctx: Context, list: BroadcastList, send: BroadcastSend): Int {
        val now = System.currentTimeMillis()
        var n = 0
        for (s in status(ctx, send)) {
            val m = s.msg ?: continue
            if (!s.failed) continue
            NativeCore.storeSetStatus(m.id, Folder.QUEUED, Status.PENDING)
            NativeCore.storeSetDate(m.id, now + n * list.pauseSec * 1000L)
            n++
        }
        return n
    }
}
