package org.smsprivato

import android.app.AlertDialog
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout

/** Risposte rapide: testi pronti da inserire nella chat (menu +) o da toccare nella notifica. */
object QuickReplies {

    /** Elenco delle risposte; [pick] riceve quella scelta. L'ultima voce permette di modificarle. */
    fun choose(a: BaseActivity, pick: (String) -> Unit) {
        val list = Prefs(a).quickReplyList
        val entries = list.map { r -> MenuEntry(R.drawable.ic_quickreply, r) { pick(r) } } +
            MenuEntry(R.drawable.ic_edit, tr("Modifica le risposte rapide")) { edit(a) { choose(a, pick) } }
        a.iconMenu(tr("Risposte rapide"), entries)
    }

    /** Modifica: una risposta per riga. */
    fun edit(a: BaseActivity, done: (() -> Unit)? = null) {
        val prefs = Prefs(a)
        val field = EditText(a).apply {
            setText(prefs.quickReplies)
            setTextColor(a.pal.text)
            textSize = 16f
            minLines = 5
            maxLines = 12
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = if (prefs.incognitoKeyboard) EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING else 0
            background = roundRect(a.pal.surfaceVariant, a.dpf(12f))
            setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12))
        }
        var dialog: AlertDialog? = null
        val actions = a.dialogActions(tr("Salva"), R.drawable.ic_check, { dialog?.dismiss() }) {
            prefs.quickReplies = field.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            dialog?.dismiss()
            done?.invoke()
        }
        val content = a.vbox(
            a.text(tr("Risposte rapide"), 22f, a.pal.text),
            a.text(tr("Una per riga. Le prime 5 compaiono anche nella risposta dalla notifica."), 14f, a.pal.textSecondary),
            field,
            actions,
        ).apply {
            setPadding(a.dp(24), a.dp(24), a.dp(24), a.dp(16))
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).topMargin = a.dp(6)
            (field.layoutParams as LinearLayout.LayoutParams).topMargin = a.dp(16)
        }
        dialog = AlertDialog.Builder(a).setView(content).showSafe()
    }
}
