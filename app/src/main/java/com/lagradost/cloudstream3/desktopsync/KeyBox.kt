package com.lagradost.cloudstream3.desktopsync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.lagradost.cloudstream3.mvvm.logError
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts the keys of paired computers with one from Android's key store, which never leaves this device */
object KeyBox {
    private const val ALIAS = "desktop_sync"
    private const val STORE = "AndroidKeyStore"

    private fun key(): SecretKey {
        (KeyStore.getInstance(STORE).apply { load(null) }.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }

    private fun ByteArray.text() = Base64.encodeToString(this, Base64.NO_WRAP)
    private fun String.bytes() = Base64.decode(this, Base64.NO_WRAP)

    fun seal(secret: ByteArray): String = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.doFinal(secret)
        "store:${cipher.iv.text()}:${sealed.text()}"
    } catch (e: Exception) {
        // Some TV boxes have a broken key store. The file is still only for this app and never part of a backup.
        logError(e)
        "plain:${secret.text()}"
    }

    /** Null if the key is gone, the computer has to be paired again then */
    fun open(text: String): ByteArray? = try {
        val parts = text.split(':')
        when (parts[0]) {
            "store" -> Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, parts[1].bytes()))
                doFinal(parts[2].bytes())
            }

            "plain" -> parts[1].bytes()
            else -> null
        }
    } catch (e: Exception) {
        logError(e)
        null
    }
}
