package org.smsprivato

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.format.DateUtils
import android.text.style.StyleSpan

/**
 * Esportazione di una sola chat in testo (.txt) o PDF, per conservarla o mostrarla a qualcuno.
 * Il file NON è cifrato: lo si dice prima di salvarlo. Si salva dove sceglie l'utente (nessun permesso).
 */
object ChatExport {
    const val REQ_SAVE = 31
    private var pendingThread = ""
    private var pendingTitle = ""
    private var pendingPdf = false

    fun start(a: BaseActivity, thread: String, title: String) {
        a.iconMenu(tr("Esporta la chat"), listOf(
            MenuEntry(R.drawable.ic_description, tr("Testo (.txt)")) { confirm(a, thread, title, pdf = false) },
            MenuEntry(R.drawable.ic_file_upload, tr("PDF")) { confirm(a, thread, title, pdf = true) },
        ))
    }

    private fun confirm(a: BaseActivity, thread: String, title: String, pdf: Boolean) {
        var dialog: AlertDialog? = null
        val actions = a.dialogActions(tr("Scegli dove salvare"), R.drawable.ic_file_upload, { dialog?.dismiss() }) {
            dialog?.dismiss()
            pendingThread = thread; pendingTitle = title; pendingPdf = pdf
            val safe = title.replace(Regex("[^\\p{L}\\p{N} +._-]"), "").trim().ifEmpty { "chat" }.take(40)
            val name = "chat-$safe-" + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date()) +
                if (pdf) ".pdf" else ".txt"
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(if (pdf) "application/pdf" else "text/plain").putExtra(Intent.EXTRA_TITLE, name)
            runCatching { @Suppress("DEPRECATION") a.startActivityForResult(i, REQ_SAVE) }
                .onFailure { a.toast(tr("Nessuna app per scegliere i file")) }
        }
        val content = a.vbox(
            a.text(tr("Esporta la chat"), 22f, a.pal.text),
            a.text(tr("Il file non è cifrato: chi lo apre può leggere tutta la conversazione. Salvalo in un posto sicuro."), 15f, a.pal.textSecondary)
                .apply { setPadding(0, a.dp(12), 0, 0) },
            actions,
        ).apply { setPadding(a.dp(24), a.dp(24), a.dp(24), a.dp(16)) }
        dialog = AlertDialog.Builder(a).setView(content).showSafe()
    }

    /** Da onActivityResult dell'activity che ha avviato l'esportazione. true se era sua. */
    fun onResult(a: BaseActivity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_SAVE) return false
        val uri = data?.data
        val thread = pendingThread
        val title = pendingTitle
        val pdf = pendingPdf
        pendingThread = ""
        if (resultCode != android.app.Activity.RESULT_OK || uri == null || thread.isEmpty()) return true
        val app = a.applicationContext
        MsgStore.run(a, { MsgStore.messages(thread).filter { it.folder != Folder.DRAFT && it.folder != Folder.QUEUED } }) { msgs ->
            Thread({
                val r = runCatching { write(app, uri, title, msgs, pdf) }
                a.runOnUiThread {
                    r.onSuccess { a.toast(tr("Chat esportata: {0} messaggi", msgs.size)) }
                        .onFailure { a.toast(tr("Esportazione non riuscita: {0}", it.message)) }
                }
            }, "chat-export").start()
        }
        return true
    }

    private fun write(ctx: Context, uri: Uri, title: String, msgs: List<Msg>, pdf: Boolean) {
        val names = HashMap<String, String>()
        fun who(m: Msg): String = if (m.outgoing) tr("Tu") else names.getOrPut(m.address) { Contacts.nameFor(ctx, m.address) ?: m.address }
        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_NUMERIC_DATE
        val sb = SpannableStringBuilder()
        val head = tr("Chat con {0}", title)
        sb.append(head, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append("\n").append(tr("Esportata da SMS Privato il {0} · {1} messaggi",
            DateUtils.formatDateTime(ctx, System.currentTimeMillis(), flags), msgs.size)).append("\n\n")
        for (m in msgs) {
            val prefix = "[" + DateUtils.formatDateTime(ctx, m.date, flags) + "] " + who(m) + ":"
            sb.append(prefix, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val extra = m.attachments.filter { it.mime != Attachment.PENDING }.joinToString(" ") { "[" + (if (it.isImage) tr("Foto") else it.name.ifBlank { tr("Allegato") }) + "]" }
            val body = if (m.e2eLocked || m.e2eReplay) m.preview else m.body
            sb.append(" ").append(listOf(body, extra).filter { it.isNotBlank() }.joinToString(" ").ifEmpty { m.preview }).append("\n")
        }
        val out = ctx.contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException(tr("file non scrivibile"))
        out.use { o ->
            if (!pdf) { o.write(sb.toString().toByteArray(Charsets.UTF_8)); return }
            val doc = PdfDocument()
            try {
                // A4 in punti, margini di 40
                val pageW = 595; val pageH = 842; val margin = 40
                val width = pageW - 2 * margin
                val height = pageH - 2 * margin
                val paint = TextPaint().apply { textSize = 10f; color = Color.BLACK; isAntiAlias = true }
                val layout = StaticLayout.Builder.obtain(sb, 0, sb.length, paint, width).setLineSpacing(2f, 1f).build()
                var line = 0
                var number = 1
                while (line < layout.lineCount) {
                    val top = layout.getLineTop(line)
                    var end = line
                    while (end < layout.lineCount && layout.getLineBottom(end) - top <= height) end++
                    if (end == line) end = line + 1
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, number++).create())
                    val c = page.canvas
                    c.save()
                    c.translate(margin.toFloat(), (margin - top).toFloat())
                    c.clipRect(0, top, width, layout.getLineBottom(end - 1))
                    layout.draw(c)
                    c.restore()
                    doc.finishPage(page)
                    line = end
                }
                doc.writeTo(o)
            } finally {
                doc.close()
            }
        }
    }
}
