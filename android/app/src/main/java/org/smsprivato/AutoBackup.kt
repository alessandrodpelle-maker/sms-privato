package org.smsprivato

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Backup automatico: lo stesso file cifrato del backup manuale, salvato da solo ogni giorno, settimana o
 * mese nella cartella scelta dall'utente; si tengono solo gli ultimi N file. La password serve senza
 * chiederla ogni volta: è conservata cifrata con una chiave dell'Android Keystore (mai in chiaro).
 */
object AutoBackup {
    private const val TAG = "SmsPrivato"
    private const val JOB_ID = 4242
    private const val ALIAS = "auto_backup_key"
    const val PREFIX = "sms-privato-auto-"
    private const val DAY = 86_400_000L

    private fun state(ctx: Context) = ctx.getSharedPreferences("auto_backup", Context.MODE_PRIVATE)

    fun tree(ctx: Context): String = state(ctx).getString("tree", "") ?: ""
    fun setTree(ctx: Context, v: String) { state(ctx).edit().putString("tree", v).apply() }

    fun lastOk(ctx: Context) = state(ctx).getLong("last_ok", 0L)
    fun lastError(ctx: Context) = state(ctx).getString("last_error", "") ?: ""
    fun hasPassword(ctx: Context) = !state(ctx).getString("pw", "").isNullOrEmpty()
    fun ready(ctx: Context) = tree(ctx).isNotEmpty() && hasPassword(ctx)

    /** Nome leggibile della cartella scelta. */
    fun folderName(ctx: Context): String {
        val t = tree(ctx)
        if (t.isEmpty()) return ""
        return runCatching {
            val uri = Uri.parse(t)
            DocumentsContract.getTreeDocumentId(uri).substringAfter(':').ifEmpty { DocumentsContract.getTreeDocumentId(uri) }
        }.getOrDefault("")
    }

    // ---------- password (cifrata con il Keystore) ----------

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

    fun setPassword(ctx: Context, password: CharArray) {
        val bytes = String(password).toByteArray(Charsets.UTF_8)
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val stored = c.iv + c.doFinal(bytes)
            state(ctx).edit().putString("pw", Base64.encodeToString(stored, Base64.NO_WRAP)).commit()
        } finally {
            bytes.fill(0)
        }
    }

    private fun password(ctx: Context): CharArray? {
        val raw = Base64.decode(state(ctx).getString("pw", "") ?: return null, Base64.NO_WRAP)
        if (raw.size < 13) return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        val plain = c.doFinal(raw, 12, raw.size - 12)
        return String(plain, Charsets.UTF_8).toCharArray().also { plain.fill(0) }
    }

    /** Spegne tutto e dimentica cartella e password. */
    fun forget(ctx: Context) {
        Prefs(ctx).autoBackup = false
        state(ctx).edit().clear().apply()
        schedule(ctx)
    }

    // ---------- pianificazione (JobScheduler: niente sveglie, parte quando il telefono è libero) ----------

    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java) ?: return
        if (!Prefs(ctx).autoBackup || !ready(ctx)) { js.cancel(JOB_ID); return }
        // un controllo al giorno; il backup parte solo quando è passato il tempo scelto
        val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, AutoBackupJob::class.java))
            .setPeriodic(DAY, 6 * 3_600_000L)
            .setRequiresBatteryNotLow(true)
            .setPersisted(true)
            .build()
        runCatching { js.schedule(job) }.onFailure { Log.e(TAG, "backup automatico non pianificato", it) }
    }

    fun due(ctx: Context): Boolean {
        val days = Prefs(ctx).autoBackupDays.coerceAtLeast(1)
        // un'ora di margine: il controllo giornaliero non deve slittare di un giorno intero
        return System.currentTimeMillis() - lastOk(ctx) >= days * DAY - 3_600_000L
    }

    /** Esegue il backup (fuori dal thread principale). Restituisce i messaggi salvati; eccezione se non riesce. */
    fun run(ctx: Context): Int {
        val t = tree(ctx)
        if (t.isEmpty()) throw java.io.IOException(tr("Scegli prima una cartella"))
        val tree = Uri.parse(t)
        val pw = password(ctx) ?: throw java.io.IOException(tr("Imposta prima una password"))
        try {
            val resolver = ctx.contentResolver
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val name = PREFIX + java.text.SimpleDateFormat("yyyy-MM-dd-HHmm", java.util.Locale.ROOT).format(java.util.Date()) + ".spbk"
            val file = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name)
                ?: throw java.io.IOException(tr("Cartella non scrivibile: sceglila di nuovo"))
            val n = try {
                Backup.export(ctx, file, pw, Prefs(ctx).autoBackupKeys)
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, file) }
                throw e
            }
            state(ctx).edit().putLong("last_ok", System.currentTimeMillis()).putString("last_error", "").apply()
            prune(ctx, tree)
            return n
        } catch (e: Exception) {
            state(ctx).edit().putString("last_error", e.message ?: e.javaClass.simpleName).apply()
            throw e
        } finally {
            pw.fill('\u0000')
        }
    }

    /** Tiene solo gli ultimi [Prefs.autoBackupKeep] backup automatici (gli altri file non si toccano). */
    private fun prune(ctx: Context, tree: Uri) {
        val keep = Prefs(ctx).autoBackupKeep.coerceAtLeast(1)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val found = ArrayList<Pair<String, String>>()
        runCatching {
            ctx.contentResolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (name.startsWith(PREFIX) && name.endsWith(".spbk")) found += id to name
                }
            }
        }
        // i nomi contengono data e ora: l'ordine alfabetico è quello cronologico
        found.sortedByDescending { it.second }.drop(keep).forEach { (id, _) ->
            runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, id)) }
        }
    }
}

/** Controllo giornaliero del backup automatico. Lo avvia solo il sistema (BIND_JOB_SERVICE). */
class AutoBackupJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        Thread({
            try {
                if (Prefs(app).autoBackup && AutoBackup.ready(app) && AutoBackup.due(app)) {
                    runCatching { AutoBackup.run(app) }.onFailure {
                        Log.e("SmsPrivato", "backup automatico non riuscito", it)
                        Notifier.info(app, tr("Backup automatico non riuscito"), it.message ?: "")
                    }
                }
            } finally {
                jobFinished(params, false)
            }
        }, "auto-backup").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}
