package com.nozzleitall.companion

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256-GCM under a key made in, and never leaving, the Android Keystore. Stored form: base64 of nonce then ciphertext. */
class KeystoreSealer : Sealer {
    // One at a time in this process, so that two first uses cannot each make a key and one overwrite the other.
    private fun key(): SecretKey = synchronized(LOCK) { keyLocked() }

    private fun keyLocked(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        return generator.generateKey()
    }

    override fun seal(clear: String): String {
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.doFinal(clear.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + sealed, Base64.NO_WRAP)
    }

    override fun open(sealed: String): String {
        val bytes = Base64.decode(sealed, Base64.NO_WRAP)
        require(bytes.size > NONCE) { "A saved credential is too short to be one." }
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, NONCE)) }
        return String(cipher.doFinal(bytes, NONCE, bytes.size - NONCE), Charsets.UTF_8)
    }

    private companion object { val LOCK = Any(); const val ALIAS = "saved-printer-credentials"; const val TRANSFORM = "AES/GCM/NoPadding"; const val NONCE = 12 }
}
