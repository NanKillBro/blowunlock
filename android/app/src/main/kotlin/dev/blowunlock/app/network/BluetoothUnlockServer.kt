package dev.blowunlock.app.network

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.service.UnlockPromptLauncher
import dev.blowunlock.protocol.FramedPacket
import dev.blowunlock.protocol.PacketCryptError
import dev.blowunlock.protocol.PacketFraming
import dev.blowunlock.protocol.PacketUnlockRequest
import dev.blowunlock.protocol.PacketUnlockRequestData
import dev.blowunlock.protocol.PacketUnlockResponse
import dev.blowunlock.protocol.PcbuCrypto
import dev.blowunlock.protocol.ProtocolJson
import dev.blowunlock.protocol.ProtocolVersions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import java.io.IOException
import java.util.UUID

class BluetoothUnlockTransport(
    private val socket: BluetoothSocket
) : UnlockTransport {
    override val transportName: String = "Bluetooth"

    override fun sendFrame(frame: ByteArray) {
        val out = socket.outputStream
        out.write(frame)
        out.flush()
    }

    override fun close(reason: String) {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}

class BluetoothUnlockServer(
    private val context: Context,
    private val store: DeviceStore,
    private val scope: CoroutineScope,
    private val onUnlockSession: (ActiveUnlockSession) -> Unit
) {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("62182bf7-97c8-45f9-aa2c-53c5f2008bdf")
        private const val SERVICE_NAME = "PulseUnlock BT"

        private val _btStatus = MutableStateFlow("Off")
        val btStatus: StateFlow<String> = _btStatus.asStateFlow()

        fun hasConnectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }
    }

    @Volatile
    private var serverSocket: BluetoothServerSocket? = null
    private var acceptJob: Job? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (acceptJob?.isActive == true && serverSocket != null) {
            return
        }
        stop()
        if (!hasConnectPermission(context)) {
            _btStatus.value = "Bluetooth permission required"
            EventLogStore.log("BT", "Cannot start listener: BLUETOOTH_CONNECT permission missing")
            return
        }
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = btManager?.adapter
        if (adapter == null) {
            _btStatus.value = "Bluetooth unavailable"
            EventLogStore.log("BT", "Bluetooth adapter unavailable")
            return
        }
        if (!adapter.isEnabled) {
            _btStatus.value = "Waiting for Bluetooth to turn on"
            EventLogStore.log("BT", "Adapter disabled; listener paused")
            return
        }

        acceptJob = scope.launch(Dispatchers.IO) {
            try {
                // Insecure RFCOMM avoids Android 14/15 SMP-over-BR stalls with raw Linux BlueZ sockets;
                // we enforce OS bonding (BOND_BONDED) in handleClient + E2E AES-256-GCM + Strong Biometric.
                val sock = adapter.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
                serverSocket = sock
                _btStatus.value = "Listening (Bonded RFCOMM)"
                EventLogStore.log("BT", "Passive RFCOMM listener ready (bonded devices only)")

                while (isActive) {
                    val client = try {
                        sock.accept()
                    } catch (e: IOException) {
                        if (isActive) {
                            EventLogStore.log("BT", "Accept ended: ${e.message ?: "closed"}")
                        }
                        break
                    }
                    launch(Dispatchers.IO) {
                        UnlockPromptLauncher.withPartialWakeLock(context, "blowunlock:bt_wake", 15_000L) {
                            handleClient(client)
                        }
                    }
                }
            } catch (e: SecurityException) {
                _btStatus.value = "Bluetooth permission denied"
                EventLogStore.log("BT", "SecurityException starting RFCOMM: ${e.message}")
            } catch (e: Exception) {
                _btStatus.value = "Listener error"
                EventLogStore.log("BT", "RFCOMM listener error: ${e.message}")
            } finally {
                closeServerSocket()
                if (!adapter.isEnabled) {
                    _btStatus.value = "Waiting for Bluetooth to turn on"
                } else if (_btStatus.value == "Listening (Bonded RFCOMM)") {
                    _btStatus.value = "Stopped"
                }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        closeServerSocket()
        _btStatus.value = "Off"
    }

    private fun closeServerSocket() {
        val sock = serverSocket
        serverSocket = null
        try {
            sock?.close()
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun handleClient(socket: BluetoothSocket) {
        val remote = socket.remoteDevice
        if (remote == null || remote.bondState != BluetoothDevice.BOND_BONDED) {
            EventLogStore.log("BT", "Rejected unbonded Bluetooth device")
            try {
                socket.close()
            } catch (_: Exception) {
            }
            return
        }
        EventLogStore.log("BT", "Incoming RFCOMM connection from bonded device")
        try {
            val frame = withTimeout(10_000L) { readFirstFrame(socket) }
            if (frame.packetId != PacketFraming.PACKET_ID_UNLOCK_REQUEST) {
                EventLogStore.log("BT", "Unexpected packet ID 0x${frame.packetId.toString(16)}")
                socket.close()
                return
            }
            val outer = ProtocolJson.codec.decodeFromString<PacketUnlockRequest>(
                frame.data.toString(Charsets.UTF_8)
            )
            if (outer.protoVersion != ProtocolVersions.UNLOCK) {
                sendQuickError(socket, "PROTOCOL_ERROR")
                return
            }
            val pc = store.findByDeviceId(outer.deviceId)
            val encKey = pc?.let { store.decryptEncryptionKey(it) }
            if (pc == null || encKey == null) {
                EventLogStore.log("BT", "Rejected unknown deviceId")
                sendQuickError(socket, "NOT_PAIRED")
                return
            }
            val rawEnc = PcbuCrypto.fromHex(outer.encData)
            if (rawEnc == null) {
                sendQuickError(socket, "DATA_ERROR")
                return
            }
            val dec = PcbuCrypto.decryptPacket(rawEnc, encKey)
            if (dec.error != PacketCryptError.NONE) {
                val err = if (dec.error == PacketCryptError.INVALID_TIMESTAMP) "TIME_ERROR" else "DATA_ERROR"
                EventLogStore.log("BT", "Decrypt failed (${dec.error})")
                sendQuickError(socket, err)
                return
            }
            val inner = ProtocolJson.codec.decodeFromString<PacketUnlockRequestData>(
                dec.payload.toString(Charsets.UTF_8)
            )
            if (inner.unlockToken.isBlank()) {
                sendQuickError(socket, "DATA_ERROR")
                return
            }

            val session = ActiveUnlockSession(
                sessionId = "bt-${UUID.randomUUID()}",
                deviceId = outer.deviceId,
                user = inner.user,
                program = inner.program,
                unlockToken = inner.unlockToken,
                encryptionKey = encKey,
                transport = BluetoothUnlockTransport(socket)
            )
            onUnlockSession(session)
        } catch (e: Exception) {
            EventLogStore.log("BT", "Session error: ${e.message ?: e.javaClass.simpleName}")
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun readFirstFrame(socket: BluetoothSocket): FramedPacket {
        val reader = PacketFraming.StreamFrameReader()
        val input = socket.inputStream
        val buf = ByteArray(4096)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) throw IOException("EOF before unlock packet")
            reader.feed(buf.copyOf(n))
            reader.poll()?.let { return it }
        }
    }

    private fun sendQuickError(socket: BluetoothSocket, code: String) {
        try {
            val respJson = ProtocolJson.codec.encodeToString(PacketUnlockResponse(error = code, encData = ""))
            val frame = PacketFraming.encode(
                PacketFraming.PACKET_ID_UNLOCK_RESPONSE,
                respJson.toByteArray(Charsets.UTF_8)
            )
            socket.outputStream.write(frame)
            socket.outputStream.flush()
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }
}
