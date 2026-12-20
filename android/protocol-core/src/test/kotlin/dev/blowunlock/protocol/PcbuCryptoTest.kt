package dev.blowunlock.protocol

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.File

class PcbuCryptoTest {

    @Test
    fun `aes packet roundtrip succeeds within window`() {
        val key = "a1b2c3d4e5f6g7h8i9j0a1b2c3d4e5f6g7h8i9j0a1b2c3d4e5f6g7h8i9j0abcd"
        val now = 1_760_000_000_000L
        val payload = """{"user":"nankill","program":"sudo","unlockToken":"tok123"}""".toByteArray()

        val encrypted = PcbuCrypto.encryptPacket(payload, key, nowMs = now)
        val result = PcbuCrypto.decryptPacket(encrypted, key, nowMs = now + 5_000L)

        assertEquals(PacketCryptError.NONE, result.error)
        assertArrayEquals(payload, result.payload)
    }

    @Test
    fun `tampered ciphertext fails authentication`() {
        val key = "test-encryption-key-64-chars-long-000000000000000000000000000000"
        val now = 1_760_000_000_000L
        val encrypted = PcbuCrypto.encryptPacket("secret".toByteArray(), key, nowMs = now)
        encrypted[encrypted.lastIndex] = (encrypted[encrypted.lastIndex].toInt() xor 0xFF).toByte()

        val result = PcbuCrypto.decryptPacket(encrypted, key, nowMs = now)
        assertEquals(PacketCryptError.DECRYPT_FAILED, result.error)
    }

    @Test
    fun `expired and future timestamps are rejected`() {
        val key = "test-encryption-key-64-chars-long-000000000000000000000000000000"
        val now = 1_760_000_000_000L
        val encrypted = PcbuCrypto.encryptPacket("hello".toByteArray(), key, nowMs = now)

        val tooOld = PcbuCrypto.decryptPacket(encrypted, key, nowMs = now + PcbuCrypto.PACKET_TIMEOUT_MS + 1)
        assertEquals(PacketCryptError.INVALID_TIMESTAMP, tooOld.error)

        val tooFuture = PcbuCrypto.decryptPacket(encrypted, key, nowMs = now - PcbuCrypto.PACKET_TIMEOUT_MS - 1)
        assertEquals(PacketCryptError.INVALID_TIMESTAMP, tooFuture.error)
    }

    @Test
    fun `packet framing roundtrip and stream chunk reassembly`() {
        val body = """{"protoVersion":"3.0.0"}""".toByteArray()
        val encoded = PacketFraming.encode(PacketFraming.PACKET_ID_UNLOCK_REQUEST, body)

        // Verify exact big-endian magic bytes 0xDB065AC7AFDFA4CC
        val expectedMagic = byteArrayOf(
            0xDB.toByte(), 0x06, 0x5A, 0xC7.toByte(),
            0xAF.toByte(), 0xDF.toByte(), 0xA4.toByte(), 0xCC.toByte()
        )
        assertArrayEquals(expectedMagic, encoded.copyOfRange(0, 8))

        val reader = PacketFraming.StreamFrameReader()
        // Prepend noise bytes and feed in tiny chunks to test resync + reassembly
        reader.feed(byteArrayOf(0x00, 0x11, 0x22))
        reader.feed(encoded.copyOfRange(0, 10))
        assertNull(reader.poll())
        reader.feed(encoded.copyOfRange(10, encoded.size))

        val decoded = reader.poll()
        assertNotNull(decoded)
        assertEquals(PacketFraming.PACKET_ID_UNLOCK_REQUEST, decoded!!.packetId)
        assertArrayEquals(body, decoded.data)
    }

    @Test
    fun `base32 pairing code decodes pcbu json`() {
        val json = """{"serverId":"ABCD","port":43297,"method":"CLOUD","encKey":"XYZ"}"""
        // Standard RFC4648 base32 without padding, grouped by 5 with hyphens (matches StringUtils::ToBase32String)
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val sb = StringBuilder()
        var buffer = 0
        var bitsLeft = 0
        for (b in json.toByteArray()) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                sb.append(alphabet[(buffer shr (bitsLeft - 5)) and 0x1F])
                bitsLeft -= 5
            }
        }
        if (bitsLeft > 0) sb.append(alphabet[(buffer shl (5 - bitsLeft)) and 0x1F])
        val grouped = sb.toString().chunked(5).joinToString("-")

        val decoded = PcbuCrypto.decodeBase32PairingCode(grouped)
        assertEquals(json, decoded)
    }

    @Test
    fun `interop with external cpp vector if provided`() {
        val vectorPath = System.getenv("PCBU_CPP_VECTOR_FILE") ?: return
        val lines = File(vectorPath).readLines().filter { it.isNotBlank() }
        // Format: key|timestampMs|expectedPlaintext|cppHexCiphertext
        for (line in lines) {
            val parts = line.split("|", limit = 4)
            val key = parts[0]
            val ts = parts[1].toLong()
            val expectedPlain = parts[2]
            val hexCt = parts[3]

            val rawCt = PcbuCrypto.fromHex(hexCt)
            assertNotNull(rawCt, "Invalid hex ciphertext from C++")
            val dec = PcbuCrypto.decryptPacket(rawCt!!, key, nowMs = ts)
            assertEquals(PacketCryptError.NONE, dec.error, "Failed decrypting C++ packet")
            assertEquals(expectedPlain, dec.payload.toString(Charsets.UTF_8))
        }
    }
}
