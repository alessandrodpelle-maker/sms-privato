package org.smsprivato

import android.app.Activity
import android.app.KeyguardManager
import android.os.CancellationSignal
import android.hardware.biometrics.BiometricPrompt

/** Conferma dell'identità (PIN, sequenza, impronta) prima di azioni sensibili. */
object Security {
    /** Restituisce il segnale per chiudere la richiesta (null se non serve). [onCancel]: l'utente ha annullato o lo sblocco non è disponibile (mai chiamato se va a buon fine). */
    fun requireUnlock(a: Activity, title: String, onCancel: (() -> Unit)? = null, onOk: () -> Unit): CancellationSignal? {
        val km = a.getSystemService(KeyguardManager::class.java)
        if (km == null || !km.isDeviceSecure) { onOk(); return null }
        val b = BiometricPrompt.Builder(a).setTitle(title)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            b.setAllowedAuthenticators(
                // solo biometria "forte" (niente riconoscimento del volto 2D), altrimenti PIN/sequenza del telefono
                android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            b.setDeviceCredentialAllowed(true)
        }
        val prompt = runCatching { b.build() }.getOrElse { onCancel?.invoke(); return null }
        val signal = CancellationSignal()
        @Suppress("DEPRECATION")
        prompt.authenticate(signal, a.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) = onOk()
            // errori definitivi: annullato, troppi tentativi, nessun metodo disponibile (i tentativi falliti non arrivano qui)
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) { onCancel?.invoke() }
        })
        return signal
    }
}
