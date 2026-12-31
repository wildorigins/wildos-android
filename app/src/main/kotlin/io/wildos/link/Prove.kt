package io.wildos.link

import android.app.Activity
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.widget.Toast
import io.wildos.link.proto.Proof

/** Asks for the fingerprint, or the screen lock on a phone without a sensor. */
object Prove {
    private class Proven : Proof

    fun byFinger() = Link.context.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) &&
        Link.context.getSystemService(BiometricManager::class.java).canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS

    /** [proven] runs only when it was given. The returned signal takes the prompt away again. */
    fun ask(activity: Activity, title: String, text: String, proven: (Proof) -> Unit): CancellationSignal {
        val signal = CancellationSignal()
        BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setSubtitle(text)
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
            .authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (!signal.isCanceled) proven(Proven())
                }

                override fun onAuthenticationError(code: Int, said: CharSequence) {
                    if (code == BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL) Toast.makeText(activity, R.string.approve_needs_lock, Toast.LENGTH_LONG).show()
                }
            })
        return signal
    }
}
