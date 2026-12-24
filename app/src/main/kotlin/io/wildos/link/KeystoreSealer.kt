package io.wildos.link

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.wildos.link.proto.Sealer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts the link's keys with one the Android Keystore holds and never
 * gives out, so the files are no use copied off the phone.
 */
class KeystoreSealer : Sealer {
    private fun key(): SecretKey {
        val keys = KeyStore.getInstance(STORE).apply { load(null) }
        (keys.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray =
        Cipher.getInstance(CIPHER).run {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, IV))
            doFinal(sealed, IV, sealed.size - IV)
        }

    private companion object {
        const val STORE = "AndroidKeyStore"
        const val ALIAS = "link"
        const val CIPHER = "AES/GCM/NoPadding"
        const val IV = 12
    }
}
