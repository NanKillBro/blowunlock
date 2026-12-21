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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import java.io.IOException
import java.util.UUID
import kotlin.math.min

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
    private val onStatusChanged: () -> Unit = {},
    private val onUnlockSession: (ActiveUnlockSession) -> Unit
) {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("62182bf7-97c8-45f9-aa2c-53c5f2008bdf")
        private const val SERVICE_NAME = "PulseUnlock BT"
        private const val INITIAL_RETRY_BACKOFF_MS = 2_000L
        private const val MAX_RETRY_BACKOFF_MS = 30_000L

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

        fun adapterStateName(state: Int): String = when (state) {
            BluetoothAdapter.STATE_OFF -> "OFF"
            BluetoothAdapter.STATE_TURNING_ON -> "TURNING_ON"
            BluetoothAdapter.STATE_ON -> "ON"
            BluetoothAdapter.STATE_TURNING_OFF -> "TURNING_OFF"
            BluetoothAdapter.ERROR -> "ERROR"
            else -> "UNKNOWN($state)"
        }

        private fun bondStateName(state: Int?): String = when (state) {
            BluetoothDevice.BOND_BONDED -> "BONDED"
            BluetoothDevice.BOND_BONDING -> "BONDING"
            BluetoothDevice.BOND_NONE -> "NONE"
            else -> "UNKNOWN($state)"
        }
    }

    private val stateLock = Any()

    @Volatile
    private var serverSocket: BluetoothServerSocket? = null
    private var acceptJob: Job? = null

    private fun updateStatus(status: String) {
        if (_btStatus.value != status) {
            _btStatus.value = status
            try {
                onStatusChanged()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start(reason: String = "sync") {
        synchronized(stateLock) {
            if (acceptJob?.isActive == true) {
                return
            }
            launchLocked(reason)
        }
    }

    @SuppressLint("MissingPermission")
    fun restart(reason: String) {
        synchronized(stateLock) {
            cancelLocked()
            EventLogStore.log("BT", "Restarting RFCOMM listener ($reason)")
            launchLocked(reason)
        }
    }

    fun pause(reason: String) {
        val wasRunning = synchronized(stateLock) {
            val active = acceptJob?.isActive == true || serverSocket != null
            cancelLocked()
            active
        }
        updateStatus("Waiting for Bluetooth to turn on")
        if (wasRunning) {
            EventLogStore.log("BT", "Paused RFCOMM listener ($reason)")
        }
    }

    fun stop(reason: String = "disabled") {
        val wasActive = synchronized(stateLock) {
            val active = acceptJob?.isActive == true || serverSocket != null || _btStatus.value != "Off"
            cancelLocked()
            active
        }
        updateStatus("Off")
        if (wasActive) {
            EventLogStore.log("BT", "Stopped RFCOMM listener ($reason)")
        }
    }

    private fun cancelLocked() {
        acceptJob?.cancel()
        acceptJob = null
        closeServerSocket()
    }

    @SuppressLint("MissingPermission")
    private fun launchLocked(reason: String) {
        if (!hasConnectPermission(context)) {
            updateStatus("Bluetooth permission required")
            EventLogStore.log("BT", "Cannot start listener ($reason): BLUETOOTH_CONNECT permission missing")
            return
        }
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = btManager?.adapter
        if (adapter == null) {
            updateStatus("Bluetooth unavailable")
            EventLogStore.log("BT", "Cannot start listener ($reason): Bluetooth adapter unavailable")
            return
        }
        if (!adapter.isEnabled) {
            updateStatus("Waiting for Bluetooth to turn on")
            EventLogStore.log("BT", "Adapter disabled (state=${adapterStateName(adapter.state)}, reason=$reason); listener paused")
            return
        }

        updateStatus("Starting listener...")
        acceptJob = scope.launch(Dispatchers.IO) {
            var retryAttempt = 0
            var backoffMs = INITIAL_RETRY_BACKOFF_MS

            try {
                while (isActive) {
                    if (!hasConnectPermission(context)) {
                        updateStatus("Bluetooth permission required")
                        EventLogStore.log("BT", "BLUETOOTH_CONNECT permission revoked; stopping listener")
                        return@launch
                    }
                    if (!adapter.isEnabled) {
                        updateStatus("Waiting for Bluetooth to turn on")
                        EventLogStore.log("BT", "Adapter OFF (state=${adapterStateName(adapter.state)}); pausing listener")
                        return@launch
                    }

                    var fatalSecurityError = false
                    try {
                        // Insecure RFCOMM avoids Android 14/15 SMP-over-BR stalls with raw Linux BlueZ sockets;
                        // we enforce OS bonding (BOND_BONDED) in handleClient + E2E AES-256-GCM + Strong Biometric.
                        val sock = adapter.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
                        synchronized(stateLock) {
                            if (!isActive) {
                                try {
                                    sock.close()
                                } catch (_: Exception) {
                                }
                                return@launch
                            }
                            serverSocket = sock
                        }
                        val bondedCount = try {
                            adapter.bondedDevices?.size ?: 0
                        } catch (_: Exception) {
                            -1
                        }
                        if (retryAttempt > 0) {
                            EventLogStore.log("BT", "RFCOMM listener recovered after $retryAttempt retry attempt(s)")
                        }
                        retryAttempt = 0
                        backoffMs = INITIAL_RETRY_BACKOFF_MS
                        updateStatus("Listening (Bonded RFCOMM)")
                        EventLogStore.log(
                            "BT",
                            "Passive RFCOMM listener ready (bonded=$bondedCount, state=${adapterStateName(adapter.state)}, reason=$reason)"
                        )

                        while (isActive) {
                            val client = try {
                                sock.accept()
                            } catch (e: IOException) {
                                if (isActive) {
                                    EventLogStore.log(
                                        "BT",
                                        "Accept interrupted (btEnabled=${adapter.isEnabled}, state=${adapterStateName(adapter.state)}): ${e.javaClass.simpleName}: ${e.message ?: "closed"}"
                                    )
                                }
                                break
                            }
                            launch(Dispatchers.IO) {
                                UnlockPromptLauncher.withPartialWakeLock(context, "blowunlock:bt_wake", 15_000L) {
                                    handleClient(client)
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SecurityException) {
                        fatalSecurityError = true
                        updateStatus("Bluetooth permission denied")
                        EventLogStore.log("BT", "SecurityException starting RFCOMM: ${e.message}")
                    } catch (e: Exception) {
                        EventLogStore.log(
                            "BT",
                            "RFCOMM listener error (btEnabled=${adapter.isEnabled}, state=${adapterStateName(adapter.state)}): ${e.javaClass.simpleName}: ${e.message}"
                        )
                    } finally {
                        closeServerSocket()
                    }

                    if (fatalSecurityError || !isActive) {
                        return@launch
                    }
                    if (!adapter.isEnabled) {
                        updateStatus("Waiting for Bluetooth to turn on")
                        EventLogStore.log(
                            "BT",
                            "Adapter turned OFF (state=${adapterStateName(adapter.state)}); waiting for Bluetooth ON"
                        )
                        return@launch
                    }

                    retryAttempt += 1
                    val waitMs = backoffMs
                    backoffMs = min(backoffMs * 2, MAX_RETRY_BACKOFF_MS)
                    updateStatus("Retrying in ${waitMs / 1000}s (#$retryAttempt)...")
                    EventLogStore.log(
                        "BT",
                        "Adapter still ON (state=${adapterStateName(adapter.state)}); retrying RFCOMM listener in ${waitMs / 1000}s (attempt #$retryAttempt)"
                    )
                    delay(waitMs)
                }
            } finally {
                closeServerSocket()
                synchronized(stateLock) {
                    if (acceptJob === coroutineContext[Job]) {
                        acceptJob = null
                    }
                }
            }
        }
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
        val bondState = remote?.bondState
        if (remote == null || bondState != BluetoothDevice.BOND_BONDED) {
            EventLogStore.log("BT", "Rejected unbonded Bluetooth device (bondState=${bondStateName(bondState)})")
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
                EventLogStore.log("BT", "Rejected unsupported protocol version ${outer.protoVersion}")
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
                EventLogStore.log("BT", "Rejected malformed hex payload")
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
                EventLogStore.log("BT", "Rejected unlock packet with empty token")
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
            EventLogStore.log("BT", "Session error: ${e.javaClass.simpleName}: ${e.message ?: "unknown"}")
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
