package org.smsprivato

import android.content.Context
import android.util.Log

/**
 * Traduzioni dell'interfaccia. Il testo italiano nel codice è la chiave; le altre
 * lingue stanno in assets/i18n/<lingua>.txt (righe "id<TAB>testo") e si collegano
 * alle chiavi di assets/i18n/it.txt tramite l'id. Si carica una sola lingua, una volta.
 * Testo mancante: resta l'italiano. Portoghese, russo, cinese e giapponese sono sperimentali.
 */
object I18n {
    /** Lingue disponibili: codice e nome nella lingua stessa. */
    val LANGS = listOf(
        "it" to "Italiano", "en" to "English", "de" to "Deutsch", "fr" to "Français", "es" to "Español",
        "pt" to "Português", "ru" to "Русский", "zh" to "中文", "ja" to "日本語",
    )

    @Volatile private var table: Map<String, String> = emptyMap()
    @Volatile var lang = ""
        private set

    /** Lingua scelta nelle impostazioni, altrimenti quella del telefono (inglese se non disponibile). */
    fun wanted(ctx: Context): String {
        val chosen = Prefs(ctx).language
        if (chosen.isNotEmpty()) return chosen
        val sys = ctx.resources.configuration.locales[0]?.language ?: "it"
        return if (LANGS.any { it.first == sys }) sys else "en"
    }

    /** Carica la lingua giusta se è cambiata (impostazioni o lingua di sistema). */
    @Synchronized
    fun ensure(ctx: Context) {
        val want = wanted(ctx)
        if (want == lang) return
        table = if (want == "it") emptyMap() else runCatching { load(ctx.applicationContext, want) }
            .onFailure { Log.w("SmsPrivato", "traduzione non caricata: $want", it) }.getOrDefault(emptyMap())
        lang = want
    }

    /** Lingue ancora da confermare da chi le parla: mostrano l'avviso "sperimentale". */
    private val EXPERIMENTAL = setOf("pt", "ru", "zh", "ja")

    val experimental get() = lang in EXPERIMENTAL

    fun t(s: String): String = table[s] ?: s

    private fun load(ctx: Context, code: String): Map<String, String> {
        val keys = read(ctx, "it")
        val values = read(ctx, code)
        val out = HashMap<String, String>(keys.size * 2)
        for ((id, it) in keys) values[id]?.let { v -> if (v.isNotEmpty()) out[it] = v }
        return out
    }

    private fun read(ctx: Context, code: String): Map<String, String> {
        val out = HashMap<String, String>(1024)
        ctx.assets.open("i18n/$code.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                val tab = line.indexOf('\t')
                if (tab > 0 && !line.startsWith("#")) out[line.substring(0, tab)] = unescape(line.substring(tab + 1))
            }
        }
        return out
    }

    private fun unescape(s: String): String {
        if ('\\' !in s) return s
        val b = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> b.append('\n'); 't' -> b.append('\t'); else -> b.append(s[i + 1])
                }
                i += 2
            } else { b.append(c); i++ }
        }
        return b.toString()
    }
}

/** Testo tradotto. */
fun tr(s: String): String = I18n.t(s)

/** Testo tradotto con valori: {0}, {1}… nel testo vengono sostituiti nell'ordine. */
fun tr(s: String, vararg args: Any?): String {
    var out = I18n.t(s)
    args.forEachIndexed { i, a -> out = out.replace("{$i}", a.toString()) }
    return out
}

/** Segna un testo da tradurre più tardi con tr() (per valori costanti come le voci di un enum). */
fun trKey(s: String): String = s
