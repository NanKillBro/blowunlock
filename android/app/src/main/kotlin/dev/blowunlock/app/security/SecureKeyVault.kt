package dev.blowunlock.app.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SealedBlob(
    val ciphertextB64: String,
    val ivB64: String
)

class SecureKeyVault {
    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSPORT_ALIAS = "blowunlock_transport_v1"
        private const val SECRET_PREFIX = "blowunlock_pwkey_"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }

    private fun keyStore(): KeyStore =
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    fun encryptTransport(plaintext: String): SealedBlob {
        val key = getOrCreateTransportKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return SealedBlob(
            ciphertextB64 = Base64.encodeToString(ct, Base64.NO_WRAP),
            ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        )
    }

    fun decryptTransport(blob: SealedBlob): String? {
        return try {
            val key = keyStore().getKey(TRANSPORT_ALIAS, null) as? SecretKey ?: return null
            val iv = Base64.decode(blob.ivB64, Base64.NO_WRAP)
            val ct = Base64.decode(blob.ciphertextB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    fun createBiometricSealCipher(deviceId: String): Cipher {
        val alias = secretAlias(deviceId)
        val key = createBiometricKey(alias)
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
        }
    }

    fun createBiometricUnsealCipher(deviceId: String, ivB64: String): Cipher {
        val alias = secretAlias(deviceId)
        val key = keyStore().getKey(alias, null) as? SecretKey
            ?: throw IllegalStateException("Biometric key missing or invalidated; please re-pair this PC")
        val iv = Base64.decode(ivB64, Base64.NO_WRAP)
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        }
    }

    fun finishBiometricSeal(cipher: Cipher, passwordKey: String): SealedBlob {
        val raw = passwordKey.toByteArray(Charsets.UTF_8)
        return try {
            val ct = cipher.doFinal(raw)
            SealedBlob(
                ciphertextB64 = Base64.encodeToString(ct, Base64.NO_WRAP),
                ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            )
        } finally {
            raw.fill(0)
        }
    }

    fun finishBiometricUnseal(cipher: Cipher, ciphertextB64: String): String {
        val ct = Base64.decode(ciphertextB64, Base64.NO_WRAP)
        val raw = cipher.doFinal(ct)
        return try {
            String(raw, Charsets.UTF_8)
        } finally {
            raw.fill(0)
        }
    }

    fun deleteBiometricKey(deviceId: String) {
        try {
            val ks = keyStore()
            val alias = secretAlias(deviceId)
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias)
            }
        } catch (_: Exception) {
        }
    }

    private fun secretAlias(deviceId: String): String =
        SECRET_PREFIX + deviceId.take(32).lowercase()

    private fun getOrCreateTransportKey(): SecretKey {
        val ks = keyStore()
        (ks.getKey(TRANSPORT_ALIAS, null) as? SecretKey)?.let { return it }

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            TRANSPORT_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private fun createBiometricKey(alias: String): SecretKey {
        val ks = keyStore()
        if (ks.containsAlias(alias)) {
            ks.deleteEntry(alias)
        }
        return try {
            generateBiometricKey(alias, strongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
        } catch (_: StrongBoxUnavailableException) {
            generateBiometricKey(alias, strongBox = false)
        } catch (_: Exception) {
            generateBiometricKey(alias, strongBox = false)
        }
    }

    private fun generateBiometricKey(alias: String, strongBox: Boolean): SecretKey {
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }
        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }

        keyGen.init(builder.build())
        return keyGen.generateKey()
    }
}
