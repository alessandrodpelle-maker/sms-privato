package org.smsprivato

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Blocco facoltativo per aprire l'app (spento di default).
 * Le notifiche dei messaggi arrivano comunque (con il testo nascosto se scelto),
 * e dalla schermata di blocco si può chiamare il 112.
 */
object AppLock {
    const val OFF = 0
    const val SYSTEM = 1 // impronta/volto o PIN/sequenza del telefono
    const val PIN = 2 // PIN dell'app
    const val SWIPE = 3 // solo scorrimento (contro le aperture accidentali)
    /** Lunghezza minima dei PIN nuovi (quelli già impostati restano validi). */
    const val MIN_PIN = 6

    @Volatile private var unlocked = false
    /** Quante volte l'app è andata in secondo piano (le chat nascoste si richiudono quando cambia). */
    @Volatile var backgroundCount = 0
        private set
    private var started = 0

    // Android può fermare (onStop) la schermata lasciata con Home anche diversi secondi dopo: se intanto un link
    // riapre l'app, le schermate "avviate" non scendono mai a zero. Per le chat nascoste conta quindi anche da
    // quanto nessuna schermata è attiva; tra una schermata e l'altra dell'app passano solo pochi istanti.
    private const val AWAY_MS = 1_500L
    private var resumedCount = 0
    @Volatile private var pausedAt = 0L

    /** Nessuna schermata dell'app è attiva da più di [AWAY_MS]. */
    fun isAway(): Boolean { val p = pausedAt; return p > 0 && SystemClock.elapsedRealtime() - p > AWAY_MS }

