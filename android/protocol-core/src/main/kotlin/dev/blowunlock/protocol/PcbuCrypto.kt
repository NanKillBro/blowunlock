package dev.blowunlock.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class PacketCryptError {
    NONE,
    INVALID_TIMESTAMP,
    DECRYPT_FAILED,
    SIZE_LIMIT
}

data class PacketDecryptResult(
    val error: PacketCryptError,
    val payload: ByteArray = ByteArray(0)
)

object PcbuCrypto {
    const val IV_SIZE = 16
    const val SALT_SIZE = 16
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = 16
    const val PBKDF2_ITERATIONS = 65535
    const val AES_KEY_BITS = 256
    const val CRYPT_BUFFER_SIZE = 2048
    const val PACKET_TIMEOUT_MS = 120_000L

    private val random = SecureRandom()
    private val hexChars = "0123456789ABCDEF".toCharArray()
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encryptAes(plaintext: ByteArray, password: String): ByteArray {
        require(plaintext.size + IV_SIZE + SALT_SIZE + GCM_TAG_BYTES <= CRYPT_BUFFER_SIZE) {
            "Plaintext exceeds CRYPT_BUFFER_SIZE"
        }
        val iv = ByteArray(IV_SIZE).also(random::nextBytes)
        val salt = ByteArray(SALT_SIZE).also(random::nextBytes)
        val key = deriveKey(password, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ctWithTag = cipher.doFinal(plaintext)

        val out = ByteArray(IV_SIZE + SALT_SIZE + ctWithTag.size)
        System.arraycopy(iv, 0, out, 0, IV_SIZE)
        System.arraycopy(salt, 0, out, IV_SIZE, SALT_SIZE)
        System.arraycopy(ctWithTag, 0, out, IV_SIZE + SALT_SIZE, ctWithTag.size)
        return out
    }

    fun decryptAes(ciphertext: ByteArray, password: String): ByteArray? {
        if (ciphertext.size < IV_SIZE + SALT_SIZE + GCM_TAG_BYTES) return null
        if (ciphertext.size > CRYPT_BUFFER_SIZE) return null

        val iv = ciphertext.copyOfRange(0, IV_SIZE)
        val salt = ciphertext.copyOfRange(IV_SIZE, IV_SIZE + SALT_SIZE)
        val ctWithTag = ciphertext.copyOfRange(IV_SIZE + SALT_SIZE, ciphertext.size)
        val key = deriveKey(password, salt)

        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ctWithTag)
        } catch (_: Exception) {
            null
        }
    }

    fun encryptPacket(
        payload: ByteArray,
        password: String,
        nowMs: Long = System.currentTimeMillis()
    ): ByteArray {
        require(payload.size <= CRYPT_BUFFER_SIZE) { "Payload exceeds CRYPT_BUFFER_SIZE" }
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putLong(nowMs)
        buf.put(payload)
        return encryptAes(buf.array(), password)
    }

    fun decryptPacket(
        encrypted: ByteArray,
        password: String,
        nowMs: Long = System.currentTimeMillis()
    ): PacketDecryptResult {
        if (encrypted.size > CRYPT_BUFFER_SIZE) {
            return PacketDecryptResult(PacketCryptError.SIZE_LIMIT)
        }
        val plain = decryptAes(encrypted, password)
            ?: return PacketDecryptResult(PacketCryptError.DECRYPT_FAILED)
        if (plain.size <= 8) {
            return PacketDecryptResult(PacketCryptError.DECRYPT_FAILED)
        }
        val ts = ByteBuffer.wrap(plain, 0, 8).order(ByteOrder.BIG_ENDIAN).long
        val diff = nowMs - ts
        if (diff < -PACKET_TIMEOUT_MS || diff > PACKET_TIMEOUT_MS) {
            return PacketDecryptResult(PacketCryptError.INVALID_TIMESTAMP)
        }
        return PacketDecryptResult(PacketCryptError.NONE, plain.copyOfRange(8, plain.size))
    }

    fun toUpperHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun fromHex(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun decodeBase32PairingCode(code: String): String? {
        val cleaned = code.uppercase().replace("-", "").replace(" ", "").trim()
        if (cleaned.isEmpty()) return null
        val out = mutableListOf<Byte>()
        var buffer = 0
        var bitsLeft = 0
        for (ch in cleaned) {
            val idx = BASE32_ALPHABET.indexOf(ch)
            if (idx < 0) return null
            buffer = (buffer shl 5) or idx
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, AES_KEY_BITS)
        val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val keyBytes = skf.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(keyBytes, "AES")
    }
}
