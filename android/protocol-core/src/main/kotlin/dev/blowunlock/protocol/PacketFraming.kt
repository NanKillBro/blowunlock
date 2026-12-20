package dev.blowunlock.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class FramedPacket(
    val packetId: Int,
    val data: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FramedPacket) return false
        return packetId == other.packetId && data.contentEquals(other.data)
    }

    override fun hashCode(): Int = 31 * packetId + data.contentHashCode()
}

object PacketFraming {
    val PACKET_MAGIC: Long = 0xDB065AC7AFDFA4CCuL.toLong()
    const val HEADER_BYTES = 12

    const val PACKET_ID_PAIR_INIT = 0x50
    const val PACKET_ID_PAIR_RESPONSE = 0x51
    const val PACKET_ID_DEVICE_ID = 0xB0
    const val PACKET_ID_UNLOCK_REQUEST = 0xB1
    const val PACKET_ID_UNLOCK_RESPONSE = 0xB2

    private val magicBytes: ByteArray = ByteBuffer.allocate(8)
        .order(ByteOrder.BIG_ENDIAN)
        .putLong(PACKET_MAGIC)
        .array()

    fun encode(packetId: Int, data: ByteArray): ByteArray {
        require(packetId in 0..0xFFFF) { "packetId out of uint16 range" }
        require(data.isNotEmpty() && data.size <= 0xFFFF) { "payload size must be 1..65535" }
        val buf = ByteBuffer.allocate(HEADER_BYTES + data.size).order(ByteOrder.BIG_ENDIAN)
        buf.putLong(PACKET_MAGIC)
        buf.putShort(packetId.toShort())
        buf.putShort(data.size.toShort())
        buf.put(data)
        return buf.array()
    }

    fun decodeSingle(bytes: ByteArray): FramedPacket? {
        val reader = StreamFrameReader()
        reader.feed(bytes)
        return reader.poll()
    }

    class StreamFrameReader {
        private var buf = ByteArray(0)

        fun feed(chunk: ByteArray) {
            if (chunk.isEmpty()) return
            buf = buf + chunk
        }

        fun poll(): FramedPacket? {
            val magicIdx = findMagic(buf)
            if (magicIdx < 0) {
                if (buf.size > 7) {
                    buf = buf.copyOfRange(buf.size - 7, buf.size)
                }
                return null
            }
            if (magicIdx > 0) {
                buf = buf.copyOfRange(magicIdx, buf.size)
            }
            if (buf.size < HEADER_BYTES) return null

            val bb = ByteBuffer.wrap(buf, 8, 4).order(ByteOrder.BIG_ENDIAN)
            val packetId = bb.short.toInt() and 0xFFFF
            val length = bb.short.toInt() and 0xFFFF
            if (length == 0) {
                buf = buf.copyOfRange(HEADER_BYTES, buf.size)
                return null
            }
            if (buf.size < HEADER_BYTES + length) return null

            val payload = buf.copyOfRange(HEADER_BYTES, HEADER_BYTES + length)
            buf = buf.copyOfRange(HEADER_BYTES + length, buf.size)
            return FramedPacket(packetId, payload)
        }

        private fun findMagic(data: ByteArray): Int {
            outer@ for (i in 0..data.size - magicBytes.size) {
                for (j in magicBytes.indices) {
                    if (data[i + j] != magicBytes[j]) continue@outer
                }
                return i
            }
            return -1
        }
    }
}
