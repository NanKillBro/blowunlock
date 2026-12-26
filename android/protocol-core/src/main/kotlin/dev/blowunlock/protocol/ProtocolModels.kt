package dev.blowunlock.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object ProtocolVersions {
    const val PAIRING = "4.0.0"
    const val UNLOCK = "3.0.0"
    const val RELAY = "1.0.0"
}

object ProtocolJson {
    val codec = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
}

@Serializable
data class PairingQrData(
    val serverId: String = "",
    val ip: String = "",
    val port: Int = 0,
    val method: String = "",
    val encKey: String = ""
)

@Serializable
data class PacketPairInit(
    val protoVersion: String = ProtocolVersions.PAIRING,
    val deviceUUID: String,
    val deviceName: String,
    val ipAddress: String = "",
    val tcpPort: Int = 0,
    val udpPort: Int = 0,
    val udpManualPort: Int = 0,
    val cloudToken: String = ""
)

@Serializable
data class PacketPairResponseData(
    val pairingMethod: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val deviceOS: String = "",
    val unlockServerPort: Int = 0,
    val macAddresses: List<String> = emptyList(),
    val userName: String = "",
    val passwordKey: String = ""
)

@Serializable
data class PacketPairResponse(
    val errMsg: String = "",
    val data: PacketPairResponseData = PacketPairResponseData()
)

@Serializable
data class PacketUnlockRequest(
    val protoVersion: String = "",
    val deviceId: String = "",
    val encData: String = ""
)

@Serializable
data class PacketUnlockRequestData(
    val user: String = "",
    val program: String = "",
    val unlockToken: String = ""
)

@Serializable
data class PacketUnlockResponse(
    val error: String = "",
    val encData: String = ""
)

@Serializable
data class PacketUnlockResponseData(
    val unlockToken: String,
    val passwordKey: String
)

@Serializable
data class RelayJoinMessage(
    val sid: String,
    val token: String,
    val role: String,
    val version: String = ProtocolVersions.RELAY
)

@Serializable
data class WakeMessage(
    val type: String = "",
    val sessionId: String = "",
    val relayUrl: String = "",
    val joinToken: String = "",
    val direct: Boolean = false
)

@Serializable
data class PhoneWsInboundMessage(
    val type: String = "",
    val sessionId: String = "",
    val relayUrl: String = "",
    val joinToken: String = "",
    val direct: Boolean = false,
    val dataB64: String = "",
    val code: Int = 0,
    val reason: String = ""
)

@Serializable
data class PhoneWsAckMessage(
    val type: String = "unlock_ack",
    val sessionId: String,
    val joinToken: String
)

@Serializable
data class PhoneWsRelayFrameMessage(
    val type: String = "relay_frame",
    val sessionId: String,
    val dataB64: String
)

@Serializable
data class PhoneWsRelayCloseMessage(
    val type: String = "relay_close",
    val sessionId: String,
    val code: Int = 1000,
    val reason: String = ""
)

@Serializable
data class ClaimPairingRequest(
    val serverId: String,
    val phoneId: String
)

@Serializable
data class ClaimPairingResponse(
    val result: String = "",
    val sessionId: String = "",
    val relayUrl: String = "",
    val joinToken: String = "",
    val cloudToken: String = ""
)
