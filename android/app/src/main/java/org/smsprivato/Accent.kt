package org.smsprivato

import android.content.Context
import android.graphics.Color

/**
 * Colore d'accento scelto dall'utente: predefinito, colore di sistema (Android 12+, dallo sfondo)
 * o un colore qualsiasi. Il colore viene corretto quanto basta perché testi e pulsanti restino
 * leggibili sul tema chiaro e su quello scuro (contrasto minimo 4,5:1, come le linee guida WCAG AA).
 */
object Accent {
    const val DEFAULT = 0
    const val SYSTEM = 1

    /** Colori pronti: nome e colore base (le varianti chiaro/scuro si calcolano). */
    val PRESETS: List<Pair<String, Int>>
        get() = listOf(
            tr("Blu") to 0xFF1A73E8.toInt(),
            tr("Azzurro") to 0xFF039BE5.toInt(),
            tr("Verde acqua") to 0xFF00897B.toInt(),
            tr("Verde") to 0xFF2E7D32.toInt(),
            tr("Lime") to 0xFF7CB342.toInt(),
            tr("Ambra") to 0xFFFFB300.toInt(),
            tr("Arancione") to 0xFFF4511E.toInt(),
            tr("Rosso") to 0xFFE53935.toInt(),
            tr("Rosa") to 0xFFD81B60.toInt(),
            tr("Viola") to 0xFF8E24AA.toInt(),
        )

    val systemAvailable get() = android.os.Build.VERSION.SDK_INT >= 31

    /** Colore d'accento per il tema indicato, già corretto per la leggibilità. */
    fun primary(ctx: Context, dark: Boolean): Int {
        val choice = Prefs(ctx).accent
        val base = when {
            choice == DEFAULT -> return if (dark) 0xFF5B9BFF.toInt() else 0xFF2F6FED.toInt()
            choice == SYSTEM && systemAvailable -> runCatching {
                ctx.getColor(if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
            }.getOrElse { return primary0(dark) }
            choice == SYSTEM -> return primary0(dark)
            else -> choice or 0xFF000000.toInt()
        }
        return readable(base, dark)
    }

    private fun primary0(dark: Boolean) = if (dark) 0xFF5B9BFF.toInt() else 0xFF2F6FED.toInt()

    /** Testo sopra il colore d'accento (pulsanti pieni): bianco o quasi nero, il più leggibile. */
    fun onColor(c: Int): Int =
        if (contrast(c, Color.WHITE) >= contrast(c, 0xFF111111.toInt())) Color.WHITE else 0xFF111111.toInt()

    /**
     * Schiarisce (tema scuro) o scurisce (tema chiaro) il colore finché il contrasto con lo sfondo
     * raggiunge 4,5:1, mantenendo la stessa tinta.
     */
    fun readable(color: Int, dark: Boolean): Int {
        val bg = if (dark) Color.BLACK else 0xFFF3F3F6.toInt()
        val hsl = FloatArray(3)
        androidColorToHsl(color, hsl)
        var c = color
        var steps = 0
        while (contrast(c, bg) < 4.5 && steps < 40) {
            hsl[2] = (hsl[2] + if (dark) 0.02f else -0.02f).coerceIn(0f, 1f)
            c = hslToColor(hsl)
            steps++
        }
        return c
    }

    fun luminance(c: Int): Double {
        fun ch(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch(Color.red(c)) + 0.7152 * ch(Color.green(c)) + 0.0722 * ch(Color.blue(c))
    }

    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a); val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    fun androidColorToHsl(c: Int, out: FloatArray) {
        val r = Color.red(c) / 255f; val g = Color.green(c) / 255f; val b = Color.blue(c) / 255f
        val max = maxOf(r, g, b); val min = minOf(r, g, b)
        val l = (max + min) / 2f
        var h = 0f; var s = 0f
        if (max != min) {
            val d = max - min
            s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
            h = when (max) {
                r -> ((g - b) / d + (if (g < b) 6f else 0f))
                g -> ((b - r) / d + 2f)
                else -> ((r - g) / d + 4f)
            } * 60f
        }
        out[0] = h; out[1] = s; out[2] = l
    }

    fun hslToColor(hsl: FloatArray): Int {
        val h = hsl[0]; val s = hsl[1]; val l = hsl[2]
        val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
        val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
        val m = l - c / 2f
        val (r, g, b) = when {
            h < 60 -> Triple(c, x, 0f)
            h < 120 -> Triple(x, c, 0f)
            h < 180 -> Triple(0f, c, x)
            h < 240 -> Triple(0f, x, c)
            h < 300 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        fun ch(v: Float) = ((v + m) * 255f).toInt().coerceIn(0, 255)
        return Color.rgb(ch(r), ch(g), ch(b))
    }

    /** "#1A73E8" -> colore; null se il testo non è un colore valido. */
    fun parseHex(s: String): Int? {
        val t = s.trim().removePrefix("#")
        if (t.length != 6 || !t.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return (0xFF000000.toInt()) or t.toInt(16)
    }

    fun hex(c: Int) = "#%06X".format(c and 0xFFFFFF)
}