    /** L'utente si è appena identificato (la richiesta di sistema può aver coperto l'app per un po'). */
    fun notAway() { if (pausedAt > 0) pausedAt = SystemClock.elapsedRealtime() }
    private var backgroundSince = 0L

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                if (started++ == 0 && backgroundSince > 0) {
                    val timeout = Prefs(a).lockTimeoutSec * 1000L
                    if (SystemClock.elapsedRealtime() - backgroundSince >= timeout) unlocked = false
                    backgroundSince = 0
                }
            }
            override fun onActivityStopped(a: Activity) {
                if (--started <= 0) {
                    started = 0
                    backgroundSince = SystemClock.elapsedRealtime()
                    // rotazione o cambio di tema: la schermata si ricrea ma l'app resta in primo piano
                    if (!a.isChangingConfigurations) backgroundCount++
                }
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
            override fun onActivityResumed(a: Activity) {
                resumedCount++
                if (isAway()) backgroundCount++
                pausedAt = 0
            }
            override fun onActivityPaused(a: Activity) {
                if (--resumedCount <= 0) {
                    resumedCount = 0
                    if (!a.isChangingConfigurations) pausedAt = SystemClock.elapsedRealtime()
                }
            }
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
    }

    fun needsUnlock(ctx: Context) = !unlocked && Prefs(ctx).lockMode != OFF

    fun markUnlocked() { unlocked = true }

    // ---------- PIN (PBKDF2 con sale, mai salvato in chiaro) ----------

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded.also { spec.clearPassword() }
    }

    fun setPin(ctx: Context, pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        Prefs(ctx).lockPinHash = b64(salt) + ":" + b64(hash(pin, salt))
    }

    fun checkPin(ctx: Context, pin: String): Boolean {
        val parts = Prefs(ctx).lockPinHash.split(':')
        if (parts.size != 2) return false
        val salt = android.util.Base64.decode(parts[0], android.util.Base64.NO_WRAP)
        return MessageDigest.isEqual(hash(pin, salt), android.util.Base64.decode(parts[1], android.util.Base64.NO_WRAP))
    }

    // ---------- tentativi sbagliati (salvati: chiudere l'app non azzera l'attesa) ----------

    private fun state(ctx: Context) = ctx.getSharedPreferences("lock_state", Context.MODE_PRIVATE)

    /** Attesa dopo l'n-esimo errore: libere le prime 4, poi 30 s, 1 min, 5 min e 1 ora. */
    private fun waitAfter(fails: Int): Long = when {
        fails < 5 -> 0L
        fails == 5 -> 30_000L
        fails == 6 -> 60_000L
        fails == 7 -> 300_000L
        else -> 3_600_000L
    }

    /** Numero di avvii del telefono (per capire se c'è stato un riavvio dall'ultimo errore). */
    private fun bootCount(ctx: Context): Int =
        android.provider.Settings.Global.getInt(ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)

    /**
     * Millisecondi da attendere prima del prossimo tentativo (0 = si può provare).
     * Si misura con il tempo dall'accensione, che non si può spostare dalle Impostazioni come
     * l'orologio; dopo un riavvio l'attesa riparte (al massimo intera) dall'accensione.
     */
    fun lockoutLeft(ctx: Context): Long {
        val s = state(ctx)
        val wait = s.getLong("wait", 0L)
        if (wait <= 0) return 0L
        val now = SystemClock.elapsedRealtime()
        val at = s.getLong("at_elapsed", 0L)
        val sameBoot = s.getInt("boot", -2) == bootCount(ctx) && now >= at
        val passed = if (sameBoot) now - at else now
        return (wait - passed).coerceIn(0L, wait)
    }

    /** Registra un errore e restituisce l'attesa che ne segue. */
    private fun recordFail(ctx: Context): Long {
        val s = state(ctx)
        val fails = s.getInt("fails", 0) + 1
        val wait = waitAfter(fails)
        s.edit().putInt("fails", fails).putLong("wait", wait)
            .putLong("at_elapsed", SystemClock.elapsedRealtime()).putInt("boot", bootCount(ctx))
            .remove("until").commit()
        return wait
    }

    private fun resetFails(ctx: Context) {
        state(ctx).edit().clear().commit()
    }

    private fun waitText(ms: Long): String {
        val s = (ms + 999) / 1000
        return if (s < 60) tr("PIN errato. Attendi {0} secondi", s) else tr("PIN errato. Attendi {0} minuti", (s + 59) / 60)
    }

    private fun b64(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)

    // ---------- schermata di blocco (sovrapposta all'activity) ----------

    /** Copre il contenuto finché l'utente non sblocca. */
    fun showOverlay(a: BaseActivity) {
        val decor = a.window.decorView as ViewGroup
        if (decor.findViewWithTag<View>(TAG) != null) return
        val pal = a.pal
        val mode = Prefs(a).lockMode
        lateinit var overlay: FrameLayout
        val done = {
            markUnlocked()
            decor.removeView(overlay)
            // sotto può esserci una chat nascosta, che chiede il suo sblocco
            HiddenChats.check(a)
        }
        val title = a.text(tr("SMS Privato"), 28f, pal.text, gravity = Gravity.CENTER)
        val hint = a.text(
            when (mode) {
                PIN -> tr("Inserisci il PIN")
                SWIPE -> ""
                else -> tr("Sblocca con impronta, volto o PIN del telefono")
            }, 15f, pal.textSecondary, gravity = Gravity.CENTER,
        )
        val box = a.vbox(title, hint).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(a.dp(32), a.dp(96), a.dp(32), a.dp(32))
        }
        when (mode) {
            PIN -> {
                val input = EditText(a).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                    gravity = Gravity.CENTER
                    textSize = 24f
                    setTextColor(pal.text)
                    background = roundRect(pal.card, a.dpf(20f))
                    setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12))
                    contentDescription = "PIN"
                }
                lateinit var ok: View
                fun hold(ms: Long) {
                    if (ms <= 0) return
                    ok.isEnabled = false
                    input.isEnabled = false
                    ok.alpha = 0.5f
                    hint.text = waitText(ms)
                    ok.postDelayed({
                        val left = lockoutLeft(a)
                        if (left > 0) hold(left)
                        else { ok.isEnabled = true; input.isEnabled = true; ok.alpha = 1f; hint.text = tr("Inserisci il PIN") }
                    }, ms.coerceAtMost(30_000L))
                }
                ok = a.text(tr("Sblocca"), 16f, pal.onPrimary, medium = true, gravity = Gravity.CENTER).apply {
                    background = ripple(pal.ripple, roundRect(pal.primary, a.dpf(24f)))
                    setPadding(a.dp(24), a.dp(12), a.dp(24), a.dp(12))
                    setOnClickListener {
                        if (lockoutLeft(a) > 0) return@setOnClickListener
                        val pin = input.text.toString()
                        if (checkPin(a, pin)) {
                            resetFails(a)
                            done()
                            // PIN impostato con una versione precedente: si invita a passare a 6 cifre
                            if (pin.length < MIN_PIN) askLongerPin(a)
                        }
                        else {
                            input.setText("")
                            val wait = recordFail(a)
                            if (wait > 0) hold(wait) else Toast.makeText(a, tr("PIN errato"), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                ok.post { hold(lockoutLeft(a)) }
                box.addView(input, lp(a.dp(220), WRAP).apply { topMargin = a.dp(32); gravity = Gravity.CENTER_HORIZONTAL })
                box.addView(ok, lp(WRAP, WRAP).apply { topMargin = a.dp(20); gravity = Gravity.CENTER_HORIZONTAL })
            }
            SWIPE -> box.addView(
                SwipeAnswerView(a, onAnswer = done, onDecline = {}, horizontal = true,
                    answerHint = tr("Scorri a destra per aprire"), declineHint = "", iconRes = R.drawable.ic_message,
                    allowDecline = false, description = tr("Scorri per aprire")),
                lp(MATCH, a.dp(240)).apply { topMargin = a.dp(48) },
            )
            else -> {
                val ok = a.text(tr("Sblocca"), 16f, pal.onPrimary, medium = true, gravity = Gravity.CENTER).apply {
                    background = ripple(pal.ripple, roundRect(pal.primary, a.dpf(24f)))
                    setPadding(a.dp(24), a.dp(12), a.dp(24), a.dp(12))
                    setOnClickListener { Security.requireUnlock(a, tr("Apri SMS Privato")) { done() } }
                }
                box.addView(ok, lp(WRAP, WRAP).apply { topMargin = a.dp(32); gravity = Gravity.CENTER_HORIZONTAL })
                Security.requireUnlock(a, tr("Apri SMS Privato")) { done() }
            }
        }
        val sos = a.text(tr("Chiamata di emergenza (112)"), 15f, pal.red, medium = true, gravity = Gravity.CENTER).apply {
            setPadding(a.dp(16), a.dp(16), a.dp(16), a.dp(16))
            setOnClickListener {
                // l'app SMS non ha il permesso di chiamare: si apre il tastierino d'emergenza di sistema
                // con 112 già composto (funziona anche col telefono bloccato), altrimenti il tastierino normale
                val tel = Uri.fromParts("tel", "112", null)
                runCatching {
                    a.startActivity(android.content.Intent("com.android.phone.EmergencyDialer.DIAL", tel)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }.recoverCatching {
                    a.startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL, tel).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure {
                    android.widget.Toast.makeText(a, tr("Chiamata non riuscita: componi 112 dalla schermata di blocco del telefono"), android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        overlay = FrameLayout(a).apply {
            tag = TAG
            setBackgroundColor(pal.bg)
            isClickable = true // blocca i tocchi verso il contenuto sotto
            isFocusable = true
            addView(box, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
            addView(sos, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = a.dp(48) })
        }
        decor.addView(overlay, ViewGroup.LayoutParams(MATCH, MATCH))
    }

    private fun askLongerPin(a: BaseActivity) {
        android.app.AlertDialog.Builder(a)
            .setTitle(tr("PIN troppo corto"))
            .setMessage(tr("Il PIN dell'app ha meno di {0} cifre e si indovina più facilmente. Scegline uno nuovo.", MIN_PIN))
            .setPositiveButton(tr("Cambia PIN")) { _, _ ->
                a.startActivity(android.content.Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, "security"))
            }
            .setNegativeButton(tr("Più tardi"), null)
            .showSafe()
    }

    fun hideOverlay(a: Activity) {
        val decor = a.window.decorView as ViewGroup
        decor.findViewWithTag<View>(TAG)?.let { decor.removeView(it) }
    }

    private const val TAG = "app_lock_overlay"
}
