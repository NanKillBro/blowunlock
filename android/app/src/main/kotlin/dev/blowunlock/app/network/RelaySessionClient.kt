package dev.blowunlock.app.network

import android.os.Build
import dev.blowunlock.protocol.ClaimPairingRequest
import dev.blowunlock.protocol.ClaimPairingResponse
import dev.blowunlock.protocol.FramedPacket
import dev.blowunlock.protocol.PacketCryptError
import dev.blowunlock.protocol.PacketFraming
import dev.blowunlock.protocol.PacketPairInit
import dev.blowunlock.protocol.PacketPairResponse
import dev.blowunlock.protocol.PacketUnlockRequest
import dev.blowunlock.protocol.PacketUnlockRequestData
import dev.blowunlock.protocol.PacketUnlockResponse
import dev.blowunlock.protocol.PacketUnlockResponseData
import dev.blowunlock.protocol.PairingQrData
import dev.blowunlock.protocol.PcbuCrypto
import dev.blowunlock.protocol.ProtocolJson
import dev.blowunlock.protocol.ProtocolVersions
import dev.blowunlock.protocol.RelayJoinMessage
import dev.blowunlock.protocol.WakeMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit

data class PairingDraft(
    val deviceId: String,
    val pcName: String,
    val pcOS: String,
    val userName: String,
    val cloudToken: String,
    val encryptionKey: String,
    val passwordKey: String
)

class ActiveUnlockSession(
    val sessionId: String,
    val deviceId: String,
    val user: String,
    val program: String,
    val unlockToken: String,
    val encryptionKey: String,
    private val ws: WebSocket
) {
    fun sendApproval(passwordKey: String) {
        val innerJson = ProtocolJson.codec.encodeToString(
            PacketUnlockResponseData(unlockToken = unlockToken, passwordKey = passwordKey)
        )
        val encBytes = PcbuCrypto.encryptPacket(innerJson.toByteArray(Charsets.UTF_8), encryptionKey)
        val respJson = ProtocolJson.codec.encodeToString(
            PacketUnlockResponse(error = "", encData = PcbuCrypto.toUpperHex(encBytes))
        )
        val frame = PacketFraming.encode(
            PacketFraming.PACKET_ID_UNLOCK_RESPONSE,
            respJson.toByteArray(Charsets.UTF_8)
        )
        ws.send(frame.toByteString())
        ws.close(1000, "done")
    }

    fun sendError(errorCode: String = "CANCEL") {
        val respJson = ProtocolJson.codec.encodeToString(
            PacketUnlockResponse(error = errorCode, encData = "")
        )
        val frame = PacketFraming.encode(
            PacketFraming.PACKET_ID_UNLOCK_RESPONSE,
            respJson.toByteArray(Charsets.UTF_8)
        )
        ws.send(frame.toByteString())
        ws.close(1000, errorCode)
    }

    fun close() {
        ws.close(1000, "closed")
    }
}

class RelaySessionClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun parsePairingInput(rawInput: String): PairingQrData {
        val trimmed = rawInput.trim()
        val jsonText = if (trimmed.startsWith("{")) {
            trimmed
        } else {
            PcbuCrypto.decodeBase32PairingCode(trimmed)
                ?: throw IllegalArgumentException("Invalid QR or Base32 pairing code")
        }
        val qr = ProtocolJson.codec.decodeFromString<PairingQrData>(jsonText)
        if (qr.method.uppercase() != "CLOUD") {
            throw IllegalArgumentException("Select 'Cloud' pairing mode in PulseUnlock desktop (got '${qr.method}')")
        }
        if (qr.serverId.length != 64 || qr.encKey.isBlank()) {
            throw IllegalArgumentException("Pairing payload missing serverId or encKey")
        }
        return qr
    }

    suspend fun performCloudPairing(
        vpsUrl: String,
        adminSecret: String,
        phoneId: String,
        qr: PairingQrData
    ): PairingDraft = withContext(Dispatchers.IO) {
        val claimBody = ProtocolJson.codec.encodeToString(
            ClaimPairingRequest(serverId = qr.serverId, phoneId = phoneId)
        )
        val claimReq = Request.Builder()
            .url("${vpsUrl.trimEnd('/')}/api/phone/pair/claim")
            .header("Authorization", "Bearer $adminSecret")
            .post(claimBody.toRequestBody(jsonMedia))
            .build()

        val claimResp = http.newCall(claimReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("VPS claim failed (HTTP ${resp.code})")
            }
            val text = resp.body?.string() ?: throw IllegalStateException("Empty VPS claim response")
            ProtocolJson.codec.decodeFromString<ClaimPairingResponse>(text)
        }

        val packetDeferred = CompletableDeferred<FramedPacket>()
        val reader = PacketFraming.StreamFrameReader()
        val wsReq = Request.Builder().url(claimResp.relayUrl).build()

        val ws = http.newWebSocket(wsReq, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val join = ProtocolJson.codec.encodeToString(
                    RelayJoinMessage(
                        sid = claimResp.sessionId,
                        token = claimResp.joinToken,
                        role = "phone"
                    )
                )
                webSocket.send(join)

                val initPacket = PacketPairInit(
                    protoVersion = ProtocolVersions.PAIRING,
                    deviceUUID = phoneId,
                    deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                    cloudToken = claimResp.cloudToken
                )
                val initJson = ProtocolJson.codec.encodeToString(initPacket)
                val enc = PcbuCrypto.encryptPacket(initJson.toByteArray(Charsets.UTF_8), qr.encKey)
                val frame = PacketFraming.encode(PacketFraming.PACKET_ID_PAIR_INIT, enc)
                webSocket.send(frame.toByteString())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                reader.feed(bytes.toByteArray())
                reader.poll()?.let { pkt ->
                    if (!packetDeferred.isCompleted) packetDeferred.complete(pkt)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!packetDeferred.isCompleted) packetDeferred.completeExceptionally(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!packetDeferred.isCompleted) {
                    packetDeferred.completeExceptionally(IllegalStateException("Relay closed ($code: $reason)"))
                }
            }
        })

        try {
            val responseFrame = withTimeout(30_000L) { packetDeferred.await() }
            if (responseFrame.packetId != PacketFraming.PACKET_ID_PAIR_RESPONSE) {
                throw IllegalStateException("Unexpected pairing packet ID: 0x${responseFrame.packetId.toString(16)}")
            }
            val dec = PcbuCrypto.decryptPacket(responseFrame.data, qr.encKey)
            if (dec.error != PacketCryptError.NONE) {
                throw IllegalStateException("Failed decrypting PC pairing response (${dec.error})")
            }
            val pairResp = ProtocolJson.codec.decodeFromString<PacketPairResponse>(
                dec.payload.toString(Charsets.UTF_8)
            )
            if (pairResp.errMsg.isNotBlank()) {
                throw IllegalStateException("PC rejected pairing: ${pairResp.errMsg}")
            }
            val d = pairResp.data
            if (d.deviceId.isBlank() || d.passwordKey.isBlank()) {
                throw IllegalStateException("PC pairing response missing deviceId or passwordKey")
            }
            PairingDraft(
                deviceId = d.deviceId,
                pcName = d.deviceName.ifBlank { "PC" },
                pcOS = d.deviceOS.ifBlank { "Unknown" },
                userName = d.userName,
                cloudToken = claimResp.cloudToken,
                encryptionKey = qr.encKey,
                passwordKey = d.passwordKey
            )
        } finally {
            ws.close(1000, "pairing complete")
        }
    }

    suspend fun openUnlockSession(
        wake: WakeMessage,
        resolveEncryptionKey: (deviceId: String) -> String?
    ): ActiveUnlockSession = withContext(Dispatchers.IO) {
        val packetDeferred = CompletableDeferred<FramedPacket>()
        val reader = PacketFraming.StreamFrameReader()
        val wsReq = Request.Builder().url(wake.relayUrl).build()

        val ws = http.newWebSocket(wsReq, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val join = ProtocolJson.codec.encodeToString(
                    RelayJoinMessage(
                        sid = wake.sessionId,
                        token = wake.joinToken,
                        role = "phone"
                    )
                )
                webSocket.send(join)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                reader.feed(bytes.toByteArray())
                reader.poll()?.let { pkt ->
                    if (!packetDeferred.isCompleted) packetDeferred.complete(pkt)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!packetDeferred.isCompleted) packetDeferred.completeExceptionally(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!packetDeferred.isCompleted) {
                    packetDeferred.completeExceptionally(IllegalStateException("Relay closed ($code: $reason)"))
                }
            }
        })

        try {
            val frame = withTimeout(15_000L) { packetDeferred.await() }
            if (frame.packetId != PacketFraming.PACKET_ID_UNLOCK_REQUEST) {
                ws.close(1000, "bad packet")
                throw IllegalStateException("Unexpected packet ID 0x${frame.packetId.toString(16)}")
            }
            val outer = ProtocolJson.codec.decodeFromString<PacketUnlockRequest>(
                frame.data.toString(Charsets.UTF_8)
            )
            if (outer.protoVersion != ProtocolVersions.UNLOCK) {
                sendQuickError(ws, "PROTOCOL_ERROR")
                throw IllegalStateException("Unsupported unlock protocol ${outer.protoVersion}")
            }
            val encKey = resolveEncryptionKey(outer.deviceId)
            if (encKey == null) {
                sendQuickError(ws, "NOT_PAIRED")
                throw IllegalStateException("Unknown deviceId")
            }
            val rawEnc = PcbuCrypto.fromHex(outer.encData)
            if (rawEnc == null) {
                sendQuickError(ws, "DATA_ERROR")
                throw IllegalStateException("Invalid hex encData")
            }
            val dec = PcbuCrypto.decryptPacket(rawEnc, encKey)
            if (dec.error != PacketCryptError.NONE) {
                val err = if (dec.error == PacketCryptError.INVALID_TIMESTAMP) "TIME_ERROR" else "DATA_ERROR"
                sendQuickError(ws, err)
                throw IllegalStateException("Unlock decrypt failed: ${dec.error}")
            }
            val inner = ProtocolJson.codec.decodeFromString<PacketUnlockRequestData>(
                dec.payload.toString(Charsets.UTF_8)
            )
            if (inner.unlockToken.isBlank()) {
                sendQuickError(ws, "DATA_ERROR")
                throw IllegalStateException("Missing unlockToken")
            }

            ActiveUnlockSession(
                sessionId = wake.sessionId,
                deviceId = outer.deviceId,
                user = inner.user,
                program = inner.program,
                unlockToken = inner.unlockToken,
                encryptionKey = encKey,
                ws = ws
            )
        } catch (e: Exception) {
            ws.close(1000, "abort")
            throw e
        }
    }

    suspend fun revokeCloudToken(vpsUrl: String, adminSecret: String, cloudToken: String) {
        withContext(Dispatchers.IO) {
            if (vpsUrl.isBlank() || adminSecret.isBlank() || cloudToken.isBlank()) return@withContext
            val body = """{"token":"$cloudToken"}"""
            val req = Request.Builder()
                .url("${vpsUrl.trimEnd('/')}/api/phone/tokens/revoke")
                .header("Authorization", "Bearer $adminSecret")
                .post(body.toRequestBody(jsonMedia))
                .build()
            try {
                http.newCall(req).execute().close()
            } catch (_: Exception) {
            }
        }
    }

    private fun sendQuickError(ws: WebSocket, code: String) {
        val respJson = ProtocolJson.codec.encodeToString(PacketUnlockResponse(error = code, encData = ""))
        val frame = PacketFraming.encode(
            PacketFraming.PACKET_ID_UNLOCK_RESPONSE,
            respJson.toByteArray(Charsets.UTF_8)
        )
        ws.send(frame.toByteString())
        ws.close(1000, code)
    }
}
